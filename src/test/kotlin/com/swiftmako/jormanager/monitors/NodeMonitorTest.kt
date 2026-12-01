package com.swiftmako.jormanager.monitors

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.model.NodeStats
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.ChainRepository
import com.swiftmako.jormanager.spring.config.Configuration
import com.swiftmako.jormanager.tracing.TraceForwardMessage
import com.swiftmako.jormanager.tracing.TracingDashboardSignalService
import com.swiftmako.jormanager.tracing.TracingRawMetricSnapshot
import com.swiftmako.jormanager.tracing.TracingRawMetricValue
import com.swiftmako.jormanager.tracing.TracingMetricDecoder
import com.swiftmako.jormanager.tracing.TracingRawCaptureService
import com.swiftmako.jormanager.tracing.fixtures.TraceForwardFixtures
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.ByteArrayInputStream
import java.time.Duration
import java.time.Instant
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.messaging.simp.SimpMessagingTemplate

class NodeMonitorTest {
    private val moshi = Configuration().getMoshi()
    private val shelleyGenesisAdapter = moshi.adapter(GenesisShelley::class.java)
    private val tracingRuntimeProfiler = com.swiftmako.jormanager.tracing
        .TracingRuntimeProfiler()

    @Test
    fun startSelfSeedsEligibleCoreNodesAndPublishesGroupedNodeStats() =
        runBlocking {
            val coreNode = node(isDefault = true)
            val latestNodeStats = AtomicReference<NodeStats>(null)
            val sentMessages = CopyOnWriteArrayList<Pair<String, SocketResponse.Success<*>>>()
            val rawCapture = rawCaptureService(coreNode)
            val monitor =
                createMonitor(
                    nodes = listOf(coreNode),
                    latestNodeStats = latestNodeStats,
                    tracingRawCaptureService = rawCapture,
                    onSend = { destination, payload ->
                        sentMessages += destination to payload
                    },
                )

            rawCapture.onMessage(coreNode.id!!, TraceForwardFixtures.pinnedNodeStateReply().toDataPointsReply())
            monitor.start()
            waitUntil {
                latestNodeStats.get()?.blockHeight == 7_403_221L && sentMessages.isNotEmpty()
            }
            monitor.stopAndWait()

            assertThat(latestNodeStats.get()?.slot).isEqualTo(7_403_221L)
            val (destination, payload) = sentMessages.last()
            assertThat(destination).isEqualTo("/topic/messages")
            assertThat(payload.type).isEqualTo("nodestats")
            @Suppress("UNCHECKED_CAST")
            val nodeStatsEvents = payload.data as List<NodeStats>
            assertThat(nodeStatsEvents).isNotEmpty()
            assertThat(nodeStatsEvents.last()).isEqualTo(
                NodeStats(
                    isDefault = true,
                    timestamp = nodeStatsEvents.last().timestamp,
                    nodeName = coreNode.name,
                    color = coreNode.color,
                    peers = 12,
                    incomingPeers = 7,
                    blockHeight = 7_403_221L,
                    remainingKESPeriods = 36,
                    epoch = 490L,
                    slot = 7_403_221L,
                    slotInEpoch = 321L,
                    txsProcessed = 123_456L,
                    epochLength = 432_000L,
                )
            )
        }

    @Test
    fun nodeStateFailurePublishesNullValuedFallback() =
        runBlocking {
            val coreNode = node(isDefault = true)
            val sentMessages = CopyOnWriteArrayList<SocketResponse.Success<*>>()
            val rawCapture = rawCaptureService(coreNode)
            val monitor =
                createMonitor(
                    nodes = listOf(coreNode),
                    tracingRawCaptureService = rawCapture,
                    onSend = { _, payload -> sentMessages += payload },
                )

            monitor.start()
            waitUntil { sentMessages.isNotEmpty() }
            monitor.stopAndWait()

            @Suppress("UNCHECKED_CAST")
            val nodeStatsEvents = sentMessages.last().data as List<NodeStats>
            assertThat(nodeStatsEvents.last()).isEqualTo(
                NodeStats(
                    isDefault = true,
                    timestamp = nodeStatsEvents.last().timestamp,
                    nodeName = coreNode.name,
                    color = coreNode.color,
                    peers = null,
                    incomingPeers = null,
                    blockHeight = null,
                    remainingKESPeriods = null,
                    epoch = null,
                    slot = null,
                    slotInEpoch = null,
                    txsProcessed = null,
                    epochLength = 432_000L,
                )
            )
        }

