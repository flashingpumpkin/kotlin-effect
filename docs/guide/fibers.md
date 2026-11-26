# Fibers and interruption

A fiber runs one effect. Each fiber is a thread from the runtime's `FiberExecutor`, a virtual thread by default. Nothing suspends: a fiber that waits blocks its thread, which costs little on a virtual thread.

<<< FibersDocs.kt#a fiber is a thread

The operators in [Concurrency](concurrency.md) start and manage fibers for you. This page covers the fibers themselves, for when you need to start work and come back to it later.

## Forking and joining

`fork` starts an effect on a new child fiber and succeeds at once with its `Fiber`. `join` waits for the fiber to end and ends the same way.

<<< FibersDocs.kt#fork starts a fiber and join waits for it

A typed failure or a defect of the fiber becomes the joiner's. `await` waits as well, and succeeds with the fiber's `Exit` whatever it was, so it never fails.

<<< FibersDocs.kt#join fails the way the fiber failed

Every fiber has an `id`, which is also what `Effect.fiberId` returns inside it and what an interruption cause names.

<<< FibersDocs.kt#a fiber has an id

`status` looks without waiting. It succeeds with `FiberStatus.Running` while the fiber runs and with `FiberStatus.Done`, which holds the `Exit`, once it has ended.

<<< FibersDocs.kt#status reports whether a fiber is running

`Fiber.joinAll` joins a list of fibers in order and collects their values. `Fiber.awaitAll` collects their exits. `Fiber.interruptAll` interrupts every fiber and then waits until all of them have run their finalizers.

<<< FibersDocs.kt#operators over several fibers

## Interrupting a fiber

`interrupt` interrupts a fiber, waits until its finalizers have run, and succeeds with its `Exit`. `interruptFork` only requests the interruption and returns at once. A fiber that has already ended keeps its exit, and interrupting twice is harmless.

<<< FibersDocs.kt#interrupt waits for the finalizers and interruptFork does not

The `Deferred` in this example and the ones below makes sure the fiber has started before it is interrupted. [State](state.md) covers `Deferred`.

## Children and daemons

A fiber started with `fork` is a child of the fiber that forked it. When the parent ends, it interrupts every child that is still running and waits for it. The failure of a child that nobody joins does not change the parent's exit.

<<< FibersDocs.kt#a child is interrupted when its parent ends

`awaitAllChildren` makes an effect wait for every child it forked, before it ends with its own outcome. Without it, the children below are interrupted while they sleep and send nothing.

<<< FibersDocs.kt#awaitAllChildren waits for the children instead

`forkDaemon` starts a fiber that outlives the fiber that forked it. It runs until it ends or until the runtime closes, which interrupts it and waits for it. `awaitAllChildren` does not wait for daemons.

<<< FibersDocs.kt#forkDaemon outlives its parent

## Interruption

Interruption is a third way for an effect to end, beside success and failure. Its cause names the fiber that asked for it. `Effect.interrupt` interrupts the current fiber, and `onInterrupt` runs an effect only when the effect it wraps ends in interruption.

<<< FibersDocs.kt#Effect interrupt interrupts the current fiber

<<< FibersDocs.kt#onInterrupt runs only on interruption

`uninterruptible` runs an effect without interruption. An interruption that arrives meanwhile is deferred, not dropped. It is raised where the region ends, before the next step runs, and it does not undo what the region did.

<<< FibersDocs.kt#uninterruptible finishes the region first

`interruptible` makes an effect interruptible again inside an uninterruptible region. It opens a hole in the region for that effect only.

<<< FibersDocs.kt#interruptible opens a hole in an uninterruptible region

`Effect.uninterruptibleMask` runs the effect its function builds without interruption. The function receives a `Restore`, which runs a part of the effect as interruptible as the code around the mask was. Use it to acquire something and register its release in one protected region while the work in between can still be interrupted. [Resources and sagas](resources.md) shows operators built this way.

<<< FibersDocs.kt#uninterruptibleMask protects acquire and release

`Effect.interruptibleMask` is the reverse. Its effect runs as interruptible, and its `Restore` runs a part with the interruptibility in force outside. When the caller made the whole thing uninterruptible, the restored part stays protected and the rest can be interrupted.

<<< FibersDocs.kt#interruptibleMask restores the interruptibility of the caller

## Fiber-local values

A `FiberRef` holds a value per fiber, as a `ThreadLocal` does per thread. `FiberRef.make` creates one with an initial value. `get` reads the current fiber's value and `set` changes it. A forked fiber starts with a copy of its parent's values, and its own changes stay local. `locally` runs an effect with another value and restores the previous one afterwards, however the effect ends. Fibers forked inside it inherit that value.

<<< FibersDocs.kt#a fiber ref holds a value per fiber

## Blocking code

Interrupting a fiber calls `Thread.interrupt()` on its thread. Blocking calls in the JDK that honour it, such as `BlockingQueue.take` or `Thread.join`, end with an `InterruptedException`, which the fiber treats as interruption.

<<< FibersDocs.kt#blocking code that honours Thread interrupt can be interrupted

Code that ignores `Thread.interrupt()`, such as a loop that never checks the flag or a library that catches `InterruptedException` and carries on, keeps running until it returns. The interruption, and anything waiting for it such as `interrupt`, a [timeout](time.md) or the end of a race, is delayed until then. Give such calls a timeout of their own.
