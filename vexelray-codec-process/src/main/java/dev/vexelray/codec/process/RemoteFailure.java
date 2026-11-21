package dev.vexelray.codec.process;

/** What was asked threw on the other side: its message, as that side said it. The other side is still there. */
public final class RemoteFailure extends RuntimeException {

    public RemoteFailure(String message) {
        super(message);
    }
}
