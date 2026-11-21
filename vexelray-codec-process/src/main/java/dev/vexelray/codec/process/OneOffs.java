package dev.vexelray.codec.process;

import sibarum.probe.Log;

import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Every one-off decode the application asks for (a poster, a probe, a picture), answered by one worker shared by them
 * all, started the first time one is asked and again whenever it dies. What {@code Videos}, {@code Sounds} and
 * {@code Pictures} call; an application calls those.
 *
 * <p><b>When the worker dies, only the request that killed it goes unanswered</b> (Rasterware's FN-47, 8). Every request
 * that was in flight is asked again of a fresh worker, alone: while it runs, nothing else does. One that the fresh
 * worker dies on too, alone, is the one that kills it, and is answered as a file that will not decode ({@code failed});
 * the rest are answered as usual. So stepping through a folder where one video crashes the decoder costs that video,
 * and the pictures read beside it come back.
 *
 * <p><b>A worker that cannot be started</b> answers nothing: each request is answered with why ({@code failed}), as one
 * would be with a native library missing, and the next request tries again.
 */
public final class OneOffs {

    private static final Log LOG = Log.of("codec.process");
    private static final OneOffs SHARED = new OneOffs("one-off decodes");

    private final String purpose;
    /** Shared by requests made together; held alone by a request asked again after a death. */
    private final ReentrantReadWriteLock turns = new ReentrantReadWriteLock(true);
    private Worker worker;
    /** The last reason no worker could be started, said once. */
    private volatile String unavailable;

    /** A file's reason when no worker can be started: the full reason is in the log. */
    public static final String UNAVAILABLE = "the decoder is unavailable";
    /** A file's reason when it is the one the decoder crashed on. */
    public static final String CRASHED = "the decoder crashed on it";

    OneOffs(String purpose) {
        this.purpose = purpose;
    }

    /** Ask {@code op} of the shared worker; {@code failed} is the answer, given why, when there can be none. */
    public static <A, R> R call(Op<A, R> op, A args, Function<String, R> failed) {
        return SHARED.ask(op, args, null, failed);
    }

    /** {@link #call}, for a progressive {@code op}: what it says along the way goes to {@code progress}. */
    public static <A, P, R> R call(Op<A, R> op, A args, Consumer<P> progress, Function<String, R> failed) {
        return SHARED.ask(op, args, progress, failed);
    }

    <A, P, R> R ask(Op<A, R> op, A args, Consumer<P> progress, Function<String, R> failed) {
        boolean alone = false;
        while (true) {
            Lock turn = alone ? turns.writeLock() : turns.readLock();
            turn.lock();
            try {
                Worker w;
                try {
                    w = worker();
                } catch (WorkerUnavailable e) {
                    // Said in full once per reason, and as a file's reason short, as a missing library's would be.
                    if (!e.getMessage().equals(unavailable)) {
                        unavailable = e.getMessage();
                        LOG.warn("{}: no decoder: {}", purpose, unavailable);
                    }
                    return failed.apply(UNAVAILABLE);
                }
                try {
                    return w.channel().call(op, args, progress);
                } catch (RemoteFailure e) {
                    LOG.warn("{}: {} failed in the worker: {}", purpose, op.name(), e.getMessage());
                    return failed.apply("does not decode");
                } catch (WorkerGone e) {
                    if (alone) {
                        LOG.warn("{}: the decoder worker died on {} alone ({}): it is the one that kills it",
                                purpose, op.name(), e.getMessage() + w.exit());
                        return failed.apply(CRASHED);
                    }
                    LOG.warn("{}: the decoder worker died with {} in flight ({}): asked again, alone",
                            purpose, op.name(), e.getMessage() + w.exit());
                    alone = true;
                }
            } finally {
                turn.unlock();
            }
        }
    }

    /** The worker, started now if there is none or it is gone. */
    private synchronized Worker worker() {
        if (worker == null || worker.gone()) {
            worker = Worker.start(purpose, new Handlers());
        }
        return worker;
    }

    /** End the shared worker; the next request starts another. For a test, and for an application closing. */
    public static void close() {
        SHARED.shut();
    }

    synchronized void shut() {
        if (worker != null) {
            worker.close();
            worker = null;
        }
    }
}
