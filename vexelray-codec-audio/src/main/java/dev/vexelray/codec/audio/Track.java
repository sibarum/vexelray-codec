package dev.vexelray.codec.audio;

import sibarum.ffmpeg.Audio;
import sibarum.probe.Log;

import java.nio.file.Path;

/**
 * A sound file, playing. Made by {@link Sounds#open}, open and paused at its start, or by {@link Sounds#cue}, at once,
 * opening on a thread of its own; closed with {@link #close}, which a try-with-resources does.
 *
 * <pre>{@code
 * Cued cued = Sounds.open(Path.of("song.flac"));
 * if (cued.sound()) {
 *     try (Track t = cued.track()) {
 *         t.play();
 *         long now = t.position();      // the ms being heard
 *         t.seek(12_500);               // exact, playing or paused
 *     }
 * }
 * }</pre>
 *
 * <p><b>Cued, it is steered before it is open.</b> {@link Sounds#cue} returns before the file is read, so a GUI thread
 * can hold the track as it holds a video's {@code Player}. What is asked of it before the file is open (playing, a
 * seek, the volume, the compression) is kept and given to the sound once it is; until then {@link #position} is where
 * it was sent, and {@link #identity} is empty. A file that never opens is a {@link #failure}, and the track answers
 * as a lost one does.
 *
 * <p><b>The sound never comes into Java.</b> ffmpeg-wrapper decodes it on a thread of its own, a little ahead, and
 * hands it straight to the output device; this only steers that and reads the time back, so a garbage collection
 * cannot make it stutter.
 *
 * <p><b>It never throws once open.</b> Should the device be lost while playing, the track says so in the log, falls
 * silent and holds its position, and every call after is answered from there. A window that plays sound is never
 * taken down by it.
 *
 * <p>Every method may be called from any thread.
 */
public final class Track implements AutoCloseable {

    private static final Log LOG = Log.of("codec.audio");

    private final Path file;

    // Guarded by this.
    /** The sound, once open; null while a cued track is opening, and for good if it never does. */
    private Audio audio;
    private String identity;
    /** Why a cued track never opened; empty while it is opening, and once it has. */
    private String failure = "";
    private boolean closed;
    /** The sound has failed, or never opened: silent, held at {@link #lastMs}. */
    private boolean lost;
    private long lastMs;
    /** What was last asked: kept for a track still opening, and given to it once open. */
    private boolean wanted;
    private boolean sought;
    private float volume = 1f;
    private float compression;

    /** Open already: what {@link Sounds#open} makes. */
    Track(Audio audio, String identity) {
        this.file = audio.file();
        this.audio = audio;
        this.identity = identity;
    }

    /** Cued: opening, its sound given by {@link #land} once it is open, or why not. */
    Track(Path file) {
        this.file = file;
        this.identity = "";
    }

    /**
     * The open of a cued track, from the thread opening it: the sound, given what was asked of it meanwhile, or why
     * there is none. Closed meanwhile, the sound is closed at once.
     */
    synchronized void land(Cued cued) {
        if (!cued.sound()) {
            failure = cued.identity().isEmpty() ? "not sound" : cued.identity();
            lost = true;
            LOG.debug("{} was cued and did not open: {}", file, failure);
            return;
        }
        if (closed) {
            cued.track().close();
            return;
        }
        audio = cued.track().audio;
        identity = cued.identity();
        LOG.debug("{} was cued and is open, {}: {}", file, wanted ? "playing" : "paused", audio);
        float v = volume;
        float c = compression;
        long at = lastMs;
        boolean seek = sought;
        boolean play = wanted;
        steer(() -> {
            audio.volume(v);
            audio.compression(c);
            if (seek) {
                audio.seek(at * 1000);
            }
            if (play) {
                audio.play();
            }
        });
    }

    /** The file this was opened from. */
    public Path file() {
        return file;
    }

    /** What it is: "MP3 sound · stereo · 44.1 kHz"; empty while a cued track is opening, or if it never did. */
    public synchronized String identity() {
        return identity;
    }

    /** Whether its sound is open: always for one {@link Sounds#open} made, once its file is for a cued one. */
    public synchronized boolean opened() {
        return audio != null;
    }

    /** Why a cued track never opened ("not sound", "no sound device", ...); empty while it is opening, and once open. */
    public synchronized String failure() {
        return failure;
    }

    /** The codec's short name ({@code "mp3"}, {@code "flac"}), to be shown, never branched on; empty until open. */
    public synchronized String codec() {
        return audio == null ? "" : audio.codec();
    }

    /** Channels as stored, 0 until open. The speaker gets them mixed to stereo. */
    public synchronized int channels() {
        return audio == null ? 0 : audio.channels();
    }

    /** Samples per second as stored, 0 until open. The speaker gets them at its own rate. */
    public synchronized int sampleRate() {
        return audio == null ? 0 : audio.sampleRate();
    }

