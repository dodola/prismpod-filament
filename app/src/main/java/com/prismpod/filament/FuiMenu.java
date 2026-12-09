package com.prismpod.filament;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.PointF;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import com.prismpod.filament.MainActivity.Lens;

/** Native text and touch targets registered to the Filament projection anchors. */
@SuppressLint("ViewConstructor") // MainActivity installs this programmatic view with its actions.
final class FuiMenu extends FrameLayout {
    private static final int INK = 0xff492d20;
    private static final int ORANGE = 0xffff852d;
    private static final int GLASS = 0xeefcf2e7;
    private static final int ACTIVE_GLASS = 0xfffcd3ab;
    private static final int RIM = 0xffe3b38f;
    private static final Lens[] ORBIT_LENSES = { Lens.LEFT, Lens.FRONT, Lens.RIGHT };

    interface Actions {
        void close();
        void showCameras();
        void showModels();
        void chooseLens(Lens lens);
        void chooseModel(boolean miku);
        void openVoice();
        void openWorkshop();
        void openSettings();
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF orbitOutline = new RectF();
    private final LinearLayout extraLenses;
    private final LinearLayout models;
    private final Button close;
    private final Button settings;
    private final Button[] tabs = new Button[4];
    private final Button[] trackButtons = new Button[3];
    private final Button rear;
    private final Button top;
    private final Button raki;
    private final Button miku;
    private final float[] points = new float[6];
    private FuiProjection.Frame layout;
    private Lens selected = Lens.FRONT;
    private boolean open;
    private boolean cameras = true;
    private int tabWidth;
    private int chipWidth;
    private int footerWidth;
    private int spreadY;

    FuiMenu(Context context, Actions actions) {
        super(context);
        setWillNotDraw(false);
        setLayoutDirection(LAYOUT_DIRECTION_LTR);
        setClipChildren(false);
        setClipToPadding(false);

        tabs[0] = button("镜头", Glyph.CAMERA, actions::showCameras);
        tabs[1] = button("角色", Glyph.PERSON, actions::showModels);
        tabs[2] = button("对话", Glyph.CHAT, actions::openVoice);
        tabs[3] = button("工坊", Glyph.TOOL, actions::openWorkshop);
        for (Button tab : tabs) addView(tab, floating(0, dp(48)));

        extraLenses = strip();
        rear = addChip(extraLenses, Lens.REAR.label, () -> actions.chooseLens(Lens.REAR));
        top = addChip(extraLenses, Lens.TOP.label, () -> actions.chooseLens(Lens.TOP));
        models = strip();
        raki = addChip(models, "Raki", () -> actions.chooseModel(false));
        miku = addChip(models, "初音未来", () -> actions.chooseModel(true));

        for (int i = 0; i < trackButtons.length; i++) {
            Lens lens = ORBIT_LENSES[i];
            trackButtons[i] = button(lens.label, null, () -> actions.chooseLens(lens));
            addView(trackButtons[i], floating(0, dp(44)));
        }

        settings = button("设置", null, actions::openSettings);
        settings.setContentDescription("打开展箱设置");
        addView(settings, floating(dp(62), dp(44)));
        close = button("×", null, actions::close);
        close.setContentDescription("收起舱内菜单");
        close.setAutoSizeTextTypeWithDefaults(Button.AUTO_SIZE_TEXT_TYPE_NONE);
        close.setTextSize(24f);
        close.setBackground(background(true));
        addView(close, floating(dp(48), dp(48)));
        selectLens(Lens.FRONT);
        setVisibility(INVISIBLE);
    }

    void setState(boolean available, boolean open, boolean cameras) {
        this.open = open;
        this.cameras = cameras;
        tabs[0].setSelected(cameras);
        tabs[1].setSelected(!cameras);
        if (!available) {
            layout = null;
            setVisibility(INVISIBLE);
        }
    }

