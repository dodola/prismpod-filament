package com.prismpod.filament;

import android.opengl.Matrix;

import com.google.android.filament.TransformManager;
import com.google.android.filament.gltfio.FilamentAsset;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.prismpod.filament.ClothDynamics.clamp;
import static com.prismpod.filament.ClothDynamics.dot;
import static com.prismpod.filament.ClothDynamics.magnitude;

/** Runs the cloth constraints after the body poses and writes the existing skinning rig once. */
final class AvatarCloth {
    private static final int MAX_BONES = 192;
    private static final int MAX_STEPS = 3;
    private static final VrmClothData.Vector ZERO = new VrmClothData.Vector(0, 0, 0);
    private final TransformManager transforms;
    private final Bone[] bones;
    private final Anchor[] anchors;
    private final Contact[] contacts;
    private final FloorGuide floorGuide;
    private final float[] target = new float[3];
    private float carriedTime;
    private boolean applied;

    AvatarCloth(TransformManager transforms, FilamentAsset asset, Map<String, String> humanoid,
                List<VrmClothData.Chain> chains, float figureHeight) {
        this.transforms = transforms;
        Map<Integer, Bone> ordered = new LinkedHashMap<>();
        Map<Integer, Anchor> sourceAnchors = new LinkedHashMap<>();
        Map<VrmClothData.Collider, Contact> authored = new LinkedHashMap<>();
        Set<String> human = new HashSet<>(humanoid.values());
        List<Contact> legs = new ArrayList<>();
        addBodyContact(legs, asset, sourceAnchors, humanoid,
                "leftUpperLeg", "leftLowerLeg", figureHeight * .043f);
        addBodyContact(legs, asset, sourceAnchors, humanoid,
                "rightUpperLeg", "rightLowerLeg", figureHeight * .043f);
        List<Contact> back = new ArrayList<>();
        String upper = humanoid.containsKey("upperChest") ? "upperChest" : "neck";
        addBodyContact(back, asset, sourceAnchors, humanoid,
                "hips", upper, figureHeight * .071f);
        List<Contact> longHairContacts = new ArrayList<>();
        List<Contact> skirtContacts = new ArrayList<>();
        FloorGuide guide = null;

        for (VrmClothData.Chain chain : chains) {
            List<VrmClothData.Joint> path = chain.joints();
            boolean longHair = chain.part() == VrmClothData.Part.HAIR && path.size() >= 8;
            boolean skirt = chain.part() == VrmClothData.Part.SKIRT;
            List<Contact> binding = new ArrayList<>();
            for (VrmClothData.Collider collider : chain.colliders()) {
                Contact contact = authored.get(collider);
                if (contact == null) {
                    Anchor attachment = anchor(sourceAnchors, asset.getFirstEntityByName(collider.node()));
                    if (attachment == null) continue;
                    contact = new Contact(attachment, attachment, collider.offset(), collider.tail(),
                            collider.radius(), true);
                    authored.put(collider, contact);
                }
                binding.add(contact);
            }
            boolean inferredLongHair = longHair && binding.isEmpty();
            if (binding.isEmpty()) {
                if (chain.part() == VrmClothData.Part.HAIR) binding.addAll(back);
                if (inferredLongHair) {
                    if (longHairContacts.isEmpty()) {
                        addLongHairContacts(longHairContacts, asset, sourceAnchors, humanoid, figureHeight);
                    }
                    if (guide == null) guide = createFloorGuide(asset, sourceAnchors, humanoid, figureHeight);
                    binding.addAll(longHairContacts);
                    binding.addAll(legs);
                }
            }
            if (skirt) {
                if (skirtContacts.isEmpty()) {
                    addSkirtContacts(skirtContacts, asset, sourceAnchors, humanoid, figureHeight);
                }
                for (Contact leg : legs) {
                    if (!coversThigh(binding, leg)) binding.add(leg);
                }
                binding.addAll(skirtContacts);
                for (Contact contact : binding) contact.moving = true;
            }
            ClothDynamics.Capsule[] shapes = binding.stream().map(contact -> contact.shape)
                    .toArray(ClothDynamics.Capsule[]::new);
            int count = path.size() - (chain.extendTip() ? 0 : 1);
            float side = inferredLongHair && guide != null ? bindingSide(asset, path.get(0).node(), guide) : 0f;
            for (int index = 0; index < count && ordered.size() < MAX_BONES; index++) {
                VrmClothData.Joint joint = path.get(index);
                if (human.contains(joint.node())) continue;
                int entity = asset.getFirstEntityByName(joint.node());
                int instance = transforms.getInstance(entity);
                if (instance == 0 || ordered.containsKey(entity)) continue;
                int parent = transforms.getParent(instance);
                int next = index + 1 < path.size() ? asset.getFirstEntityByName(path.get(index + 1).node()) : 0;
                float[] rest = transforms.getTransform(instance, new float[16]);
                float[] axis = tailAxis(instance, next, rest, figureHeight);
                if (axis == null) continue;
                float rx = transformDirection(rest, 0, axis[0], axis[1], axis[2]);
                float ry = transformDirection(rest, 1, axis[0], axis[1], axis[2]);
                float rz = transformDirection(rest, 2, axis[0], axis[1], axis[2]);
                if (magnitude(rx, ry, rz) < .0001f) continue;
                VrmClothData.Tuning setting = joint.tuning();
                float stiffness = switch (chain.part()) {
                    case HAIR -> longHair ? 45f : 78f;
                    case SKIRT -> index == 0 ? 156f : 110f;
                    case ACCESSORY -> 86f;
                };
                float gravity = switch (chain.part()) {
                    case HAIR -> longHair ? 3.8f : 1.9f;
                    case SKIRT -> 2.2f;
                    case ACCESSORY -> 0f;
                };
                float cosine = switch (chain.part()) {
                    case HAIR -> index == 0 ? .76f : (longHair ? .89f : .84f);
                    case SKIRT -> index == 0 ? .64f : .76f;
                    case ACCESSORY -> .81f;
                };
                float retention = .965f - clamp(setting.drag(), 0, 1) * .41f;
                if (inferredLongHair || skirt) retention = Math.min(.80f, retention);
                VrmClothData.Vector force = setting.gravity();
                ClothDynamics.Link link = new ClothDynamics.Link(stiffness + 25f * clamp(setting.stiffness(), 0, 4),
                        retention, clamp(force.x() * 9f, -18, 18), clamp(force.y() * 9f - gravity, -18, 18),
                        clamp(force.z() * 9f, -18, 18), cosine, shapes, inferredLongHair || skirt);
                float radius = clamp(setting.radius(), 0f, .09f);
                float width = Math.min(1f, index / (count * .66f));
                float bodyClearance = inferredLongHair ? figureHeight * (.017f + .046f * width)
                        : skirt ? figureHeight * (.009f + .009f * width) : 0f;
                float surfaceClearance = inferredLongHair ? figureHeight * (.012f + .015f * width) : 0f;
                ordered.put(entity, new Bone(entity, parent, depth(entity), rest, rx, ry, rz,
                        radius, bodyClearance, surfaceClearance, side,
                        Math.min(.98f, .32f + index * .24f), link));
            }
        }
        floorGuide = guide;
        if (ordered.isEmpty()) {
            bones = new Bone[0];
            anchors = new Anchor[0];
            contacts = new Contact[0];
            return;
        }
        List<Bone> sorted = new ArrayList<>(ordered.values());
        sorted.sort(Comparator.comparingInt(bone -> bone.depth));
        for (Bone bone : sorted) {
            bone.parent = ordered.get(bone.parentEntity);
            if (bone.parent == null) {
                Anchor found = anchor(sourceAnchors, bone.parentEntity);
                bone.anchor = found != null ? found : anchor(sourceAnchors, 0);
            }
        }
        bones = sorted.toArray(new Bone[0]);
        anchors = sourceAnchors.values().toArray(new Anchor[0]);
        List<Contact> bound = new ArrayList<>(authored.values());
        bound.addAll(legs);
        bound.addAll(back);
        bound.addAll(longHairContacts);
        bound.addAll(skirtContacts);
        contacts = bound.toArray(new Contact[0]);
    }

