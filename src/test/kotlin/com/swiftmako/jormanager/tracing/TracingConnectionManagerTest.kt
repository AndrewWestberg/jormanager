package com.swiftmako.jormanager.tracing

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.spring.config.Configuration
import io.mockk.every
import io.mockk.mockk
import io.ktor.utils.io.ClosedByteChannelException
import java.io.IOException
import java.net.SocketException
import java.time.Instant
import java.util.Optional
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test

class TracingConnectionManagerTest {
    private val jsonMapper = Configuration().getJsonMapper()
    private val tracingRuntimeProfiler = TracingRuntimeProfiler()

    @Test
    fun startSeedsEligibleNodesAndConnects() =
        runBlocking {
            val attempts = AtomicInteger(0)
            val closed = AtomicReference(false)
            val node = coreNode()
            val manager =
                createManager(
                    nodes = listOf(node),
                    hostById = mapOf(node.hostId to host()),
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { _ ->
                            TraceForwardConnectionRunner { _, _ ->
                                flow {
                                    attempts.incrementAndGet()
                                    try {
                                        awaitCancellation()
                                    } finally {
                                        closed.set(true)
                                    }
                                }
                            }
                        },
                )

            manager.start()
            waitUntil { attempts.get() == 1 }

            assertThat(manager.managedNodeIds()).containsExactly(node.id)

            manager.stopAndWait()
            assertThat(closed.get()).isTrue()
        }

    @Test
    fun reconnectsAfterTraceConnectionDisconnect() =
        runBlocking {
            val attempts = AtomicInteger(0)
            val manager =
                createManager(
                    nodes = listOf(coreNode()),
                    hostById = mapOf(1L to host()),
                    reconnectDelayMillis = 50L,
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { _ ->
                            TraceForwardConnectionRunner { _, _ ->
                                flow {
                                    attempts.incrementAndGet()
                                    throw IOException("synthetic disconnect")
                                }
                            }
                        },
                )

            manager.start()
            waitUntil { attempts.get() >= 2 }
            manager.stopAndWait()
        }

    @Test
    fun classifiesExpectedSocketResetDisconnects() =
        runBlocking {
            val manager =
                createManager(
                    nodes = listOf(coreNode()),
                    hostById = mapOf(1L to host()),
                )

            assertThat(manager.isExpectedDisconnect(ClosedByteChannelException(SocketException("Connection reset")))).isTrue()
            assertThat(manager.isExpectedDisconnect(SocketException("Connection reset"))).isTrue()
            assertThat(manager.isExpectedDisconnect(IOException("wrapper", SocketException("Connection reset")))).isTrue()
            assertThat(manager.isExpectedDisconnect(IOException("synthetic disconnect"))).isFalse()
        }

    @Test
    fun deletingNodeTearsDownActiveTracingConnection() =
        runBlocking {
            val nodesChannel = MutableSharedFlow<Node>(extraBufferCapacity = 8)
            val closed = AtomicReference(false)
            val attempts = AtomicInteger(0)
            val node = coreNode()
            val manager =
                createManager(
                    nodes = listOf(node),
                    hostById = mapOf(node.hostId to host()),
                    nodesChannel = nodesChannel,
                    reconnectDelayMillis = 50L,
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { _ ->
                            TraceForwardConnectionRunner { _, _ ->
                                flow {
                                    attempts.incrementAndGet()
                                    try {
                                        awaitCancellation()
                                    } finally {
                                        closed.set(true)
                                    }
                                }
                            }
                        },
                )

            manager.start()
            waitUntil { attempts.get() == 1 }
            nodesChannel.emit(node.copy(isDeleted = true))
            waitUntil { closed.get() }

            assertThat(closed.get()).isTrue()
            assertThat(manager.managedNodeIds()).isEmpty()
            manager.stopAndWait()
        }

