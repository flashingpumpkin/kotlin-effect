package io.effectivelabs.effect

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

internal fun <A, E> EffectRuntime.exitWithin(fiber: Fiber<A, E>, seconds: Long = 10): Exit<A, E>? {
    val outcome = CompletableFuture<Exit<A, E>>()
    Thread.ofVirtual().start { outcome.complete(runValue(fiber.await())) }
    return try {
        outcome.get(seconds, TimeUnit.SECONDS)
    } catch (timedOut: TimeoutException) {
        null
    }
}

internal fun overflowTheStack(depth: Int): Int = if (depth == Int.MIN_VALUE) 0 else overflowTheStack(depth - 1) + 1
