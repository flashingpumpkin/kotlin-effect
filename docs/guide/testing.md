# Testing

The `effect-test` module has a runtime for tests. Its clock is virtual, so a test of a timeout, a retry or a delayed message finishes without waiting, and its randomness is seeded, so a test repeats the same draws every time. Add the module as a test dependency.

## The test runtime

`TestRuntime.create` builds an `EffectRuntime` on a `TestClock` and a seeded `Random`. It takes a `seed`, which defaults to zero, an `executor` for forked fibers, which defaults to virtual threads, and the `interceptors` and `reporters` that [Observability](observability.md) describes.

<<< TestingDocs.kt#a test runtime

Pass a decorated executor, such as the one the [Spring Boot](../integrations/spring.md) integration builds, to keep context propagation under virtual time.

## Virtual time

The clock starts at the epoch. While a `runSync` or `runExit` call of the test runtime is in progress and every fiber is waiting, the clock moves by itself to the next pending wake time. A test that sleeps for two hours returns at once.

<<< TestingDocs.kt#time moves by itself while runSync waits

`clock.elapsed` reports the virtual time that has passed since the epoch. `clock.setTime` moves the clock to an instant, which is how a test starts at a date that matters to the code under test.

<<< TestingDocs.kt#setTime moves the clock to an instant

Fibers started with `runFork` are not covered by a `runSync` call, so the clock does not move for them by itself. Move it from the test thread with `clock.adjust`, which wakes the due sleepers one at a time in order of wake time and returns once every fiber is waiting again or has ended. `clock.sleeps` lists the wake times still pending. Use this to check what has happened at each step.

<<< TestingDocs.kt#step by step with runFork and adjust

Call `adjust` and `setTime` from the test thread, never from inside a fiber.

## Checking results

`expectSuccess` returns the value of a `Success` and `expectFailure` returns the error of a `Failure`. Each throws an `AssertionError` that shows the other outcome, so a test reads the value without a cast.

<<< TestingDocs.kt#expectSuccess and expectFailure

## Seeded randomness

`Effect.random` draws from the runtime's `Random`. Two test runtimes with the same seed give the same draws, and so does every run of the test. Ids that a `DurableQueue` draws for offers without an id come from the same source.

<<< TestingDocs.kt#a seed repeats the same draws

## Timeouts and retries

A timeout races the effect against a sleep on the runtime's clock. Under the test runtime the sleep ends as soon as nothing else can happen, so the test checks the outcome and the exact time at which it happened.

<<< TestingDocs.kt#a timeout without waiting

A retry waits on the same clock between attempts. Record the instant of each attempt to check the backoff.

<<< TestingDocs.kt#a retry backoff without waiting

[Time and schedules](time.md) lists the schedules a retry can use.

## Fibers that block

The clock moves only when every fiber is waiting. A fiber that sleeps or waits on a `Deferred` waits inside the runtime, and the test runtime sees it wake.

A `Latch` and a `Semaphore` block in `java.util.concurrent`, which can wake a thread without the runtime knowing. While any fiber is blocked in such a primitive, the clock moves only after it has looked at the state of every waiting fiber's thread twice, a short real pause apart, and seen nothing change. The pause is about a millisecond for virtual threads and 50 milliseconds for platform threads, so a test with many such steps on platform threads runs measurably slower. A fiber released by a latch therefore still resumes at the virtual time the latch opened.

<<< TestingDocs.kt#a fiber released by a latch resumes at the right time

This check reads thread states, which is a heuristic. A fiber blocked in your own code inside `Effect.sync`, for example on a socket or a lock of your own, counts as running, and the clock does not move until that code returns. Keep blocking calls that should take virtual time out of tests, or replace them with a fake port.

## Checking a queue store

`QueueStoreContract.verify` runs the rules every `QueueStore` must keep against an implementation. It takes a runtime and a function that builds a fresh store, needs no test framework, and throws an `AssertionError` that names the rule that was broken. Call it from a test of every store you write.

<<< TestingDocs.kt#a queue store keeps the contract

[Durable queues](durable-queues.md) describes the rules.
