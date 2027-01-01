package com.swiftmako.jormanager.services

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.controllers.LeiosController
import com.swiftmako.jormanager.controllers.NodeController
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.PoolKeyObservation
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.LeiosActivityRequest
import com.swiftmako.jormanager.model.LeiosActivityScopeSummary
import com.swiftmako.jormanager.model.LeiosActivitySnapshot
import com.swiftmako.jormanager.model.LeiosActivitySummary
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.KeyInstallationRepository
import com.swiftmako.jormanager.repositories.LeiosKeyRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.PoolKeyObservationRepository
import com.swiftmako.jormanager.tracing.ForwardedLeiosEvent
import com.swiftmako.jormanager.tracing.LeiosLiveTelemetryService
import io.mockk.every
import io.mockk.mockk
import java.math.BigDecimal
import java.time.Instant
import java.util.Optional
import org.junit.jupiter.api.Test
import tools.jackson.databind.json.JsonMapper

class LeiosObservabilityBackendTest {
    private val jsonMapper = JsonMapper.builder().build()
    private val customizer = NodeConfigCustomizer()

    @Test
    fun customizerEnablesLeiosKernelInfoTraceOptionsOnlyOnDijkstraCoreNodes() {
        val dijkstraTemplate =
            """
            {
              "SchemaVersion": 5,
              "Configuration": {
                "Protocol": {
                  "ByronGenesisFile": "byron.json",
                  "ShelleyGenesisFile": "shelley.json",
                  "AlonzoGenesisFile": "alonzo.json",
                  "ConwayGenesisFile": "conway.json",
                  "DijkstraGenesisFile": "dijkstra.json"
                },
                "HermodTracing": {
                  "TraceOptions": {
                    "": { "severity": "Notice" }
                  }
                }
              }
            }
            """.trimIndent()
        val conwayTemplate =
            """
            {
              "SchemaVersion": 5,
              "Configuration": {
                "Protocol": {
                  "ByronGenesisFile": "byron.json",
                  "ShelleyGenesisFile": "shelley.json",
                  "AlonzoGenesisFile": "alonzo.json",
                  "ConwayGenesisFile": "conway.json"
                },
                "HermodTracing": {
                  "TraceOptions": {
                    "": { "severity": "Notice" }
                  }
                }
              }
            }
            """.trimIndent()

        val dijkstraCore =
            jsonMapper.readTree(
                customizer.renderManagedConfig(
                    dijkstraTemplate,
                    NodeConfigCustomizationOptions(nodeType = "core", prometheusListen = "127.0.0.1", promPort = 12798),
                ),
            )
        val dijkstraCoreTraces = dijkstraCore.path("Configuration").path("HermodTracing").path("TraceOptions")
        assertThat(dijkstraCoreTraces.path("Consensus.LeiosKernel.BlockForged").path("severity").asString()).isEqualTo("Info")
        assertThat(dijkstraCoreTraces.path("Consensus.LeiosKernel.Voted").path("severity").asString()).isEqualTo("Info")
        assertThat(dijkstraCoreTraces.path("Consensus.LeiosKernel.NotVoted").path("severity").asString()).isEqualTo("Info")

        val dijkstraRelay =
            jsonMapper.readTree(
                customizer.renderManagedConfig(
                    dijkstraTemplate,
                    NodeConfigCustomizationOptions(nodeType = "relay", prometheusListen = "127.0.0.1", promPort = 12798),
                ),
            )
        val dijkstraRelayTraces = dijkstraRelay.path("Configuration").path("HermodTracing").path("TraceOptions")
        assertThat(dijkstraRelayTraces.has("Consensus.LeiosKernel.Voted")).isFalse()

        val conwayCore =
            jsonMapper.readTree(
                customizer.renderManagedConfig(
                    conwayTemplate,
                    NodeConfigCustomizationOptions(nodeType = "core", prometheusListen = "127.0.0.1", promPort = 12798),
                ),
            )
        val conwayCoreTraces = conwayCore.path("Configuration").path("HermodTracing").path("TraceOptions")
        assertThat(conwayCoreTraces.has("Consensus.LeiosKernel.Voted")).isFalse()
    }

