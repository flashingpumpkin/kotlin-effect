package io.effectivelabs.effect

import dev.forkhandles.result4k.Success
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

class SuccessPathTest {
    private val succeeding: Effect<String, String> = Effect.success("value")

    @Test
    fun `catchIf passes a success through without calling its predicate or handler`() = withRuntime { runtime ->
        val calls = AtomicInteger()
        val program = succeeding.catchIf({ calls.incrementAndGet(); true }) { Effect.success("recovered") }
        assertEquals(Success("value"), runtime.runSync(program))
        assertEquals(0, calls.get())
    }

    @Test
    fun `catchCause passes a success through without calling its handler`() = withRuntime { runtime ->
        val calls = AtomicInteger()
        val program = succeeding.catchCause { calls.incrementAndGet(); Effect.success("recovered") }
        assertEquals(Success("value"), runtime.runSync(program))
        assertEquals(0, calls.get())
    }

    @Test
    fun `catchDefect passes a success through without calling its handler`() = withRuntime { runtime ->
        val calls = AtomicInteger()
        val program = succeeding.catchDefect { calls.incrementAndGet(); Effect.success("recovered") }
        assertEquals(Success("value"), runtime.runSync(program))
        assertEquals(0, calls.get())
    }

    @Test
    fun `tapDefect passes a success through without calling its function`() = withRuntime { runtime ->
        val calls = AtomicInteger()
        val program = succeeding.tapDefect { calls.incrementAndGet(); Effect.unit }
        assertEquals(Success("value"), runtime.runSync(program))
        assertEquals(0, calls.get())
    }
}
