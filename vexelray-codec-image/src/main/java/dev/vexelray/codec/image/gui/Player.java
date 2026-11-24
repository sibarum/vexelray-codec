package dev.vexelray.codec.image.gui;

import dev.vexelray.codec.image.Motion;
import dev.vexelray.gui.core.Feed;
import dev.vexelray.vulkan.present.MipChain;

/**
 * A picture that plays, made into a {@link Feed}: the producer half of vexelray-gui's frame contract
 * (docs/plans/frame-contract.md, step 5). It owns what plays (the {@link dev.vexelray.codec.image.Playable} its
 * {@link Motion} opens: a {@code Movie} for an animated GIF, WebP or APNG, a video's frames for a video) and writes the
 * frames into the feed ahead of when they are due, each stamped with its time, and says the feed's time as it goes
 * ({@link Feed#time}). Whoever shows the feed asks it which frame is due ({@link Feed#due(dev.vexelray.gui.core.Frame)})
 * in its asked half, and when the next one will be; it holds no clock, and nothing of this runs on the GUI thread.
 *
 * <p><b>It plays in a process of its own.</b> The decoder, the pacing, the sound and the sound's clock run in a decoder
 * worker started for this player (vexelray-codec-process; Rasterware's FN-47), so a decoder that crashes ends that
 * process and not the application. This object is the application's end: the feed stays here, with every transform
 * applied to what it shows, and the worker writes the frames into the feed's own memory, shared, with no copy added.
 * When the worker dies, another plays on from where it was; if that one dies too, near the same place, the video stops
 * and {@link #failure} says why. A player made for a test ({@link #forTest}) runs the same engine in this process.
 *
 * <p><b>Its stamps are the feed's time, in nanoseconds,</b> and only ever increase: round a loop the next pass is
 * stamped after the last, and a seek starts after everything handed over before it, whose frames it makes
 * {@linkplain Feed#stale stale}. So the frame due is always the latest stamped at or before the feed's time, and a frame
 * made for where it was is never shown after a seek. A pass always starts on a whole number of passes, a seek's too, so
 * a stamp is so many passes and a time into one: {@link #positionOf} reads where in the file the feed's time is from
 * the time alone, which is all an asked half drawing a seek bar has.
 *
 * <p><b>A late frame is dropped from a video, and waited for in an animated image</b>
 * ({@link dev.vexelray.codec.image.Playable#drops}). Waited for, the feed's time is held until it is made, so a machine
 * too slow for an animation plays it slower; dropped, the newest frame made by the feed's time is shown, late if it must
 * be, and the decoder is sent ahead rather than left chasing the frame due now.
 *
 * <p><b>With a clock of its own</b> ({@link dev.vexelray.codec.image.Playable#clock}, a video's sound) the time is the
 * clock's: it starts with the first frame, stops with every pause and hold, goes wherever a seek or a loop goes, and the
 * feed is re-timed from it whenever the two have drifted apart, so the pictures follow what is heard.
 *
 * <p><b>Begun from a feed already showing the first frame.</b> The feed is made where the picture was first decoded,
 * a job's, by {@link #feed}: its first frame handed over at stamp 0, so it is a picture before anything plays. A
 * {@code Player} made on it plays from there, round and round until {@link #loop} is turned off. Every method may be
 * called from any thread, and none waits for the decoder. {@link #close} stops it; the feed is its owner's to close.
 */
public final class Player implements AutoCloseable {

    /** A feed of three slots: one shown, one landing, one being written. */
    public static final int SLOTS = 3;
    /**
     * A device feed of four: one shown, one waiting out the frames on the GPU that showed it, one landing, one being
     * written. A device feed's slot comes free a loop iteration after it is replaced, not at once.
     */
    public static final int DEVICE_SLOTS = 4;

    private static final long MS = 1_000_000L;

    /** Whether a video played from now on may be decoded by the GPU ({@link #gpuDecoding(boolean)}). */
    private static volatile boolean gpuDecoding = true;

    /**
     * Whether a video {@linkplain #play played} from now on may be decoded by the GPU it is shown on, through Vulkan
     * Video, where that GPU decodes its codec (H.264, HEVC, AV1, VP9) and can hand its frames over where they are:
     * true, the default. False is "decode on the CPU only": every video opened after it is decoded on the CPU, as any
     * is that the GPU cannot take. A video playing already goes on as it began; the next opened follows the choice. An
     * application's preference, so it may change at any time, from any thread.
     *
     * <p>Either way the frames are the same to whoever shows them, and a video the GPU cannot decode, or stops decoding
     * partway, goes on on the CPU from the frame it was at, with the reason in the log once and no failure said.
     */
    public static void gpuDecoding(boolean allowed) {
        gpuDecoding = allowed;
    }

    /** Whether a video played from now on may be decoded by the GPU: {@link #gpuDecoding(boolean)}'s last word. */
    public static boolean gpuDecoding() {
        return gpuDecoding;
    }

