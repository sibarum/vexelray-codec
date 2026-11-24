package dev.vexelray.codec.image.gui;

import dev.vexelray.codec.image.Playable;
import dev.vexelray.vulkan.present.PlaneLayout;

import java.lang.foreign.MemorySegment;
import java.util.function.LongConsumer;

/**
 * The producer's half of a {@link dev.vexelray.gui.core.Feed}, as {@link Playing} uses it: every call its thread makes
 * on the feed it plays into. In the application's own process that is the feed itself ({@link #of}); in the decoder
 * worker it is the feed at the other end of a pipe ({@link RemoteProducer}), whose memory is the same pages and whose
 * calls are messages (Rasterware's FN-47, 5). The feed's contract does not change either way: one producer thread, the
 * same calls in the same order.
 */
interface Producer {

    int width();

    int height();

    int slots();

    /** Whether its slots are on a device: written as level 0 or planes, the GPU making the mips. */
    boolean onDevice();

    /** Whether memory may be lent to the decoder to decode into ({@link #lender}). */
    boolean lendable();

    /** Whether it has been staged, plain or lent. */
    boolean staged();

    void stage(PlaneLayout planes);

    /** The feed as memory a source decodes into: staged lent, then its chunks. Only where {@link #lendable}. */
    Playable.Lender lender();

    boolean lent();

    int reclaim(LongConsumer release);

    int take();

    void drop(int slot);

    void handOver(int slot, long stamp);

    void handOver(int slot, long stamp, long token, int chunk, long[] offsets, int[] strides);

    /** A slot handed over whose frame is in a decoder's image on the GPU, imported as {@code image}, at {@code value}. */
    void handOver(int slot, long stamp, long token, long image, long value);

    void time(long monoNanos, long stamp, boolean running);

    void stale(long stamp);

    long now(long monoNanos);

    boolean running();

    long nextAfter(long stamp);

    int newest();

    boolean closed();

    long stagingBytes();

    MemorySegment staging(int slot);

    int levels();

    byte[] level(int slot, int level);

    int levelBytes(int level);

    /** A feed in this process: every call is the feed's own. */
    static Producer of(dev.vexelray.gui.core.Feed feed) {
        return new Producer() {
            @Override
            public int width() {
                return feed.width();
            }

            @Override
            public int height() {
                return feed.height();
            }

            @Override
            public int slots() {
                return feed.slots();
            }

            @Override
            public boolean onDevice() {
                return feed.onDevice();
            }

            @Override
            public boolean lendable() {
                return feed.onDevice();
            }

            @Override
            public boolean staged() {
                return feed.deviceSlots() != null;
            }

            @Override
            public void stage(PlaneLayout planes) {
                feed.stage(planes);
            }

            @Override
            public Playable.Lender lender() {
                return new Playable.Lender() {
                    @Override
                    public void stage(PlaneLayout planes) {
                        feed.stageLent(planes);
                    }

                    @Override
                    public int lend(long bytes) {
                        return feed.lend(bytes);
                    }

                    @Override
                    public MemorySegment chunk(int index) {
                        return feed.chunk(index);
                    }

                    @Override
                    public void letGo(LongConsumer release) {
                        feed.letGo(release);
                    }

                    @Override
                    public byte[] gpu() {
                        return Player.gpuDecoding() && feed.importsImages() ? feed.deviceUuids() : null;
                    }

                    @Override
                    public void stageImages() {
                        feed.stageImages();
                    }

                    @Override
                    public String importImage(long key, dev.vexelray.codec.image.DecoderImage image) {
                        // The decoder is in this process: its handles are taken from it as from any other.
                        try {
                            feed.importImage(key, image.take());
                            return null;
                        } catch (IllegalArgumentException | IllegalStateException
                                 | dev.supirvast.ffi.NativeException e) {
                            return e.getMessage();
                        }
                    }

                    @Override
                    public void forgetImages(long below) {
                        feed.forgetImages(below);
                    }
                };
            }

            @Override
            public boolean lent() {
                return feed.lent();
            }

            @Override
            public int reclaim(LongConsumer release) {
                return feed.reclaim(release);
            }

            @Override
            public int take() {
                return feed.take();
            }

            @Override
            public void drop(int slot) {
                feed.drop(slot);
            }

            @Override
            public void handOver(int slot, long stamp) {
                feed.handOver(slot, stamp);
            }

            @Override
            public void handOver(int slot, long stamp, long token, int chunk, long[] offsets, int[] strides) {
                feed.handOver(slot, stamp, token, chunk, offsets, strides);
            }

            @Override
            public void handOver(int slot, long stamp, long token, long image, long value) {
                feed.handOver(slot, stamp, token, image, value);
            }

            @Override
            public void time(long monoNanos, long stamp, boolean running) {
                feed.time(monoNanos, stamp, running);
            }

            @Override
            public void stale(long stamp) {
                feed.stale(stamp);
            }

            @Override
            public long now(long monoNanos) {
                return feed.now(monoNanos);
            }

            @Override
            public boolean running() {
                return feed.running();
            }

            @Override
            public long nextAfter(long stamp) {
                return feed.nextAfter(stamp);
            }

            @Override
            public int newest() {
                return feed.newest();
            }

            @Override
            public boolean closed() {
                return feed.closed();
            }

            @Override
            public long stagingBytes() {
                return feed.stagingBytes();
            }

            @Override
            public MemorySegment staging(int slot) {
                return feed.staging(slot);
            }

            @Override
            public int levels() {
                return feed.levels();
            }

            @Override
            public byte[] level(int slot, int level) {
                return feed.level(slot, level);
            }

            @Override
            public int levelBytes(int level) {
                return feed.levelBytes(level);
            }
        };
    }
}