    @Test
    fun leiosControllerIncludesLiveTelemetryTracingConfigHintAndServesActivityEndpoint() {
        val hosts = mockk<HostRepository>()
        val nodes = mockk<NodeRepository>()
        val eras = mockk<CardanoRepository>()
        val keys = mockk<LeiosKeyRepository>()
        val observations = mockk<PoolKeyObservationRepository>()
        val keyService = mockk<LeiosKeyService>()
        val observationService = mockk<LeiosObservationService>()
        val installationService = mockk<LeiosInstallationService>()
        val installations = mockk<KeyInstallationRepository>()
        val coordinator = mockk<ChainIngestionCoordinator>()
        val activityService = mockk<LeiosActivityService>()
        val files = mockk<FileRepository>()
        val liveTelemetry = LeiosLiveTelemetryService()

        val host =
            Host(
                id = 1L,
                type = "local",
                cardanoCliPath = "/usr/bin/cardano-cli",
                cardanoNodePath = "/usr/bin/cardano-node",
                hostname = "localhost",
                sshUser = "user",
                sshPemPath = "",
                nodeHomePath = "/home/user/nodes",
            )
        val producer =
            Node(
                id = 10L,
                hostId = 1L,
                color = "#10b981",
                type = "core",
                processorThreads = 2,
                name = "bp-main",
                listen = "0.0.0.0",
                port = 3001,
                promPort = 12798,
                genesisByronFileId = 1L,
                genesisShelleyFileId = 2L,
                genesisAlonzoFileId = 3L,
                genesisConwayFileId = 4L,
                configFileId = 55L,
                isDefault = false,
                poolId = "pool1main",
            )
        val childPool =
            producer.copy(
                id = 11L,
                parentId = 10L,
                type = "pool",
                name = "pool-child",
                poolId = "pool1child",
            )

        every { hosts.findById(1L) } returns Optional.of(host)
        every { nodes.findById(10L) } returns Optional.of(producer)
        every { nodes.findById(11L) } returns Optional.of(childPool)
        every { nodes.findAll() } returns listOf(producer, childPool)
        every { eras.networkKey(childPool) } returns "164:2026:net"
        every { eras.networkKey(producer) } returns "164:2026:net"
        every { eras.evidence(producer) } returns
            CardanoRepository.EraEvidence(
                networkKey = "164:2026:net",
                era = "dijkstra",
                freshness = "current",
                generation = 1L,
                source = "host:1/node:10",
            )
        val obs =
            PoolKeyObservation(
                networkKey = "164:2026:net",
                poolId = "pool1child",
                observedAt = Instant.parse("2026-11-20T00:00:00Z"),
                chainSlot = BigDecimal.TEN,
                chainHash = ByteArray(32),
            )
        every { observationService.refresh(host, childPool) } returns obs
        every { observations.findFirstByNetworkKeyAndPoolIdOrderByObservedAtDesc("164:2026:net", "pool1child") } returns obs
        every { keys.findByNetworkKeyAndPoolId("164:2026:net", "pool1child") } returns emptyList()
        every { installations.findByNodeIdAndHostIdOrderByObservedAtDesc(11L, 1L) } returns emptyList()
        every { installationService.detectBulkCredentials(host, childPool, producer) } returns true
        every { coordinator.status("164:2026:net") } returns mockk { every { lastCompletePoint } returns null }
        every { files.findById(55L) } returns
            Optional.of(
                File(
                    id = 55L,
                    name = "config.json",
                    content = """{"Configuration":{"HermodTracing":{"TraceOptions":{"":{"severity":"Notice"}}}}}""",
                ),
            )

        liveTelemetry.recordEvents(
            nodeId = 10L,
            nodeName = "bp-main",
            events =
                listOf(
                    ForwardedLeiosEvent.Voted(
                        namespace = "Consensus.LeiosKernel.Voted",
                        timestamp = "2026-11-20T12:00:00Z",
                        hostname = "localhost",
                        slot = 420L,
                        rbHash = "aa",
                        ebHash = "bb",
                        voterId = "v1",
                        weight = 1L,
                    ),
                ),
        )

        val expectedActivity =
            LeiosActivitySnapshot(
                requestId = "req-act-1",
                networkKey = "164:2026:net",
                era = "dijkstra",
                summary = LeiosActivitySummary(epoch = 5L, myPools = LeiosActivityScopeSummary(announcedEbs = 1, certifiedEbs = 1), network = LeiosActivityScopeSummary(announcedEbs = 5, certifiedEbs = 4)),
                recent = emptyList(),
            )
        every { activityService.snapshot("req-act-1", 5L) } returns expectedActivity

        val controller =
            LeiosController(
                hosts = hosts,
                nodes = nodes,
                eras = eras,
                keys = keys,
                observations = observations,
                keyService = keyService,
                observationService = observationService,
                installationService = installationService,
                installations = installations,
                chainCoordinator = coordinator,
                nodeController = mockk<NodeController>(relaxed = true),
                messages = null,
                leiosActivityService = activityService,
                leiosLiveTelemetryService = liveTelemetry,
                files = files,
                jsonMapper = jsonMapper,
            )

        val statusResponse =
            controller.status(
                LeiosController.StatusRequest(
                    requestId = "req-status-1",
                    target = LeiosController.Target(hostId = 1L, nodeId = 11L, poolId = "pool1child"),
                ),
            ) as SocketResponse.Success<LeiosController.Status>
        assertThat(statusResponse.data.era).isEqualTo("dijkstra")
        assertThat(statusResponse.data.leiosTracingConfigured).isFalse()
        assertThat(statusResponse.data.liveTelemetry?.votesCast).isEqualTo(1L)
        assertThat(statusResponse.data.liveTelemetry?.scopedToProducer).isTrue()

        every { files.findById(55L) } returns
            Optional.of(
                File(
                    id = 55L,
                    name = "config.json",
                    content =
                        """
                        {
                          "Configuration": {
                            "HermodTracing": {
                              "TraceOptions": {
                                "": { "severity": "Notice" },
                                "Consensus.LeiosKernel.BlockForged": { "severity": "Info" },
                                "Consensus.LeiosKernel.Voted": { "severity": "Info" }
                              }
                            }
                          }
                        }
                        """.trimIndent(),
                ),
            )
        val configuredResponse =
            controller.status(
                LeiosController.StatusRequest(
                    requestId = "req-status-2",
                    target = LeiosController.Target(hostId = 1L, nodeId = 11L, poolId = "pool1child"),
                ),
            ) as SocketResponse.Success<LeiosController.Status>
        assertThat(configuredResponse.data.leiosTracingConfigured).isTrue()

        val activityResponse =
            controller.activity(LeiosActivityRequest(requestId = "req-act-1", epoch = 5L)) as SocketResponse.Success<LeiosActivitySnapshot>
        assertThat(activityResponse.data).isEqualTo(expectedActivity)
    }
}
