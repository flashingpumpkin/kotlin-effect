package io.effectivelabs.effect.test

import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.Interceptor
import io.effectivelabs.effect.named
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

class TestRuntimeInterceptorTest {
    @Test
    fun `an interceptor on the test runtime measures virtual time`() {
        val timings = CopyOnWriteArrayList<Pair<String, Duration>>()
        val runtime = TestRuntime.create(interceptors = listOf(Interceptor.observing { operation, elapsed, _ -> timings += operation.name to elapsed }))

        val result = runtime.runSync(Effect.sleep(2.hours).named("nightly"))

        assertEquals(Success(Unit), result)
        assertEquals(listOf("nightly" to 2.hours), timings)
    }
}
