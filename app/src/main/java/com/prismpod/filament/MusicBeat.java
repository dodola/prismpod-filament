package com.prismpod.filament;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import android.os.SystemClock;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Estimates a local song's tempo and downbeat from its decoded onset envelope. */
final class MusicBeat {
    private static final int WINDOWS_PER_SECOND = 100;
    private static final int MAX_WINDOWS = 38 * WINDOWS_PER_SECOND;
    private static final int ENERGY_WINDOWS = 2 * WINDOWS_PER_SECOND;
    private static final Tempo DEFAULT = new Tempo(120, 0, false);
    static final Analysis DEFAULT_ANALYSIS = new Analysis(DEFAULT, new float[0]);

    record Tempo(float bpm, double phaseSeconds, boolean detected) {
        double beatsAt(double musicSeconds) {
            return (musicSeconds - phaseSeconds) * bpm / 60d;
        }

        Tempo retimed(float bpm, double musicSeconds) {
            return new Tempo(bpm, musicSeconds - beatsAt(musicSeconds) * 60d / bpm, false);
        }
    }

    record Analysis(Tempo tempo, float[] energy) {
        float energyAt(double musicSeconds) {
            int section = Math.max(0, (int) (musicSeconds / (ENERGY_WINDOWS / (double) WINDOWS_PER_SECOND)));
            return section < energy.length ? energy[section] : .50f;
        }
    }

