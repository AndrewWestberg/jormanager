package com.swiftmako.jormanager.nodeclient.protocols.blockfetch

import com.swiftmako.jormanager.nodeclient.protocols.MiniProtocolMessage
import com.swiftmako.jormanager.utils.writeCbor
import java.nio.ByteBuffer

class MsgRequestRange(
    private val start: Pair<Long, ByteArray>,
    private val end: Pair<Long, ByteArray>
) : MiniProtocolMessage {
    companion object {
        private const val MESSAGE_ID = 0L
    }

    override fun writeToBuffer(buffer: ByteBuffer) {
        buffer.writeCbor {
            array(3) {
                int(MESSAGE_ID)
                array(2) {
                    int(start.first)
                    bytes(start.second)
                }
                array(2) {
                    int(end.first)
                    bytes(end.second)
                }
            }
        }
    }
}
