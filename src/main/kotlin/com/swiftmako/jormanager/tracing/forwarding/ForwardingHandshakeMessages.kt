package com.swiftmako.jormanager.tracing.forwarding

import com.swiftmako.jormanager.ktx.elementToLong
import com.swiftmako.jormanager.utils.writeCbor
import java.nio.ByteBuffer
import technology.westberg.kotlinx.cbor.model.CborArray

data class ForwardingAcceptVersion(
    val versionNumber: Long,
    val networkMagic: Long,
)

class ForwardingProposeVersions(
    private val networkMagic: Long,
) {
    fun writeToBuffer(buffer: ByteBuffer) {
        buffer.writeCbor {
            array(2) {
                int(MESSAGE_ID_PROPOSE)
                map(1) {
                    entry(FORWARDING_VERSION_1) {
                        int(networkMagic)
                    }
                }
            }
        }
    }

    companion object {
        const val MESSAGE_ID_PROPOSE = 0L
        const val FORWARDING_VERSION_1 = 1L
    }
}

object ForwardingHandshakeDecoder {
    fun decode(cborArray: CborArray): ForwardingAcceptVersion =
        when (val messageId = cborArray.elementToLong(0)) {
            MESSAGE_ID_ACCEPT -> {
                ForwardingAcceptVersion(
                    versionNumber = cborArray.elementToLong(1),
                    networkMagic = cborArray.elementToLong(2),
                )
            }

            MESSAGE_ID_REFUSE -> throw IllegalStateException("Forwarding handshake refused: ${cborArray.toDiagnosticString()}")
            else -> throw IllegalStateException("Unexpected forwarding handshake message id: $messageId")
        }

    private const val MESSAGE_ID_ACCEPT = 1L
    private const val MESSAGE_ID_REFUSE = 2L
}
