#include "floor_shadow.h"
#include <math.h>
#include <string.h>

static int clamp_index(int x, int limit) {
    return x<0 ? 0 : x>=limit ? limit-1 : x;
}

static void box(const float *src, int stride, float *dst, int out_stride, float *tmp, int radius) {
    float inv=1.f/(2*radius+1);
    for (int y=0;y<FLOOR_H;y++) {
        const float *row=src+y*FLOOR_W*stride;
        float sum=0;
        for (int k=-radius;k<=radius;k++) sum+=row[clamp_index(k,FLOOR_W)*stride];
        for (int x=0;x<FLOOR_W;x++) {
            tmp[y*FLOOR_W+x]=sum*inv;
            sum+=row[clamp_index(x+radius+1,FLOOR_W)*stride]-row[clamp_index(x-radius,FLOOR_W)*stride];
        }
    }
    for (int x=0;x<FLOOR_W;x++) {
        float sum=0;
        for (int k=-radius;k<=radius;k++) sum+=tmp[clamp_index(k,FLOOR_H)*FLOOR_W+x];
        for (int y=0;y<FLOOR_H;y++) {
            dst[(y*FLOOR_W+x)*out_stride]=sum*inv;
            sum+=tmp[clamp_index(y+radius+1,FLOOR_H)*FLOOR_W+x]-tmp[clamp_index(y-radius,FLOOR_H)*FLOOR_W+x];
        }
    }
}

static float unit(float v) { return fminf(1,fmaxf(0,v)); }
static uint8_t byte(float v) { return (uint8_t)(unit(v)*255.f+.5f); }

static void display(const float *energy,float *rgb) {
    for (int c=0;c<3;c++) rgb[c]=fmaxf(0,energy[c])*.49311635f;
    float low=fminf(rgb[0],fminf(rgb[1],rgb[2]));
    float toe=low<.08f ? low-6.25f*low*low : .04f;
    for (int c=0;c<3;c++) rgb[c]-=toe;
    float peak=fmaxf(rgb[0],fmaxf(rgb[1],rgb[2]));
    if (peak<.76f) return;
    float next=1.f-.0576f/(peak-.52f), chroma=1.f/(1.f+.15f*(peak-next));
    for (int c=0;c<3;c++) rgb[c]=next*(rgb[c]/peak*chroma+1.f-chroma);
}

int floor_render(const void *caster,size_t length,const float *matrices,size_t matrix_count,
                 float across,float size,const void *lighting,size_t light_bytes,
                 float *scratch,uint8_t *output) {
    if (!lighting || light_bytes!=12+FLOOR_N*12*sizeof(uint16_t) || memcmp(lighting,"FLI1",4)) return 0;
    const uint32_t *header=lighting;
    if (header[1]!=FLOOR_W || header[2]!=FLOOR_H) return 0;
    float *raw=scratch, *filtered=raw+4*FLOOR_N, *tmp=filtered+4*FLOOR_N;
    float *wide=tmp+FLOOR_N, *first=wide+FLOOR_N;
    if (!floor_visibility(caster,length,matrices,matrix_count,across,size,raw)) return 0;
    for (int channel=0;channel<4;channel++) {
        box(raw+channel,4,first,1,tmp,channel==3 ? 2 : 3);
        box(first,1,filtered+channel,4,tmp,channel==3 ? 1 : 2);
    }
    box(raw,4,first,1,tmp,11);
    box(first,1,wide,1,tmp,11);
    float mean_key=0;
    for (int i=0;i<FLOOR_N;i++) mean_key+=raw[4*i];
    mean_key/=FLOOR_N;
    const uint16_t *light=(const uint16_t*)(header+3);
    for (int i=0;i<FLOOR_N;i++) {
        const float *v=filtered+i*4;
        float closed=unit((1.18f-(FLOOR_BACK+(i/FLOOR_W+.5f)*FLOOR_DEPTH/FLOOR_H))/2.12f);
        // Lost local hemisphere plus lower-order redistribution of light intercepted
        // inside the booth. The rear has less direct access to the opening.
        float diffuse=unit(1.03f*v[3]+.13f*wide[i]+mean_key*(.47f+.46f*closed));
        float key=unit(1.055f*v[0]), fill=unit(1.10f*v[1]), edge=unit(1.08f*v[2]);
        float full[3], direct[3], occupied[3], base[3], cast[3], result[3];
        for (int c=0;c<3;c++) {
            const uint16_t *l=light+i*12+c;
            full[c]=l[0]/4096.f;
            float k=l[3]/4096.f, f=l[6]/4096.f, e=l[9]/4096.f;
            direct[c]=full[c]-k*key-f*fill-e*edge;
            occupied[c]=direct[c]-fmaxf(0,full[c]-k-f-e)*diffuse;
        }
        display(full,base); display(direct,cast); display(occupied,result);
        for (int c=0;c<3;c++) output[4*i+c]=byte(result[c]/fmaxf(.002f,base[c]));
        output[4*i+3]=byte(cast[1]/fmaxf(.002f,base[1]));
    }
    return 1;
}