    void selectLens(Lens lens) {
        selected = lens;
        for (int i = 0; i < trackButtons.length; i++) trackButtons[i].setSelected(ORBIT_LENSES[i] == lens);
        rear.setSelected(lens == Lens.REAR);
        top.setSelected(lens == Lens.TOP);
    }

    void selectModel(boolean rakiSelected, boolean mikuSelected, boolean ready) {
        raki.setSelected(rakiSelected);
        miku.setSelected(mikuSelected);
        raki.setEnabled(ready);
        miku.setEnabled(ready);
    }

    PointF anchor(float x, float y) {
        int width = Math.max(1, getWidth());
        int height = Math.max(1, getHeight());
        float horizontalMargin = Math.min(width * .5f, tabWidth + dp(36));
        float top = Math.min(height * .5f, spreadY + dp(40));
        float bottom = Math.max(top, Math.min(height * .73f, height - spreadY - dp(79)));
        return new PointF(Math.max(horizontalMargin, Math.min(width - horizontalMargin, x)) / width,
                Math.max(top, Math.min(bottom, y)) / height);
    }

    void render(FuiProjection.Frame frame) {
        if (frame == null || tabs[0].getWidth() == 0) return;
        layout = frame;
        if (frame.reveal == 0f && frame.orbit == 0f) {
            setVisibility(INVISIBLE);
            return;
        }
        setVisibility(VISIBLE);
        float reveal = frame.reveal;
        float x = frame.centerX;
        float y = frame.centerY;
        float footerY = y + spreadY + dp(51) - dp(12) * (1f - reveal);
        place(close, x, y);
        appear(close, reveal);
        place(settings, x + footerWidth * .5f, footerY);
        place(extraLenses, x - dp(38), footerY);
        place(models, x - dp(38), footerY);
        float footer = FuiProjection.smooth((reveal - .34f) / .66f);
        appear(settings, footer);
        appear(extraLenses, cameras ? footer : 0f);
        appear(models, cameras ? 0f : footer);

        for (int i = 0; i < tabs.length; i++) {
            int clockwise = i < 2 ? i : 5 - i;
            float detail = FuiProjection.smooth((reveal - clockwise * .12f) / .60f);
            float spread = .62f + .38f * detail;
            float side = (i & 1) == 0 ? -1f : 1f;
            float vertical = i < 2 ? -1f : 1f;
            place(tabs[i], x + side * (tabWidth * .5f + dp(25)) * spread,
                    y + vertical * spreadY * spread);
            appear(tabs[i], detail);
            touches(tabs[i], open && detail > .66f);
        }
        touches(close, open && reveal > .3f);
        touches(settings, open && footer > .66f);
        touches(raki, open && !cameras && reveal > .66f);
        touches(miku, open && !cameras && reveal > .66f);
        touches(rear, open && cameras && reveal > .66f);
        touches(top, open && cameras && reveal > .66f);

        for (int i = 0; i < trackButtons.length; i++) {
            Button target = trackButtons[i];
            float nodeX = clampCenter(frame.nodes[i * 2], chipWidth);
            if (i == 0) nodeX = Math.min(nodeX, getWidth() * .36f);
            if (i == 2) nodeX = Math.max(nodeX, getWidth() * .64f);
            float nodeY = Math.max(dp(62), Math.min(getHeight() - dp(23), frame.nodes[i * 2 + 1]));
            points[i * 2] = nodeX;
            points[i * 2 + 1] = nodeY;
            place(target, nodeX, nodeY - dp(34) + dp(7) * (1f - frame.orbit));
            appear(target, frame.orbit);
            touches(target, open && cameras && frame.orbit > .65f);
        }
        invalidate();
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int width = MeasureSpec.getSize(widthSpec);
        int height = MeasureSpec.getSize(heightSpec);
        tabWidth = Math.min(dp(138), Math.round(width * .32f));
        chipWidth = Math.min(dp(86), Math.round(width * .23f));
        footerWidth = Math.min(dp(162), Math.round(width * .49f));
        spreadY = dp(height < dp(570) ? 54 : 64);
        for (Button tab : tabs) resize(tab, tabWidth, dp(48));
        resize(extraLenses, footerWidth, dp(44));
        resize(models, footerWidth, dp(44));
        for (Button node : trackButtons) resize(node, chipWidth, dp(44));
        super.onMeasure(widthSpec, heightSpec);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (layout == null) return;
        drawOrbitOutline(canvas);
        if (layout.orbit <= 0f) return;
        for (int i = 0; i < trackButtons.length; i++) {
            boolean active = selected == ORBIT_LENSES[i];
            float x = points[i * 2], y = points[i * 2 + 1];
            paint.setColor(active ? ORANGE : RIM);
            paint.setAlpha(Math.round(255f * layout.orbit));
            paint.setStrokeWidth(dp(1.25f));
            canvas.drawLine(x, y - dp(13), x, y, paint);
            if (active && layout.pulse > 0f) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setAlpha(Math.round(135 * layout.pulse * layout.orbit));
                canvas.drawCircle(x, y, dp(6) + dp(13) * (1f - layout.pulse), paint);
                paint.setStyle(Paint.Style.FILL);
                paint.setAlpha(Math.round(255f * layout.orbit));
            }
            canvas.drawCircle(x, y, dp(active ? 7 : 5), paint);
            paint.setColor(GLASS);
            paint.setAlpha(Math.round(255f * layout.orbit));
            canvas.drawCircle(x, y, dp(active ? 3 : 2), paint);
        }
    }

