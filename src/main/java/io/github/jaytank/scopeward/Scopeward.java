package io.github.jaytank.scopeward;

import io.github.jaytank.scopeward.internal.Assertions;
import io.github.jaytank.scopeward.internal.Instrumentation;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * Test-scoped fixture injected by {@link ScopewardExtension}. Wraps subtask bodies
 * with deterministic instrumentation and exposes the three v0.1 contract assertions
 * against that instrumentation.
 *
 * <p>Typical shape of a test:
 *
 * <pre>{@code
 * @ExtendWith(ScopewardExtension.class)
 * class MyServiceTest {
 *
 *     @Test
 *     void siblingIsCancelledOnFailure(Scopeward sw) throws InterruptedException {
 *         try (var scope = StructuredTaskScope.<Object>open()) {
 *             scope.fork(sw.failing("a", () -> new RuntimeException("boom")));
 *             scope.fork(sw.blocking("b"));
 *
 *             sw.awaitStarted("b", Duration.ofSeconds(5));
 *             sw.release("a");
 *
 *             sw.assertFailurePropagates(scope::join, RuntimeException.class);
 *             sw.assertSiblingCancelled("b");
 *         }
 *         sw.assertNoThreadLeakAfterClose("a", "b");
 *     }
 * }
 * }</pre>
 *
 * <p>The default timeout used by the no-arg overloads of {@link #awaitStarted(String)}
 * and {@link #awaitFinished(String)} is 5 seconds — long enough to absorb scheduler
 * jitter, but this is a deadlock guard only, not part of the ordering guarantee
 * itself (see {@link Instrumentation}).
 */
public final class Scopeward {

    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    private final Instrumentation instrumentation = new Instrumentation();

    /** Wraps a subtask body that runs immediately once forked (no gating). */
    public <T> Callable<T> subtask(String name, Callable<T> body) {
        return instrumentation.wrap(name, body);
    }

    /**
     * Registers a subtask that blocks after being forked until {@link #release(String)}
     * is called for {@code name}, then throws the exception produced by {@code exceptionSupplier}.
     * Use this for the subtask a scenario intends to fail, so the failure can be
     * sequenced deterministically after sibling subtasks have started.
     */
    public Callable<Object> failing(String name, Supplier<? extends RuntimeException> exceptionSupplier) {
        return instrumentation.wrapGated(name, () -> {
            throw exceptionSupplier.get();
        });
    }

    /**
     * Registers a subtask that blocks indefinitely (on an interruptible wait) until
     * the owning scope cancels it — the standard "sibling that should be cancelled"
     * shape for contract 1.
     */
    public Callable<Void> blocking(String name) {
        return instrumentation.wrapBlocking(name);
    }

    /** Releases a subtask registered via {@link #failing(String, Supplier)}, letting it throw. */
    public void release(String name) {
        instrumentation.release(name);
    }

    /** Blocks the test thread until the named subtask has started running (default 5s guard). */
    public void awaitStarted(String name) {
        instrumentation.awaitStarted(name, DEFAULT_TIMEOUT);
    }

    /** Blocks the test thread until the named subtask has started running, bounded by {@code timeout}. */
    public void awaitStarted(String name, Duration timeout) {
        instrumentation.awaitStarted(name, timeout);
    }

    /** Blocks the test thread until the named subtask has finished (default 5s guard). */
    public void awaitFinished(String name) {
        instrumentation.awaitFinished(name, DEFAULT_TIMEOUT);
    }

    /** Blocks the test thread until the named subtask has finished, bounded by {@code timeout}. */
    public void awaitFinished(String name, Duration timeout) {
        instrumentation.awaitFinished(name, timeout);
    }

    /** Contract 1: asserts the named sibling subtask observed an interrupt. */
    public void assertSiblingCancelled(String siblingName) {
        Assertions.assertSiblingCancelled(instrumentation, siblingName);
    }

    /**
     * Contract 2: asserts that running {@code scopeAction} throws, and that the
     * thrown exception (or a cause in its chain) is an instance of {@code expectedType}.
     */
    public void assertFailurePropagates(Callable<?> scopeAction, Class<? extends Throwable> expectedType) {
        Assertions.assertFailurePropagates(scopeAction, expectedType);
    }

    /**
     * Contract 3: asserts none of the named subtasks still has a live carrier thread.
     * Call only after the owning scope's {@code close()} has returned.
     */
    public void assertNoThreadLeakAfterClose(String... names) {
        Assertions.assertNoThreadLeakAfterClose(instrumentation, names);
    }

    /** Escape hatch for advanced scenarios (e.g. tracking a raw, unmanaged thread a buggy subtask leaks). */
    public Instrumentation instrumentation() {
        return instrumentation;
    }
}
