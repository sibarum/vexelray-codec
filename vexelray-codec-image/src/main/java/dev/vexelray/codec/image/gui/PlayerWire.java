package dev.vexelray.codec.image.gui;

import dev.vexelray.codec.image.DecoderImage;
import dev.vexelray.codec.image.Motion;
import dev.vexelray.codec.image.PictureWire;
import dev.vexelray.codec.process.Codec;
import dev.vexelray.codec.process.In;
import dev.vexelray.codec.process.Note;
import dev.vexelray.codec.process.Op;
import dev.vexelray.codec.process.Out;
import dev.vexelray.vulkan.present.PlaneLayout;

import java.io.IOException;
import java.util.List;

/**
 * What a playback's two ends say to each other (Rasterware's FN-47, 3 and 5): the application's {@link Playback} opens
 * a playback in the worker and steers it; the worker's {@link RemoteProducer} makes the calls its feed's producer makes,
 * and says what a transport bar shows. A few dozen bytes a frame; the pixels are in the feed's sections, which both
 * map.
 */
final class PlayerWire {

    private PlayerWire() {
    }

    // ------------------------------------------------------------------ the application to the worker

    /**
     * A playback to open: what plays and at what size, the feed's shape and how far it is staged (a worker started
     * again finds it staged), the transport as it stands, the clocks' offset, the ring its sound's meter is put in, and, for a worker started again after one died, the last stamp that one handed over (-1 otherwise).
     */
    record Open(Motion motion, int side, int width, int height, int slots, boolean picture, boolean onDevice,
                boolean lendable, byte[] gpu, boolean hasFirst, PlaneLayout staged, boolean lent, long stagingBytes,
                long stagingHandle, long stagingSectionBytes, boolean wanted, boolean held, boolean loop, float volume,
                boolean muted, float compression, long seekTo, long offset, long heardHandle, long heardBytes,
                long seq, long resumeAfter) {
    }

    /** One of the transport's calls, numbered, so a readout from before it is not taken for after it. */
    record Command(int kind, long seq, long value, float amount) {
        static final int PLAY = 1;
        static final int PAUSE = 2;
        static final int TOGGLE = 3;
        static final int HOLD = 4;
        static final int SEEK = 5;
        static final int STEP = 6;
        static final int LOOP = 7;
        static final int VOLUME = 8;
        static final int MUTED = 9;
        static final int COMPRESSION = 10;
        static final int CLOSE = 11;
    }

    static final Codec<PlaneLayout> PLANES = new Codec<>() {
        @Override
        public void write(Out out, PlaneLayout p) throws IOException {
            out.string(p.format().name());
            out.i32(p.matrix());
            out.bool(p.fullRange());
        }

        @Override
        public PlaneLayout read(In in) throws IOException {
            String format = in.string();
            int matrix = in.i32();
            boolean full = in.bool();
            for (PlaneLayout.Format f : PlaneLayout.Format.values()) {
                if (f.name().equals(format)) {
                    return new PlaneLayout(f, matrix, full);
                }
            }
            throw new IOException("no plane format " + format);
        }
    };

    static final Note<Open> OPEN = Note.of("player.open", new Codec<>() {
        @Override
        public void write(Out out, Open o) throws IOException {
            PictureWire.MOTION.write(out, o.motion());
            out.i32(o.side());
            out.i32(o.width());
            out.i32(o.height());
            out.i32(o.slots());
            out.bool(o.picture());
            out.bool(o.onDevice());
            out.bool(o.lendable());
            out.bytes(o.gpu() == null ? new byte[0] : o.gpu());
            out.bool(o.hasFirst());
            Codec.nullable(PLANES).write(out, o.staged());
            out.bool(o.lent());
            out.i64(o.stagingBytes());
            out.i64(o.stagingHandle());
            out.i64(o.stagingSectionBytes());
            out.bool(o.wanted());
            out.bool(o.held());
            out.bool(o.loop());
            out.f32(o.volume());
            out.bool(o.muted());
            out.f32(o.compression());
            out.i64(o.seekTo());
            out.i64(o.offset());
            out.i64(o.heardHandle());
            out.i64(o.heardBytes());
            out.i64(o.seq());
            out.i64(o.resumeAfter());
        }

        @Override
        public Open read(In in) throws IOException {
            return new Open(PictureWire.MOTION.read(in), in.i32(), in.i32(), in.i32(), in.i32(), in.bool(), in.bool(),
                    in.bool(), gpu(in.bytes()), in.bool(), Codec.nullable(PLANES).read(in), in.bool(), in.i64(),
                    in.i64(), in.i64(),
                    in.bool(), in.bool(), in.bool(), in.f32(), in.bool(), in.f32(), in.i64(), in.i64(), in.i64(),
                    in.i64(), in.i64(), in.i64());
        }
    });