    int boneCount() { return bones.length; }

    int update(float delta, ClothDynamics.Surface ledge) {
        if (bones.length == 0) return 0;
        if (delta <= 0f) resetSimulation();
        carriedTime = Math.min(ClothDynamics.STEP * MAX_STEPS, carriedTime + Math.max(0, delta));
        int steps = Math.min(MAX_STEPS, (int) ((carriedTime + .000001f) / ClothDynamics.STEP));
        carriedTime = Math.max(0, carriedTime - steps * ClothDynamics.STEP);
        for (Anchor anchor : anchors) {
            int instance = transforms.getInstance(anchor.entity);
            if (instance != 0) {
                transforms.getWorldTransform(instance, anchor.world);
                anchor.scale = matrixScale(anchor.world);
            }
        }
        for (Contact contact : contacts) contact.update(applied ? steps : 0);
        if (floorGuide != null) floorGuide.update();
        int hits = 0;
        for (Bone bone : bones) {
            float[] parent = bone.parent != null ? bone.parent.world : bone.anchor.world;
            float scale = bone.parent != null ? bone.parent.scale : bone.anchor.scale;
            float rootX = transformPoint(parent, 0, bone.rest[12], bone.rest[13], bone.rest[14]);
            float rootY = transformPoint(parent, 1, bone.rest[12], bone.rest[13], bone.rest[14]);
            float rootZ = transformPoint(parent, 2, bone.rest[12], bone.rest[13], bone.rest[14]);
            float dx = transformDirection(parent, 0, bone.rx, bone.ry, bone.rz);
            float dy = transformDirection(parent, 1, bone.rx, bone.ry, bone.rz);
            float dz = transformDirection(parent, 2, bone.rx, bone.ry, bone.rz);
            float radius = bone.radius * scale;
            if (bone.link.pose(rootX, rootY, rootZ, dx, dy, dz,
                    Math.max(radius, bone.bodyClearance), Math.max(radius, bone.surfaceClearance))) {
                if (floorGuide != null && bone.guideSide != 0f) floorGuide.apply(bone, rootX, rootZ);
                hits += bone.link.step(steps, ledge);
                bone.link.direction(target);
                rotate(bone, parent, target);
            } else {
                System.arraycopy(bone.rest, 0, bone.local, 0, 16);
            }
            Matrix.multiplyMM(bone.world, 0, parent, 0, bone.local, 0);
            bone.scale = scale * bone.localScale;
        }
        writeBones(false);
        applied = true;
        return hits;
    }

