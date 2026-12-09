package com.prismpod.filament;

import android.os.Handler;
import android.os.Looper;

import com.google.android.filament.Engine;
import com.google.android.filament.Material;
import com.google.android.filament.MaterialInstance;
import com.google.android.filament.RenderableManager;
import com.google.android.filament.Texture;
import com.google.android.filament.TextureSampler;
import com.google.android.filament.TransformManager;
import com.google.android.filament.gltfio.FilamentAsset;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Soft directional shadows from the animated rig, composited with baked room lighting. */
final class BoothShadows {
    private static final int SIZE = 128;
    private static final float EXTENT = 2.05f;
    private static final float AIM_HEIGHT = 1.15f;
    private static final float HEIGHT_RANGE = 4f;
    private static final float CONTACT_REACH = .18f;
    private static final long UPDATE_NANOS = 48_000_000L;
    private static final long SETTLED_NANOS = 105_000_000L;

    private final Engine engine;
    private final TransformManager transforms;
    private final Texture mask;
    private final FloorShadow floor;
    private final Material material;
    private final MaterialInstance instance;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ByteBuffer[] uploads = new ByteBuffer[3];
    private final boolean[] uploading = new boolean[uploads.length];
    // RGBA stores coverage, inverse blocker height, blocker height and top-down floor occlusion.
    private final byte[] coverage = new byte[SIZE * SIZE * 4];
    private final byte[] uploadedCoverage = new byte[coverage.length];
    private final float[] matrix = new float[16];
    private final float rightX, rightZ, upX, upY, upZ, keyY;
    private Anchor[] anchors = new Anchor[0];
    private Segment[] segments = new Segment[0];
    private final AmbientVolume[] ambientVolumes = new AmbientVolume[4];
    private final float[] ambientData = new float[16];
    private final float[] lastAmbientData = new float[16];
    private long lastUpdate;
    private boolean ready;
    private int firstX, firstY, lastX, lastY;
    private int projectionUploads;

    BoothShadows(Engine engine, ByteBuffer shader, float[] key, ByteBuffer lighting) {
        this.engine = engine;
        transforms = engine.getTransformManager();
        material = new Material.Builder().payload(shader, shader.remaining()).build(engine);
        instance = material.createInstance();

        float horizontal = (float) Math.hypot(key[0], key[2]);
        rightX = key[2] / horizontal;
        rightZ = -key[0] / horizontal;
        upX = key[1] * rightZ;
        upY = horizontal;
        upZ = -key[1] * rightX;
        keyY = key[1];
        float scale = .5f / EXTENT;
        instance.setParameter("projectionU", rightX * scale, 0, rightZ * scale, .5f);
        instance.setParameter("projectionV", upX * scale, upY * scale, upZ * scale,
                .5f - AIM_HEIGHT * upY * scale);
        instance.setParameter("orbitRoom", 1f);
        instance.setParameter("floorReady", 0f);
        instance.setParameter("heightRange", HEIGHT_RANGE);
        instance.setParameter("strength", 0f);
        instance.setParameter("ambientVolumes", MaterialInstance.FloatElement.FLOAT4, ambientData, 0, 4);

        mask = new Texture.Builder().width(SIZE).height(SIZE).levels(4)
                .sampler(Texture.Sampler.SAMPLER_2D).format(Texture.InternalFormat.RGBA8)
                .usage(Texture.Usage.UPLOADABLE | Texture.Usage.SAMPLEABLE | Texture.Usage.GEN_MIPMAPPABLE)
                .build(engine);
        instance.setParameter("silhouette", mask, new TextureSampler(
                TextureSampler.MinFilter.LINEAR_MIPMAP_LINEAR, TextureSampler.MagFilter.LINEAR,
                TextureSampler.WrapMode.CLAMP_TO_EDGE));
        floor = FloorShadow.create(engine, instance, lighting);
        if (floor == null) instance.setParameter("floorLight", mask, new TextureSampler(
                TextureSampler.MinFilter.LINEAR, TextureSampler.MagFilter.LINEAR, TextureSampler.WrapMode.CLAMP_TO_EDGE));
        for (int i = 0; i < uploads.length; i++) uploads[i] = ByteBuffer.allocateDirect(coverage.length);

    }

    void setOrbitRoom(boolean orbit) {
        instance.setParameter("orbitRoom", orbit ? 1f : 0f);
        if (floor != null) floor.setWindow(!orbit);
    }

    void resizeFloor(float across, float size) { if (floor != null) floor.resize(across, size); }
    int takeFloorJobs() { return floor == null ? 0 : floor.takeJobs(); }
    float floorSolveMillis() { return floor == null ? 0f : floor.lastSolveMillis(); }

