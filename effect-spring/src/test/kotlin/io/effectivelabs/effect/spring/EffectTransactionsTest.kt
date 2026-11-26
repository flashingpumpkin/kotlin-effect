package io.effectivelabs.effect.spring

import dev.forkhandles.result4k.Failure
import dev.forkhandles.result4k.Success
import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.EffectRuntime
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.FiberFailure
import io.effectivelabs.effect.andThen
import io.effectivelabs.effect.catch
import org.junit.jupiter.api.AfterEach
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.DefaultTransactionDefinition
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class EffectTransactionsTest {
    private val runtime = EffectRuntime.create()
    private val manager = RecordingTransactionManager()
    private val transactions = EffectTransactions(manager)

    @AfterEach
    fun closeRuntime() {
        runtime.close()
    }

    @Test
    fun `commits when the effect succeeds`() {
        assertEquals(Success("saved"), runtime.runSync(Effect.success("saved").transactional(transactions)))
        assertEquals(listOf(TransactionStep.Begin, TransactionStep.Commit), manager.steps)
    }

    @Test
    fun `rolls back when the effect fails with a typed error`() {
        assertEquals(Failure("rejected"), runtime.runSync(Effect.fail("rejected").transactional(transactions)))
        assertEquals(listOf(TransactionStep.Begin, TransactionStep.Rollback), manager.steps)
    }

    @Test
    fun `rolls back when the effect dies`() {
        val thrown = assertFailsWith<FiberFailure> {
            runtime.runSync(Effect.sync { error("bug") }.transactional(transactions))
        }
        assertEquals("bug", thrown.failure.defects.single().message)
        assertEquals(listOf(TransactionStep.Begin, TransactionStep.Rollback), manager.steps)
    }

    @Test
    fun `rolls back when the effect is interrupted`() {
        val entered = CountDownLatch(1)
        val fiber = runtime.runFork(Effect.sync { entered.countDown() }.andThen(Effect.never).transactional(transactions))
        entered.await()
        val exit = runtime.runSync(fiber.interrupt())
        assertIs<Exit.Failure<*>>(assertIs<Success<Exit<*, *>>>(exit).value)
        assertEquals(listOf(TransactionStep.Begin, TransactionStep.Rollback), manager.steps)
    }

    @Test
    fun `begins and completes the transaction on the thread that runs the effect`() {
        val effectThread = AtomicReference<Thread>()
        val fiber = runtime.runFork(Effect.sync { effectThread.set(Thread.currentThread()) }.transactional(transactions))
        runtime.runSync(fiber.join())
        assertEquals(listOf(effectThread.get(), effectThread.get()), manager.events.map { it.thread })
    }

    @Test
    fun `the effect runs inside an active transaction`() {
        val active = runtime.runSync(
            Effect.sync { TransactionSynchronizationManager.isActualTransactionActive() }.transactional(transactions),
        )
        assertEquals(Success(true), active)
        assertEquals(false, TransactionSynchronizationManager.isActualTransactionActive())
    }

    @Test
    fun `applies the given transaction definition`() {
        val readOnly = DefaultTransactionDefinition().apply { isReadOnly = true }
        val observed = runtime.runSync(
            Effect.sync { TransactionSynchronizationManager.isCurrentTransactionReadOnly() }.transactional(transactions, readOnly),
        )
        assertEquals(Success(true), observed)
    }

    @Test
    fun `a failing commit surfaces as a defect`() {
        val refusing = EffectTransactions(RecordingTransactionManager(CommitOutcome.Fails))
        val thrown = assertFailsWith<FiberFailure> { runtime.runSync(Effect.success(1).transactional(refusing)) }
        assertIs<TransactionSystemException>(thrown.failure.defects.single())
    }

    @Test
    fun `a nested transactional joins the outer transaction`() {
        val nested = Effect.success(1).transactional(transactions).transactional(transactions)
        assertEquals(Success(1), runtime.runSync(nested))
        assertEquals(listOf(TransactionStep.Begin, TransactionStep.Commit), manager.steps)
    }

    @Test
    fun `a nested transactional that fails marks the joined transaction for rollback`() {
        val inner = Effect.fail("inner rejected").transactional(transactions)
        val outer = inner.catch { Effect.fail("outer rejected") }.transactional(transactions)
        assertEquals(Failure("outer rejected"), runtime.runSync(outer))
        assertEquals(listOf(TransactionStep.Begin, TransactionStep.MarkRollbackOnly, TransactionStep.Rollback), manager.steps)
    }

    @Test
    fun `a nested transactional with REQUIRES_NEW begins its own transaction`() {
        val requiresNew = DefaultTransactionDefinition(TransactionDefinition.PROPAGATION_REQUIRES_NEW)
        val nested = Effect.success(1).transactional(transactions, requiresNew).transactional(transactions)
        assertEquals(Success(1), runtime.runSync(nested))
        assertEquals(
            listOf(TransactionStep.Begin, TransactionStep.Begin, TransactionStep.Commit, TransactionStep.Commit),
            manager.steps,
        )
        assertTrue(manager.events.all { it.thread == Thread.currentThread() })
    }
}
