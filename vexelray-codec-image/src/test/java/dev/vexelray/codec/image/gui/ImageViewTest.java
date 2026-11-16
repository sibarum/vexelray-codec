package dev.vexelray.codec.image.gui;

import dev.vexelray.codec.image.Motion;
import dev.vexelray.codec.image.Picture;
import dev.vexelray.codec.image.Stamp;
import dev.vexelray.gui.core.Feed;
import dev.vexelray.gui.core.Gui;
import dev.vexelray.gui.core.ImageRegion;
import dev.vexelray.gui.core.layout.Length;
import dev.vexelray.gui.core.model.RetainedNode;
import dev.vexelray.gui.core.spi.Seams;
import dev.vexelray.gui.krono.KronoGui;
import org.junit.jupiter.api.Test;
import sibarum.atchung.Atchung;
import sibarum.kronometer.Kron;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Where a picture sits on its stage: whole, centred, and a raster never larger than its own pixels. */
class ImageViewTest {

    @Test
    void aPictureIsShownWholeAndNeverEnlarged() {
        // 400 x 200 in a 1000 x 1000 stage: its own size, so 40% by 20%.
        var small = new Picture(null, new byte[0], 400, 200, 1, 1, new int[1], 400, 200, false);
        float[] f = ImageView.fraction(small, 1000f, 1000f);
        assertEquals(0.4f, f[0], 1e-6f);
        assertEquals(0.2f, f[1], 1e-6f);
        // The same in a 200 x 200 stage: limited by its width, so all of it across and half down.
        f = ImageView.fraction(small, 200f, 200f);
        assertEquals(1f, f[0], 1e-6f);
        assertEquals(0.5f, f[1], 1e-6f);
    }

    @Test
    void aVectorFillsItsStageAtItsOwnAspect() {
        var mark = new Picture(null, new byte[0], 40, 20, 1, 1, new int[1], 40, 20, true);
        float[] f = ImageView.fraction(mark, 1000f, 1000f);
        assertEquals(1f, f[0], 1e-6f);
        assertEquals(0.5f, f[1], 1e-6f);
    }

    @Test
    void aVideoFillsItsStageButAnAnimationIsNeverEnlarged() {
        var stamp = new Stamp(Path.of("clip"), 0L, 0L);
        var video = new Picture(null, new byte[0], 128, 72, 1, 1, new int[1], 128, 72, false,
                new Motion(stamp, 10, 1000, 0, Motion.ANIMATION, true));
        float[] f = ImageView.fraction(video, 1000f, 1000f);
        assertEquals(1f, f[0], 1e-6f);
        assertEquals(0.5625f, f[1], 1e-6f);
        var gif = new Picture(null, new byte[0], 128, 72, 1, 1, new int[1], 128, 72, false,
                new Motion(stamp, 10, 1000, 0));
        f = ImageView.fraction(gif, 1000f, 1000f);
        assertEquals(0.128f, f[0], 1e-6f);
        assertEquals(0.072f, f[1], 1e-6f);
    }

    @Test
    void showingNothingIsClearingNotAThrow() {
        var gui = new Gui(Atchung.create());
        var krono = KronoGui.attach(gui, Kron.driven());
        ImageView view = new ImageView(gui, krono, new Textures(gui), Length.ZERO, Length.ZERO);
        assertFalse(view.show(null, 1));
        assertNull(view.playback());
        assertNull(view.fitted());
        krono.close();
    }

    @Test
    void aStillIsOnItsPlateAtOnceAndAMirrorReadsItTheOtherWay() {
        var gui = new Gui(Atchung.create());
        var krono = KronoGui.attach(gui, Kron.driven());
        ImageView view = new ImageView(gui, krono, new Textures(gui), Length.ZERO, Length.ZERO);
        gui.root().children(view.node());
        var p = new Picture(new Stamp(Path.of("a.png"), 1, 1), new byte[8 * 4 * 4], 8, 4, 1, 1, new int[1], 8, 4,
                false);

        assertTrue(view.show(p), "a tree no window has shown makes its pictures in the heap, and shows them");
        List<RetainedNode> plates = plates(gui);
        assertEquals(1, plates.size());
        Feed feed = (Feed) plates.get(0).image();
        assertTrue(feed.picture());
        ImageRegion whole = plates.get(0).imageRegion();
        assertTrue(whole == null || whole.whole(), "the whole picture: " + whole);

        view.pose(new ImageView.Pose(1f, 0f, 0f, 0f, true, false));
        assertEquals(new ImageRegion(1f, 0f, 0f, 1f), plates(gui).get(0).imageRegion(), "read right to left");

        view.clear();
        assertEquals(List.of(), plates(gui));
        assertFalse(feed.closed(), "kept within the budget for the next time it is shown");
        krono.close();
    }

    @Test
    void aStepHoldsBothPicturesWhileOneGivesWayToTheOther() {
        var gui = new Gui(Atchung.create());
        var krono = KronoGui.attach(gui, Kron.driven());
        // No budget: whatever no one holds is closed the moment it is let go.
        ImageView view = new ImageView(gui, krono, new Textures(gui, 0), Length.ZERO, Length.ZERO);
        gui.root().children(view.node());
        var a = new Picture(new Stamp(Path.of("a.png"), 1, 1), new byte[8 * 4 * 4], 8, 4, 1, 1, new int[1], 8, 4,
                false);
        var b = new Picture(new Stamp(Path.of("b.png"), 1, 1), new byte[8 * 4 * 4], 8, 4, 1, 1, new int[1], 8, 4,
                false);
        assertTrue(view.show(a));
        Feed first = (Feed) plates(gui).get(0).image();
        assertTrue(view.show(b, 1));
        assertEquals(2, plates(gui).size(), "the one sliding in and the one sliding out");
        assertFalse(first.closed());
        view.clear();
        assertFalse(first.closed(), "its plate may still be fading it out");
        krono.close();
    }

    /** The nodes showing a feed in the frame {@code gui}'s tree would draw next. */
    private static List<RetainedNode> plates(Gui gui) {
        List<RetainedNode> out = new ArrayList<>();
        collect(Seams.of(gui).frame(400, 200, (n, axis, px) -> 0f), out);
        return out;
    }

    private static void collect(RetainedNode n, List<RetainedNode> out) {
        if (n.image() instanceof Feed && n.visible()) {
            out.add(n);
        }
        for (RetainedNode child : n.children) {
            if (child.visible()) {
                collect(child, out);
            }
        }
    }
}
