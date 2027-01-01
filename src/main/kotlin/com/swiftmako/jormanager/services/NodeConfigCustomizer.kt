package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.model.CardanoNodeConfig
import org.springframework.stereotype.Service
import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

data class NodeConfigCustomizationOptions(
    val nodeType: String,
    val prometheusListen: String,
    val promPort: Int,
    val prometheusSuffix: String = "suffix",
    val enableForwarder: Boolean = nodeType in setOf("core", "relay"),
    val extraRootBackends: List<String> = emptyList(),
    val rootDetail: String? = null,
    val consensusMode: String? = null,
    val peerSharing: Boolean = nodeType == "relay",
    val maxConcurrencyDeadline: Int = if (nodeType == "relay") 4 else 2,
    val snapshotInterval: Long = NodeConfigCustomizer.DEFAULT_SNAPSHOT_INTERVAL,
    val numOfDiskSnapshots: Int = NodeConfigCustomizer.DEFAULT_NUM_OF_DISK_SNAPSHOTS,
    val peerTargetOverrides: Map<String, Int> = emptyMap(),
    val traceOptionOverrides: Map<String, JsonNode> = emptyMap(),
    val forwarderQueueSize: Int = NodeConfigCustomizer.DEFAULT_FORWARDER_QUEUE_SIZE,
    val forwarderMaxReconnectDelay: Int = NodeConfigCustomizer.DEFAULT_FORWARDER_MAX_RECONNECT_DELAY,
)

/**
 * Single source of truth for customizing upstream cardano-config schema-envelope config.json
 * templates for both new node creation and existing node upgrades.
 */
@Service
class NodeConfigCustomizer {
    private val prettyMapper: JsonMapper =
        JsonMapper
            .builder()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .build()

    fun renderManagedConfig(
        templateContent: String,
        options: NodeConfigCustomizationOptions,
    ): String {
        val root =
            (prettyMapper.readTree(templateContent) as? ObjectNode)?.deepCopy()
                ?: throw IllegalArgumentException("Invalid JSON object in config.json")
        customize(root, options)
        return prettyMapper.writeValueAsString(root) + "\n"
    }

    fun customize(
        root: ObjectNode,
        options: NodeConfigCustomizationOptions,
    ) {
        val parsed = CardanoNodeConfig.parse(root)
        require(parsed.isSchemaEnvelope) {
            "Schema-based config.json with Configuration envelope is required"
        }

        val configuration = (root.get("Configuration") as? ObjectNode) ?: root.putObject("Configuration")

        customizeProtocol(configuration)
        customizeConsensus(configuration, options)
        customizeStorage(configuration, options)
        customizeNetwork(configuration, options)
        customizeHermodTracing(configuration, options)
    }

    private fun customizeProtocol(configuration: ObjectNode) {
        val protocol = (configuration.get("Protocol") as? ObjectNode) ?: configuration.putObject("Protocol")
        protocol.put("ByronGenesisFile", "byron-genesis.json")
        protocol.put("ShelleyGenesisFile", "shelley-genesis.json")
        protocol.put("AlonzoGenesisFile", "alonzo-genesis.json")
        protocol.put("ConwayGenesisFile", "conway-genesis.json")

        if (protocol.hasNonNull("DijkstraGenesisFile")) {
            protocol.put("DijkstraGenesisFile", "dijkstra-genesis.json")
        } else {
            val testing = configuration.get("Testing") as? ObjectNode
            if (testing != null && testing.hasNonNull("DijkstraGenesisFile")) {
                testing.put("DijkstraGenesisFile", "dijkstra-genesis.json")
            }
        }

        protocol.get("CheckpointsFile")?.takeIf { it.isString && it.asString().isNotBlank() }?.let {
            protocol.put("CheckpointsFile", "checkpoints.json")
        }
    }

