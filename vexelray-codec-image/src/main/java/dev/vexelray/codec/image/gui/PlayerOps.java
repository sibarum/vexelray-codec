package dev.vexelray.codec.image.gui;

import dev.vexelray.codec.image.Motion;
import dev.vexelray.codec.process.Channel;
import dev.vexelray.codec.process.Handlers;
import dev.vexelray.codec.process.WorkerOps;
import dev.vexelray.os.Section;
import sibarum.probe.Log;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.VarHandle;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A playback in the decoder worker: the worker's end of a {@link Player} (Rasterware's FN-47, 3). Opened by the
 * application's {@link Playback}, it runs a {@link Playing} against the feed at the other end of the pipe
 * ({@link RemoteProducer}), so the decoder, the pacing, the sound and the sound's clock are all here, and a crash in any
 * of them ends this process. It takes the transport's commands in the order they were given, says what a transport bar
 * shows after each change, and puts what its sound was heard as in a ring the application reads. The worker's, found by
 * its {@link java.util.ServiceLoader}; an application calls {@link Player#play}.
 *
 * <p>One worker plays one video (FN-47, 8): a crash in it costs that video and nothing else.
 */
public final class PlayerOps implements WorkerOps {

    private static final Log LOG = Log.of("codec.image");
    /** How often the sound's meter ring is filled while it plays. */
    private static final long HEARD_EVERY_MS = 20;

    /** The ring's header: a sequence number, odd while it is written, then how many sample frames follow. */
    static final long RING_SEQ = 0;
    static final long RING_FRAMES = 4;
    static final long RING_SAMPLES = 16;
    static final VarHandle SEQ = ValueLayout.JAVA_INT.varHandle();

    /** Commands and the opening, in the order sent, off the channel's reader: a command takes the engine's lock. */
    private final ExecutorService serial = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("playback commands").factory());
    private Channel channel;
    private Playing playing;
    private RemoteProducer producer;
    private Section heard;
    private volatile long seq;
    private int sentCount = -1;
    /** The readout last said, so one that changes with nothing said (a decoder failing on its own) is said too. */
    private Playing.Readout sent;
    /** How often the readout is looked at for a change nobody said. */
    private static final long WATCH_EVERY_MS = 50;

    public PlayerOps() {
    }

    @Override
    public void register(Handlers handlers) {
        handlers.on(PlayerWire.OPEN, o -> serial.execute(() -> open(o)));
        handlers.on(PlayerWire.COMMAND, c -> serial.execute(() -> command(c)));
    }

    /** The channel this worker talks on: told by the worker's main once it is made. */
    @Override
    public void connected(Channel channel) {
        this.channel = channel;
    }

    private void open(PlayerWire.Open o) {
        if (playing != null) {
            LOG.warn("a second playback opened in one worker; refused");
            return;
        }
        producer = new RemoteProducer(channel, o);
        Motion motion = o.motion();
        playing = new Playing(producer, motion, System::nanoTime, Motion::open, this::changed, false);
        seq = o.seq();
        if (o.resumeAfter() >= 0) {
            playing.resumeAfter(o.resumeAfter());
        }
        if (!o.wanted()) {
            playing.pause();
        }
        playing.hold(o.held());
        playing.loop(o.loop());
        playing.volume(o.volume());
        playing.muted(o.muted());
        playing.compression(o.compression());
        if (o.heardHandle() != 0L) {
            heard = Section.adopt(o.heardHandle(), o.heardBytes());
            Thread.ofPlatform().daemon().name("playback meter").start(this::meter);
        }
        Thread.ofPlatform().daemon().name("playback watch").start(this::watch);
        Thread.ofPlatform().daemon().name("player " + motion.stamp().path().getFileName()).start(() -> {
            if (o.seekTo() >= 0) {
                playing.seek(o.seekTo());
            }
            // A frame paced here is due on time only on a fine timer, which a window would hold, and a worker has none.
            try (AutoCloseable fine = dev.vexelray.os.FineTimer.held()) {
                playing.run();
            } catch (Exception e) {
                LOG.warn("the fine timer would not let go: {}", e.toString());
            }
            producer.close();
            channel.tell(PlayerWire.SHUT, null);
        });
    }

    private void command(PlayerWire.Command c) {
        Playing p = playing;
        if (p == null) {
            return;
        }
        seq = c.seq();
        long v = c.value();
        switch (c.kind()) {
            case PlayerWire.Command.PLAY -> p.play();
            case PlayerWire.Command.PAUSE -> p.pause();
            case PlayerWire.Command.TOGGLE -> p.toggle();
            case PlayerWire.Command.HOLD -> p.hold(v != 0);
            case PlayerWire.Command.SEEK -> p.seek(v);
            case PlayerWire.Command.STEP -> p.step((int) v);
            case PlayerWire.Command.LOOP -> p.loop(v != 0);
            case PlayerWire.Command.VOLUME -> p.volume(c.amount());
            case PlayerWire.Command.MUTED -> p.muted(v != 0);
            case PlayerWire.Command.COMPRESSION -> p.compression(c.amount());
            case PlayerWire.Command.CLOSE -> p.close();
            default -> LOG.warn("a command of kind {}", c.kind());
        }
        // Said after every command, so the application's readout for it is never one from before it.
        changed();
    }

    /** What a transport bar shows, said to the application; the frames' starts too, the first time and when they change. */
    private void changed() {
        Playing p = playing;
        if (p == null) {
            return;
        }
        Playing.Readout r = p.readout();
        int[] starts = null;
        synchronized (this) {
            if (r.opened() && r.count() != sentCount) {
                starts = p.starts();
                sentCount = r.count();
            }
        }
        synchronized (this) {
            sent = r;
        }
        channel.tell(PlayerWire.SNAPSHOT, new PlayerWire.Snapshot(seq, r, starts));
    }

    /**
     * Say the readout whenever it differs from what was last said: what the engine does not say itself, a decoder that
     * failed or found the file shorter on its own thread. For as long as the worker talks to the application.
     */
    private void watch() {
        while (channel.gone() == null) {
            Playing p = playing;
            if (p != null) {
                Playing.Readout r = p.readout();
                boolean differs;
                synchronized (this) {
                    differs = !r.equals(sent);
                }
                if (differs) {
                    changed();
                }
            }
            try {
                Thread.sleep(WATCH_EVERY_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Fill the meter's ring with what the sound was just heard as, for as long as there is a playback. */
    private void meter() {
        MemorySegment ring = heard.memory();
        int capacity = (int) ((ring.byteSize() - RING_SAMPLES) / Float.BYTES / 2);
        float[] stereo = new float[capacity * 2];
        int s = 0;
        while (channel.gone() == null) {
            Playing p = playing;
            int n = p == null ? 0 : p.heard(stereo);
            if (n > 0) {
                SEQ.setVolatile(ring, RING_SEQ, ++s * 2 - 1);
                MemorySegment.copy(stereo, 0, ring, ValueLayout.JAVA_FLOAT, RING_SAMPLES, n * 2);
                ring.set(ValueLayout.JAVA_INT, RING_FRAMES, n);
                SEQ.setVolatile(ring, RING_SEQ, s * 2);
            }
            try {
                Thread.sleep(HEARD_EVERY_MS);
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}
