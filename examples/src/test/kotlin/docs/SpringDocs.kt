package docs

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Cause
import io.effectivelabs.effect.Clock
import io.effectivelabs.effect.Deferred
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.FailureReporter
import io.effectivelabs.effect.FiberExecutor
import io.effectivelabs.effect.Interceptor
import io.effectivelabs.effect.Random
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.bind
import io.effectivelabs.effect.effect
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.named
import io.effectivelabs.effect.onInterrupt
import io.effectivelabs.effect.spring.ContextPropagatingFiberExecutor
import io.effectivelabs.effect.spring.EffectAutoConfiguration
import io.effectivelabs.effect.spring.EffectTransactions
import io.effectivelabs.effect.spring.FiberContextPropagator
import io.effectivelabs.effect.spring.FiberContextSnapshot
import io.effectivelabs.effect.spring.MdcFiberContextPropagator
import io.effectivelabs.effect.spring.MicrometerFiberContextPropagator
import io.effectivelabs.effect.spring.SecurityContextFiberContextPropagator
import io.effectivelabs.effect.test.TestRuntime
import io.effectivelabs.effect.spring.transactional
import io.micrometer.context.ContextRegistry
import org.h2.jdbcx.JdbcDataSource
import org.slf4j.MDC
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionDefinition
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RestController
import java.time.Instant
import java.util.UUID
import java.util.function.Supplier
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration

class SpringDocs {
    data class UnknownSku(val sku: String)

    fun interface Stock {
        fun available(sku: String): Effect<Int, UnknownSku>
    }

    @RestController class StockController(private val runtime: EffectRuntime, private val stock: Stock) {
        @GetMapping("/stock/{sku}")
        fun show(@PathVariable sku: String): ResponseEntity<String> =
            when (val result = runtime.runSync(stock.available(sku))) {
                is Success -> ResponseEntity.ok("${result.value} in stock")
                is Failure -> ResponseEntity.status(HttpStatus.NOT_FOUND).body("unknown sku ${result.reason.sku}")
            }
    }

    class TenantPropagator : FiberContextPropagator {
        override fun capture(): FiberContextSnapshot {
            val captured = currentTenant.get()
            return object : FiberContextSnapshot {
                override fun wrap(fiber: Runnable): Runnable = Runnable {
                    currentTenant.set(captured)
                    try {
                        fiber.run()
                    } finally {
                        currentTenant.remove()
                    }
                }
            }
        }
    }

    class FixedClock(private val now: Instant) : Clock {
        override fun instant(): Instant = now

        override fun nanoTime(): Long = now.toEpochMilli() * 1_000_000

        override fun sleep(duration: Duration): Effect<Unit, Nothing> = Effect.unit
    }

    companion object {
        val currentTenant = ThreadLocal<String>()
    }

    data object Refused

    private fun h2(): JdbcDataSource = JdbcDataSource().apply { setURL("jdbc:h2:mem:${UUID.randomUUID()};DB_CLOSE_DELAY=-1") }

