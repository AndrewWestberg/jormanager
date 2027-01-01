package com.swiftmako.jormanager.tracing

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.NodeLeiosStats
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.spring.config.Configuration
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.springframework.messaging.simp.SimpMessagingTemplate

class LeiosLiveTelemetryServiceTest {
    @Test
    fun aggregates1201LiveCountersBoundedEventsReasonCapAndMergesIntoNodeLeiosStats() {
        val messaging = mockk<SimpMessagingTemplate>(relaxed = true)
        val service = LeiosLiveTelemetryService(messaging)
        var nowNs = 1_000_000_000L
        service.clock = { nowNs }

        service.recordEvents(
            nodeId = 10L,
            nodeName = "bp-leios",
            events =
                listOf(
                    ForwardedLeiosEvent.EndorserBlockForged(
                        namespace = "Forge.Loop.ForgedEndorserBlock",
                        timestamp = "2026-11-20T12:00:00Z",
                        hostname = "bp-leios",
                        slot = 100L,
                        rbHash = "bbbb",
                        ebHash = "aaaa",
                        txCount = 12L,
                        ebSize = 4096L,
                        txReferencesSize = 16_384L,
                    ),
                    ForwardedLeiosEvent.CertRbForged(
                        namespace = "Forge.Loop.ForgedBlock",
                        timestamp = "2026-11-20T12:00:01Z",
                        hostname = "bp-leios",
                        slot = 101L,
                        rbHash = "cccc",
                        certifiedEbHash = "aaaa",
                    ),
                    ForwardedLeiosEvent.Voted(
                        namespace = "Leios.Voting.Voted",
                        timestamp = "2026-11-20T12:00:02Z",
                        hostname = "bp-leios",
                        slot = 102L,
                        rbHash = "bbbb",
                        ebHash = "aaaa",
                        seat = 5L,
                    ),
                    ForwardedLeiosEvent.NotVoted(
                        namespace = "Leios.Voting.NotVoted",
                        timestamp = "2026-11-20T12:00:03Z",
                        hostname = "bp-leios",
                        slot = 103L,
                        ebHash = "dddd",
                        reason = "NotOnCommittee",
                    ),
                    ForwardedLeiosEvent.VoteStateCertified(
                        namespace = "Leios.VoteState.Certified",
                        timestamp = "2026-11-20T12:00:03Z",
                        hostname = "bp-leios",
                        slot = 103L,
                        rbHash = "bbbb",
                    ),
                    ForwardedLeiosEvent.WarningEvent(
                        namespace = "Leios.VoteState.QuorumMissed",
                        timestamp = "2026-11-20T12:00:04Z",
                        hostname = "bp-leios",
                        kind = "QuorumMissed",
                        slot = 104L,
                        detail = "weight=12",
                    ),
                    ForwardedLeiosEvent.WarningEvent(
                        namespace = "Leios.VoteState.AggregationFailed",
                        timestamp = "2026-11-20T12:00:05Z",
                        hostname = "bp-leios",
                        kind = "AggregationFailed",
                        slot = 105L,
                        detail = "rbHash=eeee",
                    ),
                    ForwardedLeiosEvent.WarningEvent(
                        namespace = "LeiosDB.WriteAbandoned",
                        timestamp = "2026-11-20T12:00:06Z",
                        hostname = "bp-leios",
                        kind = "LeiosDB.WriteAbandoned",
                        slot = null,
                        detail = "diskFull",
                    ),
                ),
        )

        val snap = requireNotNull(service.snapshot(10L, scopedToProducer = true))
        assertThat(snap.ebsForged).isEqualTo(1L)
        assertThat(snap.certRbsForged).isEqualTo(1L)
        assertThat(snap.votesCast).isEqualTo(1L)
        assertThat(snap.votesSkipped).isEqualTo(1L)
        assertThat(snap.votesSkippedByReason).containsExactly("NotOnCommittee", 1L)
        assertThat(snap.quorumCertified).isEqualTo(1L)
        assertThat(snap.quorumMissed).isEqualTo(1L)
        assertThat(snap.aggregationFailures).isEqualTo(1L)
        assertThat(snap.dbWarnings).isEqualTo(1L)
        assertThat(snap.lastVoteSlot).isEqualTo(102L)
        assertThat(snap.lastEbForgedSlot).isEqualTo(100L)
        assertThat(snap.scopedToProducer).isTrue()
        assertThat(snap.recentEvents).hasSize(8)
        verify(exactly = 1) { messaging.convertAndSend("/topic/messages", any<SocketResponse.Success<*>>()) }

        // Distinct NotVoted reasons are capped at 32 keys; excess keys fold into "Other"
        nowNs += 200_000_000L
        val burst =
            (1..40).map { i ->
                ForwardedLeiosEvent.NotVoted(
                    namespace = "Leios.Voting.NotVoted",
                    timestamp = "2026-11-20T12:00:07Z",
                    hostname = "bp-leios",
                    slot = 200L + i,
                    ebHash = null,
                    reason = "SyntheticReason$i",
                )
            }
        service.recordEvents(nodeId = 10L, nodeName = "bp-leios", events = burst)
        // Low-priority NotVoted burst inside 1s window is throttled
        verify(exactly = 1) { messaging.convertAndSend("/topic/messages", any<SocketResponse.Success<*>>()) }

        val bounded = requireNotNull(service.snapshot(10L))
        assertThat(bounded.votesSkipped).isEqualTo(41L)
        assertThat(bounded.votesSkippedByReason.size).isEqualTo(33) // 32 distinct keys + "Other"
        assertThat(bounded.votesSkippedByReason["Other"]).isEqualTo(9L)
        assertThat(bounded.recentEvents).hasSize(48)

        // Merge combines Protocol 1 DB/Fetch metrics with Protocol 2 live counters
        val merged =
            service.mergeIntoNodeLeiosStats(
                10L,
                NodeLeiosStats(dbVolatileEbs = 2L, dbImmutableEbs = 50L, fetchBodyGoodBytes = 4096L),
            )
        assertThat(merged?.dbImmutableEbs).isEqualTo(50L)
        assertThat(merged?.votesCast).isEqualTo(1L)
        assertThat(merged?.votesSkipped).isEqualTo(41L)
        assertThat(merged?.certRbsForged).isEqualTo(1L)
        assertThat(merged?.quorumCertified).isEqualTo(1L)
        assertThat(merged?.quorumMissed).isEqualTo(1L)
        assertThat(merged?.aggregationFailures).isEqualTo(1L)
        assertThat(merged?.dbWarnings).isEqualTo(1L)
    }

