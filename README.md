# scopeward

[![CI](https://github.com/jay-tank/scopeward/actions/workflows/ci.yml/badge.svg)](https://github.com/jay-tank/scopeward/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.jaytank/scopeward.svg?label=Maven%20Central)](https://search.maven.org/artifact/io.github.jaytank/scopeward)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE)

A JUnit 5 extension + small DSL for testing `StructuredTaskScope`
failure-propagation and cancellation contracts **deterministically** — no
`Thread.sleep`, no timing races.

Java's structured concurrency promises that a failing subtask cancels its
siblings and surfaces its failure through `join()`. That promise is easy to
violate silently (a subtask forked outside the scope, a raw `Thread` a
subtask leaks and forgets to join, a test that never actually calls
`join()`) and hard to test without racing on real timing. No existing tool
covers this: jcstress/Lincheck test JVM memory-model linearizability at a
much lower level, and `junit5-looming` runs tests *on* virtual threads
without touching this contract at all.

## Quick start

```java
@ExtendWith(ScopewardExtension.class)
class MyServiceTest {

    @Test
    void siblingIsCancelledWhenAnotherSubtaskFails(Scopeward sw) throws InterruptedException {
        try (var scope = StructuredTaskScope.<Object>open()) {
            scope.fork(sw.failing("a", () -> new RuntimeException("boom")));
            scope.fork(sw.blocking("b"));

            sw.awaitStarted("b");   // deterministic: wait for b's body to actually start
            sw.release("a");        // deterministic: *then* let a fail

            sw.assertFailurePropagates(scope::join, RuntimeException.class);
            sw.assertSiblingCancelled("b");
        }
        sw.assertNoThreadLeakAfterClose("a", "b");
    }
}
```

```
Tests run: 11, Failures: 0, Errors: 0, Skipped: 0
BUILD SUCCESS
```

`sw.awaitStarted("b")` and `sw.release("a")` are the whole point: `a`'s
failure body is gated behind a latch that only opens once you've confirmed
`b` actually started running. Without that gate, a fast-failing subtask can
trigger scope shutdown before its sibling's `fork()` call even has a chance
to run its body — a real race this library exists to remove, not one it
introduces.

## Scope (v0.1)

Three deterministic contract assertions, verified against real
`StructuredTaskScope` usage:

1. **Sibling cancellation** — a subtask forked into the same scope as a
   failing subtask gets interrupted before `close()` returns.
2. **Failure surfacing** — the failure actually comes out of
   `join()` (or whatever action the scope's joiner requires).
3. **No thread leakage** — no subtask carrier thread is still alive after
   `close()` returns.

Not yet covered (deferred, not silently missing): custom `Joiner`
implementations beyond the JDK's built-in policies, and any real-timing
fault injection — v0.1 is deliberately deterministic-only.

**Requires JDK 21+.** Structured concurrency (`StructuredTaskScope`) is
still a **preview feature**, including on JDK 25 — both your build and your
test run need `--enable-preview`. See [DETAILS.md](DETAILS.md) for the
exact Maven wiring.

See [DETAILS.md](DETAILS.md) for the full design and
[docs/USAGE.md](docs/USAGE.md) for the complete API reference.

## License

MIT
