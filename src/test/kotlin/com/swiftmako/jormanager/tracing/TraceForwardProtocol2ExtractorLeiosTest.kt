package com.swiftmako.jormanager.tracing

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class TraceForwardProtocol2ExtractorLeiosTest {
    private val extractor = TraceForwardProtocol2Extractor()

    @Test
    fun decodes1201ForgedEndorserBlockCertifyingAndForgedCertRbEvents() {
        val forgedEbJson =
            """
            {
              "ns": "Forge.Loop.ForgedEndorserBlock",
              "at": "2026-11-20T12:00:00Z",
              "host": "bp-1",
              "data": {
                "kind": "TraceForgedEndorserBlock",
                "slot": 555001,
                "rankingBlock": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "endorserBlock": {
                  "hash": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                  "references": 14,
                  "size": 4096
                },
                "txReferencesSize": 81920
              }
            }
            """.trimIndent()
        val forgedEb = extractor.decodeLeiosEvent(forgedEbJson) as ForwardedLeiosEvent.EndorserBlockForged
        assertThat(forgedEb.slot).isEqualTo(555001L)
        assertThat(forgedEb.rbHash).isEqualTo("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        assertThat(forgedEb.ebHash).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        assertThat(forgedEb.txCount).isEqualTo(14L)
        assertThat(forgedEb.ebSize).isEqualTo(4096L)
        assertThat(forgedEb.txReferencesSize).isEqualTo(81920L)

        val certifyingJson =
            """
            {
              "ns": "Forge.Loop.Certifying",
              "at": "2026-11-20T12:00:01Z",
              "host": "bp-1",
              "data": {
                "slot": 555020,
                "announcingBlock": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "endorserBlock": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
              }
            }
            """.trimIndent()
        val certifying = extractor.decodeLeiosEvent(certifyingJson) as ForwardedLeiosEvent.CertifyingBlock
        assertThat(certifying.slot).isEqualTo(555020L)
        assertThat(certifying.rbHash).isEqualTo("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        assertThat(certifying.ebHash).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

        val forgedCertRbJson =
            """
            {
              "ns": "Forge.Loop.ForgedBlock",
              "at": "2026-11-20T12:00:02Z",
              "host": "bp-1",
              "data": {
                "kind": "TraceForgedBlock",
                "slot": 555020,
                "block": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
                "blockPrev": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "certifiedEndorserBlock": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
              }
            }
            """.trimIndent()
        val certRb = extractor.decodeLeiosEvent(forgedCertRbJson) as ForwardedLeiosEvent.CertRbForged
        assertThat(certRb.slot).isEqualTo(555020L)
        assertThat(certRb.rbHash).isEqualTo("cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc")
        assertThat(certRb.certifiedEbHash).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")

        val plainForgedRbJson =
            """
            {
              "ns": "Forge.Loop.ForgedBlock",
              "at": "2026-11-20T12:00:03Z",
              "host": "bp-1",
              "data": {
                "kind": "TraceForgedBlock",
                "slot": 555021,
                "block": "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd",
                "blockPrev": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
              }
            }
            """.trimIndent()
        assertThat(extractor.decodeLeiosEvent(plainForgedRbJson)).isNull()
    }

    @Test
    fun decodes1201VotedAndNormalizesHaskellShowNotVotedReasons() {
        val votedJson =
            """
            {
              "ns": "Leios.Voting.Voted",
              "at": "2026-11-20T12:00:02Z",
              "host": "bp-1",
              "data": {
                "kind": "Voted",
                "slot": 555010,
                "ebHash": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "rbHash": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
                "seat": 7
              }
            }
            """.trimIndent()
        val voted = extractor.decodeLeiosEvent(votedJson) as ForwardedLeiosEvent.Voted
        assertThat(voted.slot).isEqualTo(555010L)
        assertThat(voted.ebHash).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        assertThat(voted.rbHash).isEqualTo("cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc")
        assertThat(voted.seat).isEqualTo(7L)

        val reasonCases =
            listOf(
                "Superseded 555123" to "Superseded",
                "AnnouncedLate 0.012345" to "AnnouncedLate",
                "VoteNotAdded (ArrivedTooLate 555010)" to "VoteNotAdded",
                "EbInvalid(BadHeader)" to "EbInvalid",
                "NotOnCommittee" to "NotOnCommittee",
                "TooLate" to "TooLate",
            )
        for ((rawReason, expectedKey) in reasonCases) {
            val notVotedJson =
                """
                {
                  "ns": "Leios.Voting.NotVoted",
                  "at": "2026-11-20T12:00:03Z",
                  "host": "bp-1",
                  "data": {
                    "kind": "NotVoted",
                    "slot": 555011,
                    "ebHash": "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd",
                    "reason": "$rawReason"
                  }
                }
                """.trimIndent()
            val notVoted = extractor.decodeLeiosEvent(notVotedJson) as ForwardedLeiosEvent.NotVoted
            assertThat(notVoted.slot).isEqualTo(555011L)
            assertThat(notVoted.ebHash).isEqualTo("dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd")
            assertThat(notVoted.reason).isEqualTo(expectedKey)
        }
    }

    @Test
    fun decodes1201VoteStateAndLeiosDbWarningsAndIgnoresLegacyPrototypeNamespaces() {
        val certifiedJson =
            """
            {
              "ns": "Leios.VoteState.Certified",
              "at": "2026-11-20T12:00:04Z",
              "host": "bp-1",
              "data": {
                "kind": "Certified",
                "slot": 555020,
                "rbHash": "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee"
              }
            }
            """.trimIndent()
        val certified = extractor.decodeLeiosEvent(certifiedJson) as ForwardedLeiosEvent.VoteStateCertified
        assertThat(certified.slot).isEqualTo(555020L)
        assertThat(certified.rbHash).isEqualTo("eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee")

        val quorumMissedJson =
            """
            {
              "ns": "Leios.VoteState.QuorumMissed",
              "at": "2026-11-20T12:00:05Z",
              "host": "bp-1",
              "data": {
                "kind": "QuorumMissed",
                "rbHash": "1111111111111111111111111111111111111111111111111111111111111111",
                "weight": 0.42
              }
            }
            """.trimIndent()
        val quorumMissed = extractor.decodeLeiosEvent(quorumMissedJson) as ForwardedLeiosEvent.WarningEvent
        assertThat(quorumMissed.kind).isEqualTo("QuorumMissed")
        assertThat(quorumMissed.slot).isNull()
        assertThat(quorumMissed.detail).contains("weight=0.42")

        val aggFailedJson =
            """
            {
              "ns": "Leios.VoteState.AggregationFailed",
              "at": "2026-11-20T12:00:06Z",
              "host": "bp-1",
              "data": {
                "kind": "AggregationFailed",
                "rbHash": "2222222222222222222222222222222222222222222222222222222222222222",
                "error": "quorumVerifyFailed"
              }
            }
            """.trimIndent()
        val aggFailed = extractor.decodeLeiosEvent(aggFailedJson) as ForwardedLeiosEvent.WarningEvent
        assertThat(aggFailed.kind).isEqualTo("AggregationFailed")
        assertThat(aggFailed.detail).isEqualTo("quorumVerifyFailed")

        val dbAbandonedJson =
            """
            {
              "ns": "LeiosDB.WriteAbandoned",
              "at": "2026-11-20T12:00:07Z",
              "host": "bp-1",
              "data": {
                "kind": "LeiosDbWriteAbandoned",
                "job": "flushVolatile"
              }
            }
            """.trimIndent()
        val dbWarn = extractor.decodeLeiosEvent(dbAbandonedJson) as ForwardedLeiosEvent.WarningEvent
        assertThat(dbWarn.kind).isEqualTo("LeiosDbWarning")
        assertThat(dbWarn.detail).isEqualTo("flushVolatile")

        // Info-severity WriterQueueFull backpressure must not be counted as a DB error/warning
        val writerQueueFullJson =
            """
            {
              "ns": "LeiosDB.WriterQueueFull",
              "at": "2026-11-20T12:00:08Z",
              "host": "bp-1",
              "data": {
                "kind": "LeiosDbWriterQueueFull",
                "job": "flushVolatile"
              }
            }
            """.trimIndent()
        assertThat(extractor.decodeLeiosEvent(writerQueueFullJson)).isNull()

        // Obsolete 11.2.0.164 prototype namespaces must not be matched
        val legacyJson = """{"ns":"Consensus.LeiosKernel.Voted","at":"2026-11-20T12:00:00Z","data":{"slot":555000}}"""
        assertThat(extractor.decodeLeiosEvent(legacyJson)).isNull()

        val unrelatedJson = """{"ns":"Forge.Loop.AdoptedBlock","at":"2026-11-20T12:00:00Z","data":{"kind":"TraceAdoptedBlock"}}"""
        assertThat(extractor.decodeLeiosEvent(unrelatedJson)).isNull()
    }
}
