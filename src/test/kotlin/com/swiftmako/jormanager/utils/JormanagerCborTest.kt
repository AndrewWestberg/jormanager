package com.swiftmako.jormanager.utils

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.DijkstraBlockDecoder
import com.swiftmako.jormanager.services.BatchEffectProjector
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.CborException
import technology.westberg.kotlinx.cbor.dsl.cborBytes
import tools.jackson.databind.json.JsonMapper

class JormanagerCborTest {
    private fun deeplyNestedArrayCbor(depth: Int): ByteArray =
        ByteArray(depth + 1) { index ->
            if (index < depth) 0x81.toByte() else 0x00.toByte()
        }

    @Test
    fun `decodeLedger decodes deeply nested Conway redeemer PlutusData beyond 256 levels`() {
        val depth = 512
        val nestedPlutusData = deeplyNestedArrayCbor(depth)
        val txHash = ByteArray(32) { 0x11 }
        val addr = ByteArray(29) { if (it == 0) 0x60 else 0x22 }

        val inputsBytes =
            cborBytes {
                array(1) {
                    array(2) {
                        bytes(txHash)
                        int(0)
                    }
                }
            }
        val outputsBytes =
            cborBytes {
                array(1) {
                    array(2) {
                        bytes(addr)
                        int(2_000_000)
                    }
                }
            }
        val bodyBytes =
            cborBytes {
                map(3) {
                    entry(0, JormanagerCbor.decodeLedger(inputsBytes))
                    entry(1, JormanagerCbor.decodeLedger(outputsBytes))
                    entry(2, 170_000)
                }
            }

        val redeemerPointer =
            cborBytes {
                array(2) {
                    int(0)
                    int(0)
                }
            }
        val redeemerPayload =
            cborBytes {
                array(2) {
                    item(JormanagerCbor.decodeLedger(nestedPlutusData))
                    array(2) {
                        int(100_000)
                        int(50_000_000)
                    }
                }
            }
        val redeemersMap =
            cborBytes {
                map(1) {
                    entry(
                        JormanagerCbor.decodeLedger(redeemerPointer),
                        JormanagerCbor.decodeLedger(redeemerPayload),
                    )
                }
            }
        val witnessBytes =
            cborBytes {
                map(1) {
                    entry(5, JormanagerCbor.decodeLedger(redeemersMap))
                }
            }

        // Mirror BlockFetchProtocol's HFC envelope unwrap ([tag, block]) with a deeply nested redeemer.
        val envelopeBytes =
            cborBytes {
                array(2) {
                    int(7) // Conway HFC block tag
                    array(5) {
                        array(0) {}
                        array(1) { item(JormanagerCbor.decodeLedger(bodyBytes)) }
                        array(1) { item(JormanagerCbor.decodeLedger(witnessBytes)) }
                        map(0) {}
                        array(0) {}
                    }
                }
            }

        val envelope = JormanagerCbor.decodeLedger(envelopeBytes).requireUntaggedArray()
        assertThat(envelope).hasSize(2)
        assertThat(envelope[0].requireUntaggedInteger().intValueExact()).isEqualTo(7)

        val block = JormanagerCbor.decodeLedger(envelope[1].rawBytes()).requireUntaggedArray()
        val member =
            DijkstraBlockDecoder.member(
                body = block[1].requireUntaggedArray()[0],
                witnesses = block[2].requireUntaggedArray()[0],
                aux = null,
                top = true,
                era = 6,
            )
        assertThat(member.witnessData.redeemers).hasSize(1)
        val redeemerData = member.witnessData.redeemers[0].data
        assertThat(redeemerData.rawBytes()).isEqualTo(nestedPlutusData)

        // Verify BatchEffectProjector flat-node projection and Jackson serialization handle the same depth.
        val jsonMapper = JsonMapper.builder().build()
        val projector = BatchEffectProjector(jsonMapper)
        val projected = projector.cborValue(redeemerData) as Map<*, *>
        val nodes = projected["nodes"] as List<*>
        assertThat(nodes).hasSize(depth + 1)
        assertThat(jsonMapper.writeValueAsString(projected)).contains("\"root\":0")
    }

    @Test
    fun `decodeLedger handles extreme nesting depth within maxTxSize`() {
        val depth = 4_096
        val nested = deeplyNestedArrayCbor(depth)
        val decoded = JormanagerCbor.decodeLedger(nested)
        assertThat(decoded.rawBytes()).isEqualTo(nested)

        val jsonMapper = JsonMapper.builder().build()
        val projector = BatchEffectProjector(jsonMapper)
        val projected = projector.cborValue(decoded) as Map<*, *>
        assertThat(projected["nodes"] as List<*>).hasSize(depth + 1)
    }

    @Test
    fun `decodeProtocol still enforces protocolConstraints maxNestingDepth`() {
        val tooDeep = deeplyNestedArrayCbor(JormanagerCbor.protocolConstraints.maxNestingDepth + 1)
        assertThrows(CborException::class.java) {
            JormanagerCbor.decodeProtocol(tooDeep)
        }
    }
}
