package com.swiftmako.jormanager.nodeclient.protocols.handshake

import com.google.iot.cbor.CborArray
import com.google.iot.cbor.CborInteger
import com.google.iot.cbor.CborSimple
import com.google.iot.cbor.CborTag
import com.swiftmako.jormanager.ktx.elementToBigInteger

import java.math.BigInteger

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
            cborArray.tag == CborTag.UNTAGGED && cborArray.size() == 3 &&
                cborArray.elementAt(0).tag == CborTag.UNTAGGED && cborArray.elementAt(0) is CborInteger &&
                cborArray.elementToBigInteger(0).longValueExact() == MESSAGE_ID
        ) { "Invalid acceptance message" }
        require(cborArray.elementAt(1).tag == CborTag.UNTAGGED && cborArray.elementAt(1) is CborInteger) { "Invalid selected version" }
        versionNumber = cborArray.elementToBigInteger(1).longValueExact()
        require(versionNumber in offeredVersions) { "Unoffered version $versionNumber" }
        val data = cborArray.elementAt(2) as? CborArray ?: throw IllegalArgumentException("Invalid version data")
        require(data.tag == CborTag.UNTAGGED) { "Invalid version data" }
        val validLength =
            when {
                versionNumber >= MsgProposeVersions.PROTOCOL_VERSION_17 -> data.size() == 5
                versionNumber == MsgProposeVersions.PROTOCOL_VERSION_16 -> data.size() == 4 || data.size() == 5
                else -> data.size() == 4
            }
        require(validLength) {
            "Invalid version data length for version $versionNumber"
        }
        require((0 until data.size()).all { data.elementAt(it).tag == CborTag.UNTAGGED }) { "Tagged version data" }
        require(data.elementAt(0) is CborInteger) { "Invalid network magic" }
        networkMagic = data.elementToBigInteger(0).longValueExact()
        require(networkMagic in 0..0xffffffffL) { "Invalid network magic" }
        val diffusionModeValid = data.elementAt(1) == CborSimple.TRUE || data.elementAt(1) == CborSimple.FALSE
        val peerSharingValid =
            data.elementAt(2) is CborInteger &&
                data.elementToBigInteger(2).let { it == BigInteger.ZERO || it == BigInteger.ONE }
        val queryValid = data.elementAt(3) == CborSimple.FALSE
        val perasValid = data.size() < 5 || data.elementAt(4) == CborSimple.FALSE
        require(diffusionModeValid && peerSharingValid && queryValid && perasValid) { "Unsupported negotiated version data" }
    }

    override fun toString(): String = "MsgAcceptVersion(messageId = $MESSAGE_ID, versionNumber = $versionNumber, networkMagic = $networkMagic)"
}
