package dev.vexelray.codec.image.gui;

import dev.supirvast.vulkan.VulkanDevice;
import dev.supirvast.vulkan.VulkanInstance;
import dev.vexelray.codec.image.Picture;
import dev.vexelray.codec.image.Stamp;
import dev.vexelray.gui.core.Feed;
import dev.vexelray.gui.core.Feeds;
import dev.vexelray.gui.core.Gui;
import dev.vexelray.gui.core.ImageRegion;
import dev.vexelray.gui.core.Node;
import dev.vexelray.gui.core.Retirement;
import dev.vexelray.gui.core.layout.LayoutEnums.Axis;
import dev.vexelray.gui.core.model.RetainedNode;
import dev.vexelray.gui.core.spi.Seams;
import dev.vexelray.vulkan.present.MipChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import sibarum.atchung.Atchung;

import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The picture cache on feeds: one feed per picture at a size, a budget kept by closing the least recently shown that no
 * one holds, and a plate that never lets a feed go while its node may still draw it, fading out included. On a tree no
 * window has shown, so its feeds are in the heap and no GPU is needed; one test makes them on a real device, and is
 * skipped where there is no Vulkan.
 */
class TexturesTest {

    /** A 16 x 16 still: 1 KB of level 0, 1.33 KB with its chain. */
    private static final int SIDE = 16;
    private static final long STILL = Textures.cost(Feed.still(SIDE, SIDE, true,
            MipChain.of(new byte[SIDE * SIDE * 4], SIDE, SIDE)));

    private Gui gui;

    @BeforeEach
    void tree() {
        gui = new Gui(Atchung.create());
    }

    @AfterEach
    void close() {
        gui.close();
    }

    private static Picture still(String name) {
        byte[] px = new byte[SIDE * SIDE * 4];
        Arrays.fill(px, (byte) name.charAt(0));
        return new Picture(new Stamp(Path.of(name), 1, 1), px, SIDE, SIDE, 1, 1, new int[1], SIDE, SIDE, false);
    }

    /** Four frames of {@code SIDE} in a 2 x 2 sheet. */
    private static Picture sheet(String name) {
        return new Picture(new Stamp(Path.of(name), 1, 1), new byte[4 * SIDE * SIDE * 4], SIDE, SIDE, 2, 2,
                new int[] {100, 100, 100, 100}, SIDE, SIDE, false);
    }

    @Test
    void aPictureIsMadeOnceAndSharedByEveryoneShowingIt() {
        Textures textures = new Textures(gui);
        Picture a = still("a");
        Textures.Held one = textures.hold(a);
        Textures.Held two = textures.hold(still("a"));   // the same file, decoded again
        assertSame(one.feed(), two.feed(), "one feed per source and size");
        assertEquals(1, textures.size());
        assertEquals(STILL, textures.weight());

        Textures.Held small = textures.hold(new Picture(a.key(), new byte[8 * 8 * 4], 8, 8, 1, 1, new int[1],
                SIDE, SIDE, false));
        assertNotSame(one.feed(), small.feed(), "a thumbnail and the full view are two");
        assertNotSame(one.feed(), textures.holdData(a).feed(), "and so are a picture and its pixels as data");
    }

    @Test
    void aStillIsAPictureWithMipsAndASheetOrDataIsNot() {
        Textures textures = new Textures(gui);
        Feed still = textures.hold(still("a")).feed();
        assertTrue(still.picture(), "sRGB, read in linear light");
        assertEquals(MipChain.count(SIDE, SIDE), still.levels());
        assertFalse(still.onDevice(), "a tree no window has shown has its pictures in the heap");
        assertEquals(1, still.slots());
        assertTrue(still.newest() >= 0, "handed over: drawn by the first frame that names it");

        Feed sheet = textures.hold(sheet("s")).feed();
        assertFalse(sheet.picture(), "a level would blend one frame's edge into the next's");
        assertEquals(1, sheet.levels());
        assertEquals(2 * SIDE, sheet.width());

        Feed data = textures.holdData(still("m")).feed();
        assertFalse(data.picture());
        assertEquals(1, data.levels());
    }

