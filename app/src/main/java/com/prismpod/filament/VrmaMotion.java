package com.prismpod.filament;

import com.google.android.filament.TransformManager;
import com.google.android.filament.gltfio.FilamentAsset;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Local VRMA 1.0 body motion. Supports the first clip, normalized humanoid
 * rotations and hips translation. Expression and gaze channels remain independent.
 */
final class VrmaMotion {
    static final int MAX_BYTES = 48 * 1024 * 1024;
    private static final int GLB = 0x46546c67;
    private static final int JSON = 0x4e4f534a;
    private static final int BIN = 0x004e4942;
    private static final float EPSILON = 1e-6f;
    private static final float[] IDENTITY = {
            1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1
    };

    private final String name;
    private final float duration;
    private final Node[] nodes;
    private final Map<String, Integer> human;
    private final String[] names;
    private final Map<Integer, Rotation> rotations;
    private final Hips hips;

    private VrmaMotion(String name, float duration, Node[] nodes, Map<String, Integer> human,
                       String[] names, Map<Integer, Rotation> rotations, Hips hips) {
        this.name = name;
        this.duration = duration;
        this.nodes = nodes;
        this.human = human;
        this.names = names;
        this.rotations = rotations;
        this.hips = hips;
    }

    String name() {
        return name;
    }

    float duration() {
        return duration;
    }

    static VrmaMotion parse(ByteBuffer bytes) throws IOException {
        if (bytes == null || bytes.remaining() < 28 || bytes.remaining() > MAX_BYTES) {
            throw invalid("VRMA 文件大小无效。");
        }
        ByteBuffer input = bytes.slice().order(ByteOrder.LITTLE_ENDIAN);
        int size = input.remaining();
        if (input.getInt() != GLB || input.getInt() != 2 || input.getInt() != size) {
            throw invalid("请选择 GLB 2.0 封装的 VRMA 文件。");
        }
        int jsonSize = input.getInt();
        if (input.getInt() != JSON || jsonSize <= 0 || jsonSize % 4 != 0
                || jsonSize > input.remaining() - 8) {
            throw invalid("VRMA 的 JSON 区块无效。");
        }
        byte[] text = new byte[jsonSize];
        input.get(text);
        ByteBuffer binary = null;
        while (input.remaining() >= 8) {
            int length = input.getInt();
            int type = input.getInt();
            if (length < 0 || length % 4 != 0 || length > input.remaining()) {
                throw invalid("VRMA 的二进制区块无效。");
            }
            if (type == BIN) {
                if (binary != null) throw invalid("VRMA 包含重复的二进制区块。");
                binary = input.slice().order(ByteOrder.LITTLE_ENDIAN);
                binary.limit(length);
            }
            input.position(input.position() + length);
        }
        if (input.hasRemaining() || binary == null) throw invalid("VRMA 缺少内置动作数据。");
        try {
            return read(new JSONObject(new String(text, StandardCharsets.UTF_8)), binary);
        } catch (JSONException badDocument) {
            throw new IOException("VRMA 的动作结构不完整。", badDocument);
        }
    }

    private static VrmaMotion read(JSONObject document, ByteBuffer binary)
            throws IOException, JSONException {
        JSONObject extension = document.getJSONObject("extensions").getJSONObject("VRMC_vrm_animation");
        if (!"1.0".equals(extension.optString("specVersion"))) {
            throw invalid("请选择 VRMA 1.0 动作文件。");
        }
        Node[] nodes = readNodes(document.getJSONArray("nodes"));
        JSONObject bones = extension.getJSONObject("humanoid").getJSONObject("humanBones");
        Map<String, Integer> human = new LinkedHashMap<>();
        String[] names = new String[nodes.length];
        var keys = bones.keys();
        while (keys.hasNext()) {
            String name = keys.next();
            int node = checkedIndex(bones.getJSONObject(name).getInt("node"), nodes.length);
            if (names[node] != null) throw invalid("VRMA 的人体骨骼映射重复。");
            human.put(name, node);
            names[node] = name;
        }

        Accessors accessors = new Accessors(document, binary);
        JSONObject animation = document.getJSONArray("animations").getJSONObject(0);
        JSONArray samplers = animation.getJSONArray("samplers");
        JSONArray channels = animation.getJSONArray("channels");
        Map<Integer, Rotation> rotations = new HashMap<>();
        Hips hips = null;
        float duration = 0;
        for (int i = 0; i < channels.length(); i++) {
            JSONObject channel = channels.getJSONObject(i);
            JSONObject target = channel.getJSONObject("target");
            if (!target.has("node")) continue;
            int node = checkedIndex(target.getInt("node"), nodes.length);
            String bone = names[node];
            if (bone == null || "leftEye".equals(bone) || "rightEye".equals(bone)) continue;
            String path = target.getString("path");
            boolean translation = "translation".equals(path) && "hips".equals(bone);
            if (!translation && !"rotation".equals(path)) continue;
            JSONObject sampler = samplers.getJSONObject(channel.getInt("sampler"));
            Track track = Track.read(accessors, sampler, translation ? 3 : 4);
            Node rest = nodes[node];
            Node parent = rest.parent < 0 ? null : nodes[rest.parent];
            if (translation) {
                if (hips != null) throw invalid("VRMA 包含重复的髋部平移轨道。");
                hips = new Hips(track, rest.local, parent == null ? IDENTITY : parent.world,
                        hipsHeight(nodes, human));
            } else {
                float[] parentRotation = parent == null ? new float[]{0, 0, 0, 1} : parent.orientation;
                if (rotations.put(node, new Rotation(track, parentRotation, inverse(rest.orientation))) != null) {
                    throw invalid("VRMA 包含重复的骨骼旋转轨道。");
                }
            }
            duration = Math.max(duration, track.times[track.times.length - 1]);
        }
        if (hips == null && rotations.isEmpty()) throw invalid("VRMA 内没有可播放的人体动作。");
        String name = animation.optString("name", "").trim();
        if (name.length() > 100) name = name.substring(0, 100);
        return new VrmaMotion(name.isEmpty() ? "VRMA 动作" : name, duration, nodes, human, names, rotations, hips);
    }

