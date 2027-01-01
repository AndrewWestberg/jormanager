package com.swiftmako.jormanager.tracing

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.controllers.utils.BlockUtils
import com.swiftmako.jormanager.entities.Block
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.BlockLeiosMetadata
import com.swiftmako.jormanager.model.BlockView
import com.swiftmako.jormanager.repositories.BlockRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.services.LeiosActivityService
import com.swiftmako.jormanager.spring.config.Configuration
import com.swiftmako.jormanager.tracing.fixtures.TraceForwardFixtures
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.util.Optional
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.messaging.simp.SimpMessagingTemplate
import technology.westberg.kotlinx.cbor.dsl.cborArray

class TracingBlockMessageSinkTest {
    private val jsonMapper = Configuration().getJsonMapper()
    private val tracingRuntimeProfiler = TracingRuntimeProfiler()

    @Test
    fun managerDeliveredTraceObjectsReplyPersistsCandidateBlock() =
        runBlocking {
            val node = coreNode()
            val host = host()
            val blockRepository = mockk<BlockRepository>()
            val fileRepository = mockk<FileRepository>()
            val nodeRepository = mockk<NodeRepository>()
            val hostRepository = mockk<HostRepository>()
            val blockUtils = mockk<BlockUtils>()
            val webSocketTemplate = mockk<SimpMessagingTemplate>(relaxed = true)
            val savedBlock = AtomicReference<Block?>(null)

            every { nodeRepository.findAll() } returns listOf(node)
            every { nodeRepository.findById(node.id!!) } returns Optional.of(node)
            every { hostRepository.findById(node.hostId) } returns Optional.of(host)
            every { fileRepository.findById(node.genesisByronFileId) } returns Optional.of(byronGenesisFile())
            every { fileRepository.findById(node.genesisShelleyFileId) } returns Optional.of(shelleyGenesisFile())
            every { blockUtils.getEpochAndSlot(any(), any(), 7_403_221L) } returns Pair(490L, 321L)
            every { blockUtils.slotToTimestamp(any(), any(), 7_403_221L) } returns "2026-05-12T12:00:00.000 AM UTC"
            every { blockRepository.findBySlot(7_403_221L) } returns emptyList()
            every { blockRepository.save(any()) } answers {
                firstArg<Block>().also { savedBlock.set(it) }
            }

            val sink =
                TracingBlockMessageSink(
                    nodeRepository = nodeRepository,
                    hostRepository = hostRepository,
                    tracingBlockPersistenceService =
                        TracingBlockPersistenceService(
                            blockRepository = blockRepository,
                            fileRepository = fileRepository,
                            webSocketTemplate = webSocketTemplate,
                            blockUtils = blockUtils,
                            jsonMapper = jsonMapper,
                        ),
                    tracingRuntimeProfiler = tracingRuntimeProfiler,
                )
            val rawCaptureService = TracingRawCaptureService(sink, tracingRuntimeProfiler)
            val manager =
                TracingConnectionManager(
                    nodeRepository = nodeRepository,
                    hostRepository = hostRepository,
                    fileRepository = fileRepository,
                    jsonMapper = jsonMapper,
                    nodesChannel = MutableSharedFlow(extraBufferCapacity = 8),
                    connectionRunnerFactory =
                        TraceForwardConnectionRunnerFactory { _ ->
                            TraceForwardConnectionRunner { _, _ ->
                                flow {
                                    emit(adoptedBlockReply())
                                    awaitCancellation()
                                }
                            }
                        },
                    messageSink = rawCaptureService,
                    tracingRuntimeProfiler = tracingRuntimeProfiler,
                    reconnectDelayMillis = 50L,
                )

            manager.start()
            waitUntil { savedBlock.get() != null }
            manager.stopAndWait()

            assertThat(savedBlock.get()).isEqualTo(
                Block(
                    at = "2026-05-12T12:00:00.000 AM UTC",
                    pool = "---",
                    host = host.hostname,
                    slot = 7_403_221L,
                    epoch = 490L,
                    slotInEpoch = 321L,
                    hash = "6dc4f778bf6ff15f8f3c7c3d98e6c6c8321df6e3e97e2cb7f1f1d6ca0b5c4abc",
                    status = "completed",
                )
            )
            verify { webSocketTemplate.convertAndSend("/topic/messages", any<SocketResponse.Success<BlockView>>()) }
        }

