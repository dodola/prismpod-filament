package com.prismpod.filament;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Resolves VRM spring settings before the glTF node names are replaced for Filament. */
final class VrmClothData {
    private static final int MAX_CHAIN_DEPTH = 64;
    private static final int MAX_CHAINS = 256;
    private static final int MAX_COLLIDERS = 128;

    enum Part { HAIR, SKIRT, ACCESSORY }
    record Vector(float x, float y, float z) {}
    record Collider(String node, Vector offset, Vector tail, float radius) {}
    record Tuning(float stiffness, float drag, Vector gravity, float radius) {}
    record Joint(String node, Tuning tuning) {}
    record Chain(Part part, List<Joint> joints, List<Collider> colliders, boolean extendTip) {}

    static List<Chain> read(JSONObject document, JSONObject extensions, JSONArray nodes,
                            Map<String, String> humanoid, boolean legacy) {
        List<Chain> chains = new ArrayList<>();
        if (legacy) {
            JSONObject vrm = extensions.optJSONObject("VRM");
            readLegacy(chains, vrm.optJSONObject("secondaryAnimation"), nodes);
        } else {
            readModern(chains, extensions.optJSONObject("VRMC_springBone"), nodes);
        }
        Set<Integer> skinned = new HashSet<>();
        JSONArray skins = document.optJSONArray("skins");
        for (int index = 0; index < count(skins); index++) {
            JSONArray joints = object(skins, index).optJSONArray("joints");
            for (int joint = 0; joint < count(joints); joint++) skinned.add(joints.optInt(joint, -1));
        }
        Set<String> human = new HashSet<>(humanoid.values());
        if (needsPart(chains, Part.HAIR)) {
            discover(chains, nodes, nodeIndex(humanoid.get("head")), Part.HAIR, skinned, human,
                    new Tuning(.4f, .28f, new Vector(0, 0, 0), .018f), 0);
        }
        if (needsPart(chains, Part.SKIRT)) {
            discover(chains, nodes, nodeIndex(humanoid.get("hips")), Part.SKIRT, skinned, human,
                    new Tuning(.55f, .26f, new Vector(0, 0, 0), .022f), 0);
        }
        return Collections.unmodifiableList(chains);
    }

    private static void readLegacy(List<Chain> output, JSONObject secondary, JSONArray nodes) {
        if (secondary == null) return;
        JSONArray sourceColliders = secondary.optJSONArray("colliderGroups");
        List<List<Collider>> groups = new ArrayList<>();
        for (int index = 0; index < count(sourceColliders); index++) {
            JSONObject group = object(sourceColliders, index);
            int node = group.optInt("node", -1);
            List<Collider> values = new ArrayList<>();
            if (valid(nodes, node)) {
                JSONArray shapes = group.optJSONArray("colliders");
                for (int shape = 0; shape < count(shapes) && values.size() < MAX_COLLIDERS; shape++) {
                    JSONObject sphere = object(shapes, shape);
                    JSONObject offset = sphere.optJSONObject("offset");
                    // VRM 0.x collider offsets are left-handed, before the model's forward wrapper.
                    Vector center = new Vector(number(offset, "x", 0), number(offset, "y", 0),
                            -number(offset, "z", 0));
                    float radius = number(sphere, "radius", 0);
                    if (radius > 0) values.add(new Collider(VrmAsset.nodeName(node), center, center, radius));
                }
            }
            groups.add(values);
        }
        JSONArray boneGroups = secondary.optJSONArray("boneGroups");
        for (int index = 0; index < count(boneGroups) && output.size() < MAX_CHAINS; index++) {
            JSONObject group = object(boneGroups, index);
            JSONObject direction = group.optJSONObject("gravityDir");
            float power = Math.max(0f, number(group, "gravityPow", 0));
            Tuning tuning = new Tuning(number(group, "stiffiness", 1), number(group, "dragForce", .4f),
                    new Vector(-number(direction, "x", 0) * power, number(direction, "y", -1) * power,
                            -number(direction, "z", 0) * power),
                    number(group, "hitRadius", 0));
            List<Collider> colliders = referenced(groups, group.optJSONArray("colliderGroups"));
            JSONArray roots = group.optJSONArray("bones");
            for (int root = 0; root < count(roots) && output.size() < MAX_CHAINS; root++) {
                int node = roots.optInt(root, -1);
                if (!valid(nodes, node)) continue;
                Part part = part(nodes, node, group.optString("comment", ""));
                addBranches(output, nodes, node, part, tuning, colliders,
                        new ArrayList<>(), new HashSet<>(), null);
            }
        }
    }

