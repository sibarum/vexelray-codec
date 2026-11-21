package dev.vexelray.codec.audio;

import dev.vexelray.codec.process.Codec;
import dev.vexelray.codec.process.Handlers;
import dev.vexelray.codec.process.In;
import dev.vexelray.codec.process.Op;
import dev.vexelray.codec.process.Out;
import dev.vexelray.codec.process.WorkerOps;

import java.io.IOException;
import java.nio.file.Path;

/**
 * What the decoder worker does for {@link Sounds}: a probe and FFmpeg's version, through FFmpeg's native code, so a file
 * that crashes it costs that file (Rasterware's FN-47). The worker's, found by its {@link java.util.ServiceLoader}; an
 * application calls {@link Sounds}.
 */
public final class SoundOps implements WorkerOps {

    /** What a probe makes of a file. */
    public static final Codec<Sounded> SOUNDED = new Codec<>() {
        @Override
        public void write(Out out, Sounded s) throws IOException {
            out.path(s.path());
            out.bool(s.sound());
            out.string(s.identity());
        }

        @Override
        public Sounded read(In in) throws IOException {
            return new Sounded(in.path(), in.bool(), in.string());
        }
    };

    static final Op<Path, Sounded> PROBE = Op.of("sound.probe", Codec.PATH, SOUNDED);
    static final Op<Void, String> DECODER = Op.of("sound.decoder", Codec.VOID, Codec.STRING);

    public SoundOps() {
    }

    @Override
    public void register(Handlers handlers) {
        handlers.pooled(PROBE, Sounds::probeHere);
        handlers.pooled(DECODER, v -> Sounds.decoderHere());
    }
}
