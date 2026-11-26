package io.effectivelabs.effect.spring

import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionSystemException
import org.springframework.transaction.support.AbstractPlatformTransactionManager
import org.springframework.transaction.support.DefaultTransactionStatus
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.concurrent.CopyOnWriteArrayList

enum class TransactionStep { Begin, Commit, Rollback, MarkRollbackOnly }

enum class CommitOutcome { Succeeds, Fails }

data class TransactionEvent(val step: TransactionStep, val thread: Thread)

class RecordingTransactionManager(private val commitOutcome: CommitOutcome = CommitOutcome.Succeeds) :
    AbstractPlatformTransactionManager() {
    val events: MutableList<TransactionEvent> = CopyOnWriteArrayList()

    val steps: List<TransactionStep> get() = events.map { it.step }

    override fun doGetTransaction(): Any = RecordedTransaction(TransactionSynchronizationManager.hasResource(this))

    override fun isExistingTransaction(transaction: Any): Boolean = (transaction as RecordedTransaction).joinsExisting

    override fun doBegin(transaction: Any, definition: TransactionDefinition) {
        TransactionSynchronizationManager.bindResource(this, transaction)
        record(TransactionStep.Begin)
    }

    override fun doSuspend(transaction: Any): Any = TransactionSynchronizationManager.unbindResource(this)

    override fun doResume(transaction: Any?, suspendedResources: Any) {
        TransactionSynchronizationManager.bindResource(this, suspendedResources)
    }

    override fun doCommit(status: DefaultTransactionStatus) {
        record(TransactionStep.Commit)
        if (commitOutcome == CommitOutcome.Fails) throw TransactionSystemException("commit refused")
    }

    override fun doRollback(status: DefaultTransactionStatus) {
        record(TransactionStep.Rollback)
    }

    override fun doSetRollbackOnly(status: DefaultTransactionStatus) {
        record(TransactionStep.MarkRollbackOnly)
    }

    override fun doCleanupAfterCompletion(transaction: Any) {
        TransactionSynchronizationManager.unbindResource(this)
    }

    private fun record(step: TransactionStep) {
        events.add(TransactionEvent(step, Thread.currentThread()))
    }

    private class RecordedTransaction(val joinsExisting: Boolean)
}
