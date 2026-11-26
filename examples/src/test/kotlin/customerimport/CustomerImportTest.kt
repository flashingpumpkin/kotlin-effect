package customerimport

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import dev.forkhandles.result4k.flatMap
import dev.forkhandles.result4k.map
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.and
import io.effectivelabs.effect.exposed.ExposedEffects
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.forEach
import io.effectivelabs.effect.tapError
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

class FakeProvider(private val pages: Map<Int, List<ProviderRecord>>) : AutoCloseable {
    val requests = ConcurrentHashMap<String, Int>()
    var failOnce: Set<Int> = emptySet()
    var stall: Set<Int> = emptySet()
    var together: CountDownLatch = CountDownLatch(0)
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newVirtualThreadPerTaskExecutor()
        createContext("/customers/pages") { exchange -> answer(exchange, 200, if (fresh(exchange).values.any { it.isNotEmpty() }) "${pages.size}" else "0") }
        createContext("/customers") { exchange -> page(exchange) }
        start()
    }
    val baseUrl: String = "http://127.0.0.1:${server.address.port}"

    private fun page(exchange: HttpExchange) {
        val number = parameter(exchange, "page").toInt()
        val call = requests.merge("page $number", 1, Int::plus) ?: 1
        together.countDown()
        together.await(5, TimeUnit.SECONDS)
        when {
            number in stall -> {
                Thread.sleep(3_000)
                answer(exchange, 200, "")
            }
            number in failOnce && call == 1 -> answer(exchange, 503, "busy")
            else -> answer(exchange, 200, fresh(exchange).getValue(number).joinToString("\n") { "${it.externalId}|${it.email}|${it.name}|${it.phone}|${it.updatedAt}" })
        }
    }

    private fun fresh(exchange: HttpExchange): Map<Int, List<ProviderRecord>> {
        val since = Instant.parse(parameter(exchange, "since"))
        return pages.mapValues { (_, records) -> records.filter { it.updatedAt.isAfter(since) } }
    }

    private fun parameter(exchange: HttpExchange, name: String): String =
        exchange.requestURI.query.split('&').first { it.startsWith("$name=") }.substringAfter('=')

    private fun answer(exchange: HttpExchange, status: Int, body: String) {
        val bytes = body.toByteArray()
        exchange.sendResponseHeaders(status, bytes.size.toLong().coerceAtLeast(1).takeIf { bytes.isNotEmpty() } ?: -1)
        if (bytes.isNotEmpty()) exchange.responseBody.use { it.write(bytes) }
        exchange.close()
    }

    override fun close() = server.stop(0)
}

class CustomerImportTest {
    private fun november(day: Int) = Instant.parse("2026-11-%02dT00:00:00Z".format(day))

    private val adaRenamed = ProviderRecord("ext-1", " ADA@Example.com ", "Ada Lovelace", "", november(20))
    private val graceFromProvider = ProviderRecord("ext-2", "grace@example.com", "Grace Hopper", "0200", november(18))
    private val alan = ProviderRecord("ext-3", "alan@example.com", "Alan Turing", "", november(19))
    private val alanOlder = ProviderRecord("ext-3", "alan@example.com", "A. Turing", "", november(10))
    private val broken = ProviderRecord("ext-4", "not-an-email", "Nobody", "", november(19))
    private val linusTwin = ProviderRecord("ext-5", "linus@example.com", "Linus T", "", november(19))
    private val linusStale = ProviderRecord("ext-9", "linus@example.com", "Old Linus", "", Instant.parse("2026-10-15T00:00:00Z"))
    private val pages = mapOf(
        1 to listOf(adaRenamed, graceFromProvider, alan),
        2 to listOf(adaRenamed, alanOlder, broken),
        3 to listOf(linusTwin, linusStale),
    )

    private inner class Fixture(seeded: Boolean = true, patience: Duration = 2.seconds) : AutoCloseable {
        val provider = FakeProvider(pages)
        val database = Database.connect("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1", "org.h2.Driver")
        val table = CustomerTable()
        val cursors = CursorTable()
        val exposed = ExposedEffects(database)
        val customers = ExposedCustomers(exposed, table)
        val cursor = ExposedImportCursor(exposed, cursors)
        val http = HttpCustomerProvider(HttpClient.newHttpClient(), provider.baseUrl, patience)
        val import = ImportCustomers(http, customers, cursor, ExposedTransactions(exposed))
        val runtime = EffectRuntime.create()

        init {
            transaction(database) {
                SchemaUtils.create(table, cursors)
                if (seeded) {
                    seed("c1", "ada@example.com", "Ada", "0100", "ext-1")
                    seed("c2", "grace@example.com", "Grace", "", null)
                    seed("c3", "linus@example.com", "Linus", "", "ext-9")
                }
            }
        }

        private fun seed(id: String, email: String, name: String, phone: String, externalId: String?) {
            table.insert {
                it[table.id] = id
                it[version] = 1
                it[table.email] = email
                it[table.name] = name
                it[table.phone] = phone
                it[table.externalId] = externalId
                it[syncedAt] = externalId?.let { november(1).toEpochMilli() }
            }
        }

        fun rows(): List<String> = transaction(database) {
            table.selectAll().map { "${it[table.name]}|${it[table.phone]}|${it[table.externalId]}|v${it[table.version]}" }.sorted()
        }

        fun storedCursor(): Instant = runtime.runSync(cursor.read()).let { (it as Success).value }

        override fun close() = provider.close()
    }

