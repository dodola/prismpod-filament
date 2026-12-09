package com.prismpod.filament;

import android.opengl.Matrix;
import android.util.Base64;
import com.google.android.filament.TransformManager;
import com.google.android.filament.gltfio.FilamentAsset;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Projects weighted boot vertices onto the floor using the current render skeleton. */
final class SoleSurface {
    private final int thigh;
    private final int[] bones;
    private final float[] vertices;
    private final float[][] frames;
    private final float[] plane;
    private final float[] previousPlane;
    private final float[] thighWorld = new float[16];
    private final float[] inverse = new float[16];
    private final float[] originalLeg = new float[16];
    private final float[] raisedLeg = new float[16];
    private int lowest;
    private float minimum;
    private boolean raised;

    private SoleSurface(int thigh, int[] bones, float[] vertices) {
        this.thigh = thigh;
        this.bones = bones;
        this.vertices = vertices;
        frames = new float[bones.length][16];
        plane = new float[bones.length * 4];
        previousPlane = new float[plane.length];
        Arrays.fill(previousPlane, Float.NaN);
    }

    static SoleSurface fitted(FilamentAsset avatar, int thigh, JSONObject data) throws JSONException {
        JSONArray nodes = data.getJSONArray("nodes");
        if (nodes.length() == 0 || nodes.length() > 8) throw new JSONException("Sole joints");
        int[] bones = new int[nodes.length()];
        for (int i = 0; i < bones.length; i++) {
            bones[i] = avatar.getFirstEntityByName(VrmAsset.nodeName(nodes.getInt(i)));
            if (bones[i] == 0) throw new JSONException("Missing sole joint");
        }
        byte[] bytes = Base64.decode(data.getString("vertices"), Base64.DEFAULT);
        if (bytes.length == 0 || bytes.length % (16 * bones.length) != 0) throw new JSONException("Sole vertices");
        float[] vertices = new float[bytes.length / Float.BYTES];
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(vertices);
        return new SoleSurface(thigh, bones, vertices);
    }

    static SoleSurface estimated(int thigh, int ankle, float[] heel, float[] toe, float[] breadth) {
        float[] vertices = new float[16];
        for (int i = 0; i < 4; i++) {
            float[] end = i < 2 ? heel : toe;
            float edge = (i % 2 == 0) ? -.34f : .34f;
            for (int k = 0; k < 3; k++) vertices[4*i+k] = end[k] + edge * breadth[k];
            vertices[4*i+3] = 1f;
        }
        return new SoleSurface(thigh, new int[]{ankle}, vertices);
    }

    void restoreLeg(TransformManager transforms) {
        if (!raised) return;
        int joint = transforms.getInstance(thigh);
        if (joint != 0) transforms.setTransform(joint, originalLeg);
        raised = false;
    }

    float sample(TransformManager transforms) {
        for (int i = 0; i < bones.length; i++) {
            int joint = transforms.getInstance(bones[i]);
            if (joint == 0) return Float.POSITIVE_INFINITY;
            float[] frame = transforms.getWorldTransform(joint, frames[i]);
            for (int k = 0; k < 4; k++) plane[4*i+k] = frame[4*k+1];
        }
        if (Arrays.equals(plane, previousPlane)) return minimum;
        System.arraycopy(plane, 0, previousPlane, 0, plane.length);
        minimum = Float.POSITIVE_INFINITY;
        for (int row = 0; row < vertices.length; row += plane.length) {
            float y = height(row);
            if (y < minimum) {
                minimum = y;
                lowest = row;
            }
        }
        return minimum;
    }

    private float height(int row) {
        float y = 0f;
        for (int k = 0; k < plane.length; k += 4) {
            y += vertices[row+k] * plane[k] + vertices[row+k+1] * plane[k+1]
                    + vertices[row+k+2] * plane[k+2] + vertices[row+k+3] * plane[k+3];
        }
        return y;
    }

    private float component(int row, int axis) {
        float p = 0f;
        for (float[] frame : frames) {
            p += vertices[row] * frame[axis] + vertices[row+1] * frame[axis+4]
                    + vertices[row+2] * frame[axis+8] + vertices[row+3] * frame[axis+12];
            row += 4;
        }
        return p;
    }

    /** Rotate a reclining leg about the hip so the supporting hand and pelvis stay in place. */
    float raiseLeg(TransformManager transforms, float floor, float blend) {
        if (thigh == 0 || blend <= 0f || !(minimum < floor - .00004f)) return minimum;
        int joint = transforms.getInstance(thigh);
        if (joint == 0) return minimum;
        transforms.getWorldTransform(joint, thighWorld);
        float dx = component(lowest, 0) - thighWorld[12], dz = component(lowest, 2) - thighWorld[14];
        float distance = (float) Math.hypot(dx, dz);
        if (distance < .06f || !Matrix.invertM(inverse, 0, thighWorld, 0)) return minimum;
        dx /= distance;
        dz /= distance;
        double angle = 0;
        for (int row = 0; row < vertices.length; row += plane.length) {
            float y = height(row);
            if (y >= floor) continue;
            double reach = dx * (component(row, 0) - thighWorld[12]) + dz * (component(row, 2) - thighWorld[14]);
            if (reach <= .01) continue;
            double belowHip = y - thighWorld[13];
            double radius = Math.hypot(reach, belowHip);
            double target = Math.max(-1.0, Math.min(1.0, (floor - thighWorld[13]) / radius));
            angle = Math.max(angle, Math.asin(target) - Math.atan2(belowHip, reach));
        }
        float degrees = (float) Math.min(22.0, Math.toDegrees(angle)) * blend;
        if (degrees <= .001f) return minimum;
        // Conjugate the world rotation into the original local joint frame.
        Matrix.setRotateM(raisedLeg, 0, degrees, -dz, 0f, dx);
        float x = thighWorld[12], y = thighWorld[13], z = thighWorld[14];
        thighWorld[12] = thighWorld[13] = thighWorld[14] = 0f;
        Matrix.multiplyMM(originalLeg, 0, raisedLeg, 0, thighWorld, 0);
        originalLeg[12] = x; originalLeg[13] = y; originalLeg[14] = z;
        Matrix.multiplyMM(thighWorld, 0, inverse, 0, originalLeg, 0);
        transforms.getTransform(joint, originalLeg);
        Matrix.multiplyMM(raisedLeg, 0, originalLeg, 0, thighWorld, 0);
        transforms.setTransform(joint, raisedLeg);
        raised = true;
        return sample(transforms);
    }
}
