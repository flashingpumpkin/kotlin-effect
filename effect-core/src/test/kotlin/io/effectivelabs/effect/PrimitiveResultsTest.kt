package io.effectivelabs.effect

import kotlin.test.Test
import kotlin.test.assertEquals

class PrimitiveResultsTest {
    @Test
    fun `complete succeeds with true when it wins and with false once the deferred is complete`() = withRuntime { runtime ->
        val outcomes = runtime.runValue(
            effect {
                val deferred = Deferred.make<Int, String>().bind()
                listOf(deferred.complete(Effect.success(1)).bind(), deferred.complete(Effect.success(2)).bind())
            },
        )
        assertEquals(listOf(true, false), outcomes)
    }
}
