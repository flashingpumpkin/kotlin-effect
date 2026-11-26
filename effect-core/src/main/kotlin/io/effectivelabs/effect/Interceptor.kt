package io.effectivelabs.effect

import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * One run of a [named] effect: its [name] and the [attributes] that describe this run. The attributes start as the
 * ones given to [named] and grow when code inside the effect calls [Effect.Companion.annotate]. An interceptor that
 * reads them when the effect ends sees them all.
 *
 * @property name What the effect was named.
 */
public class Operation(public val name: String, attributes: Map<String, Any> = emptyMap()) {
    private val live = java.util.concurrent.ConcurrentHashMap(attributes)

    /** The attributes as they are now. */
    public val attributes: Map<String, Any> get() = live.toMap()

    internal fun annotate(more: Array<out Pair<String, Any>>) {
        live.putAll(more)
    }

    /** The name and the attributes as they are now. */
    override fun toString(): String = "Operation($name, $attributes)"
}

/**
 * Receives the cause of a failure that would otherwise be seen by nobody. A runtime is created with a list of
 * reporters. It calls them when a fiber started by [EffectRuntime.runFork], [EffectRuntime.runFuture] or
 * [Effect.forkDaemon] ends with a defect, and wherever an effect is marked with [reported]. A throw from a reporter
 * goes to the thread's uncaught exception handler.
 */
public fun interface FailureReporter {
    /** Called on the fiber's thread with the [cause] of the failure. */
    public fun report(cause: Cause<Any?>)
}

private val currentOperation = FiberRef<List<Operation>>(emptyList())

/**
 * Wraps the effects marked with [named]. A runtime is created with a list of interceptors, so logging, timing and
 * tracing are decided where the runtime is built, and the code that builds effects only names its operations.
 *
 * An interceptor returns an effect of the same value and error types. It may run work before and after, and it may
 * change how the effect runs, for example by adding a timeout. Implement [intercept] directly for that. [around] and
 * [observing] cover the usual cases.
 *
 * ```kotlin
 * val logging = Interceptor.observing { operation, elapsed, exit ->
 *     log.info("{} took {} and ended with {}", operation.name, elapsed, exit)
 * }
 * val runtime = EffectRuntime.create(interceptors = listOf(logging))
 * ```
 */
public interface Interceptor {
    /** Returns the effect to run in place of [effect], which was named [operation]. */
    public fun <A, E> intercept(operation: Operation, effect: Effect<A, E>): Effect<A, E>

    /** Builds interceptors. */
    public companion object {
        /**
         * Calls [enter] on the fiber's thread before a named effect starts, and calls the function it returns when
         * the effect ends, on the same thread, with the effect's [Exit]. The second call always happens, also after
         * a failure, a defect or an interruption. Use it for a log context, a span or anything else that is opened
         * and closed on one thread. A throw from either function is a defect of the named effect.
         */
        public fun around(enter: (Operation) -> (Exit<Any?, Any?>) -> Unit): Interceptor = object : Interceptor {
            override fun <A, E> intercept(operation: Operation, effect: Effect<A, E>): Effect<A, E> =
                Effect.acquireUseRelease<(Exit<Any?, Any?>) -> Unit, E, A>(
                    Effect.sync { enter(operation) },
                    { effect },
                ) { leave, exit -> Effect.sync { leave(exit) } }
        }

        /**
         * Calls [observe] when a named effect ends, with the time it took on the runtime's [Clock] and its [Exit].
         * A throw from [observe] is a defect of the named effect.
         */
        public fun observing(observe: (Operation, Duration, Exit<Any?, Any?>) -> Unit): Interceptor = object : Interceptor {
            override fun <A, E> intercept(operation: Operation, effect: Effect<A, E>): Effect<A, E> =
                Effect.nanoTime().flatMap { started ->
                    effect.onExit { exit -> Effect.nanoTime().map { ended -> observe(operation, (ended - started).nanoseconds, exit) } }
                }
        }
    }
}

/**
 * Names this effect as the operation [name], described by [attributes]. The runtime that runs it wraps it with its
 * interceptors, the first one outermost. With no interceptors the effect runs unchanged. Effect TS calls this
 * `withSpan`.
 *
 * ```kotlin
 * fun charge(order: Order): Effect<Charge, PaymentError> =
 *     provider.charge(order).named("payments.charge", "order" to order.id.value)
 * ```
 */
public fun <A, E> Effect<A, E>.named(name: String, vararg attributes: Pair<String, Any>): Effect<A, E> = WithFiber { fiber ->
    val interceptors = fiber.runtime.interceptors
    if (interceptors.isEmpty()) this
    else {
        val operation = Operation(name, attributes.toMap())
        val inside = currentOperation.locally(fiber.local(currentOperation) + operation, this)
        interceptors.foldRight(inside) { interceptor, inner -> interceptor.intercept(operation, inner) }
    }
}

/**
 * Adds [attributes] to the innermost [named] effect that is running on this fiber. A fiber forked inside a named
 * effect annotates that same operation. Outside any named effect, and on a runtime with no interceptors, it does
 * nothing.
 *
 * ```kotlin
 * val saved = orders.save(order).bind()
 * Effect.annotate("order" to saved.id.value).bind()
 * ```
 */
public fun Effect.Companion.annotate(vararg attributes: Pair<String, Any>): Effect<Unit, Nothing> =
    currentOperation.get().map { operations -> operations.lastOrNull()?.annotate(attributes) ?: Unit }

/**
 * Tells the runtime's [FailureReporter]s when this effect fails with a typed error or a defect, and leaves the
 * outcome unchanged. An interruption is not reported.
 */
public fun <A, E> Effect<A, E>.reported(): Effect<A, E> = tapCause { cause ->
    if (cause.hasInterruptsOnly()) Effect.unit else WithFiber { fiber -> Sync { fiber.runtime.report(cause) } }
}
