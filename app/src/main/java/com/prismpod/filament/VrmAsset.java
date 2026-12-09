package com.prismpod.filament;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Prepares a self-contained VRM for gltfio, retaining geometry and bounding image decode size. */
final class VrmAsset {
    static final int MAX_BYTES = 48 * 1024 * 1024;
    private static final int GLB_MAGIC = 0x46546c67;
    private static final int GLB_JSON = 0x4e4f534a;
    private static final int GLB_BIN = 0x004e4942;
    private static final String UNLIT = "KHR_materials_unlit";
    enum MaterialProfile { PBR, STUDIO, UNLIT }

    record Prepared(
            ByteBuffer glb, String name, Map<String, String> humanoid, List<VrmClothData.Chain> cloth,
            AvatarExpressions.Definition expressions) {
        Prepared {
            humanoid = Collections.unmodifiableMap(new LinkedHashMap<>(humanoid));
        }
    }

    private VrmAsset() {}

    static Prepared prepare(ByteBuffer raw) throws IOException {
        return prepare(raw, false);
    }

    static Prepared prepare(ByteBuffer raw, boolean skipInactiveMorphs) throws IOException {
        return prepare(raw, skipInactiveMorphs, MaterialProfile.PBR);
    }

    static Prepared prepare(ByteBuffer raw, boolean skipInactiveMorphs, MaterialProfile profile)
            throws IOException {
        return prepare(raw, skipInactiveMorphs, profile, false);
    }

    static Prepared prepare(ByteBuffer raw, boolean skipInactiveMorphs, MaterialProfile profile, boolean bundled)
            throws IOException {
        return prepare(raw, skipInactiveMorphs, profile, bundled, null);
    }

    static Prepared prepare(ByteBuffer raw, boolean skipInactiveMorphs, MaterialProfile profile, boolean bundled,
            ByteBuffer hairVisibility) throws IOException {
        if (raw == null || raw.remaining() < 28 || raw.remaining() > MAX_BYTES) {
            throw new IOException("模型大小超出可加载范围。");
        }
        ByteBuffer input = raw.slice().order(ByteOrder.LITTLE_ENDIAN);
        final int totalSize = input.remaining();
        if (input.getInt() != GLB_MAGIC || input.getInt() != 2 || input.getInt() != totalSize) {
            throw new IOException("请选择 GLB 2.0 格式的 VRM 文件。");
        }
        int jsonLength = input.getInt();
        if (input.getInt() != GLB_JSON || jsonLength <= 0
                || (jsonLength % 4) != 0 || jsonLength > input.remaining() - 8) {
            throw new IOException("模型的 GLB JSON 区块无效。");
        }
        byte[] json = new byte[jsonLength];
        input.get(json);
        int binaryLength = input.getInt();
        if (input.getInt() != GLB_BIN || (binaryLength % 4) != 0
                || binaryLength != input.remaining()) {
            throw new IOException("模型的 GLB 二进制区块无效。");
        }
        ByteBuffer binary = input.slice();

        try {
            JSONObject document = new JSONObject(new String(json, StandardCharsets.UTF_8));
            JSONObject extensions = document.getJSONObject("extensions");
            JSONObject legacy = extensions.optJSONObject("VRM");
            JSONObject modern = extensions.optJSONObject("VRMC_vrm");
            if (legacy == null && modern == null) throw new IOException("此文件缺少 VRM 角色信息。");
            validateEmbeddedBuffers(document, binaryLength);

            JSONArray nodes = document.getJSONArray("nodes");
            JSONObject vrm = modern != null ? modern : legacy;
            boolean isLegacy = modern == null;
            selectBundledDraws(document, bundled && profile == MaterialProfile.STUDIO);
            String name = avatarName(vrm, isLegacy);
            Map<String, String> humanoid = readHumanoid(vrm, isLegacy, nodes.length());
            List<VrmClothData.Chain> cloth = VrmClothData.read(document, extensions, nodes, humanoid, isLegacy);
            AvatarExpressions.Definition expressions = AvatarExpressions.read(vrm, isLegacy, nodes,
                    document.optJSONArray("meshes"), humanoid.containsKey("leftEye") || humanoid.containsKey("rightEye"));

            repairSkinRoots(document, nodes);
            renameNodes(nodes);
            if (skipInactiveMorphs) expressions = keepActiveMorphs(document, nodes, expressions);
            if (isLegacy) {
                addForwardParent(document, nodes);
                stripLegacyMToonVertexColors(document, legacy);
            }
            approximateMaterials(document, isLegacy ? legacy : null, name, profile);
            selectStudioNormals(document, profile);
            stripVrmExtensions(document);
            EmbeddedTextures.BinaryPayload payload = EmbeddedTextures.prepare(document, binary);
            if (hairVisibility != null && profile == MaterialProfile.STUDIO) {
                payload = HairVisibility.attach(document, payload, hairVisibility, totalSize);
            }
            return new Prepared(encodeGlb(document, payload), name, humanoid, cloth, expressions);
        } catch (JSONException invalidJson) {
            throw new IOException("模型的 VRM 结构不完整。", invalidJson);
        }
    }

