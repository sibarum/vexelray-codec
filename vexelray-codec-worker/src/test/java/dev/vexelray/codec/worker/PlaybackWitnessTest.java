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
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A video played the way an application plays it ({@link Player#play}), on a real device that imports host memory, so
 * in a decoder worker of its own (Rasterware's FN-47): the worker decodes straight into the feed's lent chunks, which
 * are sections it maps, and the GPU lands each slot from the pages the decoder wrote, the picture the video's. Where a
 * section cannot be handed to another process (Linux, as yet), nothing is lent and each frame crosses with its
 * hand-over, the same video played all the same. And the worker's death: killed from outside as a crash would end it,
 * another plays on; killed again at once, the video stops and says why. Skipped where there is no device that imports
 * host memory.
 */
class PlaybackWitnessTest {

    private static final long DEADLINE_NS = 20_000_000_000L;

    @TempDir
    static Path dir;

    @AfterAll
    static void closeWorker() {
        OneOffs.close();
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
            instance = new VulkanInstance("playback witness", List.of());
        } catch (RuntimeException | Error e) {
            assumeTrue(false, "no Vulkan loader: " + e.getMessage());
            throw e;
        }
        Optional<VulkanInstance.DeviceSelection> selection = instance.selectGraphicsDevice();
        if (selection.isEmpty() || !FeedSlots.importsHostMemory(instance, selection.get().physicalDevice())) {
            instance.close();
            assumeTrue(false, "no device that imports host memory");
        }
        VulkanDevice device = new VulkanDevice(instance.handle(), selection.orElseThrow(),
                new VulkanDevice.Request(false, null, 1).withExtensions(List.of(FeedSlots.EXTERNAL_MEMORY_HOST)));
        Retirement retirement = new Retirement(device);
        return new Rig(instance, device, retirement, new Feeds(device, retirement));
    }

    private static VideoFile video(String name, int seconds) {
        Path file = Av1Fixture.write(dir.resolve(name), 320, 240, seconds);
        Probed probed = Videos.probe(file, 0);
        assertTrue(probed.video().isPresent(), probed.identity());
        return probed.video().get();
    }

    /** What a window does each frame, by hand: choose, land what is new, let the GPU's past frames go. */
    private static void frame(Rig rig, Feed feed) {
        int slot = feed.select();
        if (slot >= 0 && feed.landNow(slot)) {
            FeedSlots slots = feed.deviceSlots();
            // From the lent chunk where the decoder wrote it, else from the slot's own staging (a frame that crossed
            // with its hand-over), as DeviceImages lands them.
            FeedSlots.oneShot(rig.device, cmd -> {
                if (slots.lent()) {
                    slots.land(cmd, slot, feed.lentChunk(slot), feed.lentOffsets(slot), feed.lentStrides(slot));
                } else {
                    slots.land(cmd, slot);
                }
            });
        }
        rig.retirement.top();
    }

    private static void until(Rig rig, Feed feed, Player p, BooleanSupplier done, String what) throws Exception {
        long end = System.nanoTime() + DEADLINE_NS;
        while (!done.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out waiting: " + what + " (" + p + ", failure " + p.failure() + ")");
            }
            frame(rig, feed);
            Thread.sleep(2);
        }
    }

    private static Set<Long> workers() {
        return ProcessHandle.current().children().map(ProcessHandle::pid).collect(Collectors.toSet());
    }

    @Test
    void aVideoPlaysInItsOwnWorkerDecodedIntoTheFeedsSharedMemory() throws Exception {
        try (Rig rig = rigOrSkip()) {
            VideoFile v = video("plays.webm", 3);
            Set<Long> before = workers();
            Feed feed = Player.feed(rig.feeds, v.width(), v.height());
            Player p = Player.play(feed, v.motion());
            until(rig, feed, p, () -> p.frame() >= 20, "twenty frames in");
            assertNull(p.failure());
            if (dev.vexelray.os.Section.handedOn()) {
                assertTrue(feed.lent(), "decoded into memory the feed lends");
                assertTrue(feed.shared(), "which is sections the worker maps");
            } else {
                // Where a section cannot be handed on, each frame crosses with its hand-over instead (Playback.lends).
                assertFalse(feed.lent(), "nothing lent to a worker that could not map it");
            }
            Set<Long> now = workers();
            now.removeAll(before);
            assertTrue(now.size() >= 1, "it plays in a process of its own");
            int slot = feed.shown();
            assertTrue(slot >= 0);
            byte[] px = feed.deviceSlots().read(slot, 0);
            assertTrue(notFlat(px), "a picture, the video's, landed from the pages the worker's decoder wrote");
            p.pause();
            // The worker holds the feed's time a pipe's trip after the pause, not at once as an engine here did.
            until(rig, feed, p, () -> !p.playing() && !feed.running(), "paused, the feed's time held");
            long at = p.position();
            Thread.sleep(300);
            frame(rig, feed);
            assertEquals(at, p.position(), "a pause holds the time");
            p.seek(2000);
            p.play();
            until(rig, feed, p, () -> p.position() >= 2100 && p.position() < 3000, "played on from where it was sought");
            p.close();
            until(rig, feed, p, feed::letGone, "its memory let go once its decoder closed");
            feed.close();
        }
    }

    /**
     * FN-47, 8: a playback's worker that dies costs nothing but a moment. Killed from outside, as a crash ends it, a new
     * worker plays on from where it was, the frames still coming; killed again at once, at the same place, the video
     * stays stopped, saying why.
     */
    @Test
    void aPlaybackWhoseWorkerDiesPlaysOnInAnotherAndStopsOnACrashLoop() throws Exception {
        try (Rig rig = rigOrSkip()) {
            VideoFile v = video("dies.webm", 6);
            Set<Long> before = workers();
            Feed feed = Player.feed(rig.feeds, v.width(), v.height());
            Player p = Player.play(feed, v.motion());
            until(rig, feed, p, () -> p.frame() >= 15, "playing");
            Set<Long> first = workers();
            first.removeAll(before);
            assertEquals(1, first.size(), "one worker plays it");
            ProcessHandle.of(first.iterator().next()).ifPresent(ProcessHandle::destroyForcibly);
            int was = p.frame();
            until(rig, feed, p, () -> p.frame() >= was + 30, "thirty frames on, in another worker");
            assertNull(p.failure(), "a worker's death is not the video's");
            Set<Long> second = workers();
            second.removeAll(before);
            second.removeAll(first);
            assertEquals(1, second.size(), "a new worker plays it");

            ProcessHandle.of(second.iterator().next()).ifPresent(ProcessHandle::destroyForcibly);
            until(rig, feed, p, () -> !workers().containsAll(second) && p.frame() > 0, "the second ended");
            Thread.sleep(200);
            Set<Long> third = workers();
            third.removeAll(before);
            third.removeAll(first);
            third.removeAll(second);
            for (long pid : third) {
                ProcessHandle.of(pid).ifPresent(ProcessHandle::destroyForcibly);
            }
            until(rig, feed, p, () -> p.failure() != null, "a crash loop stops it");
            assertNotNull(p.failure());
            assertTrue(!p.playing(), "stopped, the frame on screen staying");
            p.close();
            feed.close();
        }
    }

    private static boolean notFlat(byte[] px) {
        int first = px[0] & 0xFF;
        for (int i = 0; i < px.length; i += 4) {
            if (Math.abs((px[i] & 0xFF) - first) > 8) {
                return true;
            }
        }
        return false;
    }
}
