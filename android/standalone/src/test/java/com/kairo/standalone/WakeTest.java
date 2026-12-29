package com.kairo.standalone;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;

/** Runs the real wake word models over short synthetic recordings. */
public class WakeTest {
    private static byte[] model(String name) throws Exception {
        return Files.readAllBytes(new File("src/main/assets/wake/" + name + ".onnx").toPath());
    }

    private static float best(WakeDetector detector, String recording) throws Exception {
        byte[] wav;
        try (InputStream in = WakeTest.class.getResourceAsStream("/" + recording + ".wav")) {
            wav = in.readAllBytes();
        }
        detector.reset();
        float best = 0;
        short[] chunk = new short[WakeDetector.CHUNK];
        for (int at = 44; at + chunk.length * 2 <= wav.length; at += chunk.length * 2) {
            for (int i = 0; i < chunk.length; i++) {
                chunk[i] = (short) ((wav[at + 2 * i] & 0xff) | (wav[at + 2 * i + 1] << 8));
            }
            best = Math.max(best, detector.feed(chunk));
        }
        return best;
    }

    @Test
    public void hearsHeyJarvisAndNothingElse() throws Exception {
        try (WakeDetector detector = new WakeDetector(model("melspectrogram"), model("embedding_model"), model("hey_jarvis"))) {
            float first = best(detector, "hey_jarvis_1"), second = best(detector, "hey_jarvis_2");
            float other = best(detector, "other_speech");
            assertTrue("hey_jarvis_1 scored " + first, first > 0.9f);
            assertTrue("hey_jarvis_2 scored " + second, second > 0.9f);
            assertTrue("other_speech scored " + other, other < 0.1f);
        }
    }
}