    private static AvatarExpressions.Definition keepActiveMorphs(JSONObject document, JSONArray nodes,
            AvatarExpressions.Definition expressions) throws JSONException {
        JSONArray meshes = document.optJSONArray("meshes");
        if (size(meshes) == 0) return expressions;
        boolean[] protectedMeshes = new boolean[meshes.length()];
        for (int index = 0; index < nodes.length(); index++) {
            JSONObject node = nodes.getJSONObject(index);
            int mesh = node.optInt("mesh", -1);
            if (exists(mesh, meshes.length()) && !zeroWeights(node)) protectedMeshes[mesh] = true;
        }

        JSONArray animations = document.optJSONArray("animations");
        for (int index = 0; index < size(animations); index++) {
            JSONArray channels = animations.getJSONObject(index).getJSONArray("channels");
            for (int channelIndex = 0; channelIndex < channels.length(); channelIndex++) {
                JSONObject target = channels.getJSONObject(channelIndex).getJSONObject("target");
                String path = target.optString("path");
                if ("translation".equals(path) || "rotation".equals(path) || "scale".equals(path)) continue;
                // A pointer or another extension target can also animate morphs. Preserve
                // every mesh when the channel is not a known core node property.
                if (!"weights".equals(path)) return expressions;
                int node = target.optInt("node", -1);
                if (!exists(node, nodes.length())) return expressions;
                int mesh = nodes.getJSONObject(node).optInt("mesh", -1);
                if (!exists(mesh, meshes.length())) return expressions;
                protectedMeshes[mesh] = true;
            }
        }

        Map<Integer, TreeSet<Integer>> used = new LinkedHashMap<>();
        for (AvatarExpressions.Morph morph : expressions.morphs()) {
            int mesh = nodes.getJSONObject(morph.node()).optInt("mesh", -1);
            used.computeIfAbsent(mesh, key -> new TreeSet<>()).add(morph.index());
        }
        Map<Integer, List<Integer>> subsets = new LinkedHashMap<>();
        for (int index = 0; index < meshes.length(); index++) {
            JSONObject mesh = meshes.getJSONObject(index);
            if (protectedMeshes[index] || !zeroWeights(mesh)) continue;
            JSONArray primitives = mesh.getJSONArray("primitives");
            TreeSet<Integer> retained = used.get(index);
            List<Integer> subset = retained == null ? Collections.emptyList() : new ArrayList<>(retained);
            boolean compatible = true;
            boolean hasTargets = false;
            for (int primitive = 0; primitive < primitives.length(); primitive++) {
                JSONArray original = primitives.getJSONObject(primitive).optJSONArray("targets");
                if (size(original) > 0) hasTargets = true;
                if (retained != null && size(original) <= retained.last()) {
                    compatible = false;
                    break;
                }
            }
            if (!compatible || !hasTargets) continue;
            for (int primitive = 0; primitive < primitives.length(); primitive++) {
                JSONObject part = primitives.getJSONObject(primitive);
                if (subset.isEmpty()) part.remove("targets");
                else part.put("targets", selectTargets(part.getJSONArray("targets"), subset));
                trimTargetNames(part, subset);
            }
            subsets.put(index, subset);
            mesh.remove("weights");
            trimTargetNames(mesh, subset);
        }
        for (int index = 0; index < nodes.length(); index++) {
            JSONObject node = nodes.getJSONObject(index);
            int mesh = node.optInt("mesh", -1);
            if (subsets.containsKey(mesh)) node.remove("weights");
        }
        return expressions.remap(nodes, subsets);
    }

