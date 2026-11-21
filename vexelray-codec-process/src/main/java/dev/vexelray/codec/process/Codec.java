package dev.vexelray.codec.process;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * How one kind of value crosses between the application and a worker: written by one side into an {@link Out}, read
 * back by the other from an {@link In}, field by field, in the same order. Nothing is serialised by reflection (a
 * worker is a native image, and so is an application), so each value that crosses has a codec written for it, beside
 * the type, by the module that owns the type.
 */
public interface Codec<T> {

    void write(Out out, T value) throws IOException;

    T read(In in) throws IOException;

    /** Nothing: a request with no arguments, or a reply with no value. */
    Codec<Void> VOID = new Codec<>() {
        @Override
        public void write(Out out, Void value) {
        }

        @Override
        public Void read(In in) {
            return null;
        }
    };

    Codec<Boolean> BOOLEAN = new Codec<>() {
        @Override
        public void write(Out out, Boolean value) throws IOException {
            out.bool(value);
        }

        @Override
        public Boolean read(In in) throws IOException {
            return in.bool();
        }
    };

    Codec<Integer> INT = new Codec<>() {
        @Override
        public void write(Out out, Integer value) throws IOException {
            out.i32(value);
        }

        @Override
        public Integer read(In in) throws IOException {
            return in.i32();
        }
    };

    Codec<Long> LONG = new Codec<>() {
        @Override
        public void write(Out out, Long value) throws IOException {
            out.i64(value);
        }

        @Override
        public Long read(In in) throws IOException {
            return in.i64();
        }
    };


    /** Longs, or null. */
    Codec<long[]> LONGS = new Codec<>() {
        @Override
        public void write(Out out, long[] value) throws IOException {
            out.longs(value);
        }

        @Override
        public long[] read(In in) throws IOException {
            return in.longs();
        }
    };

    /** Ints, or null. */
    Codec<int[]> INTS = new Codec<>() {
        @Override
        public void write(Out out, int[] value) throws IOException {
            out.ints(value);
        }

        @Override
        public int[] read(In in) throws IOException {
            return in.ints();
        }
    };
    /** A string, or null. */
    Codec<String> STRING = new Codec<>() {
        @Override
        public void write(Out out, String value) throws IOException {
            out.string(value);
        }

        @Override
        public String read(In in) throws IOException {
            return in.string();
        }
    };

    /** A path, or null. */
    Codec<Path> PATH = new Codec<>() {
        @Override
        public void write(Out out, Path value) throws IOException {
            out.path(value);
        }

        @Override
        public Path read(In in) throws IOException {
            return in.path();
        }
    };

    /** Bytes, or null, large ones through shared memory ({@link Out#blob}). */
    Codec<byte[]> BLOB = new Codec<>() {
        @Override
        public void write(Out out, byte[] value) throws IOException {
            out.blob(value);
        }

        @Override
        public byte[] read(In in) throws IOException {
            return in.blob();
        }
    };

    /** A list of {@code element}s, never null. */
    static <E> Codec<List<E>> list(Codec<E> element) {
        return new Codec<>() {
            @Override
            public void write(Out out, List<E> value) throws IOException {
                out.i32(value.size());
                for (E e : value) {
                    element.write(out, e);
                }
            }

            @Override
            public List<E> read(In in) throws IOException {
                int n = in.count();
                List<E> list = new ArrayList<>(n);
                for (int i = 0; i < n; i++) {
                    list.add(element.read(in));
                }
                return list;
            }
        };
    }

    /** An {@code Optional} of {@code element}. */
    static <E> Codec<Optional<E>> optional(Codec<E> element) {
        return new Codec<>() {
            @Override
            public void write(Out out, Optional<E> value) throws IOException {
                out.bool(value.isPresent());
                if (value.isPresent()) {
                    element.write(out, value.get());
                }
            }

            @Override
            public Optional<E> read(In in) throws IOException {
                return in.bool() ? Optional.of(element.read(in)) : Optional.empty();
            }
        };
    }

    /** {@code element}, or null. */
    static <E> Codec<E> nullable(Codec<E> element) {
        return new Codec<>() {
            @Override
            public void write(Out out, E value) throws IOException {
                out.bool(value != null);
                if (value != null) {
                    element.write(out, value);
                }
            }

            @Override
            public E read(In in) throws IOException {
                return in.bool() ? element.read(in) : null;
            }
        };
    }
}
