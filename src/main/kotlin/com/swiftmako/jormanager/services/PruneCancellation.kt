package com.swiftmako.jormanager.services

import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException

/**
 * Coordinates cooperative and active JDBC [Statement.cancel] cancellation for background
 * ledger pruning sweeps so service shutdown aborts in-flight PostgreSQL queries promptly.
 */
class PruneCancellation(
    private val checkActive: () -> Unit = {},
) {
    private val cancelled = AtomicBoolean(false)
    private val activeStatement = AtomicReference<Statement?>(null)

    val isCancelled: Boolean
        get() = cancelled.get()

    fun markCancelled() {
        cancelled.set(true)
    }

    fun cancelActiveStatement() {
        val statement = activeStatement.get() ?: return
        cancelStatementSafely(statement)
    }

    fun cancel() {
        markCancelled()
        cancelActiveStatement()
    }

    fun checkCancelled() {
        if (cancelled.get()) {
            throw CancellationException("Ledger pruning cancelled")
        }
        checkActive()
    }

    inline fun <S : Statement, T> withCancellableStatement(
        statement: S,
        block: (S) -> T,
    ): T {
        checkCancelled()
        publishStatement(statement)
        try {
            if (isCancelled) {
                cancelStatementSafely(statement)
                throw CancellationException("Ledger pruning cancelled")
            }
            return try {
                block(statement)
            } catch (e: Throwable) {
                if (e is CancellationException) {
                    throw e
                }
                if (isCancelled && isQueryCancelled(e)) {
                    throw CancellationException("Ledger pruning SQL statement cancelled", e)
                }
                throw e
            }
        } finally {
            clearStatement(statement)
        }
    }

    @PublishedApi
    internal fun publishStatement(statement: Statement) {
        activeStatement.set(statement)
    }

    @PublishedApi
    internal fun clearStatement(statement: Statement) {
        activeStatement.compareAndSet(statement, null)
    }

    @PublishedApi
    internal fun cancelStatementSafely(statement: Statement) {
        try {
            statement.cancel()
        } catch (_: Throwable) {
            // Best-effort cancellation; ignore driver errors if statement/connection is already closed.
        }
    }

    companion object {
        const val PG_QUERY_CANCELED_SQL_STATE = "57014"

        fun isQueryCancelled(throwable: Throwable): Boolean {
            val visited = HashSet<Throwable>()
            val queue = ArrayDeque<Throwable>()
            queue.add(throwable)
            while (queue.isNotEmpty()) {
                val current = queue.removeFirst()
                if (!visited.add(current)) continue
                if (current is SQLException) {
                    if (current.sqlState == PG_QUERY_CANCELED_SQL_STATE) {
                        return true
                    }
                    current.nextException?.let { queue.add(it) }
                }
                current.cause?.let { queue.add(it) }
                current.suppressed.forEach { queue.add(it) }
            }
            return false
        }
    }
}