    void restore() {
        if (!applied) return;
        writeBones(true);
        resetSimulation();
        applied = false;
    }

    private void resetSimulation() {
        carriedTime = 0f;
        for (Bone bone : bones) bone.link.reset();
    }

    private void writeBones(boolean rest) {
        transforms.openLocalTransformTransaction();
        try {
            for (Bone bone : bones) {
                int instance = transforms.getInstance(bone.entity);
                if (instance != 0) transforms.setTransform(instance, rest ? bone.rest : bone.local);
            }
        } finally {
            transforms.commitLocalTransformTransaction();
        }
    }

    private static void rotate(Bone bone, float[] parent, float[] direction) {
        System.arraycopy(bone.rest, 0, bone.local, 0, 16);
        if (!toLocalDirection(parent, direction)) return;
        float length = magnitude(direction[0], direction[1], direction[2]);
        if (!(length > .0001f)) return;
        float x = direction[0] / length;
        float y = direction[1] / length;
        float z = direction[2] / length;
        float cosine = clamp(dot(bone.nx, bone.ny, bone.nz, x, y, z), -1f, 1f);
        if (cosine > .999999f) return;
        float qx = bone.ny * z - bone.nz * y;
        float qy = bone.nz * x - bone.nx * z;
        float qz = bone.nx * y - bone.ny * x;
        float qw = 1f + cosine;
        if (cosine < -.99999f) {
            qx = Math.abs(bone.ny) < .9f ? -bone.nz : 0f;
            qy = Math.abs(bone.ny) < .9f ? 0f : bone.nz;
            qz = Math.abs(bone.ny) < .9f ? bone.nx : -bone.ny;
            qw = 0f;
        }
        float inverse = 1f / (float) Math.sqrt(dot(qx, qy, qz, qx, qy, qz) + qw * qw);
        qx *= inverse;
        qy *= inverse;
        qz *= inverse;
        qw *= inverse;
        for (int column = 0; column < 12; column += 4) {
            x = bone.rest[column];
            y = bone.rest[column + 1];
            z = bone.rest[column + 2];
            float tx = 2f * (qy * z - qz * y);
            float ty = 2f * (qz * x - qx * z);
            float tz = 2f * (qx * y - qy * x);
            bone.local[column] = x + qw * tx + qy * tz - qz * ty;
            bone.local[column + 1] = y + qw * ty + qz * tx - qx * tz;
            bone.local[column + 2] = z + qw * tz + qx * ty - qy * tx;
        }
    }

