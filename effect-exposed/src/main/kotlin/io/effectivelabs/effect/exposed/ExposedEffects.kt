package io.effectivelabs.effect.exposed

import io.effectivelabs.effect.Effect
import io.effectivelabs.effect.Exit
import io.effectivelabs.effect.acquireUseRelease
import org.jetbrains.exposed.v1.core.InternalApi
import org.jetbrains.exposed.v1.core.transactions.TransactionsHolderProvider
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.transactions.currentOrNull
import org.jetbrains.exposed.v1.jdbc.transactions.transactionManager
import java.sql.Connection
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Runs Exposed work against [database] as effects.
 *
 * A transaction belongs to the thread of the fiber that opens it. [query], [attempt] and [transactional] look for a
 * transaction of [database] on the running fiber's thread, including one opened by Exposed's own `transaction { }`,
 * and join it when there is one. Otherwise they open one of their own.
 *
 * Work that an effect forks onto other fibers, including the branches of concurrent combinators such as
 * `Effect.forEach` with `Concurrency.Unbounded`, runs on other threads and therefore outside the transaction.
 *
 * JDBC calls generally ignore `Thread.interrupt()`. A timeout or an interruption around a query therefore takes
 * effect when the query returns.
 */
public class ExposedEffects(private val database: Database) {
    private val owned: MutableSet<JdbcTransaction> = identitySet()
    private val rollbackOnly: MutableSet<JdbcTransaction> = identitySet()

    /**
     * Runs [block] with the current transaction of [database] on the running fiber's thread, or in a short
     * transaction of its own that commits when [block] returns. A throw is a defect.
     */
    public fun <A> query(block: JdbcTransaction.() -> A): Effect<A, Nothing> =
        withTransaction(TransactionSettings.Default, JoinedFailure.Propagates) { Effect.sync { it.block() } }

    /**
     * Runs [block] as [query] does, turning an exception it throws into a typed error with [onThrow].
     * `InterruptedException` is never mapped.
     *
     * When [block] joins a transaction, a typed error leaves that transaction open and, for the database to decide,
     * either usable (H2, MySQL) or aborted until rollback (PostgreSQL). When [block] runs in a transaction of its own,
     * that transaction rolls back.
     */
    public fun <A, E> attempt(onThrow: (Throwable) -> E, block: JdbcTransaction.() -> A): Effect<A, E> =
        withTransaction(TransactionSettings.Default, JoinedFailure.Propagates) { Effect.attempt(onThrow) { it.block() } }

    /** Runs [effect] in a transaction with the database's default isolation, read-write. */
    public fun <A, E> transactional(effect: Effect<A, E>): Effect<A, E> =
        transactional(effect, TransactionSettings.Default)

    /**
     * Runs [effect] in a transaction of [database] on the running fiber's thread.
     *
     * The transaction commits when [effect] succeeds and rolls back when it fails with a typed error, dies with a
     * defect or is interrupted. Beginning and completing are uninterruptible, and completion always runs. A failure to
     * begin, commit or roll back is a defect.
     *
     * When a transaction of [database] is already active on the thread, [effect] joins it and [settings] are ignored.
     * A failure of a joined [transactional] marks an outer transaction that this instance opened rollback-only: if
     * the outer effect recovers and succeeds, the outer transaction rolls back and the outer effect dies. An outer
     * transaction opened elsewhere, such as by Exposed's `transaction { }`, is left to its owner.
     */
    public fun <A, E> transactional(effect: Effect<A, E>, settings: TransactionSettings): Effect<A, E> =
        withTransaction(settings, JoinedFailure.MarksRollbackOnly) { effect }

    private fun <A, E> withTransaction(
        settings: TransactionSettings,
        joinedFailure: JoinedFailure,
        effect: (JdbcTransaction) -> Effect<A, E>,
    ): Effect<A, E> = Effect.acquireUseRelease(
        Effect.sync { begin(settings) },
        { scope -> effect(scope.transaction) },
        { scope, exit -> Effect.sync { complete(scope, exit, joinedFailure) } },
    )