    @Test
    fun localHostDialsLoopbackOrExplicitTracingBindInsteadOfLanHostname() =
        runBlocking {
            val capturedEndpoints = mutableListOf<String>()
            val lanLocalHost =
                Host(
                    id = 1L,
                    type = "local",
                    cardanoCliPath = "/usr/bin/cardano-cli",
                    cardanoNodePath = "/usr/bin/cardano-node",
                    hostname = "192.168.1.50",
                    sshUser = "westbam",
                    nodeHomePath = "/srv/cardano",
                )
            val wildcardNode = coreNode(id = 1L, hostId = 1L).copy(tracingHost = "0.0.0.0", tracingPort = 12790)
            val explicitBindNode = coreNode(id = 2L, hostId = 1L).copy(tracingHost = "127.0.0.2", tracingPort = 12791)
            val manager =
                createManager(
                    nodes = listOf(wildcardNode, explicitBindNode),
                    hostById = mapOf(1L to lanLocalHost),
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { _ ->
                            TraceForwardConnectionRunner { hostname, tracingPort ->
                                flow {
                                    synchronized(capturedEndpoints) {
                                        capturedEndpoints += "$hostname:$tracingPort"
                                    }
                                    awaitCancellation()
                                }
                            }
                        },
                )

            manager.start()
            waitUntil { synchronized(capturedEndpoints) { capturedEndpoints.size == 2 } }
            assertThat(capturedEndpoints).containsExactly("127.0.0.1:12790", "127.0.0.2:12791")
            manager.stopAndWait()
        }

    @Test
    fun stopPreventsReconnectAfterConnectionEnds() =
        runBlocking {
            val attempts = AtomicInteger(0)
            val manager =
                createManager(
                    nodes = listOf(coreNode()),
                    hostById = mapOf(1L to host()),
                    reconnectDelayMillis = 100L,
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { _ ->
                            TraceForwardConnectionRunner { _, _ ->
                                flow {
                                    attempts.incrementAndGet()
                                    throw IOException("synthetic disconnect")
                                }
                            }
                        },
                )

            manager.start()
            waitUntil { attempts.get() == 1 }

            manager.stopAndWait()
            Thread.sleep(200)

            assertThat(attempts.get()).isEqualTo(1)
        }

    @Test
    fun idleConnectionDoesNotReconnectWhileSocketStaysOpen() =
        runBlocking {
            val attempts = AtomicInteger(0)
            val closed = AtomicReference(false)
            val manager =
                createManager(
                    nodes = listOf(coreNode()),
                    hostById = mapOf(1L to host()),
                    reconnectDelayMillis = 50L,
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { _ ->
                            TraceForwardConnectionRunner { _, _ ->
                                flow {
                                    attempts.incrementAndGet()
                                    try {
                                        awaitCancellation()
                                    } finally {
                                        closed.set(true)
                                    }
                                }
                            }
                        },
                )

            manager.start()
            waitUntil { attempts.get() == 1 }
            Thread.sleep(350)

            assertThat(attempts.get()).isEqualTo(1)

            manager.stopAndWait()
            assertThat(closed.get()).isTrue()
        }

    @Test
    fun unifiedIngressCapturesMetricsTraceObjectsAndDataPoints() =
        runBlocking {
            val node = coreNode()
            val nodeId = requireNotNull(node.id)
            val captureService = createRawCaptureService(node)
            val manager =
                createManager(
                    nodes = listOf(node),
                    hostById = mapOf(1L to host()),
                    messageSink = captureService,
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { _ ->
                            TraceForwardConnectionRunner { _, _ ->
                                flow {
                                    emit(
                                        TraceForwardMessage.MetricsReply(
                                            metrics =
                                                mapOf(
                                                    "counter" to TracingRawMetricValue.Counter(3),
                                                    "gauge" to TracingRawMetricValue.IntGauge(7),
                                                    "label" to TracingRawMetricValue.Label("hello"),
                                                ),
                                            rawJson = "metrics-raw",
                                        )
                                    )
                                    emit(dataPointsReply())
                                    emit(traceObjectsReply())
                                    awaitCancellation()
                                }
                            }
                        },
                )

            manager.start()
            waitUntil {
                captureService.latestMetricSnapshot(nodeId)?.metrics?.size == 3 &&
                    captureService.latestDataPointSnapshot(nodeId)?.dataPoints?.size() == 1 &&
                    captureService.recentTraceObjectBatches(nodeId).isNotEmpty()
            }

            val metricSnapshot = captureService.latestMetricSnapshot(nodeId)
            assertThat(metricSnapshot?.metrics?.get("counter")).isEqualTo(TracingRawMetricValue.Counter(3))
            assertThat(metricSnapshot?.metrics?.get("gauge")).isEqualTo(TracingRawMetricValue.IntGauge(7))
            assertThat(metricSnapshot?.metrics?.get("label")).isEqualTo(TracingRawMetricValue.Label("hello"))
            assertThat(
                captureService
                    .latestDataPointSnapshot(nodeId)
                    ?.toMessage()
                    ?.dataPoints
                    ?.size()
            ).isEqualTo(1)
            assertThat(captureService.recentTraceObjectBatches(nodeId)).hasSize(1)

            manager.stopAndWait()

            assertThat(captureService.latestMetricSnapshot(nodeId)).isNull()
            assertThat(captureService.latestDataPointSnapshot(nodeId)).isNull()
            assertThat(captureService.recentTraceObjectBatches(nodeId)).isEmpty()
        }

