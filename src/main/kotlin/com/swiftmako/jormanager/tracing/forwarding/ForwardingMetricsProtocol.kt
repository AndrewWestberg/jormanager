package com.swiftmako.jormanager.tracing.forwarding

import com.firehose.controllers.nodeclient.protocol.Agency
import com.swiftmako.jormanager.nodeclient.protocols.MiniProtocol
import com.swiftmako.jormanager.nodeclient.protocols.mux.muxByteBufferPool
import com.swiftmako.jormanager.tracing.TraceForwardMessage
import com.swiftmako.jormanager.tracing.TracingRawMetricValue
import com.swiftmako.jormanager.utils.JormanagerCbor
import com.swiftmako.jormanager.utils.writeCbor
import java.nio.ByteBuffer
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.receiveAsFlow
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborDataItem
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborTextString

sealed interface ForwardingMetricsRequest {
    data object GetAllMetrics : ForwardingMetricsRequest

    data class GetMetrics(
        val names: List<String>,
    ) : ForwardingMetricsRequest
}

class ForwardingMetricsProtocol(
    private val request: ForwardingMetricsRequest = ForwardingMetricsRequest.GetAllMetrics,
    private val singleReplyMode: Boolean = false,
    private val pollInterval: Duration = ZERO,
) : MiniProtocol(protocolId = 0x0001) {
    private var state = State.Request
        set(value) {
            field = value
            _agencyFlow.tryEmit(agency)
        }

    private val _agencyFlow = MutableSharedFlow<Agency>(replay = 1, extraBufferCapacity = 4).apply { tryEmit(agency) }
    override val agencyFlow: Flow<Agency> = _agencyFlow

    override val rxBufferSize: Int = 1024 * 1024

    override val agency: Agency
        get() =
            when (state) {
                State.Request, State.DoneToSend -> Agency.Client
                State.Reply -> Agency.Server
                State.Done -> Agency.None
            }

    private val _messages = Channel<TraceForwardMessage>(capacity = 4)
    val messages: Flow<TraceForwardMessage> = _messages.receiveAsFlow()
    private var nextRequestAtNanos: Long? = null

    internal fun closeMessages() {
        _messages.close()
    }

    override fun shutdown() {
        state = if (state == State.Reply) State.DoneToSend else State.Done
    }

    override suspend fun sendDataOrNull(): ByteBuffer? = if (state == State.Done) null else sendData()

    override suspend fun sendData(): ByteBuffer =
        when (state) {
            State.Request -> {
                delayUntilNextRequest()
                val payload = muxByteBufferPool.borrow()
                buildRequest(payload)
                state = State.Reply
                payload.flip()
                payload
            }

            State.DoneToSend -> {
                val payload = muxByteBufferPool.borrow()
                buildDone(payload)
                state = State.Done
                payload.flip()
                payload
            }

            State.Done -> muxByteBufferPool.borrow().apply {
                clear()
                limit(0)
            }

            State.Reply -> error("sendData() invalid in state $state")
        }

    override fun receiveData(payload: ByteBuffer) {
        if (state == State.Done) return
        if (state != State.Reply) error("receiveData() invalid in state $state")

        val cborArray = JormanagerCbor.permissiveProtocolCodec.decodeFirst(payload) as? CborArray
            ?: error("Expected metrics reply array")
        when ((cborArray[0] as? CborInteger)?.longValueOrNull()) {
            MSG_METRICS_REPLY_ID -> {
                _messages.trySend(
                    TraceForwardMessage.MetricsReply(
                        metrics = decodeMetrics(cborArray[1]),
                        rawJson = cborArray.toDiagnosticString(includeEncodingIndicators = false),
                    )
                )
                scheduleNextRequest()
                state = if (singleReplyMode) State.DoneToSend else State.Request
            }

            else -> error("Unexpected metrics message id")
        }
    }

    private fun buildRequest(buffer: ByteBuffer) {
        buffer.writeCbor {
            when (request) {
                ForwardingMetricsRequest.GetAllMetrics -> array(2) {
                    int(MSG_REQUEST_ID)
                    int(GET_ALL_METRICS_REQUEST_ID)
                }

                is ForwardingMetricsRequest.GetMetrics -> array(2) {
                    int(MSG_REQUEST_ID)
                    array(2) {
                        int(GET_METRICS_REQUEST_ID)
                        array(request.names.size) {
                            request.names.forEach { text(it) }
                        }
                    }
                }
            }
        }
    }

    private fun buildDone(buffer: ByteBuffer) {
        buffer.writeCbor {
            array(1) {
                int(MSG_DONE_ID)
            }
        }
    }

    private suspend fun delayUntilNextRequest() {
        val scheduledAtNanos = nextRequestAtNanos ?: return
        val remainingNanos = scheduledAtNanos - System.nanoTime()
        if (remainingNanos > 0L) {
            delay(Duration.parse("${remainingNanos}ns"))
        }
    }

    private fun scheduleNextRequest() {
        nextRequestAtNanos = if (pollInterval == ZERO) null else System.nanoTime() + pollInterval.inWholeNanoseconds
    }

    private fun decodeMetrics(item: CborDataItem): Map<String, TracingRawMetricValue> {
        val array = item as? CborArray ?: return emptyMap()
        val metricsArray =
            when {
                array.size == 2 && (array[0] as? CborInteger)?.longValueOrNull() == RESPONSE_METRICS_TAG -> {
                    array[1] as? CborArray ?: return emptyMap()
                }

                else -> array
            }

        val metrics = linkedMapOf<String, TracingRawMetricValue>()
        for (index in 0 until metricsArray.size) {
            val pair = metricsArray[index] as? CborArray ?: continue
            if (pair.size < 2) {
                continue
            }
            val name = (pair[0] as? CborTextString)?.value ?: continue
            val value = decodeMetricValue(pair[1]) ?: continue
            metrics[name] = value
        }
        return metrics
    }

    private fun decodeMetricValue(item: CborDataItem): TracingRawMetricValue? {
        val valueArray = item as? CborArray ?: return null
        if (valueArray.size != 2) {
            return null
        }

        return when ((valueArray[0] as? CborInteger)?.longValueOrNull()) {
            COUNTER_TAG -> TracingRawMetricValue.Counter((valueArray[1] as? CborInteger)?.longValueOrNull() ?: return null)
            INT_GAUGE_TAG -> TracingRawMetricValue.IntGauge((valueArray[1] as? CborInteger)?.longValueOrNull() ?: return null)
            LABEL_TAG -> TracingRawMetricValue.Label((valueArray[1] as? CborTextString)?.value ?: return null)
            else -> null
        }
    }

    private enum class State {
        Request,
        Reply,
        DoneToSend,
        Done,
    }

    companion object {
        private const val MSG_REQUEST_ID = 0L
        private const val MSG_METRICS_REPLY_ID = 1L
        private const val MSG_DONE_ID = 2L
        private const val GET_ALL_METRICS_REQUEST_ID = 0L
        private const val GET_METRICS_REQUEST_ID = 1L
        private const val RESPONSE_METRICS_TAG = 0L
        private const val COUNTER_TAG = 0L
        private const val INT_GAUGE_TAG = 1L
        private const val LABEL_TAG = 2L
    }
}
