package io.effectivelabs.effect.spring

import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.acquireUseRelease
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.TransactionStatus

/**
 * Runs effects inside Spring-managed transactions.
 *
 * The transaction begins on the fiber that runs the effect and is bound to that fiber's thread. It commits when the
 * effect succeeds and rolls back when the effect fails with a typed error, dies with a defect or is interrupted.
 * Beginning and completing are uninterruptible, and completion always runs. A failure to begin, commit or roll back
 * surfaces as a defect.
 *
 * Work the effect forks onto other fibers, including the branches of concurrent combinators such as
 * `Effect.forEach` with `Concurrency.Unbounded`, runs on other threads and is therefore outside the transaction.
 */
public class EffectTransactions(private val transactionManager: PlatformTransactionManager) {
    /** Runs [effect] in a transaction with the default definition: propagation REQUIRED, default isolation. */
    public fun <A, E> transactional(effect: Effect<A, E>): Effect<A, E> =
        transactional(effect, TransactionDefinition.withDefaults())

    /** Runs [effect] in a transaction described by [definition]. */
    public fun <A, E> transactional(effect: Effect<A, E>, definition: TransactionDefinition): Effect<A, E> =
        Effect.acquireUseRelease(
            Effect.sync { transactionManager.getTransaction(definition) },
            { effect },
            { status, exit -> Effect.sync { complete(status, exit) } },
        )

    private fun complete(status: TransactionStatus, exit: Exit<*, *>) {
        when (exit) {
            is Exit.Success -> transactionManager.commit(status)
            is Exit.Failure -> transactionManager.rollback(status)
        }
    }
}

/** Runs this effect in a transaction of [transactions] with the default definition. */
public fun <A, E> Effect<A, E>.transactional(transactions: EffectTransactions): Effect<A, E> =
    transactions.transactional(this)

/** Runs this effect in a transaction of [transactions] described by [definition]. */
public fun <A, E> Effect<A, E>.transactional(transactions: EffectTransactions, definition: TransactionDefinition): Effect<A, E> =
    transactions.transactional(this, definition)