    @Test
    fun forgedBlockTracePersistsCreatedCandidateBlockImmediately() =
        runBlocking {
            val node = coreNode()
            val host = host()
            val blockRepository = mockk<BlockRepository>()
            val fileRepository = mockk<FileRepository>()
            val nodeRepository = mockk<NodeRepository>()
            val hostRepository = mockk<HostRepository>()
            val blockUtils = mockk<BlockUtils>()
            val webSocketTemplate = mockk<SimpMessagingTemplate>(relaxed = true)
            val savedBlock = AtomicReference<Block?>(null)

            every { nodeRepository.findById(node.id!!) } returns Optional.of(node)
            every { hostRepository.findById(node.hostId) } returns Optional.of(host)
            every { fileRepository.findById(node.genesisByronFileId) } returns Optional.of(byronGenesisFile())
            every { fileRepository.findById(node.genesisShelleyFileId) } returns Optional.of(shelleyGenesisFile())
            every { blockUtils.getEpochAndSlot(any(), any(), 7_403_221L) } returns Pair(490L, 321L)
            every { blockUtils.slotToTimestamp(any(), any(), 7_403_221L) } returns "2026-05-12T12:00:00.000 AM UTC"
            every { blockRepository.findBySlot(7_403_221L) } returns emptyList()
            every { blockRepository.save(any()) } answers {
                firstArg<Block>().also { savedBlock.set(it) }
            }

            val sink =
                TracingBlockMessageSink(
                    nodeRepository = nodeRepository,
                    hostRepository = hostRepository,
                    tracingBlockPersistenceService =
                        TracingBlockPersistenceService(
                            blockRepository = blockRepository,
                            fileRepository = fileRepository,
                            webSocketTemplate = webSocketTemplate,
                            blockUtils = blockUtils,
                            jsonMapper = jsonMapper,
                        ),
                    tracingRuntimeProfiler = tracingRuntimeProfiler,
                )

            sink.onMessage(1L, forgedBlockReply())

            assertThat(savedBlock.get()?.status).isEqualTo("completed")
            assertThat(savedBlock.get()?.at).isEqualTo("2026-05-12T12:00:00.000 AM UTC")
            assertThat(savedBlock.get()?.hash).isEqualTo("6dc4f778bf6ff15f8f3c7c3d98e6c6c8321df6e3e97e2cb7f1f1d6ca0b5c4abc")
        }

    @Test
    fun sinkDelegatesBlockDecodeToInjectedSharedProtocol2Extractor() =
        runBlocking {
            val node = coreNode()
            val nodeId = requireNotNull(node.id)
            val host = host()
            val nodeRepository = mockk<NodeRepository>()
            val hostRepository = mockk<HostRepository>()
            val persistenceService = mockk<TracingBlockPersistenceService>()
            val protocol2Extractor = mockk<TraceForwardProtocol2Extractor>()
            val batch =
                TracingRawTraceObjectBatch(
                    nodeId = nodeId,
                    capturedAt = java.time.Instant.parse("2026-05-12T00:00:00Z"),
                    traceObjects = adoptedBlockReply().traceObjects,
                )
            val event = adoptedBlockEvent()

            every { nodeRepository.findById(nodeId) } returns Optional.of(node)
            every { hostRepository.findById(node.hostId) } returns Optional.of(host)
            every { protocol2Extractor.decodeBlockEvents(batch) } returns listOf(event)
            coEvery { persistenceService.persistTracingCandidateBlock(node, host, event) } returns null

            val sink =
                TracingBlockMessageSink(
                    nodeRepository = nodeRepository,
                    hostRepository = hostRepository,
                    tracingBlockPersistenceService = persistenceService,
                    tracingRuntimeProfiler = tracingRuntimeProfiler,
                    protocol2Extractor = protocol2Extractor,
                )

            sink.onTraceObjectBatch(nodeId, batch)

            verify(exactly = 1) { protocol2Extractor.decodeBlockEvents(batch) }
            coVerify(exactly = 1) { persistenceService.persistTracingCandidateBlock(node, host, event) }
        }

