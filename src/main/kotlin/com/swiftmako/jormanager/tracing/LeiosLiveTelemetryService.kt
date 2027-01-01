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
                        is ForwardedLeiosEvent.EndorserBlockForged -> {
                            state.ebsForged++
                            state.lastEbForgedAt = event.timestamp
                            state.lastEbForgedSlot = event.slot ?: state.lastEbForgedSlot
                            state.lastEbForgedHash = event.ebHash ?: state.lastEbForgedHash
                            highPriority = true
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
                            state.votesCast++
                            state.lastVoteAt = event.timestamp
                            state.lastVoteSlot = event.slot ?: state.lastVoteSlot
                            highPriority = true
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
                            state.votesSkipped++
                            val normalizedReason = event.reason.ifBlank { "unknown" }
                            val bucketKey =
                                if (normalizedReason in state.votesSkippedByReason || state.votesSkippedByReason.size < MAX_DISTINCT_NOT_VOTED_REASONS) {
                                    normalizedReason
                                } else {
                                    OVERFLOW_REASON_KEY
                                }
                            state.votesSkippedByReason[bucketKey] = (state.votesSkippedByReason[bucketKey] ?: 0L) + 1L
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

                        is ForwardedLeiosEvent.VoteStateCertified -> {
                            state.quorumCertified++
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
    }

    private fun NodeTelemetryState.appendRecent(view: LeiosLiveEventView) {
        recentEvents.addFirst(view)
        while (recentEvents.size > MAX_RECENT_EVENTS) {
            recentEvents.removeLast()
        }
    }

    companion object {
        internal const val MAX_DISTINCT_NOT_VOTED_REASONS = 32
        internal const val OVERFLOW_REASON_KEY = "Other"
        private const val MAX_RECENT_EVENTS = 50
        private const val BROADCAST_THROTTLE_NANOS = 1_000_000_000L
    }
}