    @Test
    fun staleRawSnapshotPublishesNullValuedFallback() =
        runBlocking {
            val coreNode = node(isDefault = true)
            val coreNodeId = requireNotNull(coreNode.id)
            val sentMessages = CopyOnWriteArrayList<SocketResponse.Success<*>>()
            val rawCapture = rawCaptureService(coreNode)
            rawCapture.recordDataPointSnapshotForTest(
                nodeId = coreNodeId,
                snapshot =
                    com.swiftmako.jormanager.tracing.TracingRawDataPointSnapshot(
                        nodeId = coreNodeId,
                        capturedAt = Instant.now().minusSeconds(60),
                        dataPoints = TraceForwardFixtures.pinnedNodeStateReply().toDataPointsReply().dataPoints,
                    ),
            )
            val monitor =
                createMonitor(
                    nodes = listOf(coreNode),
                    tracingRawCaptureService = rawCapture,
                    onSend = { _, payload -> sentMessages += payload },
                )

            monitor.start()
            waitUntil { sentMessages.isNotEmpty() }
            monitor.stopAndWait()

            @Suppress("UNCHECKED_CAST")
            val nodeStatsEvents = sentMessages.last().data as List<NodeStats>
            assertThat(nodeStatsEvents.last().blockHeight).isNull()
            assertThat(nodeStatsEvents.last().slot).isNull()
        }

    @Test
    fun defaultRelayDoesNotRefreshLatestNodeStats() =
        runBlocking {
            val defaultRelay = node(id = 1L, name = "relay-a", type = "relay", isDefault = true, tracingPort = null)
            val coreNode = node(id = 2L, name = "core-a", isDefault = false)
            val coreNodeId = requireNotNull(coreNode.id)
            val latestNodeStats = AtomicReference(
                NodeStats(
                    isDefault = true,
                    timestamp = 1L,
                    nodeName = "old-default",
                    color = "#000000",
                    peers = 1,
                    incomingPeers = 1,
                    blockHeight = 1L,
                    remainingKESPeriods = 1,
                    epoch = 1L,
                    slot = 1L,
                    slotInEpoch = 1L,
                    txsProcessed = 1L,
                    epochLength = 432_000L,
                )
            )
            val rawCapture = rawCaptureService(coreNode)
            val monitor =
                createMonitor(
                    nodes = listOf(defaultRelay, coreNode),
                    latestNodeStats = latestNodeStats,
                    tracingRawCaptureService = rawCapture,
                )

            rawCapture.onMessage(coreNodeId, TraceForwardFixtures.pinnedNodeStateReply().toDataPointsReply())
            monitor.start()
            waitUntil { latestNodeStats.get()?.nodeName == "old-default" }
            monitor.stopAndWait()

            assertThat(latestNodeStats.get()?.nodeName).isEqualTo("old-default")
        }

    @Test
    fun tracedRelayPublishesNodeStats() =
        runBlocking {
            val relayNode = node(id = 1L, name = "relay-a", type = "relay", tracingPort = 12790)
            val relayNodeId = requireNotNull(relayNode.id)
            val sentMessages = CopyOnWriteArrayList<SocketResponse.Success<*>>()
            val rawCapture = rawCaptureService(relayNode)
            val monitor =
                createMonitor(
                    nodes = listOf(relayNode),
                    tracingRawCaptureService = rawCapture,
                    onSend = { _, payload -> sentMessages += payload },
                )

            rawCapture.onMessage(relayNodeId, TraceForwardFixtures.pinnedNodeStateReply().toDataPointsReply())
            monitor.start()
            waitUntil { sentMessages.isNotEmpty() }
            monitor.stopAndWait()

            @Suppress("UNCHECKED_CAST")
            val nodeStatsEvents = sentMessages.last().data as List<NodeStats>
            assertThat(nodeStatsEvents.last().nodeName).isEqualTo("relay-a")
            assertThat(nodeStatsEvents.last().blockHeight).isEqualTo(7_403_221L)
            assertThat(nodeStatsEvents.last().remainingKESPeriods).isNull()
        }

