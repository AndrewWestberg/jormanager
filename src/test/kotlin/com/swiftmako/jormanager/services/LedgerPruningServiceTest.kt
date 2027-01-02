package com.swiftmako.jormanager.services

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.monitors.LedgerPruneMonitor
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.LedgerRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.spring.config.Configuration
import io.mockk.every
import io.mockk.mockk
import java.math.BigDecimal
import java.sql.Array as SqlArray
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.Statement
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource
import kotlinx.coroutines.CancellationException
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class LedgerPruningServiceTest {
    private val jsonMapper = Configuration().getJsonMapper()

    @Test
    fun enforcesMinimumThirtyMinuteInactivityGuardrail() {
        assertThrows(IllegalArgumentException::class.java) {
            LedgerPruningService(
                dataSource = mockk(relaxed = true),
                nodeRepository = mockk(relaxed = true),
                fileRepository = mockk(relaxed = true),
                cardanoRepository = mockk(relaxed = true),
                jsonMapper = jsonMapper,
                inactivityMinutes = 29L,
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            LedgerPruningService.beforeSlotFor(
                completeSlot = BigDecimal.valueOf(5_000L),
                inactivityMinutes = 15L,
                slotLengthSeconds = 1L,
            )
        }
    }

    @Test
    fun computesExactSlotCutoffAcrossSlotLengthsAndProtectsRecentHistory() {
        // 1-second slots: 30 minutes = 1800 slots.
        // At completeSlot < 1800, nothing has been inactive for >= 30 minutes.
        assertThat(LedgerPruningService.beforeSlotFor(BigDecimal.valueOf(1_799L), 30L, 1L)).isNull()

        // At completeSlot = 1800, only slot 0 (1800s old) is >= 30m inactive -> beforeSlot = 1 (slot_spent < 1).
        assertThat(LedgerPruningService.beforeSlotFor(BigDecimal.valueOf(1_800L), 30L, 1L))
            .isEqualTo(BigDecimal.ONE)

        // At completeSlot = 3000, slots <= 1200 (>= 1800s old) are eligible -> beforeSlot = 1201.
        assertThat(LedgerPruningService.beforeSlotFor(BigDecimal.valueOf(3_000L), 30L, 1L))
            .isEqualTo(BigDecimal.valueOf(1_201L))

        // 20-second slots: 30 minutes = 90 slots. At completeSlot = 200, slots <= 110 -> beforeSlot = 111.
        assertThat(LedgerPruningService.beforeSlotFor(BigDecimal.valueOf(200L), 30L, 20L))
            .isEqualTo(BigDecimal.valueOf(111L))

        // Non-divisible 7-second slots: ceil(1800 / 7) = 258 slots (1806s >= 1800s).
        // At completeSlot = 257 -> null; at completeSlot = 258 -> beforeSlot = 1.
        assertThat(LedgerPruningService.beforeSlotFor(BigDecimal.valueOf(257L), 30L, 7L)).isNull()
        assertThat(LedgerPruningService.beforeSlotFor(BigDecimal.valueOf(258L), 30L, 7L))
            .isEqualTo(BigDecimal.ONE)
    }

    @Test
    fun vacuumRestoresConnectionAutoCommitStateForPooledConnections() {
        val executedSql = mutableListOf<String>()
        var currentAutoCommit = false
        var rolledBack = false

        val statement = mockk<Statement>(relaxed = true)
        every { statement.execute(any()) } answers {
            // VACUUM in PostgreSQL requires autoCommit == true
            check(currentAutoCommit) { "VACUUM executed while autoCommit was false" }
            executedSql += firstArg<String>()
            false
        }

        val connection = mockk<Connection>(relaxed = true)
        every { connection.autoCommit } answers { currentAutoCommit }
        every { connection.autoCommit = any() } answers { currentAutoCommit = firstArg() }
        every { connection.rollback() } answers { rolledBack = true }
        every { connection.createStatement() } returns statement

        val dataSource = mockk<DataSource>()
        every { dataSource.connection } returns connection

        val service = LedgerPruningService(
            dataSource = dataSource,
            nodeRepository = mockk<NodeRepository>(relaxed = true),
            fileRepository = mockk<FileRepository>(relaxed = true),
            cardanoRepository = mockk<CardanoRepository>(relaxed = true),
            jsonMapper = jsonMapper,
        )

        assertThat(service.vacuumLedgerTables()).isTrue()
        assertThat(rolledBack).isTrue()
        assertThat(currentAutoCommit).isFalse()
        assertThat(executedSql)
            .containsExactly(
                "VACUUM (ANALYZE) ledger_utxo_assets",
                "VACUUM (ANALYZE) ledger_utxos",
                "VACUUM (ANALYZE) ledger",
            ).inOrder()
    }

    @Test
    fun enforcesPositiveArchivalBatchSize() {
        assertThrows(IllegalArgumentException::class.java) {
            LedgerPruningService(
                dataSource = mockk(relaxed = true),
                nodeRepository = mockk(relaxed = true),
                fileRepository = mockk(relaxed = true),
                cardanoRepository = mockk(relaxed = true),
                jsonMapper = jsonMapper,
                archivalBatchSize = 0,
            )
        }
    }

    @Test
    fun monitorRunsOnConfiguredScheduleAndStopsGracefully() {
        val invocations = AtomicInteger(0)
        val service = mockk<LedgerPruningService>()
        every { service.pruneOnce(any(), any()) } answers {
            val cancellation = firstArg<PruneCancellation>()
            val callback = secondArg<() -> Unit>()
            assertThat(cancellation.isCancelled).isFalse()
            callback()
            val count = invocations.incrementAndGet()
            if (count == 1) {
                throw IllegalStateException("Simulated transient DB error")
            }
            LedgerPruningService.SweepResult(
                skipped = false,
                networksEvaluated = 1,
                spentUtxosDeleted = 5L,
                orphanedAddressesDeleted = 2L,
                vacuumCompleted = true,
                durationMillis = 3L,
            )
        }

        val monitor = LedgerPruneMonitor(
            ledgerPruningService = service,
            enabled = true,
            initialDelayMs = 0L,
            intervalMs = 20L,
        )

        assertThat(monitor.isAutoStartup).isTrue()
        monitor.start()
        assertThat(monitor.isRunning).isTrue()

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (invocations.get() < 3 && System.nanoTime() < deadline) {
            Thread.sleep(10L)
        }
        assertThat(invocations.get()).isAtLeast(3)

        val stopped = CountDownLatch(1)
        monitor.stop { stopped.countDown() }
        assertThat(stopped.await(3, TimeUnit.SECONDS)).isTrue()
        assertThat(monitor.isRunning).isFalse()
    }

    @Test
    fun pruneCancellationCancelsActiveStatementAndTranslatesPgQueryCanceled() {
        val cancellation = PruneCancellation()
        val executing = CountDownLatch(1)
        val cancelInvoked = CountDownLatch(1)

        val statement = mockk<Statement>(relaxed = true)
        every { statement.cancel() } answers {
            cancelInvoked.countDown()
        }
        every { statement.executeUpdate(any()) } answers {
            executing.countDown()
            check(cancelInvoked.await(3, TimeUnit.SECONDS))
            throw SQLException("ERROR: canceling statement due to user request", PruneCancellation.PG_QUERY_CANCELED_SQL_STATE)
        }

        val caught = AtomicReference<Throwable?>()
        val worker = Thread {
            try {
                cancellation.withCancellableStatement(statement) {
                    it.executeUpdate("DELETE FROM output_occurrences")
                }
            } catch (t: Throwable) {
                caught.set(t)
            }
        }
        worker.start()
        assertThat(executing.await(3, TimeUnit.SECONDS)).isTrue()

        cancellation.cancel()
        worker.join(3_000L)

        assertThat(cancelInvoked.count).isEqualTo(0L)
        assertThat(caught.get()).isInstanceOf(CancellationException::class.java)

        // Unrelated SQL errors are not misclassified as query cancellation
        val unrelated = SQLException("connection reset", "08006")
        assertThat(PruneCancellation.isQueryCancelled(unrelated)).isFalse()

        // Wrapped PostgreSQL 57014 SQL exceptions are detected across cause chains
        val wrapped = RuntimeException("wrapper", SQLException("canceled", PruneCancellation.PG_QUERY_CANCELED_SQL_STATE))
        assertThat(PruneCancellation.isQueryCancelled(wrapped)).isTrue()
    }

    @Test
    fun monitorStopCancelsInFlightBlockedJdbcStatementImmediately() {
        val executing = CountDownLatch(1)
        val cancelInvoked = CountDownLatch(1)

        val statement = mockk<Statement>(relaxed = true)
        every { statement.cancel() } answers {
            cancelInvoked.countDown()
        }
        every { statement.executeUpdate(any()) } answers {
            executing.countDown()
            check(cancelInvoked.await(5, TimeUnit.SECONDS))
            throw SQLException("ERROR: canceling statement due to user request", PruneCancellation.PG_QUERY_CANCELED_SQL_STATE)
        }

        val service = mockk<LedgerPruningService>()
        every { service.pruneOnce(any(), any()) } answers {
            val cancellation = firstArg<PruneCancellation>()
            cancellation.withCancellableStatement(statement) {
                it.executeUpdate("DELETE FROM output_occurrences")
            }
            LedgerPruningService.SweepResult(
                skipped = false,
                networksEvaluated = 1,
                spentUtxosDeleted = 0L,
                orphanedAddressesDeleted = 0L,
                vacuumCompleted = false,
                durationMillis = 1L,
            )
        }

        val monitor = LedgerPruneMonitor(
            ledgerPruningService = service,
            enabled = true,
            initialDelayMs = 0L,
            intervalMs = 60_000L,
        )

        monitor.start()
        assertThat(executing.await(3, TimeUnit.SECONDS)).isTrue()

        val stopped = CountDownLatch(1)
        monitor.stop { stopped.countDown() }

        assertThat(cancelInvoked.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(stopped.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(monitor.isRunning).isFalse()
    }

    @Test
    fun vacuumTablesPropagatesCancellationAndRestoresAutoCommit() {
        fun verifyVacuumCancel(invoke: (LedgerPruningService, PruneCancellation) -> Unit) {
            val executedSql = mutableListOf<String>()
            var currentAutoCommit = false
            val cancellation = PruneCancellation()

            val statement = mockk<Statement>(relaxed = true)
            every { statement.execute(any()) } answers {
                val sql = firstArg<String>()
                executedSql += sql
                if (executedSql.size == 1) {
                    cancellation.markCancelled()
                }
                false
            }

            val connection = mockk<Connection>(relaxed = true)
            every { connection.autoCommit } answers { currentAutoCommit }
            every { connection.autoCommit = any() } answers { currentAutoCommit = firstArg() }
            every { connection.createStatement() } returns statement

            val dataSource = mockk<DataSource>()
            every { dataSource.connection } returns connection

            val service = LedgerPruningService(
                dataSource = dataSource,
                nodeRepository = mockk<NodeRepository>(relaxed = true),
                fileRepository = mockk<FileRepository>(relaxed = true),
                cardanoRepository = mockk<CardanoRepository>(relaxed = true),
                jsonMapper = jsonMapper,
            )

            assertThrows(CancellationException::class.java) {
                invoke(service, cancellation)
            }
            assertThat(executedSql).hasSize(1)
            assertThat(currentAutoCommit).isFalse()
        }

        verifyVacuumCancel { service, cancellation ->
            val unused = service.vacuumLedgerTables(cancellation)
            assertThat(unused).isFalse()
        }
        verifyVacuumCancel { service, cancellation ->
            val unused = service.vacuumArchivalTables(cancellation)
            assertThat(unused).isFalse()
        }
    }

    @Test
    fun monitorHonorsDisabledFlagAndRepairMode() {
        val service = mockk<LedgerPruningService>(relaxed = true)
        val disabledMonitor = LedgerPruneMonitor(
            ledgerPruningService = service,
            enabled = false,
            initialDelayMs = 0L,
            intervalMs = 10L,
        )
        assertThat(disabledMonitor.isAutoStartup).isFalse()
        disabledMonitor.start()
        assertThat(disabledMonitor.isRunning).isFalse()

        val previousMode = System.getProperty("jormanager.mode")
        try {
            System.setProperty("jormanager.mode", "repair")
            val repairMonitor = LedgerPruneMonitor(
                ledgerPruningService = service,
                enabled = true,
                initialDelayMs = 0L,
                intervalMs = 10L,
            )
            assertThat(repairMonitor.isAutoStartup).isFalse()
        } finally {
            if (previousMode == null) {
                System.clearProperty("jormanager.mode")
            } else {
                System.setProperty("jormanager.mode", previousMode)
            }
        }
    }

    @Test
    fun singleFlightGuardSkipsOverlappingSweep() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val nodeRepository = mockk<NodeRepository>()
        every { nodeRepository.findAll() } answers {
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS))
            throw RuntimeException("abort after overlap check")
        }

        val service = LedgerPruningService(
            dataSource = mockk(relaxed = true),
            nodeRepository = nodeRepository,
            fileRepository = mockk(relaxed = true),
            cardanoRepository = mockk(relaxed = true),
            jsonMapper = jsonMapper,
        )

        val overlapSkipped = AtomicBoolean(false)
        val worker = Thread {
            try {
                service.pruneOnce()
            } catch (_: RuntimeException) {
                // Expected once latch releases without Exposed DB initialized in pure unit test
            }
        }
        worker.start()
        assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue()

        val concurrentResult = service.pruneOnce()
        overlapSkipped.set(concurrentResult.skipped)
        release.countDown()
        worker.join(3_000L)

        assertThat(overlapSkipped.get()).isTrue()
    }

    @Test
    fun pruneArchivalHistoryDeletesChildTransactionMembersBeforeParentsWithoutNullingParentId() {
        val executedQueries = mutableListOf<String>()
        val executedUpdates = mutableListOf<String>()
        val sqlArray = mockk<SqlArray>(relaxed = true)

        fun singleLongResultSet(values: List<Long>): ResultSet {
            val rs = mockk<ResultSet>(relaxed = true)
            var index = -1
            every { rs.next() } answers {
                index++
                index < values.size
            }
            every { rs.getLong(1) } answers { values[index] }
            return rs
        }

        val metadata = mockk<DatabaseMetaData>(relaxed = true)
        every { metadata.url } returns "jdbc:postgresql://localhost:5432/test"
        every { metadata.driverName } returns "PostgreSQL JDBC Driver"
        every { metadata.databaseProductName } returns "PostgreSQL"
        every { metadata.databaseMajorVersion } returns 16
        every { metadata.databaseMinorVersion } returns 0
        every { metadata.driverVersion } returns "42.7"
        every { metadata.storesLowerCaseIdentifiers() } returns true
        every { metadata.storesMixedCaseIdentifiers() } returns false
        every { metadata.storesUpperCaseIdentifiers() } returns false
        every { metadata.supportsMixedCaseIdentifiers() } returns false
        every { metadata.supportsMixedCaseQuotedIdentifiers() } returns true
        every { metadata.identifierQuoteString } returns "\""
        every { metadata.sqlKeywords } returns ""
        every { metadata.extraNameCharacters } returns ""

        val connection = mockk<Connection>(relaxed = true)
        every { connection.metaData } returns metadata
        every { connection.autoCommit } returns false
        every { connection.isClosed } returns false
        every { connection.createArrayOf(any(), any()) } returns sqlArray
        every { connection.prepareStatement(any()) } answers {
            val sql = firstArg<String>().trim()
            val stmt = mockk<PreparedStatement>(relaxed = true)
            every { stmt.executeQuery() } answers {
                executedQueries += sql
                when {
                    sql.startsWith("WITH protected AS") -> singleLongResultSet(listOf(100L))
                    sql.startsWith("SELECT id FROM transaction_batches") -> singleLongResultSet(listOf(200L))
                    sql.startsWith("SELECT id FROM transaction_members") -> singleLongResultSet(listOf(300L, 301L))
                    sql.startsWith("SELECT id FROM output_occurrences") -> singleLongResultSet(listOf(400L))
                    else -> singleLongResultSet(emptyList())
                }
            }
            every { stmt.executeUpdate() } answers {
                executedUpdates += sql
                if (sql.startsWith("DELETE FROM chain_inclusions")) 1 else 0
            }
            stmt
        }

        val dataSource = mockk<DataSource>()
        every { dataSource.connection } returns connection

        val db = Database.connect(dataSource)
        try {
            val pruned = LedgerRepository.pruneArchivalHistory(
                network = "mainnet",
                beforeSlot = BigDecimal.valueOf(500L),
                minRetainedInclusions = 1,
                batchSize = 10,
            )
            assertThat(pruned).isEqualTo(1L)
        } finally {
            TransactionManager.closeAndUnregister(db)
        }

        // Must acquire the per-network sync_states row lock BEFORE selecting candidate inclusions
        val syncStateLockIndex = executedQueries.indexOf("SELECT 1 FROM sync_states WHERE network_key = ? FOR UPDATE")
        val candidateSelectIndex = executedQueries.indexOfFirst { it.startsWith("WITH protected AS") }
        assertThat(syncStateLockIndex).isEqualTo(0)
        assertThat(candidateSelectIndex).isGreaterThan(syncStateLockIndex)

        // Must never UPDATE transaction_members.parent_id to NULL (violates transaction_members_check and uq_batch_parent)
        assertThat(executedUpdates.none { it.startsWith("UPDATE transaction_members") }).isTrue()

        val deleteChildrenIndex = executedUpdates.indexOf(
            "DELETE FROM transaction_members WHERE batch_id = ANY(?) AND parent_id IS NOT NULL",
        )
        val deleteParentsIndex = executedUpdates.indexOf(
            "DELETE FROM transaction_members WHERE batch_id = ANY(?)",
        )
        val deleteBatchesIndex = executedUpdates.indexOf(
            "DELETE FROM transaction_batches WHERE inclusion_id = ANY(?)",
        )
        assertThat(deleteChildrenIndex).isAtLeast(0)
        assertThat(deleteParentsIndex).isGreaterThan(deleteChildrenIndex)
        assertThat(deleteBatchesIndex).isGreaterThan(deleteParentsIndex)
        assertThat(executedQueries[candidateSelectIndex]).contains("AND NOT c.archival_pruned")
        assertThat(executedUpdates.any { it.contains("archival_pruned = true") }).isTrue()
    }

    @Test
    fun pruneSpentUtxosLocksSyncStatesAndProtectsRecentInclusionsAndVacuumIncludesLeiosTables() {
        val executedQueries = mutableListOf<String>()
        val executedUpdates = mutableListOf<String>()
        val sqlArray = mockk<SqlArray>(relaxed = true)

        fun singleLongResultSet(values: List<Long>): ResultSet {
            val rs = mockk<ResultSet>(relaxed = true)
            var index = -1
            every { rs.next() } answers {
                index++
                index < values.size
            }
            every { rs.getLong(1) } answers { values[index] }
            return rs
        }

        val metadata = mockk<DatabaseMetaData>(relaxed = true)
        every { metadata.url } returns "jdbc:postgresql://localhost:5432/test"
        every { metadata.driverName } returns "PostgreSQL JDBC Driver"
        every { metadata.databaseProductName } returns "PostgreSQL"
        every { metadata.databaseMajorVersion } returns 16
        every { metadata.databaseMinorVersion } returns 0
        every { metadata.driverVersion } returns "42.7"
        every { metadata.storesLowerCaseIdentifiers() } returns true
        every { metadata.storesMixedCaseIdentifiers() } returns false
        every { metadata.storesUpperCaseIdentifiers() } returns false
        every { metadata.supportsMixedCaseIdentifiers() } returns false
        every { metadata.supportsMixedCaseQuotedIdentifiers() } returns true
        every { metadata.identifierQuoteString } returns "\""
        every { metadata.sqlKeywords } returns ""
        every { metadata.extraNameCharacters } returns ""

        val connection = mockk<Connection>(relaxed = true)
        every { connection.metaData } returns metadata
        every { connection.autoCommit } returns false
        every { connection.isClosed } returns false
        every { connection.createArrayOf(any(), any()) } returns sqlArray
        every { connection.prepareStatement(any()) } answers {
            val sql = firstArg<String>().trim()
            val stmt = mockk<PreparedStatement>(relaxed = true)
            every { stmt.executeQuery() } answers {
                executedQueries += sql
                if (sql.startsWith("WITH protected AS")) singleLongResultSet(listOf(42L)) else singleLongResultSet(emptyList())
            }
            every { stmt.executeUpdate() } answers {
                executedUpdates += sql
                1
            }
            stmt
        }
        val vacuumedTables = mutableListOf<String>()
        val vacuumStmt = mockk<java.sql.Statement>(relaxed = true)
        every { vacuumStmt.execute(any<String>()) } answers {
            vacuumedTables += firstArg<String>()
            true
        }
        every { connection.createStatement() } returns vacuumStmt

        val dataSource = mockk<DataSource>()
        every { dataSource.connection } returns connection

        val db = Database.connect(dataSource)
        try {
            val deleted = LedgerRepository.pruneSpentUtxos(
                network = "preview",
                beforeSlot = BigDecimal.valueOf(500L),
                minRetainedInclusions = 64,
                batchSize = 10,
            )
            assertThat(deleted).isEqualTo(1L)
        } finally {
            TransactionManager.closeAndUnregister(db)
        }

        assertThat(executedQueries.indexOf("SELECT 1 FROM sync_states WHERE network_key = ? FOR UPDATE")).isEqualTo(0)
        assertThat(executedQueries.any { it.startsWith("WITH protected AS") && it.contains("spending_inclusion_id NOT IN (SELECT id FROM protected)") }).isTrue()
        assertThat(executedUpdates.single()).contains("DELETE FROM ledger_utxos")

        val service = LedgerPruningService(
            dataSource = dataSource,
            nodeRepository = mockk(relaxed = true),
            fileRepository = mockk(relaxed = true),
            cardanoRepository = mockk(relaxed = true),
            jsonMapper = jsonMapper,
        )
        assertThat(service.vacuumArchivalTables()).isTrue()
        assertThat(vacuumedTables).contains("VACUUM (ANALYZE) leios_content_references")
        assertThat(vacuumedTables).contains("VACUUM (ANALYZE) leios_certifications")
        assertThat(vacuumedTables).contains("VACUUM (ANALYZE) leios_announcements")
        assertThat(service.vacuumLeiosVoteTables()).isTrue()
        assertThat(vacuumedTables).contains("VACUUM (ANALYZE) leios_vote_activity")
    }

    @Test
    fun pruneLeiosVoteActivityRespectsZeroCutoffNegativeRetentionAndCancellation() {
        val dataSource = mockk<DataSource>(relaxed = true)
        org.junit.jupiter.api.assertThrows<IllegalArgumentException> {
            LedgerPruningService(
                dataSource = dataSource,
                nodeRepository = mockk(relaxed = true),
                fileRepository = mockk(relaxed = true),
                cardanoRepository = mockk(relaxed = true),
                jsonMapper = jsonMapper,
                leiosVoteRetentionEpochs = -1L,
            )
        }

        val service =
            LedgerPruningService(
                dataSource = dataSource,
                nodeRepository = mockk(relaxed = true),
                fileRepository = mockk(relaxed = true),
                cardanoRepository = mockk(relaxed = true),
                jsonMapper = jsonMapper,
                leiosVoteRetentionEpochs = 0L,
            )
        assertThat(service.pruneLeiosVoteActivity("preview", BigDecimal.ZERO, 100)).isEqualTo(0L)

        val cancelled = PruneCancellation()
        cancelled.markCancelled()
        org.junit.jupiter.api.assertThrows<CancellationException> {
            service.pruneLeiosVoteActivity("preview", BigDecimal.valueOf(1_000L), 100, cancellation = cancelled)
        }
    }
}
