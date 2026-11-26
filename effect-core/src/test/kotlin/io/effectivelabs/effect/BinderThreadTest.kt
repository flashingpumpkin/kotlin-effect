package io.effectivelabs.effect

import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertTrue

class BinderThreadTest {
    @Test
    fun `a binder used from another fiber dies with a clear error`() {
        val runtime = EffectRuntime.create()
        val exit = runtime.runExit(
            effect<Exit<Int, Nothing>, String> {
                val binder = contextOf<Binder<String>>()
                val onAnotherFiber = Effect.sync { binder.bind(Effect.success(1)) }.fork().bind()
                onAnotherFiber.await().bind()
            },
        )
        val onTheOtherFiber = assertIs<Exit.Success<Exit<Int, Nothing>>>(exit).value
        val defect = assertIs<Exit.Failure<Nothing>>(onTheOtherFiber).cause.defects.single()
        assertIs<IllegalStateException>(defect)
        assertTrue(defect.message.orEmpty().contains("different fiber"), "unexpected message: ${defect.message}")
    }
}
