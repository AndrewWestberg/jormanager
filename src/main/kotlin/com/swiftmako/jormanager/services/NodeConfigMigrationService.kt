package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.model.CardanoNodeConfig
import com.swiftmako.jormanager.model.CardanoNodeConfigFormat
import com.swiftmako.jormanager.model.CardanoVersionComparator
import com.swiftmako.jormanager.model.CompanionFilePlan
import com.swiftmako.jormanager.model.ConfigMigrationPlan
import com.swiftmako.jormanager.model.NodeConfigMigrationItem
import com.swiftmako.jormanager.model.ParsedNodeConfig
import com.swiftmako.jormanager.model.UnresolvedMigrationItem
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

data class UpstreamCatalogMatch(
    val networkName: String,
    val configFile: File,
    val parsedConfig: ParsedNodeConfig,
    val configTree: ObjectNode,
)

/**
 * Inspects a live node's config.json, matches it to its upstream catalog environment,
 * detects customizations vs obsolete defaults, and builds a safe migration plan to v5+.
 */
@Service
class NodeConfigMigrationService
    @Autowired
    constructor(
        private val customizer: NodeConfigCustomizer,
    ) {
        constructor() : this(NodeConfigCustomizer())

        private val prettyMapper: JsonMapper =
            JsonMapper
                .builder()
                .enable(SerializationFeature.INDENT_OUTPUT)
                .build()

        fun detectUpstreamMatch(
            currentParsed: ParsedNodeConfig,
            allFiles: List<File>,
        ): UpstreamCatalogMatch? {
            val currentByron = currentParsed.byronGenesisHash?.lowercase() ?: return null
            val currentShelley = currentParsed.shelleyGenesisHash?.lowercase() ?: return null

            val canonicalCandidates =
                listOf("mainnet", "preprod", "preview").mapNotNull { env ->
                    allFiles.firstOrNull { it.name.equals("$env-config.json", ignoreCase = true) }?.let { env to it }
                }

            for ((env, file) in canonicalCandidates) {
                val tree = runCatching { prettyMapper.readTree(file.content) as? ObjectNode }.getOrNull() ?: continue
                val parsed = runCatching { CardanoNodeConfig.parse(tree) }.getOrNull() ?: continue
                if (!parsed.isSchemaEnvelope) continue
                if (parsed.byronGenesisHash?.equals(currentByron, ignoreCase = true) == true &&
                    parsed.shelleyGenesisHash?.equals(currentShelley, ignoreCase = true) == true
                ) {
                    return UpstreamCatalogMatch(
                        networkName = env,
                        configFile = file,
                        parsedConfig = parsed,
                        configTree = tree,
                    )
                }
            }
            return null
        }

        fun evaluateUpgradeAvailability(
            currentParsed: ParsedNodeConfig,
            upstreamMatch: UpstreamCatalogMatch,
            companionFiles: List<CompanionFilePlan>,
        ): Pair<Boolean, List<String>> {
            val reasons = mutableListOf<String>()
            val upstream = upstreamMatch.parsedConfig

            if (currentParsed.format == CardanoNodeConfigFormat.LEGACY_FLAT) {
                reasons += "Legacy flat config format → Schema v${upstream.schemaVersion ?: 5}"
            } else {
                val curVer = currentParsed.schemaVersion ?: 0
                val upVer = upstream.schemaVersion ?: 0
                if (curVer > upVer) {
                    return false to emptyList()
                }
                if (upVer > curVer) {
                    reasons += "Schema v$curVer → Schema v$upVer"
                } else if (upVer == curVer && upstream.schemaUrl != null && currentParsed.schemaUrl != upstream.schemaUrl) {
                    reasons += "Upstream \$schema updated"
                }
            }

            val upMin = upstream.minNodeVersion
            if (upMin != null && !CardanoVersionComparator.isAtLeast(currentParsed.minNodeVersion, upMin)) {
                reasons += "MinNodeVersion ${currentParsed.minNodeVersion ?: "unset"} → $upMin"
            }

            val upDijkstra = upstream.dijkstraGenesisHash
            if (upDijkstra != null) {
                val curDijkstra = currentParsed.dijkstraGenesisHash
                if (curDijkstra == null) {
                    reasons += "Adds required DijkstraGenesisFile & DijkstraGenesisHash"
                } else if (!curDijkstra.equals(upDijkstra, ignoreCase = true)) {
                    reasons += "Updates DijkstraGenesisHash to match upstream ${upstreamMatch.networkName}"
                }
            }

            val upCheckpoints = upstream.checkpointsFileHash
            if (upCheckpoints != null) {
                val curCheckpoints = currentParsed.checkpointsFileHash
                if (curCheckpoints == null) {
                    reasons += "Adds CheckpointsFile & CheckpointsFileHash"
                } else if (!curCheckpoints.equals(upCheckpoints, ignoreCase = true)) {
                    reasons += "Updates CheckpointsFileHash to match upstream"
                }
            }

            companionFiles.forEach { companion ->
                when (companion.status) {
                    "WILL_DEPLOY" -> reasons += "Deploys missing companion file ${companion.filename}"
                    "WILL_REPLACE" -> reasons += "Replaces ${companion.filename} with hash-verified upstream file"
                }
            }

            return reasons.isNotEmpty() to reasons
        }

        fun planMigration(
            node: Node,
            currentTree: ObjectNode,
            upstreamMatch: UpstreamCatalogMatch,
            companionFiles: List<CompanionFilePlan>,
        ): ConfigMigrationPlan {
            val currentParsed = CardanoNodeConfig.parse(currentTree)
            val proposed = upstreamMatch.configTree.deepCopy()
            val managed = mutableListOf<NodeConfigMigrationItem>()
            val preserved = mutableListOf<NodeConfigMigrationItem>()
            val upstreamUpdates = mutableListOf<NodeConfigMigrationItem>()
            val dropped = mutableListOf<NodeConfigMigrationItem>()
            val unresolved = mutableListOf<UnresolvedMigrationItem>()

            val promConfig = extractPrometheusConfig(currentTree) ?: PrometheusConfig("127.0.0.1", node.promPort, "suffix")
            val hasForwarder = extractHasForwarder(currentTree, defaultValue = node.tracingPort != null)
            val extraRootBackends = extractExtraRootBackends(currentTree)
            val customRootDetail = extractCustomRootDetail(currentTree, currentParsed, unresolved)

            val rawPeerSharingNode =
                if (currentParsed.isSchemaEnvelope) {
                    currentTree.path("Configuration").path("Network").get("PeerSharing")
                } else {
                    currentTree.get("PeerSharing")
                }
            val peerSharing =
                when {
                    rawPeerSharingNode == null || rawPeerSharingNode.isNull -> node.type == "relay"
                    rawPeerSharingNode.isBoolean -> rawPeerSharingNode.asBoolean()
                    else -> {
                        unresolved +=
                            UnresolvedMigrationItem(
                                id = "unresolved-peer-sharing",
                                sourcePath =
                                    if (currentParsed.isSchemaEnvelope) {
                                        "/Configuration/Network/PeerSharing"
                                    } else {
                                        "/PeerSharing"
                                    },
                                valueJson = rawPeerSharingNode.toString(),
                                reason = "Invalid PeerSharing value $rawPeerSharingNode (expected boolean). Defaulted in draft; choose Drop, Keep, or Edit.",
                                suggestedTargetPaths = listOf("/Configuration/Network/PeerSharing"),
                            )
                        node.type == "relay"
                    }
                }

            val rawMaxConcurrencyNode =
                if (currentParsed.isSchemaEnvelope) {
                    currentTree.path("Configuration").path("Network").get("MaxConcurrencyDeadline")
                } else {
                    currentTree.get("MaxConcurrencyDeadline")
                }
            val validMaxConcurrencyNode = validUint64Node(rawMaxConcurrencyNode)
            val maxConcurrency =
                if (validMaxConcurrencyNode != null && validMaxConcurrencyNode.canConvertToInt()) {
                    validMaxConcurrencyNode.asInt()
                } else {
                    if (rawMaxConcurrencyNode != null && !rawMaxConcurrencyNode.isNull && validMaxConcurrencyNode == null) {
                        unresolved +=
                            UnresolvedMigrationItem(
                                id = "unresolved-max-concurrency",
                                sourcePath =
                                    if (currentParsed.isSchemaEnvelope) {
                                        "/Configuration/Network/MaxConcurrencyDeadline"
                                    } else {
                                        "/MaxConcurrencyDeadline"
                                    },
                                valueJson = rawMaxConcurrencyNode.toString(),
                                reason = "Invalid MaxConcurrencyDeadline $rawMaxConcurrencyNode (must be an integer >= 0). Defaulted in draft; choose Drop, Keep, or Edit.",
                                suggestedTargetPaths = listOf("/Configuration/Network/MaxConcurrencyDeadline"),
                            )
                    }
                    if (node.type == "relay") 4 else 2
                }

            val rawConsensusModeNode =
                if (currentParsed.isSchemaEnvelope) {
                    currentTree.path("Configuration").path("Consensus").get("ConsensusMode")
                } else {
                    currentTree.get("ConsensusMode")
                }
            val rawConsensusMode =
                rawConsensusModeNode
                    ?.takeIf { it.isString }
                    ?.asString()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            val consensusMode =
                when {
                    rawConsensusModeNode == null || rawConsensusModeNode.isNull -> upstreamMatch.parsedConfig.consensusMode
                    rawConsensusMode != null && rawConsensusMode in NodeConfigCustomizer.VALID_CONSENSUS_MODES -> rawConsensusMode
                    else -> {
                        unresolved +=
                            UnresolvedMigrationItem(
                                id = "unresolved-consensus-mode",
                                sourcePath =
                                    if (currentParsed.isSchemaEnvelope) {
                                        "/Configuration/Consensus/ConsensusMode"
                                    } else {
                                        "/ConsensusMode"
                                    },
                                valueJson = rawConsensusModeNode.toString(),
                                reason = "Invalid ConsensusMode $rawConsensusModeNode (expected PraosMode or GenesisMode). Defaulted in draft; choose Drop, Keep, or Edit.",
                                suggestedTargetPaths = listOf("/Configuration/Consensus/ConsensusMode"),
                            )
                        upstreamMatch.parsedConfig.consensusMode?.takeIf { it in NodeConfigCustomizer.VALID_CONSENSUS_MODES }
                            ?: "PraosMode"
                    }
                }

            val snapshotSettings = extractSnapshotSettings(currentTree, currentParsed, unresolved, dropped)
            val forwarderSettings = extractForwarderSettings(currentTree)
            val isDijkstraCore =
                node.type == "core" &&
                    (upstreamMatch.parsedConfig.dijkstraGenesisFile != null || currentParsed.dijkstraGenesisFile != null)
            val customTraceOverrides =
                extractCustomTraceOptions(
                    root = currentTree,
                    upstreamTemplate = upstreamMatch.configTree,
                    currentParsed = currentParsed,
                    unresolved = unresolved,
                    isDijkstraCore = isDijkstraCore,
                )

            customizer.customize(
                proposed,
                NodeConfigCustomizationOptions(
                    nodeType = node.type,
                    prometheusListen = promConfig.listen,
                    promPort = promConfig.port,
                    prometheusSuffix = promConfig.suffixMode,
                    enableForwarder = hasForwarder,
                    extraRootBackends = extraRootBackends,
                    rootDetail = customRootDetail,
                    consensusMode = consensusMode,
                    peerSharing = peerSharing,
                    maxConcurrencyDeadline = maxConcurrency,
                    snapshotInterval = snapshotSettings.interval,
                    numOfDiskSnapshots = snapshotSettings.numOfDiskSnapshots,
                    traceOptionOverrides = customTraceOverrides,
                    forwarderQueueSize = forwarderSettings.first,
                    forwarderMaxReconnectDelay = forwarderSettings.second,
                ),
            )

            val proposedConfig = proposed.get("Configuration") as ObjectNode
            if (validMaxConcurrencyNode != null && !validMaxConcurrencyNode.canConvertToInt()) {
                val proposedNet = (proposedConfig.get("Network") as? ObjectNode) ?: proposedConfig.putObject("Network")
                proposedNet.set("MaxConcurrencyDeadline", validMaxConcurrencyNode.deepCopy())
            }
            // Preserve the node's existing on-disk relative genesis/checkpoint filenames so migration never
            // breaks nodes whose files are named e.g. mainnet-byron-genesis.json or genesis/shelley-genesis.json.
            val proposedProtocol = proposedConfig.get("Protocol") as? ObjectNode
            if (proposedProtocol != null) {
                listOf(
                    "ByronGenesisFile" to currentParsed.byronGenesisFile,
                    "ShelleyGenesisFile" to currentParsed.shelleyGenesisFile,
                    "AlonzoGenesisFile" to currentParsed.alonzoGenesisFile,
                    "ConwayGenesisFile" to currentParsed.conwayGenesisFile,
                ).forEach { (field, existingFile) ->
                    val safeExisting = NodeConfigurationFiles.safeRelativeAssetFilename(existingFile)
                    if (safeExisting != null && safeExisting != proposedProtocol.get(field)?.asString()) {
                        proposedProtocol.put(field, safeExisting)
                        preserved +=
                            NodeConfigMigrationItem(
                                id = "preserved-protocol-$field",
                                sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/Protocol/$field" else "/$field",
                                targetPath = "/Configuration/Protocol/$field",
                                oldValue = safeExisting,
                                newValue = safeExisting,
                                description = "Preserved existing on-disk $field path",
                            )
                    } else if (!existingFile.isNullOrBlank() && safeExisting == null) {
                        val canonical = proposedProtocol.get(field)?.asString() ?: field
                        unresolved +=
                            UnresolvedMigrationItem(
                                id = "unresolved-protocol-path-$field",
                                sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/Protocol/$field" else "/$field",
                                valueJson = "\"$existingFile\"",
                                reason =
                                    "Existing $field path '$existingFile' is not a safe relative filename and was rewritten to '$canonical'. Verify '$canonical' exists in the node directory before restarting.",
                                suggestedTargetPaths = listOf("/Configuration/Protocol/$field"),
                            )
                    }
                }
                val safeCheckpoints = NodeConfigurationFiles.safeRelativeAssetFilename(currentParsed.checkpointsFile)
                if (safeCheckpoints != null &&
                    proposedProtocol.has("CheckpointsFile") &&
                    companionFiles.any { it.filename == safeCheckpoints }
                ) {
                    proposedProtocol.put("CheckpointsFile", safeCheckpoints)
                } else if (!currentParsed.checkpointsFile.isNullOrBlank() &&
                    safeCheckpoints == null &&
                    proposedProtocol.has("CheckpointsFile")
                ) {
                    val canonical = proposedProtocol.get("CheckpointsFile")?.asString() ?: "checkpoints.json"
                    unresolved +=
                        UnresolvedMigrationItem(
                            id = "unresolved-protocol-path-CheckpointsFile",
                            sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/Protocol/CheckpointsFile" else "/CheckpointsFile",
                            valueJson = "\"${currentParsed.checkpointsFile}\"",
                            reason =
                                "Existing CheckpointsFile path '${currentParsed.checkpointsFile}' is not a safe relative filename and was rewritten to '$canonical'.",
                            suggestedTargetPaths = listOf("/Configuration/Protocol/CheckpointsFile"),
                        )
                }
                val safeDijkstra = NodeConfigurationFiles.safeRelativeAssetFilename(currentParsed.dijkstraGenesisFile)
                if (safeDijkstra != null &&
                    proposedProtocol.has("DijkstraGenesisFile") &&
                    companionFiles.any { it.filename == safeDijkstra }
                ) {
                    proposedProtocol.put("DijkstraGenesisFile", safeDijkstra)
                } else if (!currentParsed.dijkstraGenesisFile.isNullOrBlank() &&
                    safeDijkstra == null &&
                    proposedProtocol.has("DijkstraGenesisFile")
                ) {
                    val canonical = proposedProtocol.get("DijkstraGenesisFile")?.asString() ?: "dijkstra-genesis.json"
                    unresolved +=
                        UnresolvedMigrationItem(
                            id = "unresolved-protocol-path-DijkstraGenesisFile",
                            sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/Protocol/DijkstraGenesisFile" else "/DijkstraGenesisFile",
                            valueJson = "\"${currentParsed.dijkstraGenesisFile}\"",
                            reason =
                                "Existing DijkstraGenesisFile path '${currentParsed.dijkstraGenesisFile}' is not a safe relative filename and was rewritten to '$canonical'.",
                            suggestedTargetPaths = listOf("/Configuration/Protocol/DijkstraGenesisFile"),
                        )
                }
            }

            val proposedLedgerDb = proposedConfig.path("Storage").get("LedgerDB") as? ObjectNode
            if (snapshotSettings.mithril && proposedLedgerDb != null) {
                proposedLedgerDb.put("Snapshots", "Mithril")
            } else if (proposedLedgerDb != null) {
                val proposedSnapshots =
                    (proposedLedgerDb.get("Snapshots") as? ObjectNode)
                        ?: proposedLedgerDb.putObject("Snapshots")
                if (snapshotSettings.intervalNode != null) {
                    proposedSnapshots.set("Interval", snapshotSettings.intervalNode.deepCopy())
                } else {
                    proposedSnapshots.put("Interval", snapshotSettings.interval)
                }
                if (snapshotSettings.numOfDiskSnapshotsNode != null) {
                    proposedSnapshots.set("NumOfDiskSnapshots", snapshotSettings.numOfDiskSnapshotsNode.deepCopy())
                } else {
                    proposedSnapshots.put("NumOfDiskSnapshots", snapshotSettings.numOfDiskSnapshots)
                }
                snapshotSettings.minDelay?.let { proposedSnapshots.set("MinDelay", it.deepCopy()) }
                snapshotSettings.maxDelay?.let { proposedSnapshots.set("MaxDelay", it.deepCopy()) }
                snapshotSettings.offset?.let { proposedSnapshots.set("Offset", it.deepCopy()) }
                snapshotSettings.rateLimit?.let { proposedSnapshots.set("RateLimit", it.deepCopy()) }
            }

            // Preserve custom root TraceOptions[""] severity / maxFrequency if operator customized them
            val currentRootTrace =
                currentTree
                    .path("Configuration")
                    .path("HermodTracing")
                    .path("TraceOptions")
                    .get("")
                    ?.takeIf { it.isObject }
                    ?: currentTree.path("TraceOptions").get("")?.takeIf { it.isObject }
            val proposedRootTrace =
                proposedConfig
                    .path("HermodTracing")
                    .path("TraceOptions")
                    .get("") as? ObjectNode
            if (currentRootTrace != null && proposedRootTrace != null) {
                currentRootTrace.get("severity")?.takeIf { !it.isNull }?.let { sev ->
                    val sevText = sev.takeIf { it.isString }?.asString()?.trim()
                    if (sevText != null && sevText in VALID_TRACE_SEVERITIES) {
                        val defaultSev = proposedRootTrace.get("severity")?.asString()
                        proposedRootTrace.put("severity", sevText)
                        if (sevText != defaultSev) {
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-root-severity",
                                    sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/HermodTracing/TraceOptions//severity" else "/TraceOptions//severity",
                                    targetPath = "/Configuration/HermodTracing/TraceOptions//severity",
                                    oldValue = sevText,
                                    newValue = sevText,
                                    description = "Preserved custom root tracing severity",
                                )
                        }
                    } else {
                        unresolved +=
                            UnresolvedMigrationItem(
                                id = "unresolved-root-severity",
                                sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/HermodTracing/TraceOptions//severity" else "/TraceOptions//severity",
                                valueJson = sev.toString(),
                                reason = "Invalid root trace severity $sev (expected one of ${VALID_TRACE_SEVERITIES.joinToString(", ")})",
                                suggestedTargetPaths = listOf("/Configuration/HermodTracing/TraceOptions//severity"),
                            )
                    }
                }
                currentRootTrace.get("maxFrequency")?.takeIf { !it.isNull }?.let { freq ->
                    if (freq.isNumber && freq.decimalValue() >= java.math.BigDecimal.ZERO) {
                        proposedRootTrace.set("maxFrequency", freq.deepCopy())
                        preserved +=
                            NodeConfigMigrationItem(
                                id = "preserved-root-maxFrequency",
                                sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/HermodTracing/TraceOptions//maxFrequency" else "/TraceOptions//maxFrequency",
                                targetPath = "/Configuration/HermodTracing/TraceOptions//maxFrequency",
                                oldValue = freq.toString(),
                                newValue = freq.toString(),
                                description = "Preserved custom root tracing maxFrequency",
                            )
                    } else {
                        unresolved +=
                            UnresolvedMigrationItem(
                                id = "unresolved-root-maxFrequency",
                                sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/HermodTracing/TraceOptions//maxFrequency" else "/TraceOptions//maxFrequency",
                                valueJson = freq.toString(),
                                reason = "Invalid root trace maxFrequency $freq (must be a non-negative number)",
                                suggestedTargetPaths = listOf("/Configuration/HermodTracing/TraceOptions//maxFrequency"),
                            )
                    }
                }
            }

            // Record managed settings
            managed +=
                NodeConfigMigrationItem(
                    id = "managed-prometheus",
                    sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/HermodTracing/TraceOptions//backends" else "/TraceOptions//backends",
                    targetPath = "/Configuration/HermodTracing/TraceOptions//backends",
                    newValue = "PrometheusSimple ${promConfig.suffixMode} ${promConfig.listen} ${promConfig.port}",
                    description = "Preserved node Prometheus metrics endpoint",
                )
            if (extraRootBackends.isNotEmpty()) {
                preserved +=
                    NodeConfigMigrationItem(
                        id = "preserved-root-backends",
                        sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/HermodTracing/TraceOptions//backends" else "/TraceOptions//backends",
                        targetPath = "/Configuration/HermodTracing/TraceOptions//backends",
                        oldValue = extraRootBackends.joinToString(", "),
                        newValue = extraRootBackends.joinToString(", "),
                        description = "Preserved custom root tracing backend(s)",
                    )
            }
            if (customRootDetail != null) {
                preserved +=
                    NodeConfigMigrationItem(
                        id = "preserved-root-detail",
                        sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/HermodTracing/TraceOptions//detail" else "/TraceOptions//detail",
                        targetPath = "/Configuration/HermodTracing/TraceOptions//detail",
                        oldValue = customRootDetail,
                        newValue = customRootDetail,
                        description = "Preserved custom root tracing detail level",
                    )
            }
            managed +=
                NodeConfigMigrationItem(
                    id = "managed-peersharing",
                    sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/Network/PeerSharing" else "/PeerSharing",
                    targetPath = "/Configuration/Network/PeerSharing",
                    newValue = peerSharing.toString(),
                    description = "Preserved PeerSharing policy for ${node.type} node",
                )
            managed +=
                NodeConfigMigrationItem(
                    id = "managed-concurrency",
                    sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/Network/MaxConcurrencyDeadline" else "/MaxConcurrencyDeadline",
                    targetPath = "/Configuration/Network/MaxConcurrencyDeadline",
                    newValue = validMaxConcurrencyNode?.toString() ?: maxConcurrency.toString(),
                    description = "Preserved MaxConcurrencyDeadline for ${node.type} node",
                )
            managed +=
                NodeConfigMigrationItem(
                    id = "managed-snapshots",
                    sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/Storage/LedgerDB/Snapshots" else "/LedgerDB",
                    targetPath = "/Configuration/Storage/LedgerDB/Snapshots",
                    newValue =
                        if (snapshotSettings.mithril) {
                            "Mithril"
                        } else {
                            val iv = snapshotSettings.intervalNode?.toString() ?: snapshotSettings.interval.toString()
                            val num = snapshotSettings.numOfDiskSnapshotsNode?.toString() ?: snapshotSettings.numOfDiskSnapshots.toString()
                            "Interval=$iv, NumOfDiskSnapshots=$num"
                        },
                    description =
                        if (snapshotSettings.mithril) {
                            "Preserved Mithril snapshot policy"
                        } else {
                            "Applied JorManager LedgerDB snapshot settings"
                        },
                )

            // Record upstream updates
            val upParsed = upstreamMatch.parsedConfig
            if (currentParsed.minNodeVersion != upParsed.minNodeVersion && upParsed.minNodeVersion != null) {
                upstreamUpdates +=
                    NodeConfigMigrationItem(
                        id = "upstream-min-node-version",
                        sourcePath = "/MinNodeVersion",
                        targetPath = "/MinNodeVersion",
                        oldValue = currentParsed.minNodeVersion ?: "(unset)",
                        newValue = upParsed.minNodeVersion,
                        description = "Updated MinNodeVersion from upstream ${upstreamMatch.networkName}",
                    )
            }
            if (upParsed.dijkstraGenesisHash != null &&
                !upParsed.dijkstraGenesisHash.equals(currentParsed.dijkstraGenesisHash, ignoreCase = true)
            ) {
                upstreamUpdates +=
                    NodeConfigMigrationItem(
                        id = "upstream-dijkstra-hash",
                        sourcePath = null,
                        targetPath = "/Configuration/Protocol/DijkstraGenesisHash",
                        oldValue = currentParsed.dijkstraGenesisHash ?: "(missing)",
                        newValue = upParsed.dijkstraGenesisHash,
                        description = "Added/updated DijkstraGenesisFile & DijkstraGenesisHash from upstream",
                    )
            }
            if (upParsed.checkpointsFileHash != null &&
                !upParsed.checkpointsFileHash.equals(currentParsed.checkpointsFileHash, ignoreCase = true)
            ) {
                upstreamUpdates +=
                    NodeConfigMigrationItem(
                        id = "upstream-checkpoints-hash",
                        sourcePath = null,
                        targetPath = "/Configuration/Protocol/CheckpointsFileHash",
                        oldValue = currentParsed.checkpointsFileHash ?: "(missing)",
                        newValue = upParsed.checkpointsFileHash,
                        description = "Added/updated CheckpointsFile & CheckpointsFileHash from upstream",
                    )
            }

            if (rawConsensusMode != null && rawConsensusMode in NodeConfigCustomizer.VALID_CONSENSUS_MODES) {
                preserved +=
                    NodeConfigMigrationItem(
                        id = "preserved-consensus-mode",
                        sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/Consensus/ConsensusMode" else "/ConsensusMode",
                        targetPath = "/Configuration/Consensus/ConsensusMode",
                        oldValue = rawConsensusMode,
                        newValue = rawConsensusMode,
                        description = "Preserved operator ConsensusMode selection",
                    )
            }

            customTraceOverrides.forEach { (ns, value) ->
                preserved +=
                    NodeConfigMigrationItem(
                        id = "preserved-trace-$ns",
                        sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/HermodTracing/TraceOptions/$ns" else "/TraceOptions/$ns",
                        targetPath = "/Configuration/HermodTracing/TraceOptions/$ns",
                        oldValue = value.toString(),
                        newValue = value.toString(),
                        description = "Preserved custom TraceOptions entry '$ns'",
                    )
            }

            if (currentParsed.format == CardanoNodeConfigFormat.LEGACY_FLAT) {
                migrateLegacyFlatKeys(currentTree, upstreamMatch.configTree, proposedConfig, preserved, upstreamUpdates, dropped, unresolved)
            } else {
                migrateSchemaEnvelopeCustomizations(
                    currentTree,
                    upstreamMatch.configTree,
                    proposedConfig,
                    preserved,
                    upstreamUpdates,
                    dropped,
                    unresolved,
                )
            }

            val renderedProposed = prettyMapper.writeValueAsString(proposed) + "\n"
            return ConfigMigrationPlan(
                proposedJson = renderedProposed,
                targetCatalogFileId = requireNotNull(upstreamMatch.configFile.id) { "Upstream catalog file missing ID" },
                targetCatalogFileName = upstreamMatch.configFile.name,
                targetSchemaUrl = upParsed.schemaUrl,
                targetSchemaVersion = upParsed.schemaVersion,
                targetMinNodeVersion = upParsed.minNodeVersion,
                managedSettings = managed,
                preservedCustomizations = preserved,
                upstreamUpdates = upstreamUpdates,
                droppedObsoleteKeys = dropped,
                unresolvedItems = unresolved,
                companionFiles = companionFiles,
            )
        }

        private fun migrateLegacyFlatKeys(
            current: ObjectNode,
            upstreamTemplate: ObjectNode,
            proposedConfig: ObjectNode,
            preserved: MutableList<NodeConfigMigrationItem>,
            upstreamUpdates: MutableList<NodeConfigMigrationItem>,
            dropped: MutableList<NodeConfigMigrationItem>,
            unresolved: MutableList<UnresolvedMigrationItem>,
        ) {
            val upstreamConfig = upstreamTemplate.path("Configuration")
            val network = (proposedConfig.get("Network") as? ObjectNode) ?: proposedConfig.putObject("Network")
            val consensus = (proposedConfig.get("Consensus") as? ObjectNode) ?: proposedConfig.putObject("Consensus")
            val storage = (proposedConfig.get("Storage") as? ObjectNode) ?: proposedConfig.putObject("Storage")
            val ledgerDb = (storage.get("LedgerDB") as? ObjectNode) ?: storage.putObject("LedgerDB")

            // Coupled v5 Mempool timeouts: all 3 must be present & valid non-negative numbers, or none
            val presentMempoolTimeouts =
                LEGACY_DIRECT_MEMPOOL_KEYS
                    .mapNotNull { tk -> current.get(tk)?.takeIf { !it.isNull }?.let { tk to it } }
                    .toMap()
            val allMempoolTimeoutsValid =
                presentMempoolTimeouts.size == LEGACY_DIRECT_MEMPOOL_KEYS.size &&
                    presentMempoolTimeouts.values.all { it.isNumber && it.decimalValue() >= java.math.BigDecimal.ZERO }

            // Coupled / mutually exclusive LocalConnections checks (socket vs TCP/TLS)
            val hasSocketRef =
                current.get("GrpcSocketPath")?.takeIf { it.isString && it.asString().isNotBlank() } != null ||
                    current.get("RpcSocketPath")?.takeIf { it.isString && it.asString().isNotBlank() } != null
            val hasTcpPort =
                current.get("GrpcListenPort")?.takeIf { it.isIntegralNumber && it.canConvertToInt() && it.asInt() in 0..65535 } != null
            val hasAnyTcpOrTls = GRPC_TCP_AND_TLS_KEYS.any { current.hasNonNull(it) }
            val hasValidTlsCert =
                current.get("GrpcTlsCertificateFile")?.takeIf {
                    it.isString && NodeConfigurationFiles.safeOperatorPath(it.asString()) != null
                } != null
            val hasValidTlsKey =
                current.get("GrpcTlsPrivateKeyFile")?.takeIf {
                    it.isString && NodeConfigurationFiles.safeOperatorPath(it.asString()) != null
                } != null

            current.properties().forEach { (key, value) ->
                when {
                    key in LEGACY_MANAGED_KEYS -> Unit
                    value.isNull -> {
                        dropped +=
                            NodeConfigMigrationItem(
                                id = "dropped-null-$key",
                                sourcePath = "/$key",
                                oldValue = "null",
                                description = "Dropped explicit null value (v5 schema uses omitted keys for defaults)",
                            )
                    }
                    key in LEGACY_OBSOLETE_KEYS || (key.startsWith("Trace") && !key.startsWith("TraceOption")) -> {
                        dropped +=
                            NodeConfigMigrationItem(
                                id = "dropped-$key",
                                sourcePath = "/$key",
                                oldValue = value.toString(),
                                description = obsoleteReason(key),
                            )
                    }
                    key == "AcceptedConnectionsLimit" && value.isObject -> {
                        val mappedLimit = prettyMapper.createObjectNode()
                        var hasUnknownSubkey = false
                        (value as ObjectNode).properties().forEach { (lk, lv) ->
                            if (lv.isNull) {
                                dropped +=
                                    NodeConfigMigrationItem(
                                        id = "dropped-null-acl-$lk",
                                        sourcePath = "/AcceptedConnectionsLimit/$lk",
                                        oldValue = "null",
                                        description = "Dropped explicit null value for AcceptedConnectionsLimit.$lk",
                                    )
                                return@forEach
                            }
                            when (lk) {
                                "acceptedConnectionsHardLimit", "HardLimit" -> {
                                    if (lv.isIntegralNumber &&
                                        lv.decimalValue() >= java.math.BigDecimal.ZERO &&
                                        lv.decimalValue() <= UINT32_MAX
                                    ) {
                                        mappedLimit.set("HardLimit", lv.deepCopy())
                                    } else {
                                        hasUnknownSubkey = true
                                        unresolved +=
                                            UnresolvedMigrationItem(
                                                id = "unresolved-acl-$lk",
                                                sourcePath = "/AcceptedConnectionsLimit/$lk",
                                                valueJson = lv.toString(),
                                                reason = "AcceptedConnectionsLimit.HardLimit must be an integer in 0..4294967295",
                                                suggestedTargetPaths = listOf("/Configuration/Network/AcceptedConnectionsLimit/HardLimit"),
                                            )
                                    }
                                }
                                "acceptedConnectionsSoftLimit", "SoftLimit" -> {
                                    if (lv.isIntegralNumber &&
                                        lv.decimalValue() >= java.math.BigDecimal.ZERO &&
                                        lv.decimalValue() <= UINT32_MAX
                                    ) {
                                        mappedLimit.set("SoftLimit", lv.deepCopy())
                                    } else {
                                        hasUnknownSubkey = true
                                        unresolved +=
                                            UnresolvedMigrationItem(
                                                id = "unresolved-acl-$lk",
                                                sourcePath = "/AcceptedConnectionsLimit/$lk",
                                                valueJson = lv.toString(),
                                                reason = "AcceptedConnectionsLimit.SoftLimit must be an integer in 0..4294967295",
                                                suggestedTargetPaths = listOf("/Configuration/Network/AcceptedConnectionsLimit/SoftLimit"),
                                            )
                                    }
                                }
                                "acceptedConnectionsDelay", "Delay" -> {
                                    if (lv.isNumber && lv.decimalValue() >= java.math.BigDecimal.ZERO) {
                                        mappedLimit.set("Delay", lv.deepCopy())
                                    } else {
                                        hasUnknownSubkey = true
                                        unresolved +=
                                            UnresolvedMigrationItem(
                                                id = "unresolved-acl-$lk",
                                                sourcePath = "/AcceptedConnectionsLimit/$lk",
                                                valueJson = lv.toString(),
                                                reason = "AcceptedConnectionsLimit.Delay must be a non-negative number",
                                                suggestedTargetPaths = listOf("/Configuration/Network/AcceptedConnectionsLimit/Delay"),
                                            )
                                    }
                                }
                                else -> {
                                    hasUnknownSubkey = true
                                    unresolved +=
                                        UnresolvedMigrationItem(
                                            id = "unresolved-acl-$lk",
                                            sourcePath = "/AcceptedConnectionsLimit/$lk",
                                            valueJson = lv.toString(),
                                            reason = "Unrecognized AcceptedConnectionsLimit key '$lk'",
                                            suggestedTargetPaths = listOf("/Configuration/Network/AcceptedConnectionsLimit/$lk"),
                                        )
                                }
                            }
                        }
                        if (!mappedLimit.isEmpty) {
                            network.set("AcceptedConnectionsLimit", mappedLimit)
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-net-AcceptedConnectionsLimit",
                                    sourcePath = "/AcceptedConnectionsLimit",
                                    targetPath = "/Configuration/Network/AcceptedConnectionsLimit",
                                    oldValue = value.toString(),
                                    newValue = mappedLimit.toString(),
                                    description =
                                        if (hasUnknownSubkey) {
                                            "Translated known AcceptedConnectionsLimit keys to v5 format (review unresolved subkeys)"
                                        } else {
                                            "Translated legacy AcceptedConnectionsLimit to v5 HardLimit/SoftLimit/Delay"
                                        },
                                )
                        }
                    }
                    key == "DiffusionMode" && value.isString -> {
                        val mappedMode =
                            when (value.asString()) {
                                "InitiatorAndResponderDiffusionMode", "InitiatorAndResponder" -> "InitiatorAndResponder"
                                "InitiatorOnlyDiffusionMode", "InitiatorOnly" -> "InitiatorOnly"
                                else -> null
                            }
                        if (mappedMode != null) {
                            network.put("DiffusionMode", mappedMode)
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-net-DiffusionMode",
                                    sourcePath = "/DiffusionMode",
                                    targetPath = "/Configuration/Network/DiffusionMode",
                                    oldValue = value.toString(),
                                    newValue = "\"$mappedMode\"",
                                    description = "Translated legacy DiffusionMode to v5 enum value",
                                )
                        } else {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-DiffusionMode",
                                    sourcePath = "/DiffusionMode",
                                    valueJson = value.toString(),
                                    reason = "Unrecognized DiffusionMode '${value.asString()}' (expected InitiatorAndResponder or InitiatorOnly)",
                                    suggestedTargetPaths = listOf("/Configuration/Network/DiffusionMode"),
                                )
                        }
                    }
                    key in LEGACY_DIRECT_NETWORK_KEYS -> {
                        if (isValidNetworkKeyValue(key, value)) {
                            network.set(key, value.deepCopy())
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-net-$key",
                                    sourcePath = "/$key",
                                    targetPath = "/Configuration/Network/$key",
                                    oldValue = value.toString(),
                                    newValue = value.toString(),
                                    description = "Migrated network tuning option",
                                )
                        } else {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-net-$key",
                                    sourcePath = "/$key",
                                    valueJson = value.toString(),
                                    reason = "Network setting '$key' has an invalid type or out-of-range value for v5",
                                    suggestedTargetPaths = listOf("/Configuration/Network/$key"),
                                )
                        }
                    }
                    key in LEGACY_PEER_TARGET_MAP -> {
                        val targetKey = LEGACY_PEER_TARGET_MAP.getValue(key)
                        val defaultValues = LEGACY_DEFAULT_PEER_TARGETS[key].orEmpty()
                        if (current.has(targetKey) && !current.get(targetKey).isNull) {
                            dropped +=
                                NodeConfigMigrationItem(
                                    id = "dropped-superseded-$key",
                                    sourcePath = "/$key",
                                    oldValue = value.toString(),
                                    description = "Superseded by newer $targetKey already present in config",
                                )
                        } else if (value.isIntegralNumber && value.canConvertToInt() && value.asInt() in defaultValues) {
                            dropped +=
                                NodeConfigMigrationItem(
                                    id = "dropped-default-$key",
                                    sourcePath = "/$key",
                                    oldValue = value.toString(),
                                    description = "Matches legacy default; omitted so cardano-node built-in peer targets apply",
                                )
                        } else if (value.isIntegralNumber && value.canConvertToLong()) {
                            network.put(targetKey, value.asLong())
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-peer-$key",
                                    sourcePath = "/$key",
                                    targetPath = "/Configuration/Network/$targetKey",
                                    oldValue = value.toString(),
                                    newValue = value.toString(),
                                    description = "Migrated custom peer target override",
                                )
                        } else {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-$key",
                                    sourcePath = "/$key",
                                    valueJson = value.toString(),
                                    reason = "Expected integer peer target for $key",
                                    suggestedTargetPaths = listOf("/Configuration/Network/$targetKey"),
                                )
                        }
                    }
                    key == "TxSubmissionLogicVersion" -> {
                        if (value.isString && value.asString() == "TxSubmissionLogicV1") {
                            network.put("TxSubmissionLogic", "V1")
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-txsub",
                                    sourcePath = "/$key",
                                    targetPath = "/Configuration/Network/TxSubmissionLogic",
                                    oldValue = value.toString(),
                                    newValue = "\"V1\"",
                                    description = "Migrated TxSubmissionLogicVersion to v5 TxSubmissionLogic",
                                )
                        } else if (value.isString && value.asString() == "TxSubmissionLogicV2") {
                            network.putObject("TxSubmissionLogic").putObject("V2")
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-txsub",
                                    sourcePath = "/$key",
                                    targetPath = "/Configuration/Network/TxSubmissionLogic",
                                    oldValue = value.toString(),
                                    newValue = "{\"V2\":{}}",
                                    description = "Migrated TxSubmissionLogicVersion to v5 TxSubmissionLogic",
                                )
                        } else {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-$key",
                                    sourcePath = "/$key",
                                    valueJson = value.toString(),
                                    reason = "Unrecognized TxSubmissionLogicVersion value",
                                    suggestedTargetPaths = listOf("/Configuration/Network/TxSubmissionLogic"),
                                )
                        }
                    }
                    key == "PreparedForging" && value.isBoolean -> {
                        consensus.put("PreparedForging", value.asBoolean())
                        preserved +=
                            NodeConfigMigrationItem(
                                id = "preserved-prepared-forging",
                                sourcePath = "/PreparedForging",
                                targetPath = "/Configuration/Consensus/PreparedForging",
                                oldValue = value.toString(),
                                newValue = value.toString(),
                                description = "Migrated PreparedForging setting",
                            )
                    }
                    key == "LedgerDB" && value.isObject -> {
                        migrateLegacyLedgerDb(value as ObjectNode, ledgerDb, preserved, dropped, unresolved)
                    }
                    key == "MempoolCapacityBytesOverride" -> {
                        if (validUint64Node(value) != null) {
                            val targetMempool = (proposedConfig.get("Mempool") as? ObjectNode) ?: proposedConfig.putObject("Mempool")
                            targetMempool.set("CapacityBytesOverride", value.deepCopy())
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-mempool-cap",
                                    sourcePath = "/MempoolCapacityBytesOverride",
                                    targetPath = "/Configuration/Mempool/CapacityBytesOverride",
                                    oldValue = value.toString(),
                                    newValue = value.toString(),
                                    description = "Migrated Mempool capacity override",
                                )
                        } else {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-mempool-cap",
                                    sourcePath = "/MempoolCapacityBytesOverride",
                                    valueJson = value.toString(),
                                    reason = "MempoolCapacityBytesOverride must be an integer in 0..18446744073709551615",
                                    suggestedTargetPaths = listOf("/Configuration/Mempool/CapacityBytesOverride"),
                                )
                        }
                    }
                    key in LEGACY_DIRECT_MEMPOOL_KEYS -> {
                        if (allMempoolTimeoutsValid) {
                            val targetMempool = (proposedConfig.get("Mempool") as? ObjectNode) ?: proposedConfig.putObject("Mempool")
                            targetMempool.set(key, value.deepCopy())
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-mempool-$key",
                                    sourcePath = "/$key",
                                    targetPath = "/Configuration/Mempool/$key",
                                    oldValue = value.toString(),
                                    newValue = value.toString(),
                                    description = "Migrated Mempool timeout setting",
                                )
                        } else {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-mempool-$key",
                                    sourcePath = "/$key",
                                    valueJson = value.toString(),
                                    reason = "v5 requires all three MempoolTimeoutSoft/Hard/Capacity non-negative numbers together (or none)",
                                    suggestedTargetPaths = listOf("/Configuration/Mempool/$key"),
                                )
                        }
                    }
                    key == "LowLevelGenesisOptions" && value.isObject -> {
                        val sanitized =
                            sanitizeLowLevelGenesisOptions(
                                source = value as ObjectNode,
                                sourcePrefix = "/LowLevelGenesisOptions",
                                dropped = dropped,
                                unresolved = unresolved,
                            )
                        if (!sanitized.isEmpty) {
                            consensus.set("LowLevelGenesisOptions", sanitized)
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-low-level-genesis",
                                    sourcePath = "/LowLevelGenesisOptions",
                                    targetPath = "/Configuration/Consensus/LowLevelGenesisOptions",
                                    oldValue = value.toString(),
                                    newValue = sanitized.toString(),
                                    description = "Migrated LowLevelGenesisOptions",
                                )
                        }
                    }
                    key == "DatabasePath" -> {
                        val sanitizedDbPath = sanitizeDatabasePath(value, "/DatabasePath", dropped, unresolved)
                        if (sanitizedDbPath != null) {
                            storage.set("DatabasePath", sanitizedDbPath)
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-database-path",
                                    sourcePath = "/DatabasePath",
                                    targetPath = "/Configuration/Storage/DatabasePath",
                                    oldValue = value.toString(),
                                    newValue = sanitizedDbPath.toString(),
                                    description = "Migrated Storage.DatabasePath",
                                )
                        }
                    }
                    key == "StartAsNonProducingNode" && value.isBoolean -> {
                        val protocol = (proposedConfig.get("Protocol") as? ObjectNode) ?: proposedConfig.putObject("Protocol")
                        protocol.put("StartAsNonProducingNode", value.asBoolean())
                        preserved +=
                            NodeConfigMigrationItem(
                                id = "preserved-non-producing",
                                sourcePath = "/StartAsNonProducingNode",
                                targetPath = "/Configuration/Protocol/StartAsNonProducingNode",
                                oldValue = value.toString(),
                                newValue = value.toString(),
                                description = "Migrated StartAsNonProducingNode",
                            )
                    }
                    key == "PerasEnabled" && value.isBoolean -> {
                        val peras = (proposedConfig.get("Peras") as? ObjectNode) ?: proposedConfig.putObject("Peras")
                        peras.put("PerasEnabled", value.asBoolean())
                        preserved +=
                            NodeConfigMigrationItem(
                                id = "preserved-peras-enabled",
                                sourcePath = "/PerasEnabled",
                                targetPath = "/Configuration/Peras/PerasEnabled",
                                oldValue = value.toString(),
                                newValue = value.toString(),
                                description = "Migrated PerasEnabled",
                            )
                    }
                    key == "EnableRpc" && value.isBoolean -> {
                        val localConnections =
                            (proposedConfig.get("LocalConnections") as? ObjectNode)
                                ?: proposedConfig.putObject("LocalConnections")
                        localConnections.put("EnableGrpc", value.asBoolean())
                        preserved +=
                            NodeConfigMigrationItem(
                                id = "preserved-enable-rpc",
                                sourcePath = "/EnableRpc",
                                targetPath = "/Configuration/LocalConnections/EnableGrpc",
                                oldValue = value.toString(),
                                newValue = value.toString(),
                                description = "Migrated legacy EnableRpc to v5 LocalConnections.EnableGrpc",
                            )
                    }
                    key in setOf("SnapshotInterval", "NumOfDiskSnapshots") -> Unit // handled via extractSnapshotSettings
                    key == "RpcSocketPath" -> {
                        val validSocket = value.isString && NodeConfigurationFiles.safeOperatorPath(value.asString()) != null
                        val existingGrpcSocket = current.get("GrpcSocketPath")?.takeIf { !it.isNull }
                        if (!validSocket) {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-rpc-socket-path",
                                    sourcePath = "/RpcSocketPath",
                                    valueJson = value.toString(),
                                    reason = "RpcSocketPath must be a non-blank safe path string",
                                    suggestedTargetPaths = listOf("/Configuration/LocalConnections/GrpcSocketPath"),
                                )
                        } else if (existingGrpcSocket != null) {
                            if (existingGrpcSocket.isString && existingGrpcSocket.asString() == value.asString()) {
                                dropped +=
                                    NodeConfigMigrationItem(
                                        id = "dropped-duplicate-rpc-socket-path",
                                        sourcePath = "/RpcSocketPath",
                                        oldValue = value.toString(),
                                        description = "Duplicate of GrpcSocketPath already present in config",
                                    )
                            } else {
                                unresolved +=
                                    UnresolvedMigrationItem(
                                        id = "unresolved-rpc-socket-path",
                                        sourcePath = "/RpcSocketPath",
                                        valueJson = value.toString(),
                                        reason = "RpcSocketPath conflicts with different GrpcSocketPath already present in config",
                                        suggestedTargetPaths = listOf("/Configuration/LocalConnections/GrpcSocketPath"),
                                    )
                            }
                        } else if (hasAnyTcpOrTls) {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-rpc-socket-path",
                                    sourcePath = "/RpcSocketPath",
                                    valueJson = value.toString(),
                                    reason = "GrpcSocketPath is mutually exclusive with GrpcListenPort/GrpcListenAddress/TLS in v5",
                                    suggestedTargetPaths = listOf("/Configuration/LocalConnections/GrpcSocketPath"),
                                )
                        } else {
                            val localConnections =
                                (proposedConfig.get("LocalConnections") as? ObjectNode)
                                    ?: proposedConfig.putObject("LocalConnections")
                            localConnections.put("GrpcSocketPath", value.asString())
                            if (!localConnections.has("EnableGrpc")) {
                                localConnections.put("EnableGrpc", true)
                            }
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-rpc-socket-path",
                                    sourcePath = "/RpcSocketPath",
                                    targetPath = "/Configuration/LocalConnections/GrpcSocketPath",
                                    oldValue = value.toString(),
                                    newValue = value.toString(),
                                    description = "Migrated legacy RpcSocketPath to v5 LocalConnections.GrpcSocketPath",
                                )
                        }
                    }
                    key in LEGACY_DIRECT_LOCAL_CONNECTIONS_KEYS -> {
                        val validValue = isValidLocalConnectionKeyValue(key, value)
                        val conflictsWithSocket = hasSocketRef && key in GRPC_TCP_AND_TLS_KEYS
                        val missingPortDep = key in GRPC_PORT_DEPENDENT_KEYS && !hasTcpPort
                        val conflictsSocketWithTcp = key == "GrpcSocketPath" && hasAnyTcpOrTls
                        val missingTlsDep =
                            (key == "GrpcTlsCertificateFile" && !hasValidTlsKey) ||
                                (key == "GrpcTlsPrivateKeyFile" && !hasValidTlsCert) ||
                                (key == "GrpcTlsChainCertificateFiles" && (!hasValidTlsCert || !hasValidTlsKey))
                        if (!validValue || conflictsWithSocket || missingPortDep || conflictsSocketWithTcp || missingTlsDep) {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-local-$key",
                                    sourcePath = "/$key",
                                    valueJson = value.toString(),
                                    reason =
                                        when {
                                            !validValue -> "LocalConnections.$key has an invalid type, range, or unsafe path for v5"
                                            missingPortDep -> "LocalConnections.$key requires GrpcListenPort in v5"
                                            missingTlsDep -> "LocalConnections.$key requires both GrpcTlsCertificateFile and GrpcTlsPrivateKeyFile in v5"
                                            else -> "LocalConnections.$key conflicts with mutually exclusive gRPC socket/TCP/TLS settings in v5"
                                        },
                                    suggestedTargetPaths = listOf("/Configuration/LocalConnections/$key"),
                                )
                        } else {
                            val localConnections =
                                (proposedConfig.get("LocalConnections") as? ObjectNode)
                                    ?: proposedConfig.putObject("LocalConnections")
                            localConnections.set(key, value.deepCopy())
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-local-$key",
                                    sourcePath = "/$key",
                                    targetPath = "/Configuration/LocalConnections/$key",
                                    oldValue = value.toString(),
                                    newValue = value.toString(),
                                    description = "Migrated local connection setting",
                                )
                        }
                    }
                    key.startsWith("TraceOption") && key !in setOf("TraceOptions", "TraceOptionForwarder") -> {
                        if (NodeConfigurationFiles.isFileReferenceKey(key) || containsFileReferenceKey(value)) {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-traceopt-$key",
                                    sourcePath = "/$key",
                                    valueJson = value.toString(),
                                    reason = "TraceOption key '$key' contains a local file reference and is disallowed by JorManager config guardrails",
                                    suggestedTargetPaths = listOf("/Configuration/HermodTracing/$key"),
                                )
                        } else if (key == "TraceOptionResourceFrequency" &&
                            (!value.isIntegralNumber || !value.canConvertToLong() || value.asLong() < 0L)
                        ) {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-traceopt-$key",
                                    sourcePath = "/$key",
                                    valueJson = value.toString(),
                                    reason = "TraceOptionResourceFrequency must be an integer >= 0",
                                    suggestedTargetPaths = listOf("/Configuration/HermodTracing/$key"),
                                )
                        } else {
                            val tracing = (proposedConfig.get("HermodTracing") as? ObjectNode) ?: proposedConfig.putObject("HermodTracing")
                            tracing.set(key, value.deepCopy())
                            if (key !in setOf("TraceOptionMetricsPrefix", "TraceOptionResourceFrequency")) {
                                preserved +=
                                    NodeConfigMigrationItem(
                                        id = "preserved-traceopt-$key",
                                        sourcePath = "/$key",
                                        targetPath = "/Configuration/HermodTracing/$key",
                                        oldValue = value.toString(),
                                        newValue = value.toString(),
                                        description = "Migrated $key into HermodTracing",
                                    )
                            }
                        }
                    }
                    key in V5_HARD_FORK_TESTING_KEYS -> {
                        val upVal = upstreamConfig.path("Testing").get(key)
                        if (upVal != null) {
                            // Upstream owns network hard-fork parameters in Testing
                            if (upVal != value) {
                                upstreamUpdates +=
                                    NodeConfigMigrationItem(
                                        id = "upstream-testing-$key",
                                        sourcePath = "/$key",
                                        targetPath = "/Configuration/Testing/$key",
                                        oldValue = value.toString(),
                                        newValue = upVal.toString(),
                                        description = "Updated Testing.$key from upstream network config",
                                    )
                            }
                        } else if (validUint64Node(value) != null) {
                            val testing = (proposedConfig.get("Testing") as? ObjectNode) ?: proposedConfig.putObject("Testing")
                            testing.set(key, value.deepCopy())
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-test-$key",
                                    sourcePath = "/$key",
                                    targetPath = "/Configuration/Testing/$key",
                                    oldValue = value.toString(),
                                    newValue = value.toString(),
                                    description = "Preserved custom hard-fork override",
                                )
                        } else {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-test-$key",
                                    sourcePath = "/$key",
                                    valueJson = value.toString(),
                                    reason = "Testing.$key must be an integer in 0..18446744073709551615",
                                    suggestedTargetPaths = listOf("/Configuration/Testing/$key"),
                                )
                        }
                    }
                    key == "ExperimentalHardForksEnabled" && value.isBoolean -> {
                        val upVal = proposedConfig
                            .path("Testing")
                            .get(key)
                            ?.takeIf { it.isBoolean }
                            ?.asBoolean()
                        if (value.asBoolean() && upVal != true) {
                            val targetTesting = (proposedConfig.get("Testing") as? ObjectNode) ?: proposedConfig.putObject("Testing")
                            targetTesting.put("ExperimentalHardForksEnabled", true)
                            preserved +=
                                NodeConfigMigrationItem(
                                    id = "preserved-experimental-hf",
                                    sourcePath = "/ExperimentalHardForksEnabled",
                                    targetPath = "/Configuration/Testing/ExperimentalHardForksEnabled",
                                    oldValue = "true",
                                    newValue = "true",
                                    description = "Preserved ExperimentalHardForksEnabled",
                                )
                        }
                    }
                    else -> {
                        unresolved +=
                            UnresolvedMigrationItem(
                                id = "unresolved-$key",
                                sourcePath = "/$key",
                                valueJson = value.toString(),
                                reason = "Unmapped legacy setting '$key' has no automatic v5 mapping. Choose whether to drop, relocate, or edit it.",
                                suggestedTargetPaths = suggestPathsForKey(key),
                            )
                    }
                }
            }
        }

        private fun migrateLegacyLedgerDb(
            legacyLedgerDb: ObjectNode,
            targetLedgerDb: ObjectNode,
            preserved: MutableList<NodeConfigMigrationItem>,
            dropped: MutableList<NodeConfigMigrationItem>,
            unresolved: MutableList<UnresolvedMigrationItem>,
        ) {
            legacyLedgerDb.properties().forEach { (k, v) ->
                if (v.isNull) {
                    dropped +=
                        NodeConfigMigrationItem(
                            id = "dropped-null-ledgerdb-$k",
                            sourcePath = "/LedgerDB/$k",
                            oldValue = "null",
                            description = "Dropped explicit null value for LedgerDB.$k",
                        )
                    return@forEach
                }
                when (k) {
                    "Backend" -> {
                        val sanitizedBackend = sanitizeLedgerDbBackend(v, "/LedgerDB/Backend", dropped, unresolved)
                        if (sanitizedBackend != null) {
                            targetLedgerDb.set("Backend", sanitizedBackend)
                            if (sanitizedBackend.isObject) {
                                preserved +=
                                    NodeConfigMigrationItem(
                                        id = "preserved-ledgerdb-backend",
                                        sourcePath = "/LedgerDB/Backend",
                                        targetPath = "/Configuration/Storage/LedgerDB/Backend",
                                        oldValue = v.toString(),
                                        newValue = sanitizedBackend.toString(),
                                        description = "Preserved LSM LedgerDB backend",
                                    )
                            }
                        }
                    }
                    "QueryBatchSize" -> {
                        if (validUint64Node(v) != null) {
                            targetLedgerDb.set("QueryBatchSize", v.deepCopy())
                        } else {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-ledgerdb-querybatchsize",
                                    sourcePath = "/LedgerDB/QueryBatchSize",
                                    valueJson = v.toString(),
                                    reason = "Legacy LedgerDB.QueryBatchSize $v is not a valid non-negative integer for v5.",
                                    suggestedTargetPaths = listOf("/Configuration/Storage/LedgerDB/QueryBatchSize"),
                                )
                        }
                    }
                    "SnapshotInterval", "NumOfDiskSnapshots", "Snapshots" -> Unit // already handled via extractSnapshotSettings
                    else -> {
                        unresolved +=
                            UnresolvedMigrationItem(
                                id = "unresolved-ledgerdb-$k",
                                sourcePath = "/LedgerDB/$k",
                                valueJson = v.toString(),
                                reason = "Unrecognized LedgerDB option '$k' requires operator decision",
                                suggestedTargetPaths = listOf("/Configuration/Storage/LedgerDB/$k"),
                            )
                    }
                }
            }
        }

        private fun sanitizeLedgerDbBackend(
            raw: JsonNode,
            sourcePath: String,
            dropped: MutableList<NodeConfigMigrationItem>,
            unresolved: MutableList<UnresolvedMigrationItem>,
        ): JsonNode? {
            if (raw.isString && raw.asString() == "V2InMemory") {
                return raw.deepCopy()
            }
            if (raw.isObject && raw.size() == 1 && raw.get("LSM")?.isObject == true) {
                val rawLsm = raw.get("LSM") as ObjectNode
                val cleanLsm = prettyMapper.createObjectNode()
                var valid = true
                rawLsm.properties().forEach { (lk, lv) ->
                    if (lv.isNull) {
                        dropped +=
                            NodeConfigMigrationItem(
                                id = "dropped-null-lsm-$lk",
                                sourcePath = "$sourcePath/LSM/$lk",
                                oldValue = "null",
                                description = "Dropped explicit null value for LSM.$lk",
                            )
                        return@forEach
                    }
                    if (lk in setOf("DatabasePath", "ExportPath") &&
                        lv.isString &&
                        NodeConfigurationFiles.safeOperatorPath(lv.asString()) != null
                    ) {
                        cleanLsm.put(lk, lv.asString())
                    } else {
                        valid = false
                        unresolved +=
                            UnresolvedMigrationItem(
                                id = "unresolved-lsm-$lk",
                                sourcePath = "$sourcePath/LSM/$lk",
                                valueJson = lv.toString(),
                                reason = "Unsupported or invalid LSM LedgerDB option '$lk' (v5 allows non-blank DatabasePath and ExportPath)",
                                suggestedTargetPaths = listOf("/Configuration/Storage/LedgerDB/Backend/LSM/$lk"),
                            )
                    }
                }
                if (valid) {
                    return prettyMapper.createObjectNode().apply { set("LSM", cleanLsm) }
                }
                return null
            }
            unresolved +=
                UnresolvedMigrationItem(
                    id = "unresolved-ledgerdb-backend-${sourcePath.hashCode()}",
                    sourcePath = sourcePath,
                    valueJson = raw.toString(),
                    reason = "LedgerDB backend $raw is not valid in v5 (supported: \"V2InMemory\" or {\"LSM\": {...}}).",
                    suggestedTargetPaths = listOf("/Configuration/Storage/LedgerDB/Backend"),
                )
            return null
        }

        private fun sanitizeLowLevelGenesisOptions(
            source: ObjectNode,
            sourcePrefix: String,
            dropped: MutableList<NodeConfigMigrationItem>,
            unresolved: MutableList<UnresolvedMigrationItem>,
        ): ObjectNode {
            val clean = prettyMapper.createObjectNode()
            source.properties().forEach { (k, v) ->
                if (v.isNull) {
                    dropped +=
                        NodeConfigMigrationItem(
                            id = "dropped-null-llgo-$k",
                            sourcePath = "$sourcePrefix/$k",
                            oldValue = "null",
                            description = "Dropped explicit null value for LowLevelGenesisOptions.$k",
                        )
                    return@forEach
                }
                val valid =
                    when (k) {
                        "EnableCSJ", "EnableLoEAndGDD", "EnableLoP" -> v.isBoolean
                        "BlockFetchGracePeriod", "GDDRateLimit" -> v.isNumber
                        "BucketCapacity", "BucketRate" -> v.isIntegralNumber
                        "CSJJumpSize" -> validUint64Node(v) != null
                        else -> false
                    }
                if (valid) {
                    clean.set(k, v.deepCopy())
                } else {
                    unresolved +=
                        UnresolvedMigrationItem(
                            id = "unresolved-llgo-$k",
                            sourcePath = "$sourcePrefix/$k",
                            valueJson = v.toString(),
                            reason = "Unsupported or invalid LowLevelGenesisOptions.$k for v5 schema",
                            suggestedTargetPaths = listOf("/Configuration/Consensus/LowLevelGenesisOptions/$k"),
                        )
                }
            }
            return clean
        }

        private fun sanitizeDatabasePath(
            value: JsonNode,
            sourcePath: String,
            dropped: MutableList<NodeConfigMigrationItem>,
            unresolved: MutableList<UnresolvedMigrationItem>,
        ): JsonNode? {
            if (value.isString) {
                return if (NodeConfigurationFiles.safeOperatorPath(value.asString()) != null) {
                    value.deepCopy()
                } else {
                    unresolved +=
                        UnresolvedMigrationItem(
                            id = "unresolved-database-path",
                            sourcePath = sourcePath,
                            valueJson = value.toString(),
                            reason = "DatabasePath must be a non-blank safe path string or SplitDB object",
                            suggestedTargetPaths = listOf("/Configuration/Storage/DatabasePath"),
                        )
                    null
                }
            }
            if (value.isObject) {
                val obj = value as ObjectNode
                val clean = prettyMapper.createObjectNode()
                var valid = true
                obj.properties().forEach { (k, v) ->
                    if (v.isNull) {
                        dropped +=
                            NodeConfigMigrationItem(
                                id = "dropped-null-dbpath-$k",
                                sourcePath = "$sourcePath/$k",
                                oldValue = "null",
                                description = "Dropped explicit null value for DatabasePath.$k",
                            )
                        return@forEach
                    }
                    if (k in setOf("ImmutablePath", "VolatilePath") && v.isString && NodeConfigurationFiles.safeOperatorPath(v.asString()) != null) {
                        clean.put(k, v.asString())
                    } else {
                        valid = false
                        unresolved +=
                            UnresolvedMigrationItem(
                                id = "unresolved-dbpath-$k",
                                sourcePath = "$sourcePath/$k",
                                valueJson = v.toString(),
                                reason = "Unsupported or unsafe SplitDB DatabasePath.$k (v5 requires ImmutablePath and VolatilePath)",
                                suggestedTargetPaths = listOf("/Configuration/Storage/DatabasePath/$k"),
                            )
                    }
                }
                if (valid && clean.has("ImmutablePath") && clean.has("VolatilePath")) {
                    return clean
                }
                if (valid) {
                    unresolved +=
                        UnresolvedMigrationItem(
                            id = "unresolved-database-path",
                            sourcePath = sourcePath,
                            valueJson = value.toString(),
                            reason = "SplitDB DatabasePath requires both ImmutablePath and VolatilePath in v5",
                            suggestedTargetPaths = listOf("/Configuration/Storage/DatabasePath"),
                        )
                }
                return null
            }
            unresolved +=
                UnresolvedMigrationItem(
                    id = "unresolved-database-path",
                    sourcePath = sourcePath,
                    valueJson = value.toString(),
                    reason = "DatabasePath must be a safe path string or SplitDB object",
                    suggestedTargetPaths = listOf("/Configuration/Storage/DatabasePath"),
                )
            return null
        }

        private fun isValidLocalConnectionKeyValue(
            key: String,
            value: JsonNode,
        ): Boolean =
            when (key) {
                "EnableGrpc" -> value.isBoolean
                "GrpcListenPort" -> value.isIntegralNumber && value.canConvertToInt() && value.asInt() in 0..65535
                "GrpcListenAddress" -> value.isString && value.asString().isNotBlank()
                "GrpcSocketPath", "SocketPath", "GrpcTlsCertificateFile", "GrpcTlsPrivateKeyFile" ->
                    value.isString && NodeConfigurationFiles.safeOperatorPath(value.asString()) != null
                "GrpcTlsChainCertificateFiles" ->
                    value.isArray && value.all { it.isString && NodeConfigurationFiles.safeOperatorPath(it.asString()) != null }
                else -> false
            }

        private fun isValidNetworkKeyValue(
            key: String,
            value: JsonNode,
        ): Boolean =
            when {
                key == "ExperimentalProtocolsEnabled" -> value.isBoolean
                key == "ResponderCoreAffinityPolicy" ->
                    value.isString && value.asString() in setOf("NoResponderCoreAffinity", "ResponderCoreAffinity")
                key in setOf("ProtocolIdleTimeout", "TimeWaitTimeout", "ChainSyncIdleTimeout", "EgressPollInterval", "TxSubmissionInitDelay") ->
                    value.isNumber && value.decimalValue() >= java.math.BigDecimal.ZERO
                key == "MinBigLedgerPeersForTrustedState" || key in NodeConfigCustomizer.PEER_TARGET_KEYS ->
                    value.isIntegralNumber &&
                        value.decimalValue() >= java.math.BigDecimal.ZERO &&
                        value.decimalValue() <= INT64_MAX
                else -> validUint64Node(value) != null
            }

        private fun validateSchemaSectionField(
            sectionName: String,
            field: String,
            value: JsonNode,
            sectionObj: ObjectNode,
        ): String? =
            when (sectionName) {
                "Consensus" ->
                    when (field) {
                        "PreparedForging" -> if (value.isBoolean) null else "Consensus.PreparedForging must be a boolean"
                        else -> null
                    }
                "Peras" ->
                    when (field) {
                        "PerasEnabled" -> if (value.isBoolean) null else "Peras.PerasEnabled must be a boolean"
                        else -> null
                    }
                "Leios" ->
                    when (field) {
                        "AnnouncementAgeLimits" -> {
                            val obj = value as? ObjectNode ?: return "Leios.AnnouncementAgeLimits must be a JSON object"
                            val receive = obj.get("Receive")?.takeIf { it.isNumber && it.decimalValue() >= java.math.BigDecimal.ZERO }
                            val send = obj.get("Send")?.takeIf { it.isNumber && it.decimalValue() >= java.math.BigDecimal.ZERO }
                            val hasUnknown = obj.propertyNames().any { it !in setOf("Receive", "Send") }
                            when {
                                hasUnknown -> "Leios.AnnouncementAgeLimits contains unknown keys (expected Receive and Send)"
                                receive == null || send == null -> "Leios.AnnouncementAgeLimits requires non-negative numeric Receive and Send"
                                receive.decimalValue() <= send.decimalValue() -> "Leios.AnnouncementAgeLimits.Receive must exceed Send"
                                else -> null
                            }
                        }
                        else -> null
                    }
                "Mempool" ->
                    when {
                        field == "CapacityBytesOverride" ->
                            if (validUint64Node(value) != null) null else "Mempool.CapacityBytesOverride must be a uint64 integer"
                        field in LEGACY_DIRECT_MEMPOOL_KEYS -> {
                            val allValid =
                                LEGACY_DIRECT_MEMPOOL_KEYS.all { tk ->
                                    val node = sectionObj.get(tk)
                                    node != null && node.isNumber && node.decimalValue() >= java.math.BigDecimal.ZERO
                                }
                            if (allValid) null else "Mempool requires all three MempoolTimeoutSoft/Hard/Capacity non-negative numbers together"
                        }
                        else -> null
                    }
                "LocalConnections" -> {
                    if (!isValidLocalConnectionKeyValue(field, value)) {
                        "LocalConnections.$field has an invalid type, range, or unsafe path for v5"
                    } else {
                        val hasSocket =
                            sectionObj.get("GrpcSocketPath")?.takeIf { it.isString && it.asString().isNotBlank() } != null
                        val hasPort =
                            sectionObj
                                .get("GrpcListenPort")
                                ?.takeIf { it.isIntegralNumber && it.canConvertToInt() && it.asInt() in 0..65535 } != null
                        val hasAnyTcpOrTls = GRPC_TCP_AND_TLS_KEYS.any { sectionObj.hasNonNull(it) }
                        val hasValidCert =
                            sectionObj.get("GrpcTlsCertificateFile")?.takeIf {
                                it.isString && NodeConfigurationFiles.safeOperatorPath(it.asString()) != null
                            } != null
                        val hasValidKey =
                            sectionObj.get("GrpcTlsPrivateKeyFile")?.takeIf {
                                it.isString && NodeConfigurationFiles.safeOperatorPath(it.asString()) != null
                            } != null
                        when {
                            (field == "GrpcSocketPath" && hasAnyTcpOrTls) || (hasSocket && field in GRPC_TCP_AND_TLS_KEYS) ->
                                "LocalConnections.$field conflicts with mutually exclusive gRPC socket/TCP/TLS settings"
                            field in GRPC_PORT_DEPENDENT_KEYS && !hasPort ->
                                "LocalConnections.$field requires GrpcListenPort in v5"
                            (field == "GrpcTlsCertificateFile" && !hasValidKey) ||
                                (field == "GrpcTlsPrivateKeyFile" && !hasValidCert) ||
                                (field == "GrpcTlsChainCertificateFiles" && (!hasValidCert || !hasValidKey)) ->
                                "LocalConnections.$field requires both GrpcTlsCertificateFile and GrpcTlsPrivateKeyFile in v5"
                            else -> null
                        }
                    }
                }
                "Network" ->
                    when (field) {
                        "DiffusionMode" ->
                            if (value.isString && value.asString() in setOf("InitiatorOnly", "InitiatorAndResponder")) {
                                null
                            } else {
                                "Network.DiffusionMode must be InitiatorOnly or InitiatorAndResponder"
                            }
                        "AcceptedConnectionsLimit" -> {
                            val obj = value as? ObjectNode ?: return "Network.AcceptedConnectionsLimit must be a JSON object"
                            val validKeys = setOf("HardLimit", "SoftLimit", "Delay")
                            if (obj.propertyNames().any { it !in validKeys }) {
                                return "Network.AcceptedConnectionsLimit contains unrecognized keys"
                            }
                            val hardOk = obj.get("HardLimit")?.let {
                                it.isIntegralNumber && it.decimalValue() >= java.math.BigDecimal.ZERO && it.decimalValue() <= UINT32_MAX
                            } ?: true
                            val softOk = obj.get("SoftLimit")?.let {
                                it.isIntegralNumber && it.decimalValue() >= java.math.BigDecimal.ZERO && it.decimalValue() <= UINT32_MAX
                            } ?: true
                            val delayOk = obj.get("Delay")?.let {
                                it.isNumber && it.decimalValue() >= java.math.BigDecimal.ZERO
                            } ?: true
                            if (hardOk && softOk && delayOk) null else "Network.AcceptedConnectionsLimit has invalid bounds"
                        }
                        "TxSubmissionLogic" -> {
                            val isV1 = value.isString && value.asString() == "V1"
                            if (isV1) {
                                null
                            } else if (value.isObject && value.size() == 1 && value.get("V2")?.isObject == true) {
                                val v2Obj = value.get("V2") as ObjectNode
                                val validKeys = setOf("MaxTxIdsToRequest", "MaxUnacknowledgedTxIds")
                                val invalidEntry =
                                    v2Obj.properties().firstOrNull { (vk, vv) ->
                                        vk !in validKeys ||
                                            !vv.isIntegralNumber ||
                                            !vv.canConvertToInt() ||
                                            vv.asInt() !in 1..65535
                                    }
                                if (invalidEntry == null) {
                                    null
                                } else {
                                    "Network.TxSubmissionLogic.V2.${invalidEntry.key} is invalid (expected MaxTxIdsToRequest/MaxUnacknowledgedTxIds integer in 1..65535)"
                                }
                            } else {
                                "Network.TxSubmissionLogic must be \"V1\" or {\"V2\": {...}}"
                            }
                        }
                        else -> if (isValidNetworkKeyValue(field, value)) null else "Network.$field has an invalid type or out-of-range value"
                    }
                else -> null
            }

        private fun migrateSchemaEnvelopeCustomizations(
            current: ObjectNode,
            upstreamTemplate: ObjectNode,
            proposedConfig: ObjectNode,
            preserved: MutableList<NodeConfigMigrationItem>,
            upstreamUpdates: MutableList<NodeConfigMigrationItem>,
            dropped: MutableList<NodeConfigMigrationItem>,
            unresolved: MutableList<UnresolvedMigrationItem>,
        ) {
            val currentConfig = current.get("Configuration") as? ObjectNode ?: return
            val upstreamConfig = upstreamTemplate.get("Configuration") as? ObjectNode ?: return

            currentConfig.properties().forEach { (sectionName, sectionNode) ->
                if (sectionName == "HermodTracing" && sectionNode.isString) {
                    unresolved +=
                        UnresolvedMigrationItem(
                            id = "unresolved-hermod-tracing-path",
                            sourcePath = "/Configuration/HermodTracing",
                            valueJson = sectionNode.toString(),
                            reason = "External HermodTracing file path '${sectionNode.asString()}' was replaced with inline tracing in the upgrade draft. Choose whether to keep the file path, drop it, or edit in JSON.",
                            suggestedTargetPaths = listOf("/Configuration/HermodTracing"),
                        )
                    return@forEach
                }
                if (sectionNode.isNull) {
                    dropped +=
                        NodeConfigMigrationItem(
                            id = "dropped-null-section-$sectionName",
                            sourcePath = "/Configuration/$sectionName",
                            oldValue = "null",
                            description = "Dropped explicit null Configuration section '$sectionName'",
                        )
                    return@forEach
                }
                if (!sectionNode.isObject) {
                    unresolved +=
                        UnresolvedMigrationItem(
                            id = "unresolved-section-type-$sectionName",
                            sourcePath = "/Configuration/$sectionName",
                            valueJson = sectionNode.toString(),
                            reason = "Configuration.$sectionName must be a JSON object in v5",
                            suggestedTargetPaths = listOf("/Configuration/$sectionName"),
                        )
                    return@forEach
                }
                val sectionObj = sectionNode as ObjectNode
                when (sectionName) {
                    "Protocol" -> {
                        // Genesis files/hashes and Checkpoints come from upstream, preserve StartAsNonProducingNode,
                        // and flag any unknown or mistyped Protocol fields instead of silently dropping them.
                        sectionObj.properties().forEach { (pk, pv) ->
                            if (pv.isNull) {
                                dropped +=
                                    NodeConfigMigrationItem(
                                        id = "dropped-null-protocol-$pk",
                                        sourcePath = "/Configuration/Protocol/$pk",
                                        oldValue = "null",
                                        description = "Dropped explicit null value for Protocol.$pk",
                                    )
                                return@forEach
                            }
                            when {
                                pk == "StartAsNonProducingNode" -> {
                                    if (pv.isBoolean) {
                                        val upNonProd = upstreamConfig
                                            .path("Protocol")
                                            .get("StartAsNonProducingNode")
                                            ?.takeIf { it.isBoolean }
                                            ?.asBoolean() ?: false
                                        if (pv.asBoolean() != upNonProd) {
                                            val targetProtocol = (proposedConfig.get("Protocol") as? ObjectNode) ?: proposedConfig.putObject("Protocol")
                                            targetProtocol.put("StartAsNonProducingNode", pv.asBoolean())
                                            preserved +=
                                                NodeConfigMigrationItem(
                                                    id = "preserved-protocol-StartAsNonProducingNode",
                                                    sourcePath = "/Configuration/Protocol/StartAsNonProducingNode",
                                                    targetPath = "/Configuration/Protocol/StartAsNonProducingNode",
                                                    oldValue = pv.toString(),
                                                    newValue = pv.toString(),
                                                    description = "Preserved StartAsNonProducingNode safety flag",
                                                )
                                        }
                                    } else {
                                        unresolved +=
                                            UnresolvedMigrationItem(
                                                id = "unresolved-protocol-StartAsNonProducingNode",
                                                sourcePath = "/Configuration/Protocol/StartAsNonProducingNode",
                                                valueJson = pv.toString(),
                                                reason = "Protocol.StartAsNonProducingNode must be a boolean",
                                                suggestedTargetPaths = listOf("/Configuration/Protocol/StartAsNonProducingNode"),
                                            )
                                    }
                                }
                                pk in V5_PROTOCOL_MANAGED_KEYS -> Unit
                                else -> {
                                    unresolved +=
                                        UnresolvedMigrationItem(
                                            id = "unresolved-protocol-$pk",
                                            sourcePath = "/Configuration/Protocol/$pk",
                                            valueJson = pv.toString(),
                                            reason = "Unrecognized Protocol setting '$pk' is not part of the target v5 schema",
                                            suggestedTargetPaths = listOf("/Configuration/Protocol/$pk"),
                                        )
                                }
                            }
                        }
                    }
                    "HermodTracing" -> {
                        val targetTracing = (proposedConfig.get("HermodTracing") as? ObjectNode) ?: proposedConfig.putObject("HermodTracing")
                        val upstreamTracing = upstreamConfig.get("HermodTracing") as? ObjectNode
                        sectionObj.properties().forEach { (tk, tv) ->
                            if (tk in setOf("TraceOptions", "TraceOptionForwarder")) return@forEach
                            if (!tv.isNull && (NodeConfigurationFiles.isFileReferenceKey(tk) || containsFileReferenceKey(tv))) {
                                unresolved +=
                                    UnresolvedMigrationItem(
                                        id = "unresolved-tracing-$tk",
                                        sourcePath = "/Configuration/HermodTracing/$tk",
                                        valueJson = tv.toString(),
                                        reason = "HermodTracing.$tk contains a local file reference and is disallowed by JorManager config guardrails",
                                        suggestedTargetPaths = listOf("/Configuration/HermodTracing/$tk"),
                                    )
                                return@forEach
                            }
                            if (tk == "TraceOptionResourceFrequency" && !tv.isNull &&
                                (!tv.isIntegralNumber || !tv.canConvertToLong() || tv.asLong() < 0L)
                            ) {
                                unresolved +=
                                    UnresolvedMigrationItem(
                                        id = "unresolved-tracing-$tk",
                                        sourcePath = "/Configuration/HermodTracing/$tk",
                                        valueJson = tv.toString(),
                                        reason = "TraceOptionResourceFrequency must be an integer >= 0",
                                        suggestedTargetPaths = listOf("/Configuration/HermodTracing/$tk"),
                                    )
                                return@forEach
                            }
                            val upVal = upstreamTracing?.get(tk)
                            if (upVal == null || upVal != tv) {
                                targetTracing.set(tk, tv.deepCopy())
                                preserved +=
                                    NodeConfigMigrationItem(
                                        id = "preserved-tracing-$tk",
                                        sourcePath = "/Configuration/HermodTracing/$tk",
                                        targetPath = "/Configuration/HermodTracing/$tk",
                                        oldValue = tv.toString(),
                                        newValue = tv.toString(),
                                        description = "Preserved custom HermodTracing.$tk setting",
                                    )
                            }
                        }
                    }
                    "Consensus", "Network", "Storage", "Mempool", "LocalConnections", "Leios", "Peras", "Testing" -> {
                        val upstreamSection = upstreamConfig.get(sectionName) as? ObjectNode
                        val targetSection = (proposedConfig.get(sectionName) as? ObjectNode) ?: proposedConfig.putObject(sectionName)
                        sectionObj.properties().forEach { (field, value) ->
                            if (value.isNull) {
                                dropped +=
                                    NodeConfigMigrationItem(
                                        id = "dropped-null-$sectionName-$field",
                                        sourcePath = "/Configuration/$sectionName/$field",
                                        oldValue = "null",
                                        description = "Dropped explicit null value for $sectionName.$field",
                                    )
                                return@forEach
                            }
                            if (sectionName == "Testing") {
                                if (field in setOf("DijkstraGenesisFile", "DijkstraGenesisHash")) {
                                    dropped +=
                                        NodeConfigMigrationItem(
                                            id = "moved-testing-$field",
                                            sourcePath = "/Configuration/Testing/$field",
                                            targetPath = "/Configuration/Protocol/$field",
                                            oldValue = value.toString(),
                                            description = "Promoted from Testing (v2) to Protocol (v5)",
                                        )
                                    return@forEach
                                }
                                val upstreamValue = upstreamSection?.get(field)
                                if (upstreamValue != null) {
                                    // Upstream owns network hard-fork parameters in Testing
                                    if (upstreamValue != value) {
                                        upstreamUpdates +=
                                            NodeConfigMigrationItem(
                                                id = "upstream-testing-$field",
                                                sourcePath = "/Configuration/Testing/$field",
                                                targetPath = "/Configuration/Testing/$field",
                                                oldValue = value.toString(),
                                                newValue = upstreamValue.toString(),
                                                description = "Updated Testing.$field from upstream network config",
                                            )
                                    }
                                    return@forEach
                                }
                                if (field == "ExperimentalHardForksEnabled") {
                                    if (!value.isBoolean) {
                                        unresolved +=
                                            UnresolvedMigrationItem(
                                                id = "unresolved-Testing-$field",
                                                sourcePath = "/Configuration/Testing/$field",
                                                valueJson = value.toString(),
                                                reason = "Testing.ExperimentalHardForksEnabled must be a boolean",
                                                suggestedTargetPaths = listOf("/Configuration/Testing/$field"),
                                            )
                                    } else if (value.asBoolean()) {
                                        targetSection.put(field, true)
                                        preserved +=
                                            NodeConfigMigrationItem(
                                                id = "preserved-Testing-$field",
                                                sourcePath = "/Configuration/Testing/$field",
                                                targetPath = "/Configuration/Testing/$field",
                                                oldValue = "true",
                                                newValue = "true",
                                                description = "Preserved custom Testing.$field override",
                                            )
                                    }
                                } else if (field in V5_HARD_FORK_TESTING_KEYS) {
                                    if (validUint64Node(value) != null) {
                                        targetSection.set(field, value.deepCopy())
                                        preserved +=
                                            NodeConfigMigrationItem(
                                                id = "preserved-Testing-$field",
                                                sourcePath = "/Configuration/Testing/$field",
                                                targetPath = "/Configuration/Testing/$field",
                                                oldValue = value.toString(),
                                                newValue = value.toString(),
                                                description = "Preserved custom Testing.$field override",
                                            )
                                    } else {
                                        unresolved +=
                                            UnresolvedMigrationItem(
                                                id = "unresolved-Testing-$field",
                                                sourcePath = "/Configuration/Testing/$field",
                                                valueJson = value.toString(),
                                                reason = "Testing.$field must be an integer in 0..18446744073709551615",
                                                suggestedTargetPaths = listOf("/Configuration/Testing/$field"),
                                            )
                                    }
                                } else {
                                    unresolved +=
                                        UnresolvedMigrationItem(
                                            id = "unresolved-Testing-$field",
                                            sourcePath = "/Configuration/Testing/$field",
                                            valueJson = value.toString(),
                                            reason = "Unrecognized Testing setting '$field' is not part of the target v5 schema",
                                            suggestedTargetPaths = listOf("/Configuration/Testing/$field"),
                                        )
                                }
                                return@forEach
                            }
                            if (sectionName == "Network" && field == "TxSubmissionLogicVersion") {
                                val mapped =
                                    when {
                                        value.isString && value.asString() == "TxSubmissionLogicV1" -> {
                                            targetSection.put("TxSubmissionLogic", "V1")
                                            "\"V1\""
                                        }
                                        value.isString && value.asString() == "TxSubmissionLogicV2" -> {
                                            targetSection.putObject("TxSubmissionLogic").putObject("V2")
                                            "{\"V2\":{}}"
                                        }
                                        else -> null
                                    }
                                if (mapped != null) {
                                    preserved +=
                                        NodeConfigMigrationItem(
                                            id = "migrated-txsub-v2-v5",
                                            sourcePath = "/Configuration/Network/TxSubmissionLogicVersion",
                                            targetPath = "/Configuration/Network/TxSubmissionLogic",
                                            oldValue = value.toString(),
                                            newValue = mapped,
                                            description = "Converted v2 TxSubmissionLogicVersion to v5 TxSubmissionLogic",
                                        )
                                } else {
                                    unresolved +=
                                        UnresolvedMigrationItem(
                                            id = "unresolved-txsub-v2-v5",
                                            sourcePath = "/Configuration/Network/TxSubmissionLogicVersion",
                                            valueJson = value.toString(),
                                            reason = "Unrecognized v2 TxSubmissionLogicVersion value",
                                            suggestedTargetPaths = listOf("/Configuration/Network/TxSubmissionLogic"),
                                        )
                                }
                                return@forEach
                            }
                            if (sectionName == "Network" && field in setOf("PeerSharing", "MaxConcurrencyDeadline")) return@forEach
                            if (sectionName == "Consensus" && field == "ConsensusMode") return@forEach
                            if (sectionName == "Storage" && field == "LedgerDB") {
                                val currentLedgerDb = value as? ObjectNode
                                if (currentLedgerDb == null) {
                                    unresolved +=
                                        UnresolvedMigrationItem(
                                            id = "unresolved-storage-ledgerdb",
                                            sourcePath = "/Configuration/Storage/LedgerDB",
                                            valueJson = value.toString(),
                                            reason = "Storage.LedgerDB must be a JSON object in v5",
                                            suggestedTargetPaths = listOf("/Configuration/Storage/LedgerDB"),
                                        )
                                    return@forEach
                                }
                                val targetLedgerDb = (targetSection.get("LedgerDB") as? ObjectNode) ?: targetSection.putObject("LedgerDB")
                                currentLedgerDb.properties().forEach { (lk, lv) ->
                                    if (lk == "Snapshots") return@forEach
                                    if (lv.isNull) {
                                        dropped +=
                                            NodeConfigMigrationItem(
                                                id = "dropped-null-ledgerdb-$lk",
                                                sourcePath = "/Configuration/Storage/LedgerDB/$lk",
                                                oldValue = "null",
                                                description = "Dropped explicit null value for Storage.LedgerDB.$lk",
                                            )
                                        return@forEach
                                    }
                                    if (lk in setOf("SnapshotInterval", "NumOfDiskSnapshots")) {
                                        dropped +=
                                            NodeConfigMigrationItem(
                                                id = "dropped-legacy-ledgerdb-$lk",
                                                sourcePath = "/Configuration/Storage/LedgerDB/$lk",
                                                oldValue = lv.toString(),
                                                description = "Migrated into Storage.LedgerDB.Snapshots",
                                            )
                                        return@forEach
                                    }
                                    if (lk == "Backend") {
                                        val sanitizedBackend =
                                            sanitizeLedgerDbBackend(lv, "/Configuration/Storage/LedgerDB/Backend", dropped, unresolved)
                                                ?: return@forEach
                                        val upLv = upstreamSection?.path("LedgerDB")?.get(lk)
                                        if (upLv == null || upLv != sanitizedBackend) {
                                            targetLedgerDb.set(lk, sanitizedBackend)
                                            preserved +=
                                                NodeConfigMigrationItem(
                                                    id = "preserved-storage-ledgerdb-Backend",
                                                    sourcePath = "/Configuration/Storage/LedgerDB/Backend",
                                                    targetPath = "/Configuration/Storage/LedgerDB/Backend",
                                                    oldValue = lv.toString(),
                                                    newValue = sanitizedBackend.toString(),
                                                    description = "Preserved custom Storage.LedgerDB.Backend",
                                                )
                                        }
                                        return@forEach
                                    }
                                    if (lk == "QueryBatchSize" && validUint64Node(lv) == null) {
                                        unresolved +=
                                            UnresolvedMigrationItem(
                                                id = "unresolved-storage-ledgerdb-QueryBatchSize",
                                                sourcePath = "/Configuration/Storage/LedgerDB/QueryBatchSize",
                                                valueJson = lv.toString(),
                                                reason = "Storage.LedgerDB.QueryBatchSize $lv is not a valid non-negative integer for v5.",
                                                suggestedTargetPaths = listOf("/Configuration/Storage/LedgerDB/QueryBatchSize"),
                                            )
                                        return@forEach
                                    }
                                    if (lk !in V5_LEDGERDB_KEYS) {
                                        unresolved +=
                                            UnresolvedMigrationItem(
                                                id = "unresolved-storage-ledgerdb-$lk",
                                                sourcePath = "/Configuration/Storage/LedgerDB/$lk",
                                                valueJson = lv.toString(),
                                                reason = "Unrecognized Storage.LedgerDB setting '$lk' is not part of the target v5 schema",
                                                suggestedTargetPaths = listOf("/Configuration/Storage/LedgerDB/$lk"),
                                            )
                                        return@forEach
                                    }
                                    val upLv = upstreamSection?.path("LedgerDB")?.get(lk)
                                    if (upLv == null || upLv != lv) {
                                        targetLedgerDb.set(lk, lv.deepCopy())
                                        preserved +=
                                            NodeConfigMigrationItem(
                                                id = "preserved-storage-ledgerdb-$lk",
                                                sourcePath = "/Configuration/Storage/LedgerDB/$lk",
                                                targetPath = "/Configuration/Storage/LedgerDB/$lk",
                                                oldValue = lv.toString(),
                                                newValue = lv.toString(),
                                                description = "Preserved custom Storage.LedgerDB.$lk",
                                            )
                                    }
                                }
                                return@forEach
                            }

                            if (sectionName == "Storage" && field == "DatabasePath") {
                                val sanitizedDbPath = sanitizeDatabasePath(value, "/Configuration/Storage/DatabasePath", dropped, unresolved)
                                    ?: return@forEach
                                val upstreamValue = upstreamSection?.get(field)
                                if (upstreamValue == null || upstreamValue != sanitizedDbPath) {
                                    targetSection.set(field, sanitizedDbPath)
                                    preserved +=
                                        NodeConfigMigrationItem(
                                            id = "preserved-Storage-DatabasePath",
                                            sourcePath = "/Configuration/Storage/DatabasePath",
                                            targetPath = "/Configuration/Storage/DatabasePath",
                                            oldValue = value.toString(),
                                            newValue = sanitizedDbPath.toString(),
                                            description = "Preserved custom Storage.DatabasePath setting",
                                        )
                                }
                                return@forEach
                            }

                            if (sectionName == "Consensus" && field == "LowLevelGenesisOptions") {
                                if (!value.isObject) {
                                    unresolved +=
                                        UnresolvedMigrationItem(
                                            id = "unresolved-Consensus-LowLevelGenesisOptions",
                                            sourcePath = "/Configuration/Consensus/LowLevelGenesisOptions",
                                            valueJson = value.toString(),
                                            reason = "Consensus.LowLevelGenesisOptions must be a JSON object in v5",
                                            suggestedTargetPaths = listOf("/Configuration/Consensus/LowLevelGenesisOptions"),
                                        )
                                    return@forEach
                                }
                                val sanitized =
                                    sanitizeLowLevelGenesisOptions(
                                        source = value as ObjectNode,
                                        sourcePrefix = "/Configuration/Consensus/LowLevelGenesisOptions",
                                        dropped = dropped,
                                        unresolved = unresolved,
                                    )
                                val upstreamValue = upstreamSection?.get(field)
                                if (!sanitized.isEmpty && (upstreamValue == null || upstreamValue != sanitized)) {
                                    targetSection.set(field, sanitized)
                                    preserved +=
                                        NodeConfigMigrationItem(
                                            id = "preserved-Consensus-LowLevelGenesisOptions",
                                            sourcePath = "/Configuration/Consensus/LowLevelGenesisOptions",
                                            targetPath = "/Configuration/Consensus/LowLevelGenesisOptions",
                                            oldValue = value.toString(),
                                            newValue = sanitized.toString(),
                                            description = "Preserved custom Consensus.LowLevelGenesisOptions setting",
                                        )
                                }
                                return@forEach
                            }

                            val allowedSectionKeys = V5_SECTION_KEYS[sectionName]
                            val upstreamValue = upstreamSection?.get(field)
                            if (allowedSectionKeys != null && field !in allowedSectionKeys && upstreamValue == null) {
                                unresolved +=
                                    UnresolvedMigrationItem(
                                        id = "unresolved-$sectionName-$field",
                                        sourcePath = "/Configuration/$sectionName/$field",
                                        valueJson = value.toString(),
                                        reason = "Unrecognized $sectionName setting '$field' is not part of the target v5 schema",
                                        suggestedTargetPaths = listOf("/Configuration/$sectionName/$field"),
                                    )
                                return@forEach
                            }

                            val validFieldError = validateSchemaSectionField(sectionName, field, value, sectionObj)
                            if (validFieldError != null) {
                                unresolved +=
                                    UnresolvedMigrationItem(
                                        id = "unresolved-$sectionName-$field",
                                        sourcePath = "/Configuration/$sectionName/$field",
                                        valueJson = value.toString(),
                                        reason = validFieldError,
                                        suggestedTargetPaths = listOf("/Configuration/$sectionName/$field"),
                                    )
                                return@forEach
                            }

                            if (upstreamValue == null || upstreamValue != value) {
                                targetSection.set(field, value.deepCopy())
                                preserved +=
                                    NodeConfigMigrationItem(
                                        id = "preserved-$sectionName-$field",
                                        sourcePath = "/Configuration/$sectionName/$field",
                                        targetPath = "/Configuration/$sectionName/$field",
                                        oldValue = value.toString(),
                                        newValue = value.toString(),
                                        description = "Preserved custom $sectionName.$field setting",
                                    )
                            }
                        }
                        if (targetSection.isEmpty && !upstreamConfig.has(sectionName)) {
                            proposedConfig.remove(sectionName)
                        }
                    }
                    else -> {
                        unresolved +=
                            UnresolvedMigrationItem(
                                id = "unresolved-section-$sectionName",
                                sourcePath = "/Configuration/$sectionName",
                                valueJson = sectionNode.toString(),
                                reason = "Unrecognized Configuration section '$sectionName' is not part of the target schema",
                                suggestedTargetPaths = listOf("/Configuration/HermodTracing"),
                            )
                    }
                }
            }

            // Check for stray unknown top-level keys on schema envelope
            current.properties().forEach { (key, value) ->
                if (key !in setOf("\$schema", "Version", "MinNodeVersion", "Configuration")) {
                    unresolved +=
                        UnresolvedMigrationItem(
                            id = "unresolved-top-$key",
                            sourcePath = "/$key",
                            valueJson = value.toString(),
                            reason = "Unexpected top-level key '$key' outside Configuration envelope",
                            suggestedTargetPaths = suggestPathsForKey(key),
                        )
                }
            }
        }

        private data class PrometheusConfig(
            val listen: String,
            val port: Int,
            val suffixMode: String,
        )

        private fun extractPrometheusConfig(root: JsonNode): PrometheusConfig? {
            val traceOptions =
                root
                    .path("Configuration")
                    .path("HermodTracing")
                    .path("TraceOptions")
                    .takeIf { it.isObject }
                    ?: root.path("TraceOptions").takeIf { it.isObject }
                    ?: return null
            val backends = traceOptions.path("").path("backends").takeIf { it.isArray } ?: return null
            for (backend in backends) {
                val text = backend.takeIf { it.isString }?.asString()?.trim() ?: continue
                val match = PROMETHEUS_BACKEND_REGEX.matchEntire(text) ?: continue
                val suffixMode = match.groupValues[1].ifBlank { "suffix" }
                val host = match.groupValues[2].ifBlank { "127.0.0.1" }
                val port = match.groupValues[3].toIntOrNull()?.takeIf { it in 1..65535 } ?: continue
                return PrometheusConfig(host, port, suffixMode)
            }
            return null
        }

        internal fun extractPrometheusEndpoint(root: JsonNode): Pair<String, Int>? = extractPrometheusConfig(root)?.let { it.listen to it.port }

        private fun extractExtraRootBackends(root: JsonNode): List<String> {
            val traceOptions =
                root
                    .path("Configuration")
                    .path("HermodTracing")
                    .path("TraceOptions")
                    .takeIf { it.isObject }
                    ?: root.path("TraceOptions").takeIf { it.isObject }
                    ?: return emptyList()
            val backends = traceOptions.path("").path("backends").takeIf { it.isArray } ?: return emptyList()
            return backends
                .mapNotNull {
                    it
                        .takeIf { n -> n.isString }
                        ?.asString()
                        ?.trim()
                        ?.takeIf { s -> s.isNotEmpty() }
                }.filter { text ->
                    text != NodeConfigCustomizer.STDOUT_MACHINE_FORMAT_BACKEND &&
                        text != NodeConfigCustomizer.FORWARDER_BACKEND &&
                        !text.startsWith("Stdout ") &&
                        text != "PrometheusSimple" &&
                        !text.startsWith("PrometheusSimple ")
                }.distinct()
        }

        private fun extractCustomRootDetail(
            root: JsonNode,
            currentParsed: ParsedNodeConfig,
            unresolved: MutableList<UnresolvedMigrationItem>,
        ): String? {
            val rootTrace =
                root
                    .path("Configuration")
                    .path("HermodTracing")
                    .path("TraceOptions")
                    .get("")
                    ?.takeIf { it.isObject }
                    ?: root.path("TraceOptions").get("")?.takeIf { it.isObject }
                    ?: return null
            val rawDetail = rootTrace.get("detail")?.takeIf { !it.isNull } ?: return null
            val text = rawDetail.takeIf { it.isString }?.asString()?.trim()
            if (text != null && text in VALID_TRACE_DETAILS) {
                return text.takeIf { it != "DNormal" }
            }
            unresolved +=
                UnresolvedMigrationItem(
                    id = "unresolved-root-detail",
                    sourcePath = if (currentParsed.isSchemaEnvelope) "/Configuration/HermodTracing/TraceOptions//detail" else "/TraceOptions//detail",
                    valueJson = rawDetail.toString(),
                    reason = "Invalid root trace detail $rawDetail (expected one of ${VALID_TRACE_DETAILS.joinToString(", ")})",
                    suggestedTargetPaths = listOf("/Configuration/HermodTracing/TraceOptions//detail"),
                )
            return null
        }

        private fun extractHasForwarder(
            root: JsonNode,
            defaultValue: Boolean,
        ): Boolean {
            val traceOptions =
                root
                    .path("Configuration")
                    .path("HermodTracing")
                    .path("TraceOptions")
                    .takeIf { it.isObject }
                    ?: root.path("TraceOptions").takeIf { it.isObject }
                    ?: return defaultValue
            val backends = traceOptions.path("").path("backends").takeIf { it.isArray } ?: return defaultValue
            return backends.any { it.isString && it.asString().trim() == NodeConfigCustomizer.FORWARDER_BACKEND }
        }

        private data class SnapshotExtraction(
            val interval: Long,
            val numOfDiskSnapshots: Int,
            val intervalNode: JsonNode? = null,
            val numOfDiskSnapshotsNode: JsonNode? = null,
            val minDelay: JsonNode? = null,
            val maxDelay: JsonNode? = null,
            val offset: JsonNode? = null,
            val rateLimit: JsonNode? = null,
            val mithril: Boolean = false,
        )

        private fun validUint64Node(
            node: JsonNode?,
            minValue: java.math.BigDecimal = java.math.BigDecimal.ZERO,
        ): JsonNode? =
            node?.takeIf {
                it.isIntegralNumber &&
                    it.decimalValue() >= minValue &&
                    it.decimalValue() <= UINT64_MAX
            }

        private fun extractSnapshotSettings(
            root: JsonNode,
            currentParsed: ParsedNodeConfig,
            unresolved: MutableList<UnresolvedMigrationItem>,
            dropped: MutableList<NodeConfigMigrationItem>,
        ): SnapshotExtraction {
            val ledgerDb =
                root
                    .path("Configuration")
                    .path("Storage")
                    .path("LedgerDB")
                    .takeIf { it.isObject }
                    ?: root.path("LedgerDB").takeIf { it.isObject }

            val rawSnapshots = ledgerDb?.get("Snapshots")
            if (rawSnapshots != null && rawSnapshots.isString && rawSnapshots.asString() == "Mithril") {
                return SnapshotExtraction(
                    interval = NodeConfigCustomizer.DEFAULT_SNAPSHOT_INTERVAL,
                    numOfDiskSnapshots = NodeConfigCustomizer.DEFAULT_NUM_OF_DISK_SNAPSHOTS,
                    mithril = true,
                )
            }
            if (rawSnapshots != null && !rawSnapshots.isNull && !rawSnapshots.isObject) {
                unresolved +=
                    UnresolvedMigrationItem(
                        id = "unresolved-snapshots-value",
                        sourcePath =
                            if (currentParsed.isSchemaEnvelope) {
                                "/Configuration/Storage/LedgerDB/Snapshots"
                            } else {
                                "/LedgerDB/Snapshots"
                            },
                        valueJson = rawSnapshots.toString(),
                        reason = "Invalid LedgerDB.Snapshots value $rawSnapshots (expected \"Mithril\" or snapshot options object)",
                        suggestedTargetPaths = listOf("/Configuration/Storage/LedgerDB/Snapshots"),
                    )
            }
            val snapshotsObj = rawSnapshots?.takeIf { it.isObject } as? ObjectNode
            val snapshotBasePath =
                if (currentParsed.isSchemaEnvelope) {
                    "/Configuration/Storage/LedgerDB/Snapshots"
                } else {
                    "/LedgerDB/Snapshots"
                }
            snapshotsObj?.properties()?.forEach { (sk, sv) ->
                if (sv.isNull) {
                    dropped +=
                        NodeConfigMigrationItem(
                            id = "dropped-null-snapshots-$sk",
                            sourcePath = "$snapshotBasePath/$sk",
                            oldValue = "null",
                            description = "Dropped explicit null value for Snapshots.$sk",
                        )
                    return@forEach
                }
                when (sk) {
                    "Interval", "SnapshotInterval" -> {
                        if (validUint64Node(sv, java.math.BigDecimal.ONE) == null) {
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-snapshots-$sk",
                                    sourcePath = "$snapshotBasePath/$sk",
                                    valueJson = sv.toString(),
                                    reason = "Snapshots.$sk must be an integer >= 1",
                                    suggestedTargetPaths = listOf("/Configuration/Storage/LedgerDB/Snapshots/Interval"),
                                )
                        }
                    }
                    "NumOfDiskSnapshots", "MinDelay", "MaxDelay", "Offset", "SlotOffset", "RateLimit" -> {
                        if (validUint64Node(sv) == null) {
                            val targetField = if (sk == "SlotOffset") "Offset" else sk
                            unresolved +=
                                UnresolvedMigrationItem(
                                    id = "unresolved-snapshots-$sk",
                                    sourcePath = "$snapshotBasePath/$sk",
                                    valueJson = sv.toString(),
                                    reason = "Snapshots.$sk must be a non-negative uint64 integer",
                                    suggestedTargetPaths = listOf("/Configuration/Storage/LedgerDB/Snapshots/$targetField"),
                                )
                        }
                    }
                    else -> {
                        unresolved +=
                            UnresolvedMigrationItem(
                                id = "unresolved-snapshots-$sk",
                                sourcePath = "$snapshotBasePath/$sk",
                                valueJson = sv.toString(),
                                reason = "Unrecognized Snapshots option '$sk' is not part of the target v5 schema",
                                suggestedTargetPaths = listOf("/Configuration/Storage/LedgerDB/Snapshots/$sk"),
                            )
                    }
                }
            }
            // Check legacy SnapshotInterval / NumOfDiskSnapshots on ledgerDb (or root for legacy flat configs) for invalid values
            buildList {
                add(
                    Triple(
                        ledgerDb?.get("SnapshotInterval"),
                        if (currentParsed.isSchemaEnvelope) "/Configuration/Storage/LedgerDB/SnapshotInterval" else "/LedgerDB/SnapshotInterval",
                        java.math.BigDecimal.ONE,
                    ),
                )
                add(
                    Triple(
                        ledgerDb?.get("NumOfDiskSnapshots"),
                        if (currentParsed.isSchemaEnvelope) "/Configuration/Storage/LedgerDB/NumOfDiskSnapshots" else "/LedgerDB/NumOfDiskSnapshots",
                        java.math.BigDecimal.ZERO,
                    ),
                )
                if (!currentParsed.isSchemaEnvelope) {
                    add(Triple(root.get("SnapshotInterval"), "/SnapshotInterval", java.math.BigDecimal.ONE))
                    add(Triple(root.get("NumOfDiskSnapshots"), "/NumOfDiskSnapshots", java.math.BigDecimal.ZERO))
                }
            }.forEach { (node, path, minVal) ->
                if (node != null && !node.isNull && validUint64Node(node, minVal) == null) {
                    val targetField = if (path.endsWith("SnapshotInterval")) "Interval" else "NumOfDiskSnapshots"
                    unresolved +=
                        UnresolvedMigrationItem(
                            id = "unresolved-legacy-snapshot-${path.hashCode()}",
                            sourcePath = path,
                            valueJson = node.toString(),
                            reason = "Invalid legacy $path value $node (expected integer >= $minVal)",
                            suggestedTargetPaths = listOf("/Configuration/Storage/LedgerDB/Snapshots/$targetField"),
                        )
                }
            }

            val rawIntervalNode =
                validUint64Node(snapshotsObj?.get("Interval"), java.math.BigDecimal.ONE)
                    ?: validUint64Node(snapshotsObj?.get("SnapshotInterval"), java.math.BigDecimal.ONE)
                    ?: validUint64Node(ledgerDb?.get("SnapshotInterval"), java.math.BigDecimal.ONE)
                    ?: if (!currentParsed.isSchemaEnvelope) {
                        validUint64Node(root.get("SnapshotInterval"), java.math.BigDecimal.ONE)
                    } else {
                        null
                    }
            val alreadyV5 = currentParsed.isSchemaEnvelope && (currentParsed.schemaVersion ?: 0) >= 5
            val rawIntervalLong = rawIntervalNode?.takeIf { it.canConvertToLong() }?.asLong()
            val useDefaultInterval =
                rawIntervalNode == null ||
                    (!alreadyV5 && rawIntervalLong != null && rawIntervalLong in setOf(86400L, 17280L, 864L))
            val interval =
                if (useDefaultInterval) {
                    NodeConfigCustomizer.DEFAULT_SNAPSHOT_INTERVAL
                } else {
                    rawIntervalLong ?: NodeConfigCustomizer.DEFAULT_SNAPSHOT_INTERVAL
                }
            val preservedIntervalNode = if (useDefaultInterval) null else rawIntervalNode

            val rawNumSnapshotsNode =
                validUint64Node(snapshotsObj?.get("NumOfDiskSnapshots"))
                    ?: validUint64Node(ledgerDb?.get("NumOfDiskSnapshots"))
                    ?: if (!currentParsed.isSchemaEnvelope) {
                        validUint64Node(root.get("NumOfDiskSnapshots"))
                    } else {
                        null
                    }
            val numSnapshots =
                rawNumSnapshotsNode?.takeIf { it.canConvertToInt() }?.asInt()
                    ?: NodeConfigCustomizer.DEFAULT_NUM_OF_DISK_SNAPSHOTS

            return SnapshotExtraction(
                interval = interval,
                numOfDiskSnapshots = numSnapshots,
                intervalNode = preservedIntervalNode,
                numOfDiskSnapshotsNode = rawNumSnapshotsNode,
                minDelay = validUint64Node(snapshotsObj?.get("MinDelay")),
                maxDelay = validUint64Node(snapshotsObj?.get("MaxDelay")),
                offset =
                    validUint64Node(snapshotsObj?.get("Offset"))
                        ?: validUint64Node(snapshotsObj?.get("SlotOffset")),
                rateLimit = validUint64Node(snapshotsObj?.get("RateLimit")),
            )
        }

        private fun extractForwarderSettings(root: JsonNode): Pair<Int, Int> {
            val forwarder =
                root
                    .path("Configuration")
                    .path("HermodTracing")
                    .path("TraceOptionForwarder")
                    .takeIf { it.isObject }
                    ?: root.path("TraceOptionForwarder").takeIf { it.isObject }
                    ?: return NodeConfigCustomizer.DEFAULT_FORWARDER_QUEUE_SIZE to NodeConfigCustomizer.DEFAULT_FORWARDER_MAX_RECONNECT_DELAY

            val queueSize =
                forwarder
                    .get("queueSize")
                    ?.takeIf { it.isIntegralNumber && it.canConvertToInt() }
                    ?.asInt()
                    ?.takeIf { it > 0 }
                    ?: maxOf(
                        forwarder.get("connQueueSize")?.takeIf { it.isIntegralNumber && it.canConvertToInt() }?.asInt() ?: 0,
                        forwarder.get("disconnQueueSize")?.takeIf { it.isIntegralNumber && it.canConvertToInt() }?.asInt() ?: 0,
                    ).takeIf { it > 0 }
                    ?: NodeConfigCustomizer.DEFAULT_FORWARDER_QUEUE_SIZE

            val maxReconnectDelay =
                forwarder
                    .get("maxReconnectDelay")
                    ?.takeIf { it.isIntegralNumber && it.canConvertToInt() }
                    ?.asInt()
                    ?.takeIf { it > 0 }
                    ?: NodeConfigCustomizer.DEFAULT_FORWARDER_MAX_RECONNECT_DELAY

            return queueSize to maxReconnectDelay
        }

        private fun containsFileReferenceKey(node: JsonNode?): Boolean {
            if (node == null || node.isNull) return false
            if (node.isObject) {
                for ((key, value) in node.properties()) {
                    if (!value.isNull && NodeConfigurationFiles.isFileReferenceKey(key)) {
                        return true
                    }
                    if (containsFileReferenceKey(value)) {
                        return true
                    }
                }
            } else if (node.isArray) {
                for (item in node) {
                    if (containsFileReferenceKey(item)) {
                        return true
                    }
                }
            }
            return false
        }

        private fun isValidTraceOptionEntry(entry: ObjectNode): Boolean {
            if (containsFileReferenceKey(entry)) return false
            entry.get("severity")?.takeIf { !it.isNull }?.let { sev ->
                if (!sev.isString || sev.asString() !in VALID_TRACE_SEVERITIES) return false
            }
            entry.get("detail")?.takeIf { !it.isNull }?.let { detail ->
                if (!detail.isString || detail.asString() !in VALID_TRACE_DETAILS) return false
            }
            entry.get("maxFrequency")?.takeIf { !it.isNull }?.let { freq ->
                if (!freq.isNumber || freq.decimalValue() < java.math.BigDecimal.ZERO) return false
            }
            entry.get("backends")?.takeIf { !it.isNull }?.let { backends ->
                if (!backends.isArray || backends.any { !it.isString || it.asString().isBlank() }) return false
            }
            return true
        }

        private fun extractCustomTraceOptions(
            root: JsonNode,
            upstreamTemplate: ObjectNode,
            currentParsed: ParsedNodeConfig,
            unresolved: MutableList<UnresolvedMigrationItem>,
            isDijkstraCore: Boolean = false,
        ): Map<String, JsonNode> {
            val traceOptions =
                root
                    .path("Configuration")
                    .path("HermodTracing")
                    .path("TraceOptions")
                    .takeIf { it.isObject }
                    ?: root.path("TraceOptions").takeIf { it.isObject }
                    ?: return emptyMap()

            val upstreamTraceOptions =
                upstreamTemplate
                    .path("Configuration")
                    .path("HermodTracing")
                    .path("TraceOptions")
                    .takeIf { it.isObject }

            val baseSourcePath =
                if (currentParsed.isSchemaEnvelope) {
                    "/Configuration/HermodTracing/TraceOptions"
                } else {
                    "/TraceOptions"
                }

            val custom = linkedMapOf<String, JsonNode>()
            traceOptions.properties().forEach { (ns, node) ->
                if (ns.isEmpty()) return@forEach
                val escapedNs = ns.replace("~", "~0").replace("/", "~1")
                if (!node.isObject) {
                    unresolved +=
                        UnresolvedMigrationItem(
                            id = "unresolved-traceopt-entry-$ns",
                            sourcePath = "$baseSourcePath/$escapedNs",
                            valueJson = node.toString(),
                            reason = "TraceOptions entry '$ns' must be a JSON object",
                            suggestedTargetPaths = listOf("/Configuration/HermodTracing/TraceOptions/$escapedNs"),
                        )
                    return@forEach
                }
                val entryObj = node as ObjectNode
                if (!isValidTraceOptionEntry(entryObj)) {
                    unresolved +=
                        UnresolvedMigrationItem(
                            id = "unresolved-traceopt-entry-$ns",
                            sourcePath = "$baseSourcePath/$escapedNs",
                            valueJson = node.toString(),
                            reason = "TraceOptions entry '$ns' contains invalid severity, detail, maxFrequency, or backends",
                            suggestedTargetPaths = listOf("/Configuration/HermodTracing/TraceOptions/$escapedNs"),
                        )
                    return@forEach
                }
                val quietSeverity =
                    NodeConfigCustomizer.DEFAULT_QUIET_TRACE_OPTIONS[ns]
                        ?: if (isDijkstraCore) NodeConfigCustomizer.DEFAULT_DIJKSTRA_CORE_TRACE_OPTIONS[ns] else null
                if (quietSeverity != null) {
                    val curSeverity = node.get("severity")?.takeIf { it.isString }?.asString()
                    val hasOnlySeverity = node.size() == 1 && curSeverity != null
                    if (!hasOnlySeverity || curSeverity != quietSeverity) {
                        custom[ns] = node.deepCopy()
                    }
                } else {
                    val upstreamEntry = upstreamTraceOptions?.get(ns)
                    val legacyDefaultSeverities = KNOWN_LEGACY_TRACE_DEFAULT_SEVERITIES[ns]
                    val curSeverity = node.get("severity")?.takeIf { it.isString }?.asString()
                    val matchesKnownLegacyDefault =
                        upstreamEntry == null &&
                            legacyDefaultSeverities != null &&
                            node.size() == 1 &&
                            curSeverity != null &&
                            curSeverity in legacyDefaultSeverities
                    if (upstreamEntry != null) {
                        if (upstreamEntry != node) {
                            custom[ns] = node.deepCopy()
                        }
                    } else if (!matchesKnownLegacyDefault) {
                        custom[ns] = node.deepCopy()
                    }
                }
            }
            return custom
        }

        private fun obsoleteReason(key: String): String =
            when {
                key.startsWith("LastKnownBlockVersion-") || key == "MaxKnownMajorProtocolVersion" || key == "PBftSignatureThreshold" ->
                    "Obsolete Byron/hard-fork parameter removed in cardano-config schema"
                key == "Protocol" ->
                    "Implicitly Cardano in cardano-config schema"
                key in setOf("UseTraceDispatcher", "TurnOnLogging", "TurnOnLogMetrics", "minSeverity") ->
                    "Legacy tracing switch superseded by Configuration.HermodTracing"
                else ->
                    "Legacy tracing/node setting removed in cardano-config schema"
            }

        private fun suggestPathsForKey(key: String): List<String> =
            when {
                key.contains("Peer", ignoreCase = true) || key.contains("Sync", ignoreCase = true) || key.contains("Timeout", ignoreCase = true) ->
                    listOf("/Configuration/Network/$key")
                key.contains("Trace", ignoreCase = true) ->
                    listOf("/Configuration/HermodTracing/$key")
                key.contains("Mempool", ignoreCase = true) ->
                    listOf("/Configuration/Mempool/$key")
                key.contains("Grpc", ignoreCase = true) || key.contains("Socket", ignoreCase = true) ->
                    listOf("/Configuration/LocalConnections/$key")
                key.contains("Ledger", ignoreCase = true) || key.contains("Snapshot", ignoreCase = true) || key.contains("Database", ignoreCase = true) ->
                    listOf("/Configuration/Storage/$key")
                else ->
                    listOf("/Configuration/Network/$key", "/Configuration/HermodTracing/$key")
            }

        companion object {
            private val PROMETHEUS_BACKEND_REGEX = Regex("""^PrometheusSimple\s+(?:((?:no)?suffix)\s+)?(?:(\S+)\s+)?(\d+)$""")

            private val V5_HARD_FORK_TESTING_KEYS =
                setOf(
                    "TestShelleyHardForkAtEpoch",
                    "TestShelleyHardForkAtVersion",
                    "TestAllegraHardForkAtEpoch",
                    "TestAllegraHardForkAtVersion",
                    "TestMaryHardForkAtEpoch",
                    "TestMaryHardForkAtVersion",
                    "TestAlonzoHardForkAtEpoch",
                    "TestAlonzoHardForkAtVersion",
                    "TestBabbageHardForkAtEpoch",
                    "TestBabbageHardForkAtVersion",
                    "TestConwayHardForkAtEpoch",
                    "TestConwayHardForkAtVersion",
                    "TestDijkstraHardForkAtEpoch",
                    "TestDijkstraHardForkAtVersion",
                )

            private val LEGACY_MANAGED_KEYS =
                setOf(
                    "ByronGenesisFile",
                    "ByronGenesisHash",
                    "GenesisFile",
                    "ShelleyGenesisFile",
                    "ShelleyGenesisHash",
                    "AlonzoGenesisFile",
                    "AlonzoGenesisHash",
                    "ConwayGenesisFile",
                    "ConwayGenesisHash",
                    "DijkstraGenesisFile",
                    "DijkstraGenesisHash",
                    "CheckpointsFile",
                    "CheckpointsFileHash",
                    "RequiresNetworkMagic",
                    "MinNodeVersion",
                    "ConsensusMode",
                    "PeerSharing",
                    "MaxConcurrencyDeadline",
                    "TraceOptions",
                    "TraceOptionForwarder",
                )

            private val UINT64_MAX = java.math.BigDecimal("18446744073709551615")
            private val INT64_MAX = java.math.BigDecimal("9223372036854775807")
            private val UINT32_MAX = java.math.BigDecimal("4294967295")
            private val VALID_TRACE_DETAILS = setOf("DMinimal", "DNormal", "DDetailed", "DMaximum")
            private val GRPC_PORT_DEPENDENT_KEYS =
                setOf(
                    "GrpcListenAddress",
                    "GrpcTlsCertificateFile",
                    "GrpcTlsChainCertificateFiles",
                    "GrpcTlsPrivateKeyFile",
                )
            private val GRPC_TCP_AND_TLS_KEYS = GRPC_PORT_DEPENDENT_KEYS + "GrpcListenPort"
            private val VALID_TRACE_SEVERITIES =
                setOf("Debug", "Info", "Notice", "Warning", "Error", "Critical", "Alert", "Emergency", "Silence")
            private val V5_PROTOCOL_MANAGED_KEYS =
                setOf(
                    "ByronGenesisFile",
                    "ByronGenesisHash",
                    "ShelleyGenesisFile",
                    "ShelleyGenesisHash",
                    "AlonzoGenesisFile",
                    "AlonzoGenesisHash",
                    "ConwayGenesisFile",
                    "ConwayGenesisHash",
                    "DijkstraGenesisFile",
                    "DijkstraGenesisHash",
                    "CheckpointsFile",
                    "CheckpointsFileHash",
                    "RequiresNetworkMagic",
                )

            private val LEGACY_OBSOLETE_KEYS =
                setOf(
                    "LastKnownBlockVersion-Alt",
                    "LastKnownBlockVersion-Major",
                    "LastKnownBlockVersion-Minor",
                    "MaxKnownMajorProtocolVersion",
                    "PBftSignatureThreshold",
                    "Protocol",
                    "UseTraceDispatcher",
                    "TurnOnLogging",
                    "TurnOnLogMetrics",
                    "minSeverity",
                    "defaultBackends",
                    "defaultScribes",
                    "setupBackends",
                    "setupScribes",
                    "rotation",
                    "TracingVerbosity",
                    "EKGBackend",
                    "PrometheusSimple",
                    "hasEkg",
                    "hasEKG",
                    "hasPrometheus",
                    "EnableP2P",
                )

            private val LEGACY_DIRECT_MEMPOOL_KEYS =
                setOf(
                    "MempoolTimeoutSoft",
                    "MempoolTimeoutHard",
                    "MempoolTimeoutCapacity",
                )

            private val LEGACY_DIRECT_LOCAL_CONNECTIONS_KEYS =
                setOf(
                    "EnableGrpc",
                    "GrpcListenAddress",
                    "GrpcListenPort",
                    "GrpcSocketPath",
                    "GrpcTlsCertificateFile",
                    "GrpcTlsChainCertificateFiles",
                    "GrpcTlsPrivateKeyFile",
                    "SocketPath",
                )

            private val LEGACY_DIRECT_NETWORK_KEYS =
                setOf(
                    "MaxConcurrencyBulkSync",
                    "ExperimentalProtocolsEnabled",
                    "ProtocolIdleTimeout",
                    "TimeWaitTimeout",
                    "ChainSyncIdleTimeout",
                    "EgressPollInterval",
                    "MinBigLedgerPeersForTrustedState",
                    "TxSubmissionInitDelay",
                    "ResponderCoreAffinityPolicy",
                    "DeadlineTargetNumberOfRootPeers",
                    "DeadlineTargetNumberOfKnownPeers",
                    "DeadlineTargetNumberOfEstablishedPeers",
                    "DeadlineTargetNumberOfActivePeers",
                    "DeadlineTargetNumberOfKnownBigLedgerPeers",
                    "DeadlineTargetNumberOfEstablishedBigLedgerPeers",
                    "DeadlineTargetNumberOfActiveBigLedgerPeers",
                    "SyncTargetNumberOfRootPeers",
                    "SyncTargetNumberOfKnownPeers",
                    "SyncTargetNumberOfEstablishedPeers",
                    "SyncTargetNumberOfActivePeers",
                    "SyncTargetNumberOfKnownBigLedgerPeers",
                    "SyncTargetNumberOfEstablishedBigLedgerPeers",
                    "SyncTargetNumberOfActiveBigLedgerPeers",
                )

            private val LEGACY_PEER_TARGET_MAP =
                mapOf(
                    "TargetNumberOfRootPeers" to "DeadlineTargetNumberOfRootPeers",
                    "TargetNumberOfKnownPeers" to "DeadlineTargetNumberOfKnownPeers",
                    "TargetNumberOfEstablishedPeers" to "DeadlineTargetNumberOfEstablishedPeers",
                    "TargetNumberOfActivePeers" to "DeadlineTargetNumberOfActivePeers",
                    "TargetNumberOfKnownBigLedgerPeers" to "DeadlineTargetNumberOfKnownBigLedgerPeers",
                    "TargetNumberOfEstablishedBigLedgerPeers" to "DeadlineTargetNumberOfEstablishedBigLedgerPeers",
                    "TargetNumberOfActiveBigLedgerPeers" to "DeadlineTargetNumberOfActiveBigLedgerPeers",
                )

            private val LEGACY_DEFAULT_PEER_TARGETS =
                mapOf(
                    "TargetNumberOfRootPeers" to setOf(60, 100),
                    "TargetNumberOfKnownPeers" to setOf(100, 150),
                    "TargetNumberOfEstablishedPeers" to setOf(50),
                    "TargetNumberOfActivePeers" to setOf(20),
                )

            private val V5_LEDGERDB_KEYS = setOf("Backend", "QueryBatchSize", "Snapshots")

            private val V5_SECTION_KEYS: Map<String, Set<String>> =
                mapOf(
                    "Consensus" to setOf("ConsensusMode", "LowLevelGenesisOptions", "PreparedForging"),
                    "Leios" to setOf("AnnouncementAgeLimits"),
                    "LocalConnections" to LEGACY_DIRECT_LOCAL_CONNECTIONS_KEYS,
                    "Mempool" to (LEGACY_DIRECT_MEMPOOL_KEYS + "CapacityBytesOverride"),
                    "Network" to
                        (
                            LEGACY_DIRECT_NETWORK_KEYS +
                                setOf("AcceptedConnectionsLimit", "DiffusionMode", "MaxConcurrencyDeadline", "PeerSharing", "TxSubmissionLogic")
                        ),
                    "Peras" to setOf("PerasEnabled"),
                    "Storage" to setOf("DatabasePath", "LedgerDB"),
                )

            private val KNOWN_LEGACY_TRACE_DEFAULT_SEVERITIES: Map<String, Set<String>> =
                mapOf(
                    "Version.NodeVersion" to setOf("Info", "Notice"),
                    "ChainDB.LedgerEvent.Replay" to setOf("Info", "Notice"),
                    "ChainDB.ImmDbEvent" to setOf("Info", "Notice", "Silence"),
                    "ChainDB.ImmDbEvent.ChunkValidation.ValidatedChunk" to setOf("Info", "Notice", "Silence"),
                    "ChainDB.AddBlockEvent.SwitchedToAFork" to setOf("Info", "Notice"),
                    "Net.PeerSelection.Actions.ConnectionError" to setOf("Info", "Notice", "Silence"),
                    "Net.AcceptPolicy.ConnectionRateLimiting" to setOf("Info", "Notice", "Silence"),
                    "Net.AcceptPolicy.ConnectionLimitResume" to setOf("Info", "Notice", "Silence"),
                    "Forge.Loop.NodeNotLeader" to setOf("Info", "Notice", "Silence"),
                    "Forge.Loop.StartLeadershipCheck" to setOf("Info", "Notice", "Silence"),
                )
        }
    }
