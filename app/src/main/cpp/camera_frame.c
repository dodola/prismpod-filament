#include <jni.h>
#include <limits.h>
#include <stdint.h>
#include <string.h>

static const uint8_t *plane_address(JNIEnv *env, jobject buffer, int row_stride, int pixel_stride,
                                    int last_x, int last_y, size_t *length) {
    if (!buffer || row_stride <= 0 || pixel_stride <= 0) return NULL;
    int64_t x_offset = (int64_t)last_x * pixel_stride;
    int64_t end = (int64_t)last_y * row_stride + x_offset;
    if (x_offset >= row_stride || end >= (*env)->GetDirectBufferCapacity(env, buffer)) return NULL;
    *length = (size_t)end + 1;
    return (*env)->GetDirectBufferAddress(env, buffer);
}

static inline uint8_t channel(int value) {
    if (value <= 0) return 0;
    value >>= 8;
    return (uint8_t)(value > 255 ? 255 : value);
}

JNIEXPORT jboolean JNICALL
Java_com_prismpod_filament_CameraFrameConverter_convertPlanes(
        JNIEnv *env, jclass type, jobject y_plane, jint y_row, jint y_step,
        jobject u_plane, jint u_row, jint u_step, jobject v_plane, jint v_row, jint v_step,
        jint left, jint top, jint width, jint height, jint rotation, jobject output, jobject cache_buffer) {
    (void)type;
    if (left < 0 || top < 0 || width <= 0 || height <= 0 || width > INT_MAX - left ||
            height > INT_MAX - top || !output || !cache_buffer || (int64_t)width * height > INT_MAX / 4) return JNI_FALSE;
    int first_pixel = 0, next_row = width, next_column = 1;
    switch (rotation) {
        case 0: break;
        case 90: first_pixel = height - 1; next_row = -1; next_column = height; break;
        case 180: first_pixel = width * height - 1; next_row = -width; next_column = -1; break;
        case 270: first_pixel = (width - 1) * height; next_row = 1; next_column = -height; break;
        default: return JNI_FALSE;
    }
    int last_x = left + width - 1, last_y = top + height - 1;
    size_t y_size = 0, u_size = 0, v_size = 0;
    const uint8_t *y_source = plane_address(env, y_plane, y_row, y_step, last_x, last_y, &y_size);
    const uint8_t *u_source = plane_address(env, u_plane, u_row, u_step, last_x / 2, last_y / 2, &u_size);
    const uint8_t *v_source = plane_address(env, v_plane, v_row, v_step, last_x / 2, last_y / 2, &v_size);
    uint8_t *rgba = (*env)->GetDirectBufferAddress(env, output);
    uint8_t *y = (*env)->GetDirectBufferAddress(env, cache_buffer);
    if (!y_source || !u_source || !v_source || !y || !rgba ||
            (*env)->GetDirectBufferCapacity(env, output) != (jlong)width * height * 4 ||
            (*env)->GetDirectBufferCapacity(env, cache_buffer) < (jlong)(y_size + u_size + v_size)) {
        return JNI_FALSE;
    }
    // Camera HAL buffers can be uncached. Bulk reads keep per-pixel accesses in ordinary CPU memory.
    uint8_t *u = y + y_size, *v = u + u_size;
    memcpy(y, y_source, y_size);
    memcpy(u, u_source, u_size);
    memcpy(v, v_source, v_size);

    for (int row = 0; row < height; row++) {
        int camera_row = top + row;
        const uint8_t *luma = y + (int64_t)camera_row * y_row;
        const uint8_t *cb = u + (int64_t)(camera_row / 2) * u_row;
        const uint8_t *cr = v + (int64_t)(camera_row / 2) * v_row;
        int dst = first_pixel + row * next_row;
        for (int x = left; x <= last_x; x++, dst += next_column) {
            // Preserve the original limited-range BT.601 conversion and rounding to 8-bit RGB.
            int light = luma[(int64_t)x * y_step] - 16;
            int blue = cb[(int64_t)(x / 2) * u_step] - 128;
            int red = cr[(int64_t)(x / 2) * v_step] - 128;
            int base = 298 * (light > 0 ? light : 0) + 128;
            rgba[4 * dst] = channel(base + 409 * red);
            rgba[4 * dst + 1] = channel(base - 100 * blue - 208 * red);
            rgba[4 * dst + 2] = channel(base + 516 * blue);
            rgba[4 * dst + 3] = 255;
        }
    }
    return JNI_TRUE;
}