    @Test
    fun persistsSentinelEpochWhenBlockUtilsCannotResolveEpochYet() =
        runBlocking {
            val blockRepository = mockk<BlockRepository>()
            val fileRepository = mockk<FileRepository>()
            val blockUtils = mockk<BlockUtils>()
            val webSocketTemplate = mockk<SimpMessagingTemplate>(relaxed = true)
            val service =
                TracingBlockPersistenceService(
                    blockRepository = blockRepository,
                    fileRepository = fileRepository,
                    webSocketTemplate = webSocketTemplate,
                    blockUtils = blockUtils,
                    jsonMapper = jsonMapper,
                )
            val node = coreNode()
            val host = host()

            every { fileRepository.findById(node.genesisByronFileId) } returns Optional.of(byronGenesisFile())
            every { fileRepository.findById(node.genesisShelleyFileId) } returns Optional.of(shelleyGenesisFile())
            every { blockUtils.getEpochAndSlot(any(), any(), 7_403_221L) } returns Pair(-1L, -1L)
            every { blockUtils.slotToTimestamp(any(), any(), 7_403_221L) } returns "2026-05-12T12:00:00.000 AM UTC"
            every { blockRepository.findBySlot(7_403_221L) } returns emptyList()
            every { blockRepository.save(any()) } answers { firstArg() }

            val savedBlock = service.persistTracingCandidateBlock(node, host, adoptedBlockEvent())

            assertThat(savedBlock?.epoch).isEqualTo(-1L)
            assertThat(savedBlock?.slotInEpoch).isEqualTo(-1L)
        }

    @Test
    fun duplicateTracingEventsDoNotCreateDuplicateBlocks() =
        runBlocking {
            val blockRepository = mockk<BlockRepository>()
            val fileRepository = mockk<FileRepository>()
            val blockUtils = mockk<BlockUtils>()
            val webSocketTemplate = mockk<SimpMessagingTemplate>(relaxed = true)
            val service =
                TracingBlockPersistenceService(
                    blockRepository = blockRepository,
                    fileRepository = fileRepository,
                    webSocketTemplate = webSocketTemplate,
                    blockUtils = blockUtils,
                    jsonMapper = jsonMapper,
                )
            val node = coreNode()
            val host = host()

            every { fileRepository.findById(node.genesisByronFileId) } returns Optional.of(byronGenesisFile())
            every { fileRepository.findById(node.genesisShelleyFileId) } returns Optional.of(shelleyGenesisFile())
            every { blockUtils.getEpochAndSlot(any(), any(), 7_403_221L) } returns Pair(490L, 321L)
            every { blockUtils.slotToTimestamp(any(), any(), 7_403_221L) } returns "2026-05-12T12:00:00.000 AM UTC"
            every { blockRepository.findBySlot(7_403_221L) } returns listOf(existingBlock())

            val savedBlock = service.persistTracingCandidateBlock(node, host, adoptedBlockEvent())

            assertThat(savedBlock).isNull()
            verify(exactly = 0) { blockRepository.save(any()) }
        }

    @Test
    fun sharedPersistenceGatePreventsInterleavedSameSlotDuplicateSaves() =
        runBlocking {
            val blockRepository = mockk<BlockRepository>()
            val fileRepository = mockk<FileRepository>()
            val blockUtils = mockk<BlockUtils>()
            val webSocketTemplate = mockk<SimpMessagingTemplate>(relaxed = true)
            val service =
                TracingBlockPersistenceService(
                    blockRepository = blockRepository,
                    fileRepository = fileRepository,
                    webSocketTemplate = webSocketTemplate,
                    blockUtils = blockUtils,
                    jsonMapper = jsonMapper,
                )

            val savedBlocks = mutableListOf<Block>()
            every { blockRepository.findBySlot(7_403_221L) } answers {
                if (savedBlocks.isEmpty()) {
                    emptyList()
                } else {
                    savedBlocks.toList()
                }
            }
            every { blockRepository.save(any()) } answers {
                firstArg<Block>().also(savedBlocks::add)
            }

            val candidate =
                Block(
                    at = "2026-05-12T00:00:00Z",
                    pool = "---",
                    host = "managed-host.example",
                    slot = 7_403_221L,
                    epoch = 490L,
                    slotInEpoch = 321L,
                    hash = "6dc4f778bf6ff15f8f3c7c3d98e6c6c8321df6e3e97e2cb7f1f1d6ca0b5c4abc",
                    status = "completed",
                )

            val first = launch { service.persistCandidateBlock(candidate) }
            val second = launch { service.persistCandidateBlock(candidate.copy(host = "legacy-host.example")) }
            first.join()
            second.join()

            assertThat(savedBlocks).hasSize(1)
            assertThat(savedBlocks.single().host).isEqualTo("managed-host.example")
            verify(exactly = 1) { blockRepository.save(any()) }
        }

