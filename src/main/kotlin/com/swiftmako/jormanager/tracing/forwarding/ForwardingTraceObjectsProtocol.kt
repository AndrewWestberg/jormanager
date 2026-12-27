package com.swiftmako.jormanager.tracing.forwarding

import com.firehose.controllers.nodeclient.protocol.Agency
import com.swiftmako.jormanager.ktx.elementToLong
import com.swiftmako.jormanager.nodeclient.protocols.MiniProtocol
import com.swiftmako.jormanager.nodeclient.protocols.mux.muxByteBufferPool
import com.swiftmako.jormanager.tracing.TraceForwardMessage
import com.swiftmako.jormanager.utils.JormanagerCbor
import com.swiftmako.jormanager.utils.writeCbor
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.receiveAsFlow
import technology.westberg.kotlinx.cbor.model.CborArray

class ForwardingTraceObjectsProtocol(
    private val requestBlocking: Boolean = true,
    private val requestCount: Int = 25,
    private val singleReplyMode: Boolean = false,
) : MiniProtocol(protocolId = 0x0002) {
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

    private val _messages = Channel<TraceForwardMessage>(capacity = 16)
    val messages: Flow<TraceForwardMessage> = _messages.receiveAsFlow()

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
                val payload = muxByteBufferPool.borrow()
                buildTraceObjectsRequest(payload)
                state = State.Reply
                payload.flip()
            }

            State.DoneToSend -> {
                val payload = muxByteBufferPool.borrow()
                buildDone(payload)
                state = State.Done
                payload.flip()
            }

            State.Done -> muxByteBufferPool.borrow().apply {
                clear()
                limit(0)
            }

            State.Reply -> throw IllegalStateException("sendData() invalid in state $state")
        }

    override fun receiveData(payload: ByteBuffer) {
        if (state == State.Done) {
            return
        }
        if (state != State.Reply) {
            throw IllegalStateException("receiveData() invalid in state $state")
        }

        val cborArray = JormanagerCbor.permissiveProtocolCodec.decodeFirst(payload) as? CborArray
            ?: throw IOException("Expected trace objects reply array")
        val message =
            when (val messageId = cborArray.elementToLong(0)) {
                MSG_TRACE_OBJECTS_REPLY_ID -> {
                    val traceObjects = cborArray[1] as? CborArray
                        ?: throw IOException("Expected trace objects array payload")
                    TraceForwardMessage.TraceObjectsReply(traceObjects)
                }

                MSG_DONE_ID -> TraceForwardMessage.Done
                else -> throw IOException("Unexpected trace objects message id: $messageId")
            }
        _messages.trySend(message)
        state =
            when {
                message == TraceForwardMessage.Done -> State.Done
                singleReplyMode -> State.DoneToSend
                else -> State.Request
            }
    }

    private fun buildTraceObjectsRequest(buffer: ByteBuffer) {
        buffer.writeCbor {
            array(3) {
                int(MSG_TRACE_OBJECTS_REQUEST_ID)
                bool(requestBlocking)
                array(2) {
                    int(BLOCKING_REQUEST_ID)
                    int(requestCount.toLong())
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

    private enum class State {
        Request,
        Reply,
        DoneToSend,
        Done,
    }

    companion object {
        private const val MSG_TRACE_OBJECTS_REQUEST_ID = 1L
        private const val MSG_DONE_ID = 2L
        private const val MSG_TRACE_OBJECTS_REPLY_ID = 3L
        private const val BLOCKING_REQUEST_ID = 0L
    }
}
