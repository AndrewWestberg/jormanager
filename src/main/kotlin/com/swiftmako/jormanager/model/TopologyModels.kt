package com.swiftmako.jormanager.model

data class TopologyFetchRequest(
    val requestId: String,
    val nodeId: Long? = null,
)

data class TopologySaveRequest(
    val requestId: String,
    val nodeId: Long,
    val topologyJson: String,
    val spendingPassword: String,
)

data class TopologyApplyRequest(
    val requestId: String,
    val nodeIds: List<Long>? = null,
    val spendingPassword: String,
)

data class TopologyUpdatePublicAliasRequest(
    val requestId: String,
    val nodeId: Long,
    val publicAddress: String? = null,
    val publicPort: Int? = null,
)

data class TopologyUpdatePublicAliasResult(
    val requestId: String,
    val nodeId: Long,
    val publicAddress: String? = null,
    val publicPort: Int? = null,
    val message: String,
)

data class TopologyRelaySummary(
    val addr: String,
    val port: Int,
)

data class TopologyChildPoolSummary(
    val id: Long,
    val name: String,
    val poolId: String?,
    val relays: List<TopologyRelaySummary>,
)

data class TopologyRelayDrift(
    val poolName: String,
    val poolNames: List<String> = listOf(poolName),
    val addr: String,
    val port: Int,
    val suggestedNodeId: Long? = null,
    val suggestedNodeName: String? = null,
)

data class NodeTopologySnapshot(
    val nodeId: Long,
    val nodeName: String,
    val nodeType: String,
    val hostId: Long,
    val hostname: String,
    val listen: String,
    val port: Int,
    val publicAddress: String? = null,
    val publicPort: Int? = null,
    val color: String,
    val source: String,
    val error: String? = null,
    val remoteTopologyJson: String? = null,
    val dbTopologyJson: String? = null,
    val configPeerSharing: Boolean? = null,
    val peerSnapshotPresent: Boolean? = null,
    val peerSnapshotFile: String? = null,
    val dbHashMismatch: Boolean = false,
    val dirty: Boolean = false,
    val childPools: List<TopologyChildPoolSummary> = emptyList(),
    val relayDrift: List<TopologyRelayDrift> = emptyList(),
)

data class TopologySnapshotResponse(
    val requestId: String,
    val nodes: List<NodeTopologySnapshot>,
)

data class TopologySaveResult(
    val requestId: String,
    val nodeId: Long,
    val topologyFileId: Long,
    val topologyJson: String,
    val dirty: Boolean,
    val message: String,
)

data class TopologyApplyNodeResult(
    val nodeId: Long,
    val nodeName: String,
    val reloaded: Boolean,
    val pid: Long? = null,
    val error: String? = null,
)

data class TopologyApplyResult(
    val requestId: String,
    val results: List<TopologyApplyNodeResult>,
    val message: String,
)