    private float[] tailAxis(int instance, int child, float[] rest, float height) {
        if (child != 0) {
            int next = transforms.getInstance(child);
            if (next == 0) return null;
            float[] world = transforms.getWorldTransform(instance, new float[16]);
            float[] destination = transforms.getWorldTransform(next, new float[16]);
            float[] offset = {destination[12] - world[12], destination[13] - world[13],
                    destination[14] - world[14]};
            return toLocalDirection(world, offset) ? offset : null;
        }
        // The last weighted bone has no child to mark its tip. Continue its parent segment.
        float[] direction = {rest[12], rest[13], rest[14]};
        if (!toLocalDirection(rest, direction)) return null;
        float size = magnitude(direction[0], direction[1], direction[2]);
        if (size < .0001f) return new float[]{0f, -height * .018f, 0f};
        float fraction = .65f;
        for (int component = 0; component < 3; component++) direction[component] *= fraction;
        return direction;
    }

    private int depth(int entity) {
        int depth = 0;
        for (; entity != 0 && depth < 512; depth++) {
            int instance = transforms.getInstance(entity);
            if (instance == 0) break;
            entity = transforms.getParent(instance);
        }
        return depth;
    }

    private Anchor anchor(Map<Integer, Anchor> known, int entity) {
        if (entity != 0 && transforms.getInstance(entity) == 0) return null;
        return known.computeIfAbsent(entity, Anchor::new);
    }

    private void addBodyContact(List<Contact> output, FilamentAsset asset,
                                Map<Integer, Anchor> anchors, Map<String, String> humanoid,
                                String start, String end, float radius) {
        String first = humanoid.get(start), last = humanoid.get(end);
        if (first == null || last == null) return;
        int a = asset.getFirstEntityByName(first), b = asset.getFirstEntityByName(last);
        if (a == 0 || b == 0) return;
        Anchor head = anchor(anchors, a), tail = anchor(anchors, b);
        if (head != null && tail != null) output.add(new Contact(head, tail, ZERO, ZERO, radius, false));
    }

    private static boolean coversThigh(List<Contact> authored, Contact thigh) {
        int spheres = 0;
        for (Contact contact : authored) {
            if (contact.start != thigh.start) continue;
            if (!contact.offset.equals(contact.tail) || ++spheres >= 3) return true;
        }
        return false;
    }

    private void addLongHairContacts(List<Contact> output, FilamentAsset asset,
                                     Map<Integer, Anchor> anchors, Map<String, String> humanoid, float height) {
        addBodyContact(output, asset, anchors, humanoid, "leftUpperLeg", "rightUpperLeg", height * .060f);
        for (String side : new String[]{"left", "right"}) {
            addBodyContact(output, asset, anchors, humanoid, side + "UpperArm", side + "LowerArm", height * .029f);
            addBodyContact(output, asset, anchors, humanoid, side + "LowerArm", side + "Hand", height * .037f);
            addBodyContact(output, asset, anchors, humanoid, side + "Hand", side + "MiddleProximal", height * .025f);
            addBodyContact(output, asset, anchors, humanoid, side + "LowerLeg", side + "Foot", height * .038f);
        }
        String name = humanoid.get("head");
        if (name == null) return;
        int entity = asset.getFirstEntityByName(name);
        int instance = transforms.getInstance(entity);
        if (instance == 0) return;
        float[] world = transforms.getWorldTransform(instance, new float[16]);
        // Fit to the normalized upright avatar. Convert these offsets into the head's bind space.
        float[] lower = {0f, height * .038f, height * .019f};
        float[] upper = {0f, height * .087f, height * .012f};
        if (!toLocalDirection(world, lower) || !toLocalDirection(world, upper)) return;
        Anchor attachment = anchor(anchors, entity);
        output.add(new Contact(attachment, attachment,
                new VrmClothData.Vector(lower[0], lower[1], lower[2]),
                new VrmClothData.Vector(upper[0], upper[1], upper[2]), height * .053f, false));
    }

