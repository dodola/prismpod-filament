package com.prismpod.filament;

import android.content.res.Configuration;
import android.os.Build;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.util.Collections;
import java.util.List;

/** Bottom controls for local assets, leaving the upper display visible for previews. */
final class WorkshopPanel {
    private static final WorkshopLibrary.Kind[] TABS = WorkshopLibrary.Kind.values();
    private static final String[] TAB_NAMES = { "角色", "动作", "音乐" };
    private static final String[] IMPORT = { "导入 VRM", "导入 VRMA 动作", "选择本地音乐" };
    private static final String[] SELECT = { "应用角色", "预览动作", "播放所选" };

    private final MainActivity host;
    private final WorkshopLibrary library;
    private final LinearLayout panel;
    private final LinearLayout transport;
    private final Button importFile;
    private final Button preview;
    private final Button stopPreview;
    private final Button forget;
    private final Button playPause;
    private final Button slower;
    private final Button faster;
    private final Button[] tabs = new Button[TABS.length];
    private final ListView list;
    private final TextView status;
    private final TextView empty;
    private final ArrayAdapter<String> adapter;
    private List<WorkshopLibrary.Entry> entries = Collections.emptyList();
    private WorkshopLibrary.Entry selected;
    private WorkshopLibrary.Kind kind = WorkshopLibrary.Kind.MODEL;
    private boolean busy;
    private boolean previewing;
    private boolean musicReady;
    private boolean musicPlaying;
    private String musicState = "";
    private String assetState = "";

    WorkshopPanel(MainActivity host, WorkshopLibrary library) {
        this.host = host;
        this.library = library;
        panel = host.panel();
        LinearLayout titleRow = host.row();
        TextView title = host.label("工坊", 19);
        if (Build.VERSION.SDK_INT >= 28) {
            panel.setAccessibilityPaneTitle("工坊");
            title.setAccessibilityHeading(true);
        }
        title.setGravity(Gravity.CENTER_VERTICAL);
        titleRow.addView(title, new LinearLayout.LayoutParams(0, host.dp(46), 1f));
        Button close = host.button("关闭", host::dismissWorkshop);
        titleRow.addView(close, new LinearLayout.LayoutParams(host.dp(64), host.dp(46)));
        panel.addView(titleRow);

        LinearLayout choices = host.row();
        for (int index = 0; index < TABS.length; index++) {
            WorkshopLibrary.Kind next = TABS[index];
            tabs[index] = host.button(TAB_NAMES[index], () -> show(next));
            host.addEqual(choices, tabs[index]);
        }
        panel.addView(choices);

        list = new ListView(host);
        list.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        adapter = new ArrayAdapter<String>(host, android.R.layout.simple_list_item_activated_1) {
            @Override
            public View getView(int position, View convert, ViewGroup parent) {
                View row = super.getView(position, convert, parent);
                row.setMinimumHeight(host.dp(48));
                return row;
            }
        };
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, position, id) -> {
            selected = entries.get(position);
            updateControls();
        });
        panel.addView(list, new LinearLayout.LayoutParams(-1, host.dp(180)));
        empty = host.label("选择一首本地音乐即可开始播放。", 13);
        empty.setPadding(host.dp(8), host.dp(12), host.dp(8), host.dp(12));
        panel.addView(empty, new LinearLayout.LayoutParams(-1, -2));
        list.setEmptyView(empty);
        resize(host.getResources().getConfiguration());

        importFile = host.button(IMPORT[0], () -> host.pickWorkshopFile(kind));
        preview = host.button(SELECT[0], () -> {
            if (selected != null) host.selectWorkshopEntry(kind, selected);
        });
        forget = host.button("移出收藏", () -> {
            if (selected == null) return;
            library.forget(kind, selected);
            selected = null;
            assetState = "已移出收藏";
            refresh();
        });
        host.addButtons(panel, importFile, preview, forget);
        stopPreview = host.button("停止预览", host::stopWorkshopPreview);
        host.addButtons(panel, stopPreview);

        transport = host.row();
        playPause = host.button("继续播放", host::toggleWorkshopMusic);
        slower = host.button("减慢节拍", () -> host.adjustWorkshopTempo(-5));
        faster = host.button("加快节拍", () -> host.adjustWorkshopTempo(5));
        host.addEqual(transport, playPause);
        host.addEqual(transport, slower);
        host.addEqual(transport, faster);
        panel.addView(transport);
        status = host.label("", 13);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        panel.addView(status, new LinearLayout.LayoutParams(-1, -2));
        panel.setVisibility(View.GONE);
    }

    View view() {
        return panel;
    }

    void resize(Configuration configuration) {
        float available = Math.max(86f, Math.min(212f, configuration.screenHeightDp * .17f));
        list.getLayoutParams().height = host.dp(Math.min(available, Math.max(48, 49 * entries.size())));
        list.requestLayout();
    }

    void show(WorkshopLibrary.Kind next) {
        if (kind != next) {
            kind = next;
            assetState = "";
            selected = null;
        }
        panel.setVisibility(View.VISIBLE);
        refresh();
    }

    void reopen() {
        show(kind);
    }

    void hide() {
        panel.setVisibility(View.GONE);
    }

    void refresh() {
        entries = library.entries(kind);
        resize(host.getResources().getConfiguration());
        adapter.setNotifyOnChange(false);
        adapter.clear();
        for (WorkshopLibrary.Entry entry : entries) adapter.add(entry.name());
        adapter.notifyDataSetChanged();
        list.clearChoices();
        int position = selected == null ? -1 : entries.indexOf(selected);
        if (position >= 0) list.setItemChecked(position, true);
        else selected = null;
        updateControls();
    }

    void setAssets(boolean loading, boolean previewing, String message) {
        busy = loading;
        this.previewing = previewing;
        if (message != null) assetState = message;
        updateControls();
    }

    void setMusic(String message, boolean ready, boolean playing) {
        musicState = message;
        musicReady = ready;
        musicPlaying = playing;
        updateControls();
    }

    private void updateControls() {
        int current = kind.ordinal();
        for (int index = 0; index < tabs.length; index++) host.selectStyle(tabs[index], index == current);
        boolean music = kind == WorkshopLibrary.Kind.MUSIC;
        importFile.setText(IMPORT[current]);
        importFile.setEnabled(!busy || music);
        preview.setText(SELECT[current]);
        preview.setEnabled(selected != null && (!busy || music));
        forget.setEnabled(selected != null && selected.document() != null && !busy);
        stopPreview.setVisibility(kind == WorkshopLibrary.Kind.MOTION && previewing ? View.VISIBLE : View.GONE);
        transport.setVisibility(music && musicReady ? View.VISIBLE : View.GONE);
        playPause.setText(musicPlaying ? "暂停音乐" : "继续播放");
        TextView description = status;
        String message = music ? musicState : assetState;
        description.setVisibility(message.isEmpty() ? View.GONE : View.VISIBLE);
        if (!message.contentEquals(description.getText())) description.setText(message);
    }
}
