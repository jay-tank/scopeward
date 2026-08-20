package io.github.jaytank.scopeward.internal;

import java.time.Duration;
import java.util.concurrent.Callable;

/**
 * The three v0.1 {@code StructuredTaskScope} contract assertions. Each takes the
 * {@link Instrumentation} instance a scenario was wired against, plus whatever else
 * it needs, and throws {@link AssertionError} with a descriptive message on
 * violation.
 */
public final class Assertions {

    /**
     * Deadlock guard for the internal {@link Instrumentation#awaitFinished} wait inside
     * {@link #assertSiblingCancelled}, not part of the ordering guarantee itself — see
     * the class-level note on timeouts in {@link Instrumentation}.
     */
    private static final Duration SIBLING_FINISH_TIMEOUT = Duration.ofSeconds(5);

    private Assertions() {}

    /**
     * Contract 1 — sibling cancellation: the named sibling subtask must have observed
     * an interrupt.
     *
     * <p>{@code StructuredTaskScope.join()} returning is <b>not</b> sufficient to
     * guarantee a sibling subtask has finished unwinding: the default shutdown-on-failure
     * joiner's completion policy stops waiting as soon as any subtask fails, but does not
     * guarantee every other forked subtask has fully processed its interrupt and run its
     * {@code catch}/{@code finally} blocks by the time {@code join()} returns. Only
     * {@code close()} gives that stronger guarantee (see
     * {@link Instrumentation#isThreadAlive}'s javadoc). To make this assertion safe
     * regardless of what the caller has already awaited — including being called before
     * {@code close()}, right after {@code join()} — it internally awaits the sibling's
     * finish itself (bounded by a deadlock-guard timeout) before checking whether it was
     * interrupted.
     */
    public static void assertSiblingCancelled(Instrumentation instrumentation, String siblingName) {
        instrumentation.awaitFinished(siblingName, SIBLING_FINISH_TIMEOUT);
        if (!instrumentation.wasInterrupted(siblingName)) {
            throw new AssertionError(
                    "expected sibling subtask '" + siblingName
                            + "' to be interrupted/cancelled when another subtask failed, but it was not");
        }
    }

    /**
     * Contract 2 — failure surfacing: running {@code scopeAction} (typically
     * {@code scope.join()} followed by any additional failure check the joiner
     * requires) must throw, and the thrown exception — or its cause, unwrapped
     * transitively — must be an instance of {@code expectedType}.
     */
    public static void assertFailurePropagates(Callable<?> scopeAction, Class<? extends Throwable> expectedType) {
        Throwable thrown;
        try {
            scopeAction.call();
            throw new AssertionError(
                    "expected failure to propagate as " + expectedType.getName()
                            + ", but the scope action completed without throwing");
        } catch (Throwable t) {
            thrown = t;
        }
        Throwable cursor = thrown;
        while (cursor != null) {
            if (expectedType.isInstance(cursor)) {
                return;
            }
            cursor = cursor.getCause() == cursor ? null : cursor.getCause();
        }
        throw new AssertionError(
                "expected failure to propagate as " + expectedType.getName()
                        + ", but got " + thrown, thrown);
    }

    /**
     * Contract 3 — no thread leakage: none of the named subtasks may still have a
     * live carrier thread. Must be called after the owning scope's {@code close()}
     * has returned — that is what makes "still alive" a genuine violation rather
     * than an in-flight race (see {@link Instrumentation#isThreadAlive}).
     */
    public static void assertNoThreadLeakAfterClose(Instrumentation instrumentation, String... names) {
        for (String name : names) {
            if (instrumentation.isThreadAlive(name)) {
                throw new AssertionError(
                        "expected no live thread for subtask '" + name
                                + "' after scope close(), but its thread is still alive");
            }
        }
    }
}