    @Test
    fun transientRawCaptureClearPreservesLiveCountersWhileConnectionManagerNodeRemovalClearsThem() =
        runBlocking {
            val liveTelemetry = LeiosLiveTelemetryService()
            liveTelemetry.recordEvents(
                nodeId = 42L,
                nodeName = "bp-reconnect",
                events =
                    listOf(
                        ForwardedLeiosEvent.Voted(
                            namespace = "Leios.Voting.Voted",
                            timestamp = "2026-11-20T12:00:00Z",
                            hostname = "bp-reconnect",
                            slot = 999L,
                            rbHash = "aa",
                            ebHash = "bb",
                            seat = 1L,
                        ),
                    ),
            )

            val rawCapture =
                TracingRawCaptureService(
                    tracingBlockMessageSink = mockk(relaxed = true),
                    tracingRuntimeProfiler = TracingRuntimeProfiler(),
                )
            // Transient TCP reconnect clears raw capture buffers only
            rawCapture.clearNode(42L)
            assertThat(liveTelemetry.snapshot(42L)?.votesCast).isEqualTo(1L)

            // Deleting node or disabling tracing clears live telemetry in TracingConnectionManager
            val manager =
                TracingConnectionManager(
                    nodeRepository = mockk<NodeRepository>(relaxed = true),
                    hostRepository = mockk<HostRepository>(relaxed = true),
                    fileRepository = mockk<FileRepository>(relaxed = true),
                    jsonMapper = Configuration().getJsonMapper(),
                    nodesChannel = MutableSharedFlow(extraBufferCapacity = 4),
                    messageSink = rawCapture,
                    tracingRuntimeProfiler = TracingRuntimeProfiler(),
                    leiosLiveTelemetryService = liveTelemetry,
                )
            val activeNodeWithTransientLookupFailure =
                Node(
                    id = 42L,
                    hostId = 1L,
                    color = "#10b981",
                    type = "core",
                    processorThreads = 2,
                    name = "bp-reconnect",
                    listen = "0.0.0.0",
                    port = 3001,
                    promPort = 12798,
                    genesisByronFileId = 1L,
                    genesisShelleyFileId = 2L,
                    genesisAlonzoFileId = 3L,
                    genesisConwayFileId = 4L,
                    configFileId = 5L,
                    isDefault = false,
                    isDeleted = false,
                    tracingPort = 3009,
                )
            // Transient genesis/host lookup failure returns target == null but must NOT wipe live telemetry
            manager.refreshNode(activeNodeWithTransientLookupFailure)
            assertThat(liveTelemetry.snapshot(42L)?.votesCast).isEqualTo(1L)

            val deletedNode =
                activeNodeWithTransientLookupFailure.copy(
                    isDeleted = true,
                    tracingPort = null,
                )
            manager.refreshNode(deletedNode)
            assertThat(liveTelemetry.snapshot(42L)).isNull()
        }
}
