package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.CreateNodeRequest
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.GenesisLedgerDecoder
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.utils.Blake2b
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.time.Instant

/** Validates ordinary catalog selections before any node files are installed. */
@Service
class NodeConfigurationFiles(
    private val files: FileRepository
) {
    private val mapper = JsonMapper
        .builder()
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .build()
    private val prettyMapper = JsonMapper
        .builder()
        .enable(SerializationFeature.INDENT_OUTPUT)
        .build()
    private val assetNames = setOf(
        "byron-genesis.json",
        "shelley-genesis.json",
        "alonzo-genesis.json",
        "conway-genesis.json",
        "dijkstra-genesis.json",
        "config.json",
        "topology.json",
        "peer-snapshot.json",
        "checkpoints.json"
    )

    fun resolve(request: CreateNodeRequest): Map<String, ByteArray> {
        fun selected(
            id: Long,
            name: String
        ) = requireNotNull(files.findByIdOrNull(id)) { "Selected $name file not found: $id" }
        val configFile = selected(request.configFileId, "config")
        val topologyFileId = requireNotNull(request.topologyFileId) { "Selected topology file is required" }
        val assets = linkedMapOf(
            "byron-genesis.json" to selected(request.genesisByronFileId, "Byron genesis").content.toByteArray(Charsets.UTF_8),
            "shelley-genesis.json" to selected(request.genesisShelleyFileId, "Shelley genesis").content.toByteArray(Charsets.UTF_8),
            "alonzo-genesis.json" to selected(request.genesisAlonzoFileId, "Alonzo genesis").content.toByteArray(Charsets.UTF_8),
            "conway-genesis.json" to selected(request.genesisConwayFileId, "Conway genesis").content.toByteArray(Charsets.UTF_8),
            "config.json" to configFile.content.toByteArray(Charsets.UTF_8),
            "topology.json" to selected(topologyFileId, "topology").content.toByteArray(Charsets.UTF_8),
        )
        request.genesisDijkstraFileId?.let { assets["dijkstra-genesis.json"] = selected(it, "Dijkstra genesis").content.toByteArray(Charsets.UTF_8) }
        request.peerSnapshotFileId?.let { assets["peer-snapshot.json"] = selected(it, "peer snapshot").content.toByteArray(Charsets.UTF_8) }
        val config = parse(assets.getValue("config.json"), "config.json")
        if (config.hasNonNull("CheckpointsFile")) {
            val declared = config.path("CheckpointsFile").asString().substringAfterLast('/')
            val candidates =
                listOf(
                    configFile.name.removeSuffix("-config.json") + "-checkpoints.json",
                    declared,
                    "checkpoints.json",
                ).filter { it.isNotBlank() }.distinct()
            val checkpoints =
                candidates.firstNotNullOfOrNull(files::findByName)
                    ?: throw IllegalArgumentException("Referenced checkpoints file not found: ${candidates.first()}")
            assets["checkpoints.json"] = checkpoints.content.toByteArray(Charsets.UTF_8)
        }
        validate(assets, config)
        return assets
    }

    fun validate(assets: Map<String, ByteArray>) {
        validate(assets, parse(requireNotNull(assets["config.json"]) { "Selected config file is required" }, "config.json"))
    }

    private fun validate(
        assets: Map<String, ByteArray>,
        config: JsonNode
    ) {
        require(assetNames.containsAll(assets.keys)) { "Unsupported configuration filename" }
        val trees = assets.mapValues { (name, bytes) -> if (name == "config.json") config else parse(bytes, name) }
        rejectUnsupportedFileReferences(
            config,
            setOf(
                "GenesisFile",
                "ByronGenesisFile",
                "ShelleyGenesisFile",
                "AlonzoGenesisFile",
                "ConwayGenesisFile",
                "DijkstraGenesisFile",
                "CheckpointsFile"
            )
        )
        val eras = listOf("Byron", "Shelley", "Alonzo", "Conway") + if (config.hasNonNull("DijkstraGenesisFile")) listOf("Dijkstra") else emptyList()
        require(config.hasNonNull("DijkstraGenesisFile") == assets.containsKey("dijkstra-genesis.json")) {
            "Select Dijkstra genesis exactly when the selected config references DijkstraGenesisFile"
        }
        require(!config.hasNonNull("DijkstraGenesisHash") || config.hasNonNull("DijkstraGenesisFile")) { "Dijkstra genesis hash has no file reference" }
        eras.forEach { era ->
            val name = "${era.lowercase()}-genesis.json"
            val bytes = requireNotNull(assets[name]) { "Selected $era genesis file is required" }
            val reference = config.get("${era}GenesisFile")
            require(reference == null || reference.isString && reference.asString().isNotBlank()) { "Invalid $era genesis file reference" }
            val expected = config.get("${era}GenesisHash")
            if (expected != null) {
                require(expected.isString && expected.asString().matches(Regex("[0-9a-fA-F]{64}"))) { "Invalid configured $era genesis hash" }
                val matches = if (era == "Byron") {
                    GenesisLedgerDecoder.verifyByronGenesisHash(utf8(bytes), expected.asString().hexToByteArray())
                } else {
                    Blake2b.hash256(bytes).toHexString().equals(expected.asString(), ignoreCase = true)
                }
                require(matches) { "$era genesis hash does not match the selected config" }
            }
        }
        val byron = trees.getValue("byron-genesis.json")
        val shelley = trees.getValue("shelley-genesis.json")
        val magic = shelley.path("networkMagic")
        require(magic.isIntegralNumber && magic.canConvertToLong() && magic.asLong() in 0..4294967295L) { "Invalid Shelley network magic" }
        val byronMagic = byron.path("protocolConsts").path("protocolMagic")
        require(byronMagic.isIntegralNumber && byronMagic.canConvertToLong() && byronMagic.asLong() == magic.asLong()) { "Genesis network magic mismatch" }
        val start = byron.path("startTime")
        require(
            start.isIntegralNumber && start.canConvertToLong() && start.asLong() >= 0 &&
                Instant.parse(shelley.path("systemStart").stringValue()).epochSecond == start.asLong()
        ) { "Genesis system start mismatch" }
        require(config.path("RequiresNetworkMagic").asString() in setOf("RequiresMagic", "RequiresNoMagic")) { "Invalid network magic policy" }
        val topology = requireNotNull(trees["topology.json"]) { "Selected topology file is required" }
        validateTopologyNode(topology, hasPeerSnapshot = assets.containsKey("peer-snapshot.json"))
        val peerReference = topology.get("peerSnapshotFile")
        val needsPeers = peerReference != null && !peerReference.isNull
        if (needsPeers) {
            val peers = trees.getValue("peer-snapshot.json")
            val validPools = peers.path("bigLedgerPools").isArray
            val isValidV23 =
                peers.has("NetworkMagic") &&
                    peers.path("NetworkMagic").let { peerMagic ->
                        peerMagic.isIntegralNumber && peerMagic.canConvertToLong() && peerMagic.asLong() == magic.asLong()
                    } &&
                    peers.path("Point").isObject &&
                    validPools
            val isValidV2 =
                !peers.has("NetworkMagic") &&
                    validPools &&
                    (
                        peers.path("version").let { it.isIntegralNumber && it.canConvertToLong() && it.asLong() in 1L..2L } ||
                            peers.path("slotNo").let { it.isIntegralNumber && it.canConvertToLong() && it.asLong() >= 0L } ||
                            peers.path("slot").let { it.isIntegralNumber && it.canConvertToLong() && it.asLong() >= 0L }
                    )
            require(isValidV23 || isValidV2) { "Peer snapshot does not match the selected network" }
        }
        if (config.hasNonNull("CheckpointsFile")) {
            require(config.path("CheckpointsFile").isString && assets.containsKey("checkpoints.json")) { "Referenced checkpoints file is required" }
        }
    }

    fun validateTopology(
        topologyBytes: ByteArray,
        hasPeerSnapshot: Boolean? = null,
        expectedPeerSnapshotFile: String? = null,
        enforceExpectedPeerSnapshot: Boolean = false,
    ): ObjectNode {
        val topology = parse(topologyBytes, "topology.json") as ObjectNode
        validateTopologyNode(
            topology = topology,
            hasPeerSnapshot = hasPeerSnapshot,
            expectedPeerSnapshotFile = expectedPeerSnapshotFile,
            enforceExpectedPeerSnapshot = enforceExpectedPeerSnapshot,
        )
        return topology
    }

    fun renderTopologyJson(
        topology: ObjectNode,
        preservedPeerSnapshotFile: String? = null,
    ): String {
        val copy = topology.deepCopy()
        if (preservedPeerSnapshotFile != null) {
            copy.put("peerSnapshotFile", preservedPeerSnapshotFile)
        } else if (copy.has("peerSnapshotFile")) {
            copy.remove("peerSnapshotFile")
        }
        return prettyMapper.writeValueAsString(copy) + "\n"
    }

    private fun validateTopologyNode(
        topology: JsonNode,
        hasPeerSnapshot: Boolean? = null,
        expectedPeerSnapshotFile: String? = null,
        enforceExpectedPeerSnapshot: Boolean = false,
    ) {
        require(topology.isObject && topology.size() > 0) { "Topology JSON cannot be empty" }
        rejectUnsupportedFileReferences(topology, setOf("peerSnapshotFile"))
        val recognizedKeys = setOf("localRoots", "publicRoots", "bootstrapPeers", "useLedgerAfterSlot", "peerSnapshotFile")
        require(topology.propertyNames().any { it in recognizedKeys }) {
            "Topology JSON must define at least one P2P topology section"
        }

        val peerReference = topology.get("peerSnapshotFile")
        val needsPeers = peerReference != null && !peerReference.isNull
        if (hasPeerSnapshot != null) {
            require(needsPeers == hasPeerSnapshot) {
                "Select a peer snapshot exactly when the selected topology references peerSnapshotFile"
            }
        }
        if (needsPeers) {
            require(peerReference.isString && peerReference.asString().isNotBlank()) { "Invalid peer snapshot reference" }
        }
        if (enforceExpectedPeerSnapshot) {
            val actualRef = peerReference?.takeIf { !it.isNull }?.asString()
            require(actualRef == expectedPeerSnapshotFile) {
                "peerSnapshotFile is read-only and must match the node's configured peer snapshot reference"
            }
        }

        topology.get("useLedgerAfterSlot")?.takeIf { !it.isNull }?.let { slot ->
            require(slot.isIntegralNumber && slot.canConvertToLong() && slot.asLong() >= -1L) {
                "useLedgerAfterSlot must be an integer >= -1"
            }
        }

        topology.get("bootstrapPeers")?.takeIf { !it.isNull }?.let { peers ->
            require(peers.isArray) { "bootstrapPeers must be null or an array" }
            peers.forEachIndexed { idx, peer ->
                validateAccessPoint(peer, "bootstrapPeers[$idx]")
            }
        }

        topology.get("localRoots")?.takeIf { !it.isNull }?.let { roots ->
            require(roots.isArray) { "localRoots must be an array" }
            roots.forEachIndexed { idx, group ->
                require(group.isObject) { "localRoots[$idx] must be an object" }
                val accessPoints = group.get("accessPoints")
                require(accessPoints != null && accessPoints.isArray) { "localRoots[$idx].accessPoints must be an array" }
                accessPoints.forEachIndexed { apIdx, ap ->
                    validateAccessPoint(ap, "localRoots[$idx].accessPoints[$apIdx]")
                }
                group.get("advertise")?.takeIf { !it.isNull }?.let { adv ->
                    require(adv.isBoolean) { "localRoots[$idx].advertise must be a boolean" }
                }
                group.get("trustable")?.takeIf { !it.isNull }?.let { trustable ->
                    require(trustable.isBoolean) { "localRoots[$idx].trustable must be a boolean" }
                }
                listOf("valency", "warmValency", "hotValency").forEach { field ->
                    group.get(field)?.takeIf { !it.isNull }?.let { value ->
                        require(value.isIntegralNumber && value.canConvertToInt() && value.asInt() >= 0) {
                            "localRoots[$idx].$field must be a non-negative integer"
                        }
                    }
                }
                group.get("diffusionMode")?.takeIf { !it.isNull }?.let { mode ->
                    require(mode.isString && mode.asString() in setOf("InitiatorOnly", "InitiatorAndResponder")) {
                        "localRoots[$idx].diffusionMode must be InitiatorOnly or InitiatorAndResponder"
                    }
                }
            }
        }

        topology.get("publicRoots")?.takeIf { !it.isNull }?.let { roots ->
            require(roots.isArray) { "publicRoots must be an array" }
            roots.forEachIndexed { idx, group ->
                require(group.isObject) { "publicRoots[$idx] must be an object" }
                val accessPoints = group.get("accessPoints")
                require(accessPoints != null && accessPoints.isArray) { "publicRoots[$idx].accessPoints must be an array" }
                accessPoints.forEachIndexed { apIdx, ap ->
                    validateAccessPoint(ap, "publicRoots[$idx].accessPoints[$apIdx]")
                }
                group.get("advertise")?.takeIf { !it.isNull }?.let { adv ->
                    require(adv.isBoolean) { "publicRoots[$idx].advertise must be a boolean" }
                }
                group.get("valency")?.takeIf { !it.isNull }?.let { value ->
                    require(value.isIntegralNumber && value.canConvertToInt() && value.asInt() >= 0) {
                        "publicRoots[$idx].valency must be a non-negative integer"
                    }
                }
            }
        }
    }

    private fun validateAccessPoint(
        point: JsonNode,
        context: String,
    ) {
        require(point.isObject) { "$context must be an object" }
        val addressNode = point.get("address")
        require(addressNode != null && addressNode.isString && isValidPeerAddress(addressNode.asString())) {
            "$context.address must be a valid IPv4, IPv6, or DNS hostname"
        }
        val portNode = point.get("port")
        require(portNode != null && portNode.isIntegralNumber && portNode.canConvertToInt() && portNode.asInt() in 1..65535) {
            "$context.port must be an integer between 1 and 65535"
        }
    }

    fun renderTopology(assets: Map<String, ByteArray>): String {
        val topology = parse(assets.getValue("topology.json"), "topology.json") as ObjectNode
        if (topology.hasNonNull("peerSnapshotFile")) {
            require(assets.containsKey("peer-snapshot.json")) { "Referenced peer snapshot is required" }
            topology.put("peerSnapshotFile", "peer-snapshot.json")
        }
        return mapper.writeValueAsString(topology) + "\n"
    }

    private val fileReference = Regex("(file|files|path|paths|directory|directories|folder|folders)$", RegexOption.IGNORE_CASE)

    private fun rejectUnsupportedFileReferences(
        node: JsonNode,
        allowed: Set<String> = emptySet()
    ) {
        if (node.isObject) {
            node.properties().forEach { (key, value) ->
                require(!fileReference.containsMatchIn(key) || key in allowed || value.isNull) { "Unsupported local file reference: $key" }
                if (value.isContainer) rejectUnsupportedFileReferences(value)
            }
        } else if (node.isArray) {
            node.forEach { rejectUnsupportedFileReferences(it) }
        }
    }

    private fun parse(
        bytes: ByteArray,
        name: String
    ): JsonNode =
        mapper.readTree(utf8(bytes)).also {
            require(it != null && it.isObject) { "Invalid JSON object in $name" }
        }

    private fun utf8(bytes: ByteArray): String =
        Charsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()

    companion object {
        private val SAFE_RELATIVE_ASSET_PATH = Regex("[A-Za-z0-9._/-]+")
        private val IPV4_PATTERN =
            Regex("^((25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)$")
        private val IPV6_CHARS = Regex("^[0-9a-fA-F:.]+$")
        private val DNS_LABEL = Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")

        fun isValidPeerAddress(raw: String?): Boolean {
            val address = raw?.trim() ?: return false
            if (address.isEmpty() || address.length > 253 || address.any { it.isWhitespace() }) return false
            if (IPV4_PATTERN.matches(address)) return true
            if (address.contains(':')) {
                if (!IPV6_CHARS.matches(address)) return false
                return runCatching { InetAddress.getByName(address) is Inet6Address }.getOrDefault(false)
            }
            if (address.startsWith('.') || address.endsWith('.')) return false
            val labels = address.split('.')
            if (labels.any { !DNS_LABEL.matches(it) }) return false
            // Reject purely numeric labels (e.g. malformed IPv4 like 999.1.1.1 or bare numbers)
            if (labels.all { label -> label.all { it.isDigit() } }) return false
            return true
        }

        fun safeRelativeAssetFilename(raw: String?): String? =
            raw
                ?.trim()
                ?.takeIf {
                    it.isNotEmpty() &&
                        !it.startsWith("/") &&
                        !it.startsWith("-") &&
                        !it.contains("\\") &&
                        !it.split('/').contains("..") &&
                        it.matches(SAFE_RELATIVE_ASSET_PATH)
                }

        fun resolveInstalledFilename(
            canonicalName: String,
            config: JsonNode,
            topology: JsonNode,
            exists: (String) -> Boolean,
        ): String? {
            val declared =
                when (canonicalName) {
                    "byron-genesis.json" ->
                        config.stringField("ByronGenesisFile") ?: config.stringField("GenesisFile")
                    "shelley-genesis.json" -> config.stringField("ShelleyGenesisFile")
                    "alonzo-genesis.json" -> config.stringField("AlonzoGenesisFile")
                    "conway-genesis.json" -> config.stringField("ConwayGenesisFile")
                    "dijkstra-genesis.json" -> config.stringField("DijkstraGenesisFile")
                    "checkpoints.json" -> config.stringField("CheckpointsFile")
                    "peer-snapshot.json" -> topology.stringField("peerSnapshotFile")
                    else -> null
                }?.let(::safeRelativeAssetFilename)
            return listOfNotNull(declared, canonicalName)
                .distinct()
                .firstOrNull(exists)
        }

        private fun JsonNode.stringField(field: String): String? = path(field).takeIf { it.isString }?.asString()
    }
}