    @Test
    void pastTheBudgetTheLeastRecentlyShownGoAndAHeldOneNever() {
        Textures textures = new Textures(gui, 2 * STILL);
        Textures.Held a = textures.hold(still("a"));
        Textures.Held b = textures.hold(still("b"));
        Textures.Held c = textures.hold(still("c"));
        assertEquals(3 * STILL, textures.weight(), "over the budget while all three are shown");
        assertFalse(a.feed().closed() || b.feed().closed() || c.feed().closed(), "a held picture is never closed");

        a.close();
        assertTrue(a.feed().closed(), "let go past the budget: the one that goes");
        assertEquals(2 * STILL, textures.weight());
        b.close();
        c.close();
        assertFalse(b.feed().closed() || c.feed().closed(), "within the budget, kept for the next time");

        Feed again = textures.hold(still("b")).feed();
        assertSame(b.feed(), again, "a picture kept is shown again without being made again");
        textures.hold(still("d"));
        assertTrue(c.feed().closed(), "c was shown least recently, b just now");
        assertFalse(again.closed());
    }

    @Test
    void aPictureLetGoWasShownUntilThen() {
        Textures textures = new Textures(gui, 2 * STILL);
        Textures.Held a = textures.hold(still("a"));
        Textures.Held b = textures.hold(still("b"));
        b.close();
        a.close();   // shown longer than b, though asked for first
        textures.hold(still("c"));
        assertTrue(b.feed().closed(), "b stopped being shown first");
        assertFalse(a.feed().closed());
    }

    @Test
    void aPictureTooLargeForTheBudgetIsShownAndGoesWhenLetGo() {
        Textures textures = new Textures(gui, STILL / 2);
        Textures.Held a = textures.hold(still("a"));
        assertFalse(a.feed().closed(), "shown rather than refused");
        a.close();
        assertTrue(a.feed().closed());
        assertEquals(0, textures.size());
        assertEquals(0, textures.weight());
    }

    @Test
    void closingAHoldTwiceLetsGoOnce() {
        Textures textures = new Textures(gui, 0);
        Textures.Held a = textures.hold(still("a"));
        Textures.Held b = textures.hold(still("a"));
        a.close();
        a.close();
        assertFalse(b.feed().closed(), "the other hold still holds it");
        b.close();
        assertTrue(b.feed().closed());
    }

    @Test
    void aPlateHoldsWhatItsNodeShowsAndWhatItMayStillBeFadingOut() {
        // No budget at all: whatever no one holds is closed the moment it is let go.
        Textures textures = new Textures(gui, 0);
        Node node = gui.box();
        gui.root().children(node);
        Textures.Plate plate = textures.plate(node);

        Feed a = plate.show(still("a"));
        assertSame(a, plate.feed());
        Feed b = plate.show(still("b"));
        assertFalse(a.closed(), "the node may still be fading a out under b");
        Feed c = plate.show(still("c"));
        assertTrue(a.closed(), "two changes back: the node can no longer name a");
        assertFalse(b.closed());

        plate.clear();
        assertNull(plate.feed());
        assertTrue(b.closed());
        assertFalse(c.closed(), "the node may be fading c out to nothing");
        Feed d = plate.show(still("d"));
        assertTrue(c.closed(), "a node shown again after nothing fades out nothing");

        plate.close();
        assertTrue(d.closed(), "a plate closed lets go of everything");
    }

