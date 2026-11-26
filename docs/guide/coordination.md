# Coordination

Fibers coordinate through three values: a `Semaphore` limits how many of them do something at once, a `Queue` hands items from producers to consumers, and a `Latch` holds them until something has happened. Each is created by an effect. A fiber that waits on one of them blocks its thread, which costs nothing on a virtual thread, and stays interruptible while it waits.

## Semaphore

`Semaphore.make` creates a semaphore with a number of permits. `withPermit` runs an effect while holding one permit and returns it however the effect ends. Use it to cap the load on something shared, such as a connection pool or a partner's API.

<<< CoordinationDocs.kt#withPermit limits how many run at once

`take` waits until permits are free and takes them, and `release` returns them. `available` reads how many are free. Prefer `withPermit` and `withPermits`, which cannot forget to release.

<<< CoordinationDocs.kt#take, release and available

`withPermits` holds several permits for one effect, for work that weighs more than the rest.

<<< CoordinationDocs.kt#withPermits holds several permits

`tryTake` takes permits only when they are free at once and returns whether it did. `withPermitsOrElse` runs the effect when the permits are free and the alternative otherwise. Neither waits, so use them to shed load instead of queueing it.

<<< CoordinationDocs.kt#tryTake and withPermitsOrElse never wait

Permits go to waiting fibers in the order they arrived. `tryTake` also returns false when another fiber is already waiting, even if enough permits are free. A count below one for `take`, `release` or `withPermits`, or a negative count for `make`, is a defect.

## Queue

A `Queue` is first in, first out. `offer` adds an item and `take` removes the oldest one, waiting while the queue is empty.

<<< CoordinationDocs.kt#a bounded queue hands items over in order

The queue's constructor decides what happens when it is full.

| Constructor | When full |
| --- | --- |
| `Queue.bounded(capacity)` | An offer waits until there is room. |
| `Queue.dropping(capacity)` | The new item is dropped and the offer returns false. |
| `Queue.sliding(capacity)` | The oldest item is dropped to make room and the offer returns true. |
| `Queue.unbounded()` | Never full. |

A bounded queue slows a producer down to the pace of its consumers. `offerAll` adds several items in order and waits until every one is in.

<<< CoordinationDocs.kt#a full bounded queue makes the producer wait

A dropping queue keeps what it has. `takeAll` takes every item without waiting.

<<< CoordinationDocs.kt#a dropping queue refuses new items when full

A sliding queue keeps the newest items, which suits values where only the latest matters. Under concurrent offers and takes it can drop an item that a concurrent take would have made room for.

<<< CoordinationDocs.kt#a sliding queue drops its oldest item

An unbounded queue grows until memory runs out, so use it only when the producer is bounded some other way. `size` counts the items and `takeUpTo` takes at most a number of them without waiting.

<<< CoordinationDocs.kt#an unbounded queue has no capacity

`poll` takes the oldest item, or gives a `Failure` of `Queue.Empty` without waiting.

<<< CoordinationDocs.kt#poll takes an item without waiting

`shutdown` drops the items and interrupts every fiber that waits on the queue. After it, every operation on the queue ends in interruption, and `isShutdown` returns true. When a bounded offer is interrupted, the items it offered before the interruption stay in the queue.

<<< CoordinationDocs.kt#shutdown interrupts the fibers that wait

A `Queue` lives in memory and is lost when the process stops. [Durable queues](durable-queues.md) hand work over through a store instead.

## Latch

A `Latch` is a gate that starts closed. `Latch.make` creates one. `whenOpen` waits until the latch is open and then runs an effect, `await` only waits, and `open` releases every fiber that waits.

<<< CoordinationDocs.kt#a latch holds fibers until it opens

`close` shuts an open latch again, so later calls wait until the next `open`.

<<< CoordinationDocs.kt#close makes a latch wait again

Use a latch when many fibers wait for one event that can happen more than once, such as a warm-up that finishes or a maintenance window that ends. When the event carries a value, or happens once, use a [Deferred](state.md#deferred).
