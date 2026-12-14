package com.swiftmako.jormanager.tracing

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.tracing.fixtures.TraceForwardFixtures
import com.swiftmako.jormanager.utils.JormanagerCbor
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import technology.westberg.kotlinx.cbor.dsl.cborBytes
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger

class TraceForwardAdoptedBlockDecoderTest {
    private val decoder = TraceForwardAdoptedBlockDecoder()

    companion object {
        private const val NETWORK_MAGIC = 764_824_073L
    }

    @Test
    fun decodesValidForwardedAdoptedBlockTraceObject() {
        val event = decoder.decode(TraceForwardFixtures.adoptedBlockTraceObject().traceObjectJson)

        assertThat(event).isEqualTo(
            ForwardedBlockEvent(
                slot = 7_403_221L,
                blockHash = "6dc4f778bf6ff15f8f3c7c3d98e6c6c8321df6e3e97e2cb7f1f1d6ca0b5c4abc",
                timestamp = "2026-05-12T00:00:00Z",
                hostname = "core-node-1",
                status = "completed",
            )
        )
    }

    @Test
    fun decodesValidForwardedForgedBlockTraceObject() {
        val event = decoder.decode(TraceForwardFixtures.forgedBlockTraceObject().traceObjectJson)

        assertThat(event).isEqualTo(
            ForwardedBlockEvent(
                slot = 7_403_221L,
                blockHash = "6dc4f778bf6ff15f8f3c7c3d98e6c6c8321df6e3e97e2cb7f1f1d6ca0b5c4abc",
                timestamp = "2026-05-12T00:00:00Z",
                hostname = "core-node-1",
                status = "completed",
            )
        )
    }

    @Test
    fun decodesLiveLoopNamespacedForwardedBlockTraceObjects() {
        val adopted = decoder.decode(TraceForwardFixtures.adoptedBlockTraceObject().traceObjectJson)
        val forged = decoder.decode(TraceForwardFixtures.forgedBlockTraceObject().traceObjectJson)

        assertThat(adopted?.status).isEqualTo("completed")
        assertThat(adopted?.blockHash).isEqualTo("6dc4f778bf6ff15f8f3c7c3d98e6c6c8321df6e3e97e2cb7f1f1d6ca0b5c4abc")
        assertThat(forged?.status).isEqualTo("completed")
        assertThat(forged?.blockHash).isEqualTo("6dc4f778bf6ff15f8f3c7c3d98e6c6c8321df6e3e97e2cb7f1f1d6ca0b5c4abc")
    }

    @Test
    fun ignoresUnknownNamespace() {
        val event = decoder.decode(TraceForwardFixtures.unknownNamespaceTraceObject().traceObjectJson)

        assertThat(event).isNull()
    }

    @Test
    fun ignoresMalformedMachineJson() {
        val event = decoder.decode(TraceForwardFixtures.malformedMachineJsonTraceObject().traceObjectJson)

        assertThat(event).isNull()
    }

    @Test
    fun ignoresMissingRequiredFields() {
        val event = decoder.decode(TraceForwardFixtures.missingBlockHashTraceObject().traceObjectJson)

        assertThat(event).isNull()
    }

    @Test
    fun ignoresWrongMachineKind() {
        val event = decoder.decode(TraceForwardFixtures.wrongKindTraceObject().traceObjectJson)

        assertThat(event).isNull()
    }

    @Test
    fun ignoresNonNumericSlot() {
        val event = decoder.decode(TraceForwardFixtures.nonNumericSlotTraceObject().traceObjectJson)

        assertThat(event).isNull()
    }

    @Test
    fun ignoresWrapperOnlyBlockHash() {
        val event = decoder.decode(TraceForwardFixtures.wrapperOnlyBlockHashTraceObject().traceObjectJson)

        assertThat(event).isNull()
    }

    @Test
    fun ignoresForgedTraceObjectWithoutMachineBlockField() {
        val event = decoder.decode(TraceForwardFixtures.forgedBlockHashOnlyTraceObject().traceObjectJson)

        assertThat(event).isNull()
    }

    @Test
    fun ignoresOptionalMachineFieldsWhenDecoding() {
        val event = decoder.decode(TraceForwardFixtures.adoptedBlockTraceObject().traceObjectJson)

        assertThat(event?.slot).isEqualTo(7_403_221L)
        assertThat(event?.blockHash).isEqualTo("6dc4f778bf6ff15f8f3c7c3d98e6c6c8321df6e3e97e2cb7f1f1d6ca0b5c4abc")
    }