    @Test
    fun missingNodeIsIgnoredSafely() =
        runBlocking {
            val nodeRepository = mockk<NodeRepository>()
            val hostRepository = mockk<HostRepository>()
            val blockRepository = mockk<BlockRepository>()
            val fileRepository = mockk<FileRepository>()
            val blockUtils = mockk<BlockUtils>()
            val sink =
                TracingBlockMessageSink(
                    nodeRepository = nodeRepository,
                    hostRepository = hostRepository,
                    tracingBlockPersistenceService =
                        TracingBlockPersistenceService(
                            blockRepository = blockRepository,
                            fileRepository = fileRepository,
                            webSocketTemplate = mockk(relaxed = true),
                            blockUtils = blockUtils,
                            jsonMapper = jsonMapper,
                        ),
                    tracingRuntimeProfiler = tracingRuntimeProfiler,
                )

            every { nodeRepository.findById(1L) } returns Optional.empty()

            sink.onMessage(1L, adoptedBlockReply())

            verify(exactly = 0) { blockRepository.save(any()) }
        }

    @Test
    fun rawCaptureRecordsTraceBatchBeforePersistenceRuns() =
        runBlocking {
            val node = coreNode()
            val nodeId = requireNotNull(node.id)
            val host = host()
            val blockRepository = mockk<BlockRepository>()
            val fileRepository = mockk<FileRepository>()
            val nodeRepository = mockk<NodeRepository>()
            val hostRepository = mockk<HostRepository>()
            val blockUtils = mockk<BlockUtils>()
            val webSocketTemplate = mockk<SimpMessagingTemplate>(relaxed = true)

            every { nodeRepository.findById(nodeId) } returns Optional.of(node)
            every { hostRepository.findById(node.hostId) } returns Optional.of(host)
            every { fileRepository.findById(node.genesisByronFileId) } returns Optional.of(byronGenesisFile())
            every { fileRepository.findById(node.genesisShelleyFileId) } returns Optional.of(shelleyGenesisFile())
            every { blockUtils.getEpochAndSlot(any(), any(), 7_403_221L) } returns Pair(490L, 321L)
            every { blockUtils.slotToTimestamp(any(), any(), 7_403_221L) } returns "2026-05-12T12:00:00.000 AM UTC"
            every { blockRepository.findBySlot(7_403_221L) } returns emptyList()
            every { blockRepository.save(any()) } answers { firstArg() }

            val sink =
                TracingBlockMessageSink(
                    nodeRepository = nodeRepository,
                    hostRepository = hostRepository,
                    tracingBlockPersistenceService =
                        TracingBlockPersistenceService(
                            blockRepository = blockRepository,
                            fileRepository = fileRepository,
                            webSocketTemplate = webSocketTemplate,
                            blockUtils = blockUtils,
                            jsonMapper = jsonMapper,
                        ),
                    tracingRuntimeProfiler = tracingRuntimeProfiler,
                )
            val rawCaptureService = TracingRawCaptureService(sink, tracingRuntimeProfiler)

            rawCaptureService.onMessage(nodeId, adoptedBlockReply())

            assertThat(rawCaptureService.recentTraceObjectBatches(nodeId)).hasSize(1)
            verify(exactly = 1) { blockRepository.save(any()) }
        }

    @Test
    fun sinkRoutesLeiosKernelTraceObjectsToLiveTelemetryService() =
        runBlocking {
            val node = coreNode()
            val nodeId = requireNotNull(node.id)
            val host = host()
            val nodeRepository = mockk<NodeRepository>()
            val hostRepository = mockk<HostRepository>()
            val persistenceService = mockk<TracingBlockPersistenceService>(relaxed = true)
            val liveTelemetry = LeiosLiveTelemetryService()

            every { nodeRepository.findById(nodeId) } returns Optional.of(node)
            every { hostRepository.findById(node.hostId) } returns Optional.of(host)

            val sink =
                TracingBlockMessageSink(
                    nodeRepository = nodeRepository,
                    hostRepository = hostRepository,
                    tracingBlockPersistenceService = persistenceService,
                    tracingRuntimeProfiler = tracingRuntimeProfiler,
                    leiosLiveTelemetryService = liveTelemetry,
                )

            val reply =
                TraceForwardMessage.TraceObjectsReply(
                    cborArray {
                        text(
                            """{"ns":"Leios.Voting.Voted","at":"2026-11-20T12:00:00Z","host":"core-a","data":{"kind":"Voted","slot":7403300,"seat":2,"ebHash":"aaaa","rbHash":"bbbb"}}""",
                        )
                    },
                )
            sink.onMessage(nodeId, reply)

            val snapshot = requireNotNull(liveTelemetry.snapshot(nodeId))
            assertThat(snapshot.votesCast).isEqualTo(1L)
            assertThat(snapshot.lastVoteSlot).isEqualTo(7_403_300L)
        }

