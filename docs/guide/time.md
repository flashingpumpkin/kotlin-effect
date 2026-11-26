# Time and schedules

Every operator on this page reads time from the runtime's `Clock`. The examples run on a `TestRuntime`, whose clock is virtual: it moves forward on its own whenever every fiber is waiting, so a sleep of thirty minutes returns at once and the test can assert how much virtual time passed. [Testing](testing.md) covers `TestRuntime`.

## Waiting and measuring

`Effect.sleep` waits for a duration on the runtime clock. `delay` sleeps first and then runs the effect it is called on. Interruption ends the wait.

<<< TimeDocs.kt#sleep and delay wait on the runtime clock

`timed` measures how long an effect took on the runtime clock and pairs the duration with its value.

<<< TimeDocs.kt#timed measures an effect

## Timeouts

`timeout` fails with the typed error you give it when an effect has not ended after a duration. At the deadline the effect is interrupted, its finalizers run, and then the timeout error is returned.

<<< TimeDocs.kt#timeout fails with a typed error and interrupts the effect

The effect stays on the current fiber and thread, and only a watchdog runs elsewhere. It therefore keeps whatever the thread carries, such as a transaction or a security context.

<<< TimeDocs.kt#timeout keeps the effect on the current thread

`timeoutOrElse` continues with a fallback effect when the duration passes first.

<<< TimeDocs.kt#timeoutOrElse continues with a fallback

A few behaviours follow from timing out by interruption.

- A handler inside the effect, such as `catch` or `catchCause`, cannot swallow the timeout.
- Blocking code that ignores `Thread.interrupt()` delays the timeout until it returns. [Fibers and interruption](fibers.md) explains why.
- A result produced inside an uninterruptible region after the deadline is kept.
- An interruption from outside wins over the timeout.

## Retrying

`retry` runs an effect again after a typed failure, as long as a `Schedule` continues. Each typed error is the schedule's input, and the fiber sleeps the schedule's delay before the next attempt. When the schedule stops, `retry` fails with the last error.

`Schedule.recurs(3)` allows three recurrences. A retried effect therefore runs at most four times: the first attempt and three retries.

<<< TimeDocs.kt#recurs three times means four runs

A success ends the retries. Here the first two attempts fail, and the exponential schedule waits one second and then two.

<<< TimeDocs.kt#retry stops at the first success

A defect or an interruption is never retried. Both pass through on the first attempt.

<<< TimeDocs.kt#a defect or an interruption is never retried

`retryWhile` retries while the typed error matches a predicate, and `retryUntil` until it does. Either stops with the first error that ends it. Without a schedule they retry at once and without limit. With one they also stop when the schedule stops.

<<< TimeDocs.kt#retryWhile and retryUntil look at the error

`retryOrElse` continues with another effect when the schedule stops, instead of failing. The function receives the last typed error and the schedule's last output, and may fail with another error type.

<<< TimeDocs.kt#retryOrElse continues when the schedule stops

`eventually` retries at once after every typed failure until the effect succeeds, so its error type is `Nothing`. A defect or an interruption is not retried.

<<< TimeDocs.kt#eventually retries until it succeeds

## Repeating

`repeat` runs an effect, then runs it again as long as a schedule continues, sleeping the schedule's delay after each run ends. Each success value is the schedule's input. It succeeds with the schedule's last output, not the effect's value, and stops at the first failure. `Schedule.recurs(n)` allows n repetitions, so n + 1 runs.

<<< TimeDocs.kt#repeat succeeds with the last output of the schedule

`repeatWhile` repeats while the value matches a predicate, and `repeatUntil` until it does. Both succeed with the last value. Without a schedule they repeat at once. With one they also stop when the schedule stops.

<<< TimeDocs.kt#repeatWhile and repeatUntil look at the value

`repeatOrElse` recovers from a typed failure during the repetition with a function of the error.

<<< TimeDocs.kt#repeatOrElse recovers from a failure

`forever` runs an effect again after every success. It ends only with the first failure, defect or interruption, so its success type is `Nothing`.

<<< TimeDocs.kt#forever runs until the first failure

`replicate` runs an effect a number of times in sequence and collects the values. It stops at the first failure.

<<< TimeDocs.kt#replicate runs an effect several times

## Schedules

A `Schedule<In, Out>` decides at each step whether to go on and how long to wait first. It takes an input, which is the typed error for `retry` and the success value for `repeat`, and gives an output. A schedule value holds no state of its own: every run starts from the beginning, so one value can be shared between fibers and runs.

The examples in this section use a helper that repeats an effect on a fresh `TestRuntime` and records the virtual time at which each run starts.