    static Rig captureRig(TransformManager transforms, FilamentAsset asset, Map<String, String> humanoid) {
        Map<String, Joint> joints = new LinkedHashMap<>();
        Set<Integer> seen = new HashSet<>();
        for (var binding : humanoid.entrySet()) {
            int entity = asset.getFirstEntityByName(binding.getValue());
            int instance = transforms.getInstance(entity);
            if (instance == 0 || !seen.add(entity)) continue;
            int parent = transforms.getInstance(transforms.getParent(instance));
            float[] rest = transforms.getTransform(instance, new float[16]);
            float[] world = transforms.getWorldTransform(instance, new float[16]);
            float[] parentWorld = parent == 0 ? IDENTITY : transforms.getWorldTransform(parent, new float[16]);
            joints.put(binding.getKey(), new Joint(joints.size(), entity, rest, world,
                    quaternion(parentWorld), inverseLinear(parentWorld), inverse(quaternion(rest))));
        }
        int root = transforms.getInstance(asset.getRoot());
        float floor = root == 0 ? 0 : transforms.getWorldTransform(root, new float[16])[13];
        return new Rig(transforms, joints, floor);
    }

    static final class Rig {
        private final TransformManager transforms;
        private final Map<String, Joint> joints;
        private final Joint[] jointOrder;
        private final float floor;

        private Rig(TransformManager transforms, Map<String, Joint> joints, float floor) {
            this.transforms = transforms;
            this.joints = joints;
            this.jointOrder = joints.values().toArray(new Joint[0]);
            this.floor = floor;
        }

        PoseSnapshot capturePose() {
            PoseSnapshot snapshot = new PoseSnapshot(jointOrder);
            float[] matrix = new float[16];
            float[] rotation = new float[4];
            for (Joint joint : jointOrder) {
                int instance = transforms.getInstance(joint.entity);
                if (instance != 0) transforms.getTransform(instance, matrix);
                float[] actual = instance != 0 ? matrix : joint.rest;
                multiplyQuaternion(rotation, quaternion(actual), joint.inverseRestRotation);
                System.arraycopy(rotation, 0, snapshot.rotations, joint.index * 4, 4);
                System.arraycopy(actual, 12, snapshot.positions, joint.index * 3, 3);
            }
            return snapshot;
        }

        Bound bind(VrmaMotion clip) throws IOException {
            return bind(clip, false);
        }

        Bound bindGroundedPose(VrmaMotion clip, boolean sideSupport) throws IOException {
            Bound result = bind(clip);
            Joint hips = joints.get("hips");
            if (hips == null || hips.parentInverse == null) return result;
            float legHeight = hips.world[13] - lowestFoot(joints, floor);
            if (legHeight <= EPSILON) return result;
            float[] world = new float[16];
            float lift = Float.NEGATIVE_INFINITY;
            result.apply(0f);
            try {
                for (String side : new String[]{"left", "right"}) {
                    if (sideSupport) {
                        lift = supportLift(side + "Hand", .018f * legHeight, world, lift);
                        lift = supportLift(side + "IndexDistal", .008f * legHeight, world, lift);
                        lift = supportLift(side + "MiddleDistal", .008f * legHeight, world, lift);
                        lift = supportLift(side + "LowerLeg", .037f * legHeight, world, lift);
                        lift = supportLift(side + "Foot", .032f * legHeight, world, lift);
                        lift = supportLift(side + "Toes", .012f * legHeight, world, lift);
                    } else {
                        lift = supportLift(side + "Foot", Float.NaN, world, lift);
                        lift = supportLift(side + "Toes", Float.NaN, world, lift);
                    }
                }
            } finally {
                result.restore();
            }
            if (Float.isFinite(lift)) {
                float limit = legHeight * .12f;
                result.groundOffset = Math.max(-limit, Math.min(limit, lift));
            }
            return result;
        }