    @Test
    fun persistenceServiceEnrichesBroadcastBlockWithLeiosMetadataWhenAvailable() =
        runBlocking {
            val blockRepository = mockk<BlockRepository>()
            val fileRepository = mockk<FileRepository>()
            val blockUtils = mockk<BlockUtils>()
            val webSocketTemplate = mockk<SimpMessagingTemplate>(relaxed = true)
            val leiosActivityService = mockk<LeiosActivityService>()
            val candidate =
                Block(
                    at = "2026-05-12T00:00:00Z",
                    pool = "TICKR",
                    host = "managed-host.example",
                    slot = 7_403_221L,
                    epoch = 490L,
                    slotInEpoch = 321L,
                    hash = "6dc4f778bf6ff15f8f3c7c3d98e6c6c8321df6e3e97e2cb7f1f1d6ca0b5c4abc",
                    status = "completed",
                )
            val meta = BlockLeiosMetadata(announcedEbHash = "11223344", announcedEbStatus = "pending")
            val enriched = BlockView.from(candidate, meta)

            every { blockRepository.findBySlot(7_403_221L) } returns emptyList()
            every { blockRepository.save(any()) } answers { firstArg() }
            every { leiosActivityService.enrichBlock(candidate) } returns enriched

            val service =
                TracingBlockPersistenceService(
                    blockRepository = blockRepository,
                    fileRepository = fileRepository,
                    webSocketTemplate = webSocketTemplate,
                    blockUtils = blockUtils,
                    jsonMapper = jsonMapper,
                    leiosActivityService = leiosActivityService,
                )

            service.persistCandidateBlock(candidate)

            verify(exactly = 1) {
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(type = "block", data = enriched),
                )
            }
        }

    private fun adoptedBlockReply(): TraceForwardMessage.TraceObjectsReply =
        TraceForwardMessage.TraceObjectsReply(
            cborArray {
                text(TraceForwardFixtures.adoptedBlockTraceObject().traceObjectJson)
            }
        )

    private fun adoptedBlockEvent() =
        ForwardedBlockEvent(
            slot = 7_403_221L,
            blockHash = "6dc4f778bf6ff15f8f3c7c3d98e6c6c8321df6e3e97e2cb7f1f1d6ca0b5c4abc",
            timestamp = "2026-05-12T00:00:00Z",
            hostname = "trace-wrapper-host",
            status = "completed",
        )

    private fun forgedBlockReply(): TraceForwardMessage.TraceObjectsReply =
        TraceForwardMessage.TraceObjectsReply(
            cborArray {
                text(TraceForwardFixtures.forgedBlockTraceObject().traceObjectJson)
            }
        )

    private fun existingBlock() =
        Block(
            id = 99L,
            at = "2026-05-12T00:00:00Z",
            pool = "pool1",
            host = "existing-host",
            slot = 7_403_221L,
            epoch = 490L,
            slotInEpoch = 321L,
            hash = "existing-hash",
            status = "completed",
        )

    private fun byronGenesisFile() =
        File(
            id = 11L,
            name = "byron.json",
            content = """{"startTime":1506203091,"protocolConsts":{"k":2160},"blockVersionData":{"slotDuration":20000}}""",
        )

    private fun shelleyGenesisFile() =
        File(
            id = 12L,
            name = "shelley.json",
            content = """{"activeSlotsCoeff":0.05,"networkId":"mainnet","networkMagic":764824073,"slotLength":1,"epochLength":432000,"slotsPerKESPeriod":129600,"systemStart":"2017-09-23T21:44:51Z","maxKESEvolutions":62}""",
        )

    private fun coreNode() =
        Node(
            id = 1L,
            hostId = 1L,
            color = "#123456",
            type = "core",
            processorThreads = 1,
            name = "core-a",
            listen = "0.0.0.0",
            port = 3001,
            promPort = 12789,
            tracingHost = "0.0.0.0",
            genesisByronFileId = 11L,
            genesisShelleyFileId = 12L,
            genesisAlonzoFileId = 13L,
            genesisConwayFileId = 14L,
            configFileId = 15L,
            isDefault = false,
            tracingPort = 12790,
        )

    private fun host() =
        Host(
            id = 1L,
            type = "remote",
            cardanoCliPath = "/usr/bin/cardano-cli",
            cardanoNodePath = "/usr/bin/cardano-node",
            hostname = "managed-host.example",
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