    void attach(FilamentAsset room) {
        if (room == null) return;
        RenderableManager renderables = engine.getRenderableManager();
        for (int surface : room.getRenderableEntities()) {
            renderables.setMaterialInstanceAt(renderables.getInstance(surface), 0, instance);
        }
    }

    void bind(FilamentAsset avatar, VrmAsset.Prepared metadata, float height, ByteBuffer caster) {
        if (floor != null) floor.bind(avatar, caster);
        Map<String, Anchor> points = new LinkedHashMap<>();
        List<Segment> shape = new ArrayList<>();
        Map<String, String> humanoid = metadata.humanoid();
        String chest = humanoid.get(humanoid.containsKey("upperChest") ? "upperChest" : "chest");
        String hips = humanoid.get("hips");
        String head = humanoid.get("head");
        add(avatar, points, shape, hips, chest, height * .090f, 0f, true);
        add(avatar, points, shape, head, head, height * .072f, height * .067f, true);
        add(avatar, points, shape, humanoid.get("neck"), head, height * .053f, height * .034f, true);
        add(avatar, points, shape, humanoid.get("leftUpperArm"), humanoid.get("rightUpperArm"),
                height * .051f, 0f, true);
        add(avatar, points, shape, humanoid.get("leftUpperLeg"), humanoid.get("rightUpperLeg"),
                height * .073f, 0f, true);
        for (String side : new String[]{"left", "right"}) {
            addLimb(avatar, humanoid, points, shape, side, "UpperArm", "LowerArm", height * .030f);
            addLimb(avatar, humanoid, points, shape, side, "LowerArm", "Hand", height * .027f);
            addLimb(avatar, humanoid, points, shape, side, "Hand", "MiddleProximal", height * .026f);
            addLimb(avatar, humanoid, points, shape, side, "MiddleProximal", "MiddleDistal", height * .014f);
            addLimb(avatar, humanoid, points, shape, side, "UpperLeg", "LowerLeg", height * .052f);
            addLimb(avatar, humanoid, points, shape, side, "LowerLeg", "Foot", height * .036f);
            addLimb(avatar, humanoid, points, shape, side, "Foot", "Toes", height * .040f);
        }
        List<VrmClothData.Chain> hair = new ArrayList<>();
        int skirts = 0;
        for (VrmClothData.Chain chain : metadata.cloth()) {
            if (chain.part() == VrmClothData.Part.HAIR && chain.joints().size() >= 3) hair.add(chain);
            if (chain.part() == VrmClothData.Part.SKIRT && skirts < 12) {
                addChain(avatar, points, shape, chain, height * .035f);
                skirts++;
            }
        }
        hair.sort(Comparator.<VrmClothData.Chain>comparingInt(chain -> chain.joints().size()).reversed());
        for (int i = 0; i < Math.min(6, hair.size()); i++) {
            VrmClothData.Chain chain = hair.get(i);
            addChain(avatar, points, shape, chain, height * (chain.joints().size() >= 8 ? .043f : .027f));
        }
        ambientVolumes[0] = new AmbientVolume(points.get(head), points.get(head), height*.145f, height*.042f);
        ambientVolumes[1] = new AmbientVolume(points.get(hips), points.get(chest), height*.160f, 0f);
        ambientVolumes[2] = new AmbientVolume(points.get(humanoid.get("leftLowerLeg")),
                points.get(humanoid.get("rightLowerLeg")), height*.130f, 0f);
        ambientVolumes[3] = null;
        if (hair.size() >= 2) {
            Anchor a = middleHairAnchor(avatar, points, hair.get(0));
            Anchor b = middleHairAnchor(avatar, points, hair.get(1));
            ambientVolumes[3] = new AmbientVolume(a, b, height*.105f, 0f);
        }
        anchors = points.values().toArray(new Anchor[0]);
        segments = shape.toArray(new Segment[0]);
        if (segments.length == 0) {
            Anchor root = anchor(avatar.getRoot());
            if (root.entity != 0) {
                anchors = new Anchor[]{root};
                segments = new Segment[]{new Segment(root, root, height * .14f, height * .35f, false)};
            }
        }
        lastUpdate = 0;
    }

    private void addLimb(FilamentAsset avatar, Map<String, String> humanoid, Map<String, Anchor> points,
                         List<Segment> shape, String side, String start, String end, float radius) {
        add(avatar, points, shape, humanoid.get(side + start), humanoid.get(side + end), radius,
                0f, !start.equals("Foot")); // Separate sole patches handle heel and toe support.
    }

