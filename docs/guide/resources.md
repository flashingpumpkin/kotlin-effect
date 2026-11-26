# Resources and sagas

A finalizer is an effect that runs after another effect, however that effect ends: success, typed failure, defect or interruption. Finalizers run without interruption, so a release that has started always finishes. This page covers finalizers on one effect, scopes that hold many resources, and sagas that undo completed steps.

The examples borrow connections from a small pool that records what happens to them.

<<< ResourcesDocs.kt#decl:Pool

## Finalizers on one effect

`ensuring` runs a finalizer after the effect, whatever its outcome. The outcome of the effect is kept.

<<< ResourcesDocs.kt#ensuring runs however the effect ends

`onExit` gives the finalizer the `Exit` of the effect, so it can act on the outcome.

<<< ResourcesDocs.kt#onExit sees how the effect ended

`onError` runs only when the effect fails, dies or is interrupted, and receives the `Cause`. A success skips it.

<<< ResourcesDocs.kt#onError runs only when the effect does not succeed

A finalizer cannot fail with a typed error. When one dies, the defect is added to the effect's cause, or replaces a success. When the fiber is interrupted before it reaches the effect, the finalizer does not run.

## Acquire, use, release

`Effect.acquireUseRelease` acquires a resource, hands it to `use` and releases it when `use` ends. Acquire and release run without interruption, and `use` stays as interruptible as the caller. Release does not run when acquire fails.

<<< ResourcesDocs.kt#acquireUseRelease releases what it acquired

Give `release` a second parameter to receive the `Exit` of `use`. This example throws away a connection that was in use when the payment failed.

<<< ResourcesDocs.kt#acquireUseRelease can release by the exit of use

## Scopes

`acquireUseRelease` nests one level per resource. A `ResourceScope` holds any number of them instead. `Effect.scoped { }` runs a block that can bind effects, as in [Direct style](direct-style.md), and also has a scope in context. When the block ends, the scope closes and releases what was acquired in it, in reverse order.

`Effect.acquireRelease` runs the acquire without interruption and registers the release with the scope in context.

<<< ResourcesDocs.kt#scoped releases in reverse order

A function that acquires a resource declares `context(_: ResourceScope)`. The compiler then refuses any call to it that has no scope in context, so a resource cannot be acquired without a lifetime that releases it.

<<< ResourcesDocs.kt#decl:connect

<<< ResourcesDocs.kt#a function that acquires needs a scope

The other form of `acquireRelease` gives the release the `Exit` the scope closes with. Use it when releasing depends on the outcome, such as rolling back on failure and committing on success.

<<< ResourcesDocs.kt#acquireRelease can release by the exit of the scope

`Effect.acquireCloseable` registers `close()` as the release of any `AutoCloseable`. A throw from `close()` is a defect.

<<< ResourcesDocs.kt#decl:LabelPrinter

<<< ResourcesDocs.kt#acquireCloseable closes an AutoCloseable

`Effect.addFinalizer` registers a finalizer with no resource attached. It receives the scope's `Exit`.

<<< ResourcesDocs.kt#addFinalizer runs with the exit of the scope

Finalizers run in the reverse order of registration, so what was set up last is taken down first. Every finalizer runs even when another one dies, and their defects are combined into the scope's outcome.

<<< ResourcesDocs.kt#finalizers run in reverse order

## Scopes as values

`Effect.scopedWith` passes the scope to a function as an ordinary value instead of putting it in context. Use it when you need to hand the scope to something, such as `forkIn`.

<<< ResourcesDocs.kt#scopedWith passes the scope as a value

`ResourceScope.make` creates a `ResourceScope.Closeable` that stays open until you call `close` with an `Exit`. Use it for a lifetime that no single effect spans, such as a component that starts with the application and stops with it. Kotlin's `context(scope) { }` puts it in context for a function that needs one.

<<< ResourcesDocs.kt#a scope made by hand lives until it is closed

Adding a finalizer to a scope that has already closed runs the finalizer at once.

## Fibers that belong to a scope

A forked fiber normally belongs to the fiber that forked it, as [Fibers and interruption](fibers.md) explains. `forkScoped` makes it belong to the scope in context instead. When the scope closes, it interrupts the fiber and waits for it to end.

<<< ResourcesDocs.kt#forkScoped stops the fiber when the scope closes

`forkIn` takes the scope as an argument. The fiber outlives the fiber that forked it and lasts as long as the scope.

<<< ResourcesDocs.kt#forkIn outlives the fiber that forked it

## Sagas

A saga is a sequence of steps of which each may name the action that undoes it. `Effect.saga { }` runs the block, and `compensate` attaches the undo action to a step. When a later step fails, dies or is interrupted, the undo actions of the completed steps run in reverse order and the saga ends with the original outcome. A step that failed registers nothing.

<<< ResourcesDocs.kt#decl:Shop

<<< ResourcesDocs.kt#a saga undoes completed steps in reverse order

When the block succeeds, no undo action runs.

<<< ResourcesDocs.kt#a saga that succeeds undoes nothing

A compensated step stays interruptible, so a timeout inside a saga works. Registering the undo action cannot be interrupted, so a step that completed is always undone when the saga fails. Here the courier never answers, the timeout fails the step, and the payment and the reservation are undone.

<<< ResourcesDocs.kt#a compensated step stays interruptible

An undo action cannot fail with a typed error. Retry inside it, or record what could not be undone. A defect in one undo action does not stop the others. The block of a saga is a scope, so resources acquired inside it are released when it ends.

Nothing is persisted. The undo actions live in the memory of the running process, so a saga does not survive a restart. When a crash between two steps must not leave work half done, record the progress in a store and hand the remaining work over through a [durable queue](durable-queues.md).