    private val contexts = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(EffectAutoConfiguration::class.java))

    @Test
    fun `the runtime bean`() {
        contexts.run { context ->
            val runtime = context.getBean(EffectRuntime::class.java)

            assertEquals(Success(5), runtime.runSync(Effect.success(2).map { it + 3 }))
        }
    }

    @Test
    fun `the runtime takes its ports from beans`() {
        val operations = CopyOnWriteArrayList<String>()
        val failures = CopyOnWriteArrayList<Cause<Any?>>()
        contexts
            .withBean(Clock::class.java, { FixedClock(Instant.parse("2026-11-26T09:00:00Z")) })
            .withBean(Random::class.java, { Random.seeded(7) })
            .withBean(FiberExecutor::class.java, { FiberExecutor.platformThreads() })
            .withBean(Interceptor::class.java, { Interceptor.observing { operation, _, _ -> operations += operation.name } })
            .withBean(FailureReporter::class.java, { FailureReporter { cause -> failures += cause } })
            .run { context ->
                val runtime = context.getBean(EffectRuntime::class.java)

                val now = runtime.runSync(Effect.now().named("clock.read"))

                assertEquals(Success(Instant.parse("2026-11-26T09:00:00Z")), now)
                assertEquals(listOf("clock.read"), operations)
                runtime.runSync(runtime.runFork(Effect.die(IllegalStateException("lost"))).await())
                assertEquals(1, failures.size)
            }
    }

    @Test
    fun `the runtime is closed with the context`() {
        val stopped = CopyOnWriteArrayList<String>()
        contexts.run { context ->
            val runtime = context.getBean(EffectRuntime::class.java)
            runtime.runSync(
                effect<Unit, Nothing> {
                    val started = Deferred.make<Unit, Nothing>().bind()
                    started.succeed(Unit).andThen(Effect.never).onInterrupt(Effect.sync { stopped += "stock refresher" }).forkDaemon().bind()
                    started.await().bind()
                },
            )

            context.close()

            assertEquals(listOf("stock refresher"), stopped)
        }
    }

    @Test
    fun `the MDC reaches forked fibers`() {
        contexts.run { context ->
            val runtime = context.getBean(EffectRuntime::class.java)
            val inFork = Effect.sync { MDC.get("order") }.fork().flatMap { it.join() }

            val seen = MDC.putCloseable("order", "o-7").use { runtime.runSync(inFork) }

            assertEquals(Success("o-7"), seen)
        }
    }

    @Test
    fun `a propagator for each library on the classpath`() {
        contexts.run { context ->
            val propagators = context.getBeansOfType(FiberContextPropagator::class.java)

            assertIs<MdcFiberContextPropagator>(propagators.getValue("mdcFiberContextPropagator"))
            assertIs<SecurityContextFiberContextPropagator>(propagators.getValue("securityContextFiberContextPropagator"))
            assertIs<MicrometerFiberContextPropagator>(propagators.getValue("micrometerFiberContextPropagator"))
            assertEquals(3, propagators.size)
        }
    }

    @Test
    fun `the security context reaches forked fibers`() {
        contexts.run { context ->
            val runtime = context.getBean(EffectRuntime::class.java)
            val whoInFork = Effect.sync { SecurityContextHolder.getContext().authentication?.name.orEmpty() }.fork().flatMap { it.join() }

            SecurityContextHolder.getContext().authentication = TestingAuthenticationToken("ada", "secret")
            val seen = runtime.runSync(whoInFork)
            SecurityContextHolder.clearContext()

            assertEquals(Success("ada"), seen)
        }
    }

    @Test
    fun `micrometer thread locals reach forked fibers`() {
        val region = ThreadLocal<String>()
        ContextRegistry.getInstance().registerThreadLocalAccessor("region", region)

        contexts.run { context ->
            val runtime = context.getBean(EffectRuntime::class.java)
            val regionInFork = Effect.sync { region.get().orEmpty() }.fork().flatMap { it.join() }

            region.set("eu-west")
            val seen = runtime.runSync(regionInFork)
            region.remove()

            assertEquals(Success("eu-west"), seen)
        }
        ContextRegistry.getInstance().removeThreadLocalAccessor("region")
    }

    @Test
    fun `a transaction commits on success and rolls back on a typed failure`() {
        val dataSource = h2()
        val jdbc = JdbcTemplate(dataSource).also { it.execute("create table notes (id varchar(64) primary key)") }
        val transactions = EffectTransactions(DataSourceTransactionManager(dataSource))
        val runtime = EffectRuntime.create()
        fun write(id: String): Effect<Int, Nothing> = Effect.sync { jdbc.update("insert into notes values (?)", id) }

        runtime.runSync(transactions.transactional(write("kept")))
        runtime.runSync(write("lost").andThen(Effect.fail(Refused)).transactional(transactions))

        assertEquals(listOf("kept"), jdbc.queryForList("select id from notes", String::class.java))
    }

    @Test
    fun `a transaction definition sets how the transaction behaves`() {
        val dataSource = h2()
        val jdbc = JdbcTemplate(dataSource).also { it.execute("create table notes (id varchar(64) primary key)") }
        val transactions = EffectTransactions(DataSourceTransactionManager(dataSource))
        val runtime = EffectRuntime.create()
        val readOnly = DefaultTransactionDefinition().apply { isReadOnly = true }
        val count: Effect<Int, Nothing> = Effect.sync { jdbc.queryForObject("select count(*) from notes", Int::class.java) ?: 0 }

        val direct = runtime.runSync(transactions.transactional(count, readOnly))
        val extension = runtime.runSync(count.transactional(transactions, readOnly))

        assertEquals(listOf<Any>(Success(0), Success(0)), listOf<Any>(direct, extension))
    }

    @Test
    fun `the transactions bean follows the transaction manager`() {
        val dataSource = h2()

        contexts.run { context -> assertTrue(context.getBeanNamesForType(EffectTransactions::class.java).isEmpty()) }
        contexts.withBean(PlatformTransactionManager::class.java, Supplier { DataSourceTransactionManager(dataSource) }).run { context ->
            assertTrue(context.containsBean("effectTransactions"))
            assertTrue(context.getBeanNamesForType(EffectAutoConfiguration.Transactions::class.java).isNotEmpty())
        }
    }

    @Test
    fun `a propagator of your own`() {
        contexts
            .withBean(TenantPropagator::class.java)
            .run { context ->
                val runtime = context.getBean(EffectRuntime::class.java)
                currentTenant.set("shop-uk")

                val seen = runtime.runSync(Effect.sync { currentTenant.get() }.fork().flatMap { it.join() })

                currentTenant.remove()
                assertEquals(Success("shop-uk"), seen)
            }
    }

    @Test
    fun `propagation without spring`() {
        val executor = ContextPropagatingFiberExecutor(FiberExecutor.virtualThreads(), listOf(MdcFiberContextPropagator(), TenantPropagator()))
        val runtime = TestRuntime.create(executor = executor)
        currentTenant.set("shop-uk")

        val seen = runtime.runSync(Effect.sync { currentTenant.get() }.fork().flatMap { it.join() })

        currentTenant.remove()
        assertEquals(Success("shop-uk"), seen)
    }

    @Test
    fun `runSync in a controller`() {
        val stock = Stock { sku -> if (sku == "kettle") Effect.success(12) else Effect.fail(UnknownSku(sku)) }
        contexts
            .withBean(Stock::class.java, { stock })
            .withBean(StockController::class.java)
            .run { context ->
                val controller = context.getBean(StockController::class.java)

                assertEquals(ResponseEntity.ok("12 in stock"), controller.show("kettle"))
                assertEquals(HttpStatus.NOT_FOUND, controller.show("teapot").statusCode)
            }
    }
}