    @Test
    fun clearNodeEvictsFreshSnapshotsAndTraceBatches() =
        runBlocking {
            val node = coreNode()
            val nodeId = requireNotNull(node.id)
            val captureService = createRawCaptureService(node)

            captureService.recordMetricSnapshotForTest(
                nodeId,
                TracingRawMetricSnapshot(
                    nodeId = nodeId,
                    capturedAt = Instant.now(),
                    metrics = mapOf("counter" to TracingRawMetricValue.Counter(1)),
                    rawJson = "metrics",
                ),
            )
            captureService.recordDataPointSnapshotForTest(
                nodeId,
                TracingRawDataPointSnapshot(
                    nodeId = nodeId,
                    capturedAt = Instant.now(),
                    dataPoints = dataPointsReply().dataPoints,
                ),
            )
            captureService.recordTraceObjectBatchForTest(
                nodeId,
                TracingRawTraceObjectBatch(
                    nodeId = nodeId,
                    capturedAt = Instant.now(),
                    traceObjects = traceObjectsReply().traceObjects,
                ),
            )

            captureService.clearNode(nodeId)

            assertThat(captureService.latestMetricSnapshot(nodeId)).isNull()
            assertThat(captureService.latestDataPointSnapshot(nodeId)).isNull()
            assertThat(captureService.recentTraceObjectBatches(nodeId)).isEmpty()
        }

    @Test
    fun stopClearsRawCaptureForManagedNode() =
        runBlocking {
            val node = coreNode()
            val nodeId = requireNotNull(node.id)
            val captureService = createRawCaptureService(node)
            val manager =
                createManager(
                    nodes = listOf(node),
                    hostById = mapOf(node.hostId to host()),
                    messageSink = captureService,
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { _ ->
                            TraceForwardConnectionRunner { _, _ ->
                                flow {
                                    emit(dataPointsReply())
                                    awaitCancellation()
                                }
                            }
                        },
                )

            manager.start()
            waitUntil { captureService.latestDataPointSnapshot(nodeId) != null }

            manager.stopAndWait()

            assertThat(captureService.latestDataPointSnapshot(nodeId)).isNull()
            assertThat(captureService.recentTraceObjectBatches(nodeId)).isEmpty()
        }

    @Test
    fun directStopShutsDownActiveConnections() =
        runBlocking {
            val attempts = AtomicInteger(0)
            val closed = AtomicReference(false)
            val manager =
                createManager(
                    nodes = listOf(coreNode()),
                    hostById = mapOf(1L to host()),
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { _ ->
                            TraceForwardConnectionRunner { _, _ ->
                                flow {
                                    attempts.incrementAndGet()
                                    try {
                                        awaitCancellation()
                                    } finally {
                                        closed.set(true)
                                    }
                                }
                            }
                        },
                )

            manager.start()
            waitUntil { attempts.get() == 1 }
            manager.stop()
            waitUntil { !manager.isRunning() }

            assertThat(closed.get()).isTrue()
            assertThat(manager.managedNodeIds()).isEmpty()
        }

    @Test
    fun ineligibleNodesNeverOpenTracingConnections() =
        runBlocking {
            val attempts = AtomicInteger(0)
            val manager =
                createManager(
                    nodes = listOf(
                        coreNode(type = "pool", tracingPort = 12791, id = 2L),
                        coreNode(tracingPort = null, id = 3L),
                    ),
                    hostById = mapOf(2L to host(), 3L to host()),
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { _ ->
                            TraceForwardConnectionRunner { _, _ ->
                                flow {
                                    attempts.incrementAndGet()
                                }
                            }
                        },
                )

            manager.start()
            Thread.sleep(100)

            assertThat(attempts.get()).isEqualTo(0)
            assertThat(manager.managedNodeIds()).isEmpty()

            manager.stopAndWait()
        }

