package io.effectivelabs.effect.exposed

import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.durable.DurableQueue
import io.effectivelabs.effect.test.QueueStoreContract
import io.effectivelabs.effect.test.TestRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals

class ExposedQueueStoreTest {
    private data object Declined

    private fun newStore(): ExposedQueueStore {
        val database = Database.connect("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "org.h2.Driver")
        val table = QueueTable("messages")
        transaction(database) { SchemaUtils.create(table) }
        return ExposedQueueStore(ExposedEffects(database), table)
    }

    @Test
    fun `the Exposed store keeps the contract`() {
        EffectRuntime.create().use { runtime -> QueueStoreContract.verify(runtime) { newStore() } }
    }

    @Test
    fun `an offer inside a transaction that rolls back leaves no message, and one that commits leaves one`() {
        val database = Database.connect("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "org.h2.Driver")
        val table = QueueTable("outbox")
        transaction(database) { SchemaUtils.create(table) }
        val exposed = ExposedEffects(database)
        val outbox = DurableQueue("events", ExposedQueueStore(exposed, table), encode = { it: String -> it }, decode = { it })
        val runtime = TestRuntime.create()

        runtime.runSync(exposed.transactional(outbox.offer("order placed", id = "e1").andThen(Effect.fail(Declined))))
        val afterRollback = runtime.runSync(outbox.size())
        runtime.runSync(exposed.transactional(outbox.offer("order placed", id = "e1")))
        val afterCommit = runtime.runSync(outbox.size())

        assertEquals(Success(0), afterRollback)
        assertEquals(Success(1), afterCommit)
    }

    @Test
    fun `a worker delivers what was stored and the table ends empty`() {
        val store = newStore()
        val queue = DurableQueue("emails", store, encode = { it: String -> it }, decode = { it })
        val runtime = TestRuntime.create()
        val delivered = CopyOnWriteArrayList<String>()
        listOf("first", "second").forEach { runtime.runSync(queue.offer(it)) }

        val claimed = runtime.runSync(queue.process { email -> Effect.sync { delivered += email } })

        assertEquals(Success(2), claimed)
        assertEquals(listOf("first", "second"), delivered)
        assertEquals(Success(0), runtime.runSync(queue.size()))
    }
}
