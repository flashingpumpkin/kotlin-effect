package io.effectivelabs.effect.spring

import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.FiberExecutor
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.forEach
import io.micrometer.context.ContextRegistry
import io.micrometer.context.ContextSnapshotFactory
import org.junit.jupiter.api.AfterEach
import org.slf4j.MDC
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.security.authentication.TestingAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.function.Supplier
import kotlin.test.Test
import kotlin.test.assertEquals

class FiberContextPropagationTest {
    private val tenant = ThreadLocal<String>()
    private val registry = ContextRegistry().registerThreadLocalAccessor("tenant", tenant::get, tenant::set, tenant::remove)

    @AfterEach
    fun clearCallingThread() {
        MDC.clear()
        SecurityContextHolder.clearContext()
        tenant.remove()
    }

    @Test
    fun `MDC set on the calling thread is visible in a forked fiber`() {
        MDC.put("request", "request-1")
        Executors.newCachedThreadPool().use { pool ->
            withRuntime(pool) { runtime ->
                assertEquals(Success("request-1"), runtime.runSync(forkAndJoin(Effect.sync { mdcRequest() })))
            }
        }
    }

    @Test
    fun `MDC set on the calling thread is visible in every concurrent forEach branch`() {
        MDC.put("request", "request-1")
        Executors.newCachedThreadPool().use { pool ->
            withRuntime(pool) { runtime ->
                val seen = runtime.runSync(Effect.forEach(1..4, Concurrency.Unbounded) { Effect.sync { mdcRequest() } })
                assertEquals(Success(List(4) { "request-1" }), seen)
            }
        }
    }

    @Test
    fun `MDC does not leak into the next use of a pooled thread`() {
        MDC.put("request", "request-1")
        Executors.newSingleThreadExecutor().use { pool ->
            withRuntime(pool) { runtime ->
                runtime.runSync(forkAndJoin(Effect.sync { MDC.put("written-by-fiber", "yes") }))
                assertEquals(emptyMap(), pool.submit(Callable { MDC.getCopyOfContextMap().orEmpty() }).get())
            }
        }
    }

    @Test
    fun `the security context set on the calling thread is visible in a forked fiber`() {
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken("alice", "secret")
        Executors.newCachedThreadPool().use { pool ->
            withRuntime(pool) { runtime ->
                assertEquals(Success("alice"), runtime.runSync(forkAndJoin(Effect.sync { principal() })))
            }
        }
    }

    @Test
    fun `the security context is visible in every concurrent forEach branch`() {
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken("alice", "secret")
        Executors.newCachedThreadPool().use { pool ->
            withRuntime(pool) { runtime ->
                val seen = runtime.runSync(Effect.forEach(1..4, Concurrency.Unbounded) { Effect.sync { principal() } })
                assertEquals(Success(List(4) { "alice" }), seen)
            }
        }
    }

    @Test
    fun `the security context does not leak into the next use of a pooled thread`() {
        SecurityContextHolder.getContext().authentication = TestingAuthenticationToken("alice", "secret")
        Executors.newSingleThreadExecutor().use { pool ->
            withRuntime(pool) { runtime ->
                runtime.runSync(forkAndJoin(Effect.sync { principal() }))
                assertEquals("anonymous", pool.submit(Callable { principal() }).get())
            }
        }
    }

    @Test
    fun `thread-locals registered with context-propagation are visible in a forked fiber`() {
        tenant.set("tenant-1")
        Executors.newCachedThreadPool().use { pool ->
            withRuntime(pool) { runtime ->
                assertEquals(Success("tenant-1"), runtime.runSync(forkAndJoin(Effect.sync { tenant.get() })))
            }
        }
    }

    @Test
    fun `thread-locals registered with context-propagation do not leak into the next use of a pooled thread`() {
        tenant.set("tenant-1")
        Executors.newSingleThreadExecutor().use { pool ->
            withRuntime(pool) { runtime ->
                runtime.runSync(forkAndJoin(Effect.sync { tenant.get() }))
                assertEquals("none", pool.submit(Callable { tenant.get() ?: "none" }).get())
            }
        }
    }

    @Test
    fun `context reaches fibers forked by forked fibers`() {
        MDC.put("request", "request-1")
        Executors.newCachedThreadPool().use { pool ->
            withRuntime(pool) { runtime ->
                assertEquals(Success("request-1"), runtime.runSync(forkAndJoin(forkAndJoin(Effect.sync { mdcRequest() }))))
            }
        }
    }

    @Test
    fun `a forked fiber's own MDC changes do not reach the calling thread`() {
        MDC.put("request", "request-1")
        Executors.newCachedThreadPool().use { pool ->
            withRuntime(pool) { runtime ->
                runtime.runSync(forkAndJoin(Effect.sync { MDC.put("request", "changed") }.andThen(Effect.unit)))
                assertEquals("request-1", mdcRequest())
            }
        }
    }

    private fun withRuntime(pool: ExecutorService, use: (EffectRuntime) -> Unit) {
        ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(EffectAutoConfiguration::class.java))
            .withBean(FiberExecutor::class.java, Supplier { FiberExecutor.of(pool) })
            .withBean(ContextSnapshotFactory::class.java, Supplier { ContextSnapshotFactory.builder().contextRegistry(registry).build() })
            .run { context -> use(context.getBean(EffectRuntime::class.java)) }
    }

    private fun <A> forkAndJoin(effect: Effect<A, Nothing>): Effect<A, Nothing> = effect.fork().flatMap { it.join() }

    private fun mdcRequest(): String = MDC.get("request") ?: "none"

    private fun principal(): String = SecurityContextHolder.getContext().authentication?.name ?: "anonymous"
}
