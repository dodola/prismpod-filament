package com.prismpod.filament;

import android.app.ActivityManager;
import android.content.Context;
import android.content.res.AssetFileDescriptor;
import android.net.Uri;
import android.opengl.Matrix;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Choreographer;
import android.view.Surface;
import android.view.SurfaceView;

import com.google.android.filament.Box;
import com.google.android.filament.Camera;
import com.google.android.filament.ColorGrading;
import com.google.android.filament.Engine;
import com.google.android.filament.EntityManager;
import com.google.android.filament.Filament;
import com.google.android.filament.IndirectLight;
import com.google.android.filament.LightManager;
import com.google.android.filament.Material;
import com.google.android.filament.MaterialInstance;
import com.google.android.filament.RenderableManager;
import com.google.android.filament.Renderer;
import com.google.android.filament.Scene;
import com.google.android.filament.SwapChain;
import com.google.android.filament.SwapChainFlags;
import com.google.android.filament.ToneMapper;
import com.google.android.filament.TransformManager;
import com.google.android.filament.View;
import com.google.android.filament.Viewport;
import com.google.android.filament.android.DisplayHelper;
import com.google.android.filament.android.UiHelper;
import com.google.android.filament.gltfio.Animator;
import com.google.android.filament.gltfio.AssetLoader;
import com.google.android.filament.gltfio.FilamentAsset;
import com.google.android.filament.gltfio.Gltfio;
import com.google.android.filament.gltfio.MaterialProvider;
import com.google.android.filament.gltfio.ResourceLoader;
import com.google.android.filament.gltfio.UbershaderProvider;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Iterator;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Owns the Filament engine and swap chain on the Activity's main thread. */
public final class BoothRenderer {
    private static final String TAG = "PrismFilament";
    private static final int MAX_MODEL_BYTES = 48 * 1024 * 1024;
    private static final int MAX_MOTION_BYTES = 16 * 1024 * 1024;
    private static final long FRAME_REPORT_INTERVAL = 6_000_000_000L;
    private static final float FIGURE_HEIGHT = 2.4f;
    private static final float FIELD_OF_VIEW = 32f;
    private static final double FIELD_TANGENT = Math.tan(Math.toRadians(FIELD_OF_VIEW * 0.5));
    private static final float[] ROOM_SCALE = {.83f, .80f, .87f};
    // Plane of the moulded ceramic lip, in the same world units as window.glb.
    private static final double WINDOW_HEIGHT = 2.68, WINDOW_CENTER = 1.326, WINDOW_MOUTH = 1.18;
    private static final double EYE_HEIGHT = 1.48, EYE_DISTANCE = 4.65, PARALLAX_GAIN = .58;
    private static final float[] KEY_DIRECTION = {-.429f, .768f, .474f, 0f};

    private static final float[] ROOM_IRRADIANCE = {
        .93559f, .92981f, .91543f,
        .15344f, .15893f, .16267f,
        -.03804f, -.04408f, -.05314f,
        -.10488f, -.11210f, -.12446f,
        0f, 0f, 0f,
        0f, 0f, 0f,
        -.02993f, -.02304f, -.01204f,
        0f, 0f, 0f,
        -.08337f, -.07379f, -.05359f
    };

    public interface Listener {
        void onModelReady(String name);
        void onModelError(String message);
        default void onModelLoading(boolean loading) {}
        default void onMotionChanged(String name) {}
        default void onMotionError(String message) {}
        default void onPostureChanged(StandingIdle.Role posture) {}
        default void onFuiFrame(FuiProjection.Frame frame) {}
    }

    @FunctionalInterface
    private interface ModelInput {
        ByteBuffer read() throws IOException;
    }

    private final Context context;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService preparation = Executors.newSingleThreadExecutor();
    private final Choreographer choreographer;
    private final Choreographer.FrameCallback frameCallback = this::renderFrame;
    private final EntityManager entities;
    private final Engine engine;
    private final Renderer renderer;
    private final View view;
    private final Scene scene;
    private final Camera camera;
    private final DisplayHelper displayHelper;
    private final UiHelper uiHelper;
    private final MaterialProvider materials;
    private final VrmAsset.MaterialProfile modelMaterials;
    private final AssetLoader assetLoader;
    private final ResourceLoader resourceLoader;
    private final IndirectLight indirectLight;
    private final BoothShadows boothShadows;
    private final int cameraEntity;
    private final int keyLight;
    private final int scanLight;
    private final FilamentAsset projectionAsset;
    private final FuiProjection projection;
    private final boolean budgetDevice;
    private final boolean srgbSwapChain;
    private final long frameIntervalNanos;
    private final Renderer.FrameInfo[] recentFrames = createFrameHistory();
    private final float[] scanTransform = new float[16];
    private final float[] contactTransform = new float[16];
    private final float[] footWorld = new float[16];
    private final float[] floorTransform = new float[16];
    private final float[] heelWorld = new float[4];
    private final float[] toeWorld = new float[4];
    private final float[] headWorld = new float[16];
    private final float[] shadowTransform = new float[16];
    private final float[] ledgeTransform = new float[16];
    private final float[] lightHalfVector = new float[4];
    private final float[] windowKey = KEY_DIRECTION.clone();

    private FilamentAsset room;
    private FilamentAsset windowRoom;
    private final float[] windowTransform = new float[16];
    private boolean frontView = true;
    private boolean faceView;
    private boolean windowActive;
    private float windowScale, windowWidthScale;
    private double lastWindowX = Double.NaN, lastWindowY = Double.NaN;
    private FilamentAsset projectedShadow;
    private FilamentAsset contactOcclusion;
    private Material soleMaterial;
    private JSONObject bundledSoles;
    private JSONObject pendingSoles;
    private ByteBuffer pendingFloorCaster;
    private FootContact leftContact;
    private FootContact rightContact;
    private SoleSurface leftSole;
    private SoleSurface rightSole;
    private float floorLift;
    private int visibleRoom;
    private FilamentAsset scanner;
    private FilamentAsset ledge;
    private ClothDynamics.Surface ledgeSurface;
    private boolean ledgeVisible;
    private FilamentAsset currentModel;
    private FilamentAsset pendingModel;
    private Animator currentAnimator;
    private Animator pendingAnimator;
    private VrmAsset.Prepared pendingMetadata;
    private AvatarMotion motion;
    private AvatarCloth cloth;
    private AvatarFace avatarFace;
    private HairLightPose hairLightPose;
    private int headEntity;
    private int hipsEntity;
    private VrmaMotion.Rig currentRig;
    private List<StandingIdle.Clip> standingIdleClips = Collections.emptyList();
    private Map<StandingIdle.Role, List<StandingIdle.Clip>> companionClips = Collections.emptyMap();
    private StandingIdle standingIdle;
    private AvatarHitZones hitZones;
    private VrmaMotion importedMotion;
    private VrmaMotion.Bound boundMotion;
    private final MusicDance musicDance = new MusicDance();
    private Future<?> preparationTask;
    private Future<?> motionTask;
    private SwapChain swapChain;
    private ColorGrading fxaaColors;
    private boolean running;
    private boolean destroyed;
    private boolean reducedMotion;
    private boolean antialias;
    private boolean ambientOcclusion = true;
    private boolean calibration;
    private boolean scannerVisible;
    private boolean observerPresent;
    private StandingIdle.Role reportedPosture;
    private float scanProgress;
    private float animationTime;
    private int modelRequest;
    private int motionRequest;
    private int width = 1;
    private int height = 1;
    private float wantedYaw;
    private float wantedPitch;
    private float yaw;
    private float pitch;
    private float figureWidth = 1.1f;
    private float figureDepth = .6f;
    private float observerYaw;
    private float observerPitch;
    private float restFraming;
    private float controlInset;
    private float insetFraming;
    private float speakingMouth;
    private long lastSubmittedNanos;
    private long lastPoseNanos;
    private long reportStartNanos;
    private long reportBeginNanos;
    private long reportPoseNanos;
    private long reportClothNanos;
    private int reportClothContacts;
    private long reportSubmitNanos;
    private int reportCallbacks;
    private int reportAttempts;
    private int reportSubmitted;
    private int reportPoses;
    private int reportEarlyPoses;

