# Creating effects

An effect is a value that describes work. Creating it does nothing. The work happens each time a runtime runs it.

<<< EffectsDocs.kt#an effect is a description

This page lists the ways to create one. [Running effects](running.md) covers what the runtime does with it.

## Values and failures

`Effect.success` succeeds with a value it already has. `Effect.fail` fails with a typed error, which becomes part of the effect's type.

<<< EffectsDocs.kt#success and fail

`Effect.unit` succeeds with `Unit`. `Effect.never` does not finish until it is interrupted, which makes it useful under a timeout or in a race.

<<< EffectsDocs.kt#unit and never

`Effect.die` fails with a defect. A defect is a bug. It is not in the type, typed recovery does not see it, and `runSync` throws it as a `FiberFailure`.

<<< EffectsDocs.kt#die is a defect

## Wrapping ordinary code

`Effect.sync` wraps code that is not expected to throw. A throw inside it is a defect.

<<< EffectsDocs.kt#sync wraps code that cannot fail

`Effect.attempt` wraps code that may throw and turns the throw into a typed error. Give it a function from the throwable to your error type.

<<< EffectsDocs.kt#attempt turns a throw into a typed error

Without that function the error is the `Throwable` itself.

<<< EffectsDocs.kt#attempt without a mapping keeps the throwable

`Effect.defer` builds the effect at the moment it runs. Use it when the choice of effect depends on state that may have changed since the effect was created.

<<< EffectsDocs.kt#defer builds the effect when it runs

## From values you already have

`Effect.fromResult` lifts a result4k `Result`.

<<< EffectsDocs.kt#fromResult lifts a result

`Effect.fromNullable` fails with the error you name when the value is null.

<<< EffectsDocs.kt#fromNullable turns a missing value into an error

`Effect.done` turns an `Exit` back into an effect, and `Effect.failCause` fails with a whole `Cause`. Both are for code that stored an outcome and wants to hand it on unchanged.

<<< EffectsDocs.kt#done replays an exit

<<< EffectsDocs.kt#failCause fails with a whole cause

## From futures and callbacks

`Effect.future` waits for a `CompletionStage`. The fiber's thread blocks while it waits, which costs nothing on a virtual thread. A stage that fails is a defect.

<<< EffectsDocs.kt#future waits for a completion stage

`Effect.attemptFuture` maps a failed stage to a typed error, or keeps the `Throwable` when given no mapping.

<<< EffectsDocs.kt#attemptFuture maps a failed stage to a typed error

`Effect.callback` adapts an API that reports through a callback. The function you pass receives `resume`, which it calls once with the outcome. It returns an effect that cancels the registration, and that effect runs if the fiber is interrupted while it waits.

<<< EffectsDocs.kt#callback adapts an api that calls back

## Time and randomness

Time and randomness come from the runtime, so a test can control both. `Effect.sleep` waits on the runtime's clock.

<<< EffectsDocs.kt#sleep waits on the runtime clock

`Effect.now`, `Effect.currentTimeMillis` and `Effect.nanoTime` read that clock.

<<< EffectsDocs.kt#the clock is read through effects

`Effect.random` gives your function the runtime's `Random`. A seeded runtime repeats the same draws.

<<< EffectsDocs.kt#randomness comes from the runtime

## The current fiber

`Effect.yieldNow` gives other threads a chance to run. `Effect.fiberId` succeeds with the id of the fiber that runs it.

<<< EffectsDocs.kt#yieldNow and fiberId
