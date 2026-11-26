package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.durable.DurableQueue
import io.effectivelabs.effect.durable.QueueStore
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.exposed.DatabasePassword
import io.effectivelabs.effect.exposed.DatabaseUser
import io.effectivelabs.effect.exposed.ExposedConnection
import io.effectivelabs.effect.exposed.ExposedDatabaseAutoConfiguration
import io.effectivelabs.effect.exposed.ExposedEffects
import io.effectivelabs.effect.exposed.ExposedEffectsAutoConfiguration
import io.effectivelabs.effect.exposed.ExposedProperties
import io.effectivelabs.effect.exposed.ExposedQueueProperties
import io.effectivelabs.effect.exposed.ExposedQueueStore
import io.effectivelabs.effect.exposed.ExposedQueueStoreAutoConfiguration
import io.effectivelabs.effect.exposed.ExposedQueueTableAutoConfiguration
import io.effectivelabs.effect.exposed.JdbcDriver
import io.effectivelabs.effect.exposed.JdbcUrl
import io.effectivelabs.effect.exposed.QueueTable
import io.effectivelabs.effect.exposed.TransactionAccess
import io.effectivelabs.effect.exposed.TransactionIsolation
import io.effectivelabs.effect.exposed.TransactionSettings
import io.effectivelabs.effect.exposed.transactional
import io.effectivelabs.effect.test.TestRuntime
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.util.UUID
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ExposedDocs {
    class StockTable : Table("stock") {
        val sku = varchar("sku", 64)
        val quantity = integer("quantity")
        override val primaryKey = PrimaryKey(sku)
    }

    data class DuplicateSku(val sku: String)

    data object Rejected

    private val runtime = TestRuntime.create()
    private val stock = StockTable()

    private fun h2Url(): String = "jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1"

    private fun database(): Database =
        Database.connect(h2Url(), driver = "org.h2.Driver").also { transaction(it) { SchemaUtils.create(stock) } }

    private fun h2DataSource(url: String): DataSource {
        val source = Class.forName("org.h2.jdbcx.JdbcDataSource").getDeclaredConstructor().newInstance()
        source.javaClass.getMethod("setURL", String::class.java).invoke(source, url)
        return source as DataSource
    }

    private fun JdbcTransaction.add(sku: String, quantity: Int) {
        stock.insert {
            it[stock.sku] = sku
            it[stock.quantity] = quantity
        }
    }

    private fun JdbcTransaction.sessionId(): Int = checkNotNull(exec("select session_id()") { rows -> rows.next(); rows.getInt(1) })

    private val autoConfigured = ApplicationContextRunner()
        .withConfiguration(
            AutoConfigurations.of(
                ExposedDatabaseAutoConfiguration::class.java,
                ExposedEffectsAutoConfiguration::class.java,
                ExposedQueueTableAutoConfiguration::class.java,
                ExposedQueueStoreAutoConfiguration::class.java,
            ),
        )

    @Test
    fun `query runs exposed code as an effect`() {
        val exposed = ExposedEffects(database())

        runtime.runSync(exposed.query { add("kettle", 12) })
        val skus = runtime.runSync(exposed.query { stock.selectAll().map { it[stock.sku] } })

        assertEquals(Success(listOf("kettle")), skus)
    }

    @Test
    fun `attempt turns a throw into a typed error`() {
        val exposed = ExposedEffects(database())
        fun add(sku: String): Effect<Unit, DuplicateSku> = exposed.attempt({ DuplicateSku(sku) }) { add(sku, 1) }

        val first = runtime.runSync(add("kettle"))
        val second = runtime.runSync(add("kettle"))

        assertEquals(Success(Unit), first)
        assertEquals(Failure(DuplicateSku("kettle")), second)
    }

    @Test
    fun `transactional commits on success and rolls back on a typed failure`() {
        val exposed = ExposedEffects(database())

        val kept = exposed.transactional(exposed.query { add("kettle", 12) })
        val dropped = exposed.query { add("teapot", 3) }.andThen(Effect.fail(Rejected)).transactional(exposed)
        runtime.runSync(kept)
        val result = runtime.runSync(dropped)

        assertEquals(Failure(Rejected), result)
        assertEquals(Success(listOf("kettle")), runtime.runSync(exposed.query { stock.selectAll().map { it[stock.sku] } }))
    }

    @Test
    fun `transaction settings`() {
        val exposed = ExposedEffects(database())
        val readOnly = TransactionSettings(TransactionIsolation.Serializable, TransactionAccess.ReadOnly)

        val count = runtime.runSync(exposed.transactional(exposed.query { stock.selectAll().count() }, readOnly))
        val written = runtime.runSync(exposed.transactional(exposed.query { add("kettle", 12) }, TransactionSettings.Default))

        assertEquals(Success(0L), count)
        assertEquals(Success(Unit), written)
    }

    @Test
    fun `effects join the open transaction`() {
        val exposed = ExposedEffects(database())
        val session = exposed.query { sessionId() }

        val sessions = runtime.runSync(exposed.transactional(effect { session.bind() to session.bind() }))

        val (first, second) = (sessions as Success).value
        assertEquals(first, second)
    }

    @Test
    fun `effects join a transaction exposed opened`() {
        val database = database()
        val exposed = ExposedEffects(database)

        transaction(database) {
            runtime.runSync(exposed.query { add("kettle", 12) })
            rollback()
        }

        assertEquals(Success(0L), runtime.runSync(exposed.query { stock.selectAll().count() }))
    }

    @Test
    fun `forked work runs outside the transaction`() {
        val exposed = ExposedEffects(database())
        val count = exposed.query { stock.selectAll().count() }

        val seenByFork = runtime.runSync(
            exposed.transactional(
                effect {
                    exposed.query { add("kettle", 12) }.bind()
                    count.fork().bind().join().bind()
                },
            ),
        )

        assertEquals(Success(0L), seenByFork)
        assertEquals(Success(1L), runtime.runSync(count))
    }

    @Test
    fun `the queue table`() {
        val table = QueueTable("stock_outbox")
        val columns = listOf(
            table.queue, table.id, table.arrival, table.payload, table.availableAt,
            table.leasedUntil, table.attempts, table.dead, table.failure,
        )

        assertEquals("stock_outbox", table.tableName)
        assertEquals(
            listOf("queue", "id", "arrival", "payload", "available_at", "leased_until", "attempts", "dead", "failure"),
            columns.map { it.name },
        )
    }

    @Test
    fun `an offer inside a transaction is an outbox`() {
        val exposed = ExposedEffects(database())
        val outbox = QueueTable("outbox").also { table -> runtime.runSync(exposed.query { SchemaUtils.create(table) }) }
        val events = DurableQueue("stock-events", ExposedQueueStore(exposed, outbox), encode = { it: String -> it }, decode = { it })

        val failed = effect<Unit, Rejected> {
            exposed.query { add("kettle", 12) }.bind()
            events.offer("kettle added", id = "kettle-added").bind()
            Effect.fail(Rejected).bind()
        }.transactional(exposed)
        val committed = exposed.query { add("kettle", 12) }.andThen(events.offer("kettle added", id = "kettle-added")).transactional(exposed)

        runtime.runSync(failed)
        val afterRollback = runtime.runSync(events.size())
        runtime.runSync(committed)

        assertEquals(Success(0), afterRollback)
        assertEquals(Success(1), runtime.runSync(events.size()))
    }

    @Test
    fun `a database from properties`() {
        autoConfigured
            .withPropertyValues("effect.exposed.url=${h2Url()}", "effect.exposed.driver=org.h2.Driver", "effect.exposed.username=sa", "effect.exposed.password=")
            .run { context ->
                val exposed = context.getBean(ExposedEffects::class.java)

                val answer = runtime.runSync(exposed.query { exec("select 40 + 2") { rows -> rows.next(); rows.getInt(1) } })

                assertEquals(Success(42), answer)
                assertTrue(context.containsBean("exposedDatabaseFromProperties"))
                assertTrue(context.getBeanNamesForType(ExposedDatabaseAutoConfiguration.FromProperties::class.java).isNotEmpty())
                assertTrue(context.containsBean("exposedEffects"))
            }
    }

    @Test
    fun `a database from a data source bean`() {
        autoConfigured
            .withBean(DataSource::class.java, { h2DataSource(h2Url()) })
            .run { context ->
                assertTrue(context.containsBean("exposedDatabaseFromDataSource"))
                assertTrue(context.getBeanNamesForType(ExposedDatabaseAutoConfiguration.FromDataSource::class.java).isNotEmpty())
                assertTrue(context.getBean(Database::class.java).url.startsWith("jdbc:h2:mem:"))
            }
    }

    @Test
    fun `a queue store from the table property`() {
        autoConfigured
            .withPropertyValues("effect.exposed.url=${h2Url()}", "effect.exposed.queue.table=outbox")
            .run { context ->
                val store = context.getBean(QueueStore::class.java)

                assertIs<ExposedQueueStore>(store)
                assertEquals("outbox", context.getBean(QueueTable::class.java).tableName)
                assertTrue(context.containsBean("exposedQueueTable"))
                assertTrue(context.containsBean("exposedQueueStore"))
            }
    }

    @Test
    fun `a queue store from a table bean`() {
        val table = QueueTable("stock_outbox")
        autoConfigured
            .withPropertyValues("effect.exposed.url=${h2Url()}")
            .withBean(QueueTable::class.java, { table })
            .run { context ->
                assertSame(table, context.getBean(QueueTable::class.java))
                assertIs<ExposedQueueStore>(context.getBean(QueueStore::class.java))
            }
    }

    @Test
    fun `no table name means no store`() {
        autoConfigured
            .withPropertyValues("effect.exposed.url=${h2Url()}")
            .run { context ->
                assertTrue(context.getBeanNamesForType(ExposedEffects::class.java).isNotEmpty())
                assertTrue(context.getBeanNamesForType(QueueStore::class.java).isEmpty())
            }
    }

    @Test
    fun `how the properties are read`() {
        val configured = ExposedProperties("jdbc:h2:mem:stock", "org.h2.Driver", "sa", "secret").connection()
        val blank = ExposedProperties("", "", "", "").connection()

        assertEquals(
            ExposedConnection.Configured(JdbcUrl.parse("jdbc:h2:mem:stock"), JdbcDriver.Named("org.h2.Driver"), DatabaseUser("sa"), DatabasePassword("secret")),
            configured,
        )
        assertEquals(ExposedConnection.NotConfigured, blank)
        assertEquals(JdbcDriver.FromUrl, (ExposedProperties("jdbc:h2:mem:stock", "", "", "").connection() as ExposedConnection.Configured).driver)
        assertEquals("DatabasePassword(****)", DatabasePassword("secret").toString())
        assertEquals("outbox", ExposedQueueProperties("outbox").queueTable().tableName)
    }
}