    private final Feed feed;
    private final Motion motion;
    /** The engine, in this process: a test's player. Null for one that plays in a worker. */
    private final Playing local;
    /** The worker's playback, for every other player. */
    private final Playback remote;

    private Player(Feed feed, Motion motion, Playing local, Playback remote) {
        if (feed.slots() < 2) {
            throw new IllegalArgumentException("a picture that plays needs a feed of " + SLOTS + " slots: " + feed);
        }
        this.feed = feed;
        this.motion = motion;
        this.local = local;
        this.remote = remote;
    }

    /**
     * Play {@code motion}'s frames into {@code feed}, now: a feed {@link #feed} made, showing the first frame already, or
     * an empty one, which shows nothing until the first frame is made. Opens the file in its decoder worker
     * ({@link Motion#open}, so a motion's own {@code Source} says what plays), so this returns at once.
     */
    public static Player play(Feed feed, Motion motion) {
        return play(feed, motion, null);
    }

    /**
     * {@link #play(Feed, Motion)}, running {@code changed} whenever what a transport bar shows has changed: the frame
     * handed over, playing or not, the loop, the volume, the end, a failure. On a thread of the player's, outside its
     * lock; keep it cheap. For a widget, which tells its own tree; an application hears its widget by message.
     */
    public static Player play(Feed feed, Motion motion, Runnable changed) {
        Playback p = new Playback(feed, motion, changed);
        Player player = new Player(feed, motion, null, p);
        p.start();
        return player;
    }

    /** A player on a test's clock and frames, in this process, its thread not started: {@link #run} is the test's. */
    static Player forTest(Feed feed, Motion motion, Playing.Nanos nanos, Playing.Opener opener) {
        return new Player(feed, motion, new Playing(Producer.of(feed), motion, nanos, opener, null, false), null);
    }

    /**
     * An empty feed for a picture that plays, of {@link #SLOTS} slots of {@code width x height}, nothing handed over: a
     * player makes its first frame too. Cheap to make anywhere, a slot's memory being made when it is first written.
     */
    public static Feed feed(int width, int height) {
        return Feed.of(width, height, SLOTS, true);
    }

    /**
     * An empty feed for a picture that plays, on the device {@code feeds} makes feeds on: {@link #DEVICE_SLOTS} slots of
     * {@code width x height}, each written as level 0 into staging and landed by the frame that shows it, its mips made
     * on the GPU (vexelray-gui's docs/plans/device-feed.md). With {@code feeds} null, a tree no window has shown, the
     * device-free {@link #feed(int, int)}.
     */
    public static Feed feed(dev.vexelray.gui.core.Feeds feeds, int width, int height) {
        return feeds == null ? feed(width, height) : feeds.picture(width, height, DEVICE_SLOTS);
    }

    /**
     * The feed a picture that plays is shown through: {@link #SLOTS} slots of {@code width x height} pictures, its first
     * frame's {@code pixels} (RGBA8) handed over at stamp 0 with their mip chain. Made where the first frame was decoded
     * (a job), it is shown as that frame until a {@code Player} plays the rest into it.
     */
    public static Feed feed(int width, int height, byte[] pixels) {
        Feed f = Feed.of(width, height, SLOTS, true);
        f.write(MipChain.of(pixels, width, height), 0L);
        return f;
    }

    // ------------------------------------------------------------------ the transport, any thread

    /** Play from where it is; from the start, if it stopped at the end. */
    public void play() {
        if (local != null) {
            local.play();
        } else {
            remote.play();
        }
    }

    /** Stop where it is, the frame showing staying up. */
    public void pause() {
        if (local != null) {
            local.pause();
        } else {
            remote.pause();
        }
    }

    /** {@link #play} if paused, else {@link #pause}. */
    public void toggle() {
        if (local != null) {
            local.toggle();
        } else {
            remote.toggle();
        }
    }

    /**
     * Pause without being paused, for a window that is not focused: the time stops, and runs on when let go if it was
     * running. Nothing is made meanwhile, and nothing is forgotten.
     */
    public void hold(boolean hold) {
        if (local != null) {
            local.hold(hold);
        } else {
            remote.hold(hold);
        }
    }

    /** Go to {@code ms} into a pass. Paused, the frame there is shown and it stays there. */
    public void seek(long ms) {
        if (local != null) {
            local.seek(ms);
        } else {
            remote.seek(ms);
        }
    }

    /**
     * Pause, and show the frame {@code frames} on from the one due now: back for a negative count. Round from the last
     * frame to the first and back when looping. Nothing, until the file is open.
     */
    public void step(int frames) {
        if (local != null) {
            local.step(frames);
        } else {
            remote.step(frames);
        }
    }

    /** Start again from the beginning whenever the end is reached: on by default. */
    public void loop(boolean on) {
        if (local != null) {
            local.loop(on);
        } else {
            remote.loop(on);
        }
    }

    /** How loud its sound is heard, from 0 to 1 (as the file has it, the default); kept for a picture with none. */
    public void volume(float volume) {
        if (local != null) {
            local.volume(volume);
        } else {
            remote.volume(volume);
        }
    }

