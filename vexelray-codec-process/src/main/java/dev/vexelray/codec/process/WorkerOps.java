package dev.vexelray.codec.process;

/**
 * What a codec module's worker does: its ops, registered on the worker's {@link Handlers} as the worker starts. Found
 * with {@link java.util.ServiceLoader} on the worker's class path (each module lists its own in
 * {@code META-INF/services}), so the worker does whatever the codec modules beside it do, and its main names none of
 * them. The worker's, never the application's: an application calls {@code Videos}, {@code Pictures} and the rest,
 * which ask the worker.
 */
public interface WorkerOps {

    void register(Handlers handlers);

    /**
     * The channel the worker talks to the application on, once it is made, before anything is read from it: for ops
     * that call the application back (a playback's feed). Nothing by default.
     */
    default void connected(Channel channel) {
    }
}
