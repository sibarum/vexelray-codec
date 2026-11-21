package dev.vexelray.codec.process;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * What one side of a {@link Channel} answers: each {@link Op} it is asked, and each {@link Note} it is told, by name.
 * Filled before the channel starts and not changed after.
 *
 * <p><b>Where a handler runs.</b> {@link #on} runs it on the channel's reader, in the order the other side sent: for
 * what is quick and must stay in order (a feed's producer calls, a transport's commands), and it holds up everything
 * behind it. {@link #pooled} runs it on a thread of its own, so a decode that takes a second answers when it is done
 * while others are answered meanwhile: for one-off decodes.
 */
public final class Handlers {

    /** One request or note to answer: its body to read, and, for a request, the reply to send. */
    interface Handler {
        void handle(Channel.Call call);
    }

    private final Map<String, Handler> byName = new HashMap<>();
    private ExecutorService pool;

    /** Answer {@code op} with {@code answer}, on the channel's reader. */
    public <A, R> Handlers on(Op<A, R> op, Function<A, R> answer) {
        return add(op.name(), call -> call.answer(op, answer.apply(call.read(op.args()))));
    }

    /** Answer {@code op} with {@code answer}, on a thread of its own. */
    public <A, R> Handlers pooled(Op<A, R> op, Function<A, R> answer) {
        return add(op.name(), call -> {
            A args = call.read(op.args());
            pool().execute(() -> call.run(() -> call.answer(op, answer.apply(args))));
        });
    }

    /**
     * Answer a {@linkplain Op#progressive progressive} {@code op} on a thread of its own, {@code answer} given what to
     * say along the way.
     */
    @SuppressWarnings("unchecked")
    public <A, P, R> Handlers pooled(Op<A, R> op, BiFunction<A, Consumer<P>, R> answer) {
        if (op.progress() == null) {
            throw new IllegalArgumentException(op.name() + " says nothing along the way");
        }
        Codec<P> progress = (Codec<P>) op.progress();
        return add(op.name(), call -> {
            A args = call.read(op.args());
            pool().execute(() -> call.run(() -> call.answer(op, answer.apply(args, p -> call.progress(progress, p)))));
        });
    }

    /** Hear {@code note} with {@code heard}, on the channel's reader. */
    public <A> Handlers on(Note<A> note, Consumer<A> heard) {
        return add(note.name(), call -> heard.accept(call.read(note.args())));
    }

    private Handlers add(String name, Handler h) {
        if (byName.putIfAbsent(name, h) != null) {
            throw new IllegalStateException("two handlers for " + name);
        }
        return this;
    }

    Handler get(String name) {
        return byName.get(name);
    }

    private synchronized ExecutorService pool() {
        if (pool == null) {
            // Platform threads: a decoder's native code would pin a virtual one for as long as it runs anyway.
            pool = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().name("worker op ", 0).factory());
        }
        return pool;
    }
}