    @OptIn(InternalApi::class)
    private fun begin(settings: TransactionSettings): TransactionScope {
        val manager = database.transactionManager
        val outer = manager.currentOrNull()
        if (outer != null) return TransactionScope.Joined(outer)
        val transaction = manager.newTransaction(
            settings.isolation.jdbcLevel(manager.defaultIsolationLevel),
            settings.access == TransactionAccess.ReadOnly,
            null,
        )
        TransactionsHolderProvider.holder.storeTransaction(transaction)
        owned.add(transaction)
        return TransactionScope.Owned(transaction)
    }

    private fun complete(scope: TransactionScope, exit: Exit<*, *>, joinedFailure: JoinedFailure) {
        when (scope) {
            is TransactionScope.Joined -> if (exit is Exit.Failure && joinedFailure == JoinedFailure.MarksRollbackOnly && scope.transaction in owned) {
                rollbackOnly.add(scope.transaction)
            }
            is TransactionScope.Owned -> try {
                finish(scope.transaction, exit)
            } finally {
                release(scope.transaction)
            }
        }
    }

    private fun finish(transaction: JdbcTransaction, exit: Exit<*, *>) {
        val markedRollbackOnly = rollbackOnly.remove(transaction)
        when {
            exit is Exit.Failure -> transaction.rollback()
            markedRollbackOnly -> {
                transaction.rollback()
                throw IllegalStateException("The transaction was rolled back because a nested transactional effect failed")
            }
            else -> commitOrRollBack(transaction)
        }
    }

    private fun commitOrRollBack(transaction: JdbcTransaction) {
        try {
            transaction.commit()
        } catch (failure: Exception) {
            runCatching { transaction.rollback() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw failure
        }
    }

    @OptIn(InternalApi::class)
    private fun release(transaction: JdbcTransaction) {
        try {
            transaction.currentStatement?.closeIfPossible()
            transaction.currentStatement = null
            transaction.closeExecutedStatements()
            transaction.close()
        } finally {
            owned.remove(transaction)
            val holder = TransactionsHolderProvider.holder
            check(holder.getTransactionOrNull() === transaction) {
                "The thread's current Exposed transaction is not the one this effect opened; transactions were not nested properly"
            }
            holder.removeTransaction()
        }
    }

    private fun identitySet(): MutableSet<JdbcTransaction> = Collections.synchronizedSet(Collections.newSetFromMap(IdentityHashMap()))

    private enum class JoinedFailure { MarksRollbackOnly, Propagates }

    private sealed interface TransactionScope {
        val transaction: JdbcTransaction

        class Joined(override val transaction: JdbcTransaction) : TransactionScope

        class Owned(override val transaction: JdbcTransaction) : TransactionScope
    }
}

/**
 * How [ExposedEffects.transactional] opens a transaction.
 *
 * @property isolation The isolation level the transaction asks for.
 * @property access Whether the transaction may write.
 */
public data class TransactionSettings(val isolation: TransactionIsolation, val access: TransactionAccess) {
    /** Holds the default settings. */
    public companion object {
        /** The database's default isolation, read-write. */
        public val Default: TransactionSettings = TransactionSettings(TransactionIsolation.Default, TransactionAccess.ReadWrite)
    }
}

/** The isolation level of a transaction. [Default] leaves the choice to the database. */
public enum class TransactionIsolation {
    Default,
    ReadCommitted,
    RepeatableRead,
    Serializable,
    ;

    internal fun jdbcLevel(databaseDefault: Int): Int = when (this) {
        Default -> databaseDefault
        ReadCommitted -> Connection.TRANSACTION_READ_COMMITTED
        RepeatableRead -> Connection.TRANSACTION_REPEATABLE_READ
        Serializable -> Connection.TRANSACTION_SERIALIZABLE
    }
}

/** Whether a transaction may write. */
public enum class TransactionAccess { ReadWrite, ReadOnly }

/** Runs this effect in a transaction of [exposed] with the default settings. */
public fun <A, E> Effect<A, E>.transactional(exposed: ExposedEffects): Effect<A, E> = exposed.transactional(this)
