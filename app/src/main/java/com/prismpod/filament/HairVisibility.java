package com.prismpod.filament;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Attaches baked local visibility to the matching studio hair primitives only. */
final class HairVisibility {
    private HairVisibility() {}

    private record Layout(Map<Integer, ByteBuffer> colors, Map<Integer, ByteBuffer> indices) {}

    private static Layout layout(ByteBuffer packed, int sourceSize) {
        ByteBuffer data = packed.duplicate().order(ByteOrder.LITTLE_ENDIAN);
        if (data.remaining() < 8 || data.getInt() != 0x31564648) return null; // HFV1
        int layouts = data.getInt();
        Layout result = new Layout(new LinkedHashMap<>(), new LinkedHashMap<>());
        for (int layout = 0; layout < layouts && data.remaining() >= 8; layout++) {
            boolean matches = data.getInt() == sourceSize;
            int streams = data.getInt();
            for (int stream = 0; stream < streams; stream++) {
                if (data.remaining() < 8) return null;
                int position = data.getInt(), count = data.getInt();
                if (count <= 0 || count > data.remaining() / 4) return null;
                if (matches) {
                    ByteBuffer colors = data.slice();
                    colors.limit(4 * count);
                    result.colors.put(position, colors);
                }
                data.position(data.position() + 4 * count);
            }
        }
        while (data.remaining() >= 12 && data.getInt() == 0x31494648) { // HFI1, aligned uint16 index streams
            boolean matches = data.getInt() == sourceSize;
            int draws = data.getInt();
            for (int i = 0; i < draws; i++) {
                if (data.remaining() < 8) return null;
                int original = data.getInt(), count = data.getInt();
                if (count <= 0 || count % 3 != 0 || count > data.remaining() / 2) return null;
                int bytes = count * 2, padded = (bytes + 3) & ~3;
                if (padded > data.remaining()) return null;
                if (matches) {
                    ByteBuffer indices = data.slice();
                    indices.limit(bytes);
                    result.indices.put(original, indices);
                }
                data.position(data.position() + padded);
            }
        }
        return result;
    }

    static EmbeddedTextures.BinaryPayload attach(JSONObject doc, EmbeddedTextures.BinaryPayload payload,
            ByteBuffer packed, int sourceSize) throws JSONException {
        Layout chosen = layout(packed, sourceSize);
        if (chosen == null || chosen.colors.isEmpty()) return payload;
        Map<Integer, ByteBuffer> streams = chosen.colors;
        JSONArray accessors = doc.getJSONArray("accessors"), views = doc.getJSONArray("bufferViews");
        for (var row : streams.entrySet()) {
            JSONObject pos = accessors.optJSONObject(row.getKey());
            if (pos == null || pos.optInt("count") != row.getValue().remaining() / 4) return payload;
        }
        int offset = payload.alignedLength();
        ArrayList<ByteBuffer> segments = new ArrayList<>(payload.segments());
        if (offset > payload.length()) segments.add(ByteBuffer.allocate(offset - payload.length()));
        Map<Integer, Integer> colors = new LinkedHashMap<>();
        for (var row : streams.entrySet()) {
            ByteBuffer values = row.getValue();
            int length = values.remaining(), view = views.length();
            views.put(new JSONObject().put("buffer", 0).put("byteOffset", offset)
                    .put("byteLength", length).put("target", 34962));
            colors.put(row.getKey(), accessors.length());
            accessors.put(new JSONObject().put("bufferView", view).put("componentType", 5121)
                    .put("normalized", true).put("type", "VEC4").put("count", length / 4));
            segments.add(values);
            offset += length;
        }
        JSONArray meshes = doc.getJSONArray("meshes"), materials = doc.getJSONArray("materials");
        for (int m = 0; m < meshes.length(); m++) {
            JSONArray draws = meshes.getJSONObject(m).getJSONArray("primitives");
            for (int i = 0; i < draws.length(); i++) {
                JSONObject draw = draws.getJSONObject(i), attrs = draw.getJSONObject("attributes");
                Integer accessor = colors.get(attrs.optInt("POSITION", -1));
                if (accessor == null) continue;
                JSONObject mat = materials.getJSONObject(draw.getInt("material"));
                String name = mat.getString("name");
                if (name.startsWith(AvatarStudioMaterials.FIBER)) {
                    mat.put("name", AvatarStudioMaterials.VISIBLE_FIBER + name.substring(AvatarStudioMaterials.FIBER.length()));
                } else if (!name.startsWith(AvatarStudioMaterials.VISIBLE_FIBER)) continue;
                attrs.put("COLOR_0", accessor);
                ByteBuffer indices = chosen.indices.get(draw.optInt("indices", -1));
                if (indices != null) {
                    int bytes = indices.remaining(), view = views.length();
                    views.put(new JSONObject().put("buffer", 0).put("byteOffset", offset)
                            .put("byteLength", bytes).put("target", 34963));
                    draw.put("indices", accessors.length());
                    accessors.put(new JSONObject().put("bufferView", view).put("componentType", 5123)
                            .put("type", "SCALAR").put("count", bytes / 2));
                    segments.add(indices);
                    offset += bytes;
                    if ((offset & 3) != 0) {
                        segments.add(ByteBuffer.allocate(2));
                        offset += 2;
                    }
                }
            }
        }
        doc.getJSONArray("buffers").getJSONObject(0).put("byteLength", offset);
        return new EmbeddedTextures.BinaryPayload(offset, segments);
    }
}