        private float supportLift(String bone, float clearance, float[] world, float lift) {
            Joint joint = joints.get(bone);
            if (joint == null) return lift;
            int instance = transforms.getInstance(joint.entity);
            if (instance == 0) return lift;
            transforms.getWorldTransform(instance, world);
            float target = Float.isNaN(clearance) ? joint.world[13] : clearance;
            return Float.isFinite(world[13]) ? Math.max(lift, target - world[13]) : lift;
        }

        Bound bind(VrmaMotion clip, boolean centerRoot) throws IOException {
            Binding[] bindings = new Binding[jointOrder.length];
            boolean matched = false;
            for (var candidate : clip.human.entrySet()) {
                String name = candidate.getKey();
                Joint joint = joints.get(name);
                if (joint == null) continue;
                List<Rotation> rotations = new ArrayList<>();
                int node = candidate.getValue();
                Rotation direct = clip.rotations.get(node);
                if (direct != null) rotations.add(direct);
                // A missing optional source parent still affects its first shared descendants.
                for (int parent = clip.nodes[node].parent; parent >= 0; parent = clip.nodes[parent].parent) {
                    if (clip.names[parent] != null && joints.containsKey(clip.names[parent])) break;
                    Rotation inherited = clip.rotations.get(parent);
                    if (inherited != null) rotations.add(0, inherited);
                }
                Hips hips = "hips".equals(name) && joint.parentInverse != null ? clip.hips : null;
                if (rotations.isEmpty() && hips == null) continue;
                float scale = 1;
                float originX = 0f;
                float originZ = 0f;
                if (hips != null) {
                    float destinationHeight = joint.world[13] - lowestFoot(joints, floor);
                    if (hips.height > EPSILON && destinationHeight > EPSILON) scale = destinationHeight / hips.height;
                    if (centerRoot) {
                        float[] initial = new float[3];
                        hips.track.sample(0f, initial);
                        float x = initial[0] - hips.localRest[12];
                        float y = initial[1] - hips.localRest[13];
                        float z = initial[2] - hips.localRest[14];
                        float[] parent = hips.parentWorld;
                        originX = parent[0] * x + parent[4] * y + parent[8] * z;
                        originZ = parent[2] * x + parent[6] * y + parent[10] * z;
                    }
                }
                bindings[joint.index] = new Binding(joint, rotations.toArray(new Rotation[0]), hips,
                        scale, originX, originZ,
                        inverse(joint.parentRotation));
                matched = true;
            }
            if (!matched) throw invalid("这个角色没有与 VRMA 匹配的动作骨骼。");
            return new Bound(transforms, jointOrder, bindings, clip.duration);
        }
    }

    static final class PoseSnapshot {
        private final Joint[] joints;
        private final float[] rotations;
        private final float[] positions;

        private PoseSnapshot(Joint[] joints) {
            this.joints = joints;
            rotations = new float[joints.length * 4];
            positions = new float[joints.length * 3];
        }
    }

    static final class Bound {
        private final TransformManager transforms;
        private final Joint[] joints;
        private final Binding[] bindings;
        private final float duration;
        private final float[] sampled = new float[4];
        private final float[] normalized = new float[4];
        private final float[] combined = new float[4];
        private final float[] localDelta = new float[4];
        private final float[] localPosition = new float[3];
        private final float[] blendKeys = new float[8];
        private final float[] blendPosition = new float[3];
        private final float[] output = new float[16];
        private boolean initialized;
        private float groundOffset;

        private Bound(TransformManager transforms, Joint[] joints, Binding[] bindings, float duration) {
            this.transforms = transforms;
            this.joints = joints;
            this.bindings = bindings;
            this.duration = duration;
        }

        float duration() {
            return duration;
        }

        void apply(float seconds) {
            if (!Float.isFinite(seconds)) return;
            transforms.openLocalTransformTransaction();
            try {
                if (!initialized) {
                    restoreJoints();
                    initialized = true;
                }
                for (Binding binding : bindings) {
                    if (binding == null) continue;
                    samplePose(binding, binding.joint, seconds);
                    applyPose(binding.joint);
                }
            } finally {
                transforms.commitLocalTransformTransaction();
            }
        }

