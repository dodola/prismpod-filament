package com.prismpod.filament;

import android.opengl.Matrix;

import com.google.android.filament.RenderableManager;
import com.google.android.filament.TransformManager;
import com.google.android.filament.gltfio.FilamentAsset;

import java.util.Map;
import java.util.Random;

/** Applies gaze and facial expression after sampling the body, before skinning. */
final class AvatarFace {
    private final TransformManager transforms;
    private final AvatarExpressions expressions;
    private final Eye left;
    private final Eye right;
    private final int headEntity;
    private final float[] headWorld = new float[16];
    private final float[] neutralInverse = new float[16];
    private final float[] headFrame = new float[16];
    private final boolean hasHeadFrame;
    private final Random random = new Random();
    private float untilBlink = 2.4f;
    private float blinkAge = -1f;
    private float sleepBlend;
    private float smile;
    private float yaw;
    private float pitch;

    AvatarFace(TransformManager transforms, RenderableManager renderables, FilamentAsset avatar,
               Map<String, String> humanoid, AvatarExpressions.Definition definition) {
        this.transforms = transforms;
        expressions = new AvatarExpressions(renderables, avatar, definition);
        headEntity = entity(avatar, humanoid.get("head"));
        int head = transforms.getInstance(headEntity);
        hasHeadFrame = head != 0 && Matrix.invertM(neutralInverse, 0,
                transforms.getWorldTransform(head, headWorld), 0);
        left = definition.boneLook() && hasHeadFrame ? eye(avatar, humanoid.get("leftEye")) : null;
        right = definition.boneLook() && hasHeadFrame ? eye(avatar, humanoid.get("rightEye")) : null;
    }

    int expressionCount() {
        return expressions.boundCount();
    }

    int eyeCount() {
        return (left == null ? 0 : 1) + (right == null ? 0 : 1);
    }

    void restoreAnimatedEyes() {
        if (left != null) left.restore();
        if (right != null) right.restore();
    }

    void clear() {
        restoreAnimatedEyes();
        expressions.apply(0f, 0f, 0f, 0f, null, 0f);
        sleepBlend = 0f;
        smile = 0f;
    }

    void update(float delta, float observerYaw, float observerPitch, boolean sleeping, boolean reacting,
                AvatarExpressions.Channel vowel, float mouth) {
        float answer = delta > 0f ? 1f - (float) Math.exp(-8f * delta) : 1f;
        sleepBlend += ((sleeping ? 1f : 0f) - sleepBlend) * answer;
        smile += ((reacting ? .38f : 0f) - smile) * answer;
        int head = hasHeadFrame ? transforms.getInstance(headEntity) : 0;
        if (head != 0) {
            transforms.getWorldTransform(head, headWorld);
            Matrix.multiplyMM(headFrame, 0, headWorld, 0, neutralInverse, 0);
        } else {
            Matrix.setIdentityM(headFrame, 0);
        }
        double elevation = Math.toRadians(observerPitch);
        double horizontal = Math.toRadians(observerYaw);
        float x = (float) (Math.cos(elevation) * Math.sin(horizontal));
        float y = (float) Math.sin(elevation);
        float z = (float) (Math.cos(elevation) * Math.cos(horizontal));
        float side = dotAxis(headFrame, 0, x, y, z);
        float up = dotAxis(headFrame, 4, x, y, z);
        float forward = dotAxis(headFrame, 8, x, y, z);
        float awake = 1f - sleepBlend;
        // Keep the motion within the edge of the iris, even if a clip turns the head away.
        float wantedYaw = forward > .12f ? clamp((float) Math.toDegrees(Math.atan2(side, forward)), 17f) : 0f;
        float wantedPitch = forward > .12f ?
                clamp((float) Math.toDegrees(Math.atan2(up, Math.hypot(side, forward))), 11f) : 0f;
        yaw += (wantedYaw * awake - yaw) * answer;
        pitch += (wantedPitch * awake - pitch) * answer;
        if (left != null) left.apply(headFrame, yaw, pitch);
        if (right != null) right.apply(headFrame, yaw, pitch);
        float blink = Math.max(sleepBlend, blink(delta));
        expressions.apply(blink, smile * awake, yaw / 17f, pitch / 11f, vowel, mouth * awake);
    }

