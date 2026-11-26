package io.effectivelabs.effect

import dev.forkhandles.result4k.Failure
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class FailureReporterTest {
    private data object Declined

    private val reported = CopyOnWriteArrayList<Cause<Any?>>()
    private val runtime = EffectRuntime.create(reporters = listOf(FailureReporter { reported += it }))

    private fun defects() = reported.flatMap { it.defects }.map { it.message }

    @Test
    fun `a defect on a fiber started by runFork is reported`() {
        val fiber = runtime.runFork(Effect.die(IllegalStateException("lost in the background")))

        runtime.runSync(fiber.await())

        assertEquals(listOf("lost in the background"), defects())
    }

    @Test
    fun `a defect on a daemon fiber is reported`() {
        val waited = effect<Unit, Nothing> {
            val daemon = Effect.die(IllegalStateException("daemon died")).forkDaemon().bind()
            daemon.await().bind()
        }

        runtime.runSync(waited)

        assertEquals(listOf("daemon died"), defects())
    }

    @Test
    fun `a defect that runSync hands to its caller is not reported`() {
        assertFailsWith<FiberFailure> { runtime.runSync(Effect.die(IllegalStateException("the caller has it"))) }

        assertEquals(emptyList(), defects())
    }

    @Test
    fun `a defect on a child fiber is left to the parent that joins it`() {
        val joined = effect<Unit, Nothing> { Effect.die(IllegalStateException("child died")).fork().bind().await().bind() }

        runtime.runSync(joined)

        assertEquals(emptyList(), defects())
    }

    @Test
    fun `a typed failure and an interruption on a forked fiber are not reported`() {
        runtime.runSync(runtime.runFork(Effect.fail(Declined)).await())
        val hanging = runtime.runFork(Effect.never)
        runtime.runSync(hanging.interrupt())

        assertEquals(emptyList(), reported)
    }

    @Test
    fun `reported tells the reporters about a typed failure and leaves it unchanged`() {
        val result = runtime.runSync(Effect.fail(Declined).reported())

        assertEquals(Failure(Declined), result)
        assertEquals(listOf<Any?>(Declined), reported.single().failures)
    }

    @Test
    fun `reported tells the reporters about a defect`() {
        assertFailsWith<FiberFailure> { runtime.runSync(Effect.die(IllegalStateException("bug")).reported()) }

        assertEquals(listOf("bug"), defects())
    }

    @Test
    fun `reported says nothing about a success or an interruption`() {
        runtime.runSync(Effect.success(1).reported())
        val interrupted = effect<Unit, Nothing> {
            val started = Deferred.make<Unit, Nothing>().bind()
            val fiber = started.succeed(Unit).andThen(Effect.never).reported().fork().bind()
            started.await().bind()
            fiber.interrupt().bind()
        }
        runtime.runSync(interrupted)

        assertEquals(emptyList(), reported)
    }

    @Test
    fun `a reporter that throws does not change the outcome and the throw reaches the uncaught handler`() {
        val escaped = CopyOnWriteArrayList<Throwable>()
        val faulty = EffectRuntime.create(reporters = listOf(FailureReporter { throw IllegalStateException("reporter is broken") }))
        val thread = Thread.currentThread()
        val previous = thread.uncaughtExceptionHandler
        thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, thrown -> escaped += thrown }

        val result = try {
            faulty.runSync(Effect.fail(Declined).reported())
        } finally {
            thread.uncaughtExceptionHandler = previous
        }

        assertEquals(Failure(Declined), result)
        assertEquals(listOf("reporter is broken"), escaped.map { it.message })
    }

    @Test
    fun `every reporter is told and the cause carries the defect`() {
        val second = CopyOnWriteArrayList<Cause<Any?>>()
        val both = EffectRuntime.create(reporters = listOf(FailureReporter { reported += it }, FailureReporter { second += it }))

        both.runSync(both.runFork(Effect.die(IllegalArgumentException("x"))).await())

        assertEquals(1, reported.size)
        assertEquals(1, second.size)
        assertIs<IllegalArgumentException>(second.single().defects.single())
        assertTrue(second.single().hasDies())
    }
}
