package dev.vexelray.codec.process;

/**
 * Something one side tells the other and does not wait on: a feed's time, a transport bar's readouts. What one side
 * sends arrives in the order it was sent, notes and calls alike.
 */
public record Note<A>(String name, Codec<A> args) {

    public static <A> Note<A> of(String name, Codec<A> args) {
        return new Note<>(name, args);
    }
}
