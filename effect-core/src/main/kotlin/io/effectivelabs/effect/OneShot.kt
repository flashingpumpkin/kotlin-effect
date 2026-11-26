@file:Suppress("UNCHECKED_CAST")

package io.effectivelabs.effect

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference

internal class OneShot<T : Any> {
    private object Unset

    private val value = AtomicReference<Any>(Unset)
    private val waiters = ConcurrentHashMap.newKeySet<(T) -> Unit>()

    val isDone: Boolean get() = value.get() !== Unset

    fun peek(): List<T> = value.get().let { current -> if (current === Unset) emptyList() else listOf(current as T) }

    fun complete(result: T): Boolean {
        if (!value.compareAndSet(Unset, result)) return false
        waiters.forEach { waiter -> if (waiters.remove(waiter)) waiter(result) }
        return true
    }

    fun <A, E> await(toOutcome: (T) -> Effect<A, E>): Effect<A, E> = Async { resume ->
        val waiter: (T) -> Unit = { resume(toOutcome(it)) }
        waiters.add(waiter)
        peek().forEach { if (waiters.remove(waiter)) waiter(it) }
        Sync { waiters.remove(waiter) }
    }

    fun join(): T {
        val completed = CountDownLatch(1)
        val waiter: (T) -> Unit = { completed.countDown() }
        waiters.add(waiter)
        if (isDone) waiters.remove(waiter) else completed.await()
        return peek().first()
    }
}
