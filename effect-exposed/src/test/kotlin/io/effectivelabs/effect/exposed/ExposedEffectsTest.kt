package io.effectivelabs.effect.exposed

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Deferred
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.FiberExecutor
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.test.TestRuntime
import io.effectivelabs.effect.zip
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Test
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ExposedEffectsTest {
    private class Notes : Table("notes") {
        val id = varchar("id", 64)
        override val primaryKey = PrimaryKey(id)
    }

    private data object Refused

    private data class Duplicate(val cause: Throwable)

    private class Fixture {
        val database = Database.connect("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "org.h2.Driver")
        val notes = Notes().also { notes -> transaction(database) { SchemaUtils.create(notes) } }
        val exposed = ExposedEffects(database)
        val runtime = TestRuntime.create()

        fun write(id: String): Effect<Unit, Nothing> = exposed.query { notes.insert { it[notes.id] = id } }.asUnit()

        fun committed(): Set<String> = transaction(database) { notes.selectAll().map { it[notes.id] }.toSet() }
    }

    private fun JdbcTransaction.sessionId(): Int = checkNotNull(exec("select session_id()") { rows -> rows.next(); rows.getInt(1) })

    @Test
    fun `a query outside a transaction commits by itself`() {
        val fixture = Fixture()

        fixture.runtime.runSync(fixture.write("a"))

        assertEquals(setOf("a"), fixture.committed())
    }

    @Test
    fun `queries inside a transactional effect share its session`() {
        val fixture = Fixture()
        val session = fixture.exposed.query { sessionId() }

        val inside = fixture.runtime.runSync(fixture.exposed.transactional(session.zip(session)))
        val outside = fixture.runtime.runSync(session.zip(session))

        val (first, second) = assertIs<Success<Pair<Int, Int>>>(inside).value
        assertEquals(first, second)
        val (alone, again) = assertIs<Success<Pair<Int, Int>>>(outside).value
        assertNotEquals(alone, again)
    }

    @Test
    fun `commits when the effect succeeds`() {
        val fixture = Fixture()

        fixture.runtime.runSync(fixture.exposed.transactional(fixture.write("a").andThen(fixture.write("b"))))

        assertEquals(setOf("a", "b"), fixture.committed())
    }

    @Test
    fun `rolls back when the effect fails with a typed error`() {
        val fixture = Fixture()

        val result = fixture.runtime.runSync(fixture.exposed.transactional(fixture.write("a").andThen(Effect.fail(Refused))))

        assertEquals(Failure(Refused), result)
        assertEquals(emptySet(), fixture.committed())
    }

    @Test
    fun `rolls back when the effect dies`() {
        val fixture = Fixture()

        val exit = fixture.runtime.runExit(fixture.exposed.transactional(fixture.write("a").andThen(Effect.die(IllegalStateException("bug")))))

        assertIs<Exit.Failure<Nothing>>(exit)
        assertEquals(emptySet(), fixture.committed())
    }

    @Test
    fun `rolls back when the effect is interrupted`() {
        val fixture = Fixture()

        val exit = fixture.runtime.runSync(effect {
            val written = Deferred.make<Unit, Nothing>().bind()
            val fiber = fixture.exposed.transactional(fixture.write("a").andThen(written.succeed(Unit)).andThen(Effect.never)).fork().bind()
            written.await().bind()
            fiber.interrupt().bind()
        })

        assertTrue(assertIs<Exit.Failure<Nothing>>(assertIs<Success<Exit<Nothing, Nothing>>>(exit).value).cause.hasInterrupts())
        assertEquals(emptySet(), fixture.committed())
    }

    @Test
    fun `a nested transactional effect joins the outer transaction`() {
        val fixture = Fixture()
        val session = fixture.exposed.query { sessionId() }

        val result = fixture.runtime.runSync(fixture.exposed.transactional(session.zip(fixture.exposed.transactional(session))))

        val (outer, nested) = assertIs<Success<Pair<Int, Int>>>(result).value
        assertEquals(outer, nested)
    }

    @Test
    fun `a failed nested transactional effect rolls back the whole transaction`() {
        val fixture = Fixture()
        val nested = fixture.exposed.transactional(fixture.write("b").andThen(Effect.fail(Refused)))

        val result = fixture.runtime.runSync(fixture.exposed.transactional(fixture.write("a").andThen(nested)))

        assertEquals(Failure(Refused), result)
        assertEquals(emptySet(), fixture.committed())
    }

    @Test
    fun `an outer effect that recovers from a failed nested transactional effect still rolls back and dies`() {
        val fixture = Fixture()
        val nested = fixture.exposed.transactional(fixture.write("b").andThen(Effect.fail(Refused))).result()

        val exit = fixture.runtime.runExit(fixture.exposed.transactional(fixture.write("a").andThen(nested)))

        assertTrue(assertIs<Exit.Failure<Nothing>>(exit).cause.hasDies())
        assertEquals(emptySet(), fixture.committed())
    }

    @Test
    fun `attempt maps a constraint violation to a typed error and leaves an H2 transaction usable`() {
        val fixture = Fixture()
        val duplicate = fixture.exposed.attempt(::Duplicate) { fixture.notes.insert { it[fixture.notes.id] = "a" } }

        val result = fixture.runtime.runSync(fixture.exposed.transactional(effect {
            fixture.write("a").bind()
            val violation = duplicate.result().bind()
            fixture.write("b").bind()
            violation
        }))

        assertIs<Failure<Duplicate>>(assertIs<Success<*>>(result).value)
        assertEquals(setOf("a", "b"), fixture.committed())
    }

    @Test
    fun `attempt outside a transaction rolls back its own transaction on a constraint violation`() {
        val fixture = Fixture()
        fixture.runtime.runSync(fixture.write("a"))

        val result = fixture.runtime.runSync(fixture.exposed.attempt(::Duplicate) {
            fixture.notes.insert { it[fixture.notes.id] = "b" }
            fixture.notes.insert { it[fixture.notes.id] = "a" }
        })

        assertIs<Failure<Duplicate>>(result)
        assertEquals(setOf("a"), fixture.committed())
    }

    @Test
    fun `read-only access and the isolation level reach the connection`() {
        val url = "jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1"
        val requested = CopyOnWriteArrayList<String>()
        val database = Database.connect({ recording(DriverManager.getConnection(url), requested) })
        val settings = TransactionSettings(TransactionIsolation.Serializable, TransactionAccess.ReadOnly)

        val result = TestRuntime.create().runSync(
            ExposedEffects(database).transactional(ExposedEffects(database).query { connection.transactionIsolation }, settings),
        )

        assertEquals(Success(Connection.TRANSACTION_SERIALIZABLE), result)
        assertTrue("setReadOnly(true)" in requested)
        assertTrue("setTransactionIsolation(${Connection.TRANSACTION_SERIALIZABLE})" in requested)
    }

    private fun recording(connection: Connection, requested: MutableList<String>): Connection =
        Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, arguments ->
            if (method.name.startsWith("set")) requested.add("${method.name}(${arguments.orEmpty().joinToString()})")
            try {
                method.invoke(connection, *arguments.orEmpty())
            } catch (thrown: InvocationTargetException) {
                throw thrown.targetException
            }
        } as Connection

    @Test
    fun `joins a transaction opened by Exposed on the calling thread and leaves it current`() {
        val fixture = Fixture()

        val seen = transaction(fixture.database) {
            fixture.notes.insert { it[fixture.notes.id] = "a" }
            val outer = TransactionManager.currentOrNull()
            val count = fixture.runtime.runSync(fixture.exposed.transactional(fixture.exposed.query { fixture.notes.selectAll().count() }))
            assertSame(outer, TransactionManager.currentOrNull())
            count
        }

        assertEquals(Success(1L), seen)
    }

    @Test
    fun `restores the outer transaction of another database after its own transaction ends`() {
        val fixture = Fixture()
        val other = Fixture()

        transaction(other.database) {
            val outer = TransactionManager.currentOrNull()
            fixture.runtime.runSync(fixture.exposed.transactional(fixture.write("a")))
            assertSame(outer, TransactionManager.currentOrNull())
        }

        assertEquals(setOf("a"), fixture.committed())
    }

    @Test
    fun `leaves no transaction on pooled fiber threads across many runs`() {
        val fixture = Fixture()
        val pool = Executors.newFixedThreadPool(2)
        val runtime = EffectRuntime.create(executor = FiberExecutor.of(pool))
        val outcomes: List<Effect<Any?, Nothing>> = listOf(
            fixture.exposed.transactional(fixture.write("x").andThen(Effect.fail(Refused))).exit(),
            fixture.exposed.transactional(fixture.exposed.query { }.andThen(Effect.die(IllegalStateException("bug")))).exit(),
            fixture.exposed.transactional(fixture.exposed.query { }.andThen(Effect.never)).fork().flatMap { it.interrupt() },
            fixture.exposed.query { }.exit(),
            fixture.exposed.transactional(fixture.exposed.query { }).exit(),
        )

        repeat(200) { run ->
            runtime.runExit(outcomes[run % outcomes.size].fork().flatMap { it.await() })
        }
        val barrier = CyclicBarrier(2)
        val probes = List(2) { pool.submit<Boolean> { barrier.await(); TransactionManager.currentOrNull() == null } }

        assertEquals(listOf(true, true), probes.map { it.get() })
        runtime.close()
        pool.shutdown()
    }

    @Test
    fun `the plain test classpath has no Spring`() {
        assertFailsWith<ClassNotFoundException> { Class.forName("org.springframework.boot.SpringApplication") }
        assertFailsWith<ClassNotFoundException> { Class.forName("org.springframework.transaction.PlatformTransactionManager") }
    }
}