        void applyCrossFade(Bound outgoing, float outgoingTime, float seconds, float amount) {
            if (outgoing.joints != joints) {
                apply(seconds);
                return;
            }
            transforms.openLocalTransformTransaction();
            try {
                for (int i = 0; i < joints.length; i++) {
                    if (bindings[i] == null && outgoing.bindings[i] == null) continue;
                    Joint joint = joints[i];
                    outgoing.samplePose(outgoing.bindings[i], joint, outgoingTime);
                    System.arraycopy(outgoing.localDelta, 0, blendKeys, 0, 4);
                    System.arraycopy(outgoing.localPosition, 0, blendPosition, 0, 3);
                    samplePose(bindings[i], joint, seconds);
                    blendSample(amount);
                    applyPose(joint);
                }
                initialized = true;
            } finally {
                transforms.commitLocalTransformTransaction();
            }
        }

        void applyFrom(PoseSnapshot outgoing, float seconds, float amount) {
            if (outgoing.joints != joints) {
                apply(seconds);
                return;
            }
            transforms.openLocalTransformTransaction();
            try {
                for (Joint joint : joints) {
                    int index = joint.index;
                    System.arraycopy(outgoing.rotations, index * 4, blendKeys, 0, 4);
                    System.arraycopy(outgoing.positions, index * 3, blendPosition, 0, 3);
                    samplePose(bindings[index], joint, seconds);
                    blendSample(amount);
                    applyPose(joint);
                }
                initialized = true;
            } finally {
                transforms.commitLocalTransformTransaction();
            }
        }

        private void blendSample(float amount) {
            System.arraycopy(localDelta, 0, blendKeys, 4, 4);
            slerp(blendKeys, 0, 4, amount, localDelta);
            for (int axis = 0; axis < localPosition.length; axis++) {
                float previous = blendPosition[axis];
                localPosition[axis] = previous + (localPosition[axis] - previous) * amount;
            }
        }

        void restore() {
            if (!initialized) return;
            transforms.openLocalTransformTransaction();
            try {
                restoreJoints();
                initialized = false;
            } finally {
                transforms.commitLocalTransformTransaction();
            }
        }

        private void restoreJoints() {
            for (Joint joint : joints) {
                int id = transforms.getInstance(joint.entity);
                if (id != 0) transforms.setTransform(id, joint.rest);
            }
        }

        private void samplePose(Binding binding, Joint joint, float seconds) {
            localDelta[0] = localDelta[1] = localDelta[2] = 0;
            localDelta[3] = 1;
            System.arraycopy(joint.rest, 12, localPosition, 0, 3);
            if (binding == null) return;
            if (binding.rotations.length > 0) {
                combined[0] = combined[1] = combined[2] = 0;
                combined[3] = 1;
                for (Rotation rotation : binding.rotations) {
                    rotation.track.sample(seconds, sampled);
                    // Wparent(src) * Qanimated * inverse(Wrest(src)), in neutral model axes.
                    multiplyQuaternion(normalized, rotation.parent, sampled);
                    multiplyQuaternion(normalized, normalized, rotation.inverseWorld);
                    multiplyQuaternion(combined, combined, normalized);
                }
                // Convert neutral axes to the target parent frame, then preserve rest scale.
                multiplyQuaternion(localDelta, binding.inverseParentRotation, combined);
                multiplyQuaternion(localDelta, localDelta, joint.parentRotation);
                normalizeQuaternion(localDelta);
            }
            if (binding.hips != null) {
                Hips hips = binding.hips;
                hips.track.sample(seconds, sampled);
                float x = sampled[0] - hips.localRest[12];
                float y = sampled[1] - hips.localRest[13];
                float z = sampled[2] - hips.localRest[14];
                float[] parent = hips.parentWorld;
                float dx = (parent[0] * x + parent[4] * y + parent[8] * z - binding.originX) * binding.hipScale;
                float dy = (parent[1] * x + parent[5] * y + parent[9] * z) * binding.hipScale + groundOffset;
                float dz = (parent[2] * x + parent[6] * y + parent[10] * z - binding.originZ) * binding.hipScale;
                float[] inverse = joint.parentInverse;
                localPosition[0] += inverse[0] * dx + inverse[3] * dy + inverse[6] * dz;
                localPosition[1] += inverse[1] * dx + inverse[4] * dy + inverse[7] * dz;
                localPosition[2] += inverse[2] * dx + inverse[5] * dy + inverse[8] * dz;
            }
        }

        private void applyPose(Joint joint) {
            int id = transforms.getInstance(joint.entity);
            if (id == 0) return;
            System.arraycopy(joint.rest, 0, output, 0, output.length);
            for (int column = 0; column < 12; column += 4) {
                rotateColumn(localDelta, joint.rest, output, column);
            }
            System.arraycopy(localPosition, 0, output, 12, 3);
            transforms.setTransform(id, output);
        }
    }

    private record Node(int parent, float[] local, float[] world, float[] orientation) {}
    private record Rotation(Track track, float[] parent, float[] inverseWorld) {}
    private record Hips(Track track, float[] localRest, float[] parentWorld, float height) {}
    private record Joint(int index, int entity, float[] rest, float[] world, float[] parentRotation,
                         float[] parentInverse, float[] inverseRestRotation) {}
    private record Binding(Joint joint, Rotation[] rotations, Hips hips, float hipScale,
                           float originX, float originZ, float[] inverseParentRotation) {}

