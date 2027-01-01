package com.swiftmako.jormanager.tracing

import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.LeiosLiveEventView
import com.swiftmako.jormanager.model.LeiosNodeLiveTelemetry
import com.swiftmako.jormanager.model.NodeLeiosStats
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.stereotype.Service

@Service
class LeiosLiveTelemetryService(
    private val webSocketTemplate: SimpMessagingTemplate? = null,
) {
    private val log = LoggerFactory.getLogger("LeiosLiveTelemetryService")
    private val states = ConcurrentHashMap<Long, NodeTelemetryState>()
    internal var clock: () -> Long = System::nanoTime

    private class NodeTelemetryState(
        @Volatile var nodeName: String? = null,
    ) {
        val lock = Any()
        var ebsForged: Long = 0L
        var ebsAnnounced: Long = 0L
        var ebsCertified: Long = 0L
        var votesCast: Long = 0L
        var votesSkipped: Long = 0L
        val votesSkippedByReason = LinkedHashMap<String, Long>()
        var certRbWarnings: Long = 0L
        var dbExceptions: Long = 0L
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
                    ebsAnnounced = ebsAnnounced,
                    ebsCertified = ebsCertified,
                    votesCast = votesCast,
                    votesSkipped = votesSkipped,
                    votesSkippedByReason = LinkedHashMap(votesSkippedByReason),
                    certRbWarnings = certRbWarnings,
                    dbExceptions = dbExceptions,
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

    fun recordEvents(
        nodeId: Long,
        nodeName: String,
        events: List<ForwardedLeiosEvent>,
    ): LeiosNodeLiveTelemetry? {
        if (events.isEmpty()) return null
        val state = states.computeIfAbsent(nodeId) { NodeTelemetryState(nodeName) }
        var highPriority = false
        val now = clock()
        var shouldBroadcast = false

        val snapshot =
            synchronized(state.lock) {
                state.nodeName = nodeName
                for (event in events) {
                    when (event) {
                        is ForwardedLeiosEvent.BlockForged -> {
                            state.ebsForged++
                            state.lastEbForgedAt = event.timestamp
                            state.lastEbForgedSlot = event.slot ?: state.lastEbForgedSlot
                            state.lastEbForgedHash = event.ebHash ?: state.lastEbForgedHash
                            highPriority = true
                            val detail =
                                buildList {
                                    event.ebSize?.let { add("ebSize=$it") }
                                    event.closureSize?.let { add("closure=$it") }
                                }.joinToString(", ").takeIf { it.isNotEmpty() }
                            state.appendRecent(
                                LeiosLiveEventView(
                                    type = "BlockForged",
                                    namespace = event.namespace,
                                    timestamp = event.timestamp,
                                    slot = event.slot,
                                    ebHash = event.ebHash,
                                    detail = detail,
                                ),
                            )
                        }

                        is ForwardedLeiosEvent.BlockAnnounced -> {
                            state.ebsAnnounced++
                            state.appendRecent(
                                LeiosLiveEventView(
                                    type = "BlockAnnounced",
                                    namespace = event.namespace,
                                    timestamp = event.timestamp,
                                    slot = event.slot,
                                    ebHash = event.ebHash,
                                    rbHash = event.rbHash,
                                ),
                            )
                        }

                        is ForwardedLeiosEvent.Voted -> {
                            state.votesCast++
                            state.lastVoteAt = event.timestamp
                            state.lastVoteSlot = event.slot ?: state.lastVoteSlot
                            highPriority = true
                            val detail = event.weight?.let { "weight=$it" }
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
                            state.votesSkipped++
                            val normalizedReason = event.reason.ifBlank { "unknown" }
                            state.votesSkippedByReason[normalizedReason] =
                                (state.votesSkippedByReason[normalizedReason] ?: 0L) + 1L
                            state.lastNotVotedAt = event.timestamp
                            state.lastNotVotedReason = normalizedReason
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

                        is ForwardedLeiosEvent.BlockCertified -> {
                            state.ebsCertified++
                            if (event.announcedEbHash != null) {
                                state.ebsAnnounced++
                            }
                            state.appendRecent(
                                LeiosLiveEventView(
                                    type = "BlockCertified",
                                    namespace = event.namespace,
                                    timestamp = event.timestamp,
                                    slot = event.slot,
                                    ebHash = event.certifiedEbHash ?: event.announcedEbHash,
                                    rbHash = event.rbHash,
                                ),
                            )
                        }

                        is ForwardedLeiosEvent.WarningEvent -> {
                            if (event.kind == "DbException") {
                                state.dbExceptions++
                            } else {
                                state.certRbWarnings++
                            }
                            state.lastWarningAt = event.timestamp
                            state.lastWarningDetail = event.detail ?: event.kind
                            highPriority = true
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
                if (highPriority || state.lastBroadcastNanos == Long.MIN_VALUE || now - state.lastBroadcastNanos >= BROADCAST_THROTTLE_NANOS) {
                    state.lastBroadcastNanos = now
                    shouldBroadcast = true
                }
                state.toSnapshot(nodeId, nodeName)
            }

        val template = webSocketTemplate
        if (shouldBroadcast && template != null) {
            runCatching {
                template.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(type = "leios_live_telemetry", data = snapshot),
                )
            }.onFailure { e ->
                log.debug("Failed to broadcast leios_live_telemetry for node {}", nodeId, e)
            }
        }
        return snapshot
    }

    fun snapshot(
        nodeId: Long,
        nodeName: String? = null,
        scopedToProducer: Boolean = false,
    ): LeiosNodeLiveTelemetry? = states[nodeId]?.toSnapshot(nodeId, nodeName, scopedToProducer)

    fun mergeIntoNodeLeiosStats(
        nodeId: Long,
        metricLeios: NodeLeiosStats?,
    ): NodeLeiosStats? {
        val live = states[nodeId]?.toSnapshot(nodeId)
        if (metricLeios == null && live == null) return null
        val base = metricLeios ?: NodeLeiosStats()
        if (live == null) return base
        return base
            .copy(
                ebsForged = live.ebsForged,
                ebsAnnounced = live.ebsAnnounced,
                ebsCertified = live.ebsCertified,
                votesCast = live.votesCast,
                votesSkipped = live.votesSkipped,
                lastVoteAt = live.lastVoteAt,
                certRbWarnings = live.certRbWarnings,
                dbExceptions = live.dbExceptions,
            ).takeIf { it.hasAnyValue() }
    }

    fun clearNode(nodeId: Long) {
        states.remove(nodeId)
    }

    private fun NodeTelemetryState.appendRecent(view: LeiosLiveEventView) {
        recentEvents.addFirst(view)
        while (recentEvents.size > MAX_RECENT_EVENTS) {
            recentEvents.removeLast()
        }
    }

    companion object {
        private const val MAX_RECENT_EVENTS = 50
        private const val BROADCAST_THROTTLE_NANOS = 1_000_000_000L
    }
}
