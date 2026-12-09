package com.prismpod.filament;

import com.google.android.filament.RenderableManager;
import com.google.android.filament.gltfio.FilamentAsset;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Facial controls from VRM presets, with named glTF morphs for converted models. */
final class AvatarExpressions {
    enum Channel {
        BLINK, BLINK_LEFT, BLINK_RIGHT, SMILE, A, I, U, E, O,
        LOOK_LEFT, LOOK_RIGHT, LOOK_UP, LOOK_DOWN
    }

    record Morph(int node, int index, Channel channel, float scale, boolean binary) {}

    record Definition(List<Morph> morphs, Map<Integer, float[]> defaults, boolean boneLook) {
        Definition remap(JSONArray nodes, Map<Integer, List<Integer>> targets) {
            List<Morph> mapped = new ArrayList<>();
            for (Morph morph : morphs) {
                List<Integer> subset = targets.get(nodes.optJSONObject(morph.node).optInt("mesh", -1));
                int index = subset == null ? morph.index : subset.indexOf(morph.index);
                if (index >= 0) mapped.add(new Morph(morph.node, index, morph.channel, morph.scale, morph.binary));
            }
            return new Definition(mapped, defaults, boneLook);
        }
    }

    private static final class Mesh {
        final int entity;
        final float[] defaults;
        final float[] weights;
        final float[] applied;
        final List<Morph> morphs = new ArrayList<>();

        Mesh(int entity, int count, float[] defaults) {
            this.entity = entity;
            this.defaults = defaults == null ? new float[count] : Arrays.copyOf(defaults, count);
            weights = new float[count];
            applied = this.defaults.clone();
        }
    }

    private final RenderableManager renderer;
    private final List<Mesh> meshes;
    private final float[] signals = new float[Channel.values().length];

    static Definition read(JSONObject vrm, boolean legacy, JSONArray nodes, JSONArray meshes,
                           boolean hasEyes) throws JSONException {
        JSONObject gaze = vrm.optJSONObject(legacy ? "firstPerson" : "lookAt");
        boolean boneLook = hasEyes && (gaze == null || !"expression".equalsIgnoreCase(
                gaze.optString(legacy ? "lookAtTypeName" : "type").replace("BlendShape", "expression")));
        List<Morph> morphs = new ArrayList<>();
        if (legacy) {
            JSONObject master = vrm.optJSONObject("blendShapeMaster");
            JSONArray groups = master == null ? null : master.optJSONArray("blendShapeGroups");
            for (int index = 0; index < size(groups); index++) {
                JSONObject group = groups.getJSONObject(index);
                Channel channel = channel(group.optString("presetName"));
                addGroup(morphs, channel, group, nodes, meshes, true, boneLook);
            }
        } else {
            JSONObject expressions = vrm.optJSONObject("expressions");
            JSONObject presets = expressions == null ? null : expressions.optJSONObject("preset");
            if (presets != null) {
                for (Iterator<String> keys = presets.keys(); keys.hasNext();) {
                    String key = keys.next();
                    addGroup(morphs, channel(key), presets.getJSONObject(key), nodes, meshes, false, boneLook);
                }
            }
        }

        Set<Channel> declared = EnumSet.noneOf(Channel.class);
        for (Morph morph : morphs) declared.add(morph.channel);
        for (int node = 0; node < nodes.length(); node++) {
            JSONObject mesh = at(meshes, nodes.getJSONObject(node).optInt("mesh", -1));
            if (mesh == null) continue;
            JSONArray names = names(mesh);
            for (int target = 0; target < size(names); target++) {
                Channel channel = channel(names.optString(target).replaceFirst("^\\d+\\.", ""));
                if (supported(channel, boneLook) && !declared.contains(channel)
                        && hasTarget(mesh, target)) {
                    morphs.add(new Morph(node, target, channel, 1f, false));
                }
            }
        }
        if (morphs.stream().anyMatch(morph -> morph.channel == Channel.BLINK)) {
            morphs.removeIf(morph -> morph.channel == Channel.BLINK_LEFT || morph.channel == Channel.BLINK_RIGHT);
        }
        Map<Integer, float[]> defaults = new LinkedHashMap<>();
        for (Morph morph : morphs) {
            JSONObject node = nodes.getJSONObject(morph.node);
            JSONArray weights = node.optJSONArray("weights");
            if (weights == null) weights = at(meshes, node.optInt("mesh", -1)).optJSONArray("weights");
            if (weights == null || defaults.containsKey(morph.node)) continue;
            float[] values = new float[weights.length()];
            for (int index = 0; index < values.length; index++) values[index] = (float) weights.optDouble(index, 0);
            defaults.put(morph.node, values);
        }
        return new Definition(morphs, defaults, boneLook);
    }

