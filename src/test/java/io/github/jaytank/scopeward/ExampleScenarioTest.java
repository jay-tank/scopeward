package io.github.jaytank.scopeward;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.StructuredTaskScope;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Demonstrates each of the three v0.1 assertions against real {@code StructuredTaskScope}
 * usage — both the case where the contract genuinely holds, and an intentionally-broken
 * case per assertion, to prove each assertion actually catches a violation rather than
 * passing trivially.
 */
@ExtendWith(ScopewardExtension.class)
class ExampleScenarioTest {

    // ---- Contract 1: sibling cancellation ----------------------------------------

    @Test
    @Timeout(10)
    void siblingIsCancelledWhenForkedThroughTheScope(Scopeward sw) throws InterruptedException {
        try (var scope = StructuredTaskScope.<Object>open()) {
            scope.fork(sw.failing("a", () -> new RuntimeException("boom")));
            scope.fork(sw.blocking("b"));

            sw.awaitStarted("b");
            sw.release("a");

            sw.assertFailurePropagates(scope::join, RuntimeException.class);
            sw.assertSiblingCancelled("b");
        }
        sw.assertNoThreadLeakAfterClose("a", "b");
    }

    /**
     * Intentionally-broken case for contract 1: subtask "b" is run on a raw, unmanaged
     * {@code Thread} instead of being forked through the scope — a realistic bug (a
     * developer starts a helper thread inside a subtask body, or forgets {@code scope.fork}
     * entirely). Because it was never forked, the scope has no way to cancel it when "a"
     * fails, so it must NOT be interrupted — proving {@code assertSiblingCancelled} catches
     * a real violation instead of passing no matter what.
     */
    @Test
    @Timeout(10)
    void brokenSiblingNotForkedThroughScopeIsNotCancelled(Scopeward sw) throws InterruptedException {
        CountDownLatch bStarted = new CountDownLatch(1);
        Callable<Void> bBody = sw.instrumentation().wrapBlocking("b-unmanaged");
        Thread rogue = new Thread(() -> {
            bStarted.countDown();
            try {
                bBody.call();
            } catch (Exception ignored) {
                // best effort for this demo
            }
        });
        rogue.setDaemon(true);
        rogue.start();
        bStarted.await();
        // Give the instrumentation a moment to record the started signal from wrapBlocking
        // itself too (bStarted here only confirms the raw Thread entered run()).
        sw.instrumentation().awaitStarted("b-unmanaged", Duration.ofSeconds(5));

        try (var scope = StructuredTaskScope.<Object>open()) {
            scope.fork(sw.failing("a2", () -> new RuntimeException("boom")));
            sw.release("a2");
            sw.assertFailurePropagates(scope::join, RuntimeException.class);

            // The contract violation: "b-unmanaged" was never forked through this scope,
            // so shutdown never reached it.
            assertFalse(sw.instrumentation().wasInterrupted("b-unmanaged"),
                    "sanity check: the unmanaged thread should NOT have been interrupted by the scope");
            assertThrows(AssertionError.class, () -> sw.assertSiblingCancelled("b-unmanaged"),
                    "assertSiblingCancelled must fail for a subtask the scope never actually cancelled");
        } finally {
            rogue.interrupt();
            rogue.join(TimeUnit.SECONDS.toMillis(5));
        }
    }

    // ---- Contract 2: failure surfacing --------------------------------------------

    @Test
    @Timeout(10)
    void failureSurfacesThroughJoin(Scopeward sw) throws InterruptedException {
        try (var scope = StructuredTaskScope.<Object>open()) {
            scope.fork(sw.failing("a", () -> new IllegalStateException("kaboom")));
            sw.release("a");
            sw.assertFailurePropagates(scope::join, IllegalStateException.class);
        }
    }

    /**
     * Intentionally-broken case for contract 2: the test forgets that {@code join()}'s
     * default joiner only surfaces failure to the *caller of join()* — if a test asserts
     * against a no-op action instead of actually invoking {@code scope.join()}, there is
     * nothing to surface, proving {@code assertFailurePropagates} catches a missing
     * propagation rather than trivially passing on any callable.
     */
    @Test
    @Timeout(10)
    void brokenAssertionFailsWhenScopeJoinIsNeverActuallyInvoked(Scopeward sw) throws InterruptedException {
        try (var scope = StructuredTaskScope.<Object>open()) {
            scope.fork(sw.failing("a3", () -> new IllegalStateException("kaboom")));
            sw.release("a3");

            // Bug: asserting against a no-op instead of scope::join — nothing propagates.
            Callable<Object> forgotToCallJoin = () -> "not actually joining";

            assertThrows(AssertionError.class,
                    () -> sw.assertFailurePropagates(forgotToCallJoin, IllegalStateException.class),
                    "assertFailurePropagates must fail when the scope action doesn't actually surface the failure");

            // Clean up: actually join so the scope can close without leaking/erroring.
            assertThrows(StructuredTaskScope.FailedException.class, scope::join);
        }
    }

    // ---- Contract 3: no thread leakage ---------------------------------------------

    @Test
    @Timeout(10)
    void noSubtaskThreadSurvivesAfterClose(Scopeward sw) throws InterruptedException {
        try (var scope = StructuredTaskScope.<Object>open()) {
            scope.fork(sw.subtask("quick", () -> "done"));
            scope.join();
        }
        sw.assertNoThreadLeakAfterClose("quick");
    }

    /**
     * Intentionally-broken case for contract 3: the subtask body spawns its own raw,
     * unmanaged {@code Thread} and returns without joining it. Structured concurrency
     * guarantees the scope's own subtask threads terminate by the time {@code close()}
     * returns, but it cannot reach into a thread a subtask body created itself and
     * forgot to join — that thread genuinely outlives {@code close()}, proving
     * {@code assertNoThreadLeakAfterClose} catches a real leak.
     */
    @Test
    @Timeout(10)
    void brokenSubtaskLeaksAnUnmanagedThreadPastClose(Scopeward sw) throws InterruptedException {
        CountDownLatch leakedThreadReleased = new CountDownLatch(1);
        Thread[] leaked = new Thread[1];

        try (var scope = StructuredTaskScope.<Object>open()) {
            scope.fork(sw.subtask("leaky", () -> {
                Thread t = new Thread(() -> {
                    try {
                        leakedThreadReleased.await();
                    } catch (InterruptedException ignored) {
                        // demo thread: swallow and exit
                    }
                });
                t.setDaemon(true);
                t.start();
                leaked[0] = t;
                return "done"; // returns without joining `t` — the bug
            }));
            scope.join();
        }
        sw.instrumentation().trackThread("leaky-raw", leaked[0]);

        assertTrue(sw.instrumentation().isThreadAlive("leaky-raw"),
                "sanity check: the leaked thread should still be alive right after close()");
        assertThrows(AssertionError.class,
                () -> sw.assertNoThreadLeakAfterClose("leaky-raw"),
                "assertNoThreadLeakAfterClose must fail when a subtask leaked a raw thread past close()");

        // Clean up the leaked thread so it doesn't outlive the test.
        leakedThreadReleased.countDown();
        leaked[0].join(TimeUnit.SECONDS.toMillis(5));
    }
}
