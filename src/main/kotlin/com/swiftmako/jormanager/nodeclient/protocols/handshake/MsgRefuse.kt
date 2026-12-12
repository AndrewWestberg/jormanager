package com.swiftmako.jormanager.nodeclient.protocols.handshake

import com.google.iot.cbor.CborArray
import com.google.iot.cbor.CborInteger
import com.swiftmako.jormanager.ktx.elementToBigInteger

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
        val reason = if (cborArray.size() >= 2) cborArray.elementAt(1) as? CborArray else null
        val parsedReasonCode =
            if (reason != null && reason.size() >= 1 && reason.elementAt(0) is CborInteger) {
                runCatching { reason.elementToBigInteger(0).longValueExact() }.getOrNull()
            } else {
                null
            }
        reasonCode = parsedReasonCode
        failedVersion =
            if (
                (parsedReasonCode == REASON_HANDSHAKE_DECODE_ERROR || parsedReasonCode == REASON_REFUSED) &&
                reason != null &&
                reason.size() >= 2 &&
                reason.elementAt(1) is CborInteger
            ) {
                runCatching { reason.elementToBigInteger(1).longValueExact() }.getOrNull()
            } else {
                null
            }
    }

    val isDecodeErrorForVersion16: Boolean
        get() = reasonCode == REASON_HANDSHAKE_DECODE_ERROR && failedVersion == MsgProposeVersions.PROTOCOL_VERSION_16

    override fun toString(): String = "MsgRefuse(reason = ${cborArray.toJsonString()})"
}
