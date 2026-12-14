package com.swiftmako.jormanager.nodeclient.protocols.txsubmission2

import com.swiftmako.jormanager.nodeclient.protocols.MiniProtocolMessage
import com.swiftmako.jormanager.utils.writeCbor
import java.nio.ByteBuffer

class MsgInit : MiniProtocolMessage {
    override fun writeToBuffer(buffer: ByteBuffer) {
        buffer.writeCbor {
            array(1) {
                int(MESSAGE_ID)
            }
        }
    }

    companion object {
        private const val MESSAGE_ID = 6L
    }
}