    private enum Interpolation { LINEAR, STEP, CUBICSPLINE }

    private record Track(float[] times, float[] values, int width, Interpolation interpolation) {
        static Track read(Accessors accessors, JSONObject sampler, int width)
                throws IOException, JSONException {
            Interpolation mode;
            try {
                mode = Interpolation.valueOf(sampler.optString("interpolation", "LINEAR"));
            } catch (IllegalArgumentException unsupported) {
                throw invalid("VRMA 使用了无法识别的插值方式。");
            }
            float[] times = accessors.read(sampler.getInt("input"), 1);
            float[] values = accessors.read(sampler.getInt("output"), width);
            int components = mode == Interpolation.CUBICSPLINE ? 3 * width : width;
            if ((long) times.length * components != values.length) {
                throw invalid("VRMA 时间与关键帧数量不匹配。");
            }
            float previous = -1;
            for (int i = 0; i < times.length; i++) {
                if (times[i] < 0 || (times[i] <= previous && !repeatsEnd(times, values, i, components))) {
                    throw invalid("VRMA 关键帧时间无效。");
                }
                previous = times[i];
                if (width == 4) {
                    int offset = i * components + (mode == Interpolation.CUBICSPLINE ? width : 0);
                    if (Math.abs(lengthSquared(values, offset, width) - 1) > .02f) {
                        throw invalid("VRMA 动作包含无效的旋转关键帧。");
                    }
                }
            }
            return new Track(times, values, width, mode);
        }

        // Some exporters duplicate the closing sample, with at most floating-point noise.
        private static boolean repeatsEnd(float[] times, float[] values, int index, int components) {
            if (index == 0 || index != times.length - 1 || times[index] != times[index - 1]) return false;
            int offset = index * components;
            for (int i = 0; i < components; i++) {
                if (Math.abs(values[offset + i] - values[offset - components + i]) > .000001f) return false;
            }
            return true;
        }

        void sample(float seconds, float[] out) {
            int last = times.length - 1;
            if (seconds >= times[last]) {
                copyKey(last, out);
                return;
            }
            int key = Arrays.binarySearch(times, seconds);
            if (key >= 0) {
                copyKey(key, out);
                return;
            }
            int end = -key - 1;
            if (end == 0) {
                copyKey(0, out);
                return;
            }
            int start = end - 1;
            if (interpolation == Interpolation.STEP) {
                copyKey(start, out);
                return;
            }
            float span = times[end] - times[start];
            float fraction = (seconds - times[start]) / span;
            int a = offset(start);
            int b = offset(end);
            if (interpolation == Interpolation.CUBICSPLINE) {
                float squared = fraction * fraction;
                float cubed = squared * fraction;
                float previous = 2 * cubed - 3 * squared + 1;
                float next = -2 * cubed + 3 * squared;
                float outgoing = (cubed - 2 * squared + fraction) * span;
                float incoming = (cubed - squared) * span;
                for (int i = 0; i < width; i++) {
                    out[i] = previous * values[a + i] + outgoing * values[a + width + i]
                            + next * values[b + i] + incoming * values[b - width + i];
                }
                if (width == 4 && !normalizeQuaternion(out)) copyKey(start, out);
            } else if (width == 4) {
                slerp(values, a, b, fraction, out);
            } else {
                for (int i = 0; i < width; i++) out[i] = values[a + i] + fraction * (values[b + i] - values[a + i]);
            }
        }

        private int offset(int key) {
            return interpolation == Interpolation.CUBICSPLINE ? (3 * key + 1) * width : key * width;
        }

        private void copyKey(int key, float[] out) {
            System.arraycopy(values, offset(key), out, 0, width);
            if (width == 4) normalizeQuaternion(out);
        }
    }

    private static final class Accessors {
        private final ByteBuffer binary;
        private final int length;
        private final JSONArray views;
        private final JSONArray accessors;
        private final Map<Integer, float[]> cache = new HashMap<>();
        private long decodedBytes;

        Accessors(JSONObject document, ByteBuffer binary) throws IOException, JSONException {
            this.binary = binary;
            JSONArray buffers = document.getJSONArray("buffers");
            if (buffers.length() != 1 || buffers.getJSONObject(0).has("uri")) {
                throw invalid("VRMA 必须包含本地内嵌动作数据。");
            }
            length = buffers.getJSONObject(0).getInt("byteLength");
            if (length < 0 || length > binary.remaining()) throw invalid("VRMA 的缓冲区长度无效。");
            views = document.getJSONArray("bufferViews");
            accessors = document.getJSONArray("accessors");
        }

