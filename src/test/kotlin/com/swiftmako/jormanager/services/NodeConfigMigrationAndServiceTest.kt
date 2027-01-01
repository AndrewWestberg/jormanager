package com.swiftmako.jormanager.services

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.model.CardanoNodeConfig
import com.swiftmako.jormanager.model.CardanoNodeConfigFormat
import com.swiftmako.jormanager.model.CardanoVersionComparator
import com.swiftmako.jormanager.model.NodeConfigApplyRequest
import com.swiftmako.jormanager.model.NodeConfigInspectRequest
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.utils.Blake2b
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Optional
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.json.JsonMapper

class NodeConfigMigrationAndServiceTest {
    private val mapper = JsonMapper.builder().build()
    private val byronHash = "5f20df933584822601f9e3f8c024eb5eb252fe8cefb24d1317dc3d432e940ebb"
    private val shelleyHash = "1a3be38bcbb7911969283716ad7aa550250226b76a61fc51cc9a9a35d9276d81"
    private val alonzoHash = "7e94a15f55d1e82d10f09203fa1d40f8eede58fd8066542cf6566008068ed874"
    private val conwayHash = "15a199f895e461ec0ffc6dd4e4028af28a492ab4e806d39cb674c88f7643ef62"
    private val dijkstraContent = """{"maxRefScriptSizePerBlock":1048576}"""
    private val dijkstraHash = Blake2b.hash256(dijkstraContent.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    private val checkpointsContent = """{"checkpoints":[]}"""
    private val checkpointsHash = Blake2b.hash256(checkpointsContent.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private val upstreamMainnetV5 =
        """{
            "${'$'}schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
            "Version": 5,
            "MinNodeVersion": "12.0.0",
            "Configuration": {
                "Consensus": { "ConsensusMode": "GenesisMode" },
                "HermodTracing": {
                    "TraceOptionForwarder": { "maxReconnectDelay": 30, "queueSize": 128 },
                    "TraceOptionMetricsPrefix": "cardano.node.metrics.",
                    "TraceOptionResourceFrequency": 1000,
                    "TraceOptions": {
                        "": {
                            "backends": ["EKGBackend", "Forwarder", "PrometheusSimple suffix 127.0.0.1 12798", "Stdout HumanFormatColoured"],
                            "detail": "DNormal",
                            "severity": "Notice"
                        }
                    }
                },
                "Protocol": {
                    "AlonzoGenesisFile": "alonzo-genesis.json",
                    "AlonzoGenesisHash": "$alonzoHash",
                    "ByronGenesisFile": "byron-genesis.json",
                    "ByronGenesisHash": "$byronHash",
                    "CheckpointsFile": "checkpoints.json",
                    "CheckpointsFileHash": "$checkpointsHash",
                    "ConwayGenesisFile": "conway-genesis.json",
                    "ConwayGenesisHash": "$conwayHash",
                    "DijkstraGenesisFile": "dijkstra-genesis.json",
                    "DijkstraGenesisHash": "$dijkstraHash",
                    "RequiresNetworkMagic": "RequiresNoMagic",
                    "ShelleyGenesisFile": "shelley-genesis.json",
                    "ShelleyGenesisHash": "$shelleyHash"
                },
                "Storage": {
                    "LedgerDB": {
                        "Backend": "V2InMemory",
                        "QueryBatchSize": 100000,
                        "Snapshots": { "Interval": 86400, "MaxDelay": 3600, "MinDelay": 300, "NumOfDiskSnapshots": 2, "Offset": 0 }
                    }
                }
            }
        }"""

    private val legacyMainnetConfig =
        """{
            "ByronGenesisFile": "byron-genesis.json",
            "ByronGenesisHash": "$byronHash",
            "ShelleyGenesisFile": "shelley-genesis.json",
            "ShelleyGenesisHash": "$shelleyHash",
            "AlonzoGenesisFile": "alonzo-genesis.json",
            "AlonzoGenesisHash": "$alonzoHash",
            "ConwayGenesisFile": "conway-genesis.json",
            "ConwayGenesisHash": "$conwayHash",
            "CheckpointsFile": "checkpoints.json",
            "CheckpointsFileHash": "$checkpointsHash",
            "ConsensusMode": "PraosMode",
            "LastKnownBlockVersion-Alt": 0,
            "LastKnownBlockVersion-Major": 3,
            "LastKnownBlockVersion-Minor": 0,
            "MaxConcurrencyDeadline": 2,
            "MinNodeVersion": "10.7.0",
            "LedgerDB": { "Backend": "V2InMemory", "NumOfDiskSnapshots": 2, "SnapshotInterval": 4320, "QueryBatchSize": 100000 },
            "PeerSharing": false,
            "Protocol": "Cardano",
            "RequiresNetworkMagic": "RequiresNoMagic",
            "TargetNumberOfActivePeers": 20,
            "TargetNumberOfEstablishedPeers": 50,
            "TargetNumberOfKnownPeers": 150,
            "TargetNumberOfRootPeers": 60,
            "TurnOnLogging": true,
            "UseTraceDispatcher": true,
            "TraceOptionNodeName": "bp1-legacy",
            "MaxConcurrencyBulkSync": null,
            "AcceptedConnectionsLimit": { "acceptedConnectionsHardLimit": 512, "acceptedConnectionsSoftLimit": 384, "acceptedConnectionsDelay": 5 },
            "DiffusionMode": "InitiatorOnlyDiffusionMode",
            "MempoolTimeoutSoft": 1.0,
            "MempoolTimeoutHard": 1.5,
            "MempoolTimeoutCapacity": 5.0,
            "MempoolCapacityBytesOverride": 175560,
            "RpcSocketPath": "db/rpc.sock",
            "CustomExperimentalFlag": 99,
            "TraceOptionForwarder": { "connQueueSize": 64, "disconnQueueSize": 256, "maxReconnectDelay": 45 },
            "TraceOptions": {
                "": {
                    "backends": ["Stdout MachineFormat", "Forwarder", "PrometheusSimple suffix 10.0.0.2 12801"],
                    "severity": "Notice"
                },
                "MyCustomNamespace": { "severity": "Debug" }
            }
        }"""

    private val testHost =
        Host(
            id = 1L,
            type = "remote",
            cardanoCliPath = "/usr/local/bin/cardano-cli",
            cardanoNodePath = "/usr/local/bin/cardano-node",
            hostname = "core1.pool.io",
            sshUser = "cardano",
            nodeHomePath = "/opt/cardano",
            cardanoNodeVersion = "12.0.1",
        )

    private val testCoreNode =
        Node(
            id = 10L,
            hostId = 1L,
            color = "#10b981",
            type = "core",
            processorThreads = 4,
            name = "bp1",
            listen = "0.0.0.0",
            port = 3001,
            promPort = 12801,
            tracingHost = "127.0.0.1",
            tracingPort = 12802,
            isDefault = false,
            genesisByronFileId = 1L,
            genesisShelleyFileId = 2L,
            genesisAlonzoFileId = 3L,
            genesisConwayFileId = 4L,
            configFileId = 5L,
        )

    @Test
    fun `CardanoVersionComparator compares semantic versions and pre-releases accurately`() {
        assertThat(CardanoVersionComparator.isAtLeast("cardano-node 12.0.1 - linux-x86_64", "12.0.1")).isTrue()
        assertThat(CardanoVersionComparator.isAtLeast("12.1.0", "12.0.1")).isTrue()
        assertThat(CardanoVersionComparator.isAtLeast("12.0.0", "12.0.1")).isFalse()
        assertThat(CardanoVersionComparator.isAtLeast("12.0.1-rc1", "12.0.1")).isFalse()
        assertThat(CardanoVersionComparator.isAtLeast("10.7.0", "12.0.1")).isFalse()
        assertThat(CardanoVersionComparator.isAtLeast(null, "12.0.1")).isFalse()
    }

    @Test
    fun `NodeConfigMigrationService migrates legacy flat config to v5 preserves customizations drops obsolete keys and flags unmapped keys`() {
        val service = NodeConfigMigrationService()
        val currentTree = mapper.readTree(legacyMainnetConfig) as tools.jackson.databind.node.ObjectNode
        val currentParsed = CardanoNodeConfig.parse(currentTree)
        assertThat(currentParsed.format).isEqualTo(CardanoNodeConfigFormat.LEGACY_FLAT)

        val catalogFiles =
            listOf(
                File(id = 100L, name = "mainnet-config.json", content = upstreamMainnetV5),
                File(id = 101L, name = "mainnet-dijkstra-genesis.json", content = dijkstraContent),
                File(id = 102L, name = "mainnet-checkpoints.json", content = checkpointsContent),
            )
        val match = requireNotNull(service.detectUpstreamMatch(currentParsed, catalogFiles))
        assertThat(match.networkName).isEqualTo("mainnet")

        val plan =
            service.planMigration(
                node = testCoreNode,
                currentTree = currentTree,
                upstreamMatch = match,
                companionFiles = emptyList(),
            )

        val proposed = mapper.readTree(plan.proposedJson)
        val cfg = proposed.path("Configuration")
        assertThat(proposed.path("Version").asInt()).isEqualTo(5)
        assertThat(proposed.path("MinNodeVersion").asString()).isEqualTo("12.0.0")
        assertThat(cfg.path("Consensus").path("ConsensusMode").asString()).isEqualTo("PraosMode")
        assertThat(cfg.path("Network").path("PeerSharing").asBoolean()).isFalse()
        assertThat(cfg.path("Network").path("MaxConcurrencyDeadline").asInt()).isEqualTo(2)
        // Legacy default peer targets (60/150/50/20) omitted so cardano-node defaults apply
        assertThat(cfg.path("Network").has("DeadlineTargetNumberOfActivePeers")).isFalse()
        // Uniform Blue Cheese snapshot interval 4320 / 2 preserved
        assertThat(
            cfg
                .path("Storage")
                .path("LedgerDB")
                .path("Snapshots")
                .path("Interval")
                .asLong()
        ).isEqualTo(4320L)
        assertThat(
            cfg
                .path("Storage")
                .path("LedgerDB")
                .path("Snapshots")
                .path("NumOfDiskSnapshots")
                .asInt()
        ).isEqualTo(2)
        // 2-key TraceOptionForwarder migrated using max(64, 256) -> 256 and maxReconnectDelay 45
        assertThat(
            cfg
                .path("HermodTracing")
                .path("TraceOptionForwarder")
                .path("queueSize")
                .asInt()
        ).isEqualTo(256)
        assertThat(
            cfg
                .path("HermodTracing")
                .path("TraceOptionForwarder")
                .path("maxReconnectDelay")
                .asInt()
        ).isEqualTo(45)
        assertThat(cfg.path("HermodTracing").path("TraceOptionForwarder").has("connQueueSize")).isFalse()
        // Prometheus endpoint & custom trace namespace preserved
        assertThat(
            cfg
                .path("HermodTracing")
                .path("TraceOptions")
                .path("")
                .path("backends")
                .toString()
        ).contains("PrometheusSimple suffix 10.0.0.2 12801")
        assertThat(
            cfg
                .path("HermodTracing")
                .path("TraceOptions")
                .path("MyCustomNamespace")
                .path("severity")
                .asString()
        ).isEqualTo("Debug")
        // Dijkstra hash added from upstream
        assertThat(cfg.path("Protocol").path("DijkstraGenesisHash").asString()).isEqualTo(dijkstraHash)
        // Legacy RpcSocketPath automatically renamed to v5 LocalConnections.GrpcSocketPath
        assertThat(cfg.path("LocalConnections").path("GrpcSocketPath").asString()).isEqualTo("db/rpc.sock")
        assertThat(cfg.path("LocalConnections").path("EnableGrpc").asBoolean()).isTrue()
        // Legacy AcceptedConnectionsLimit, DiffusionMode, and Mempool (order-independent) translated cleanly to v5
        assertThat(
            cfg
                .path("Network")
                .path("AcceptedConnectionsLimit")
                .path("HardLimit")
                .asInt()
        ).isEqualTo(512)
        assertThat(
            cfg
                .path("Network")
                .path("AcceptedConnectionsLimit")
                .path("SoftLimit")
                .asInt()
        ).isEqualTo(384)
        assertThat(
            cfg
                .path("Network")
                .path("AcceptedConnectionsLimit")
                .path("Delay")
                .asInt()
        ).isEqualTo(5)
        assertThat(cfg.path("Network").path("DiffusionMode").asString()).isEqualTo("InitiatorOnly")
        assertThat(cfg.path("Mempool").path("MempoolTimeoutSoft").asDouble()).isEqualTo(1.0)
        assertThat(cfg.path("Mempool").path("CapacityBytesOverride").asLong()).isEqualTo(175560L)
        // TraceOptionNodeName migrated into HermodTracing; explicit null dropped cleanly
        assertThat(cfg.path("HermodTracing").path("TraceOptionNodeName").asString()).isEqualTo("bp1-legacy")
        assertThat(cfg.path("Network").has("MaxConcurrencyBulkSync")).isFalse()
        // Obsolete keys listed & dropped; unknown key flagged as blocking unresolved item
        assertThat(plan.droppedObsoleteKeys.map { it.sourcePath }).containsAtLeast("/Protocol", "/UseTraceDispatcher", "/LastKnownBlockVersion-Major")
        assertThat(plan.unresolvedItems.map { it.sourcePath }).containsExactly("/CustomExperimentalFlag")
    }

    @Test
    fun `NodeConfigService inspects detects hash mismatch replacement backs up deploys companion atomically and sets configPendingRestart`() {
        val remoteFiles =
            mutableMapOf(
                "/opt/cardano/bp1/config.json" to legacyMainnetConfig,
                "/opt/cardano/bp1/checkpoints.json" to checkpointsContent,
                // Simulate older preprod-borrowed dijkstra-genesis.json with different content/hash
                "/opt/cardano/bp1/dijkstra-genesis.json" to """{"oldBorrowed":true}""",
            )
        val connection = mockk<HostConnection>()
        every { connection.commandFileExists(any()) } answers { remoteFiles.containsKey(firstArg()) }
        every { connection.commandReadFile(any()) } answers { remoteFiles.getValue(firstArg()) }
        every { connection.commandWriteFile(any(), any()) } answers {
            remoteFiles[firstArg()] = secondArg()
            ""
        }
        every { connection.command(any<String>()) } answers {
            if (firstArg<String>().contains("--version")) "cardano-node 12.0.1 - linux-x86_64" else ""
        }
        every { connection.commandArgs(any()) } answers {
            val args = firstArg<List<String>>()
            if (args.size == 2 && args[1] == "--version") {
                "cardano-node 12.0.1 - linux-x86_64"
            } else if (args.firstOrNull() == "mv" && args.size == 4) {
                remoteFiles[args[3]] = remoteFiles.remove(args[2])!!
                ""
            } else {
                ""
            }
        }

        val catalogFiles =
            listOf(
                File(id = 100L, name = "mainnet-config.json", content = upstreamMainnetV5),
                File(id = 101L, name = "mainnet-dijkstra-genesis.json", content = dijkstraContent),
                File(id = 102L, name = "mainnet-checkpoints.json", content = checkpointsContent),
            )
        val nodeRepo = mockk<NodeRepository>()
        every { nodeRepo.findById(10L) } returns Optional.of(testCoreNode)
        every { nodeRepo.findByParentId(10L) } returns emptyList()
        val savedNodeSlot = slot<Node>()
        every { nodeRepo.save(capture(savedNodeSlot)) } answers { firstArg() }

        val hostRepo = mockk<HostRepository>()
        every { hostRepo.findById(1L) } returns Optional.of(testHost)

        val fileRepo = mockk<FileRepository>()
        every { fileRepo.findAll() } returns catalogFiles
        every { fileRepo.findById(101L) } returns Optional.of(catalogFiles[1])
        every { fileRepo.findById(102L) } returns Optional.of(catalogFiles[2])
        every { fileRepo.save(any<File>()) } answers { firstArg<File>().copy(id = 555L) }

        val walletUtils = mockk<WalletUtils>()
        every { walletUtils.isValidSpendingPassword("good-pass") } returns true
        every { walletUtils.isValidSpendingPassword("bad-pass") } returns false

        val schemaValidator = mockk<CardanoConfigSchemaValidator>()
        every { schemaValidator.validate(any<tools.jackson.databind.JsonNode>(), any()) } returns
            SchemaValidationResult(
                valid = true,
                schemaUrl = "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
            )
        every { schemaValidator.getSchemaJson(any(), any()) } returns """{"type":"object","properties":{"Configuration":{"type":"object","properties":{}}}}"""

        val pendingIds = ConcurrentHashMap.newKeySet<Long>()
        val service =
            NodeConfigService(
                nodeRepository = nodeRepo,
                hostRepository = hostRepo,
                fileRepository = fileRepo,
                walletUtils = walletUtils,
                nodeConfigurationFiles = NodeConfigurationFiles(fileRepo),
                schemaValidator = schemaValidator,
                migrationService = NodeConfigMigrationService(),
                environmentMonitor = null,
                configPendingRestartNodeIds = pendingIds,
            ).apply {
                clock = Clock.fixed(Instant.parse("2026-12-31T22:00:00Z"), ZoneOffset.UTC)
                connectionFactory = { _, _ -> connection }
            }

        // 1. Inspect detects upgrade available + WILL_REPLACE for changed dijkstra-genesis.json
        val inspected = service.inspect(NodeConfigInspectRequest(UUID.randomUUID().toString(), 10L))
        assertThat(inspected.upgradeAvailable).isTrue()
        assertThat(inspected.detectedNetwork).isEqualTo("mainnet")
        assertThat(inspected.schemaJson).isNull()
        val plan = requireNotNull(inspected.migrationPlan)
        assertThat(plan.targetSchemaJson).contains("\"Configuration\"")
        val dijkstraPlan = plan.companionFiles.single { it.filename == "dijkstra-genesis.json" }
        assertThat(dijkstraPlan.status).isEqualTo("WILL_REPLACE")
        val checkpointsPlan = plan.companionFiles.single { it.filename == "checkpoints.json" }
        assertThat(checkpointsPlan.status).isEqualTo("ALREADY_PRESENT_MATCHING")

        // 2. Rejects invalid spending password
        assertThrows<IllegalArgumentException> {
            service.apply(
                NodeConfigApplyRequest(
                    requestId = UUID.randomUUID().toString(),
                    nodeId = 10L,
                    spendingPassword = "bad-pass",
                    expectedCurrentSha256 = inspected.sha256,
                    draftJson = plan.proposedJson,
                ),
            )
        }

        // 3. Valid apply backs up config + old dijkstra-genesis, deploys new files atomically, updates DB, sets Pending Restart
        val applied =
            service.apply(
                NodeConfigApplyRequest(
                    requestId = UUID.randomUUID().toString(),
                    nodeId = 10L,
                    spendingPassword = "good-pass",
                    expectedCurrentSha256 = inspected.sha256,
                    draftJson = plan.proposedJson,
                    deployCompanionFiles = true,
                    targetCatalogFileId = 100L,
                ),
            )
        assertThat(applied.backupPath).isEqualTo("/opt/cardano/bp1/config.json.bak.20261231-220000-000")
        assertThat(applied.deployedCompanionFiles).containsExactly("dijkstra-genesis.json")
        assertThat(applied.configPendingRestart).isTrue()
        assertThat(pendingIds).contains(10L)
        assertThat(remoteFiles["/opt/cardano/bp1/config.json.bak.20261231-220000-000"]).isEqualTo(legacyMainnetConfig)
        assertThat(remoteFiles["/opt/cardano/bp1/dijkstra-genesis.json.bak.20261231-220000-000"]).isEqualTo("""{"oldBorrowed":true}""")
        assertThat(remoteFiles["/opt/cardano/bp1/dijkstra-genesis.json"]).isEqualTo(dijkstraContent)
        assertThat(savedNodeSlot.captured.configFileId).isEqualTo(555L)
        assertThat(savedNodeSlot.captured.genesisDijkstraFileId).isEqualTo(101L)
        verify(exactly = 1) { nodeRepo.save(any()) }
    }

    @Test
    fun `NodeConfigMigrationService preserves StartAsNonProducingNode on v2 to v5 schema upgrade`() {
        val v2StandbyCore =
            """{
                "${'$'}schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v2/schemas/config.schema.json",
                "Version": 2,
                "MinNodeVersion": "11.2.0",
                "Configuration": {
                    "Consensus": { "ConsensusMode": "PraosMode" },
                    "Protocol": {
                        "AlonzoGenesisFile": "alonzo-genesis.json",
                        "AlonzoGenesisHash": "$alonzoHash",
                        "ByronGenesisFile": "byron-genesis.json",
                        "ByronGenesisHash": "$byronHash",
                        "CheckpointsFile": "checkpoints.json",
                        "CheckpointsFileHash": "$checkpointsHash",
                        "ConwayGenesisFile": "conway-genesis.json",
                        "ConwayGenesisHash": "$conwayHash",
                        "RequiresNetworkMagic": "RequiresNoMagic",
                        "ShelleyGenesisFile": "shelley-genesis.json",
                        "ShelleyGenesisHash": "$shelleyHash",
                        "StartAsNonProducingNode": true
                    },
                    "HermodTracing": {
                        "TraceOptionNodeName": "standby-bp1",
                        "TraceOptions": {
                            "": { "backends": ["Stdout MachineFormat", "Forwarder", "PrometheusSimple suffix 127.0.0.1 12801"], "severity": "Notice" }
                        }
                    }
                }
            }"""
        val service = NodeConfigMigrationService()
        val currentTree = mapper.readTree(v2StandbyCore) as tools.jackson.databind.node.ObjectNode
        val catalogFiles = listOf(File(id = 100L, name = "mainnet-config.json", content = upstreamMainnetV5))
        val match = requireNotNull(service.detectUpstreamMatch(CardanoNodeConfig.parse(currentTree), catalogFiles))
        val plan = service.planMigration(testCoreNode, currentTree, match, emptyList())
        val proposed = mapper.readTree(plan.proposedJson)

        assertThat(
            proposed
                .path("Configuration")
                .path("Protocol")
                .path("StartAsNonProducingNode")
                .asBoolean()
        ).isTrue()
        assertThat(
            proposed
                .path("Configuration")
                .path("HermodTracing")
                .path("TraceOptionNodeName")
                .asString(),
        ).isEqualTo("standby-bp1")
    }

    @Test
    fun `safeRelativeAssetFilename normalizes leading dot-slash and rejects dot or traversal segments`() {
        assertThat(NodeConfigurationFiles.safeRelativeAssetFilename("./dijkstra-genesis.json")).isEqualTo("dijkstra-genesis.json")
        assertThat(NodeConfigurationFiles.safeRelativeAssetFilename("sub/dijkstra-genesis.json")).isEqualTo("sub/dijkstra-genesis.json")
        assertThat(NodeConfigurationFiles.safeRelativeAssetFilename("/etc/passwd")).isNull()
        assertThat(NodeConfigurationFiles.safeRelativeAssetFilename("../dijkstra-genesis.json")).isNull()
        assertThat(NodeConfigurationFiles.safeRelativeAssetFilename("sub/./dijkstra-genesis.json")).isNull()
        assertThat(NodeConfigurationFiles.safeRelativeAssetFilename("sub//dijkstra-genesis.json")).isNull()
        assertThat(NodeConfigurationFiles.safeOperatorPath("/etc/cardano/tracing.json")).isEqualTo("/etc/cardano/tracing.json")
        assertThat(NodeConfigurationFiles.safeOperatorPath("/etc/../passwd")).isNull()
    }

    @Test
    fun `NodeConfigService validate rejects missing Protocol, cross-network hashes, and unsafe genesis paths while allowing absolute HermodTracing`() {
        val nodeRepo = mockk<NodeRepository>()
        every { nodeRepo.findById(10L) } returns Optional.of(testCoreNode)
        val hostRepo = mockk<HostRepository>()
        every { hostRepo.findById(1L) } returns Optional.of(testHost)
        val fileRepo = mockk<FileRepository>()
        every { fileRepo.findById(5L) } returns Optional.of(File(id = 5L, name = "bp1-config.json", content = legacyMainnetConfig))

        val walletUtils = mockk<WalletUtils>()
        val schemaValidator = mockk<CardanoConfigSchemaValidator>()
        every { schemaValidator.validate(any<tools.jackson.databind.JsonNode>(), any()) } returns
            SchemaValidationResult(
                valid = true,
                schemaUrl = "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
            )
        every { schemaValidator.getSchemaJson(any(), any()) } returns """{"type":"object","properties":{"Configuration":{"type":"object","properties":{}}}}"""

        val service =
            NodeConfigService(
                nodeRepository = nodeRepo,
                hostRepository = hostRepo,
                fileRepository = fileRepo,
                walletUtils = walletUtils,
                nodeConfigurationFiles = NodeConfigurationFiles(fileRepo),
                schemaValidator = schemaValidator,
                migrationService = NodeConfigMigrationService(),
                environmentMonitor = null,
            )

        // 1. Missing Configuration.Protocol must fail validate()
        val missingProtocol =
            """{"${'$'}schema":"https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json","Version":5,"Configuration":{"Network":{"PeerSharing":false}}}"""
        val missingRes =
            service.validate(
                com.swiftmako.jormanager.model
                    .NodeConfigValidateRequest(requestId = "00000000-0000-0000-0000-000000000010", nodeId = 10L, draftJson = missingProtocol),
            )
        assertThat(missingRes.valid).isFalse()
        assertThat(missingRes.issues.map { it.path }).contains("/Configuration/Protocol")

        // 2. Cross-network ShelleyGenesisHash must fail validate()
        val crossNetwork =
            upstreamMainnetV5.replace(shelleyHash, "f".repeat(64))
        val crossRes =
            service.validate(
                com.swiftmako.jormanager.model
                    .NodeConfigValidateRequest(requestId = "00000000-0000-0000-0000-000000000011", nodeId = 10L, draftJson = crossNetwork),
            )
        assertThat(crossRes.valid).isFalse()
        assertThat(crossRes.issues.map { it.path }).contains("/Configuration/Protocol/ShelleyGenesisHash")

        // 3. Unsafe absolute ByronGenesisFile must fail validate()
        val unsafeGenesis =
            upstreamMainnetV5.replace("\"byron-genesis.json\"", "\"/etc/passwd\"")
        val unsafeRes =
            service.validate(
                com.swiftmako.jormanager.model
                    .NodeConfigValidateRequest(requestId = "00000000-0000-0000-0000-000000000012", nodeId = 10L, draftJson = unsafeGenesis),
            )
        assertThat(unsafeRes.valid).isFalse()
        assertThat(unsafeRes.issues.map { it.path }).contains("/Configuration/Protocol/ByronGenesisFile")

        // 4. Legitimate absolute HermodTracing path must pass validate()
        val absTracingTree = mapper.readTree(upstreamMainnetV5) as tools.jackson.databind.node.ObjectNode
        (absTracingTree.get("Configuration") as tools.jackson.databind.node.ObjectNode)
            .put("HermodTracing", "/etc/cardano/tracing.json")
        val absRes =
            service.validate(
                com.swiftmako.jormanager.model.NodeConfigValidateRequest(
                    requestId = "00000000-0000-0000-0000-000000000013",
                    nodeId = 10L,
                    draftJson = mapper.writeValueAsString(absTracingTree),
                ),
            )
        assertThat(absRes.valid).isTrue()
        assertThat(absRes.schemaJson).contains("\"Configuration\"")
    }

    @Test
    fun `NodeConfigService apply updates genesisDijkstraFileId when dijkstra-genesis is ALREADY_PRESENT_MATCHING`() {
        val remoteFiles =
            mutableMapOf(
                "/opt/cardano/bp1/config.json" to legacyMainnetConfig,
                "/opt/cardano/bp1/checkpoints.json" to checkpointsContent,
                "/opt/cardano/bp1/dijkstra-genesis.json" to dijkstraContent,
            )
        val connection = mockk<HostConnection>()
        every { connection.commandFileExists(any()) } answers { remoteFiles.containsKey(firstArg()) }
        every { connection.commandReadFile(any()) } answers { remoteFiles.getValue(firstArg()) }
        every { connection.commandWriteFile(any(), any()) } answers {
            remoteFiles[firstArg()] = secondArg()
            ""
        }
        every { connection.commandArgs(any()) } answers {
            val args = firstArg<List<String>>()
            if (args.firstOrNull() == "mv" && args.size == 4) {
                remoteFiles[args[3]] = remoteFiles.remove(args[2])!!
            }
            ""
        }

        val catalogFiles =
            listOf(
                File(id = 100L, name = "mainnet-config.json", content = upstreamMainnetV5),
                File(id = 101L, name = "mainnet-dijkstra-genesis.json", content = dijkstraContent),
                File(id = 102L, name = "mainnet-checkpoints.json", content = checkpointsContent),
            )
        val nodeRepo = mockk<NodeRepository>()
        every { nodeRepo.findById(10L) } returns Optional.of(testCoreNode.copy(genesisDijkstraFileId = null))
        every { nodeRepo.findByParentId(10L) } returns emptyList()
        val savedNodeSlot = slot<Node>()
        every { nodeRepo.save(capture(savedNodeSlot)) } answers { firstArg() }

        val hostRepo = mockk<HostRepository>()
        every { hostRepo.findById(1L) } returns Optional.of(testHost)

        val fileRepo = mockk<FileRepository>()
        every { fileRepo.findAll() } returns catalogFiles
        every { fileRepo.findById(101L) } returns Optional.of(catalogFiles[1])
        every { fileRepo.save(any<File>()) } answers { firstArg<File>().copy(id = 777L) }

        val walletUtils = mockk<WalletUtils>()
        every { walletUtils.isValidSpendingPassword("good-pass") } returns true

        val schemaValidator = mockk<CardanoConfigSchemaValidator>()
        every { schemaValidator.validate(any<tools.jackson.databind.JsonNode>(), any()) } returns
            SchemaValidationResult(valid = true, schemaUrl = "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json")
        every { schemaValidator.getSchemaJson(any(), any()) } returns """{"type":"object","properties":{"Configuration":{"type":"object","properties":{}}}}"""

        val service =
            NodeConfigService(
                nodeRepository = nodeRepo,
                hostRepository = hostRepo,
                fileRepository = fileRepo,
                walletUtils = walletUtils,
                nodeConfigurationFiles = NodeConfigurationFiles(fileRepo),
                schemaValidator = schemaValidator,
                migrationService = NodeConfigMigrationService(),
                environmentMonitor = null,
            ).apply {
                connectionFactory = { _, _ -> connection }
            }

        val inspect = service.inspect(NodeConfigInspectRequest(requestId = "00000000-0000-0000-0000-000000000020", nodeId = 10L))
        service.apply(
            NodeConfigApplyRequest(
                requestId = "00000000-0000-0000-0000-000000000021",
                nodeId = 10L,
                spendingPassword = "good-pass",
                expectedCurrentSha256 = inspect.sha256,
                draftJson = upstreamMainnetV5,
                deployCompanionFiles = false,
            ),
        )

        assertThat(savedNodeSlot.captured.genesisDijkstraFileId).isEqualTo(101L)
    }

    @Test
    fun `NodeConfigMigrationService preserves EKGBackend nosuffix Prometheus and custom root detail`() {
        val customConfig =
            """{
                "${'$'}schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v2/schemas/config.schema.json",
                "Version": 2,
                "MinNodeVersion": "11.2.0",
                "Configuration": {
                    "Protocol": {
                        "AlonzoGenesisFile": "alonzo-genesis.json",
                        "AlonzoGenesisHash": "$alonzoHash",
                        "ByronGenesisFile": "byron-genesis.json",
                        "ByronGenesisHash": "$byronHash",
                        "ConwayGenesisFile": "conway-genesis.json",
                        "ConwayGenesisHash": "$conwayHash",
                        "RequiresNetworkMagic": "RequiresNoMagic",
                        "ShelleyGenesisFile": "shelley-genesis.json",
                        "ShelleyGenesisHash": "$shelleyHash"
                    },
                    "HermodTracing": {
                        "TraceOptions": {
                            "": {
                                "severity": "Notice",
                                "detail": "DDetailed",
                                "backends": [
                                    "Stdout MachineFormat",
                                    "EKGBackend",
                                    "PrometheusSimple nosuffix 127.0.0.1 12801"
                                ]
                            }
                        }
                    }
                }
            }"""
        val service = NodeConfigMigrationService()
        val currentTree = mapper.readTree(customConfig) as tools.jackson.databind.node.ObjectNode
        val catalogFiles = listOf(File(id = 100L, name = "mainnet-config.json", content = upstreamMainnetV5))
        val match = requireNotNull(service.detectUpstreamMatch(CardanoNodeConfig.parse(currentTree), catalogFiles))
        val plan = service.planMigration(testCoreNode, currentTree, match, emptyList())
        val rootTrace =
            mapper
                .readTree(plan.proposedJson)
                .path("Configuration")
                .path("HermodTracing")
                .path("TraceOptions")
                .path("")
        assertThat(rootTrace.path("detail").asString()).isEqualTo("DDetailed")
        val backendsNode = rootTrace.path("backends")
        val backends = (0 until backendsNode.size()).map { backendsNode[it].asString() }
        assertThat(backends).contains("EKGBackend")
        assertThat(backends).contains("PrometheusSimple nosuffix 127.0.0.1 12801")
    }

    @Test
    fun `NodeConfigurationFiles allows SplitDB DatabasePath and trailing slashes while gating absolute paths by mode`() {
        val fileRepo = mockk<FileRepository>()
        val ncf = NodeConfigurationFiles(fileRepo)

        val splitDbRelative =
            mapper.readTree(
                """{
                    "Configuration": {
                        "Storage": {
                            "DatabasePath": {
                                "ImmutablePath": "db/immutable/",
                                "VolatilePath": "db/volatile/"
                            }
                        }
                    }
                }""",
            )
        ncf.rejectUnsupportedFileReferences(splitDbRelative, NodeConfigurationFiles.ALLOWED_CONFIG_FILE_REFERENCE_KEYS, allowAbsoluteOperatorPaths = false)

        val splitDbAbsolute =
            mapper.readTree(
                """{
                    "Configuration": {
                        "Storage": {
                            "DatabasePath": {
                                "ImmutablePath": "/mnt/hdd/immutable/",
                                "VolatilePath": "/mnt/nvme/volatile/"
                            }
                        }
                    }
                }""",
            )
        assertThrows<IllegalArgumentException> {
            ncf.rejectUnsupportedFileReferences(splitDbAbsolute, NodeConfigurationFiles.ALLOWED_CONFIG_FILE_REFERENCE_KEYS, allowAbsoluteOperatorPaths = false)
        }
        ncf.rejectUnsupportedFileReferences(splitDbAbsolute, NodeConfigurationFiles.ALLOWED_CONFIG_FILE_REFERENCE_KEYS, allowAbsoluteOperatorPaths = true)
        assertThat(NodeConfigurationFiles.safeOperatorPath("mainnet/db/")).isEqualTo("mainnet/db/")
        assertThat(NodeConfigurationFiles.safeOperatorPath("mainnet//db/")).isNull()
    }

    @Test
    fun `NodeConfigMigrationService lets upstream Testing hard-fork values win and parses 1-arg PrometheusSimple without duplicating`() {
        val upstreamWithTesting =
            (mapper.readTree(upstreamMainnetV5) as tools.jackson.databind.node.ObjectNode).also { root ->
                (root.get("Configuration") as tools.jackson.databind.node.ObjectNode)
                    .putObject("Testing")
                    .put("ExperimentalHardForksEnabled", true)
            }
        val v2Config =
            """{
                "${'$'}schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v2/schemas/config.schema.json",
                "Version": 2,
                "MinNodeVersion": "11.2.0",
                "Configuration": {
                    "Protocol": {
                        "AlonzoGenesisFile": "alonzo-genesis.json",
                        "AlonzoGenesisHash": "$alonzoHash",
                        "ByronGenesisFile": "byron-genesis.json",
                        "ByronGenesisHash": "$byronHash",
                        "ConwayGenesisFile": "conway-genesis.json",
                        "ConwayGenesisHash": "$conwayHash",
                        "RequiresNetworkMagic": "RequiresNoMagic",
                        "ShelleyGenesisFile": "shelley-genesis.json",
                        "ShelleyGenesisHash": "$shelleyHash"
                    },
                    "Testing": { "ExperimentalHardForksEnabled": false },
                    "HermodTracing": {
                        "TraceOptions": {
                            "": { "backends": ["Stdout MachineFormat", "PrometheusSimple 12801"], "severity": "Notice" }
                        }
                    }
                }
            }"""
        val service = NodeConfigMigrationService()
        val currentTree = mapper.readTree(v2Config) as tools.jackson.databind.node.ObjectNode
        val catalogFiles = listOf(File(id = 100L, name = "mainnet-config.json", content = mapper.writeValueAsString(upstreamWithTesting)))
        val match = requireNotNull(service.detectUpstreamMatch(CardanoNodeConfig.parse(currentTree), catalogFiles))
        val plan = service.planMigration(testCoreNode, currentTree, match, emptyList())
        val proposed = mapper.readTree(plan.proposedJson)

        assertThat(
            proposed
                .path("Configuration")
                .path("Testing")
                .path("ExperimentalHardForksEnabled")
                .asBoolean()
        ).isTrue()
        val backendsNode = proposed
            .path("Configuration")
            .path("HermodTracing")
            .path("TraceOptions")
            .path("")
            .path("backends")
        val promBackends = (0 until backendsNode.size()).map { backendsNode[it].asString() }.filter { it.startsWith("PrometheusSimple") }
        assertThat(promBackends).containsExactly("PrometheusSimple suffix 127.0.0.1 12801")
    }

    @Test
    fun `NodeConfigMigrationService preserves non-canonical genesis paths handles invalid ConsensusMode and flags unknown v2 keys`() {
        val customV2 =
            """{
                "${'$'}schema": "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v2/schemas/config.schema.json",
                "Version": 2,
                "MinNodeVersion": "11.2.0",
                "Configuration": {
                    "Consensus": { "ConsensusMode": "GenesisTypo" },
                    "Network": { "MaxConcurrencyBulkSync": null, "UnknownLegacyFlag": true },
                    "Storage": { "LedgerDB": { "Backend": "V1LMDB", "SnapshotInterval": 4320 } },
                    "Protocol": {
                        "AlonzoGenesisFile": "genesis/mainnet-alonzo-genesis.json",
                        "AlonzoGenesisHash": "$alonzoHash",
                        "ByronGenesisFile": "genesis/mainnet-byron-genesis.json",
                        "ByronGenesisHash": "$byronHash",
                        "ConwayGenesisFile": "genesis/mainnet-conway-genesis.json",
                        "ConwayGenesisHash": "$conwayHash",
                        "ShelleyGenesisFile": "genesis/mainnet-shelley-genesis.json",
                        "ShelleyGenesisHash": "$shelleyHash"
                    },
                    "HermodTracing": {
                        "TraceOptions": {
                            "": { "backends": ["Stdout MachineFormat", "PrometheusSimple suffix 127.0.0.1 12801"], "severity": "Notice" },
                            "Forge.Loop.StartLeadershipCheck": { "severity": "Debug" }
                        }
                    }
                }
            }"""
        val service = NodeConfigMigrationService()
        val currentTree = mapper.readTree(customV2) as tools.jackson.databind.node.ObjectNode
        val parsed = CardanoNodeConfig.parse(currentTree)
        // Official v2/v5 schema defaults omitted RequiresNetworkMagic to RequiresNoMagic
        assertThat(parsed.requiresNetworkMagic).isEqualTo("RequiresNoMagic")

        val catalogFiles = listOf(File(id = 100L, name = "mainnet-config.json", content = upstreamMainnetV5))
        val match = requireNotNull(service.detectUpstreamMatch(parsed, catalogFiles))
        val plan = service.planMigration(testCoreNode, currentTree, match, emptyList())
        val proposed = mapper.readTree(plan.proposedJson)

        // Non-canonical on-disk genesis filenames are preserved
        val proto = proposed.path("Configuration").path("Protocol")
        assertThat(proto.path("ByronGenesisFile").asString()).isEqualTo("genesis/mainnet-byron-genesis.json")
        assertThat(proto.path("ShelleyGenesisFile").asString()).isEqualTo("genesis/mainnet-shelley-genesis.json")
        assertThat(proto.path("AlonzoGenesisFile").asString()).isEqualTo("genesis/mainnet-alonzo-genesis.json")
        assertThat(proto.path("ConwayGenesisFile").asString()).isEqualTo("genesis/mainnet-conway-genesis.json")

        // Invalid ConsensusMode, V1LMDB, and UnknownLegacyFlag are routed to unresolvedItems instead of crashing or polluting draft
        assertThat(
            proposed
                .path("Configuration")
                .path("Consensus")
                .path("ConsensusMode")
                .asString()
        ).isEqualTo("GenesisMode")
        assertThat(proposed.path("Configuration").path("Network").has("UnknownLegacyFlag")).isFalse()
        assertThat(proposed.path("Configuration").path("Network").has("MaxConcurrencyBulkSync")).isFalse()
        assertThat(plan.unresolvedItems.map { it.sourcePath }).containsAtLeast(
            "/Configuration/Consensus/ConsensusMode",
            "/Configuration/Network/UnknownLegacyFlag",
            "/Configuration/Storage/LedgerDB/Backend",
        )
        // Invalid ConsensusMode must NOT also be falsely recorded in preservedCustomizations
        assertThat(plan.preservedCustomizations.map { it.id }).doesNotContain("preserved-consensus-mode")
        // Custom override on KNOWN_LEGACY_TRACE_DEFAULT namespace is preserved
        assertThat(
            proposed
                .path("Configuration")
                .path("HermodTracing")
                .path("TraceOptions")
                .path("Forge.Loop.StartLeadershipCheck")
                .path("severity")
                .asString(),
        ).isEqualTo("Debug")
    }

    @Test
    fun `NodeConfigurationFiles rejects HermodTracing Protocol path-confusion`() {
        val ncf = NodeConfigurationFiles(mockk())
        val confused =
            mapper.readTree(
                """{
                    "Configuration": {
                        "HermodTracing": {
                            "Protocol": { "ByronGenesisFile": "../../etc/passwd" }
                        }
                    }
                }""",
            )
        assertThrows<IllegalArgumentException> {
            ncf.rejectUnsupportedFileReferences(
                confused,
                NodeConfigurationFiles.ALLOWED_CONFIG_FILE_REFERENCE_KEYS,
                allowAbsoluteOperatorPaths = true,
            )
        }
    }

    @Test
    fun `NodeConfigService inspect checks node non-canonical companion paths without perpetual false upgrade`() {
        val customV5 =
            upstreamMainnetV5
                .replace("\"dijkstra-genesis.json\"", "\"mainnet-dijkstra-genesis.json\"")
                .replace("\"checkpoints.json\"", "\"mainnet-checkpoints.json\"")
        val remoteFiles =
            mapOf(
                "/opt/cardano/bp1/config.json" to customV5,
                "/opt/cardano/bp1/mainnet-dijkstra-genesis.json" to dijkstraContent,
                "/opt/cardano/bp1/mainnet-checkpoints.json" to checkpointsContent,
            )
        val connection = mockk<HostConnection>()
        every { connection.commandFileExists(any()) } answers { remoteFiles.containsKey(firstArg()) }
        every { connection.commandReadFile(any()) } answers { remoteFiles.getValue(firstArg()) }
        every { connection.commandArgs(any()) } returns "cardano-node 12.0.1 - linux-x86_64"

        val catalogFiles =
            listOf(
                File(id = 100L, name = "mainnet-config.json", content = upstreamMainnetV5),
                File(id = 101L, name = "mainnet-dijkstra-genesis.json", content = dijkstraContent),
                File(id = 102L, name = "mainnet-checkpoints.json", content = checkpointsContent),
            )
        val nodeRepo = mockk<NodeRepository>()
        every { nodeRepo.findById(10L) } returns Optional.of(testCoreNode)
        val hostRepo = mockk<HostRepository>()
        every { hostRepo.findById(1L) } returns Optional.of(testHost)
        val fileRepo = mockk<FileRepository>()
        every { fileRepo.findAll() } returns catalogFiles
        val schemaValidator = mockk<CardanoConfigSchemaValidator>()
        every { schemaValidator.validate(any<tools.jackson.databind.JsonNode>(), any()) } returns
            SchemaValidationResult(valid = true, schemaUrl = "https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json")
        every { schemaValidator.getSchemaJson(any(), any()) } returns """{"type":"object","properties":{"Configuration":{"type":"object","properties":{}}}}"""

        val service =
            NodeConfigService(
                nodeRepository = nodeRepo,
                hostRepository = hostRepo,
                fileRepository = fileRepo,
                walletUtils = mockk(),
                nodeConfigurationFiles = NodeConfigurationFiles(fileRepo),
                schemaValidator = schemaValidator,
                migrationService = NodeConfigMigrationService(),
                environmentMonitor = null,
            ).apply {
                connectionFactory = { _, _ -> connection }
            }

        val inspect = service.inspect(NodeConfigInspectRequest(requestId = "00000000-0000-0000-0000-000000000099", nodeId = 10L))
        assertThat(inspect.upgradeAvailable).isFalse()
        assertThat(inspect.upgradeReasons).isEmpty()
        assertThat(inspect.schemaJson).contains("\"Configuration\"")
    }

    @Test
    fun `safe paths reject leading or trailing whitespace and legacy flat RpcSocketPath is allowed for child pools but not topology`() {
        assertThat(NodeConfigurationFiles.safeRelativeAssetFilename(" byron-genesis.json")).isNull()
        assertThat(NodeConfigurationFiles.safeRelativeAssetFilename("byron-genesis.json\n")).isNull()
        assertThat(NodeConfigurationFiles.safeOperatorPath("/opt/cardano/node.sock\n")).isNull()

        val ncf = NodeConfigurationFiles(mockk())
        val legacyFlat = mapper.readTree("""{"ByronGenesisFile":"byron-genesis.json","RpcSocketPath":"db/rpc.sock"}""")
        ncf.rejectUnsupportedFileReferences(
            legacyFlat,
            NodeConfigurationFiles.ALLOWED_CONFIG_FILE_REFERENCE_KEYS + setOf("RpcSocketPath"),
            allowAbsoluteOperatorPaths = true,
        )
        val topologyError =
            assertThrows<IllegalArgumentException> {
                ncf.rejectUnsupportedFileReferences(
                    mapper.readTree("""{"RpcSocketPath":"db/rpc.sock"}"""),
                    setOf("peerSnapshotFile"),
                    allowAbsoluteOperatorPaths = true,
                )
            }
        assertThat(topologyError.message).contains("RpcSocketPath")
    }

    @Test
    fun `schema migration validates TxSubmissionLogic V2 bounds and flags non-relative genesis paths`() {
        val v5WithInvalidTxSubAndAbsGenesis =
            (mapper.readTree(upstreamMainnetV5) as tools.jackson.databind.node.ObjectNode).also { root ->
                val cfg = root.get("Configuration") as tools.jackson.databind.node.ObjectNode
                (cfg.get("Protocol") as tools.jackson.databind.node.ObjectNode)
                    .put("ByronGenesisFile", "/etc/cardano/byron-genesis.json")
                ((cfg.get("Network") as? tools.jackson.databind.node.ObjectNode) ?: cfg.putObject("Network"))
                    .putObject("TxSubmissionLogic")
                    .putObject("V2")
                    .put("MaxTxIdsToRequest", 0)
            }
        val service = NodeConfigMigrationService()
        val catalogFiles = listOf(File(id = 100L, name = "mainnet-config.json", content = upstreamMainnetV5))
        val match = requireNotNull(service.detectUpstreamMatch(CardanoNodeConfig.parse(v5WithInvalidTxSubAndAbsGenesis), catalogFiles))
        val plan = service.planMigration(testCoreNode, v5WithInvalidTxSubAndAbsGenesis, match, emptyList())
        val proposed = mapper.readTree(plan.proposedJson)

        assertThat(
            proposed
                .path("Configuration")
                .path("Protocol")
                .path("ByronGenesisFile")
                .asString(),
        ).isEqualTo("byron-genesis.json")
        assertThat(proposed.path("Configuration").path("Network").has("TxSubmissionLogic")).isFalse()
        assertThat(plan.unresolvedItems.map { it.sourcePath })
            .containsAtLeast("/Configuration/Protocol/ByronGenesisFile", "/Configuration/Network/TxSubmissionLogic")
    }

    @Test
    fun `legacy migration rejects partial Mempool timeouts and preserves upstream Testing hard-fork values`() {
        val upstreamWithTesting =
            (mapper.readTree(upstreamMainnetV5) as tools.jackson.databind.node.ObjectNode).also { root ->
                (root.get("Configuration") as tools.jackson.databind.node.ObjectNode)
                    .putObject("Testing")
                    .put("TestDijkstraHardForkAtEpoch", 250)
            }
        val legacyWithPartialMempool =
            """{
                "AlonzoGenesisFile": "alonzo-genesis.json",
                "AlonzoGenesisHash": "$alonzoHash",
                "ByronGenesisFile": "byron-genesis.json",
                "ByronGenesisHash": "$byronHash",
                "ConwayGenesisFile": "conway-genesis.json",
                "ConwayGenesisHash": "$conwayHash",
                "ShelleyGenesisFile": "shelley-genesis.json",
                "ShelleyGenesisHash": "$shelleyHash",
                "RequiresNetworkMagic": "RequiresNoMagic",
                "MempoolTimeoutSoft": 1.0,
                "TestDijkstraHardForkAtEpoch": 100
            }"""
        val service = NodeConfigMigrationService()
        val currentTree = mapper.readTree(legacyWithPartialMempool) as tools.jackson.databind.node.ObjectNode
        val catalogFiles = listOf(File(id = 100L, name = "mainnet-config.json", content = mapper.writeValueAsString(upstreamWithTesting)))
        val match = requireNotNull(service.detectUpstreamMatch(CardanoNodeConfig.parse(currentTree), catalogFiles))
        val plan = service.planMigration(testCoreNode, currentTree, match, emptyList())
        val proposed = mapper.readTree(plan.proposedJson)

        assertThat(
            proposed
                .path("Configuration")
                .path("Testing")
                .path("TestDijkstraHardForkAtEpoch")
                .asInt()
        ).isEqualTo(250)
        assertThat(proposed.path("Configuration").path("Mempool").has("MempoolTimeoutSoft")).isFalse()
        assertThat(plan.unresolvedItems.map { it.sourcePath }).contains("/MempoolTimeoutSoft")
    }

    @Test
    fun `legacy migration flags incomplete TLS dependencies and socket-vs-TLS conflicts`() {
        val legacyTlsIncomplete =
            """{
                "AlonzoGenesisFile": "alonzo-genesis.json",
                "AlonzoGenesisHash": "$alonzoHash",
                "ByronGenesisFile": "byron-genesis.json",
                "ByronGenesisHash": "$byronHash",
                "ConwayGenesisFile": "conway-genesis.json",
                "ConwayGenesisHash": "$conwayHash",
                "ShelleyGenesisFile": "shelley-genesis.json",
                "ShelleyGenesisHash": "$shelleyHash",
                "RequiresNetworkMagic": "RequiresNoMagic",
                "GrpcListenPort": 50051,
                "GrpcTlsCertificateFile": "/etc/cardano/cert.pem"
            }"""
        val service = NodeConfigMigrationService()
        val currentTree = mapper.readTree(legacyTlsIncomplete) as tools.jackson.databind.node.ObjectNode
        val catalogFiles = listOf(File(id = 100L, name = "mainnet-config.json", content = upstreamMainnetV5))
        val match = requireNotNull(service.detectUpstreamMatch(CardanoNodeConfig.parse(currentTree), catalogFiles))
        val plan = service.planMigration(testCoreNode, currentTree, match, emptyList())
        val proposed = mapper.readTree(plan.proposedJson)

        assertThat(proposed.path("Configuration").path("LocalConnections").has("GrpcTlsCertificateFile")).isFalse()
        assertThat(plan.unresolvedItems.map { it.sourcePath }).contains("/GrpcTlsCertificateFile")
    }
}
