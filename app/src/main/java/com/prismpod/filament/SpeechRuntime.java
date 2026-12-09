package com.prismpod.filament;

import android.content.res.AssetManager;
import android.os.CancellationSignal;

import com.k2fsa.sherpa.onnx.GeneratedAudio;
import com.k2fsa.sherpa.onnx.OfflineTts;
import com.k2fsa.sherpa.onnx.OfflineTtsConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig;
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig;
import com.k2fsa.sherpa.onnx.OnlineModelConfig;
import com.k2fsa.sherpa.onnx.OnlineRecognizer;
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig;
import com.k2fsa.sherpa.onnx.OnlineStream;
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig;

/** Binds the bundled Mandarin models to the Android JNI runtime. */
final class SpeechRuntime {
    static final int SAMPLE_RATE = 16_000;
    private static final String ASR = "voice/asr/";
    private static final String TTS = "voice/tts/";

    static final class Decoder implements AutoCloseable {
        private final OnlineRecognizer recognizer;
        private final OnlineStream stream;

        Decoder(AssetManager assets) {
            OnlineTransducerModelConfig transducer = new OnlineTransducerModelConfig();
            transducer.setEncoder(ASR + "encoder.int8.onnx");
            transducer.setDecoder(ASR + "decoder.int8.onnx");
            transducer.setJoiner(ASR + "joiner.int8.onnx");
            OnlineModelConfig model = new OnlineModelConfig();
            model.setTransducer(transducer);
            model.setTokens(ASR + "tokens.txt");
            model.setModelType("zipformer");
            model.setNumThreads(1);
            OnlineRecognizerConfig config = new OnlineRecognizerConfig();
            config.setModelConfig(model);
            config.setEnableEndpoint(false);
            recognizer = new OnlineRecognizer(assets, config);
            stream = recognizer.createStream("");
        }

        void accept(float[] waveform) {
            stream.acceptWaveform(waveform, SAMPLE_RATE);
            while (recognizer.isReady(stream)) recognizer.decode(stream);
        }

        String finish() {
            accept(new float[SAMPLE_RATE / 2]);
            stream.inputFinished();
            while (recognizer.isReady(stream)) recognizer.decode(stream);
            return recognizer.getResult(stream).getText().trim();
        }

        @Override
        public void close() {
            stream.release();
            recognizer.release();
        }
    }

    static GeneratedAudio synthesize(AssetManager assets, String text, int speaker, CancellationSignal cancellation) {
        cancellation.throwIfCanceled();
        OfflineTtsVitsModelConfig vits = new OfflineTtsVitsModelConfig();
        vits.setModel(TTS + "model.onnx");
        vits.setLexicon(TTS + "lexicon.txt");
        vits.setTokens(TTS + "tokens.txt");
        OfflineTtsModelConfig model = new OfflineTtsModelConfig();
        model.setVits(vits);
        model.setNumThreads(1);
        OfflineTtsConfig config = new OfflineTtsConfig();
        config.setModel(model);
        config.setRuleFsts(TTS + "phone.fst," + TTS + "date.fst," + TTS + "number.fst");
        OfflineTts engine = new OfflineTts(assets, config);
        try {
            cancellation.throwIfCanceled();
            int voice = Math.max(0, Math.min(speaker, engine.numSpeakers() - 1));
            return engine.generateWithCallback(text, voice, 1f, samples -> cancellation.isCanceled() ? 0 : 1);
        } finally {
            engine.release();
        }
    }
}
