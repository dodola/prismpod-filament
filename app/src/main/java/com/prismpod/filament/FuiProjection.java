package com.prismpod.filament;

import android.opengl.Matrix;

import com.google.android.filament.Camera;
import com.google.android.filament.Engine;
import com.google.android.filament.MaterialInstance;
import com.google.android.filament.RenderableManager;
import com.google.android.filament.Scene;
import com.google.android.filament.TransformManager;
import com.google.android.filament.gltfio.FilamentAsset;

/** Animates warm light on the actual booth surfaces and projects the touch anchors. */
final class FuiProjection {
    // Room half-extents after BoothRenderer applies the booth asset's scale.
    private static final float ROOM_X = 1.4525f;
    private static final float ROOM_Y = 2.92f;
    private static final float ROOM_Z = 1.58775f;
    private static final float ORBIT_X = 1.10f;
    private static final float ORBIT_Z = 1.20f;
    private static final float[] PRESET_SPACING = {-42f, 0f, 50f};

    static final class Frame {
        final float[] nodes = new float[6];
        float centerX;
        float centerY;
        float reveal;
        float orbit;
        float pulse;
    }

    private final Scene scene;
    private final TransformManager transforms;
    private final Layer orbit;
    private final Layer wall;
    private final Layer marker;
    private final Frame frame = new Frame();
    private final double[] view = new double[16];
    private final double[] projection = new double[16];
    private final float[] eye = new float[3];
    private final float[] transform = new float[16];

    private boolean enabled;
    private boolean open;
    private boolean showOrbit;
    private float unfold;
    private float orbitFade;
    private float originX = .5f;
    private float originY = .39f;
    private float nodeHeading;
    private float markerHeading = 10f;
    private float chosenHeading = 10f;
    private float pulse;
    private float glanceAge = 1f;
    private float wallX = ROOM_X, ceiling = ROOM_Y, back = -ROOM_Z, front = ROOM_Z;
    private float ringX = 1f, ringZ = 1f;

    FuiProjection(Engine engine, Scene scene, FilamentAsset asset) {
        this.scene = scene;
        transforms = engine.getTransformManager();
        RenderableManager renderables = engine.getRenderableManager();
        orbit = layer(asset, renderables, "Orbit");
        wall = layer(asset, renderables, "WallGlow");
        marker = layer(asset, renderables, "LensGlow");
    }

    void setState(boolean enabled, boolean open, boolean showOrbit) {
        if (enabled && open && !this.open) glanceAge = 0f;
        this.enabled = enabled;
        this.open = open;
        this.showOrbit = showOrbit;
        if (!enabled) {
            unfold = orbitFade = pulse = 0f;
            frame.reveal = frame.orbit = 0f;
            glanceAge = 1f;
            orbit.show(0f);
            marker.show(0f);
            wall.show(0f);
        }
    }

    void aim(float yaw, boolean tapped) {
        chosenHeading = yaw + 10f;
        if (tapped && open && showOrbit) pulse = 1f;
    }

    void position(float x, float y) {
        originX = x;
        originY = y;
    }

    void setWindowSize(float across, float scale) {
        boolean window = scale > 0;
        wallX = window ? .816f * across : ROOM_X;
        ceiling = window ? 2.665f * scale : ROOM_Y;
        back = window ? -.94f * scale : -ROOM_Z;
        front = window ? 1.18f * scale : ROOM_Z;
        ringX = window ? .69f * across : 1f;
        ringZ = window ? .72f * scale : 1f;
    }

    float glance() {
        float direction = clamp((originX - .5f) * 36f, -10f, 10f);
        return open ? direction * smooth(glanceAge / .16f) * (1f - smooth((glanceAge - .30f) / .38f)) : 0f;
    }

    Frame update(Camera camera, int width, int height, float heading, float delta, boolean reduced) {
        if (!enabled || width <= 1 || height <= 1) return null;
        boolean showing = unfold > 0f || orbitFade > 0f;
        unfold = advance(unfold, open, delta, .32f, .22f, reduced);
        orbitFade = advance(orbitFade, open && showOrbit && (reduced || unfold > .31f),
                delta, .33f, .20f, reduced);
        glanceAge = reduced ? 1f : Math.min(1f, glanceAge + delta);
        pulse = reduced ? 0f : Math.max(0f, pulse - delta / .58f);
        frame.reveal = smooth(unfold);
        frame.orbit = smooth(orbitFade);
        frame.pulse = pulse;
        if (unfold == 0f && orbitFade == 0f) {
            if (!showing) return null;
            orbit.show(0f);
            wall.show(0f);
            marker.show(0f);
            return frame;
        }
        frame.centerX = width * originX;
        frame.centerY = height * originY;
        camera.getViewMatrix(view);
        camera.getProjectionMatrix(projection);
        updateSurfaceGlow(camera, width, height);
        updateOrbit(width, height, heading, delta, reduced);
        return frame;
    }

