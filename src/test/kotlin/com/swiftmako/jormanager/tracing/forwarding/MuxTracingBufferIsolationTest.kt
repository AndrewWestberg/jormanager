package com.swiftmako.jormanager.tracing.forwarding

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.nodeclient.protocols.mux.Mux
import com.swiftmako.jormanager.tracing.TraceForwardMessage
import com.swiftmako.jormanager.tracing.TraceForwardProtocol2Extractor
import com.swiftmako.jormanager.tracing.TraceForwardProtocol3Extractor
import com.swiftmako.jormanager.tracing.TracingRawDataPointSnapshot
import com.swiftmako.jormanager.tracing.TracingRawTraceObjectBatch
import com.swiftmako.jormanager.tracing.fixtures.DataPointFixture
import com.swiftmako.jormanager.tracing.fixtures.TraceForwardFixtures
import io.ktor.network.selector.ActorSelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.connection
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeFully
import java.nio.ByteBuffer
import java.time.Instant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test

class MuxTracingBufferIsolationTest {
    private fun muxFrame(
        protocolId: Int,
        payload: ByteArray,
    ): ByteArray {
        val header =
            ByteBuffer
                .allocate(8)
                .putInt(0)
                .putShort((protocolId or 0x8000).toShort())
                .putShort(payload.size.toShort())
                .array()
        return header + payload
    }

    @Test
    fun muxIsolatesConsecutiveDataPointsAndTraceObjectsFramesFromSharedRxBuffer() =
        runBlocking {
            withTimeout(10_000L) {
                val selector = ActorSelectorManager(Dispatchers.IO)
                try {
                    aSocket(selector).tcp().bind(InetSocketAddress("127.0.0.1", 0)).use { server ->
                        val port = (server.localAddress as InetSocketAddress).port

                        val dp1Payload =
                            TraceForwardFixtures.msgDataPointsReply(
                                DataPointFixture(
                                    name = "StartupInfo",
                                    rawJsonValue = """{"suiEra":"Conway","suiEpochLength":86400,"suiSlotLength":1,"suiSlotsPerKESPeriod":129600}""",
                                ),
                            )
                        val dp2Payload =
                            TraceForwardFixtures.msgDataPointsReply(
                                DataPointFixture(
                                    name = "StartupInfo",
                                    rawJsonValue = """{"suiEra":"Dijkstra","suiEpochLength":3600,"suiSlotLength":1,"suiSlotsPerKESPeriod":129600}""",
                                ),
                            )

                        val to1Payload =
                            TraceForwardFixtures.msgTraceObjectsReply(
                                TraceForwardFixtures.adoptedBlockTraceObject(
                                    slot = 1001L,
                                    blockHash = "aa".repeat(32),
                                    host = "core-preview-1",
                                ),
                            )
                        val to2Payload =
                            TraceForwardFixtures.msgTraceObjectsReply(
                                TraceForwardFixtures.adoptedBlockTraceObject(
                                    slot = 2002L,
                                    blockHash = "bb".repeat(32),
                                    host = "core-preview-2",
                                ),
                            )

                        val serverJob =
                            async(Dispatchers.IO) {
                                server.accept().use { clientSocket ->
                                    val conn = clientSocket.connection()
                                    conn.output.writeFully(muxFrame(0x0003, dp1Payload))
                                    conn.output.writeFully(muxFrame(0x0003, dp2Payload))
                                    conn.output.writeFully(muxFrame(0x0002, to1Payload))
                                    conn.output.writeFully(muxFrame(0x0002, to2Payload))
                                    conn.output.flush()
                                    try {
                                        conn.input.readBuffer()
                                    } catch (_: Throwable) {
                                        // Peer closed after receiving frames.
                                    }
                                }
                            }

                        aSocket(selector).tcp().connect(InetSocketAddress("127.0.0.1", port)).use { socket ->
                            val mux = Mux(socket.connection())
                            val dpProtocol = ForwardingDataPointsProtocol(listOf("StartupInfo"), singleReplyMode = false)
                            val toProtocol = ForwardingTraceObjectsProtocol(requestBlocking = true, requestCount = 25, singleReplyMode = false)

                            val collectedDp = async { dpProtocol.messages.take(2).toList() }
                            val collectedTo = async { toProtocol.messages.take(2).toList() }

                            val muxJob =
                                launch(Dispatchers.IO) {
                                    try {
                                        mux.execute(dpProtocol, toProtocol)
                                    } catch (_: Throwable) {
                                        // Expected when socket closes after capturing frames.
                                    }
                                }

                            val dpReplies = collectedDp.await().filterIsInstance<TraceForwardMessage.DataPointsReply>()
                            val toReplies = collectedTo.await().filterIsInstance<TraceForwardMessage.TraceObjectsReply>()

                            mux.shutdownGracefully()
                            socket.close()
                            muxJob.cancelAndJoin()

                            val p3 = TraceForwardProtocol3Extractor()
                            val firstDpSnapshot = TracingRawDataPointSnapshot(1L, Instant.now(), dpReplies[0].dataPoints)
                            val secondDpSnapshot = TracingRawDataPointSnapshot(1L, Instant.now(), dpReplies[1].dataPoints)
                            assertThat(p3.decodeStartupInfo(firstDpSnapshot)?.era).isEqualTo("Conway")
                            assertThat(p3.decodeStartupInfo(firstDpSnapshot)?.epochLength).isEqualTo(86400L)
                            assertThat(p3.decodeStartupInfo(secondDpSnapshot)?.era).isEqualTo("Dijkstra")
                            assertThat(p3.decodeStartupInfo(secondDpSnapshot)?.epochLength).isEqualTo(3600L)

                            val p2 = TraceForwardProtocol2Extractor()
                            val firstBatch = TracingRawTraceObjectBatch(1L, Instant.now(), toReplies[0].traceObjects)
                            val secondBatch = TracingRawTraceObjectBatch(1L, Instant.now(), toReplies[1].traceObjects)
                            val firstEvents = p2.decodeBlockEvents(firstBatch)
                            val secondEvents = p2.decodeBlockEvents(secondBatch)
                            assertThat(firstEvents).hasSize(1)
                            assertThat(firstEvents.single().slot).isEqualTo(1001L)
                            assertThat(firstEvents.single().blockHash).isEqualTo("aa".repeat(32))
                            assertThat(secondEvents).hasSize(1)
                            assertThat(secondEvents.single().slot).isEqualTo(2002L)
                            assertThat(secondEvents.single().blockHash).isEqualTo("bb".repeat(32))
                        }
                        serverJob.await()
                    }
                } finally {
                    selector.close()
                }
            }
        }

    @Test
    fun halfDuplexTracingProtocolsReturnNullFromSendDataOrNullWhenDone() =
        runBlocking {
            val dp = ForwardingDataPointsProtocol(listOf("NodeInfo"))
            dp.shutdown()
            assertThat(dp.sendDataOrNull()).isNull()

            val metrics = ForwardingMetricsProtocol()
            metrics.shutdown()
            assertThat(metrics.sendDataOrNull()).isNull()

            val traces = ForwardingTraceObjectsProtocol()
            traces.shutdown()
            assertThat(traces.sendDataOrNull()).isNull()
        }
}
