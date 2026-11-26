package io.effectivelabs.effect

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration

/**
 * Runs every effect on its own child fiber and succeeds with the first success. A failure does not win while another
 * contender is still running. The winner interrupts the losers, and the operator returns only after every loser has
 * run its cleanup. When every contender fails, it fails with all their causes combined. An empty list is a defect.
 */
public fun <A, E> Effect.Companion.raceAll(effects: Iterable<Effect<A, E>>): Effect<A, E> = Defer {
    val contenders = effects.toList()
    require(contenders.isNotEmpty()) { "Effect.raceAll needs at least one effect" }
    val winner = AtomicReference<List<A>>(emptyList())
    supervise(
        contenders,
        AtomicBoolean(false),
        stopOn = { exit ->
            if (exit is Exit.Success) winner.compareAndSet(emptyList(), listOf(exit.value))
            exit is Exit.Success
        },
    ) { exits ->
        val won = winner.get()
        if (won.isNotEmpty()) {
            Succeed(won.first())
        } else {
            Fail(exits.filterIsInstance<Exit.Failure<E>>().map { it.cause }.reduce { combined, next -> combined.combine(next) })
        }
    }
}

/**
 * Runs this effect and [that] on child fibers and succeeds with the first success. The loser is interrupted, and
 * `race` waits for its cleanup before it returns. A failure wins only when both fail, and then the result holds both
 * causes. Use [raceFirst] to let the first completion win, failure included.
 *
 * ```kotlin
 * val payment: Effect<PaymentStatus, ProviderError> = webhook.awaitStatus(id).race(poller.awaitStatus(id))
 * ```
 */
public fun <A, E> Effect<A, E>.race(that: Effect<A, E>): Effect<A, E> = Effect.raceAll(listOf(this, that))

/**
 * Runs this effect and [that] on child fibers and ends with the first to complete, whether it succeeded or failed.
 * The loser is interrupted and awaited before it returns.
 */
public fun <A, E> Effect<A, E>.raceFirst(that: Effect<A, E>): Effect<A, E> = Defer {
    val first = AtomicReference<List<Exit<A, E>>>(emptyList())
    supervise(
        listOf(this, that),
        AtomicBoolean(false),
        stopOn = { exit ->
            first.compareAndSet(emptyList(), listOf(exit))
            true
        },
    ) { Effect.done(first.get().first()) }
}

/**
 * Runs this effect on a daemon fiber and joins it. When the caller is interrupted, it returns at once and the
 * effect's cleanup goes on in the background. A [race] whose loser is disconnected therefore does not wait for that
 * loser.
 */
public fun <A, E> Effect<A, E>.disconnect(): Effect<A, E> = Effect.uninterruptibleMask { restore ->
    forkDaemon().flatMap { fiber -> restore(fiber.join()).onInterrupt(fiber.interruptFork()) }
}

/**
 * Like [timeout], and continues with the effect from [orElse] when [duration] passes first. Effect TS 3 calls this
 * `timeoutTo`.
 */
public fun <A, E> Effect<A, E>.timeoutOrElse(duration: Duration, orElse: () -> Effect<A, E>): Effect<A, E> =
    Effect.uninterruptibleMask { restore ->
        WithFiber { fiber ->
            val token = Any()
            val guarded = Region(token, restore(this)) { restore(Defer(orElse)) }
            val watchdog = FlatMap(Effect.sleep(duration)) { Sync { fiber.interruptRegion(token) } }
            FlatMap(Sync { fiber.openRegion(token) }) {
                FlatMap(watchdog.fork()) { timer ->
                    FlatMap(guarded.exit()) { exit -> FlatMap(timer.interrupt()) { Effect.done(exit) } }
                }
            }
        }
    }

/**
 * Fails with the typed error from [onTimeout] when this effect has not ended after [duration] on the runtime clock.
 * The effect stays on the current fiber and thread, so it keeps the thread's transaction and security context. At the
 * deadline the effect is interrupted, its finalizers run, and then the timeout error is returned. A handler inside the
 * effect cannot swallow the timeout. Blocking code that ignores `Thread.interrupt()` delays the timeout until it
 * returns. A result produced inside an uninterruptible region after the deadline is kept. An interruption from
 * outside wins over the timeout. Effect TS calls this `timeoutFail`.
 *
 * ```kotlin
 * val charged: Effect<Charge, CheckoutError> =
 *     provider.charge(order).timeout(10.seconds) { CheckoutError.ProviderTimedOut }
 * ```
 */
public fun <A, E> Effect<A, E>.timeout(duration: Duration, onTimeout: () -> E): Effect<A, E> =
    timeoutOrElse(duration) { Effect.fail(onTimeout()) }
