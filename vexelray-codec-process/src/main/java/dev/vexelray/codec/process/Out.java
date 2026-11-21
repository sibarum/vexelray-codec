package dev.vexelray.codec.process;

import dev.vexelray.os.Section;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * A message's body being written: values in the order a {@link Codec} reads them back. Big-endian, strings as UTF-8
 * with their length first, nothing padded.
 *
 * <p><b>Large bytes go through shared memory</b> ({@link #blob}): a picture's pixels are put in a {@link Section} the
 * other side maps, and only its handle crosses the pipe, rather than tens of megabytes pushed through it a few
 * kilobytes at a time. Where sections cannot be handed on (Linux, for now) they cross the pipe.
 */
public final class Out {

    /** Bytes at least this long go through a section, where one can be handed to the other side. */
    static final int BLOB_SECTION = 256 * 1024;

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream(256);
    private final DataOutputStream data = new DataOutputStream(bytes);
    private final ProcessHandle peer;

    /** A body for {@code peer}, the process that will read it: what a large blob's section is handed to. */
    Out(ProcessHandle peer) {
        this.peer = peer;
    }

    public void bool(boolean v) throws IOException {
        data.writeBoolean(v);
    }

    public void i32(int v) throws IOException {
        data.writeInt(v);
    }

    public void i64(long v) throws IOException {
        data.writeLong(v);
    }

    public void f32(float v) throws IOException {
        data.writeFloat(v);
    }

    public void f64(double v) throws IOException {
        data.writeDouble(v);
    }

    /** A string, or null. */
    public void string(String s) throws IOException {
        if (s == null) {
            data.writeInt(-1);
            return;
        }
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        data.writeInt(b.length);
        data.write(b);
    }

    /** A path, or null, as its string. */
    public void path(Path p) throws IOException {
        string(p == null ? null : p.toString());
    }

    /** Ints, or null. */
    public void ints(int[] v) throws IOException {
        if (v == null) {
            data.writeInt(-1);
            return;
        }
        data.writeInt(v.length);
        for (int x : v) {
            data.writeInt(x);
        }
    }

    /** Longs, or null. */
    public void longs(long[] v) throws IOException {
        if (v == null) {
            data.writeInt(-1);
            return;
        }
        data.writeInt(v.length);
        for (long x : v) {
            data.writeLong(x);
        }
    }

    /** A few bytes, or null, in the message itself. */
    public void bytes(byte[] v) throws IOException {
        if (v == null) {
            data.writeInt(-1);
            return;
        }
        data.writeInt(v.length);
        data.write(v);
    }

    /**
     * Bytes, or null, through a {@link Section} handed to the reader when they are large and sections can be handed
     * on, else in the message. One copy in, one out, either way; the section's pages are freed once the reader has
     * copied them out and closed it.
     */
    public void blob(byte[] v) throws IOException {
        if (v == null || v.length < BLOB_SECTION || peer == null || !Section.supported()) {
            data.writeByte(0);
            bytes(v);
            return;
        }
        Section s = Section.create(v.length);
        long handle;
        try {
            MemorySegment.copy(MemorySegment.ofArray(v), 0, s.memory(), 0, v.length);
            handle = s.shareWith(peer);
        } catch (UnsupportedOperationException e) {
            s.close();
            data.writeByte(0);
            bytes(v);
            return;
        } finally {
            if (!s.closed()) {
                s.close();   // the reader holds the pages now, through the handle it was given
            }
        }
        data.writeByte(1);
        data.writeLong(handle);
        data.writeLong(s.bytes());
        data.writeInt(v.length);
    }

    /** What has been written. */
    byte[] toBytes() {
        return bytes.toByteArray();
    }
}
