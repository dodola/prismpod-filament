package com.prismpod.filament;

import android.opengl.Matrix;

import com.google.android.filament.TransformManager;
import com.google.android.filament.gltfio.FilamentAsset;

import java.util.Map;

/** Applies idle motion directly to the glTF rig, including nonstandard arm rest directions. */
final class AvatarMotion {
    private static final float CYCLE_SECONDS = 8.8f;
    private static final float TWO_PI = (float) (Math.PI * 2);
    private final TransformManager transforms;
    private final FilamentAsset asset;
    private final Joint hips;
    private final Joint chest;
    private final Joint head;
    private final Arm left;
    private final Arm right;
    private final Arm waving;
    private final float[] world = new float[16];
    private final float[] inverse = new float[16];
    private final float[] rotation = new float[16];
    private final float[] euler = new float[16];
    private final float[] output = new float[16];
    private final float[] vector = new float[3];
    private float time;
    private boolean reducedMotion;

    AvatarMotion(TransformManager transforms, FilamentAsset asset, Map<String, String> humanoid) {
        this.transforms = transforms;
        this.asset = asset;
        hips = joint(humanoid.get("hips"));
        Joint upperChest = joint(humanoid.get("upperChest"));
        if (upperChest == null) upperChest = joint(humanoid.get("chest"));
        if (upperChest == null) upperChest = joint(humanoid.get("spine"));
        chest = upperChest;
        head = joint(humanoid.get("head"));
        left = arm(humanoid, "left", 1);
        right = arm(humanoid, "right", -1);
        waving = right != null && right.lower != null ? right : left;
        applyPose(true);
    }

    void setReducedMotion(boolean reduced) {
        reducedMotion = reduced;
    }

    void update(float elapsedSeconds) {
        float step = reducedMotion ? 0 : Math.min(0.08f, Math.max(0, elapsedSeconds));
        time = (time + step) % (CYCLE_SECONDS * 100);
        applyPose(reducedMotion);
    }

    private void applyPose(boolean still) {
        float phase = time % CYCLE_SECONDS;
        float wave = still ? 0 : waveAmount(phase);
        float shift = still ? 0 : sine(time * 1.18f);
        float breath = still ? 0 : sine(time * 1.77f);
        float swing = sine((phase - 1.42f) * TWO_PI * 1.46f);
        rotateJoint(hips, 0, 0.009f * shift, 0.012f * shift,
                shift * 0.010f, still ? 0 : (1f + breath) * 0.0025f);
        rotateJoint(chest, 0.020f * breath, 0.015f * shift, -0.015f * shift, 0, 0);
        rotateJoint(head, -0.024f + breath * 0.024f,
                shift * 0.062f, 0.023f * shift - wave * 0.047f, 0, 0);
        moveArm(left, shift, left == waving ? wave : 0, swing);
        moveArm(right, shift, right == waving ? wave : 0, swing);
    }

    private void moveArm(Arm arm, float shift, float wave, float swing) {
        if (arm == null) return;
        float side = arm.side;
        direct(arm.upper, mix(side * (0.27f + shift * 0.021f), side * 0.82f, wave),
                mix(-0.96f, 0.31f, wave), mix(0.045f, 0.30f, wave));
        if (arm.lower == null) return;
        direct(arm.lower, mix(side * 0.16f, side * (0.28f + swing * 0.36f), wave),
                mix(-0.91f, 0.93f, wave), mix(0.32f + shift * 0.042f, 0.24f, wave));
    }

    private Arm arm(Map<String, String> humanoid, String name, float defaultSide) {
        Joint upper = joint(humanoid.get(name + "UpperArm"));
        Joint lower = joint(humanoid.get(name + "LowerArm"));
        Joint hand = joint(humanoid.get(name + "Hand"));
        Directed upperAim = directed(upper, lower);
        if (upperAim == null) return null;
        transforms.getWorldTransform(transforms.getInstance(upper.entity), world);
        float shoulderX = world[12];
        if (hips != null) {
            transforms.getWorldTransform(transforms.getInstance(hips.entity), world);
            shoulderX -= world[12];
        }
        float side = Math.abs(shoulderX) > 1e-5f ? Math.signum(shoulderX) : defaultSide;
        return new Arm(upperAim, directed(lower, hand), side);
    }

    private Joint joint(String name) {
        if (name == null) return null;
        int entity = asset.getFirstEntityByName(name);
        int instance = transforms.getInstance(entity);
        if (instance == 0) return null;
        return new Joint(entity, transforms.getParent(instance), transforms.getTransform(instance, new float[16]));
    }

