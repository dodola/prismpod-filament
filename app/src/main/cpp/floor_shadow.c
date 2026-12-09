#include "floor_shadow.h"
#include <math.h>
#include <string.h>

typedef struct { float x, y, z; } Point;
typedef struct { float x, y; } Film;
typedef struct { Point center, dx, dy; } Panel;
/* The three finite emitters in window_stage.py, with their half-width and half-height vectors. */
static const Panel panels[] = {
    {{-.45f,2.57f,.73f}, {.32f,0,0}, {0,.01591f,-.38968f}},
    {{.10f,1.69f,3.07f}, {.87953f,0,-.02884f}, {-.00268f,.78072f,-.08182f}},
    {{.67f,2.02f,-.54f}, {-.05220f,0,-.05386f}, {-.10159f,.24163f,.09846f}}
};

static Film soil(Point p) {
    return (Film){(p.x + FLOOR_HALF_X)*(FLOOR_W/(2*FLOOR_HALF_X)),
                  (p.z - FLOOR_BACK)*(FLOOR_H/FLOOR_DEPTH)};
}

static Film project(Point p, Point light, int sky) {
    float t = sky ? p.y / light.y : p.y / fmaxf(.012f,light.y-p.y);
    p.x += t*(sky ? -light.x : p.x-light.x);
    p.z += t*(sky ? -light.z : p.z-light.z);
    return soil(p);
}

static void scan_half(uint64_t *rows, Film a, Film b, Film c, Film d, int y0, int y1) {
    if (y1<=y0) return;
    float sa=(b.x-a.x)/(b.y-a.y), sc=(d.x-c.x)/(d.y-c.y);
    float xa=a.x+(y0+.5f-a.y)*sa, xc=c.x+(y0+.5f-c.y)*sc;
    for (int y=y0; y<y1; ++y,xa+=sa,xc+=sc) {
        float left=fminf(xa,xc), right=fmaxf(xa,xc);
        if (left>FLOOR_W-.5f || right<.5f) continue;
        int start=(int)ceilf(fmaxf(0,left-.5f)), end=(int)floorf(fminf(FLOOR_W-1,right-.5f));
        if (start<=end) rows[y]|=(UINT64_MAX<<start)&(UINT64_MAX>>(63-end));
    }
}

static int row_start(float y) {
    return (int)ceilf(fmaxf(0,fminf(FLOOR_H,y-.5f)));
}

static void triangle(uint64_t *rows, Film a, Film b, Film c) {
    if ((a.x<.5f && b.x<.5f && c.x<.5f) ||
        (a.x>FLOOR_W-.5f && b.x>FLOOR_W-.5f && c.x>FLOOR_W-.5f)) return;
    Film tmp;
    if (a.y>b.y) {tmp=a;a=b;b=tmp;}
    if (b.y>c.y) {tmp=b;b=c;c=tmp;}
    if (a.y>b.y) {tmp=a;a=b;b=tmp;}
    int y0=row_start(a.y), ym=row_start(b.y), y1=row_start(c.y);
    scan_half(rows,a,c,a,b,y0,ym);
    scan_half(rows,a,c,b,c,ym,y1);
}

static int clip_y(const Point *in, int count, Point *out, float height, int below) {
    int n=0;
    Point prev=in[count-1];
    for (int i=0;i<count;++i) {
        Point next=in[i];
        int a=below ? prev.y<=height : prev.y>=height, b=below ? next.y<=height : next.y>=height;
        if (a!=b) {
            float t=(height-prev.y)/(next.y-prev.y);
            out[n++]=(Point){prev.x+(next.x-prev.x)*t,height,prev.z+(next.z-prev.z)*t};
        }
        if (b) out[n++]=next;
        prev=next;
    }
    return n;
}