    /** The GPU's UUIDs as read: none sent is null, and anything but 32 bytes is no GPU named. */
    private static byte[] gpu(byte[] uuids) {
        return uuids.length == 32 ? uuids : null;
    }

    static final Note<Command> COMMAND = Note.of("player.command", new Codec<>() {
        @Override
        public void write(Out out, Command c) throws IOException {
            out.i32(c.kind());
            out.i64(c.seq());
            out.i64(c.value());
            out.f32(c.amount());
        }

        @Override
        public Command read(In in) throws IOException {
            return new Command(in.i32(), in.i64(), in.i64(), in.f32());
        }
    });

    // ------------------------------------------------------------------ the worker to the application: the feed

    /** A free slot, as {@code {slot or -1, 1 if the feed is closed}}. */
    static final Op<Void, int[]> TAKE = Op.of("feed.take", Codec.VOID, Codec.INTS);
    /** The tokens whose slots no frame can read any more. */
    static final Op<Void, long[]> RECLAIM = Op.of("feed.reclaim", Codec.VOID, Codec.LONGS);
    /** The producer's decoder is closed: every token left. */
    static final Op<Void, long[]> LET_GO = Op.of("feed.letGo", Codec.VOID, Codec.LONGS);
    /** Staged as these planes, or RGBA8: {@code {stagingBytes, staging section's handle here or 0, its bytes}}. */
    static final Op<PlaneLayout, long[]> STAGE = Op.of("feed.stage", Codec.nullable(PLANES), Codec.LONGS);
    /** Staged lent, as these planes. */
    static final Op<PlaneLayout, Void> STAGE_LENT = Op.of("feed.stageLent", PLANES, Codec.VOID);
    /** A new chunk of at least these bytes: {@code {index or -1, its section's handle here, its bytes}}. */
    static final Op<Long, long[]> LEND = Op.of("feed.lend", Codec.LONG, Codec.LONGS);

    /** {@code {slot, stamp}}: written into the slot's staging, shared. */
    static final Note<long[]> HAND_OVER = Note.of("feed.handOver", Codec.LONGS);

    /** A slot handed over where its frame is in lent memory. */
    record Lent(int slot, long stamp, long token, int chunk, long[] offsets, int[] strides) {
    }

    static final Note<Lent> HAND_OVER_LENT = Note.of("feed.handOverLent", new Codec<>() {
        @Override
        public void write(Out out, Lent l) throws IOException {
            out.i32(l.slot());
            out.i64(l.stamp());
            out.i64(l.token());
            out.i32(l.chunk());
            out.longs(l.offsets());
            out.ints(l.strides());
        }

        @Override
        public Lent read(In in) throws IOException {
            return new Lent(in.i32(), in.i64(), in.i64(), in.i32(), in.longs(), in.ints());
        }
    });

    /**
     * A slot handed over with its pixels: a feed in the heap's levels, or a staged feed's level 0 where the device does
     * not share it. The one case a frame is copied across, once; a feed in a window on a device that imports host
     * memory never takes it.
     */
    record Copied(int slot, long stamp, List<byte[]> levels) {
    }

    static final Note<Copied> HAND_OVER_COPY = Note.of("feed.handOverCopy", new Codec<>() {
        private final Codec<List<byte[]>> levels = Codec.list(Codec.BLOB);

        @Override
        public void write(Out out, Copied c) throws IOException {
            out.i32(c.slot());
            out.i64(c.stamp());
            levels.write(out, c.levels());
        }

        @Override
        public Copied read(In in) throws IOException {
            return new Copied(in.i32(), in.i64(), levels.read(in));
        }
    });

    // ------------------------------------------------------------------ the worker to the application: decoding on the GPU