    private val afterImport = listOf(
        "Ada Lovelace|0100|ext-1|v2",
        "Alan Turing||ext-3|v1",
        "Grace Hopper|0200|ext-2|v2",
        "Linus||ext-9|v1",
    )

    private fun summary(plan: ImportPlan) = listOf(plan.creates.size, plan.updates.size, plan.unchanged, plan.ambiguous.size, plan.rejected.size)

    @Test
    fun `pages come over http together and one transaction writes customers and cursor`() = Fixture().use { fixture ->
        fixture.provider.together = CountDownLatch(3)
        fixture.provider.failOnce = setOf(2)

        val plan = (fixture.runtime.runSync(fixture.import.handle()) as Success).value

        assertEquals(listOf(1, 2, 3, 1, 1), summary(plan))
        assertEquals(afterImport, fixture.rows())
        assertEquals(november(20), fixture.storedCursor())
        assertEquals(mapOf("page 1" to 1, "page 2" to 2, "page 3" to 1), fixture.provider.requests.toMap())
    }

    @Test
    fun `the next run asks the provider only for what is newer than the stored cursor`() = Fixture().use { fixture ->
        fixture.runtime.runSync(fixture.import.handle())
        fixture.provider.requests.clear()

        val plan = (fixture.runtime.runSync(fixture.import.handle()) as Success).value

        assertEquals(listOf(0, 0, 0, 0, 0), summary(plan))
        assertEquals(emptyMap(), fixture.provider.requests.toMap())
        assertEquals(afterImport, fixture.rows())
    }

    @Test
    fun `a provider that hangs is cut off and the database is untouched`() = Fixture(patience = 300.milliseconds).use { fixture ->
        fixture.provider.stall = setOf(3)
        val before = fixture.rows()

        val (result, elapsed) = measureTimedValue { fixture.runtime.runSync(fixture.import.handle()) }

        assertEquals(Failure(ImportError.ProviderUnavailable), result)
        assertEquals(4, fixture.provider.requests["page 3"])
        assertTrue(elapsed < 3.seconds, "took $elapsed")
        assertEquals(before, fixture.rows())
        assertEquals(Instant.EPOCH, fixture.storedCursor())
    }

    @Test
    fun `a failure after the customers are written rolls them back with the cursor`() = Fixture().use { fixture ->
        val failing = object : ImportCursor by fixture.cursor {
            override fun advance(to: Instant): Effect<Unit, Nothing> = Effect.die(IllegalStateException("the cursor table is gone"))
        }
        val import = ImportCustomers(fixture.http, fixture.customers, failing, ExposedTransactions(fixture.exposed))
        val before = fixture.rows()

        val exit = fixture.runtime.runExit(import.handle())

        assertTrue(exit is Exit.Failure)
        assertEquals(before, fixture.rows())
        assertEquals(Instant.EPOCH, fixture.storedCursor())
    }

    private fun race(seeded: Boolean): Pair<Int, Set<List<String>>> {
        val conflicts = AtomicInteger()
        val outcomes = mutableSetOf<List<String>>()
        repeat(25) {
            Fixture(seeded).use { fixture ->
                val gate = CountDownLatch(2)
                val racing = object : Customers {
                    override fun matching(externalIds: Set<ExternalId>, emails: Set<Email>) =
                        fixture.customers.matching(externalIds, emails).flatMap { found ->
                            Effect.sync {
                                gate.countDown()
                                gate.await(2, TimeUnit.SECONDS)
                                found
                            }
                        }

                    override fun apply(plan: ImportPlan) =
                        fixture.customers.apply(plan).tapError { Effect.sync { conflicts.incrementAndGet() } }
                }
                val import = ImportCustomers(fixture.http, racing, fixture.cursor, ExposedTransactions(fixture.exposed))

                val result = fixture.runtime.runSync(Effect.forEach(listOf(1, 2), Concurrency.Unbounded) { import.handle() })

                assertTrue(result is Success, "round failed: $result")
                outcomes += fixture.rows()
            }
        }
        return conflicts.get() to outcomes
    }

    @Test
    fun `two imports at once against stored customers`() {
        val (conflicts, outcomes) = race(seeded = true)

        assertTrue(conflicts in 1..25, "saw $conflicts conflicts")
        assertEquals(setOf(afterImport), outcomes)
    }

    @Test
    fun `two imports at once into an empty table`() {
        val (conflicts, outcomes) = race(seeded = false)

        assertTrue(conflicts in 1..25, "saw $conflicts conflicts")
        assertEquals(1, outcomes.size)
        assertEquals(4, outcomes.single().size)
    }
}
