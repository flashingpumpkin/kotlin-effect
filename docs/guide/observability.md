# Observability

Logging, timing and tracing are decided where the runtime is built. Code that builds effects only names its operations with `named`, and the runtime wraps each named effect with the interceptors it was created with.

## Naming operations

`named` marks an effect as the operation with the given name, described by attributes. A runtime with no interceptors runs the effect unchanged, so naming costs nothing until something listens.

<<< ObservabilityDocs.kt#named marks an operation

Each run of a named effect gets an `Operation`, which carries the `name` and the `attributes` of that run. The examples below name this effect:

<<< ObservabilityDocs.kt#decl:reserveStock

## Interceptors

An `Interceptor` returns the effect to run in place of a named one. Pass interceptors to `EffectRuntime.create`, or to `TestRuntime.create` in a test. Two builders cover the usual cases.

`Interceptor.observing` calls a function when a named effect ends, with the `Operation`, the time it took on the runtime's clock and its `Exit`. Use it for metrics and for a log line per operation.

<<< ObservabilityDocs.kt#observing sees the name the time and the exit

`Interceptor.around` calls a function on the fiber's thread before the effect starts. That function returns a second function, which is called on the same thread when the effect ends, also after a failure, a defect or an interruption. Use it for a log context, a span or anything else that is opened and closed on one thread.

<<< ObservabilityDocs.kt#around opens and closes on the fiber thread

The first interceptor in the list is the outermost: it enters first and leaves last. A named effect inside another named effect is wrapped again, so its operation opens and closes inside the outer one.

<<< ObservabilityDocs.kt#the first interceptor is the outermost

## Changing how an effect runs

An interceptor may do more than watch. Implement `intercept` to return a different effect with the same value and error types, for example one with a timeout. This interceptor gives every operation whose name starts with `http.` a deadline.

<<< ObservabilityDocs.kt#decl:Deadline

<<< ObservabilityDocs.kt#an interceptor that changes how the effect runs

## Annotating the running operation

`Effect.annotate` adds attributes to the innermost named effect running on the fiber. Use it for facts that are known only once the work has started, such as the id of a saved record. An interceptor that reads `attributes` when the effect ends sees them all.

<<< ObservabilityDocs.kt#annotate adds attributes to the running operation

A fiber forked inside a named effect annotates that same operation. Outside any named effect, and on a runtime with no interceptors, `annotate` does nothing.

## A throw from an interceptor

A function passed to `observing` or `around` that throws makes the named effect die with that throw, even when the effect itself succeeded. Keep interceptors from throwing, or catch inside them, when a broken metrics backend must not fail the work.

<<< ObservabilityDocs.kt#a throw from an interceptor is a defect of the named effect

## Reporting failures nobody sees

A `FailureReporter` receives the `Cause` of a failure that would otherwise be lost. Pass reporters to `EffectRuntime.create`. A reporter is called on the fiber's thread, and a throw from it goes to the thread's uncaught exception handler.

<<< ObservabilityDocs.kt#decl:CollectingReporter

The runtime reports a defect on a fiber that may have no caller waiting for its outcome: a fiber started by `runFork` or `runFuture`, and a fiber started with `forkDaemon`.

<<< ObservabilityDocs.kt#a defect on a forked fiber is reported

<<< ObservabilityDocs.kt#a defect on a daemon fiber is reported

A defect behind a future is reported as well as carried by the future, because a future is often started and never read.

<<< ObservabilityDocs.kt#a defect behind a future is reported

Some failures are not reported, because someone already holds them:

- a defect that `runSync` or `runExit` returns to its caller;
- a defect on a child fiber started with `fork`, which its parent joins or awaits;
- a typed failure or an interruption on any fiber.

<<< ObservabilityDocs.kt#what the caller sees is not reported

`reported` marks an effect whose failure must reach the reporters wherever it runs. It tells them about a typed failure or a defect and leaves the outcome unchanged. An interruption is not reported.

<<< ObservabilityDocs.kt#reported marks an effect whose failure must be seen
