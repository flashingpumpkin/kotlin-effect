package io.effectivelabs.effect.jedis

import io.effectivelabs.effect.CacheLookup
import io.effectivelabs.effect.CacheStore
import io.effectivelabs.effect.Effect
import redis.clients.jedis.UnifiedJedis
import redis.clients.jedis.params.ScanParams
import redis.clients.jedis.params.SetParams
import kotlin.time.Duration

internal class JedisCacheStore<K : Any, V>(
    private val client: GatedClient,
    private val name: String,
    private val encodeValue: (V) -> String,
    private val decodeValue: (String) -> V,
    private val encodeKey: (K) -> String,
) : CacheStore<K, V> {
    override fun get(key: K): Effect<CacheLookup<V>, Nothing> = client.call { jedis ->
        when (val stored = jedis.get(named(key))) {
            null -> CacheLookup.Miss
            else -> CacheLookup.Hit(decodeValue(stored))
        }
    }

    override fun put(key: K, value: V, timeToLive: Duration): Effect<Unit, Nothing> = client.call { jedis ->
        when {
            timeToLive.isInfinite() -> jedis.set(named(key), encodeValue(value))
            timeToLive.inWholeMilliseconds < 1 -> jedis.del(named(key))
            else -> jedis.set(named(key), encodeValue(value), SetParams().px(timeToLive.inWholeMilliseconds))
        }
    }.asUnit()

    override fun remove(key: K): Effect<Unit, Nothing> = client.call { jedis -> jedis.del(named(key)) }.asUnit()

    override fun clear(): Effect<Unit, Nothing> = client.call { jedis -> keys(jedis).chunked(500).forEach { jedis.del(*it.toTypedArray()) } }

    override fun size(): Effect<Int, Nothing> = client.call { jedis -> keys(jedis).size }

    private fun named(key: K): String = "$name:${encodeKey(key)}"

    private fun keys(jedis: UnifiedJedis): Set<String> {
        val pattern = name.replace(Regex("""[\\*?\[\]]""")) { "\\" + it.value } + ":*"
        val found = HashSet<String>()
        var cursor = ScanParams.SCAN_POINTER_START
        do {
            val page = jedis.scan(cursor, ScanParams().match(pattern).count(500))
            found.addAll(page.result)
            cursor = page.cursor
        } while (cursor != ScanParams.SCAN_POINTER_START)
        return found
    }
}
