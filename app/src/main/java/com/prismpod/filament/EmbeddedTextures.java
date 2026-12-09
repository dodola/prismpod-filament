package com.prismpod.filament;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** Reduces image decode memory while keeping all unrelated GLB resources intact. */
final class EmbeddedTextures {
    private static final int MAX_TEXTURE_SIZE = 1024;
    private static final int MAX_SOURCE_DIMENSION = 32_768;
    private static final long PNG_SIGNATURE = 0x89504e470d0a1a0aL;
    private static final int PNG_HEADER_TYPE = 0x49484452;

    record BinaryPayload(int length, List<ByteBuffer> segments) {
        int alignedLength() {
            return align(length);
        }

        void writeTo(ByteBuffer output) {
            for (ByteBuffer segment : segments) output.put(segment.duplicate());
            for (int index = length; index < alignedLength(); index++) output.put((byte) 0);
        }
    }

    private record Resize(int view, int offset, int length, byte[] image) {
        int end() {
            return offset + length;
        }

        int padding() {
            return Math.floorMod(length - image.length, 4);
        }
    }

    private EmbeddedTextures() {}

    static BinaryPayload prepare(JSONObject document, ByteBuffer source)
            throws IOException, JSONException {
        JSONArray images = document.optJSONArray("images");
        if (images == null || images.length() == 0) return unchanged(source);
        JSONArray views = document.getJSONArray("bufferViews");
        List<Resize> changes = new ArrayList<>();
        Set<Integer> examined = new HashSet<>();
        long encodedBytes = 0;
        for (int index = 0; index < images.length(); index++) {
            JSONObject image = images.getJSONObject(index);
            String mime = image.optString("mimeType");
            boolean png = "image/png".equals(mime);
            if (!png && !"image/jpeg".equals(mime)) continue;
            int viewIndex = image.getInt("bufferView");
            if (!examined.add(viewIndex)) continue;
            JSONObject view = views.getJSONObject(viewIndex);
            int offset = view.optInt("byteOffset", 0);
            int length = view.getInt("byteLength");
            byte[] resized = downsample(range(source, offset, offset + length), png);
            if (resized != null) {
                encodedBytes += resized.length;
                if (encodedBytes > VrmAsset.MAX_BYTES) throw new IOException("贴图总大小超出可加载范围。");
                changes.add(new Resize(viewIndex, offset, length, resized));
            }
        }
        if (changes.isEmpty()) return unchanged(source);
        changes.sort(Comparator.comparingInt(Resize::offset));

        JSONObject buffer = document.getJSONArray("buffers").getJSONObject(0);
        int originalSize = buffer.getInt("byteLength");
        BinaryPayload result = canReplace(document, views, changes)
                ? replaceImages(views, source, originalSize, changes)
                : appendImages(images, views, source, originalSize, changes);
        buffer.put("byteLength", result.length());
        return result;
    }

    private static BinaryPayload unchanged(ByteBuffer source) {
        return new BinaryPayload(source.remaining(), Collections.singletonList(source));
    }

    private static byte[] downsample(ByteBuffer encoded, boolean png) throws IOException {
        // The PNG IHDR fast path keeps bundled, already-sized images out of BitmapFactory.
        if (png && encoded.remaining() >= 24) {
            ByteBuffer header = encoded.duplicate().order(ByteOrder.BIG_ENDIAN);
            int width = header.getInt(16);
            int height = header.getInt(20);
            if (header.getLong(0) == PNG_SIGNATURE && header.getInt(8) == 13
                    && header.getInt(12) == PNG_HEADER_TYPE && width > 0 && height > 0
                    && Math.max(width, height) <= MAX_TEXTURE_SIZE) return null;
        }

        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        BitmapFactory.decodeStream(new TextureInput(encoded), null, options);
        int longest = Math.max(options.outWidth, options.outHeight);
        if (options.outWidth <= 0 || options.outHeight <= 0 || longest > MAX_SOURCE_DIMENSION) {
            throw new IOException("模型内含无法解码或尺寸过大的贴图。");
        }
        if (longest <= MAX_TEXTURE_SIZE) return null;

        options.inJustDecodeBounds = false;
        options.inPreferredConfig = Bitmap.Config.ARGB_8888;
        options.inSampleSize = Math.max(1, Integer.highestOneBit(longest / MAX_TEXTURE_SIZE));
        Bitmap decoded = BitmapFactory.decodeStream(new TextureInput(encoded), null, options);
        if (decoded == null) throw new IOException("模型贴图解码失败。");
        Bitmap resized = decoded;
        try {
            int decodedLongest = Math.max(decoded.getWidth(), decoded.getHeight());
            if (decodedLongest > MAX_TEXTURE_SIZE) {
                double scale = (double) MAX_TEXTURE_SIZE / decodedLongest;
                int width = Math.max(1, (int) Math.round(decoded.getWidth() * scale));
                int height = Math.max(1, (int) Math.round(decoded.getHeight() * scale));
                resized = Bitmap.createScaledBitmap(decoded, width, height, true);
            }
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            Bitmap.CompressFormat format = png ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG;
            if (!resized.compress(format, png ? 100 : 92, output)) {
                throw new IOException("模型贴图缩放失败。");
            }
            return output.toByteArray();
        } finally {
            if (resized != decoded) resized.recycle();
            decoded.recycle();
        }
    }