    static Analysis analyze(Context context, Uri uri) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        try {
            extractor.setDataSource(context, uri, null);
            MediaFormat source = null;
            String mime = null;
            for (int index = 0; index < extractor.getTrackCount(); index++) {
                MediaFormat track = extractor.getTrackFormat(index);
                String type = track.getString(MediaFormat.KEY_MIME);
                if (type != null && type.startsWith("audio/")) {
                    extractor.selectTrack(index);
                    source = track;
                    mime = type;
                    break;
                }
            }
            if (source == null) return DEFAULT_ANALYSIS;
            Envelope signal = new Envelope(source);
            if ("audio/raw".equals(mime)) {
                ByteBuffer raw = ByteBuffer.allocateDirect(256 * 1024).order(ByteOrder.LITTLE_ENDIAN);
                while (signal.count < MAX_WINDOWS && !Thread.currentThread().isInterrupted()) {
                    raw.clear();
                    int bytes = extractor.readSampleData(raw, 0);
                    if (bytes <= 0) break;
                    raw.position(0).limit(bytes);
                    signal.accept(raw);
                    if (!extractor.advance()) break;
                }
            } else {
                decoder = MediaCodec.createDecoderByType(mime);
                decoder.configure(source, null, null, 0);
                decoder.start();
                decode(extractor, decoder, signal);
            }
            return new Analysis(estimate(signal.windows, signal.count), energy(signal.windows, signal.count));
        } finally {
            if (decoder != null) decoder.release();
            extractor.release();
        }
    }

    private static float[] energy(float[] windows, int count) {
        float[] sections = new float[(count + ENERGY_WINDOWS - 1) / ENERGY_WINDOWS];
        for (int section = 0; section < sections.length; section++) {
            int start = section * ENERGY_WINDOWS;
            int end = Math.min(count, start + ENERGY_WINDOWS);
            double power = 0;
            for (int i = start; i < end; i++) power += windows[i] * windows[i];
            double decibels = 10 * Math.log10(Math.max(1e-8, power / (end - start)));
            sections[section] = (float) Math.max(0, Math.min(1, (decibels + 40) / 26));
        }
        return sections;
    }

    private static void decode(MediaExtractor extractor, MediaCodec decoder, Envelope signal) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        long deadline = SystemClock.elapsedRealtime() + 10_000L;
        while (signal.count < MAX_WINDOWS && SystemClock.elapsedRealtime() < deadline
                && !Thread.currentThread().isInterrupted()) {
            if (!inputDone) {
                int input = decoder.dequeueInputBuffer(2_000);
                if (input >= 0) {
                    ByteBuffer buffer = decoder.getInputBuffer(input);
                    if (buffer == null) break;
                    buffer.clear();
                    int size = extractor.readSampleData(buffer, 0);
                    long time = extractor.getSampleTime();
                    if (size < 0) {
                        decoder.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                    } else {
                        decoder.queueInputBuffer(input, 0, size, time, 0);
                        extractor.advance();
                    }
                }
            }
            int output = decoder.dequeueOutputBuffer(info, 2_000);
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                signal.configure(decoder.getOutputFormat());
            } else if (output >= 0) {
                ByteBuffer buffer = decoder.getOutputBuffer(output);
                if (buffer != null && info.size > 0) {
                    buffer.position(info.offset).limit(info.offset + info.size);
                    signal.accept(buffer.order(ByteOrder.LITTLE_ENDIAN));
                }
                decoder.releaseOutputBuffer(output, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        }
    }

    static Tempo estimate(float[] windows, int count) {
        if (count < 320) return DEFAULT;
        float[] onsets = new float[count];
        float slow = 0f;
        float total = 0f;
        float previous = 0f;
        for (int index = 0; index < count; index++) {
            float level = (float) Math.log1p(windows[index] * 140f);
            float difference = Math.max(0f, level - previous);
            previous = level;
            slow += .085f * (difference - slow);
            float onset = Math.max(0f, difference - slow * 2f);
            onsets[index] = onset;
            total += onset;
        }
        if (total < 1f) return DEFAULT;
        int bestLag = 0;
        double bestScore = 0;
        for (int lag = 30; lag <= 100; lag++) {
            double score = .58 * correlation(onsets, lag)
                    + .28 * correlation(onsets, 2 * lag) + .14 * correlation(onsets, 3 * lag);
            score -= .065 * Math.abs(Math.log(50.0 / lag));
            if (score > bestScore) {
                bestScore = score;
                bestLag = lag;
            }
        }
        if (bestLag == 0 || bestScore < .20) return DEFAULT;
        float[] phase = new float[bestLag];
        for (int index = 0; index < count; index++) {
            int frame = index % bestLag;
            phase[frame] += onsets[index];
            phase[(frame + 1) % bestLag] += onsets[index] * .34f;
            phase[(frame + bestLag - 1) % bestLag] += onsets[index] * .34f;
        }
        int peak = 0;
        for (int index = 1; index < phase.length; index++) {
            if (phase[index] > phase[peak]) peak = index;
        }
        return new Tempo(6000f / bestLag, peak / (float) WINDOWS_PER_SECOND, true);
    }

    private static double correlation(float[] input, int lag) {
        double product = 0;
        double earlier = 0;
        double later = 0;
        for (int index = lag; index < input.length; index++) {
            float a = input[index], b = input[index - lag];
            product += a * b;
            earlier += a * a;
            later += b * b;
        }
        return product / Math.sqrt(Math.max(1e-12, earlier * later));
    }

    private static final class Envelope {
        final float[] windows = new float[MAX_WINDOWS];
        int count;
        int channels;
        int sampleEncoding;
        int sampleRate;
        int windowClock;
        int withinWindow;
        float low;
        float energy;

        Envelope(MediaFormat format) {
            configure(format);
        }

        void configure(MediaFormat format) {
            channels = Math.max(1, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
            sampleRate = Math.max(WINDOWS_PER_SECOND, format.getInteger(MediaFormat.KEY_SAMPLE_RATE));
            sampleEncoding = format.containsKey(MediaFormat.KEY_PCM_ENCODING)
                    ? format.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
            if (sampleEncoding != AudioFormat.ENCODING_PCM_FLOAT
                    && sampleEncoding != AudioFormat.ENCODING_PCM_16BIT) {
                throw new IllegalArgumentException("Unsupported PCM format");
            }
            withinWindow = 0;
            windowClock = 0;
            energy = 0f;
        }

        void accept(ByteBuffer pcm) {
            boolean floats = sampleEncoding == AudioFormat.ENCODING_PCM_FLOAT;
            int bytesPerFrame = channels * (floats ? Float.BYTES : Short.BYTES);
            while (pcm.remaining() >= bytesPerFrame && count < MAX_WINDOWS) {
                float sample = 0;
                for (int channel = 0; channel < channels; channel++) {
                    sample += floats ? pcm.getFloat() : pcm.getShort() / 32768f;
                }
                sample /= channels;
                low += .065f * (sample - low);
                energy += low * low * .74f + sample * sample * .26f;
                withinWindow++;
                windowClock += WINDOWS_PER_SECOND;
                if (windowClock >= sampleRate) {
                    windowClock -= sampleRate;
                    windows[count++] = (float) Math.sqrt(energy / withinWindow);
                    withinWindow = 0;
                    energy = 0f;
                }
            }
        }
    }
}
