package io.effectivelabs.effect.exposed

import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.catch
import io.effectivelabs.effect.durable.DeadMessage
import io.effectivelabs.effect.durable.QueueMessage
import io.effectivelabs.effect.durable.QueueStore
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.sql.SQLException
import java.time.Instant

/**
 * The table an [ExposedQueueStore] keeps its messages in, under the [name] you give it. Create it with your
 * migrations or with `SchemaUtils.create`. Instants are stored to the millisecond.
 *
 * In a Spring Boot application, set `effect.exposed.queue.table` or define a bean of this type, and the
 * auto-configuration provides the store.
 */
public class QueueTable(name: String) : Table(name) {
    /** The queue the message belongs to. */
    public val queue: org.jetbrains.exposed.v1.core.Column<String> = varchar("queue", 128)

    /** The id of the message, unique within its queue. */
    public val id: org.jetbrains.exposed.v1.core.Column<String> = varchar("id", 128)

    /** The order of arrival. */
    public val arrival: org.jetbrains.exposed.v1.core.Column<Long> = long("arrival").autoIncrement()

    /** The encoded message. */
    public val payload: org.jetbrains.exposed.v1.core.Column<String> = text("payload")

    /** When the message becomes claimable, in epoch milliseconds. */
    public val availableAt: org.jetbrains.exposed.v1.core.Column<Long> = long("available_at")

    /** When the current lease ends, in epoch milliseconds, or zero. */
    public val leasedUntil: org.jetbrains.exposed.v1.core.Column<Long> = long("leased_until")

    /** How many times the message has been claimed. */
    public val attempts: org.jetbrains.exposed.v1.core.Column<Int> = integer("attempts")

    /** Whether the message was buried. */
    public val dead: org.jetbrains.exposed.v1.core.Column<Boolean> = bool("dead")

    /** The failure of the last attempt. */
    public val failure: org.jetbrains.exposed.v1.core.Column<String> = text("failure")

    /** The queue and the id together identify a message. */
    override val primaryKey: PrimaryKey = PrimaryKey(queue, id)
}

/**
 * A [QueueStore] on a SQL table, through Exposed. Every call joins the transaction that is open on the calling
 * fiber's thread, or commits one of its own. An `enqueue` made inside [ExposedEffects.transactional] is therefore
 * committed or rolled back with the work around it, which makes the queue an outbox.
 *
 * A claim is a conditional update of each row, so two workers cannot lease one message and no database-specific
 * locking clause is used.
 */
public class ExposedQueueStore(private val exposed: ExposedEffects, private val table: QueueTable) : QueueStore {
    private data object Duplicate

    /** Inserts the message unless its id is taken in the queue. */
    override fun enqueue(queue: String, id: String, payload: String, availableAt: Instant): Effect<Boolean, Nothing> =
        exposed.attempt(::duplicateOrDefect) {
            val taken = table.selectAll().where { (table.queue eq queue) and (table.id eq id) }.limit(1).any()
            if (!taken) {
                table.insert {
                    it[table.queue] = queue
                    it[table.id] = id
                    it[table.payload] = payload
                    it[table.availableAt] = availableAt.toEpochMilli()
                    it[leasedUntil] = 0
                    it[attempts] = 0
                    it[dead] = false
                    it[failure] = ""
                }
            }
            !taken
        }.catch { Effect.success(false) }

    /** Leases the messages that are due, with one conditional update each. */
    override fun claim(queue: String, now: Instant, leaseUntil: Instant, limit: Int): Effect<List<QueueMessage>, Nothing> = exposed.query {
        val instant = now.toEpochMilli()
        table.selectAll()
            .where { (table.queue eq queue) and (table.dead eq false) and (table.availableAt lessEq instant) and (table.leasedUntil lessEq instant) }
            .orderBy(table.availableAt to SortOrder.ASC, table.arrival to SortOrder.ASC)
            .limit(limit)
            .map { QueueMessage(it[table.id], it[table.payload], it[table.attempts]) }
            .filter { candidate -> lease(queue, candidate, instant, leaseUntil.toEpochMilli()) }
            .map { it.copy(attempts = it.attempts + 1) }
    }

    /** Deletes the message when the attempt is its current one. */
    override fun complete(queue: String, id: String, attempt: Int): Effect<Unit, Nothing> = exposed.query {
        table.deleteWhere { current(queue, id, attempt) }
    }.asUnit()

    /** Clears the lease and sets the next time when the attempt is the current one. */
    override fun release(queue: String, id: String, attempt: Int, availableAt: Instant, failure: String): Effect<Unit, Nothing> = exposed.query {
        table.update({ current(queue, id, attempt) }) {
            it[table.availableAt] = availableAt.toEpochMilli()
            it[leasedUntil] = 0
            it[table.failure] = failure
        }
    }.asUnit()

    /** Marks the message dead when the attempt is its current one. */
    override fun bury(queue: String, id: String, attempt: Int, failure: String): Effect<Unit, Nothing> = exposed.query {
        table.update({ current(queue, id, attempt) }) {
            it[dead] = true
            it[leasedUntil] = 0
            it[table.failure] = failure
        }
    }.asUnit()

    /** The dead messages of the queue, in order of arrival. */
    override fun dead(queue: String): Effect<List<DeadMessage>, Nothing> = exposed.query {
        table.selectAll().where { (table.queue eq queue) and (table.dead eq true) }
            .orderBy(table.arrival to SortOrder.ASC)
            .map { DeadMessage(it[table.id], it[table.payload], it[table.attempts], it[table.failure]) }
    }

    /** Counts the messages of the queue that are not dead. */
    override fun size(queue: String): Effect<Int, Nothing> = exposed.query {
        table.selectAll().where { (table.queue eq queue) and (table.dead eq false) }.count().toInt()
    }

    private fun current(queue: String, id: String, attempt: Int) =
        (table.queue eq queue) and (table.id eq id) and (table.attempts eq attempt) and (table.dead eq false)

    private fun JdbcTransaction.lease(queue: String, candidate: QueueMessage, now: Long, until: Long): Boolean =
        table.update({ current(queue, candidate.id, candidate.attempts) and (table.leasedUntil lessEq now) }) {
            it[leasedUntil] = until
            it[attempts] = candidate.attempts + 1
        } == 1

    private fun duplicateOrDefect(thrown: Throwable): Duplicate =
        if (generateSequence(thrown) { it.cause }.any { it is SQLException && it.sqlState == "23505" }) Duplicate else throw thrown
}