    private static void readModern(List<Chain> output, JSONObject extension, JSONArray nodes) {
        if (extension == null) return;
        JSONArray definitions = extension.optJSONArray("colliders");
        List<Collider> shapes = new ArrayList<>();
        for (int index = 0; index < count(definitions); index++) {
            JSONObject collider = object(definitions, index);
            int node = collider.optInt("node", -1);
            JSONObject shape = collider.optJSONObject("shape");
            JSONObject capsule = shape == null ? null : shape.optJSONObject("capsule");
            JSONObject sphere = shape == null ? null : shape.optJSONObject("sphere");
            JSONObject definition = capsule != null ? capsule : sphere;
            float radius = number(definition, "radius", 0);
            if (!valid(nodes, node) || radius <= 0 || definition == null) {
                shapes.add(null);
                continue;
            }
            Vector offset = vector(definition.optJSONArray("offset"), 0f);
            Vector tail = capsule == null ? offset : vector(definition.optJSONArray("tail"), 0f);
            shapes.add(new Collider(VrmAsset.nodeName(node), offset, tail, radius));
        }
        JSONArray definitionsByGroup = extension.optJSONArray("colliderGroups");
        List<List<Collider>> groups = new ArrayList<>();
        for (int index = 0; index < count(definitionsByGroup); index++) {
            JSONArray references = object(definitionsByGroup, index).optJSONArray("colliders");
            List<Collider> colliders = new ArrayList<>();
            for (int item = 0; item < count(references) && colliders.size() < MAX_COLLIDERS; item++) {
                int reference = references.optInt(item, -1);
                if (reference >= 0 && reference < shapes.size() && shapes.get(reference) != null) {
                    colliders.add(shapes.get(reference));
                }
            }
            groups.add(colliders);
        }
        JSONArray springs = extension.optJSONArray("springs");
        for (int index = 0; index < count(springs) && output.size() < MAX_CHAINS; index++) {
            JSONObject spring = object(springs, index);
            JSONArray joints = spring.optJSONArray("joints");
            List<Joint> chain = new ArrayList<>();
            Part part = Part.ACCESSORY;
            for (int link = 0; link < count(joints) && chain.size() < MAX_CHAIN_DEPTH; link++) {
                JSONObject joint = object(joints, link);
                int node = joint.optInt("node", -1);
                if (!valid(nodes, node)) break;
                if (link == 0) part = part(nodes, node, spring.optString("name", ""));
                Vector direction = vector(joint.optJSONArray("gravityDir"), -1f);
                float power = Math.max(0f, number(joint, "gravityPower", 0));
                Tuning tuning = new Tuning(number(joint, "stiffness", 1), number(joint, "dragForce", .5f),
                        new Vector(direction.x * power, direction.y * power, direction.z * power),
                        number(joint, "hitRadius", 0));
                chain.add(new Joint(VrmAsset.nodeName(node), tuning));
            }
            if (chain.size() >= 2) {
                output.add(new Chain(part, chain, referenced(groups, spring.optJSONArray("colliderGroups")), false));
            }
        }
    }

    private static void discover(List<Chain> output, JSONArray nodes, int parent, Part part,
                                 Set<Integer> skinned, Set<String> human, Tuning tuning, int depth) {
        if (!valid(nodes, parent) || depth > 2 || output.size() >= MAX_CHAINS) return;
        JSONArray children = object(nodes, parent).optJSONArray("children");
        for (int index = 0; index < count(children); index++) {
            int node = children.optInt(index, -1);
            if (!valid(nodes, node) || human.contains(VrmAsset.nodeName(node))) continue;
            String name = object(nodes, node).optString("name", "").toLowerCase(Locale.ROOT);
            if (skinned.contains(node) && !name.contains("root") && part(nodes, node, "") == part) {
                addBranches(output, nodes, node, part, tuning, Collections.emptyList(),
                        new ArrayList<>(), new HashSet<>(), skinned);
            } else {
                discover(output, nodes, node, part, skinned, human, tuning, depth + 1);
            }
        }
    }

