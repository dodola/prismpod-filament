package com.prismpod.filament;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.media.MediaTimestamp;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.io.IOException;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** Owns local playback and publishes its beat position on the main thread. */
final class BoothMusic {
    interface Listener {
        void onSongReady(Uri uri, String title);
        void onPlayback(Beat beat);
        void onMusicState(String status, boolean hasSong, boolean playing);
    }

    record Beat(int song, double position, float beatsPerSecond, float energy, long sampledAtNanos) {
        double positionAt(long now) {
            double elapsed = Math.max(0d, Math.min(.15d, (now - sampledAtNanos) * 1e-9));
            return position + beatsPerSecond * elapsed;
        }
    }

    private static final String TAG = "PrismFilament";
    private final Context context;
    private final Listener listener;
    private final AudioManager audio;
    private final AudioFocusRequest focus;
    private final AudioAttributes attributes = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService analysis = Executors.newSingleThreadExecutor();
    private final Runnable pulse = this::beat;
    private Future<?> analysisTask;
    private MediaPlayer player;
    private Uri uri;
    private String title;
    private MusicBeat.Analysis trackAnalysis;
    private MusicBeat.Tempo tempo;
    private boolean customTempo;
    private boolean ready;
    private boolean playWhenReady;
    private boolean playing;
    private boolean completed;
    private boolean hasFocus;
    private int generation;
    private int playbackRun;

    BoothMusic(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
        audio = context.getSystemService(AudioManager.class);
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes).setOnAudioFocusChangeListener(change -> {
                    if (change < 0) pause();
                }, main).build();
    }

    void select(Uri source, String name) {
        releaseSong();
        uri = source;
        title = name;
        playWhenReady = true;
        status("正在载入 " + title + "…");
        int ticket = generation;
        try {
            MediaPlayer next = new MediaPlayer();
            player = next;
            next.setAudioAttributes(attributes);
            next.setDataSource(context, uri);
            next.setOnPreparedListener(prepared -> {
                if (player != prepared || generation != ticket) return;
                ready = true;
                listener.onSongReady(uri, title);
                tryStart();
            });
            next.setOnErrorListener((failed, what, extra) -> {
                if (player == failed && generation == ticket) reportFailure();
                return true;
            });
            next.setOnCompletionListener(finished -> {
                if (player != finished || generation != ticket) return;
                completed = true;
                pause();
            });
            next.prepareAsync();
            analysisTask = analysis.submit(() -> {
                MusicBeat.Analysis result;
                try {
                    result = MusicBeat.analyze(context, source);
                } catch (IOException | RuntimeException unavailable) {
                    Log.d(TAG, "Local beat analysis fell back to the standard tempo", unavailable);
                    result = MusicBeat.DEFAULT_ANALYSIS;
                }
                MusicBeat.Analysis verified = result;
                main.post(() -> {
                    if (generation != ticket) return;
                    trackAnalysis = verified;
                    if (!customTempo) tempo = verified.tempo();
                    Log.i(TAG, "Native music tempo: bpm=" + tempo.bpm() + ", phase="
                            + tempo.phaseSeconds() + ", detected=" + tempo.detected());
                    tryStart();
                });
            });
        } catch (IOException | RuntimeException failed) {
            Log.w(TAG, "Could not open music document", failed);
            reportFailure();
        }
    }

    boolean hasSong() {
        return player != null;
    }

    boolean uses(Uri source) {
        return player != null && source != null && source.equals(uri);
    }

    void toggle() {
        if (player == null) return;
        if (playing || playWhenReady) pause();
        else {
            playWhenReady = true;
            tryStart();
        }
    }

    void changeTempo(int amount) {
        if (player == null || tempo == null || !ready) return;
        float next = Math.max(55f, Math.min(220f, Math.round(tempo.bpm()) + amount));
        try {
            double seconds = playbackSeconds();
            customTempo = true;
            tempo = completed ? new MusicBeat.Tempo(next, trackAnalysis.tempo().phaseSeconds(), false)
                    : tempo.retimed(next, seconds);
            if (playing) publishBeat(seconds);
            refreshStatus();
        } catch (IllegalStateException unavailable) {
            reportFailure();
        }
    }

    private void tryStart() {
        if (!ready || tempo == null || player == null) return;
        if (!playWhenReady) {
            refreshStatus();
            return;
        }
        if (playing) return;
        if (audio != null && audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            playWhenReady = false;
            status("其他应用正在使用音频。");
            return;
        }
        hasFocus = audio != null;
        try {
            if (completed) {
                completed = false;
                playbackRun++;
                if (customTempo) tempo = new MusicBeat.Tempo(tempo.bpm(), trackAnalysis.tempo().phaseSeconds(), false);
            }
            player.start();
            playing = true;
            beat();
            if (playing) refreshStatus();
        } catch (IllegalStateException unavailable) {
            reportFailure();
        }
    }

    private void beat() {
        main.removeCallbacks(pulse);
        if (playing && player != null && tempo != null) {
            try {
                publishBeat(playbackSeconds());
                main.postDelayed(pulse, 66L);
            } catch (IllegalStateException unavailable) {
                reportFailure();
            }
        }
    }

    private double playbackSeconds() {
        MediaTimestamp timestamp = player.getTimestamp();
        long time = timestamp == null ? -1L : timestamp.getAnchorMediaTimeUs();
        return time >= 0 ? time / 1_000_000d : player.getCurrentPosition() / 1000d;
    }

    private void publishBeat(double seconds) {
        listener.onPlayback(new Beat(playbackRun, tempo.beatsAt(seconds), tempo.bpm() / 60f,
                trackAnalysis.energyAt(seconds), System.nanoTime()));
    }

    void pause() {
        playWhenReady = false;
        main.removeCallbacks(pulse);
        if (player != null && playing) player.pause();
        playing = false;
        if (hasFocus) {
            audio.abandonAudioFocusRequest(focus);
            hasFocus = false;
        }
        listener.onPlayback(null);
        if (player != null) refreshStatus();
    }

    private void refreshStatus() {
        if (tempo == null || !ready) {
            status("正在分析节拍…");
            return;
        }
        String prefix = customTempo ? "手动" : tempo.detected() ? "识别到" : "默认";
        status(String.format(Locale.ROOT, "%s · %s %d BPM", title, prefix, Math.round(tempo.bpm())));
    }

    private void status(String status) {
        listener.onMusicState(status, player != null, playing || playWhenReady);
    }

    private void reportFailure() {
        playing = false;
        releaseSong();
        status("无法播放此音频，请重新选择音乐文件。");
    }

    private void releaseSong() {
        generation++;
        playbackRun++;
        pause();
        if (analysisTask != null) analysisTask.cancel(true);
        if (player != null) player.release();
        player = null;
        ready = false;
        completed = false;
        trackAnalysis = null;
        tempo = null;
        customTempo = false;
        uri = null;
        title = null;
    }

    void destroy() {
        releaseSong();
        analysis.shutdownNow();
    }
}
