package io.effectivelabs.effect.spring

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.FiberFailure
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import org.junit.jupiter.api.AfterEach
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.ConnectionHolder
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EffectTransactionsH2IntegrationTest {
    private val dataSource = DriverManagerDataSource("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1")
    private val jdbc = JdbcTemplate(dataSource).apply { execute("create table orders (id varchar(64) primary key)") }
    private val transactions = EffectTransactions(DataSourceTransactionManager(dataSource))
    private val runtime = EffectRuntime.create()

    @AfterEach
    fun shutDown() {
        runtime.close()
        jdbc.execute("shutdown")
    }

    @Test
    fun `commits the row when the effect succeeds`() {
        val placed = effect<String, OrderRejected> { insertOrder("order-1") }.transactional(transactions)
        assertEquals(Success("order-1"), runtime.runSync(placed))
        assertEquals(listOf("order-1"), storedOrders())
    }

    @Test
    fun `rolls back the row when the effect fails with a typed error`() {
        val rejected = effect<String, OrderRejected> {
            insertOrder("order-1")
            Effect.fail(OrderRejected).bind()
        }.transactional(transactions)
        assertEquals(Failure(OrderRejected), runtime.runSync(rejected))
        assertEquals(emptyList(), storedOrders())
    }

    @Test
    fun `rolls back the row when the effect dies`() {
        val broken = effect<String, OrderRejected> {
            insertOrder("order-1")
            error("bug after insert")
        }.transactional(transactions)
        assertFailsWith<FiberFailure> { runtime.runSync(broken) }
        assertEquals(emptyList(), storedOrders())
    }

    @Test
    fun `rolls back the row when the effect is interrupted`() {
        val inserted = CountDownLatch(1)
        val stalled = effect<String, OrderRejected> { insertOrder("order-1") }
            .andThen(Effect.sync { inserted.countDown() })
            .andThen(Effect.never)
            .transactional(transactions)
        val fiber = runtime.runFork(stalled)
        inserted.await()
        runtime.runSync(fiber.interrupt())
        assertEquals(emptyList(), storedOrders())
    }

    @Test
    fun `jdbc work inside the effect uses the transaction's connection`() {
        val sessions = effect<Pair<Int, Int>, OrderRejected> {
            val holder = TransactionSynchronizationManager.getResource(dataSource) as ConnectionHolder
            sessionOf(holder) to jdbcSession()
        }.transactional(transactions)
        val (transactionSession, jdbcSession) = (runtime.runSync(sessions) as Success).value
        assertEquals(transactionSession, jdbcSession)
    }

    @Test
    fun `a nested transactional joins the outer transaction`() {
        val inner = effect<Int, OrderRejected> {
            insertOrder("order-2")
            jdbcSession()
        }.transactional(transactions)
        val outer = effect<Pair<Int, Int>, OrderRejected> {
            insertOrder("order-1")
            val outerSession = jdbcSession()
            outerSession to inner.bind()
        }.transactional(transactions)
        val (outerSession, innerSession) = (runtime.runSync(outer) as Success).value
        assertEquals(outerSession, innerSession)
        assertEquals(listOf("order-1", "order-2"), storedOrders())
    }

    @Test
    fun `a failure after a nested transactional rolls back the nested work too`() {
        val inner = effect<String, OrderRejected> { insertOrder("order-2") }.transactional(transactions)
        val outer = effect<String, OrderRejected> {
            inner.bind()
            Effect.fail(OrderRejected).bind()
        }.transactional(transactions)
        assertEquals(Failure(OrderRejected), runtime.runSync(outer))
        assertEquals(emptyList(), storedOrders())
    }

    private fun insertOrder(id: String): String {
        jdbc.update("insert into orders (id) values (?)", id)
        return id
    }

    private fun storedOrders(): List<String> = jdbc.queryForList("select id from orders order by id", String::class.java).filterNotNull()

    private fun jdbcSession(): Int = checkNotNull(jdbc.queryForObject("select session_id()", Int::class.javaObjectType))

    private fun sessionOf(holder: ConnectionHolder): Int =
        holder.connection.createStatement().use { statement ->
            statement.executeQuery("select session_id()").use { rows ->
                rows.next()
                rows.getInt(1)
            }
        }
}

private data object OrderRejected
