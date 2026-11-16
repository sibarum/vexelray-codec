package dev.vexelray.codec.audio;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Opening and playing sound for real, through ffmpeg-wrapper, to no speaker ({@code vexelray.sound=nowhere}, which
 * the build sets): fails rather than skips without it. The fixtures are three seconds of a 440 Hz tone, mono, one per
 * format, made as ffmpeg-wrapper's README says; the MP3 carries a cover picture. {@code rgb.webm} is a video with no
 * sound.
 *
 * <p>Times are real, so the bounds are loose: a busy machine runs late, never early.
 */
class SoundsTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "tone.wav  | PCM sound · mono · 16 kHz",
            "tone.flac | FLAC sound · mono · 48 kHz",
            "tone.mp3  | MP3 sound · mono · 48 kHz",
            "tone.ogg  | Vorbis sound · mono · 48 kHz",
            "tone.opus | Opus sound · mono · 48 kHz",
            "tone.m4a  | AAC sound · mono · 48 kHz",
    })
    void opensEachFormatAsTheSameTrack(String name, String identity) throws Exception {
        Cued c = Sounds.open(fixture(name));
        assertTrue(c.sound(), c.identity());
        assertEquals(identity, c.identity());
        try (Track t = c.track()) {
            assertEquals(identity, t.identity());
            assertEquals(3_000, t.duration(), 60, "three seconds, as the file says");
            assertEquals(0, t.position(), "paused at the start");
            assertFalse(t.ended());
        }
    }

    @Test
    void endsAtTheEnd() throws Exception {
        try (Track t = Sounds.open(fixture("tone.mp3")).track()) {
            t.seek(2_700);
            t.play();
            long giveUp = System.nanoTime() + 3_000_000_000L;
            while (!t.ended() && System.nanoTime() < giveUp) {
                Thread.sleep(10);
            }
            assertTrue(t.ended(), "ended by now, at " + t.position());
            assertTrue(Math.abs(t.position() - 3_000) < 100, "at the end: " + t.position());

            t.seek(0);
            assertFalse(t.ended(), "a seek starts it again");
        }
    }

    @Test
    void aClosedTrackHoldsAndNeverThrows() throws Exception {
        Track t = Sounds.open(fixture("tone.ogg")).track();
        t.seek(1_000);
        t.close();
        t.close();
        assertTrue(t.closed());
        t.play();
        t.volume(0.5f);
        t.compression(1f);
        assertEquals(0, t.heard(new float[16]));
        assertEquals(1_000, t.position());
        assertTrue(t.ended());
    }

    @Test
    void aFileWithoutSoundSaysSo(@TempDir Path dir) throws IOException {
        assertEquals("not sound", Sounds.open(fixture("rgb.webm")).identity());

        Path text = Files.writeString(dir.resolve("notes.mp3"), "not an mp3 at all");
        assertEquals("not sound", Sounds.open(text).identity());

        assertEquals("a folder", Sounds.open(dir).identity());
        assertEquals("not found", Sounds.open(dir.resolve("gone.flac")).identity());
    }

    @Test
    void offOpensNothing() throws IOException {
        Path tone = fixture("tone.wav");
        String was = System.getProperty(Sounds.OUTPUT);
        System.setProperty(Sounds.OUTPUT, "off");
        try {
            Cued c = Sounds.open(tone);
            assertFalse(c.sound());
            assertEquals("sound is off", c.identity());
        } finally {
            if (was == null) {
                System.clearProperty(Sounds.OUTPUT);
            } else {
                System.setProperty(Sounds.OUTPUT, was);
            }
        }
    }

    /** A cued track is steered at once: a seek and play asked before it is open are what it does once it is. */
    @Test
    void aCuedTrackKeepsWhatWasAskedUntilItIsOpen() throws Exception {
        try (Track t = Sounds.cue(fixture("tone.flac"))) {
            t.volume(0.5f);
            t.seek(2_000);
            t.play();
            assertEquals(2_000, t.position(), "where it was sent, open or not");
            assertTrue(t.playing());
            boolean early = !t.opened();
            long before = t.duration();
            long giveUp = System.nanoTime() + 3_000_000_000L;
            while (!t.opened() && System.nanoTime() < giveUp) {
                Thread.sleep(5);
            }
            assertTrue(t.opened(), t.toString());
            assertEquals("FLAC sound · mono · 48 kHz", t.identity());
            assertEquals("", t.failure());
            assertTrue(!early || before == -1, "no length until open: " + before);
            assertEquals(3_000, t.duration(), 60);
            while (t.position() < 2_300 && System.nanoTime() < giveUp) {
                Thread.sleep(10);
            }
            long at = t.position();
            assertTrue(at >= 2_300 && at < 3_100, "played on from where it was sent: " + at);
        }
    }

    @Test
    void aCuedTrackClosedBeforeItOpensClosesItsSound() throws Exception {
        Track t = Sounds.cue(fixture("tone.wav"));
        t.close();
        assertTrue(t.closed());
        Thread.sleep(300);
        assertFalse(t.opened(), "closed first, so its sound is let go as it lands");
        t.play();
        assertTrue(t.ended());
    }

    @Test
    void aCuedFileThatIsNotSoundSaysWhy(@TempDir Path dir) throws Exception {
        Path text = Files.writeString(dir.resolve("notes.mp3"), "not an mp3 at all");
        try (Track t = Sounds.cue(text)) {
            long giveUp = System.nanoTime() + 3_000_000_000L;
            while (t.failure().isEmpty() && System.nanoTime() < giveUp) {
                Thread.sleep(5);
            }
            assertEquals("not sound", t.failure());
            assertFalse(t.opened());
            assertTrue(t.ended());
            t.play();
            assertFalse(t.playing(), "a track that never opened never plays");
        }
    }

    @Test
    void aProbeSaysWhatAFileIsAndKeepsNothingOpen(@TempDir Path dir) throws IOException {
        Sounded s = Sounds.probe(fixture("tone.opus"));
        assertTrue(s.sound());
        assertEquals("Opus sound · mono · 48 kHz", s.identity());
        assertEquals(Sounded.none(dir, "a folder"), Sounds.probe(dir));
        assertFalse(Sounds.probe(fixture("rgb.webm")).sound());
    }

    @Test
    void namesSoundFiles() {
        assertTrue(Sounds.named(Path.of("a", "Song.FLAC")));
        assertTrue(Sounds.named(Path.of("b.opus")));
        assertFalse(Sounds.named(Path.of("clip.mp4")));
        assertFalse(Sounds.named(Path.of(".mp3")));
    }

    @Test
    void describesRatesAndChannels() {
        assertEquals("AAC sound · stereo · 44.1 kHz", Sounds.describe("aac", 2, 44_100));
        assertEquals("AC3 sound · 5.1 · 48 kHz", Sounds.describe("ac3", 6, 48_000));
        assertEquals("PCM sound · 3 channels · 22.05 kHz", Sounds.describe("pcm_s24le", 3, 22_050));
    }

    /** A fixture as a file, since FFmpeg opens paths. */
    private static Path fixture(String name) throws IOException {
        Path out = Files.createTempFile("fixture", "-" + name);
        out.toFile().deleteOnExit();
        try (InputStream in = SoundsTest.class.getResourceAsStream("/" + name)) {
            Files.copy(in, out, StandardCopyOption.REPLACE_EXISTING);
        }
        return out;
    }
}
