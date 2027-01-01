package com.swiftmako.jormanager.tracing

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.NodeLeiosStats
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.messaging.simp.SimpMessagingTemplate

class LeiosLiveTelemetryServiceTest {
    @Test
    fun aggregatesLiveCountersBoundedEventsAndMergesIntoNodeLeiosStats() {
        val messaging = mockk<SimpMessagingTemplate>(relaxed = true)
        val service = LeiosLiveTelemetryService(messaging)
        var nowNs = 1_000_000_000L
        service.clock = { nowNs }

        service.recordEvents(
            nodeId = 10L,
            nodeName = "bp-leios",
            events =
                listOf(
                    ForwardedLeiosEvent.BlockForged(
                        namespace = "Consensus.LeiosKernel.BlockForged",
                        timestamp = "2026-11-20T12:00:00Z",
                        hostname = "bp-leios",
                        slot = 100L,
                        ebHash = "aaaa",
                        ebSize = 4096L,
                        closureSize = 16_384L,
                    ),
                    ForwardedLeiosEvent.Voted(
                        namespace = "Consensus.LeiosKernel.Voted",
                        timestamp = "2026-11-20T12:00:02Z",
                        hostname = "bp-leios",
                        slot = 101L,
                        rbHash = "bbbb",
                        ebHash = "aaaa",
                        voterId = "v1",
                        weight = 2L,
                    ),
                    ForwardedLeiosEvent.NotVoted(
                        namespace = "Consensus.LeiosKernel.NotVoted",
                        timestamp = "2026-11-20T12:00:03Z",
                        hostname = "bp-leios",
                        slot = 102L,
                        ebHash = "cccc",
                        reason = "notOnCommittee",
                    ),
                    ForwardedLeiosEvent.WarningEvent(
                        namespace = "ChainDB.AddBlockEvent.AddBlockLeiosEvent.LeiosCertRbWithoutCandidate",
                        timestamp = "2026-11-20T12:00:04Z",
                        hostname = "bp-leios",
                        kind = "CertRbWithoutCandidate",
                        slot = 103L,
                        detail = "blockSlot=103",
                    ),
                ),
        )

        val snap = requireNotNull(service.snapshot(10L, scopedToProducer = true))
        assertThat(snap.ebsForged).isEqualTo(1L)
        assertThat(snap.votesCast).isEqualTo(1L)
        assertThat(snap.votesSkipped).isEqualTo(1L)
        assertThat(snap.votesSkippedByReason).containsExactly("notOnCommittee", 1L)
        assertThat(snap.certRbWarnings).isEqualTo(1L)
        assertThat(snap.lastVoteSlot).isEqualTo(101L)
        assertThat(snap.lastEbForgedSlot).isEqualTo(100L)
        assertThat(snap.scopedToProducer).isTrue()
        assertThat(snap.recentEvents).hasSize(4)
        verify(exactly = 1) { messaging.convertAndSend("/topic/messages", any<SocketResponse.Success<*>>()) }

        // Low-priority NotVoted burst inside 1s window is throttled
        nowNs += 200_000_000L
        repeat(60) { i ->
            service.recordEvents(
                nodeId = 10L,
                nodeName = "bp-leios",
                events =
                    listOf(
                        ForwardedLeiosEvent.NotVoted(
                            namespace = "Consensus.LeiosKernel.NotVoted",
                            timestamp = "2026-11-20T12:00:05Z",
                            hostname = "bp-leios",
                            slot = 200L + i,
                            ebHash = null,
                            reason = "tooLate",
                        ),
                    ),
            )
        }
        verify(exactly = 1) { messaging.convertAndSend("/topic/messages", any<SocketResponse.Success<*>>()) }
        val bounded = requireNotNull(service.snapshot(10L))
        assertThat(bounded.recentEvents).hasSize(50)
        assertThat(bounded.votesSkipped).isEqualTo(61L)
        assertThat(bounded.votesSkippedByReason["tooLate"]).isEqualTo(60L)

        // Merge combines Protocol 1 DB/Fetch metrics with Protocol 2 live counters
        val merged =
            service.mergeIntoNodeLeiosStats(
                10L,
                NodeLeiosStats(dbVolatileEbs = 2L, dbImmutableEbs = 50L, fetchBodyGoodBytes = 4096L),
            )
        assertThat(merged?.dbImmutableEbs).isEqualTo(50L)
        assertThat(merged?.votesCast).isEqualTo(1L)
        assertThat(merged?.votesSkipped).isEqualTo(61L)
        assertThat(merged?.certRbWarnings).isEqualTo(1L)

        // Clearing node resets telemetry
        service.clearNode(10L)
        assertThat(service.snapshot(10L)).isNull()
    }
}