    private static void addGroup(List<Morph> output, Channel channel, JSONObject group, JSONArray nodes,
                                 JSONArray meshes, boolean legacy, boolean boneLook) {
        if (!supported(channel, boneLook)) return;
        JSONArray binds = group.optJSONArray(legacy ? "binds" : "morphTargetBinds");
        boolean binary = group.optBoolean("isBinary");
        for (int index = 0; index < size(binds); index++) {
            JSONObject bind = binds.optJSONObject(index);
            if (bind == null) continue;
            int target = bind.optInt("index", -1);
            float weight = (float) bind.optDouble("weight", legacy ? 100 : 1) / (legacy ? 100 : 1);
            if (target < 0 || !Float.isFinite(weight) || weight <= 0f) continue;
            weight = Math.min(1f, weight);
            int match = bind.optInt(legacy ? "mesh" : "node", -1);
            if (match < 0) continue;
            if (legacy) {
                if (!hasTarget(at(meshes, match), target)) continue;
                for (int node = 0; node < nodes.length(); node++) {
                    if (nodes.optJSONObject(node).optInt("mesh", -1) == match) {
                        output.add(new Morph(node, target, channel, weight, binary));
                    }
                }
            } else {
                JSONObject node = at(nodes, match);
                if (node != null && hasTarget(at(meshes, node.optInt("mesh", -1)), target)) {
                    output.add(new Morph(match, target, channel, weight, binary));
                }
            }
        }
    }

    private static boolean supported(Channel channel, boolean boneLook) {
        return channel != null && (!boneLook || channel.ordinal() < Channel.LOOK_LEFT.ordinal());
    }

    private static Channel channel(String raw) {
        return switch (raw.trim().toLowerCase(Locale.ROOT).replace("_", "")) {
            case "blink", "まばたき" -> Channel.BLINK;
            case "blinkl", "blinkleft", "ウィンク" -> Channel.BLINK_LEFT;
            case "blinkr", "blinkright", "ウィンク右" -> Channel.BLINK_RIGHT;
            case "happy", "joy", "smile", "ワ" -> Channel.SMILE;
            case "a", "aa", "あ" -> Channel.A;
            case "i", "ih", "い" -> Channel.I;
            case "u", "ou", "う" -> Channel.U;
            case "e", "ee", "え" -> Channel.E;
            case "o", "oh", "お" -> Channel.O;
            case "lookleft" -> Channel.LOOK_LEFT;
            case "lookright" -> Channel.LOOK_RIGHT;
            case "lookup" -> Channel.LOOK_UP;
            case "lookdown" -> Channel.LOOK_DOWN;
            default -> null;
        };
    }

    private static boolean hasTarget(JSONObject mesh, int target) {
        if (mesh == null || target < 0) return false;
        JSONArray primitives = mesh.optJSONArray("primitives");
        JSONObject first = at(primitives, 0);
        return first != null && target < size(first.optJSONArray("targets"));
    }

    private static JSONArray names(JSONObject mesh) {
        JSONObject extras = mesh.optJSONObject("extras");
        JSONArray names = extras == null ? null : extras.optJSONArray("targetNames");
        if (names != null) return names;
        JSONObject primitive = at(mesh.optJSONArray("primitives"), 0);
        extras = primitive == null ? null : primitive.optJSONObject("extras");
        return extras == null ? null : extras.optJSONArray("targetNames");
    }

    private static JSONObject at(JSONArray array, int index) {
        return array == null || index < 0 ? null : array.optJSONObject(index);
    }

    private static int size(JSONArray array) {
        return array == null ? 0 : array.length();
    }

    AvatarExpressions(RenderableManager renderer, FilamentAsset model, Definition definition) {
        this.renderer = renderer;
        Map<Integer, Mesh> targets = new LinkedHashMap<>();
        for (Morph morph : definition.morphs) {
            int entity = model.getFirstEntityByName(VrmAsset.nodeName(morph.node));
            int instance = renderer.getInstance(entity);
            if (instance == 0) continue;
            int count = renderer.getMorphTargetCount(instance);
            if (morph.index >= count) continue;
            targets.computeIfAbsent(entity,
                    key -> new Mesh(key, count, definition.defaults.get(morph.node))).morphs.add(morph);
        }
        meshes = new ArrayList<>(targets.values());
    }

    int boundCount() {
        int count = 0;
        for (Mesh mesh : meshes) count += mesh.morphs.size();
        return count;
    }

    void apply(float blink, float smile, float yaw, float pitch, Channel vowel, float mouth) {
        Arrays.fill(signals, 0);
        signals[Channel.BLINK.ordinal()] = blink;
        signals[Channel.BLINK_LEFT.ordinal()] = blink;
        signals[Channel.BLINK_RIGHT.ordinal()] = blink;
        signals[Channel.SMILE.ordinal()] = smile;
        signals[Channel.LOOK_LEFT.ordinal()] = Math.max(0f, -yaw);
        signals[Channel.LOOK_RIGHT.ordinal()] = Math.max(0f, yaw);
        signals[Channel.LOOK_UP.ordinal()] = Math.max(0f, pitch);
        signals[Channel.LOOK_DOWN.ordinal()] = Math.max(0f, -pitch);
        if (vowel != null) signals[vowel.ordinal()] = mouth;
        for (Mesh mesh : meshes) {
            System.arraycopy(mesh.defaults, 0, mesh.weights, 0, mesh.weights.length);
            for (Morph morph : mesh.morphs) {
                float value = signals[morph.channel.ordinal()];
                if (morph.binary) value = value < .5f ? 0f : 1f;
                mesh.weights[morph.index] = Math.max(mesh.weights[morph.index], value * morph.scale);
            }
            if (Arrays.equals(mesh.applied, mesh.weights)) continue;
            int instance = renderer.getInstance(mesh.entity);
            if (instance == 0) continue;
            renderer.setMorphWeights(instance, mesh.weights, 0);
            System.arraycopy(mesh.weights, 0, mesh.applied, 0, mesh.weights.length);
        }
    }
}