    /**
     * Replacing a range is safe only when it belongs exclusively to the image.
     * Extensions on buffer views may refer to raw BIN offsets, such as meshopt.
     */
    private static boolean canReplace(JSONObject document, JSONArray views, List<Resize> changes)
            throws JSONException {
        for (int index = 0; index < views.length(); index++) {
            if (views.getJSONObject(index).has("extensions")) return false;
        }
        Set<Integer> referencedOutsideImages = new HashSet<>();
        Iterator<String> keys = document.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!"images".equals(key)) collectViews(document.get(key), referencedOutsideImages);
        }
        for (Resize resize : changes) {
            if (referencedOutsideImages.contains(resize.view())) return false;
            for (int index = 0; index < views.length(); index++) {
                if (index == resize.view()) continue;
                JSONObject view = views.getJSONObject(index);
                int offset = view.optInt("byteOffset", 0);
                if (offset < resize.end() && offset + view.getInt("byteLength") > resize.offset()) {
                    return false;
                }
            }
        }
        return true;
    }

    private static void collectViews(Object value, Set<Integer> references) throws JSONException {
        if (value instanceof JSONObject object) {
            Iterator<String> keys = object.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if ("bufferView".equals(key)) references.add(object.optInt(key, -1));
                else if (!"extras".equals(key)) collectViews(object.get(key), references);
            }
        } else if (value instanceof JSONArray array) {
            for (int index = 0; index < array.length(); index++) collectViews(array.get(index), references);
        }
    }

    private static BinaryPayload replaceImages(
            JSONArray views, ByteBuffer source, int originalSize, List<Resize> changes)
            throws JSONException {
        List<ByteBuffer> chunks = new ArrayList<>();
        int cursor = 0;
        int shift = 0;
        Map<Integer, Resize> byView = new HashMap<>();
        for (Resize resize : changes) {
            chunks.add(range(source, cursor, resize.offset()));
            chunks.add(ByteBuffer.wrap(resize.image()));
            chunks.add(ByteBuffer.allocate(resize.padding()));
            JSONObject view = views.getJSONObject(resize.view());
            view.put("byteOffset", resize.offset() + shift);
            view.put("byteLength", resize.image().length);
            byView.put(resize.view(), resize);
            shift += resize.image().length + resize.padding() - resize.length();
            cursor = resize.end();
        }
        chunks.add(range(source, cursor, originalSize));
        for (int index = 0; index < views.length(); index++) {
            if (byView.containsKey(index)) continue;
            JSONObject view = views.getJSONObject(index);
            int offset = view.optInt("byteOffset", 0);
            int shiftToView = 0;
            for (Resize resize : changes) {
                if (resize.end() > offset) break;
                shiftToView += resize.image().length + resize.padding() - resize.length();
            }
            if (shiftToView != 0) view.put("byteOffset", offset + shiftToView);
        }
        return new BinaryPayload(originalSize + shift, chunks);
    }

    private static BinaryPayload appendImages(
            JSONArray images, JSONArray views, ByteBuffer source, int originalSize, List<Resize> changes)
            throws JSONException {
        List<ByteBuffer> chunks = new ArrayList<>();
        chunks.add(range(source, 0, originalSize));
        int position = originalSize;
        Map<Integer, Integer> locations = new HashMap<>();
        for (Resize resize : changes) {
            chunks.add(ByteBuffer.allocate(align(position) - position));
            position = align(position);
            locations.put(resize.view(), views.length());
            views.put(new JSONObject().put("buffer", 0).put("byteOffset", position)
                    .put("byteLength", resize.image().length));
            chunks.add(ByteBuffer.wrap(resize.image()));
            position += resize.image().length;
        }
        for (int index = 0; index < images.length(); index++) {
            JSONObject image = images.getJSONObject(index);
            Integer newLocation = locations.get(image.getInt("bufferView"));
            if (newLocation != null) image.put("bufferView", newLocation);
        }
        return new BinaryPayload(position, chunks);
    }

    private static int align(int offset) {
        return (offset + 3) & ~3;
    }

    private static ByteBuffer range(ByteBuffer input, int start, int end) {
        ByteBuffer view = input.duplicate();
        view.position(start).limit(end);
        return view.slice();
    }

    private static final class TextureInput extends InputStream {
        private final ByteBuffer encoded;

        TextureInput(ByteBuffer buffer) {
            encoded = buffer.duplicate();
        }

        @Override public int read() {
            return encoded.hasRemaining() ? encoded.get() & 0xff : -1;
        }

        @Override public int read(byte[] target, int start, int count) {
            if (count == 0) return 0;
            if (!encoded.hasRemaining()) return -1;
            int copied = Math.min(encoded.remaining(), count);
            encoded.get(target, start, copied);
            return copied;
        }
    }
}
