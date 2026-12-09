package com.prismpod.filament;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaDataSource;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.CancellationSignal;
import android.os.SystemClock;
import android.util.Log;

import com.chaquo.python.PyObject;
import com.chaquo.python.PyException;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Brings the online Read Aloud response into the existing PCM playback path. */
final class EdgeSpeech {
    static final String VOICE = "zh-CN-XiaoxiaoNeural";
    private static final String MIME = MediaFormat.MIMETYPE_AUDIO_MPEG;
    private static final int MAX_SECONDS = 75;
    private static final long DECODER_STALL_MS = 5_000L;
    private static final Pattern ERROR_CODE = Pattern.compile(
            "prism-edge:(dns|tls|timeout|transport|empty_audio|payload_limit|http_[1-5][0-9]{2})(?![a-z0-9_])");

    record Audio(float[] samples, int rate) {}

    static final class Failure extends IOException {
        Failure(String code) { super(code); }
    }

    static Audio synthesize(Context context, String text, CancellationSignal cancellation) throws IOException {
        cancellation.throwIfCanceled();
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        Network active = manager == null ? null : manager.getActiveNetwork();
        if (active == null) throw new Failure("no_internet_route");
        NetworkCapabilities capabilities = manager.getNetworkCapabilities(active);
        if (capabilities != null && !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            throw new Failure("no_internet_route");
        }
        long started = SystemClock.elapsedRealtime();
        Python runtime;
        synchronized (Python.class) {
            if (!Python.isStarted()) Python.start(new AndroidPlatform(context));
            runtime = Python.getInstance();
        }
        byte[] mp3;
        try (PyObject audio = runtime.getModule("edge_speech").callAttr("synthesize", text, VOICE, cancellation)) {
            cancellation.throwIfCanceled();
            if (audio == null) throw new Failure("empty_audio");
            mp3 = audio.toJava(byte[].class);
        } catch (PyException error) {
            String message = error.getMessage();
            Matcher code = ERROR_CODE.matcher(message == null ? "" : message);
            throw new Failure(code.find() ? code.group(1) : "edge_runtime");
        }
        Log.i("PrismFilament", "Edge TTS synthesis: voice=" + VOICE + ", bytes=" + mp3.length
                + ", ms=" + (SystemClock.elapsedRealtime() - started));
        try {
            return decode(mp3, cancellation);
        } catch (IOException error) {
            throw new Failure("audio_decode");
        }
    }

    private static Audio decode(byte[] mp3, CancellationSignal cancellation) throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try (MediaDataSource source = new Mp3Source(mp3)) {
            extractor.setDataSource(source);
            if (extractor.getTrackCount() == 0) throw new IOException("Missing Edge audio track");
            MediaFormat format = extractor.getTrackFormat(0);
            if (!MIME.equals(format.getString(MediaFormat.KEY_MIME))) throw new IOException("Unexpected Edge audio format");
            int rate = monoRate(format);
            extractor.selectTrack(0);
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT);
            MediaCodec decoder = MediaCodec.createDecoderByType(MIME);
            try {
                decoder.configure(format, null, null, 0);
                decoder.start();
                return decodePcm(decoder, extractor, rate, cancellation);
            } finally {
                decoder.release();
            }
        } finally {
            extractor.release();
        }
    }

    private static Audio decodePcm(MediaCodec decoder, MediaExtractor extractor, int rate,
                                   CancellationSignal cancellation) throws IOException {
        float[] waveform = new float[rate * 4];
        int count = 0;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        boolean inputDone = false;
        boolean outputDone = false;
        long deadline = SystemClock.elapsedRealtime() + DECODER_STALL_MS;
        while (!outputDone) {
            cancellation.throwIfCanceled();
            if (SystemClock.elapsedRealtime() > deadline) throw new IOException("Edge audio decoder timed out");
            if (!inputDone) {
                int input = decoder.dequeueInputBuffer(0);
                if (input >= 0) {
                    ByteBuffer buffer = decoder.getInputBuffer(input);
                    if (buffer == null) throw new IOException("Missing audio input buffer");
                    int size = extractor.readSampleData(buffer, 0);
                    inputDone = size < 0;
                    decoder.queueInputBuffer(input, 0, Math.max(0, size), inputDone ? 0 : extractor.getSampleTime(),
                            inputDone ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                    if (!inputDone) extractor.advance();
                }
            }
            int output = decoder.dequeueOutputBuffer(info, 10_000);
            if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat pcm = decoder.getOutputFormat();
                rate = monoRate(pcm);
                if (pcm.containsKey(MediaFormat.KEY_PCM_ENCODING)
                        && pcm.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT) {
                    throw new IOException("Unsupported PCM encoding");
                }
            }
            if (output < 0) continue;
            try {
                boolean audio = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0;
                int total = count + (audio ? info.size / Short.BYTES : 0);
                int limit = rate * MAX_SECONDS;
                if (total > limit) throw new IOException("Edge audio exceeds playback limit");
                if (total > count) {
                    if (total > waveform.length) waveform = Arrays.copyOf(waveform,
                            Math.min(limit, Math.max(total, waveform.length * 2)));
                    ByteBuffer buffer = decoder.getOutputBuffer(output);
                    if (buffer == null) throw new IOException("Missing decoded audio buffer");
                    buffer.order(ByteOrder.nativeOrder());
                    buffer.position(info.offset);
                    for (; count < total; count++) waveform[count] = buffer.getShort() / 32768f;
                }
                outputDone = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                deadline = SystemClock.elapsedRealtime() + DECODER_STALL_MS;
            } finally {
                decoder.releaseOutputBuffer(output, false);
            }
        }
        if (count == 0) throw new IOException("Edge audio decoded no samples");
        return new Audio(Arrays.copyOf(waveform, count), rate);
    }

    private static int monoRate(MediaFormat format) throws IOException {
        int rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
        if (format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) != 1 || rate < 8000 || rate > 48000) {
            throw new IOException("Unsupported Edge audio channels or rate");
        }
        return rate;
    }

    private static final class Mp3Source extends MediaDataSource {
        private final byte[] data;

        Mp3Source(byte[] data) { this.data = data; }

        @Override public int readAt(long position, byte[] buffer, int offset, int size) {
            if (size == 0) return 0;
            if (position < 0 || position >= data.length) return -1;
            int count = Math.min(size, data.length - (int) position);
            System.arraycopy(data, (int) position, buffer, offset, count);
            return count;
        }

        @Override public long getSize() { return data.length; }
        @Override public void close() {}
    }
}
