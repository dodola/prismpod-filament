package com.prismpod.filament;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.PointF;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.util.Locale;

public final class MainActivity extends Activity {
    private static final int PICK_VRM = 15;
    private static final int PICK_MOTION = 16;
    private static final int PICK_MUSIC = 17;
    private static final int CONVERSATION_MIC = 18;
    private static final int PAPER = 0xfff8f7f3;
    private static final int INK = 0xff242624;
    private static final int MUTED = 0xff4f5652;
    private static final int RULE = 0xffc5cac2;
    private static final int ERROR = 0xff862a23;
    private static final String RAKI = "models/raki.vrm";
    private static final String MIKU = "models/model-2.vrm";
    private static final long SCAN_MS = 1200;
    private static final Lens[] TASKS = { Lens.FRONT, Lens.RIGHT, Lens.REAR, Lens.TOP };
    private static final String[] TITLES = { "校准舱心", "测量侧光", "读取背面信标", "锁定顶部轮廓" };
    private static final String[] BRIEFS = {
            "在正面镜头扫描角色，建立投影基准。",
            "切到右侧镜头，扫描角色的侧面轮廓。",
            "绕到背面，扫描展箱的返回信标。",
            "切到俯视镜头，完成最后一次投影扫描。"
    };

    enum Lens {
        FRONT("正面", 0, 0), RIGHT("右侧", 90, 0), REAR("背面", 180, 0),
        LEFT("左侧", -90, 0), TOP("俯视", 0, 64);

        final String label;
        final float yaw;
        final float pitch;

        Lens(String label, float yaw, float pitch) {
            this.label = label;
            this.yaw = yaw;
            this.pitch = pitch;
        }
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Button[] lenses = new Button[Lens.values().length];
    private final Runnable scanTick = this::advanceScan;
    private final Runnable fuiHold = this::openFuiFromHold;
    private SharedPreferences preferences;
    private BoothRenderer renderer;
    private ViewingInput viewing;
    private WorkshopLibrary library;
    private WorkshopPanel workshop;
    private BoothMusic music;
    private VoicePanel voice;
    private SurfaceView surface;
    private FrameLayout root;
    private FuiMenu fuiMenu;
    private LinearLayout overlay;
    private LinearLayout menu;
    private LinearLayout bottom;
    private LinearLayout cameraRail;
    private LinearLayout mission;
    private Button showMenu;
    private Button modeButton;
    private Button rakiButton;
    private Button mikuButton;
    private Button importButton;
    private Button faceButton;
    private Button recenterButton;
    private Button tiltButton;
    private Button antialiasButton;
    private Button occlusionButton;
    private Button motionImportButton;
    private Button motionStopButton;
    private Button sleepButton;
    private Button seatButton;
    private Button crouchButton;
    private Button floorButton;
    private Button scanButton;
    private TextView sensorStatus;
    private TextView modelStatus;
    private TextView modelLoading;
    private TextView motionStatus;
    private TextView missionCount;
    private TextView missionTitle;
    private TextView missionBrief;
    private TextView angleReadout;
    private TextView faceIndicator;
    private ProgressBar scanMeter;
    private Lens lens = Lens.FRONT;
    private float yaw;
    private float pitch;
    private float tiltYaw;
    private float tiltPitch;
    private float touchX;
    private float touchY;
    private float dragYaw;
    private float dragPitch;
    private int pointer = -1;
    private int touchSlop;
    private int step;
    private long started = -1;
    private boolean booth;
    private boolean menuOpen;
    private boolean fuiOpen;
    private boolean fuiCameras = true;
    private boolean fuiHeld;
    private boolean workshopOpen;
    private boolean voiceOpen;
    private boolean faceOn;
    private boolean tiltOn;
    private boolean antialias;
    private boolean ambientOcclusion;
    private boolean motionLoading;
    private boolean loading;
    private boolean dragging;
    private StandingIdle.Role posture;
    private boolean immersiveConfigured;
    private String model;
    private String pendingModel;
    private String modelName;
    private String motionName;
    private Uri modelImport;
    private Uri motionImport;
    private Uri musicImport;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        touchSlop = ViewConfiguration.get(this).getScaledTouchSlop();
        preferences = getSharedPreferences("prism-native", MODE_PRIVATE);
        Configuration configuration = getResources().getConfiguration();
        float defaultRatio = (float) configuration.screenWidthDp / Math.max(1, configuration.screenHeightDp);
        booth = preferences.getBoolean("booth", defaultRatio > 0.57f && defaultRatio < 0.70f);
        step = Math.max(0, Math.min(TASKS.length, preferences.getInt("step", 0)));
        antialias = preferences.getBoolean("fxaa", false);
        ambientOcclusion = preferences.getBoolean("ao", true);
        model = MIKU.equals(preferences.getString("model", RAKI)) ? MIKU : RAKI;
        library = new WorkshopLibrary(this, RAKI, MIKU);
        createLayout();
        music = new BoothMusic(this, new BoothMusic.Listener() {
            @Override
            public void onSongReady(Uri uri, String title) {
                if (uri.equals(musicImport)) {
                    finishCollectionImport(WorkshopLibrary.Kind.MUSIC, musicImport, title);
                    musicImport = null;
                }
            }

            @Override
            public void onPlayback(BoothMusic.Beat beat) {
                if (renderer != null) renderer.syncMusic(beat);
            }

            @Override
            public void onMusicState(String status, boolean hasSong, boolean playing) {
                workshop.setMusic(status, hasSong, playing);
                updatePostureControls();
            }
        });
        viewing = new ViewingInput(this, new ViewingInput.Listener() {
            @Override
            public void onObservation(float horizontal, float vertical) {
                if (faceOn) {
                    if (renderer != null) renderer.setObserver(horizontal, vertical);
                    move(horizontal, vertical, null);
                }
                else if (tiltOn) move(tiltYaw + horizontal * 1.8f, tiltPitch + vertical * 1.45f, null);
            }

            @Override
            public void onFaceStatus(String status) {
                updateFaceStatus(status);
            }
        });
        try {
            renderer = new BoothRenderer(this, surface, new BoothRenderer.Listener() {
                @Override
                public void onModelReady(String name) {
                    runOnUiThread(() -> finishModel(name, null));
                }

                @Override
                public void onModelError(String message) {
                    runOnUiThread(() -> finishModel(null, message));
                }

                @Override
                public void onMotionChanged(String name) {
                    if (name != null && motionImport != null) {
                        finishCollectionImport(WorkshopLibrary.Kind.MOTION, motionImport, documentTitle(motionImport, name));
                    }
                    motionImport = null;
                    motionName = name;
                    motionLoading = false;
                    showMotionStatus(name == null ? "" : "正在播放 " + name, false);
                    setEnabledModelControls(!loading);
                }

                @Override
                public void onMotionError(String message) {
                    motionImport = null;
                    motionLoading = false;
                    showMotionStatus(message, true);
                    setEnabledModelControls(!loading);
                }

                @Override
                public void onPostureChanged(StandingIdle.Role mode) {
                    posture = mode;
                    updatePostureControls();
                }

                @Override
                public void onFuiFrame(FuiProjection.Frame frame) {
                    fuiMenu.render(frame);
                }
            });
            renderer.setFrontView(lens == Lens.FRONT, faceOn);
            renderer.setView(yaw, pitch);
            renderer.setCalibration(!booth);
            renderer.setAntialias(antialias);
            renderer.setAmbientOcclusion(ambientOcclusion);
            loadBuiltIn(model);
        } catch (RuntimeException | LinkageError error) {
            android.util.Log.e("PrismPod", "Filament initialization failed", error);
            finishModel(null, "无法启动三维渲染，请重新打开应用。");
        }
        updateMode();
        updateViewUi();
    }

