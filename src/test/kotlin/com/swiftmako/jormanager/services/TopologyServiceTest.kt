package com.swiftmako.jormanager.services

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.controllers.NodeController
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.Relay
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.TopologyApplyRequest
import com.swiftmako.jormanager.model.TopologyApplyResult
import com.swiftmako.jormanager.model.TopologySaveRequest
import com.swiftmako.jormanager.model.TopologyUpdatePublicAliasRequest
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.RelayRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.data.domain.Sort
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.web.client.RestClient
import tools.jackson.databind.json.JsonMapper
import java.util.Optional
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class TopologyServiceTest {
    private val jsonMapper = JsonMapper()

    @AfterEach
    fun tearDown() {
        unmockkAll()
    }

    private fun sampleHost(
        id: Long = 1L,
        hostname: String = "prod-01",
    ) = Host(
        id = id,
        type = "remote",
        hostname = hostname,
        sshUser = "cardano",
        sshPort = 22,
        sshPemPath = "/tmp/key.pem",
        cardanoCliPath = "/usr/local/bin/cardano-cli",
        cardanoNodePath = "/usr/local/bin/cardano-node",
        nodeHomePath = "/opt/cardano/cnode",
    )

    private fun sampleNode(
        id: Long = 10L,
        name: String = "core-alpha",
        type: String = "core",
        hostId: Long = 1L,
        parentId: Long? = null,
        listen: String = "0.0.0.0",
        port: Int = 3001,
        publicAddress: String? = null,
        publicPort: Int? = null,
        topologyFileId: Long? = 100L,
    ) = Node(
        id = id,
        hostId = hostId,
        parentId = parentId,
        color = "#38bdf8",
        type = type,
        processorThreads = 4,
        name = name,
        listen = listen,
        port = port,
        promPort = 12798,
        genesisByronFileId = 1L,
        genesisShelleyFileId = 2L,
        genesisAlonzoFileId = 3L,
        genesisConwayFileId = 4L,
        configFileId = 5L,
        topologyFileId = topologyFileId,
        publicAddress = publicAddress,
        publicPort = publicPort,
        isDefault = false,
    )

    @Test
    fun fetchSnapshotsDistinguishesRemoteUnreachableHashDriftAndRelayDrift() {
        val nodeRepo = mockk<NodeRepository>()
        val hostRepo = mockk<HostRepository>()
        val fileRepo = mockk<FileRepository>()
        val relayRepo = mockk<RelayRepository>()
        val walletUtils = mockk<WalletUtils>()
        val configFiles = NodeConfigurationFiles(fileRepo)
        val dirtySet = ConcurrentHashMap.newKeySet<Long>().apply { add(10L) }

        val core = sampleNode(id = 10L, name = "core-alpha", type = "core", hostId = 1L, topologyFileId = 100L)
        val childPool = sampleNode(id = 11L, name = "POOL1", type = "pool", hostId = 1L, parentId = 10L, topologyFileId = 100L)
        val relay = sampleNode(id = 12L, name = "relay-west-1", type = "relay", hostId = 2L, topologyFileId = 101L)

        every { nodeRepo.findAll(any<Sort>()) } returns listOf(core, childPool, relay)
        every { hostRepo.findAll() } returns listOf(sampleHost(1L, "prod-01"), sampleHost(2L, "relay-02"))
        every { relayRepo.findAll() } returns
            listOf(
                Relay(id = 1L, nodeId = 10L, addr = "relay-east-1", port = 3001),
                Relay(id = 2L, nodeId = 11L, addr = "relay-west-1", port = 3001),
            )
        every { fileRepo.findById(100L) } returns
            Optional.of(File(100L, "core-alpha-topology.json", """{"localRoots":[],"useLedgerAfterSlot":-1}"""))
        every { fileRepo.findById(101L) } returns
            Optional.of(File(101L, "relay-west-1-topology.json", """{"localRoots":[],"useLedgerAfterSlot":0}"""))

        mockkConstructor(HostConnection::class)
        every { anyConstructed<HostConnection>().commandFileExists("/opt/cardano/cnode/core-alpha/topology.json") } returns true
        every { anyConstructed<HostConnection>().commandReadFile("/opt/cardano/cnode/core-alpha/topology.json") } returns
            """{"localRoots":[{"accessPoints":[{"address":"relay-east-1","port":3001}],"valency":1}],"useLedgerAfterSlot":-1,"peerSnapshotFile":"peer-snapshot.json"}"""
        every { anyConstructed<HostConnection>().commandFileExists("/opt/cardano/cnode/core-alpha/config.json") } returns true
        every { anyConstructed<HostConnection>().commandReadFile("/opt/cardano/cnode/core-alpha/config.json") } returns
            """{"PeerSharing":false}"""
        every { anyConstructed<HostConnection>().commandFileExists("/opt/cardano/cnode/core-alpha/peer-snapshot.json") } returns true

        every { anyConstructed<HostConnection>().commandFileExists("/opt/cardano/cnode/relay-west-1/topology.json") } throws
            RuntimeException("SSH connection timed out")

        val service = TopologyService(nodeRepo, hostRepo, fileRepo, relayRepo, walletUtils, configFiles, jsonMapper, dirtySet)
        val snapshots = service.fetchSnapshots()

        assertThat(snapshots).hasSize(2)
        val coreSnap = snapshots.first { it.nodeId == 10L }
        assertThat(coreSnap.source).isEqualTo(TopologyService.SOURCE_REMOTE)
        assertThat(coreSnap.dirty).isTrue()
        assertThat(coreSnap.dbHashMismatch).isTrue()
        assertThat(coreSnap.configPeerSharing).isFalse()
        assertThat(coreSnap.peerSnapshotPresent).isTrue()
        assertThat(coreSnap.peerSnapshotFile).isEqualTo("peer-snapshot.json")
        assertThat(coreSnap.childPools).hasSize(1)
        assertThat(coreSnap.childPools[0].name).isEqualTo("POOL1")
        // relay-west-1 is registered on child pool POOL1 but missing from core-alpha localRoots
        assertThat(coreSnap.relayDrift).hasSize(1)
        assertThat(coreSnap.relayDrift[0].addr).isEqualTo("relay-west-1")

        val relaySnap = snapshots.first { it.nodeId == 12L }
        assertThat(relaySnap.source).isEqualTo(TopologyService.SOURCE_UNREACHABLE)
        assertThat(relaySnap.remoteTopologyJson).isNull()
        assertThat(relaySnap.dbTopologyJson).isNotNull()
        assertThat(relaySnap.error).contains("SSH connection timed out")
    }

    @Test
    fun saveTopologyWritesAtomicallyPreservesPeerSnapshotUpdatesDbAndMarksDirty() {
        val nodeRepo = mockk<NodeRepository>()
        val hostRepo = mockk<HostRepository>()
        val fileRepo = mockk<FileRepository>()
        val relayRepo = mockk<RelayRepository>()
        val walletUtils = mockk<WalletUtils>()
        val configFiles = NodeConfigurationFiles(fileRepo)
        val dirtySet = ConcurrentHashMap.newKeySet<Long>()

        val core = sampleNode(id = 10L, name = "core-alpha", type = "core", hostId = 1L, topologyFileId = 100L)
        val remoteFiles =
            mutableMapOf(
                "/opt/cardano/cnode/core-alpha/topology.json" to
                    """{"localRoots":[],"useLedgerAfterSlot":-1,"peerSnapshotFile":"peer-snapshot.json"}""",
            )
        val commands = mutableListOf<List<String>>()

        every { walletUtils.isValidSpendingPassword("secret") } returns true
        every { nodeRepo.findById(10L) } returns Optional.of(core)
        every { hostRepo.findById(1L) } returns Optional.of(sampleHost(1L, "prod-01"))
        every { fileRepo.findById(100L) } returns Optional.of(File(100L, "old", remoteFiles.values.first()))
        every { fileRepo.save(any()) } answers { firstArg<File>().copy(id = 200L) }
        val savedNodeSlot = slot<Node>()
        every { nodeRepo.save(capture(savedNodeSlot)) } answers { firstArg() }

        mockkConstructor(HostConnection::class)
        every { anyConstructed<HostConnection>().commandFileExists(any()) } answers { remoteFiles.containsKey(firstArg()) }
        every { anyConstructed<HostConnection>().commandReadFile(any()) } answers { remoteFiles.getValue(firstArg()) }
        every { anyConstructed<HostConnection>().commandWriteFile(any(), any()) } answers {
            remoteFiles[firstArg()] = secondArg()
            ""
        }
        every { anyConstructed<HostConnection>().commandArgs(any()) } answers {
            val args = firstArg<List<String>>()
            commands += args
            if (args.firstOrNull() == "mv" && args.size >= 4) {
                val src = args[2]
                val dst = args[3]
                remoteFiles[dst] = remoteFiles.remove(src)!!
            }
            ""
        }

        val service = TopologyService(nodeRepo, hostRepo, fileRepo, relayRepo, walletUtils, configFiles, jsonMapper, dirtySet)
        val newTopology =
            """{"localRoots":[{"accessPoints":[{"address":"relay-east-1","port":3001}],"valency":1}],"useLedgerAfterSlot":-1,"peerSnapshotFile":"peer-snapshot.json"}"""
        val result =
            service.saveTopology(
                TopologySaveRequest(
                    requestId = UUID.randomUUID().toString(),
                    nodeId = 10L,
                    topologyJson = newTopology,
                    spendingPassword = "secret",
                ),
            )

        assertThat(result.dirty).isTrue()
        assertThat(result.topologyFileId).isEqualTo(200L)
        assertThat(dirtySet).contains(10L)
        assertThat(savedNodeSlot.captured.topologyFileId).isEqualTo(200L)
        assertThat(commands.any { it.firstOrNull() == "mv" && it.last() == "/opt/cardano/cnode/core-alpha/topology.json" }).isTrue()
        assertThat(remoteFiles["/opt/cardano/cnode/core-alpha/topology.json"]).contains("\"peerSnapshotFile\" : \"peer-snapshot.json\"")

        // Tampering with peerSnapshotFile must be rejected before host write
        val tampered = """{"localRoots":[],"useLedgerAfterSlot":-1,"peerSnapshotFile":"evil.json"}"""
        assertThat(
            assertThrows<IllegalArgumentException> {
                service.saveTopology(
                    TopologySaveRequest(
                        requestId = UUID.randomUUID().toString(),
                        nodeId = 10L,
                        topologyJson = tampered,
                        spendingPassword = "secret",
                    ),
                )
            }.message,
        ).contains("peerSnapshotFile")
    }

    @Test
    fun applyTopologyChangesSendsSighupToMainPidAndClearsDirtyOnlyWhenVerified() {
        val nodeRepo = mockk<NodeRepository>()
        val hostRepo = mockk<HostRepository>()
        val fileRepo = mockk<FileRepository>()
        val relayRepo = mockk<RelayRepository>()
        val walletUtils = mockk<WalletUtils>()
        val messaging = mockk<SimpMessagingTemplate>(relaxed = true)
        val configFiles = NodeConfigurationFiles(fileRepo)
        val dirtySet = ConcurrentHashMap.newKeySet<Long>().apply { add(10L) }

        val core = sampleNode(id = 10L, name = "core-alpha", type = "core", hostId = 1L)
        every { walletUtils.isValidSpendingPassword("secret") } returns true
        every { nodeRepo.findById(10L) } returns Optional.of(core)
        every { nodeRepo.findAll(any<Sort>()) } returns listOf(core)
        every { relayRepo.findAll() } returns emptyList()
        every { hostRepo.findById(1L) } returns Optional.of(sampleHost(1L, "prod-01"))

        val commands = mutableListOf<List<String>>()
        mockkConstructor(HostConnection::class)
        every { anyConstructed<HostConnection>().hasSystemd } returns true
        every { anyConstructed<HostConnection>().commandArgs(any()) } answers {
            val args = firstArg<List<String>>()
            commands += args
            when {
                args.firstOrNull() == "systemctl" -> "4242\n"
                args == listOf("kill", "-HUP", "4242") -> ""
                else -> ""
            }
        }

        val controller =
            NodeController(
                nodeRepository = nodeRepo,
                hostRepository = hostRepo,
                fileRepository = fileRepo,
                walletUtils = walletUtils,
                webSocketTemplate = messaging,
                nodesChannel = MutableSharedFlow(),
                metadataService = mockk(relaxed = true),
                restClientBuilder = RestClient.builder(),
                jsonMapper = jsonMapper,
                cardanoRepository = mockk(relaxed = true),
                nodeConfigurationFiles = configFiles,
                relayRepository = relayRepo,
                topologyPendingReloadNodeIds = dirtySet,
            )

        val requestId = UUID.randomUUID().toString()
        controller.applyTopologyChanges(
            TopologyApplyRequest(
                requestId = requestId,
                nodeIds = listOf(10L),
                spendingPassword = "secret",
            ),
        )

        assertThat(commands).contains(listOf("kill", "-HUP", "4242"))
        assertThat(dirtySet).doesNotContain(10L)
        val responses = mutableListOf<SocketResponse<*>>()
        verify(atLeast = 2) { messaging.convertAndSend("/topic/messages", capture(responses)) }
        val applied = responses.last() as SocketResponse.Success<*>
        assertThat(applied.type).isEqualTo("topology_applied")
        val data = applied.data as TopologyApplyResult
        assertThat(data.results).hasSize(1)
        assertThat(data.results[0].reloaded).isTrue()
        assertThat(data.results[0].pid).isEqualTo(4242L)
    }

    @Test
    fun deduplicatesMultiPoolRelayDriftSuggestsCoLocatedRelaysAndClearsWhenPublicAliasIsSet() {
        val nodeRepo = mockk<NodeRepository>()
        val hostRepo = mockk<HostRepository>()
        val fileRepo = mockk<FileRepository>()
        val relayRepo = mockk<RelayRepository>()
        val walletUtils = mockk<WalletUtils>()
        val configFiles = NodeConfigurationFiles(fileRepo)

        val handyHost = sampleHost(1L, "handy")
        val brainyHost = sampleHost(2L, "brainy")

        val core = sampleNode(id = 10L, name = "bcsh", type = "core", hostId = 1L, port = 5050, topologyFileId = null)
        val pool0 = sampleNode(id = 11L, name = "bcsh0", type = "pool", hostId = 1L, parentId = 10L, topologyFileId = null)
        val pool1 = sampleNode(id = 12L, name = "bcsh1", type = "pool", hostId = 1L, parentId = 10L, topologyFileId = null)
        val pool2 = sampleNode(id = 13L, name = "bcsh2", type = "pool", hostId = 1L, parentId = 10L, topologyFileId = null)
        val relay0 = sampleNode(id = 20L, name = "relay0", type = "relay", hostId = 1L, port = 5000, topologyFileId = null)
        val relay1 =
            sampleNode(
                id = 21L,
                name = "relay1",
                type = "relay",
                hostId = 1L,
                port = 5001,
                publicAddress = "relay1.bluecheesestakehouse.com",
                publicPort = 3001, // NAT port-forward test
                topologyFileId = null,
            )
        val remoteRelay = sampleNode(id = 22L, name = "local", type = "relay", hostId = 2L, port = 5000, topologyFileId = null)

        every { nodeRepo.findAll(any<Sort>()) } returns listOf(core, pool0, pool1, pool2, relay0, relay1, remoteRelay)
        every { hostRepo.findAll() } returns listOf(handyHost, brainyHost)
        every { relayRepo.findAll() } returns
            listOf(
                // relay0 registered across 3 child pools -> must deduplicate to 1 drift item
                Relay(id = 1L, nodeId = 11L, addr = "relay0.bluecheesestakehouse.com", port = 5000),
                Relay(id = 2L, nodeId = 12L, addr = "relay0.bluecheesestakehouse.com", port = 5000),
                Relay(id = 3L, nodeId = 13L, addr = "RELAY0.BLUECHEESESTAKEHOUSE.COM", port = 5000),
                // relay1 has publicAddress + publicPort = 3001 mapped -> satisfied via 127.0.0.1:5001!
                Relay(id = 4L, nodeId = 11L, addr = "relay1.bluecheesestakehouse.com", port = 3001),
            )

        val coreTopology =
            """{"localRoots":[{"accessPoints":[{"address":"127.0.0.1","port":5000},{"address":"127.0.0.1","port":5001}],"valency":2}],"useLedgerAfterSlot":-1}"""
        mockkConstructor(HostConnection::class)
        every { anyConstructed<HostConnection>().commandFileExists(any()) } returns true
        every { anyConstructed<HostConnection>().commandReadFile("/opt/cardano/cnode/bcsh/topology.json") } returns coreTopology
        every { anyConstructed<HostConnection>().commandReadFile(match { it.endsWith("config.json") }) } returns """{"PeerSharing":false}"""
        every { anyConstructed<HostConnection>().commandReadFile(match { it.endsWith("topology.json") && !it.contains("/bcsh/") }) } returns
            """{"localRoots":[],"useLedgerAfterSlot":0}"""

        val service = TopologyService(nodeRepo, hostRepo, fileRepo, relayRepo, walletUtils, configFiles, jsonMapper)
        val snapshots = service.fetchSnapshots()
        val coreSnap = snapshots.first { it.nodeId == 10L }

        // relay1 is satisfied by loopback + public alias/NAT port; relay0 is deduplicated across 3 pools and suggests relay0 (id=20)
        assertThat(coreSnap.relayDrift).hasSize(1)
        val drift = coreSnap.relayDrift.first()
        assertThat(drift.addr).isEqualTo("relay0.bluecheesestakehouse.com")
        assertThat(drift.port).isEqualTo(5000)
        assertThat(drift.poolNames).containsExactly("bcsh0", "bcsh1", "bcsh2").inOrder()
        assertThat(drift.suggestedNodeId).isEqualTo(20L)
        assertThat(drift.suggestedNodeName).isEqualTo("relay0")

        // Cross-host loopback isolation and LAN suffix matching
        val hostsById: Map<Long?, Host> = mapOf(1L to handyHost, 2L to brainyHost)
        val standalone = listOf(core, relay0, relay1, remoteRelay)
        assertThat(service.resolveManagedTarget(remoteRelay, "127.0.0.1", 5000, standalone, hostsById)).isNull()
        assertThat(service.resolveManagedTarget(remoteRelay, "handy.lan", 5000, standalone, hostsById)?.id).isEqualTo(20L)
    }

    @Test
    fun updatePublicAliasValidatesPersistsAndClearsAlias() {
        val nodeRepo = mockk<NodeRepository>()
        val hostRepo = mockk<HostRepository>()
        val fileRepo = mockk<FileRepository>()
        val relayRepo = mockk<RelayRepository>()
        val walletUtils = mockk<WalletUtils>()
        val configFiles = NodeConfigurationFiles(fileRepo)

        val relay = sampleNode(id = 20L, name = "relay0", type = "relay", hostId = 1L, port = 5000)
        every { nodeRepo.findById(20L) } returns Optional.of(relay)
        val savedSlot = slot<Node>()
        every { nodeRepo.save(capture(savedSlot)) } answers { firstArg() }

        val service = TopologyService(nodeRepo, hostRepo, fileRepo, relayRepo, walletUtils, configFiles, jsonMapper)
        val result =
            service.updatePublicAlias(
                TopologyUpdatePublicAliasRequest(
                    requestId = UUID.randomUUID().toString(),
                    nodeId = 20L,
                    publicAddress = "relay0.bluecheesestakehouse.com",
                    publicPort = 5000,
                ),
            )
        assertThat(result.publicAddress).isEqualTo("relay0.bluecheesestakehouse.com")
        assertThat(result.publicPort).isEqualTo(5000)
        assertThat(savedSlot.captured.publicAddress).isEqualTo("relay0.bluecheesestakehouse.com")

        // Clearing publicAddress also clears publicPort
        val cleared =
            service.updatePublicAlias(
                TopologyUpdatePublicAliasRequest(
                    requestId = UUID.randomUUID().toString(),
                    nodeId = 20L,
                    publicAddress = "   ",
                    publicPort = 5000,
                ),
            )
        assertThat(cleared.publicAddress).isNull()
        assertThat(cleared.publicPort).isNull()

        // Invalid address fails validation
        assertThrows<IllegalArgumentException> {
            service.updatePublicAlias(
                TopologyUpdatePublicAliasRequest(
                    requestId = UUID.randomUUID().toString(),
                    nodeId = 20L,
                    publicAddress = "bad host with spaces",
                    publicPort = 5000,
                ),
            )
        }
    }
}
