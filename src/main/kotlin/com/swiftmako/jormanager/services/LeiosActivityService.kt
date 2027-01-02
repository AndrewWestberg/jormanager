package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.controllers.utils.BlockUtils
import com.swiftmako.jormanager.entities.Block
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.BlockLeiosMetadata
import com.swiftmako.jormanager.model.BlockView
import com.swiftmako.jormanager.model.GenesisByron
import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.model.LeiosActivityEntry
import com.swiftmako.jormanager.model.LeiosActivityScopeSummary
import com.swiftmako.jormanager.model.LeiosActivitySnapshot
import com.swiftmako.jormanager.model.LeiosActivitySummary
import com.swiftmako.jormanager.model.LeiosEntryVoteSummary
import com.swiftmako.jormanager.model.LeiosPoolReadinessSummary
import com.swiftmako.jormanager.model.LeiosVoteSummary
import com.swiftmako.jormanager.model.QueryTip
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.DijkstraBlockDecoder
import com.swiftmako.jormanager.repositories.BlockRepository
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.ChainRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.KeyInstallationRepository
import com.swiftmako.jormanager.repositories.LeiosKeyRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.PoolKeyObservationRepository
import com.swiftmako.jormanager.tables.ChainInclusionsTable
import com.swiftmako.jormanager.tables.LeiosAnnouncementsTable
import com.swiftmako.jormanager.tables.LeiosBlockActivityTable
import com.swiftmako.jormanager.tables.LeiosCertificationsTable
import com.swiftmako.jormanager.tables.LeiosContentReferencesTable
import com.swiftmako.jormanager.tables.SyncStatesTable
import com.swiftmako.jormanager.tables.TransactionBatchesTable
import com.swiftmako.jormanager.tracing.LeiosVoteActivityListener
import com.swiftmako.jormanager.utils.Blake2b
import java.math.BigDecimal
import java.sql.Connection
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.data.repository.findByIdOrNull
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.stereotype.Service
import tools.jackson.databind.json.JsonMapper

fun interface LeiosActivityChangeListener {
    fun onActivityChanged(
        networkKey: String,
        touchedBlockHashes: List<String>,
        caughtUp: Boolean,
    )
}

