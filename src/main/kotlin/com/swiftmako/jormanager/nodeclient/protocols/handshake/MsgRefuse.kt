package com.swiftmako.jormanager.nodeclient.protocols.handshake

import com.swiftmako.jormanager.ktx.elementToLong
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborInteger

class MsgRefuse(
    private val cborArray: CborArray
) {
    companion object {
        const val MESSAGE_ID = 2L
        const val REASON_VERSION_MISMATCH = 0L
        const val REASON_HANDSHAKE_DECODE_ERROR = 1L
        const val REASON_REFUSED = 2L
    }

    val reasonCode: Long?
    val failedVersion: Long?

    init {
        val reason = if (cborArray.size >= 2) cborArray[1] as? CborArray else null
        val parsedReasonCode =
            if (reason != null && reason.size >= 1 && reason[0] is CborInteger) {
                runCatching { reason.elementToLong(0) }.getOrNull()
            } else {
                null
            }
        reasonCode = parsedReasonCode
        failedVersion =
            if (
                (parsedReasonCode == REASON_HANDSHAKE_DECODE_ERROR || parsedReasonCode == REASON_REFUSED) &&
                reason != null &&
                reason.size >= 2 &&
                reason[1] is CborInteger
            ) {
                runCatching { reason.elementToLong(1) }.getOrNull()
            } else {
                null
            }
    }

    val isDecodeErrorForVersion16: Boolean
        get() = reasonCode == REASON_HANDSHAKE_DECODE_ERROR && failedVersion == MsgProposeVersions.PROTOCOL_VERSION_16

    val isDecodeErrorForVersion17: Boolean
        get() = reasonCode == REASON_HANDSHAKE_DECODE_ERROR && failedVersion == MsgProposeVersions.PROTOCOL_VERSION_17

    fun stepDownVersions(offered: List<Long>): List<Long>? =
        when {
            isDecodeErrorForVersion17 ->
                offered.filter { it < MsgProposeVersions.PROTOCOL_VERSION_17 }.takeIf { it.isNotEmpty() && it != offered }
            isDecodeErrorForVersion16 ->
                offered.filter { it < MsgProposeVersions.PROTOCOL_VERSION_16 }.takeIf { it.isNotEmpty() && it != offered }
            else -> null
        }

    override fun toString(): String = "MsgRefuse(reason = ${cborArray.toDiagnosticString()})"
}