static void silhouette(const Point *vertices, int nv, const uint16_t *faces, int nf,
                       Point light, int sky, uint64_t *rows) {
    Film projected[MAX_CASTER_VERTICES];
    unsigned char flags[MAX_CASTER_VERTICES];
    float top=sky ? 1000.f : light.y-.012f;
    for (int i=0;i<nv;i++) {
        Point p=vertices[i];
        flags[i]=(p.y<0 ? 1 : 0)|(p.y>top ? 2 : 0);
        projected[i]=project(p,light,sky);
    }
    for (int i=0;i<nf;++i) {
        unsigned a=faces[i*3], b=faces[i*3+1], c=faces[i*3+2];
        unsigned fa=flags[a],fb=flags[b],fc=flags[c];
        if (fa&fb&fc) continue;
        if (!(fa|fb|fc)) {
            triangle(rows,projected[a],projected[b],projected[c]);
        } else {
            Point original[3]={vertices[a],vertices[b],vertices[c]}, low[6], clipped[6];
            int n=clip_y(original,3,low,0,0);
            if (n<3) continue;
            n=clip_y(low,n,clipped,top,1);
            if (n<3) continue;
            Film first=project(clipped[0],light,sky), last=project(clipped[1],light,sky);
            for (int j=2;j<n;++j) {
                Film next=project(clipped[j],light,sky);
                triangle(rows,first,last,next);
                last=next;
            }
        }
    }
}

static Point emitter_sample(int group, int i, int n) {
    float u=(i+.5f)/n;
    if (group==3) {
        /* Equal weights under the cosine-weighted hemisphere integral. */
        float phi=i*2.39996323f+.32f, r=sqrtf(u);
        return (Point){r*cosf(phi),sqrtf(1-u),r*sinf(phi)};
    }
    /* A stratified rectangle at the true emitter position. */
    int cols=group==0 ? 4 : 3, rows=n/cols;
    float x=((i%cols+.5f)/cols)*2-1, y=((i/cols+.5f)/rows)*2-1;
    const Panel *p=panels+group;
    return (Point){p->center.x+p->dx.x*x+p->dy.x*y,p->center.y+p->dx.y*x+p->dy.y*y,
                   p->center.z+p->dx.z*x+p->dy.z*y};
}

int floor_visibility(const void *caster, size_t length, const float *matrices, size_t matrix_count,
                     float across, float size, float *visibility) {
    if (!caster || length<16 || memcmp(caster,"FSC1",4) || !(across>.01f && size>.01f)) return 0;
    const uint32_t *head=(const uint32_t*)caster;
    int nb=(int)head[1], nv=(int)head[2], nf=(int)head[3];
    if (nb<1 || nb>255 || nv<3 || nv>MAX_CASTER_VERTICES || nf<1 || nf>8192 ||
            matrix_count<(size_t)nb*16 || length!=16u+nb*4u+nv*68u+nf*6u) return 0;
    const uint8_t *ids=(const uint8_t*)caster+16+nb*4;
    const float *bind=(const float*)(ids+nv*4);
    const uint16_t *index=(const uint16_t*)(bind+nv*16);
    Point points[MAX_CASTER_VERTICES];
    for (int i=0;i<nv;i++) {
        Point p={0,0,0};
        for (int j=0;j<4;j++) {
            const float *v=bind+i*16+j*4;
            if (v[3]==0) continue;
            unsigned id=ids[4*i+j];
            if (id>=(unsigned)nb) return 0;
            const float *m=matrices+id*16;
            p.x+=m[0]*v[0]+m[4]*v[1]+m[8]*v[2]+m[12]*v[3];
            p.y+=m[1]*v[0]+m[5]*v[1]+m[9]*v[2]+m[13]*v[3];
            p.z+=m[2]*v[0]+m[6]*v[1]+m[10]*v[2]+m[14]*v[3];
        }
        if (!isfinite(p.x+p.y+p.z)) return 0;
        points[i]=(Point){p.x/across,p.y/size,p.z/size};
    }
    for (int i=0;i<3*nf;++i) if (index[i]>=(unsigned)nv) return 0;
    memset(visibility,0,FLOOR_N*4*sizeof(float));
    const int counts[4]={16,9,6,32};
    for (int group=0;group<4;++group) {
        int samples=counts[group];
        for (int i=0;i<samples;++i) {
            uint64_t rows[FLOOR_H]={0};
            silhouette(points,nv,index,nf,emitter_sample(group,i,samples),group==3,rows);
            for (int y=0;y<FLOOR_H;++y) {
                uint64_t mask=rows[y];
                while (mask) {
                    unsigned x=__builtin_ctzll(mask);
                    visibility[(y*FLOOR_W+x)*4+group]+=1.f/samples;
                    mask&=mask-1;
                }
            }
        }
    }
    return 1;
}