    private static JSONArray selectTargets(JSONArray original, List<Integer> subset) throws JSONException {
        JSONArray selected = new JSONArray();
        for (int index : subset) selected.put(original.get(index));
        return selected;
    }

    private static void trimTargetNames(JSONObject owner, List<Integer> subset) throws JSONException {
        JSONObject extras = owner.optJSONObject("extras");
        if (extras == null) return;
        JSONArray names = extras.optJSONArray("targetNames");
        if (subset.isEmpty() || size(names) <= subset.get(subset.size() - 1)) extras.remove("targetNames");
        else extras.put("targetNames", selectTargets(names, subset));
    }

    private static boolean zeroWeights(JSONObject owner) {
        if (!owner.has("weights")) return true;
        JSONArray weights = owner.optJSONArray("weights");
        if (weights == null) return false;
        for (int index = 0; index < weights.length(); index++) {
            if (!(weights.opt(index) instanceof Number value) || value.doubleValue() != 0) return false;
        }
        return true;
    }

    private static void stripLegacyMToonVertexColors(JSONObject document, JSONObject legacy)
            throws JSONException {
        JSONArray materials = legacy.optJSONArray("materialProperties");
        JSONArray meshes = document.optJSONArray("meshes");
        for (int mesh = 0; mesh < size(meshes); mesh++) {
            JSONArray primitives = meshes.getJSONObject(mesh).getJSONArray("primitives");
            for (int index = 0; index < primitives.length(); index++) {
                JSONObject primitive = primitives.getJSONObject(index);
                int materialIndex = primitive.optInt("material", -1);
                if (!exists(materialIndex, size(materials))) continue;
                JSONObject material = materials.optJSONObject(materialIndex);
                if (material == null || !"VRM/MToon".equals(material.optString("shader"))) continue;

                JSONObject extensions = primitive.optJSONObject("extensions");
                if (extensions != null && extensions.has("KHR_materials_variants")) continue;
                // Legacy MToon samples the albedo texture directly. Core glTF multiplies
                // COLOR_0 into albedo, which can expose the source model's control colors.
                primitive.getJSONObject("attributes").remove("COLOR_0");
                JSONObject draco = extensions == null
                        ? null : extensions.optJSONObject("KHR_draco_mesh_compression");
                JSONObject compressedAttributes = draco == null ? null : draco.optJSONObject("attributes");
                if (compressedAttributes != null) compressedAttributes.remove("COLOR_0");
            }
        }
    }

    private static void validateEmbeddedBuffers(JSONObject document, int binaryLength)
            throws JSONException, IOException {
        JSONArray buffers = document.getJSONArray("buffers");
        JSONObject buffer = buffers.getJSONObject(0);
        long dataLength = buffer.getLong("byteLength");
        if (buffers.length() != 1 || buffer.has("uri") || dataLength < 0
                || dataLength > binaryLength || binaryLength - dataLength > 3) {
            throw new IOException("模型必须内嵌一个完整的 GLB 缓冲区。");
        }
        JSONArray views = document.optJSONArray("bufferViews");
        for (int index = 0; index < size(views); index++) {
            JSONObject view = views.getJSONObject(index);
            long offset = view.optLong("byteOffset", 0);
            long length = view.getLong("byteLength");
            if (view.getInt("buffer") != 0 || length < 0 || offset < 0
                    || offset > dataLength || length > dataLength - offset) {
                throw new IOException("模型包含越界的 GLB 缓冲视图。");
            }
        }
        JSONArray images = document.optJSONArray("images");
        for (int index = 0; index < size(images); index++) {
            JSONObject image = images.getJSONObject(index);
            int viewIndex = image.optInt("bufferView", -1);
            if (image.has("uri") || !exists(viewIndex, size(views))) {
                throw new IOException("模型贴图必须内嵌在 VRM 文件中。");
            }
        }
    }

