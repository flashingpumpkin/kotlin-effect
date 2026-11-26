package io.effectivelabs.effect

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A lifetime that resources register their release with. A function that acquires a resource declares
 * `context(_: ResourceScope)`, and the compiler refuses a call that has no scope in context. [Effect.scoped] supplies
 * one. Finalizers run in reverse order of registration when the scope closes.
 */
public interface ResourceScope {
    /**
     * Registers [finalizer] to run when the scope closes, with the [Exit] the scope closes with. On a scope that has
     * already closed, [finalizer] runs at once with the exit of that close.
     */
    public fun addFinalizer(finalizer: (Exit<Any?, Any?>) -> Effect<Any?, Nothing>): Effect<Unit, Nothing>

    /** A scope whose owner closes it. [ResourceScope.make] creates one for a manual lifetime. */
    public interface Closeable : ResourceScope {
        /**
         * Closes the scope and runs its finalizers in reverse order, without interruption, each with [exit]. Every
         * finalizer runs even when another fails or dies. Their failures are combined into the failure of `close`.
         */
        public fun close(exit: Exit<Any?, Any?>): Effect<Unit, Nothing>
    }

    /** Creates scopes. */
    public companion object {
        /** Creates an open scope that runs nothing until [Closeable.close] is called. */
        public fun make(): Effect<Closeable, Nothing> = Sync { ScopeState() }
    }
}

private class ScopeState : ResourceScope.Closeable {
    private val lock = ReentrantLock()
    private val finalizers = ArrayList<(Exit<Any?, Any?>) -> Effect<Any?, Nothing>>()
    private var closedWith: List<Exit<Any?, Any?>> = emptyList()

    override fun addFinalizer(finalizer: (Exit<Any?, Any?>) -> Effect<Any?, Nothing>): Effect<Unit, Nothing> = Defer {
        val alreadyClosed = lock.withLock { closedWith.also { if (it.isEmpty()) finalizers.add(finalizer) } }
        Effect.forEachDiscard(alreadyClosed) { exit -> finalizer(exit) }.uninterruptible()
    }

    override fun close(exit: Exit<Any?, Any?>): Effect<Unit, Nothing> = Defer {
        val pending = lock.withLock {
            closedWith = listOf(exit)
            finalizers.reversed().also { finalizers.clear() }
        }
        Effect.forEach(pending) { finalizer -> Defer { finalizer(exit) }.exit() }
            .flatMap { exits ->
                val failures = exits.filterIsInstance<Exit.Failure<Nothing>>().map { it.cause }
                if (failures.isEmpty()) Effect.unit else Fail(failures.reduce { combined, next -> combined.combine(next) })
            }
    }.uninterruptible()
}

/**
 * Creates a scope, passes it to [use] and closes it with the exit of [use], however [use] ends. The scope's
 * finalizers run without interruption.
 */
public fun <A, E> Effect.Companion.scopedWith(use: (ResourceScope) -> Effect<A, E>): Effect<A, E> =
    acquireUseRelease(ResourceScope.make(), use) { scope, exit -> scope.close(exit) }

/**
 * Runs [block] as an [effect] block that also has a [ResourceScope] in context. When the block ends, by success,
 * failure, defect or interruption, the scope closes and its finalizers run in reverse order. Work forked inside the
 * block runs on other threads.
 *
 * ```kotlin
 * val receipt: Effect<Receipt, CheckoutError> = Effect.scoped {
 *     val connection = Effect.acquireRelease(pool.borrow()) { pool.giveBack(it) }.bind()
 *     payments.charge(connection, order).bind()
 * }
 * ```
 */
public fun <A, E> Effect.Companion.scoped(block: context(Binder<E>, ResourceScope) () -> A): Effect<A, E> =
    scopedWith { scope -> effect { block(contextOf<Binder<E>>(), scope) } }

/**
 * Runs [acquire] without interruption and registers [release] with the scope in context. [release] runs when the
 * scope closes and receives the resource and the scope's [Exit]. A failed [acquire] registers nothing.
 *
 * ```kotlin
 * context(_: ResourceScope)
 * fun hold(line: PricedLine): Effect<Reservation, CheckoutError.OutOfStock> =
 *     Effect.acquireRelease(inventory.reserve(line)) { reservation, exit ->
 *         if (exit is Exit.Failure) inventory.release(reservation) else Effect.unit
 *     }
 * ```
 */
context(scope: ResourceScope)
public fun <A, E> Effect.Companion.acquireRelease(
    acquire: Effect<A, E>,
    release: (A, Exit<Any?, Any?>) -> Effect<Any?, Nothing>,
): Effect<A, E> = acquire.tap { resource -> scope.addFinalizer { exit -> release(resource, exit) } }.uninterruptible()

/** Like the other [acquireRelease], with a [release] that does not need the scope's exit. */
context(scope: ResourceScope)
public fun <A, E> Effect.Companion.acquireRelease(acquire: Effect<A, E>, release: (A) -> Effect<Any?, Nothing>): Effect<A, E> =
    acquireRelease(acquire) { resource, _ -> release(resource) }

/**
 * Runs [acquire] without interruption and closes the resource it produces when the scope in context closes. A throw
 * from `close()` is a defect.
 */
context(scope: ResourceScope)
public fun <A : AutoCloseable, E> Effect.Companion.acquireCloseable(acquire: Effect<A, E>): Effect<A, E> =
    acquireRelease(acquire) { resource -> Effect.sync { resource.close() } }

/** Registers [finalizer] with the scope in context. It runs when the scope closes, with the scope's [Exit]. */
context(scope: ResourceScope)
public fun Effect.Companion.addFinalizer(finalizer: (Exit<Any?, Any?>) -> Effect<Any?, Nothing>): Effect<Unit, Nothing> =
    scope.addFinalizer(finalizer)

/**
 * Starts this effect on a new fiber that belongs to [scope] instead of the fiber that forked it. The fiber runs on
 * another thread. It outlives its parent, and the scope interrupts it and waits for it when the scope closes.
 */
public fun <A, E> Effect<A, E>.forkIn(scope: ResourceScope): Effect<Fiber<A, E>, Nothing> =
    forkDaemon().tap { fiber -> scope.addFinalizer { fiber.interrupt() } }.uninterruptible()

/** Like [forkIn], with the scope in context. */
context(scope: ResourceScope)
public fun <A, E> Effect<A, E>.forkScoped(): Effect<Fiber<A, E>, Nothing> = forkIn(scope)
