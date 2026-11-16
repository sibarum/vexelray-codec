package dev.vexelray.codec.image.gui;

import dev.supirvast.vulkan.VulkanDevice;
import dev.supirvast.vulkan.VulkanInstance;
import dev.vexelray.codec.image.Decoded;
import dev.vexelray.codec.image.Picture;
import dev.vexelray.codec.image.Pictures;
import dev.vexelray.codec.image.Stamp;
import dev.vexelray.gui.core.Feeds;
import dev.vexelray.gui.core.Gui;
import dev.vexelray.gui.core.Retirement;
import dev.vexelray.gui.core.app.GuiApp;
import dev.vexelray.gui.core.layout.Length;
import dev.vexelray.gui.core.spi.Seams;
import dev.vexelray.gui.krono.KronoGui;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import sibarum.atchung.Atchung;
import sibarum.kronometer.Kron;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Pictures drawn, not only named: an {@link ImageView} on its pictures' feeds, captured headless on a device of its
 * own and read back. A still, the same still mirrored (its feed read the other way, a region), and an animation's first
 * cell (a region of its sheet's feed). Skipped where there is no Vulkan.
 */
class ImageViewCaptureTest {

    private static final int W = 64;
    private static final int H = 32;
    private static final int RED = 0xFF0000;
    private static final int BLUE = 0x0000FF;
    private static final int GREEN = 0x00FF00;
    private static final int YELLOW = 0xFFFF00;

    /** {@code w x h} of {@code left} on its left half and {@code right} on its right. */
    private static byte[] halves(int w, int h, int left, int right) {
        byte[] px = new byte[w * h * 4];
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int c = x < w / 2 ? left : right;
                int i = (y * w + x) * 4;
                px[i] = (byte) (c >> 16);
                px[i + 1] = (byte) (c >> 8);
                px[i + 2] = (byte) c;
                px[i + 3] = (byte) 0xFF;
            }
        }
        return px;
    }

    /** An 8 x 4 still, red then blue; a vector, so it fills the stage rather than staying 8 px wide. */
    private static Picture still() {
        return new Picture(new Stamp(Path.of("halves.svg"), 1, 1), halves(8, 4, RED, BLUE), 8, 4, 1, 1, new int[1],
                8, 4, true);
    }

    /** Two 8 x 4 frames side by side in one sheet: green, then yellow. */
    private static Picture sheet() {
        return new Picture(new Stamp(Path.of("blink.svg"), 1, 1), halves(16, 4, GREEN, YELLOW), 8, 4, 2, 1,
                new int[] {100, 100}, 8, 4, true);
    }

    @Test
    void aStillAMirrorAndACellAreDrawnFromTheHeap(@TempDir Path out) throws Exception {
        drawn(out, null);
    }

    @Test
    void andFromAFeedWrittenOnAnotherDevice(@TempDir Path out) throws Exception {
        // The tree's feeds on a device of their own, as a window's are; the capture draws on another, so each slot is
        // read out of the staging the picture was written into.
        VulkanInstance instance;
        try {
            instance = new VulkanInstance("image view capture test", List.of());
        } catch (RuntimeException | Error e) {
            assumeTrue(false, "no Vulkan loader: " + e.getMessage());
            throw e;
        }
        Optional<VulkanInstance.DeviceSelection> selection = instance.selectGraphicsDevice();
        if (selection.isEmpty()) {
            instance.close();
            assumeTrue(false, "no device with a graphics queue");
        }
        VulkanDevice device = new VulkanDevice(instance.handle(), selection.orElseThrow(),
                new VulkanDevice.Request(false, null, 1));
        Retirement retirement = new Retirement(device);
        Feeds feeds = new Feeds(device, retirement);
        try {
            drawn(out, feeds);
        } finally {
            feeds.close();
            retirement.close();
            device.close();
            instance.close();
        }
    }

    private void drawn(Path out, Feeds feeds) throws Exception {
        var gui = new Gui(Atchung.create());
        if (feeds != null) {
            Seams.of(gui).feeds(feeds);
        }
        var krono = KronoGui.attach(gui, Kron.driven());
        ImageView view = new ImageView(gui, krono, new Textures(gui), Length.ZERO, Length.ZERO);
        gui.root().children(view.node());
        try {
            assertTrue(view.show(still()));
            int[] px = capture(gui, out.resolve("still.png"));
            assertNear(RED, px, W / 4, H / 2, "the left half");
            assertNear(BLUE, px, 3 * W / 4, H / 2, "the right half");

            view.pose(new ImageView.Pose(1f, 0f, 0f, 0f, true, false));
            px = capture(gui, out.resolve("mirrored.png"));
            assertNear(BLUE, px, W / 4, H / 2, "mirrored, the right half on the left");
            assertNear(RED, px, 3 * W / 4, H / 2, "and the left on the right");

            assertTrue(view.show(sheet()));
            px = capture(gui, out.resolve("cell.png"));
            assertNear(GREEN, px, W / 4, H / 2, "the first cell alone");
            assertNear(GREEN, px, 3 * W / 4, H / 2, "the first cell alone, across the stage");
        } finally {
            view.clear();
            krono.close();
        }
    }

    /** {@code gui} drawn at {@code W x H} on a device of its own, as 0xRRGGBB per pixel. */
    private static int[] capture(Gui gui, Path png) throws Exception {
        try {
            GuiApp.capture(gui, W, H, 0f, 0f, 0f, png.toString());
        } catch (IllegalStateException | UnsatisfiedLinkError e) {
            assumeTrue(false, "nothing to draw on: " + e);
        }
        Decoded d = Pictures.of(png, Math.max(W, H));
        assertTrue(d.image(), "the capture reads back: " + d);
        byte[] rgba = d.picture().sheet();
        int[] px = new int[W * H];
        for (int i = 0; i < px.length; i++) {
            px[i] = (rgba[4 * i] & 0xFF) << 16 | (rgba[4 * i + 1] & 0xFF) << 8 | rgba[4 * i + 2] & 0xFF;
        }
        return px;
    }

    private static void assertNear(int want, int[] px, int x, int y, String what) {
        int got = px[y * W + x];
        for (int shift = 0; shift <= 16; shift += 8) {
            int a = want >> shift & 0xFF;
            int b = got >> shift & 0xFF;
            assertTrue(Math.abs(a - b) <= 12, what + ": wanted #" + String.format("%06X", want) + ", drew #"
                    + String.format("%06X", got) + " at " + x + "," + y);
        }
    }
}
