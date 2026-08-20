# scopeward — Design Details

## Why this exists

`StructuredTaskScope` promises clean failure propagation and sibling
cancellation, but that promise is easy to violate silently — a subtask
started outside the scope, a raw thread a subtask leaks and forgets to
join, a test that never actually calls `join()` — and hard to test without
racing on real timing, since the natural failure modes are timing-dependent.
No existing OSS tool covers this specifically: jcstress/Lincheck test JVM
memory-model linearizability at a much lower level, and `junit5-looming`
runs tests *on* virtual threads without touching this contract at all.

## Architecture — four files

1. **`Scopeward.java`** — the test-scoped fixture injected by the
   extension. Wraps subtask bodies (`subtask`, `failing`, `blocking`),
   exposes the deterministic control primitives (`awaitStarted`,
   `awaitFinished`, `release`), and the three contract assertions
   (`assertSiblingCancelled`, `assertFailurePropagates`,
   `assertNoThreadLeakAfterClose`).
2. **`ScopewardExtension.java`** — a `ParameterResolver` that hands each
   `@Test` method its own fresh `Scopeward` instance, scoped per test
   method via the JUnit 5 extension store.
3. **`internal/Instrumentation.java`** — the actual latch/barrier
   machinery. Per named subtask it tracks: a `started` latch (counted down
   the instant the body begins running), a `gate` latch (for subtasks that
   must not run until explicitly released), a `finished` latch, whether an
   `InterruptedException` was observed, and the carrier `Thread` reference.
4. **`internal/Assertions.java`** — the three v0.1 contract checks as pure
   static methods over an `Instrumentation`, so they're independently
   testable without going through the fluent `Scopeward` API.

## The fork-order problem (why gating exists)

`StructuredTaskScope`'s shutdown-on-failure is not gated on `join()` being
called: a subtask that fails calls `scope.shutdown()` immediately, from its
own thread, the moment it completes. This was confirmed empirically while
building this library: forking a subtask that throws immediately, followed
by forking a second "sibling should be cancelled" subtask, **can result in
the second subtask's body never running at all** — `fork()` becomes a
no-op once the scope has begun shutting down. A test built around
"probably B started before A failed" is exactly the kind of unreliable race
scopeward exists to eliminate.

The fix: `Scopeward.failing(name, exceptionSupplier)` wraps the failing
body behind an internal gate that only opens when the test calls
`release(name)`. A scenario therefore always:

1. Forks the failing subtask (it blocks on the gate, not yet failing).
2. Forks the sibling(s).
3. Calls `awaitStarted(siblingName)` — blocks until the sibling's body has
   genuinely entered its instrumented wrapper.
4. Calls `release(failingName)` — *now* the failure happens, guaranteed
   after the sibling has started.

This ordering is enforced by `CountDownLatch` signals, not timeouts. The
`Duration` timeouts on `awaitStarted`/`awaitFinished` are deadlock guards
only (so a genuinely-broken scenario fails fast in a test run instead of
hanging forever) — they play no role in the correctness of the ordering
itself, which comes entirely from the latch counting down exactly when the
subtask body starts executing.

## Contract 3 and structured concurrency's own guarantee

`StructuredTaskScope.close()` already guarantees that every subtask forked
*through the scope* has terminated before `close()` returns — so contract 3
cannot be violated by the JDK's own subtask threads. The genuine violation
`assertNoThreadLeakAfterClose` catches is a subtask body that starts its
*own* unmanaged `Thread` (e.g. to hand off blocking I/O) and forgets to
join it before returning — that thread is invisible to the scope's
structure and can genuinely outlive `close()`. `ExampleScenarioTest`
demonstrates exactly this.

## `--enable-preview` — the exact working Maven configuration

Structured concurrency (`StructuredTaskScope`) is a preview feature even on
JDK 25. This combination is what actually works, verified end to end
(`mvn compile`, `mvn test`, and running the packaged jar's classes
directly with `java --enable-preview`):

```xml
<properties>
  <maven.compiler.release>25</maven.compiler.release>
</properties>

<build>
  <plugins>
    <plugin>
      <groupId>org.apache.maven.plugins</groupId>
      <artifactId>maven-compiler-plugin</artifactId>
      <version>3.13.0</version>
      <configuration>
        <release>25</release>
        <compilerArgs>
          <arg>--enable-preview</arg>
        </compilerArgs>
      </configuration>
    </plugin>
    <plugin>
      <groupId>org.apache.maven.plugins</groupId>
      <artifactId>maven-surefire-plugin</artifactId>
      <version>3.2.5</version>
      <configuration>
        <argLine>--enable-preview</argLine>
      </configuration>
    </plugin>
  </plugins>
</build>
```

Things that matter and are easy to get subtly wrong:

- **Use `<release>` in both places, not separate `<source>`/`<target>`.**
  `<maven.compiler.release>` alone is not read by all compiler-plugin
  versions consistently with `--enable-preview`; setting `<release>25</release>`
  explicitly inside the compiler plugin's own `<configuration>` is what
  reliably lines up the preview minor version with the compiled class file's
  preview flag. A mismatch here (e.g. compiling for release 25 preview but
  running on a JVM that reads it as a different release) throws
  `UnsupportedClassVersionError`-style failures at class load time, not at
  compile time — confusing to debug.
- **Surefire needs its own `--enable-preview` via `<argLine>`.** The
  compiler plugin's `--enable-preview` only affects `javac`; the forked JVM
  Surefire uses to actually run the tests is a separate process and needs
  the flag independently, or every test touching `StructuredTaskScope`
  fails at class-load time with `Preview features are not enabled`.
- **A downstream consumer's own build also needs `--enable-preview`** to
  compile and run against this library, since `StructuredTaskScope` in
  their code needs it regardless of how scopeward itself was built. This is
  an unavoidable consequence of depending on a JDK preview feature and is
  called out explicitly in the README rather than left as a surprise.

## Testing

- `ScopewardTest` validates `Instrumentation`'s ordering guarantees
  directly against a plain `ExecutorService`/raw `Thread`, independent of
  `StructuredTaskScope` — proving the latch/barrier machinery itself is
  correct in isolation.
- `ExampleScenarioTest` demonstrates each of the three contract assertions
  against real `StructuredTaskScope` usage, with **both** a passing case
  and an intentionally-broken case per contract, so the test suite proves
  the assertions actually catch violations rather than passing no matter
  what. This was additionally verified manually during development: with
  `assertSiblingCancelled`'s body temporarily stubbed to a no-op, the
  corresponding broken-case test failed as expected (see git history / PR
  description for the exact before/after run); the real implementation
  passes the full suite.

## Explicitly out of scope for v0.1

- Testing custom `Joiner` implementations beyond the JDK's built-in
  shutdown-on-failure/shutdown-on-success policies.
- Any real-timing/race-based fault injection.
- Non-JUnit-5 test frameworks.
