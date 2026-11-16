package dev.vexelray.codec.image.gui;

import dev.vexelray.codec.image.Picture;
import dev.vexelray.gui.core.Feed;
import dev.vexelray.gui.core.Feeds;
import dev.vexelray.gui.core.Gui;
import dev.vexelray.gui.core.ImageRegion;
import dev.vexelray.gui.core.Node;
import dev.vexelray.gui.core.spi.Seams;
import dev.vexelray.vulkan.present.MipChain;
import sibarum.probe.Log;

import java.util.Iterator;
import java.util.LinkedHashMap;

/**
 * Pictures as feeds (vexelray-gui's {@link Feed}): each made once, the recent ones kept within a budget, and the rest
 * given back. A tree that names a feed lands it on the GPU itself, and lets it go once no frame in flight samples it, so
 * all this keeps is which feeds there are, who still shows each, and what they cost.
 *
 * <p><b>On the tree's device, from any thread.</b> A picture's feed is made where the tree it is for is drawn
 * ({@code Seams.feeds}, which the application installs on every tree a window shows): one slot, written with the
 * picture's level 0, and landed by the first frame that shows it, which makes the mip chain on the GPU. Making one
 * allocates and copies on the caller's thread and posts nothing, so nothing here waits for the GUI thread, and a
 * picture is on its node from the moment it is asked for: whatever else the caller changes after it lands in the same
 * frame. A tree no window has shown (a headless capture, a test) gets a feed in the heap, its chain made here, which
 * any device that draws it uploads.
 *
 * <p><b>Held, and closed only once nothing draws it.</b> A node still naming a closed feed draws nothing, and one fading
 * it out under its replacement stops at once, so the cache closes a feed only when it is past the budget and held by
 * no one. A {@link Plate} is the way to show one: it holds what its node shows and what the node showed before, which
 * the node may still be fading out, and lets go of the older one only once the node can no longer name it.
 * {@link #hold} is the bare hold, for a feed that goes where a plate does not (a field's mask), whose caller keeps that
 * promise itself.
 *
 * <p>Thread-safe: a plate is shown from a view's handler, a clock or a decode thread alike.
 */
public final class Textures {

    /**
     * What recent pictures may cost before the least recently shown go, by default. A 1024 px still is 4 MB, and as a
     * feed on the device about 9: its picture with the chain the GPU makes (a third again) and the staging it was
     * written through, which a feed keeps for its life. So this keeps a folder's worth.
     */
    public static final long BUDGET = 192L * 1024 * 1024;

    private static final Log LOG = Log.of("codec.image");

    private final Gui gui;
    private final long budget;
    /** Every picture made and not yet closed, least recently shown first. Guarded by this. */
    private final LinkedHashMap<Key, Entry> cache = new LinkedHashMap<>(16, 0.75f, true);
    /** What the pictures in {@link #cache} cost together. Guarded by this. */
    private long weight;

    /**
     * One source at one size, made one way: a thumbnail and a full view of the same file are two feeds, and so are a
     * picture and the same pixels as data. A picture with no key is its own.
     */
    private record Key(Object source, int width, int height, boolean picture) {
        static Key of(Picture p, boolean picture) {
            return new Key(p.key() != null ? p.key() : p, p.sheetWidth(), p.sheetHeight(), picture);
        }
    }

    /** A feed in the cache, what it costs, and how many still show it. Guarded by the cache. */
    private static final class Entry {
        final Key key;
        final Feed feed;
        final long bytes;
        int holds;

        Entry(Key key, Feed feed) {
            this.key = key;
            this.feed = feed;
            this.bytes = cost(feed);
        }
    }

    /** Pictures for {@code gui}'s tree, within {@link #BUDGET}. */
    public Textures(Gui gui) {
        this(gui, BUDGET);
    }

    /** Pictures for {@code gui}'s tree, within {@code budget} bytes, past which the least recently shown go. */
    public Textures(Gui gui, long budget) {
        if (gui == null) {
            throw new IllegalArgumentException("pictures are made for a tree: its device, or the heap until it has one");
        }
        if (budget < 0) {
            throw new IllegalArgumentException("a budget is not negative: " + budget);
        }
        this.gui = gui;
        this.budget = budget;
    }

    /** A plate for {@code node}: what it shows from here, held while it may be drawn. */
    public Plate plate(Node node) {
        if (node == null) {
            throw new IllegalArgumentException("a plate is a node's: was given none");
        }
        return new Plate(node);
    }