    @Test
    fun expiredCoreRetainsZeroKesPeriodsWhileRelayEmitsNull() =
        runBlocking {
            val coreNode = node(id = 1L, name = "alpha-core", type = "core", isDefault = true, tracingPort = 12790)
            val relayNode = node(id = 2L, name = "gamma-relay", type = "relay", isDefault = false, tracingPort = 12791)
            val sentMessages = CopyOnWriteArrayList<SocketResponse.Success<*>>()
            val rawCapture =
                TracingRawCaptureService(
                    tracingBlockMessageSink = mockk(relaxed = true),
                    tracingRuntimeProfiler = tracingRuntimeProfiler,
                )
            rawCapture.recordMetricSnapshotForTest(
                1L,
                metricSnapshot(nodeId = 1L, remainingKesPeriods = 0L),
            )
            rawCapture.onMessage(2L, TraceForwardFixtures.pinnedNodeStateReply().toDataPointsReply())

            val monitor =
                createMonitor(
                    nodes = listOf(coreNode, relayNode),
                    tracingRawCaptureService = rawCapture,
                    onSend = { _, payload -> sentMessages += payload },
                )

            monitor.start()
            waitUntil {
                val allEvents =
                    sentMessages
                        .filter { it.type == "nodestats" }
                        .flatMap {
                            @Suppress("UNCHECKED_CAST")
                            it.data as List<NodeStats>
                        }
                allEvents.any { it.nodeName == "alpha-core" } && allEvents.any { it.nodeName == "gamma-relay" }
            }
            monitor.stopAndWait()

            val allEvents =
                sentMessages
                    .filter { it.type == "nodestats" }
                    .flatMap {
                        @Suppress("UNCHECKED_CAST")
                        it.data as List<NodeStats>
                    }
            val coreStats = allEvents.last { it.nodeName == "alpha-core" }
            val relayStats = allEvents.last { it.nodeName == "gamma-relay" }
            assertThat(coreStats.remainingKESPeriods).isEqualTo(0)
            assertThat(relayStats.remainingKESPeriods).isNull()
        }

    @Test
    fun kesPendingRestartRemainsUntilPostRestartLiveKesAlignsWithExpiry() =
        runBlocking {
            val futureExpirySec = (System.currentTimeMillis() / 1000L) + 62L * 129_600L
            val coreNode = node(id = 1L, name = "beta-core", type = "core", isDefault = true).copy(kesExpireTimeSec = futureExpirySec)
            val pendingIds = ConcurrentHashMap.newKeySet<Long>().apply { add(1L) }
            val sentMessages = CopyOnWriteArrayList<SocketResponse.Success<*>>()
            val rawCapture = rawCaptureService(coreNode)
            val monitor =
                createMonitor(
                    nodes = listOf(coreNode),
                    tracingRawCaptureService = rawCapture,
                    kesPendingRestartNodeIds = pendingIds,
                    onSend = { _, payload -> sentMessages += payload },
                )

            rawCapture.recordMetricSnapshotForTest(
                1L,
                metricSnapshot(nodeId = 1L, remainingKesPeriods = 2L),
            )
            monitor.start()
            waitUntil { sentMessages.any { it.type == "nodestats" } }
            assertThat(pendingIds).contains(1L)
            assertThat(sentMessages.none { it.type == "nodes" }).isTrue()

            rawCapture.clearNode(1L)
            val countBeforeNull = sentMessages.count { it.type == "nodestats" }
            waitUntil {
                sentMessages.count { it.type == "nodestats" } > countBeforeNull &&
                    sentMessages
                        .filter { it.type == "nodestats" }
                        .flatMap {
                            @Suppress("UNCHECKED_CAST")
                            it.data as List<NodeStats>
                        }.any { it.blockHeight == null }
            }
            assertThat(pendingIds).contains(1L)

            rawCapture.recordMetricSnapshotForTest(
                1L,
                metricSnapshot(nodeId = 1L, remainingKesPeriods = 62L),
            )
            waitUntil { 1L !in pendingIds && sentMessages.any { it.type == "nodes" } }
            monitor.stopAndWait()

            @Suppress("UNCHECKED_CAST")
            val broadcastNodes = sentMessages.last { it.type == "nodes" }.data as List<Node>
            assertThat(broadcastNodes.single().kesPendingRestart).isFalse()
        }

