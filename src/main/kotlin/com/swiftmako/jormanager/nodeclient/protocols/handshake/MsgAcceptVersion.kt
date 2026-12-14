package com.swiftmako.jormanager.nodeclient.protocols.handshake

import com.swiftmako.jormanager.ktx.elementToLong
import technology.westberg.kotlinx.cbor.model.CborArray
import technology.westberg.kotlinx.cbor.model.CborInteger
import technology.westberg.kotlinx.cbor.model.CborSimpleValue

class MsgAcceptVersion(
    cborArray: CborArray,
    offeredVersions: List<Long> = MsgProposeVersions.SUPPORTED_VERSIONS,
) {
    companion object {
        const val MESSAGE_ID = 1L
    }

    val versionNumber: Long
    val networkMagic: Long

    init {
        require(
            cborArray.tag == null && cborArray.size == 3 &&
                cborArray[0].tag == null && cborArray[0] is CborInteger &&
                cborArray.elementToLong(0) == MESSAGE_ID
        ) { "Invalid acceptance message" }
        require(cborArray[1].tag == null && cborArray[1] is CborInteger) { "Invalid selected version" }
        versionNumber = cborArray.elementToLong(1)
        require(versionNumber in offeredVersions) { "Unoffered version $versionNumber" }
        val data = cborArray[2] as? CborArray ?: throw IllegalArgumentException("Invalid version data")
        require(data.tag == null) { "Invalid version data" }
        val validLength =
            when {
                versionNumber >= MsgProposeVersions.PROTOCOL_VERSION_17 -> data.size == 5
                versionNumber == MsgProposeVersions.PROTOCOL_VERSION_16 -> data.size == 4 || data.size == 5
                else -> data.size == 4
            }
        require(validLength) {
            "Invalid version data length for version $versionNumber"
        }
        require((0 until data.size).all { data[it].tag == null }) { "Tagged version data" }
        require(data[0] is CborInteger) { "Invalid network magic" }
        networkMagic = data.elementToLong(0)
        require(networkMagic in 0..0xffffffffL) { "Invalid network magic" }
        val diffusionModeValid = data[1] == CborSimpleValue.TRUE || data[1] == CborSimpleValue.FALSE
        val peerSharingValid =
            data[2] is CborInteger &&
                data.elementToLong(2).let { it == 0L || it == 1L }
        val queryValid = data[3] == CborSimpleValue.FALSE
        val perasValid = data.size < 5 || data[4] == CborSimpleValue.FALSE
        require(diffusionModeValid && peerSharingValid && queryValid && perasValid) { "Unsupported negotiated version data" }
    }

    override fun toString(): String = "MsgAcceptVersion(messageId = $MESSAGE_ID, versionNumber = $versionNumber, networkMagic = $networkMagic)"
}
