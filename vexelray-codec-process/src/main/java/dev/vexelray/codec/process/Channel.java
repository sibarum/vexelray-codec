package dev.vexelray.codec.process;

import sibarum.probe.Log;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Two processes talking over a pair of pipes: either side {@linkplain #call calls} the other and waits for its answer,
 * or {@linkplain #tell tells} it something and goes on, and answers what it is asked with its {@link Handlers}. The
 * same on both sides, so a worker can ask the application something too (a feed's free slot) as the application asks
 * it for a decode.
 *
 * <p><b>On the wire</b>, frames: a length, then a kind (a call, its reply, a note, a call's progress), the call's
 * number, the op's name and the body. What one side sends arrives in order. One thread reads, and runs whatever
 * {@link Handlers#on} answers inline, in that order; {@link Handlers#pooled} answers on threads of their own.
 *
 * <p><b>Gone is final.</b> When the pipe ends (the process died, or closed it), every call waiting is ended with
 * {@link WorkerGone}, every later one at once, and whoever asked to be told ({@link #onGone}) is told, once.
 */
public final class Channel implements AutoCloseable {

    private static final Log LOG = Log.of("codec.process");

    private static final byte CALL = 1;
    private static final byte REPLY = 2;
    private static final byte NOTE = 3;
    private static final byte PROGRESS = 4;
    /** The largest frame read: past it the other side is taken to have gone wrong, and the channel ends. */
    private static final int MAX_FRAME = 512 * 1024 * 1024;

    private final String name;
    private final DataInputStream in;
    private final DataOutputStream out;
    private final ProcessHandle peer;
    private final Handlers handlers;
    private final Thread reader;
    private final AtomicLong ids = new AtomicLong();
    private final Map<Long, Pending> pending = new ConcurrentHashMap<>();
    private final List<Consumer<String>> goneListeners = new CopyOnWriteArrayList<>();
    private volatile String gone;

    /** A call sent and not answered: its answer to come, and what it says along the way. */
    private record Pending(CompletableFuture<In> answer, Consumer<In> progress) {
    }

    /**
     * A channel over {@code in} and {@code out}, answering with {@code handlers}, to {@code peer}, the process at the
     * other end (what a large blob's section is handed to; null when there is none to hand it to). Started by
     * {@link #start}.
     */
    public Channel(String name, InputStream in, OutputStream out, ProcessHandle peer, Handlers handlers) {
        this.name = name;
        this.in = new DataInputStream(new BufferedInputStream(in, 64 * 1024));
        this.out = new DataOutputStream(new BufferedOutputStream(out, 64 * 1024));
        this.peer = peer;
        this.handlers = handlers;
        this.reader = Thread.ofPlatform().daemon().name(name + " reader").unstarted(this::read);
    }

    /** Start reading, on a thread of its own. */
    public void start() {
        reader.start();
    }

    /** Read on the calling thread until the channel is gone: a worker's main, which has nothing else to do. */
    public void runHere() {
        read();
    }

    /** The process at the other end, or null. */
    public ProcessHandle peer() {
        return peer;
    }

    /** Ask {@code op} of the other side and wait for its answer. Throws {@link WorkerGone} if it goes first. */
    public <A, R> R call(Op<A, R> op, A args) {
        return call(op, args, null);
    }

    /**
     * Ask a {@linkplain Op#progressive progressive} {@code op}, handing whatever it says along the way to
     * {@code progress}, on this channel's reader, before the answer.
     */
    @SuppressWarnings("unchecked")
    public <A, P, R> R call(Op<A, R> op, A args, Consumer<P> progress) {
        long id = ids.incrementAndGet();
        Consumer<In> heard = progress == null || op.progress() == null ? null : body -> {
            try {
                progress.accept(((Codec<P>) op.progress()).read(body));
            } catch (IOException | RuntimeException e) {
                LOG.warn("{}: {} said something unreadable along the way: {}", name, op.name(), e.toString());
            }
        };
        byte[] body = encode(op.name(), op.args(), args);
        Pending p = new Pending(new CompletableFuture<>(), heard);
        pending.put(id, p);
        String g = gone;
        if (g != null) {
            pending.remove(id);
            throw new WorkerGone(g);
        }
        try {
            send(CALL, id, op.name(), body);
        } catch (IOException e) {
            ended("its pipe broke: " + e.getMessage());
        }
        In answer;
        try {
            answer = p.answer().get();
        } catch (InterruptedException e) {
            pending.remove(id);
            Thread.currentThread().interrupt();
            throw new WorkerGone("interrupted waiting for " + op.name());
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException r) {
                throw r;
            }
            throw new WorkerGone(e.getCause().toString());
        }
        try {
            R r = op.result().read(answer);
            if (!answer.done()) {
                throw new IOException("bytes left over");
            }
            return r;
        } catch (IOException e) {
            // An answer that does not read is the other side gone wrong: nothing it says after can be trusted.
            ended(op.name() + "'s answer did not read: " + e.getMessage());
            throw new WorkerGone(gone);
        }
    }

    /** Tell the other side {@code note} and go on. Nothing, if it is gone. */
    public <A> void tell(Note<A> note, A args) {
        if (gone != null) {
            return;
        }
        byte[] body = encode(note.name(), note.args(), args);
        try {
            send(NOTE, 0L, note.name(), body);
        } catch (IOException e) {
            ended("its pipe broke: " + e.getMessage());
        }
    }

    /** Be told, once, with how, when the channel is gone; at once if it is already. */
    public void onGone(Consumer<String> listener) {
        goneListeners.add(listener);
        String g = gone;
        if (g != null && goneListeners.remove(listener)) {
            listener.accept(g);
        }
    }

    /** How it ended, or null while it has not. */
    public String gone() {
        return gone;
    }

    /** End it from this side: the other side sees its pipe end. */
    @Override
    public void close() {
        try {
            out.close();
        } catch (IOException e) {
            // the other side is gone already
        }
        ended("closed");
    }

    // ------------------------------------------------------------------ the wire

    /**
     * {@code value}, written: a value its codec cannot write (a motion whose source has no name) is the caller's mistake,
     * {@link IllegalArgumentException}, and the channel goes on.
     */
    private <T> byte[] encode(String what, Codec<T> codec, T value) {
        try {
            return body(codec, value);
        } catch (IOException e) {
            throw new IllegalArgumentException(what + " cannot be sent: " + e.getMessage(), e);
        }
    }

    private <T> byte[] body(Codec<T> codec, T value) throws IOException {
        Out o = new Out(peer);
        codec.write(o, value);
        return o.toBytes();
    }

    private void send(byte kind, long id, String op, byte[] body) throws IOException {
        ByteArrayOutputStream head = new ByteArrayOutputStream(64);
        DataOutputStream h = new DataOutputStream(head);
        h.writeByte(kind);
        h.writeLong(id);
        byte[] n = op == null ? new byte[0] : op.getBytes(StandardCharsets.UTF_8);
        h.writeShort(n.length);
        h.write(n);
        synchronized (out) {
            out.writeInt(head.size() + body.length);
            head.writeTo(out);
            out.write(body);
            out.flush();
        }
    }

    /**
     * What a worker writes before its first frame, and what the application's side reads up to: a JVM prints to its
     * standard output before the worker's main runs (a profiler's "Started recording"), which is the channel's pipe, so
     * whatever comes before this is said in the log and skipped, never read as a frame.
     */
    static final byte[] PREAMBLE = {0, 'V', 'X', 'D', 'W', 1};
    /** The most bytes skipped before the preamble: past it the other end is not a worker. */
    private static final int MAX_BEFORE_PREAMBLE = 1 << 20;

    /** Read past whatever comes before the {@link #PREAMBLE}, saying it in the log. The application's side. */
    private volatile boolean syncs;

    /** This side reads up to the other's {@link #PREAMBLE} first: a worker's application end. Before {@link #start}. */
    void expectPreamble() {
        syncs = true;
    }

    /** Write the {@link #PREAMBLE}: a worker's first bytes. */
    void sayPreamble() throws IOException {
        synchronized (out) {
            out.write(PREAMBLE);
            out.flush();
        }
    }

    private void skipToPreamble() throws IOException {
        ByteArrayOutputStream before = new ByteArrayOutputStream();
        int matched = 0;
        while (matched < PREAMBLE.length) {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("its pipe ended before it said it was a worker: " + before);
            }
            if (b == (PREAMBLE[matched] & 0xFF)) {
                matched++;
                continue;
            }
            before.write(PREAMBLE, 0, matched);
            matched = b == PREAMBLE[0] ? 1 : 0;
            if (matched == 0) {
                before.write(b);
            }
            if (before.size() > MAX_BEFORE_PREAMBLE) {
                throw new IOException("a megabyte said before it said it was a worker");
            }
        }
        if (before.size() > 0) {
            LOG.info("{} said before its first frame: {}", name, before.toString(StandardCharsets.UTF_8).strip());
        }
    }

    private void read() {
        String how = "its pipe ended";
        try {
            if (syncs) {
                skipToPreamble();
            }
            while (true) {
                int length = in.readInt();
                if (length < 11 || length > MAX_FRAME) {
                    how = "a frame of " + length + " bytes";
                    break;
                }
                byte kind = in.readByte();
                long id = in.readLong();
                int n = in.readUnsignedShort();
                byte[] op = new byte[n];
                in.readFully(op);
                byte[] body = new byte[length - 11 - n];
                in.readFully(body);
                dispatch(kind, id, new String(op, StandardCharsets.UTF_8), body);
            }
        } catch (EOFException e) {
            how = "its pipe ended";
        } catch (IOException e) {
            how = "its pipe broke: " + e.getMessage();
        } catch (RuntimeException e) {
            how = "it said something this side could not read: " + e;
            LOG.warn("{}: {}", name, how);
        }
        ended(how);
    }

    private void dispatch(byte kind, long id, String op, byte[] body) throws IOException {
        if (kind == CALL || kind == NOTE) {
            Handlers.Handler h = handlers.get(op);
            Call call = new Call(id, kind == CALL, op, new In(body));
            if (h == null) {
                call.fail("this side has no " + op);
                return;
            }
            call.run(() -> h.handle(call));
        } else if (kind == REPLY) {
            Pending p = pending.remove(id);
            if (p == null) {
                return;   // asked by a caller that gave up waiting
            }
            In b = new In(body);
            if (b.bool()) {
                p.answer().complete(b);
            } else {
                p.answer().completeExceptionally(new RemoteFailure(b.string()));
            }
        } else if (kind == PROGRESS) {
            Pending p = pending.get(id);
            if (p != null && p.progress() != null) {
                p.progress().accept(new In(body));
            }
        } else {
            throw new IOException("a frame of kind " + kind);
        }
    }

    private void ended(String how) {
        synchronized (this) {
            if (gone != null) {
                return;
            }
            gone = how;
        }
        for (Pending p : pending.values()) {
            p.answer().completeExceptionally(new WorkerGone(how));
        }
        pending.clear();
        try {
            out.close();
        } catch (IOException e) {
            // gone already
        }
        for (Consumer<String> l : goneListeners) {
            if (goneListeners.remove(l)) {
                l.accept(how);
            }
        }
    }

    @Override
    public String toString() {
        return "Channel[" + name + (gone != null ? ", gone: " + gone : "") + "]";
    }

    /** One call or note to answer, as a handler sees it. */
    final class Call {
        private final long id;
        private final boolean replies;
        private final String op;
        private final In body;
        private boolean answered;

        Call(long id, boolean replies, String op, In body) {
            this.id = id;
            this.replies = replies;
            this.op = op;
            this.body = body;
        }

        <A> A read(Codec<A> codec) {
            try {
                return codec.read(body);
            } catch (IOException e) {
                throw new IllegalArgumentException(op + "'s arguments did not read: " + e.getMessage(), e);
            }
        }

        <R> void answer(Op<?, R> o, R value) {
            if (!replies || answered) {
                return;
            }
            answered = true;
            try {
                Out b = new Out(peer);
                b.bool(true);
                o.result().write(b, value);
                send(REPLY, id, null, b.toBytes());
            } catch (IOException e) {
                ended("its pipe broke: " + e.getMessage());
            }
        }

        <P> void progress(Codec<P> codec, P value) {
            try {
                send(PROGRESS, id, null, body(codec, value));
            } catch (IOException e) {
                ended("its pipe broke: " + e.getMessage());
            }
        }

        void fail(String why) {
            if (!replies || answered) {
                LOG.warn("{}: {} failed: {}", name, op, why);
                return;
            }
            answered = true;
            try {
                Out b = new Out(peer);
                b.bool(false);
                b.string(why);
                send(REPLY, id, null, b.toBytes());
            } catch (IOException e) {
                ended("its pipe broke: " + e.getMessage());
            }
        }

        /** Run {@code r}, answering with what it threw if it throws. */
        void run(Runnable r) {
            try {
                r.run();
            } catch (RuntimeException | Error e) {
                fail(e.toString());
                if (e instanceof Error err && !(err instanceof OutOfMemoryError) && !(err instanceof LinkageError)) {
                    throw err;
                }
            }
        }
    }
}
