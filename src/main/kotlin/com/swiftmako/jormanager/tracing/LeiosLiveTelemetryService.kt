package com.swiftmako.jormanager.tracing

import com.swiftmako.jormanager.controllers.utils.BlockUtils
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.GenesisByron
import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.model.LeiosLiveEventView
import com.swiftmako.jormanager.model.LeiosNodeLiveTelemetry
import com.swiftmako.jormanager.model.NodeLeiosStats
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import java.math.BigDecimal
import java.sql.Connection
import java.sql.Timestamp
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.slf4j.LoggerFactory
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.data.repository.findByIdOrNull
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.stereotype.Service
import tools.jackson.databind.json.JsonMapper

@Service
class LeiosLiveTelemetryService(
    private val webSocketTemplate: SimpMessagingTemplate? = null,
    private val nodeRepository: NodeRepository? = null,
    private val fileRepository: FileRepository? = null,
    private val cardanoRepository: CardanoRepository? = null,
    private val blockUtils: BlockUtils? = null,
    private val jsonMapper: JsonMapper? = null,
    private val voteActivityListener: LeiosVoteActivityListener? = null,
) {
    private val log = LoggerFactory.getLogger("LeiosLiveTelemetryService")
    private val states = ConcurrentHashMap<Long, NodeTelemetryState>()
    private val genesisCache = ConcurrentHashMap<Pair<Long, Long>, Pair<GenesisByron, GenesisShelley>>()
    private val nodeGenesisFileIds = ConcurrentHashMap<Long, Pair<Long, Long>>()
    private val hydrationLock = Any()
    private val hydrated = AtomicBoolean(false)
    private val hydrationAttempts = AtomicInteger(0)
    private val lastHydrationAttemptNanos = AtomicLong(0L)
    internal var clock: () -> Long = System::nanoTime

    internal data class CurrentEpochInfo(
        val epoch: Long,
        val startSlot: Long,
    )

    private data class PersistableVote(
        val eventIndex: Int,
        val slot: Long,
        val ebHashHex: String,
        val outcome: String,
        val seat: Long,
        val reason: String?,
        val observedAt: Instant,
    )

    private data class HydratedNodeVotes(
        var votesCast: Long = 0L,
        var votesSkipped: Long = 0L,
        val votesSkippedByReason: LinkedHashMap<String, Long> = LinkedHashMap(),
        var lastVoteInstant: Instant? = null,
        var lastVoteSlot: Long? = null,
        var lastNotVotedInstant: Instant? = null,
        var lastNotVotedReason: String? = null,
    )

    private class NodeTelemetryState(
        @Volatile var nodeName: String? = null,
    ) {
        val lock = Any()
        var epoch: Long? = null
        var ebsForged: Long = 0L
        var certRbsForged: Long = 0L
        var quorumCertified: Long = 0L
        var votesCast: Long = 0L
        var votesSkipped: Long = 0L
        val votesSkippedByReason = LinkedHashMap<String, Long>()
        var quorumMissed: Long = 0L
        var aggregationFailures: Long = 0L
        var dbWarnings: Long = 0L
        var lastEbForgedAt: String? = null
        var lastEbForgedSlot: Long? = null
        var lastEbForgedHash: String? = null
        var lastVoteAt: String? = null
        var lastVoteSlot: Long? = null
        var lastNotVotedAt: String? = null
        var lastNotVotedReason: String? = null
        var lastWarningAt: String? = null
        var lastWarningDetail: String? = null
        val recentEvents = ArrayDeque<LeiosLiveEventView>(MAX_RECENT_EVENTS + 1)
        var lastBroadcastNanos: Long = Long.MIN_VALUE

        fun toSnapshot(
            nodeId: Long,
            overrideName: String? = null,
            scopedToProducer: Boolean = false,
        ): LeiosNodeLiveTelemetry =
            synchronized(lock) {
                LeiosNodeLiveTelemetry(
                    nodeId = nodeId,
                    nodeName = overrideName ?: nodeName,
                    ebsForged = ebsForged,
                    certRbsForged = certRbsForged,
                    quorumCertified = quorumCertified,
                    votesCast = votesCast,
                    votesSkipped = votesSkipped,
                    votesSkippedByReason = LinkedHashMap(votesSkippedByReason),
                    quorumMissed = quorumMissed,
                    aggregationFailures = aggregationFailures,
                    dbWarnings = dbWarnings,
                    lastEbForgedAt = lastEbForgedAt,
                    lastEbForgedSlot = lastEbForgedSlot,
                    lastEbForgedHash = lastEbForgedHash,
                    lastVoteAt = lastVoteAt,
                    lastVoteSlot = lastVoteSlot,
                    lastNotVotedAt = lastNotVotedAt,
                    lastNotVotedReason = lastNotVotedReason,
                    lastWarningAt = lastWarningAt,
                    lastWarningDetail = lastWarningDetail,
                    recentEvents = recentEvents.toList(),
                    scopedToProducer = scopedToProducer,
                )
            }
    }

    @EventListener(ApplicationReadyEvent::class)
    fun hydrateOnStartup() {
        ensureHydrated()
    }

    fun ensureHydrated() {
        if (hydrated.get() || hydrationAttempts.get() >= MAX_HYDRATION_ATTEMPTS) return
        val nodeRepo = nodeRepository
        val cardanoRepo = cardanoRepository
        if (nodeRepo == null || cardanoRepo == null) {
            hydrated.set(true)
            return
        }
        if (!hasExposedDatabase()) {
            hydrated.set(true)
            return
        }

        val shouldAttempt =
            synchronized(hydrationLock) {
                if (hydrated.get()) return
                val attempt = hydrationAttempts.get()
                if (attempt >= MAX_HYDRATION_ATTEMPTS) return
                val now = clock()
                if (attempt > 0 && now - lastHydrationAttemptNanos.get() < HYDRATION_RETRY_COOLDOWN_NANOS) {
                    return
                }
                hydrationAttempts.incrementAndGet()
                lastHydrationAttemptNanos.set(now)
                true
            }
        if (!shouldAttempt) return

        runCatching {
            // Resolve JPA entities and genesis files OUTSIDE Exposed transaction to prevent Hikari connection nesting.
            val activeCoreNodes =
                nodeRepo
                    .findAll()
                    .filter { !it.isDeleted && it.type == "core" && it.id != null }
            val nodesByNetwork = LinkedHashMap<String, MutableList<Pair<Long, String>>>()
            val epochInfoByNetwork = LinkedHashMap<String, CurrentEpochInfo?>()
            for (node in activeCoreNodes) {
                val nodeId = node.id ?: continue
                val networkKey = runCatching { cardanoRepo.networkKey(node) }.getOrNull() ?: continue
                nodesByNetwork.computeIfAbsent(networkKey) { mutableListOf() }.add(nodeId to node.name)
                val byronId = node.genesisByronFileId
                val shelleyId = node.genesisShelleyFileId
                if (byronId > 0L && shelleyId > 0L) {
                    val pairKey = byronId to shelleyId
                    nodeGenesisFileIds[nodeId] = pairKey
                    if (networkKey !in epochInfoByNetwork) {
                        val genesisPair = resolveGenesisPair(byronId, shelleyId)
                        epochInfoByNetwork[networkKey] = genesisPair?.let(::resolveCurrentEpochInfo)
                    }
                }
            }

            if (nodesByNetwork.isEmpty()) {
                hydrated.set(true)
                return
            }

            val fallbackCutoff = Timestamp.from(Instant.now().minus(Duration.ofHours(HYDRATION_FALLBACK_HOURS)))
            for ((networkKey, nodeEntries) in nodesByNetwork) {
                val nodeNamesById = nodeEntries.toMap()
                val nodeIds = nodeEntries.map { it.first }
                val epochInfo = epochInfoByNetwork[networkKey]

                val hydratedVotesByNode = LinkedHashMap<Long, HydratedNodeVotes>()
                val recentEventsByNode = LinkedHashMap<Long, List<LeiosLiveEventView>>()

                transaction {
                    val connection = TransactionManager.current().connection.connection as Connection
                    for (chunk in nodeIds.chunked(HYDRATION_NODE_CHUNK_SIZE)) {
                        val placeholders = chunk.joinToString(",") { "?" }
                        val sql =
                            if (epochInfo != null) {
                                """
                                SELECT node_id, outcome, reason, COUNT(*), MAX(slot), MAX(observed_at)
                                FROM leios_vote_activity
                                WHERE network_key = ? AND node_id IN ($placeholders) AND slot >= ?
                                GROUP BY node_id, outcome, reason
                                """.trimIndent()
                            } else {
                                """
                                SELECT node_id, outcome, reason, COUNT(*), MAX(slot), MAX(observed_at)
                                FROM leios_vote_activity
                                WHERE network_key = ? AND node_id IN ($placeholders) AND observed_at >= ?
                                GROUP BY node_id, outcome, reason
                                """.trimIndent()
                            }
                        connection.prepareStatement(sql).use { stmt ->
                            var idx = 1
                            stmt.setString(idx++, networkKey)
                            for (id in chunk) {
                                stmt.setLong(idx++, id)
                            }
                            if (epochInfo != null) {
                                stmt.setBigDecimal(idx, BigDecimal.valueOf(epochInfo.startSlot))
                            } else {
                                stmt.setTimestamp(idx, fallbackCutoff)
                            }
                            stmt.executeQuery().use { rs ->
                                while (rs.next()) {
                                    val nodeId = rs.getLong(1)
                                    val outcome = rs.getString(2).orEmpty()
                                    val reason = rs.getString(3)?.trim()?.ifBlank { "unknown" } ?: "unknown"
                                    val count = rs.getLong(4)
                                    val maxSlot = rs.getBigDecimal(5)?.longValueExact()
                                    val maxObservedAt = rs.getTimestamp(6)?.toInstant()
                                    val acc = hydratedVotesByNode.computeIfAbsent(nodeId) { HydratedNodeVotes() }
                                    when (outcome) {
                                        OUTCOME_VOTED -> {
                                            acc.votesCast += count
                                            if (maxSlot != null && (acc.lastVoteSlot == null || maxSlot > acc.lastVoteSlot!!)) {
                                                acc.lastVoteSlot = maxSlot
                                            }
                                            if (maxObservedAt != null && (acc.lastVoteInstant == null || maxObservedAt.isAfter(acc.lastVoteInstant))) {
                                                acc.lastVoteInstant = maxObservedAt
                                            }
                                        }

                                        OUTCOME_NOT_VOTED -> {
                                            acc.votesSkipped += count
                                            addCappedReasonCount(acc.votesSkippedByReason, reason, count)
                                            if (maxObservedAt != null && (acc.lastNotVotedInstant == null || maxObservedAt.isAfter(acc.lastNotVotedInstant))) {
                                                acc.lastNotVotedInstant = maxObservedAt
                                                acc.lastNotVotedReason = reason
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Only fetch recent events for nodes that actually had persisted rows.
                    for (nodeId in hydratedVotesByNode.keys) {
                        val recentSql =
                            if (epochInfo != null) {
                                """
                                SELECT slot, eb_hash, outcome, seat, reason, observed_at
                                FROM leios_vote_activity
                                WHERE network_key = ? AND node_id = ? AND slot >= ?
                                ORDER BY slot DESC, id DESC
                                LIMIT $MAX_RECENT_EVENTS
                                """.trimIndent()
                            } else {
                                """
                                SELECT slot, eb_hash, outcome, seat, reason, observed_at
                                FROM leios_vote_activity
                                WHERE network_key = ? AND node_id = ? AND observed_at >= ?
                                ORDER BY slot DESC, id DESC
                                LIMIT $MAX_RECENT_EVENTS
                                """.trimIndent()
                            }
                        val recentList = mutableListOf<LeiosLiveEventView>()
                        connection.prepareStatement(recentSql).use { stmt ->
                            stmt.setString(1, networkKey)
                            stmt.setLong(2, nodeId)
                            if (epochInfo != null) {
                                stmt.setBigDecimal(3, BigDecimal.valueOf(epochInfo.startSlot))
                            } else {
                                stmt.setTimestamp(3, fallbackCutoff)
                            }
                            stmt.executeQuery().use { rs ->
                                while (rs.next()) {
                                    val slot = rs.getBigDecimal(1)?.longValueExact()
                                    val ebHash = rs.getBytes(2)?.toHexString()
                                    val outcome = rs.getString(3).orEmpty()
                                    val seat = rs.getLong(4)
                                    val reason = rs.getString(5)?.trim()?.ifBlank { "unknown" }
                                    val observedAt = rs
                                        .getTimestamp(6)
                                        ?.toInstant()
                                        ?.toString()
                                        .orEmpty()
                                    val isVoted = outcome == OUTCOME_VOTED
                                    recentList.add(
                                        LeiosLiveEventView(
                                            type = if (isVoted) "Voted" else "NotVoted",
                                            namespace = if (isVoted) "Leios.Voting.Voted" else "Leios.Voting.NotVoted",
                                            timestamp = observedAt,
                                            slot = slot,
                                            ebHash = ebHash,
                                            rbHash = null,
                                            detail = if (isVoted) seat.takeIf { it >= 0L }?.let { "seat=$it" } else (reason ?: "unknown"),
                                        ),
                                    )
                                }
                            }
                        }
                        recentEventsByNode[nodeId] = recentList
                    }
                }

                // Reconcile only for nodes returned by SQL summary; never pre-create 0-vote states.
                for ((nodeId, dbVotes) in hydratedVotesByNode) {
                    val nodeName = nodeNamesById[nodeId]
                    val state = states.computeIfAbsent(nodeId) { NodeTelemetryState(nodeName) }
                    synchronized(state.lock) {
                        if (state.nodeName == null && nodeName != null) {
                            state.nodeName = nodeName
                        }
                        if (epochInfo != null && (state.epoch == null || epochInfo.epoch > state.epoch!!)) {
                            state.epoch = epochInfo.epoch
                        }
                        if (dbVotes.votesCast > state.votesCast) {
                            state.votesCast = dbVotes.votesCast
                        }
                        val prevSkipped = state.votesSkipped
                        if (dbVotes.votesSkipped >= prevSkipped) {
                            state.votesSkipped = dbVotes.votesSkipped
                            if (dbVotes.votesSkippedByReason.isNotEmpty()) {
                                state.votesSkippedByReason.clear()
                                state.votesSkippedByReason.putAll(dbVotes.votesSkippedByReason)
                            }
                        }
                        val existingVoteInstant = state.lastVoteAt?.let(::parseInstantOrNull)
                        val dbVoteInstant = dbVotes.lastVoteInstant
                        if (dbVoteInstant != null && (existingVoteInstant == null || dbVoteInstant.isAfter(existingVoteInstant))) {
                            state.lastVoteAt = dbVoteInstant.toString()
                        }
                        val dbVoteSlot = dbVotes.lastVoteSlot
                        if (dbVoteSlot != null && (state.lastVoteSlot == null || dbVoteSlot > state.lastVoteSlot!!)) {
                            state.lastVoteSlot = dbVoteSlot
                        }
                        val existingNotVotedInstant = state.lastNotVotedAt?.let(::parseInstantOrNull)
                        val dbNotVotedInstant = dbVotes.lastNotVotedInstant
                        if (dbNotVotedInstant != null && (existingNotVotedInstant == null || dbNotVotedInstant.isAfter(existingNotVotedInstant))) {
                            state.lastNotVotedAt = dbNotVotedInstant.toString()
                            state.lastNotVotedReason = dbVotes.lastNotVotedReason
                        }
                        if (state.recentEvents.isEmpty()) {
                            for (view in recentEventsByNode[nodeId].orEmpty()) {
                                if (state.recentEvents.size >= MAX_RECENT_EVENTS) break
                                state.recentEvents.addLast(view)
                            }
                        }
                    }
                }
            }
            hydrated.set(true)
        }.onFailure { e ->
            log.warn("Unable to hydrate Leios vote telemetry (attempt {}/{})", hydrationAttempts.get(), MAX_HYDRATION_ATTEMPTS, e)
        }
    }

    fun recordEvents(
        nodeId: Long,
        nodeName: String,
        events: List<ForwardedLeiosEvent>,
    ): LeiosNodeLiveTelemetry? = recordEvents(nodeId, nodeName, null, events)

    fun recordEvents(
        nodeId: Long,
        nodeName: String,
        networkKey: String?,
        events: List<ForwardedLeiosEvent>,
    ): LeiosNodeLiveTelemetry? {
        if (events.isEmpty()) return null
        ensureHydrated()

        val currentEpochInfo = resolveCurrentEpochInfoForNode(nodeId)
        val persistableVotes =
            buildList {
                events.forEachIndexed { idx, event ->
                    when (event) {
                        is ForwardedLeiosEvent.Voted -> {
                            val slot = event.slot
                            val ebHashHex = event.ebHash?.trim()?.lowercase()
                            if (slot != null && slot >= 0L && ebHashHex != null && HEX_64_REGEX.matches(ebHashHex)) {
                                add(
                                    PersistableVote(
                                        eventIndex = idx,
                                        slot = slot,
                                        ebHashHex = ebHashHex,
                                        outcome = OUTCOME_VOTED,
                                        seat = (event.seat ?: -1L).coerceAtLeast(-1L),
                                        reason = null,
                                        observedAt = parseInstantOrNow(event.timestamp),
                                    ),
                                )
                            }
                        }

                        is ForwardedLeiosEvent.NotVoted -> {
                            val slot = event.slot
                            val ebHashHex = event.ebHash?.trim()?.lowercase()
                            if (slot != null && slot >= 0L && ebHashHex != null && HEX_64_REGEX.matches(ebHashHex)) {
                                add(
                                    PersistableVote(
                                        eventIndex = idx,
                                        slot = slot,
                                        ebHashHex = ebHashHex,
                                        outcome = OUTCOME_NOT_VOTED,
                                        seat = -1L,
                                        reason = event.reason.trim().ifBlank { "unknown" },
                                        observedAt = parseInstantOrNow(event.timestamp),
                                    ),
                                )
                            }
                        }

                        else -> Unit
                    }
                }
            }

        var persistedInsertedByIndex: Map<Int, Boolean> = emptyMap()
        var insertedCount = 0
        if (networkKey != null && persistableVotes.isNotEmpty() && hasExposedDatabase()) {
            runCatching {
                val results = HashMap<Int, Boolean>(persistableVotes.size)
                transaction {
                    val connection = TransactionManager.current().connection.connection as Connection
                    val sql =
                        """
                        INSERT INTO leios_vote_activity
                          (network_key, node_id, node_name, slot, eb_hash, outcome, seat, reason, observed_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (network_key, node_id, eb_hash, outcome, seat) DO NOTHING
                        """.trimIndent()
                    connection.prepareStatement(sql).use { stmt ->
                        for (vote in persistableVotes) {
                            stmt.setString(1, networkKey)
                            stmt.setLong(2, nodeId)
                            stmt.setString(3, nodeName)
                            stmt.setBigDecimal(4, BigDecimal.valueOf(vote.slot))
                            stmt.setBytes(5, vote.ebHashHex.hexToByteArray())
                            stmt.setString(6, vote.outcome)
                            stmt.setLong(7, vote.seat)
                            if (vote.reason != null) {
                                stmt.setString(8, vote.reason)
                            } else {
                                stmt.setNull(8, Types.VARCHAR)
                            }
                            stmt.setTimestamp(9, Timestamp.from(vote.observedAt))
                            val inserted = stmt.executeUpdate() > 0
                            results[vote.eventIndex] = inserted
                            if (inserted) insertedCount++
                        }
                    }
                }
                persistedInsertedByIndex = results
            }.onFailure { e ->
                log.warn("Unable to persist Leios vote events for node {}; falling back to in-memory counters", nodeName, e)
            }
        }

        val hasEligibleInMemoryEvent =
            events.indices.any { idx ->
                if (persistedInsertedByIndex[idx] == false) return@any false
                val event = events[idx]
                when (event) {
                    is ForwardedLeiosEvent.Voted ->
                        currentEpochInfo == null || event.slot == null || event.slot >= currentEpochInfo.startSlot
                    is ForwardedLeiosEvent.NotVoted ->
                        currentEpochInfo == null || event.slot == null || event.slot >= currentEpochInfo.startSlot
                    else -> true
                }
            }

        if (!hasEligibleInMemoryEvent) {
            val existingSnapshot = states[nodeId]?.toSnapshot(nodeId, nodeName)
            if (insertedCount > 0 && networkKey != null) {
                runCatching { voteActivityListener?.onVotesRecorded(networkKey) }
                    .onFailure { e -> log.debug("Failed to notify voteActivityListener for network {}", networkKey, e) }
            }
            return existingSnapshot
        }

        val state = states.computeIfAbsent(nodeId) { NodeTelemetryState(nodeName) }
        var highPriority = false
        val now = clock()
        var shouldBroadcast = false

        val snapshot =
            synchronized(state.lock) {
                state.nodeName = nodeName
                val rolledOver = rolloverIfNeeded(state, currentEpochInfo?.epoch)
                var stateChanged = rolledOver
                events.forEachIndexed { idx, event ->
                    if (persistedInsertedByIndex[idx] == false) return@forEachIndexed
                    when (event) {
                        is ForwardedLeiosEvent.EndorserBlockForged -> {
                            state.ebsForged++
                            state.lastEbForgedAt = event.timestamp
                            state.lastEbForgedSlot = event.slot ?: state.lastEbForgedSlot
                            state.lastEbForgedHash = event.ebHash ?: state.lastEbForgedHash
                            highPriority = true
                            stateChanged = true
                            val detail =
                                buildList {
                                    event.txCount?.let { add("txs=$it") }
                                    event.ebSize?.let { add("size=$it") }
                                }.joinToString(", ").takeIf { it.isNotEmpty() }
                            state.appendRecent(
                                LeiosLiveEventView(
                                    type = "ForgedEndorserBlock",
                                    namespace = event.namespace,
                                    timestamp = event.timestamp,
                                    slot = event.slot,
                                    ebHash = event.ebHash,
                                    rbHash = event.rbHash,
                                    detail = detail,
                                ),
                            )
                        }

                        is ForwardedLeiosEvent.CertifyingBlock -> {
                            stateChanged = true
                            state.appendRecent(
                                LeiosLiveEventView(
                                    type = "Certifying",
                                    namespace = event.namespace,
                                    timestamp = event.timestamp,
                                    slot = event.slot,
                                    ebHash = event.ebHash,
                                    rbHash = event.rbHash,
                                ),
                            )
                        }

                        is ForwardedLeiosEvent.CertRbForged -> {
                            state.certRbsForged++
                            highPriority = true
                            stateChanged = true
                            state.appendRecent(
                                LeiosLiveEventView(
                                    type = "CertRbForged",
                                    namespace = event.namespace,
                                    timestamp = event.timestamp,
                                    slot = event.slot,
                                    ebHash = event.certifiedEbHash,
                                    rbHash = event.rbHash,
                                ),
                            )
                        }

                        is ForwardedLeiosEvent.Voted -> {
                            if (currentEpochInfo != null && event.slot != null && event.slot < currentEpochInfo.startSlot) {
                                return@forEachIndexed
                            }
                            state.votesCast++
                            state.lastVoteAt = event.timestamp
                            state.lastVoteSlot = event.slot ?: state.lastVoteSlot
                            highPriority = true
                            stateChanged = true
                            val detail = event.seat?.let { "seat=$it" }
                            state.appendRecent(
                                LeiosLiveEventView(
                                    type = "Voted",
                                    namespace = event.namespace,
                                    timestamp = event.timestamp,
                                    slot = event.slot,
                                    ebHash = event.ebHash,
                                    rbHash = event.rbHash,
                                    detail = detail,
                                ),
                            )
                        }

                        is ForwardedLeiosEvent.NotVoted -> {
                            if (currentEpochInfo != null && event.slot != null && event.slot < currentEpochInfo.startSlot) {
                                return@forEachIndexed
                            }
                            state.votesSkipped++
                            val normalizedReason = event.reason.trim().ifBlank { "unknown" }
                            addCappedReasonCount(state.votesSkippedByReason, normalizedReason, 1L)
                            state.lastNotVotedAt = event.timestamp
                            state.lastNotVotedReason = normalizedReason
                            stateChanged = true
                            state.appendRecent(
                                LeiosLiveEventView(
                                    type = "NotVoted",
                                    namespace = event.namespace,
                                    timestamp = event.timestamp,
                                    slot = event.slot,
                                    ebHash = event.ebHash,
                                    detail = normalizedReason,
                                ),
                            )
                        }

                        is ForwardedLeiosEvent.VoteStateCertified -> {
                            state.quorumCertified++
                            stateChanged = true
                            state.appendRecent(
                                LeiosLiveEventView(
                                    type = "VoteStateCertified",
                                    namespace = event.namespace,
                                    timestamp = event.timestamp,
                                    slot = event.slot,
                                    rbHash = event.rbHash,
                                ),
                            )
                        }

                        is ForwardedLeiosEvent.WarningEvent -> {
                            when (event.kind) {
                                "AggregationFailed" -> state.aggregationFailures++
                                "QuorumMissed" -> state.quorumMissed++
                                else -> state.dbWarnings++
                            }
                            state.lastWarningAt = event.timestamp
                            state.lastWarningDetail = event.detail ?: event.kind
                            highPriority = true
                            stateChanged = true
                            state.appendRecent(
                                LeiosLiveEventView(
                                    type = event.kind,
                                    namespace = event.namespace,
                                    timestamp = event.timestamp,
                                    slot = event.slot,
                                    detail = event.detail ?: event.kind,
                                ),
                            )
                        }
                    }
                }
                if (stateChanged && (rolledOver || highPriority || state.lastBroadcastNanos == Long.MIN_VALUE || now - state.lastBroadcastNanos >= BROADCAST_THROTTLE_NANOS)) {
                    state.lastBroadcastNanos = now
                    shouldBroadcast = true
                }
                state.toSnapshot(nodeId, nodeName)
            }

        if (shouldBroadcast) {
            broadcastTelemetry(nodeId, snapshot)
        }
        if (insertedCount > 0 && networkKey != null) {
            runCatching { voteActivityListener?.onVotesRecorded(networkKey) }
                .onFailure { e -> log.debug("Failed to notify voteActivityListener for network {}", networkKey, e) }
        }
        return snapshot
    }

    fun snapshot(
        nodeId: Long,
        nodeName: String? = null,
        scopedToProducer: Boolean = false,
    ): LeiosNodeLiveTelemetry? {
        ensureHydrated()
        val state = states[nodeId] ?: return null
        val currentEpoch = resolveCurrentEpochInfoForNode(nodeId)?.epoch
        var rolledOverBroadcast: LeiosNodeLiveTelemetry? = null
        val result =
            synchronized(state.lock) {
                val rolledOver = rolloverIfNeeded(state, currentEpoch)
                if (rolledOver) {
                    state.lastBroadcastNanos = clock()
                    rolledOverBroadcast = state.toSnapshot(nodeId, nodeName, scopedToProducer = false)
                }
                state.toSnapshot(nodeId, nodeName, scopedToProducer)
            }
        rolledOverBroadcast?.let { broadcastTelemetry(nodeId, it) }
        return result
    }

    fun mergeIntoNodeLeiosStats(
        nodeId: Long,
        metricLeios: NodeLeiosStats?,
    ): NodeLeiosStats? {
        ensureHydrated()
        val state = states[nodeId]
        if (state == null) {
            return metricLeios
        }
        val currentEpoch = resolveCurrentEpochInfoForNode(nodeId)?.epoch
        var rolledOverBroadcast: LeiosNodeLiveTelemetry? = null
        val live =
            synchronized(state.lock) {
                val rolledOver = rolloverIfNeeded(state, currentEpoch)
                if (rolledOver) {
                    state.lastBroadcastNanos = clock()
                    rolledOverBroadcast = state.toSnapshot(nodeId, scopedToProducer = false)
                }
                state.toSnapshot(nodeId)
            }
        rolledOverBroadcast?.let { broadcastTelemetry(nodeId, it) }
        val base = metricLeios ?: NodeLeiosStats()
        return base
            .copy(
                ebsForged = live.ebsForged,
                certRbsForged = live.certRbsForged,
                quorumCertified = live.quorumCertified,
                votesCast = live.votesCast,
                votesSkipped = live.votesSkipped,
                lastVoteAt = live.lastVoteAt,
                quorumMissed = live.quorumMissed,
                aggregationFailures = live.aggregationFailures,
                dbWarnings = live.dbWarnings,
            ).takeIf { it.hasAnyValue() }
    }

    fun clearNode(nodeId: Long) {
        states.remove(nodeId)
        nodeGenesisFileIds.remove(nodeId)
    }

    private fun broadcastTelemetry(
        nodeId: Long,
        snapshot: LeiosNodeLiveTelemetry,
    ) {
        val template = webSocketTemplate ?: return
        runCatching {
            template.convertAndSend(
                "/topic/messages",
                SocketResponse.Success(type = "leios_live_telemetry", data = snapshot),
            )
        }.onFailure { e ->
            log.debug("Failed to broadcast leios_live_telemetry for node {}", nodeId, e)
        }
    }

    private fun rolloverIfNeeded(
        state: NodeTelemetryState,
        currentEpoch: Long?,
    ): Boolean {
        if (currentEpoch == null) return false
        val previous = state.epoch
        if (previous != null && currentEpoch > previous) {
            state.votesCast = 0L
            state.votesSkipped = 0L
            state.votesSkippedByReason.clear()
            state.lastVoteAt = null
            state.lastVoteSlot = null
            state.lastNotVotedAt = null
            state.lastNotVotedReason = null
            state.epoch = currentEpoch
            return true
        }
        if (previous == null) {
            state.epoch = currentEpoch
        }
        return false
    }

    private fun resolveCurrentEpochInfoForNode(nodeId: Long): CurrentEpochInfo? {
        if (blockUtils == null || fileRepository == null || jsonMapper == null) return null
        val fileIds =
            nodeGenesisFileIds[nodeId] ?: run {
                val node = runCatching { nodeRepository?.findByIdOrNull(nodeId) }.getOrNull() ?: return null
                val byronId = node.genesisByronFileId
                val shelleyId = node.genesisShelleyFileId
                if (byronId <= 0L || shelleyId <= 0L) return null
                (byronId to shelleyId).also { nodeGenesisFileIds[nodeId] = it }
            }
        val genesisPair = resolveGenesisPair(fileIds.first, fileIds.second) ?: return null
        return resolveCurrentEpochInfo(genesisPair)
    }

    private fun resolveGenesisPair(
        byronFileId: Long,
        shelleyFileId: Long,
    ): Pair<GenesisByron, GenesisShelley>? {
        val repo = fileRepository ?: return null
        val mapper = jsonMapper ?: return null
        val key = byronFileId to shelleyFileId
        genesisCache[key]?.let { return it }
        val byronFile = runCatching { repo.findByIdOrNull(byronFileId) }.getOrNull() ?: return null
        val shelleyFile = runCatching { repo.findByIdOrNull(shelleyFileId) }.getOrNull() ?: return null
        val byron = runCatching { mapper.readValue(byronFile.content, GenesisByron::class.java) }.getOrNull() ?: return null
        val shelley = runCatching { mapper.readValue(shelleyFile.content, GenesisShelley::class.java) }.getOrNull() ?: return null
        val pair = byron to shelley
        genesisCache[key] = pair
        return pair
    }

    private fun resolveCurrentEpochInfo(genesisPair: Pair<GenesisByron, GenesisShelley>): CurrentEpochInfo? {
        val utils = blockUtils ?: return null
        val (byron, shelley) = genesisPair
        if (shelley.slotLength <= 0L || shelley.epochLength <= 0L) return null
        return runCatching {
            val shelleyTransitionEpoch = utils.getShelleyTransitionEpoch(byron, shelley)
            if (shelleyTransitionEpoch < 0L) return@runCatching null
            val currentEpoch = utils.getEpoch(byron, shelley)
            if (currentEpoch < shelleyTransitionEpoch) return@runCatching null
            val byronEpochLength = 10L * byron.protocolConsts.k
            val byronSlots = byronEpochLength * shelleyTransitionEpoch
            val startSlot = byronSlots + (currentEpoch - shelleyTransitionEpoch) * shelley.epochLength
            CurrentEpochInfo(epoch = currentEpoch, startSlot = startSlot)
        }.getOrNull()
    }

    private fun addCappedReasonCount(
        map: LinkedHashMap<String, Long>,
        reason: String,
        delta: Long,
    ) {
        val bucketKey =
            if (reason in map || map.size < MAX_DISTINCT_NOT_VOTED_REASONS) {
                reason
            } else {
                OVERFLOW_REASON_KEY
            }
        map[bucketKey] = (map[bucketKey] ?: 0L) + delta
    }

    private fun parseInstantOrNull(timestamp: String): Instant? = runCatching { OffsetDateTime.parse(timestamp).toInstant() }.getOrNull()

    private fun parseInstantOrNow(timestamp: String): Instant = parseInstantOrNull(timestamp) ?: Instant.now()

    private fun hasExposedDatabase(): Boolean =
        runCatching {
            TransactionManager.primaryDatabase != null || TransactionManager.defaultDatabase != null
        }.getOrDefault(false)

    private fun NodeTelemetryState.appendRecent(view: LeiosLiveEventView) {
        recentEvents.addFirst(view)
        while (recentEvents.size > MAX_RECENT_EVENTS) {
            recentEvents.removeLast()
        }
    }

    companion object {
        internal const val MAX_DISTINCT_NOT_VOTED_REASONS = 32
        internal const val OVERFLOW_REASON_KEY = "Other"
        internal const val MAX_HYDRATION_ATTEMPTS = 5
        internal const val HYDRATION_RETRY_COOLDOWN_NANOS = 30_000_000_000L
        private const val HYDRATION_FALLBACK_HOURS = 24L
        private const val HYDRATION_NODE_CHUNK_SIZE = 500
        private const val MAX_RECENT_EVENTS = 50
        private const val BROADCAST_THROTTLE_NANOS = 1_000_000_000L
        private const val OUTCOME_VOTED = "voted"
        private const val OUTCOME_NOT_VOTED = "not_voted"
        private val HEX_64_REGEX = Regex("[0-9a-f]{64}")
    }
}
