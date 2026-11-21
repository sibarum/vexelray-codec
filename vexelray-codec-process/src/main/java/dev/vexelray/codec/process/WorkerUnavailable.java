package dev.vexelray.codec.process;

/**
 * No worker could be started: its executable is missing, would not start, or did not answer as a worker. The message
 * names what is missing, as a missing native library's would. There is no decoding in the application's own process to
 * fall back on (Rasterware's FN-47, 4): a silent fallback would hide the loss of the one thing the worker is for.
 */
public final class WorkerUnavailable extends RuntimeException {

    public WorkerUnavailable(String message) {
        super(message);
    }

    public WorkerUnavailable(String message, Throwable cause) {
        super(message, cause);
    }
}
