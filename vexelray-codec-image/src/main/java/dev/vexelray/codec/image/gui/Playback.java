package dev.vexelray.codec.image.gui;

import dev.vexelray.codec.image.Motion;
import dev.vexelray.codec.process.Handlers;
import dev.vexelray.codec.process.Worker;
import dev.vexelray.codec.process.WorkerUnavailable;
import dev.vexelray.gui.core.Feed;
import dev.vexelray.os.Section;
import sibarum.probe.Log;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;

/**
 * The application's end of a playback in the decoder worker (Rasterware's FN-47, 3, 5 to 8): what a {@link Player} is
 * made of when an application plays something. The worker owns everything native (the decoder, the pacing, the sound
 * and its clock); this keeps the feed, and is the feed's producer on the worker's behalf.
 *
 * <p><b>The feed's producer, here.</b> Every call the worker's {@link Playing} makes on its feed arrives as a message,
 * on the channel's one reader thread, which makes it on the feed: so the feed still has one producer thread, and its
 * contract does not change. A new chunk lent is a new section, handed to the worker. Nothing the worker says is
 * trusted: a slot it did not take, a plane outside its chunk, a copy of the wrong size, and it is ended as a dead one is,
 * never a copy recorded (7).
 *
 * <p><b>Readouts without asking.</b> The worker says what a transport bar shows whenever it changes ({@code changed}
 * fires then), numbered by the command it follows; what the transport was told and the worker has not yet answered is
 * read as told. The position is read from the feed's own time, as before, so it moves between messages; what its
 * sound was heard as is read from a ring the worker fills.
 *
 * <p><b>When its worker dies</b> (8), the slots it took are given back, its tokens let go, and a new worker plays on
 * from where it was, its stamps after the last one handed over. If that one dies too, within a few seconds of the same
 * place, the video stays stopped, saying why ({@link Player#failure}), rather than looping through crashes.
 */
final class Playback {

    private static final Log LOG = Log.of("codec.image");
    /** Two deaths this close together, at about the same place, are a crash loop. */
    static final long CRASH_LOOP_NANOS = 5_000_000_000L;
    static final long CRASH_LOOP_MS = 3_000;
    /** The meter's ring: a quarter of a second of stereo at 48 kHz. */
    private static final int HEARD_FRAMES = 12_000;
    private static final long MS = 1_000_000L;
    /** The longest a closed playback's worker is given to shut before it is ended. */
    private static final long SHUT_NANOS = 5_000_000_000L;

    private final Feed feed;
    private final Motion motion;
    private final Runnable changed;
    private final Section heard;

    private final Object lock = new Object();
    // Guarded by lock: the transport as told, and what the worker last said.
    private boolean wanted = true;
    private boolean held;
    private boolean loop = true;
    private float volume = 1f;
    private boolean muted;
    private float compression;
    private boolean ended;
    private boolean closed;
    private long seq;
    private long seekTo = -1;
    private Playing.Readout readout;
    private int[] starts;
    private String failure;
    private Worker worker;
    private long lastDeathAt;
    private boolean diedBefore;
    private long lastDeathPosition;

    // The channel reader's alone: the producer's state, here.
    private final BitSet taken = new BitSet();
    private long lastStamp = -1;

    /** Whether the application allowed decoding on the GPU when this video was opened ({@link Player#gpuDecoding}). */
    private final boolean gpu;
    /** How many workers this playback has started. */
    private int workers;
    /**
     * Added to the current worker's keys for its decoder's images, so each worker's are its own in the feed: a worker
     * started after one died names its images from 0 again, and those of the one before are forgotten.
     */
    private volatile long imageBase;
    /** A worker's key for an image is below this. */
    private static final long IMAGE_KEYS = 1L << 40;

    Playback(Feed feed, Motion motion, Runnable changed) {
        this.feed = feed;
        this.motion = motion;
        this.gpu = Player.gpuDecoding();
        this.changed = changed == null ? () -> { } : changed;
        this.heard = Section.supported() ? Section.create(PlayerOps.RING_SAMPLES + (long) HEARD_FRAMES * 2 * Float.BYTES)
                : null;
    }

