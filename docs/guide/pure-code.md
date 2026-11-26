# Pure code

A rule of the domain can be a pure function that takes values and returns a result4k `Result<A, E>`. It needs no runtime, no clock and no effects, so a test calls it directly and gets an answer at once. An effect lifts the outcome with `Effect.fromResult` when the rule is part of a larger workflow.

<<< PureCodeDocs.kt#a rule is a pure function that returns a result

Keep the decisions in functions like this one and keep effects for the work around them: reading, writing, calling other systems. This page shows the tools for writing such functions.

## Result blocks

`result { }` builds a `Result` from ordinary Kotlin. Inside the block, `bind()` on a `Result` returns its value or ends the block with its failure, and `ensure` ends the block with an error when a condition does not hold.

<<< PureCodeDocs.kt#result binds results and ensures conditions

`raise` ends the block with an error wherever it is called.

<<< PureCodeDocs.kt#raise ends the block with an error

`ensureNotNull` returns a value that is not null, or ends the block with an error. After the call the compiler knows the value is not null.

<<< PureCodeDocs.kt#ensureNotNull turns null into an error

A failed `bind()` leaves the block through a control throwable. Catching `Throwable` around it swallows the failure, while catching `Exception` does not. A throw of your own inside the block propagates to the caller unchanged.

## Helpers that fail

A helper that can fail declares `context(_: Raise<E>)`. It then calls `bind()`, `raise` and `ensure` as if it were inside a block, and its failure ends the block of its caller.

<<< PureCodeDocs.kt#decl:reserve

The same helper works inside an `effect { }` block, because the binder of an effect block is also a `Raise`. [Direct style](direct-style.md) covers effect blocks.

<<< PureCodeDocs.kt#a helper fails into the block that calls it

Do not keep a `Raise` after its block has ended. Using it then throws an `IllegalStateException`.

## Every failure at once

`bind()` stops at the first failure. `validate` looks at every result and, when any of them failed, fails with all the errors in argument order as a `NonEmptyList`. The function you pass combines the values and runs only when every result succeeded. There are overloads for two to nine results of unlike types.

<<< PureCodeDocs.kt#validate reports every failure

Given a list, `validate` applies a function to every item and collects the values, or fails with every error in item order.

<<< PureCodeDocs.kt#validate over items

`Effect.validate` does the same for effects, optionally on several fibers at once. [Concurrency](concurrency.md) shows it.

## Rules as values

A `Rule<T, E>` is a check of a subject that passes or reports an error. `Rule.of` builds one from a condition and the error to report. `Rule` is a functional interface, so a lambda that returns a `Result<Unit, E>` is a rule too. `check` applies it, and `satisfying` returns the subject itself when it passes.

<<< PureCodeDocs.kt#a rule checks a subject

`on` applies a rule to the part of a larger subject that a function picks.

<<< PureCodeDocs.kt#on narrows a rule to part of the subject

`whenever` applies a rule only to the subjects for which a condition holds. Every other subject passes.

<<< PureCodeDocs.kt#whenever applies a rule to some subjects only

Three functions combine rules over the same subject.

| Function | Passes when | Reports |
| --- | --- | --- |
| `allOf` | every rule passes | every violation, in the order given, as a `NonEmptyList` |
| `firstOf` | every rule passes | the first violation only |
| `anyOf` | at least one rule passes, or there are no rules | the violation of each rule, as a `List` |

<<< PureCodeDocs.kt#allOf reports every broken rule

<<< PureCodeDocs.kt#firstOf reports the first broken rule

<<< PureCodeDocs.kt#anyOf passes when one rule passes

## Issues and paths

An `Issue` pairs an error with the path to the part of the input it is about, outermost segment first. `at` turns the failure of a result into one issue at a path, and `location` joins the path with dots, ready to show beside a form field.

<<< PureCodeDocs.kt#at puts an error at a path

`validateAll` is `validate` for results whose failures are already lists of errors, such as issues. It takes two to nine results and a function, or a list and a function, and joins the errors in order. `within` puts a path in front of every issue that a nested part reported, such as one line of an order.

<<< PureCodeDocs.kt#within and validateAll collect issues from the parts

The location of an issue about the whole input is an empty string.
