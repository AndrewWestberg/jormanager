package com.swiftmako.jormanager.nodeclient.protocols.keepalive

import com.swiftmako.jormanager.ktx.elementToLong
import technology.westberg.kotlinx.cbor.model.CborArray

class MsgKeepAliveResponse(
    cborArray: CborArray
) {
    companion object {
        const val MESSAGE_ID = 1L
    }

    val cookie: Short by lazy { cborArray.elementToLong(1).toShort() }

    override fun toString(): String = "MsgKeepAliveResponse(cookie = $cookie)"
}