    private static String avatarName(JSONObject vrm, boolean legacy) {
        JSONObject meta = vrm.optJSONObject("meta");
        String name = meta == null ? "" : meta.optString(legacy ? "title" : "name", "").trim();
        return name.isEmpty() ? "未命名角色" : name;
    }

    private static Map<String, String> readHumanoid(JSONObject vrm, boolean legacy, int nodeCount)
            throws JSONException {
        Map<String, String> result = new LinkedHashMap<>();
        JSONObject humanoid = vrm.optJSONObject("humanoid");
        if (humanoid == null) return result;

        if (legacy) {
            JSONArray bones = humanoid.optJSONArray("humanBones");
            for (int index = 0; index < size(bones); index++) {
                JSONObject bone = bones.getJSONObject(index);
                addBone(result, bone.optString("bone"), bone.optInt("node", -1), nodeCount);
            }
        } else {
            JSONObject bones = humanoid.optJSONObject("humanBones");
            if (bones == null) return result;
            Iterator<String> names = bones.keys();
            while (names.hasNext()) {
                String name = names.next();
                JSONObject bone = bones.getJSONObject(name);
                addBone(result, name, bone.optInt("node", -1), nodeCount);
            }
        }
        return result;
    }

    private static void addBone(Map<String, String> map, String bone, int index, int nodeCount) {
        if (!bone.isEmpty() && exists(index, nodeCount)) map.put(bone, nodeName(index));
    }

    private static void renameNodes(JSONArray nodes) throws JSONException {
        for (int index = 0; index < nodes.length(); index++) {
            nodes.getJSONObject(index).put("name", nodeName(index));
        }
    }

    private static void repairSkinRoots(JSONObject document, JSONArray nodes)
            throws JSONException, IOException {
        JSONArray skins = document.optJSONArray("skins");
        if (size(skins) == 0) return;
        int[] parents = new int[nodes.length()];
        Arrays.fill(parents, -1);
        for (int index = 0; index < nodes.length(); index++) {
            JSONArray children = nodes.getJSONObject(index).optJSONArray("children");
            for (int childIndex = 0; childIndex < size(children); childIndex++) {
                int child = children.getInt(childIndex);
                if (!exists(child, parents.length) || parents[child] != -1) {
                    throw new IOException("模型的骨架节点层级无效。");
                }
                parents[child] = index;
            }
        }
        for (int index = 0; index < skins.length(); index++) {
            JSONObject skin = skins.getJSONObject(index);
            if (!skin.has("skeleton")) continue;
            JSONArray joints = skin.getJSONArray("joints");
            if (joints.length() == 0) continue;
            int root = skin.optInt("skeleton", -1);
            if (isCommonRoot(root, joints, parents)) continue;
            // Some exporters point this optional hint at only part of the joint tree.
            // Preserve the actual skin joints and inverse-bind matrices.
            root = joints.getInt(0);
            for (int remaining = parents.length; exists(root, parents.length) && remaining > 0; remaining--) {
                if (isCommonRoot(root, joints, parents)) {
                    skin.put("skeleton", root);
                    break;
                }
                root = parents[root];
            }
            if (!isCommonRoot(root, joints, parents)) skin.remove("skeleton");
        }
    }

    private static boolean isCommonRoot(int root, JSONArray joints, int[] parents)
            throws JSONException {
        if (!exists(root, parents.length)) return false;
        for (int index = 0; index < joints.length(); index++) {
            int joint = joints.getInt(index);
            int remaining = parents.length;
            while (exists(joint, parents.length) && joint != root && remaining-- > 0) {
                joint = parents[joint];
            }
            if (joint != root) return false;
        }
        return true;
    }

    static String nodeName(int index) {
        return "vrm_node_" + index;
    }