    /** The frames come as images on the GPU the application named ({@code Open.gpu}): the feed is staged for them. */
    static final Op<Void, Void> STAGE_IMAGES = Op.of("feed.stageImages", Codec.VOID, Codec.VOID);

    /**
     * An image of the decoder's to import, under the worker's key for it: answered with null once imported, or why the
     * application's device refused it, after which the worker decodes on the CPU. Its handles are the worker's, which the
     * application takes out of the worker itself.
     */
    record Import(long key, DecoderImage image) {
    }

    static final Op<Import, String> IMPORT_IMAGE = Op.of("feed.importImage", new Codec<>() {
        @Override
        public void write(Out out, Import i) throws IOException {
            DecoderImage d = i.image();
            out.i64(i.key());
            out.i32(d.format());
            out.i32(d.width());
            out.i32(d.height());
            out.i32(d.flags());
            out.i32(d.usage());
            out.i32(d.tiling());
            out.ints(d.families());
            out.i64(d.memoryBytes());
            out.i32(d.memoryType());
            out.bool(d.dedicated());
            out.i64(d.memoryHandle());
            out.i64(d.semaphoreHandle());
            out.i32(d.codecOperation());
            out.i32(d.chroma());
            out.i32(d.lumaDepth());
            out.i32(d.chromaDepth());
            out.i32(d.usageHints());
            out.i32(d.codecProfile());
            out.i32(d.codecDetail());
            PLANES.write(out, d.planes());
        }

        /** The pid is not sent: an image's handles are always the worker's, whose pid the application knows. */
        @Override
        public Import read(In in) throws IOException {
            long key = in.i64();
            DecoderImage d = new DecoderImage(-1L, in.i32(), in.i32(), in.i32(), in.i32(), in.i32(), in.i32(),
                    in.ints(), in.i64(), in.i32(), in.bool(), in.i64(), in.i64(), in.i32(), in.i32(), in.i32(),
                    in.i32(), in.i32(), in.i32(), in.i32(), PLANES.read(in));
            return new Import(key, d);
        }
    }, Codec.nullable(Codec.STRING));

    /** No frame comes again in an image keyed below this. */
    static final Note<Long> FORGET_IMAGES = Note.of("feed.forgetImages", Codec.LONG);

    /** {@code {slot, stamp, token, image key, value}}: a slot handed over whose frame is in a decoder's image. */
    static final Note<long[]> HAND_OVER_IMAGE = Note.of("feed.handOverImage", Codec.LONGS);

    static final Note<Integer> DROP = Note.of("feed.drop", Codec.INT);
    /** {@code {monoNanos on the application's clock, stamp, running 1 or 0}}. */
    static final Note<long[]> TIME = Note.of("feed.time", Codec.LONGS);
    static final Note<Long> STALE = Note.of("feed.stale", Codec.LONG);

    // ------------------------------------------------------------------ the worker to the application: the readouts

    /** What a transport bar shows, after the command numbered {@code seq}; {@code starts} when they changed. */
    record Snapshot(long seq, Playing.Readout readout, int[] starts) {
    }

    static final Note<Snapshot> SNAPSHOT = Note.of("player.snapshot", new Codec<>() {
        @Override
        public void write(Out out, Snapshot s) throws IOException {
            Playing.Readout r = s.readout();
            out.i64(s.seq());
            out.bool(r.wanted());
            out.bool(r.held());
            out.bool(r.loop());
            out.bool(r.ended());
            out.bool(r.closed());
            out.bool(r.opened());
            out.bool(r.sounds());
            out.string(r.failure());
            out.i64(r.duration());
            out.i32(r.count());
            out.i64(r.seenPass());
            out.ints(s.starts());
        }

        @Override
        public Snapshot read(In in) throws IOException {
            long seq = in.i64();
            Playing.Readout r = new Playing.Readout(in.bool(), in.bool(), in.bool(), in.bool(), in.bool(), in.bool(),
                    in.bool(), in.string(), in.i64(), in.i32(), in.i64());
            return new Snapshot(seq, r, in.ints());
        }
    });

    /** The playback in the worker has shut: its decoder closed, its memory let go. The worker may be ended. */
    static final Note<Void> SHUT = Note.of("player.shut", Codec.VOID);
}
