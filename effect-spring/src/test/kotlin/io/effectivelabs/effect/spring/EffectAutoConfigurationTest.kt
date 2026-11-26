package io.effectivelabs.effect.spring

import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Clock
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.FiberExecutor
import io.effectivelabs.effect.Interceptor
import io.effectivelabs.effect.named
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.onInterrupt
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.PlatformTransactionManager
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration

class InterceptorLog(val recording: (String) -> Interceptor)

@Configuration(proxyBeanMethods = false)
class OrderedInterceptors {
    @Bean
    @Order(2)
    fun second(log: InterceptorLog): Interceptor = log.recording("second")

    @Bean
    @Order(1)
    fun first(log: InterceptorLog): Interceptor = log.recording("first")
}

class EffectAutoConfigurationTest {
    private val contexts = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(EffectAutoConfiguration::class.java))

    @Test
    fun `provides a runtime by default`() {
        contexts.run { context ->
            val runtime = context.getBean(EffectRuntime::class.java)
            assertEquals(Success(3), runtime.runSync(Effect.success(1).map { it + 2 }))
        }
    }

    @Test
    fun `an application-defined runtime wins`() {
        EffectRuntime.create().use { applicationRuntime ->
            contexts
                .withBean(EffectRuntime::class.java, Supplier { applicationRuntime })
                .run { context -> assertSame(applicationRuntime, context.getBean(EffectRuntime::class.java)) }
        }
    }

    @Test
    fun `forked fibers run on the application-defined fiber executor`() {
        val executor = NamingFiberExecutor("application-fiber-")
        contexts
            .withBean(FiberExecutor::class.java, Supplier { executor })
            .run { context ->
                val runtime = context.getBean(EffectRuntime::class.java)
                val threadName = runtime.runSync(Effect.sync { Thread.currentThread().name }.fork().flatMap { it.join() })
                assertEquals(Success("application-fiber-1"), threadName)
                assertEquals(1, executor.started.get())
            }
    }

    @Test
    fun `the runtime reads time from the application-defined clock`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        contexts
            .withBean(Clock::class.java, Supplier { FixedClock(now) })
            .run { context -> assertEquals(Success(now), context.getBean(EffectRuntime::class.java).runSync(Effect.now())) }
    }

    @Test
    fun `named effects are wrapped by the application's interceptors in bean order`() {
        val log = CopyOnWriteArrayList<String>()
        fun recording(label: String) = Interceptor.around { operation ->
            log += "$label enter ${operation.name}"
            { _ -> log += "$label leave ${operation.name}" }
        }
        contexts
            .withUserConfiguration(OrderedInterceptors::class.java)
            .withBean("recorder", InterceptorLog::class.java, Supplier { InterceptorLog(::recording) })
            .run { context ->
                val runtime = context.getBean(EffectRuntime::class.java)
                assertEquals(Success(1), runtime.runSync(Effect.success(1).named("checkout")))
                assertEquals(listOf("first enter checkout", "second enter checkout", "second leave checkout", "first leave checkout"), log)
            }
    }

    @Test
    fun `closing the context interrupts daemon fibers`() {
        val started = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        contexts.run { context ->
            val runtime = context.getBean(EffectRuntime::class.java)
            val daemon = Effect.sync { started.countDown() }
                .andThen(Effect.never)
                .onInterrupt(Effect.sync { interrupted.countDown() })
            runtime.runSync(daemon.forkDaemon())
            started.await()
            context.close()
            assertEquals(0, interrupted.count)
        }
    }

    @Test
    fun `provides transactions when the application has a transaction manager`() {
        contexts
            .withBean(PlatformTransactionManager::class.java, Supplier { RecordingTransactionManager() })
            .run { context -> assertEquals(1, context.getBeansOfType(EffectTransactions::class.java).size) }
    }

    @Test
    fun `provides no transactions without a transaction manager`() {
        contexts.run { context -> assertEquals(0, context.getBeansOfType(EffectTransactions::class.java).size) }
    }

    @Test
    fun `provides transactions for the transaction manager Spring Boot configures for a data source`() {
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    EffectAutoConfiguration::class.java,
                    DataSourceAutoConfiguration::class.java,
                    DataSourceTransactionManagerAutoConfiguration::class.java,
                ),
            )
            .run { context ->
                assertEquals(1, context.getBeansOfType(PlatformTransactionManager::class.java).size)
                assertEquals(1, context.getBeansOfType(EffectTransactions::class.java).size)
            }
    }

    @Test
    fun `registers a propagator for each context library on the classpath`() {
        contexts.run { context ->
            assertEquals(1, context.getBeansOfType(MdcFiberContextPropagator::class.java).size)
            assertEquals(1, context.getBeansOfType(MicrometerFiberContextPropagator::class.java).size)
            assertEquals(1, context.getBeansOfType(SecurityContextFiberContextPropagator::class.java).size)
        }
    }

    @Test
    fun `provides a working runtime when Spring's transaction and JDBC support are absent`() {
        contexts
            .withClassLoader(FilteredClassLoader("org.springframework.transaction", "org.springframework.jdbc", "org.springframework.boot.jdbc"))
            .run { context ->
                val runtime = context.getBean(EffectRuntime::class.java)
                assertEquals(Success(3), runtime.runSync(Effect.success(1).fork().flatMap { it.join() }.map { it + 2 }))
                assertEquals(0, context.getBeansOfType(EffectTransactions::class.java).size)
            }
    }

    @Test
    fun `registers no security propagator when Spring Security is absent`() {
        contexts
            .withClassLoader(FilteredClassLoader(SecurityContextHolder::class.java))
            .run { context ->
                assertEquals(0, context.getBeansOfType(SecurityContextFiberContextPropagator::class.java).size)
                assertTrue(context.getBeansOfType(FiberContextPropagator::class.java).isNotEmpty())
            }
    }
}

private class NamingFiberExecutor(private val prefix: String) : FiberExecutor {
    val started = AtomicInteger()

    override fun start(fiber: Runnable) {
        Thread.ofVirtual().name(prefix + started.incrementAndGet()).start(fiber)
    }
}

private class FixedClock(private val now: Instant) : Clock {
    override fun instant(): Instant = now

    override fun nanoTime(): Long = TimeUnit.SECONDS.toNanos(now.epochSecond)

    override fun sleep(duration: Duration): Effect<Unit, Nothing> = Effect.unit
}