    private fun customizeConsensus(
        configuration: ObjectNode,
        options: NodeConfigCustomizationOptions,
    ) {
        val requested = options.consensusMode?.trim()?.takeIf { it.isNotEmpty() } ?: return
        require(requested in VALID_CONSENSUS_MODES) {
            "Invalid ConsensusMode '$requested'. Expected PraosMode or GenesisMode."
        }
        val consensus = (configuration.get("Consensus") as? ObjectNode) ?: configuration.putObject("Consensus")
        consensus.put("ConsensusMode", requested)
    }

    private fun customizeStorage(
        configuration: ObjectNode,
        options: NodeConfigCustomizationOptions,
    ) {
        val storage = (configuration.get("Storage") as? ObjectNode) ?: configuration.putObject("Storage")
        val ledgerDb = (storage.get("LedgerDB") as? ObjectNode) ?: storage.putObject("LedgerDB")
        if (!ledgerDb.has("Backend")) {
            ledgerDb.put("Backend", "V2InMemory")
        }
        if (!ledgerDb.has("QueryBatchSize")) {
            ledgerDb.put("QueryBatchSize", 100000)
        }
        val existingSnapshots = ledgerDb.get("Snapshots")
        if (existingSnapshots == null || existingSnapshots.isObject) {
            val snapshots = (existingSnapshots as? ObjectNode) ?: ledgerDb.putObject("Snapshots")
            snapshots.put("Interval", options.snapshotInterval)
            snapshots.put("NumOfDiskSnapshots", options.numOfDiskSnapshots)
        }
    }

    private fun customizeNetwork(
        configuration: ObjectNode,
        options: NodeConfigCustomizationOptions,
    ) {
        val network = (configuration.get("Network") as? ObjectNode) ?: configuration.putObject("Network")
        network.put("PeerSharing", options.peerSharing)
        network.put("MaxConcurrencyDeadline", options.maxConcurrencyDeadline)

        options.peerTargetOverrides.forEach { (key, value) ->
            require(key in PEER_TARGET_KEYS) { "Unsupported peer target key: $key" }
            require(value >= 0) { "$key must be >= 0" }
            network.put(key, value)
        }
    }

    private fun customizeHermodTracing(
        configuration: ObjectNode,
        options: NodeConfigCustomizationOptions,
    ) {
        val tracing =
            (configuration.get("HermodTracing") as? ObjectNode)
                ?: configuration.putObject("HermodTracing")

        val traceOptions =
            (tracing.get("TraceOptions") as? ObjectNode)
                ?: tracing.putObject("TraceOptions")

        val rootTraceOptions =
            (traceOptions.get("") as? ObjectNode)
                ?: traceOptions.putObject("")
        if (options.rootDetail != null) {
            rootTraceOptions.put("detail", options.rootDetail)
        } else {
            rootTraceOptions.remove("detail")
        }
        if (!rootTraceOptions.has("severity")) {
            rootTraceOptions.put("severity", DEFAULT_ROOT_TRACE_SEVERITY)
        }

        val promSuffixToken = if (options.prometheusSuffix == "nosuffix") "nosuffix" else "suffix"
        val backendsList =
            buildList {
                add(STDOUT_MACHINE_FORMAT_BACKEND)
                if (options.enableForwarder) {
                    add(FORWARDER_BACKEND)
                }
                add("PrometheusSimple $promSuffixToken ${options.prometheusListen} ${options.promPort}")
                options.extraRootBackends
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .forEach { extra ->
                        if (extra !in this) {
                            add(extra)
                        }
                    }
            }
        val backends = prettyMapper.createArrayNode().apply { backendsList.forEach { add(it) } }
        rootTraceOptions.set("backends", backends)

        DEFAULT_QUIET_TRACE_OPTIONS.forEach { (namespace, severity) ->
            traceOptions.putObject(namespace).put("severity", severity)
        }

        if (isDijkstraConfig(configuration) && options.nodeType == "core") {
            DEFAULT_DIJKSTRA_CORE_TRACE_OPTIONS.forEach { (namespace, severity) ->
                traceOptions.putObject(namespace).put("severity", severity)
            }
        }

        options.traceOptionOverrides.forEach { (namespace, value) ->
            if (namespace.isNotEmpty() && value.isObject) {
                traceOptions.set(namespace, value.deepCopy())
            }
        }

        if (options.enableForwarder) {
            val forwarder =
                prettyMapper.createObjectNode().apply {
                    put("maxReconnectDelay", options.forwarderMaxReconnectDelay)
                    put("queueSize", options.forwarderQueueSize)
                }
            tracing.set("TraceOptionForwarder", forwarder)
        } else {
            tracing.remove("TraceOptionForwarder")
        }

        if (!tracing.has("TraceOptionMetricsPrefix")) {
            tracing.put("TraceOptionMetricsPrefix", DEFAULT_METRICS_PREFIX)
        }
        if (!tracing.has("TraceOptionResourceFrequency")) {
            tracing.put("TraceOptionResourceFrequency", DEFAULT_RESOURCE_FREQUENCY)
        }
    }

