package dev.vexelray.codec.image;

import dev.vexelray.codec.process.Codec;
import dev.vexelray.codec.process.Handlers;
import dev.vexelray.codec.process.In;
import dev.vexelray.codec.process.Op;
import dev.vexelray.codec.process.Out;
import dev.vexelray.codec.process.WorkerOps;

import java.io.IOException;
import java.nio.file.Path;

/**
 * What the decoder worker does for {@link Pictures}: every decode through imagelib, whose decoders are native code, so
 * one that crashes costs that file (Rasterware's FN-47, 1). The worker's, found by its {@link java.util.ServiceLoader};
 * an application calls {@link Pictures}.
 */
public final class PictureOps implements WorkerOps {

    /** A file's first bytes, its size and the sides asked for: {@link Pictures#decode(Path, byte[], long, int...)}. */
    record File(Path path, byte[] sample, long size, int[] sides) {
    }

    /** Bytes in hand, their name and the sides asked for: {@link Pictures#of(String, byte[], int...)}. */
    record Bytes(String name, byte[] bytes, int[] sides) {
    }

    static final Op<File, Decoded> FILE = Op.of("picture.file", new Codec<>() {
        @Override
        public void write(Out out, File f) throws IOException {
            out.path(f.path());
            out.bytes(f.sample());
            out.i64(f.size());
            out.ints(f.sides());
        }

        @Override
        public File read(In in) throws IOException {
            return new File(in.path(), in.bytes(), in.i64(), in.ints());
        }
    }, PictureWire.DECODED);

    static final Op<Bytes, Decoded> BYTES = Op.of("picture.bytes", new Codec<>() {
        @Override
        public void write(Out out, Bytes b) throws IOException {
            out.string(b.name());
            out.blob(b.bytes());
            out.ints(b.sides());
        }

        @Override
        public Bytes read(In in) throws IOException {
            return new Bytes(in.string(), in.blob(), in.ints());
        }
    }, PictureWire.DECODED);

    public PictureOps() {
    }

    @Override
    public void register(Handlers handlers) {
        handlers.pooled(FILE, f -> Pictures.decodeHere(f.path(), f.sample(), f.size(), f.sides()));
        handlers.pooled(BYTES, b -> Pictures.ofHere(b.name(), b.bytes(), b.sides()));
    }
}
