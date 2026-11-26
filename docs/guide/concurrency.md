# Concurrency

The operators on this page run several effects and combine their outcomes. Most of them take a `Concurrency` that says how many effects run at once.

| Value | Runs |
| --- | --- |
| `Concurrency.Sequential` | one effect after another on the current fiber, in order. This is the default. |
| `Concurrency.Unbounded` | every effect at once, each on its own child fiber |
| `Concurrency.bounded(n)` | at most `n` effects at once, on child fibers |

Four lookups that take a second each finish in four seconds one after another, in two seconds two at a time and in one second all at once. The example runs on a `TestRuntime`, whose clock is virtual, so it does not wait.

<<< ConcurrencyDocs.kt#concurrency decides how many effects run at once

`Concurrency.bounded` returns a `Concurrency.Bounded` that holds its `permits`. A count below one throws `IllegalArgumentException`.

<<< ConcurrencyDocs.kt#bounded needs at least one permit

[Fibers and interruption](fibers.md) explains the child fibers these operators start.

## Running effects together

`Effect.all` runs a list of effects and collects their values in input order, whatever order they finish in.

<<< ConcurrencyDocs.kt#all collects values in input order

`Effect.all` also takes effects of unlike types. Two effects give a `Pair` and three give a `Triple`. With a function after them, `Effect.all` combines the values of two to nine effects into one.

<<< ConcurrencyDocs.kt#all over unlike effects

`Effect.forEach` runs an effect for each item and collects the values. `Effect.forEachDiscard` does the same and keeps no values, for work done only for its effect.

<<< ConcurrencyDocs.kt#forEach runs an effect per item

<<< ConcurrencyDocs.kt#forEachDiscard keeps no values

## When one branch fails

`all` and `forEach` fail fast. Sequentially, the first failure stops the operator and the later effects never run. Concurrently, the first failure interrupts every other branch, and the operator returns only after those branches have ended and run their cleanup. It then fails with the real failure and leaves out the interruptions of the siblings.

<<< ConcurrencyDocs.kt#the first failure interrupts the other branches

The example uses a `Deferred` so that the failing branch fails only after the other branch has started holding stock. [State](state.md) covers `Deferred`.

## Keeping every outcome

`Effect.allSuccesses` runs every effect and keeps the successes in input order. It drops typed failures and never fails with one. A defect still fails it.

<<< ConcurrencyDocs.kt#allSuccesses keeps the successes

`Effect.partition` runs an effect for every item and splits the outcomes into a `Partitioned` of `successes` and `failures`, each in input order. A typed failure never stops the other items. A defect is not collected: it fails the operator and interrupts the other branches.

<<< ConcurrencyDocs.kt#partition splits successes from failures

`Effect.validate` succeeds with every value or fails with every typed error, in input order, as a `NonEmptyList`. It takes a list and a function, or two to nine effects of unlike types and a function that combines their values. A defect fails it at once. [Pure code](pure-code.md) has the same operator for plain results.

<<< ConcurrencyDocs.kt#validate collects every error

## Folding and searching

These operators stop at the first failure. All of them except `Effect.filter` run one effect at a time, in order.

`Effect.reduce` folds the items from left to right with an effectful function.

<<< ConcurrencyDocs.kt#reduce folds with an effect

`Effect.filter` keeps the items whose effectful predicate succeeds with true. It takes a `Concurrency` as `forEach` does.

<<< ConcurrencyDocs.kt#filter keeps items whose predicate holds

`Effect.exists` succeeds with true when the predicate holds for some item, and stops at the first match. `Effect.every` succeeds with true when it holds for every item, and stops at the first item that does not match. For no items, `exists` is false and `every` is true.

<<< ConcurrencyDocs.kt#exists and every

`Effect.findFirst` succeeds with the first item that matches, as a `Success`. When none matches, it succeeds with a `Failure` of `NoneMatched`, so the effect itself does not fail.

<<< ConcurrencyDocs.kt#findFirst stops at the first match

`Effect.iterate` runs a body on a state while a condition holds and succeeds with the final state. When the condition is false at once, it runs nothing and returns the initial state.

<<< ConcurrencyDocs.kt#iterate runs a body while a condition holds

`Effect.loop` advances a state with a step function while a condition holds, runs a body for each state and collects the values of the body.

<<< ConcurrencyDocs.kt#loop collects a value per state

## Racing

`race` runs two effects on child fibers and succeeds with the first success. A failure does not win while the other contender is still running. The winner interrupts the loser, and `race` returns only after the loser has run its cleanup. `Effect.raceAll` does the same for a list, and an empty list is a defect.

<<< ConcurrencyDocs.kt#race succeeds with the first success

When every contender fails, the race fails with all their causes combined.

<<< ConcurrencyDocs.kt#race fails only when every contender fails

`raceFirst` ends with the first effect to complete, whether it succeeded or failed.

<<< ConcurrencyDocs.kt#raceFirst ends with the first to complete

Waiting for the loser's cleanup can take time. `disconnect` runs an effect on a daemon fiber and joins it. When the race interrupts it, it returns at once and the cleanup goes on in the background. In the example the first race takes eleven seconds because it waits for a ten second cleanup, and the second takes one.

<<< ConcurrencyDocs.kt#disconnect lets the loser clean up in the background

A disconnected effect's cleanup is no longer awaited by anything except the runtime, which waits for daemon fibers when it closes.
