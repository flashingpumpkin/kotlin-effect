# Errors

An effect can fail in two ways. A typed error is part of the effect's type, `Effect<A, E>`, and is a failure the caller is expected to handle, such as a declined payment. A defect is a bug or an unexpected throw. It is not in the type, typed recovery does not see it, and `runSync` throws it as a `FiberFailure`.

<<< ErrorsDocs.kt#typed errors and defects

The examples on this page use one sealed error type and two effects: `declined` fails with a typed error and `gatewayBug` dies with a defect.

<<< ErrorsDocs.kt#decl:PaymentError

<<< ErrorsDocs.kt#decl:declined

<<< ErrorsDocs.kt#decl:gatewayBug

Behind every failure is a `Cause`, which can hold typed errors, defects and interruptions together. [Running effects](running.md) describes it.

## Recovering

`catch` recovers from a typed error with the effect its handler returns. The handler may fail with another error type, or with none. A defect passes through without reaching the handler, and a throw inside the handler is a defect.

<<< ErrorsDocs.kt#catch recovers from a typed error

`catchIf` recovers only from errors that match a predicate. Every other outcome passes through unchanged.

<<< ErrorsDocs.kt#catchIf recovers from matching errors

`catchOnly` recovers from one subtype of the error, such as one case of a sealed interface. The error type of the result stays the same, because Kotlin cannot subtract a type.

<<< ErrorsDocs.kt#catchOnly recovers from one subtype

`catchCause` sees the whole cause, defects and interruptions included. While the fiber is being interrupted from outside, its handler does not run.

<<< ErrorsDocs.kt#catchCause sees the whole cause

`catchDefect` recovers from a defect and receives the first one in the cause. A typed failure or an interruption passes through.

<<< ErrorsDocs.kt#catchDefect recovers from a defect

## Matching

`match` folds the typed error and the success value into one value. The result cannot fail with a typed error. A defect or an interruption still passes through.

<<< ErrorsDocs.kt#match folds both sides into a value

`matchEffect` continues with one of two effects, and the chosen effect's failure is the result's failure.

<<< ErrorsDocs.kt#matchEffect continues with another effect

`matchCause` and `matchCauseEffect` do the same with the whole cause, so defects reach them too.

<<< ErrorsDocs.kt#matchCause and matchCauseEffect see defects too

## Moving the outcome into the value

`result` succeeds with a result4k `Result` that holds the value or the typed error. A defect passes through. `exit` succeeds with the `Exit`, whatever it was, defects and interruptions included.

<<< ErrorsDocs.kt#result and exit move the outcome into the value

`sandbox` exposes the whole cause as the typed error, so the typed operators above can see defects. `unsandbox` puts the cause back.

<<< ErrorsDocs.kt#sandbox exposes the cause as the error

`ignore` discards the value and any typed error. A defect still passes through.

<<< ErrorsDocs.kt#ignore discards the outcome

## Turning errors into defects

`orDie` turns a typed error into a defect, for an error that the caller cannot handle. An error that is a `Throwable` becomes the defect itself, and any other becomes an `IllegalStateException` that names it. `orDieWith` builds the defect with a function.

<<< ErrorsDocs.kt#orDie and orDieWith turn an error into a defect

## Observing failures

The tap operators run an effect when a failure happens and keep the original outcome. `tapError` runs on a typed error and `tapCause` on the cause of any failure. A failure of the tapped effect replaces the original one.

<<< ErrorsDocs.kt#tapError and tapCause observe a failure

`tapDefect` runs on the first defect of a failure that holds one.

<<< ErrorsDocs.kt#tapDefect observes a defect

`tapBoth` runs one effect on a typed error and another on the success value.

<<< ErrorsDocs.kt#tapBoth observes either side

## Trying alternatives

`Effect.firstSuccessOf` runs effects one after another until one succeeds and does not run the rest. A typed failure moves on to the next effect, and a defect stops the search. When every effect fails, the result fails with the last error.

<<< ErrorsDocs.kt#firstSuccessOf tries each effect in turn

## A typed error beside a defect

Concurrent operators and finalizers can produce a cause that holds a typed error and a defect together. Typed recovery treats such a cause as a defect: `catch` does not run, and every typed error in the cause is turned into a defect. A typed error that is a `Throwable` becomes that defect, and any other becomes an `IllegalStateException` that names it. `runSync` throws such a cause as a `FiberFailure` in the same way.

<<< ErrorsDocs.kt#a typed error beside a defect

`catchCause`, `catchDefect` and `sandbox` see the cause as it is and can recover from it.
