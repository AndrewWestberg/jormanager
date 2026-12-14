package com.swiftmako.jormanager.nodeclient.protocols.keepalive

import com.swiftmako.jormanager.nodeclient.protocols.MiniProtocolMessage
import com.swiftmako.jormanager.utils.writeCbor
import java.nio.ByteBuffer

class MsgKeepAlive(
    val cookie: Short
) : MiniProtocolMessage {
    companion object {
        const val MESSAGE_ID = 0L
    }

    override fun writeToBuffer(buffer: ByteBuffer) {
        buffer.writeCbor {
            array(2) {
                int(MESSAGE_ID)
                int(cookie)
            }
        }
    }
}
