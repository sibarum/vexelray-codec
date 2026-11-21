package dev.vexelray.codec.video;

import dev.vexelray.codec.image.Decoded;
import dev.vexelray.codec.image.Picture;
import dev.vexelray.codec.image.PictureWire;
import dev.vexelray.codec.process.Codec;
import dev.vexelray.codec.process.Handlers;
import dev.vexelray.codec.process.In;
import dev.vexelray.codec.process.Op;
import dev.vexelray.codec.process.Out;
import dev.vexelray.codec.process.WorkerOps;

import java.io.IOException;
import java.nio.file.Path;

/**
 * What the decoder worker does for {@link Videos}: a poster, a probe, a slideshow and FFmpeg's version, every one
 * through FFmpeg's native decoders, so one that crashes costs that file and not the application (Rasterware's FN-46 and
 * FN-47). The worker's, found by its {@link java.util.ServiceLoader}; an application calls {@link Videos}. And how a
 * video's values cross ({@link #VIDEO_FILE}, {@link #PROBED}).
 */
public final class VideoOps implements WorkerOps {

    static {
        // A video's motion crosses to the worker and back by its source's name.
        PictureWire.name(Footage.NAME, Footage.SOURCE);
    }

    record Poster(Path path, int side, boolean plays) {
    }

    record Slides(Path path, int count, int side, int millis) {
    }

    /** What a slideshow says before it is done: its first frame, a still, and what the file is. */
    record First(String identity, Picture picture) {
    }

    /** A video that plays, as values. */
    public static final Codec<VideoFile> VIDEO_FILE = new Codec<>() {
        @Override
        public void write(Out out, VideoFile v) throws IOException {
            PictureWire.STAMP.write(out, v.stamp());
            out.i32(v.side());
            out.i32(v.width());
            out.i32(v.height());
            out.i64(v.durationMicros());
            out.f64(v.frameRate());
            out.bool(v.sound());
            out.string(v.identity());
        }

        @Override
        public VideoFile read(In in) throws IOException {
            return new VideoFile(PictureWire.STAMP.read(in), in.i32(), in.i32(), in.i32(), in.i64(), in.f64(),
                    in.bool(), in.string());
        }
    };

    /** What a probe makes of a file. */
    public static final Codec<Probed> PROBED = new Codec<>() {
        private final Codec<java.util.Optional<VideoFile>> video = Codec.optional(VIDEO_FILE);

        @Override
        public void write(Out out, Probed p) throws IOException {
            out.path(p.path());
            video.write(out, p.video());
            out.string(p.identity());
        }

        @Override
        public Probed read(In in) throws IOException {
            return new Probed(in.path(), video.read(in), in.string());
        }
    };

    static final Op<Poster, Decoded> POSTER = Op.of("video.poster", new Codec<>() {
        @Override
        public void write(Out out, Poster p) throws IOException {
            out.path(p.path());
            out.i32(p.side());
            out.bool(p.plays());
        }

        @Override
        public Poster read(In in) throws IOException {
            return new Poster(in.path(), in.i32(), in.bool());
        }
    }, PictureWire.DECODED);

    static final Op<Poster, Probed> PROBE = Op.of("video.probe", POSTER.args(), PROBED);

    static final Op<Slides, Decoded> SLIDES = Op.progressive("video.slides", new Codec<>() {
        @Override
        public void write(Out out, Slides s) throws IOException {
            out.path(s.path());
            out.i32(s.count());
            out.i32(s.side());
            out.i32(s.millis());
        }

        @Override
        public Slides read(In in) throws IOException {
            return new Slides(in.path(), in.i32(), in.i32(), in.i32());
        }
    }, new Codec<First>() {
        @Override
        public void write(Out out, First f) throws IOException {
            out.string(f.identity());
            PictureWire.PICTURE.write(out, f.picture());
        }

        @Override
        public First read(In in) throws IOException {
            return new First(in.string(), PictureWire.PICTURE.read(in));
        }
    }, PictureWire.DECODED);

    static final Op<Void, String> DECODER = Op.of("video.decoder", Codec.VOID, Codec.STRING);

    public VideoOps() {
    }

    @Override
    public void register(Handlers handlers) {
        handlers.pooled(POSTER, p -> Videos.posterHere(p.path(), p.side(), p.plays()));
        handlers.pooled(PROBE, p -> Videos.probeHere(p.path(), p.side()));
        handlers.<Slides, First, Decoded>pooled(SLIDES, (s, say) -> Videos.slidesHere(s.path(), s.count(), s.side(),
                s.millis(), (identity, first) -> say.accept(new First(identity, first))));
        handlers.pooled(DECODER, v -> Videos.decoderHere());
    }
}