    private void createLayout() {
        root = new FrameLayout(this);
        root.setBackgroundColor(0xffeeede9);
        surface = new SurfaceView(this);
        surface.setContentDescription("实时三维全息展箱");
        surface.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_YES);
        root.addView(surface, new FrameLayout.LayoutParams(-1, -1));
        surface.setOnTouchListener(this::touch);
        surface.setOnLongClickListener(view -> openFuiAt(pointer >= 0 ? touchX : view.getWidth() * .5f,
                pointer >= 0 ? touchY : view.getHeight() * .39f));
        surface.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_LONG_CLICK);
                info.setLongClickable(fuiAvailable());
                if (fuiAvailable()) {
                    info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                            AccessibilityNodeInfo.ACTION_LONG_CLICK, "长按唤出舱内菜单"));
                }
                if (!canTouchAvatar()) return;
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(R.id.pat_head, "摸摸头"));
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(R.id.pat_body, "打招呼"));
            }

            @Override
            public boolean performAccessibilityAction(View host, int action, Bundle arguments) {
                if (canTouchAvatar() && action == R.id.pat_head) {
                    return renderer.reactToTouch(StandingIdle.Role.HEAD);
                }
                if (canTouchAvatar() && action == R.id.pat_body) {
                    return renderer.reactToTouch(StandingIdle.Role.BODY);
                }
                return super.performAccessibilityAction(host, action, arguments);
            }
        });

        fuiMenu = new FuiMenu(this, new FuiMenu.Actions() {
            @Override public void close() { setFuiOpen(false); }
            @Override public void showCameras() { setFuiCameras(true); }
            @Override public void showModels() { setFuiCameras(false); }
            @Override public void chooseLens(Lens target) { MainActivity.this.chooseLens(target); }
            @Override public void chooseModel(boolean miku) { loadBuiltIn(miku ? MIKU : RAKI); }
            @Override public void openVoice() { MainActivity.this.openVoice(); }
            @Override public void openWorkshop() { MainActivity.this.openWorkshop(); }
            @Override public void openSettings() {
                menuOpen = true;
                updateMode();
            }
        });
        root.addView(fuiMenu, new FrameLayout.LayoutParams(-1, -1));

        overlay = new LinearLayout(this);
        overlay.setOrientation(LinearLayout.VERTICAL);
        root.addView(overlay, new FrameLayout.LayoutParams(-1, -1));
        overlay.setOnApplyWindowInsetsListener((view, insets) -> {
            int[] edges = safeInsets(insets);
            if (Build.VERSION.SDK_INT >= 30 && voiceOpen) {
                edges[3] = Math.max(edges[3], insets.getInsets(WindowInsets.Type.ime()).bottom);
            }
            view.setPadding(edges[0] + dp(12), edges[1] + dp(12),
                    edges[2] + dp(12), edges[3] + dp(12));
            return insets;
        });

        LinearLayout topRow = row();
        faceIndicator = label("人脸跟踪已开启", 12);
        faceIndicator.setPadding(dp(8), dp(6), dp(8), dp(6));
        faceIndicator.setBackground(shape(PAPER, RULE));
        faceIndicator.setVisibility(View.GONE);
        topRow.addView(faceIndicator, new LinearLayout.LayoutParams(-2, -2));
        topRow.addView(new View(this), new LinearLayout.LayoutParams(0, 1, 1));
        showMenu = button("控制", () -> {
            if (workshopOpen) dismissWorkshop();
            if (voiceOpen) dismissVoice();
            menuOpen = !menuOpen;
            updateMode();
        });
        showMenu.setMinWidth(dp(48));
        topRow.addView(showMenu, new LinearLayout.LayoutParams(-2, dp(46)));
        overlay.addView(topRow, new LinearLayout.LayoutParams(-1, -2));

        menu = panel();
        modelStatus = label("", 13);
        modelStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        menu.addView(modelStatus, new LinearLayout.LayoutParams(-1, -2));
        modeButton = button("返回校准", () -> applyMode(!booth));
        antialiasButton = button("抗锯齿关闭", this::toggleAntialias);
        occlusionButton = button("AO 已开启", this::toggleOcclusion);
        addButtons(menu, modeButton, antialiasButton, occlusionButton);
        rakiButton = button("Raki Kazuki", () -> loadBuiltIn(RAKI));
        mikuButton = button("初音未来 V3", () -> loadBuiltIn(MIKU));
        importButton = button("导入 VRM", this::pickVrm);
        addButtons(menu, rakiButton, mikuButton, importButton);
        motionImportButton = button("导入 VRMA 动作", this::pickMotion);
        motionStopButton = button("停止动作", () -> { if (renderer != null) renderer.clearMotion(); });
        motionImportButton.setEnabled(false);
        motionStopButton.setEnabled(false);
        addButtons(menu, motionImportButton, motionStopButton);
        motionStatus = label("", 12);
        motionStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        motionStatus.setVisibility(View.GONE);
        menu.addView(motionStatus, new LinearLayout.LayoutParams(-1, -2));
        faceButton = button("人脸跟踪", () -> setFace(!faceOn));
        recenterButton = button("重新居中", () -> { if (viewing != null && faceOn) viewing.recenterFace(); });
        recenterButton.setVisibility(View.GONE);
        tiltButton = button("姿态控制", () -> setTilt(!tiltOn));
        addButtons(menu, faceButton, recenterButton, tiltButton);
        sleepButton = button("休息", () -> togglePosture(StandingIdle.Role.SLEEP));
        seatButton = button("坐台沿", () -> togglePosture(StandingIdle.Role.SEAT));
        addButtons(menu, sleepButton, seatButton, button("工坊", this::openWorkshop),
                button("对话", this::openVoice));
        crouchButton = button("蹲下", () -> togglePosture(StandingIdle.Role.CROUCH));
        floorButton = button("侧卧", () -> togglePosture(StandingIdle.Role.FLOOR));
        addButtons(menu, crouchButton, floorButton);
        sensorStatus = label("", 12);
        sensorStatus.setTextColor(MUTED);
        sensorStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        sensorStatus.setVisibility(View.GONE);
        menu.addView(sensorStatus, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams menuParams = new LinearLayout.LayoutParams(panelWidth(), -2);
        menuParams.gravity = Gravity.END;
        menuParams.topMargin = dp(6);
        overlay.addView(menu, menuParams);

        overlay.addView(new View(this), new LinearLayout.LayoutParams(1, 0, 1));
        bottom = column();
        bottom.addOnLayoutChangeListener((view, left, top, right, bottom, oldLeft, oldTop,
                oldRight, oldBottom) -> updateControlInset());
        cameraRail = panel();
        LinearLayout views = row();
        for (Lens candidate : Lens.values()) {
            Button item = button(candidate.label, () -> chooseLens(candidate));
            lenses[candidate.ordinal()] = item;
            addEqual(views, item);
        }
        cameraRail.addView(views, new LinearLayout.LayoutParams(-1, -2));
        bottom.addView(cameraRail, new LinearLayout.LayoutParams(-1, -2));
        mission = panel();
        missionCount = label("", 12);
        missionCount.setTextColor(MUTED);
        angleReadout = label("", 12);
        angleReadout.setGravity(Gravity.END);
        LinearLayout status = row();
        status.addView(missionCount, new LinearLayout.LayoutParams(0, -2, 1));
        status.addView(angleReadout, new LinearLayout.LayoutParams(-2, -2));
        mission.addView(status);
        missionTitle = label("", 21);
        missionTitle.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        missionTitle.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        mission.addView(missionTitle);
        missionBrief = label("", 13);
        mission.addView(missionBrief);
        scanMeter = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        scanMeter.setMax(100);
        scanMeter.setProgressTintList(ColorStateList.valueOf(0xff675528));
        scanMeter.setContentDescription("扫描进度");
        mission.addView(scanMeter, new LinearLayout.LayoutParams(-1, dp(7)));
        scanButton = button("开始扫描", this::scan);
        LinearLayout.LayoutParams scanParams = new LinearLayout.LayoutParams(-1, dp(46));
        scanParams.topMargin = dp(6);
        mission.addView(scanButton, scanParams);
        LinearLayout.LayoutParams missionParams = new LinearLayout.LayoutParams(-1, -2);
        missionParams.topMargin = dp(7);
        bottom.addView(mission, missionParams);
        workshop = new WorkshopPanel(this, library);
        bottom.addView(workshop.view(), new LinearLayout.LayoutParams(-1, -2));
        voice = new VoicePanel(this, preferences);
        bottom.addView(voice.view(), new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams bottomParams = new LinearLayout.LayoutParams(panelWidth(), -2);
        bottomParams.gravity = Gravity.CENTER_HORIZONTAL;
        overlay.addView(bottom, bottomParams);

        modelLoading = label("正在载入内置形象…", 15);
        modelLoading.setGravity(Gravity.CENTER);
        modelLoading.setPadding(dp(12), dp(10), dp(12), dp(10));
        modelLoading.setBackground(shape(PAPER, RULE));
        modelLoading.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        FrameLayout.LayoutParams loadingParams = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        root.addView(modelLoading, loadingParams);
        modelLoading.setVisibility(View.GONE);
        setContentView(root);
    }

    private int[] safeInsets(WindowInsets insets) {
        if (Build.VERSION.SDK_INT >= 30) {
            int mask = booth ? WindowInsets.Type.displayCutout()
                    : WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout();
            android.graphics.Insets safe = insets.getInsets(mask);
            return new int[] { safe.left, safe.top, safe.right, safe.bottom };
        }
        return new int[] { insets.getSystemWindowInsetLeft(), booth ? 0 : insets.getSystemWindowInsetTop(),
                insets.getSystemWindowInsetRight(), booth ? 0 : insets.getSystemWindowInsetBottom() };
    }

    private void applyMode(boolean useBooth) {
        cancelScan();
        booth = useBooth;
        menuOpen = false;
        preferences.edit().putBoolean("booth", booth).apply();
        if (renderer != null) renderer.setCalibration(!booth);
        updateMode();
    }

    private void updateMode() {
        if (root == null) return;
        showMenu.setText(menuOpen ? "收起" : "控制");
        showMenu.setContentDescription(menuOpen ? "收起控制" : "打开控制");
        showMenu.setVisibility(fuiAvailable() ? View.GONE : View.VISIBLE);
        modeButton.setText(booth ? "返回校准" : "全屏展示");
        menu.setVisibility(menuOpen ? View.VISIBLE : View.GONE);
        boolean drawer = workshopOpen || voiceOpen;
        bottom.setVisibility(!booth || menuOpen || drawer ? View.VISIBLE : View.GONE);
        cameraRail.setVisibility(drawer ? View.GONE : View.VISIBLE);
        mission.setVisibility(booth || drawer ? View.GONE : View.VISIBLE);
        String sampling = renderer == null ? "" : renderer.antialiasName();
        antialiasButton.setText(antialias && !sampling.isEmpty() ? "抗锯齿 " + sampling
                : antialias ? "抗锯齿已开启" : "抗锯齿关闭");
        selectStyle(antialiasButton, antialias);
        occlusionButton.setText(ambientOcclusion ? "AO 已开启" : "AO 关闭");
        occlusionButton.setContentDescription(ambientOcclusion ? "环境光遮蔽已开启" : "环境光遮蔽关闭");
        selectStyle(occlusionButton, ambientOcclusion);
        updatePostureControls();
        updateControlInset();
        updateFui();
        overlay.requestApplyInsets();
        applySystemBars();
    }

    private boolean fuiAvailable() {
        return booth && renderer != null && !menuOpen && !workshopOpen && !voiceOpen;
    }

    private void setFuiOpen(boolean open) {
        if (!fuiOpen && open) fuiCameras = true;
        fuiOpen = open;
        updateFui();
    }

    private boolean openFuiAt(float x, float y) {
        if (!fuiAvailable()) return false;
        PointF anchor = fuiMenu.anchor(x, y);
        renderer.setFuiOrigin(anchor.x, anchor.y);
        setFuiOpen(true);
        return true;
    }

    private void openFuiFromHold() {
        if (pointer >= 0 && !dragging && fuiAvailable()) fuiHeld = surface.performLongClick(touchX, touchY);
    }

    private void setFuiCameras(boolean cameras) {
        fuiCameras = cameras;
        updateFui();
    }

    private void updateFui() {
        boolean available = fuiAvailable();
        if (!available) fuiOpen = false;
        fuiMenu.setState(available, fuiOpen, fuiCameras);
        if (renderer != null) renderer.setFuiState(available, fuiOpen, fuiCameras);
    }

    private void applySystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            if (!immersiveConfigured) {
                getWindow().setDecorFitsSystemWindows(false);
                getWindow().setStatusBarColor(Color.TRANSPARENT);
                getWindow().setNavigationBarColor(Color.TRANSPARENT);
                immersiveConfigured = true;
            }
            WindowInsetsController controller = getWindow().getInsetsController();
            if (controller != null) {
                controller.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                int lightBars = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(lightBars, lightBars);
                if (booth) controller.hide(WindowInsets.Type.systemBars());
                else controller.show(WindowInsets.Type.systemBars());
            }
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= 26) flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            if (booth) flags |= View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY;
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
        root.requestApplyInsets();
    }

    private boolean touch(View view, MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pointer = event.getPointerId(0);
                touchX = event.getX();
                touchY = event.getY();
                dragging = false;
                fuiHeld = false;
                ui.removeCallbacks(fuiHold);
                if (fuiAvailable()) ui.postDelayed(fuiHold, ViewConfiguration.getLongPressTimeout());
                return true;
            case MotionEvent.ACTION_MOVE:
                if (fuiHeld) return true;
                int index = event.findPointerIndex(pointer);
                if (index < 0) return true;
                float dx = event.getX(index) - touchX;
                float dy = event.getY(index) - touchY;
                if (!dragging) {
                    if (dx * dx + dy * dy <= touchSlop * touchSlop) return true;
                    ui.removeCallbacks(fuiHold);
                    float distance = (float) Math.hypot(dx, dy);
                    touchX += dx * touchSlop / distance;
                    touchY += dy * touchSlop / distance;
                    dragging = true;
                    stopInputs();
                    dragYaw = yaw;
                    dragPitch = pitch;
                }
                float density = getResources().getDisplayMetrics().density;
                move(dragYaw - (event.getX(index) - touchX) * 0.72f / density,
                        dragPitch + (event.getY(index) - touchY) * 0.62f / density, null);
                return true;
            case MotionEvent.ACTION_UP:
                float releaseX = event.getX() - touchX;
                float releaseY = event.getY() - touchY;
                boolean tap = pointer >= 0 && !dragging && !fuiHeld
                        && releaseX * releaseX + releaseY * releaseY <= touchSlop * touchSlop
                        && event.getEventTime() - event.getDownTime() < ViewConfiguration.getLongPressTimeout()
                        && view.getWidth() > 0 && view.getHeight() > 0;
                if (tap && canTouchAvatar()
                        && renderer.touchAvatar(event.getX() / view.getWidth(), event.getY() / view.getHeight())) {
                    view.performClick();
                    view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                } else if (tap && fuiOpen) {
                    setFuiOpen(false);
                }
                finishTouch();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
            case MotionEvent.ACTION_CANCEL:
                finishTouch();
                return true;
            default:
                return true;
        }
    }

    private boolean canTouchAvatar() {
        return renderer != null && modelName != null && !loading && started < 0;
    }

    private void finishTouch() {
        ui.removeCallbacks(fuiHold);
        pointer = -1;
        fuiHeld = false;
        if (dragging) {
            dragging = false;
            chooseLens(lens);
        }
    }

    private void chooseLens(Lens target) {
        stopInputs();
        move(target == Lens.TOP ? yaw : target.yaw, target.pitch, target);
    }

    private void move(float horizontal, float vertical, Lens force) {
        yaw = wrap(horizontal);
        pitch = Math.max(-16f, Math.min(66f, vertical));
        lens = force == null ? closestLens() : force;
        if (renderer != null) {
            renderer.setFrontView(lens == Lens.FRONT && !dragging && !tiltOn, faceOn);
            renderer.setView(yaw, pitch);
            renderer.setFuiLens(lens == Lens.TOP ? yaw : lens.yaw, force != null);
        }
        if (started >= 0 && !aligned()) cancelScan();
        updateViewUi();
    }

    private Lens closestLens() {
        if (pitch >= (lens == Lens.TOP ? 43 : 52)) return Lens.TOP;
        if (lens != Lens.TOP && Math.abs(wrap(yaw - lens.yaw)) <= 52) return lens;
        return Lens.values()[Math.floorMod(Math.round(yaw / 90), 4)];
    }

    private static float wrap(float angle) {
        return ((angle % 360 + 540) % 360) - 180;
    }

    private boolean aligned() {
        if (step >= TASKS.length || lens != TASKS[step]) return false;
        if (lens == Lens.TOP) return pitch >= 50f;
        return Math.abs(wrap(yaw - lens.yaw)) <= 28 && Math.abs(pitch) <= 32;
    }

    private void scan() {
        if (step == TASKS.length) {
            step = 0;
            rememberProgress();
            chooseLens(Lens.FRONT);
            return;
        }
        if (!aligned() || loading || modelName == null || started >= 0) return;
        started = SystemClock.uptimeMillis();
        advanceScan();
    }

    private void advanceScan() {
        if (started < 0) return;
        float progress = Math.min(1, (SystemClock.uptimeMillis() - started) / (float) SCAN_MS);
        scanMeter.setProgress(Math.round(progress * 100));
        if (renderer != null) renderer.setScanProgress(progress);
        if (progress >= 1) {
            started = -1;
            step++;
            rememberProgress();
        } else {
            ui.postDelayed(scanTick, 32);
        }
        updateViewUi();
    }

    private void cancelScan() {
        if (started < 0) return;
        started = -1;
        ui.removeCallbacks(scanTick);
        if (renderer != null) renderer.setScanProgress(0);
        scanMeter.setProgress(0);
        updateViewUi();
    }

    private void rememberProgress() {
        preferences.edit().putInt("step", step).apply();
        scanMeter.setProgress(step == TASKS.length ? 100 : 0);
        if (renderer != null) renderer.setScanProgress(0);
        updateViewUi();
    }

    private void updateViewUi() {
        if (missionTitle == null) return;
        fuiMenu.selectLens(lens);
        for (Lens candidate : Lens.values()) selectStyle(lenses[candidate.ordinal()], candidate == lens);
        boolean finished = step == TASKS.length;
        String status = String.format(Locale.ROOT, "%s  %03d° / %02d°",
                lens.label, Math.floorMod(Math.round(yaw), 360), Math.round(pitch));
        setText(angleReadout, status);
        setText(missionCount, String.format(Locale.ROOT, "投影校准  %02d / %02d", Math.min(step + 1, TASKS.length), TASKS.length));
        setText(missionTitle, finished ? "全息舱已校准" : TITLES[step]);
        setText(missionBrief, finished ? "四路投影已同步，可以自由观察或重新校准。" : BRIEFS[step]);
        setText(scanButton, finished ? "重新校准" : started >= 0 ? "正在扫描" : aligned() ? "开始扫描" : "等待对准");
        scanButton.setEnabled(!loading && modelName != null && started < 0 && (finished || aligned()));
        selectStyle(scanButton, scanButton.isEnabled());
        if (finished) scanMeter.setProgress(100);
    }

    private void loadBuiltIn(String path) {
        if (renderer == null || loading) return;
        beginModel(path);
        renderer.loadBuiltIn(path);
    }

    private void pickVrm() {
        if (renderer == null || loading) return;
        stopInputs();
        openDocument(PICK_VRM);
    }

    private void pickMotion() {
        if (renderer == null || loading || motionLoading || modelName == null) return;
        openDocument(PICK_MOTION);
    }

    private void openWorkshop() {
        if (voiceOpen) dismissVoice();
        menuOpen = false;
        workshopOpen = true;
        workshop.reopen();
        updateMode();
    }

    void dismissWorkshop() {
        if (!workshopOpen) return;
        workshopOpen = false;
        workshop.hide();
        updateMode();
    }

    private void openVoice() {
        if (workshopOpen) dismissWorkshop();
        menuOpen = false;
        voiceOpen = true;
        voice.show();
        updateMode();
    }

    void dismissVoice() {
        if (!voiceOpen) return;
        voiceOpen = false;
        voice.hide();
        updateMode();
    }

    void requestConversationMic() {
        prepareConversationTurn();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            voice.listen();
        } else {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, CONVERSATION_MIC);
        }
    }

    void prepareConversationTurn() {
        if (music != null) music.pause();
        if (renderer != null && (motionLoading || motionName != null)) renderer.clearMotion();
    }

    void setConversationMouth(float amount) {
        if (renderer != null) renderer.setSpeakingMouth(amount);
    }

    String localConversationReply(String message) {
        String text = message.toLowerCase(Locale.ROOT);
        if (text.contains("起身") || text.contains("起来") || text.contains("唤醒")
                || text.contains("醒醒") || text.contains("stand up") || text.contains("wake up")) {
            return renderer != null && renderer.setPosture(null) ? "我起来了。" : "我已经站在这里了。";
        }
        if (text.contains("坐台") || text.contains("坐下") || text.contains("sit down") || text.equals("sit")) {
            return renderer != null && renderer.setPosture(StandingIdle.Role.SEAT)
                    ? "我坐到台沿上了。" : "打开全屏展示后，我就能坐到台沿上。";
        }
        if (text.contains("休息") || text.contains("睡觉") || text.contains("晚安") || text.equals("sleep")) {
            return renderer != null && renderer.setPosture(StandingIdle.Role.SLEEP)
                    ? "我休息一会儿。想叫醒我时，轻轻点一下就好。" : "打开全屏展示后，我就能休息。";
        }
        if (text.contains("你好") || text.contains("嗨") || text.contains("hello") || text.equals("hi")) {
            if (renderer != null) renderer.reactToTouch(StandingIdle.Role.BODY);
            return "你好，很高兴见到你。";
        }
        if (text.contains("谢谢") || text.contains("thank")) return "不客气，我就在这里。";
        return "我在这里陪你。你可以跟我打招呼，也可以叫我坐下、休息或起身。";
    }

    void pickWorkshopFile(WorkshopLibrary.Kind kind) {
        switch (kind) {
            case MODEL -> pickVrm();
            case MOTION -> pickMotion();
            case MUSIC -> openDocument(PICK_MUSIC);
        }
    }

    void selectWorkshopEntry(WorkshopLibrary.Kind kind, WorkshopLibrary.Entry entry) {
        if (renderer == null) return;
        switch (kind) {
            case MODEL -> {
                if (loading || motionLoading) return;
                if (entry.asset() != null) loadBuiltIn(entry.asset());
                else {
                    beginModel(null);
                    renderer.loadModel(entry.document());
                }
            }
            case MOTION -> loadSelectedMotion(entry.document(), entry.asset());
            case MUSIC -> {
                musicImport = null;
                if (music.uses(entry.document())) toggleWorkshopMusic();
                else {
                    if (motionName != null || motionLoading) renderer.clearMotion();
                    music.select(entry.document(), entry.name());
                }
            }
        }
    }

    void stopWorkshopPreview() {
        if (renderer != null) renderer.clearMotion();
    }

    void toggleWorkshopMusic() {
        if (music == null) return;
        if (renderer != null && (motionName != null || motionLoading)) renderer.clearMotion();
        music.toggle();
    }

    void adjustWorkshopTempo(int change) {
        if (music != null) music.changeTempo(change);
    }

    private void openDocument(int request) {
        Intent picker = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        picker.addCategory(Intent.CATEGORY_OPENABLE);
        picker.setType(request == PICK_MUSIC ? "audio/*" : "*/*");
        picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            startActivityForResult(picker, request);
        } catch (android.content.ActivityNotFoundException error) {
            if (request == PICK_MUSIC) workshop.setMusic("系统文件选择器不可用。", false, false);
            else if (request == PICK_MOTION) showMotionStatus("系统文件选择器不可用。", true);
            else finishModel(null, "系统文件选择器不可用。");
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || renderer == null) return;
        Uri content = data.getData();
        if (content == null) return;
        if (request == PICK_MOTION && !loading && !motionLoading && modelName != null) {
            motionImport = content;
            loadSelectedMotion(content, null);
        } else if (request == PICK_VRM && !loading) {
            modelImport = content;
            beginModel(null);
            renderer.loadModel(content);
        } else if (request == PICK_MUSIC) {
            if (motionName != null || motionLoading) renderer.clearMotion();
            musicImport = content;
            music.select(content, documentTitle(content, "本地音乐"));
        }
    }

    private void loadSelectedMotion(Uri document, String asset) {
        if (loading || motionLoading || modelName == null) return;
        if (music != null) music.pause();
        motionLoading = true;
        showMotionStatus("正在载入动作…", false);
        setEnabledModelControls(true);
        if (asset != null) renderer.loadBundledMotion(asset);
        else renderer.loadMotion(document);
    }

    private void finishCollectionImport(WorkshopLibrary.Kind kind, Uri document, String title) {
        if (library.remember(kind, document, title)) {
            if (workshopOpen) workshop.refresh();
        } else {
            workshop.setAssets(false, motionName != null, "已打开文件，当前来源无法保存收藏。");
        }
    }

    private String documentTitle(Uri document, String fallback) {
        try (Cursor cursor = getContentResolver().query(document,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                String name = cursor.getString(0);
                if (name != null && !name.isEmpty()) return name;
            }
        } catch (RuntimeException unavailable) {
            android.util.Log.d("PrismPod", "Document display name unavailable");
        }
        return fallback;
    }

    private void beginModel(String path) {
        stopInputs();
        cancelScan();
        voice.pause();
        pendingModel = path;
        loading = true;
        modelLoading.setText(path == null ? "正在载入本地 VRM…" : "正在载入内置形象…");
        modelLoading.setVisibility(View.VISIBLE);
        setEnabledModelControls(false);
        updateViewUi();
    }

    private void finishModel(String name, String error) {
        if (isDestroyed()) return;
        loading = false;
        if (error != null) {
            String message = error.isBlank() ? "无法读取 VRM，请选择带内嵌资源的 VRM 文件。" : error;
            workshop.setAssets(false, motionName != null, message);
            modelStatus.setTextColor(ERROR);
            modelStatus.setText(message);
            modelLoading.setText(message);
            modelLoading.setVisibility(modelName == null ? View.VISIBLE : View.GONE);
        } else {
            if (pendingModel != null) preferences.edit().putString("model", pendingModel).apply();
            model = pendingModel;
            modelName = name == null || name.isBlank() ? "本地 VRM" : name;
            if (modelImport != null) {
                finishCollectionImport(WorkshopLibrary.Kind.MODEL, modelImport, documentTitle(modelImport, modelName));
            }
            modelStatus.setTextColor(INK);
            modelStatus.setText(modelName);
            voice.setAvatar(modelName, modelName.toLowerCase(Locale.ROOT).contains("miku") ? 16 : 7);
            workshop.setAssets(false, motionName != null, "已应用 " + modelName);
            surface.setContentDescription("全息展箱，" + modelName);
            modelLoading.setVisibility(View.GONE);
        }
        modelImport = null;
        setEnabledModelControls(renderer != null);
        selectStyle(rakiButton, RAKI.equals(model));
        selectStyle(mikuButton, MIKU.equals(model));
        pendingModel = null;
        updateViewUi();
    }

    private void setEnabledModelControls(boolean enabled) {
        fuiMenu.selectModel(RAKI.equals(model), MIKU.equals(model), enabled && !motionLoading);
        rakiButton.setEnabled(enabled && !motionLoading);
        mikuButton.setEnabled(enabled && !motionLoading);
        importButton.setEnabled(enabled && !motionLoading);
        motionImportButton.setEnabled(enabled && modelName != null && !motionLoading);
        motionStopButton.setEnabled(enabled && (motionName != null || motionLoading));
        updatePostureControls();
        workshop.setAssets(loading || motionLoading, motionName != null, null);
    }

    private void updatePostureControls() {
        sleepButton.setVisibility(booth ? View.VISIBLE : View.GONE);
        seatButton.setVisibility(booth ? View.VISIBLE : View.GONE);
        crouchButton.setVisibility(booth ? View.VISIBLE : View.GONE);
        floorButton.setVisibility(booth ? View.VISIBLE : View.GONE);
        updatePostureButton(sleepButton, StandingIdle.Role.SLEEP, "休息", "唤醒");
        updatePostureButton(seatButton, StandingIdle.Role.SEAT, "坐台沿", "起身");
        updatePostureButton(crouchButton, StandingIdle.Role.CROUCH, "蹲下", "起身");
        updatePostureButton(floorButton, StandingIdle.Role.FLOOR, "侧卧", "起身");
    }

    private void updatePostureButton(Button button, StandingIdle.Role option, String start, String stop) {
        boolean selected = posture == option;
        button.setEnabled(!loading && !motionLoading && renderer != null && renderer.canPose(option));
        button.setText(selected ? stop : start);
        selectStyle(button, selected);
    }

    private void togglePosture(StandingIdle.Role target) {
        if (renderer != null) renderer.setPosture(posture == target ? null : target);
    }

    private void updateControlInset() {
        if (renderer == null || surface.getHeight() <= 0) return;
        renderer.setControlInset(workshopOpen || voiceOpen
                ? (float) bottom.getHeight() / surface.getHeight() : 0f);
    }

    private void stopInputs() {
        if (faceOn) setFace(false);
        if (tiltOn) setTilt(false);
    }

    private void setFace(boolean enabled) {
        if (viewing == null || (enabled && loading)) return;
        if (enabled && !viewing.isFaceAvailable()) {
            showSensorMessage("当前设备没有可用的前置摄像头。");
            return;
        }
        if (enabled && tiltOn) setTilt(false);
        faceOn = enabled;
        if (enabled) move(0, 0, Lens.FRONT);
        viewing.setFaceEnabled(enabled);
        if (!enabled) updateFaceStatus("off");
    }

    private void updateFaceStatus(String status) {
        if (isDestroyed()) return;
        if ("off".equals(status) || "denied".equals(status) || "error".equals(status) || "unavailable".equals(status)) {
            faceOn = false;
        } else if (!faceOn) {
            return;
        }
        if (renderer != null) renderer.setObserverPresent("tracking".equals(status)
                || "calibrating".equals(status));
        String message = switch (status) {
            case "starting" -> "正在启动相机…";
            case "permission" -> "请在系统提示中选择是否允许使用相机。";
            case "calibrating" -> "从屏幕正中看向相机，保持片刻。";
            case "tracking" -> "左右移动或改变高度，轻微调整视角。";
            case "finding" -> "请进入相机视野，当前视角会保持。";
            case "denied" -> "相机权限未获允许。仍可拖动或点按镜头。";
            case "unavailable" -> "当前设备没有可用的前置摄像头。";
            case "error" -> "相机无法启动，请关闭其他相机应用后重试。";
            default -> "";
        };
        faceIndicator.setVisibility(faceOn ? View.VISIBLE : View.GONE);
        recenterButton.setVisibility(faceOn && !"permission".equals(status) ? View.VISIBLE : View.GONE);
        selectStyle(faceButton, faceOn);
        showSensorMessage(message);
    }

    private void setTilt(boolean enabled) {
        if (viewing == null) return;
        if (enabled && !viewing.isTiltAvailable()) {
            showSensorMessage("姿态传感器不可用，请拖动或点按镜头。");
            return;
        }
        if (enabled && faceOn) setFace(false);
        tiltOn = enabled;
        tiltYaw = yaw;
        tiltPitch = pitch;
        viewing.setTiltEnabled(enabled);
        selectStyle(tiltButton, enabled);
        showSensorMessage(enabled ? "转动或倾斜设备以切换视角。" : "");
    }

    private void toggleAntialias() {
        antialias = !antialias;
        preferences.edit().putBoolean("fxaa", antialias).apply();
        if (renderer != null) renderer.setAntialias(antialias);
        updateMode();
    }

    private void toggleOcclusion() {
        ambientOcclusion = !ambientOcclusion;
        preferences.edit().putBoolean("ao", ambientOcclusion).apply();
        if (renderer != null) renderer.setAmbientOcclusion(ambientOcclusion);
        updateMode();
    }

    private void showMotionStatus(String text, boolean error) {
        workshop.setAssets(loading || motionLoading, motionName != null, text);
        motionStatus.setTextColor(error ? ERROR : MUTED);
        setText(motionStatus, text);
        motionStatus.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void showSensorMessage(String message) {
        setText(sensorStatus, message);
        sensorStatus.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == CONVERSATION_MIC) {
            if (voiceOpen && results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) voice.listen();
            else if (voiceOpen) voice.denied();
            return;
        }
        if (viewing != null) viewing.onPermissionResult(request, results);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (renderer != null) {
            boolean reduce = Settings.Global.getFloat(getContentResolver(),
                    Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f;
            renderer.setReducedMotion(reduce);
            renderer.resume();
            updatePostureControls();
        }
        if (viewing != null) viewing.resume();
        if (root != null) applySystemBars();
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(fuiHold);
        pointer = -1;
        fuiHeld = false;
        dragging = false;
        cancelScan();
        if (music != null) music.pause();
        if (voice != null) voice.pause();
        if (viewing != null) viewing.pause();
        if (renderer != null) renderer.pause();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean focus) {
        super.onWindowFocusChanged(focus);
        if (focus && root != null) applySystemBars();
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        if (fuiOpen) setFuiOpen(false);
        if (menu != null) {
            menu.getLayoutParams().width = panelWidth();
            bottom.getLayoutParams().width = panelWidth();
            menu.requestLayout();
            bottom.requestLayout();
        }
        if (workshop != null) workshop.resize(configuration);
        if (voice != null) voice.resize(configuration);
    }

    @Override
    public void onBackPressed() {
        if (voiceOpen) {
            dismissVoice();
        } else if (workshopOpen) {
            dismissWorkshop();
        } else if (menuOpen) {
            menuOpen = false;
            updateMode();
        } else if (fuiOpen) {
            setFuiOpen(false);
        } else if (booth) {
            applyMode(false);
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacks(scanTick);
        ui.removeCallbacks(fuiHold);
        if (music != null) music.destroy();
        if (voice != null) voice.destroy();
        if (viewing != null) viewing.destroy();
        if (renderer != null) renderer.destroy();
        super.onDestroy();
    }

    private int panelWidth() {
        return dp(Math.max(1, Math.min(470, getResources().getConfiguration().screenWidthDp - 24)));
    }

    int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    TextView label(String text, float size) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextColor(INK);
        label.setTextSize(size);
        return label;
    }

    Button button(String text, Runnable action) {
        Button value = new Button(this);
        value.setAllCaps(false);
        value.setText(text);
        value.setTextSize(13);
        value.setMinWidth(0);
        value.setMinimumWidth(0);
        value.setMinHeight(dp(44));
        value.setPadding(dp(6), 0, dp(6), 0);
        value.setStateListAnimator(null);
        value.setOnClickListener(ignored -> action.run());
        selectStyle(value, false);
        return value;
    }

    void selectStyle(Button button, boolean selected) {
        if (Boolean.valueOf(selected).equals(button.getTag())) return;
        button.setTag(selected);
        button.setSelected(selected);
        button.setTextColor(ColorStateList.valueOf(selected ? Color.WHITE : INK));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0xff9eaaa7),
                shape(selected ? INK : PAPER, selected ? INK : RULE), null));
    }

    private GradientDrawable shape(int fill, int stroke) {
        GradientDrawable background = new GradientDrawable();
        background.setColor(fill);
        background.setStroke(dp(1), stroke);
        background.setCornerRadius(dp(6));
        return background;
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.HORIZONTAL);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    LinearLayout panel() {
        LinearLayout panel = column();
        panel.setPadding(dp(7), dp(7), dp(7), dp(7));
        panel.setBackground(shape(PAPER, RULE));
        return panel;
    }

    void addButtons(LinearLayout parent, Button... buttons) {
        LinearLayout row = row();
        for (Button button : buttons) addEqual(row, button);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(3);
        parent.addView(row, params);
    }

    void addEqual(LinearLayout row, Button button) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, dp(44), 1);
        params.setMarginEnd(dp(3));
        row.addView(button, params);
    }

    private static void setText(TextView view, String text) {
        if (!android.text.TextUtils.equals(view.getText(), text)) view.setText(text);
    }
}