    /**
     * How long the whole sound is, in ms, as its file says: the container's length, else the stream's. -1 where neither
     * says, while a cued track is opening, and where ffmpeg-wrapper's natives are older than its length.
     */
    public synchronized long duration() {
        if (audio == null) {
            return -1;
        }
        long us = audio.durationMicros();
        return us < 0 ? -1 : us / 1000;
    }

    /** Start the sound from {@link #position}. Playing already, nothing changes. */
    public synchronized void play() {
        wanted = true;
        steer(() -> audio.play());
    }

    /** Stop the sound and hold the position, giving the device back. Paused already, nothing changes. */
    public synchronized void pause() {
        wanted = false;
        steer(() -> audio.pause());
    }

    /**
     * Whether it was last asked to play rather than pause, and can: false once closed or lost. Still true once all of
     * it has been heard ({@link #ended}).
     */
    public synchronized boolean playing() {
        return wanted && !closed && !lost;
    }

    /** Go to {@code ms} from the start, exactly; playing or paused, it stays so. */
    public synchronized void seek(long ms) {
        long to = Math.max(0, ms);
        if (closed) {
            return;
        }
        lastMs = to;
        sought = true;
        steer(() -> audio.seek(to * 1000));
    }

    /** Loudness from 0 (silent) to 1 (as stored); clamped to that. */
    public synchronized void volume(float volume) {
        this.volume = Math.max(0f, Math.min(1f, volume));
        float v = this.volume;
        steer(() -> audio.volume(v));
    }

    /**
     * Dynamic range compression on one knob, from 0 (as stored, the default) to 1; clamped to that. Dialogue comes
     * up and explosions come down: at 0.25 only the extremes are tamed, at 0.5 it is night mode, and at 1 it is
     * deliberately too much, everything at one loudness and pumping, so the effect is unmistakable and the ear
     * learns to hear it lower down. The gain is worked out with the sound ahead in view, so it comes down before a
     * loud passage or a bang rather than after, and nothing is delayed for it: the {@link #position} is as it
     * would be without. No sample is ever clipped, and a change is heard at once.
     */
    public synchronized void compression(float amount) {
        compression = Math.max(0f, Math.min(1f, amount));
        float c = compression;
        steer(() -> audio.compression(c));
    }

    /**
     * Copy the sound last played into {@code stereo}, oldest first, left and right in turn, for a meter or a scope:
     * compressed, before the {@link #volume}. Up to a quarter of a second is kept. The sample frames copied, at most
     * {@code stereo.length / 2}; none until open, and none once closed or lost.
     */
    public synchronized int heard(float[] stereo) {
        if (closed || lost || audio == null) {
            return 0;
        }
        try {
            return audio.heard(stereo);
        } catch (RuntimeException | LinkageError e) {
            lose(e);
            return 0;
        }
    }

    /**
     * The time of the sound being heard now, in ms from the start. Holds while paused, while a cued track is opening
     * (where it was sent), and once closed or lost.
     */
    public synchronized long position() {
        if (closed || lost || audio == null) {
            return lastMs;
        }
        try {
            lastMs = audio.clockMicros() / 1000;
        } catch (RuntimeException | LinkageError e) {
            lose(e);
        }
        return lastMs;
    }

    /**
     * Whether all the sound has been heard, or it was lost or never opened; true until the next {@link #seek}. False
     * while a cued track is opening.
     */
    public synchronized boolean ended() {
        if (closed || lost) {
            return true;
        }
        if (audio == null) {
            return false;
        }
        try {
            return audio.ended();
        } catch (RuntimeException | LinkageError e) {
            lose(e);
            return true;
        }
    }

    public synchronized boolean closed() {
        return closed;
    }

    /**
     * Stop the sound and give the device back; a cued track still opening closes its sound once it has. Closing twice
     * does nothing.
     */
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        position();
        closed = true;
        if (audio == null) {
            return;
        }
        try {
            audio.close();
        } catch (RuntimeException | LinkageError e) {
            // A device already gone: there is nothing left to give back, and closing does not throw.
            LOG.debug("{} did not close: {}", file, e.toString());
        }
    }

    /** Pass a call on to the sound, unless it is not open, closed or lost; a failure loses it. Under this. */
    private void steer(Runnable call) {
        if (closed || lost || audio == null) {
            return;
        }
        try {
            call.run();
        } catch (RuntimeException | LinkageError e) {
            lose(e);
        }
    }

    /** The sound has failed: silent from here, held where it was. Under this. */
    private void lose(Throwable e) {
        LOG.warn("{} lost its sound at {} ms: {}", file, lastMs, e.toString());
        lost = true;
    }

    @Override
    public synchronized String toString() {
        String what = audio != null ? identity : failure.isEmpty() ? "opening" : failure;
        return "Track[" + file.getFileName() + ", " + what + (closed ? ", closed" : lost ? ", lost" : "") + "]";
    }
}