    @Test
    void aPlateSetsItsNodesPictureAndThePartShown() {
        Textures textures = new Textures(gui);
        Node node = gui.box();
        gui.root().children(node);
        Textures.Plate plate = textures.plate(node);

        Feed s = plate.show(sheet("s"), ImageRegion.cell(0, 2, 2));
        RetainedNode drawn = drawn(node);
        assertSame(s, drawn.image());
        assertEquals(ImageRegion.cell(0, 2, 2), drawn.imageRegion());

        plate.region(ImageRegion.cell(3, 2, 2));
        assertSame(s, drawn(node).image(), "a step of an animation is another part of the same feed");
        assertEquals(ImageRegion.cell(3, 2, 2), drawn(node).imageRegion());

        node.image((Feed) null);   // taken off a while, as a view drawing an SDG drawing natively does
        plate.region(ImageRegion.WHOLE);
        assertSame(s, drawn(node).image(), "and put back");

        plate.clear();
        assertNull(drawn(node).image());
        assertNull(drawn(node).imageRegion());
    }

    @Test
    void aPictureThatCannotBeMadeChangesNothing() {
        Textures textures = new Textures(gui);
        Node node = gui.box();
        Textures.Plate plate = textures.plate(node);
        Feed a = plate.show(still("a"));
        // Its sheet is not the size it says: the feed refuses it, which is said and not thrown.
        Picture bad = new Picture(new Stamp(Path.of("bad"), 1, 1), new byte[3], SIDE, SIDE, 1, 1, new int[1], SIDE,
                SIDE, false);
        assertNull(plate.show(bad));
        assertSame(a, plate.feed());
        assertNull(textures.hold(bad));
        assertNull(textures.own(bad));
        assertEquals(1, textures.size());
    }

    @Test
    void aPictureOfItsOwnIsOutsideTheCacheAndClosedWithItsPlate() {
        Textures textures = new Textures(gui);
        Node node = gui.box();
        Textures.Plate plate = textures.plate(node);
        Feed part = plate.showOwn(still("p"), null);
        assertEquals(0, textures.size(), "a part shown once would only push the folder's pictures out");
        assertFalse(part.picture(), "drawn at the size it was made, as it is");
        plate.showOwn(still("q"), null);
        plate.showOwn(still("r"), null);
        assertTrue(part.closed(), "two parts on");
    }

    @Test
    void onTheTreesDeviceAStillIsWrittenOnceAndItsMipsAreTheGpus() {
        VulkanInstance instance;
        try {
            instance = new VulkanInstance("textures test", List.of());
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
            Seams.of(gui).feeds(feeds);   // as the application does when a window first shows the tree
            Textures textures = new Textures(gui);
            Picture a = still("a");
            Textures.Held held = textures.hold(a);
            Feed f = held.feed();
            assertTrue(f.onDevice());
            assertTrue(f.picture());
            assertEquals(MipChain.count(SIDE, SIDE), f.levels(), "the chain the frame that lands it makes");
            int slot = f.newest();
            assertTrue(slot >= 0, "handed over at once");
            assertArrayEquals(a.sheet(), f.deviceSlots().staging(slot).toArray(ValueLayout.JAVA_BYTE),
                    "level 0, as the picture is");
            assertEquals(STILL + (long) SIDE * SIDE * 4, textures.weight(), "its staging counted too");

            feeds.close();   // the device goes, at shutdown
            assertTrue(f.closed());
            assertNull(textures.hold(still("b")), "asked for after: said, and not thrown");
            assertNull(textures.hold(a), "a kept picture closed under the cache is made again, or not at all");
            held.close();
        } finally {
            feeds.close();
            retirement.close();
            device.close();
            instance.close();
        }
    }

    /** {@code node} as the next frame has it. */
    private RetainedNode drawn(Node node) {
        return find(Seams.of(gui).frame(400, 200, TexturesTest::noText), node.id());
    }

    private static float noText(RetainedNode n, Axis axis, float px) {
        return 0f;
    }

    private static RetainedNode find(RetainedNode root, long id) {
        if (root.id == id) {
            return root;
        }
        for (RetainedNode child : root.children) {
            RetainedNode hit = find(child, id);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }
}
