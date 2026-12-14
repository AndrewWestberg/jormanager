package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.NodeTopologySnapshot
import com.swiftmako.jormanager.model.TopologyChildPoolSummary
import com.swiftmako.jormanager.model.TopologyRelayDrift
import com.swiftmako.jormanager.model.TopologyRelaySummary
import com.swiftmako.jormanager.model.TopologySaveRequest
import com.swiftmako.jormanager.model.TopologySaveResult
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.RelayRepository
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.data.domain.Sort
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

@Service
class TopologyService(
    private val nodeRepository: NodeRepository,
    private val hostRepository: HostRepository,
    private val fileRepository: FileRepository,
    private val relayRepository: RelayRepository,
    private val walletUtils: WalletUtils,
    private val nodeConfigurationFiles: NodeConfigurationFiles,
    private val jsonMapper: JsonMapper,
    @param:Qualifier("topologyPendingReloadNodeIds")
    private val topologyPendingReloadNodeIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
) {
    private val log by lazy { LoggerFactory.getLogger("TopologyService") }

    fun fetchSnapshots(nodeId: Long? = null): List<NodeTopologySnapshot> {
        val allActiveNodes =
            nodeRepository
                .findAll(Sort.by(Sort.Direction.ASC, "name"))
                .filter { !it.isDeleted }
        val standaloneNodes =
            allActiveNodes
                .filter { it.hasStandaloneProcess }
                .let { list -> if (nodeId != null) list.filter { it.id == nodeId } else list }

        if (standaloneNodes.isEmpty()) return emptyList()

        val hostsById = hostRepository.findAll().associateBy { it.id }
        val relaysByNodeId = relayRepository.findAll().groupBy { it.nodeId }
        val childPoolsByParentId =
            allActiveNodes
                .filter { it.type == "pool" && it.parentId != null }
                .groupBy { it.parentId!! }

        return standaloneNodes.map { node ->
            val id = requireNotNull(node.id)
            val host = hostsById[node.hostId]
            val childPools =
                childPoolsByParentId[id].orEmpty().map { child ->
                    val childId = requireNotNull(child.id)
                    TopologyChildPoolSummary(
                        id = childId,
                        name = child.name,
                        poolId = child.poolId,
                        relays = relaysByNodeId[childId].orEmpty().map { TopologyRelaySummary(it.addr, it.port) },
                    )
                }
            val dbTopologyJson = node.topologyFileId?.let { fileRepository.findByIdOrNull(it)?.content }
            val ownRelays = relaysByNodeId[id].orEmpty().map { TopologyRelaySummary(it.addr, it.port) }

            if (host == null) {
                return@map NodeTopologySnapshot(
                    nodeId = id,
                    nodeName = node.name,
                    nodeType = node.type,
                    hostId = node.hostId,
                    hostname = "unknown",
                    listen = node.listen,
                    port = node.port,
                    color = node.color,
                    source = SOURCE_UNREACHABLE,
                    error = "Host record ${node.hostId} not found",
                    dbTopologyJson = dbTopologyJson,
                    peerSnapshotFile = extractPeerSnapshotFile(dbTopologyJson),
                    dirty = id in topologyPendingReloadNodeIds,
                    childPools = childPools,
                )
            }

            inspectNodeTopology(
                node = node,
                host = host,
                dbTopologyJson = dbTopologyJson,
                ownRelays = ownRelays,
                childPools = childPools,
            )
        }
    }

    @Transactional
    fun saveTopology(request: TopologySaveRequest): TopologySaveResult {
        UUID.fromString(request.requestId)
        require(walletUtils.isValidSpendingPassword(request.spendingPassword)) { "Invalid spending password!" }
        val node = nodeRepository.findByIdOrNull(request.nodeId) ?: throw IllegalArgumentException("Node not found!")
        require(!node.isDeleted) { "Node not found!" }
        require(node.hasStandaloneProcess) {
            "Child pool shares its parent core node topology; edit the parent core node instead."
        }
        val host = hostRepository.findByIdOrNull(node.hostId) ?: throw IllegalArgumentException("Host not found!")
        val nodeFolder = safeNodeFolder(host, node)
        val topologyPath = "$nodeFolder/topology.json"
        val connection = HostConnection(host, node)

        val existingRemoteJson =
            if (connection.commandFileExists(topologyPath)) {
                connection.commandReadFile(topologyPath)
            } else {
                null
            }
        val dbTopologyJson = node.topologyFileId?.let { fileRepository.findByIdOrNull(it)?.content }
        val preservedPeerSnapshotFile =
            extractPeerSnapshotFile(existingRemoteJson)
                ?: extractPeerSnapshotFile(dbTopologyJson)

        val parsed =
            nodeConfigurationFiles.validateTopology(
                topologyBytes = request.topologyJson.toByteArray(Charsets.UTF_8),
                expectedPeerSnapshotFile = preservedPeerSnapshotFile,
                enforceExpectedPeerSnapshot = true,
            )
        val rendered = nodeConfigurationFiles.renderTopologyJson(parsed, preservedPeerSnapshotFile)

        // Atomic write via same-directory temp file + mv -f
        val tempPath = "$nodeFolder/.topology.json.tmp.${UUID.randomUUID()}"
        var moved = false
        try {
            connection.commandWriteFile(tempPath, rendered)
            connection.commandArgs(listOf("chmod", "644", tempPath))
            val stagedHash = sha256(connection.commandReadFile(tempPath))
            val expectedHash = sha256(rendered)
            require(stagedHash == expectedHash) { "Staged topology.json verification failed before atomic move." }
            connection.commandArgs(listOf("mv", "-f", tempPath, topologyPath))
            moved = true
            val finalHash = sha256(connection.commandReadFile(topologyPath))
            require(finalHash == expectedHash) { "Installed topology.json hash mismatch after atomic move." }
        } finally {
            if (!moved) {
                try {
                    connection.commandArgs(listOf("rm", "-f", tempPath))
                } catch (_: Throwable) {
                    // Best-effort temp file cleanup
                }
            }
        }

        val savedFile =
            fileRepository.save(
                File(
                    name = "${node.name}-topology.json-${System.currentTimeMillis()}",
                    content = rendered,
                ),
            )
        val savedFileId = requireNotNull(savedFile.id)
        nodeRepository.save(node.copy(topologyFileId = savedFileId))
        val nodeId = requireNotNull(node.id)
        topologyPendingReloadNodeIds.add(nodeId)

        return TopologySaveResult(
            requestId = request.requestId,
            nodeId = nodeId,
            topologyFileId = savedFileId,
            topologyJson = rendered,
            dirty = true,
            message = "${node.name} topology.json saved atomically. Click Apply Changes to reload with SIGHUP.",
        )
    }

    private fun inspectNodeTopology(
        node: Node,
        host: Host,
        dbTopologyJson: String?,
        ownRelays: List<TopologyRelaySummary>,
        childPools: List<TopologyChildPoolSummary>,
    ): NodeTopologySnapshot {
        val nodeId = requireNotNull(node.id)
        val nodeFolder =
            try {
                safeNodeFolder(host, node)
            } catch (e: Exception) {
                return NodeTopologySnapshot(
                    nodeId = nodeId,
                    nodeName = node.name,
                    nodeType = node.type,
                    hostId = node.hostId,
                    hostname = host.hostname,
                    listen = node.listen,
                    port = node.port,
                    color = node.color,
                    source = SOURCE_UNREACHABLE,
                    error = e.message ?: "Invalid node path",
                    dbTopologyJson = dbTopologyJson,
                    peerSnapshotFile = extractPeerSnapshotFile(dbTopologyJson),
                    dirty = nodeId in topologyPendingReloadNodeIds,
                    childPools = childPools,
                )
            }
        val connection = HostConnection(host, node)
        val topologyPath = "$nodeFolder/topology.json"
        val configPath = "$nodeFolder/config.json"

        return try {
            val topologyExists = connection.commandFileExists(topologyPath)
            val remoteTopologyJson = if (topologyExists) connection.commandReadFile(topologyPath) else null
            val configPeerSharing =
                runCatching {
                    if (connection.commandFileExists(configPath)) {
                        val configTree = jsonMapper.readTree(connection.commandReadFile(configPath))
                        configTree.get("PeerSharing")?.takeIf { it.isBoolean }?.asBoolean()
                    } else {
                        null
                    }
                }.getOrNull()

            val peerSnapshotRef =
                extractPeerSnapshotFile(remoteTopologyJson)
                    ?: extractPeerSnapshotFile(dbTopologyJson)
            val peerSnapshotPresent =
                runCatching {
                    val safeName = NodeConfigurationFiles.safeRelativeAssetFilename(peerSnapshotRef) ?: "peer-snapshot.json"
                    connection.commandFileExists("$nodeFolder/$safeName")
                }.getOrNull()

            val dbHashMismatch =
                if (remoteTopologyJson != null && dbTopologyJson != null) {
                    sha256(remoteTopologyJson) != sha256(dbTopologyJson)
                } else {
                    false
                }

            val relayDrift =
                if (node.type == "core" && remoteTopologyJson != null) {
                    computeRelayDrift(node.name, ownRelays, childPools, remoteTopologyJson)
                } else {
                    emptyList()
                }

            NodeTopologySnapshot(
                nodeId = nodeId,
                nodeName = node.name,
                nodeType = node.type,
                hostId = node.hostId,
                hostname = host.hostname,
                listen = node.listen,
                port = node.port,
                color = node.color,
                source = if (remoteTopologyJson != null) SOURCE_REMOTE else SOURCE_MISSING_REMOTE,
                error = if (remoteTopologyJson == null) "Remote topology.json not found at $topologyPath" else null,
                remoteTopologyJson = remoteTopologyJson,
                dbTopologyJson = dbTopologyJson,
                configPeerSharing = configPeerSharing,
                peerSnapshotPresent = peerSnapshotPresent,
                peerSnapshotFile = peerSnapshotRef,
                dbHashMismatch = dbHashMismatch,
                dirty = nodeId in topologyPendingReloadNodeIds,
                childPools = childPools,
                relayDrift = relayDrift,
            )
        } catch (e: Throwable) {
            log.warn("Unable to inspect topology for node ${node.name} on host ${host.hostname}: ${e.message}")
            NodeTopologySnapshot(
                nodeId = nodeId,
                nodeName = node.name,
                nodeType = node.type,
                hostId = node.hostId,
                hostname = host.hostname,
                listen = node.listen,
                port = node.port,
                color = node.color,
                source = SOURCE_UNREACHABLE,
                error = e.message ?: "Host ${host.hostname} is unreachable over SSH",
                remoteTopologyJson = null,
                dbTopologyJson = dbTopologyJson,
                configPeerSharing = null,
                peerSnapshotPresent = null,
                peerSnapshotFile = extractPeerSnapshotFile(dbTopologyJson),
                dbHashMismatch = false,
                dirty = nodeId in topologyPendingReloadNodeIds,
                childPools = childPools,
            )
        }
    }

    private fun computeRelayDrift(
        coreName: String,
        ownRelays: List<TopologyRelaySummary>,
        childPools: List<TopologyChildPoolSummary>,
        topologyJson: String,
    ): List<TopologyRelayDrift> {
        val localEndpoints = extractLocalRootEndpoints(topologyJson)
        val drift = mutableListOf<TopologyRelayDrift>()

        fun checkRelays(
            poolName: String,
            relays: List<TopologyRelaySummary>,
        ) {
            relays.forEach { relay ->
                val normalizedAddr = relay.addr.trim().lowercase()
                val matches =
                    if (relay.port == 0) {
                        localEndpoints.any { it.first == normalizedAddr }
                    } else {
                        (normalizedAddr to relay.port) in localEndpoints
                    }
                if (!matches) {
                    drift += TopologyRelayDrift(poolName = poolName, addr = relay.addr, port = relay.port)
                }
            }
        }

        checkRelays(coreName, ownRelays)
        childPools.forEach { child -> checkRelays(child.name, child.relays) }
        return drift
    }

    private fun extractLocalRootEndpoints(topologyJson: String): Set<Pair<String, Int>> {
        val tree = runCatching { jsonMapper.readTree(topologyJson) }.getOrNull() ?: return emptySet()
        val localRoots = tree.path("localRoots")
        if (!localRoots.isArray) return emptySet()
        val endpoints = mutableSetOf<Pair<String, Int>>()
        localRoots.forEach { group ->
            val accessPoints = group.path("accessPoints")
            if (accessPoints.isArray) {
                accessPoints.forEach { ap ->
                    val addr =
                        ap
                            .path("address")
                            .takeIf { it.isString }
                            ?.asString()
                            ?.trim()
                            ?.lowercase()
                    val port = ap.path("port").takeIf { it.isIntegralNumber }?.asInt()
                    if (!addr.isNullOrEmpty() && port != null) {
                        endpoints += addr to port
                    }
                }
            }
        }
        return endpoints
    }

    private fun extractPeerSnapshotFile(rawJson: String?): String? {
        if (rawJson.isNullOrBlank()) return null
        val tree: JsonNode = runCatching { jsonMapper.readTree(rawJson) }.getOrNull() ?: return null
        return tree
            .path("peerSnapshotFile")
            .takeIf { it.isString }
            ?.asString()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun safeNodeFolder(
        host: Host,
        node: Node,
    ): String {
        val home = host.nodeHomePath.trimEnd('/')
        require(
            home.matches(Regex("[A-Za-z0-9_./-]+")) &&
                !home.startsWith("-") &&
                !home.split('/').contains(".."),
        ) { "Invalid host nodeHomePath" }
        require(node.name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]*"))) { "Invalid node name" }
        return "$home/${node.name}"
    }

    private fun sha256(content: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(content.toByteArray(Charsets.UTF_8))
            .toHexString()

    companion object {
        const val SOURCE_REMOTE = "remote"
        const val SOURCE_UNREACHABLE = "unreachable"
        const val SOURCE_MISSING_REMOTE = "missing_remote"
    }
}
