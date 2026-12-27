package com.swiftmako.jormanager.nodeclient.protocols.handshake

import com.google.common.truth.Truth.assertThat
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test

class HandshakeProtocolTest {
    private fun bytes(hex: String): ByteArray = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun exchange(
        hex: String,
        supportedVersions: List<Long> = MsgProposeVersions.SUPPORTED_VERSIONS,
    ): HandshakeProtocol =
        runBlocking {
            HandshakeProtocol(42, supportedVersions).also {
                it.sendData()
                it.receiveData(ByteBuffer.wrap(bytes(hex)))
            }
        }

    @Test
    fun proposesAscendingVersionsWithVersionSpecificData() {
        val buffer = ByteBuffer.allocate(256)
        MsgProposeVersions(42).writeToBuffer(buffer)
        buffer.flip()
        val encoded = ByteArray(buffer.remaining()).also { buffer.get(it) }
        assertThat(encoded).isEqualTo(
            bytes(
                "8200a5" +
                    "0d84182af500f4" +
                    "0e84182af500f4" +
                    "0f84182af500f4" +
                    "1084182af500f4" +
                    "1185182af500f4f4"
            )
        )
    }

    @Test
    fun acceptsEachOfferedVersionIncludingPeerSharingAndDuplexResponses() {
        for (version in 13..17) {
            val data = if (version == 17) "85182af500f4f4" else "84182af500f4"
            val reply = "8301" + version.toString(16).padStart(2, '0') + data
            assertThat(exchange(reply).msgAcceptVersion.versionNumber).isEqualTo(version.toLong())
        }
        // Standard Conway/Dijkstra relays with PeerSharing: true (peerSharing = 1)
        assertThat(exchange("83010f84182af501f4").msgAcceptVersion.versionNumber).isEqualTo(15L)
        // Server advertising InitiatorAndResponderDiffusionMode (diffusionMode = false) + PeerSharingEnabled (1)
        assertThat(exchange("83010f84182af401f4").msgAcceptVersion.versionNumber).isEqualTo(15L)
        // cardano-node 11.1.3 experimental 5-element NodeToNodeV_16 with PerasUnsupported (false)
        assertThat(exchange("83011085182af501f4f4").msgAcceptVersion.versionNumber).isEqualTo(16L)
        // cardano-node-musashi 11.3.0.164 4-element NodeToNodeV_16 and 5-element NodeToNodeV_17
        assertThat(exchange("83011084182af501f4").msgAcceptVersion.versionNumber).isEqualTo(16L)
        assertThat(exchange("83011185182af501f4f4").msgAcceptVersion.versionNumber).isEqualTo(17L)
    }

    @Test
    fun parsesHandshakeDecodeErrorForVersion16And17RefusalsAndStepsDown() {
        // [2, [1, 16, "decode error"]]
        val refusal16 = assertThrows(HandshakeRefusedException::class.java) {
            exchange("82028301106c6465636f6465206572726f72")
        }
        assertThat(refusal16.refuse.isDecodeErrorForVersion16).isTrue()
        assertThat(refusal16.refuse.reasonCode).isEqualTo(MsgRefuse.REASON_HANDSHAKE_DECODE_ERROR)
        assertThat(refusal16.refuse.failedVersion).isEqualTo(MsgProposeVersions.PROTOCOL_VERSION_16)
        assertThat(refusal16.refuse.stepDownVersions(MsgProposeVersions.SUPPORTED_VERSIONS))
            .isEqualTo(MsgProposeVersions.LEGACY_SUPPORTED_VERSIONS)

        // [2, [1, 17, "decode error"]]
        val refusal17 = assertThrows(HandshakeRefusedException::class.java) {
            exchange("82028301116c6465636f6465206572726f72")
        }
        assertThat(refusal17.refuse.isDecodeErrorForVersion17).isTrue()
        assertThat(refusal17.refuse.stepDownVersions(MsgProposeVersions.SUPPORTED_VERSIONS))
            .containsExactly(13L, 14L, 15L, 16L)
            .inOrder()
    }

    @Test
    fun rejectsInvalidNegotiationsAndNonAcceptReplies() {
        val invalid = listOf(
            "83010c84182af500f4", // unoffered version
            "83010f84182bf500f4", // wrong network
            "8301c00f84182af500f4", // tagged version is not an integer term
            "83010f84c0182af500f4", // tagged network magic
            "83010f84182af502f4", // invalid peer sharing enum value (must be 0 or 1)
            "83010f84182af500f5", // query enabled
            "83010f85182af500f4f4", // v15 cannot have Peras field
            "83011184182af500f4", // v17 requires Peras field
            "83011085182af500f4f5", // v16 with Peras enabled
            "83011185182af500f4f5", // v17 with Peras enabled
            "83011084182a0100f4", // diffusion mode is not a boolean
            "83010f841b000000010000002af500f4", // out-of-range network magic
            "84010f84182af500f400", // extra acceptance field
            "82028200810f", // version mismatch refusal
            "8203a0", // query reply to a non-query handshake
            "83010f84182af500f400" // trailing CBOR item
        )
        for (reply in invalid) {
            assertThrows(IOException::class.java, { exchange(reply) }, reply)
        }
        // Fallback legacy offer rejects v16
        assertThrows(IOException::class.java) {
            exchange("83011084182af500f4", MsgProposeVersions.LEGACY_SUPPORTED_VERSIONS)
        }
    }
}
