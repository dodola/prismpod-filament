package com.prismpod.filament;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.CancellationSignal;
import android.os.Handler;
import android.os.Looper;
import android.os.OperationCanceledException;
import android.os.SystemClock;
import android.util.Log;

import com.k2fsa.sherpa.onnx.GeneratedAudio;

import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Runs one foreground utterance at a time and publishes the audible mouth envelope. */
final class SpeechSession {
    enum Source { LOCAL, EDGE }

    interface Listener {
        void onRecording();
        void onTranscript(String text);
        void onEdgeUnavailable();
        void onSpeaking(Source source);
        void onSpeechFinished();
        void onSpeechError(String message);
        void onMouth(float amount);
    }

    private static final int RATE = SpeechRuntime.SAMPLE_RATE;
    private static final int MAX_SAMPLES = RATE * 15;
    private static final int MOUTH_UPDATES = 40;
    private final Context context;
    private final Listener listener;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable mouthTick = this::updateMouth;
    private final Object audioLock = new Object();
    private volatile int generation;
    private volatile boolean finishRecording;
    private CancellationSignal speechRequest;
    private AudioRecord currentRecord;
    private Playback currentPlayback;

    SpeechSession(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    void listen() {
        cancel();
        int ticket = generation;
        finishRecording = false;
        worker.execute(() -> capture(ticket));
    }

    void finishListening() {
        finishRecording = true;
        synchronized (audioLock) {
            if (currentRecord != null) stop(currentRecord);
        }
    }

    private void capture(int ticket) {
        if (ticket != generation) return;
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            deliver(ticket, () -> listener.onSpeechError("请允许使用麦克风后重试。"));
            return;
        }
        try (SpeechRuntime.Decoder decoder = new SpeechRuntime.Decoder(context.getAssets())) {
            if (ticket != generation || finishRecording) {
                deliver(ticket, () -> listener.onTranscript(""));
                return;
            }
            int minimum = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (minimum <= 0) throw new IllegalStateException("Microphone input is unavailable");
            AudioFormat format = new AudioFormat.Builder().setSampleRate(RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
            AudioRecord recorder = new AudioRecord.Builder().setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
                    .setAudioFormat(format).setBufferSizeInBytes(Math.max(minimum, RATE)).build();
            try {
                synchronized (audioLock) {
                    if (ticket != generation || finishRecording) {
                        deliver(ticket, () -> listener.onTranscript(""));
                        return;
                    }
                    currentRecord = recorder;
                    recorder.startRecording();
                }
                deliver(ticket, listener::onRecording);
                short[] microphone = new short[RATE / 12];
                int total = 0;
                while (ticket == generation && !finishRecording && total < MAX_SAMPLES) {
                    int count = recorder.read(microphone, 0, microphone.length);
                    if (count <= 0) {
                        if (finishRecording || ticket != generation) break;
                        throw new IllegalStateException("Could not read the microphone");
                    }
                    float[] samples = new float[count];
                    for (int i = 0; i < count; i++) samples[i] = microphone[i] / 32768f;
                    decoder.accept(samples);
                    total += count;
                }
            } finally {
                synchronized (audioLock) {
                    stop(recorder);
                    if (currentRecord == recorder) currentRecord = null;
                    recorder.release();
                }
            }
            if (ticket == generation) {
                String text = decoder.finish();
                deliver(ticket, () -> listener.onTranscript(text));
            }
        } catch (RuntimeException | LinkageError unavailable) {
            Log.w("PrismFilament", "Mandarin speech input unavailable", unavailable);
            deliver(ticket, () -> listener.onSpeechError("语音识别不可用，可以继续输入文字。"));
        }
    }

    void speak(String text, int speaker, Source source) {
        cancel();
        int ticket = generation;
        long started = SystemClock.elapsedRealtime();
        CancellationSignal request = new CancellationSignal();
        speechRequest = request;
        Log.i("PrismFilament", "Native speech request: id=" + ticket + ", preference=" + source);
        worker.execute(() -> {
            if (ticket != generation) return;
            int length = text.codePointCount(0, text.length());
            String line = length <= 160 ? text : text.substring(0, text.offsetByCodePoints(0, 160));
            try {
                EdgeSpeech.Audio online = null;
                if (source == Source.EDGE) {
                    try {
                        online = EdgeSpeech.synthesize(context, line, request);
                    } catch (OperationCanceledException canceled) {
                        return;
                    } catch (IOException | RuntimeException | LinkageError unavailable) {
                        if (ticket != generation) return;
                        String reason = unavailable instanceof EdgeSpeech.Failure failure ? failure.getMessage()
                                : unavailable.getClass().getSimpleName();
                        Log.w("PrismFilament", "Edge TTS unavailable, using local speech ("
                                + reason + "), id=" + ticket + ", ms=" + (SystemClock.elapsedRealtime() - started));
                        deliver(ticket, listener::onEdgeUnavailable);
                    }
                }
                if (ticket != generation) return;
                if (online != null) {
                    play(ticket, started, online.samples(), online.rate(), Source.EDGE);
                    return;
                }
                GeneratedAudio sound = SpeechRuntime.synthesize(context.getAssets(), line, speaker, request);
                if (ticket == generation) play(ticket, started, sound.getSamples(), sound.getSampleRate(), Source.LOCAL);
            } catch (OperationCanceledException canceled) {
                // The UI has already cleared the state for this utterance.
            } catch (RuntimeException | LinkageError unavailable) {
                Log.w("PrismFilament", "Mandarin speech unavailable ("
                        + unavailable.getClass().getSimpleName() + ")");
                finishSpeech(ticket, "暂时无法朗读，回复已显示在上方。");
            }
        });
    }

    private void play(int ticket, long started, float[] samples, int sampleRate, Source source) {
        if (samples.length == 0 || sampleRate <= 0) {
            finishSpeech(ticket, null);
            return;
        }
        int minimum = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_FLOAT);
        if (minimum <= 0) throw new IllegalStateException("Speech playback unavailable");
        AudioTrack track = new AudioTrack.Builder().setTransferMode(AudioTrack.MODE_STREAM)
                .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(sampleRate)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(Math.max(minimum, sampleRate)).build();
        try {
            int window = Math.max(1, sampleRate / MOUTH_UPDATES);
            Playback playback = new Playback(track, envelope(samples, window), window, source, ticket, started);
            synchronized (audioLock) {
                if (ticket != generation) return;
                currentPlayback = playback;
                track.play();
            }
            deliver(ticket, () -> {
                listener.onSpeaking(source);
                main.post(mouthTick);
            });
            Log.i("PrismFilament", "Native speech playback: frames=" + samples.length + ", rate=" + sampleRate
                    + ", source=" + source + ", id=" + ticket);
            int written = 0;
            while (ticket == generation && written < samples.length) {
                int chunk = track.write(samples, written, Math.min(sampleRate / 4, samples.length - written),
                        AudioTrack.WRITE_BLOCKING);
                if (chunk <= 0) break;
                written += chunk;
            }
            long deadline = SystemClock.elapsedRealtime() + 2_000;
            while (ticket == generation && track.getPlaybackHeadPosition() < written
                    && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(15L);
            if (ticket == generation) {
                int played = track.getPlaybackHeadPosition();
                if (written != samples.length || played < written) throw new IllegalStateException("Incomplete audio playback");
                AudioDeviceInfo route = track.getRoutedDevice();
                Log.i("PrismFilament", "Native speech completed: source=" + source + ", frames=" + played
                        + ", route=" + (route == null ? 0 : route.getType()) + ", id=" + ticket);
            }
        } finally {
            synchronized (audioLock) {
                if (currentPlayback != null && currentPlayback.track == track) {
                    currentPlayback = null;
                    stop(track);
                }
                track.release();
            }
        }
        finishSpeech(ticket, null);
    }

    private void finishSpeech(int ticket, String error) {
        deliver(ticket, () -> {
            speechRequest = null;
            main.removeCallbacks(mouthTick);
            listener.onMouth(0f);
            if (error == null) listener.onSpeechFinished();
            else listener.onSpeechError(error);
        });
    }

    private void updateMouth() {
        float amount;
        synchronized (audioLock) {
            Playback playback = currentPlayback;
            if (playback == null) return;
            int position = playback.track.getPlaybackHeadPosition();
            int window = Math.max(0, Math.min(playback.envelope.length - 1, position / playback.windowSize));
            amount = playback.envelope[window];
            if (!playback.firstAudio && position > 0 && amount > 0f) {
                playback.firstAudio = true;
                Log.i("PrismFilament", "Native speech first audio: source=" + playback.source + ", id=" + playback.ticket
                        + ", ms=" + (SystemClock.elapsedRealtime() - playback.started));
            }
        }
        listener.onMouth(amount);
        main.postDelayed(mouthTick, 1000L / MOUTH_UPDATES);
    }

    private static float[] envelope(float[] samples, int window) {
        float[] result = new float[(samples.length + window - 1) / window];
        for (int index = 0; index < result.length; index++) {
            int start = index * window;
            int end = Math.min(samples.length, start + window);
            float energy = 0f;
            for (int sample = start; sample < end; sample++) energy += samples[sample] * samples[sample];
            result[index] = Math.min(.84f, Math.max(0f, (float) Math.sqrt(energy / (end - start)) * 4.5f - .025f));
        }
        return result;
    }

    void cancel() {
        int ticket = generation++;
        CancellationSignal request = speechRequest;
        speechRequest = null;
        if (request != null) request.cancel();
        main.removeCallbacks(mouthTick);
        synchronized (audioLock) {
            if (currentRecord != null) stop(currentRecord);
            if (currentPlayback != null) stop(currentPlayback.track);
        }
        listener.onMouth(0f);
        if (request != null) Log.i("PrismFilament", "Native speech canceled: id=" + ticket);
    }

    void destroy() {
        cancel();
        worker.shutdownNow();
    }

    private void deliver(int ticket, Runnable update) {
        main.post(() -> { if (ticket == generation) update.run(); });
    }

    private static void stop(AudioRecord recorder) {
        if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) recorder.stop();
    }

    private static void stop(AudioTrack track) {
        if (track.getPlayState() == AudioTrack.PLAYSTATE_PLAYING) {
            track.pause();
            track.flush();
        }
    }

    private static final class Playback {
        final AudioTrack track;
        final float[] envelope;
        final int windowSize;
        final Source source;
        final int ticket;
        final long started;
        boolean firstAudio;

        Playback(AudioTrack track, float[] envelope, int windowSize, Source source, int ticket, long started) {
            this.track = track;
            this.envelope = envelope;
            this.windowSize = windowSize;
            this.source = source;
            this.ticket = ticket;
            this.started = started;
        }
    }
}