    private void addSkirtContacts(List<Contact> output, FilamentAsset asset,
                                  Map<Integer, Anchor> anchors, Map<String, String> humanoid, float height) {
        for (String side : new String[]{"left", "right"}) {
            addBodyContact(output, asset, anchors, humanoid, side + "LowerLeg", side + "Foot", height * .032f);
            addBodyContact(output, asset, anchors, humanoid, side + "UpperArm", side + "LowerArm", height * .025f);
            addBodyContact(output, asset, anchors, humanoid, side + "LowerArm", side + "Hand", height * .031f);
            addBodyContact(output, asset, anchors, humanoid, side + "Hand", side + "MiddleProximal", height * .021f);
            addBodyContact(output, asset, anchors, humanoid, side + "MiddleProximal", side + "MiddleDistal",
                    height * .014f);
        }
    }

    private FloorGuide createFloorGuide(FilamentAsset asset, Map<Integer, Anchor> anchors,
                                        Map<String, String> humanoid, float height) {
        String head = humanoid.get("head"), hips = humanoid.get("hips");
        if (head == null || hips == null) return null;
        int a = asset.getFirstEntityByName(head), b = asset.getFirstEntityByName(hips);
        if (a == 0 || b == 0) return null;
        Anchor neck = anchor(anchors, a), waist = anchor(anchors, b);
        if (neck == null || waist == null) return null;
        float[] rest = transforms.getWorldTransform(transforms.getInstance(a), new float[16]);
        return new FloorGuide(neck, waist, height, rest[12]);
    }

    private float bindingSide(FilamentAsset asset, String name, FloorGuide guide) {
        int instance = transforms.getInstance(asset.getFirstEntityByName(name));
        if (instance == 0) return 0f;
        float[] world = transforms.getWorldTransform(instance, new float[16]);
        float lateral = world[12] - guide.bindHeadX;
        return Math.abs(lateral) > guide.height * .009f ? Math.copySign(1f, lateral) : 0f;
    }

    private static boolean toLocalDirection(float[] m, float[] vector) {
        float x = vector[0], y = vector[1], z = vector[2];
        float a = m[5] * m[10] - m[6] * m[9];
        float b = m[6] * m[8] - m[4] * m[10];
        float c = m[4] * m[9] - m[5] * m[8];
        float determinant = a * m[0] + b * m[1] + c * m[2];
        if (Math.abs(determinant) < .00000001f || !Float.isFinite(determinant)) return false;
        float inverse = 1f / determinant;
        vector[0] = dot(x, y, z, a, b, c) * inverse;
        vector[1] = dot(x, y, z, m[9] * m[2] - m[10] * m[1], m[10] * m[0] - m[8] * m[2],
                m[8] * m[1] - m[9] * m[0]) * inverse;
        vector[2] = dot(x, y, z, m[1] * m[6] - m[2] * m[5], m[2] * m[4] - m[0] * m[6],
                m[0] * m[5] - m[1] * m[4]) * inverse;
        return true;
    }

    private static float transformDirection(float[] m, int address, float x, float y, float z) {
        return m[address] * x + m[address + 4] * y + m[address + 8] * z;
    }

    private static float transformPoint(float[] m, int address, float x, float y, float z) {
        return transformDirection(m, address, x, y, z) + m[address + 12];
    }

    private static float matrixScale(float[] world) {
        return Math.max(magnitude(world[0], world[1], world[2]),
                Math.max(magnitude(world[4], world[5], world[6]), magnitude(world[8], world[9], world[10])));
    }

