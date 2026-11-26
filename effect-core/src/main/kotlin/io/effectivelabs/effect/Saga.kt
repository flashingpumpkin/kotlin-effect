package io.effectivelabs.effect

/**
 * Runs [block] as a saga: a sequence of steps of which each may name the action that undoes it. When the block
 * fails, dies or is interrupted, the undo actions of the steps that completed run in reverse order, and the saga
 * ends with the original outcome. When the block succeeds, no undo action runs.
 *
 * A step states its undo action with [compensate]. The block is an [Effect.Companion.scoped] block, so resources
 * acquired inside it are released when it ends as well.
 *
 * ```kotlin
 * fun place(order: Order): Effect<Receipt, CheckoutError> = Effect.saga {
 *     val reservation = inventory.reserve(order).compensate { inventory.release(it) }.bind()
 *     val charge = payments.charge(order).compensate { payments.refund(it) }.bind()
 *     orders.confirm(order, reservation, charge).bind()
 * }
 * ```
 */
public fun <A, E> Effect.Companion.saga(block: context(Binder<E>, ResourceScope) () -> A): Effect<A, E> = scoped(block)

/**
 * Names [undo] as the action that reverses this step. [undo] is registered with the scope in context when this
 * effect succeeds, receives its value, and runs only when that scope later closes with a failure, a defect or an
 * interruption. A step that fails registers nothing.
 *
 * The step stays interruptible, so a timeout inside it works. Registration cannot be interrupted, so a step that
 * completed is always undone when the saga fails. [undo] cannot fail with a typed error. Retry it or record what
 * could not be undone inside it. A defect in one undo action does not stop the others.
 */
context(scope: ResourceScope)
public fun <A, E> Effect<A, E>.compensate(undo: (A) -> Effect<Any?, Nothing>): Effect<A, E> =
    Effect.uninterruptibleMask { restore ->
        restore(this).tap { value ->
            scope.addFinalizer { exit -> if (exit is Exit.Failure) undo(value) else Effect.unit }
        }
    }
