#include "floor_shadow.h"
#include <jni.h>

JNIEXPORT jboolean JNICALL Java_com_prismpod_filament_FloorShadow_raster(
        JNIEnv *env,jclass type,jobject caster,jfloatArray matrices,jfloat across,jfloat size,
        jobject lighting,jobject scratch,jobject output) {
    (void)type;
    if (!caster || !matrices || !lighting || !scratch || !output) return JNI_FALSE;
    jlong nb=(*env)->GetDirectBufferCapacity(env,caster), nl=(*env)->GetDirectBufferCapacity(env,lighting);
    if (nb<16 || nl<12 || (*env)->GetDirectBufferCapacity(env,scratch)<(jlong)(FLOOR_N*11*sizeof(float))
            || (*env)->GetDirectBufferCapacity(env,output)<FLOOR_N*4) return JNI_FALSE;
    void *asset=(*env)->GetDirectBufferAddress(env,caster), *light=(*env)->GetDirectBufferAddress(env,lighting);
    void *work=(*env)->GetDirectBufferAddress(env,scratch), *pixels=(*env)->GetDirectBufferAddress(env,output);
    if (!asset || !light || !work || !pixels) return JNI_FALSE;
    jsize count=(*env)->GetArrayLength(env,matrices);
    jfloat *bones=(*env)->GetFloatArrayElements(env,matrices,NULL);
    if (!bones) return JNI_FALSE;
    int ok=floor_render(asset,(size_t)nb,bones,(size_t)count,across,size,light,(size_t)nl,work,pixels);
    (*env)->ReleaseFloatArrayElements(env,matrices,bones,JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}
