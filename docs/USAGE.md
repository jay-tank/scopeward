# scopeward — Usage

## Setup

Add the dependency (once published):

```xml
<dependency>
  <groupId>io.github.jaytank</groupId>
  <artifactId>scopeward</artifactId>
  <version>0.1.0</version>
  <scope>test</scope>
</dependency>
```

Your test module needs `--enable-preview` for both compiling and running
tests, since `StructuredTaskScope` is a JDK preview feature — see
[DETAILS.md](../DETAILS.md) for the exact Maven wiring this project uses.

Register the extension:

```java
@ExtendWith(ScopewardExtension.class)
class MyServiceTest {
    @Test
    void myTest(Scopeward sw) { ... }
}
```

`Scopeward` is resolved fresh per test method — no shared state leaks
between tests.

## Subtask builders

- **`sw.subtask(name, body)`** — a plain `Callable<T>`, wrapped so its
  start/finish/interruption are tracked under `name`. Runs immediately once
  forked.
- **`sw.failing(name, exceptionSupplier)`** — a `Callable<Object>` that
  blocks after being forked until `sw.release(name)` is called, then throws
  the exception `exceptionSupplier` produces. Use this for the subtask a
  scenario intends to fail.
- **`sw.blocking(name)`** — a `Callable<Void>` that blocks indefinitely (on
  an interruptible wait) until the owning scope cancels it. The standard
  shape for "a sibling that should get cancelled."

## Deterministic control

- **`sw.awaitStarted(name)`** / **`sw.awaitStarted(name, timeout)`** —
  blocks the test thread until the named subtask's body has genuinely begun
  executing. Not a sleep — backed by a `CountDownLatch` counted down inside
  the wrapped body itself.
- **`sw.awaitFinished(name)`** / **`sw.awaitFinished(name, timeout)`** —
  same, but waits for the body to finish (normally, by exception, or by
  interruption).
- **`sw.release(name)`** — releases a subtask registered via
  `sw.failing(...)`, letting it proceed to throw.

The default timeout (5s) on the no-arg overloads is a deadlock guard only —
it exists so a genuinely broken scenario fails fast in CI instead of
hanging, not as part of the ordering guarantee itself.

## Assertions

- **`sw.assertSiblingCancelled(siblingName)`** — contract 1. Asserts the
  named subtask observed an `InterruptedException`. Call after the failing
  subtask's failure has actually happened (i.e., after `release()` and
  after `join()`/an equivalent wait), so the interruption has had a chance
  to occur.
- **`sw.assertFailurePropagates(scopeAction, expectedType)`** — contract 2.
  Runs `scopeAction` (typically `scope::join`, or `scope::join` plus a
  joiner-specific check) and asserts it throws, with `expectedType` present
  somewhere in the thrown exception's cause chain.
- **`sw.assertNoThreadLeakAfterClose(names...)`** — contract 3. Asserts
  none of the named subtasks still has a live carrier thread. **Must** be
  called after the owning scope's `close()` has returned (e.g. right after
  the `try`-with-resources block) — that is what makes a positive result
  meaningful rather than an in-flight race.

## Full example

```java
@ExtendWith(ScopewardExtension.class)
class OrderServiceTest {

    @Test
    void paymentFailureCancelsInventoryReservation(Scopeward sw) throws InterruptedException {
        try (var scope = StructuredTaskScope.<Object>open()) {
            scope.fork(sw.failing("payment", () -> new PaymentDeclinedException("card declined")));
            scope.fork(sw.blocking("inventory-reservation"));

            sw.awaitStarted("inventory-reservation");
            sw.release("payment");

            sw.assertFailurePropagates(scope::join, PaymentDeclinedException.class);
            sw.assertSiblingCancelled("inventory-reservation");
        }
        sw.assertNoThreadLeakAfterClose("payment", "inventory-reservation");
    }
}
```

## Escape hatch

`sw.instrumentation()` exposes the underlying `Instrumentation` instance
directly — useful for advanced scenarios like tracking a raw, unmanaged
thread a buggy subtask leaks (see `ExampleScenarioTest` in this repo for a
worked example of exactly that, used to prove `assertNoThreadLeakAfterClose`
catches a real leak).

## Out of scope (v0.1)

- Custom `Joiner` implementations beyond the JDK's built-in policies.
- Real-timing/race-based fault injection.
- Non-JUnit-5 test frameworks.
