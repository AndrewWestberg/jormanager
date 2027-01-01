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
import com.swiftmako.jormanager.model.QueryTip
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.DijkstraBlockDecoder
import com.swiftmako.jormanager.repositories.BlockRepository
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.ChainRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.tables.ChainInclusionsTable
import com.swiftmako.jormanager.tables.LeiosAnnouncementsTable
import com.swiftmako.jormanager.tables.LeiosBlockActivityTable
import com.swiftmako.jormanager.tables.LeiosCertificationsTable
import com.swiftmako.jormanager.tables.LeiosContentReferencesTable
import com.swiftmako.jormanager.tables.TransactionBatchesTable
import com.swiftmako.jormanager.utils.Blake2b
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.slf4j.LoggerFactory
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
) : LeiosActivityChangeListener {
    private val log = LoggerFactory.getLogger("LeiosActivityService")
    private val lastBroadcastNanos = ConcurrentHashMap<String, Long>()
    private val backfillAttempted = AtomicBoolean(false)

    @EventListener(ApplicationReadyEvent::class)
    fun backfillOnStartup() {
        if (!backfillAttempted.compareAndSet(false, true)) return
        runCatching {
            val defaultNode = nodeRepository.findDefault() ?: return
            val networkKey = cardanoRepository.networkKey(defaultNode)
            val inserted = backfillFromRetainedInclusions(networkKey)
            if (inserted > 0) {
                log.info("Backfilled {} leios_block_activity row(s) for network {}", inserted, networkKey)
            }
        }.onFailure { e ->
            log.warn("Unable to backfill leios_block_activity on startup", e)
        }
    }

    fun backfillFromRetainedInclusions(networkKey: String): Int {
        if (!hasExposedDatabase()) return 0
        return transaction {
            val existingCount =
                LeiosBlockActivityTable
                    .select(LeiosBlockActivityTable.id)
                    .where { LeiosBlockActivityTable.network eq networkKey }
                    .limit(1)
                    .count()
            if (existingCount > 0L) return@transaction 0

            val dijkstraInclusions =
                ChainInclusionsTable
                    .selectAll()
                    .where {
                        (ChainInclusionsTable.network eq networkKey) and
                            (ChainInclusionsTable.era eq QueryTip.ERA_DIJKSTRA) and
                            ChainInclusionsTable.adopted and
                            ChainInclusionsTable.complete
                    }.orderBy(ChainInclusionsTable.slot to SortOrder.ASC, ChainInclusionsTable.id to SortOrder.ASC)
                    .toList()
            if (dijkstraInclusions.isEmpty()) return@transaction 0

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
            if (announcementsByInclusion.isEmpty() && certificationsByInclusion.isEmpty()) return@transaction 0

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

            var inserted = 0
            for (row in dijkstraInclusions) {
                val inclusionId = row[ChainInclusionsTable.id].value
                val blockHash = row[ChainInclusionsTable.hash]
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
                            ).where {
                                (LeiosBlockActivityTable.network eq networkKey) and
                                    (LeiosBlockActivityTable.blockHash eq previousHash) and
                                    LeiosBlockActivityTable.announcedEbHash.isNotNull()
                            }.singleOrNull()
                    if (prevRow != null) {
                        val prevId = prevRow[LeiosBlockActivityTable.id].value
                        val prevEbHash = prevRow[LeiosBlockActivityTable.announcedEbHash]
                        if (certification != null && prevEbHash != null && prevEbHash.contentEquals(certification[LeiosCertificationsTable.announcementHash])) {
                            certifiedProducerPoolId = prevRow[LeiosBlockActivityTable.poolId]
                            LeiosBlockActivityTable.update({ LeiosBlockActivityTable.id eq prevId }) {
                                it[announcedEbStatus] = "certified"
                                it[announcedEbTxCount] = certTxCount
                                it[announcedEbTxBytes] = certTxBytes
                                it[certifiedByBlockHash] = blockHash
                                it[certifiedAtSlot] = slot
                            }
                        } else if (certification == null) {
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

                if (announcement != null || certification != null) {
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
                    inserted++
                }
            }
            inserted
        }
    }

    override fun onActivityChanged(
        networkKey: String,
        touchedBlockHashes: List<String>,
        caughtUp: Boolean,
    ) {
        if (touchedBlockHashes.isEmpty()) return
        val defaultNode = runCatching { nodeRepository.findDefault() }.getOrNull() ?: return
        val defaultNetworkKey = runCatching { cardanoRepository.networkKey(defaultNode) }.getOrNull() ?: return
        if (defaultNetworkKey != networkKey) return

        // Re-emit any updated pool blocks so Blocks.vue updates EB status (e.g. pending -> certified) live.
        runCatching {
            val metadataByHash = loadMetadataByHashes(networkKey, touchedBlockHashes)
            if (metadataByHash.isNotEmpty()) {
                val matchingBlocks = blockRepository.findByHashIn(touchedBlockHashes)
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

        val now = System.nanoTime()
        val last = lastBroadcastNanos[networkKey]
        if (!caughtUp && last != null && now - last < BROADCAST_THROTTLE_NANOS) {
            return
        }
        lastBroadcastNanos[networkKey] = now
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

        val rows =
            transaction {
                if (requestedEpoch != null && genesisPair != null) {
                    val (startSlot, endSlot) = epochSlotBounds(genesisPair.first, genesisPair.second, requestedEpoch)
                    if (startSlot != null && endSlot != null) {
                        LeiosBlockActivityTable
                            .selectAll()
                            .where {
                                (LeiosBlockActivityTable.network eq networkKey) and
                                    (LeiosBlockActivityTable.slot greaterEq startSlot.toBigDecimal()) and
                                    (LeiosBlockActivityTable.slot less endSlot.toBigDecimal())
                            }.orderBy(LeiosBlockActivityTable.slot to SortOrder.DESC, LeiosBlockActivityTable.id to SortOrder.DESC)
                            .limit(MAX_SUMMARY_ROWS)
                            .toList()
                    } else {
                        emptyList()
                    }
                } else {
                    LeiosBlockActivityTable
                        .selectAll()
                        .where { LeiosBlockActivityTable.network eq networkKey }
                        .orderBy(LeiosBlockActivityTable.slot to SortOrder.DESC, LeiosBlockActivityTable.id to SortOrder.DESC)
                        .limit(MAX_SUMMARY_ROWS)
                        .toList()
                }
            }

        val entries =
            rows.map { row ->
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
                    leios = row.toBlockLeiosMetadata(),
                )
            }

        val summaryEpoch =
            requestedEpoch
                ?: entries.firstOrNull { it.epoch >= 0L }?.epoch
                ?: genesisPair?.let { (byron, shelley) -> runCatching { blockUtils.getEpoch(byron, shelley) }.getOrNull() }
        val epochEntries =
            if (summaryEpoch != null && summaryEpoch >= 0L) {
                entries.filter { it.epoch == summaryEpoch }
            } else {
                entries
            }

        return LeiosActivitySnapshot(
            requestId = requestId,
            networkKey = networkKey,
            era = era,
            summary =
                LeiosActivitySummary(
                    epoch = summaryEpoch,
                    myPools = summarize(epochEntries.filter { it.isMine }),
                    network = summarize(epochEntries),
                ),
            recent = entries.take(MAX_RECENT_ENTRIES),
        )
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

    private fun summarize(entries: List<LeiosActivityEntry>): LeiosActivityScopeSummary {
        var announced = 0
        var certified = 0
        var uncertified = 0
        var pending = 0
        var certRbs = 0
        var endorsedTxs = 0L
        var directTxs = 0L
        var endorsedBytes = 0L

        for (entry in entries) {
            val l = entry.leios
            if (l.announcedEbHash != null) {
                announced++
                when (l.announcedEbStatus) {
                    "certified" -> certified++
                    "uncertified" -> uncertified++
                    else -> pending++
                }
            }
            if (l.certifiedEbHash != null) {
                certRbs++
                endorsedTxs += (l.certifiedEbTxCount ?: l.endorsedTxCount).toLong()
                endorsedBytes += l.certifiedEbTxBytes ?: 0L
            }
            directTxs += l.directTxCount.toLong()
        }

        return LeiosActivityScopeSummary(
            announcedEbs = announced,
            certifiedEbs = certified,
            uncertifiedEbs = uncertified,
            pendingEbs = pending,
            certRbs = certRbs,
            endorsedTxs = endorsedTxs,
            directTxs = directTxs,
            endorsedBytes = endorsedBytes,
        )
    }

    private fun emptySnapshot(
        requestId: String?,
        networkKey: String?,
        era: String?,
        epoch: Long?,
    ): LeiosActivitySnapshot =
        LeiosActivitySnapshot(
            requestId = requestId,
            networkKey = networkKey,
            era = era,
            summary =
                LeiosActivitySummary(
                    epoch = epoch,
                    myPools = LeiosActivityScopeSummary(),
                    network = LeiosActivityScopeSummary(),
                ),
            recent = emptyList(),
        )

    private fun hasExposedDatabase(): Boolean = runCatching { TransactionManager.defaultDatabase != null }.getOrDefault(false)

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
        private const val MAX_SUMMARY_ROWS = 2_000
        private const val BROADCAST_THROTTLE_NANOS = 2_000_000_000L
        private val HEX_64_REGEX = Regex("[0-9a-f]{64}")
    }
}
