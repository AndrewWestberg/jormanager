package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.LedgerRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.tables.ChainInclusionsTable
import com.swiftmako.jormanager.tables.SyncStatesTable
import io.github.oshai.kotlinlogging.KotlinLogging
import java.math.BigDecimal
import java.sql.Connection
import java.util.concurrent.atomic.AtomicBoolean
import javax.sql.DataSource
import kotlinx.coroutines.CancellationException
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.springframework.beans.factory.annotation.Value
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.databind.json.JsonMapper

@Service
class LedgerPruningService(
    private val dataSource: DataSource,
    private val nodeRepository: NodeRepository,
    private val fileRepository: FileRepository,
    private val cardanoRepository: CardanoRepository,
    private val jsonMapper: JsonMapper,
    @param:Value("\${jormanager.ledger.prune.inactivity-minutes:$DEFAULT_INACTIVITY_MINUTES}")
    private val inactivityMinutes: Long = DEFAULT_INACTIVITY_MINUTES,
    @param:Value("\${jormanager.ledger.prune.batch-size:${LedgerRepository.DEFAULT_PRUNE_BATCH_SIZE}}")
    private val batchSize: Int = LedgerRepository.DEFAULT_PRUNE_BATCH_SIZE,
    @param:Value("\${jormanager.ledger.prune.archival-batch-size:${LedgerRepository.DEFAULT_ARCHIVAL_PRUNE_BATCH_SIZE}}")
    private val archivalBatchSize: Int = LedgerRepository.DEFAULT_ARCHIVAL_PRUNE_BATCH_SIZE,
    @param:Value("\${jormanager.ledger.prune.vacuum-enabled:true}")
    private val vacuumEnabled: Boolean = true,
    @param:Value("\${jormanager.ledger.prune.archival-enabled:false}")
    private val archivalPruningEnabled: Boolean = false,
    @param:Value("\${jormanager.ledger.prune.archival-retention-minutes:$DEFAULT_ARCHIVAL_RETENTION_MINUTES}")
    private val archivalRetentionMinutes: Long = DEFAULT_ARCHIVAL_RETENTION_MINUTES,
    @param:Value("\${jormanager.ledger.prune.legacy-enabled:false}")
    private val legacyPruningEnabled: Boolean = false,
    @param:Value("\${jormanager.ledger.prune.defer-maintenance-while-syncing:true}")
    private val deferMaintenanceWhileSyncing: Boolean = true,
    @param:Value("\${jormanager.ledger.prune.min-retained-inclusions:${LedgerRepository.DEFAULT_MIN_RETAINED_INCLUSIONS}}")
    private val minRetainedInclusions: Int = LedgerRepository.DEFAULT_MIN_RETAINED_INCLUSIONS,
    @param:Value("\${jormanager.leios.vote-retention-epochs:$DEFAULT_LEIOS_VOTE_RETENTION_EPOCHS}")
    private val leiosVoteRetentionEpochs: Long = DEFAULT_LEIOS_VOTE_RETENTION_EPOCHS,
) {
    private val log = KotlinLogging.logger("LedgerPruningService")
    private val running = AtomicBoolean(false)

    data class SweepResult(
        val skipped: Boolean,
        val networksEvaluated: Int,
        val spentUtxosDeleted: Long,
        val orphanedAddressesDeleted: Long,
        val vacuumCompleted: Boolean,
        val durationMillis: Long,
        val archivalInclusionsPruned: Long = 0L,
        val legacyUtxosDeleted: Long = 0L,
        val leiosVotesDeleted: Long = 0L,
    )

    init {
        require(inactivityMinutes >= MIN_INACTIVITY_MINUTES) {
            "inactivityMinutes ($inactivityMinutes) must be at least $MIN_INACTIVITY_MINUTES minutes"
        }
        require(archivalRetentionMinutes >= inactivityMinutes) {
            "archivalRetentionMinutes ($archivalRetentionMinutes) must be at least inactivityMinutes ($inactivityMinutes)"
        }
        require(batchSize > 0) {
            "batchSize ($batchSize) must be positive"
        }
        require(archivalBatchSize > 0) {
            "archivalBatchSize ($archivalBatchSize) must be positive"
        }
        require(minRetainedInclusions >= 1) {
            "minRetainedInclusions ($minRetainedInclusions) must be at least 1"
        }
        require(leiosVoteRetentionEpochs >= 0L) {
            "leiosVoteRetentionEpochs ($leiosVoteRetentionEpochs) must be >= 0"
        }
    }

    fun pruneOnce(
        cancellation: PruneCancellation = PruneCancellation(),
        onBatchCompleted: () -> Unit = {},
    ): SweepResult {
        if (!running.compareAndSet(false, true)) {
            log.debug { "Skipping ledger pruning sweep because another sweep is already in progress" }
            return SweepResult(
                skipped = true,
                networksEvaluated = 0,
                spentUtxosDeleted = 0L,
                orphanedAddressesDeleted = 0L,
                vacuumCompleted = false,
                durationMillis = 0L,
            )
        }
        val checkpoint: () -> Unit = {
            cancellation.checkCancelled()
            onBatchCompleted()
        }
        val startedNanos = System.nanoTime()
        return try {
            checkpoint()
            val genesisParamsByNetwork = resolveNetworkGenesisParams()
            checkpoint()
            val syncedNetworks = readSyncedNetworkSlots()
            var spentDeleted = 0L
            var archivalPruned = 0L
            var leiosVotesDeleted = 0L
            for ((network, completeSlot) in syncedNetworks) {
                checkpoint()
                val (slotLengthSeconds, epochLengthSlots) =
                    genesisParamsByNetwork[network] ?: (DEFAULT_SLOT_LENGTH_SECONDS to null)
                val beforeSlot = beforeSlotFor(completeSlot, inactivityMinutes, slotLengthSeconds)
                if (beforeSlot != null) {
                    spentDeleted += LedgerRepository.pruneSpentUtxos(
                        network = network,
                        beforeSlot = beforeSlot,
                        minRetainedInclusions = minRetainedInclusions,
                        batchSize = batchSize,
                        onBatchCompleted = checkpoint,
                        cancellation = cancellation,
                    )
                }
                if (archivalPruningEnabled) {
                    val archivalBeforeSlot = beforeSlotFor(completeSlot, archivalRetentionMinutes, slotLengthSeconds)
                    if (archivalBeforeSlot != null) {
                        archivalPruned += LedgerRepository.pruneArchivalHistory(
                            network = network,
                            beforeSlot = archivalBeforeSlot,
                            minRetainedInclusions = minRetainedInclusions,
                            batchSize = archivalBatchSize,
                            onBatchCompleted = checkpoint,
                            cancellation = cancellation,
                        )
                    }
                }
                if (leiosVoteRetentionEpochs > 0L && epochLengthSlots != null && epochLengthSlots > 0L) {
                    val retentionSlots =
                        BigDecimal.valueOf(leiosVoteRetentionEpochs).multiply(BigDecimal.valueOf(epochLengthSlots))
                    val voteBeforeSlot = completeSlot.subtract(retentionSlots)
                    if (voteBeforeSlot > BigDecimal.ZERO) {
                        leiosVotesDeleted += pruneLeiosVoteActivity(
                            network = network,
                            beforeSlot = voteBeforeSlot,
                            batchSize = batchSize,
                            onBatchCompleted = checkpoint,
                            cancellation = cancellation,
                        )
                    }
                }
            }
            var legacyDeleted = 0L
            if (legacyPruningEnabled && hasCompleteNetwork()) {
                checkpoint()
                legacyDeleted = LedgerRepository.pruneLegacyUnassignedUtxos(
                    batchSize = batchSize,
                    onBatchCompleted = checkpoint,
                    cancellation = cancellation,
                )
            }
            val deferMaintenance = deferMaintenanceWhileSyncing && hasSyncingNetwork()
            val orphansDeleted = if (deferMaintenance) {
                0L
            } else {
                checkpoint()
                LedgerRepository.pruneOrphanedAddresses(
                    batchSize = batchSize,
                    onBatchCompleted = checkpoint,
                    cancellation = cancellation,
                )
            }
            val shouldVacuumLedger = !deferMaintenance && vacuumEnabled && (spentDeleted > 0L || orphansDeleted > 0L || legacyDeleted > 0L)
            val ledgerVacuumed = if (shouldVacuumLedger) {
                checkpoint()
                vacuumLedgerTables(cancellation)
            } else {
                false
            }
            val shouldVacuumArchival = !deferMaintenance && vacuumEnabled && archivalPruned > 0L
            val archivalVacuumed = if (shouldVacuumArchival) {
                checkpoint()
                vacuumArchivalTables(cancellation)
            } else {
                false
            }
            val shouldVacuumLeiosVotes = !deferMaintenance && vacuumEnabled && leiosVotesDeleted > 0L
            val leiosVotesVacuumed = if (shouldVacuumLeiosVotes) {
                checkpoint()
                vacuumLeiosVoteTables(cancellation)
            } else {
                false
            }
            val vacuumResults =
                buildList {
                    if (shouldVacuumLedger) add(ledgerVacuumed)
                    if (shouldVacuumArchival) add(archivalVacuumed)
                    if (shouldVacuumLeiosVotes) add(leiosVotesVacuumed)
                }
            val vacuumed = vacuumResults.isNotEmpty() && vacuumResults.all { it }
            val elapsedMillis = (System.nanoTime() - startedNanos) / 1_000_000L
            if (spentDeleted > 0L || orphansDeleted > 0L || archivalPruned > 0L || legacyDeleted > 0L || leiosVotesDeleted > 0L) {
                log.info {
                    "Ledger pruning sweep deleted $spentDeleted spent UTxOs, $legacyDeleted legacy UTxOs, $orphansDeleted orphaned addresses, $leiosVotesDeleted Leios vote row(s), and pruned $archivalPruned archival inclusion(s) across ${syncedNetworks.size} network(s) in ${elapsedMillis}ms (vacuum=$vacuumed)"
                }
            } else {
                log.debug {
                    "Ledger pruning sweep found no eligible records across ${syncedNetworks.size} network(s) in ${elapsedMillis}ms"
                }
            }
            SweepResult(
                skipped = false,
                networksEvaluated = syncedNetworks.size,
                spentUtxosDeleted = spentDeleted,
                orphanedAddressesDeleted = orphansDeleted,
                vacuumCompleted = vacuumed,
                durationMillis = elapsedMillis,
                archivalInclusionsPruned = archivalPruned,
                legacyUtxosDeleted = legacyDeleted,
                leiosVotesDeleted = leiosVotesDeleted,
            )
        } finally {
            running.set(false)
        }
    }

    private fun resolveNetworkGenesisParams(): Map<String, Pair<Long, Long?>> {
        val result = LinkedHashMap<String, Pair<Long, Long?>>()
        val nodes = try {
            nodeRepository.findAll().filterNot { it.isDeleted }.sortedByDescending { it.isDefault }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.warn(e) { "Unable to enumerate nodes for genesis resolution; falling back to ${DEFAULT_SLOT_LENGTH_SECONDS}s" }
            return emptyMap()
        }
        for (node in nodes) {
            try {
                val key = cardanoRepository.networkKey(node)
                if (key in result) continue
                val genesisFile = fileRepository.findByIdOrNull(node.genesisShelleyFileId) ?: continue
                val genesis =
                    jsonMapper.readValue(genesisFile.content, GenesisShelley::class.java) ?: continue
                val slotLength = genesis.slotLength.takeIf { it > 0L } ?: DEFAULT_SLOT_LENGTH_SECONDS
                val epochLength = genesis.epochLength.takeIf { it > 0L }
                result[key] = slotLength to epochLength
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.warn(e) { "Unable to resolve Shelley genesis params for node ${node.id}; using default if needed" }
            }
        }
        return result
    }

    internal fun pruneLeiosVoteActivity(
        network: String,
        beforeSlot: BigDecimal,
        batchSize: Int,
        onBatchCompleted: () -> Unit = {},
        cancellation: PruneCancellation = PruneCancellation(),
    ): Long {
        if (beforeSlot <= BigDecimal.ZERO) return 0L
        var totalDeleted = 0L
        while (true) {
            cancellation.checkCancelled()
            val deleted =
                transaction {
                    val connection = TransactionManager.current().connection.connection as Connection
                    connection
                        .prepareStatement(
                            """
                            DELETE FROM leios_vote_activity
                            WHERE id IN (
                                SELECT id FROM leios_vote_activity
                                WHERE network_key = ? AND slot < ?
                                ORDER BY slot ASC
                                LIMIT ?
                            )
                            """.trimIndent(),
                        ).use { stmt ->
                            stmt.setString(1, network)
                            stmt.setBigDecimal(2, beforeSlot)
                            stmt.setInt(3, batchSize)
                            cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                        }
                }
            if (deleted > 0) {
                totalDeleted += deleted
                onBatchCompleted()
            }
            if (deleted < batchSize) break
        }
        return totalDeleted
    }

    private fun readSyncedNetworkSlots(): List<Pair<String, BigDecimal>> =
        transaction {
            SyncStatesTable
                .join(
                    otherTable = ChainInclusionsTable,
                    joinType = JoinType.INNER,
                    onColumn = SyncStatesTable.completeInclusion,
                    otherColumn = ChainInclusionsTable.id,
                ).select(SyncStatesTable.network, ChainInclusionsTable.slot)
                .map { it[SyncStatesTable.network] to it[ChainInclusionsTable.slot] }
        }

    internal fun vacuumLedgerTables(cancellation: PruneCancellation = PruneCancellation()): Boolean =
        vacuumTables(
            tables = listOf("ledger_utxo_assets", "ledger_utxos", "ledger"),
            label = "ledger",
            cancellation = cancellation,
        )

    private fun hasCompleteNetwork(): Boolean =
        transaction {
            SyncStatesTable
                .select(SyncStatesTable.network)
                .where { SyncStatesTable.status eq "complete" }
                .limit(1)
                .any()
        }

    private fun hasSyncingNetwork(): Boolean =
        transaction {
            SyncStatesTable
                .select(SyncStatesTable.network)
                .where { SyncStatesTable.status eq "syncing" }
                .limit(1)
                .any()
        }

    internal fun vacuumArchivalTables(cancellation: PruneCancellation = PruneCancellation()): Boolean =
        vacuumTables(
            tables = listOf(
                "member_data",
                "input_occurrences",
                "output_assets",
                "output_occurrences",
                "account_effects",
                "certificate_governance_effects",
                "reversible_changes",
                "leios_content_references",
                "leios_certifications",
                "leios_announcements",
                "transaction_members",
                "transaction_batches",
                "chain_inclusions",
            ),
            label = "archival",
            cancellation = cancellation,
        )

    internal fun vacuumLeiosVoteTables(cancellation: PruneCancellation = PruneCancellation()): Boolean =
        vacuumTables(
            tables = listOf("leios_vote_activity"),
            label = "leios_votes",
            cancellation = cancellation,
        )

    private fun vacuumTables(
        tables: List<String>,
        label: String,
        cancellation: PruneCancellation,
    ): Boolean =
        try {
            tables.forEach { table ->
                cancellation.checkCancelled()
                dataSource.connection.use { connection ->
                    val previousAutoCommit = connection.autoCommit
                    try {
                        if (!previousAutoCommit) {
                            connection.rollback()
                            connection.autoCommit = true
                        }
                        connection.createStatement().use { statement ->
                            cancellation.withCancellableStatement(statement) {
                                it.execute("VACUUM (ANALYZE) $table")
                            }
                        }
                    } finally {
                        if (connection.autoCommit != previousAutoCommit) {
                            connection.autoCommit = previousAutoCommit
                        }
                    }
                }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (cancellation.isCancelled && PruneCancellation.isQueryCancelled(e)) {
                throw CancellationException("Ledger VACUUM cancelled", e)
            }
            log.warn(e) { "Non-blocking VACUUM (ANALYZE) after $label pruning did not complete" }
            false
        }

    companion object {
        const val MIN_INACTIVITY_MINUTES = 30L
        const val DEFAULT_INACTIVITY_MINUTES = 30L
        const val DEFAULT_ARCHIVAL_RETENTION_MINUTES = 1_440L
        const val DEFAULT_SLOT_LENGTH_SECONDS = 1L
        const val DEFAULT_LEIOS_VOTE_RETENTION_EPOCHS = 64L

        fun beforeSlotFor(
            completeSlot: BigDecimal,
            inactivityMinutes: Long = DEFAULT_INACTIVITY_MINUTES,
            slotLengthSeconds: Long = DEFAULT_SLOT_LENGTH_SECONDS,
        ): BigDecimal? {
            require(inactivityMinutes >= MIN_INACTIVITY_MINUTES) {
                "inactivityMinutes ($inactivityMinutes) must be at least $MIN_INACTIVITY_MINUTES minutes"
            }
            val effectiveSlotLength = slotLengthSeconds.coerceAtLeast(1L)
            val inactivitySeconds = Math.multiplyExact(inactivityMinutes, 60L)
            val inactivitySlots = BigDecimal.valueOf((inactivitySeconds + effectiveSlotLength - 1L) / effectiveSlotLength)
            if (completeSlot < inactivitySlots) {
                return null
            }
            return completeSlot.subtract(inactivitySlots).add(BigDecimal.ONE)
        }
    }
}
