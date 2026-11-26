package io.effectivelabs.effect.durable

import io.effectivelabs.effect.Effect
import java.time.Instant
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * A message handed to a worker. [attempts] counts this delivery, so the first delivery has one attempt.
 *
 * @property id The id the message was offered under.
 * @property payload The encoded message.
 * @property attempts The number of this delivery, starting at one.
 */
public data class QueueMessage(val id: String, val payload: String, val attempts: Int)

/**
 * A message that failed on its last allowed attempt, with the [failure] of that attempt.
 *
 * @property id The id the message was offered under.
 * @property payload The encoded message.
 * @property attempts How many times the message was delivered.
 * @property failure What the last attempt failed with.
 */
public data class DeadMessage(val id: String, val payload: String, val attempts: Int, val failure: String)

/**
 * Where a [DurableQueue] keeps its messages. Implement it to put queues on a database, a broker or a key-value
 * store. [InMemoryQueueStore] keeps them in the process. `effect-exposed` has an implementation on a SQL table.
 *
 * A message is delivered by [claim], which leases it to the caller until a given instant and counts the delivery.
 * The caller then ends the delivery with [complete], [release] or [bury], naming the attempt it was given. A call
 * that names an older attempt does nothing, so a worker whose lease ran out cannot disturb the worker that holds
 * the message now. A lease that runs out makes the message claimable again.
 *
 * A storage fault is a defect. `effect-test` has `QueueStoreContract`, which checks an implementation against
 * these rules.
 */
public interface QueueStore {
    /**
     * Adds a message that becomes claimable at [availableAt]. When [queue] already holds a message with this [id],
     * alive or dead, nothing is added. Succeeds with whether the message was added.
     */
    public fun enqueue(queue: String, id: String, payload: String, availableAt: Instant): Effect<Boolean, Nothing>

    /**
     * Leases up to [limit] messages of [queue] that are claimable at [now] and not under a lease, until
     * [leaseUntil], and adds one to the attempts of each. Messages come in order of the instant they became
     * claimable, then of arrival. No message is given to two callers. When several callers claim at once, one of them
     * may be given fewer messages than are claimable, or none.
     */
    public fun claim(queue: String, now: Instant, leaseUntil: Instant, limit: Int): Effect<List<QueueMessage>, Nothing>

    /** Removes the message, if [attempt] is its current attempt. */
    public fun complete(queue: String, id: String, attempt: Int): Effect<Unit, Nothing>

    /** Ends the lease and makes the message claimable at [availableAt], if [attempt] is its current attempt. */
    public fun release(queue: String, id: String, attempt: Int, availableAt: Instant, failure: String): Effect<Unit, Nothing>

    /** Moves the message to the dead messages of [queue] with [failure], if [attempt] is its current attempt. */
    public fun bury(queue: String, id: String, attempt: Int, failure: String): Effect<Unit, Nothing>

    /** The dead messages of [queue], oldest first. */
    public fun dead(queue: String): Effect<List<DeadMessage>, Nothing>

    /** The number of messages of [queue] that are neither completed nor dead. */
    public fun size(queue: String): Effect<Int, Nothing>
}

/** A [QueueStore] that keeps messages in the process. They are lost when the process ends. */
public class InMemoryQueueStore : QueueStore {
    private class Entry(val id: String, val payload: String, val arrival: Long, var availableAt: Instant, var leasedUntil: Instant, var attempts: Int)

    private val lock = ReentrantLock()
    private val alive = HashMap<String, MutableMap<String, Entry>>()
    private val buried = HashMap<String, MutableList<DeadMessage>>()
    private var arrivals = 0L

    override fun enqueue(queue: String, id: String, payload: String, availableAt: Instant): Effect<Boolean, Nothing> = locked {
        val entries = alive.getOrPut(queue) { LinkedHashMap() }
        if (id in entries || buried[queue].orEmpty().any { it.id == id }) false
        else {
            entries[id] = Entry(id, payload, arrivals++, availableAt, Instant.MIN, 0)
            true
        }
    }

    override fun claim(queue: String, now: Instant, leaseUntil: Instant, limit: Int): Effect<List<QueueMessage>, Nothing> = locked {
        alive[queue].orEmpty().values
            .filter { !it.availableAt.isAfter(now) && !it.leasedUntil.isAfter(now) }
            .sortedWith(compareBy<Entry> { it.availableAt }.thenBy { it.arrival })
            .take(limit)
            .map { entry ->
                entry.leasedUntil = leaseUntil
                entry.attempts++
                QueueMessage(entry.id, entry.payload, entry.attempts)
            }
    }

    override fun complete(queue: String, id: String, attempt: Int): Effect<Unit, Nothing> = changing(queue, id, attempt) { entry ->
        alive.getValue(queue).remove(entry.id)
    }

    override fun release(queue: String, id: String, attempt: Int, availableAt: Instant, failure: String): Effect<Unit, Nothing> =
        changing(queue, id, attempt) { entry ->
            entry.availableAt = availableAt
            entry.leasedUntil = Instant.MIN
        }

    override fun bury(queue: String, id: String, attempt: Int, failure: String): Effect<Unit, Nothing> = changing(queue, id, attempt) { entry ->
        alive.getValue(queue).remove(entry.id)
        buried.getOrPut(queue) { ArrayList() }.add(DeadMessage(entry.id, entry.payload, entry.attempts, failure))
    }

    override fun dead(queue: String): Effect<List<DeadMessage>, Nothing> = locked { buried[queue].orEmpty().toList() }

    override fun size(queue: String): Effect<Int, Nothing> = locked { alive[queue].orEmpty().size }

    private fun changing(queue: String, id: String, attempt: Int, change: (Entry) -> Unit): Effect<Unit, Nothing> = locked {
        val entry = alive[queue]?.get(id)
        if (entry != null && entry.attempts == attempt) change(entry)
    }

    private fun <A> locked(block: () -> A): Effect<A, Nothing> = Effect.sync { lock.withLock(block) }
}