    private static final class Anchor {
        final int entity;
        final float[] world = new float[16];
        float scale = 1f;

        Anchor(int entity) {
            this.entity = entity;
            Matrix.setIdentityM(world, 0);
        }
    }

    private static final class Contact {
        final Anchor start, end;
        final VrmClothData.Vector offset, tail;
        final float radius;
        final boolean localRadius;
        final ClothDynamics.Capsule shape = new ClothDynamics.Capsule();
        boolean moving;

        Contact(Anchor start, Anchor end, VrmClothData.Vector offset, VrmClothData.Vector tail,
                float radius, boolean localRadius) {
            this.start = start;
            this.end = end;
            this.offset = offset;
            this.tail = tail;
            this.radius = radius;
            this.localRadius = localRadius;
        }

        void update(int steps) {
            float[] a = start.world;
            float[] b = end.world;
            shape.move(transformPoint(a, 0, offset.x(), offset.y(), offset.z()),
                    transformPoint(a, 1, offset.x(), offset.y(), offset.z()),
                    transformPoint(a, 2, offset.x(), offset.y(), offset.z()),
                    transformPoint(b, 0, tail.x(), tail.y(), tail.z()),
                    transformPoint(b, 1, tail.x(), tail.y(), tail.z()),
                    transformPoint(b, 2, tail.x(), tail.y(), tail.z()),
                    localRadius ? radius * start.scale : radius, moving ? steps : 0);
        }
    }

    private static final class FloorGuide {
        final Anchor head, hips;
        final float height, bindHeadX;
        float forwardX, forwardZ, weight;

        FloorGuide(Anchor head, Anchor hips, float height, float bindHeadX) {
            this.head = head;
            this.hips = hips;
            this.height = height;
            this.bindHeadX = bindHeadX;
        }

        void update() {
            float x = hips.world[12] - head.world[12], z = hips.world[14] - head.world[14];
            float flat = magnitude(x, 0f, z);
            if (flat <= height * .07f) {
                weight = 0f;
                return;
            }
            forwardX = x / flat;
            forwardZ = z / flat;
            float low = clamp((height * .57f - head.world[13]) / (height * .27f), 0f, 1f);
            float recumbent = clamp((flat - height * .07f) / (height * .09f), 0f, 1f);
            weight = low * low * (3f - 2f * low) * recumbent;
        }

        void apply(Bone bone, float x, float z) {
            if (weight <= 0f) return;
            float sideX = -forwardZ * bone.guideSide, sideZ = forwardX * bone.guideSide;
            float away = (x - head.world[12]) * sideX + (z - head.world[14]) * sideZ;
            float lane = height * .30f;
            float spread = clamp((lane - away) / lane, -.26f, 1.25f);
            float bodyDirection = .15f + .68f * clamp(away / lane, 0f, 1f);
            bone.link.guideAlongFloor(sideX * spread + forwardX * bodyDirection,
                    sideZ * spread + forwardZ * bodyDirection, bone.guideWeight * weight);
        }
    }

    private static final class Bone {
        final int entity, parentEntity, depth;
        final float[] rest, local = new float[16], world = new float[16];
        final float rx, ry, rz, nx, ny, nz, localScale, radius, bodyClearance, surfaceClearance;
        final float guideSide, guideWeight;
        final ClothDynamics.Link link;
        Bone parent;
        Anchor anchor;
        float scale;

        Bone(int entity, int parentEntity, int depth, float[] rest, float rx, float ry, float rz, float radius,
             float bodyClearance, float surfaceClearance, float guideSide, float guideWeight, ClothDynamics.Link link) {
            this.entity = entity;
            this.parentEntity = parentEntity;
            this.depth = depth;
            this.rest = rest;
            this.rx = rx;
            this.ry = ry;
            this.rz = rz;
            float length = magnitude(rx, ry, rz);
            nx = rx / length;
            ny = ry / length;
            nz = rz / length;
            localScale = matrixScale(rest);
            this.radius = radius;
            this.bodyClearance = bodyClearance;
            this.surfaceClearance = surfaceClearance;
            this.guideSide = guideSide;
            this.guideWeight = guideWeight;
            this.link = link;
        }
    }
}
