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
import com.swiftmako.jormanager.model.TopologyUpdatePublicAliasRequest
import com.swiftmako.jormanager.model.TopologyUpdatePublicAliasResult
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
        val allStandaloneNodes = allActiveNodes.filter { it.hasStandaloneProcess }
        val targetNodes =
            if (nodeId != null) allStandaloneNodes.filter { it.id == nodeId } else allStandaloneNodes

        if (targetNodes.isEmpty()) return emptyList()

        val hostsById = hostRepository.findAll().associateBy { it.id }
        val relaysByNodeId = relayRepository.findAll().groupBy { it.nodeId }
        val childPoolsByParentId =
            allActiveNodes
                .filter { it.type == "pool" && it.parentId != null }
                .groupBy { it.parentId!! }

        return targetNodes.map { node ->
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
                    publicAddress = node.publicAddress,
                    publicPort = node.publicPort,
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
                allStandaloneNodes = allStandaloneNodes,
                hostsById = hostsById,
            )
        }
    }

    @Transactional
    fun updatePublicAlias(request: TopologyUpdatePublicAliasRequest): TopologyUpdatePublicAliasResult {
        UUID.fromString(request.requestId)
        val node = nodeRepository.findByIdOrNull(request.nodeId) ?: throw IllegalArgumentException("Node not found!")
        require(!node.isDeleted) { "Node not found!" }
        require(node.hasStandaloneProcess) {
            "Child pool shares its parent core node; set public aliases on standalone relay or core nodes."
        }

        val normalizedAddress =
            request.publicAddress
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { normalizePeerAddress(it) }

        val normalizedPort =
            if (normalizedAddress == null) {
                null
            } else {
                require(isValidPeerAddress(normalizedAddress)) {
                    "Public alias must be a valid IPv4, IPv6, or DNS hostname."
                }
                request.publicPort?.also { port ->
                    require(port in 1..65535) { "Public port must be between 1 and 65535." }
                }
            }

        nodeRepository.save(
            node.copy(
                publicAddress = normalizedAddress,
                publicPort = normalizedPort,
            ),
        )

        val message =
            if (normalizedAddress == null) {
                "Cleared public alias for ${node.name}."
            } else {
                val effectivePort = normalizedPort ?: node.port
                "Mapped ${node.name} to $normalizedAddress:$effectivePort."
            }

        return TopologyUpdatePublicAliasResult(
            requestId = request.requestId,
            nodeId = requireNotNull(node.id),
            publicAddress = normalizedAddress,
            publicPort = normalizedPort,
            message = message,
        )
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
        allStandaloneNodes: List<Node>,
        hostsById: Map<Long?, Host>,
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
                    publicAddress = node.publicAddress,
                    publicPort = node.publicPort,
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
                        com.swiftmako.jormanager.model.CardanoNodeConfig
                            .parse(configTree)
                            .peerSharing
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
                    computeRelayDrift(
                        coreNode = node,
                        ownRelays = ownRelays,
                        childPools = childPools,
                        topologyJson = remoteTopologyJson,
                        allStandaloneNodes = allStandaloneNodes,
                        hostsById = hostsById,
                    )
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
                publicAddress = node.publicAddress,
                publicPort = node.publicPort,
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
                publicAddress = node.publicAddress,
                publicPort = node.publicPort,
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
        coreNode: Node,
        ownRelays: List<TopologyRelaySummary>,
        childPools: List<TopologyChildPoolSummary>,
        topologyJson: String,
        allStandaloneNodes: List<Node>,
        hostsById: Map<Long?, Host>,
    ): List<TopologyRelayDrift> {
        data class UniqueRelay(
            val displayAddr: String,
            val normalizedAddr: String,
            val port: Int,
            val poolNames: LinkedHashSet<String> = linkedSetOf(),
        )

        val uniqueRelays = LinkedHashMap<Pair<String, Int>, UniqueRelay>()

        fun collectRelays(
            poolName: String,
            relays: List<TopologyRelaySummary>,
        ) {
            relays.forEach { relay ->
                val trimmed = normalizePeerAddress(relay.addr)
                val normalizedAddr = trimmed.lowercase()
                if (normalizedAddr.isEmpty()) return@forEach
                val entry =
                    uniqueRelays.getOrPut(normalizedAddr to relay.port) {
                        UniqueRelay(
                            displayAddr = trimmed,
                            normalizedAddr = normalizedAddr,
                            port = relay.port,
                        )
                    }
                entry.poolNames.add(poolName)
            }
        }

        collectRelays(coreNode.name, ownRelays)
        childPools.forEach { child -> collectRelays(child.name, child.relays) }

        if (uniqueRelays.isEmpty()) return emptyList()

        val localEndpoints = extractLocalRootEndpoints(topologyJson)
        val connectedManagedNodes =
            localEndpoints
                .mapNotNull { (addr, port) ->
                    resolveManagedTarget(
                        sourceNode = coreNode,
                        rawAddress = addr,
                        port = port,
                        allStandaloneNodes = allStandaloneNodes,
                        hostsById = hostsById,
                    )
                }.distinctBy { it.id }

        val drift = mutableListOf<TopologyRelayDrift>()
        uniqueRelays.values.forEach { relay ->
            val directMatch =
                if (relay.port == 0) {
                    localEndpoints.any { it.first == relay.normalizedAddr }
                } else {
                    (relay.normalizedAddr to relay.port) in localEndpoints
                }

            val managedAliasMatch =
                connectedManagedNodes.any { candidate ->
                    matchesManagedPublicEndpoint(
                        candidate = candidate,
                        candidateHost = hostsById[candidate.hostId],
                        normalizedAddr = relay.normalizedAddr,
                        port = relay.port,
                    )
                }

            if (!directMatch && !managedAliasMatch) {
                val suggested =
                    suggestManagedRelayForDrift(
                        normalizedAddr = relay.normalizedAddr,
                        port = relay.port,
                        connectedManagedNodes = connectedManagedNodes,
                        allStandaloneNodes = allStandaloneNodes,
                    )
                val orderedPools = relay.poolNames.toList()
                drift +=
                    TopologyRelayDrift(
                        poolName = orderedPools.first(),
                        poolNames = orderedPools,
                        addr = relay.displayAddr,
                        port = relay.port,
                        suggestedNodeId = suggested?.id,
                        suggestedNodeName = suggested?.name,
                    )
            }
        }
        return drift
    }

    internal fun resolveManagedTarget(
        sourceNode: Node,
        rawAddress: String,
        port: Int,
        allStandaloneNodes: List<Node>,
        hostsById: Map<Long?, Host>,
    ): Node? {
        val normalized = normalizePeerAddress(rawAddress).lowercase()
        if (normalized.isEmpty()) return null

        val candidates = allStandaloneNodes.filter { it.id != sourceNode.id }

        if (isLoopbackAddress(normalized)) {
            return candidates.firstOrNull { candidate ->
                candidate.hostId == sourceNode.hostId && candidate.port == port
            }
        }

        // Exact hostname, non-wildcard/non-loopback listen address, or explicit public alias
        candidates.forEach { candidate ->
            val hostName = hostsById[candidate.hostId]?.hostname?.trim()?.lowercase()
            val listenNorm = normalizePeerAddress(candidate.listen).lowercase()
            val publicAddr = candidate.publicAddress?.trim()?.let { normalizePeerAddress(it).lowercase() }
            val publicPort = candidate.publicPort ?: candidate.port

            if (hostName == normalized && candidate.port == port) return candidate
            if (
                !isWildcardBind(listenNorm) &&
                !isLoopbackAddress(listenNorm) &&
                listenNorm == normalized &&
                candidate.port == port
            ) {
                return candidate
            }
            if (publicAddr != null && publicAddr == normalized && publicPort == port) return candidate
        }

        // Unique DNS short-hostname <-> LAN/FQDN prefix match (e.g. handy <-> handy.lan)
        if (!isIpAddress(normalized)) {
            val matchingHostIds =
                candidates
                    .mapNotNull { candidate ->
                        val hostLower = hostsById[candidate.hostId]?.hostname?.trim()?.lowercase() ?: return@mapNotNull null
                        if (isIpAddress(hostLower) || isLoopbackAddress(hostLower)) return@mapNotNull null
                        val prefixMatch =
                            normalized.startsWith("$hostLower.") || hostLower.startsWith("$normalized.")
                        if (prefixMatch) candidate.hostId else null
                    }.distinct()

            if (matchingHostIds.size == 1) {
                val matchedHostId = matchingHostIds.first()
                return candidates.firstOrNull { it.hostId == matchedHostId && it.port == port }
            }
        }

        return null
    }

    private fun matchesManagedPublicEndpoint(
        candidate: Node,
        candidateHost: Host?,
        normalizedAddr: String,
        port: Int,
    ): Boolean {
        val publicAddr = candidate.publicAddress?.trim()?.let { normalizePeerAddress(it).lowercase() }
        val effectivePublicPort = candidate.publicPort ?: candidate.port
        if (publicAddr != null && publicAddr == normalizedAddr && (port == 0 || effectivePublicPort == port)) {
            return true
        }
        val hostLower = candidateHost?.hostname?.trim()?.lowercase()
        if (hostLower != null && hostLower == normalizedAddr && (port == 0 || candidate.port == port)) {
            return true
        }
        return false
    }

    private fun suggestManagedRelayForDrift(
        normalizedAddr: String,
        port: Int,
        connectedManagedNodes: List<Node>,
        allStandaloneNodes: List<Node>,
    ): Node? {
        val firstLabel = if (!isIpAddress(normalizedAddr)) normalizedAddr.substringBefore('.') else null
        val connectedUnmapped = connectedManagedNodes.filter { it.type == "relay" && it.publicAddress.isNullOrBlank() }

        if (firstLabel != null) {
            val connectedByNameAndPort =
                connectedUnmapped.filter {
                    it.name.equals(firstLabel, ignoreCase = true) && (port == 0 || it.port == port)
                }
            if (connectedByNameAndPort.size == 1) return connectedByNameAndPort.first()
        }

        if (port > 0) {
            val connectedByPort = connectedUnmapped.filter { it.port == port }
            if (connectedByPort.size == 1) return connectedByPort.first()
        }

        if (firstLabel != null) {
            val allUnmapped = allStandaloneNodes.filter { it.type == "relay" && it.publicAddress.isNullOrBlank() }
            val anyByNameAndPort =
                allUnmapped.filter {
                    it.name.equals(firstLabel, ignoreCase = true) && (port == 0 || it.port == port)
                }
            if (anyByNameAndPort.size == 1) return anyByNameAndPort.first()
        }

        return null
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
                            ?.let { normalizePeerAddress(it).lowercase() }
                    val port = ap.path("port").takeIf { it.isIntegralNumber }?.asInt()
                    if (!addr.isNullOrEmpty() && port != null) {
                        endpoints += addr to port
                    }
                }
            }
        }
        return endpoints
    }

    private fun normalizePeerAddress(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            val inner = trimmed.substring(1, trimmed.length - 1)
            if (isValidIpv6(inner)) return inner
        }
        return trimmed
    }

    private fun isLoopbackAddress(normalizedLower: String): Boolean = normalizedLower in LOOPBACK_ADDRESSES

    private fun isWildcardBind(normalizedLower: String): Boolean = normalizedLower in WILDCARD_BIND_ADDRESSES

    private fun isIpAddress(value: String): Boolean = isValidIpv4(value) || isValidIpv6(value)

    private fun isValidIpv4(value: String): Boolean = IPV4_REGEX.matches(value)

    private fun isValidIpv6(raw: String): Boolean {
        val value = raw.trim().removeSurrounding("[", "]")
        if (!value.contains(':') || !IPV6_CHARS_REGEX.matches(value)) return false
        val parts = value.split("::")
        if (parts.size > 2) return false

        fun expandSide(side: String): List<String>? {
            if (side.isEmpty()) return emptyList()
            val segments = side.split(':')
            val result = mutableListOf<String>()
            segments.forEachIndexed { idx, seg ->
                if (seg.contains('.')) {
                    if (idx != segments.lastIndex || !isValidIpv4(seg)) return null
                    result.add("0")
                    result.add("0")
                } else if (IPV6_SEGMENT_REGEX.matches(seg)) {
                    result.add(seg)
                } else {
                    return null
                }
            }
            return result
        }

        if (parts.size == 1) {
            val groups = expandSide(parts[0]) ?: return false
            return groups.size == 8
        }
        val left = expandSide(parts[0]) ?: return false
        val right = expandSide(parts[1]) ?: return false
        return left.size + right.size < 8
    }

    private fun isValidDnsHostname(value: String): Boolean {
        if (value.isEmpty() || value.length > 253 || value.any { it.isWhitespace() }) return false
        if (value.startsWith('.') || value.endsWith('.')) return false
        val labels = value.split('.')
        if (labels.any { !DNS_LABEL_REGEX.matches(it) }) return false
        if (labels.all { label -> label.all { it.isDigit() } }) return false
        return true
    }

    private fun isValidPeerAddress(raw: String): Boolean {
        val value = normalizePeerAddress(raw)
        if (value.isEmpty() || value.any { it.isWhitespace() }) return false
        return isValidIpv4(value) || isValidIpv6(value) || isValidDnsHostname(value)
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

        private val LOOPBACK_ADDRESSES = setOf("127.0.0.1", "localhost", "::1", "0:0:0:0:0:0:0:1")
        private val WILDCARD_BIND_ADDRESSES = setOf("0.0.0.0", "::", "0:0:0:0:0:0:0:0")
        private val IPV4_REGEX =
            Regex("^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$")
        private val IPV6_CHARS_REGEX = Regex("^[0-9a-fA-F:.]+$")
        private val IPV6_SEGMENT_REGEX = Regex("^[0-9a-fA-F]{1,4}$")
        private val DNS_LABEL_REGEX = Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")
    }
}