    @Test
    fun decodesForwardedAdoptedBlockFromNonEmptyTraceObjectsReply() {
        val replies =
            captureTraceObjectReplies(
                listOf(
                    TraceForwardFixtures.msgTraceObjectsReply(TraceForwardFixtures.adoptedBlockTraceObject()),
                    TraceForwardFixtures.msgDone(),
                )
            )

        val events = decoder.decode(replies.single())

        assertThat(events).containsExactly(
            ForwardedBlockEvent(
                slot = 7_403_221L,
                blockHash = "6dc4f778bf6ff15f8f3c7c3d98e6c6c8321df6e3e97e2cb7f1f1d6ca0b5c4abc",
                timestamp = "2026-05-12T00:00:00Z",
                hostname = "core-node-1",
                status = "completed",
            )
        )
    }

    @Test
    fun toleratesSocketCloseAfterTraceObjectsReplyWithoutDone() {
        val replies =
            captureTraceObjectReplies(
                listOf(
                    TraceForwardFixtures.msgTraceObjectsReply(TraceForwardFixtures.adoptedBlockTraceObject())
                )
            )

        val events = decoder.decode(replies.single())

        assertThat(events).containsExactly(
            ForwardedBlockEvent(
                slot = 7_403_221L,
                blockHash = "6dc4f778bf6ff15f8f3c7c3d98e6c6c8321df6e3e97e2cb7f1f1d6ca0b5c4abc",
                timestamp = "2026-05-12T00:00:00Z",
                hostname = "core-node-1",
                status = "completed",
            )
        )
    }

    @Test
    fun socketRunnerUsesOneConnectionWithHandshakeAndThreeConcurrentProtocols() =
        runBlocking {
            val observed = AtomicReference<List<ObservedMuxFrame>>(emptyList())
            val completion = CountDownLatch(1)

            ServerSocket(0).use { serverSocket ->
                val serverThread =
                    thread(start = true, isDaemon = true, name = "trace-forward-connection-runner-test-server") {
                        try {
                            serverSocket.accept().use { socket ->
                                observed.set(readObservedFrames(socket))
                                completion.countDown()
                            }
                        } catch (_: Throwable) {
                            completion.countDown()
                        }
                    }

                val failure =
                    runCatching {
                        SocketTraceForwardConnectionRunner(networkMagic = NETWORK_MAGIC)
                            .runConnection("127.0.0.1", serverSocket.localPort)
                            .collect { }
                    }.exceptionOrNull()

                check(completion.await(5, TimeUnit.SECONDS)) { "Timed out waiting for socket runner proof" }
                serverThread.join(1_000)
                assertThat(failure).isNotNull()
            }

            assertThat(observed.get()).hasSize(4)
            val frames = observed.get()
            assertThat(frames.map { it.protocolId }).containsExactly(0, 1, 2, 3).inOrder()

            val handshake = frames[0].payload as CborArray
            assertThat(handshake).isEqualTo(expectedHandshakeProposal())

            val metricsRequest = frames[1].payload as CborArray
            assertThat((metricsRequest[0] as CborInteger).longValueExact()).isEqualTo(0L)
            val metricsRequestBody = metricsRequest[1] as CborArray
            assertThat((metricsRequestBody[0] as CborInteger).longValueExact()).isEqualTo(1L)

            val traceRequest = frames[2].payload as CborArray
            assertThat(traceRequest).isEqualTo(
                JormanagerCbor.decodeProtocol(TraceForwardFixtures.msgTraceObjectsRequest(blocking = true, count = 25))
            )

            val dataPointsRequest = frames[3].payload as CborArray
            assertThat(dataPointsRequest).isEqualTo(
                JormanagerCbor.decodeProtocol(TraceForwardFixtures.msgDataPointsRequest())
            )
        }

    private fun captureTraceObjectReplies(serverResponses: List<ByteArray>): List<TraceForwardMessage.TraceObjectsReply> =
        runBlocking {
            val replies = mutableListOf<TraceForwardMessage.TraceObjectsReply>()
            val completion = CountDownLatch(1)

            ServerSocket(0).use { serverSocket ->
                val serverThread =
                    thread(start = true, isDaemon = true, name = "trace-forward-decoder-test-server") {
                        try {
                            serverSocket.accept().use { socket ->
                                handleTraceObjectReplyConnection(socket, serverResponses)
                                completion.countDown()
                            }
                        } catch (_: Throwable) {
                            completion.countDown()
                        }
                    }

                try {
                    SocketTraceForwardConnectionRunner(networkMagic = NETWORK_MAGIC)
                        .runConnection("127.0.0.1", serverSocket.localPort)
                        .collect { message ->
                            if (message is TraceForwardMessage.TraceObjectsReply) {
                                replies += message
                            }
                        }
                } catch (_: Throwable) {
                }

                check(completion.await(5, TimeUnit.SECONDS)) { "Timed out waiting for decoder trace replies" }
                serverThread.join(1_000)
            }

            replies
        }