    /**
     * {@code picture}'s feed, from the cache or made now, held until the result is closed, and closed by no one before.
     * Null if the device will not make it (out of memory, a size it refuses, or gone at shutdown), which is logged.
     *
     * <p>A still is made as a picture: its texels sRGB and read in linear light, with a mip chain, so drawn small it is
     * averaged rather than skipped. An animation's sheet is not, since a level would blend one frame's edge into the
     * next frame's. Close the hold only once no node names the feed, fading it out included; a {@link Plate} does.
     */
    public Held hold(Picture picture) {
        return hold(picture, !picture.animated());
    }

    /**
     * {@code picture}'s feed as {@link #hold} gives it, but as data: its texels stored and read as they are, with no
     * mip chain and no decoding. For a picture whose values are not colours, such as a {@code MaskField}.
     */
    public Held holdData(Picture picture) {
        return hold(picture, false);
    }

    /**
     * A feed of {@code picture}'s own, outside the cache, as data: for a picture shown once and replaced, like a
     * detail, which would only push the folder's pictures out. Closing the hold closes the feed, so close it once no
     * node names the feed, fading included; {@link Plate#showOwn} does. Null if the device will not make it, which is
     * logged.
     */
    public Held own(Picture picture) {
        Feed f = make(picture, false);
        return f == null ? null : new Held(f);
    }

    /** What the pictures kept cost together, in bytes: past the budget only while those past it are held. */
    public synchronized long weight() {
        return weight;
    }

    /** How many pictures are kept, held or not. */
    public synchronized int size() {
        return cache.size();
    }

    private Held hold(Picture picture, boolean asPicture) {
        Key key = Key.of(picture, asPicture);
        synchronized (this) {
            Entry e = cache.get(key);
            if (e != null && !e.feed.closed()) {
                e.holds++;
                return new Held(this, e);
            }
            if (e != null) {
                // Closed under the cache: its device went (Feeds.close, at shutdown). Made again, or not at all.
                cache.remove(key);
                weight -= e.bytes;
            }
            // Made under the lock, so two asking for one picture at once make it once.
            Feed f = make(picture, asPicture);
            if (f == null) {
                return null;
            }
            e = new Entry(key, f);
            e.holds = 1;
            cache.put(key, e);
            weight += e.bytes;
            evict();
            return new Held(this, e);
        }
    }

    /** One hold on {@code e} let go: once it is the last, it was shown until now, and may go when the budget says. */
    private synchronized void release(Entry e) {
        if (--e.holds > 0) {
            return;
        }
        if (cache.get(e.key) == e) {   // and now the most recently shown
            evict();
        }
    }

    /** Close the least recently shown pictures no one holds, until what is kept is within the budget. */
    private void evict() {
        Iterator<Entry> eldest = cache.values().iterator();
        while (weight > budget && eldest.hasNext()) {
            Entry e = eldest.next();
            if (e.holds > 0) {
                continue;
            }
            eldest.remove();
            weight -= e.bytes;
            e.feed.close();
        }
    }

    /**
     * A one-slot feed of {@code picture}'s sheet: on the tree's device, written now and landed by the first frame that
     * shows it, which makes the mips; or, for a tree no window has shown, in the heap, its chain made here. Null if the
     * device will not make it.
     */
    private Feed make(Picture picture, boolean asPicture) {
        int w = picture.sheetWidth();
        int h = picture.sheetHeight();
        byte[] sheet = picture.sheet();
        Feeds feeds = Seams.of(gui).feeds();
        Feed f = null;
        try {
            if (feeds == null) {
                return Feed.still(w, h, asPicture, asPicture ? MipChain.of(sheet, w, h) : new byte[][] {sheet});
            }
            f = feeds.of(w, h, 1, asPicture);
            if (!f.write(new byte[][] {sheet}, 0L)) {
                throw new IllegalStateException("a new feed had no slot free: " + f);
            }
            return f;
        } catch (RuntimeException e) {
            // Thrown, it would end whatever asked: a view's handler, a clock. Said, and nothing shown.
            if (f != null) {
                f.close();
            }
            LOG.warn("no texture for {}: {}", picture, e.toString());
            return null;
        }
    }

    /**
     * What a feed costs: its levels, wherever they are (on the device, or in the heap and again on each device that
     * draws it), and, on the device, the staging it keeps for its life.
     */
    static long cost(Feed feed) {
        long bytes = 0;
        for (int l = 0; l < feed.levels(); l++) {
            bytes += feed.levelBytes(l);
        }
        if (feed.onDevice()) {
            bytes += feed.stagingBytes();
        }
        return bytes;
    }

    /**
     * A hold on a picture's feed: while it is open, the cache does not close the feed. Close it once no node names the
     * feed, fading included; closing it twice is closing it once. A feed of a caller's own ({@link #own}) is held the
     * same way, and closed with its hold.
     */
    public static final class Held implements AutoCloseable {