    private void addChain(FilamentAsset avatar, Map<String, Anchor> points, List<Segment> shape,
                          VrmClothData.Chain chain, float radius) {
        List<VrmClothData.Joint> joints = chain.joints();
        int step = Math.max(1, joints.size() / 5);
        for (int i = 0; i + 1 < joints.size(); i += step) {
            int end = Math.min(joints.size() - 1, i + step);
            add(avatar, points, shape, joints.get(i).node(), joints.get(end).node(), radius, 0f, true);
        }
    }

    private void add(FilamentAsset avatar, Map<String, Anchor> points, List<Segment> shape,
                     String first, String last, float radius, float lift, boolean groundContact) {
        if (first == null || last == null) return;
        Anchor start = points.computeIfAbsent(first,
                name -> anchor(avatar.getFirstEntityByName(name)));
        Anchor end = points.computeIfAbsent(last,
                name -> anchor(avatar.getFirstEntityByName(name)));
        if (start.entity != 0 && end.entity != 0) shape.add(new Segment(start, end, radius, lift, groundContact));
    }

    private Anchor anchor(int entity) {
        return new Anchor(transforms.getInstance(entity) != 0 ? entity : 0);
    }

    private Anchor middleHairAnchor(FilamentAsset avatar, Map<String, Anchor> points, VrmClothData.Chain chain) {
        List<VrmClothData.Joint> joints = chain.joints();
        String node = joints.get(joints.size()/2).node();
        return points.computeIfAbsent(node, name -> anchor(avatar.getFirstEntityByName(name)));
    }

    private void updateAmbientVolumes() {
        for (int i = 0; i < ambientVolumes.length; i++) {
            AmbientVolume volume = ambientVolumes[i];
            int at = i*4;
            if (volume == null || volume.a == null || volume.b == null || !volume.a.positioned || !volume.b.positioned) {
                ambientData[at+3] = 0f;
                continue;
            }
            ambientData[at] = (volume.a.x + volume.b.x)*.5f;
            ambientData[at+1] = (volume.a.height + volume.b.height)*.5f + volume.lift;
            ambientData[at+2] = (volume.a.z + volume.b.z)*.5f;
            ambientData[at+3] = volume.radius * volume.radius;
        }
        for (int i = 0; i < ambientData.length; i++) {
            if (Math.abs(ambientData[i] - lastAmbientData[i]) <= .001f) continue;
            instance.setParameter("ambientVolumes", MaterialInstance.FloatElement.FLOAT4, ambientData, 0, 4);
            System.arraycopy(ambientData, 0, lastAmbientData, 0, ambientData.length);
            return;
        }
    }

    void setAmbientOcclusion(boolean enabled) {
        instance.setParameter("groundOcclusion", enabled ? .18f : 0f);
    }

    void project(long now, boolean settled, boolean dancing) {
        if (floor != null) floor.update(now, settled, dancing);
        long interval = settled ? SETTLED_NANOS : UPDATE_NANOS;
        if (lastUpdate != 0 && now - lastUpdate < interval) return;
        Arrays.fill(coverage, (byte) 0);
        firstX = firstY = SIZE;
        lastX = lastY = -1;
        float pixelsPerUnit = SIZE * .5f / EXTENT;
        float center = (SIZE - 1) * .5f;
        for (Anchor anchor : anchors) {
            // Filament can compact the transform list when replacing another asset.
            int transform = transforms.getInstance(anchor.entity);
            anchor.positioned = transform != 0;
            if (!anchor.positioned) continue;
            transforms.getWorldTransform(transform, matrix);
            float worldX = matrix[12], worldY = matrix[13] - AIM_HEIGHT, worldZ = matrix[14];
            anchor.positioned = Float.isFinite(worldX) && Float.isFinite(worldY) && Float.isFinite(worldZ);
            if (!anchor.positioned) continue;
            anchor.u = center + (rightX * worldX + rightZ * worldZ) * pixelsPerUnit;
            anchor.v = center + (upX * worldX + upY * worldY + upZ * worldZ) * pixelsPerUnit;
            anchor.height = matrix[13];
            anchor.x = worldX;
            anchor.z = worldZ;
        }
        updateAmbientVolumes();
        for (Segment capsule : segments) {
            if (!capsule.start.positioned || !capsule.end.positioned) continue;
            float lift = capsule.lift * upY * pixelsPerUnit;
            float radius = capsule.radius * pixelsPerUnit;
            float lowA = capsule.start.height + capsule.lift - capsule.radius * .74f;
            float lowB = capsule.end.height + capsule.lift - capsule.radius * .74f;
            rasterize(capsule.start.u, capsule.start.v + lift, capsule.end.u, capsule.end.v + lift,
                    radius, lowA, lowB, false);
            if (capsule.groundContact && Math.min(lowA, lowB) < CONTACT_REACH) {
                // Project local occlusion vertically under the rig, independently of the key light.
                rasterize(capsule.start.u, capsule.start.v - capsule.start.height * upY * pixelsPerUnit,
                        capsule.end.u, capsule.end.v - capsule.end.height * upY * pixelsPerUnit,
                        radius, lowA, lowB, true);
            }
        }

        if (ready && Arrays.equals(coverage, uploadedCoverage)) {
            lastUpdate = now;
            return;
        }
        int slot = 0;
        while (slot < uploads.length && uploading[slot]) slot++;
        if (slot == uploads.length) return;
        lastUpdate = now;

        ByteBuffer destination = uploads[slot];
        destination.clear();
        destination.put(coverage).flip();
        uploading[slot] = true;
        int buffer = slot;
        Texture.PixelBufferDescriptor pixels = new Texture.PixelBufferDescriptor(destination,
                Texture.Format.RGBA, Texture.Type.UBYTE, 1);
        pixels.setCallback(main, () -> uploading[buffer] = false);
        mask.setImage(engine, 0, pixels);
        mask.generateMipmaps(engine);
        System.arraycopy(coverage, 0, uploadedCoverage, 0, coverage.length);
        projectionUploads++;
        // Keep the bilinear footprint of the largest mip inside the sampled region.
        int guard = 12;
        instance.setParameter("shadowBounds", Math.max(.5f, firstX - guard) / SIZE,
                Math.max(.5f, firstY - guard) / SIZE, Math.min(SIZE - .5f, lastX + guard + 1) / SIZE,
                Math.min(SIZE - .5f, lastY + guard + 1) / SIZE);
        if (!ready) {
            instance.setParameter("strength", .9f);
            ready = true;
        }
    }

