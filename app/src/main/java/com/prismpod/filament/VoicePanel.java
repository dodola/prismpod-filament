package com.prismpod.filament;

import android.app.AlertDialog;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.Build;
import android.text.InputFilter;
import android.text.InputType;
import android.text.method.PasswordTransformationMethod;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONException;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Foreground conversation shared by typed messages and on-device speech. */
final class VoicePanel implements SpeechSession.Listener {
    private enum Phase { READY, PREPARING, RECORDING, THINKING, SPEAKING }
    private static final String EDGE_READING = "edge-reading";

    private final MainActivity host;
    private final SharedPreferences preferences;
    private final SpeechSession speech;
    private final ExecutorService network = Executors.newSingleThreadExecutor();
    private final LinearLayout panel;
    private final ScrollView transcript;
    private final LinearLayout lines;
    private final TextView status;
    private final EditText input;
    private final Button mic;
    private final Button send;
    private final Button cancel;
    private final Button service;
    private final Button read;
    private final Button reading;
    private final List<ConversationEndpoint.Message> history = new ArrayList<>();
    private ConversationEndpoint.Settings settings;
    private ConversationEndpoint.Call call;
    private Phase phase = Phase.READY;
    private SpeechSession.Source source;
    private boolean localFallback;
    private String avatar = "展箱伙伴";
    private String latestReply = "";
    private int speaker;
    private int generation;

