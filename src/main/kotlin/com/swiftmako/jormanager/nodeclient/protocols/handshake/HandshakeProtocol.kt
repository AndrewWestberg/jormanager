package com.swiftmako.jormanager.nodeclient.protocols.handshake

import com.firehose.controllers.nodeclient.protocol.Agency
import com.swiftmako.jormanager.ktx.elementToLong
import com.swiftmako.jormanager.nodeclient.protocols.MiniProtocol
import com.swiftmako.jormanager.nodeclient.protocols.mux.muxByteBufferPool
import com.swiftmako.jormanager.utils.JormanagerCbor
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import org.slf4j.LoggerFactory
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborInteger

class HandshakeRefusedException(
    val refuse: MsgRefuse,
) : IOException("Handshake Failed: $refuse")

class HandshakeProtocol(
    private val networkMagic: Long,
    private val supportedVersions: List<Long> = MsgProposeVersions.SUPPORTED_VERSIONS,
) : MiniProtocol(protocolId = 0x0000) {
    private val log by lazy { LoggerFactory.getLogger("HandshakeProtocol") }

    private var state = State.Propose
        set(value) {
            field = value
            _agencyFlow.tryEmit(agency)
        }

    private val _agencyFlow = MutableSharedFlow<Agency>(replay = 1, extraBufferCapacity = 4).apply { tryEmit(agency) }
    override val agencyFlow: Flow<Agency> = _agencyFlow

    override val rxBufferSize: Int = 64 * 1024

    override val agency: Agency
        get() =
            when (state) {
                State.Propose -> Agency.Client
                State.Confirm -> Agency.Server
                State.Done -> Agency.None
            }

    lateinit var msgAcceptVersion: MsgAcceptVersion

    override fun shutdown() {
        state = State.Done
    }

    override suspend fun sendData(): ByteBuffer {
        log.debug("send: {}", state)
        return when (state) {
            State.Propose -> {
                val payload = muxByteBufferPool.borrow()
                MsgProposeVersions(networkMagic, supportedVersions).writeToBuffer(payload)
                state = State.Confirm
                payload.flip()
            }
            else -> throw IllegalStateException("We should not call sendData() when we're in a $state state!")
        }
    }

    override fun receiveData(payload: ByteBuffer) {
        when (state) {
            State.Confirm -> {
                try {
                    val cborArray = JormanagerCbor.protocolCodec.decodeFull(payload) as? CborArray
                        ?: throw IOException("Invalid handshake message")
                    require(cborArray.size > 0 && cborArray[0] is CborInteger) { "Invalid handshake message ID" }
                    when (cborArray.elementToLong(0)) {
                        MsgAcceptVersion.MESSAGE_ID -> {
                            val accepted = MsgAcceptVersion(cborArray, supportedVersions)
                            if (accepted.networkMagic != networkMagic) {
                                throw IOException("Handshake succeeded, but networkMagic did not match!")
                            }
                            msgAcceptVersion = accepted
                            state = State.Done
                            log.info("Handshake Successful: $msgAcceptVersion")
                        }
                        MsgRefuse.MESSAGE_ID -> throw HandshakeRefusedException(MsgRefuse(cborArray))
                        else -> throw IOException("Unexpected Message: ${cborArray.toDiagnosticString()}")
                    }
                } catch (e: RuntimeException) {
                    throw IOException("Invalid handshake response", e)
                }
            }
            else -> throw IllegalStateException("We should not call receiveData() when we're in a $state state!")
        }
    }

    enum class State {
        Propose,
        Confirm,
        Done,
    }
}
