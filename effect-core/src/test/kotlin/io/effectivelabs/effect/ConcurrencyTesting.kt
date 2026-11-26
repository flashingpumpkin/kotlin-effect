package io.effectivelabs.effect

import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ThreadFactory
import java.util.concurrent.TimeUnit
import kotlin.test.fail
import kotlin.time.Duration

private const val PATIENCE_SECONDS = 10L

internal fun withRuntime(block: (EffectRuntime) -> Unit) {
    EffectRuntime.create().use(block)
}

internal fun <A> EffectRuntime.runValue(effect: Effect<A, Nothing>): A = when (val exit = runExit(effect)) {
    is Exit.Success -> exit.value
    is Exit.Failure -> fail("expected a success but the effect failed with ${exit.cause.pretty()}")
}

internal fun <A, E> Exit<A, E>.cause(): Cause<E> = when (this) {
    is Exit.Success -> fail("expected a failure but got $this")
    is Exit.Failure -> cause
}

internal fun Exit<*, *>.isInterruption(): Boolean = this is Exit.Failure && cause.hasInterruptsOnly()

internal fun spin(iterations: Int) {
    repeat(iterations) { Thread.onSpinWait() }
}

internal class Checkpoint {
    private val latch = CountDownLatch(1)

    @Volatile
    private var reachedBy: Thread? = null

    fun reach(): Effect<Unit, Nothing> = Effect.sync {
        reachedBy = Thread.currentThread()
        latch.countDown()
    }

    fun awaitReached(): Effect<Unit, Nothing> = Effect.sync { awaitReachedNow() }

    fun awaitBlocked(): Effect<Unit, Nothing> = Effect.sync { awaitBlockedNow() }

    fun awaitReachedNow() {
        check(latch.await(PATIENCE_SECONDS, TimeUnit.SECONDS)) { "checkpoint was never reached" }
    }

    fun awaitBlockedNow() {
        awaitReachedNow()
        val thread = reachedBy!!
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(PATIENCE_SECONDS)
        while (thread.state != Thread.State.WAITING && thread.state != Thread.State.TIMED_WAITING) {
            check(System.nanoTime() < deadline) { "${thread.name} never blocked, state ${thread.state}" }
            Thread.onSpinWait()
        }
    }

    fun thread(): Thread = reachedBy!!

    fun isReached(): Boolean = latch.count == 0L
}

internal class Gate {
    private val latch = CountDownLatch(1)

    fun pass(): Effect<Unit, Nothing> = Effect.sync {
        check(latch.await(PATIENCE_SECONDS, TimeUnit.SECONDS)) { "gate was never opened" }
    }

    fun open(): Effect<Unit, Nothing> = Effect.sync { latch.countDown() }

    fun openNow() {
        latch.countDown()
    }
}

internal class TrackingThreads : ThreadFactory {
    private val delegate = Thread.ofVirtual().name("tracked-fiber-", 0).factory()
    val created: MutableList<Thread> = CopyOnWriteArrayList()

    override fun newThread(task: Runnable): Thread = delegate.newThread(task).also { created.add(it) }

    fun stillAliveAfterJoining(except: Thread? = null): List<Thread> = created
        .filter { it !== except }
        .onEach { it.join(java.time.Duration.ofSeconds(2)) }
        .filter { it.isAlive }
}

internal class ManualClock : Clock {
    private val fired = CountDownLatch(1)

    override fun instant(): Instant = Instant.now()

    override fun nanoTime(): Long = System.nanoTime()

    override fun sleep(duration: Duration): Effect<Unit, Nothing> = Effect.sync { fired.await() }

    fun fire() {
        fired.countDown()
    }
}