@Service
class LeiosActivityService(
    private val nodeRepository: NodeRepository,
    private val fileRepository: FileRepository,
    private val blockRepository: BlockRepository,
    private val chainRepository: ChainRepository,
    private val cardanoRepository: CardanoRepository,
    private val blockUtils: BlockUtils,
    private val jsonMapper: JsonMapper,
    private val webSocketTemplate: SimpMessagingTemplate,
    private val leiosKeyRepository: LeiosKeyRepository? = null,
    private val keyInstallationRepository: KeyInstallationRepository? = null,
    private val poolKeyObservationRepository: PoolKeyObservationRepository? = null,
    @param:Qualifier("leiosPendingRestartNodeIds")
    private val leiosPendingRestartNodeIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
) : LeiosActivityChangeListener,
    LeiosVoteActivityListener,
    DisposableBean {
    private class PendingBroadcastState {
        val hashes = LinkedHashSet<String>()
        var caughtUp = false
        var pendingVoteRefresh = false
        var scheduled = false
        var delayedPending = false
        var delayGeneration = 0L
    }

    private val log = LoggerFactory.getLogger("LeiosActivityService")
    private val lastBroadcastNanos = ConcurrentHashMap<String, Long>()
    private val startupBackfillTriggered = AtomicBoolean(false)
    private val backfillCompleted = AtomicBoolean(false)
    private val backfillInFlight = AtomicBoolean(false)
    private val backfillAttempts = AtomicInteger(0)
    private val lastBackfillAttemptNanos = AtomicLong(0L)

    private val broadcastJob = SupervisorJob()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val broadcastScope = CoroutineScope(broadcastJob + Dispatchers.IO.limitedParallelism(1))
    private val pendingBroadcasts = ConcurrentHashMap<String, PendingBroadcastState>()

    internal var clock: () -> Long = System::nanoTime
    internal var broadcastDispatcher: (() -> Unit) -> Unit = { task ->
        broadcastScope.launch { task() }
    }
    internal var delayedBroadcastDispatcher: (Long, () -> Unit) -> Unit = { delayMs, task ->
        broadcastScope.launch {
            delay(delayMs)
            task()
        }
    }

    override fun destroy() {
        broadcastJob.cancel()
    }

    @EventListener(ApplicationReadyEvent::class)
    fun backfillOnStartup() {
        startupBackfillTriggered.set(true)
        attemptBackfillSync()
    }

    private fun attemptBackfillSync() {
        if (backfillCompleted.get() || !backfillInFlight.compareAndSet(false, true)) return
        try {
            lastBackfillAttemptNanos.set(clock())
            backfillAttempts.incrementAndGet()
            runCatching {
                val defaultNode = nodeRepository.findDefault() ?: return
                val networkKey = cardanoRepository.networkKey(defaultNode)
                val inserted = backfillFromRetainedInclusions(networkKey)
                backfillCompleted.set(true)
                if (inserted > 0) {
                    log.info("Backfilled {} leios_block_activity row(s) for network {}", inserted, networkKey)
                }
            }.onFailure { e ->
                log.warn("Unable to backfill leios_block_activity (attempt {}/{})", backfillAttempts.get(), MAX_BACKFILL_ATTEMPTS, e)
            }
        } finally {
            backfillInFlight.set(false)
        }
    }

    private fun maybeTriggerBackfillAsync() {
        if (backfillCompleted.get() || backfillInFlight.get()) return
        if (backfillAttempts.get() >= MAX_BACKFILL_ATTEMPTS) return
        val lastAttempt = lastBackfillAttemptNanos.get()
        if (lastAttempt > 0L && clock() - lastAttempt < BACKFILL_RETRY_COOLDOWN_NANOS) return
        broadcastDispatcher {
            attemptBackfillSync()
        }
    }

    fun backfillFromRetainedInclusions(networkKey: String): Int {
        if (!hasExposedDatabase()) return 0

        var lastSlot: BigDecimal? = null
        var lastId: Long? = null
        var totalInserted = 0

        while (true) {
            var chunkLastSlot: BigDecimal? = null
            var chunkLastId: Long? = null
            var chunkEmpty = false

            val chunkInserted =
                transaction {
                    // Serialize with ChainIngestionCoordinator on the per-network sync-state row when present.
                    SyncStatesTable
                        .selectAll()
                        .where { SyncStatesTable.network eq networkKey }
                        .forUpdate()
                        .forEach { _ -> }

                    val prevSlot = lastSlot
                    val prevId = lastId
                    val dijkstraInclusions =
                        ChainInclusionsTable
                            .selectAll()
                            .where {
                                val base =
                                    (ChainInclusionsTable.network eq networkKey) and
                                        (ChainInclusionsTable.era eq QueryTip.ERA_DIJKSTRA) and
                                        ChainInclusionsTable.adopted and
                                        ChainInclusionsTable.complete
                                if (prevSlot != null && prevId != null) {
                                    base and (
                                        (ChainInclusionsTable.slot greater prevSlot) or
                                            ((ChainInclusionsTable.slot eq prevSlot) and (ChainInclusionsTable.id greater prevId))
                                    )
                                } else {
                                    base
                                }
                            }.orderBy(ChainInclusionsTable.slot to SortOrder.ASC, ChainInclusionsTable.id to SortOrder.ASC)
                            .limit(BACKFILL_CHUNK_SIZE)
                            .toList()

                    if (dijkstraInclusions.isEmpty()) {
                        chunkEmpty = true
                        return@transaction 0
                    }

                    val lastRow = dijkstraInclusions.last()
                    chunkLastSlot = lastRow[ChainInclusionsTable.slot]
                    chunkLastId = lastRow[ChainInclusionsTable.id].value

                    val inclusionIds = dijkstraInclusions.map { it[ChainInclusionsTable.id].value }
                    val announcementsByInclusion =
                        LeiosAnnouncementsTable
                            .selectAll()
                            .where { LeiosAnnouncementsTable.inclusion inList inclusionIds }
                            .associateBy { it[LeiosAnnouncementsTable.inclusion] }
                    val certificationsByInclusion =
                        LeiosCertificationsTable
                            .selectAll()
                            .where { LeiosCertificationsTable.inclusion inList inclusionIds }
                            .associateBy { it[LeiosCertificationsTable.inclusion] }

                    val certIds = certificationsByInclusion.values.map { it[LeiosCertificationsTable.id].value }
                    val refsByCert =
                        if (certIds.isEmpty()) {
                            emptyMap()
                        } else {
                            LeiosContentReferencesTable
                                .select(
                                    LeiosContentReferencesTable.certification,
                                    LeiosContentReferencesTable.size,
                                ).where { LeiosContentReferencesTable.certification inList certIds }
                                .groupBy { it[LeiosContentReferencesTable.certification] }
                        }
                    val directCountsByInclusion =
                        TransactionBatchesTable
                            .select(TransactionBatchesTable.inclusion)
                            .where {
                                (TransactionBatchesTable.inclusion inList inclusionIds) and
                                    (TransactionBatchesTable.sourceKind eq "direct")
                            }.groupingBy { it[TransactionBatchesTable.inclusion] }
                            .eachCount()

                    val chunkBlockHashes = dijkstraInclusions.map { it[ChainInclusionsTable.hash] }
                    val existingHashes =
                        LeiosBlockActivityTable
                            .select(LeiosBlockActivityTable.blockHash)
                            .where {
                                (LeiosBlockActivityTable.network eq networkKey) and
                                    (LeiosBlockActivityTable.blockHash inList chunkBlockHashes)
                            }.mapTo(mutableSetOf()) { it[LeiosBlockActivityTable.blockHash].toHexString() }

                    var inserted = 0
                    for (row in dijkstraInclusions) {
                        val inclusionId = row[ChainInclusionsTable.id].value
                        val blockHash = row[ChainInclusionsTable.hash]
                        val blockHashHex = blockHash.toHexString()
                        val previousHash = row[ChainInclusionsTable.previousHash]
                        val slot = row[ChainInclusionsTable.slot]
                        val height = row[ChainInclusionsTable.height]
                        val announcement = announcementsByInclusion[inclusionId]
                        val certification = certificationsByInclusion[inclusionId]
                        val certRefs = certification?.let { refsByCert[it[LeiosCertificationsTable.id].value].orEmpty() }.orEmpty()
                        val certTxCount = if (certification != null) certRefs.size else null
                        val certTxBytes = if (certification != null) certRefs.sumOf { it[LeiosContentReferencesTable.size].longValueExact() } else null

                        var certifiedProducerPoolId: String? = null
                        if (previousHash != null) {
                            val prevRow =
                                LeiosBlockActivityTable
                                    .select(
                                        LeiosBlockActivityTable.id,
                                        LeiosBlockActivityTable.poolId,
                                        LeiosBlockActivityTable.announcedEbHash,
                                        LeiosBlockActivityTable.announcedEbStatus,
                                    ).where {
                                        (LeiosBlockActivityTable.network eq networkKey) and
                                            (LeiosBlockActivityTable.blockHash eq previousHash) and
                                            LeiosBlockActivityTable.announcedEbHash.isNotNull()
                                    }.singleOrNull()
                            if (prevRow != null) {
                                val prevId = prevRow[LeiosBlockActivityTable.id].value
                                val prevEbHash = prevRow[LeiosBlockActivityTable.announcedEbHash]
                                val prevStatus = prevRow[LeiosBlockActivityTable.announcedEbStatus]
                                val matchesCert =
                                    certification != null &&
                                        prevEbHash != null &&
                                        prevEbHash.contentEquals(certification[LeiosCertificationsTable.announcementHash])
                                if (matchesCert) {
                                    certifiedProducerPoolId = prevRow[LeiosBlockActivityTable.poolId]
                                    if (prevStatus == "pending") {
                                        LeiosBlockActivityTable.update({ LeiosBlockActivityTable.id eq prevId }) {
                                            it[announcedEbStatus] = "certified"
                                            it[announcedEbTxCount] = certTxCount
                                            it[announcedEbTxBytes] = certTxBytes
                                            it[certifiedByBlockHash] = blockHash
                                            it[certifiedAtSlot] = slot
                                        }
                                    }
                                } else if (certification == null && prevStatus == "pending") {
                                    LeiosBlockActivityTable.update({ LeiosBlockActivityTable.id eq prevId }) {
                                        it[announcedEbStatus] = "uncertified"
                                        it[announcedEbTxCount] = null
                                        it[announcedEbTxBytes] = null
                                        it[certifiedByBlockHash] = null
                                        it[certifiedAtSlot] = null
                                    }
                                }
                            }
                        }

                        if ((announcement != null || certification != null) && blockHashHex !in existingHashes) {
                            val rawHeader = row[ChainInclusionsTable.header]
                            val poolId =
                                if (rawHeader.isNotEmpty()) {
                                    runCatching {
                                        Blake2b.hash224(DijkstraBlockDecoder.decodeHeader(rawHeader).issuerVkey).toHexString()
                                    }.getOrNull()
                                } else {
                                    null
                                } ?: runCatching {
                                    chainRepository.findBySlot(slot.longValueExact())?.poolId
                                }.getOrNull().orEmpty()

                            LeiosBlockActivityTable.insert {
                                it[network] = networkKey
                                it[LeiosBlockActivityTable.blockHash] = blockHash
                                it[LeiosBlockActivityTable.previousHash] = previousHash
                                it[LeiosBlockActivityTable.slot] = slot
                                it[LeiosBlockActivityTable.height] = height
                                it[LeiosBlockActivityTable.poolId] = poolId
                                it[announcedEbHash] = announcement?.get(LeiosAnnouncementsTable.hash)
                                it[announcedEbSize] = announcement?.get(LeiosAnnouncementsTable.size)?.longValueExact()
                                it[announcedEbStatus] = if (announcement != null) "pending" else null
                                it[certifiedEbHash] = certification?.get(LeiosCertificationsTable.announcementHash)
                                it[certifiedEbTxCount] = certTxCount
                                it[certifiedEbTxBytes] = certTxBytes
                                it[certifiedEbProducerPoolId] = certifiedProducerPoolId
                                it[directTxCount] = directCountsByInclusion[inclusionId] ?: 0
                                it[endorsedTxCount] = certTxCount ?: 0
                            }
                            existingHashes.add(blockHashHex)
                            inserted++
                        }
                    }
                    inserted
                }

            totalInserted += chunkInserted
            if (chunkEmpty) break
            lastSlot = chunkLastSlot
            lastId = chunkLastId
        }

        return totalInserted
    }

    override fun onActivityChanged(
        networkKey: String,
        touchedBlockHashes: List<String>,
        caughtUp: Boolean,
    ) {
        if (touchedBlockHashes.isEmpty()) return
        if (startupBackfillTriggered.get() && !backfillCompleted.get()) {
            maybeTriggerBackfillAsync()
        }

        val state = pendingBroadcasts.computeIfAbsent(networkKey) { PendingBroadcastState() }
        val shouldDispatch =
            synchronized(state) {
                if (state.hashes.size < MAX_PENDING_TOUCHED_HASHES) {
                    for (hash in touchedBlockHashes) {
                        if (state.hashes.size >= MAX_PENDING_TOUCHED_HASHES) break
                        state.hashes.add(hash)
                    }
                }
                if (caughtUp) {
                    state.caughtUp = true
                }

                val throttled = !caughtUp && remainingThrottleMs(networkKey) > 0L
                when {
                    throttled -> false
                    !state.scheduled -> {
                        state.scheduled = true
                        state.delayedPending = false
                        state.delayGeneration++
                        true
                    }
                    caughtUp && state.delayedPending -> {
                        // Preempt a pending delayed vote timer so live caught-up blocks broadcast immediately.
                        state.delayedPending = false
                        state.delayGeneration++
                        true
                    }
                    else -> false
                }
            }

        if (shouldDispatch) {
            dispatchSafe(state) {
                broadcastDispatcher {
                    drainAndBroadcast(networkKey)
                }
            }
        }
    }

    override fun onVotesRecorded(networkKey: String) {
        if (networkKey.isBlank()) return
        val state = pendingBroadcasts.computeIfAbsent(networkKey) { PendingBroadcastState() }
        var dispatchDelayMs: Long? = null
        var generation = 0L
        synchronized(state) {
            state.pendingVoteRefresh = true
            if (!state.scheduled) {
                state.scheduled = true
                val delayMs = remainingThrottleMs(networkKey)
                if (delayMs > 0L) {
                    state.delayedPending = true
                    generation = ++state.delayGeneration
                } else {
                    state.delayedPending = false
                    state.delayGeneration++
                }
                dispatchDelayMs = delayMs
            }
        }
        when (val delayMs = dispatchDelayMs) {
            null -> Unit
            0L ->
                dispatchSafe(state) {
                    broadcastDispatcher { drainAndBroadcast(networkKey) }
                }
            else ->
                dispatchSafe(state) {
                    delayedBroadcastDispatcher(delayMs) {
                        drainAndBroadcast(networkKey, expectedGeneration = generation)
                    }
                }
        }
    }

    private fun remainingThrottleMs(networkKey: String): Long {
        val last = lastBroadcastNanos[networkKey] ?: return 0L
        val elapsed = clock() - last
        return if (elapsed >= BROADCAST_THROTTLE_NANOS) {
            0L
        } else {
            ((BROADCAST_THROTTLE_NANOS - elapsed) / 1_000_000L).coerceAtLeast(1L)
        }
    }

    private fun dispatchSafe(
        state: PendingBroadcastState,
        dispatch: () -> Unit,
    ) {
        try {
            dispatch()
        } catch (e: Throwable) {
            synchronized(state) {
                state.scheduled = false
                state.delayedPending = false
                state.delayGeneration++
            }
            throw e
        }
    }

    private fun drainAndBroadcast(
        networkKey: String,
        expectedGeneration: Long? = null,
    ) {
        val state = pendingBroadcasts[networkKey] ?: return
        while (true) {
            val drainedHashes: List<String>
            val wasCaughtUp: Boolean
            val wasVoteRefresh: Boolean
            synchronized(state) {
                if (expectedGeneration != null && (!state.delayedPending || state.delayGeneration != expectedGeneration)) {
                    return
                }
                state.delayedPending = false
                state.delayGeneration++
                drainedHashes = state.hashes.toList()
                state.hashes.clear()
                wasCaughtUp = state.caughtUp
                state.caughtUp = false
                wasVoteRefresh = state.pendingVoteRefresh
                state.pendingVoteRefresh = false
                if (drainedHashes.isEmpty() && !wasCaughtUp && !wasVoteRefresh) {
                    state.scheduled = false
                    return
                }
            }

            try {
                val defaultNode = runCatching { nodeRepository.findDefault() }.getOrNull()
                val defaultNetworkKey = defaultNode?.let { runCatching { cardanoRepository.networkKey(it) }.getOrNull() }
                if (defaultNetworkKey == networkKey) {
                    if (drainedHashes.isNotEmpty()) {
                        // Re-emit any updated pool blocks so Blocks.vue updates EB status (e.g. pending -> certified) live.
                        runCatching {
                            val metadataByHash = loadMetadataByHashes(networkKey, drainedHashes)
                            if (metadataByHash.isNotEmpty()) {
                                val matchingBlocks = blockRepository.findByHashIn(drainedHashes)
                                matchingBlocks.forEach { block ->
                                    val meta = metadataByHash[block.hash.lowercase()]
                                    if (meta != null) {
                                        webSocketTemplate.convertAndSend(
                                            "/topic/messages",
                                            SocketResponse.Success(type = "block", data = BlockView.from(block, meta)),
                                        )
                                    }
                                }
                            }
                        }.onFailure { e ->
                            log.debug("Skipping live block enrichment push", e)
                        }
                    }

                    lastBroadcastNanos[networkKey] = clock()
                    runCatching {
                        val snapshot = snapshot()
                        webSocketTemplate.convertAndSend(
                            "/topic/messages",
                            SocketResponse.Success(type = "leios_activity", data = snapshot),
                        )
                    }.onFailure { e ->
                        log.debug("Skipping live leios_activity broadcast", e)
                    }
                }
            } finally {
                var scheduleDelayed: Pair<Long, Long>? = null
                val shouldContinue =
                    synchronized(state) {
                        val throttleMs = remainingThrottleMs(networkKey)
                        val readyNow =
                            state.caughtUp ||
                                (state.hashes.isNotEmpty() && throttleMs == 0L) ||
                                (state.pendingVoteRefresh && throttleMs == 0L)
                        when {
                            readyNow -> true
                            state.pendingVoteRefresh -> {
                                state.scheduled = true
                                state.delayedPending = true
                                val nextGen = ++state.delayGeneration
                                scheduleDelayed = throttleMs to nextGen
                                false
                            }
                            else -> {
                                state.scheduled = false
                                state.delayedPending = false
                                false
                            }
                        }
                    }
                val delayed = scheduleDelayed
                if (delayed != null) {
                    dispatchSafe(state) {
                        delayedBroadcastDispatcher(delayed.first) {
                            drainAndBroadcast(networkKey, expectedGeneration = delayed.second)
                        }
                    }
                    return
                }
                if (!shouldContinue) return
            }
        }
    }

    fun enrichBlock(block: Block): BlockView = enrichBlocks(listOf(block)).first()

    fun enrichBlocks(blocks: List<Block>): List<BlockView> {
        if (blocks.isEmpty()) return emptyList()
        val hashes =
            blocks
                .map { it.hash.trim().lowercase() }
                .filter { HEX_64_REGEX.matches(it) }
                .distinct()
        if (hashes.isEmpty() || !hasExposedDatabase()) {
            return blocks.map { BlockView.from(it) }
        }

        val networkKey =
            runCatching {
                nodeRepository.findDefault()?.let(cardanoRepository::networkKey)
            }.getOrNull()
        val metadataByHash =
            runCatching {
                loadMetadataByHashes(networkKey, hashes)
            }.getOrDefault(emptyMap())

        return blocks.map { block ->
            BlockView.from(block, metadataByHash[block.hash.trim().lowercase()])
        }
    }

    fun snapshot(
        requestId: String? = null,
        requestedEpoch: Long? = null,
    ): LeiosActivitySnapshot {
        if (startupBackfillTriggered.get() && !backfillCompleted.get()) {
            maybeTriggerBackfillAsync()
        }
        val defaultNode = nodeRepository.findDefault()
            ?: return emptySnapshot(requestId, null, null, requestedEpoch)
        val networkKey = runCatching { cardanoRepository.networkKey(defaultNode) }.getOrNull()
            ?: return emptySnapshot(requestId, null, null, requestedEpoch)
        val era = runCatching { cardanoRepository.evidence(defaultNode).era }.getOrNull()
        if (!hasExposedDatabase()) {
            return emptySnapshot(requestId, networkKey, era, requestedEpoch)
        }

        val genesisPair = resolveGenesisPair(defaultNode)
        val poolNamesByHash = managedPoolNamesByHash(networkKey)
        val myPoolIds = poolNamesByHash.keys
        // Compute pool readiness OUTSIDE Exposed transaction to prevent nested JPA/Hikari connections.
        val readiness = computePoolReadiness(networkKey, era)
        val currentEpoch =
            genesisPair?.let { (byron, shelley) ->
                runCatching {
                    if (shelley.slotLength > 0L && shelley.epochLength > 0L && blockUtils.getShelleyTransitionEpoch(byron, shelley) >= 0L) {
                        blockUtils.getEpoch(byron, shelley).takeIf { it >= 0L }
                    } else {
                        null
                    }
                }.getOrNull()
            }

        return transaction {
            val (blockMinSlot, blockMaxSlot) = querySlotBounds(networkKey)
            val (voteMinSlot, voteMaxSlot) = queryVoteSlotBounds(networkKey)
            val minSlot = listOfNotNull(blockMinSlot, voteMinSlot).minOrNull()
            val maxSlot = listOfNotNull(blockMaxSlot, voteMaxSlot).maxOrNull()

            val latestBlockActivityEpoch =
                if (genesisPair != null && blockMaxSlot != null) {
                    blockUtils.getEpochAndSlot(genesisPair.first, genesisPair.second, blockMaxSlot).first.takeIf { it >= 0L }
                } else {
                    null
                }
            val latestVoteEpoch =
                if (genesisPair != null && voteMaxSlot != null) {
                    blockUtils.getEpochAndSlot(genesisPair.first, genesisPair.second, voteMaxSlot).first.takeIf { it >= 0L }
                } else {
                    null
                }

            val baseEpochs =
                if (genesisPair != null && minSlot != null && maxSlot != null) {
                    val minEpoch = blockUtils.getEpochAndSlot(genesisPair.first, genesisPair.second, minSlot).first
                    val maxEpoch = blockUtils.getEpochAndSlot(genesisPair.first, genesisPair.second, maxSlot).first
                    if (minEpoch >= 0L && maxEpoch >= minEpoch) {
                        (maxEpoch downTo minEpoch).take(MAX_AVAILABLE_EPOCHS)
                    } else {
                        emptyList()
                    }
                } else {
                    emptyList()
                }
            val availableEpochs =
                if (currentEpoch != null && (baseEpochs.isEmpty() || currentEpoch > baseEpochs.first())) {
                    (listOf(currentEpoch) + baseEpochs).take(MAX_AVAILABLE_EPOCHS)
                } else {
                    baseEpochs
                }

            val summaryEpoch =
                requestedEpoch
                    ?: latestBlockActivityEpoch
                    ?: latestVoteEpoch
                    ?: currentEpoch

            val summaryBounds =
                if (summaryEpoch != null && genesisPair != null) {
                    epochSlotBounds(genesisPair.first, genesisPair.second, summaryEpoch)
                } else {
                    null to null
                }

            val hasInvalidEpochBounds =
                summaryEpoch != null && genesisPair != null && (summaryBounds.first == null || summaryBounds.second == null)

            val (myPoolsSummary, networkSummary) =
                if (hasInvalidEpochBounds) {
                    LeiosActivityScopeSummary() to LeiosActivityScopeSummary()
                } else {
                    queryEpochAggregates(
                        networkKey = networkKey,
                        startSlot = summaryBounds.first,
                        endSlot = summaryBounds.second,
                        myPoolIds = myPoolIds,
                    )
                }

            val myVotesSummary =
                if (hasInvalidEpochBounds) {
                    LeiosVoteSummary()
                } else {
                    queryEpochVoteSummary(
                        networkKey = networkKey,
                        startSlot = summaryBounds.first,
                        endSlot = summaryBounds.second,
                    )
                }

            val recentRows =
                if (requestedEpoch != null) {
                    val startSlot = summaryBounds.first
                    val endSlot = summaryBounds.second
                    if (startSlot != null && endSlot != null) {
                        LeiosBlockActivityTable
                            .selectAll()
                            .where {
                                (LeiosBlockActivityTable.network eq networkKey) and
                                    (LeiosBlockActivityTable.slot greaterEq startSlot.toBigDecimal()) and
                                    (LeiosBlockActivityTable.slot less endSlot.toBigDecimal())
                            }.orderBy(LeiosBlockActivityTable.slot to SortOrder.DESC, LeiosBlockActivityTable.id to SortOrder.DESC)
                            .limit(MAX_RECENT_ENTRIES)
                            .toList()
                    } else {
                        emptyList()
                    }
                } else {
                    LeiosBlockActivityTable
                        .selectAll()
                        .where { LeiosBlockActivityTable.network eq networkKey }
                        .orderBy(LeiosBlockActivityTable.slot to SortOrder.DESC, LeiosBlockActivityTable.id to SortOrder.DESC)
                        .limit(MAX_RECENT_ENTRIES)
                        .toList()
                }

            val votesByEbHash =
                queryVotesByEbHashes(
                    networkKey = networkKey,
                    ebHashes = recentRows.mapNotNull { it[LeiosBlockActivityTable.announcedEbHash] },
                )

            val recentEntries =
                recentRows.map { row ->
                    val slot = row[LeiosBlockActivityTable.slot].longValueExact()
                    val (epoch, slotInEpoch) =
                        genesisPair?.let { (byron, shelley) ->
                            blockUtils.getEpochAndSlot(byron, shelley, slot)
                        } ?: (-1L to -1L)
                    val timestamp =
                        genesisPair
                            ?.let { (byron, shelley) ->
                                blockUtils.slotToTimestamp(byron, shelley, slot)
                            }.orEmpty()
                    val normalizedPool = row[LeiosBlockActivityTable.poolId].lowercase()
                    val poolName = poolNamesByHash[normalizedPool]
                    val metadata = row.toBlockLeiosMetadata()
                    LeiosActivityEntry(
                        slot = slot,
                        epoch = epoch,
                        slotInEpoch = slotInEpoch,
                        at = timestamp,
                        height = row[LeiosBlockActivityTable.height].longValueExact(),
                        blockHash = row[LeiosBlockActivityTable.blockHash].toHexString(),
                        poolId = normalizedPool,
                        poolName = poolName,
                        isMine = poolName != null,
                        leios = metadata,
                        myVotes = metadata.announcedEbHash?.let { votesByEbHash[it] },
                    )
                }

            LeiosActivitySnapshot(
                requestId = requestId,
                requestedEpoch = requestedEpoch,
                networkKey = networkKey,
                era = era,
                currentEpoch = currentEpoch,
                readiness = readiness,
                availableEpochs = availableEpochs,
                summary =
                    LeiosActivitySummary(
                        epoch = summaryEpoch,
                        myPools = myPoolsSummary,
                        network = networkSummary,
                        myVotes = myVotesSummary,
                    ),
                recent = recentEntries,
            )
        }
    }

    private fun querySlotBounds(networkKey: String): Pair<Long?, Long?> {
        val connection = TransactionManager.current().connection.connection as Connection
        val sql = "SELECT MIN(slot), MAX(slot) FROM leios_block_activity WHERE network_key = ?"
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, networkKey)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null to null
                val minVal = rs.getBigDecimal(1)?.longValueExact()
                val maxVal = rs.getBigDecimal(2)?.longValueExact()
                return minVal to maxVal
            }
        }
    }

    private fun queryVoteSlotBounds(networkKey: String): Pair<Long?, Long?> =
        runCatching {
            val connection = TransactionManager.current().connection.connection as Connection
            val sql = "SELECT MIN(slot), MAX(slot) FROM leios_vote_activity WHERE network_key = ?"
            connection.prepareStatement(sql).use { stmt ->
                stmt.setString(1, networkKey)
                stmt.executeQuery().use { rs ->
                    if (!rs.next()) return@runCatching null to null
                    val minVal = rs.getBigDecimal(1)?.longValueExact()
                    val maxVal = rs.getBigDecimal(2)?.longValueExact()
                    minVal to maxVal
                }
            }
        }.getOrDefault(null to null)

    private fun queryEpochVoteSummary(
        networkKey: String,
        startSlot: Long?,
        endSlot: Long?,
    ): LeiosVoteSummary =
        runCatching {
            val connection = TransactionManager.current().connection.connection as Connection
            val groupSql =
                buildString {
                    append(
                        """
                        SELECT outcome, reason, COUNT(*), MAX(slot), MAX(observed_at)
                        FROM leios_vote_activity
                        WHERE network_key = ?
                        """.trimIndent(),
                    )
                    if (startSlot != null && endSlot != null) {
                        append(" AND slot >= ? AND slot < ?")
                    }
                    append(" GROUP BY outcome, reason")
                }

            var votesCast = 0
            var votesSkipped = 0
            val skipReasons = LinkedHashMap<String, Int>()
            var lastVoteInstant: Instant? = null
            var lastVoteSlot: Long? = null

            connection.prepareStatement(groupSql).use { stmt ->
                stmt.setString(1, networkKey)
                if (startSlot != null && endSlot != null) {
                    stmt.setBigDecimal(2, BigDecimal.valueOf(startSlot))
                    stmt.setBigDecimal(3, BigDecimal.valueOf(endSlot))
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val outcome = rs.getString(1).orEmpty()
                        val reason = rs.getString(2)?.trim()?.ifBlank { "unknown" } ?: "unknown"
                        val count = rs.getInt(3)
                        val maxSlot = rs.getBigDecimal(4)?.longValueExact()
                        val maxObservedAt = rs.getTimestamp(5)?.toInstant()
                        when (outcome) {
                            "voted" -> {
                                votesCast += count
                                if (maxSlot != null && (lastVoteSlot == null || maxSlot > lastVoteSlot!!)) {
                                    lastVoteSlot = maxSlot
                                }
                                if (maxObservedAt != null && (lastVoteInstant == null || maxObservedAt.isAfter(lastVoteInstant))) {
                                    lastVoteInstant = maxObservedAt
                                }
                            }

                            "not_voted" -> {
                                votesSkipped += count
                                skipReasons[reason] = (skipReasons[reason] ?: 0) + count
                            }
                        }
                    }
                }
            }

            val distinctEbsVoted =
                if (votesCast > 0) {
                    val distinctSql =
                        buildString {
                            append(
                                """
                                SELECT COUNT(DISTINCT eb_hash)
                                FROM leios_vote_activity
                                WHERE network_key = ? AND outcome = 'voted'
                                """.trimIndent(),
                            )
                            if (startSlot != null && endSlot != null) {
                                append(" AND slot >= ? AND slot < ?")
                            }
                        }
                    connection.prepareStatement(distinctSql).use { stmt ->
                        stmt.setString(1, networkKey)
                        if (startSlot != null && endSlot != null) {
                            stmt.setBigDecimal(2, BigDecimal.valueOf(startSlot))
                            stmt.setBigDecimal(3, BigDecimal.valueOf(endSlot))
                        }
                        stmt.executeQuery().use { rs ->
                            if (rs.next()) rs.getInt(1) else 0
                        }
                    }
                } else {
                    0
                }

            LeiosVoteSummary(
                votesCast = votesCast,
                distinctEbsVoted = distinctEbsVoted,
                votesSkipped = votesSkipped,
                skipReasons = skipReasons,
                lastVoteAt = lastVoteInstant?.toString(),
                lastVoteSlot = lastVoteSlot,
            )
        }.getOrDefault(LeiosVoteSummary())

    private fun queryVotesByEbHashes(
        networkKey: String,
        ebHashes: List<ByteArray>,
    ): Map<String, LeiosEntryVoteSummary> {
        if (ebHashes.isEmpty()) return emptyMap()
        // Deduplicate by hex content (ByteArray.distinct() uses reference equality).
        val uniqueByHex = LinkedHashMap<String, ByteArray>(ebHashes.size)
        for (bytes in ebHashes) {
            uniqueByHex.putIfAbsent(bytes.toHexString(), bytes)
        }
        if (uniqueByHex.isEmpty()) return emptyMap()

        class VoteAccumulator {
            var votesCast = 0
            val seats = sortedSetOf<Long>()
            var votesSkipped = 0
            val skipReasons = sortedSetOf<String>()
            val nodeNames = sortedSetOf<String>()
        }

        return runCatching {
            val connection = TransactionManager.current().connection.connection as Connection
            val accByEb = LinkedHashMap<String, VoteAccumulator>()
            for (chunk in uniqueByHex.values.toList().chunked(VOTE_LOOKUP_CHUNK_SIZE)) {
                val placeholders = chunk.joinToString(",") { "?" }
                val sql =
                    """
                    SELECT eb_hash, outcome, seat, reason, node_name
                    FROM leios_vote_activity
                    WHERE network_key = ? AND eb_hash IN ($placeholders)
                    """.trimIndent()
                connection.prepareStatement(sql).use { stmt ->
                    stmt.setString(1, networkKey)
                    chunk.forEachIndexed { idx, bytes ->
                        stmt.setBytes(idx + 2, bytes)
                    }
                    stmt.executeQuery().use { rs ->
                        while (rs.next()) {
                            val ebHex = rs.getBytes(1)?.toHexString() ?: continue
                            val outcome = rs.getString(2).orEmpty()
                            val seat = rs.getLong(3)
                            val reason = rs.getString(4)?.trim()?.takeIf { it.isNotEmpty() }
                            val nodeName = rs.getString(5)?.trim()?.takeIf { it.isNotEmpty() }
                            val acc = accByEb.computeIfAbsent(ebHex) { VoteAccumulator() }
                            if (nodeName != null) {
                                acc.nodeNames.add(nodeName)
                            }
                            when (outcome) {
                                "voted" -> {
                                    acc.votesCast++
                                    if (seat >= 0L) {
                                        acc.seats.add(seat)
                                    }
                                }

                                "not_voted" -> {
                                    acc.votesSkipped++
                                    acc.skipReasons.add(reason ?: "unknown")
                                }
                            }
                        }
                    }
                }
            }
            accByEb.mapValues { (_, acc) ->
                LeiosEntryVoteSummary(
                    votesCast = acc.votesCast,
                    seats = acc.seats.toList(),
                    votesSkipped = acc.votesSkipped,
                    skipReasons = acc.skipReasons.toList(),
                    nodeNames = acc.nodeNames.toList(),
                )
            }
        }.getOrDefault(emptyMap())
    }

    private fun computePoolReadiness(
        networkKey: String,
        era: String?,
    ): LeiosPoolReadinessSummary? {
        if (!era.equals("dijkstra", ignoreCase = true)) return null
        val networkNodes =
            runCatching {
                nodeRepository
                    .findAll()
                    .filter { !it.isDeleted && runCatching { cardanoRepository.networkKey(it) == networkKey }.getOrDefault(false) }
            }.getOrDefault(emptyList())
        if (networkNodes.isEmpty()) return null

        val summaries =
            LeiosNodeSummaryResolver.summarize(
                activeNodes = networkNodes,
                cardanoRepository = cardanoRepository,
                leiosPendingRestartNodeIds = leiosPendingRestartNodeIds,
                leiosKeyRepository = leiosKeyRepository,
                keyInstallationRepository = keyInstallationRepository,
                poolKeyObservationRepository = poolKeyObservationRepository,
            )

        val poolNodes = networkNodes.filter { it.type in setOf("core", "pool") && !it.poolId.isNullOrBlank() }
        val blsActivePools = poolNodes.count { summaries[it.id]?.leiosKeyStatus in setOf("active", "rotation_pending") }
        val committeeCheckedPools = poolNodes.count { summaries[it.id]?.committeeSelected != null }
        val committeeSelectedPools = poolNodes.count { summaries[it.id]?.committeeSelected == true }

        val producers = networkNodes.filter { it.type == "core" }
        val tracingConfiguredProducers =
            producers.count { producer ->
                val cfg = runCatching { fileRepository.findByIdOrNull(producer.configFileId) }.getOrNull()
                cfg != null && LeiosConfigTracingInspector.isLeiosKernelTracingConfigured(cfg.content, jsonMapper) == true
            }
        val pendingRestartProducers =
            producers.count { producer ->
                val childPending =
                    networkNodes.any { child ->
                        child.type == "pool" &&
                            child.parentId == producer.id &&
                            (child.leiosPendingRestart || (child.id != null && child.id in leiosPendingRestartNodeIds))
                    }
                producer.leiosPendingRestart ||
                    (producer.id != null && producer.id in leiosPendingRestartNodeIds) ||
                    childPending
            }

        return LeiosPoolReadinessSummary(
            totalPools = poolNodes.size,
            blsActivePools = blsActivePools,
            committeeSelectedPools = committeeSelectedPools,
            committeeCheckedPools = committeeCheckedPools,
            tracingConfiguredProducers = tracingConfiguredProducers,
            totalProducers = producers.size,
            pendingRestartProducers = pendingRestartProducers,
        )
    }

    private fun queryEpochAggregates(
        networkKey: String,
        startSlot: Long?,
        endSlot: Long?,
        myPoolIds: Set<String>,
    ): Pair<LeiosActivityScopeSummary, LeiosActivityScopeSummary> {
        val connection = TransactionManager.current().connection.connection as Connection
        val sql =
            buildString {
                append(
                    """
                    SELECT
                        pool_id,
                        SUM(CASE WHEN announced_eb_hash IS NOT NULL THEN 1 ELSE 0 END),
                        SUM(CASE WHEN announced_eb_hash IS NOT NULL AND announced_eb_status = 'certified' THEN 1 ELSE 0 END),
                        SUM(CASE WHEN announced_eb_hash IS NOT NULL AND announced_eb_status = 'uncertified' THEN 1 ELSE 0 END),
                        SUM(CASE WHEN announced_eb_hash IS NOT NULL AND (announced_eb_status IS NULL OR announced_eb_status NOT IN ('certified', 'uncertified')) THEN 1 ELSE 0 END),
                        SUM(CASE WHEN certified_eb_hash IS NOT NULL THEN 1 ELSE 0 END),
                        SUM(CASE WHEN certified_eb_hash IS NOT NULL THEN COALESCE(certified_eb_tx_count, endorsed_tx_count, 0) ELSE 0 END),
                        SUM(COALESCE(direct_tx_count, 0)),
                        SUM(CASE WHEN certified_eb_hash IS NOT NULL THEN COALESCE(certified_eb_tx_bytes, 0) ELSE 0 END)
                    FROM leios_block_activity
                    WHERE network_key = ?
                    """.trimIndent(),
                )
                if (startSlot != null && endSlot != null) {
                    append(" AND slot >= ? AND slot < ?")
                }
                append(" GROUP BY pool_id")
            }

        var netAnnounced = 0
        var netCertified = 0
        var netUncertified = 0
        var netPending = 0
        var netCertRbs = 0
        var netEndorsedTxs = 0L
        var netDirectTxs = 0L
        var netEndorsedBytes = 0L

        var myAnnounced = 0
        var myCertified = 0
        var myUncertified = 0
        var myPending = 0
        var myCertRbs = 0
        var myEndorsedTxs = 0L
        var myDirectTxs = 0L
        var myEndorsedBytes = 0L

        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, networkKey)
            if (startSlot != null && endSlot != null) {
                stmt.setBigDecimal(2, BigDecimal.valueOf(startSlot))
                stmt.setBigDecimal(3, BigDecimal.valueOf(endSlot))
            }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val poolId = rs.getString(1)?.lowercase().orEmpty()
                    val announced = rs.getInt(2)
                    val certified = rs.getInt(3)
                    val uncertified = rs.getInt(4)
                    val pending = rs.getInt(5)
                    val certRbs = rs.getInt(6)
                    val endorsedTxs = rs.getLong(7)
                    val directTxs = rs.getLong(8)
                    val endorsedBytes = rs.getLong(9)

                    netAnnounced += announced
                    netCertified += certified
                    netUncertified += uncertified
                    netPending += pending
                    netCertRbs += certRbs
                    netEndorsedTxs += endorsedTxs
                    netDirectTxs += directTxs
                    netEndorsedBytes += endorsedBytes

                    if (poolId in myPoolIds) {
                        myAnnounced += announced
                        myCertified += certified
                        myUncertified += uncertified
                        myPending += pending
                        myCertRbs += certRbs
                        myEndorsedTxs += endorsedTxs
                        myDirectTxs += directTxs
                        myEndorsedBytes += endorsedBytes
                    }
                }
            }
        }

        val mySummary =
            LeiosActivityScopeSummary(
                announcedEbs = myAnnounced,
                certifiedEbs = myCertified,
                uncertifiedEbs = myUncertified,
                pendingEbs = myPending,
                certRbs = myCertRbs,
                endorsedTxs = myEndorsedTxs,
                directTxs = myDirectTxs,
                endorsedBytes = myEndorsedBytes,
            )
        val networkSummary =
            LeiosActivityScopeSummary(
                announcedEbs = netAnnounced,
                certifiedEbs = netCertified,
                uncertifiedEbs = netUncertified,
                pendingEbs = netPending,
                certRbs = netCertRbs,
                endorsedTxs = netEndorsedTxs,
                directTxs = netDirectTxs,
                endorsedBytes = netEndorsedBytes,
            )
        return mySummary to networkSummary
    }

    private fun loadMetadataByHashes(
        networkKey: String?,
        hexHashes: List<String>,
    ): Map<String, BlockLeiosMetadata> {
        val byteHashes = hexHashes.map { it.hexToByteArray() }
        return transaction {
            val query =
                if (networkKey != null) {
                    LeiosBlockActivityTable.selectAll().where {
                        (LeiosBlockActivityTable.network eq networkKey) and
                            (LeiosBlockActivityTable.blockHash inList byteHashes)
                    }
                } else {
                    LeiosBlockActivityTable.selectAll().where {
                        LeiosBlockActivityTable.blockHash inList byteHashes
                    }
                }
            query.associate { row ->
                row[LeiosBlockActivityTable.blockHash].toHexString() to row.toBlockLeiosMetadata()
            }
        }
    }

    private fun managedPoolNamesByHash(networkKey: String): Map<String, String> =
        nodeRepository
            .findAll()
            .filter {
                !it.isDeleted &&
                    it.type != "relay" &&
                    !it.poolId.isNullOrBlank() &&
                    runCatching { cardanoRepository.networkKey(it) == networkKey }.getOrDefault(false)
            }.mapNotNull { node ->
                val rawPoolId = node.poolId ?: return@mapNotNull null
                val normalized =
                    runCatching { PoolStateParser.normalizePoolHash(rawPoolId).lowercase() }
                        .getOrDefault(rawPoolId.lowercase())
                normalized to node.name
            }.toMap()

    private fun resolveGenesisPair(node: Node): Pair<GenesisByron, GenesisShelley>? {
        val byronFile = fileRepository.findByIdOrNull(node.genesisByronFileId) ?: return null
        val shelleyFile = fileRepository.findByIdOrNull(node.genesisShelleyFileId) ?: return null
        val byron = runCatching { jsonMapper.readValue(byronFile.content, GenesisByron::class.java) }.getOrNull() ?: return null
        val shelley = runCatching { jsonMapper.readValue(shelleyFile.content, GenesisShelley::class.java) }.getOrNull() ?: return null
        return byron to shelley
    }

    private fun epochSlotBounds(
        byron: GenesisByron,
        shelley: GenesisShelley,
        epoch: Long,
    ): Pair<Long?, Long?> {
        val shelleyTransitionEpoch = blockUtils.getShelleyTransitionEpoch(byron, shelley)
        if (shelleyTransitionEpoch < 0L || epoch < shelleyTransitionEpoch) return null to null
        val byronEpochLength = 10L * byron.protocolConsts.k
        val byronSlots = byronEpochLength * shelleyTransitionEpoch
        val startSlot = byronSlots + (epoch - shelleyTransitionEpoch) * shelley.epochLength
        return startSlot to (startSlot + shelley.epochLength)
    }

    private fun emptySnapshot(
        requestId: String?,
        networkKey: String?,
        era: String?,
        epoch: Long?,
    ): LeiosActivitySnapshot =
        LeiosActivitySnapshot(
            requestId = requestId,
            requestedEpoch = epoch,
            networkKey = networkKey,
            era = era,
            availableEpochs = emptyList(),
            summary =
                LeiosActivitySummary(
                    epoch = epoch,
                    myPools = LeiosActivityScopeSummary(),
                    network = LeiosActivityScopeSummary(),
                ),
            recent = emptyList(),
        )

    private fun hasExposedDatabase(): Boolean =
        runCatching {
            TransactionManager.primaryDatabase != null || TransactionManager.defaultDatabase != null
        }.getOrDefault(false)

    private fun ResultRow.toBlockLeiosMetadata(): BlockLeiosMetadata =
        BlockLeiosMetadata(
            announcedEbHash = this[LeiosBlockActivityTable.announcedEbHash]?.toHexString(),
            announcedEbSize = this[LeiosBlockActivityTable.announcedEbSize],
            announcedEbStatus = this[LeiosBlockActivityTable.announcedEbStatus],
            announcedEbTxCount = this[LeiosBlockActivityTable.announcedEbTxCount],
            announcedEbTxBytes = this[LeiosBlockActivityTable.announcedEbTxBytes],
            certifiedByBlockHash = this[LeiosBlockActivityTable.certifiedByBlockHash]?.toHexString(),
            certifiedAtSlot = this[LeiosBlockActivityTable.certifiedAtSlot]?.longValueExact(),
            certifiedEbHash = this[LeiosBlockActivityTable.certifiedEbHash]?.toHexString(),
            certifiedEbTxCount = this[LeiosBlockActivityTable.certifiedEbTxCount],
            certifiedEbTxBytes = this[LeiosBlockActivityTable.certifiedEbTxBytes],
            certifiedEbProducerPoolId = this[LeiosBlockActivityTable.certifiedEbProducerPoolId],
            directTxCount = this[LeiosBlockActivityTable.directTxCount],
            endorsedTxCount = this[LeiosBlockActivityTable.endorsedTxCount],
        )

    companion object {
        private const val MAX_RECENT_ENTRIES = 200
        private const val MAX_AVAILABLE_EPOCHS = 64
        private const val BACKFILL_CHUNK_SIZE = 500
        private const val VOTE_LOOKUP_CHUNK_SIZE = 500
        private const val MAX_PENDING_TOUCHED_HASHES = 512
        private const val BROADCAST_THROTTLE_NANOS = 2_000_000_000L
        private const val MAX_BACKFILL_ATTEMPTS = 5
        private const val BACKFILL_RETRY_COOLDOWN_NANOS = 60_000_000_000L
        private val HEX_64_REGEX = Regex("[0-9a-f]{64}")
    }
}