    internal fun isDijkstraConfig(rootOrConfiguration: ObjectNode): Boolean {
        val configuration = (rootOrConfiguration.get("Configuration") as? ObjectNode) ?: rootOrConfiguration
        val protocol = configuration.get("Protocol") as? ObjectNode
        val testing = configuration.get("Testing") as? ObjectNode
        return protocol?.hasNonNull("DijkstraGenesisFile") == true ||
            testing?.hasNonNull("DijkstraGenesisFile") == true
    }

    companion object {
        const val DEFAULT_SNAPSHOT_INTERVAL = 4320L
        const val DEFAULT_NUM_OF_DISK_SNAPSHOTS = 2
        const val DEFAULT_FORWARDER_QUEUE_SIZE = 128
        const val DEFAULT_FORWARDER_MAX_RECONNECT_DELAY = 30
        const val DEFAULT_ROOT_TRACE_SEVERITY = "Notice"
        const val STDOUT_MACHINE_FORMAT_BACKEND = "Stdout MachineFormat"
        const val FORWARDER_BACKEND = "Forwarder"
        const val DEFAULT_METRICS_PREFIX = "cardano.node.metrics."
        const val DEFAULT_RESOURCE_FREQUENCY = 1000

        val VALID_CONSENSUS_MODES: Set<String> = setOf("PraosMode", "GenesisMode")

        val PEER_TARGET_KEYS: Set<String> =
            setOf(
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

        val DEFAULT_QUIET_TRACE_OPTIONS: Map<String, String> =
            linkedMapOf(
                "Forge.Loop" to "Silence",
                "Forge.Loop.ForgedBlock" to "Info",
                "Forge.Loop.AdoptedBlock" to "Info",
                "ChainDB.AddBlockEvent.AddedToCurrentChain" to "Silence",
                "Net.ConnectionManager.Remote" to "Silence",
                "Net.PeerSelection" to "Silence",
                "Net.InboundGovernor.Remote" to "Silence",
                "Net.InboundGovernor.Remote.InboundGovernorCounters" to "Silence",
                "ChainSync.Client.DownloadedHeader" to "Silence",
                "BlockFetch.Client.SendFetchRequest" to "Silence",
                "BlockFetch.Client.CompletedBlockFetch" to "Silence",
                "Resources" to "Silence",
                "Mempool.AddedTx" to "Silence",
                "Mempool.RemoveTxs" to "Silence",
            )

        val DEFAULT_DIJKSTRA_CORE_TRACE_OPTIONS: Map<String, String> =
            linkedMapOf(
                "Forge.Loop.ForgedEndorserBlock" to "Info",
                "Forge.Loop.Certifying" to "Info",
                "Leios.Voting.Voted" to "Info",
                "Leios.Voting.NotVoted" to "Info",
                "Leios.VoteState.Certified" to "Info",
                "Leios.VoteState.QuorumMissed" to "Info",
            )
    }
}
