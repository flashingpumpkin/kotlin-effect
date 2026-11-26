@file:OptIn(InternalEffectApi::class)

package io.effectivelabs.effect

import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals

class BlockingObserverOrderTest {
    @Test
    fun `an observer learns a fiber is blocked before it is suspended, and resumed before it is unblocked`() {
        val events = CopyOnWriteArrayList<String>()
        val observer = object : FiberObserver {
            override fun onStart(fiber: FiberId, origin: FiberOrigin) {}

            override fun onSuspend(fiber: FiberId) {
                events.add("suspend")
            }

            override fun onResume(fiber: FiberId) {
                events.add("resume")
            }

            override fun onEnd(fiber: FiberId, origin: FiberOrigin) {}

            override fun onBlocked(fiber: FiberId, thread: Thread) {
                events.add("blocked")
            }

            override fun onUnblocked(fiber: FiberId) {
                events.add("unblocked")
            }
        }
        val runtime = EffectRuntime.create(Clock.system(), Random.system(), FiberExecutor.virtualThreads(), observer)
        runtime.runExit(Semaphore.make(1).flatMap { it.take(1) })
        assertEquals(listOf("blocked", "suspend", "resume", "unblocked"), events.toList())
    }
}
