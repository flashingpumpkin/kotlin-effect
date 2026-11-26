package io.effectivelabs.effect


/**
 * Marks [Binder] as a DSL scope, so that code inside a nested `effect` block does not silently bind through the
 * binder of an enclosing block.
 */
@DslMarker
public annotation class BinderDsl

/**
 * The capability to bind effects whose typed error is [E]. Only an [effect] block or [Effect.scoped] supplies one. A
 * helper that binds declares `context(_: Binder<E>)` and binds into its caller's block. Using a binder after its
 * block has ended throws an [IllegalStateException], which is a defect.
 */
@BinderDsl
public sealed interface Binder<in E> : Raise<E> {
    /** Runs [effect] on the current fiber and returns its value. A failure leaves the block with that failure. */
    public fun <A> bind(effect: Effect<A, E>): A
}

/**
 * Builds an effect from ordinary Kotlin. The block runs on the fiber's thread each time the effect runs. Inside it,
 * `bind()` runs another effect and returns its value. When that effect fails, the block ends there and the failure
 * becomes the block's failure. A throw inside the block is a defect. Effect TS calls this `gen`.
 *
 * Three rules follow. An effect that is never bound never runs. Two binds run one after the other, so combine
 * effects with [Effect.all] or [forEach] first for concurrency. A failed `bind()` leaves the block through a control
 * throwable, so catching `Throwable` around it swallows the failure, while catching `Exception` does not.
 *
 * ```kotlin
 * fun handle(command: PlaceOrderCommand): Effect<Order.Paid, CheckoutError> = effect {
 *     val customer = customers.find(command.customer).bind()
 *     val charge = payments.charge(command.order, customer.id, command.total).bind()
 *     orders.save(Order.Paid(command.order, customer.id, charge)).bind()
 * }
 * ```
 */
public fun <A, E> effect(block: context(Binder<E>) () -> A): Effect<A, E> = WithFiber { fiber ->
    Sync {
        val binder = FiberBinder<E>(fiber)
        try {
            block(binder)
        } catch (abort: BindAbort) {
            if (abort.owner === binder) throw abort else throw ForeignBind(abort)
        } finally {
            binder.close()
        }
    }
}

/**
 * Runs this effect on the current fiber and returns its value. A typed failure, a defect or an interruption ends the
 * enclosing [effect] block with that outcome. It exists only where a [Binder] is in context.
 *
 * ```kotlin
 * val total: Effect<Money, CheckoutError> = effect { prices.lookup(sku).bind() * quantity }
 * ```
 */
context(binder: Binder<E>)
public fun <A, E> Effect<A, E>.bind(): A = binder.bind(this)

internal class BindAbort(val owner: Any, val failure: Cause<Any?>) : Throwable(null, null, false, false)

internal class ForeignBind(val abort: BindAbort) :
    IllegalStateException("bind() was called on an outer Binder inside a nested effect block")

internal class FiberBinder<E>(private val fiber: FiberRuntime) : Binder<E> {
    private var open = true

    override fun <A> bind(effect: Effect<A, E>): A {
        check(open) { "bind() was called after its effect block finished. Do not let a Binder escape its block." }
        return when (val exit = fiber.runNested(effect)) {
            is Exit.Success -> exit.value
            is Exit.Failure -> throw BindAbort(this, ownFailureIn(exit.cause))
        }
    }

    override fun raise(error: E): Nothing {
        check(open) { "raise() was called after its effect block finished. Do not let a Binder escape its block." }
        throw BindAbort(this, Cause.fail(error))
    }

    private fun ownFailureIn(cause: Cause<Any?>): Cause<Any?> =
        cause.defects.filterIsInstance<ForeignBind>().filter { it.abort.owner === this }.map { it.abort.failure }.ifEmpty { listOf(cause) }.first()

    fun close() {
        open = false
    }
}
