package com.swiftmako.jormanager.tracing

import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component

@Component
class TracingBlockMessageSink(
    private val nodeRepository: NodeRepository,
    private val hostRepository: HostRepository,
    private val tracingBlockPersistenceService: TracingBlockPersistenceService,
    private val tracingRuntimeProfiler: TracingRuntimeProfiler,
    private val protocol2Extractor: TraceForwardProtocol2Extractor = TraceForwardProtocol2Extractor(),
    private val leiosLiveTelemetryService: LeiosLiveTelemetryService? = null,
    private val cardanoRepository: CardanoRepository? = null,
) : TraceForwardMessageSink {
    private val log = LoggerFactory.getLogger("TracingBlockMessageSink")

    override suspend fun onMessage(
        nodeId: Long,
        message: TraceForwardMessage,
    ) {
        val reply = message as? TraceForwardMessage.TraceObjectsReply ?: return
        onTraceObjectBatch(nodeId, TracingRawTraceObjectBatch(nodeId = nodeId, capturedAt = java.time.Instant.now(), traceObjects = reply.traceObjects))
    }

    suspend fun onTraceObjectBatch(
        nodeId: Long,
        batch: TracingRawTraceObjectBatch,
    ) {
        val node = nodeRepository.findByIdOrNull(nodeId) ?: return
        if (node.isDeleted) {
            return
        }

        val host = hostRepository.findByIdOrNull(node.hostId)
        if (host == null) {
            log.warn("Unable to persist tracing block event for node ${node.name}: host ${node.hostId} not found")
            return
        }

        val decodeStartedAt = System.nanoTime()
        val decodedEvents = protocol2Extractor.decodeBlockEvents(batch)
        val decodedLeiosEvents =
            if (leiosLiveTelemetryService != null) {
                protocol2Extractor.decodeLeiosEvents(batch)
            } else {
                emptyList()
            }
        val decodeNanos = System.nanoTime() - decodeStartedAt
        val persistStartedAt = System.nanoTime()
        decodedEvents.forEach { event ->
            runCatching {
                tracingBlockPersistenceService.persistTracingCandidateBlock(node, host, event)
            }.onFailure { throwable ->
                log.warn("Unable to persist tracing block event for node ${node.name}", throwable)
            }
        }
        val telemetryService = leiosLiveTelemetryService
        if (decodedLeiosEvents.isNotEmpty() && telemetryService != null) {
            runCatching {
                val networkKey = cardanoRepository?.let { repo -> runCatching { repo.networkKey(node) }.getOrNull() }
                telemetryService.recordEvents(nodeId, node.name, networkKey, decodedLeiosEvents)
            }.onFailure { throwable ->
                log.warn("Unable to record Leios tracing events for node ${node.name}", throwable)
            }
        }
        tracingRuntimeProfiler.recordBlockBatchProcessing(
            nodeId = nodeId,
            traceObjectCount = batch.traceObjects.size,
            blockEventCount = decodedEvents.size,
            decodeNanos = decodeNanos,
            persistNanos = System.nanoTime() - persistStartedAt,
        )
    }
}
