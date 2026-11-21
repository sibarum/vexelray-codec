package dev.vexelray.codec.process;

import dev.vexelray.os.Section;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

/**
 * A message's body being read, in the order its {@link Out} wrote it. Lengths are checked against what is left, so a
 * message from a worker gone wrong fails to read rather than asking for a gigabyte.
 */
public final class In {

    private final byte[] body;
    private final DataInputStream data;

    In(byte[] body) {
        this.body = body;
        this.data = new DataInputStream(new ByteArrayInputStream(body));
    }

    public boolean bool() throws IOException {
        return data.readBoolean();
    }

    public int i32() throws IOException {
        return data.readInt();
    }

    public long i64() throws IOException {
        return data.readLong();
    }

    public float f32() throws IOException {
        return data.readFloat();
    }

    public double f64() throws IOException {
        return data.readDouble();
    }

    /** A count of things to follow, each at least a byte: checked against what is left. */
    public int count() throws IOException {
        return length(1, false);
    }

    private int length(int unit, boolean nullable) throws IOException {
        int n = data.readInt();
        if (n == -1 && nullable) {
            return -1;
        }
        if (n < 0 || (long) n * unit > data.available()) {
            throw new IOException("a length of " + n + " with " + data.available() + " bytes left");
        }
        return n;
    }

    /** A string, or null. */
    public String string() throws IOException {
        int n = length(1, true);
        if (n < 0) {
            return null;
        }
        byte[] b = new byte[n];
        data.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    /** A path, or null. */
    public Path path() throws IOException {
        String s = string();
        return s == null ? null : Path.of(s);
    }

    public int[] ints() throws IOException {
        int n = length(4, true);
        if (n < 0) {
            return null;
        }
        int[] v = new int[n];
        for (int i = 0; i < n; i++) {
            v[i] = data.readInt();
        }
        return v;
    }

    public long[] longs() throws IOException {
        int n = length(8, true);
        if (n < 0) {
            return null;
        }
        long[] v = new long[n];
        for (int i = 0; i < n; i++) {
            v[i] = data.readLong();
        }
        return v;
    }

    public byte[] bytes() throws IOException {
        int n = length(1, true);
        if (n < 0) {
            return null;
        }
        byte[] b = new byte[n];
        data.readFully(b);
        return b;
    }

    /** Bytes {@link Out#blob} wrote: from the message, or copied out of the section it was handed and closed. */
    public byte[] blob() throws IOException {
        if (data.readByte() == 0) {
            return bytes();
        }
        long handle = data.readLong();
        long size = data.readLong();
        int n = data.readInt();
        Section s = Section.adopt(handle, size);
        try {
            if (n < 0 || n > s.bytes()) {
                throw new IOException(n + " bytes in a section of " + s.bytes());
            }
            byte[] b = new byte[n];
            MemorySegment.copy(s.memory(), 0, MemorySegment.ofArray(b), 0, n);
            return b;
        } finally {
            s.close();
        }
    }

    /** Whether all of it was read: a codec that reads less than was written is out of step with its writer. */
    boolean done() throws IOException {
        return data.available() == 0;
    }

    int size() {
        return body.length;
    }
}