        private final Textures cache;
        private final Entry entry;
        private final Feed own;
        private boolean open = true;

        private Held(Textures cache, Entry entry) {
            this.cache = cache;
            this.entry = entry;
            this.own = null;
        }

        private Held(Feed own) {
            this.cache = null;
            this.entry = null;
            this.own = own;
        }

        public Feed feed() {
            return own != null ? own : entry.feed;
        }

        @Override
        public void close() {
            synchronized (this) {
                if (!open) {
                    return;
                }
                open = false;
            }
            if (own != null) {
                own.close();
            } else {
                cache.release(entry);
            }
        }
    }

    /**
     * What one node shows from the cache, and the guarantee that goes with it: neither the feed the node shows nor the
     * one it showed before is closed while the plate holds them. A node fades out what it showed under what it shows
     * now, and a node changed again lets go of the older one at once, so it never draws anything two changes back; the
     * plate lets go of that one only after it has given the node the next.
     *
     * <p>The plate sets the node's image, so set it nowhere else, except to take the picture off for a while (an SDG
     * drawing drawn natively over its poster), after which {@link #region} puts it back. Everything else about the node
     * (its filter, its size) is the caller's. Any thread.
     */
    public final class Plate {

        private final Node node;
        /** What the node shows, and what it showed before, which it may still be fading out. */
        private Held now;
        private Held before;
        private ImageRegion region;

        private Plate(Node node) {
            this.node = node;
        }

        /** Show {@code picture} whole, from the cache. The feed shown, or null if none could be made: nothing changes. */
        public Feed show(Picture picture) {
            return show(picture, null);
        }

        /**
         * Show {@code region} of {@code picture} (a sheet's first cell, a crop, a mirror), from the cache: a still as a
         * picture with mips, an animation's sheet plainly, as {@link #hold} makes them. Null for the whole. The feed
         * shown, or null if none could be made, in which case what was shown stays.
         */
        public Feed show(Picture picture, ImageRegion region) {
            return show(hold(picture), region);
        }

        /**
         * Show {@code region} of what {@code held} holds, the plate taking the hold over: for a caller that must know
         * the picture can be made before it changes anything else ({@link Textures#hold}). Null for the whole. The feed
         * shown, or null for a null hold, in which case what was shown stays.
         */
        public Feed show(Held held, ImageRegion region) {
            return put(held, region);
        }

        /**
         * Take {@code held} over as what the node shows, without giving it to the node yet: for a node that draws
         * something else for the time being (an SDG drawing natively, its poster held for a mirrored pose).
         * {@link #region} shows it. What was shown before is let go of as {@link #show} lets go of it, since the node
         * shows nothing of this plate's from now; take the image off the node first. Null changes nothing.
         */
        public synchronized void keep(Held held, ImageRegion region) {
            if (held == null) {
                return;
            }
            this.region = region;
            let(held);
        }

        /**
         * Show {@code region} of a feed of {@code picture}'s own, outside the cache ({@link Textures#own}), as data:
         * for a part shown once and replaced, a detail made at the size it is shown. Closed once the node can name it no
         * more. Null if none could be made, in which case what was shown stays.
         */
        public Feed showOwn(Picture picture, ImageRegion region) {
            return put(own(picture), region);
        }

        private synchronized Feed put(Held held, ImageRegion region) {
            if (held == null) {
                return null;
            }
            this.region = region;
            node.image(held.feed(), region);
            let(held);
            return held.feed();
        }

        /**
         * Show another part of what is shown: the next cell of a sheet, or the picture mirrored; or show it again after
         * it was taken off. Moves nothing on the GPU. With nothing shown, nothing.
         */
        public synchronized void region(ImageRegion region) {
            this.region = region;
            if (now != null) {
                node.image(now.feed(), region);
            }
        }

        /** The part shown, or null for the whole. */
        public synchronized ImageRegion region() {
            return region;
        }

        /** Show nothing. What was shown stays held until the next picture, since the node may be fading it out. */
        public synchronized void clear() {
            if (now == null) {
                return;
            }
            region = null;
            node.image((Feed) null);
            let(null);
        }

        /**
         * Let go of everything, for a node gone from the tree or hidden for good: nothing it named may be drawn again.
         * The plate may be shown again after.
         */
        public synchronized void close() {
            node.image((Feed) null);
            region = null;
            let(null);
            let(null);
        }

        /** The feed shown, or null. */
        public synchronized Feed feed() {
            return now == null ? null : now.feed();
        }

        /** {@code next} is shown now: what was shown is what the node may be fading, and what was before it goes. */
        private void let(Held next) {
            Held gone = before;
            before = now;
            now = next;
            if (gone != null) {
                gone.close();
            }
        }
    }
}