    private static void addForwardParent(JSONObject document, JSONArray nodes)
            throws JSONException, IOException {
        JSONArray scenes = document.getJSONArray("scenes");
        int nodeCount = nodes.length();
        // A single scene can share one parent. With multiple scenes, wrap each original root
        // once so a node shared by scenes still has only one parent in the glTF graph.
        Map<Integer, Integer> wrapped = new LinkedHashMap<>();
        for (int index = 0; index < scenes.length(); index++) {
            JSONObject scene = scenes.getJSONObject(index);
            JSONArray originalRoots = scene.optJSONArray("nodes");
            if (size(originalRoots) == 0) continue;
            JSONArray roots = new JSONArray();
            for (int root = 0; root < originalRoots.length(); root++) {
                int node = originalRoots.getInt(root);
                if (!exists(node, nodeCount)) throw new IOException("模型场景引用了无效节点。");
                if (scenes.length() == 1) continue;
                Integer parent = wrapped.get(node);
                if (parent == null) {
                    parent = addReversedNode(nodes, new JSONArray().put(node));
                    wrapped.put(node, parent);
                }
                roots.put(parent);
            }
            if (scenes.length() == 1) roots.put(addReversedNode(nodes, originalRoots));
            scene.put("nodes", roots);
        }
    }

    private static int addReversedNode(JSONArray nodes, JSONArray children) throws JSONException {
        int index = nodes.length();
        JSONObject parent = new JSONObject();
        parent.put("name", nodeName(index));
        parent.put("children", children);
        parent.put("rotation", new JSONArray().put(0).put(1).put(0).put(0));
        nodes.put(parent);
        return index;
    }

    /**
     * Keeps authored albedo and alpha modes. The mobile shader can also use tangent-space
     * normals sampled on the same UV set as the base texture.
     */
    private static void approximateMaterials(
            JSONObject document, JSONObject legacy, String avatar, MaterialProfile profile)
            throws JSONException {
        JSONArray materials = document.optJSONArray("materials");
        JSONArray vrmProperties = legacy == null ? null : legacy.optJSONArray("materialProperties");
        int textureCount = size(document.optJSONArray("textures"));
        boolean hasUnlit = false;
        for (int index = 0; index < size(materials); index++) {
            JSONObject material = materials.getJSONObject(index);
            JSONObject extras = material.optJSONObject("extensions");
            JSONObject properties = vrmProperties == null ? null : vrmProperties.optJSONObject(index);
            boolean legacyMtoon = properties != null && "VRM/MToon".equals(properties.optString("shader"));
            boolean modernMtoon = extras != null && extras.has("VRMC_materials_mtoon");
            if (legacyMtoon || modernMtoon) {
                JSONObject pbr = material.optJSONObject("pbrMetallicRoughness");
                if (pbr == null) {
                    pbr = new JSONObject();
                    material.put("pbrMetallicRoughness", pbr);
                }
                String name = material.optString("name").toLowerCase(Locale.ROOT);
                pbr.put("metallicFactor", 0);
                pbr.put("roughnessFactor", roughness(name, avatar));
                if (legacyMtoon) addLegacyMaterial(pbr, material, properties, textureCount);
                // These separate print and catchlight meshes use the PNG alpha as coverage.
                if ("PDF2nd Hatsune Miku V3".equals(avatar) && (name.equals("1.zaishitsu2")
                        || name.equals("2.zaishitsu3") || name.equals("17.eyelight"))) {
                    material.put("alphaMode", "BLEND");
                }
                boolean studio = profile == MaterialProfile.STUDIO && supportsStudio(pbr, extras, textureCount);
                if (facialDecal(name) || (profile != MaterialProfile.PBR && !studio)) {
                    if (extras == null) {
                        extras = new JSONObject();
                        material.put("extensions", extras);
                    }
                    if (extras.optJSONObject(UNLIT) == null) extras.put(UNLIT, new JSONObject());
                    pbr.remove("metallicRoughnessTexture");
                    material.remove("normalTexture");
                    material.remove("occlusionTexture");
                    material.remove("emissiveTexture");
                    material.remove("emissiveFactor");
                } else if (extras != null) {
                    extras.remove(UNLIT);
                }
                if (studio && !facialDecal(name)) {
                    material.put("name", studioLabel(name, avatar));
                    pbr.remove("metallicRoughnessTexture");
                    if (!simpleTexture(material.optJSONObject("normalTexture"), textureCount)) {
                        material.remove("normalTexture");
                    }
                    material.remove("occlusionTexture");
                    material.remove("emissiveTexture");
                }
            }
            hasUnlit |= extras != null && extras.has(UNLIT);
        }
        stripExtensionNames(document, "extensionsUsed", hasUnlit);
        stripExtensionNames(document, "extensionsRequired", hasUnlit);
        if (hasUnlit) declareUnlit(document);
    }