    @Test
    fun freshProtocol1MetricsWinOverDatapointsForOverlappingFields() =
        runBlocking {
            val coreNode = node(isDefault = true)
            val coreNodeId = requireNotNull(coreNode.id)
            val latestNodeStats = AtomicReference<NodeStats>(null)
            val rawCapture = rawCaptureService(coreNode)
            val monitor =
                createMonitor(
                    nodes = listOf(coreNode),
                    latestNodeStats = latestNodeStats,
                    tracingRawCaptureService = rawCapture,
                )

            rawCapture.recordMetricSnapshotForTest(
                coreNodeId,
                metricSnapshot(
                    nodeId = coreNodeId,
                    blockNum = 8_888_888L,
                    slotNum = 8_888_889L,
                    slotInEpoch = 222L,
                    epoch = 500L,
                    remainingKesPeriods = 40L,
                    txsProcessedNum = 999_999L,
                )
            )
            rawCapture.onMessage(coreNodeId, TraceForwardFixtures.pinnedNodeStateReply().toDataPointsReply())
            monitor.start()
            waitUntil { latestNodeStats.get()?.blockHeight == 8_888_888L }
            monitor.stopAndWait()

            assertThat(latestNodeStats.get()?.blockHeight).isEqualTo(8_888_888L)
            assertThat(latestNodeStats.get()?.slot).isEqualTo(8_888_889L)
            assertThat(latestNodeStats.get()?.slotInEpoch).isEqualTo(222L)
            assertThat(latestNodeStats.get()?.epoch).isEqualTo(500L)
            assertThat(latestNodeStats.get()?.remainingKESPeriods).isEqualTo(40)
            assertThat(latestNodeStats.get()?.txsProcessed).isEqualTo(999_999L)
            assertThat(latestNodeStats.get()?.peers).isEqualTo(12)
            assertThat(latestNodeStats.get()?.incomingPeers).isEqualTo(7)
        }

    @Test
    fun staleProtocol1MetricsRemainUsable() =
        runBlocking {
            val coreNode = node(isDefault = true)
            val coreNodeId = requireNotNull(coreNode.id)
            val latestNodeStats = AtomicReference<NodeStats>(null)
            val rawCapture = rawCaptureService(coreNode)
            val monitor =
                createMonitor(
                    nodes = listOf(coreNode),
                    latestNodeStats = latestNodeStats,
                    tracingRawCaptureService = rawCapture,
                )

            rawCapture.recordMetricSnapshotForTest(
                coreNodeId,
                metricSnapshot(
                    nodeId = coreNodeId,
                    blockNum = 8_888_888L,
                    capturedAt = Instant.now().minusSeconds(60),
                )
            )
            rawCapture.onMessage(coreNodeId, TraceForwardFixtures.pinnedNodeStateReply().toDataPointsReply())
            monitor.start()
            waitUntil { latestNodeStats.get()?.blockHeight == 8_888_888L }
            monitor.stopAndWait()

            assertThat(latestNodeStats.get()?.blockHeight).isEqualTo(8_888_888L)
            assertThat(latestNodeStats.get()?.remainingKESPeriods).isEqualTo(36)
        }

    @Test
    fun protocol3ExtractorBackedDatapointsStillDriveFallbackStats() =
        runBlocking {
            val coreNode = node(isDefault = true)
            val coreNodeId = requireNotNull(coreNode.id)
            val latestNodeStats = AtomicReference<NodeStats>(null)
            val rawCapture = rawCaptureService(coreNode)
            val monitor =
                createMonitor(
                    nodes = listOf(coreNode),
                    latestNodeStats = latestNodeStats,
                    tracingRawCaptureService = rawCapture,
                )

            rawCapture.onMessage(coreNodeId, TraceForwardFixtures.pinnedNodeStateWithStartupReply().toDataPointsReply())
            monitor.start()
            waitUntil { latestNodeStats.get()?.blockHeight == 7_403_221L }
            monitor.stopAndWait()

            assertThat(latestNodeStats.get()?.blockHeight).isEqualTo(7_403_221L)
            assertThat(latestNodeStats.get()?.slot).isEqualTo(7_403_221L)
            assertThat(latestNodeStats.get()?.remainingKESPeriods).isEqualTo(36)
        }

