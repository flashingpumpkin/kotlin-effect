# Durable queues

A `DurableQueue` keeps its messages in a `QueueStore`, so they outlive the process that offered them. A worker takes messages from the store, hands each to a handler and removes it once the handler has succeeded.

<<< DurableQueuesDocs.kt#a queue on an in-memory store

The queue is built from a name, a store and two functions that turn a message into a string and back. The examples on this page use `InMemoryQueueStore`, which keeps messages in the process. `effect-exposed` has a store on a SQL table, described on the [Exposed](../integrations/exposed.md) page.

## Offering messages

`offer` stores a message and succeeds with whether it was added. Give it an id of your own to make it idempotent: a second offer adds nothing while a message with that id is waiting, being handled or buried. Once a message has been handled and removed, its id is free again.

<<< DurableQueuesDocs.kt#an offer with an id is added once

Without an id, the queue draws one from the runtime's randomness, so every offer is a separate message. `delay` holds the message back until that much time has passed on the runtime's clock.

<<< DurableQueuesDocs.kt#an offer with a delay

## Handling messages

`process` makes one pass. It claims the messages that are due, gives each to the handler, records the outcome and succeeds with the number it claimed. A pass that finds nothing succeeds with zero.

`run` makes passes for ever and waits for the poll interval after a pass that found nothing. It never ends, so fork it as a worker and interrupt it to stop it.

<<< DurableQueuesDocs.kt#run as a forked worker

`dead` lists the messages that were buried, oldest first, and `size` counts the messages that are waiting or being handled.

## Settings

`DurableQueue.Settings` decides how the queue delivers.

| Setting | Default | Meaning |
| --- | --- | --- |
| `lease` | 30 seconds | How long a handler has before it is interrupted and the message is offered again |
| `maxAttempts` | 5 | The number of failed attempts after which a message is buried |
| `backoff` | 1 second, doubling up to 5 minutes | How long a failed message waits, given the attempts so far |
| `batch` | 10 | The most messages one pass claims |
| `concurrency` | `Concurrency.Sequential` | How the messages of one pass are handled |
| `poll` | 1 second | How long `run` waits after a pass that found nothing |

<<< DurableQueuesDocs.kt#settings of a queue

## At-least-once delivery

A message stays in the store until a handler has succeeded with it. A handler that fails, dies, runs past its lease or is cut off by a crash sees the message again. A handler can therefore run more than once for one message, and it must be safe to repeat: check whether the work was already done, or make the work itself idempotent, for example by passing the message id to the service you call.

A typed failure ends the attempt. The message is released and becomes due again after the backoff. When the attempt was the last one allowed, the message is buried with the failure.

<<< DurableQueuesDocs.kt#a typed failure returns the message after the backoff

A defect counts as a failed attempt in the same way, and so does a payload that `decode` cannot read. The dead message records the defect.

<<< DurableQueuesDocs.kt#a defect counts as a failed attempt

A handler that is still running when its lease ends is interrupted, and the attempt fails with the defect `LeaseExpired`. Choose a lease longer than the slowest handler you expect. Its interruption takes effect only where the handler can be interrupted, so a handler blocked in a call that ignores interruption runs on until that call returns, while another worker may already have claimed the message.

<<< DurableQueuesDocs.kt#a handler that runs past its lease

A handler that is interrupted for another reason, such as the worker being stopped, leaves the message where it is. Its lease runs out and the message is claimed again.

## The QueueStore port

`QueueStore` is the interface a store implements. Write one to put queues on a database, a broker or a key-value store. Every operation names the queue, so one store holds many queues. A storage fault is a defect.

| Operation | What it does |
| --- | --- |
| `enqueue` | Adds a message that becomes claimable at an instant. Succeeds with `false` when the queue already holds that id, alive or dead |
| `claim` | Leases up to a limit of due messages until an instant, adds one to their attempts and returns them as `QueueMessage`s in the order they became due. No message goes to two callers |
| `complete` | Removes the message |
| `release` | Ends the lease and makes the message claimable again at an instant |
| `bury` | Moves the message to the dead messages with a failure |
| `dead` | The dead messages as `DeadMessage`s, oldest first |
| `size` | The number of messages that are neither completed nor dead |

A claim leases the message and counts the delivery. `QueueMessage.attempts` is one on the first delivery. A message whose lease has run out can be claimed again, with its attempts counted on.

<<< DurableQueuesDocs.kt#the store leases a message and counts its attempts

The attempt is the identity of a delivery. `complete`, `release` and `bury` name the attempt they were given, and a call that names an older attempt does nothing. A worker whose lease ran out therefore cannot remove or release a message that another worker now holds.

<<< DurableQueuesDocs.kt#an older attempt cannot complete the message

`release` makes the message due again at the instant it is given, and `bury` takes it out of the queue for good. Both record the failure.

<<< DurableQueuesDocs.kt#release and bury end a delivery

`effect-test` has `QueueStoreContract`, which checks a store against these rules. [Testing](testing.md) shows how to run it.

## The outbox pattern

A change to your data and the message that announces it should be stored together or not at all. When the store writes in the transaction that is open on the calling thread, an `offer` made inside that transaction commits or rolls back with the rest of the work. A worker then delivers the message after the commit. A crash between the commit and the delivery loses nothing, because the message is in the database.

`ExposedQueueStore` works this way. The [Exposed](../integrations/exposed.md) page shows the pattern with an order and its event.