    private Directed directed(Joint joint, Joint child) {
        if (joint == null || child == null) return null;
        transforms.getWorldTransform(transforms.getInstance(child.entity), world);
        float x = world[12];
        float y = world[13];
        float z = world[14];
        transforms.getWorldTransform(transforms.getInstance(joint.entity), world);
        localDirection(joint.parentEntity, x - world[12], y - world[13], z - world[14]);
        if (!normalize(vector)) return null;
        return new Directed(joint, vector[0], vector[1], vector[2]);
    }

    private void direct(Directed directed, float x, float y, float z) {
        Joint joint = directed.joint;
        int instance = transforms.getInstance(joint.entity);
        if (instance == 0) return;
        localDirection(joint.parentEntity, x, y, z);
        if (!normalize(vector)) return;
        float axisX = directed.y * vector[2] - directed.z * vector[1];
        float axisY = directed.z * vector[0] - directed.x * vector[2];
        float axisZ = directed.x * vector[1] - directed.y * vector[0];
        float sine = length(axisX, axisY, axisZ);
        float cosine = clamp(directed.x * vector[0] + directed.y * vector[1] + directed.z * vector[2], -1, 1);
        if (sine > 1e-6f) {
            Matrix.setRotateM(rotation, 0, (float) Math.toDegrees(Math.atan2(sine, cosine)),
                    axisX / sine, axisY / sine, axisZ / sine);
        } else if (cosine < 0) {
            if (Math.abs(directed.x) < 0.8f) {
                Matrix.setRotateM(rotation, 0, 180, 0, directed.z, -directed.y);
            } else {
                Matrix.setRotateM(rotation, 0, 180, -directed.z, 0, directed.x);
            }
        } else {
            transforms.setTransform(instance, joint.rest);
            return;
        }
        Matrix.multiplyMM(output, 0, rotation, 0, joint.rest, 0);
        System.arraycopy(joint.rest, 12, output, 12, 4);
        transforms.setTransform(instance, output);
    }

    private void rotateJoint(Joint joint, float x, float y, float z, float offsetX, float offsetY) {
        if (joint == null) return;
        int instance = transforms.getInstance(joint.entity);
        if (instance == 0) return;
        Matrix.setIdentityM(rotation, 0);
        Matrix.rotateM(rotation, 0, (float) Math.toDegrees(x), 1, 0, 0);
        Matrix.rotateM(rotation, 0, (float) Math.toDegrees(y), 0, 1, 0);
        Matrix.rotateM(rotation, 0, (float) Math.toDegrees(z), 0, 0, 1);
        Matrix.multiplyMM(euler, 0, joint.rest, 0, rotation, 0);
        if (offsetX != 0 || offsetY != 0) {
            localDirection(joint.parentEntity, offsetX, offsetY, 0);
            euler[12] += vector[0];
            euler[13] += vector[1];
            euler[14] += vector[2];
        }
        transforms.setTransform(instance, euler);
    }

    private void localDirection(int parentEntity, float x, float y, float z) {
        int parent = transforms.getInstance(parentEntity);
        if (parent == 0 || !Matrix.invertM(inverse, 0, transforms.getWorldTransform(parent, world), 0)) {
            vector[0] = x;
            vector[1] = y;
            vector[2] = z;
            return;
        }
        vector[0] = inverse[0] * x + inverse[4] * y + inverse[8] * z;
        vector[1] = inverse[1] * x + inverse[5] * y + inverse[9] * z;
        vector[2] = inverse[2] * x + inverse[6] * y + inverse[10] * z;
    }

    private static boolean normalize(float[] value) {
        float size = length(value[0], value[1], value[2]);
        if (size < 1e-6f) return false;
        for (int i = 0; i < 3; i++) value[i] /= size;
        return true;
    }

    private static float length(float x, float y, float z) {
        return (float) Math.sqrt(x * x + y * y + z * z);
    }

    private static float waveAmount(float phase) {
        return smooth(0.75f, 1.48f, phase) * (1 - smooth(2.97f, 3.72f, phase));
    }

    private static float smooth(float low, float high, float value) {
        float fraction = clamp((value - low) / (high - low), 0, 1);
        return fraction * fraction * (3 - 2 * fraction);
    }

    private static float clamp(float value, float lower, float upper) {
        return Math.min(upper, Math.max(lower, value));
    }

    private static float mix(float start, float end, float ratio) {
        return start + (end - start) * ratio;
    }

    private static float sine(float radians) {
        return (float) Math.sin(radians);
    }

    // Filament can move transform components when another avatar's entities are destroyed.
    private record Joint(int entity, int parentEntity, float[] rest) {}
    private record Directed(Joint joint, float x, float y, float z) {}
    private record Arm(Directed upper, Directed lower, float side) {}

}