    /** Start its worker, on a thread of its own: this returns at once. */
    void start() {
        Thread.ofPlatform().daemon().name("player " + motion.stamp().path().getFileName()).start(() -> launch(-1));
    }

    /** A worker started and told to play, from {@code resumeAfter}'s frames on if one died, else from the start. */
    private void launch(long resumeAfter) {
        Worker w;
        try {
            w = Worker.start("playing " + motion.stamp().path().getFileName(), handlers());
        } catch (WorkerUnavailable e) {
            LOG.warn("{} will not play: {}", motion.stamp().path(), e.getMessage());
            fail(dev.vexelray.codec.process.OneOffs.UNAVAILABLE);
            return;
        }
        String refused = null;
        synchronized (lock) {
            if (closed) {
                w.close();
                return;
            }
            worker = w;
            workers++;
            imageBase = workers * IMAGE_KEYS;
            if (workers > 1) {
                // The images of a worker that died are decoded into by nobody: freed once nothing shows them.
                feed.forgetImages(imageBase);
            }
            try {
                w.channel().tell(PlayerWire.OPEN, open(w, resumeAfter));
            } catch (RuntimeException e) {
                // What it would play cannot be told to a worker (a motion whose source has no name): said, not retried.
                LOG.warn("{} will not play: {}", motion.stamp().path(), e.toString());
                worker = null;
                refused = dev.vexelray.codec.image.Reasons.failed(e);
            }
        }
        if (refused != null) {
            w.close();
            fail(refused);
            return;
        }
        w.onGone(how -> died(w, how));
    }

    /**
     * Whether the feed lends its memory to the worker: a feed made on a device that imports host memory, where a section
     * can be handed to another process. Where one cannot (Linux, as yet), the worker is told the feed is not shareable,
     * and each frame crosses with its hand-over (HAND_OVER_COPY), as for a device that imports no host memory.
     */
    private boolean lends() {
        return feed.shareable() && Section.handedOn();
    }

    /** Whether the feed's staging is handed to the worker to write in, rather than each frame copied into it here. */
    private boolean sharesStaging() {
        return feed.shared() && Section.handedOn();
    }

    /** What the worker is told to open: the feed's shape and staging as they are now, and the transport. */
    private PlayerWire.Open open(Worker w, long resumeAfter) {
        boolean staged = feed.deviceSlots() != null;
        boolean lent = feed.lent();
        long stagingBytes = staged && !lent ? feed.stagingBytes() : 0;
        long handle = 0;
        long sectionBytes = 0;
        if (staged && !lent && sharesStaging()) {
            Section s = feed.stagingSection();
            handle = s.shareWith(w.process());
            sectionBytes = s.bytes();
        }
        // No ring where sections are not handed on: heard reads nothing there.
        long heardHandle = heard == null || !Section.handedOn() ? 0 : heard.shareWith(w.process());
        long seek = resumeAfter >= 0 ? Math.max(0, positionLocked()) : seekTo;
        seekTo = -1;
        // The GPU this application draws with, offered to the first worker only, where the application allows it and its
        // feed takes a decoder's images, with memory lent as well for the CPU to go on in. A worker that died may have
        // died in the GPU's decoder: the one after it decodes on the CPU.
        byte[] uuids = gpu && resumeAfter < 0 && workers == 1 && feed.importsImages() && lends()
                ? feed.deviceUuids() : null;
        return new PlayerWire.Open(motion, 0, feed.width(), feed.height(), feed.slots(), feed.picture(),
                feed.onDevice(), lends(), uuids, feed.newest() >= 0, staged ? feed.planes() : null, lent,
                stagingBytes, handle, sectionBytes, wanted, held, loop, volume, muted, compression, seek,
                w.toWorker(0L), heardHandle, heardHandle == 0 ? 0 : heard.bytes(), seq, resumeAfter);
    }

    // ------------------------------------------------------------------ the feed's producer, on the reader

