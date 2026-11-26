package io.effectivelabs.effect

import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

class ScopeCloseTest {
    @Test
    fun `closing a scope a second time runs no finalizer again`() = withRuntime { runtime ->
        val runs = AtomicInteger()
        runtime.runValue(
            effect {
                val scope = ResourceScope.make().bind()
                scope.addFinalizer { Effect.sync { runs.incrementAndGet() } }.bind()
                scope.close(Exit.success(Unit)).bind()
                scope.close(Exit.success(Unit)).bind()
            },
        )
        assertEquals(1, runs.get())
    }
}
