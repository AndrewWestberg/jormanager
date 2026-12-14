package com.swiftmako.jormanager.nodeclient.protocols.handshake

import com.swiftmako.jormanager.nodeclient.protocols.MiniProtocolMessage
import com.swiftmako.jormanager.utils.writeCbor
import java.nio.ByteBuffer

class MsgProposeVersions(
    private val networkMagic: Long,
    private val supportedVersions: List<Long> = SUPPORTED_VERSIONS,
) : MiniProtocolMessage {
    companion object {
        const val PROTOCOL_VERSION_13 = 13L
        const val PROTOCOL_VERSION_14 = 14L
        const val PROTOCOL_VERSION_15 = 15L
        const val PROTOCOL_VERSION_16 = 16L
        const val PROTOCOL_VERSION_17 = 17L
        val LEGACY_SUPPORTED_VERSIONS = listOf(PROTOCOL_VERSION_13, PROTOCOL_VERSION_14, PROTOCOL_VERSION_15)
        val SUPPORTED_VERSIONS = listOf(PROTOCOL_VERSION_13, PROTOCOL_VERSION_14, PROTOCOL_VERSION_15, PROTOCOL_VERSION_16, PROTOCOL_VERSION_17)

        const val MESSAGE_ID = 0L
        private const val INITIATOR_ONLY_DIFFUSION_MODE = true
        private const val PEER_SHARING_DISABLED = 0
        private const val QUERY_HANDSHAKE = false
    }

    override fun writeToBuffer(buffer: ByteBuffer) {
        require(networkMagic in 0..0xffffffffL) { "Invalid network magic" }
        require(supportedVersions.isNotEmpty()) { "Supported versions cannot be empty" }
        buffer.writeCbor {
            array(2) {
                int(MESSAGE_ID)
                map(supportedVersions.size) {
                    for (version in supportedVersions) {
                        val dataSize = if (version >= PROTOCOL_VERSION_17) 5 else 4
                        entry(version) {
                            array(dataSize) {
                                int(networkMagic)
                                bool(INITIATOR_ONLY_DIFFUSION_MODE)
                                int(PEER_SHARING_DISABLED)
                                bool(QUERY_HANDSHAKE)
                                if (version >= PROTOCOL_VERSION_17) {
                                    bool(false)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