    @Test
    fun incompleteProtocol1MetricsStillPublishUsableNodeStats() =
        runBlocking {
            val coreNode = node(isDefault = true)
            val coreNodeId = requireNotNull(coreNode.id)
            val latestNodeStats = AtomicReference<NodeStats>(null)
            val rawCapture = rawCaptureService(coreNode)
            val monitor =
                createMonitor(
                    nodes = listOf(coreNode),
                    latestNodeStats = latestNodeStats,
                    tracingRawCaptureService = rawCapture,
                )

            rawCapture.recordMetricSnapshotForTest(
                coreNodeId,
                metricSnapshot(
                    nodeId = coreNodeId,
                    metrics =
                        fullProtocol1MetricMap(
                            blockNum = 8_888_888L,
                            txsProcessedNum = null,
                        )
                )
            )
            rawCapture.onMessage(coreNodeId, TraceForwardFixtures.pinnedNodeStateReply().toDataPointsReply())
            monitor.start()
            waitUntil { latestNodeStats.get()?.blockHeight == 8_888_888L }
            monitor.stopAndWait()

            assertThat(latestNodeStats.get()?.blockHeight).isEqualTo(8_888_888L)
            assertThat(latestNodeStats.get()?.txsProcessed).isEqualTo(0L)
            assertThat(latestNodeStats.get()?.remainingKESPeriods).isEqualTo(36)
        }

    @Test
    fun startDoesNotRewriteTracingSettings() =
        runBlocking {
            val existingNode =
                node(
                    id = 1L,
                    name = "relay-a",
                    type = "relay",
                    isDefault = true,
                    tracingPort = 12795,
                ).copy(tracingHost = "127.0.0.1")
            val nodeRepository = mockk<NodeRepository>(relaxed = true)
            val monitor =
                createMonitor(
                    nodes = listOf(existingNode),
                    nodeRepositoryOverride = nodeRepository,
                    tracingRawCaptureService = rawCaptureService(existingNode),
                )

            monitor.start()
            monitor.stopAndWait()

            verify(exactly = 0) { nodeRepository.save(any()) }
        }

    private fun createMonitor(
        nodes: List<Node>,
        tracingRawCaptureService: TracingRawCaptureService,
        latestNodeStats: AtomicReference<NodeStats> = AtomicReference(null),
        nodeRepositoryOverride: NodeRepository? = null,
        kesPendingRestartNodeIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
        onSend: (String, SocketResponse.Success<*>) -> Unit = { _, _ -> },
    ): NodeMonitor {
        val hostRepository = mockk<HostRepository>()
        val nodeRepository = nodeRepositoryOverride ?: mockk<NodeRepository>()
        val fileRepository = mockk<FileRepository>()
        val chainRepository = mockk<ChainRepository>()
        val webSocketTemplate = mockk<SimpMessagingTemplate>(relaxed = true)
        val nodesById = nodes.associateBy { it.id!! }
        val hostsById = nodes.associate { it.hostId to host(it.hostId) }
        val genesisFile = genesisShelleyFile()
        val defaultNode = nodes.firstOrNull(Node::isDefault)

        every { nodeRepository.findAll() } returns nodes
        every { nodeRepository.findDefault() } returns defaultNode
        every { chainRepository.findTipBlockNumber() } returns 7_403_221L
        nodesById.forEach { (id, node) ->
            every { nodeRepository.findById(id) } returns Optional.of(node)
        }
        hostsById.forEach { (id, host) ->
            every { hostRepository.findById(id) } returns Optional.of(host)
        }
        every { fileRepository.findById(any()) } returns Optional.of(genesisFile)
        every { webSocketTemplate.convertAndSend(any<String>(), any<SocketResponse.Success<*>>()) } answers {
            @Suppress("UNCHECKED_CAST")
            onSend(firstArg(), secondArg() as SocketResponse.Success<*>)
        }

        return NodeMonitor(
            hostRepository = hostRepository,
            nodeRepository = nodeRepository,
            fileRepository = fileRepository,
            chainRepository = chainRepository,
            cardanoRepository = mockk(relaxed = true),
            webSocketTemplate = webSocketTemplate,
            shelleyGenesisAdapter = shelleyGenesisAdapter,
            moshi = moshi,
            nodesChannel = MutableSharedFlow(extraBufferCapacity = 8),
            latestNodeStats = latestNodeStats,
            tracingDashboardSignalService = TracingDashboardSignalService(tracingRawCaptureService, tracingRuntimeProfiler),
            startupDelayMillis = 0L,
            sampleIntervalMillis = 50L,
            publishDelayMillis = 10L,
            rawSnapshotMaxAge = Duration.ofSeconds(15),
            kesPendingRestartNodeIds = kesPendingRestartNodeIds,
        )
    }