    private static boolean supportsStudio(JSONObject pbr, JSONObject extensions, int textures) {
        if (!simpleTexture(pbr.optJSONObject("baseColorTexture"), textures)) return false;
        if (extensions == null) return true;
        var names = extensions.keys();
        while (names.hasNext()) {
            String name = names.next();
            if (!name.equals(UNLIT) && !name.equals("VRMC_materials_mtoon")) return false;
        }
        return true;
    }

    private static boolean simpleTexture(JSONObject texture, int textures) {
        return texture != null && exists(texture.optInt("index", -1), textures)
                && texture.optInt("texCoord") == 0 && !texture.has("extensions");
    }

    private static void selectBundledDraws(JSONObject document, boolean useStudioDraws) throws JSONException {
        JSONArray meshes = document.optJSONArray("meshes");
        for (int i = 0; i < size(meshes); i++) {
            JSONObject mesh = meshes.getJSONObject(i);
            JSONObject extras = mesh.optJSONObject("extras");
            Object draws = extras == null ? null : extras.remove("prismStudioPrimitives");
            if (useStudioDraws && draws instanceof JSONArray list && list.length() > 0) mesh.put("primitives", list);
        }
    }

    private static void selectStudioNormals(JSONObject document, MaterialProfile profile) throws JSONException {
        JSONArray meshes = document.optJSONArray("meshes"), materials = document.optJSONArray("materials");
        JSONArray accessors = document.optJSONArray("accessors");
        Map<Integer, Integer> bakedMaterials = new LinkedHashMap<>();
        for (int m = 0; m < size(meshes); m++) {
            JSONArray primitives = meshes.getJSONObject(m).getJSONArray("primitives");
            for (int i = 0; i < primitives.length(); i++) {
                JSONObject primitive = primitives.getJSONObject(i);
                JSONObject attrs = primitive.getJSONObject("attributes");
                Object baked = attrs.remove("_PRISM_NORMAL");
                if (!(baked instanceof Number index) || profile != MaterialProfile.STUDIO
                        || size(primitive.optJSONArray("targets")) != 0 || accessors == null || materials == null) continue;
                JSONObject normal = accessors.optJSONObject(index.intValue());
                JSONObject positions = accessors.optJSONObject(attrs.optInt("POSITION", -1));
                int slot = primitive.optInt("material", -1);
                JSONObject original = materials.optJSONObject(slot);
                if (normal == null || positions == null || original == null
                        || normal.optInt("componentType") != 5126 || !"VEC3".equals(normal.optString("type"))
                        || normal.optInt("count") != positions.optInt("count") || !original.has("normalTexture")
                        || !original.optString("name").startsWith(AvatarStudioMaterials.PREFIX)) continue;
                Integer variant = bakedMaterials.get(slot);
                if (variant == null) {
                    JSONObject copy = new JSONObject(original.toString());
                    copy.remove("normalTexture");
                    variant = materials.length();
                    materials.put(copy);
                    bakedMaterials.put(slot, variant);
                }
                attrs.put("NORMAL", index.intValue());
                attrs.remove("TANGENT");
                primitive.put("material", variant);
            }
        }
    }

    private static boolean facialDecal(String name) {
        return name.contains("eye") || name.contains("iris") || name.contains("lash")
                || name.contains("whisker") || name.contains("mouth") || name.contains("teeth");
    }

