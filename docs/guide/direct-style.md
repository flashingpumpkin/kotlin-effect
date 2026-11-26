# Direct style

`effect { }` builds an effect from ordinary Kotlin. Inside the block, `bind()` runs another effect and returns its value. Variables, `if`, loops and helper functions work as they do anywhere else.

<<< DirectStyleDocs.kt#an effect block binds effects

The block runs on the fiber's thread each time the effect runs. Nothing suspends: `bind()` runs the effect to the end before it returns.

## When a bind fails

A failed `bind()` ends the block there, and its failure becomes the block's failure. Later lines do not run, so the stock below is never reserved. A defect or an interruption ends the block in the same way, and a throw inside the block is a defect.

<<< DirectStyleDocs.kt#a failed bind ends the block

## Binding a Result

`bind()` also works on a result4k `Result`. A `Success` gives its value and a `Failure` ends the block with its reason. Use it to call pure functions from [Pure code](pure-code.md) inside an effect.

<<< DirectStyleDocs.kt#bind on a result

## raise, ensure and ensureNotNull

`raise` ends the block with a typed error. `ensure` does so when a condition does not hold, and `ensureNotNull` when a value is null. After `ensureNotNull` the compiler knows the value is not null.

<<< DirectStyleDocs.kt#raise ensure and ensureNotNull

## Helpers that bind

An `effect` block supplies a `Binder<E>`, the capability to bind effects whose error is `E`. A helper that binds declares `context(_: Binder<E>)` and binds into its caller's block, so it returns a plain value rather than an effect.

<<< DirectStyleDocs.kt#decl:reserveAll

<<< DirectStyleDocs.kt#a helper binds into the caller's block

A helper with a binder can be called only from inside a block. Do not store the binder or let it escape: using it after its block has ended throws an `IllegalStateException`, which is a defect.

## Three rules

An effect that is never bound never runs. Calling a function that returns an effect only builds it, and the compiler does not warn when the value is dropped.

<<< DirectStyleDocs.kt#an effect that is never bound never runs

Do not catch `Throwable` around a bind. A failed `bind()` leaves the block through a control throwable, so `catch (thrown: Throwable)` swallows the failure and the block carries on. Catching `Exception` is safe, because the control throwable is not an `Exception`. Recover with the operators in [Errors](errors.md) instead.

<<< DirectStyleDocs.kt#catching Throwable around a bind swallows the failure

Two binds run one after the other. The second effect does not start until the first has ended. To run effects at the same time, combine them with `Effect.all` or `forEach` first and bind the result, as [Concurrency](concurrency.md) shows.

<<< DirectStyleDocs.kt#two binds run one after the other

## Nesting blocks

An `effect` block can contain another. The inner block is an effect like any other, so it does nothing until the outer block binds it. An inner block with a different error type is recovered, or its error mapped with `mapError`, before the bind.

<<< DirectStyleDocs.kt#nested blocks

An inner block cannot bind through the outer one. `Binder` is marked with `BinderDsl`, a DSL marker, so inside the inner block a `bind()` on an effect with the outer error type does not compile. Bind the inner block from the outer one instead, as above.

<<< DirectStyleDocs.kt#the binder is a dsl scope
