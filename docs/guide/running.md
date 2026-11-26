# Running effects

An `EffectRuntime` runs effects at the edge of the program, such as a controller, a scheduled job or `main`. Build one in the composition root and close it when the application stops. There is no global runtime.

## Creating a runtime

`EffectRuntime.create` takes three ports: a `Clock`, a `Random` and a `FiberExecutor`. Each has a default, so `EffectRuntime.create()` is enough for most programs. A runtime is `AutoCloseable`, so `use` closes it at the end of a block.

<<< RunningDocs.kt#create a runtime with its ports

`Clock` supplies the current instant, a monotonic time in nanoseconds and the way to sleep. `Clock.system()` is the default. A clock of your own implements the three functions.

<<< RunningDocs.kt#decl:FixedClock

<<< RunningDocs.kt#a clock of your own

In tests, the virtual clock of `TestRuntime` from `effect-test` is the usual choice. [Testing](testing.md) covers it.

`Random` supplies the draws behind `Effect.random`. `Random.system()` draws from `ThreadLocalRandom`. `Random.seeded` gives the same sequence every time the program starts, and the sequence carries on across runs on the same runtime.

<<< RunningDocs.kt#a seeded random repeats its draws

## Fiber executors

A fiber is a thread. The `FiberExecutor` starts each forked fiber on a thread that the fiber holds until it ends, and blocks while it waits. `FiberExecutor.virtualThreads()` is the default and starts a new virtual thread per fiber. `platformThreads()` starts a daemon platform thread. `of(ThreadFactory)` takes threads from a factory, and `of(Executor)` hands each fiber to an executor.

<<< RunningDocs.kt#fiber executors

A fiber that waits on another fiber keeps its thread. A bounded pool can therefore starve and stop making progress, so give `of(Executor)` an unbounded one. An event loop that does not give each fiber its own thread cannot be plugged in.

`FiberExecutor` is a functional interface with one function, `start`. An executor of your own can wrap another one.

<<< RunningDocs.kt#an executor of your own

## runSync

`runSync` runs the effect as the root fiber on the calling thread and returns a result4k `Result`. Because sequential code stays on the caller's thread, it keeps the caller's transaction, security context and MDC. Forked work runs on other threads.

<<< RunningDocs.kt#runSync runs on the calling thread

A success comes back as `Success` and a typed failure as `Failure`.

<<< RunningDocs.kt#runSync returns a result

A defect or an interruption is not a typed failure, so `runSync` throws it as a `FiberFailure`. Its `failure` property holds the whole `Cause`, its message is the cause rendered with `Cause.pretty`, and its `cause` is the first defect. A cause that holds a typed error beside a defect also throws.

<<< RunningDocs.kt#runSync throws FiberFailure on a defect

## runExit, runFork and runFuture

`runExit` also runs on the calling thread but never throws. It returns the `Exit`, which holds the whole cause of a failure.

<<< RunningDocs.kt#runExit returns the exit

`runFork` starts the effect on a new fiber from the executor and returns its `Fiber` at once. The fiber runs until it ends or until the runtime closes. [Fibers and interruption](fibers.md) covers what a `Fiber` can do.

<<< RunningDocs.kt#runFork starts a fiber

`runFuture` starts the effect on a new fiber and returns a `CompletableFuture` of its `Result`. A success or a typed failure completes the future normally. A defect or an interruption completes it exceptionally with a `FiberFailure`. Cancelling the future interrupts the fiber.

<<< RunningDocs.kt#runFuture returns a future

## Closing a runtime

`close` interrupts every fiber started by `runFork` or `forkDaemon` and waits for them to end. Call it when the application stops.

<<< RunningDocs.kt#close interrupts what is still running

## Exit

`Exit` is how an effect ended: `Exit.Success` with the value or `Exit.Failure` with the `Cause`. The companion builds both kinds, which is mostly useful in tests and with `Effect.done`.

<<< RunningDocs.kt#exits

`toResult` turns an exit into a `Result` whose failure is the whole cause.

<<< RunningDocs.kt#an exit as a result

## Cause

A `Cause` is why an effect failed. It holds a non-empty list of `reasons`, and each reason is a `Cause.Fail` with a typed error, a `Cause.Die` with a defect or a `Cause.Interrupt` naming the fiber that interrupted. `Cause.fail`, `Cause.die` and `Cause.interrupt` build a cause of one reason, and `combine` joins two causes in order. Concurrent operators and finalizers combine causes, so one failure can carry several reasons.

<<< RunningDocs.kt#a cause holds reasons

`failures`, `defects` and `interruptors` list each kind of reason in order. `hasFails`, `hasDies` and `hasInterrupts` report whether a kind is present, and `hasInterruptsOnly` whether every reason is an interruption.

<<< RunningDocs.kt#reading a cause

`map` transforms every typed error and leaves defects and interruptions alone. `findError` returns the first typed error when the cause holds no defect. When it does hold one, it returns the cause with every typed error turned into a defect, which is the rule typed recovery follows. `pretty` renders one line per reason, with the stack trace of each defect.

<<< RunningDocs.kt#mapping and finding the error

[Errors](errors.md) shows the operators that read and recover from a cause.

## FiberId

A `FiberId` names a fiber. A fiber's `id` and the value of `Effect.fiberId` inside it are the same, and an interruption cause records the id of the fiber that asked for it.

<<< RunningDocs.kt#fiber ids name the interrupter

## NonEmptyList

`NonEmptyList` is a list with at least one element, a `head` followed by a `tail`. The reasons of a cause are held in one, and so are the errors that validation collects. `NonEmptyList.of` builds one from its elements. `NonEmptyList.from` checks a list and fails with `NonEmptyList.EmptyList` when it is empty.

<<< RunningDocs.kt#non-empty lists

## Observing fibers

A second `EffectRuntime.create` takes a `FiberObserver`, which hears when each fiber starts, waits, resumes, blocks, unblocks and ends, together with its `FiberOrigin`. `FiberObserver.None` ignores every event. The virtual clock of `TestRuntime` uses it to know when every fiber is waiting. Both are marked `InternalEffectApi`, so a caller must opt in, and they carry no compatibility guarantee.

<<< RunningDocs.kt#observing fibers