    VoicePanel(MainActivity host, SharedPreferences preferences) {
        this.host = host;
        this.preferences = preferences;
        source = preferences.getBoolean(EDGE_READING, false) ? SpeechSession.Source.EDGE : SpeechSession.Source.LOCAL;
        speech = new SpeechSession(host, this);
        panel = host.panel();
        if (Build.VERSION.SDK_INT >= 28) panel.setAccessibilityPaneTitle("对话");
        LinearLayout heading = host.row();
        TextView title = host.label("对话", 19);
        if (Build.VERSION.SDK_INT >= 28) title.setAccessibilityHeading(true);
        title.setGravity(Gravity.CENTER_VERTICAL);
        heading.addView(title, new LinearLayout.LayoutParams(0, host.dp(46), 1f));
        Button close = host.button("关闭", host::dismissVoice);
        heading.addView(close, new LinearLayout.LayoutParams(host.dp(64), host.dp(46)));
        panel.addView(heading);
        transcript = new ScrollView(host);
        lines = new LinearLayout(host);
        lines.setOrientation(LinearLayout.VERTICAL);
        transcript.addView(lines);
        panel.addView(transcript, new LinearLayout.LayoutParams(-1, host.dp(108)));
        transcript.setVisibility(View.GONE);
        resize(host.getResources().getConfiguration());
        status = host.label("", 13);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(status, new LinearLayout.LayoutParams(-1, -2));
        input = new EditText(host);
        input.setId(View.generateViewId());
        input.setSingleLine();
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setTextSize(16);
        input.setHint("输入消息");
        input.setFilters(new InputFilter[]{new InputFilter.LengthFilter(500)});
        input.setImeOptions(EditorInfo.IME_ACTION_SEND | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        input.setOnEditorActionListener((view, action, key) -> {
            if (action != EditorInfo.IME_ACTION_SEND) return false;
            sendInput();
            return true;
        });
        panel.addView(input, new LinearLayout.LayoutParams(-1, host.dp(48)));
        mic = host.button("说话", () -> {
            if (phase == Phase.RECORDING || phase == Phase.PREPARING) {
                speech.finishListening();
                changePhase(Phase.THINKING, "正在识别…");
            } else if (phase == Phase.READY) {
                host.requestConversationMic();
            }
        });
        send = host.button("发送", this::sendInput);
        cancel = host.button("取消", this::pause);
        host.addButtons(panel, mic, send, cancel);
        read = host.button("重听回复", () -> speak(latestReply));
        reading = host.button("朗读来源", this::configureReading);
        service = host.button("AI 服务", this::configureService);
        host.addButtons(panel, read, reading, service);
        changePhase(Phase.READY, modeText());
        panel.setVisibility(View.GONE);
    }

    View view() {
        return panel;
    }

    void resize(Configuration configuration) {
        transcript.getLayoutParams().height = host.dp(Math.max(64f, Math.min(164f, configuration.screenHeightDp * .115f)));
        transcript.requestLayout();
    }

    void setAvatar(String name, int voice) {
        speaker = voice;
        if (avatar.equals(name)) return;
        pause();
        avatar = name;
        history.clear();
        latestReply = "";
        lines.removeAllViews();
        updateTranscript();
        changePhase(Phase.READY, modeText());
    }

    void show() {
        panel.setVisibility(View.VISIBLE);
        panel.setFocusableInTouchMode(true);
        panel.requestFocus();
        changePhase(Phase.READY, modeText());
    }

    void hide() {
        pause();
        InputMethodManager keyboard = host.getSystemService(InputMethodManager.class);
        if (keyboard != null) keyboard.hideSoftInputFromWindow(input.getWindowToken(), 0);
        panel.setVisibility(View.GONE);
    }

    void listen() {
        if (phase != Phase.READY) return;
        changePhase(Phase.PREPARING, "正在准备普通话识别…");
        speech.listen();
    }

    void denied() {
        changePhase(Phase.READY, "请允许使用麦克风，或输入文字。");
    }

    void pause() {
        generation++;
        if (call != null) {
            call.cancel();
            call = null;
        }
        speech.cancel();
        changePhase(Phase.READY, modeText());
    }

    void destroy() {
        pause();
        speech.destroy();
        network.shutdownNow();
    }

    private void sendInput() {
        if (phase != Phase.READY) return;
        String text = input.getText().toString().trim();
        if (text.isEmpty()) {
            input.requestFocus();
            input.setError("请先输入消息。");
            return;
        }
        input.setText("");
        send(text);
    }

    private void send(String text) {
        host.prepareConversationTurn();
        addLine("user", text);
        if (settings == null) {
            receive(host.localConversationReply(text));
            return;
        }
        changePhase(Phase.THINKING, "正在等候回复…");
        int ticket = ++generation;
        ConversationEndpoint.Call pending = new ConversationEndpoint.Call(settings);
        call = pending;
        String person = avatar;
        List<ConversationEndpoint.Message> context = new ArrayList<>(history);
        network.execute(() -> {
            try {
                String result = pending.reply(person, context);
                host.runOnUiThread(() -> {
                    if (ticket != generation) return;
                    call = null;
                    receive(result);
                });
            } catch (IOException | JSONException | RuntimeException failure) {
                String reason = failure instanceof SocketTimeoutException ? "请求超时，请稍后再试。"
                        : failure.getMessage() != null && failure.getMessage().startsWith("服务") ? failure.getMessage()
                        : "无法获取 AI 回复，请检查网络和服务设置。";
                host.runOnUiThread(() -> {
                    if (ticket != generation) return;
                    call = null;
                    changePhase(Phase.READY, reason);
                });
            }
        });
    }

    private void receive(String reply) {
        addLine("assistant", reply);
        latestReply = reply;
        speak(reply);
    }

    private void speak(String reply) {
        if (reply.isEmpty()) return;
        host.prepareConversationTurn();
        localFallback = false;
        changePhase(Phase.SPEAKING, source == SpeechSession.Source.EDGE ? "Edge TTS 正在合成…" : "正在准备朗读…");
        speech.speak(reply, speaker, source);
    }

    private void addLine(String role, String text) {
        history.add(new ConversationEndpoint.Message(role, text));
        TextView display = host.label(("user".equals(role) ? "你  " : avatar + "  ") + text, 15);
        display.setPadding(host.dp(4), host.dp(5), host.dp(4), host.dp(5));
        lines.addView(display);
        if (history.size() > 10) {
            history.remove(0);
            lines.removeViewAt(0);
        }
        updateTranscript();
        transcript.post(() -> transcript.fullScroll(View.FOCUS_DOWN));
    }

    private void updateTranscript() {
        transcript.setVisibility(history.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private String modeText() {
        String conversation = settings == null ? "本机互动" : "AI 对话 · " + settings.model();
        return conversation + (source == SpeechSession.Source.EDGE ? " · Edge TTS（联网）" : " · 本地朗读");
    }

    private void changePhase(Phase value, String message) {
        phase = value;
        boolean ready = value == Phase.READY;
        boolean capturing = value == Phase.PREPARING || value == Phase.RECORDING;
        mic.setText(capturing ? "结束并发送" : "说话");
        mic.setEnabled(ready || capturing);
        input.setEnabled(ready);
        send.setEnabled(ready);
        read.setEnabled(ready && !latestReply.isEmpty());
        host.selectStyle(reading, source == SpeechSession.Source.EDGE);
        reading.setEnabled(ready);
        service.setEnabled(ready);
        cancel.setEnabled(!ready);
        if (!message.contentEquals(status.getText())) status.setText(message);
    }

    private void configureReading() {
        LinearLayout options = new LinearLayout(host);
        options.setOrientation(LinearLayout.VERTICAL);
        options.setPadding(host.dp(20), host.dp(12), host.dp(20), host.dp(4));
        options.addView(host.label("选用 Edge TTS 后，要朗读的回复文字会发送给微软语音服务。", 14));
        RadioGroup choices = new RadioGroup(host);
        choices.setOrientation(LinearLayout.VERTICAL);
        RadioButton local = new RadioButton(host);
        local.setId(View.generateViewId());
        local.setText("本地朗读（离线）");
        choices.addView(local, new RadioGroup.LayoutParams(-1, host.dp(48)));
        RadioButton edge = new RadioButton(host);
        edge.setId(View.generateViewId());
        edge.setText("Edge TTS · 晓晓（联网）");
        choices.addView(edge, new RadioGroup.LayoutParams(-1, host.dp(48)));
        options.addView(choices);
        choices.check(source == SpeechSession.Source.EDGE ? edge.getId() : local.getId());
        new AlertDialog.Builder(host).setTitle("朗读来源").setView(options)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (dialog, which) -> {
                    boolean online = choices.getCheckedRadioButtonId() == edge.getId();
                    source = online ? SpeechSession.Source.EDGE : SpeechSession.Source.LOCAL;
                    preferences.edit().putBoolean(EDGE_READING, online).apply();
                    changePhase(Phase.READY, modeText());
                }).show();
    }

    private void configureService() {
        LinearLayout fields = new LinearLayout(host);
        fields.setOrientation(LinearLayout.VERTICAL);
        fields.setPadding(host.dp(20), host.dp(10), host.dp(20), host.dp(6));
        TextView policy = host.label("启用 AI 服务后会发送对话文字。密钥只在本次打开期间有效。", 13);
        fields.addView(policy);
        EditText endpoint = field(fields, "HTTPS 接口地址", "https://example.com/v1",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        EditText model = field(fields, "模型名称", "", InputType.TYPE_CLASS_TEXT);
        EditText token = field(fields, "API 密钥", "", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        if (settings != null) {
            endpoint.setText(settings.url().toExternalForm());
            model.setText(settings.model());
            token.setText(settings.apiKey());
        }
        token.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        Button reveal = host.button("显示密钥", () -> {});
        reveal.setOnClickListener(view -> {
            boolean masked = token.getTransformationMethod() instanceof PasswordTransformationMethod;
            int position = token.getSelectionEnd();
            token.setTransformationMethod(masked ? null : PasswordTransformationMethod.getInstance());
            if (position >= 0) token.setSelection(Math.min(position, token.length()));
            reveal.setText(masked ? "隐藏密钥" : "显示密钥");
        });
        fields.addView(reveal, new LinearLayout.LayoutParams(-1, host.dp(44)));
        ScrollView form = new ScrollView(host);
        form.addView(fields);
        AlertDialog dialog = new AlertDialog.Builder(host).setTitle("AI 服务")
                .setView(form).setNegativeButton("取消", null)
                .setNeutralButton("使用本机互动", (ignored, which) -> {
                    settings = null;
                    clearHistory();
                    changePhase(Phase.READY, modeText());
                }).setPositiveButton("启用服务", null).create();
        dialog.setOnShowListener(ignored -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            if (model.getText().toString().trim().isEmpty()) {
                model.setError("请输入模型名称。");
                model.requestFocus();
                return;
            }
            try {
                settings = ConversationEndpoint.Settings.parse(endpoint.getText().toString(),
                        model.getText().toString(), token.getText().toString());
                clearHistory();
                changePhase(Phase.READY, modeText());
                dialog.dismiss();
            } catch (IllegalArgumentException error) {
                endpoint.setError(error.getMessage());
                endpoint.requestFocus();
            }
        }));
        dialog.show();
    }

    private void clearHistory() {
        history.clear();
        latestReply = "";
        lines.removeAllViews();
        updateTranscript();
    }

    private EditText field(LinearLayout form, String title, String hint, int type) {
        EditText field = new EditText(host);
        field.setId(View.generateViewId());
        field.setSingleLine();
        field.setInputType(type);
        field.setHint(hint);
        TextView label = host.label(title, 13);
        label.setLabelFor(field.getId());
        form.addView(label);
        form.addView(field, new LinearLayout.LayoutParams(-1, host.dp(50)));
        return field;
    }

    @Override
    public void onRecording() {
        if (phase == Phase.PREPARING) changePhase(Phase.RECORDING, "请说话，最长 15 秒。");
    }

    @Override
    public void onTranscript(String text) {
        if (text.isEmpty()) changePhase(Phase.READY, "没听清，请再说一次。");
        else send(text);
    }

    @Override
    public void onEdgeUnavailable() {
        localFallback = true;
        changePhase(Phase.SPEAKING, "Edge TTS 暂不可用，正在准备本地朗读…");
    }

    @Override
    public void onSpeaking(SpeechSession.Source playing) {
        changePhase(Phase.SPEAKING, playing == SpeechSession.Source.EDGE ? "正在朗读 · Edge TTS" : "正在使用本地朗读…");
    }

    @Override
    public void onSpeechFinished() {
        changePhase(Phase.READY, localFallback ? "Edge TTS 暂不可用，已用本地朗读。" : modeText());
    }

    @Override
    public void onSpeechError(String message) {
        changePhase(Phase.READY, message);
    }

    @Override
    public void onMouth(float amount) {
        host.setConversationMouth(amount);
    }
}
