package dev.vexelray.codec.worker;

import dev.vexelray.codec.record.Recorder;
import sibarum.ffmpeg.record.Recording;

import java.nio.file.Path;

/**
 * An AV1 WebM made as Rasterware made the one FN-46 read: the codec's own recorder (SVT-AV1 or a GPU's encoder), a
 * moving pattern, with no sound.
 */
final class Av1Fixture {

    private Av1Fixture() {
    }

    /** {@code seconds} of {@code width x height} at 30 fps into {@code file}, a {@code .webm}. */
    static Path write(Path file, int width, int height, int seconds) {
        Recorder.Started started = Recorder.start(file, width, height, Recording.Settings.DEFAULT);
        if (!started.recording()) {
            throw new IllegalStateException("could not record the fixture: " + started.why());
        }
        Recorder rec = started.recorder();
        byte[] rgba = new byte[width * height * 4];
        int frames = seconds * 30;
        for (int i = 0; i < frames; i++) {
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width; x++) {
                    int o = (y * width + x) * 4;
                    rgba[o] = (byte) (x + i * 4);
                    rgba[o + 1] = (byte) (y * 2 - i * 3);
                    rgba[o + 2] = (byte) ((x ^ y) + i);
                    rgba[o + 3] = (byte) 255;
                }
            }
            while (!rec.offer(rgba, width, height, i * 1_000_000L / 30)) {
                Thread.onSpinWait();
            }
        }
        rec.close();
        if (rec.failure() != null) {
            throw new IllegalStateException("the fixture did not record: " + rec.failure());
        }
        return file;
    }
}