    private Handlers handlers() {
        Handlers h = new Handlers();
        h.on(PlayerWire.TAKE, v -> guarded(x -> {
            int s = feed.take();
            if (s >= 0) {
                taken.set(s);
            }
            return new int[] {s, feed.closed() ? 1 : 0};
        }));
        h.on(PlayerWire.RECLAIM, v -> guarded(x -> {
            List<Long> back = new ArrayList<>();
            feed.reclaim(back::add);
            return back.stream().mapToLong(Long::longValue).toArray();
        }));
        h.on(PlayerWire.LET_GO, v -> guarded(x -> {
            List<Long> back = new ArrayList<>();
            feed.letGo(back::add);
            return back.stream().mapToLong(Long::longValue).toArray();
        }));
        h.on(PlayerWire.STAGE, planes -> guarded(x -> {
            if (feed.deviceSlots() == null) {
                feed.stage(planes);
            } else if (feed.lent() || !Objects.equals(feed.planes(), planes)) {
                throw new IllegalStateException("staged already as " + feed.planes() + ", asked " + planes);
            }
            long handle = 0;
            long bytes = 0;
            if (sharesStaging()) {
                Section s = feed.stagingSection();
                handle = s.shareWith(current().process());
                bytes = s.bytes();
            }
            return new long[] {feed.stagingBytes(), handle, bytes};
        }));
        h.on(PlayerWire.STAGE_LENT, planes -> guarded(x -> {
            if (!lends()) {
                throw new IllegalStateException("a feed whose memory cannot be handed on is lent to no worker");
            }
            if (feed.deviceSlots() != null && !feed.lent()) {
                throw new IllegalStateException("staged already as " + feed.planes() + ", asked lent as " + planes);
            }
            // Lent first, or again in another layout: a video whose decoding moved from the GPU to the CPU.
            feed.stageLent(planes);
            return null;
        }));
        h.on(PlayerWire.STAGE_IMAGES, v -> guarded(x -> {
            if (!feed.importsImages()) {
                throw new IllegalStateException("the feed's device imports no decoder's images, and none was offered");
            }
            feed.stageImages();
            return null;
        }));
        h.on(PlayerWire.IMPORT_IMAGE, i -> guarded(x -> {
            if (i.key() < 0 || i.key() >= IMAGE_KEYS) {
                throw new IllegalArgumentException("an image's key of " + i.key());
            }
            // The handles are the worker's: taken out of it here, so one it does not own fails, and the rest of what
            // it says is checked against this device before anything is made. A refusal is answered, not a fault: the
            // worker decodes on the CPU instead.
            try {
                feed.importImage(imageBase + i.key(), i.image().inProcess(current().process().pid()).take());
                return null;
            } catch (IllegalArgumentException | IllegalStateException | dev.supirvast.ffi.NativeException e) {
                LOG.info("{}: the decoder's image was not imported, so it decodes on the CPU: {}",
                        motion.stamp().path(), e.getMessage());
                return e.getMessage() == null ? e.toString() : e.getMessage();
            }
        }));
        h.on(PlayerWire.FORGET_IMAGES, below -> guarded(x -> {
            feed.forgetImages(imageBase + Math.max(0, Math.min(below, IMAGE_KEYS)));
            return null;
        }));
        h.on(PlayerWire.HAND_OVER_IMAGE, a -> guarded(x -> {
            if (a.length != 5 || a[3] < 0 || a[3] >= IMAGE_KEYS) {
                throw new IllegalArgumentException("a hand-over of a decoder's image of " + a.length + " numbers");
            }
            int slot = takenSlot(a[0]);
            feed.handOver(slot, a[1], a[2], imageBase + a[3], a[4]);
            handed(a[1]);
            return null;
        }));
        h.on(PlayerWire.LEND, bytes -> guarded(x -> {
            if (bytes <= 0 || bytes > (1L << 31)) {
                throw new IllegalArgumentException("a chunk of " + bytes + " bytes");
            }
            int i = feed.lend(bytes);
            if (i < 0) {
                return new long[] {-1, 0, 0};
            }
            Section s = feed.section(i);
            return new long[] {i, s.shareWith(current().process()), s.bytes()};
        }));
        h.on(PlayerWire.HAND_OVER, a -> guarded(x -> {
            int slot = takenSlot(a[0]);
            feed.handOver(slot, a[1]);
            handed(a[1]);
            return null;
        }));
        h.on(PlayerWire.HAND_OVER_LENT, l -> guarded(x -> {
            int slot = takenSlot(l.slot());
            feed.handOver(slot, l.stamp(), l.token(), l.chunk(), l.offsets(), l.strides());
            handed(l.stamp());
            return null;
        }));
        h.on(PlayerWire.HAND_OVER_COPY, c -> guarded(x -> {
            int slot = takenSlot(c.slot());
            copyIn(slot, c.levels());
            feed.handOver(slot, c.stamp());
            handed(c.stamp());
            return null;
        }));
        h.on(PlayerWire.DROP, slot -> guarded(x -> {
            feed.drop(takenSlot(slot));
            return null;
        }));
        h.on(PlayerWire.TIME, t -> guarded(x -> {
            feed.time(t[0], t[1], t[2] != 0);
            return null;
        }));
        h.on(PlayerWire.STALE, s -> guarded(x -> {
            feed.stale(s);
            return null;
        }));
        h.on(PlayerWire.SNAPSHOT, this::heard);
        h.on(PlayerWire.SHUT, v -> {
            Worker w = current();
            if (w != null && closedNow()) {
                w.close();
            }
        });
        return h;
    }

