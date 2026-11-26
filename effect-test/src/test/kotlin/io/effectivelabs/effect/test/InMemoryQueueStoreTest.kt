package io.effectivelabs.effect.test

import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.durable.InMemoryQueueStore
import io.effectivelabs.effect.durable.QueueMessage
import io.effectivelabs.effect.durable.QueueStore
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class InMemoryQueueStoreTest {
    @Test
    fun `the in-memory store keeps the contract`() {
        EffectRuntime.create().use { runtime -> QueueStoreContract.verify(runtime) { InMemoryQueueStore() } }
    }

    @Test
    fun `the contract catches a store that ignores leases`() {
        val leaseless = { object : QueueStore by InMemoryQueueStore() {
            private val inner = InMemoryQueueStore()
            override fun enqueue(queue: String, id: String, payload: String, availableAt: Instant) = inner.enqueue(queue, id, payload, availableAt)
            override fun size(queue: String) = inner.size(queue)
            override fun claim(queue: String, now: Instant, leaseUntil: Instant, limit: Int): Effect<List<QueueMessage>, Nothing> =
                inner.claim(queue, now, now, limit)
        } }

        val broken = assertFailsWith<AssertionError> { EffectRuntime.create().use { runtime -> QueueStoreContract.verify(runtime, leaseless) } }

        assertTrue(broken.message.orEmpty().contains("a claimed message is leased"), broken.message)
    }
}