        float[] read(int index, int width) throws IOException, JSONException {
            JSONObject accessor = accessors.getJSONObject(index);
            String expected = width == 1 ? "SCALAR" : "VEC" + width;
            int component = accessor.getInt("componentType");
            boolean normalized = accessor.optBoolean("normalized");
            if (!expected.equals(accessor.getString("type")) || (component == 5126 ? normalized
                    : width != 4 || !normalized || component < 5120 || component > 5123)) {
                throw invalid("VRMA 轨道的数据类型无效。");
            }
            float[] present = cache.get(index);
            if (present != null) return present;
            int count = accessor.getInt("count");
            int componentSize = component == 5126 ? Float.BYTES : component < 5122 ? 1 : Short.BYTES;
            int element = componentSize * width;
            long bytes = (long) count * width * Float.BYTES;
            if (count <= 0 || bytes > MAX_BYTES - decodedBytes) throw invalid("VRMA 动作数据过大。");
            decodedBytes += bytes;
            float[] output = new float[count * width];
            if (accessor.has("bufferView")) {
                Region region = region(accessor.getInt("bufferView"), accessor.optInt("byteOffset", 0),
                        count, element, componentSize, true);
                for (int i = 0; i < count; i++) {
                    readValues(output, i * width, width, region.start + i * region.stride, component, componentSize);
                }
            } else if (accessor.optInt("byteOffset", 0) != 0) {
                throw invalid("VRMA 轨道的偏移无效。");
            }
            JSONObject sparse = accessor.optJSONObject("sparse");
            if (sparse != null) applySparse(output, count, width, component, componentSize, sparse);
            cache.put(index, output);
            return output;
        }

        private void applySparse(float[] output, int available, int width, int component, int componentSize,
                                 JSONObject sparse)
                throws IOException, JSONException {
            int count = sparse.getInt("count");
            if (count <= 0 || count > available) throw invalid("VRMA 稀疏轨道长度无效。");
            JSONObject indices = sparse.getJSONObject("indices");
            JSONObject values = sparse.getJSONObject("values");
            int indexBytes = switch (indices.getInt("componentType")) {
                case 5121 -> 1;
                case 5123 -> 2;
                case 5125 -> 4;
                default -> throw invalid("VRMA 稀疏轨道的索引类型无效。");
            };
            int element = componentSize * width;
            Region indexRegion = region(indices.getInt("bufferView"), indices.optInt("byteOffset", 0),
                    count, indexBytes, indexBytes, false);
            Region valueRegion = region(values.getInt("bufferView"), values.optInt("byteOffset", 0),
                    count, element, componentSize, false);
            int previous = -1;
            for (int i = 0; i < count; i++) {
                int offset = indexRegion.start + i * indexBytes;
                int index = switch (indexBytes) {
                    case 1 -> Byte.toUnsignedInt(binary.get(offset));
                    case 2 -> Short.toUnsignedInt(binary.getShort(offset));
                    default -> binary.getInt(offset);
                };
                if (index <= previous || index >= available) throw invalid("VRMA 稀疏轨道的索引无效。");
                previous = index;
                readValues(output, index * width, width, valueRegion.start + i * element, component, componentSize);
            }
        }

        private Region region(int index, int offset, int count, int element, int align, boolean canStride)
                throws IOException, JSONException {
            JSONObject view = views.getJSONObject(index);
            int base = view.optInt("byteOffset", 0);
            int size = view.getInt("byteLength");
            int stride = view.optInt("byteStride", element);
            if (view.getInt("buffer") != 0 || base < 0 || offset < 0 || size < 0
                    || stride < element || stride % align != 0 || (!canStride && stride != element)
                    || (long) base + size > length || ((long) base + offset) % align != 0
                    || (long) offset + (long) (count - 1) * stride + element > size) {
                throw invalid("VRMA 轨道超出了缓冲区范围。");
            }
            return new Region(base + offset, stride);
        }

        private void readValues(float[] output, int start, int width, int offset, int component,
                                int componentSize) throws IOException {
            for (int i = 0; i < width; i++) {
                int address = offset + i * componentSize;
                float value = switch (component) {
                    case 5120 -> Math.max(-1f, binary.get(address) / 127f);
                    case 5121 -> Byte.toUnsignedInt(binary.get(address)) / 255f;
                    case 5122 -> Math.max(-1f, binary.getShort(address) / 32767f);
                    case 5123 -> Short.toUnsignedInt(binary.getShort(address)) / 65535f;
                    default -> binary.getFloat(address);
                };
                if (!Float.isFinite(value)) throw invalid("VRMA 包含无效的动作数值。");
                output[start + i] = value;
            }
        }
    }

    private record Region(int start, int stride) {}

