package io.github.jaytank.scopeward.internal;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Latch/barrier machinery that turns {@code StructuredTaskScope} fork-join-cancel
 * interleaving into something a test can drive deterministically, instead of
 * racing on real timing.
 *
 * <p>Every subtask registered through this class gets a named {@link SubtaskState}
 * tracking: when its body actually started running (a {@link CountDownLatch}
 * counted down on entry), whether it observed an interrupt, whether it finished,
 * and a reference to the carrier thread it ran on.
 *
 * <p><b>Why fork order matters.</b> {@code StructuredTaskScope}'s shutdown-on-failure
 * behavior is not gated on {@code join()} being called — a subtask that fails
 * triggers {@code scope.shutdown()} immediately, from its own thread, as soon as it
 * completes. If a fast-failing subtask is forked before a sibling subtask has had a
 * chance to start, {@code fork()} for that sibling can become a no-op (the scope is
 * already shutting down), and the sibling's body never runs at all. A test built on
 * {@code Thread.sleep} to "make sure B started first" is exactly the kind of race
 * this library exists to avoid. Instead, every failing subtask registered here is
 * gated behind an explicit {@link #release(String)} call, so a test can first
 * {@link #awaitStarted(String, Duration)} every sibling it cares about, and only then
 * release the failure — deterministically, every run.
 */
public final class Instrumentation {

    private final Map<String, SubtaskState> states = new ConcurrentHashMap<>();

    /** Per-subtask bookkeeping, created lazily the first time a name is wrapped. */
    private static final class SubtaskState {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch gate = new CountDownLatch(1);
        final CountDownLatch finished = new CountDownLatch(1);
        final AtomicReference<Thread> thread = new AtomicReference<>();
        volatile boolean interrupted;
    }

    private SubtaskState stateFor(String name) {
        return states.computeIfAbsent(name, n -> new SubtaskState());
    }

    /**
     * Wraps a plain subtask body: records the carrier thread, signals {@link #awaitStarted}
     * as soon as the body begins running, and records whether the body observed an
     * interrupt before it finished. Does not gate on anything — the body runs immediately
     * once forked.
     */
    public <T> Callable<T> wrap(String name, Callable<T> body) {
        SubtaskState state = stateFor(name);
        return () -> {
            state.thread.set(Thread.currentThread());
            state.started.countDown();
            try {
                return body.call();
            } catch (InterruptedException e) {
                state.interrupted = true;
                throw e;
            } finally {
                state.finished.countDown();
            }
        };
    }

    /**
     * Wraps a subtask body that must not run until the test explicitly {@link #release}s
     * it — used for the subtask a scenario intends to fail, so its failure can be
     * deterministically sequenced after its siblings have started.
     */
    public <T> Callable<T> wrapGated(String name, Supplier<? extends T> failingBody) {
        SubtaskState state = stateFor(name);
        return () -> {
            state.thread.set(Thread.currentThread());
            state.started.countDown();
            try {
                state.gate.await();
            } catch (InterruptedException e) {
                state.interrupted = true;
                throw e;
            }
            try {
                return failingBody.get();
            } finally {
                state.finished.countDown();
            }
        };
    }

    /**
     * Wraps a subtask body that blocks indefinitely (on an interruptible wait) until
     * the scope cancels it — the standard shape for a "sibling that should be
     * cancelled" subtask.
     */
    public Callable<Void> wrapBlocking(String name) {
        SubtaskState state = stateFor(name);
        return () -> {
            state.thread.set(Thread.currentThread());
            state.started.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                state.interrupted = true;
                throw e;
            } finally {
                state.finished.countDown();
            }
            return null;
        };
    }

    /**
     * Blocks the calling (test) thread until the named subtask's body has started
     * running, bounded by {@code timeout} purely as a deadlock guard — the ordering
     * guarantee itself comes from the latch signal, not from the timeout.
     */
    public void awaitStarted(String name, Duration timeout) {
        SubtaskState state = stateFor(name);
        try {
            if (!state.started.await(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new AssertionError("subtask '" + name + "' did not start within " + timeout);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while awaiting start of subtask '" + name + "'", e);
        }
    }

    /**
     * Blocks the calling (test) thread until the named subtask's body has finished
     * (normally, by exception, or by interruption), bounded by {@code timeout} as a
     * deadlock guard.
     */
    public void awaitFinished(String name, Duration timeout) {
        SubtaskState state = stateFor(name);
        try {
            if (!state.finished.await(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new AssertionError("subtask '" + name + "' did not finish within " + timeout);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError("interrupted while awaiting finish of subtask '" + name + "'", e);
        }
    }

    /** Releases a subtask previously wrapped with {@link #wrapGated}, letting it proceed to fail. */
    public void release(String name) {
        stateFor(name).gate.countDown();
    }

    /** Whether the named subtask observed an {@link InterruptedException} during its body. */
    public boolean wasInterrupted(String name) {
        return stateFor(name).interrupted;
    }

    /**
     * Whether the named subtask's carrier thread is still alive right now. Meaningful
     * only after the owning {@code StructuredTaskScope} has been closed: structured
     * concurrency guarantees {@code close()} does not return until every forked
     * subtask thread has terminated, so a thread that is alive at that point has
     * escaped the scope's structure (e.g. via an unmanaged {@code Thread} started
     * from inside a subtask body and never joined) rather than being a genuine race.
     */
    public boolean isThreadAlive(String name) {
        Thread t = stateFor(name).thread.get();
        return t != null && t.isAlive();
    }

    /** Registers an externally-created thread (e.g. one leaked by a buggy subtask) under a name, for {@link #isThreadAlive}. */
    public void trackThread(String name, Thread thread) {
        stateFor(name).thread.set(thread);
    }
}
