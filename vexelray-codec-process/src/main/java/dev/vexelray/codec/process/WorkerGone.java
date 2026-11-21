package dev.vexelray.codec.process;

/**
 * The other side is gone: its process ended (a crash, a kill, a close) or its pipe broke, so nothing asked of it will
 * be answered. Every call waiting on it ends with this, saying how it ended where that is known.
 */
public final class WorkerGone extends RuntimeException {

    public WorkerGone(String how) {
        super(how);
    }
}