    private static void addBranches(List<Chain> output, JSONArray nodes, int node, Part part, Tuning tuning,
                                    List<Collider> colliders, List<Joint> path, Set<Integer> visited,
                                    Set<Integer> skinned) {
        if (!valid(nodes, node) || path.size() >= MAX_CHAIN_DEPTH || output.size() >= MAX_CHAINS
                || !visited.add(node)) return;
        path.add(new Joint(VrmAsset.nodeName(node), tuning));
        JSONArray children = object(nodes, node).optJSONArray("children");
        int before = output.size();
        for (int index = 0; index < count(children); index++) {
            int child = children.optInt(index, -1);
            if (skinned != null && !skinned.contains(child)) continue;
            addBranches(output, nodes, child, part, tuning, colliders, path, visited, skinned);
        }
        if (output.size() == before && (skinned == null || path.size() > 1)) {
            String name = object(nodes, node).optString("name", "").toLowerCase(Locale.ROOT);
            boolean extendTip = skinned == null || (!name.endsWith("tip") && !name.endsWith("end"));
            output.add(new Chain(part, new ArrayList<>(path), colliders, extendTip));
        }
        path.remove(path.size() - 1);
        visited.remove(node);
    }

    private static Part part(JSONArray nodes, int node, String group) {
        JSONObject entry = object(nodes, node);
        String name = (entry.optString("name", "") + " " + group).toLowerCase(Locale.ROOT);
        if (name.contains("skirt") || name.contains("スカート")) return Part.SKIRT;
        if (name.contains("hair") || name.contains("髪") || name.contains("n_tail_")) return Part.HAIR;
        return Part.ACCESSORY;
    }

    private static boolean needsPart(List<Chain> chains, Part part) {
        for (Chain chain : chains) if (chain.part == part && chain.joints.size() > 1) return false;
        return true;
    }

    private static List<Collider> referenced(List<List<Collider>> groups, JSONArray refs) {
        Set<Collider> values = new LinkedHashSet<>();
        for (int index = 0; index < count(refs) && values.size() < MAX_COLLIDERS; index++) {
            int reference = refs.optInt(index, -1);
            if (reference >= 0 && reference < groups.size()) values.addAll(groups.get(reference));
        }
        List<Collider> list = new ArrayList<>(values);
        return list.size() > MAX_COLLIDERS ? list.subList(0, MAX_COLLIDERS) : list;
    }

    private static boolean valid(JSONArray objects, int index) {
        return index >= 0 && index < count(objects) && objects.optJSONObject(index) != null;
    }

    private static JSONObject object(JSONArray objects, int index) {
        JSONObject value = objects.optJSONObject(index);
        return value == null ? new JSONObject() : value;
    }

    private static int count(JSONArray objects) {
        return objects == null ? 0 : objects.length();
    }

    private static int nodeIndex(String name) {
        return name == null ? -1 : Integer.parseInt(name.substring("vrm_node_".length()));
    }

    private static float number(JSONObject object, String key, float fallback) {
        float value = object == null ? fallback : (float) object.optDouble(key, fallback);
        return Float.isFinite(value) ? value : fallback;
    }

    private static Vector vector(JSONArray array, float defaultY) {
        if (array == null) return new Vector(0, defaultY, 0);
        float[] values = {(float) array.optDouble(0, 0), (float) array.optDouble(1, defaultY),
                (float) array.optDouble(2, 0)};
        for (int index = 0; index < values.length; index++) {
            if (!Float.isFinite(values[index])) values[index] = index == 1 ? defaultY : 0f;
        }
        return new Vector(values[0], values[1], values[2]);
    }
}