    /** {@code body}, and a broken worker ended if it throws: the worker said something the feed refused. */
    private <R> R guarded(Function<Void, R> body) {
        try {
            return body.apply(null);
        } catch (RuntimeException e) {
            Worker w = current();
            LOG.warn("{}: its decoder worker said what the feed refuses, and is ended: {}", motion.stamp().path(),
                    e.toString());
            if (w != null) {
                w.process().destroyForcibly();
            }
            throw e;
        }
    }

    private int takenSlot(long slot) {
        if (slot < 0 || slot >= feed.slots() || !taken.get((int) slot)) {
            throw new IllegalArgumentException("slot " + slot + " is not one the worker took");
        }
        taken.clear((int) slot);
        return (int) slot;
    }

    private void handed(long stamp) {
        lastStamp = Math.max(lastStamp, stamp);
    }

    /** A frame sent across, copied into the slot: checked against its size first. */
    private void copyIn(int slot, List<byte[]> levels) {
        if (feed.onDevice()) {
            long bytes = feed.stagingBytes();
            if (levels.size() != 1 || levels.getFirst().length != bytes) {
                throw new IllegalArgumentException("a frame of " + levels.size() + " levels for staging of " + bytes);
            }
            MemorySegment.copy(MemorySegment.ofArray(levels.getFirst()), 0, feed.staging(slot), 0, bytes);
            return;
        }
        if (levels.size() != feed.levels()) {
            throw new IllegalArgumentException("a frame of " + levels.size() + " levels for " + feed.levels());
        }
        for (int l = 0; l < levels.size(); l++) {
            if (levels.get(l).length != feed.levelBytes(l)) {
                throw new IllegalArgumentException("level " + l + " of " + levels.get(l).length + " bytes");
            }
            System.arraycopy(levels.get(l), 0, feed.level(slot, l), 0, feed.levelBytes(l));
        }
    }

    private void heard(PlayerWire.Snapshot s) {
        synchronized (lock) {
            if (s.starts() != null) {
                starts = s.starts();
            }
            Playing.Readout r = s.readout();
            if (s.seq() >= seq) {
                wanted = r.wanted();
                held = r.held();
                loop = r.loop();
                ended = r.ended();
            }
            readout = r;
        }
        changed.run();
    }

    // ------------------------------------------------------------------ its worker's death

    private void died(Worker w, String how) {
        long pos;
        synchronized (lock) {
            if (worker != w) {
                return;
            }
            worker = null;
            pos = positionLocked();
        }
        // The worker was the feed's producer: what it took comes back, what it was lent is let go. Its reader has
        // stopped, so nothing else makes these calls now.
        for (int s = taken.nextSetBit(0); s >= 0; s = taken.nextSetBit(s + 1)) {
            feed.drop(s);
        }
        taken.clear();
        if (feed.lent()) {
            feed.letGo(t -> { });
        }
        boolean again;
        synchronized (lock) {
            if (closed) {
                return;
            }
            long now = System.nanoTime();
            boolean loopOfCrashes = diedBefore && now - lastDeathAt < CRASH_LOOP_NANOS
                    && Math.abs(pos - lastDeathPosition) < CRASH_LOOP_MS;
            diedBefore = true;
            lastDeathAt = now;
            lastDeathPosition = pos;
            again = !loopOfCrashes;
        }
        if (!again) {
            LOG.warn("{}: its decoder worker died again at {} ms ({}): stopped", motion.stamp().path(), pos, how);
            fail("the decoder crashed playing it");
            return;
        }
        LOG.warn("{}: its decoder worker died at {} ms ({}): playing on in another", motion.stamp().path(), pos, how);
        long resume = lastStamp;
        Thread.ofPlatform().daemon().name("player " + motion.stamp().path().getFileName())
                .start(() -> launch(Math.max(0, resume)));
    }

