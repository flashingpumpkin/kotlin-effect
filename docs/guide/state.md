# State

Fibers share state through three values: `Ref` for a value that pure functions change, `SynchronizedRef` for a value that effects change, and `Deferred` for an outcome that one fiber completes and others wait for. Each is created by an effect, so every run of the program gets a fresh one.

## Ref

`Ref.make` creates a reference that holds a value. `get` reads it, and `update` replaces it with a function of it. Each operation is atomic, so a hundred fibers that each add one never lose an update.

<<< StateDocs.kt#a ref is shared between fibers

`set` replaces the value. `getAndSet` does the same and returns the old value. `updateAndGet` and `getAndUpdate` apply a function and return the new and the old value.

<<< StateDocs.kt#set and the get and update variants

`modify` computes a result and a new value from the current value in one atomic step. Use it when the answer depends on the value you are changing, such as taking stock only when enough is left.

<<< StateDocs.kt#modify computes a result and a new value together

`updateIf` applies the function only when a condition holds, and returns whether it did. The check and the change are one step, so two fibers cannot both see `"paid"` and both ship.

<<< StateDocs.kt#updateIf changes the value only when the condition holds

`Ref` is backed by an `AtomicReference`. Under contention an update function can run more than once before its result is stored, so it must not have side effects. A throw inside it is a defect and leaves the value unchanged.

## SynchronizedRef

`SynchronizedRef` runs its updates one at a time, in the order they arrive. It has every method of `Ref` except `updateIf`.

<<< StateDocs.kt#a synchronized ref has the methods of a ref

Its own methods take an update that is an effect. `updateEffect` runs the effect with the current value and stores what it succeeds with. Because updates queue, the effect runs exactly once per update. Here twenty fibers each issue an order number and append it, and none is lost or issued twice.

<<< StateDocs.kt#effectful updates run one at a time

When the update fails, dies or is interrupted, the value stays as it was and the failure is the outcome of the update.

<<< StateDocs.kt#a failed update leaves the value unchanged

`updateAndGetEffect` returns the new value and `getAndUpdateEffect` the old one. `modifyEffect` computes a result alongside the new value, as `modify` does.

<<< StateDocs.kt#the effectful variants return the old or the new value

`get` reads the value without waiting for an update in progress. Updates are not reentrant: an update that calls another update on the same reference waits for itself for ever. Use `Ref` when the update is a pure function, since it never makes a fiber wait.

## Deferred

A `Deferred` holds an outcome that does not exist yet. `Deferred.make` creates an empty one. `await` waits until it is complete and then ends with its outcome, and `succeed` completes it with a value. Every fiber that waits receives the same outcome.

<<< StateDocs.kt#await waits until another fiber succeeds

A deferred is completed once. The first completion wins and returns true, and later ones return false and change nothing.

<<< StateDocs.kt#the first completion wins

A deferred can also complete with a failure. `fail` takes a typed error, `failCause` a whole `Cause`, `die` a defect, and `interrupt` an interruption by the calling fiber. A waiter ends with that failure, which [Errors](errors.md) shows how to recover from.

<<< StateDocs.kt#fail, failCause, die and interrupt complete with a failure

`done` completes the deferred with an `Exit` you already have. `complete` runs an effect once and completes the deferred with however that effect ended.

<<< StateDocs.kt#done completes with an exit and complete with an effect

`isDone` and `poll` look without waiting. `poll` gives a `Failure` of `Deferred.Pending` while the deferred is empty, and afterwards a `Success` that holds the outcome as an effect.

<<< StateDocs.kt#isDone and poll look without waiting

An interruption ends a fiber's wait in `await` without completing the deferred, and the other waiters still receive the outcome. A deferred also serves as a gate in tests: one fiber signals that it reached a point, and the test waits for that signal instead of for time to pass.
