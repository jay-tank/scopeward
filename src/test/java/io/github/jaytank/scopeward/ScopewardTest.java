package io.github.jaytank.scopeward;

import io.github.jaytank.scopeward.internal.Instrumentation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Validates {@link Instrumentation}'s ordering guarantees directly, independent of
 * {@code StructuredTaskScope} — these tests use a plain {@link ExecutorService} so
 * the ordering machinery itself is proven deterministic in isolation.
 */
class ScopewardTest {

    @Test
    @Timeout(10)
    void awaitStartedReturnsOnlyAfterBodyHasActuallyStarted() throws Exception {
        Instrumentation instrumentation = new Instrumentation();
        CountDownLatch releaseBody = new CountDownLatch(1);
        AtomicBoolean bodyRan = new AtomicBoolean(false);

        Callable<Void> wrapped = instrumentation.wrap("x", () -> {
            releaseBody.await();
            bodyRan.set(true);
            return null;
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Void> future = pool.submit(wrapped);

            // This must not return before the subtask body has entered wrap()'s
            // Callable and counted down "started" — bodyRan is still false here,
            // proving awaitStarted() is not just "happened to be fast enough".
            instrumentation.awaitStarted("x", Duration.ofSeconds(5));
            assertFalse(bodyRan.get(), "awaitStarted must not wait for body completion, only body start");

            releaseBody.countDown();
            future.get(5, TimeUnit.SECONDS);
            assertTrue(bodyRan.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(10)
    void awaitStartedTimesOutDeterministicallyIfSubtaskNeverForked() {
        Instrumentation instrumentation = new Instrumentation();
        // Nobody ever wraps/runs "never-run" — awaitStarted must fail fast (bounded
        // by the timeout) rather than hang.
        assertThrows(AssertionError.class,
                () -> instrumentation.awaitStarted("never-run", Duration.ofMillis(200)));
    }

    @Test
    @Timeout(10)
    void gatedSubtaskDoesNotRunUntilReleased() throws Exception {
        Instrumentation instrumentation = new Instrumentation();
        AtomicBoolean threw = new AtomicBoolean(false);

        Callable<Object> wrapped = instrumentation.wrapGated("gated", () -> {
            throw new IllegalStateException("triggered");
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Object> future = pool.submit(wrapped);

            instrumentation.awaitStarted("gated", Duration.ofSeconds(5));
            // Started (i.e. is blocked on the gate) but must not have thrown yet.
            Thread.sleep(50); // brief allowance for the future to have completed if buggy; not used for correctness
            assertFalse(future.isDone(), "gated subtask must not proceed before release()");

            instrumentation.release("gated");
            try {
                future.get(5, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException e) {
                threw.set(e.getCause() instanceof IllegalStateException);
            }
            assertTrue(threw.get(), "gated subtask should throw once released");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @Timeout(10)
    void wrapRecordsInterruptionDeterministically() throws Exception {
        Instrumentation instrumentation = new Instrumentation();
        CyclicBarrier barrier = new CyclicBarrier(2);

        Callable<Void> wrapped = instrumentation.wrap("interruptible", () -> {
            barrier.await();
            new CountDownLatch(1).await(); // blocks until interrupted
            return null;
        });

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Void> future = pool.submit(wrapped);
            instrumentation.awaitStarted("interruptible", Duration.ofSeconds(5));
            barrier.await(5, TimeUnit.SECONDS);

            // Deterministically know the subtask is parked on the inner latch before
            // interrupting: barrier release happens-after the subtask reached that line.
            assertFalse(instrumentation.wasInterrupted("interruptible"));

            pool.shutdownNow(); // interrupts the running task
            instrumentation.awaitFinished("interruptible", Duration.ofSeconds(5));
            assertTrue(instrumentation.wasInterrupted("interruptible"));
        } finally {
            pool.shutdown();
        }
    }

    @Test
    @Timeout(10)
    void threadAliveReflectsRealCarrierThreadState() throws Exception {
        Instrumentation instrumentation = new Instrumentation();
        CountDownLatch releaseBody = new CountDownLatch(1);
        Thread[] carrier = new Thread[1];

        // A dedicated, single-use Thread (rather than a pooled ExecutorService thread,
        // which an implementation is free to keep alive/idle rather than exit) so this
        // test observes the thread's own genuine start/exit, not pool reuse behavior.
        Runnable body = () -> {
            Callable<Void> wrapped = instrumentation.wrap("carrier", () -> {
                releaseBody.await();
                return null;
            });
            try {
                wrapped.call();
            } catch (Exception ignored) {
                // demo body: nothing to do with it here
            }
        };
        carrier[0] = new Thread(body);
        carrier[0].start();

        try {
            instrumentation.awaitStarted("carrier", Duration.ofSeconds(5));
            assertTrue(instrumentation.isThreadAlive("carrier"));

            releaseBody.countDown();
            instrumentation.awaitFinished("carrier", Duration.ofSeconds(5));
            carrier[0].join(TimeUnit.SECONDS.toMillis(5));

            assertFalse(instrumentation.isThreadAlive("carrier"));
        } finally {
            carrier[0].interrupt();
        }
    }
}
