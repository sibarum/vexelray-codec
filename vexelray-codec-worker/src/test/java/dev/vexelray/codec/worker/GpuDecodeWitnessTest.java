package dev.vexelray.codec.worker;

import dev.supirvast.vulkan.VulkanDevice;
import dev.supirvast.vulkan.VulkanInstance;
import dev.vexelray.codec.image.gui.Player;
import dev.vexelray.codec.process.OneOffs;
import dev.vexelray.codec.video.Probed;
import dev.vexelray.codec.video.VideoFile;
import dev.vexelray.codec.video.Videos;
import dev.vexelray.gui.core.Feed;
import dev.vexelray.gui.core.Feeds;
import dev.vexelray.gui.core.Retirement;
import dev.vexelray.vulkan.present.FeedSlots;
import dev.vexelray.vulkan.present.FrameWaits;
import dev.vexelray.vulkan.present.ImageReadback;
import dev.vexelray.vulkan.present.ImportedImage;
import dev.vexelray.vulkan.present.Recorder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sibarum.ffmpeg.Ffmpeg;
import sibarum.ffmpeg.Video;
import sibarum.ffmpeg.VideoException;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Videos decoded on the GPU (vexelray-gui's docs/plans/device-feed.md, open question 5), played as an application plays
 * them ({@link Player#play}): in a decoder worker, by Vulkan Video on the very GPU the feed is on, each frame handed over
 * as the decoder's own image, imported once and landed from where it was decoded, with no copy. H.264, HEVC (8 and 10
 * bits), AV1 and VP9, each compared with the same frame decoded on the CPU. And the CPU taking over in every way the GPU
 * can fail: a decoder that does not open, a first frame it refuses, an image the application refuses, an error
 * partway; the application choosing the CPU; and the streams a GPU's decoder does not take at all. Skipped where the
 * device cannot import a decoder's images or lend memory to one (no video queue: llvmpipe, lavapipe).
 */
class GpuDecodeWitnessTest {

    private static final long DEADLINE_NS = 20_000_000_000L;
    private static final String FAIL = "vexelray.codec.gpu.fail";

    @TempDir
    static Path dir;

    @AfterAll
    static void closeWorker() {
        OneOffs.close();
    }

    @AfterEach
    void defaults() {
        System.clearProperty(FAIL);
        Player.gpuDecoding(true);
    }

    private record Rig(VulkanInstance instance, VulkanDevice device, Retirement retirement, Feeds feeds)
            implements AutoCloseable {
        @Override
        public void close() {
            feeds.close();
            retirement.close();
            device.close();
            instance.close();
        }
    }

    private static Rig rigOrSkip() {
        VulkanInstance instance;
        try {
            instance = new VulkanInstance("gpu decode witness", List.of());
        } catch (RuntimeException | Error e) {
            assumeTrue(false, "no Vulkan loader: " + e.getMessage());
            throw e;
        }
        Optional<VulkanInstance.DeviceSelection> selection = instance.selectGraphicsDevice();
        List<String> decoded = selection.isEmpty() ? List.of()
                : ImportedImage.extensions(instance, selection.get().physicalDevice());
        if (selection.isEmpty() || !FeedSlots.importsHostMemory(instance, selection.get().physicalDevice())
                || decoded.isEmpty()) {
            instance.close();
            assumeTrue(false, "no device that imports both host memory and a decoder's images");
        }
        List<String> extensions = new ArrayList<>(decoded);
        extensions.add(FeedSlots.EXTERNAL_MEMORY_HOST);
        VulkanDevice device = new VulkanDevice(instance.handle(), selection.orElseThrow(),
                new VulkanDevice.Request(false, null, 1).withExtensions(extensions).withTimelineSemaphore());
        Retirement retirement = new Retirement(device);
        return new Rig(instance, device, retirement, new Feeds(device, retirement));
    }

    private static Path clip(String name) throws IOException {
        Path file = dir.resolve(name);
        if (!Files.exists(file)) {
            try (InputStream in = GpuDecodeWitnessTest.class.getResourceAsStream("/gpu/" + name)) {
                Files.copy(in, file);
            }
        }
        return file;
    }

    private static VideoFile video(String name) throws IOException {
        Probed probed = Videos.probe(clip(name), 0);
        assertTrue(probed.video().isPresent(), probed.identity());
        return probed.video().get();
    }

    /** What happened over a run: frames landed from a decoder's image, and from lent memory. */
    private static final class Seen {
        int fromImages;
        int fromMemory;
        /** Frames from memory after one from an image: the CPU taking over from the GPU. */
        int memoryAfterImages;
    }

    /**
     * What a window does each frame, by hand: the host's poll, a choice, what is new landed as a frame lands it (from
     * the decoder's image, waiting for its semaphore inside the GPU, or from lent memory), the GPU's past frames let go.
     */
    private static void frame(Rig rig, Feed feed, Seen seen) {
        rig.feeds.poll();
        int slot = feed.select();
        if (slot >= 0 && feed.landNow(slot)) {
            FeedSlots slots = feed.deviceSlots();
            ImportedImage image = feed.lentImage(slot);
            long value = feed.signalled(slot);
            if (image != null) {
                seen.fromImages++;
            } else {
                seen.fromMemory++;
                if (seen.fromImages > 0) {
                    seen.memoryAfterImages++;
                }
            }
            ImageReadback.oneShot(rig.device, new Recorder() {
                @Override
                public void record(MemorySegment cmd, int w, int h) {
                    if (image != null) {
                        slots.land(cmd, slot, image);
                    } else {
                        slots.land(cmd, slot, feed.lentChunk(slot), feed.lentOffsets(slot), feed.lentStrides(slot),
                                feed.lentLayout(slot));
                    }
                }

                @Override
                public void waits(FrameWaits out) {
                    if (image != null) {
                        out.add(image.semaphore(), value);
                    }
                }
            }, feed.width(), feed.height());
        }
        rig.retirement.top();
        List<AutoCloseable> freed = new ArrayList<>();
        rig.feeds.sweep(freed);
        rig.device.waitIdle();
        for (AutoCloseable c : freed) {
            try {
                c.close();
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }
    }

    private static void until(Rig rig, Feed feed, Player p, Seen seen, BooleanSupplier done, String what)
            throws Exception {
        long end = System.nanoTime() + DEADLINE_NS;
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out waiting: " + what + " (" + p + ", failure " + p.failure() + ")");
            }
            frame(rig, feed, seen);
            Thread.sleep(2);
        }
    }

    /** The frame at {@code ms}, paused there, as landed: level 0's RGBA. */
    private static byte[] frameAt(Rig rig, String name, long ms, boolean gpu, Seen seen) throws Exception {
        Player.gpuDecoding(gpu);
        VideoFile v = video(name);
        Feed feed = Player.feed(rig.feeds, v.width(), v.height());
        Player p = Player.play(feed, v.motion());
        try {
            // On the GPU, once its decoder has opened, most of a second in: the CPU plays until then.
            until(rig, feed, p, seen, () -> p.frame() >= 10 && (!gpu || seen.fromImages >= 5),
                    name + (gpu ? ": five frames from the GPU" : ": ten frames in"));
            p.pause();
            p.seek(ms);
            until(rig, feed, p, seen, () -> !p.playing() && landedAt(feed, p, ms), name + ": paused at " + ms + " ms");
            for (int i = 0; i < 5; i++) {
                frame(rig, feed, seen);
                Thread.sleep(10);
            }
            assertNull(p.failure(), name);
            assertTrue(gpu == (feed.lentImage(feed.shown()) != null), name + ": the frame compared is "
                    + (gpu ? "in the decoder's image on the GPU" : "in memory the CPU decoded into"));
            return feed.deviceSlots().read(feed.shown(), 0);
        } finally {
            p.close();
            feed.close();
        }
    }

    /** Whether the slot shown is the frame at {@code ms}. */
    private static boolean landedAt(Feed feed, Player p, long ms) {
        int slot = feed.shown();
        return slot >= 0 && Math.abs(p.millisOf(feed.stamp(slot)) - ms) < 20;
    }

    private static boolean notFlat(byte[] px) {
        int min = 255;
        int max = 0;
        for (int i = 0; i < px.length; i += 4) {
            int v = px[i] & 0xFF;
            min = Math.min(min, v);
            max = Math.max(max, v);
        }
        return max - min > 64;
    }

    /** The mean absolute difference of two RGBA pictures' colour channels. */
    private static double meanDiff(byte[] a, byte[] b) {
        long sum = 0;
        long n = 0;
        for (int i = 0; i < a.length; i++) {
            if (i % 4 == 3) {
                continue;
            }
            sum += Math.abs((a[i] & 0xFF) - (b[i] & 0xFF));
            n++;
        }
        return (double) sum / n;
    }

    @Test
    void eachCodecIsDecodedOnTheGpuAndShownAsTheCpuDecodesIt() throws Exception {
        try (Rig rig = rigOrSkip()) {
            for (String name : List.of("h264.mp4", "hevc.mp4", "hevc10.mp4", "av1.mkv", "vp9.webm")) {
                Seen gpu = new Seen();
                byte[] onGpu = frameAt(rig, name, 1000, true, gpu);
                Seen cpu = new Seen();
                byte[] onCpu = frameAt(rig, name, 1000, false, cpu);
                // The CPU plays while the GPU's decoder opens (most of a second), then the GPU decodes every frame on.
                assertTrue(gpu.fromImages > 0, name + ": frames landed from the decoder's image on the GPU ("
                        + gpu.fromImages + " from images, " + gpu.fromMemory + " from memory before)");
                assertTrue(cpu.fromImages == 0 && cpu.fromMemory > 0, name + ": with the GPU declined, every one from "
                        + "memory the CPU decoded into");
                assertTrue(notFlat(onGpu), name + ": a picture, the video's");
                double diff = meanDiff(onGpu, onCpu);
                System.out.printf("%s: %d frames landed from images on the GPU; mean difference from the CPU %.3f%n",
                        name, gpu.fromImages, diff);
                assertTrue(diff < 1.5, name + ": the GPU's frame is the CPU's (mean difference " + diff + ")");
            }
        }
    }

    /** Played from the start with the GPU made to fail as {@code how}: the CPU plays on, and the player hears nothing. */
    private static Seen fallsBack(Rig rig, String how) throws Exception {
        System.setProperty(FAIL, how);
        VideoFile v = video("h264.mp4");
        Feed feed = Player.feed(rig.feeds, v.width(), v.height());
        Player p = Player.play(feed, v.motion());
        Seen seen = new Seen();
        try {
            boolean partway = how.startsWith("after:");
            until(rig, feed, p, seen, () -> p.frame() >= 45 && (!partway || seen.memoryAfterImages >= 10),
                    how + (partway ? ": ten frames on the CPU after the GPU's" : ": forty-five frames in"));
            assertNull(p.failure(), how + ": no failure said");
            assertTrue(seen.fromMemory > 0, how + ": frames decoded on the CPU, into lent memory");
            assertTrue(notFlat(feed.deviceSlots().read(feed.shown(), 0)), how + ": a picture");
            return seen;
        } finally {
            p.close();
            feed.close();
        }
    }

    @Test
    void theCpuTakesOverWhenTheGpusDecoderDoesNotOpen() throws Exception {
        try (Rig rig = rigOrSkip()) {
            assertTrue(fallsBack(rig, "open").fromImages == 0, "never an image: the GPU never decoded");
        }
    }

    @Test
    void theCpuTakesOverWhenTheGpusDecoderRefusesTheFirstFrame() throws Exception {
        try (Rig rig = rigOrSkip()) {
            assertTrue(fallsBack(rig, "first").fromImages == 0, "never an image: refused at the first frame");
        }
    }

    @Test
    void theCpuTakesOverWhenTheApplicationRefusesAnImage() throws Exception {
        try (Rig rig = rigOrSkip()) {
            fallsBack(rig, "import");
        }
    }

    @Test
    void theCpuTakesOverPartwayFromTheFrameItWasAt() throws Exception {
        try (Rig rig = rigOrSkip()) {
            Seen seen = fallsBack(rig, "after:20");
            assertTrue(seen.fromImages > 0 && seen.memoryAfterImages > 0, "the GPU's frames, then the CPU's");
        }
    }

    @Test
    void decodingOnTheCpuOnlyIsTheApplicationsChoice() throws Exception {
        try (Rig rig = rigOrSkip()) {
            Player.gpuDecoding(false);
            VideoFile v = video("hevc.mp4");
            Feed feed = Player.feed(rig.feeds, v.width(), v.height());
            Player p = Player.play(feed, v.motion());
            Seen seen = new Seen();
            try {
                until(rig, feed, p, seen, () -> p.frame() >= 20, "twenty frames in");
                assertTrue(seen.fromImages == 0 && seen.fromMemory > 0, "decoded on the CPU, as asked");
            } finally {
                p.close();
                feed.close();
            }
            Player.gpuDecoding(true);
            Feed again = Player.feed(rig.feeds, v.width(), v.height());
            Player q = Player.play(again, v.motion());
            Seen next = new Seen();
            try {
                until(rig, again, q, next, () -> next.fromImages > 0, "a frame from the GPU");
                assertTrue(next.fromImages > 0, "the next video opened follows the choice changed back");
            } finally {
                q.close();
                again.close();
            }
        }
    }

    @Test
    void whatAGpusDecoderDoesNotTakeIsSaidAndNothingIsDecoded() throws Exception {
        try (Rig rig = rigOrSkip()) {
            byte[] uuids = rig.device.uuids();
            VideoException mpeg4 = assertThrows(VideoException.class, () -> Ffmpeg.openOnGpu(clip("mpeg4.avi"), uuids));
            assertTrue(mpeg4.getMessage().contains("not decoded on the GPU"), mpeg4.getMessage());
            try (Video v = Ffmpeg.openOnGpu(clip("vp9-444.webm"), uuids)) {
                VideoException profile = assertThrows(VideoException.class, v::decode);
                assertTrue(profile.getMessage().contains("does not take vp9"), profile.getMessage());
            }
            VideoException nowhere = assertThrows(VideoException.class,
                    () -> Ffmpeg.openOnGpu(clip("h264.mp4"), new byte[32]));
            assertTrue(nowhere.getMessage().contains("no GPU here"), nowhere.getMessage());
            try (Video v = Ffmpeg.openOnGpu(clip("h264.mp4"), uuids)) {
                assertTrue(v.onGpu());
                assertFalse(v.decode() < 0, "and what it does take, it decodes");
            }
        }
    }
}
