package io.effectivelabs.effect.test

import io.effectivelabs.effect.CacheLookup
import io.effectivelabs.effect.CacheStore
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.InMemoryCacheStore
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration

class InMemoryCacheStoreTest {
    @Test
    fun `the in-memory store keeps the contract`() {
        val runtime = TestRuntime.create()

        CacheStoreContract.verify(runtime, pass = { runtime.clock.adjust(it) }) { InMemoryCacheStore(capacity = 100) }
    }

    @Test
    fun `the contract catches a store that never expires a value`() {
        val runtime = TestRuntime.create()
        val forgetful = {
            val inner = InMemoryCacheStore<String, String>(capacity = 100)
            object : CacheStore<String, String> by inner {
                override fun put(key: String, value: String, timeToLive: Duration): Effect<Unit, Nothing> = inner.put(key, value, Duration.INFINITE)
                override fun get(key: String): Effect<CacheLookup<String>, Nothing> = inner.get(key)
            }
        }

        val broken = assertFailsWith<AssertionError> { CacheStoreContract.verify(runtime, pass = { runtime.clock.adjust(it) }, forgetful) }

        assertTrue(broken.message.orEmpty().contains("a value is gone once its time to live has passed"), broken.message)
    }
}