    private void drawOrbitOutline(Canvas canvas) {
        float reveal = layout.reveal;
        if (reveal <= 0f) return;
        float x = layout.centerX, y = layout.centerY;
        float radiusX = (tabWidth * .50f + dp(35)) * (.60f + .40f * reveal);
        float radiusY = (spreadY + dp(18)) * (.60f + .40f * reveal);
        orbitOutline.set(x - radiusX, y - radiusY, x + radiusX, y + radiusY);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(ORANGE);
        paint.setStrokeWidth(dp(1.5f));
        paint.setAlpha(Math.round(100 * reveal));
        for (int i = 0; i < 4; i++) {
            canvas.drawArc(orbitOutline, -79f + i * 90f, 69f * reveal, false, paint);
        }
        paint.setAlpha(Math.round(62 * reveal));
        canvas.drawCircle(x, y, dp(26) + dp(7) * reveal, paint);
        paint.setStyle(Paint.Style.FILL);
    }

    private LinearLayout strip() {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.HORIZONTAL);
        addView(row, floating(0, dp(44)));
        return row;
    }

    private Button addChip(LinearLayout row, String text, Runnable action) {
        Button chip = button(text, null, action);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(0, -1, 1f);
        if (row.getChildCount() > 0) params.setMarginStart(dp(6));
        row.addView(chip, params);
        return chip;
    }

    private Button button(String text, Glyph icon, Runnable action) {
        Button button = new Button(getContext());
        button.setAllCaps(false);
        button.setText(text);
        button.setSingleLine();
        button.setTextColor(INK);
        button.setMinHeight(0);
        button.setMinWidth(0);
        button.setMinimumHeight(0);
        button.setMinimumWidth(0);
        button.setStateListAnimator(null);
        button.setLetterSpacing(.035f);
        button.setAutoSizeTextTypeUniformWithConfiguration(11, icon == null ? 15 : 19, 1, TypedValue.COMPLEX_UNIT_SP);
        button.setPadding(dp(icon == null ? 4 : 11), 0, dp(5), 0);
        button.setBackground(background(false));
        if (icon != null) {
            button.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
            Symbol symbol = new Symbol(icon);
            symbol.setBounds(0, 0, dp(23), dp(23));
            button.setCompoundDrawablesRelative(symbol, null, null, null);
            button.setCompoundDrawablePadding(dp(9));
        }
        button.setOnClickListener(ignored -> action.run());
        return button;
    }

    private Drawable background(boolean round) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[] {-android.R.attr.state_enabled}, shape(0x99f7ebe0, 0x88d5c5b7, 1, round));
        states.addState(new int[] {android.R.attr.state_focused}, shape(ACTIVE_GLASS, INK, 2, round));
        states.addState(new int[] {android.R.attr.state_selected}, shape(ACTIVE_GLASS, ORANGE, 2, round));
        states.addState(new int[0], shape(GLASS, RIM, 1, round));
        return new RippleDrawable(ColorStateList.valueOf(0x55ff852d), states, null);
    }

    private GradientDrawable shape(int fill, int stroke, int line, boolean round) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setStroke(dp(line), stroke);
        shape.setCornerRadius(dp(round ? 48 : 8));
        return shape;
    }

    private float clampCenter(float x, int width) {
        int margin = dp(10);
        return Math.max(width * .5f + margin, Math.min(getWidth() - width * .5f - margin, x));
    }

    private static LayoutParams floating(int width, int height) {
        return new LayoutParams(width, height, Gravity.TOP | Gravity.START);
    }

    private static void resize(View view, int width, int height) {
        android.view.ViewGroup.LayoutParams params = view.getLayoutParams();
        if (params.width == width && params.height == height) return;
        params.width = width;
        params.height = height;
        view.forceLayout();
    }

    private static void place(View view, float x, float y) {
        view.setTranslationX(x - view.getWidth() * .5f);
        view.setTranslationY(y - view.getHeight() * .5f);
    }

    private static void touches(View view, boolean enabled) {
        view.setClickable(enabled);
        view.setFocusable(enabled);
        view.setImportantForAccessibility(enabled ? IMPORTANT_FOR_ACCESSIBILITY_AUTO : IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    private static void appear(View view, float amount) {
        view.setAlpha(amount);
        view.setVisibility(amount > .01f ? VISIBLE : INVISIBLE);
    }

    private int dp(float value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private enum Glyph { CAMERA, PERSON, CHAT, TOOL }

    private static final class Symbol extends Drawable {
        private final Glyph icon;
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);

        Symbol(Glyph icon) {
            this.icon = icon;
            stroke.setColor(INK);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            stroke.setStrokeWidth(1.6f);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect bounds = getBounds();
            canvas.save();
            float size = Math.min(bounds.width(), bounds.height());
            canvas.translate(bounds.exactCenterX() - size * .5f, bounds.exactCenterY() - size * .5f);
            canvas.scale(size / 24f, size / 24f);
            switch (icon) {
                case CAMERA -> {
                    canvas.drawRoundRect(2, 6, 22, 20, 2, 2, stroke);
                    canvas.drawCircle(12, 13, 4.1f, stroke);
                    canvas.drawLine(6, 6, 9, 3, stroke);
                    canvas.drawLine(9, 3, 14, 3, stroke);
                    canvas.drawLine(14, 3, 17, 6, stroke);
                }
                case PERSON -> {
                    canvas.drawCircle(12, 7, 4.5f, stroke);
                    canvas.drawArc(4, 12, 20, 30, 180, 180, false, stroke);
                }
                case CHAT -> {
                    canvas.drawRoundRect(2, 3, 22, 18, 5, 5, stroke);
                    canvas.drawLine(7, 18, 6, 22, stroke);
                    canvas.drawLine(6, 22, 12, 18, stroke);
                    canvas.drawPoint(8, 10.5f, stroke);
                    canvas.drawPoint(12, 10.5f, stroke);
                    canvas.drawPoint(16, 10.5f, stroke);
                }
                case TOOL -> {
                    canvas.drawRoundRect(4, 4, 20, 20, 3, 3, stroke);
                    canvas.drawLine(8, 12, 16, 12, stroke);
                    canvas.drawLine(12, 8, 12, 16, stroke);
                    canvas.drawLine(2, 8, 4, 8, stroke);
                    canvas.drawLine(20, 16, 22, 16, stroke);
                }
            }
            canvas.restore();
        }

        @Override public void setAlpha(int alpha) { stroke.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { stroke.setColorFilter(filter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}
