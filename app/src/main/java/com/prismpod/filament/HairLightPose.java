package com.prismpod.filament;

import com.google.android.filament.TransformManager;
import com.google.android.filament.View;

/** Compares the two studio emitters in the current and neutral head frame. */
final class HairLightPose {
    private static final float[][] EMITTERS = {{-.95f, 2.52f, 1.05f}, {.96f, 2.08f, -.75f}};
    private static final float[][] WINDOW_EMITTERS = {{-.45f, 2.57f, .73f}, {.67f, 2.02f, -.54f}};
    private final int head;
    private final float[] world = new float[16];
    private final float[][] reference = new float[2][3], current = new float[2][3];
    private final float[] weights = new float[4], up = new float[4];
    private final float[] lastWeights = { -1, -1, -1, -1 }, lastUp = { -2, -2, -2, -2 };

    HairLightPose(TransformManager transforms, int head) {
        this.head = head;
        transforms.getWorldTransform(transforms.getInstance(head), world);
        // The original visibility bake is expressed in these two reference directions.
        directions(reference, EMITTERS, 1f);
    }

    private void directions(float[][] out, float[][] emitters, float size) {
        float scaleX = inverseLength(world[0], world[1], world[2]);
        float scaleY = inverseLength(world[4], world[5], world[6]);
        float scaleZ = inverseLength(world[8], world[9], world[10]);
        up[0] = world[4] * scaleY;
        up[1] = world[5] * scaleY;
        up[2] = world[6] * scaleY;
        for (int i = 0; i < EMITTERS.length; i++) {
            float x = emitters[i][0] * size - world[12] - .15f * up[0];
            float y = emitters[i][1] * size - world[13] - .15f * up[1];
            float z = emitters[i][2] * size - world[14] - .15f * up[2];
            float inverse = inverseLength(x, y, z);
            out[i][0] = (x*world[0] + y*world[1] + z*world[2]) * scaleX * inverse;
            out[i][1] = (x*world[4] + y*world[5] + z*world[6]) * scaleY * inverse;
            out[i][2] = (x*world[8] + y*world[9] + z*world[10]) * scaleZ * inverse;
        }
    }

    void update(TransformManager transforms, View view, boolean ambientOcclusion, float roomSize) {
        int instance = transforms.getInstance(head);
        if (instance == 0) return;
        transforms.getWorldTransform(instance, world);
        directions(current, roomSize > 0 ? WINDOW_EMITTERS : EMITTERS, roomSize > 0 ? roomSize : 1f);
        for (int i = 0; i < 2; i++) {
            for (int j = 0; j < 2; j++) {
                float[] a = current[i], b = reference[j];
                float cosine = a[0]*b[0] + a[1]*b[1] + a[2]*b[2];
                float w = Math.max(0f, Math.min(1f, (cosine - .55f) / .42f));
                weights[2*i+j] = w*w*(3f - 2f*w);
            }
        }
        up[3] = ambientOcclusion ? 1f : 0f;
        upload(view, 2, weights, lastWeights);
        upload(view, 3, up, lastUp);
    }

    private static void upload(View view, int slot, float[] next, float[] last) {
        for (int i = 0; i < 4; i++) {
            if (Math.abs(next[i] - last[i]) <= .001f) continue;
            view.setMaterialGlobal(slot, next);
            System.arraycopy(next, 0, last, 0, 4);
            return;
        }
    }

    private static float inverseLength(float x, float y, float z) {
        return 1f / (float) Math.sqrt(Math.max(.000001f, x*x + y*y + z*z));
    }
}