    private fun handleTraceObjectReplyConnection(
        socket: Socket,
        serverResponses: List<ByteArray>
    ) {
        socket.soTimeout = 2_000
        val input = socket.getInputStream()
        val output = socket.getOutputStream()

        val handshakeHeader = input.readNBytes(8)
        check(handshakeHeader.size == 8) { "Expected handshake mux header" }
        val handshakePayloadLength = ByteBuffer.wrap(handshakeHeader).getShort(6).toInt() and 0xffff
        val handshakePayload = input.readNBytes(handshakePayloadLength)
        check(handshakePayload.size == handshakePayloadLength) { "Expected handshake payload bytes" }
        output.write(muxFrame(0, forwardingAcceptPayload()))
        output.flush()

        repeat(3) {
            val header = input.readNBytes(8)
            check(header.size == 8) { "Expected startup mux header" }
            val headerBuffer = ByteBuffer.wrap(header)
            headerBuffer.int
            val protocolId = headerBuffer.short.toInt() and 0xffff
            val payloadLength = headerBuffer.short.toInt() and 0xffff
            val payload = input.readNBytes(payloadLength)
            check(payload.size == payloadLength) { "Expected payload bytes for protocol $protocolId" }
            if (protocolId == 2) {
                serverResponses.forEach { response ->
                    output.write(muxFrame(0x0002, response))
                }
                output.flush()
            }
        }
    }

    private fun readObservedFrames(socket: Socket): List<ObservedMuxFrame> {
        socket.soTimeout = 2_000
        val input = socket.getInputStream()
        val output = socket.getOutputStream()

        val handshakeHeader = input.readNBytes(8)
        check(handshakeHeader.size == 8) { "Expected handshake mux header" }
        val handshakePayloadLength = ByteBuffer.wrap(handshakeHeader).getShort(6).toInt() and 0xffff
        val handshakePayload = input.readNBytes(handshakePayloadLength)
        check(handshakePayload.size == handshakePayloadLength) { "Expected handshake payload bytes" }
        output.write(muxFrame(0, forwardingAcceptPayload()))
        output.flush()

        val remainingFrames = mutableListOf<ObservedMuxFrame>()
        repeat(3) {
            val header = input.readNBytes(8)
            check(header.size == 8) { "Expected mux header for concurrent protocols" }
            val headerBuffer = ByteBuffer.wrap(header)
            headerBuffer.int
            val protocolId = headerBuffer.short.toInt() and 0xffff
            val payloadLength = headerBuffer.short.toInt() and 0xffff
            val payload = input.readNBytes(payloadLength)
            check(payload.size == payloadLength) { "Expected payload bytes for protocol $protocolId" }
            remainingFrames += ObservedMuxFrame(protocolId, JormanagerCbor.decodeProtocol(payload))
        }

        return listOf(
            ObservedMuxFrame(0, JormanagerCbor.decodeProtocol(handshakePayload))
        ) + remainingFrames
    }

    private fun muxFrame(
        protocolId: Int,
        payload: ByteArray
    ): ByteArray {
        val frame = ByteBuffer.allocate(8 + payload.size)
        frame.putInt(0)
        frame.putShort((protocolId xor 0x8000).toShort())
        frame.putShort(payload.size.toShort())
        frame.put(payload)
        return frame.array()
    }

    private fun forwardingAcceptPayload(): ByteArray =
        cborBytes {
            array(3) {
                int(1L)
                int(1L)
                int(NETWORK_MAGIC)
            }
        }

    private fun expectedHandshakeProposal(): CborDataItem =
        JormanagerCbor.decodeProtocol(
            cborBytes {
                array(2) {
                    int(0L)
                    map(1) {
                        entry(1L) {
                            int(NETWORK_MAGIC)
                        }
                    }
                }
            }
        )

    private data class ObservedMuxFrame(
        val protocolId: Int,
        val payload: CborDataItem,
    )
}
