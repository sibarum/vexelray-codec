package dev.vexelray.codec.process;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A decoder worker, for real: a process started on this JVM's class path ({@link WorkerCommand}'s JVM case), answering
 * with {@link TestOps}. What it is asked crosses and comes back whole, large bytes through shared memory; its clock is
 * measured; and when it dies, by an exit or by a write through a wild pointer as a decoder dies, the application goes on.
 */
class WorkerTest {

    @Test
    void itAnswersAndItsClockIsMeasured() {
        try (Worker w = Worker.start("test", new Handlers())) {
            assertEquals("ünïcødé · 42", w.channel().call(TestOps.ECHO, "ünïcødé · 42"));
            assertEquals(null, w.channel().call(TestOps.ECHO, null));
            assertNotEquals(ProcessHandle.current().pid(), w.process().pid());
            long now = System.nanoTime();
            // The same machine's clock, and good to half a round trip: well within a second either way.
            assertTrue(Math.abs(w.toApp(w.toWorker(now)) - now) == 0);
            assertTrue(Math.abs(w.toWorker(now) - now) < 1_000_000_000L, "offset " + (w.toWorker(now) - now));
        }
    }

    @Test
    void largeBytesCrossWholeBothWays() {
        try (Worker w = Worker.start("test", new Handlers())) {
            for (int n : new int[] {0, 1000, Out.BLOB_SECTION - 1, Out.BLOB_SECTION, 3 * 1024 * 1024 + 17}) {
                assertArrayEquals(TestOps.pattern(n), w.channel().call(TestOps.BYTES, n), n + " bytes back");
                long sum = 0;
                for (byte b : TestOps.pattern(n)) {
                    sum += b;
                }
                assertEquals(sum, w.channel().call(TestOps.SUM, TestOps.pattern(n)), n + " bytes there");
            }
        }
    }

    @Test
    void whatItSaysAlongTheWayComesBeforeItsAnswer() {
        try (Worker w = Worker.start("test", new Handlers())) {
            List<Integer> heard = Collections.synchronizedList(new ArrayList<>());
            assertEquals(5, w.channel().<Integer, Integer, Integer>call(TestOps.COUNT, 5, heard::add));
            assertEquals(List.of(0, 1, 2, 3, 4), heard);
        }
    }

    @Test
    void aThrowIsAnAnswerAndTheWorkerGoesOn() {
        try (Worker w = Worker.start("test", new Handlers())) {
            RemoteFailure f = assertThrows(RemoteFailure.class, () -> w.channel().call(TestOps.THROW, "no"));
            assertTrue(f.getMessage().contains("no"));
            assertEquals("yes", w.channel().call(TestOps.ECHO, "yes"));
        }
    }

    /** A worker that dies ends every call waiting on it, and says how, exit code and all. */
    @Test
    void aWorkerThatDiesEndsEveryCallWaitingOnIt() throws Exception {
        try (Worker w = Worker.start("test", new Handlers())) {
            CompletableFuture<String> how = new CompletableFuture<>();
            w.onGone(how::complete);
            CompletableFuture<Object> waiting = CompletableFuture.supplyAsync(() -> {
                try {
                    return w.channel().call(TestOps.SLOW, 30_000);
                } catch (WorkerGone e) {
                    return e;
                }
            });
            Thread.sleep(200);
            assertThrows(WorkerGone.class, () -> w.channel().call(TestOps.HALT, 57));
            assertTrue(waiting.get(10, TimeUnit.SECONDS) instanceof WorkerGone);
            assertTrue(how.get(10, TimeUnit.SECONDS).contains("exit code 57"), how.get());
            assertThrows(WorkerGone.class, () -> w.channel().call(TestOps.ECHO, "after"));
        }
    }

    /**
     * Rasterware's FN-47, 8: a decode that kills the shared worker costs that request alone. Others in flight with it
     * are asked again, each alone, of a fresh worker, and answered; the one that kills that one too is answered as a file
     * that will not decode. Here it is a write through a wild pointer, the way native code dies.
     */
    @Test
    void onlyTheRequestThatKillsTheWorkerGoesUnanswered() throws Exception {
        OneOffs offs = new OneOffs("test one-offs");
        try {
            assertEquals("warm", offs.ask(TestOps.ECHO, "warm", null, why -> "failed: " + why));
            int n = 6;
            CountDownLatch go = new CountDownLatch(1);
            List<CompletableFuture<Integer>> slow = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                int ms = 300 + i;
                slow.add(CompletableFuture.supplyAsync(() -> {
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return offs.ask(TestOps.SLOW, ms, null, why -> -1);
                }));
            }
            go.countDown();
            Thread.sleep(100);
            Integer killer = offs.ask(TestOps.SEGFAULT, 1, null, why -> -1);
            assertEquals(-1, killer, "the request that kills the worker is answered as failed");
            for (int i = 0; i < n; i++) {
                assertEquals(300 + i, slow.get(i).get(30, TimeUnit.SECONDS), "request " + i + " answered as usual");
            }
            assertEquals("after", offs.ask(TestOps.ECHO, "after", null, why -> "failed: " + why),
                    "and the next is answered by a fresh worker");
        } finally {
            offs.shut();
        }
    }

    @Test
    void aMissingWorkerIsNamed() {
        String was = System.getProperty(WorkerCommand.PROPERTY);
        System.setProperty(WorkerCommand.PROPERTY, "no/such/vexelray-decoder.exe");
        try {
            WorkerUnavailable e = assertThrows(WorkerUnavailable.class, () -> Worker.start("test", new Handlers()));
            assertTrue(e.getMessage().contains("vexelray-decoder.exe"), e.getMessage());
            OneOffs offs = new OneOffs("test one-offs");
            assertTrue(offs.ask(TestOps.ECHO, "x", null, why -> "failed: " + why).startsWith("failed: "),
                    "a request with no worker to answer it is answered with why");
        } finally {
            if (was == null) {
                System.clearProperty(WorkerCommand.PROPERTY);
            } else {
                System.setProperty(WorkerCommand.PROPERTY, was);
            }
        }
    }
}
