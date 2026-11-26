package io.effectivelabs.effect.test

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.CacheLookup
import io.effectivelabs.effect.CacheStore
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * The rules every [CacheStore] must keep, as checks that run against an implementation. Call [verify] from a test of
 * your store. It needs no test framework and throws an [AssertionError] that names the rule that was broken.
 */
public object CacheStoreContract {
    private class Session(private val runtime: EffectRuntime, val store: CacheStore<String, String>, val pass: (Duration) -> Unit, private val rule: String) {
        fun <A> run(effect: Effect<A, Nothing>): A = when (val result = runtime.runSync(effect)) {
            is Success -> result.value
            is Failure -> throw AssertionError("unreachable")
        }

        fun expect(expected: Any?, actual: Any?, what: String) {
            if (expected != actual) throw AssertionError("CacheStore rule broken: $rule. $what: expected <$expected> but was <$actual>")
        }

        fun put(key: String, value: String, timeToLive: Duration = Duration.INFINITE) = run(store.put(key, value, timeToLive))

        fun get(key: String): CacheLookup<String> = run(store.get(key))
    }

    private val rules: List<Pair<String, Session.() -> Unit>> = listOf(
        "a key that was never stored is a miss" to {
            expect(CacheLookup.Miss, get("USD"), "get")
            expect(0, run(store.size()), "size of an empty store")
        },
        "a stored value is returned until it is replaced" to {
            put("USD", "1.25")
            expect(CacheLookup.Hit("1.25"), get("USD"), "get after put")
            put("USD", "1.30")
            expect(CacheLookup.Hit("1.30"), get("USD"), "get after a second put")
            expect(1, run(store.size()), "size")
        },
        "a value is gone once its time to live has passed" to {
            put("USD", "1.25", timeToLive = 400.milliseconds)
            pass(150.milliseconds)
            expect(CacheLookup.Hit("1.25"), get("USD"), "get before the time to live has passed")
            pass(400.milliseconds)
            expect(CacheLookup.Miss, get("USD"), "get after the time to live has passed")
        },
        "a value put again starts its time to live afresh" to {
            put("USD", "1.25", timeToLive = 400.milliseconds)
            pass(250.milliseconds)
            put("USD", "1.30", timeToLive = 400.milliseconds)
            pass(250.milliseconds)
            expect(CacheLookup.Hit("1.30"), get("USD"), "get within the second time to live")
        },
        "an infinite time to live does not run out" to {
            put("USD", "1.25")
            pass(600.milliseconds)
            expect(CacheLookup.Hit("1.25"), get("USD"), "get")
        },
        "remove forgets one key" to {
            put("USD", "1.25")
            put("EUR", "1.10")
            run(store.remove("USD"))
            run(store.remove("never stored"))
            expect(CacheLookup.Miss, get("USD"), "get of the removed key")
            expect(CacheLookup.Hit("1.10"), get("EUR"), "get of the other key")
        },
        "clear forgets every key" to {
            listOf("USD", "EUR", "GBP").forEach { put(it, "rate of $it") }
            expect(3, run(store.size()), "size before clear")
            run(store.clear())
            expect(0, run(store.size()), "size after clear")
            expect(CacheLookup.Miss, get("EUR"), "get after clear")
        },
        "keys that look alike are different keys" to {
            listOf("a", "a:b", "a b", "a*", "A").forEach { put(it, "value of $it") }
            listOf("a", "a:b", "a b", "a*", "A").forEach { expect(CacheLookup.Hit("value of $it"), get(it), "get of '$it'") }
            expect(5, run(store.size()), "size")
        },
        "a value comes back as it went in" to {
            val value = "{\"note\":\"naïve café ☕ 日本語\",\"body\":\"" + "x".repeat(20_000) + "\"}"
            put("large", value)
            put("empty", "")
            expect(CacheLookup.Hit(value), get("large"), "a large value")
            expect(CacheLookup.Hit(""), get("empty"), "an empty value")
        },
    )

    /**
     * Runs every rule against a fresh store from [newStore], on [runtime]. [pass] must let the given time go by as
     * the store measures it: move a virtual clock for a store that reads the runtime's clock, or wait for a store
     * that keeps time on a server. The rules ask for a little under two seconds in all.
     */
    public fun verify(runtime: EffectRuntime, pass: (Duration) -> Unit, newStore: () -> CacheStore<String, String>) {
        rules.forEach { (rule, check) -> Session(runtime, newStore(), pass, rule).check() }
    }
}
