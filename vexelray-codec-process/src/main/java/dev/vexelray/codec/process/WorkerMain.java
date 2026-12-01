package dev.vexelray.codec.process;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ServiceLoader;

/**
 * The decoder worker: a process that does what the application asks of the codecs and nothing else, so a native decoder
 * that corrupts its heap ends this process and not the application's (Rasterware's FN-47). Started by {@link Worker};
 * never by hand.
 *
 * <p>It talks over its standard input and output, which are the {@link Channel}'s alone: anything else this process
 * prints goes to standard error, which the application passes on. It does what each codec module beside it says
 * ({@link WorkerOps}, found with {@link java.util.ServiceLoader}), answers the handshake, and ends when its input does,
 * which is when the application closes it or dies itself, so a worker never outlives its application.
 */
public final class WorkerMain {

    private WorkerMain() {
    }

    public static void main(String[] args) {
        OutputStream wire = new FileOutputStream(FileDescriptor.out);
        System.setOut(System.err);   // the channel's alone from here: a stray print would be read as a frame
        // Ready for the sections the application shares (Linux receives them on a socket) before the handshake tells
        // it this process's id: its first message after may hand one over.
        dev.vexelray.os.Section.ready();
        Handlers handlers = new Handlers();
        handlers.on(Worker.HELLO, hello -> new long[] {Worker.PROTOCOL, ProcessHandle.current().pid(), System.nanoTime()});
        java.util.List<WorkerOps> all = new java.util.ArrayList<>();
        for (WorkerOps ops : ServiceLoader.load(WorkerOps.class)) {
            ops.register(handlers);
            all.add(ops);
        }
        Channel channel = new Channel("decoder worker", System.in, wire,
                ProcessHandle.current().parent().orElse(null), handlers);
        all.forEach(ops -> ops.connected(channel));
        try {
            channel.sayPreamble();
        } catch (java.io.IOException e) {
            System.exit(0);   // no application to talk to
        }
        channel.runHere();
        // The application closed it, or is gone. Whatever native threads a decoder left running end with the process.
        System.exit(0);
    }
}