    private static Node[] readNodes(JSONArray definitions) throws IOException, JSONException {
        int size = definitions.length();
        int[] parents = new int[size];
        Arrays.fill(parents, -1);
        for (int i = 0; i < size; i++) {
            JSONArray children = definitions.getJSONObject(i).optJSONArray("children");
            if (children == null) continue;
            for (int j = 0; j < children.length(); j++) {
                int child = checkedIndex(children.getInt(j), size);
                if (parents[child] != -1) throw invalid("VRMA 的节点存在多个父节点。");
                parents[child] = i;
            }
        }
        Node[] nodes = new Node[size];
        ArrayDeque<Integer> next = new ArrayDeque<>();
        for (int i = 0; i < size; i++) if (parents[i] < 0) next.add(i);
        int created = 0;
        while (!next.isEmpty()) {
            int index = next.removeFirst();
            JSONObject definition = definitions.getJSONObject(index);
            float[] local = restMatrix(definition);
            float[] orientation = quaternion(local);
            int parent = parents[index];
            float[] world = local;
            if (parent >= 0) {
                Node ancestor = nodes[parent];
                world = multiplyMatrix(ancestor.world, local);
                multiplyQuaternion(orientation, ancestor.orientation, orientation);
                normalizeQuaternion(orientation);
            }
            nodes[index] = new Node(parent, local, world, orientation);
            created++;
            JSONArray children = definition.optJSONArray("children");
            if (children == null) continue;
            for (int j = 0; j < children.length(); j++) next.add(children.getInt(j));
        }
        if (created != size) throw invalid("VRMA 的节点层级存在循环。");
        return nodes;
    }

    private static float[] restMatrix(JSONObject node) throws IOException, JSONException {
        if (node.has("matrix")) return components(node.getJSONArray("matrix"), 16);
        float[] matrix = IDENTITY.clone();
        float[] rotation = node.has("rotation") ? components(node.getJSONArray("rotation"), 4)
                : new float[]{0, 0, 0, 1};
        if (!normalizeQuaternion(rotation)) throw invalid("VRMA 的节点旋转无效。");
        float[] scale = node.has("scale") ? components(node.getJSONArray("scale"), 3) : new float[]{1, 1, 1};
        for (int i = 0; i < 3; i++) {
            rotateColumn(rotation, IDENTITY, matrix, 4 * i);
            for (int row = 0; row < 3; row++) matrix[4 * i + row] *= scale[i];
        }
        if (node.has("translation")) {
            System.arraycopy(components(node.getJSONArray("translation"), 3), 0, matrix, 12, 3);
        }
        return matrix;
    }

    private static float[] components(JSONArray values, int count) throws IOException, JSONException {
        if (values.length() != count) throw invalid("VRMA 的节点变换无效。");
        float[] result = new float[count];
        for (int i = 0; i < count; i++) {
            result[i] = (float) values.getDouble(i);
            if (!Float.isFinite(result[i])) throw invalid("VRMA 的节点变换无效。");
        }
        return result;
    }

    private static float hipsHeight(Node[] nodes, Map<String, Integer> human) {
        Integer left = human.get("leftFoot");
        Integer right = human.get("rightFoot");
        float floor = left == null ? (right == null ? 0 : nodes[right].world[13])
                : right == null ? nodes[left].world[13] : Math.min(nodes[left].world[13], nodes[right].world[13]);
        return nodes[human.get("hips")].world[13] - floor;
    }

    private static float lowestFoot(Map<String, Joint> joints, float fallback) {
        Joint left = joints.get("leftFoot");
        Joint right = joints.get("rightFoot");
        if (left == null) return right == null ? fallback : right.world[13];
        return right == null ? left.world[13] : Math.min(left.world[13], right.world[13]);
    }

    private static float[] multiplyMatrix(float[] a, float[] b) {
        float[] output = new float[16];
        for (int column = 0; column < 16; column += 4) {
            for (int row = 0; row < 4; row++) {
                output[column + row] = a[row] * b[column] + a[4 + row] * b[column + 1]
                        + a[8 + row] * b[column + 2] + a[12 + row] * b[column + 3];
            }
        }
        return output;
    }

    private static float[] inverseLinear(float[] matrix) {
        float a = matrix[0], b = matrix[4], c = matrix[8];
        float d = matrix[1], e = matrix[5], f = matrix[9];
        float g = matrix[2], h = matrix[6], i = matrix[10];
        double determinant = (double) a * (e * i - f * h) - (double) b * (d * i - f * g)
                + (double) c * (d * h - e * g);
        if (!Double.isFinite(determinant) || Math.abs(determinant) < 1e-18) return null;
        float reciprocal = (float) (1 / determinant);
        return new float[]{(e * i - f * h) * reciprocal, (f * g - d * i) * reciprocal,
                (d * h - e * g) * reciprocal, (c * h - b * i) * reciprocal, (a * i - c * g) * reciprocal,
                (b * g - a * h) * reciprocal, (b * f - c * e) * reciprocal, (c * d - a * f) * reciprocal,
                (a * e - b * d) * reciprocal};
    }

