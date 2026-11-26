package io.effectivelabs.effect

import dev.forkhandles.result4k.Success
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RefTest {
    private val runtime = EffectRuntime.create()

    private fun <A> valueOf(result: dev.forkhandles.result4k.Result<A, Nothing>): A = assertIs<Success<A>>(result).value

    @Test
    fun `make and get read the initial value`() {
        assertEquals(Success(5), runtime.runSync(Ref.make(5).flatMap { it.get() }))
    }

    @Test
    fun `set replaces the value`() {
        val program = Ref.make(1).flatMap { ref -> ref.set(2).andThen(ref.get()) }
        assertEquals(Success(2), runtime.runSync(program))
    }

    @Test
    fun `getAndSet returns the old value and stores the new one`() {
        val program = Ref.make("old").flatMap { ref -> ref.getAndSet("new").zip(ref.get()) }
        assertEquals(Success("old" to "new"), runtime.runSync(program))
    }

    @Test
    fun `update applies the function`() {
        val program = Ref.make(10).flatMap { ref -> ref.update { it * 2 }.andThen(ref.get()) }
        assertEquals(Success(20), runtime.runSync(program))
    }

    @Test
    fun `updateAndGet returns the new value`() {
        val program = Ref.make(10).flatMap { ref -> ref.updateAndGet { it + 1 }.zip(ref.get()) }
        assertEquals(Success(11 to 11), runtime.runSync(program))
    }

    @Test
    fun `getAndUpdate returns the old value`() {
        val program = Ref.make(10).flatMap { ref -> ref.getAndUpdate { it + 1 }.zip(ref.get()) }
        assertEquals(Success(10 to 11), runtime.runSync(program))
    }

    @Test
    fun `modify returns the computed result and stores the new value`() {
        val program = Ref.make(listOf(1, 2, 3)).flatMap { ref ->
            ref.modify { items -> items.first() to items.drop(1) }.zip(ref.get())
        }
        assertEquals(Success(1 to listOf(2, 3)), runtime.runSync(program))
    }

    @Test
    fun `a Ref update does not happen until the effect runs`() {
        val ref = valueOf(runtime.runSync(Ref.make(0)))
        val increment = ref.update { it + 1 }
        assertEquals(Success(0), runtime.runSync(ref.get()))
        runtime.runSync(increment)
        runtime.runSync(increment)
        assertEquals(Success(2), runtime.runSync(ref.get()))
    }

    @Test
    fun `a throw inside update is a defect and leaves the value unchanged`() {
        val boom = IllegalStateException("bug")
        val ref = valueOf(runtime.runSync(Ref.make(3)))
        val exit = runtime.runExit(ref.update { throw boom })
        assertEquals(Exit.die(boom), exit)
        assertEquals(Success(3), runtime.runSync(ref.get()))
    }

    @Test
    fun `update is atomic under contention from many threads`() {
        val ref = valueOf(runtime.runSync(Ref.make(0)))
        val threads = 8
        val perThread = 5_000
        val start = CountDownLatch(1)
        val workers = (1..threads).map { _ ->
            Thread.ofPlatform().start {
                start.await()
                repeat(perThread) { _ -> runtime.runSync(ref.update { value -> value + 1 }) }
            }
        }
        start.countDown()
        workers.forEach { it.join() }
        assertEquals(Success(threads * perThread), runtime.runSync(ref.get()))
    }

    @Test
    fun `modify is atomic under contention from many threads`() {
        val ref = valueOf(runtime.runSync(Ref.make(0)))
        val threads = 8
        val perThread = 5_000
        val handedOut = ConcurrentLinkedQueue<Int>()
        val start = CountDownLatch(1)
        val workers = (1..threads).map { _ ->
            Thread.ofPlatform().start {
                start.await()
                repeat(perThread) { _ -> handedOut.add(valueOf(runtime.runSync(ref.modify { current -> current to current + 1 }))) }
            }
        }
        start.countDown()
        workers.forEach { it.join() }
        assertEquals((0 until threads * perThread).toList(), handedOut.sorted())
        assertEquals(Success(threads * perThread), runtime.runSync(ref.get()))
    }

    @Test
    fun `getAndUpdate and updateAndGet are atomic under contention`() {
        val ref = valueOf(runtime.runSync(Ref.make(0)))
        val seen = ConcurrentLinkedQueue<Int>()
        val start = CountDownLatch(1)
        val workers = (1..4).map { index ->
            Thread.ofPlatform().start {
                start.await()
                repeat(2_500) { _ ->
                    val effect = if (index % 2 == 0) ref.getAndUpdate { value -> value + 1 }.map { old -> old + 1 } else ref.updateAndGet { value -> value + 1 }
                    seen.add(valueOf(runtime.runSync(effect)))
                }
            }
        }
        start.countDown()
        workers.forEach { it.join() }
        assertEquals((1..10_000).toList(), seen.sorted())
    }
}
