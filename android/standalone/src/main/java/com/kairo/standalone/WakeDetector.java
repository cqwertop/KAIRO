package com.kairo.standalone;

import java.nio.FloatBuffer;
import java.util.Collections;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

/**
 * Spots "Hey Jarvis" in a stream of 16 kHz audio, entirely on this device, using openWakeWord's models
 * (see THIRD_PARTY.md). Three small networks run on every 80 ms of sound:
 * audio -> 8 frames of mel spectrogram -> one 96-number speech embedding -> score from the last 16 embeddings.
 */
final class WakeDetector implements AutoCloseable {
    static final int CHUNK = 1280;           // samples per step: 80 ms
    static final float THRESHOLD = 0.6f;
    private static final int OVERLAP = 480, MELS = 32, MEL_WINDOW = 76, EMBEDDING = 96, WINDOW = 16;

    private final OrtEnvironment environment = OrtEnvironment.getEnvironment();
    private final OrtSession mel, embedding, wake;
    private final float[] audio = new float[CHUNK + OVERLAP];
    private final float[] mels = new float[MEL_WINDOW * MELS];
    private final float[] features = new float[WINDOW * EMBEDDING];
    private int chunks;

    WakeDetector(byte[] melModel, byte[] embeddingModel, byte[] wakeModel) throws OrtException {
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(1);
            options.setInterOpNumThreads(1);
            mel = environment.createSession(melModel, options);
            embedding = environment.createSession(embeddingModel, options);
            wake = environment.createSession(wakeModel, options);
        }
        reset();
    }

    /** Forget everything heard so far. */
    void reset() {
        chunks = 0;
        java.util.Arrays.fill(audio, 0);
        java.util.Arrays.fill(mels, 1);
        java.util.Arrays.fill(features, 0);
    }

    /** Feed the next CHUNK samples; returns how sure it is (0 to 1) that "Hey Jarvis" was just said. */
    float feed(short[] samples) throws OrtException {
        System.arraycopy(audio, CHUNK, audio, 0, OVERLAP);
        for (int i = 0; i < CHUNK; i++) audio[OVERLAP + i] = samples[i];
        if (++chunks < 2) return 0;

        float[] frames = run(mel, audio, 1, audio.length);
        for (int i = 0; i < frames.length; i++) frames[i] = frames[i] / 10 + 2;
        push(mels, frames);
        push(features, run(embedding, mels, 1, MEL_WINDOW, MELS, 1));
        if (chunks < WINDOW + 1) return 0;   // the first 1.3 seconds only fill the window
        return run(wake, features, 1, WINDOW, EMBEDDING)[0];
    }

    private static void push(float[] window, float[] next) {
        System.arraycopy(window, next.length, window, 0, window.length - next.length);
        System.arraycopy(next, 0, window, window.length - next.length, next.length);
    }

    private float[] run(OrtSession session, float[] input, long... shape) throws OrtException {
        String name = session.getInputNames().iterator().next();
        try (OnnxTensor tensor = OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), shape);
             OrtSession.Result result = session.run(Collections.singletonMap(name, tensor))) {
            FloatBuffer buffer = ((OnnxTensor) result.get(0)).getFloatBuffer();
            float[] output = new float[buffer.remaining()];
            buffer.get(output);
            return output;
        }
    }

    @Override
    public void close() throws OrtException {
        mel.close();
        embedding.close();
        wake.close();
    }
}