    private float blink(float delta) {
        if (delta <= 0f) return 0f;
        if (blinkAge < 0f) {
            untilBlink -= delta;
            if (untilBlink > 0f) return 0f;
            blinkAge = 0f;
        }
        blinkAge += delta;
        if (blinkAge >= .22f) {
            blinkAge = -1f;
            untilBlink = 2.7f + random.nextFloat() * 3.3f;
            return 0f;
        }
        return Math.max(0f, Math.min(1f, blinkAge < .065f
                ? blinkAge / .065f : (0.22f - blinkAge) / .155f));
    }

    private Eye eye(FilamentAsset avatar, String name) {
        int entity = entity(avatar, name);
        int eye = transforms.getInstance(entity);
        return eye != 0 && transforms.getParent(eye) != 0 ? new Eye(entity) : null;
    }

    private static int entity(FilamentAsset asset, String name) {
        return name == null ? 0 : asset.getFirstEntityByName(name);
    }

    private static float dotAxis(float[] matrix, int column, float x, float y, float z) {
        float a = matrix[column], b = matrix[column + 1], c = matrix[column + 2];
        float length = (float) Math.sqrt(a * a + b * b + c * c);
        return length > .0001f ? (a * x + b * y + c * z) / length : 0f;
    }

    private static float clamp(float angle, float limit) {
        return Math.max(-limit, Math.min(limit, angle));
    }

    private final class Eye {
        final int entity;
        final float[] base = new float[16];
        final float[] parentWorld = new float[16];
        final float[] rotateYaw = new float[16];
        final float[] rotatePitch = new float[16];
        final float[] rotation = new float[16];
        final float[] adjusted = new float[16];
        boolean adjustedLastFrame;

        Eye(int entity) {
            this.entity = entity;
        }

        void restore() {
            if (!adjustedLastFrame) return;
            int instance = transforms.getInstance(entity);
            if (instance != 0) transforms.setTransform(instance, base);
            adjustedLastFrame = false;
        }

        void apply(float[] frame, float yaw, float pitch) {
            if (Math.abs(yaw) < .03f && Math.abs(pitch) < .03f) return;
            int instance = transforms.getInstance(entity);
            if (instance == 0) return;
            int parent = transforms.getInstance(transforms.getParent(instance));
            if (parent == 0) return;
            transforms.getTransform(instance, base);
            transforms.getWorldTransform(parent, parentWorld);
            rotationAbout(rotateYaw, yaw, frame, 4);
            rotationAbout(rotatePitch, -pitch, frame, 0);
            Matrix.multiplyMM(rotation, 0, rotateYaw, 0, rotatePitch, 0);
            Matrix.multiplyMM(adjusted, 0, rotation, 0, base, 0);
            System.arraycopy(base, 12, adjusted, 12, 4);
            transforms.setTransform(instance, adjusted);
            adjustedLastFrame = true;
        }

        private void rotationAbout(float[] target, float angle, float[] frame, int axis) {
            float x = frame[axis], y = frame[axis + 1], z = frame[axis + 2];
            float localX = dotAxis(parentWorld, 0, x, y, z);
            float localY = dotAxis(parentWorld, 4, x, y, z);
            float localZ = dotAxis(parentWorld, 8, x, y, z);
            if (localX * localX + localY * localY + localZ * localZ < .00001f) {
                Matrix.setIdentityM(target, 0);
            } else {
                Matrix.setRotateM(target, 0, angle, localX, localY, localZ);
            }
        }
    }
}
