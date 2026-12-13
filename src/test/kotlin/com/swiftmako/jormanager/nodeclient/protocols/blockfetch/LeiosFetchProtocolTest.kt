package com.swiftmako.jormanager.nodeclient.protocols.blockfetch

import com.google.common.truth.Truth.assertThat
import com.google.iot.cbor.CborByteString
import com.google.iot.cbor.CborInteger
import com.google.iot.cbor.CborMap
import com.google.iot.cbor.CborObject
import com.swiftmako.jormanager.nodeclient.protocols.mux.muxByteBufferPool
import com.swiftmako.jormanager.utils.Blake2b
import com.swiftmako.jormanager.utils.CborSpan
import com.swiftmako.jormanager.utils.CborSpans
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class LeiosFetchProtocolTest {
    private fun body(
        count: Int,
        txSize: Long
    ): ByteArray {
        val refs = linkedMapOf<CborObject, CborObject>()
        repeat(count) { offset ->
            val hash = ByteBuffer
                .allocate(32)
                .apply {
                    position(28)
                    putInt(offset)
                }.array()
            refs[CborByteString.create(hash)] = CborInteger.create(txSize)
        }
        return CborMap.create(refs).toCborByteArray()
    }

    private suspend fun request(protocol: LeiosFetchProtocol): List<CborSpan> {
        val buffer = protocol.sendData()
        return try {
            CborSpans.parse(ByteArray(buffer.remaining()).also { buffer.get(it) }).array()
        } finally {
            muxByteBufferPool.recycle(buffer)
        }
    }

    private fun deliverBody(
        protocol: LeiosFetchProtocol,
        body: ByteArray
    ) {
        val header = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x82.toByte(), 2, 0xd8.toByte(), 24))
            val len = body.size
            when {
                len < 24 -> write(0x40 or len)
                len <= 0xff -> {
                    write(0x58)
                    write(len)
                }
                len <= 0xffff -> {
                    write(0x59)
                    write(len shr 8)
                    write(len and 0xff)
                }
                else -> {
                    write(0x5a)
                    for (shift in 24 downTo 0 step 8) write((len shr shift) and 0xff)
                }
            }
            write(body)
        }
        protocol.receiveData(ByteBuffer.wrap(header.toByteArray()))
    }

    // Upstream NonEmptyBitmap stores 64-bit chunks as 8-byte MSB-first CBOR byte strings.
    private fun requestedOffsets(message: List<CborSpan>): List<Int> {
        assertThat(message[0].integer().toInt()).isEqualTo(3)
        var previousGroup = -1
        return message[2].entries().flatMap { (group, bitmap) ->
            val groupIndex = group.integer().toInt()
            assertThat(groupIndex).isGreaterThan(previousGroup)
            previousGroup = groupIndex
            assertThat(bitmap.major).isEqualTo(2)
            val bytes = bitmap.payload()
            assertThat(bytes).hasLength(8)
            val offsets = mutableListOf<Int>()
            for (byteIdx in 0 until 8) {
                val b = bytes[byteIdx].toInt() and 0xff
                for (bitIdx in 0 until 8) {
                    if ((b and (1 shl (7 - bitIdx))) != 0) {
                        offsets.add(groupIndex * 64 + byteIdx * 8 + bitIdx)
                    }
                }
            }
            assertThat(offsets).isNotEmpty()
            offsets
        }
    }

    @ParameterizedTest
    @ValueSource(ints = [1, 63, 64, 65, 354])
    fun partialAndFullGroupsRequestExactlyTheAdvertisedTransactions(count: Int) =
        runBlocking {
            withTimeout(5000) {
                val protocol = LeiosFetchProtocol({ it == 1L })
                val body = body(count, 1)
                val acquisition = async { protocol.acquire(185565, Blake2b.hash256(body), body.size.toLong(), 1) }
                try {
                    request(protocol)
                    deliverBody(protocol, body)
                    assertThat(requestedOffsets(request(protocol))).containsExactlyElementsIn(0 until count).inOrder()
                } finally {
                    acquisition.cancelAndJoin()
                    protocol.shutdown()
                }
            }
        }

    @Test
    fun sizeLimitedContinuationPreservesOffsetsAcrossGroupBoundary() =
        runBlocking {
            withTimeout(5000) {
                val protocol = LeiosFetchProtocol({ it == 1L })
                val body = body(65, 8000)
                val acquisition = async { protocol.acquire(185565, Blake2b.hash256(body), body.size.toLong(), 1) }
                try {
                    request(protocol)
                    deliverBody(protocol, body)
                    assertThat(requestedOffsets(request(protocol))).containsExactlyElementsIn(0 until 62).inOrder()
                    // Only request selection is under test; cancel before final closure validation.
                    val response = ByteArrayOutputStream().apply {
                        write(byteArrayOf(0x82.toByte(), 4, 0x98.toByte(), 62))
                        repeat(62) { write(byteArrayOf(0xd8.toByte(), 24, 0x41, 0)) }
                    }
                    protocol.receiveData(ByteBuffer.wrap(response.toByteArray()))
                    assertThat(requestedOffsets(request(protocol))).containsExactly(62, 63, 64).inOrder()
                } finally {
                    acquisition.cancelAndJoin()
                    protocol.shutdown()
                }
            }
        }

    @Test
    fun rejectsUnwrappedMsgLeiosBlockWithoutTag24() =
        runBlocking {
            withTimeout(5000) {
                val protocol = LeiosFetchProtocol({ it == 1L })
                val body = body(1, 1)
                val acquisition = async { runCatching { protocol.acquire(185565, Blake2b.hash256(body), body.size.toLong(), 1) } }
                try {
                    request(protocol)
                    protocol.receiveData(ByteBuffer.wrap(byteArrayOf(0x82.toByte(), 2) + body))
                    val failure = acquisition.await().exceptionOrNull()
                    assertThat(failure).isInstanceOf(IllegalArgumentException::class.java)
                    assertThat(failure?.message).contains("Expected tag 24")
                } finally {
                    protocol.shutdown()
                }
            }
        }

    @Test
    fun resolverHashesOriginalEndorserBytesVerbatimIncludingIndefiniteMap() {
        val txHash = ByteArray(32) { 0x07 }
        // Indefinite-length CBOR map: 0xbf, h'<32 bytes>', 0x18 0x64 (100), 0xff
        val indefiniteBody = byteArrayOf(0xbf.toByte(), 0x58, 0x20) + txHash + byteArrayOf(0x18, 0x64, 0xff.toByte())
        val refs = LeiosContentResolver.references(
            Blake2b.hash256(indefiniteBody),
            indefiniteBody.size.toLong(),
            indefiniteBody,
        )
        assertThat(refs).hasSize(1)
        assertThat(refs.single().first).isEqualTo(txHash)
        assertThat(refs.single().second).isEqualTo(100L)
    }
}