    /** Stopped for good, saying why, the frame on screen staying. */
    private void fail(String why) {
        synchronized (lock) {
            failure = why;
            wanted = false;
            long now = System.nanoTime();
            long at = feed.now(now);
            if (at < Long.MAX_VALUE / 2) {
                feed.time(now, at, false);
            }
        }
        changed.run();
    }

    private Worker current() {
        synchronized (lock) {
            return worker;
        }
    }

    private boolean closedNow() {
        synchronized (lock) {
            return closed;
        }
    }

    // ------------------------------------------------------------------ the transport

    private void command(int kind, long value, float amount) {
        Worker w = worker;
        seq++;
        if (w != null) {
            w.channel().tell(PlayerWire.COMMAND, new PlayerWire.Command(kind, seq, value, amount));
        }
    }

    void play() {
        synchronized (lock) {
            if (wanted || closed || failure != null) {
                return;
            }
            wanted = true;
            ended = false;
            command(PlayerWire.Command.PLAY, 0, 0f);
        }
    }

    void pause() {
        synchronized (lock) {
            if (!wanted || closed) {
                return;
            }
            wanted = false;
            command(PlayerWire.Command.PAUSE, 0, 0f);
        }
    }

    void toggle() {
        boolean w;
        synchronized (lock) {
            w = wanted;
        }
        if (w) {
            pause();
        } else {
            play();
        }
    }

    void hold(boolean hold) {
        synchronized (lock) {
            if (held == hold || closed) {
                return;
            }
            held = hold;
            command(PlayerWire.Command.HOLD, hold ? 1 : 0, 0f);
        }
    }

    void seek(long ms) {
        synchronized (lock) {
            if (closed) {
                return;
            }
            ended = false;
            if (worker == null) {
                seekTo = Math.max(0, ms);
            }
            command(PlayerWire.Command.SEEK, ms, 0f);
        }
    }

    void step(int frames) {
        synchronized (lock) {
            if (closed || readout == null || !readout.opened()) {
                return;
            }
            wanted = false;
            ended = false;
            command(PlayerWire.Command.STEP, frames, 0f);
        }
    }

    void loop(boolean on) {
        synchronized (lock) {
            loop = on;
            command(PlayerWire.Command.LOOP, on ? 1 : 0, 0f);
        }
    }

    void volume(float v) {
        synchronized (lock) {
            volume = Math.max(0f, Math.min(1f, v));
            command(PlayerWire.Command.VOLUME, 0, volume);
        }
    }

    void muted(boolean m) {
        synchronized (lock) {
            muted = m;
            command(PlayerWire.Command.MUTED, m ? 1 : 0, 0f);
        }
    }

    void compression(float amount) {
        synchronized (lock) {
            compression = amount > 0f ? Math.min(1f, amount) : 0f;
            command(PlayerWire.Command.COMPRESSION, 0, compression);
        }
    }