    private static String studioLabel(String name, String avatar) {
        // The supplied avatars lay out their hair strands along the V axis.
        if ("Raki Kazuki".equals(avatar)) {
            if (name.equals("raki_hair_front") || name.equals("raki_hair_back")) return AvatarStudioMaterials.FIBER + name;
            if (name.equals("raki_cloth_dress")) return AvatarStudioMaterials.WARDROBE + name;
        } else if ("PDF2nd Hatsune Miku V3".equals(avatar)) {
            if (mikuHair(name)) return AvatarStudioMaterials.RIBBON + name;
            if (name.equals("12.zaishitsu15")) return AvatarStudioMaterials.BLOUSE + name;
        }
        return AvatarStudioMaterials.STANDARD + name;
    }

    private static boolean mikuHair(String name) {
        return switch (name) {
            case "5.zaishitsu8", "11.zaishitsu14", "14.zaishitsu17", "15.zaishitsu18" -> true;
            default -> false;
        };
    }

    private static float roughness(String name, String avatar) {
        if ("PDF2nd Hatsune Miku V3".equals(avatar)) {
            // This avatar uses numbered material names. The mesh assigns them to these surfaces.
            if (mikuHair(name)) return .52f;
            switch (name) {
                case "12.zaishitsu15":
                    return .93f; // White blouse; the studio shader handles its satin tie island.
                case "1.zaishitsu2", "9.zaishitsu12", "10.zaishitsu13":
                    return .47f; // Gauntlets, trim, and boots.
                case "4.zaishitsu7", "6.zaishitsu9":
                    return .76f; // Bare arms, knees, and hands.
                default:
                    break;
            }
        }
        if (name.contains("hair")) return .52f;
        if (name.contains("skin") || name.contains("face")) return .76f;
        if (name.contains("shoe") || name.contains("leather") || name.contains("vinyl")
                || name.contains("boot")) return .48f;
        return .84f;
    }

    private static void declareUnlit(JSONObject document) throws JSONException {
        JSONArray used = document.optJSONArray("extensionsUsed");
        if (used == null) {
            used = new JSONArray();
            document.put("extensionsUsed", used);
        }
        for (int index = 0; index < used.length(); index++) {
            if (UNLIT.equals(used.getString(index))) return;
        }
        used.put(UNLIT);
    }

    private static void addLegacyMaterial(
            JSONObject pbr, JSONObject material, JSONObject properties, int textureCount)
            throws JSONException {
        JSONObject numbers = properties.optJSONObject("floatProperties");
        JSONObject colors = properties.optJSONObject("vectorProperties");
        JSONObject maps = properties.optJSONObject("textureProperties");
        if (!pbr.has("baseColorFactor") && colors != null && colors.optJSONArray("_Color") != null) {
            JSONArray color = colors.getJSONArray("_Color");
            pbr.put("baseColorFactor", new JSONArray()
                    .put(linear(component(color, 0, 1))).put(linear(component(color, 1, 1)))
                    .put(linear(component(color, 2, 1))).put(unit(component(color, 3, 1))));
        }
        if (maps != null) {
            addTextureIfMissing(pbr, "baseColorTexture", maps.optInt("_MainTex", -1), textureCount);
            addTextureIfMissing(material, "normalTexture", maps.optInt("_BumpMap", -1), textureCount);
            addTextureIfMissing(material, "emissiveTexture", maps.optInt("_EmissionMap", -1), textureCount);
        }
        if (!material.has("emissiveFactor") && colors != null && colors.optJSONArray("_EmissionColor") != null) {
            JSONArray emission = colors.getJSONArray("_EmissionColor");
            material.put("emissiveFactor", new JSONArray().put(linear(component(emission, 0, 0)))
                    .put(linear(component(emission, 1, 0))).put(linear(component(emission, 2, 0))));
        }
        if (numbers == null) return;
        if (numbers.has("_BlendMode")) {
            int blend = numbers.getInt("_BlendMode");
            material.put("alphaMode", blend == 1 ? "MASK" : blend >= 2 ? "BLEND" : "OPAQUE");
            if (blend == 1) material.put("alphaCutoff", unit(number(numbers, "_Cutoff", 0.5f)));
            else material.remove("alphaCutoff");
        }
        if (numbers.optInt("_CullMode", 2) == 0) material.put("doubleSided", true);
        JSONObject normal = material.optJSONObject("normalTexture");
        if (normal != null && !normal.has("scale") && numbers.has("_BumpScale")) {
            normal.put("scale", number(numbers, "_BumpScale", 1));
        }
    }