    private fun ByteArray.toDataPointsReply(): TraceForwardMessage.DataPointsReply =
        ByteArrayInputStream(this).use { input ->
            val payload = com.google.iot.cbor.CborReader
                .createFromInputStream(input)
                .readDataItem() as com.google.iot.cbor.CborArray
            TraceForwardMessage.DataPointsReply(payload.elementAt(1) as com.google.iot.cbor.CborArray)
        }

    private fun ByteArray.toTraceObjectsReply(): TraceForwardMessage.TraceObjectsReply =
        ByteArrayInputStream(this).use { input ->
            val payload = com.google.iot.cbor.CborReader
                .createFromInputStream(input)
                .readDataItem() as com.google.iot.cbor.CborArray
            TraceForwardMessage.TraceObjectsReply(payload.elementAt(1) as com.google.iot.cbor.CborArray)
        }

    private fun rawCaptureService(node: Node): TracingRawCaptureService =
        requireNotNull(node.id).let { nodeId ->
            TracingRawCaptureService(
                tracingBlockMessageSink =
                    com.swiftmako.jormanager.tracing.TracingBlockMessageSink(
                        nodeRepository = mockk<NodeRepository>().apply {
                            every { findById(nodeId) } returns Optional.of(node)
                        },
                        hostRepository = mockk<HostRepository>().apply {
                            every { findById(node.hostId) } returns Optional.of(host(node.hostId))
                        },
                        tracingBlockPersistenceService = mockk(relaxed = true),
                        tracingRuntimeProfiler = tracingRuntimeProfiler,
                    ),
                tracingRuntimeProfiler = tracingRuntimeProfiler,
            )
        }

    private fun metricSnapshot(
        nodeId: Long,
        blockNum: Long = 7_403_221L,
        slotNum: Long = 7_403_221L,
        slotInEpoch: Long = 321L,
        epoch: Long = 490L,
        remainingKesPeriods: Long = 36L,
        txsProcessedNum: Long? = 123_456L,
        capturedAt: Instant = Instant.now(),
        metrics: Map<String, TracingRawMetricValue> =
            fullProtocol1MetricMap(
                blockNum = blockNum,
                slotNum = slotNum,
                slotInEpoch = slotInEpoch,
                epoch = epoch,
                remainingKesPeriods = remainingKesPeriods,
                txsProcessedNum = txsProcessedNum,
            ),
    ) = TracingRawMetricSnapshot(
        nodeId = nodeId,
        capturedAt = capturedAt,
        metrics = metrics,
        rawJson = "metrics",
    )

