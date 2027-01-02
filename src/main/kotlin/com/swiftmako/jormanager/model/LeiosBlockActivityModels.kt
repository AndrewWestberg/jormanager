package com.swiftmako.jormanager.model

import com.swiftmako.jormanager.entities.Block

data class BlockLeiosMetadata(
    val announcedEbHash: String? = null,
    val announcedEbSize: Long? = null,
    val announcedEbStatus: String? = null,
    val announcedEbTxCount: Int? = null,
    val announcedEbTxBytes: Long? = null,
    val certifiedByBlockHash: String? = null,
    val certifiedAtSlot: Long? = null,
    val certifiedEbHash: String? = null,
    val certifiedEbTxCount: Int? = null,
    val certifiedEbTxBytes: Long? = null,
    val certifiedEbProducerPoolId: String? = null,
    val directTxCount: Int = 0,
    val endorsedTxCount: Int = 0,
)

data class BlockView(
    val id: Long? = null,
    val at: String,
    val pool: String,
    val host: String,
    val slot: Long,
    val epoch: Long,
    val slotInEpoch: Long,
    val hash: String,
    val status: String,
    val leios: BlockLeiosMetadata? = null,
) {
    companion object {
        fun from(
            block: Block,
            leios: BlockLeiosMetadata? = null,
        ): BlockView =
            BlockView(
                id = block.id,
                at = block.at,
                pool = block.pool,
                host = block.host,
                slot = block.slot,
                epoch = block.epoch,
                slotInEpoch = block.slotInEpoch,
                hash = block.hash,
                status = block.status,
                leios = leios,
            )
    }
}

data class LeiosActivityRequest(
    val requestId: String? = null,
    val epoch: Long? = null,
)

data class LeiosActivityScopeSummary(
    val announcedEbs: Int = 0,
    val certifiedEbs: Int = 0,
    val uncertifiedEbs: Int = 0,
    val pendingEbs: Int = 0,
    val certRbs: Int = 0,
    val endorsedTxs: Long = 0L,
    val directTxs: Long = 0L,
    val endorsedBytes: Long = 0L,
)

data class LeiosVoteSummary(
    val votesCast: Int = 0,
    val distinctEbsVoted: Int = 0,
    val votesSkipped: Int = 0,
    val skipReasons: Map<String, Int> = emptyMap(),
    val lastVoteAt: String? = null,
    val lastVoteSlot: Long? = null,
)

data class LeiosEntryVoteSummary(
    val votesCast: Int = 0,
    val seats: List<Long> = emptyList(),
    val votesSkipped: Int = 0,
    val skipReasons: List<String> = emptyList(),
    val nodeNames: List<String> = emptyList(),
)

data class LeiosPoolReadinessSummary(
    val totalPools: Int = 0,
    val blsActivePools: Int = 0,
    val committeeSelectedPools: Int = 0,
    val committeeCheckedPools: Int = 0,
    val tracingConfiguredProducers: Int = 0,
    val totalProducers: Int = 0,
    val pendingRestartProducers: Int = 0,
)

data class LeiosActivitySummary(
    val epoch: Long?,
    val myPools: LeiosActivityScopeSummary,
    val network: LeiosActivityScopeSummary,
    val myVotes: LeiosVoteSummary = LeiosVoteSummary(),
)

data class LeiosActivityEntry(
    val slot: Long,
    val epoch: Long,
    val slotInEpoch: Long,
    val at: String,
    val height: Long,
    val blockHash: String,
    val poolId: String,
    val poolName: String?,
    val isMine: Boolean,
    val leios: BlockLeiosMetadata,
    val myVotes: LeiosEntryVoteSummary? = null,
)

data class LeiosActivitySnapshot(
    val requestId: String? = null,
    val requestedEpoch: Long? = null,
    val availableEpochs: List<Long> = emptyList(),
    val networkKey: String? = null,
    val era: String? = null,
    val currentEpoch: Long? = null,
    val readiness: LeiosPoolReadinessSummary? = null,
    val summary: LeiosActivitySummary,
    val recent: List<LeiosActivityEntry>,
)

data class NodeLeiosStats(
    val dbVolatileEbs: Long? = null,
    val dbImmutableEbs: Long? = null,
    val dbCopiedEbs: Long? = null,
    val dbEvictedEbs: Long? = null,
    val dbWalBytes: Long? = null,
    val dbWritesAbandoned: Long? = null,
    val fetchBodyGoodBytes: Long? = null,
    val fetchBodyExtraBytes: Long? = null,
    val fetchBodyInvalidBytes: Long? = null,
    val fetchBodyEvictedBytes: Long? = null,
    val fetchTxsGoodBytes: Long? = null,
    val fetchTxsExtraBytes: Long? = null,
    val fetchTxsInvalidBytes: Long? = null,
    val fetchTxsEvictedBytes: Long? = null,
    val ebsForged: Long? = null,
    val certRbsForged: Long? = null,
    val quorumCertified: Long? = null,
    val votesCast: Long? = null,
    val votesSkipped: Long? = null,
    val lastVoteAt: String? = null,
    val quorumMissed: Long? = null,
    val aggregationFailures: Long? = null,
    val dbWarnings: Long? = null,
) {
    fun hasAnyValue(): Boolean =
        listOf<Any?>(
            dbVolatileEbs,
            dbImmutableEbs,
            dbCopiedEbs,
            dbEvictedEbs,
            dbWalBytes,
            dbWritesAbandoned,
            fetchBodyGoodBytes,
            fetchBodyExtraBytes,
            fetchBodyInvalidBytes,
            fetchBodyEvictedBytes,
            fetchTxsGoodBytes,
            fetchTxsExtraBytes,
            fetchTxsInvalidBytes,
            fetchTxsEvictedBytes,
            ebsForged,
            certRbsForged,
            quorumCertified,
            votesCast,
            votesSkipped,
            lastVoteAt,
            quorumMissed,
            aggregationFailures,
            dbWarnings,
        ).any { it != null }
}

data class LeiosLiveEventView(
    val type: String,
    val namespace: String,
    val timestamp: String,
    val slot: Long? = null,
    val ebHash: String? = null,
    val rbHash: String? = null,
    val detail: String? = null,
)

data class LeiosNodeLiveTelemetry(
    val nodeId: Long,
    val nodeName: String? = null,
    val ebsForged: Long = 0L,
    val certRbsForged: Long = 0L,
    val quorumCertified: Long = 0L,
    val votesCast: Long = 0L,
    val votesSkipped: Long = 0L,
    val votesSkippedByReason: Map<String, Long> = emptyMap(),
    val quorumMissed: Long = 0L,
    val aggregationFailures: Long = 0L,
    val dbWarnings: Long = 0L,
    val lastEbForgedAt: String? = null,
    val lastEbForgedSlot: Long? = null,
    val lastEbForgedHash: String? = null,
    val lastVoteAt: String? = null,
    val lastVoteSlot: Long? = null,
    val lastNotVotedAt: String? = null,
    val lastNotVotedReason: String? = null,
    val lastWarningAt: String? = null,
    val lastWarningDetail: String? = null,
    val recentEvents: List<LeiosLiveEventView> = emptyList(),
    val scopedToProducer: Boolean = false,
)
