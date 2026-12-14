package com.swiftmako.jormanager.nodeclient.protocols.chainsync

import com.swiftmako.jormanager.nodeclient.protocols.MiniProtocolMessage
import com.swiftmako.jormanager.utils.writeCbor
import java.nio.ByteBuffer

class MsgRequestNext : MiniProtocolMessage {
    override fun writeToBuffer(buffer: ByteBuffer) {
        buffer.writeCbor {
            array(1) {
                int(MESSAGE_ID)
            }
        }
    }

    companion object {
        private const val MESSAGE_ID = 0L
    }
}