    /** Silence its sound, or let it be heard at its {@link #volume}. The time is kept either way. */
    public void muted(boolean muted) {
        if (local != null) {
            local.muted(muted);
        } else {
            remote.muted(muted);
        }
    }

    /** Dynamic range compression on its sound, from 0 (none, the default) to 1 (Playback's knob). */
    public void compression(float amount) {
        if (local != null) {
            local.compression(amount);
        } else {
            remote.compression(amount);
        }
    }

    // ------------------------------------------------------------------ what a transport bar reads, any thread

    /** Whether its time runs: asked to play, not held, not ended, and not closed. */
    public boolean playing() {
        return local != null ? local.playing() : remote.playing();
    }

    /** Whether it has been asked to play, held or not: what a play button shows. */
    public boolean wanted() {
        return local != null ? local.wanted() : remote.wanted();
    }

    /** Whether it stopped at the end, not looping. */
    public boolean ended() {
        return local != null ? local.ended() : remote.ended();
    }

    public boolean loop() {
        return local != null ? local.loop() : remote.loop();
    }

    /** How far into a pass the feed's time is, in ms. */
    public long position() {
        return local != null ? local.position() : remote.position();
    }

    /** One pass, in ms: the file's once open, what the motion said until then. */
    public long duration() {
        return local != null ? local.duration() : remote.duration();
    }

    /** Whether there is sound to hear: a video with sound, once its file is open. */
    public boolean sounds() {
        return local != null ? local.sounds() : remote.sounds();
    }

    /** Why it will not play, or stopped playing, or null: the frame on screen stays. */
    public String failure() {
        return local != null ? local.failure() : remote.failure();
    }

    /** Whether it is held ({@link #hold}). */
    public boolean held() {
        return local != null ? local.held() : remote.held();
    }

    /** How many frames: the file's once open, what the motion said until then; at least one. */
    public int count() {
        return local != null ? local.count() : remote.count();
    }

    /** The frame due at the feed's time, from 0; 0 until the file is open. */
    public int frame() {
        return local != null ? local.frame() : remote.frame();
    }

    /**
     * Where in a pass the frame on screen is, in ms, as the renderer last chose it ({@link Feed#shown}), or -1 before
     * any is shown: what a meter of the frames that reached the screen counts. Read from the GUI thread's last choice,
     * so from another thread it may be a frame behind.
     */
    public long shown() {
        int slot = feed.shown();
        if (slot < 0) {
            return -1;
        }
        return millisOf(feed.stamp(slot));
    }

    /**
     * How far through a pass of {@code passMillis} the feed's time is at {@code frame}'s moment, from 0 to 1: a seek
     * bar's place, for an asked half, which holds the feed and the length and nothing of the player. Exact because a
     * pass always starts on a whole number of passes. 0 before the feed has a time. Static and allocating nothing.
     */
    public static float positionOf(Feed feed, dev.vexelray.gui.core.Frame frame, long passMillis) {
        long now = feed.now(frame.monoNanos());
        if (now >= Long.MAX_VALUE / 2 || passMillis <= 0) {
            return 0f;
        }
        long pass = passMillis * MS;
        return (float) Math.floorMod(now, pass) / pass;
    }

    /**
     * Where in a pass a frame stamped {@code stamp} is, in ms: what an asked half that chose a slot ({@link Feed#due})
     * says it showed. -1 for a negative stamp, which no frame has.
     */
    public long millisOf(long stamp) {
        return local != null ? local.millisOf(stamp) : remote.millisOf(stamp);
    }

    /** When frame {@code i} starts, in ms into a pass; 0 until the file is open. */
    public long startOf(int i) {
        return local != null ? local.startOf(i) : remote.startOf(i);
    }

    /**
     * Copy what its sound last gave the speaker into {@code stereo}, oldest first, left and right in turn, for a meter:
     * the sample frames copied. None when there is no sound to hear.
     */
    public int heard(float[] stereo) {
        return local != null ? local.heard(stereo) : remote.heard(stereo);
    }

    public Feed feed() {
        return feed;
    }

    public Motion motion() {
        return motion;
    }

    /**
     * Stop for good: the decoder, its file and its sound, and the worker they ran in. The feed stays its owner's,
     * showing the frame it showed.
     */
    @Override
    public void close() {
        if (local != null) {
            local.close();
        } else {
            remote.close();
        }
    }

    // ------------------------------------------------------------------ a test's player, stepped by hand

    /** Open the file, then make frames until closed: the test's player's thread, run by the test. */
    void run() {
        local.run();
    }

    /** One look, as {@link Playing#once}. */
    long once() {
        return local.once();
    }

    /** Open the file, as {@link Playing#open}. */
    boolean open() {
        return local.open();
    }

    /** Let go of the decoder and its file, as {@link Playing#shut}. */
    void shut() {
        local.shut();
    }

    @Override
    public String toString() {
        return local != null ? local.toString() : remote.toString();
    }
}
