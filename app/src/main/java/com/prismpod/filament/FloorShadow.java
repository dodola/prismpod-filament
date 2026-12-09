package com.prismpod.filament;

import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import com.google.android.filament.Engine;
import com.google.android.filament.MaterialInstance;
import com.google.android.filament.Texture;
import com.google.android.filament.TextureSampler;
import com.google.android.filament.TransformManager;
import com.google.android.filament.gltfio.FilamentAsset;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Samples floor irradiance with the animated, reduced VRM mesh on a worker. */
final class FloorShadow {
    private static final int W = 64, H = 80;
    private static final long DANCE_INTERVAL = 32_000_000L, IDLE_INTERVAL = 66_000_000L;
    private static final String TAG = "PrismFilament";
    private final Engine engine;
    private final MaterialInstance material;
    private final ByteBuffer lighting;
    private final Texture texture;
    private final ByteBuffer scratch = ByteBuffer.allocateDirect(W * H * 11 * Float.BYTES);
    private final ByteBuffer[] pixels = {ByteBuffer.allocateDirect(W * H * 4), ByteBuffer.allocateDirect(W * H * 4)};
    private final boolean[] uploading = new boolean[pixels.length];
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor(task ->
            new Thread(() -> { Process.setThreadPriority(2); task.run(); }, "Prism floor lighting"));
    private final float[] transform = new float[16];
    private int[] entities = new int[0];
    private float[] palette = new float[0];
    private float[] sampled = new float[0];
    private ByteBuffer caster;
    private int generation;
    private long lastSample;
    private boolean window, changed = true, busy, destroyed, ready;
    private float across, size;
    private long completedJobs;
    private int reportJobs;
    private float lastSolveMillis;

    private static native boolean raster(ByteBuffer caster, float[] palette, float across, float size,
                                         ByteBuffer lighting, ByteBuffer scratch, ByteBuffer pixels);

    static FloorShadow create(Engine engine, MaterialInstance material, ByteBuffer lighting) {
        if (lighting == null) return null;
        try {
            System.loadLibrary("prism_shadows");
            return new FloorShadow(engine, material, lighting);
        } catch (UnsatisfiedLinkError unavailable) {
            Log.w(TAG, "Using the rig shadow for the floor", unavailable);
            return null;
        }
    }

    private FloorShadow(Engine engine, MaterialInstance material, ByteBuffer lighting) {
        this.engine = engine;
        this.material = material;
        this.lighting = lighting.slice();
        texture = new Texture.Builder().width(W).height(H).levels(1).sampler(Texture.Sampler.SAMPLER_2D)
                .format(Texture.InternalFormat.RGBA8).usage(Texture.Usage.UPLOADABLE | Texture.Usage.SAMPLEABLE)
                .build(engine);
        material.setParameter("floorLight", texture, new TextureSampler(TextureSampler.MinFilter.LINEAR,
                TextureSampler.MagFilter.LINEAR, TextureSampler.WrapMode.CLAMP_TO_EDGE));
    }

    void bind(FilamentAsset avatar, ByteBuffer data) {
        invalidate();
        caster = null;
        if (data == null || data.remaining() < 16) return;
        data = data.slice().order(ByteOrder.LITTLE_ENDIAN);
        if (data.getInt(0) != 0x31435346) return;
        int count = data.getInt(4);
        if (count <= 0 || count > 255 || data.remaining() < 16 + count * 4) return;
        int[] bones = new int[count];
        for (int i = 0; i < count; i++) {
            bones[i] = avatar.getFirstEntityByName(VrmAsset.nodeName(data.getInt(16 + 4 * i)));
            if (bones[i] == 0) return;
        }
        entities = bones;
        palette = new float[count * 16];
        sampled = new float[palette.length];
        caster = data;
    }

    void setWindow(boolean active) {
        if (window == active) return;
        window = active;
        invalidate();
    }

    void resize(float across, float size) {
        this.across = across;
        this.size = size;
        changed = true;
        material.setParameter("floorScale", 1f / (1.72f * across), 1f / (2.16f * size));
    }

    private void invalidate() {
        generation++;
        lastSample = 0;
        changed = true;
        ready = false;
        material.setParameter("floorReady", 0f);
    }

    void update(long now, boolean settled, boolean dancing) {
        long interval = dancing ? DANCE_INTERVAL : settled ? 110_000_000L : IDLE_INTERVAL;
        if (!window || caster == null || size <= 0 || busy || now - lastSample < interval) return;
        int slot = uploading[0] ? 1 : 0;
        if (uploading[slot]) return;
        lastSample = now;
        TransformManager transforms = engine.getTransformManager();
        for (int i = 0; i < entities.length; i++) {
            int index = transforms.getInstance(entities[i]);
            if (index == 0) return;
            transforms.getWorldTransform(index, transform);
            int at = 16 * i;
            System.arraycopy(transform, 0, sampled, at, 16);
            if (!changed) {
                for (int k = 0; k < 16; k++) {
                    if (Math.abs(transform[k] - palette[at+k]) > .0008f) { changed = true; break; }
                }
            }
        }
        if (!changed) return;
        // Accumulate small movements against the last complete submitted pose.
        float[] previous = palette;
        palette = sampled;
        sampled = previous;
        changed = false;
        busy = true;
        int ticket = generation;
        ByteBuffer shape = caster;
        float[] snapshot = palette;
        float widthScale = across, heightScale = size;
        worker.execute(() -> {
            long start = System.nanoTime();
            boolean ok = raster(shape,snapshot,widthScale,heightScale,lighting,scratch,pixels[slot]);
            float millis = (System.nanoTime() - start) * 1.e-6f;
            main.post(() -> finish(ticket, ok, millis, slot));
        });
    }

    private void finish(int ticket, boolean ok, float millis, int slot) {
        busy = false;
        if (destroyed || ticket != generation) return;
        if (!ok) {
            caster = null;
            invalidate();
            return;
        }
        uploading[slot] = true;
        pixels[slot].clear();
        Texture.PixelBufferDescriptor upload = new Texture.PixelBufferDescriptor(pixels[slot],
                Texture.Format.RGBA, Texture.Type.UBYTE, 1);
        upload.setCallback(main, () -> uploading[slot] = false);
        texture.setImage(engine, 0, upload);
        completedJobs++;
        reportJobs++;
        lastSolveMillis = millis;
        if (!ready) {
            ready = true;
            material.setParameter("floorReady", 1f);
        }
    }

    int takeJobs() {
        int count = reportJobs;
        reportJobs = 0;
        return count;
    }

    float lastSolveMillis() { return lastSolveMillis; }

    void destroy() {
        destroyed = true;
        worker.shutdownNow();
        engine.destroyTexture(texture);
    }
}
