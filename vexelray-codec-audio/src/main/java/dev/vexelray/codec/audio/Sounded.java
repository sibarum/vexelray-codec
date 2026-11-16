package dev.vexelray.codec.audio;

import java.nio.file.Path;

/**
 * What {@link Sounds#probe} makes of a file, as values: whether it is sound, and what it is ("MP3 sound · stereo ·
 * 44.1 kHz") or why it is not. Nothing here is open, so a job can answer with it.
 *
 * @param path     the file looked at
 * @param sound    whether it opened as sound
 * @param identity what it is, or why it is not sound
 */
public record Sounded(Path path, boolean sound, String identity) {

    /** Not sound, and why. */
    public static Sounded none(Path path, String why) {
        return new Sounded(path, false, why);
    }
}