    private fun fullProtocol1MetricMap(
        blockNum: Long = 7_403_221L,
        slotNum: Long = 7_403_221L,
        slotInEpoch: Long = 321L,
        epoch: Long = 490L,
        remainingKesPeriods: Long = 36L,
        txsProcessedNum: Long? = 123_456L,
    ): Map<String, TracingRawMetricValue> =
        buildMap {
            put(TracingMetricDecoder.BLOCK_NUM, TracingRawMetricValue.IntGauge(blockNum))
            put(TracingMetricDecoder.SLOT_NUM, TracingRawMetricValue.IntGauge(slotNum))
            put(TracingMetricDecoder.SLOT_IN_EPOCH, TracingRawMetricValue.IntGauge(slotInEpoch))
            put(TracingMetricDecoder.EPOCH, TracingRawMetricValue.IntGauge(epoch))
            put(TracingMetricDecoder.DENSITY, TracingRawMetricValue.Label("0.55"))
            put(TracingMetricDecoder.TIP_BLOCK, TracingRawMetricValue.Label("hash-123"))
            put(TracingMetricDecoder.FORGING_ENABLED, TracingRawMetricValue.IntGauge(1L))
            put(TracingMetricDecoder.FORGE_ABOUT_TO_LEAD, TracingRawMetricValue.Counter(2L))
            put(TracingMetricDecoder.FORGE_NODE_NOT_LEADER, TracingRawMetricValue.Counter(3L))
            put(TracingMetricDecoder.FORGE_NODE_IS_LEADER, TracingRawMetricValue.Counter(4L))
            put(TracingMetricDecoder.FORGED_SLOT_LAST, TracingRawMetricValue.IntGauge(slotNum))
            put(TracingMetricDecoder.FORGE_FORGED, TracingRawMetricValue.Counter(5L))
            put(TracingMetricDecoder.FORGE_ADOPTED, TracingRawMetricValue.Counter(6L))
            put(TracingMetricDecoder.OPERATIONAL_CERTIFICATE_START_KES_PERIOD, TracingRawMetricValue.IntGauge(10L))
            put(TracingMetricDecoder.OPERATIONAL_CERTIFICATE_EXPIRY_KES_PERIOD, TracingRawMetricValue.IntGauge(72L))
            put(TracingMetricDecoder.CURRENT_KES_PERIOD, TracingRawMetricValue.IntGauge(36L))
            put(TracingMetricDecoder.REMAINING_KES_PERIODS, TracingRawMetricValue.IntGauge(remainingKesPeriods))
            put(TracingMetricDecoder.TXS_IN_MEMPOOL, TracingRawMetricValue.IntGauge(8L))
            put(TracingMetricDecoder.MEMPOOL_BYTES, TracingRawMetricValue.IntGauge(9L))
            txsProcessedNum?.let {
                put(TracingMetricDecoder.TXS_PROCESSED_NUM, TracingRawMetricValue.Counter(it))
            }
            put(TracingMetricDecoder.TXS_SYNC_DURATION, TracingRawMetricValue.IntGauge(10L))
            put(TracingMetricDecoder.TXS_SYNC_DURATION_TOTAL, TracingRawMetricValue.Counter(11L))
            put(TracingMetricDecoder.TXS_MEMPOOL_TIMEOUT_SOFT, TracingRawMetricValue.Counter(12L))
        }

    private fun genesisShelleyFile() =
        File(
            id = 2L,
            name = "genesis-shelley.json",
            content =
                """
                {
                  "activeSlotsCoeff": 0.05,
                  "networkId": "Mainnet",
                  "networkMagic": 764824073,
                  "slotLength": 1,
                  "epochLength": 432000,
                  "slotsPerKESPeriod": 129600,
                  "systemStart": "2017-09-23T21:44:51Z",
                  "maxKESEvolutions": 62
                }
                """.trimIndent(),
        )

    private fun host(hostId: Long) =
        Host(
            id = hostId,
            type = "remote",
            cardanoCliPath = "/usr/bin/cardano-cli",
            cardanoNodePath = "/usr/bin/cardano-node",
            hostname = "127.0.0.1",
            sshUser = "westbam",
            sshPemPath = "/tmp/key.pem",
            nodeHomePath = "/srv/cardano",
        )

    private fun node(
        id: Long = 1L,
        name: String = "core-a",
        type: String = "core",
        isDefault: Boolean = false,
        tracingPort: Int? = 12790,
        promPort: Int = 12789,
    ) = Node(
        id = id,
        hostId = id,
        color = "#123456",
        type = type,
        processorThreads = 1,
        name = name,
        listen = "0.0.0.0",
        port = 3001,
        promPort = promPort,
        tracingHost = "0.0.0.0",
        genesisByronFileId = 1L,
        genesisShelleyFileId = 2L,
        genesisAlonzoFileId = 3L,
        genesisConwayFileId = 4L,
        configFileId = 5L,
        poolPledge = java.math.BigInteger.ONE,
        poolCost = java.math.BigInteger.ONE,
        poolMargin = "0.01",
        isDefault = isDefault,
        tracingPort = tracingPort,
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

    private suspend fun NodeMonitor.stopAndWait() {
        val stopped = AtomicReference(false)
        stop { stopped.set(true) }
        waitUntil(timeoutMillis = 5_000L) { stopped.get() }
    }
}
