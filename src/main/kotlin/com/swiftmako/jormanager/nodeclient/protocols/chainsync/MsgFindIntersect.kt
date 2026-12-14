package com.swiftmako.jormanager.nodeclient.protocols.chainsync

import com.swiftmako.jormanager.nodeclient.protocols.MiniProtocolMessage
import com.swiftmako.jormanager.utils.writeCbor
import java.nio.ByteBuffer

class MsgFindIntersect(
    private val intersectBlocks: List<Pair<Long, ByteArray>>,
    private val includeOrigin: Boolean = false,
) : MiniProtocolMessage {
    companion object {
        private const val MESSAGE_ID = 4L
    }

    override fun writeToBuffer(buffer: ByteBuffer) {
        val pointCount = intersectBlocks.size + if (includeOrigin) 1 else 0
        buffer.writeCbor {
            array(2) {
                int(MESSAGE_ID)
                array(pointCount) {
                    intersectBlocks.forEach { block ->
                        array(2) {
                            int(block.first)
                            bytes(block.second)
                        }
                    }
                    if (includeOrigin) {
                        array(0) {}
                    }
                }
            }
        }
    }
}
