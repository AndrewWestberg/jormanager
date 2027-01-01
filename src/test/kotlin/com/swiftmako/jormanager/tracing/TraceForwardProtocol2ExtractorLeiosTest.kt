package com.swiftmako.jormanager.tracing

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class TraceForwardProtocol2ExtractorLeiosTest {
    private val extractor = TraceForwardProtocol2Extractor()

    @Test
    fun decodesBlockForgedAndAnnouncedEvents() {
        val forgedJson =
            """
            {
              "ns": "Consensus.LeiosKernel.BlockForged",
              "at": "2026-11-20T12:00:00Z",
              "host": "bp-1",
              "data": {
                "slot": 555001,
                "ebHash": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "ebSize": 4096,
                "closureSize": 81920
              }
            }
            """.trimIndent()
        val forged = extractor.decodeLeiosEvent(forgedJson) as ForwardedLeiosEvent.BlockForged
        assertThat(forged.slot).isEqualTo(555001L)
        assertThat(forged.ebHash).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
        assertThat(forged.ebSize).isEqualTo(4096L)
        assertThat(forged.closureSize).isEqualTo(81920L)

        val announcedJson =
            """
            {
              "ns": "Consensus.LeiosKernel.BlockAnnounced",
              "at": "2026-11-20T12:00:01Z",
              "host": "bp-1",
              "data": {
                "announcingRbHashBytes": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                "announcedEbPoint": {
                  "slot": 555001,
                  "hash": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
                }
              }
            }
            """.trimIndent()
        val announced = extractor.decodeLeiosEvent(announcedJson) as ForwardedLeiosEvent.BlockAnnounced
        assertThat(announced.slot).isEqualTo(555001L)
        assertThat(announced.rbHash).isEqualTo("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
        assertThat(announced.ebHash).isEqualTo("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
    }

    @Test
    fun decodesVotedAndNotVotedWithReasonNormalization() {
        val votedJson =
            """
            {
              "ns": "Consensus.LeiosKernel.Voted",
              "at": "2026-11-20T12:00:02Z",
              "host": "bp-1",
              "data": {
                "slot": 555010,
                "weight": 3,
                "vote": {
                  "voterId": "voter-7",
                  "announcingRbHash": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
                }
              }
            }
            """.trimIndent()
        val voted = extractor.decodeLeiosEvent(votedJson) as ForwardedLeiosEvent.Voted
        assertThat(voted.slot).isEqualTo(555010L)
        assertThat(voted.weight).isEqualTo(3L)
        assertThat(voted.voterId).isEqualTo("voter-7")
        assertThat(voted.rbHash).isEqualTo("cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc")

        val notVotedJson =
            """
            {
              "ns": "Consensus.LeiosKernel.NotVoted",
              "at": "2026-11-20T12:00:03Z",
              "host": "bp-1",
              "data": {
                "ebPoint": {
                  "slot": 555011,
                  "hash": "dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd"
                },
                "reason": "closureUnavailable: missing tx 123"
              }
            }
            """.trimIndent()
        val notVoted = extractor.decodeLeiosEvent(notVotedJson) as ForwardedLeiosEvent.NotVoted
        assertThat(notVoted.slot).isEqualTo(555011L)
        assertThat(notVoted.ebHash).isEqualTo("dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd")
        assertThat(notVoted.reason).isEqualTo("closureUnavailable")
    }

    @Test
    fun decodesBlockCertifiedCertifiedAndAnnouncedAndWarnings() {
        val certAndAnnouncedJson =
            """
            {
              "ns": "Consensus.LeiosKernel.CertifiedAndAnnounced",
              "at": "2026-11-20T12:00:04Z",
              "host": "bp-1",
              "data": {
                "atSlot": 555020,
                "rbHash": "eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee",
                "certifiedPoint": { "hash": "1111111111111111111111111111111111111111111111111111111111111111" },
                "announcedEbPoint": { "hash": "2222222222222222222222222222222222222222222222222222222222222222" }
              }
            }
            """.trimIndent()
        val certEvent = extractor.decodeLeiosEvent(certAndAnnouncedJson) as ForwardedLeiosEvent.BlockCertified
        assertThat(certEvent.slot).isEqualTo(555020L)
        assertThat(certEvent.certifiedEbHash).isEqualTo("1111111111111111111111111111111111111111111111111111111111111111")
        assertThat(certEvent.announcedEbHash).isEqualTo("2222222222222222222222222222222222222222222222222222222222222222")

        val warningJson =
            """
            {
              "ns": "ChainDB.AddBlockEvent.AddBlockLeiosEvent.LeiosCertRbWithoutCandidate",
              "at": "2026-11-20T12:00:05Z",
              "host": "bp-1",
              "data": {
                "blockSlot": 555025,
                "predecessorSlot": 555005,
                "immutableTipSlot": 554000
              }
            }
            """.trimIndent()
        val warning = extractor.decodeLeiosEvent(warningJson) as ForwardedLeiosEvent.WarningEvent
        assertThat(warning.kind).isEqualTo("CertRbWithoutCandidate")
        assertThat(warning.slot).isEqualTo(555025L)
        assertThat(warning.detail).contains("blockSlot=555025")

        val unrelatedJson = """{"ns":"Forge.Loop.AdoptedBlock","at":"2026-11-20T12:00:00Z","data":{"kind":"TraceAdoptedBlock"}}"""
        assertThat(extractor.decodeLeiosEvent(unrelatedJson)).isNull()
    }
}
