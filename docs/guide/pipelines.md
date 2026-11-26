# Pipelines

Operators build a new effect from an existing one. Chaining them is the alternative to an [effect block](direct-style.md), and the two mix freely: a block can bind a pipeline, and a pipeline can start from a block. Like every effect, a pipeline runs nothing until a runtime runs it.

The examples on this page use two small functions. `findOrder` fails with `UnknownOrder`, and `charge` fails with `Declined`. Both errors are cases of the sealed interface `CheckoutError`.

<<< PipelinesDocs.kt#decl:CheckoutError

<<< PipelinesDocs.kt#decl:findOrder

<<< PipelinesDocs.kt#decl:charge

## Transforming the value and the error

`map` transforms the success value. A failure passes through unchanged, and a throw inside the function is a defect.

<<< PipelinesDocs.kt#map transforms the value

`mapError` transforms the typed error. A success passes through, and defects and interruptions stay as they are.

<<< PipelinesDocs.kt#mapError transforms the error

`mapBoth` does both at once.

<<< PipelinesDocs.kt#mapBoth transforms both sides

`asUnit` discards the success value. Use it when only the fact of success matters.

<<< PipelinesDocs.kt#asUnit discards the value

`flip` swaps the two sides: the typed error becomes the value and the value becomes the error. A defect stays a defect.

<<< PipelinesDocs.kt#flip swaps value and error

## Sequencing

`flatMap` passes the success value to a function and runs the effect it returns. A failure ends the chain and the function never runs. The error type widens to the common supertype of both sides, so an `UnknownOrder` followed by a `Declined` gives a `CheckoutError`.

<<< PipelinesDocs.kt#flatMap runs the next effect with the value

`andThen` runs a second effect after the first and keeps the value of the second. Use it when the second effect does not need the first one's value.

<<< PipelinesDocs.kt#andThen runs the next effect and keeps its value

`flatten` runs an effect whose value is itself an effect.

<<< PipelinesDocs.kt#flatten runs the effect inside

`tap` runs an effect on the success value and keeps the original value. A failure of the tapped effect fails the whole effect.

<<< PipelinesDocs.kt#tap runs a side effect and keeps the value

## Combining two effects

`zip` runs two effects and pairs their values. It runs them one after the other by default, stops at the first failure and does not run the second effect after one. Pass a `Concurrency` to run both on child fibers, as [Concurrency](concurrency.md) describes.

<<< PipelinesDocs.kt#zip pairs two values

`zipWith` combines the two values with a function instead of pairing them.

<<< PipelinesDocs.kt#zipWith combines two values

`merge` applies to an effect whose error and value have the same type. It moves the error into the value, so the result cannot fail with a typed error.

<<< PipelinesDocs.kt#merge moves the error into the value

## Filtering

The three filters keep a success value that passes a predicate and differ in what happens to one that does not. `filterOrFail` fails with a typed error built from the value.

<<< PipelinesDocs.kt#filterOrFail rejects a value with a typed error

`filterOrElse` replaces the value with the effect a function returns.

<<< PipelinesDocs.kt#filterOrElse replaces a rejected value

`filterOrDie` turns the value into a defect. Use it for a value that can only be wrong because of a bug.

<<< PipelinesDocs.kt#filterOrDie rejects a value with a defect
