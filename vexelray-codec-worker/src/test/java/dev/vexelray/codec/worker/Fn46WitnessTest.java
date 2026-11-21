package dev.vexelray.codec.worker;

import dev.vexelray.codec.image.Decoded;
import dev.vexelray.codec.process.OneOffs;
import dev.vexelray.codec.video.Videos;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Rasterware's FN-46 against the decoder worker: an AV1 WebM's poster read again and again, both ways Rasterware reads
 * it (as a picture that plays, and as a thumbnail). In the application's own process this loop corrupted the native
 * heap and the process died, after about 55 rounds, with no Java trace. Here every decode is the worker's
 * (FN-47), so whatever FFmpeg does to its heap, this process goes on: every round answers, with the poster or with the
 * decoder having crashed on it, and a worker that dies is started again.
 *
 * <p>Whether the AV1 path still corrupts the heap is FFmpeg's to answer, and it does so only sometimes; so the round
 * also ends the worker from outside now and then, as a crash would, and the loop must go on through that too.
 */
class Fn46WitnessTest {

    @TempDir
    static Path dir;

    @AfterAll
    static void closeWorker() {
        OneOffs.close();
    }

    @Test
    void anAv1PosterReadAgainAndAgainNeverTakesThisProcessDown() {
        Path webm = Av1Fixture.write(dir.resolve("fn46.webm"), 320, 240, 2);
        int rounds = Integer.getInteger("fn46.rounds", 150);
        int killEvery = Integer.getInteger("fn46.killEvery", 50);   // 0: only FFmpeg ends a worker
        Set<Long> workers = new HashSet<>();
        int answered = 0;
        int crashed = 0;
        for (int i = 0; i < rounds; i++) {
            Decoded playing = Videos.poster(webm, 0, true);
            Decoded thumb = Videos.poster(webm, 192);
            for (Decoded d : new Decoded[] {playing, thumb}) {
                if (d.image()) {
                    answered++;
                } else {
                    assertEquals(OneOffs.CRASHED, d.identity(), "round " + i + ": a reason other than a crash");
                    crashed++;
                }
            }
            if (playing.image()) {
                assertTrue(playing.picture().plays(), "a picture that plays");
                assertEquals(320, playing.picture().frameWidth());
            }
            if (thumb.image()) {
                assertEquals(192, thumb.picture().frameWidth());
            }
            ProcessHandle.current().children().forEach(c -> workers.add(c.pid()));
            if (killEvery > 0 && i % killEvery == killEvery / 2) {
                // As a crash would end it, from outside and with nothing said.
                ProcessHandle.current().children().forEach(ProcessHandle::destroyForcibly);
            }
        }
        System.err.println("FN-46 against the worker: " + rounds + " rounds, " + answered + " posters, " + crashed
                + " the decoder crashed on, " + workers.size() + " workers");
        assertTrue(answered > 0);
        if (killEvery > 0) {
            assertTrue(workers.size() >= 1 + rounds / killEvery, "a worker ended is started again: " + workers.size());
        }
    }
}
