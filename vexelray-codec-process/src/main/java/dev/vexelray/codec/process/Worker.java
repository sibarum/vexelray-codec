package dev.vexelray.codec.process;

import sibarum.probe.Log;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The application's end of one decoder worker: a process started ({@link WorkerCommand} says how), a {@link Channel} to
 * it over its standard input and output, and the difference between its clock and this one, measured.
 *
 * <p><b>Started, then shaken hands with.</b> {@link #start} returns a worker that has answered: the same protocol
 * version, its process, and its {@code System.nanoTime} a few times over, so the offset between the two clocks is known
 * to within half the quickest round trip ({@link #toApp}, {@link #toWorker}). Both are probably the same clock (QPC on
 * Windows, {@code CLOCK_MONOTONIC} on Linux), but nothing promises it, and a feed's time is said on this one
 * (Rasterware's FN-47, 6). A worker that will not start, or does not answer as one, is {@link WorkerUnavailable}.
 *
 * <p><b>Its death is a closed pipe.</b> Whatever ends it (a crash in native code, a kill, {@link #close}), every call
 * waiting on it ends with {@link WorkerGone}, and {@link #onGone} hears how, with its exit code where the process has
 * one. What to do then is the owner's: the one-off worker answers again on a fresh one ({@link OneOffs}), a playback
 * starts another where it was.
 */
public final class Worker implements AutoCloseable {

    private static final Log LOG = Log.of("codec.process");

    /** What both ends must speak; a worker of another version is refused. */
    static final int PROTOCOL = 1;
    /** How many round trips the clocks are compared over: the quickest is kept. */
    private static final int CLOCK_ROUNDS = 7;

    /** The handshake: this side's protocol, process and clock; the worker answers with its own. */
    static final Op<long[], long[]> HELLO = Op.of("hello", Codec.LONGS, Codec.LONGS);

    private final Process process;
    private final Channel channel;
    private final String purpose;
    private volatile long offset;

    private Worker(Process process, Channel channel, String purpose) {
        this.process = process;
        this.channel = channel;
        this.purpose = purpose;
    }

    /**
     * Start a worker for {@code purpose} (what its log lines and its death are said as), answering what it asks with
     * {@code handlers}, and shake hands with it. {@link WorkerUnavailable} if it cannot be started or does not answer.
     */
    public static Worker start(String purpose, Handlers handlers) {
        // Ready for the sections it will share with this process (Linux receives them on a socket) before it is told
        // this process's id, in the handshake.
        dev.vexelray.os.Section.ready();
        List<String> command = WorkerCommand.resolve();
        Process p;
        try {
            p = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        } catch (IOException e) {
            throw new WorkerUnavailable("the decoder worker would not start (" + command.getFirst() + "): "
                    + e.getMessage(), e);
        }
        Channel c = new Channel(purpose, p.getInputStream(), p.getOutputStream(), p.toHandle(), handlers);
        Worker w = new Worker(p, c, purpose);
        c.expectPreamble();
        c.start();
        try {
            w.shakeHands();
        } catch (WorkerGone | RemoteFailure e) {
            w.close();
            throw new WorkerUnavailable("the decoder worker (" + command.getFirst() + ") did not answer as one: "
                    + e.getMessage() + w.exit(), e);
        }
        LOG.info("{}: a decoder worker, process {}, its clock {} ns from this one's", purpose, p.pid(), w.offset);
        return w;
    }

    private void shakeHands() {
        long best = Long.MAX_VALUE;
        for (int i = 0; i < CLOCK_ROUNDS; i++) {
            long sent = System.nanoTime();
            long[] answer = channel.call(HELLO, new long[] {PROTOCOL, ProcessHandle.current().pid(), sent});
            long back = System.nanoTime();
            if (answer.length < 3 || answer[0] != PROTOCOL) {
                throw new RemoteFailure("it speaks version " + (answer.length > 0 ? answer[0] : -1)
                        + " of the protocol, and this application " + PROTOCOL);
            }
            if (back - sent < best) {
                best = back - sent;
                offset = answer[2] - (sent + (back - sent) / 2);
            }
        }
    }

    /** The channel to it: what to call and tell it on. */
    public Channel channel() {
        return channel;
    }

    /** Its process. */
    public ProcessHandle process() {
        return process.toHandle();
    }

    /** A moment on the worker's {@code System.nanoTime}, on this process's, good to half the quickest round trip. */
    public long toApp(long workerNanos) {
        return workerNanos - offset;
    }

    /** A moment on this process's {@code System.nanoTime}, on the worker's. */
    public long toWorker(long appNanos) {
        return appNanos + offset;
    }

    /** Be told, once, how it ended: how its pipe ended, and its exit code once the process has one. */
    public void onGone(Consumer<String> listener) {
        channel.onGone(how -> listener.accept(how + exit()));
    }

    /** Whether it is gone. */
    public boolean gone() {
        return channel.gone() != null;
    }

    /** ", exit code 0xC0000374" once it has exited (waiting a moment for it to), else nothing. */
    String exit() {
        try {
            if (process.waitFor(2, TimeUnit.SECONDS)) {
                int code = process.exitValue();
                return ", exit code " + (code < 0 || code > 255
                        ? "0x" + Integer.toHexString(code).toUpperCase(Locale.ROOT) : Integer.toString(code));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return "";
    }

    /** End it: its input closed, which it ends on; killed if it has not a moment later. Idempotent. */
    @Override
    public void close() {
        channel.close();
        try {
            if (!process.waitFor(2, TimeUnit.SECONDS)) {
                process.destroyForcibly();
            }
        } catch (InterruptedException e) {
            process.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public String toString() {
        return "Worker[" + purpose + ", process " + process.pid() + (gone() ? ", gone" : "") + "]";
    }
}