    public BoothRenderer(Context context, SurfaceView surface, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        choreographer = Choreographer.getInstance();
        Filament.init();
        Gltfio.init();
        engine = Engine.create(Engine.Backend.OPENGL);
        entities = EntityManager.get();
        renderer = engine.createRenderer();
        view = engine.createView();
        scene = engine.createScene();
        cameraEntity = entities.create();
        camera = engine.createCamera(cameraEntity);
        displayHelper = new DisplayHelper(context);
        ActivityManager manager = context.getSystemService(ActivityManager.class);
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        if (manager != null) manager.getMemoryInfo(memory);
        budgetDevice = manager == null || manager.isLowRamDevice() || memory.totalMem < 3L * 1024 * 1024 * 1024;
        srgbSwapChain = budgetDevice && SwapChain.isSRGBSwapChainSupported(engine);
        frameIntervalNanos = budgetDevice ? 32_750_000L : 16_000_000L;
        materials = loadMaterialProvider();
        modelMaterials = !budgetDevice ? VrmAsset.MaterialProfile.PBR
                : materials instanceof AvatarStudioMaterials ? VrmAsset.MaterialProfile.STUDIO
                : VrmAsset.MaterialProfile.UNLIT;
        assetLoader = new AssetLoader(engine, materials, entities);
        resourceLoader = new ResourceLoader(engine, true);

        Renderer.ClearOptions clear = new Renderer.ClearOptions();
        clear.clear = true;
        clear.clearColor = new double[] {.91, .91, .90, 1};
        renderer.setClearOptions(clear);
        camera.setExposure(16f, 1f / 125f, 100f);
        view.setCamera(camera);
        view.setScene(scene);
        view.setMaterialGlobal(0, KEY_DIRECTION);
        if (budgetDevice) {
            View.RenderQuality quality = new View.RenderQuality();
            quality.hdrColorBuffer = View.QualityLevel.LOW;
            view.setRenderQuality(quality);
            view.setScreenSpaceRefractionEnabled(false);
            Renderer.FrameRateOptions pacing = renderer.getFrameRateOptions();
            pacing.interval = 2f;
            pacing.headRoomRatio = .06f;
            renderer.setFrameRateOptions(pacing);
        }

        updateScreenOcclusion();

        indirectLight = new IndirectLight.Builder()
                .irradiance(3, ROOM_IRRADIANCE).intensity(28000f).build(engine);
        scene.setIndirectLight(indirectLight);

        loadRoom();
        boothShadows = budgetDevice ? loadBoothShadows() : null;
        if (boothShadows != null) boothShadows.setAmbientOcclusion(ambientOcclusion);
        if (!budgetDevice) {
            view.setShadowType(View.ShadowType.PCSS);
        }
        applyRenderProfile();

        LightManager.ShadowOptions shadows = new LightManager.ShadowOptions();
        shadows.mapSize = 512;
        shadows.shadowFar = 9f;
        shadows.stable = true;
        shadows.normalBias = .008f;
        shadows.shadowBulbRadius = .075f;
        shadows.screenSpaceContactShadows = !budgetDevice;
        shadows.stepCount = 8;
        shadows.maxShadowDistance = .38f;
        keyLight = entities.create();
        new LightManager.Builder(LightManager.Type.DIRECTIONAL)
                .color(1f, .90f, .80f).intensity(53000f)
                .direction(-KEY_DIRECTION[0], -KEY_DIRECTION[1], -KEY_DIRECTION[2])
                .castShadows(!budgetDevice).shadowOptions(shadows).build(engine, keyLight);
        scanLight = entities.create();
        new LightManager.Builder(LightManager.Type.POINT)
                .color(.13f, .83f, 1f).position(0f, .3f, .45f)
                .falloff(1.1f).intensity(0f).build(engine, scanLight);
        scene.addEntity(keyLight);

        try {
            bundledSoles = new JSONObject(StandardCharsets.UTF_8.decode(readBundled("models/sole-anchors.json")).toString());
        } catch (IOException | JSONException error) {
            Log.w(TAG, "Using humanoid foot proportions for the bundled models", error);
        }
        if (budgetDevice) {
            if (boothShadows == null) loadProjectedShadow();
            loadContactOcclusion();
        }
        scanner = loadWorldAsset("world/scanner.glb", false);
        ledge = loadWorldAsset("world/ledge.glb", false);
        projectionAsset = loadWorldAsset("world/projection.glb", false);
        projection = new FuiProjection(engine, scene, projectionAsset);
        updateProjection();
        updateCamera(0);
        uiHelper = new UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK);
        uiHelper.setRenderCallback(new UiHelper.RendererCallback() {
            @Override
            public void onNativeWindowChanged(Surface nativeSurface) {
                releaseSwapChain();
                if (destroyed) return;
                long flags = uiHelper.getSwapChainFlags();
                if (srgbSwapChain) flags |= SwapChainFlags.CONFIG_SRGB_COLORSPACE;
                swapChain = engine.createSwapChain(nativeSurface, flags);
                if (surface.getDisplay() != null) displayHelper.attach(renderer, surface.getDisplay());
            }

            @Override
            public void onDetachedFromSurface() {
                releaseSwapChain();
            }

            @Override
            public void onResized(int newWidth, int newHeight) {
                if (destroyed || (newWidth == width && newHeight == height)) return;
                width = Math.max(1, newWidth);
                height = Math.max(1, newHeight);
                view.setViewport(new Viewport(0, 0, width, height));
                updateProjection();
                engine.flushAndWait();
                Log.i(TAG, "GLES surface " + width + "x" + height + " budget=" + budgetDevice
                        + " srgbSwapChain=" + srgbSwapChain);
            }
        });
        uiHelper.attachTo(surface);
        preparation.execute(() -> {
            List<StandingIdle.Clip> clips = StandingIdle.load(this::readBundled);
            Map<StandingIdle.Role, List<StandingIdle.Clip>> actions = StandingIdle.loadActions(this::readBundled);
            List<MusicDance.Clip> musicClips = MusicDance.load(this::readBundled);
            main.post(() -> {
                if (destroyed) return;
                standingIdleClips = clips;
                companionClips = actions;
                musicDance.setLibrary(musicClips);
            });
        });
    }

    public void loadBuiltIn(String assetPath) {
        requestModel(() -> readBundled(assetPath), assetPath);
    }

    public void loadModel(Uri uri) {
        requestModel(() -> {
            try (InputStream source = context.getContentResolver().openInputStream(uri)) {
                if (source == null) throw new IOException("模型文件无法打开。");
                return readStream(source);
            }
        }, null);
    }

    public void loadMotion(Uri uri) {
        requestMotion(() -> {
            try (InputStream source = context.getContentResolver().openInputStream(uri)) {
                if (source == null) throw new IOException("动作文件无法打开。");
                return readStream(source, MAX_MOTION_BYTES, "动作文件超过 16 MB。");
            }
        });
    }

    void loadBundledMotion(String path) {
        requestMotion(() -> readBundled(path));
    }

    private void requestMotion(ModelInput source) {
        if (destroyed) return;
        int request = ++motionRequest;
        if (motionTask != null) motionTask.cancel(true);
        motionTask = preparation.submit(() -> {
            try {
                VrmaMotion clip = VrmaMotion.parse(source.read());
                main.post(() -> activateMotion(request, clip));
            } catch (IOException | RuntimeException error) {
                main.post(() -> reportMotionError(request, error));
            }
        });
    }

    void syncMusic(BoothMusic.Beat beat) {
        if (!destroyed) musicDance.sync(beat);
    }

    private void activateMotion(int request, VrmaMotion clip) {
        if (destroyed || request != motionRequest) return;
        try {
            if (currentRig == null) throw new IOException("请先载入一个带人体骨骼的 VRM 角色。");
            VrmaMotion.Bound next = currentRig.bind(clip);
            restoreGroundedLegs();
            if (avatarFace != null) avatarFace.clear();
            musicDance.releasePose();
            if (boundMotion != null) boundMotion.restore();
            else if (standingIdle != null) standingIdle.releasePose();
            importedMotion = clip;
            boundMotion = next;
            animationTime = 0f;
            reportPosture();
            Log.i(TAG, "Native motion ready: " + clip.name());
            listener.onMotionChanged(clip.name());
        } catch (IOException | RuntimeException error) {
            reportMotionError(request, error);
        }
    }

    public void clearMotion() {
        if (destroyed) return;
        motionRequest++;
        if (motionTask != null) motionTask.cancel(true);
        if (avatarFace != null) avatarFace.restoreAnimatedEyes();
        if (boundMotion != null) {
            restoreGroundedLegs();
            boundMotion.restore();
            placeOnFloor();
            updateContacts();
        }
        boundMotion = null;
        importedMotion = null;
        animationTime = 0f;
        listener.onMotionChanged(null);
    }

    private void reportMotionError(int request, Throwable error) {
        if (destroyed || request != motionRequest) return;
        Log.w(TAG, "Could not load VRMA motion", error);
        String message = error instanceof IOException ? error.getMessage() : null;
        listener.onMotionError(message == null || message.isBlank() ? "无法打开这个 VRMA 动作。" : message);
    }

    boolean touchAvatar(float horizontal, float vertical) {
        if (destroyed || hitZones == null || horizontal < 0f || horizontal > 1f
                || vertical < 0f || vertical > 1f) {
            return false;
        }
        return reactToTouch(hitZones.hit(camera, width, height, horizontal * width, vertical * height));
    }

    boolean reactToTouch(StandingIdle.Role region) {
        boolean reacted = region != null && running && !destroyed && !reducedMotion
                && boundMotion == null && !musicDance.active(reducedMotion)
                && standingIdle != null && standingIdle.react(region);
        if (reacted) reportPosture();
        return reacted;
    }

    boolean canPose(StandingIdle.Role posture) {
        return !reducedMotion && boundMotion == null && !musicDance.active(false)
                && standingIdle != null && standingIdle.canPose(posture)
                && (posture != StandingIdle.Role.SEAT || (ledge != null && hipsEntity != 0));
    }

    boolean setPosture(StandingIdle.Role posture) {
        if (standingIdle == null || (posture != null && !canPose(posture))) return false;
        if (!standingIdle.selectPosture(posture)) return false;
        reportPosture();
        return true;
    }

    void setObserverPresent(boolean present) {
        observerPresent = present;
        if (!present) {
            observerYaw = 0f;
            observerPitch = 0f;
        }
        if (standingIdle != null) standingIdle.setObserving(present);
        reportPosture();
    }

    void setObserver(float horizontal, float vertical) {
        observerYaw = Float.isFinite(horizontal) ? horizontal : 0f;
        observerPitch = Float.isFinite(vertical) ? vertical : 0f;
    }

    void setControlInset(float fraction) {
        controlInset = Math.max(0f, Math.min(.44f, fraction));
    }

    void setFuiState(boolean available, boolean open, boolean orbit) {
        projection.setState(available, open, orbit);
    }

    void setFuiLens(float heading, boolean tapped) {
        projection.aim(heading, tapped);
    }

    void setFuiOrigin(float x, float y) {
        projection.position(x, y);
    }

    void setSpeakingMouth(float strength) {
        speakingMouth = Math.max(0f, Math.min(1f, strength));
    }

    private void reportPosture() {
        StandingIdle.Role posture = standingIdle == null ? null : standingIdle.selectedPosture();
        if (posture == reportedPosture) return;
        reportedPosture = posture;
        listener.onPostureChanged(posture);
    }

    public void setView(float yawDegrees, float pitchDegrees) {
        if (Float.isFinite(yawDegrees)) wantedYaw = (yawDegrees % 360f + 360f) % 360f;
        if (Float.isFinite(pitchDegrees)) wantedPitch = Math.max(-20f, Math.min(65f, pitchDegrees));
    }

    void setFrontView(boolean front, boolean tracking) {
        frontView = front;
        faceView = tracking;
    }

    public void setCalibration(boolean enabled) {
        calibration = enabled;
        if (standingIdle != null) standingIdle.setBooth(!enabled);
        reportPosture();
        updateScanner();
    }

    public void setScanProgress(float progress) {
        scanProgress = Float.isFinite(progress) ? Math.max(0f, Math.min(1f, progress)) : 0f;
        updateScanner();
    }

    public void setAntialias(boolean enabled) {
        if (antialias == enabled) return;
        antialias = enabled;
        if (!destroyed) applyRenderProfile();
    }

    public String antialiasName() {
        return srgbSwapChain ? "2× MSAA" : "FXAA";
    }

    private void applyRenderProfile() {
        boolean fxaa = antialias && !srgbSwapChain;
        if (budgetDevice && fxaa && fxaaColors == null) {
            fxaaColors = new ColorGrading.Builder().toneMapper(new ToneMapper.Linear()).build(engine);
            view.setColorGrading(fxaaColors);
        }
        view.setPostProcessingEnabled(!budgetDevice || fxaa);
        view.setShadowingEnabled(!budgetDevice);
        view.setAntiAliasing(fxaa ? View.AntiAliasing.FXAA : View.AntiAliasing.NONE);
        if (srgbSwapChain) {
            View.MultiSampleAntiAliasingOptions sampling = new View.MultiSampleAntiAliasingOptions();
            sampling.enabled = antialias;
            sampling.sampleCount = 2;
            view.setMultiSampleAntiAliasingOptions(sampling);
        } else if (budgetDevice) {
            View.DynamicResolutionOptions scaling = new View.DynamicResolutionOptions();
            scaling.enabled = fxaa && boothShadows != null;
            scaling.minScale = .77f;
            scaling.maxScale = 1f;
            scaling.homogeneousScaling = true;
            scaling.quality = View.QualityLevel.LOW;
            view.setDynamicResolutionOptions(scaling);
        }
    }

    public void setAmbientOcclusion(boolean enabled) {
        if (destroyed || ambientOcclusion == enabled) return;
        ambientOcclusion = enabled;
        if (boothShadows != null) boothShadows.setAmbientOcclusion(enabled);
        updateScreenOcclusion();
        updateRoomVisibility();
        updateContacts();
    }

    private void updateScreenOcclusion() {
        View.AmbientOcclusionOptions options = new View.AmbientOcclusionOptions();
        options.enabled = ambientOcclusion && !budgetDevice;
        options.radius = .24f;
        options.intensity = .82f;
        options.resolution = .5f;
        options.quality = View.QualityLevel.LOW;
        view.setAmbientOcclusionOptions(options);
    }

    public void setReducedMotion(boolean reduced) {
        reducedMotion = reduced;
        if (motion != null) motion.setReducedMotion(reduced);
    }

    public void resume() {
        if (running || destroyed) return;
        running = true;
        lastSubmittedNanos = 0L;
        lastPoseNanos = 0L;
        resetFrameReport(0L);
        choreographer.postFrameCallback(frameCallback);
    }

    public void pause() {
        running = false;
        lastSubmittedNanos = 0L;
        lastPoseNanos = 0L;
        choreographer.removeFrameCallback(frameCallback);
    }

    public void destroy() {
        if (destroyed) return;
        destroyed = true;
        pause();
        modelRequest++;
        motionRequest++;
        preparation.shutdownNow();
        uiHelper.detach();
        releaseSwapChain();
        cancelPendingModel();
        removeAsset(room);
        removeAsset(windowRoom);
        if (boothShadows != null) boothShadows.destroy();
        removeAsset(currentModel);
        removeAsset(projectedShadow);
        removeAsset(contactOcclusion);
        if (soleMaterial != null) {
            if (leftContact != null) engine.destroyMaterialInstance(leftContact.material);
            if (rightContact != null) engine.destroyMaterialInstance(rightContact.material);
            engine.destroyMaterial(soleMaterial);
        }
        removeAsset(scanner);
        removeAsset(ledge);
        removeAsset(projectionAsset);
        scene.setIndirectLight(null);
        engine.destroyIndirectLight(indirectLight);
        destroyLight(scanLight);
        destroyLight(keyLight);
        engine.destroyView(view);
        if (fxaaColors != null) engine.destroyColorGrading(fxaaColors);
        engine.destroyScene(scene);
        engine.destroyRenderer(renderer);
        engine.destroyCameraComponent(cameraEntity);
        entities.destroy(cameraEntity);
        resourceLoader.destroy();
        assetLoader.destroy();
        materials.destroyMaterials();
        materials.destroy();
        engine.destroy();
    }

    private void requestModel(ModelInput input, String bundledPath) {
        if (destroyed) return;
        final int ticket = ++modelRequest;
        if (preparationTask != null) preparationTask.cancel(true);
        cancelPendingModel();
        listener.onModelLoading(true);
        preparationTask = preparation.submit(() -> {
            try {
                ByteBuffer raw = input.read();
                String solePath = bundledPath != null ? bundledPath : matchingSoles(raw);
                ByteBuffer visibility = readHairVisibility(solePath);
                ByteBuffer caster = readFloorCaster(solePath);
                VrmAsset.Prepared prepared = VrmAsset.prepare(raw, budgetDevice, modelMaterials, bundledPath != null, visibility);
                main.post(() -> beginModelLoad(ticket, prepared, solePath, caster));
            } catch (IOException | RuntimeException error) {
                main.post(() -> reportModelError(ticket, error));
            }
        });
    }

    private String matchingSoles(ByteBuffer raw) {
        if (bundledSoles == null) return null;
        String length = Integer.toString(raw.remaining());
        String digest = null;
        for (Iterator<String> keys = bundledSoles.keys(); keys.hasNext();) {
            String key = keys.next();
            JSONObject profile = bundledSoles.optJSONObject(key);
            JSONObject sizes = profile == null ? null : profile.optJSONObject("fileDigests");
            if (sizes == null || !sizes.has(length)) continue;
            if (digest == null) {
                try {
                    MessageDigest sha = MessageDigest.getInstance("SHA-256");
                    sha.update(raw.duplicate());
                    digest = android.util.Base64.encodeToString(sha.digest(), android.util.Base64.NO_WRAP);
                } catch (NoSuchAlgorithmException unavailable) {
                    return null;
                }
            }
            if (digest.equals(sizes.optString(length))) return key;
        }
        return null;
    }

    private ByteBuffer readHairVisibility(String modelPath) {
        if (modelMaterials != VrmAsset.MaterialProfile.STUDIO || !"models/raki.vrm".equals(modelPath)) return null;
        try {
            return readBundled("models/raki-hair-visibility.bin");
        } catch (IOException unavailable) {
            Log.w(TAG, "Using the studio hair shader without baked visibility", unavailable);
            return null;
        }
    }

    private ByteBuffer readFloorCaster(String modelPath) {
        if (boothShadows == null || !("models/raki.vrm".equals(modelPath) || "models/model-2.vrm".equals(modelPath))) return null;
        try {
            return readBundled(modelPath.substring(0, modelPath.length() - 4) + ".caster");
        } catch (IOException unavailable) {
            Log.w(TAG, "Using the rig floor shadow for this model", unavailable);
            return null;
        }
    }

    private void beginModelLoad(int ticket, VrmAsset.Prepared prepared, String bundledPath, ByteBuffer caster) {
        if (ticket != modelRequest || destroyed) return;
        try {
            pendingModel = assetLoader.createAsset(prepared.glb());
            if (pendingModel == null) throw new IOException("Filament 无法读取这个 VRM。");
            if (!resourceLoader.asyncBeginLoad(pendingModel)) {
                throw new IOException("模型材质无法加载。");
            }
            pendingAnimator = pendingModel.getInstance().getAnimator();
            pendingMetadata = prepared;
            pendingFloorCaster = caster;
            pendingSoles = bundledPath == null || bundledSoles == null ? null : bundledSoles.optJSONObject(bundledPath);
        } catch (IOException | RuntimeException error) {
            cancelPendingModel();
            reportModelError(ticket, error);
        }
    }

    private void finishModelLoad() {
        if (pendingMetadata == null) return;
        try {
            resourceLoader.asyncUpdateLoad();
            if (resourceLoader.asyncGetLoadProgress() < 1f) return;

            float[] size = normalize(pendingModel);
            TransformManager transforms = engine.getTransformManager();
            VrmaMotion.Rig incomingRig = VrmaMotion.captureRig(transforms, pendingModel, pendingMetadata.humanoid());
            VrmaMotion.Bound incomingBound = null;
            String retargetError = null;
            if (importedMotion != null && incomingRig != null) {
                try {
                    incomingBound = incomingRig.bind(importedMotion);
                } catch (IOException error) {
                    retargetError = error.getMessage();
                }
            }
            FootPose leftFoot = footPose(pendingModel, pendingMetadata.humanoid(), "left");
            FootPose rightFoot = footPose(pendingModel, pendingMetadata.humanoid(), "right");
            setShadows(pendingModel, !budgetDevice, !budgetDevice);
            AvatarCloth incomingCloth = new AvatarCloth(transforms, pendingModel, pendingMetadata.humanoid(),
                    pendingMetadata.cloth(), FIGURE_HEIGHT);
            AvatarMotion incomingMotion = new AvatarMotion(transforms, pendingModel, pendingMetadata.humanoid());
            incomingMotion.setReducedMotion(reducedMotion);
            boolean hasAuthoredMotion = pendingAnimator.getAnimationCount() > 0;
            StandingIdle incomingIdle = hasAuthoredMotion || pendingMetadata.humanoid().isEmpty() ? null
                    : StandingIdle.bind(standingIdleClips, companionClips, incomingRig);
            if (incomingIdle != null) {
                incomingIdle.setBooth(!calibration);
                incomingIdle.setObserving(observerPresent);
            }
            AvatarFace incomingFace = hasAuthoredMotion ? null : new AvatarFace(transforms,
                    engine.getRenderableManager(), pendingModel, pendingMetadata.humanoid(), pendingMetadata.expressions());
            String headName = pendingMetadata.humanoid().get("head");
            int incomingHead = headName == null ? 0 : pendingModel.getFirstEntityByName(headName);
            HairLightPose incomingHairLight = incomingHead != 0 && modelMaterials == VrmAsset.MaterialProfile.STUDIO
                    && "Raki Kazuki".equals(pendingMetadata.name()) ? new HairLightPose(transforms, incomingHead) : null;
            String hipsName = pendingMetadata.humanoid().get("hips");
            int incomingHips = hipsName == null ? 0 : pendingModel.getFirstEntityByName(hipsName);
            AvatarHitZones incomingHitZones = incomingIdle == null ? null :
                    new AvatarHitZones(transforms, pendingModel, pendingMetadata.humanoid(), FIGURE_HEIGHT);
            if (incomingBound != null) incomingBound.apply(0f);
            else if (hasAuthoredMotion) pendingAnimator.applyAnimation(0, 0f);
            else if (incomingIdle != null) incomingIdle.apply(0f);
            else incomingMotion.update(0f);
            alignProjectedShadow(pendingModel, pendingMetadata);
            pendingModel.releaseSourceData();

            if (currentModel == null && projectedShadow != null) scene.addEntities(projectedShadow.getEntities());
            if (boothShadows != null) {
                boothShadows.bind(pendingModel, pendingMetadata, FIGURE_HEIGHT, pendingFloorCaster);
            }
            removeAsset(currentModel);
            currentModel = pendingModel;
            currentAnimator = pendingAnimator;
            motion = incomingMotion;
            cloth = incomingCloth;
            avatarFace = incomingFace;
            headEntity = incomingHead;
            hairLightPose = incomingHairLight;
            hipsEntity = incomingHips;
            currentRig = incomingRig;
            standingIdle = incomingIdle;
            hitZones = incomingHitZones;
            boundMotion = incomingBound;
            musicDance.setRig(incomingRig);
            animationTime = 0f;
            lastPoseNanos = 0L;
            figureWidth = size[0];
            figureDepth = size[1];
            scene.addEntities(currentModel.getEntities());
            if (leftContact != null) leftContact.pose = leftFoot;
            if (rightContact != null) rightContact.pose = rightFoot;
            leftSole = leftFoot == null ? null : leftFoot.surface;
            rightSole = rightFoot == null ? null : rightFoot.surface;
            floorLift = 0f;
            placeOnFloor();
            currentAnimator.updateBoneMatrices();
            updateContacts();
            updateLedge();
            reportPosture();

            String name = pendingMetadata.name();
            pendingModel = null;
            pendingAnimator = null;
            pendingMetadata = null;
            pendingSoles = null;
            pendingFloorCaster = null;
            Log.i(TAG, "Native model ready: " + name);
            Log.i(TAG, "Cloth rig: " + incomingCloth.boneCount() + " links");
            if (avatarFace != null) Log.i(TAG, "Native face ready: eyes=" + avatarFace.eyeCount()
                    + ", morphs=" + avatarFace.expressionCount());
            listener.onModelLoading(false);
            listener.onModelReady(name);
            if (importedMotion != null) {
                if (boundMotion != null) listener.onMotionChanged(importedMotion.name());
                else {
                    importedMotion = null;
                    listener.onMotionChanged(null);
                    listener.onMotionError(retargetError == null ? "当前角色无法绑定这个动作。" : retargetError);
                }
            }
        } catch (IOException | RuntimeException error) {
            cancelPendingModel();
            reportModelError(modelRequest, error);
        }
    }

    private void reportModelError(int ticket, Throwable error) {
        if (ticket != modelRequest || destroyed) return;
        Log.e(TAG, "Could not load native model", error);
        listener.onModelLoading(false);
        String message = error instanceof IOException ? error.getMessage() : null;
        listener.onModelError(message == null || message.isEmpty() ? "这个 VRM 模型无法打开。" : message);
    }

    private void cancelPendingModel() {
        if (pendingModel != null) {
            resourceLoader.asyncCancelLoad();
            assetLoader.destroyAsset(pendingModel);
        }
        pendingModel = null;
        pendingAnimator = null;
        pendingMetadata = null;
        pendingSoles = null;
        pendingFloorCaster = null;
    }

    private void loadRoom() {
        room = loadWorldAsset(budgetDevice ? "world/booth-prelit.glb" : "world/booth.glb", !budgetDevice);
        windowRoom = loadWorldAsset(budgetDevice ? "world/window-prelit.glb" : "world/window.glb", !budgetDevice);
        if (room == null) return;
        float[] transform = new float[16];
        Matrix.setIdentityM(transform, 0);
        Matrix.scaleM(transform, 0, ROOM_SCALE[0], ROOM_SCALE[1], ROOM_SCALE[2]);
        setAssetTransform(room, transform);
        updateRoomVisibility();
    }

    private MaterialProvider loadMaterialProvider() {
        UbershaderProvider stock = new UbershaderProvider(engine);
        if (!budgetDevice) return stock;
        try {
            String[] surfaces = AvatarStudioMaterials.SURFACE_SUFFIXES, modes = AvatarStudioMaterials.ALPHA_MODES;
            ByteBuffer[] packages = new ByteBuffer[surfaces.length * 2 * modes.length];
            int slot = 0;
            for (String surface : surfaces) {
                for (String normal : new String[] {"", "-normal"}) {
                    for (String alpha : modes) {
                        packages[slot++] = readBundled("materials/avatar-studio" + surface + normal + "-" + alpha + ".filamat");
                    }
                }
            }
            return new AvatarStudioMaterials(engine, stock, packages);
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Could not load the mobile avatar shaders", error);
            return stock;
        }
    }

    private BoothShadows loadBoothShadows() {
        if (room == null) return null;
        ByteBuffer lighting = null;
        try {
            lighting = readBundled("world/floor-irradiance.bin");
        } catch (IOException unavailable) {
            Log.w(TAG, "Using the rig shadow for the window floor", unavailable);
        }
        try {
            BoothShadows shadows = new BoothShadows(engine, readBundled("materials/booth-shadow.filamat"), KEY_DIRECTION, lighting);
            shadows.attach(room);
            shadows.attach(windowRoom);
            return shadows;
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Could not load the booth shadow receiver", error);
            return null;
        }
    }

    private void updateRoomVisibility() {
        FilamentAsset visible = windowActive ? windowRoom : room;
        if (visible == null) return;
        int next = visible.getFirstEntityByName(ambientOcclusion ? "BoothOccluded" : "BoothOpen");
        if (next == 0) {
            int[] panels = visible.getRenderableEntities();
            if (panels.length == 0) return;
            next = panels[0];
        }
        if (visibleRoom == next) return;
        if (visibleRoom != 0) scene.removeEntity(visibleRoom);
        scene.addEntity(next);
        visibleRoom = next;
    }

    private void loadProjectedShadow() {
        projectedShadow = loadWorldAsset("world/shadow.glb", false);
        if (projectedShadow == null) return;
        positionProjectedShadow(0f, 0f, 1f);
    }

    private void loadContactOcclusion() {
        contactOcclusion = loadWorldAsset("world/contact-ao.glb", false);
        if (contactOcclusion == null) return;
        try {
            ByteBuffer shader = readBundled("materials/sole-contact.filamat");
            soleMaterial = new Material.Builder().payload(shader, shader.remaining()).build(engine);
        } catch (IOException | RuntimeException error) {
            Log.w(TAG, "Using the bundled sole occlusion texture", error);
        }
        leftContact = contact("ContactAOLeft", .0025f);
        rightContact = contact("ContactAORight", .003f);
    }

    private FootContact contact(String name, float height) {
        int entity = contactOcclusion.getFirstEntityByName(name);
        RenderableManager manager = engine.getRenderableManager();
        int instance = entity == 0 ? 0 : manager.getInstance(entity);
        if (instance == 0) return null;
        MaterialInstance material = manager.getMaterialInstanceAt(instance, 0);
        if (soleMaterial != null) {
            material = soleMaterial.createInstance();
            manager.setMaterialInstanceAt(instance, 0, material);
        }
        return new FootContact(entity, height, material);
    }

    private FootPose footPose(FilamentAsset avatar, Map<String, String> humanoid, String side) {
        String bone = humanoid.get(side + "Foot");
        if (bone == null) return null;
        int entity = avatar.getFirstEntityByName(bone);
        String leg = humanoid.get(side + "UpperLeg");
        int thigh = leg == null ? 0 : avatar.getFirstEntityByName(leg);
        TransformManager transforms = engine.getTransformManager();
        int instance = entity == 0 ? 0 : transforms.getInstance(entity);
        if (instance == 0) return null;
        transforms.getWorldTransform(instance, footWorld);
        float[] inverse = new float[16];
        if (!Matrix.invertM(inverse, 0, footWorld, 0)) return null;
        float x = footWorld[12], z = footWorld[14];
        float dx = 0f, dz = FIGURE_HEIGHT * .069f;
        String toes = humanoid.get(side + "Toes");
        int toeEntity = toes == null ? 0 : avatar.getFirstEntityByName(toes);
        int toe = transforms.getInstance(toeEntity);
        float[] toeFrame = toe == 0 ? footWorld : transforms.getWorldTransform(toe, new float[16]);
        JSONObject fit = pendingSoles == null ? null : pendingSoles.optJSONObject(side);
        if (fit != null) {
            FootPose fitted = fittedSole(avatar, fit, thigh, entity, toeEntity, footWorld, toeFrame);
            if (fitted != null) return fitted;
        }
        if (toe != 0) {
            float length = (float) Math.hypot(toeFrame[12] - x, toeFrame[14] - z);
            if (length > FIGURE_HEIGHT * .018f && length < FIGURE_HEIGHT * .16f) {
                dx = toeFrame[12] - x;
                dz = toeFrame[14] - z;
            }
        }

        // Store the floor points in ankle space so yaw, roll and heel lift follow the pose.
        float[] heel = new float[4], tip = new float[4];
        Matrix.multiplyMV(heel, 0, inverse, 0, new float[]{x - .25f * dx, 0f, z - .25f * dz, 1f}, 0);
        Matrix.multiplyMV(tip, 0, inverse, 0, new float[]{x + 1.2f * dx, 0f, z + 1.2f * dz, 1f}, 0);
        float length = 1.45f * (float) Math.hypot(dx, dz);
        float[] breadth = new float[4];
        Matrix.multiplyMV(breadth, 0, inverse, 0, new float[]{dz * .58f, 0f, -dx * .58f, 0f}, 0);
        return new FootPose(entity, heel, tip, length, length * .40f, 0,
                SoleSurface.estimated(thigh, entity, heel, tip, breadth));
    }

    private FootPose fittedSole(FilamentAsset avatar, JSONObject fit, int thigh, int ankle, int toes,
                                float[] ankleFrame, float[] toeFrame) {
        try {
            boolean flex = fit.getBoolean("usesToes");
            if (flex && toes == 0) return null;
            float[] heel = soleVector(fit.getJSONArray("heel"), 1f);
            float[] tip = soleVector(fit.getJSONArray("tip"), 1f);
            float[] breadth = soleVector(fit.getJSONArray("across"), 0f);
            Matrix.multiplyMV(heelWorld, 0, ankleFrame, 0, heel, 0);
            Matrix.multiplyMV(toeWorld, 0, flex ? toeFrame : ankleFrame, 0, tip, 0);
            float length = (float) Math.hypot(toeWorld[0] - heelWorld[0], toeWorld[2] - heelWorld[2]);
            Matrix.multiplyMV(toeWorld, 0, ankleFrame, 0, breadth, 0);
            float width = (float) Math.hypot(toeWorld[0], toeWorld[2]);
            if (!(length > FIGURE_HEIGHT*.035f && length < FIGURE_HEIGHT*.26f &&
                    width > FIGURE_HEIGHT*.012f && width < length)) return null;
            return new FootPose(ankle, heel, tip, length, width, flex ? toes : 0,
                    SoleSurface.fitted(avatar, thigh, fit.getJSONObject("surface")));
        } catch (JSONException | IllegalArgumentException error) {
            Log.w(TAG, "Invalid baked sole anchors", error);
            return null;
        }
    }

    private static float[] soleVector(JSONArray xyz, float w) throws JSONException {
        return new float[]{(float) xyz.getDouble(0), (float) xyz.getDouble(1), (float) xyz.getDouble(2), w};
    }

    private void updateContacts() {
        boolean followBody = boundMotion != null || musicDance.active(reducedMotion) || standingIdle != null;
        updateContact(leftContact, followBody);
        updateContact(rightContact, followBody);
        if (followBody && projectedShadow != null && leftContact != null && rightContact != null
                && leftContact.positioned && rightContact.positioned) {
            float separation = Math.abs(leftContact.x - rightContact.x);
            float x = (leftContact.x + rightContact.x) * .5f;
            float z = (leftContact.z + rightContact.z) * .5f;
            TransformManager transforms = engine.getTransformManager();
            int head = standingIdle != null && standingIdle.reclining() ? transforms.getInstance(headEntity) : 0;
            if (head != 0) {
                transforms.getWorldTransform(head, headWorld);
                float dx = headWorld[12] - x;
                float dz = headWorld[14] - z;
                positionProjectedShadow(x + dx * .5f, z + dz * .5f,
                        2.35f, .95f, (float) Math.toDegrees(Math.atan2(-dz, dx)));
            } else {
                positionProjectedShadow(x, z + .02f, Math.max(.65f, Math.min(1.45f, separation / .29f)));
            }
        }
    }

    private void updateContact(FootContact contact, boolean followBody) {
        if (contact == null) return;
        FootPose pose = contact.pose;
        contact.positioned = false;
        if (pose == null || (!ambientOcclusion && !followBody)) {
            setContactVisible(contact, false);
            return;
        }
        TransformManager transforms = engine.getTransformManager();
        int bone = transforms.getInstance(pose.entity);
        if (bone == 0) {
            setContactVisible(contact, false);
            return;
        }
        transforms.getWorldTransform(bone, footWorld);
        Matrix.multiplyMV(heelWorld, 0, footWorld, 0, pose.heel, 0);
        if (pose.toeEntity != 0) {
            int toeBone = transforms.getInstance(pose.toeEntity);
            if (toeBone == 0) {
                setContactVisible(contact, false);
                return;
            }
            transforms.getWorldTransform(toeBone, footWorld);
        }
        Matrix.multiplyMV(toeWorld, 0, footWorld, 0, pose.tip, 0);
        float heelLift = Math.max(0f, heelWorld[1]), toeLift = Math.max(0f, toeWorld[1]);
        float reach = Math.max(.07f, pose.length * .64f);
        float heel = Math.max(0f, 1f - heelLift / reach);
        float toe = Math.max(0f, 1f - toeLift / reach);
        float dx = toeWorld[0] - heelWorld[0], dz = toeWorld[2] - heelWorld[2];
        contact.x = heelWorld[0] + .5f * dx;
        contact.z = heelWorld[2] + .5f * dz;
        contact.positioned = Float.isFinite(contact.x) && Float.isFinite(contact.z)
                && Float.isFinite(heelLift) && Float.isFinite(toeLift);
        boolean visible = ambientOcclusion && contact.positioned && Math.max(heel, toe) > .085f;
        setContactVisible(contact, visible);
        if (!visible) return;
        Matrix.setIdentityM(contactTransform, 0);
        float length = (float) Math.hypot(dx, dz);
        float sin = length > .001f ? dx / length : 0f;
        float cos = length > .001f ? dz / length : 1f;
        float width = pose.width * 2.90f;
        float depth = length + pose.length * .60f;
        float span = length / depth;
        if (Math.abs(heel - contact.heelWeight) > .006f || Math.abs(toe - contact.toeWeight) > .006f
                || Math.abs(span - contact.span) > .003f) {
            if (soleMaterial != null) {
                contact.material.setParameter("support", heel, toe, span);
            } else {
                float near = Math.max(heel, toe);
                contact.material.setParameter("baseColorFactor", .105f, .100f, .092f, near * near);
            }
            contact.heelWeight = heel;
            contact.toeWeight = toe;
            contact.span = span;
        }
        contactTransform[0] = cos * width;
        contactTransform[2] = -sin * width;
        contactTransform[8] = sin * depth;
        contactTransform[10] = cos * depth;
        contactTransform[12] = contact.x;
        contactTransform[13] = contact.height;
        contactTransform[14] = contact.z;
        transforms.setTransform(transforms.getInstance(contact.entity), contactTransform);
    }

    private void setContactVisible(FootContact contact, boolean enabled) {
        if (enabled == contact.visible) return;
        if (enabled) scene.addEntity(contact.entity);
        else scene.removeEntity(contact.entity);
        contact.visible = enabled;
    }

    private static final class FootContact {
        final int entity;
        final float height;
        final MaterialInstance material;
        FootPose pose;
        float x;
        float z;
        float heelWeight = -1f;
        float toeWeight = -1f;
        float span = -1f;
        boolean visible;
        boolean positioned;

        FootContact(int entity, float height, MaterialInstance material) {
            this.entity = entity;
            this.height = height;
            this.material = material;
        }
    }

    private record FootPose(int entity, float[] heel, float[] tip, float length, float width, int toeEntity,
                            SoleSurface surface) {}

    private void restoreGroundedLegs() {
        TransformManager transforms = engine.getTransformManager();
        if (leftSole != null) leftSole.restoreLeg(transforms);
        if (rightSole != null) rightSole.restoreLeg(transforms);
    }

    private void placeOnFloor() {
        if (currentModel == null || (leftSole == null && rightSole == null)) return;
        TransformManager transforms = engine.getTransformManager();
        float left = leftSole == null ? Float.POSITIVE_INFINITY : leftSole.sample(transforms);
        float right = rightSole == null ? Float.POSITIVE_INFINITY : rightSole.sample(transforms);
        float lowest = Math.min(left, right);
        if (lowest < floorLift - .00004f && hipsEntity != 0) {
            int hips = transforms.getInstance(hipsEntity);
            if (hips != 0) {
                transforms.getWorldTransform(hips, floorTransform);
                float hipHeight = (floorTransform[13] - floorLift) / FIGURE_HEIGHT;
                float supported = Math.max(0f, Math.min(1f, (.22f - hipHeight) / .07f));
                if (standingIdle != null && boundMotion == null) {
                    supported = Math.max(supported, standingIdle.postureWeight(StandingIdle.Role.SEAT));
                }
                if (supported > 0f) {
                    if (leftSole != null) left = leftSole.raiseLeg(transforms, floorLift, supported);
                    if (rightSole != null) right = rightSole.raiseLeg(transforms, floorLift, supported);
                    lowest = Math.min(left, right);
                }
            }
        }
        // The sampled world matrices already contain the previous frame's root offset.
        // Subtract it before solving so a jump returns to its authored trajectory.
        float next = Float.isFinite(lowest) ? Math.max(0f, floorLift - lowest) : 0f;
        float change = next - floorLift;
        if (Math.abs(change) <= .000025f) return;
        int root = transforms.getInstance(currentModel.getRoot());
        transforms.getTransform(root, floorTransform);
        floorTransform[13] += change;
        transforms.setTransform(root, floorTransform);
        floorLift = next;
    }

    private void alignProjectedShadow(FilamentAsset model, VrmAsset.Prepared metadata) {
        if (projectedShadow == null) return;
        String leftName = metadata.humanoid().get("leftFoot");
        String rightName = metadata.humanoid().get("rightFoot");
        TransformManager transforms = engine.getTransformManager();
        int left = leftName == null ? 0 : transforms.getInstance(model.getFirstEntityByName(leftName));
        int right = rightName == null ? 0 : transforms.getInstance(model.getFirstEntityByName(rightName));
        if (left == 0 || right == 0) {
            positionProjectedShadow(0f, 0f, 1f);
            return;
        }
        float[] leftFoot = transforms.getWorldTransform(left, new float[16]);
        float[] rightFoot = transforms.getWorldTransform(right, new float[16]);
        float x = (leftFoot[12] + rightFoot[12]) * .5f;
        float z = (leftFoot[14] + rightFoot[14]) * .5f + .02f;
        float widthScale = Math.max(.65f, Math.min(1.45f, Math.abs(leftFoot[12] - rightFoot[12]) / .29f));
        if (Float.isFinite(x) && Float.isFinite(z) && Float.isFinite(widthScale)) {
            positionProjectedShadow(x, z, widthScale);
        } else {
            positionProjectedShadow(0f, 0f, 1f);
        }
    }

    private void positionProjectedShadow(float x, float z, float widthScale) {
        positionProjectedShadow(x, z, widthScale, 1f, 0f);
    }

    private void positionProjectedShadow(float x, float z, float widthScale, float depthScale, float rotation) {
        Matrix.setIdentityM(shadowTransform, 0);
        Matrix.translateM(shadowTransform, 0, x, .003f, z);
        if (rotation != 0f) Matrix.rotateM(shadowTransform, 0, rotation, 0f, 1f, 0f);
        Matrix.scaleM(shadowTransform, 0, widthScale, 1f, depthScale);
        setAssetTransform(projectedShadow, shadowTransform);
    }

    private FilamentAsset loadWorldAsset(String path, boolean receiveShadows) {
        FilamentAsset asset = null;
        try {
            asset = assetLoader.createAsset(readBundled(path));
            if (asset == null) throw new IOException("Invalid GLB data");
            resourceLoader.loadResources(asset);
            asset.releaseSourceData();
            setShadows(asset, false, receiveShadows);
            return asset;
        } catch (IOException | RuntimeException error) {
            Log.e(TAG, "Could not load booth asset " + path, error);
            removeAsset(asset);
            return null;
        }
    }

    private void setAssetTransform(FilamentAsset asset, float[] transform) {
        TransformManager transforms = engine.getTransformManager();
        transforms.setTransform(transforms.getInstance(asset.getRoot()), transform);
    }

    private float[] normalize(FilamentAsset asset) throws IOException {
        Box bounds = asset.getBoundingBox();
        float[] center = bounds.getCenter();
        float[] half = bounds.getHalfExtent();
        if (!Float.isFinite(half[1]) || half[1] <= .0001f) {
            throw new IOException("模型没有可展示的高度。");
        }
        float scale = FIGURE_HEIGHT / (2f * half[1]);
        float[] transform = new float[16];
        Matrix.setIdentityM(transform, 0);
        Matrix.translateM(transform, 0, -center[0] * scale,
                (half[1] - center[1]) * scale, -center[2] * scale);
        Matrix.scaleM(transform, 0, scale, scale, scale);
        TransformManager transforms = engine.getTransformManager();
        transforms.setTransform(transforms.getInstance(asset.getRoot()), transform);
        return new float[] {2f * half[0] * scale, 2f * half[2] * scale};
    }

    private void setShadows(FilamentAsset asset, boolean cast, boolean receive) {
        RenderableManager manager = engine.getRenderableManager();
        for (int entity : asset.getRenderableEntities()) {
            int instance = manager.getInstance(entity);
            manager.setCastShadows(instance, cast);
            manager.setReceiveShadows(instance, receive);
            if (cast && !budgetDevice) manager.setScreenSpaceContactShadows(instance, true);
        }
    }

    private void renderFrame(long now) {
        if (!running || destroyed) return;
        choreographer.postFrameCallback(frameCallback);
        if (reportStartNanos == 0L) reportStartNanos = now;
        reportCallbacks++;
        finishModelLoad();
        if (swapChain != null && uiHelper.isReadyToRender()) {
            if (lastSubmittedNanos == 0L || now - lastSubmittedNanos >= frameIntervalNanos) {
                submitFrame(now);
            } else if (budgetDevice && lastPoseNanos <= lastSubmittedNanos) {
                // At 30 Hz the intervening display callback can solve the next pose while the GPU draws.
                preparePose(lastSubmittedNanos + frameIntervalNanos);
                reportEarlyPoses++;
            }
        }
        logFrameReport(now);
    }

    private void submitFrame(long now) {
        reportAttempts++;
        long start = System.nanoTime();
        boolean began = renderer.beginFrame(swapChain, now);
        reportBeginNanos += System.nanoTime() - start;
        if (!began) return;

        // Sample the tracked camera and its projected menu as late as possible.
        float delta = frameDelta(now, lastSubmittedNanos);
        updateCamera(delta);
        FuiProjection.Frame fui = projection.update(camera, width, height, yaw + 10f, delta, reducedMotion);
        if (fui != null) listener.onFuiFrame(fui);
        if (lastPoseNanos <= lastSubmittedNanos || now - lastPoseNanos >= frameIntervalNanos) {
            preparePose(now);
        }
        lastSubmittedNanos = now;
        long drawStart = System.nanoTime();
        renderer.render(view);
        renderer.endFrame();
        reportSubmitNanos += System.nanoTime() - drawStart;
        reportSubmitted++;
    }

    private void preparePose(long sampleNanos) {
        long start = System.nanoTime();
        updateModel(frameDelta(sampleNanos, lastPoseNanos));
        if (hairLightPose != null) hairLightPose.update(engine.getTransformManager(), view, ambientOcclusion,
                windowActive ? windowScale : 0f);
        lastPoseNanos = sampleNanos;
        if (boothShadows != null && currentModel != null) {
            boolean settled = standingIdle != null && boundMotion == null && !musicDance.active(reducedMotion)
                    && (standingIdle.postureWeight(StandingIdle.Role.CROUCH) == 1f
                    || standingIdle.postureWeight(StandingIdle.Role.FLOOR) == 1f);
            boothShadows.project(sampleNanos, settled, (boundMotion != null && !reducedMotion) || musicDance.active(reducedMotion));
        }
        reportPoseNanos += System.nanoTime() - start;
        reportPoses++;
    }

    private static float frameDelta(long sampleNanos, long previousNanos) {
        return previousNanos == 0L ? 0f : Math.min(.08f, (sampleNanos - previousNanos) / 1_000_000_000f);
    }

    private void logFrameReport(long now) {
        long elapsed = now - reportStartNanos;
        if (elapsed < FRAME_REPORT_INTERVAL) return;
        float seconds = elapsed / 1_000_000_000f;
        int populated = reportSubmitted > 0 ? renderer.getFrameInfoHistory(recentFrames) : 0;
        long gpuNanos = 0L;
        int gpuSamples = 0;
        for (int index = 0; index < populated; index++) {
            Renderer.FrameInfo frame = recentFrames[index];
            long duration = frame.denoisedGpuFrameDuration > 0L
                    ? frame.denoisedGpuFrameDuration : frame.gpuFrameDuration;
            if (duration > 0L) {
                gpuNanos += duration;
                gpuSamples++;
            }
        }
        Log.i(TAG, String.format(Locale.ROOT,
                "GLES frames %.2fs %dx%d callbacks=%d attempted=%d submitted=%d fps=%.2f beginMs=%.2f poseMs=%.2f submitMs=%.2f lighting=%s aa=%s gpuMs=%.2f gpuSamples=%d clothMs=%.2f clothContacts=%d shadowUploads=%d poses=%d earlyPoses=%d floorJobs=%d floorLastMs=%.2f",
                seconds, width, height, reportCallbacks, reportAttempts, reportSubmitted,
                reportSubmitted / seconds, averageMillis(reportBeginNanos, reportAttempts),
                averageMillis(reportPoseNanos, reportPoses), averageMillis(reportSubmitNanos, reportSubmitted),
                budgetDevice ? (boothShadows == null ? "prelit" : "studio") : "dynamic",
                antialias ? (srgbSwapChain ? "msaa2" : "fxaa") : "off",
                gpuSamples > 0 ? averageMillis(gpuNanos, gpuSamples) : -1d, gpuSamples,
                averageMillis(reportClothNanos, reportPoses), reportClothContacts,
                boothShadows == null ? 0 : boothShadows.takeProjectionUploads(), reportPoses, reportEarlyPoses,
                boothShadows == null ? 0 : boothShadows.takeFloorJobs(), boothShadows == null ? 0f : boothShadows.floorSolveMillis()));
        resetFrameReport(now);
    }

    private static Renderer.FrameInfo[] createFrameHistory() {
        Renderer.FrameInfo[] history = new Renderer.FrameInfo[8];
        for (int index = 0; index < history.length; index++) history[index] = new Renderer.FrameInfo();
        return history;
    }

    private void resetFrameReport(long now) {
        reportStartNanos = now;
        reportBeginNanos = 0L;
        reportPoseNanos = 0L;
        reportClothNanos = 0L;
        reportClothContacts = 0;
        reportSubmitNanos = 0L;
        reportCallbacks = 0;
        reportAttempts = 0;
        reportSubmitted = 0;
        reportPoses = 0;
        reportEarlyPoses = 0;
    }

    private static double averageMillis(long nanos, int count) {
        return count == 0 ? 0d : nanos / (count * 1_000_000d);
    }

    private void updateModel(float delta) {
        if (currentAnimator == null) return;
        restoreGroundedLegs();
        boolean solveCloth = !reducedMotion;
        if (avatarFace != null) avatarFace.restoreAnimatedEyes();
        if (boundMotion != null) {
            float duration = boundMotion.duration();
            if (!reducedMotion && duration > 0f) animationTime = (animationTime + delta) % duration;
            boundMotion.apply(animationTime);
        } else if (musicDance.apply(delta, reducedMotion, standingIdle)) {
            reportPosture();
        } else if (currentAnimator.getAnimationCount() > 0) {
            if (cloth != null) cloth.restore();
            solveCloth = false;
            if (!reducedMotion) animationTime += delta;
            float duration = currentAnimator.getAnimationDuration(0);
            currentAnimator.applyAnimation(0, duration > 0f ? animationTime % duration : 0f);
        } else if (standingIdle != null) {
            standingIdle.apply(reducedMotion ? 0f : delta);
            reportPosture();
        } else if (motion != null) {
            motion.update(delta);
        }
        if (avatarFace != null && (boundMotion == null || speakingMouth > 0f)) {
            float glance = !reducedMotion && !musicDance.active(false) && boundMotion == null ? projection.glance() : 0f;
            avatarFace.update(reducedMotion ? 0f : delta, reducedMotion ? 0f : observerYaw + glance,
                    reducedMotion ? 0f : observerPitch, standingIdle != null && standingIdle.sleeping(),
                    standingIdle != null && standingIdle.reacting(),
                    AvatarExpressions.Channel.A, reducedMotion ? 0f : speakingMouth);
        }
        placeOnFloor();
        updateLedge();
        if (cloth != null) {
            if (solveCloth) {
                long start = System.nanoTime();
                reportClothContacts += cloth.update(delta, ledgeSurface);
                reportClothNanos += System.nanoTime() - start;
            } else {
                cloth.restore();
            }
        }
        currentAnimator.updateBoneMatrices();
        updateContacts();
    }

    private void updateLedge() {
        if (ledge == null) return;
        float seat = standingIdle == null ? 0f : standingIdle.postureWeight(StandingIdle.Role.SEAT);
        boolean visible = hipsEntity != 0 && (ledgeVisible ? seat > .53f : seat >= 1f);
        TransformManager transforms = engine.getTransformManager();
        int hips = visible && !ledgeVisible ? transforms.getInstance(hipsEntity) : 0;
        if (visible && !ledgeVisible && hips == 0) return;
        if (visible == ledgeVisible) return;
        ledgeVisible = visible;
        if (visible) {
            transforms.getWorldTransform(hips, headWorld);
            float top = Math.max(.22f, headWorld[13] - FIGURE_HEIGHT * .102f);
            Matrix.setIdentityM(ledgeTransform, 0);
            Matrix.translateM(ledgeTransform, 0, headWorld[12], 0f, headWorld[14] - .15f);
            Matrix.scaleM(ledgeTransform, 0, 1f, top, 1f);
            setAssetTransform(ledge, ledgeTransform);
            Box bounds = ledge.getBoundingBox();
            float[] center = bounds.getCenter(), half = bounds.getHalfExtent();
            ledgeSurface = new ClothDynamics.Surface(
                    ledgeTransform[12] + center[0] - half[0], ledgeTransform[12] + center[0] + half[0],
                    ledgeTransform[14] + center[2] - half[2], ledgeTransform[14] + center[2] + half[2],
                    ledgeTransform[13] + (center[1] + half[1]) * top);
            scene.addEntities(ledge.getEntities());
        } else {
            ledgeSurface = null;
            scene.removeEntities(ledge.getEntities());
        }
    }

    private void updateProjection() {
        lastWindowX = Double.NaN;
        camera.setProjection(FIELD_OF_VIEW, (double) width / height, .08, 30, Camera.Fov.VERTICAL);
    }

    private void updateWindowCamera(float signedYaw) {
        double aspect = (double) width / height;
        float scale = (float) (Math.max(1, .52 / aspect) * (1 + .80 * restFraming));
        float across = (float) (scale * aspect / .625);
        if (Math.abs(scale-windowScale) > .0001f || Math.abs(across-windowWidthScale) > .0001f) {
            windowScale = scale;
            windowWidthScale = across;
            Matrix.setIdentityM(windowTransform, 0);
            Matrix.scaleM(windowTransform, 0, across, scale, scale);
            setAssetTransform(windowRoom, windowTransform);
            projection.setWindowSize(across, scale);
            if (boothShadows != null) boothShadows.resizeFloor(across, scale);
            windowKey[3] = scale;
            view.setMaterialGlobal(0, windowKey);
            lastWindowX = Double.NaN;
        }
        double distance = EYE_DISTANCE * scale;
        // ViewingInput supplies mirrored, observer-relative x. Its full comfort
        // range is 22 degrees horizontally and 12 vertically.
        double azimuth = Math.max(-8, Math.min(8, signedYaw * (faceView ? 8.0/22 : 1)));
        double altitude = Math.max(-6, Math.min(6, pitch * (faceView ? .5 : 1)));
        double x = PARALLAX_GAIN * distance * Math.tan(Math.toRadians(azimuth));
        double y = (EYE_HEIGHT + 1.85 * restFraming) * scale
                + PARALLAX_GAIN * distance * Math.tan(Math.toRadians(altitude));
        double z = WINDOW_MOUTH * scale + distance;
        if (x != lastWindowX || y != lastWindowY) {
            double halfHeight = .5 * WINDOW_HEIGHT * scale, halfWidth = halfHeight * aspect;
            double center = WINDOW_CENTER * scale - y;
            double nearRatio = .08 / distance;
            camera.setProjection(Camera.Projection.PERSPECTIVE,
                    (-halfWidth-x)*nearRatio, (halfWidth-x)*nearRatio,
                    (center-halfHeight)*nearRatio, (center+halfHeight)*nearRatio, .08, 30);
            camera.lookAt(x, y, z, x, y, z-1, 0, 1, 0);
            lastWindowX = x;
            lastWindowY = y;
            // Direction from the centre of the figure to the physical eye.
            double vy = y - FIGURE_HEIGHT*.505;
            double length = Math.sqrt(x*x + vy*vy + z*z);
            setStudioHalfVector(x/length, vy/length, z/length);
        }
    }

    private void updateCamera(float delta) {
        float response = reducedMotion ? 1f : 1f - (float) Math.exp(-11f * delta);
        float difference = ((wantedYaw - yaw + 540f) % 360f) - 180f;
        yaw = (yaw + response * difference + 360f) % 360f;
        pitch += (wantedPitch - pitch) * response;

        float rest = standingIdle != null && standingIdle.reclining() ? 1f : 0f;
        restFraming += (rest - restFraming) * response;
        insetFraming += (controlInset - insetFraming) * response;
        float signedYaw = yaw > 180f ? yaw - 360f : yaw;
        boolean showWindow = windowRoom != null && frontView && !calibration && controlInset < .001f
                && Math.abs(signedYaw) <= 23f && Math.abs(pitch) <= 13f
                && Math.abs(((wantedYaw + 540f) % 360f) - 180f) <= 23f && Math.abs(wantedPitch) <= 13f;
        if (windowActive != showWindow) {
            windowActive = showWindow;
            updateRoomVisibility();
            if (boothShadows != null) boothShadows.setOrbitRoom(!showWindow);
            if (showWindow) {
                windowScale = 0;
            } else {
                projection.setWindowSize(0,0);
                view.setMaterialGlobal(0, KEY_DIRECTION);
                updateProjection();
            }
        }
        if (showWindow) {
            updateWindowCamera(signedYaw);
            return;
        }
        double horizontal = Math.toRadians(yaw + 10f);
        double elevation = Math.toRadians(Math.max(-6f, Math.min(72f, pitch + 8f)));
        double overview = Math.max(0, Math.min(1, (elevation - .31) / .93));
        overview = overview * overview * (3 - 2 * overview);
        double sin = Math.sin(horizontal);
        double cos = Math.cos(horizontal);
        double projectedWidth = Math.abs(cos) * figureWidth + Math.abs(sin) * figureDepth;
        double projectedDepth = Math.abs(sin) * figureWidth + Math.abs(cos) * figureDepth;
        double byHeight = FIGURE_HEIGHT / (2 * FIELD_TANGENT * .72) * (1 - overview * .16);
        double byWidth = projectedWidth / (2 * FIELD_TANGENT * ((double) width / height) * .92)
                + projectedDepth * .18;
        double distance = Math.max(byHeight, byWidth);
        double targetY = FIGURE_HEIGHT * (.505 - .073 * overview);
        float onFloor = standingIdle == null ? 0f : standingIdle.postureWeight(StandingIdle.Role.FLOOR);
        double recumbentFit = FIGURE_HEIGHT * (1 - .16 * onFloor)
                / (2 * FIELD_TANGENT * ((double) width / height) * .75);
        distance += Math.max(0, recumbentFit - distance) * restFraming;
        targetY -= FIGURE_HEIGHT * .24f * restFraming * (1 - overview * .4);
        double seated = standingIdle == null ? 0 : standingIdle.postureWeight(StandingIdle.Role.SEAT);
        targetY -= FIGURE_HEIGHT * .12f * seated;
        double crouching = standingIdle == null ? 0 : standingIdle.postureWeight(StandingIdle.Role.CROUCH);
        targetY -= FIGURE_HEIGHT * .13f * crouching;
        distance *= 1 + insetFraming * .93;
        targetY -= FIGURE_HEIGHT * .76 * insetFraming;
        double radius = distance * Math.cos(elevation);
        camera.lookAt(radius * sin, targetY + distance * Math.sin(elevation), radius * cos,
                0, targetY, 0, 0, 1, 0);
        setStudioHalfVector(sin * radius / distance, Math.sin(elevation), cos * radius / distance);
    }

    private void setStudioHalfVector(double vx, double vy, double vz) {
        if (modelMaterials == VrmAsset.MaterialProfile.STUDIO) {
            double x = KEY_DIRECTION[0] + vx;
            double y = KEY_DIRECTION[1] + vy;
            double z = KEY_DIRECTION[2] + vz;
            double halfLength = Math.sqrt(x * x + y * y + z * z);
            double inverse = 1.0 / halfLength;
            lightHalfVector[0] = (float) (x * inverse);
            lightHalfVector[1] = (float) (y * inverse);
            lightHalfVector[2] = (float) (z * inverse);
            lightHalfVector[3] = (float) halfLength;
            view.setMaterialGlobal(1, lightHalfVector);
        }
    }

    private void updateScanner() {
        if (destroyed) return;
        boolean active = calibration && scanProgress > 0f && scanProgress < 1f;
        if (scannerVisible != active) {
            scannerVisible = active;
            if (active) {
                if (scanner != null) scene.addEntities(scanner.getEntities());
                if (!budgetDevice) scene.addEntity(scanLight);
            } else {
                if (scanner != null) scene.removeEntities(scanner.getEntities());
                if (!budgetDevice) scene.removeEntity(scanLight);
            }
        }
        if (!active) return;
        float height = .23f + 2.38f * scanProgress;
        if (scanner != null) {
            Matrix.setIdentityM(scanTransform, 0);
            Matrix.translateM(scanTransform, 0, 0f, height, 0f);
            float radiusScale = Math.max(1f, Math.min(1.25f, Math.max(figureWidth, figureDepth) * .56f));
            Matrix.scaleM(scanTransform, 0, radiusScale, 1f, radiusScale);
            setAssetTransform(scanner, scanTransform);
        }
        if (!budgetDevice) {
            LightManager lights = engine.getLightManager();
            int instance = lights.getInstance(scanLight);
            lights.setPosition(instance, 0f, height, .42f);
            lights.setIntensity(instance, 720f);
        }
    }

    private void releaseSwapChain() {
        displayHelper.detach();
        lastSubmittedNanos = 0L;
        lastPoseNanos = 0L;
        if (swapChain != null) {
            engine.destroySwapChain(swapChain);
            swapChain = null;
            engine.flushAndWait();
        }
    }

    private void removeAsset(FilamentAsset asset) {
        if (asset == null) return;
        scene.removeEntities(asset.getEntities());
        assetLoader.destroyAsset(asset);
    }

    private void destroyLight(int light) {
        scene.removeEntity(light);
        engine.destroyEntity(light);
        entities.destroy(light);
    }

    private ByteBuffer readBundled(String path) throws IOException {
        try (AssetFileDescriptor descriptor = context.getAssets().openFd(path);
                FileInputStream source = descriptor.createInputStream()) {
            long size = descriptor.getLength();
            if (size > 0L && size <= MAX_MODEL_BYTES) {
                return source.getChannel().map(FileChannel.MapMode.READ_ONLY,
                        descriptor.getStartOffset(), size).order(ByteOrder.LITTLE_ENDIAN);
            }
        } catch (IOException compressedAsset) {
            // AssetManager.open also reads ZIP-compressed assets.
        }
        try (InputStream source = context.getAssets().open(path)) {
            return readStream(source);
        }
    }

    private static ByteBuffer readStream(InputStream source) throws IOException {
        return readStream(source, MAX_MODEL_BYTES, "模型超过 48 MB。");
    }

    private static ByteBuffer readStream(InputStream source, int limit, String tooLarge) throws IOException {
        ModelBytes output = new ModelBytes();
        byte[] block = new byte[64 * 1024];
        for (int count; (count = source.read(block)) >= 0;) {
            if (Thread.currentThread().isInterrupted()) throw new IOException("读取已取消。");
            if (output.size() + count > limit) throw new IOException(tooLarge);
            output.write(block, 0, count);
        }
        return output.copyToDirectBuffer();
    }

    private static final class ModelBytes extends ByteArrayOutputStream {
        ByteBuffer copyToDirectBuffer() {
            ByteBuffer buffer = ByteBuffer.allocateDirect(count).order(ByteOrder.LITTLE_ENDIAN);
            buffer.put(buf, 0, count);
            buffer.flip();
            return buffer;
        }
    }
}