    private void updateSurfaceGlow(Camera camera, int width, int height) {
        // Cast the projection's light onto the far interior surface of the cutaway booth.
        camera.getPosition(eye);
        double screenX = (2.0 * originX - 1.0 + projection[8]) / projection[0];
        double screenY = (1.0 - 2.0 * originY + projection[9]) / projection[5];
        double dx = view[0] * screenX + view[1] * screenY - view[2];
        double dy = view[4] * screenX + view[5] * screenY - view[6];
        double dz = view[8] * screenX + view[9] * screenY - view[10];
        double tx = farPlane(eye[0], dx, -wallX, wallX);
        double ty = farPlane(eye[1], dy, 0, ceiling);
        double tz = farPlane(eye[2], dz, back, front);
        double distance = Math.min(tx, Math.min(ty, tz));
        float x = (float) (eye[0] + dx * distance);
        float y = (float) (eye[1] + dy * distance);
        float z = (float) (eye[2] + dz * distance);
        if (!(distance > 0) || Math.abs(x) > wallX + .01f || y < -.01f || y > ceiling + .01f
                || z < back - .01f || z > front + .01f) {
            wall.show(0f);
            return;
        }
        Matrix.setIdentityM(transform, 0);
        Matrix.translateM(transform, 0, x - (tx == distance ? Math.copySign(.012f, (float) dx) : 0),
                y - (ty == distance ? Math.copySign(.012f, (float) dy) : 0),
                z - (tz == distance ? Math.copySign(.012f, (float) dz) : 0));
        if (tx == distance) Matrix.rotateM(transform, 0, dx > 0 ? -90f : 90f, 0, 1, 0);
        if (ty == distance) Matrix.rotateM(transform, 0, dy > 0 ? 90f : -90f, 1, 0, 0);
        float metersPerPixel = (float) (2 * distance / (height * projection[5]));
        float size = .42f + .58f * frame.reveal;
        Matrix.scaleM(transform, 0, width * .23f * metersPerPixel * size,
                height * .17f * metersPerPixel * size, 1f);
        wall.place(transform);
        wall.show(frame.reveal * (.32f + .12f * pulse));
    }

    private void updateOrbit(int width, int height, float heading, float delta, boolean reduced) {
        if (frame.orbit <= 0f) {
            orbit.show(0f);
            marker.show(0f);
            markerHeading = chosenHeading;
            nodeHeading = heading;
            return;
        }
        float scale = .94f + .06f * frame.orbit;
        Matrix.setIdentityM(transform, 0);
        Matrix.scaleM(transform, 0, scale * ringX, 1f, scale * ringZ);
        orbit.place(transform);
        orbit.show(frame.orbit * .84f);

        float response = reduced ? 1f : 1f - (float) Math.exp(-9f * delta);
        markerHeading += wrap(chosenHeading - markerHeading) * response;
        double angle = Math.toRadians(markerHeading);
        Matrix.setIdentityM(transform, 0);
        Matrix.translateM(transform, 0, ORBIT_X * scale * ringX * (float) Math.sin(angle), 0f,
                ORBIT_Z * scale * ringZ * (float) Math.cos(angle));
        Matrix.scaleM(transform, 0, 1f + .38f * pulse, 1f, 1f + .38f * pulse);
        marker.place(transform);
        marker.show(frame.orbit * (.36f + pulse * .59f));

        nodeHeading += wrap(heading - nodeHeading) * response;
        float nearArc = heading - clamp(wrap(heading - nodeHeading), -15f, 15f);
        for (int i = 0; i < PRESET_SPACING.length; i++) {
            double node = Math.toRadians(nearArc + PRESET_SPACING[i]);
            project(ORBIT_X * scale * ringX * (float) Math.sin(node), .018f,
                    ORBIT_Z * scale * ringZ * (float) Math.cos(node), width, height, frame.nodes, i * 2);
        }
    }

    private void project(float x, float y, float z, int width, int height, float[] output, int at) {
        double vx = view[0] * x + view[4] * y + view[8] * z + view[12];
        double vy = view[1] * x + view[5] * y + view[9] * z + view[13];
        double depth = Math.max(.08, -(view[2] * x + view[6] * y + view[10] * z + view[14]));
        output[at] = (float) ((1 + projection[0] * vx / depth - projection[8]) * width * .5);
        output[at + 1] = (float) ((1 - projection[5] * vy / depth + projection[9]) * height * .5);
    }

    private static double farPlane(double origin, double direction, float min, float max) {
        if (Math.abs(direction) < .00001) return Double.POSITIVE_INFINITY;
        return ((direction > 0 ? max : min) - origin) / direction;
    }

    private Layer layer(FilamentAsset asset, RenderableManager renderables, String name) {
        int entity = asset == null ? 0 : asset.getFirstEntityByName(name);
        int instance = renderables.getInstance(entity);
        return new Layer(entity, instance == 0 ? null : renderables.getMaterialInstanceAt(instance, 0));
    }

    private final class Layer {
        final int entity;
        final int instance;
        final MaterialInstance material;
        float opacity;

        Layer(int entity, MaterialInstance material) {
            this.entity = entity;
            instance = transforms.getInstance(entity);
            this.material = material;
        }

        void place(float[] matrix) {
            if (instance != 0) transforms.setTransform(instance, matrix);
        }

        void show(float alpha) {
            if (material == null) return;
            if (alpha < .005f) alpha = 0f;
            if (opacity == alpha) return;
            if (opacity == 0f) scene.addEntity(entity);
            else if (alpha == 0f) scene.removeEntity(entity);
            material.setParameter("baseColorFactor", 1f, 1f, 1f, alpha);
            opacity = alpha;
        }
    }

    static float smooth(float value) {
        float t = clamp(value, 0f, 1f);
        return t * t * (3f - 2f * t);
    }

    private static float advance(float value, boolean on, float delta, float enter, float exit,
                                 boolean reduced) {
        if (reduced) return on ? 1f : 0f;
        return clamp(value + (on ? delta / enter : -delta / exit), 0f, 1f);
    }

    private static float wrap(float degrees) {
        return (degrees % 360f + 540f) % 360f - 180f;
    }

    private static float clamp(float value, float min, float max) {
        return Math.max(min, Math.min(max, value));
    }
}
