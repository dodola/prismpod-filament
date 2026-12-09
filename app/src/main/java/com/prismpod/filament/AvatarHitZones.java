package com.prismpod.filament;

import com.google.android.filament.Camera;
import com.google.android.filament.TransformManager;
import com.google.android.filament.gltfio.FilamentAsset;

import java.util.Map;

/** Projects the animated humanoid into the same viewport used for the visible character. */
final class AvatarHitZones {
    private final TransformManager transforms;
    private final int headEntity;
    private final int torsoEntity;
    private final int hipsEntity;
    private final float height;
    private final float[] bone = new float[16];
    private final double[] view = new double[16];
    private final double[] projection = new double[16];

    AvatarHitZones(TransformManager transforms, FilamentAsset avatar,
                   Map<String, String> humanoid, float height) {
        this.transforms = transforms;
        this.height = height;
        headEntity = boneEntity(avatar, humanoid.get("head"));
        int chest = boneEntity(avatar, humanoid.get("chest"));
        torsoEntity = chest != 0 ? chest : boneEntity(avatar, humanoid.get("spine"));
        hipsEntity = boneEntity(avatar, humanoid.get("hips"));
    }

    StandingIdle.Role hit(Camera camera, int width, int height, float x, float y) {
        camera.getViewMatrix(view);
        camera.getProjectionMatrix(projection);
        Point face = project(headEntity, this.height * .075f, width, height);
        if (face != null && within(x, y, face, face, .096f)) return StandingIdle.Role.HEAD;
        Point top = project(torsoEntity, this.height * .065f, width, height);
        Point bottom = project(hipsEntity, -this.height * .13f, width, height);
        if (top != null && bottom != null && within(x, y, top, bottom, .109f)) {
            return StandingIdle.Role.BODY;
        }
        return null;
    }

    private static int boneEntity(FilamentAsset avatar, String name) {
        return name == null ? 0 : avatar.getFirstEntityByName(name);
    }

    private Point project(int entity, float verticalOffset, int width, int height) {
        int instance = transforms.getInstance(entity);
        if (instance == 0) return null;
        transforms.getWorldTransform(instance, bone);
        double x = bone[12];
        double y = bone[13] + verticalOffset;
        double z = bone[14];
        double viewX = view[0] * x + view[4] * y + view[8] * z + view[12];
        double viewY = view[1] * x + view[5] * y + view[9] * z + view[13];
        double viewZ = view[2] * x + view[6] * y + view[10] * z + view[14];
        double w = projection[3] * viewX + projection[7] * viewY + projection[11] * viewZ + projection[15];
        if (!Double.isFinite(w) || w <= 0) return null;
        double clipX = projection[0] * viewX + projection[4] * viewY + projection[8] * viewZ + projection[12];
        double clipY = projection[1] * viewX + projection[5] * viewY + projection[9] * viewZ + projection[13];
        float pixelX = (float) ((1.0 + clipX / w) * width / 2.0);
        float pixelY = (float) ((1.0 - clipY / w) * height / 2.0);
        float pixelsPerHeight = (float) (this.height * Math.abs(projection[5]) * height / (2.0 * w));
        return new Point(pixelX, pixelY, pixelsPerHeight);
    }

    private static boolean within(float x, float y, Point from, Point to, float radiusFraction) {
        float dx = to.x - from.x;
        float dy = to.y - from.y;
        float lengthSquared = dx * dx + dy * dy;
        float along = lengthSquared == 0f ? 0f :
                Math.max(0f, Math.min(1f, ((x - from.x) * dx + (y - from.y) * dy) / lengthSquared));
        float ax = x - (from.x + along * dx);
        float ay = y - (from.y + along * dy);
        float radius = radiusFraction * (from.pixelsPerHeight
                + along * (to.pixelsPerHeight - from.pixelsPerHeight));
        return ax * ax + ay * ay <= radius * radius;
    }

    private record Point(float x, float y, float pixelsPerHeight) {}
}
