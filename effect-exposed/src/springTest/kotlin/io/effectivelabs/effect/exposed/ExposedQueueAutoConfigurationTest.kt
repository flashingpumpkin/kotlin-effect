package io.effectivelabs.effect.exposed

import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.durable.InMemoryQueueStore
import io.effectivelabs.effect.durable.QueueStore
import io.effectivelabs.effect.test.TestRuntime
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Instant
import java.util.UUID
import java.util.function.Supplier
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ExposedQueueAutoConfigurationTest {
    private val runner = ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                ExposedDatabaseAutoConfiguration::class.java,
                ExposedEffectsAutoConfiguration::class.java,
                ExposedQueueTableAutoConfiguration::class.java,
                ExposedQueueStoreAutoConfiguration::class.java,
            ),
        )
        .withPropertyValues("effect.exposed.url=jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "effect.exposed.driver=org.h2.Driver")

    @Test
    fun `the table property names the table and gives a store that works on it`() {
        runner.withPropertyValues("effect.exposed.queue.table=billing_outbox").run { context ->
            val table = context.getBean(QueueTable::class.java)
            transaction(context.getBean(Database::class.java)) { SchemaUtils.create(table) }
            val store = context.getBean(QueueStore::class.java)
            val runtime = TestRuntime.create()

            val added = runtime.runSync(store.enqueue("events", "e1", "payload", Instant.EPOCH))

            assertEquals("billing_outbox", table.tableName)
            assertIs<ExposedQueueStore>(store)
            assertEquals(Success(true), added)
            assertEquals(Success(1), runtime.runSync(store.size("events")))
        }
    }

    @Test
    fun `without a table name or a table bean there is no store`() {
        runner.run { context ->
            assertTrue(context.getBeansOfType(ExposedEffects::class.java).isNotEmpty())
            assertFalse(context.containsBean("exposedQueueTable"))
            assertTrue(context.getBeansOfType(QueueStore::class.java).isEmpty())
        }
    }

    @Test
    fun `an application table bean is used and the property is ignored`() {
        val own = QueueTable("my_messages")
        runner.withBean(QueueTable::class.java, Supplier { own })
            .withPropertyValues("effect.exposed.queue.table=ignored")
            .run { context ->
                assertSame(own, context.getBean(QueueTable::class.java))
                assertIs<ExposedQueueStore>(context.getBean(QueueStore::class.java))
            }
    }

    @Test
    fun `an application queue store wins`() {
        val own = InMemoryQueueStore()
        runner.withBean(QueueStore::class.java, Supplier { own })
            .withPropertyValues("effect.exposed.queue.table=billing_outbox")
            .run { context -> assertSame(own, context.getBean(QueueStore::class.java)) }
    }

    @Test
    fun `a blank table name stops the application from starting`() {
        runner.withPropertyValues("effect.exposed.queue.table= ").run { context ->
            assertTrue(context.startupFailure.toString().contains("effect.exposed.queue.table must name a table"), context.startupFailure.toString())
        }
    }
}
