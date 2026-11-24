package dev.vexelray.codec.image.gui;

import dev.vexelray.codec.image.Playable;
import dev.vexelray.codec.process.Channel;
import dev.vexelray.os.Section;
import dev.vexelray.vulkan.present.MipChain;
import dev.vexelray.vulkan.present.PlaneLayout;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongConsumer;

/**
 * A feed's producer half in the decoder worker: the feed is in the application, at the other end of a {@link Channel},
 * and its memory is the same pages, mapped here (Rasterware's FN-47, 5). A call that is answered ({@code take}, a new
 * chunk) is a request and a reply, microseconds on a local pipe; everything else is a note, in order with them. The
 * feed's time, its stale floor and the stamps handed over are mirrored here, so {@link Playing} reads them without
 * asking.
 *
 * <p><b>Where the frames are written.</b> Lent: in chunks of the feed's, sections mapped here, the decoder writing them
 * where the GPU copies from; nothing crosses but where. Staged on a device that shares: into its staging section, mapped
 * here; nothing crosses but which slot. Otherwise (a feed in the heap, a tree no window has shown; a device that imports
 * no host memory) into memory of this process's, sent across with the hand-over: the one case a frame is copied.
 */
final class RemoteProducer implements Producer {

    private final Channel channel;
    private final PlayerWire.Open open;
    /** The worker's clock less the application's, so a time said here is said on the application's. */
    private final long offset;

    private final Section[] chunks = new Section[dev.vexelray.vulkan.present.FeedSlots.MAX_CHUNKS];
    private volatile boolean closed;
    private boolean staged;
    private boolean lent;
    private long stagingBytes;
    private Section staging;
    /** A slot's staging written here and sent across, where the feed's is not shared. */
    private final MemorySegment[] ownStaging;
    /** A feed in the heap's slots, as levels, written here and sent across. */
    private final byte[][][] levels;
    private final int levelCount;

    // The feed's time and stamps, as said from here.
    private long timeMono;
    private long timeStamp;
    private boolean timeRunning;
    private boolean timed;
    private long floor = Long.MIN_VALUE;
    /** The stamp each slot was last handed over with, or MIN_VALUE for one taken since or never handed over. */
    private final long[] handed;

    RemoteProducer(Channel channel, PlayerWire.Open open) {
        this.channel = channel;
        this.open = open;
        this.offset = open.offset();
        this.staged = open.stagingBytes() > 0 || open.lent();
        this.lent = open.lent();
        this.stagingBytes = open.stagingBytes();
        if (open.stagingHandle() != 0L) {
            this.staging = Section.adopt(open.stagingHandle(), open.stagingSectionBytes());
        }
        this.ownStaging = new MemorySegment[open.slots()];
        this.levels = new byte[open.slots()][][];
        this.levelCount = open.picture() ? MipChain.count(open.width(), open.height()) : 1;
        this.handed = new long[open.slots()];
        Arrays.fill(handed, Long.MIN_VALUE);
        if (open.hasFirst()) {
            handed[0] = 0L;
        }
    }

    @Override
    public int width() {
        return open.width();
    }

    @Override
    public int height() {
        return open.height();
    }

    @Override
    public int slots() {
        return open.slots();
    }

    @Override
    public boolean onDevice() {
        return open.onDevice();
    }

    @Override
    public boolean lendable() {
        return open.lendable();
    }

    @Override
    public boolean staged() {
        return staged;
    }

    @Override
    public void stage(PlaneLayout planes) {
        long[] a = channel.call(PlayerWire.STAGE, planes);
        stagingBytes = a[0];
        if (a[1] != 0L && staging == null) {
            staging = Section.adopt(a[1], a[2]);
        }
        staged = true;
    }

    @Override
    public Playable.Lender lender() {
        return new Playable.Lender() {
            @Override
            public void stage(PlaneLayout planes) {
                channel.call(PlayerWire.STAGE_LENT, planes);
                staged = true;
                lent = true;
            }

            @Override
            public int lend(long bytes) {
                long[] a = channel.call(PlayerWire.LEND, bytes);
                int i = (int) a[0];
                if (i >= 0) {
                    synchronized (chunks) {
                        chunks[i] = Section.adopt(a[1], a[2]);
                    }
                }
                return i;
            }

            @Override
            public MemorySegment chunk(int index) {
                synchronized (chunks) {
                    Section s = index >= 0 && index < chunks.length ? chunks[index] : null;
                    if (s == null) {
                        throw new IndexOutOfBoundsException("no chunk " + index + " lent to this worker");
                    }
                    return s.memory();
                }
            }

            @Override
            public void letGo(LongConsumer release) {
                for (long t : channel.call(PlayerWire.LET_GO, null)) {
                    release.accept(t);
                }
                // Nothing here writes the chunks again: this mapping of them goes; the application's stays.
                synchronized (chunks) {
                    for (int i = 0; i < chunks.length; i++) {
                        if (chunks[i] != null) {
                            chunks[i].close();
                            chunks[i] = null;
                        }
                    }
                }
            }

            /** The GPU the application named, if any: it offered its own only where its device imports images. */
            @Override
            public byte[] gpu() {
                return open.gpu();
            }

            @Override
            public void stageImages() {
                channel.call(PlayerWire.STAGE_IMAGES, null);
                staged = true;
                lent = true;
            }

            @Override
            public String importImage(long key, dev.vexelray.codec.image.DecoderImage image) {
                return channel.call(PlayerWire.IMPORT_IMAGE, new PlayerWire.Import(key, image));
            }

            @Override
            public void forgetImages(long below) {
                channel.tell(PlayerWire.FORGET_IMAGES, below);
            }
        };
    }

