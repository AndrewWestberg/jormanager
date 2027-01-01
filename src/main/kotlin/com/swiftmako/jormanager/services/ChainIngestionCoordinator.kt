package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.ChainPoint
import com.swiftmako.jormanager.model.ChainReadState
import com.swiftmako.jormanager.model.DecodedLedgerBlock
import com.swiftmako.jormanager.model.DecodedTransactionBatch
import com.swiftmako.jormanager.model.QueryTip
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.DecodedGenesisOutput
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.LeiosContentResolver
import com.swiftmako.jormanager.repositories.LedgerRepository
import com.swiftmako.jormanager.repositories.LedgerDao
import com.swiftmako.jormanager.tables.*
import com.swiftmako.jormanager.utils.Blake2b
import com.swiftmako.jormanager.utils.hash256
import com.swiftmako.jormanager.utils.rawBytes
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.stereotype.Service
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import java.math.BigDecimal
import java.math.BigInteger
import java.sql.Connection
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory

/** The only chain-effect writer. Row locks serialize each network, including across application processes. */
@Service
class ChainIngestionCoordinator(
    private val projector: BatchEffectProjector,
    private val messages: SimpMessagingTemplate,
    @param:Qualifier("refreshWalletChannel") private val walletRefresh: MutableStateFlow<Long?>,
    private val walletLedger: LedgerDao,
    @param:Value("\${jormanager.ledger.prune.archival-enabled:true}")
    private val archivalPruningEnabled: Boolean = true,
    @param:Value("\${jormanager.ledger.prune.archival-retention-minutes:${LedgerPruningService.DEFAULT_ARCHIVAL_RETENTION_MINUTES}}")
    private val archivalRetentionMinutes: Long = LedgerPruningService.DEFAULT_ARCHIVAL_RETENTION_MINUTES,
    @param:Value("\${jormanager.ledger.prune.inactivity-minutes:${LedgerPruningService.DEFAULT_INACTIVITY_MINUTES}}")
    private val inactivityMinutes: Long = LedgerPruningService.DEFAULT_INACTIVITY_MINUTES,
    @param:Value("\${jormanager.ledger.catchup.fast-mode-enabled:true}")
    private val fastCatchupEnabled: Boolean = true,
    private val leiosActivityListener: LeiosActivityChangeListener? = null,
) {
    companion object {
        // Extra slot safety buffer beyond retention cutoffs so fast-catchup never approaches tip or k-finality.
        private const val FAST_CATCHUP_SAFETY_BUFFER_SLOTS = 7_200L
    }

    data class PendingBlock(
        val era: Int,
        val decoded: DecodedLedgerBlock,
        val expectedPoint: ChainPoint,
        val resolvedLeios: LeiosContentResolver.Closure? = null,
    )

    private data class ValidatedBlock(
        val era: Int,
        val decoded: DecodedLedgerBlock,
        val expectedPoint: ChainPoint,
        val resolvedLeios: LeiosContentResolver.Closure?,
        val bytes: ByteArray,
        val hash: ByteArray,
        val slot: BigInteger,
        val height: BigInteger,
        val previous: ByteArray?,
    )

    private val lastProgressNotification = ConcurrentHashMap<String, Long>()
    private val liveWalletGenerations = ConcurrentHashMap<String, Long>()
    private val observedTipHeights = ConcurrentHashMap<String, Long>()
    internal var clock: () -> Long = System::nanoTime
    private val log = LoggerFactory.getLogger(ChainIngestionCoordinator::class.java)
    private val nextReferenceId = org.jetbrains.exposed.v1.core
        .Sequence("hibernate_sequence")
        .nextLongVal()

    fun registerNetwork(
        networkKey: String,
        genesisHash: String,
        genesisOutputs: List<DecodedGenesisOutput> = emptyList()
    ) {
        require(networkKey.isNotBlank() && genesisHash.matches(Regex("[0-9a-f]{64}")))
        val restored = transaction {
            lock(networkKey)
            NetworkGenesisTable.insertIgnore {
                it[network] = networkKey
                it[hash] = genesisHash.hexToByteArray()
                it[seeded] = false
            }
            val row = NetworkGenesisTable
                .selectAll()
                .where { NetworkGenesisTable.network eq networkKey }
                .forUpdate()
                .single()
            check(row[NetworkGenesisTable.hash].contentEquals(genesisHash.hexToByteArray())) { "Network genesis identity changed" }
            if (!row[NetworkGenesisTable.seeded]) {
                check(ChainInclusionsTable.selectAll().where { ChainInclusionsTable.network eq networkKey }.empty()) { "Genesis cannot be replaced after ingestion" }
                check(LedgerUtxosTable.selectAll().where { LedgerUtxosTable.networkKey eq networkKey }.empty()) { "Unseeded network already has indexed outputs" }
                LedgerRepository.seedGenesis(networkKey, genesisOutputs)
                NetworkGenesisTable.update({ NetworkGenesisTable.network eq networkKey }) { it[seeded] = true }
                0
            } else if (genesisOutputs.isNotEmpty() &&
                LedgerUtxosTable.selectAll().where { LedgerUtxosTable.networkKey eq networkKey }.empty()
            ) {
                check(
                    (TransactionBatchesTable innerJoin ChainInclusionsTable)
                        .selectAll()
                        .where { ChainInclusionsTable.network eq networkKey }
                        .empty()
                ) {
                    "Genesis outputs are missing after transaction ingestion; controlled index recovery is required"
                }
                check(
                    ChainInclusionsTable
                        .selectAll()
                        .where {
                            (ChainInclusionsTable.network eq networkKey) and (ChainInclusionsTable.complete eq false)
                        }.empty()
                ) { "Genesis recovery is unsafe with incomplete block history" }
                LedgerRepository.seedGenesis(networkKey, genesisOutputs)
                genesisOutputs.size
            } else {
                0
            }
        }
        if (restored > 0) log.info("Restored {} genesis outputs for network {} before transaction ingestion", restored, networkKey)
    }

    private fun lock(network: String): ResultRow {
        require(network.isNotBlank())
        SyncStatesTable.insertIgnore {
            it[SyncStatesTable.network] = network
            it[generation] = 0
            it[status] = "unavailable"
            it[reason] = "Awaiting verified replay from genesis"
            it[completeInclusion] = null
            it[observedSlot] = null
            it[observedHash] = null
        }
        return SyncStatesTable
            .selectAll()
            .where { SyncStatesTable.network eq network }
            .forUpdate()
            .single()
    }

    fun beginSession(networkKey: String): Long {
        val next = transaction {
            val row = lock(networkKey)
            val next = Math.addExact(row[SyncStatesTable.generation], 1L)
            SyncStatesTable.update({ SyncStatesTable.network eq networkKey }) {
                it[generation] = next
                it[status] = "syncing"
                it[reason] = "Re-establishing chain intersection"
            }
            next
        }
        liveWalletGenerations.computeIfPresent(networkKey) { _, generation -> generation.takeIf { it >= next } }
        publish(networkKey, force = true)
        return next
    }

    fun generation(networkKey: String): Long = transaction { lock(networkKey)[SyncStatesTable.generation] }

    fun recordObservedTipHeight(
        networkKey: String,
        tipHeight: Long,
    ) {
        if (tipHeight > 0L) {
            observedTipHeights[networkKey] = tipHeight
        }
    }

    fun observeTip(
        networkKey: String,
        tip: ChainPoint,
        expectedGeneration: Long
    ) {
        val (becameReady, unreadySyncing) = transaction {
            val row = lock(networkKey)
            if (row[SyncStatesTable.generation] != expectedGeneration) {
                throw StaleGenerationException("Discarded stale session observation")
            }
            val complete = row[SyncStatesTable.completeInclusion]?.let(::inclusion)
            val hasComplete = complete?.get(ChainInclusionsTable.complete) == true && complete[ChainInclusionsTable.adopted]
            val caughtUp = complete?.get(ChainInclusionsTable.hash)?.contentEquals(tip.hash.hexToByteArray()) == true && complete[ChainInclusionsTable.slot].toPlainString() == tip.slot
            val nextStatus = if (row[SyncStatesTable.status] in setOf("complete", "syncing")) {
                if (caughtUp) "complete" else "syncing"
            } else {
                row[SyncStatesTable.status]
            }
            SyncStatesTable.update({ SyncStatesTable.network eq networkKey }) {
                it[observedSlot] = tip.slot.toBigDecimal()
                it[observedHash] = tip.hash.hexToByteArray()
                if (row[SyncStatesTable.status] in setOf("complete", "syncing")) {
                    it[status] = nextStatus
                    it[reason] = if (caughtUp) null else "Following adopted chain"
                }
            }
            val becameReady = caughtUp && row[SyncStatesTable.status] in setOf("complete", "syncing")
            val unreadySyncing = nextStatus == "syncing" && !isWalletReady(networkKey, expectedGeneration, nextStatus, hasComplete)
            becameReady to unreadySyncing
        }
        val firstReady = becameReady && markWalletReady(networkKey, expectedGeneration)
        publish(networkKey, force = firstReady, refresh = firstReady, unreadySyncing = unreadySyncing && !firstReady)
    }

    private fun validatePending(pending: PendingBlock): ValidatedBlock {
        val decoded = pending.decoded
        val bytes = decoded.encoded
        val byron = decoded.byronHeader
        val header = decoded.headerDetails
        val hash = byron?.headerHash ?: header?.headerHash ?: decoded.header.hash256()
        val slot = byron?.slot ?: requireNotNull(header).slot
        val height = byron?.blockNumber ?: requireNotNull(header).blockNumber
        val previous = byron?.previousHash ?: header?.previousHash
        check(pending.expectedPoint.hash == hash.toHexString() && pending.expectedPoint.slot == slot.toString()) { "Fetched block does not match requested point" }
        check(decoded.perasCertificate == null) { "Peras content is disabled for this network baseline" }
        check(decoded.leiosCertificate == null || pending.resolvedLeios != null) { "Certified closure is unavailable" }
        check(decoded.leiosCertificate != null || pending.resolvedLeios == null) { "Unexpected certified content" }
        return ValidatedBlock(
            era = pending.era,
            decoded = decoded,
            expectedPoint = pending.expectedPoint,
            resolvedLeios = pending.resolvedLeios,
            bytes = bytes,
            hash = hash,
            slot = slot,
            height = height,
            previous = previous,
        )
    }

    private fun fastCatchupCutoffSlot(observedSlot: BigDecimal?): BigDecimal? {
        if (!fastCatchupEnabled || !archivalPruningEnabled || observedSlot == null) return null
        val retentionSlots =
            Math.addExact(
                Math.multiplyExact(maxOf(archivalRetentionMinutes, inactivityMinutes), 60L),
                FAST_CATCHUP_SAFETY_BUFFER_SLOTS,
            )
        val cutoff = observedSlot.subtract(BigDecimal.valueOf(retentionSlots))
        return if (cutoff > BigDecimal.ZERO) cutoff else null
    }

    private fun canUseFastCatchup(
        block: ValidatedBlock,
        cutoffSlot: BigDecimal?,
    ): Boolean =
        cutoffSlot != null &&
            block.slot.toBigDecimal() < cutoffSlot &&
            block.resolvedLeios == null &&
            block.decoded.leiosCertificate == null &&
            block.decoded.headerDetails?.announcement == null

    fun adopt(
        networkKey: String,
        generation: Long,
        era: Int,
        decoded: DecodedLedgerBlock,
        expectedPoint: ChainPoint,
        resolvedLeios: LeiosContentResolver.Closure? = null
    ) {
        adoptBatch(networkKey, generation, listOf(PendingBlock(era, decoded, expectedPoint, resolvedLeios)))
    }

    fun adoptBatch(
        networkKey: String,
        generation: Long,
        blocks: List<PendingBlock>,
    ) {
        if (blocks.isEmpty()) return
        val validated = blocks.map(::validatePending)
        for (i in 1 until validated.size) {
            check(validated[i].previous?.contentEquals(validated[i - 1].hash) == true) {
                "Block predecessor is not the last complete point"
            }
        }
        val touchedLeiosHashes = LinkedHashSet<String>()
        val (caughtUp, unreadySyncing) = transaction {
            val state = lock(networkKey)
            if (state[SyncStatesTable.generation] != generation) {
                throw StaleGenerationException("Discarded old-generation block fetch")
            }
            val observedSlot = state[SyncStatesTable.observedSlot]
            val observedHash = state[SyncStatesTable.observedHash]
            val fastCutoff =
                if (TransactionManager
                        .current()
                        .db.vendor
                        .equals("postgresql", ignoreCase = true)
                ) {
                    fastCatchupCutoffSlot(observedSlot)
                } else {
                    null
                }

            var currentTip = state[SyncStatesTable.completeInclusion]?.let(::inclusion)
            var index = 0
            var finalCaughtUp = false
            var finalHasComplete = currentTip?.let { it[ChainInclusionsTable.complete] && it[ChainInclusionsTable.adopted] } == true
            var finalStatus = state[SyncStatesTable.status]

            // Check if the leading block already exists (duplicate delivery or partial-failure recovery).
            val firstExisting =
                if (fastCutoff != null && canUseFastCatchup(validated[0], fastCutoff)) {
                    ChainInclusionsTable
                        .selectAll()
                        .where { (ChainInclusionsTable.network eq networkKey) and (ChainInclusionsTable.hash eq validated[0].hash) }
                        .singleOrNull()
                } else {
                    null
                }

            if (fastCutoff != null && firstExisting == null) {
                var fastEnd = 0
                while (fastEnd < validated.size && canUseFastCatchup(validated[fastEnd], fastCutoff)) {
                    fastEnd++
                }
                if (fastEnd > 0) {
                    val fastBlocks = validated.subList(0, fastEnd)
                    val first = fastBlocks.first()
                    if (currentTip != null) {
                        check(first.previous?.contentEquals(currentTip[ChainInclusionsTable.hash]) == true) {
                            "Block predecessor is not the last complete point"
                        }
                    } else {
                        val genesis = NetworkGenesisTable.selectAll().where { NetworkGenesisTable.network eq networkKey }.single()
                        check(first.previous == null || first.previous.contentEquals(genesis[NetworkGenesisTable.hash])) {
                            "Replay must begin at verified genesis"
                        }
                    }

                    // Safe during syncing: on abrupt host crash, ChainSync re-intersects from the last durable checkpoint.
                    val connection = TransactionManager.current().connection.connection as Connection
                    connection.createStatement().use { it.execute("SET LOCAL synchronous_commit = off") }

                    val last = fastBlocks.last()
                    val anchorId = ChainInclusionsTable
                        .insert {
                            it[network] = networkKey
                            it[ChainInclusionsTable.hash] = last.hash
                            it[ChainInclusionsTable.slot] = last.slot.toBigDecimal()
                            it[ChainInclusionsTable.height] = last.height.toBigDecimal()
                            it[previousHash] = last.previous
                            it[ChainInclusionsTable.era] = last.era
                            it[ChainInclusionsTable.header] = ByteArray(0)
                            it[body] = ByteArray(0)
                            it[adopted] = true
                            it[complete] = true
                            it[sourceKind] = "direct"
                            it[archivalPruned] = true
                        }[ChainInclusionsTable.id]
                        .value

                    projector.applyFastCatchupBatch(
                        networkKey,
                        anchorId,
                        fastBlocks.map { Triple(it.height, it.slot, it.decoded) },
                    )

                    if (first.era == QueryTip.ERA_DIJKSTRA && first.previous != null) {
                        val updated =
                            LeiosBlockActivityTable.update({
                                (LeiosBlockActivityTable.network eq networkKey) and
                                    (LeiosBlockActivityTable.blockHash eq first.previous) and
                                    LeiosBlockActivityTable.announcedEbHash.isNotNull() and
                                    (LeiosBlockActivityTable.announcedEbStatus eq "pending")
                            }) {
                                it[announcedEbStatus] = "uncertified"
                                it[announcedEbTxCount] = null
                                it[announcedEbTxBytes] = null
                                it[certifiedByBlockHash] = null
                                it[certifiedAtSlot] = null
                            }
                        if (updated > 0) {
                            touchedLeiosHashes.add(first.previous.toHexString())
                        }
                    }

                    val fastCaughtUp = observedHash?.contentEquals(last.hash) == true && observedSlot == last.slot.toBigDecimal()
                    val nextStatus = if (fastCaughtUp) "complete" else "syncing"
                    SyncStatesTable.update({ SyncStatesTable.network eq networkKey }) {
                        it[completeInclusion] = anchorId
                        it[status] = nextStatus
                        it[reason] = null
                    }
                    finalCaughtUp = fastCaughtUp
                    finalHasComplete = true
                    finalStatus = nextStatus
                    currentTip = if (fastEnd < validated.size) inclusion(anchorId) else null
                    index = fastEnd
                }
            }

            while (index < validated.size) {
                val block = validated[index++]
                val outcome =
                    adoptFullBlockInTransaction(
                        networkKey = networkKey,
                        generation = generation,
                        block = block,
                        currentTip = currentTip,
                        currentStatus = finalStatus,
                        observedHash = observedHash,
                        observedSlot = observedSlot,
                        touchedLeiosHashes = touchedLeiosHashes,
                    )
                if (outcome.shortCircuitDuplicate) {
                    return@transaction false to (finalStatus == "syncing" && !isWalletReady(networkKey, generation, finalStatus, finalHasComplete))
                }
                finalCaughtUp = outcome.caughtUp
                finalHasComplete = true
                finalStatus = outcome.nextStatus
                currentTip = if (index < validated.size) inclusion(outcome.inclusionId) else null
            }

            finalCaughtUp to (!finalCaughtUp && !isWalletReady(networkKey, generation, finalStatus, hasComplete = finalHasComplete))
        }
        if (caughtUp) markWalletReady(networkKey, generation)
        val confirmedTxIds = ArrayList<String>()
        for (block in validated) {
            for (tx in block.decoded.transactions) {
                confirmedTxIds.add(tx.parent.bodyId.toHexString())
            }
            block.resolvedLeios?.entries?.forEach { entry ->
                confirmedTxIds.add(
                    entry.batch.parent.bodyId
                        .toHexString()
                )
            }
        }
        walletLedger.confirmed(networkKey, validated.last().slot, confirmedTxIds)
        publish(networkKey, refresh = true, unreadySyncing = unreadySyncing)
        if (touchedLeiosHashes.isNotEmpty()) {
            leiosActivityListener?.onActivityChanged(networkKey, touchedLeiosHashes.toList(), caughtUp)
        }
    }

    private data class FullAdoptionOutcome(
        val inclusionId: Long,
        val caughtUp: Boolean,
        val nextStatus: String,
        val shortCircuitDuplicate: Boolean = false,
    )

    private fun adoptFullBlockInTransaction(
        networkKey: String,
        generation: Long,
        block: ValidatedBlock,
        currentTip: ResultRow?,
        currentStatus: String,
        observedHash: ByteArray?,
        observedSlot: BigDecimal?,
        touchedLeiosHashes: MutableSet<String>,
    ): FullAdoptionOutcome {
        val decoded = block.decoded
        val bytes = block.bytes
        val header = decoded.headerDetails
        val hash = block.hash
        val slot = block.slot
        val height = block.height
        val previous = block.previous
        val resolvedLeios = block.resolvedLeios

        val existing = ChainInclusionsTable.selectAll().where { (ChainInclusionsTable.network eq networkKey) and (ChainInclusionsTable.hash eq hash) }.singleOrNull()
        if (existing != null) {
            val existingHeader = existing[ChainInclusionsTable.header]
            val existingBody = existing[ChainInclusionsTable.body]
            val compacted = existingHeader.isEmpty() && existingBody.isEmpty()
            if (!compacted) {
                check(existingHeader.contentEquals(decoded.header.rawBytes()) && existingBody.contentEquals(bytes)) { "Conflicting bytes for existing block identity" }
            }
            if (existing[ChainInclusionsTable.adopted] && existing[ChainInclusionsTable.complete]) {
                return FullAdoptionOutcome(existing[ChainInclusionsTable.id].value, caughtUp = false, nextStatus = currentStatus, shortCircuitDuplicate = true)
            }
        }
        if (currentTip != null) {
            check(previous?.contentEquals(currentTip[ChainInclusionsTable.hash]) == true) { "Block predecessor is not the last complete point" }
        } else {
            val genesis = NetworkGenesisTable.selectAll().where { NetworkGenesisTable.network eq networkKey }.single()
            check(previous == null || previous.contentEquals(genesis[NetworkGenesisTable.hash])) { "Replay must begin at verified genesis" }
        }
        if (resolvedLeios != null) {
            val announcing = requireNotNull(currentTip) { "Certified block has no indexed predecessor" }
            val announcement = LeiosAnnouncementsTable.selectAll().where { LeiosAnnouncementsTable.inclusion eq announcing[ChainInclusionsTable.id].value }.singleOrNull()
                ?: throw IllegalStateException("Certified predecessor announcement missing")
            check(announcement[LeiosAnnouncementsTable.hash].contentEquals(resolvedLeios.ebHash)) { "Certified closure does not match predecessor announcement" }
        }
        val id = existing?.get(ChainInclusionsTable.id)?.value ?: ChainInclusionsTable
            .insert {
                it[network] = networkKey
                it[ChainInclusionsTable.hash] = hash
                it[ChainInclusionsTable.slot] = slot.toBigDecimal()
                it[ChainInclusionsTable.height] = height.toBigDecimal()
                it[previousHash] = previous
                it[ChainInclusionsTable.era] = block.era
                it[ChainInclusionsTable.header] = decoded.header.rawBytes()
                it[body] = bytes
                it[adopted] = true
                it[complete] = false
                it[sourceKind] = if (resolvedLeios == null) "direct" else "direct+endorsed"
            }[ChainInclusionsTable.id]
            .value
        if (existing != null) {
            ReversibleChangesTable.deleteWhere { ReversibleChangesTable.inclusion eq id }
            ChainInclusionsTable.update({ ChainInclusionsTable.id eq id }) { it[adopted] = true }
        }
        header?.announcement?.let { announcement ->
            if (LeiosAnnouncementsTable.selectAll().where { LeiosAnnouncementsTable.inclusion eq id }.empty()) {
                LeiosAnnouncementsTable.insert {
                    it[LeiosAnnouncementsTable.inclusion] = id
                    it[LeiosAnnouncementsTable.hash] = announcement.hash
                    it[size] = announcement.size.toBigDecimal()
                    it[raw] = header.body.rawBytes()
                }
            }
        }
        var ordinal = 0
        val context = LedgerRepository.ProjectionContext(networkKey, id, height.toBigDecimal(), slot.toBigDecimal(), isNewInclusion = existing == null)
        // Musashi applies the predecessor's endorsed closure before this block's direct sequence.
        resolvedLeios?.let { closure ->
            val certification = LeiosCertificationsTable
                .select(LeiosCertificationsTable.id)
                .where { LeiosCertificationsTable.inclusion eq id }
                .singleOrNull()
                ?.get(LeiosCertificationsTable.id)
                ?.value
                ?: LeiosCertificationsTable
                    .insert {
                        it[LeiosCertificationsTable.inclusion] = id
                        it[announcementHash] = closure.ebHash
                        it[raw] = requireNotNull(decoded.leiosCertificate).rawBytes()
                        it[complete] = true
                    }[LeiosCertificationsTable.id]
                    .value
            val existingPositions = LeiosContentReferencesTable
                .select(LeiosContentReferencesTable.position)
                .where { LeiosContentReferencesTable.certification eq certification }
                .map { it[LeiosContentReferencesTable.position] }
                .toSet()
            val missing = closure.entries.mapIndexedNotNull { position, entry ->
                val batch = projector.apply(context, entry.batch, position, "endorsed", ordinal++, entry.fullTransactionHash)
                if (position in existingPositions) null else Triple(position, entry, batch)
            }
            missing.chunked(256).forEach { rows ->
                LeiosContentReferencesTable.batchInsert(rows, useMultiRowValues = true, shouldReturnGeneratedValues = false) { (position, entry, batch) ->
                    this[LeiosContentReferencesTable.id] = nextReferenceId
                    this[LeiosContentReferencesTable.certification] = certification
                    this[LeiosContentReferencesTable.position] = position
                    this[LeiosContentReferencesTable.fullHash] = entry.fullTransactionHash
                    this[LeiosContentReferencesTable.size] = entry.size.toBigDecimal()
                    this[LeiosContentReferencesTable.batch] = batch
                }
            }
        }
        decoded.transactions.forEachIndexed { position, batch -> projector.apply(context, batch, position, "direct", ordinal++) }
        projector.flushHistory(context)
        if (block.era == QueryTip.ERA_DIJKSTRA && header != null) {
            recordLeiosBlockActivity(
                networkKey = networkKey,
                hash = hash,
                previous = previous,
                slot = slot,
                height = height,
                poolId = Blake2b.hash224(header.issuerVkey).toHexString(),
                announcement = header.announcement,
                resolvedLeios = resolvedLeios,
                directTxCount = decoded.transactions.size,
                touchedLeiosHashes = touchedLeiosHashes,
            )
        }
        ChainInclusionsTable.update({ ChainInclusionsTable.id eq id }) { it[complete] = true }
        val caughtUp = observedHash?.contentEquals(hash) == true && observedSlot == slot.toBigDecimal()
        val nextStatus = if (caughtUp) "complete" else "syncing"
        SyncStatesTable.update({ SyncStatesTable.network eq networkKey }) {
            it[completeInclusion] = id
            it[status] = nextStatus
            it[reason] = null
        }
        return FullAdoptionOutcome(id, caughtUp, nextStatus)
    }

    class ReplayRequiredException : IllegalStateException("Re-establish intersection from complete retained history")

    class StaleGenerationException(
        message: String
    ) : IllegalStateException(message)

    fun rollback(
        networkKey: String,
        point: ChainPoint?,
        expectedGeneration: Long
    ): Long {
        val rolledBackLeiosHashes = LinkedHashSet<String>()
        val outcome =
            try {
                transaction {
                    val state = lock(networkKey)
                    if (state[SyncStatesTable.generation] != expectedGeneration) {
                        throw StaleGenerationException("Discarded stale session rollback")
                    }
                    val next = Math.addExact(state[SyncStatesTable.generation], 1)
                    val target = point?.let { p ->
                        ChainInclusionsTable
                            .select(ChainInclusionsTable.id)
                            .where {
                                (ChainInclusionsTable.network eq networkKey) and
                                    (ChainInclusionsTable.hash eq p.hash.hexToByteArray()) and
                                    (ChainInclusionsTable.slot eq p.slot.toBigDecimal()) and
                                    ChainInclusionsTable.adopted
                            }.singleOrNull()
                    }
                    if (point != null && target == null) {
                        SyncStatesTable.update({ SyncStatesTable.network eq networkKey }) {
                            it[SyncStatesTable.generation] = next
                            it[status] = "unavailable"
                            it[reason] = "Rollback point outside retained history; verified replay required"
                        }
                        return@transaction next to true
                    }
                    var current = state[SyncStatesTable.completeInclusion]?.let { id ->
                        ChainInclusionsTable
                            .select(
                                ChainInclusionsTable.id,
                                ChainInclusionsTable.previousHash,
                                ChainInclusionsTable.hash,
                                ChainInclusionsTable.era,
                            ).where { ChainInclusionsTable.id eq id }
                            .single()
                    }
                    val targetId = target?.get(ChainInclusionsTable.id)?.value
                    while (current != null && current[ChainInclusionsTable.id].value != targetId) {
                        val id = current[ChainInclusionsTable.id].value
                        val rolledBackHash = current[ChainInclusionsTable.hash]
                        val rolledBackEra = current[ChainInclusionsTable.era]
                        val previous = current[ChainInclusionsTable.previousHash]
                        LedgerRepository.rollbackProjection(networkKey, id)
                        ReversibleChangesTable.selectAll().where { ReversibleChangesTable.inclusion eq id }.orderBy(ReversibleChangesTable.sequence, SortOrder.DESC).forEach { change ->
                            val family = change[ReversibleChangesTable.family]
                            val key = change[ReversibleChangesTable.key]
                            DerivedAccountGovernanceStatesTable.deleteWhere { (network eq networkKey) and (DerivedAccountGovernanceStatesTable.family eq family) and (DerivedAccountGovernanceStatesTable.key eq key) }
                            change[ReversibleChangesTable.priorValue]?.let { value ->
                                DerivedAccountGovernanceStatesTable.insert {
                                    it[network] = networkKey
                                    it[DerivedAccountGovernanceStatesTable.family] = family
                                    it[DerivedAccountGovernanceStatesTable.key] = key
                                    it[DerivedAccountGovernanceStatesTable.value] = value
                                    it[inclusion] = requireNotNull(change[ReversibleChangesTable.priorInclusion])
                                    it[member] = change[ReversibleChangesTable.priorMember]
                                }
                            }
                        }
                        if (rolledBackEra == QueryTip.ERA_DIJKSTRA) {
                            rollbackLeiosBlockActivity(networkKey, rolledBackHash, previous, rolledBackLeiosHashes)
                        }
                        ChainInclusionsTable.update({ ChainInclusionsTable.id eq id }) {
                            it[complete] = false
                            it[adopted] = false
                        }
                        current = previous?.let { hash ->
                            ChainInclusionsTable
                                .select(
                                    ChainInclusionsTable.id,
                                    ChainInclusionsTable.previousHash,
                                    ChainInclusionsTable.hash,
                                    ChainInclusionsTable.era,
                                ).where { (ChainInclusionsTable.network eq networkKey) and (ChainInclusionsTable.hash eq hash) and ChainInclusionsTable.adopted }
                                .singleOrNull()
                        }
                    }
                    check(targetId == null || current != null) { "Rollback ancestry is incomplete" }
                    SyncStatesTable.update({ SyncStatesTable.network eq networkKey }) {
                        it[SyncStatesTable.generation] = next
                        it[completeInclusion] = targetId
                        it[status] = "syncing"
                        it[reason] = "Rolled back; awaiting adopted continuation"
                    }
                    next to false
                }
            } catch (_: LedgerRepository.PrunedRollbackHistoryException) {
                transaction {
                    val state = lock(networkKey)
                    if (state[SyncStatesTable.generation] != expectedGeneration) {
                        throw StaleGenerationException("Discarded stale session rollback")
                    }
                    val next = Math.addExact(state[SyncStatesTable.generation], 1)
                    SyncStatesTable.update({ SyncStatesTable.network eq networkKey }) {
                        it[SyncStatesTable.generation] = next
                        it[status] = "unavailable"
                        it[reason] = "Rollback crossed pruned spent-UTxO history; verified replay required"
                    }
                    next to true
                }
            }
        val wasWalletReady = liveWalletGenerations.remove(networkKey, expectedGeneration)
        if (wasWalletReady) {
            refreshWallet()
        }
        publish(networkKey, force = true)
        if (rolledBackLeiosHashes.isNotEmpty()) {
            leiosActivityListener?.onActivityChanged(networkKey, rolledBackLeiosHashes.toList(), caughtUp = true)
        }
        if (outcome.second) throw ReplayRequiredException()
        walletLedger.rollback(networkKey, point?.slot?.toBigInteger())
        return outcome.first
    }

    fun boundaryFailure(
        networkKey: String,
        reason: String,
        expectedGeneration: Long
    ) {
        val changed = transaction {
            val state = lock(networkKey)
            if (state[SyncStatesTable.generation] != expectedGeneration) return@transaction false
            SyncStatesTable.update({ SyncStatesTable.network eq networkKey }) {
                it[generation] = Math.addExact(expectedGeneration, 1L)
                it[status] = "incomplete"
                it[SyncStatesTable.reason] = reason.take(240)
            }
            true
        }
        if (changed) {
            liveWalletGenerations.remove(networkKey, expectedGeneration)
            publish(networkKey, force = true)
        }
    }

    fun endSession(
        networkKey: String,
        expectedGeneration: Long
    ) {
        val changed = transaction {
            val state = lock(networkKey)
            if (state[SyncStatesTable.generation] != expectedGeneration) return@transaction false
            SyncStatesTable.update({ SyncStatesTable.network eq networkKey }) {
                it[generation] = Math.addExact(expectedGeneration, 1L)
                it[status] = "stale"
                it[reason] = "Chain session ended"
            }
            true
        }
        if (changed) {
            liveWalletGenerations.remove(networkKey, expectedGeneration)
            publish(networkKey, force = true)
        }
    }

    data class AnnouncedClosure(
        val slot: Long,
        val hash: ByteArray,
        val size: Long
    )

    fun announcedClosure(
        networkKey: String,
        previousHash: String
    ): AnnouncedClosure? =
        transaction {
            (LeiosAnnouncementsTable innerJoin ChainInclusionsTable)
                .select(ChainInclusionsTable.slot, LeiosAnnouncementsTable.hash, LeiosAnnouncementsTable.size)
                .where {
                    (ChainInclusionsTable.network eq networkKey) and
                        (ChainInclusionsTable.hash eq previousHash.hexToByteArray()) and ChainInclusionsTable.adopted
                }.singleOrNull()
                ?.let {
                    AnnouncedClosure(it[ChainInclusionsTable.slot].longValueExact(), it[LeiosAnnouncementsTable.hash], it[LeiosAnnouncementsTable.size].longValueExact())
                }
        }

    fun intersectionPoints(networkKey: String): List<ChainPoint> =
        transaction {
            ChainInclusionsTable
                .select(ChainInclusionsTable.slot, ChainInclusionsTable.hash)
                .where { (ChainInclusionsTable.network eq networkKey) and ChainInclusionsTable.adopted and ChainInclusionsTable.complete }
                .orderBy(ChainInclusionsTable.slot to SortOrder.DESC, ChainInclusionsTable.id to SortOrder.DESC)
                .limit(64)
                .map { point(it) }
        }

    data class WalletIndexState(
        val readState: ChainReadState,
        val lastCompleteHeight: Long?,
    )

    fun walletIndexState(networkKey: String): WalletIndexState =
        transaction {
            val state = SyncStatesTable
                .selectAll()
                .where { SyncStatesTable.network eq networkKey }
                .singleOrNull()
            val complete = state?.get(SyncStatesTable.completeInclusion)?.let(::inclusion)
            WalletIndexState(
                readState = readState(networkKey, state, complete),
                lastCompleteHeight = complete?.get(ChainInclusionsTable.height)?.longValueExact(),
            )
        }

    fun status(networkKey: String): ChainReadState =
        transaction {
            val state = SyncStatesTable
                .selectAll()
                .where { SyncStatesTable.network eq networkKey }
                .forUpdate()
                .singleOrNull()
            readState(networkKey, state)
        }

    /** Called with the network sync-state row locked, including coherent wallet snapshot reads. */
    fun readState(
        networkKey: String,
        state: ResultRow?
    ): ChainReadState = readState(networkKey, state, state?.get(SyncStatesTable.completeInclusion)?.let(::inclusion))

    private fun readState(
        networkKey: String,
        state: ResultRow?,
        complete: ResultRow?
    ): ChainReadState {
        if (state == null) return ChainReadState(networkKey, "unavailable", "No verified indexed coverage", null, null, false, "0")
        val observed = state[SyncStatesTable.observedHash]?.let { ChainPoint(requireNotNull(state[SyncStatesTable.observedSlot]).toPlainString(), it.toHexString()) }
        val generation = state[SyncStatesTable.generation]
        val ready = isWalletReady(
            networkKey,
            generation,
            state[SyncStatesTable.status],
            complete?.get(ChainInclusionsTable.complete) == true && complete[ChainInclusionsTable.adopted]
        )
        val syncedHeight = complete?.get(ChainInclusionsTable.height)?.longValueExact()
        val tipHeight =
            observedTipHeights[networkKey]?.let { maxOf(it, syncedHeight ?: 0L) }
                ?: syncedHeight?.takeIf { state[SyncStatesTable.status] == "complete" }
        return ChainReadState(
            networkKey,
            state[SyncStatesTable.status],
            state[SyncStatesTable.reason],
            observed,
            complete?.let(::point),
            ready,
            generation.toString(),
            syncedHeight,
            tipHeight,
        )
    }

    /** The caller holds the network sync row lock; this never opens another connection. */
    fun isWalletReady(
        networkKey: String,
        generation: Long,
        status: String,
        hasComplete: Boolean
    ): Boolean = liveWalletGenerations[networkKey] == generation && hasComplete && status in setOf("complete", "syncing")

    fun refreshWallet() {
        try {
            walletRefresh.update { (it ?: 0L) + 1L }
        } catch (failure: Exception) {
            log.warn("Unable to request wallet refresh after committed state change", failure)
        }
    }

    private fun markWalletReady(
        network: String,
        generation: Long
    ): Boolean =
        transaction {
            val state = lock(network)
            if (state[SyncStatesTable.generation] != generation || state[SyncStatesTable.status] !in setOf("complete", "syncing")) return@transaction false
            val complete = state[SyncStatesTable.completeInclusion]?.let(::inclusion) ?: return@transaction false
            if (!complete[ChainInclusionsTable.complete] || !complete[ChainInclusionsTable.adopted]) return@transaction false
            liveWalletGenerations.put(network, generation) != generation
        }

    private fun recordLeiosBlockActivity(
        networkKey: String,
        hash: ByteArray,
        previous: ByteArray?,
        slot: BigInteger,
        height: BigInteger,
        poolId: String,
        announcement: com.swiftmako.jormanager.model.DecodedEbAnnouncement?,
        resolvedLeios: LeiosContentResolver.Closure?,
        directTxCount: Int,
        touchedLeiosHashes: MutableSet<String>,
    ) {
        val certTxCount = resolvedLeios?.entries?.size
        val certTxBytes = resolvedLeios?.entries?.sumOf { it.size }
        var certifiedProducerPoolId: String? = null

        if (previous != null) {
            val prevRow =
                LeiosBlockActivityTable
                    .select(
                        LeiosBlockActivityTable.id,
                        LeiosBlockActivityTable.poolId,
                        LeiosBlockActivityTable.announcedEbHash,
                    ).where {
                        (LeiosBlockActivityTable.network eq networkKey) and
                            (LeiosBlockActivityTable.blockHash eq previous) and
                            LeiosBlockActivityTable.announcedEbHash.isNotNull()
                    }.singleOrNull()
            if (prevRow != null) {
                val prevId = prevRow[LeiosBlockActivityTable.id].value
                val prevEbHash = prevRow[LeiosBlockActivityTable.announcedEbHash]
                if (resolvedLeios != null && prevEbHash != null && prevEbHash.contentEquals(resolvedLeios.ebHash)) {
                    certifiedProducerPoolId = prevRow[LeiosBlockActivityTable.poolId]
                    LeiosBlockActivityTable.update({ LeiosBlockActivityTable.id eq prevId }) {
                        it[announcedEbStatus] = "certified"
                        it[announcedEbTxCount] = certTxCount
                        it[announcedEbTxBytes] = certTxBytes
                        it[certifiedByBlockHash] = hash
                        it[certifiedAtSlot] = slot.toBigDecimal()
                    }
                    touchedLeiosHashes.add(previous.toHexString())
                } else if (resolvedLeios == null) {
                    LeiosBlockActivityTable.update({ LeiosBlockActivityTable.id eq prevId }) {
                        it[announcedEbStatus] = "uncertified"
                        it[announcedEbTxCount] = null
                        it[announcedEbTxBytes] = null
                        it[certifiedByBlockHash] = null
                        it[certifiedAtSlot] = null
                    }
                    touchedLeiosHashes.add(previous.toHexString())
                }
            }
        }

        if (announcement == null && resolvedLeios == null) return

        val existingRow =
            LeiosBlockActivityTable
                .select(LeiosBlockActivityTable.id)
                .where {
                    (LeiosBlockActivityTable.network eq networkKey) and
                        (LeiosBlockActivityTable.blockHash eq hash)
                }.singleOrNull()
        if (existingRow != null) {
            val rowId = existingRow[LeiosBlockActivityTable.id].value
            LeiosBlockActivityTable.update({ LeiosBlockActivityTable.id eq rowId }) {
                it[previousHash] = previous
                it[LeiosBlockActivityTable.slot] = slot.toBigDecimal()
                it[LeiosBlockActivityTable.height] = height.toBigDecimal()
                it[LeiosBlockActivityTable.poolId] = poolId
                it[announcedEbHash] = announcement?.hash
                it[announcedEbSize] = announcement?.size?.longValueExact()
                it[announcedEbStatus] = if (announcement != null) "pending" else null
                it[announcedEbTxCount] = null
                it[announcedEbTxBytes] = null
                it[certifiedByBlockHash] = null
                it[certifiedAtSlot] = null
                it[certifiedEbHash] = resolvedLeios?.ebHash
                it[certifiedEbTxCount] = certTxCount
                it[certifiedEbTxBytes] = certTxBytes
                it[certifiedEbProducerPoolId] = certifiedProducerPoolId
                it[LeiosBlockActivityTable.directTxCount] = directTxCount
                it[endorsedTxCount] = certTxCount ?: 0
            }
        } else {
            LeiosBlockActivityTable.insert {
                it[network] = networkKey
                it[blockHash] = hash
                it[previousHash] = previous
                it[LeiosBlockActivityTable.slot] = slot.toBigDecimal()
                it[LeiosBlockActivityTable.height] = height.toBigDecimal()
                it[LeiosBlockActivityTable.poolId] = poolId
                it[announcedEbHash] = announcement?.hash
                it[announcedEbSize] = announcement?.size?.longValueExact()
                it[announcedEbStatus] = if (announcement != null) "pending" else null
                it[certifiedEbHash] = resolvedLeios?.ebHash
                it[certifiedEbTxCount] = certTxCount
                it[certifiedEbTxBytes] = certTxBytes
                it[certifiedEbProducerPoolId] = certifiedProducerPoolId
                it[LeiosBlockActivityTable.directTxCount] = directTxCount
                it[endorsedTxCount] = certTxCount ?: 0
            }
        }
        touchedLeiosHashes.add(hash.toHexString())
    }

    private fun rollbackLeiosBlockActivity(
        networkKey: String,
        rolledBackHash: ByteArray,
        previous: ByteArray?,
        rolledBackLeiosHashes: MutableSet<String>,
    ) {
        val deleted =
            LeiosBlockActivityTable.deleteWhere {
                (network eq networkKey) and (blockHash eq rolledBackHash)
            }
        if (deleted > 0) {
            rolledBackLeiosHashes.add(rolledBackHash.toHexString())
        }
        if (previous != null) {
            val reverted =
                LeiosBlockActivityTable.update({
                    (LeiosBlockActivityTable.network eq networkKey) and
                        (LeiosBlockActivityTable.blockHash eq previous) and
                        LeiosBlockActivityTable.announcedEbHash.isNotNull()
                }) {
                    it[announcedEbStatus] = "pending"
                    it[announcedEbTxCount] = null
                    it[announcedEbTxBytes] = null
                    it[certifiedByBlockHash] = null
                    it[certifiedAtSlot] = null
                }
            if (reverted > 0) {
                rolledBackLeiosHashes.add(previous.toHexString())
            }
        }
    }

    private fun inclusion(id: Long): ResultRow =
        ChainInclusionsTable
            .select(
                ChainInclusionsTable.id,
                ChainInclusionsTable.hash,
                ChainInclusionsTable.slot,
                ChainInclusionsTable.height,
                ChainInclusionsTable.adopted,
                ChainInclusionsTable.complete,
            ).where { ChainInclusionsTable.id eq id }
            .single()

    private fun point(row: ResultRow) = ChainPoint(row[ChainInclusionsTable.slot].toPlainString(), row[ChainInclusionsTable.hash].toHexString())

    private fun publish(
        network: String,
        force: Boolean = false,
        refresh: Boolean = false,
        unreadySyncing: Boolean = false,
    ) {
        val now = clock()
        val last = lastProgressNotification[network]
        if (!force && unreadySyncing && last != null && now - last < 500_000_000L) return
        val state = status(network)
        if (!force && !state.walletReady && state.status == "syncing" && last != null && now - last < 500_000_000L) return
        lastProgressNotification[network] = now
        messages.convertAndSend("/topic/messages", SocketResponse.Success("chainstatus", state))
        if (refresh && state.walletReady) refreshWallet()
    }
}