    void close() {
        Worker w;
        synchronized (lock) {
            if (closed) {
                return;
            }
            command(PlayerWire.Command.CLOSE, 0, 0f);
            closed = true;
            w = worker;
        }
        if (w != null) {
            // Given a moment to close its decoder and let go of its memory (SHUT ends it then), and ended after that.
            Thread.ofPlatform().daemon().name("player closing").start(() -> {
                long until = System.nanoTime() + SHUT_NANOS;
                while (!w.gone() && System.nanoTime() < until) {
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                w.close();
            });
        }
    }

    // ------------------------------------------------------------------ the readouts

    boolean playing() {
        synchronized (lock) {
            return wanted && !held && !closed && !ended;
        }
    }

    boolean wanted() {
        synchronized (lock) {
            return wanted;
        }
    }

    boolean ended() {
        synchronized (lock) {
            return ended;
        }
    }

    boolean loop() {
        synchronized (lock) {
            return loop;
        }
    }

    boolean held() {
        synchronized (lock) {
            return held;
        }
    }

    long position() {
        synchronized (lock) {
            return positionLocked();
        }
    }

    /** As {@link Playing}'s: from the feed's time, the pass it is in and the length. */
    private long positionLocked() {
        long d = durationLocked();
        long at = feed.now(System.nanoTime());
        if (at >= Long.MAX_VALUE / 2) {
            return 0;
        }
        long ms = (at - seenPass()) / MS;
        if (d > 0 && ms < 0) {
            ms = Math.floorMod(ms, d);
        }
        return Math.max(0, Math.min(ms, d));
    }

    private long seenPass() {
        return readout == null ? 0 : readout.seenPass();
    }

    long duration() {
        synchronized (lock) {
            return durationLocked();
        }
    }

    private long durationLocked() {
        return readout != null && readout.opened() ? readout.duration() : motion.durationMillis();
    }

    boolean sounds() {
        synchronized (lock) {
            return readout != null && readout.sounds();
        }
    }

    String failure() {
        synchronized (lock) {
            return failure != null ? failure : readout == null ? null : readout.failure();
        }
    }

    int count() {
        synchronized (lock) {
            return Math.max(1, readout != null && readout.opened() ? readout.count() : motion.frames());
        }
    }

    int frame() {
        synchronized (lock) {
            return starts == null ? 0 : frameAt(positionLocked());
        }
    }

    long startOf(int i) {
        synchronized (lock) {
            if (starts == null) {
                return 0;
            }
            return starts[Math.max(0, Math.min(i, Math.min(starts.length, readout.count()) - 1))];
        }
    }

    private int frameAt(long ms) {
        int n = Math.min(starts.length, readout.count());
        int i = java.util.Arrays.binarySearch(starts, 0, n, (int) Math.max(0, Math.min(ms, Integer.MAX_VALUE)));
        int at = i >= 0 ? i : -i - 2;
        return Math.max(0, Math.min(at, n - 1));
    }

    long millisOf(long stamp) {
        if (stamp < 0) {
            return -1;
        }
        synchronized (lock) {
            long d = durationLocked();
            long ms = (stamp - seenPass()) / MS;
            return d > 0 ? Math.floorMod(ms, d) : Math.max(0, ms);
        }
    }

    /** What the sound was last heard as, from the ring the worker fills; none while there is no sound. */
    int heard(float[] stereo) {
        if (heard == null || !sounds()) {
            return 0;
        }
        MemorySegment ring = heard.memory();
        for (int tries = 0; tries < 8; tries++) {
            int s0 = (int) PlayerOps.SEQ.getVolatile(ring, PlayerOps.RING_SEQ);
            if ((s0 & 1) != 0) {
                Thread.onSpinWait();
                continue;
            }
            int n = Math.min(ring.get(ValueLayout.JAVA_INT, PlayerOps.RING_FRAMES), HEARD_FRAMES);
            int take = Math.min(n, stereo.length / 2);
            // The newest that fit, oldest first, as a clock's own heard gives them.
            MemorySegment.copy(ring, ValueLayout.JAVA_FLOAT, PlayerOps.RING_SAMPLES + (long) (n - take) * 2 * Float.BYTES,
                    stereo, 0, take * 2);
            if ((int) PlayerOps.SEQ.getVolatile(ring, PlayerOps.RING_SEQ) == s0) {
                return take;
            }
        }
        return 0;
    }

    @Override
    public String toString() {
        synchronized (lock) {
            return "Player[" + motion.stamp().path().getFileName() + " at " + positionLocked() + "ms"
                    + (wanted && !held && !ended ? ", playing" : held ? ", held" : ended ? ", ended" : ", paused")
                    + (loop ? ", looping" : "") + (worker != null ? ", in process " + worker.process().pid() : "") + "]";
        }
    }
}