    @Override
    public boolean lent() {
        return lent;
    }

    @Override
    public int reclaim(LongConsumer release) {
        long[] tokens = channel.call(PlayerWire.RECLAIM, null);
        for (long t : tokens) {
            release.accept(t);
        }
        return tokens.length;
    }

    @Override
    public int take() {
        int[] a = channel.call(PlayerWire.TAKE, null);
        if (a[1] != 0) {
            closed = true;
        }
        if (a[0] >= 0) {
            handed[a[0]] = Long.MIN_VALUE;
        }
        return a[0];
    }

    @Override
    public void drop(int slot) {
        channel.tell(PlayerWire.DROP, slot);
    }

    @Override
    public void handOver(int slot, long stamp) {
        handed[slot] = stamp;
        if (levels[slot] != null) {
            channel.tell(PlayerWire.HAND_OVER_COPY, new PlayerWire.Copied(slot, stamp, List.of(levels[slot])));
        } else if (ownStaging[slot] != null) {
            channel.tell(PlayerWire.HAND_OVER_COPY, new PlayerWire.Copied(slot, stamp,
                    List.of(ownStaging[slot].toArray(java.lang.foreign.ValueLayout.JAVA_BYTE))));
        } else {
            channel.tell(PlayerWire.HAND_OVER, new long[] {slot, stamp});
        }
    }

    @Override
    public void handOver(int slot, long stamp, long token, int chunk, long[] offsets, int[] strides) {
        handed[slot] = stamp;
        channel.tell(PlayerWire.HAND_OVER_LENT, new PlayerWire.Lent(slot, stamp, token, chunk, offsets, strides));
    }

    @Override
    public void handOver(int slot, long stamp, long token, long image, long value) {
        handed[slot] = stamp;
        channel.tell(PlayerWire.HAND_OVER_IMAGE, new long[] {slot, stamp, token, image, value});
    }

    @Override
    public void time(long monoNanos, long stamp, boolean running) {
        synchronized (this) {
            timeMono = monoNanos;
            timeStamp = stamp;
            timeRunning = running;
            timed = true;
        }
        channel.tell(PlayerWire.TIME, new long[] {monoNanos - offset, stamp, running ? 1 : 0});
    }

    @Override
    public void stale(long stamp) {
        floor = stamp;
        channel.tell(PlayerWire.STALE, stamp);
    }

    @Override
    public synchronized long now(long monoNanos) {
        if (!timed) {
            return Long.MAX_VALUE;
        }
        return timeRunning ? timeStamp + (monoNanos - timeMono) : timeStamp;
    }

    @Override
    public synchronized boolean running() {
        return timed && timeRunning;
    }

    @Override
    public long nextAfter(long stamp) {
        long next = Long.MAX_VALUE;
        for (long s : handed) {
            if (s != Long.MIN_VALUE && s >= floor && s > stamp && s < next) {
                next = s;
            }
        }
        return next;
    }

    @Override
    public int newest() {
        int best = -1;
        for (int i = 0; i < handed.length; i++) {
            if (handed[i] != Long.MIN_VALUE && handed[i] >= floor && (best < 0 || handed[i] > handed[best])) {
                best = i;
            }
        }
        return best;
    }

    @Override
    public boolean closed() {
        return closed || channel.gone() != null;
    }

    @Override
    public long stagingBytes() {
        if (!staged) {
            throw new IllegalStateException("not staged yet");
        }
        return stagingBytes;
    }

    @Override
    public MemorySegment staging(int slot) {
        if (staging != null) {
            return staging.memory().asSlice(slot * stagingBytes, stagingBytes);
        }
        if (ownStaging[slot] == null) {
            ownStaging[slot] = MemorySegment.ofArray(new byte[(int) stagingBytes]);
        }
        return ownStaging[slot];
    }

    @Override
    public int levels() {
        return levelCount;
    }

    @Override
    public byte[] level(int slot, int level) {
        if (levels[slot] == null) {
            byte[][] chain = new byte[levelCount][];
            for (int l = 0; l < levelCount; l++) {
                chain[l] = new byte[levelBytes(l)];
            }
            levels[slot] = chain;
        }
        return levels[slot][level];
    }

    @Override
    public int levelBytes(int level) {
        return MipChain.size(open.width(), level) * MipChain.size(open.height(), level) * 4;
    }

    /** Unmap whatever is still mapped here. */
    void close() {
        if (staging != null) {
            staging.close();
        }
        List<Section> left = new ArrayList<>();
        synchronized (chunks) {
            for (int i = 0; i < chunks.length; i++) {
                if (chunks[i] != null) {
                    left.add(chunks[i]);
                    chunks[i] = null;
                }
            }
        }
        left.forEach(Section::close);
    }
}