    private static void addTextureIfMissing(JSONObject owner, String key, int index, int textureCount)
            throws JSONException {
        if (!owner.has(key) && exists(index, textureCount)) {
            owner.put(key, new JSONObject().put("index", index));
        }
    }

    private static double unit(float value) {
        return Math.max(0, Math.min(1, value));
    }

    private static double linear(float value) {
        double srgb = unit(value);
        return srgb <= 0.04045 ? srgb / 12.92 : Math.pow((srgb + 0.055) / 1.055, 2.4);
    }

    private static void stripExtensionNames(JSONObject document, String key, boolean hasUnlit)
            throws JSONException {
        JSONArray listed = document.optJSONArray(key);
        if (listed == null) return;
        JSONArray preserved = new JSONArray();
        for (int index = 0; index < listed.length(); index++) {
            String name = listed.getString(index);
            if (!vrmOnly(name) && (hasUnlit || !UNLIT.equals(name))) preserved.put(name);
        }
        if (preserved.length() == 0) document.remove(key);
        else document.put(key, preserved);
    }

    private static void stripVrmExtensions(Object value) throws JSONException {
        if (value instanceof JSONObject object) {
            JSONObject extensions = object.optJSONObject("extensions");
            if (extensions != null) {
                Iterator<String> names = extensions.keys();
                while (names.hasNext()) {
                    if (vrmOnly(names.next())) names.remove();
                }
                if (extensions.length() == 0) object.remove("extensions");
            }
            Iterator<String> names = object.keys();
            while (names.hasNext()) {
                String name = names.next();
                if (!"extras".equals(name)) stripVrmExtensions(object.get(name));
            }
        } else if (value instanceof JSONArray array) {
            for (int index = 0; index < array.length(); index++) stripVrmExtensions(array.get(index));
        }
    }

    private static boolean vrmOnly(String name) {
        return "VRM".equals(name) || name.startsWith("VRMC_");
    }

    private static ByteBuffer encodeGlb(JSONObject document, EmbeddedTextures.BinaryPayload binary)
            throws IOException {
        // cgltf matches MIME lexemes directly, while Android JSONStringer escapes slashes.
        byte[] json = document.toString().replace("\\/", "/").getBytes(StandardCharsets.UTF_8);
        int padding = (4 - json.length % 4) % 4;
        int total = 28 + json.length + padding + binary.alignedLength();
        if (total > MAX_BYTES) throw new IOException("转换后的模型超过 48 MiB 上限。");
        ByteBuffer output = ByteBuffer.allocateDirect(total).order(ByteOrder.LITTLE_ENDIAN);
        output.putInt(GLB_MAGIC).putInt(2).putInt(total);
        output.putInt(json.length + padding).putInt(GLB_JSON).put(json);
        for (int index = 0; index < padding; index++) output.put((byte) ' ');
        output.putInt(binary.alignedLength()).putInt(GLB_BIN);
        binary.writeTo(output);
        output.flip();
        return output;
    }

    private static int size(JSONArray array) {
        return array == null ? 0 : array.length();
    }

    private static boolean exists(int index, int size) {
        return index >= 0 && index < size;
    }

    private static float number(JSONObject object, String key, float defaultValue) {
        float value = object == null ? defaultValue : (float) object.optDouble(key, defaultValue);
        return Float.isFinite(value) ? value : defaultValue;
    }

    private static float component(JSONArray array, int index, float defaultValue) {
        float value = array == null ? defaultValue : (float) array.optDouble(index, defaultValue);
        return Float.isFinite(value) ? value : defaultValue;
    }
}
