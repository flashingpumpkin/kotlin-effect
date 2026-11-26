package io.effectivelabs.effect.test

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Concurrency
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.durable.DeadMessage
import io.effectivelabs.effect.durable.QueueMessage
import io.effectivelabs.effect.durable.QueueStore
import io.effectivelabs.effect.flatMap
import io.effectivelabs.effect.forEach
import java.time.Instant

/**
 * The rules every [QueueStore] must keep, as checks that run against an implementation. Call [verify] from a test of
 * your store. It needs no test framework and throws an [AssertionError] that names the rule that was broken.
 */
public object QueueStoreContract {
    private val start: Instant = Instant.parse("2026-01-01T00:00:00Z")

    private fun after(seconds: Long): Instant = start.plusSeconds(seconds)

    private class Session(private val runtime: EffectRuntime, val store: QueueStore, private val rule: String) {
        fun <A> run(effect: Effect<A, Nothing>): A = when (val result = runtime.runSync(effect)) {
            is Success -> result.value
            is Failure -> throw AssertionError("unreachable")
        }

        fun expect(expected: Any?, actual: Any?, what: String) {
            if (expected != actual) throw AssertionError("QueueStore rule broken: $rule. $what: expected <$expected> but was <$actual>")
        }

        fun add(queue: String, id: String, availableAt: Instant = start, payload: String = "payload of $id"): Boolean =
            run(store.enqueue(queue, id, payload, availableAt))

        fun claim(queue: String, now: Instant, leaseSeconds: Long = 30, limit: Int = 10): List<QueueMessage> =
            run(store.claim(queue, now, now.plusSeconds(leaseSeconds), limit))
    }

    private val rules: List<Pair<String, Session.() -> Unit>> = listOf(
        "a message is added once per id" to {
            expect(true, add("q", "a"), "first enqueue")
            expect(false, add("q", "a"), "second enqueue of the same id")
            expect(1, run(store.size("q")), "size")
        },
        "a message is not claimable before it is available" to {
            add("q", "a", availableAt = after(60))
            expect(emptyList<QueueMessage>(), claim("q", after(59)), "claim one second early")
            expect(listOf(QueueMessage("a", "payload of a", 1)), claim("q", after(60)), "claim when available")
        },
        "a claimed message is leased and counts its attempts" to {
            add("q", "a")
            expect(listOf(QueueMessage("a", "payload of a", 1)), claim("q", start, leaseSeconds = 30), "first claim")
            expect(emptyList<QueueMessage>(), claim("q", after(29)), "claim inside the lease")
            expect(listOf(QueueMessage("a", "payload of a", 2)), claim("q", after(30)), "claim when the lease has run out")
        },
        "claims come in order of availability, then arrival, up to the limit" to {
            add("q", "late", availableAt = after(10))
            add("q", "first")
            add("q", "second")
            expect(listOf("first", "second"), claim("q", after(20), limit = 2).map { it.id }, "first two")
            expect(listOf("late"), claim("q", after(20), limit = 2).map { it.id }, "the rest")
        },
        "complete removes the message, and only for the current attempt" to {
            add("q", "a")
            claim("q", start)
            claim("q", after(30))
            run(store.complete("q", "a", 1))
            expect(1, run(store.size("q")), "size after completing a stale attempt")
            run(store.complete("q", "a", 2))
            expect(0, run(store.size("q")), "size after completing the current attempt")
            expect(emptyList<QueueMessage>(), claim("q", after(120)), "claim after completion")
        },
        "release ends the lease and delays the message, and only for the current attempt" to {
            add("q", "a")
            claim("q", start)
            run(store.release("q", "a", 7, after(5), "stale"))
            expect(emptyList<QueueMessage>(), claim("q", after(6)), "claim after a stale release")
            run(store.release("q", "a", 1, after(10), "failed"))
            expect(emptyList<QueueMessage>(), claim("q", after(9)), "claim before the release time")
            expect(listOf(QueueMessage("a", "payload of a", 2)), claim("q", after(10)), "claim at the release time")
        },
        "bury moves the message to the dead messages and keeps its id taken" to {
            add("q", "a")
            claim("q", start)
            run(store.bury("q", "a", 1, "gave up"))
            expect(0, run(store.size("q")), "size")
            expect(listOf(DeadMessage("a", "payload of a", 1, "gave up")), run(store.dead("q")), "dead messages")
            expect(false, add("q", "a"), "enqueue of a buried id")
            expect(emptyList<QueueMessage>(), claim("q", after(120)), "claim after burial")
        },
        "queues do not see each other's messages" to {
            add("q1", "a")
            add("q2", "a")
            expect(listOf("a"), claim("q1", start).map { it.id }, "claim from the first queue")
            expect(1, run(store.size("q2")), "size of the second queue")
            run(store.complete("q1", "a", 1))
            expect(listOf("a"), claim("q2", start).map { it.id }, "claim from the second queue")
        },
        "a payload comes back as it went in" to {
            val payload = "{\"note\":\"naïve café ☕ 日本語\",\"body\":\"" + "x".repeat(20_000) + "\"}"
            add("q", "a", payload = payload)
            expect(payload, claim("q", start).single().payload, "payload")
        },
        "no message is given to two callers at once" to {
            (1..60).forEach { add("q", "m$it") }
            val claimed = run(Effect.forEach((1..12).toList(), Concurrency.Unbounded) { drain(store, emptyList()) }).flatten()
            expect(60, claimed.size, "messages claimed in total by twelve callers that claim until nothing is left")
            expect(60, claimed.map { it.id }.toSet().size, "distinct messages claimed")
        },
    )

    private fun drain(store: QueueStore, sofar: List<QueueMessage>): Effect<List<QueueMessage>, Nothing> =
        store.claim("q", start, after(300), 10).flatMap { batch -> if (batch.isEmpty()) Effect.success(sofar) else drain(store, sofar + batch) }

    /** Runs every rule against a fresh store from [newStore], on [runtime]. */
    public fun verify(runtime: EffectRuntime, newStore: () -> QueueStore) {
        rules.forEach { (rule, check) -> Session(runtime, newStore(), rule).check() }
    }
}