    @Test
    fun nodesMissingNetworkMagicAreSkipped() =
        runBlocking {
            val attempts = AtomicInteger(0)
            val node = coreNode()
            val manager =
                createManager(
                    nodes = listOf(node),
                    hostById = mapOf(node.hostId to host()),
                    shelleyGenesisFileByNodeId = mapOf(requireNotNull(node.id) to shelleyGenesisFile(networkMagic = null)),
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { _ ->
                            TraceForwardConnectionRunner { _, _ ->
                                flow {
                                    attempts.incrementAndGet()
                                }
                            }
                        },
                )

            manager.start()
            Thread.sleep(100)

            assertThat(attempts.get()).isEqualTo(0)
            assertThat(manager.managedNodeIds()).isEmpty()

            manager.stopAndWait()
        }

    @Test
    fun relayNodesWithTracingPortsOpenTracingConnections() =
        runBlocking {
            val attempts = AtomicInteger(0)
            val traceObjectsEnabled = AtomicReference<Boolean?>(null)
            val relayNode = coreNode(type = "relay", tracingPort = 12790)
            val relayNodeId = requireNotNull(relayNode.id)
            val manager =
                createManager(
                    nodes = listOf(relayNode),
                    hostById = mapOf(relayNode.hostId to host()),
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { target ->
                            traceObjectsEnabled.set(target.enableTraceObjects)
                            TraceForwardConnectionRunner { _, _ ->
                                flow {
                                    attempts.incrementAndGet()
                                    awaitCancellation()
                                }
                            }
                        },
                )

            manager.start()
            waitUntil { attempts.get() == 1 }

            assertThat(manager.managedNodeIds()).containsExactly(relayNodeId)
            assertThat(traceObjectsEnabled.get()).isFalse()

            manager.stopAndWait()
        }

    @Test
    fun reconnectInitiatesFreshStreamCollectionAndCapturesRecoveredMessages() =
        runBlocking {
            val node = coreNode()
            val nodeId = requireNotNull(node.id)
            val captureService = createRawCaptureService(node)
            val collections = AtomicInteger(0)
            val stream =
                flow {
                    when (collections.incrementAndGet()) {
                        1 -> {
                            emit(
                                TraceForwardMessage.MetricsReply(
                                    metrics = mapOf("counter" to TracingRawMetricValue.Counter(1)),
                                    rawJson = "metrics-1",
                                )
                            )
                            throw IOException("socket dropped")
                        }

                        else -> {
                            emit(
                                TraceForwardMessage.MetricsReply(
                                    metrics = mapOf("counter" to TracingRawMetricValue.Counter(42)),
                                    rawJson = "metrics-2",
                                )
                            )
                            awaitCancellation()
                        }
                    }
                }
            val manager =
                createManager(
                    nodes = listOf(node),
                    hostById = mapOf(node.hostId to host()),
                    reconnectDelayMillis = 50L,
                    messageSink = captureService,
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { _ ->
                            TraceForwardConnectionRunner { _, _ -> stream }
                        },
                )

            manager.start()
            waitUntil {
                collections.get() >= 2 &&
                    captureService.latestMetricSnapshot(nodeId)?.metrics?.get("counter") == TracingRawMetricValue.Counter(42)
            }

            assertThat(collections.get()).isEqualTo(2)
            assertThat(captureService.latestMetricSnapshot(nodeId)?.rawJson).isEqualTo("metrics-2")

            manager.stopAndWait()
        }

    private fun createManager(
        nodes: List<Node>,
        hostById: Map<Long, Host>,
        nodesChannel: MutableSharedFlow<Node> = MutableSharedFlow(extraBufferCapacity = 8),
        reconnectDelayMillis: Long = 50L,
        shelleyGenesisFileByNodeId: Map<Long, File> = emptyMap(),
        connectionRunnerFactory: TraceForwardConnectionRunnerFactory = SocketTraceForwardConnectionRunnerFactory(),
        messageSink: TracingRawCaptureService = createRawCaptureService(coreNode()),
    ): TracingConnectionManager {
        val nodeRepository = mockk<NodeRepository>()
        val hostRepository = mockk<HostRepository>()
        val fileRepository = mockk<FileRepository>()

        every { nodeRepository.findAll() } returns nodes
        hostById.forEach { (configuredHostId, host) ->
            every { hostRepository.findById(configuredHostId) } returns Optional.of(host)
        }
        nodes.forEach { node ->
            every { fileRepository.findById(node.genesisShelleyFileId) } returns
                Optional.of(shelleyGenesisFileByNodeId[requireNotNull(node.id)] ?: shelleyGenesisFile())
        }

        return TracingConnectionManager(
            nodeRepository = nodeRepository,
            hostRepository = hostRepository,
            fileRepository = fileRepository,
            jsonMapper = jsonMapper,
            nodesChannel = nodesChannel,
            connectionRunnerFactory = connectionRunnerFactory,
            messageSink = messageSink,
            tracingRuntimeProfiler = tracingRuntimeProfiler,
            reconnectDelayMillis = reconnectDelayMillis,
        )
    }

