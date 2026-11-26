package io.effectivelabs.effect.durable

import io.effectivelabs.effect.Cause
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.forEach
import io.effectivelabs.effect.timeoutOrElse
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * A queue whose messages outlive the process, kept in a [QueueStore]. A message is delivered at least once: it
 * stays in the store until a handler has succeeded with it, and a handler that fails, dies, runs past the lease or
 * is cut off by a crash sees the message again. Handlers must therefore be safe to repeat.
 *
 * Give [offer] an id of your own to make it idempotent. When the store writes in the transaction that is open on
 * the calling thread, as the Exposed store does, an [offer] inside that transaction is committed or rolled back
 * with the rest of it. That is the outbox pattern: record the change and the message together, and let a worker
 * deliver the message afterwards.
 *
 * ```kotlin
 * val emails = DurableQueue("emails", store, encode = Email::toJson, decode = Email::fromJson)
 *
 * emails.offer(Email(to, subject), id = "welcome-$customerId")
 * val worker = emails.run { email -> mailer.send(email) }.forkDaemon()
 * ```
 */
public class DurableQueue<A>(
    private val name: String,
    private val store: QueueStore,
    private val encode: (A) -> String,
    private val decode: (String) -> A,
    private val settings: Settings = Settings(),
) {
    /**
     * How a queue delivers. A handler has [lease] to finish before it is interrupted and the message is offered
     * again. A message that has failed [maxAttempts] times is buried. Between attempts it waits for [backoff] of
     * the attempts so far. One pass claims up to [batch] messages and handles them with [concurrency]. [run] waits
     * for [poll] when a pass finds nothing.
     *
     * @property lease How long a handler has before it is interrupted and the message is offered again.
     * @property maxAttempts How many deliveries a message gets before it is buried.
     * @property backoff The wait before the next delivery, given the number of attempts so far.
     * @property batch The most messages one pass claims.
     * @property concurrency How the messages of one pass are handled.
     * @property poll How long [run] waits after a pass that found nothing.
     */
    public data class Settings(
        val lease: Duration = 30.seconds,
        val maxAttempts: Int = 5,
        val backoff: (attempts: Int) -> Duration = { attempts -> minOf(5.minutes, 1.seconds * (1 shl minOf(attempts - 1, 20))) },
        val batch: Int = 10,
        val concurrency: Concurrency = Concurrency.Sequential,
        val poll: Duration = 1.seconds,
    )

    /**
     * Stores [item] for delivery after [delay]. With an [id], a second offer of the same id adds nothing. Without
     * one, an id is drawn from the runtime's randomness. Succeeds with whether the message was added.
     */
    public fun offer(item: A, id: String = "", delay: Duration = Duration.ZERO): Effect<Boolean, Nothing> = effect {
        val key = id.ifEmpty { Effect.random { UUID(it.nextLong(), it.nextLong()).toString() }.bind() }
        val now = Effect.now().bind()
        store.enqueue(name, key, encode(item), now.plus(delay.toJavaDuration())).bind()
    }

    /**
     * Makes one pass: claims the messages that are due, gives each to [handler] and records the outcome. A success
     * removes the message. A typed failure, a defect or a handler that runs past the lease returns it to the queue,
     * or buries it after the last allowed attempt. Succeeds with the number of messages it claimed.
     */
    public fun <E> process(handler: (A) -> Effect<Any?, E>): Effect<Int, Nothing> = effect {
        val now = Effect.now().bind()
        val claimed = store.claim(name, now, now.plus(settings.lease.toJavaDuration()), settings.batch).bind()
        Effect.forEach(claimed, settings.concurrency) { message -> deliver(message, handler) }.bind()
        claimed.size
    }

    /** Makes passes for ever, waiting for the poll interval after a pass that found nothing. Fork it as a worker. */
    public fun <E> run(handler: (A) -> Effect<Any?, E>): Effect<Nothing, Nothing> =
        process(handler).flatMap { claimed -> if (claimed == 0) Effect.sleep(settings.poll) else Effect.unit }.forever()

    /** The messages that were buried, oldest first. */
    public fun dead(): Effect<List<DeadMessage>, Nothing> = store.dead(name)

    /** The number of messages waiting or being handled. */
    public fun size(): Effect<Int, Nothing> = store.size(name)

    private fun <E> deliver(message: QueueMessage, handler: (A) -> Effect<Any?, E>): Effect<Unit, Nothing> =
        Effect.defer { handler(decode(message.payload)) }
            .timeoutOrElse(settings.lease) { Effect.die(LeaseExpired(message.id, settings.lease)) }
            .exit()
            .flatMap { exit ->
                when {
                    exit is Exit.Success -> store.complete(name, message.id, message.attempts)
                    exit is Exit.Failure && exit.cause.hasInterruptsOnly() -> Effect.unit
                    message.attempts >= settings.maxAttempts -> store.bury(name, message.id, message.attempts, describe(exit))
                    else -> Effect.now().flatMap { now ->
                        val availableAt = now.plus(settings.backoff(message.attempts).toJavaDuration())
                        store.release(name, message.id, message.attempts, availableAt, describe(exit))
                    }
                }
            }

    private fun describe(exit: Exit<Any?, Any?>): String = when (exit) {
        is Exit.Success -> ""
        is Exit.Failure -> describe(exit.cause)
    }

    private fun describe(cause: Cause<Any?>): String =
        (cause.defects.firstOrNull() ?: cause.failures.firstOrNull() ?: "interrupted").toString()
}

/** The defect of a handler that was still running when its lease ended. */
public class LeaseExpired(id: String, lease: Duration) : RuntimeException("The handler of message $id ran past its lease of $lease")
