package dev.vexelray.codec.image.gui;

import dev.vexelray.codec.image.Picture;
import dev.vexelray.canvas.Color;
import dev.vexelray.canvas.ImageFilter;
import dev.vexelray.gui.core.Drawn;
import dev.vexelray.gui.core.Feed;
import dev.vexelray.gui.core.Frame;
import dev.vexelray.gui.core.Gui;
import dev.vexelray.gui.core.ImageRegion;
import dev.vexelray.gui.core.Node;
import dev.vexelray.gui.core.spi.Seams;
import dev.vexelray.gui.core.layout.Length;
import dev.vexelray.gui.core.layout.NodeLayout;
import dev.vexelray.gui.core.style.Role;
import dev.vexelray.gui.core.style.Theme;
import dev.vexelray.gui.draw.Sketch;
import dev.vexelray.gui.krono.KronoGui;
import dev.vexelray.gui.krono.Scheduled;
import sibarum.kronometer.Dur;
import sibarum.kronometer.Time;
import sibarum.kronometer.anim.Ease;
import sibarum.tactroller.api.InputEvent;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A place to show one {@link Picture}: whole, at its own aspect, a raster never larger than its own pixels, animated
 * if it is, over a chosen {@link Backdrop}. Its {@link #node} goes in a tree like any other, and fills what it is given.
 *
 * {@snippet :
 * ImageView view = new ImageView(gui, krono, textures, Length.ZERO, Length.ZERO);
 * // Decoding blocks, so it is a @Job: Pictures.of(path, 2048), its Decoded in the reply.
 * // The view that hears the reply:
 * if (decoded.image()) {
 *     view.show(decoded.picture());
 * }
 * }
 *
 * <p><b>Sized in percent of a stage.</b> The layout has no aspect-ratio length, so the picture sits on a stage that
 * takes whatever room the well gives it, {@link Seams#onResize} reports the stage's box, and the picture is sized and
 * placed in percent of it: the one unit that needs neither the density nor a pixel length. A vector has no size of its
 * own and fills the stage.
 *
 * <p><b>Two layers, so one picture can give way to the next.</b> Each layer is a frame floating on the stage, centred
 * by its offset. A {@linkplain #show(Picture, int) step} puts the new picture on the layer in front, thrown in across
 * the whole stage from the side the step came from while the old one is flung out the other way, each leaning as it
 * flies; then the old layer lets go of its picture. The new picture's feed is made before anything moves and is drawn
 * by the first frame that shows it, so a step never blanks, and one that cannot be made changes nothing. A step that
 * lands mid-transition takes over from where things are: the half-faded-in picture becomes the one going out, from its
 * own opacity and offset, and the one before it is dropped.
 *
 * <p><b>Two boxes per layer, so the backdrop is under the picture.</b> A node draws its own drawing over its own image,
 * so the checkerboard is the drawing of a layer's frame and the picture is the image of a plate that fills it.
 *
 * <p><b>Zoomed, moved and turned by its caller.</b> The picture in front can be given a {@link Pose}: a size relative
 * to the one it fits at, an offset from the centre, a turn, and a mirror. It is drawn with the visual transforms
 * ({@code Node.translate}, {@code scale}, {@code rotate}) on the fitted frame, and a mirror by reading the picture the
 * other way ({@code ImageRegion} reversed), never by laying the frame out again: a
 * float is held inside its parent, and a pose that changes every frame should lay nothing out. The view only draws
 * the pose; the gestures that change it, and the limits on where the picture may go, are the caller's, which
 * {@link #fitted} gives the measures for. The stage clips, so a picture larger than it is cut at its edges.
 *
 * <p><b>Letting go.</b> {@link #clear} stops every animation and lets go of every picture: each layer's
 * {@link Textures.Plate} gives its holds back once its node can no longer draw them, and the cache closes a feed only
 * once it is held by no one, so no feed is closed while a node shows it or fades it out. Everything here is made once
 * per view and shown or hidden.
 */
public final class ImageView {

    /** What shows through a transparent pixel. */
    public enum Backdrop {
        DARK("Dark"),
        LIGHT("Light"),
        CHECKER("Checker"),
        MAGENTA("Magenta"),
        GREEN("Green");

        private final String label;

        Backdrop(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    /**
     * Where the picture in front is, beyond fitting: how much larger than it fits, how far its centre is from the
     * stage's, how far it is turned, and whether it is mirrored. {@link #REST} is the picture fitted, centred, upright
     * and as it is.
     *
     * <p>A mirror is in the picture's own frame, before the turn: its left and right swapped ({@code mirrorX}), or its
     * top and bottom ({@code mirrorY}), and then turned {@code degrees}. It is drawn by sampling the texture the other
     * way, so it costs nothing and every filter reads it as it reads the picture.
     *
     * @param zoom    its size over the size it fits at; above 0
     * @param x       its centre's offset from the stage's, across, in layout px
     * @param y       the same, down
     * @param degrees clockwise, about its own centre
     * @param mirrorX its left and right swapped
     * @param mirrorY its top and bottom swapped
     */
    public record Pose(float zoom, float x, float y, float degrees, boolean mirrorX, boolean mirrorY) {

        public static final Pose REST = new Pose(1f, 0f, 0f, 0f);

        public Pose {
            if (!(zoom > 0f)) {
                throw new IllegalArgumentException("a picture is shown at some size: " + zoom);
            }
        }

        /** Not mirrored. */
        public Pose(float zoom, float x, float y, float degrees) {
            this(zoom, x, y, degrees, false, false);
        }
    }

    /**
     * The stage, and the size the picture in front fits at on it ({@link Pose#zoom} 1, upright), in layout px:
     * whole and at its own aspect, and a raster no larger than its own pixels.
     */
    public record Fitted(float stageW, float stageH, float pictureW, float pictureH) {
    }

    /** GIF's degenerate delays (0 and 10 ms) mean "as fast as you like"; browsers show them at 100 ms, as does this. */
    private static final int FLOOR_MS = 20;
    private static final int DEGENERATE_MS = 100;

    /**
     * A step's transition: how long, how far each picture is thrown when the stage's width is not yet known (in root
     * em; otherwise the whole width), and how far it leans, in degrees, a whole width out.
     */
    public static final int STEP_MS = 420;
    static final float SLIDE_EM = 2.5f;
    static final float THROW_DEG = 7f;

    /** A checker square, in px: big enough to read as a pattern, small enough to sit behind an icon. */
    static final int CHECK_PX = 12;
    private static final Color CHECK_LIGHT = Color.rgb(0xF4F4F4);
    private static final Color CHECK_DARK = Color.rgb(0xCDCDCD);

    private final Gui gui;
    private final KronoGui krono;
    private final Textures textures;
    private final Node well;
    private final Node stage;

    /** The layer showing the newest picture, and the one it is replacing. Swapped by {@link #show}; guarded by this. */
    private Layer front;
    private Layer back;
    /** Both layers, in no order: what the asked half reads, with no lock. */
    private final Layer[] layers;
    /** How soon the asked half looks again while a picture's first frame is still being made: about a frame. */
    static final long FIRST_FRAME_LOOK_NANOS = 16_000_000L;

    /** Bumped by every transition and by {@link #clear}, so a stale ramp stops writing. */
    private final AtomicInteger transition = new AtomicInteger();
    private volatile NodeLayout stageBox = NodeLayout.ABSENT;
    private volatile Backdrop backdrop = Backdrop.DARK;
    /** How the picture is scaled as it is drawn, from its texture: the GPU's filter. Guarded by this. */
    private ImageFilter filter = ImageFilter.BILINEAR;
    /** Whether the backdrop is left to whatever is behind the view ({@link #bare}). */
    private volatile boolean bare;
    /** The root em in layout px: what {@code Node.translate} counts in. Measured by a ruler on the stage. */
    private volatile float emPx = 16f;
    /** Told when the stage changes size, once the layers are fitted to it. */
    private volatile Runnable onFit = () -> { };
    /** Told when the picture in front starts or stops playing, or its playing moves ({@link #onPlayback}). */
    private volatile Runnable onPlayback = () -> { };
    /** Whether the window is focused: pictures that play are held while it is not. */
    private volatile boolean focused = true;
    /**
     * How loud a picture that plays is heard, whether it is silenced, and how compressed: every one shown, until told
     * otherwise.
     */
    private volatile float volume = 1f;
    private volatile boolean muted;
    private volatile float compression;

    public ImageView(Gui gui, KronoGui krono, Textures textures, Length padY, Length padX) {
        this.gui = gui;
        this.krono = krono;
        this.textures = textures;
        this.back = new Layer();
        this.front = new Layer();
        this.layers = new Layer[] {back, front};
        // The em in px, which a pose's offset is drawn in (Node.translate): one em of nothing, measured.
        Node ruler = gui.box().size(Length.rem(1f), Length.ZERO).floatAt(Length.ZERO, Length.ZERO).hitInert(true);
        this.stage = gui.column().width(Length.FILL).height(Length.FILL).clip(true).scroll(false, false)
                .children(ruler, back.frame, front.frame);
        this.well = gui.column().width(Length.FILL).height(Length.grow(1f)).padding(padY, padX)
                .scroll(false, false).children(stage);
        back.paint();
        front.paint();
        Seams.of(gui).onResize(stage, box -> {
            stageBox = box;
            fit();
            onFit.run();
        });
        Seams.of(gui).onResize(ruler, box -> {
            if (box.present() && box.rect().w() > 0f) {
                emPx = box.rect().w();
                synchronized (this) {
                    front.draw();
                    back.draw();
                }
            }
        });
        // A picture that plays shows the frame due by this widget's asked half, which is the widget library's to
        // register (Seams.ask): asked on every frame the tree runs, and due again only while a frame is coming.
        Seams.of(gui).ask(this::draw);
        // A picture that plays is held while its window is not focused, minimised included, and plays on when it is.
        gui.bus().subscribe(gui.input(), e -> {
            if (e instanceof InputEvent.FocusChanged f) {
                focused = f.focused();
                synchronized (this) {
                    front.hold(!focused);
                    back.hold(!focused);
                }
            }
        });
    }

    public Node node() {
        return well;
    }

    /**
     * The asked half (vexelray-gui's frame contract): for each layer playing a picture, the frame its feed says is due
     * now, over the poster, which is hidden once a frame is due and shown while none is (before the first, a feed draws a
     * placeholder); and when the next frame is. A still layer shows its plate. Reads only the layers' volatile feeds, and
     * allocates nothing. GUI thread.
     */
    long draw(Frame frame, Drawn out) {
        long due = Frame.NEVER;
        for (Layer l : layers) {
            Feed f = l.playing;
            if (f == null) {
                out.opacity(l.plate, 1f);
                continue;
            }
            int slot = f.due(frame);
            if (slot >= 0) {
                out.show(f, slot);
                out.opacity(l.moving, 1f);
                out.opacity(l.plate, 0f);
                due = Math.min(due, f.next(frame));
            } else {
                // Its first frame is still being made. A node drawn at nothing may never be drawn, and so never hear
                // the hand-over that would wake it, so it looks again a frame on until there is one.
                out.opacity(l.moving, 0f);
                out.opacity(l.plate, 1f);
                due = Math.min(due, frame.presentNanos() + FIRST_FRAME_LOOK_NANOS);
            }
        }
        return due;
    }

    /** Show {@code p} at once, with no transition. */
    public boolean show(Picture p) {
        return show(p, 0);
    }

    /**
     * Show {@code p}, arriving from the side {@code direction} says: 1 for the next picture (in from the right), -1 for
     * the previous, 0 for none (it replaces what is up at once). From any thread; the picture is drawn by the first
     * frame after. False, with nothing changed, if its feed could not be made (which is logged); and for null, which
     * shows nothing, as {@link #clear} does.
     */
    public synchronized boolean show(Picture p, int direction) {
        if (p == null) {
            clear();
            return false;
        }
        // Made before anything moves, so a picture the device will not make leaves what is up where it is.
        Textures.Held held = textures.hold(p);
        if (held == null) {
            return false;
        }
        // Whatever was moving stops where it is: the picture fading out is finished with, and the one in front
        // starts going out from wherever it has got to.
        transition.incrementAndGet();
        back.clear();
        Layer outgoing = front;
        front = back;
        back = outgoing;
        // Keep the incoming layer above the outgoing one: the newest picture is drawn last.
        stage.append(front.frame);
        Layer incoming = front;
        incoming.load(p, held);
        fit();
        int dir = Integer.signum(direction);
        if (outgoing.picture == null || dir == 0) {
            incoming.place(1f, 0f);
            outgoing.clear();
        } else {
            slide(incoming, outgoing, dir);
        }
        onPlayback.run();
        return true;
    }

    /** Show nothing: stop every animation and let go of every picture, so the cache may give them back. */
    public synchronized void clear() {
        transition.incrementAndGet();
        front.clear();
        back.clear();
        onPlayback.run();
    }

    /**
     * How the picture in front plays, if it is the first frame of a file that does ({@link Picture#plays}): play, pause,
     * seek, step and loop. Null for a still. A picture that plays starts
     * playing as soon as it is shown, round and round.
     */
    public synchronized Player playback() {
        return front.player;
    }

    /**
     * How loud pictures that play are heard, from 0 to 1 (the default): the one playing now, and every one shown after
     * it, so a viewer stepping from one video to the next keeps the level it was given.
     */
    public void volume(float volume) {
        this.volume = Math.max(0f, Math.min(1f, volume));
        synchronized (this) {
            front.sound();
            back.sound();
        }
    }

    public float volume() {
        return volume;
    }

    /** Silence pictures that play, or let them be heard at the {@link #volume}: now, and every one shown after. */
    public void muted(boolean muted) {
        this.muted = muted;
        synchronized (this) {
            front.sound();
            back.sound();
        }
    }

    public boolean muted() {
        return muted;
    }

    /**
     * Dynamic range compression on pictures that play, one knob from 0 (the default) to 1: the one playing now, and
     * every one shown after it, as the {@link #volume} is. See {@link Player#compression}.
     */
    public void compression(float amount) {
        this.compression = amount > 0f ? Math.min(1f, amount) : 0f;     // NaN is none
        synchronized (this) {
            front.sound();
            back.sound();
        }
    }

    public float compression() {
        return compression;
    }

    /**
     * Run {@code r} whenever {@link #playback} changes or moves: a picture that plays has come or gone, or its frame,
     * its clock's state or its loop has changed. On the timeline, the GUI thread or a decode thread; keep it cheap.
     */
    public void onPlayback(Runnable r) {
        onPlayback = r == null ? () -> { } : r;
    }

    /**
     * Leave the backdrop to whatever is behind the view: the frames are bare, so a transparent pixel shows the window
     * itself, and {@link #backdrop} is only remembered. For a viewer that paints its backdrop across the whole window, so a
     * checkerboard runs on unbroken past the picture's edge.
     */
    public synchronized ImageView bare() {
        bare = true;
        front.paint();
        back.paint();
        return this;
    }

    public Backdrop backdrop() {
        return backdrop;
    }

    /** Change what shows through a transparent pixel. Takes effect at once, picture or no picture. */
    /**
     * Scale the picture with {@code f} as it is drawn from its texture, every frame, moving or not: on the GPU, so
     * the filters with a loop of taps cost a loop of taps. {@link ImageFilter#BILINEAR} by default. A {@link #detail}
     * is made at the size it is shown and is drawn as it is.
     */
    public synchronized void filter(ImageFilter f) {
        filter = f == null ? ImageFilter.BILINEAR : f;
        for (Layer l : List.of(front, back)) {
            if (l.picture != null && l.textureW > 0) {
                l.plate.imageFilter(filter, l.textureW, l.textureH);
            }
            Feed fd = l.playing;
            if (fd != null) {
                l.moving.imageFilter(filter, fd.width(), fd.height());
            }
        }
    }

    public synchronized ImageFilter filter() {
        return filter;
    }

    public void backdrop(Backdrop b) {
        backdrop = b == null ? Backdrop.DARK : b;
        synchronized (this) {
            front.checkered = -1;
            back.checkered = -1;
            front.paint();
            back.paint();
        }
        fit();
    }

    /**
     * Put the picture in front at {@code pose}: larger or smaller than it fits, off centre, turned. Cheap enough to
     * call every frame. A newly {@linkplain #show shown} picture starts at {@link Pose#REST}, and the one it replaces
     * goes out at whatever pose it had. The view keeps no limits of its own: where a picture may go is the caller's.
     */
    public synchronized void pose(Pose pose) {
        front.pose = pose == null ? Pose.REST : pose;
        front.draw();
    }

    /**
     * Draw the part of {@code of} from {@code (u0, v0)} to {@code (u1, v1)}, in fractions of its width and height, from
     * {@code part} instead: the same pixels made sharper, at the size they are shown ({@code Original.detail}). It lies
     * over the picture in the picture's own frame, so it moves, scales, turns and mirrors with it, and goes with it;
     * its fractions are of the picture as it is, not mirrored. It replaces
     * the part shown before, and is dropped if {@code of} is no longer the picture in front.
     * It is shown only while the picture is at {@code zoom}, the {@link Pose#zoom} it was made for: zoomed any other
     * way it is no sharper than the picture under it, so the picture is shown plain until the next part comes. False
     * if it will not be shown, or its feed could not be made.
     */
    public synchronized boolean detail(Picture of, Picture part, float zoom, float u0, float v0, float u1, float v1) {
        Layer layer = front;
        // A drawing is drawn, sharp at every zoom already: a part of its poster would only cover it.
        if (of == null || part == null || layer.picture != of || layer.native_()) {
            return false;
        }
        return layer.sharpen(part, zoom, u0, v0, u1, v1);
    }

    /** The pose of the picture in front. */
    public synchronized Pose pose() {
        return front.pose;
    }

    /** The stage and the size the picture in front fits at, or null with no picture or no stage yet. */
    public synchronized Fitted fitted() {
        Picture p = front.picture;
        NodeLayout box = stageBox;
        if (p == null || !box.present()) {
            return null;
        }
        float cw = box.content().w();
        float ch = box.content().h();
        if (cw <= 0f || ch <= 0f) {
            return null;
        }
        float[] f = fraction(p, cw, ch);
        return new Fitted(cw, ch, f[0] * cw, f[1] * ch);
    }

    /** Run {@code r} whenever the stage changes size, once the layers have been fitted to it; on a layout thread. */
    public void onFit(Runnable r) {
        onFit = r == null ? () -> { } : r;
    }

    /**
     * The incoming picture is thrown in across the whole stage from its side as the outgoing one is flung out the other
     * way, from where each is now, each leaning the way it travels and straightening as it lands.
     */
    private void slide(Layer incoming, Layer outgoing, int dir) {
        int t = transition.incrementAndGet();
        float fromAlpha = outgoing.alpha;
        float fromDx = outgoing.dx;
        NodeLayout box = stageBox;
        float em = emPx;
        float span = box.present() && box.content().w() > 0f ? box.content().w() / em : SLIDE_EM;
        incoming.place(0f, dir * span, dir * THROW_DEG);
        krono.ramp(Dur.ms(STEP_MS), Ease.LINEAR, p -> {
            if (transition.get() != t) {
                return;
            }
            float q = (float) p;
            float in = dir * span * (1f - Ease.OUT_QUART.at(q));
            float out = fromDx + (-dir * span - fromDx) * Ease.OUT_CUBIC.at(q);
            // The new one is solid almost at once, so it is seen flying; the old one keeps most of itself till it
            // is nearly off.
            incoming.place(Math.min(1f, 4f * q), in, THROW_DEG * in / span);
            outgoing.place(fromAlpha * (1f - q * q), out, THROW_DEG * out / span);
        }, () -> {
            synchronized (this) {
                if (transition.get() == t) {
                    outgoing.clear();
                }
            }
        });
    }

    /** Size and place each layer's frame on the stage: whole, at its picture's aspect, centred. */
    private synchronized void fit() {
        front.fit();
        back.fit();
    }

    /** The colour a backdrop shows; for the checkerboard, its light squares. A swatch of it uses the same. */
    public static Color color(Theme theme, Backdrop b) {
        return switch (b) {
            case DARK -> theme.color(Role.WELL);
            case LIGHT -> Color.rgb(0xF4F4F4);
            case CHECKER -> CHECK_LIGHT;
            case MAGENTA -> Color.rgb(0xFF00FF);
            case GREEN -> Color.rgb(0x00FF00);
        };
    }

    /** The dark squares of a {@code w x h} checkerboard; the light ones are the frame's background. */
    public static Sketch checks(int w, int h) {
        return checks(w, h, CHECK_PX);
    }

    /** The same with squares of {@code side} px: a swatch of the checkerboard wants smaller ones. */
    public static Sketch checks(int w, int h, int side) {
        Sketch s = new Sketch().tag("checker");
        for (int y = 0, row = 0; y < h; y += side, row++) {
            for (int x = (row & 1) * side; x < w; x += 2 * side) {
                s.fill(x, y, Math.min(side, w - x), Math.min(side, h - y), CHECK_DARK);
            }
        }
        return s;
    }

    /**
     * The size a picture is shown at in a {@code cw x ch} box, as a fraction of each side: whole and centred, and no
     * larger than its own pixels unless it {@linkplain Picture#enlarges enlarges}.
     */
    static float[] fraction(Picture p, float cw, float ch) {
        float w = Math.max(1, p.sourceWidth());
        float h = Math.max(1, p.sourceHeight());
        float scale = Math.min(cw / w, ch / h);
        if (!p.enlarges()) {
            scale = Math.min(scale, 1f);
        }
        return new float[] {w * scale / cw, h * scale / ch};
    }

    /**
     * One picture on the stage: a frame floating where {@link #fit} puts it, its backdrop, and a plate showing the
     * picture. Its fields are guarded by the view.
     */
    private final class Layer {

        final Node frame;
        final Node plate;
        /** What the plate shows from the cache, held while the plate may draw it. */
        final Textures.Plate pictures;
        /** Bumped by every load and clear, so a stale animation step is dropped. */
        private final AtomicInteger generation = new AtomicInteger();
        volatile Picture picture;
        private Scheduled animation;
        /** How the picture plays, if it is the poster of a file that does; null otherwise. */
        Player player;
        /**
         * The feed the player makes the frames in, which {@link #moving} shows over the poster; null when nothing plays.
         * Read by the view's asked half on the GUI thread, so volatile: it reads no lock.
         */
        volatile Feed playing;
        /** The frames of a picture that plays, over the plate, which shows its poster until the first frame is due. */
        final Node moving;
        /** The size of the picture on the plate, which the filter is told: its sheet. */
        int textureW;
        int textureH;
        long checkered = -1;
        /** Where the transition has it: opacity, offset across in root em, and lean in degrees clockwise. */
        volatile float alpha = 1f;
        volatile float dx;
        volatile float tilt;
        /** Where the picture is beyond fitting; {@link Pose#REST} from every load. */
        Pose pose = Pose.REST;
        /** A part of the picture drawn sharper over the plate ({@link #detail}), and its feed, which this layer owns. */
        final Node detail;
        final Textures.Plate sharp;
        /** The zoom the part was made for: at any other it is no sharper than the plate, and is hidden. */
        float sharpZoom = 1f;
        /** Where the part lies, in fractions of the picture as it is, not mirrored. */
        private float sharpU0;
        private float sharpV0;
        private float sharpU1;
        private float sharpV1;
        /** The part of the picture the plate shows, as the picture is: a sheet's cell, or the whole. */
        private ImageRegion plateRegion = ImageRegion.WHOLE;
        /** The mirror the plate and the part were last drawn with. */
        private boolean drawnX;
        private boolean drawnY;

        Layer() {
            Length corner = Length.rem(0.3f);
            this.plate = gui.box().width(Length.FILL).height(Length.FILL).corner(corner);
            // Its corners are the plate's: where the part reaches the picture's corners they match, and its other
            // edges lie past the stage, where nothing is seen.
            this.detail = gui.box().size(Length.ZERO, Length.ZERO).corner(corner).floatAt(Length.ZERO, Length.ZERO)
                    .hitInert(true).visible(false);
            this.moving = gui.box().size(Length.percent(100f), Length.percent(100f)).corner(corner)
                    .floatAt(Length.ZERO, Length.ZERO).hitInert(true).visible(false);
            this.frame = gui.column().size(Length.ZERO, Length.ZERO).corner(corner).scroll(false, false)
                    .floatAt(Length.ZERO, Length.ZERO).hitInert(true).visible(false).children(plate, moving, detail);
            this.pictures = textures.plate(plate);
            this.sharp = textures.plate(detail);
        }

        /**
         * Make this the layer for {@code p}, whose feed {@code held} holds: show it, and step it if it is animated. The
         * poster of a file that plays is shown until the file's first frame comes, and then the frames as they fall due.
         */
        void load(Picture p, Textures.Held held) {
            clear();
            picture = p;
            pose = Pose.REST;
            place(0f, 0f);
            textureW = p.sheetWidth();
            textureH = p.sheetHeight();
            plate.imageFilter(filter, textureW, textureH);
            ImageRegion first = p.animated() ? ImageRegion.cell(0, p.columns(), p.rows()) : ImageRegion.WHOLE;
            plateRegion = first;
            drawnX = false;
            drawnY = false;
            if (native_()) {
                // The drawing itself, its poster held for a mirrored pose, never on the node under it.
                plate.sdg(p.drawing());
                pictures.keep(held, first);
            } else {
                pictures.show(held, first);
            }
            frame.visible(true);
            int g = generation.get();
            if (p.plays()) {
                // The frames go into a feed of their own, shown over the poster by the view's asked half once the first
                // is due (ImageView.draw): the player makes them on its own thread, and nothing here paces them.
                Feed f = Player.feed(Seams.of(gui).feeds(), p.frameWidth(), p.frameHeight());
                moving.image(f).imageFilter(filter, f.width(), f.height()).visible(true);
                player = Player.play(f, p.motion(), () -> onPlayback.run());
                playing = f;
                player.hold(!focused);
                sound();
                return;
            }
            if (!p.animated()) {
                return;
            }
            // Every frame is in the one feed: a step is another cell of it, which lands nothing and uploads nothing.
            animation = krono.spork("image-animation", () -> {
                int i = 0;
                while (generation.get() == g) {
                    int d = p.delays()[i];
                    Time.advance(Dur.ms(d < FLOOR_MS ? DEGENERATE_MS : d));
                    i = (i + 1) % p.count();
                    synchronized (ImageView.this) {
                        if (generation.get() != g) {
                            return;
                        }
                        plate(ImageRegion.cell(i, p.columns(), p.rows()));
                    }
                }
            });
        }

        /**
         * Put {@code region} of the picture on the plate, mirrored as the pose has it; or, for an SDG drawing, the
         * drawing itself, drawn natively and sharp at any zoom, its poster kept for a mirrored pose, which a drawing's
         * layers cannot be read for.
         */
        void plate(ImageRegion region) {
            plateRegion = region;
            drawnX = pose.mirrorX();
            drawnY = pose.mirrorY();
            if (native_()) {
                plate.image((Feed) null).sdg(picture.drawing());
                return;
            }
            plate.sdg(null);
            pictures.region(mirrored(region));
        }

        /** Whether the plate shows the picture's drawing itself: it is one, and the pose mirrors it neither way. */
        boolean native_() {
            Picture p = picture;
            return p != null && p.drawing() != null && !pose.mirrorX() && !pose.mirrorY();
        }

        /** {@code r} read the other way along each axis the pose mirrors. */
        ImageRegion mirrored(ImageRegion r) {
            Pose at = pose;
            if (!at.mirrorX() && !at.mirrorY()) {
                return r;
            }
            return new ImageRegion(at.mirrorX() ? r.u1() : r.u0(), at.mirrorY() ? r.v1() : r.v0(),
                    at.mirrorX() ? r.u0() : r.u1(), at.mirrorY() ? r.v0() : r.v1());
        }

        /** Give the picture's playing the view's volume, mute and compression. */
        void sound() {
            if (player != null) {
                player.volume(volume);
                player.muted(muted);
                player.compression(compression);
            }
        }

        /** Hold the picture's playing, or let it go: for a window that is not focused. */
        void hold(boolean hold) {
            if (player != null) {
                player.hold(hold);
            }
        }

        void place(float alpha, float dx) {
            place(alpha, dx, 0f);
        }

        void place(float alpha, float dx, float tilt) {
            this.alpha = alpha;
            this.dx = dx;
            this.tilt = tilt;
            draw();
        }

        /**
         * Show nothing: stop the animation and let go of the picture. The frame is hidden first, so the plate and the
         * part are never drawn fading out; the plates hold what they showed until their next picture all the same.
         */
        void clear() {
            generation.incrementAndGet();
            if (animation != null) {
                animation.cancel();
                animation = null;
            }
            if (player != null) {
                player.close();
                player = null;
            }
            frame.visible(false);
            Feed f = playing;
            if (f != null) {
                // No node names it from here, and its owner closes it: each renderer lets its texture go once no
                // frame in flight samples it.
                playing = null;
                moving.image((Feed) null).visible(false);
                f.close();
            }
            textureW = 0;
            textureH = 0;
            if (picture != null) {
                picture = null;
                plateRegion = ImageRegion.WHOLE;
                plate.sdg(null);
                pictures.clear();
            }
            unsharpen();
            place(1f, 0f);
        }

        /**
         * Lay {@code part} over the part of the picture from {@code (u0, v0)} to {@code (u1, v1)}, in place of the one
         * there, which goes once the node can no longer draw it. False, with nothing changed, if its feed could not be
         * made.
         */
        boolean sharpen(Picture part, float zoom, float u0, float v0, float u1, float v1) {
            Textures.Held held = textures.own(part);
            if (held == null) {
                return false;
            }
            sharpZoom = zoom;
            sharpU0 = u0;
            sharpV0 = v0;
            sharpU1 = u1;
            sharpV1 = v1;
            // Where it lies before what it shows, so the new part is never drawn where the old one lay.
            placeDetail();
            sharp.show(held, mirrored(ImageRegion.WHOLE));
            detail.visible(sharp());
            return true;
        }

        /** Take the part away. */
        void unsharpen() {
            detail.visible(false);
            sharp.clear();
        }

        /** Lay the part where it lies on the picture as the pose mirrors it, and read it the same way. */
        void placeDetail() {
            Pose at = pose;
            float u0 = at.mirrorX() ? 1f - sharpU1 : sharpU0;
            float v0 = at.mirrorY() ? 1f - sharpV1 : sharpV0;
            detail.floatAt(Length.percent(100f * u0), Length.percent(100f * v0))
                    .size(Length.percent(100f * (sharpU1 - sharpU0)), Length.percent(100f * (sharpV1 - sharpV0)));
            sharp.region(mirrored(ImageRegion.WHOLE));
        }

        /** Whether the part is shown: there is one, and the picture is at the zoom it was made for. */
        boolean sharp() {
            return sharp.feed() != null && Math.abs(pose.zoom() - sharpZoom) <= 1e-3f * sharpZoom;
        }

        void paint() {
            if (bare) {
                frame.background(Color.TRANSPARENT).picture(null);
                return;
            }
            frame.background(color(gui.theme(), backdrop));
            if (backdrop != Backdrop.CHECKER) {
                frame.picture(null);
            }
        }

        /**
         * Size the frame to the stage at its pose, place it, and turn it; redraw the checks if the size changed. In
         * percent of the stage, so a resize keeps the picture where it was relative to the stage.
         */
        void fit() {
            Picture p = picture;
            NodeLayout box = stageBox;
            if (p == null || !box.present()) {
                return;
            }
            float cw = box.content().w();
            float ch = box.content().h();
            if (cw <= 0f || ch <= 0f) {
                return;
            }
            float[] f = fraction(p, cw, ch);
            frame.size(Length.percent(100f * f[0]), Length.percent(100f * f[1]))
                    .floatAt(Length.percent(50f * (1f - f[0])), Length.percent(50f * (1f - f[1])));
            if (!bare && backdrop == Backdrop.CHECKER) {
                int w = Math.round(f[0] * cw);
                int h = Math.round(f[1] * ch);
                long size = (long) w << 32 | h;
                if (size != checkered) {
                    checkered = size;
                    frame.picture(checks(w, h).picture());
                }
            }
        }

        /**
         * Draw the frame where its pose and the transition put it: moved, scaled and turned about its centre, all
         * visual transforms, so a pose changed every frame lays nothing out. A mirror changed since the last draw
         * reads the plate and the part the other way.
         */
        void draw() {
            Pose at = pose;
            float em = emPx;
            frame.opacity(alpha).translate(dx + at.x() / em, at.y() / em).scale(at.zoom())
                    .rotate(at.degrees() + tilt);
            if (at.mirrorX() != drawnX || at.mirrorY() != drawnY) {
                drawnX = at.mirrorX();
                drawnY = at.mirrorY();
                if (picture != null) {
                    plate(plateRegion);   // a drawing goes to its poster mirrored, and back unmirrored
                }
                if (sharp.feed() != null) {
                    placeDetail();
                }
            }
            detail.visible(sharp());
        }
    }
}
