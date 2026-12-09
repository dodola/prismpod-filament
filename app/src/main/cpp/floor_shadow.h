#ifndef PRISM_FLOOR_SHADOW_H
#define PRISM_FLOOR_SHADOW_H
#include <stddef.h>
#include <stdint.h>

enum { FLOOR_W = 64, FLOOR_H = 80, FLOOR_N = FLOOR_W * FLOOR_H, MAX_CASTER_VERTICES = 2048 };
#define FLOOR_HALF_X .86f
#define FLOOR_BACK (-.96f)
#define FLOOR_DEPTH 2.16f

/* Rows run from the rear of the ceramic to the opening, in its local coordinates. */
int floor_visibility(const void *caster, size_t length, const float *matrices, size_t matrix_count,
                     float across, float size, float *visibility);
/* Scratch holds 11 floats per floor texel, output four bytes per texel. */
int floor_render(const void *caster, size_t length, const float *matrices, size_t matrix_count,
                 float across, float size, const void *lighting, size_t light_bytes,
                 float *scratch, uint8_t *output);
#endif
