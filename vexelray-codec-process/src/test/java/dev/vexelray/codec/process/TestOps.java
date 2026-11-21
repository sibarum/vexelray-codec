package dev.vexelray.codec.process;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/** What a test's worker does: echo, make bytes, wait, and die in the ways a decoder dies. */
public final class TestOps implements WorkerOps {

    static final Op<String, String> ECHO = Op.of("test.echo", Codec.STRING, Codec.STRING);
    static final Op<Integer, byte[]> BYTES = Op.of("test.bytes", Codec.INT, Codec.BLOB);
    static final Op<byte[], Long> SUM = Op.of("test.sum", Codec.BLOB, Codec.LONG);
    static final Op<Integer, Integer> SLOW = Op.of("test.slow", Codec.INT, Codec.INT);
    static final Op<Integer, Integer> HALT = Op.of("test.halt", Codec.INT, Codec.INT);
    static final Op<Integer, Integer> SEGFAULT = Op.of("test.segfault", Codec.INT, Codec.INT);
    static final Op<String, String> THROW = Op.of("test.throw", Codec.STRING, Codec.STRING);
    static final Op<Integer, Integer> COUNT = Op.progressive("test.count", Codec.INT, Codec.INT, Codec.INT);

    public TestOps() {
    }

    @Override
    public void register(Handlers handlers) {
        handlers.on(ECHO, s -> s);
        handlers.pooled(BYTES, TestOps::pattern);
        handlers.pooled(SUM, b -> {
            long s = 0;
            for (byte x : b) {
                s += x;
            }
            return s;
        });
        handlers.pooled(SLOW, ms -> {
            try {
                Thread.sleep(ms);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ms;
        });
        handlers.pooled(HALT, code -> {
            Runtime.getRuntime().halt(code);
            return code;
        });
        handlers.pooled(SEGFAULT, x -> {
            // What a decoder gone wrong does: a write through a wild pointer. No Java can catch it; the process ends.
            MemorySegment.ofAddress(16).reinterpret(8).set(ValueLayout.JAVA_LONG, 0, x);
            return x;
        });
        handlers.pooled(THROW, s -> {
            throw new IllegalStateException(s);
        });
        handlers.<Integer, Integer, Integer>pooled(COUNT, (n, say) -> {
            for (int i = 0; i < n; i++) {
                say.accept(i);
            }
            return n;
        });
    }

    static byte[] pattern(int n) {
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            b[i] = (byte) (i * 31 + 7);
        }
        return b;
    }
}
