package dev.vexelray.codec.image;

import dev.vexelray.codec.process.Codec;
import dev.vexelray.codec.process.In;
import dev.vexelray.codec.process.Out;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * How this module's values cross between the application and the decoder worker (vexelray-codec-process): a
 * {@link Decoded}, its {@link Picture}s, their {@link Motion} and {@link Stamp}. Field by field, as each record is, with
 * a picture's pixels through shared memory. For the codec modules and the worker; an application never needs it.
 *
 * <p><b>A motion's source crosses by name.</b> What opens a file that plays is code, which cannot cross; its name can,
 * and each side has the same sources under the same names: {@link Motion#ANIMATION} as {@code animation} here, and a
 * video's as {@code footage}, named by vexelray-codec-video ({@link #name}). A motion whose source has no name cannot
 * cross, and says so.
 *
 * <p><b>What a picture is keyed by, and comes from,</b> is a file's {@link Stamp} or {@link Path}, or a name: the
 * sources a decode has. An SDG drawing never crosses, since it is read in the application (it is Java, and cannot
 * corrupt anything a crash would).
 */
public final class PictureWire {

    private static final Map<String, Motion.Source> SOURCES = new ConcurrentHashMap<>();
    private static final Map<Motion.Source, String> NAMES = new ConcurrentHashMap<>();

    static {
        name("animation", Motion.ANIMATION);
    }

    private PictureWire() {
    }

    /** Name {@code source}, so a motion it opens can cross; the same name on both sides, given once each. */
    public static void name(String name, Motion.Source source) {
        Motion.Source was = SOURCES.putIfAbsent(name, source);
        if (was != null && was != source) {
            throw new IllegalStateException("two sources named " + name);
        }
        NAMES.put(source, name);
    }

    /** A file's version: its path, size and time. */
    public static final Codec<Stamp> STAMP = new Codec<>() {
        @Override
        public void write(Out out, Stamp s) throws IOException {
            out.path(s.path());
            out.i64(s.size());
            out.i64(s.modified());
        }

        @Override
        public Stamp read(In in) throws IOException {
            return new Stamp(in.path(), in.i64(), in.i64());
        }
    };

    /**
     * What a picture is keyed by or decoded from: null, a {@link Stamp}, a {@link Path} or a name. Anything else cannot
     * cross, and says so.
     */
    public static final Codec<Object> KEY = new Codec<>() {
        @Override
        public void write(Out out, Object key) throws IOException {
            if (key == null) {
                out.i32(0);
            } else if (key instanceof Stamp s) {
                out.i32(1);
                STAMP.write(out, s);
            } else if (key instanceof Path p) {
                out.i32(2);
                out.path(p);
            } else if (key instanceof String s) {
                out.i32(3);
                out.string(s);
            } else {
                throw new IOException("a " + key.getClass().getName() + " cannot cross to the decoder worker");
            }
        }

        @Override
        public Object read(In in) throws IOException {
            int tag = in.i32();
            if (tag == 0) {
                return null;
            }
            if (tag == 1) {
                return STAMP.read(in);
            }
            if (tag == 2) {
                return in.path();
            }
            if (tag == 3) {
                return in.string();
            }
            throw new IOException("a key of kind " + tag);
        }
    };

    /** A file that plays, its source by name. */
    public static final Codec<Motion> MOTION = new Codec<>() {
        @Override
        public void write(Out out, Motion m) throws IOException {
            String name = NAMES.get(m.source());
            if (name == null) {
                throw new IOException("a motion played by " + m.source() + ", which has no name, cannot cross to the "
                        + "decoder worker (PictureWire.name)");
            }
            STAMP.write(out, m.stamp());
            out.i32(m.frames());
            out.i64(m.durationMillis());
            out.i32(m.loops());
            out.string(name);
            out.bool(m.fills());
        }

        @Override
        public Motion read(In in) throws IOException {
            Stamp stamp = STAMP.read(in);
            int frames = in.i32();
            long duration = in.i64();
            int loops = in.i32();
            String name = in.string();
            boolean fills = in.bool();
            Motion.Source source = SOURCES.get(name);
            if (source == null) {
                throw new IOException("no source named " + name + " on this side");
            }
            return new Motion(stamp, frames, duration, loops, source, fills);
        }
    };

    /** A decoded picture, its sheet through shared memory. Not a drawing, which is never decoded in the worker. */
    public static final Codec<Picture> PICTURE = new Codec<>() {
        @Override
        public void write(Out out, Picture p) throws IOException {
            if (p.drawing() != null) {
                throw new IOException("a drawing is read in the application, and does not cross");
            }
            KEY.write(out, p.key());
            out.blob(p.sheet());
            out.i32(p.frameWidth());
            out.i32(p.frameHeight());
            out.i32(p.columns());
            out.i32(p.rows());
            out.ints(p.delays());
            out.i32(p.sourceWidth());
            out.i32(p.sourceHeight());
            out.bool(p.vector());
            Codec.nullable(MOTION).write(out, p.motion());
        }

        @Override
        public Picture read(In in) throws IOException {
            Object key = KEY.read(in);
            byte[] sheet = in.blob();
            int fw = in.i32();
            int fh = in.i32();
            int columns = in.i32();
            int rows = in.i32();
            int[] delays = in.ints();
            int sw = in.i32();
            int sh = in.i32();
            boolean vector = in.bool();
            Motion motion = Codec.nullable(MOTION).read(in);
            if (sheet == null || fw <= 0 || fh <= 0 || columns <= 0 || rows <= 0
                    || (long) fw * columns * fh * rows * 4 != sheet.length) {
                throw new IOException("a picture whose sheet is not its size");
            }
            return new Picture(key, sheet, fw, fh, columns, rows, delays, sw, sh, vector, motion);
        }
    };

    /** A decode's answer: what it was from, what it is, and its pictures. */
    public static final Codec<Decoded> DECODED = new Codec<>() {
        private final Codec<List<Picture>> pictures = Codec.list(PICTURE);

        @Override
        public void write(Out out, Decoded d) throws IOException {
            KEY.write(out, d.source());
            out.string(d.identity());
            pictures.write(out, d.pictures());
        }

        @Override
        public Decoded read(In in) throws IOException {
            Object source = KEY.read(in);
            String identity = in.string();
            List<Picture> list = pictures.read(in);
            // A decode's pictures at each size share one motion, as they did where they were made: one instance again.
            Motion first = list.isEmpty() ? null : list.getFirst().motion();
            for (int i = 1; i < list.size(); i++) {
                Picture p = list.get(i);
                if (first != null && first != p.motion() && first.equals(p.motion())) {
                    list.set(i, new Picture(p.key(), p.sheet(), p.frameWidth(), p.frameHeight(), p.columns(), p.rows(),
                            p.delays(), p.sourceWidth(), p.sourceHeight(), p.vector(), first));
                }
            }
            return new Decoded(source, identity, list);
        }
    };

    /** Sides asked for: the longest side of each picture, 0 for the file's own. */
    public static final Codec<int[]> SIDES = Codec.INTS;
}
