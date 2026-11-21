package dev.vexelray.codec.process;

/**
 * Something one side asks the other and waits for: a name both sides know it by, how its arguments and its answer
 * cross, and, for a request that says something before it is done (a slideshow's first frame), how that crosses.
 *
 * @param name     unique among the ops of one {@link Handlers}
 * @param args     its arguments
 * @param result   its answer
 * @param progress what it says along the way, or null for an op that says nothing until it answers
 */
public record Op<A, R>(String name, Codec<A> args, Codec<R> result, Codec<?> progress) {

    /** An op that answers once, and says nothing before. */
    public static <A, R> Op<A, R> of(String name, Codec<A> args, Codec<R> result) {
        return new Op<>(name, args, result, null);
    }

    /** An op that may say things of {@code progress} before it answers. */
    public static <A, P, R> Op<A, R> progressive(String name, Codec<A> args, Codec<P> progress, Codec<R> result) {
        return new Op<>(name, args, result, progress);
    }
}