    int takeProjectionUploads() {
        int count = projectionUploads;
        projectionUploads = 0;
        return count;
    }

    private void rasterize(float ax, float ay, float bx, float by, float radius,
                           float heightA, float heightB, boolean ground) {
        float outer = radius + (ground ? 1.65f : .95f);
        int minX = Math.max(0, (int) (Math.min(ax, bx) - outer));
        int minY = Math.max(0, (int) (Math.min(ay, by) - outer));
        int maxX = Math.min(SIZE - 1, (int) Math.ceil(Math.max(ax, bx) + outer));
        int maxY = Math.min(SIZE - 1, (int) Math.ceil(Math.max(ay, by) + outer));
        if (minX > maxX || minY > maxY) return;
        firstX = Math.min(firstX, minX);
        firstY = Math.min(firstY, minY);
        lastX = Math.max(lastX, maxX);
        lastY = Math.max(lastY, maxY);
        float stretchY = ground ? 1f / keyY : 1f;
        float dx = bx - ax, dy = (by - ay) * stretchY;
        float inverse = 1f / Math.max(.0001f, dx * dx + dy * dy);
        float outerSquared = outer * outer, solid = radius * radius * (ground ? .28f : 1f);
        float feather = 255f / (outerSquared - solid);
        for (int y = minY; y <= maxY; y++) {
            for (int x = minX; x <= maxX; x++) {
                float rx = x - ax, ry = (y - ay) * stretchY;
                float time = Math.max(0f, Math.min(1f, (rx * dx + ry * dy) * inverse));
                rx -= time * dx;
                ry -= time * dy;
                float distance = rx * rx + ry * ry;
                if (distance >= outerSquared) continue;
                int at = (y * SIZE + x) * 4;
                int alpha = distance <= solid ? 255 : (int) ((outerSquared - distance) * feather);
                float height = Math.max(0f, heightA + time * (heightB - heightA));
                if (ground) {
                    float proximity = Math.max(0f, 1f - height / CONTACT_REACH);
                    keepMax(at + 3, (int) (alpha * proximity * proximity));
                } else {
                    int high = Math.round(alpha * Math.min(1f, height / HEIGHT_RANGE));
                    keepMax(at, alpha);
                    keepMax(at + 1, alpha - high);
                    keepMax(at + 2, high);
                }
            }
        }
    }

    private void keepMax(int index, int value) {
        if (value > (coverage[index] & 255)) coverage[index] = (byte) value;
    }

    void destroy() {
        engine.destroyMaterialInstance(instance);
        engine.destroyMaterial(material);
        if (floor != null) floor.destroy();
        engine.destroyTexture(mask);
    }

    private static final class Anchor {
        final int entity;
        boolean positioned;
        float u, v, x, z, height;
        Anchor(int entity) { this.entity = entity; }
    }

    private record Segment(Anchor start, Anchor end, float radius, float lift, boolean groundContact) {}
    private record AmbientVolume(Anchor a, Anchor b, float radius, float lift) {}
}