    private static float[] quaternion(float[] matrix) {
        float[] q = {0, 0, 0, 1};
        float xLength = (float) Math.sqrt(lengthSquared(matrix, 0, 3));
        if (!(xLength > EPSILON)) return q;
        float ax = matrix[0] / xLength, ay = matrix[1] / xLength, az = matrix[2] / xLength;
        float xy = ax * matrix[4] + ay * matrix[5] + az * matrix[6];
        float bx = matrix[4] - xy * ax, by = matrix[5] - xy * ay, bz = matrix[6] - xy * az;
        float yLength = (float) Math.sqrt(bx * bx + by * by + bz * bz);
        if (!(yLength > EPSILON)) return q;
        bx /= yLength;
        by /= yLength;
        bz /= yLength;
        float cx = ay * bz - az * by, cy = az * bx - ax * bz, cz = ax * by - ay * bx;
        float trace = ax + by + cz;
        if (trace > 0) {
            float s = 2 * (float) Math.sqrt(trace + 1);
            q[0] = (bz - cy) / s;
            q[1] = (cx - az) / s;
            q[2] = (ay - bx) / s;
            q[3] = .25f * s;
        } else if (ax >= by && ax >= cz) {
            float s = 2 * (float) Math.sqrt(1 + ax - by - cz);
            q[0] = .25f * s;
            q[1] = (bx + ay) / s;
            q[2] = (cx + az) / s;
            q[3] = (bz - cy) / s;
        } else if (by >= cz) {
            float s = 2 * (float) Math.sqrt(1 + by - ax - cz);
            q[0] = (bx + ay) / s;
            q[1] = .25f * s;
            q[2] = (cy + bz) / s;
            q[3] = (cx - az) / s;
        } else {
            float s = 2 * (float) Math.sqrt(1 + cz - ax - by);
            q[0] = (cx + az) / s;
            q[1] = (cy + bz) / s;
            q[2] = .25f * s;
            q[3] = (ay - bx) / s;
        }
        normalizeQuaternion(q);
        return q;
    }

    private static float[] inverse(float[] q) {
        return new float[]{-q[0], -q[1], -q[2], q[3]};
    }

    private static void multiplyQuaternion(float[] out, float[] a, float[] b) {
        float ax = a[0], ay = a[1], az = a[2], aw = a[3];
        float bx = b[0], by = b[1], bz = b[2], bw = b[3];
        out[0] = aw * bx + ax * bw + ay * bz - az * by;
        out[1] = aw * by - ax * bz + ay * bw + az * bx;
        out[2] = aw * bz + ax * by - ay * bx + az * bw;
        out[3] = aw * bw - ax * bx - ay * by - az * bz;
    }

    private static boolean normalizeQuaternion(float[] q) {
        float size = (float) Math.sqrt(lengthSquared(q, 0, 4));
        if (Float.isFinite(size) && size > EPSILON) {
            for (int i = 0; i < 4; i++) q[i] /= size;
            return true;
        }
        q[0] = q[1] = q[2] = 0;
        q[3] = 1;
        return false;
    }

    private static float lengthSquared(float[] values, int start, int count) {
        float sum = 0;
        for (int i = 0; i < count; i++) sum += values[start + i] * values[start + i];
        return sum;
    }

    private static void rotateColumn(float[] q, float[] from, float[] to, int column) {
        float x = from[column], y = from[column + 1], z = from[column + 2];
        float tx = 2 * (q[1] * z - q[2] * y);
        float ty = 2 * (q[2] * x - q[0] * z);
        float tz = 2 * (q[0] * y - q[1] * x);
        to[column] = x + q[3] * tx + q[1] * tz - q[2] * ty;
        to[column + 1] = y + q[3] * ty + q[2] * tx - q[0] * tz;
        to[column + 2] = z + q[3] * tz + q[0] * ty - q[1] * tx;
    }

    private static void slerp(float[] keys, int a, int b, float fraction, float[] out) {
        float dot = 0;
        for (int i = 0; i < 4; i++) dot += keys[a + i] * keys[b + i];
        float sign = dot >= 0 ? 1 : -1;
        float from = 1 - fraction;
        float to = fraction;
        dot = Math.abs(dot);
        if (dot <= .9995f) {
            double angle = Math.acos(dot);
            double sine = Math.sin(angle);
            from = (float) (Math.sin(angle * from) / sine);
            to = (float) (Math.sin(angle * to) / sine);
        }
        for (int i = 0; i < 4; i++) out[i] = from * keys[a + i] + sign * to * keys[b + i];
        normalizeQuaternion(out);
    }

    private static int checkedIndex(int index, int count) throws IOException {
        if (index < 0 || index >= count) throw invalid("VRMA 动作引用超出了文件范围。");
        return index;
    }

    private static IOException invalid(String message) {
        return new IOException(message);
    }
}