<<< TimeDocs.kt#decl:startTimes

## Schedule constructors

| Constructor | Recurs | Waits | Output |
| --- | --- | --- | --- |
| `recurs(n)` | `n` times | nothing | the recurrence count from zero |
| `once` | once | nothing | the recurrence count |
| `forever` | without end | nothing | the recurrence count |
| `spaced(d)` | without end | `d` after each run ends | the recurrence count |
| `fixed(d)` | without end | until the next slot of a cadence of `d` | the recurrence count |
| `exponential(base, factor)` | without end | `base`, then times `factor` each step, 2 by default | the delay |
| `fibonacci(one)` | without end | `one`, `one`, then the sum of the last two | the delay |
| `linear(base)` | without end | `base`, twice `base`, three times `base` | the delay |
| `fromDelays(list)` | once per delay | each delay in turn | the delay |
| `elapsed` | without end | nothing | the time since the first step |
| `during(d)` | until `d` has passed | nothing | the time since the first step |
| `identity()` | without end | nothing | its input |
| `recurWhile(p)`, `recurUntil(p)` | while, or until, the input matches | nothing | its input |
| `unfold(initial, next)` | without end | nothing | a state advanced by `next` |

A schedule that recurs without end and without delay is meant to be combined with one that stops or waits.

<<< TimeDocs.kt#recurs once and forever

`spaced` waits a fixed time after each run ends. `fixed` keeps a cadence, so the time a run takes is subtracted from the wait. The cadence starts when the first run ends. After a run overruns the interval the next one starts at once, and missed slots are not replayed. Here each run takes a second.

<<< TimeDocs.kt#spaced and fixed

`exponential`, `fibonacci` and `linear` grow the delay at each step.

<<< TimeDocs.kt#exponential fibonacci and linear

<<< TimeDocs.kt#fromDelays waits each delay once

`identity`, `recurWhile` and `recurUntil` look at the input. Under `repeat`, the input is the value of each run.

<<< TimeDocs.kt#identity recurWhile and recurUntil look at the input

`unfold` outputs a state that it advances at each step.

<<< TimeDocs.kt#unfold carries a state

## Combining schedules

`and` continues while both schedules continue and waits the longer of their two delays. It stops as soon as either stops. Its output pairs both outputs. `Schedule.exponential(200.milliseconds) and Schedule.recurs(3)` is the usual way to bound a growing delay.

<<< TimeDocs.kt#and waits the longer delay and stops with either

`or` continues while either schedule continues and waits the shorter delay of those still continuing. A side that has stopped keeps its last output.

<<< TimeDocs.kt#or waits the shorter delay and stops with both

`andThen` runs one schedule until it stops and then the other. Both must have the same output type.

<<< TimeDocs.kt#andThen runs one schedule after the other

## Limits on time

`upTo` stops a schedule once a duration has passed on the runtime clock since its first step. `and` with `Schedule.during` does the same. `Schedule.elapsed` outputs the time since the first step.

<<< TimeDocs.kt#upTo during and elapsed stop on time

`resetAfter` starts a schedule again from the beginning once a duration has passed since it last started. Here the exponential delay grows to four seconds, and at seven seconds it starts again from one.

<<< TimeDocs.kt#resetAfter starts the schedule again

## Changing delays

`modifyDelay` replaces each delay with a function of the output and the old delay. `addDelay` adds a delay computed from the output. `delayed` replaces each delay with a function of the old one.

<<< TimeDocs.kt#modifyDelay addDelay and delayed change the delays

`jittered` scales each delay by a random factor between 0.8 and 1.2, so that many clients do not retry at the same moment. The factor comes from the runtime's `Random`, so a seeded runtime reproduces the delays.

<<< TimeDocs.kt#jittered varies each delay

## Stopping on inputs and outputs

`whileOutput` stops at the first output that does not match a predicate, and `untilOutput` at the first that does.

<<< TimeDocs.kt#whileOutput and untilOutput stop on the output

`whileInput` and `untilInput` do the same with the input. `passthrough` makes the schedule output its input in place of its own output, so `repeat` succeeds with the last value.

<<< TimeDocs.kt#whileInput untilInput and passthrough

`mapInput` adapts each input before the schedule sees it.

<<< TimeDocs.kt#mapInput adapts the input

## Shaping the output

`map` transforms every output and leaves the decisions and delays alone. `collectAllOutputs` collects the output of every recurrence into a list. The output of the final step, which stopped the schedule, is not included.

<<< TimeDocs.kt#map and collectAllOutputs shape the output