    private fun createRawCaptureService(node: Node): TracingRawCaptureService {
        val nodeId = requireNotNull(node.id)
        val nodeRepository = mockk<NodeRepository>()
        val hostRepository = mockk<HostRepository>()
        val blockService = mockk<TracingBlockPersistenceService>(relaxed = true)
        every { nodeRepository.findById(nodeId) } returns Optional.of(node)
        every { hostRepository.findById(node.hostId) } returns Optional.of(host())
        return TracingRawCaptureService(
            tracingBlockMessageSink =
                TracingBlockMessageSink(
                    nodeRepository = nodeRepository,
                    hostRepository = hostRepository,
                    tracingBlockPersistenceService = blockService,
                    tracingRuntimeProfiler = tracingRuntimeProfiler,
                ),
            tracingRuntimeProfiler = tracingRuntimeProfiler,
        )
    }

    private fun shelleyGenesisFile(networkMagic: Long? = 764_824_073L) =
        File(
            id = 2L,
            name = "shelley.json",
            content =
                if (networkMagic == null) {
                    """{"activeSlotsCoeff":0.05,"networkId":"mainnet","slotLength":1,"epochLength":432000,"slotsPerKESPeriod":129600,"systemStart":"2017-09-23T21:44:51Z","maxKESEvolutions":62}"""
                } else {
                    """{"activeSlotsCoeff":0.05,"networkId":"mainnet","networkMagic":$networkMagic,"slotLength":1,"epochLength":432000,"slotsPerKESPeriod":129600,"systemStart":"2017-09-23T21:44:51Z","maxKESEvolutions":62}"""
                },
        )

    private fun dataPointsReply() =
        TraceForwardMessage.DataPointsReply(
            com.google.iot.cbor.CborArray.create().apply {
                add(
                    com.google.iot.cbor.CborArray.create().apply {
                        add(
                            com.google.iot.cbor.CborTextString
                                .create("NodeInfo")
                        )
                        add(
                            com.google.iot.cbor.CborArray
                                .create()
                        )
                    }
                )
            }
        )

    private fun traceObjectsReply() =
        TraceForwardMessage.TraceObjectsReply(
            com.google.iot.cbor.CborArray.create().apply {
                add(
                    com.google.iot.cbor.CborTextString
                        .create("{\"at\":\"2026-05-19T00:54:58.004191817Z\",\"ns\":\"Forge.Loop.AdoptedBlock\",\"data\":{\"kind\":\"TraceAdoptedBlock\",\"slot\":1,\"blockHash\":\"abc\"},\"host\":\"host\"}")
                )
            }
        )

    private fun coreNode(
        id: Long = 1L,
        type: String = "core",
        tracingPort: Int? = 12790,
        hostId: Long = 1L,
    ) = Node(
        id = id,
        hostId = hostId,
        color = "#123456",
        type = type,
        processorThreads = 1,
        name = "core-a",
        listen = "0.0.0.0",
        port = 3001,
        promPort = 12789,
        tracingHost = "0.0.0.0",
        genesisByronFileId = 1L,
        genesisShelleyFileId = 2L,
        genesisAlonzoFileId = 3L,
        genesisConwayFileId = 4L,
        configFileId = 5L,
        isDefault = false,
        tracingPort = tracingPort,
    )

    private fun host() =
        Host(
            id = 1L,
            type = "remote",
            cardanoCliPath = "/usr/bin/cardano-cli",
            cardanoNodePath = "/usr/bin/cardano-node",
            hostname = "127.0.0.1",
            sshUser = "westbam",
            sshPemPath = "/tmp/key.pem",
            nodeHomePath = "/srv/cardano",
        )

    private fun waitUntil(
        timeoutMillis: Long = 2_000L,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000
        while (System.nanoTime() < deadline) {
            if (condition()) {
                return
            }
            Thread.sleep(10)
        }

        check(condition()) { "Timed out waiting for test condition" }
    }
}
