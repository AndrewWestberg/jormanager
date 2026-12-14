package com.swiftmako.jormanager.nodeclient.protocols.blockfetch

import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.DecodedTransactionBatch
import com.swiftmako.jormanager.utils.Blake2b
import com.swiftmako.jormanager.utils.JormanagerCbor
import com.swiftmako.jormanager.utils.requireUntaggedBytes
import com.swiftmako.jormanager.utils.requireUntaggedEntries
import com.swiftmako.jormanager.utils.requireUntaggedUnsigned
import java.math.BigInteger

/** Pure interpretation of a LeiosFetch/LeiosDB EB body and its complete ordered closure.
 * The caller must establish which announced EB was certified; a certificate does not itself contain that hash.
 */
object LeiosContentResolver {
    data class Entry(
        val fullTransactionHash: ByteArray,
        val size: Long,
        val batch: DecodedTransactionBatch
    )

    data class Closure(
        val ebHash: ByteArray,
        val entries: List<Entry>
    )

    fun references(
        certifiedEbHash: ByteArray,
        announcedSize: Long,
        body: ByteArray
    ): List<Pair<ByteArray, Long>> {
        require(certifiedEbHash.size == 32 && announcedSize >= 0)
        require(body.size.toLong() == announcedSize) { "Endorser body size mismatch" }
        require(Blake2b.hash256(body).contentEquals(certifiedEbHash)) { "Endorser body hash mismatch" }
        val entries = JormanagerCbor.decodeLedger(body).requireUntaggedEntries()
        require(entries.isNotEmpty()) { "Empty endorser block" }
        val seen = HashSet<String>()
        return entries.map { (key, value) ->
            val hash = key.requireUntaggedBytes()
            require(hash.size == 32)
            val id = hash.toHexString()
            require(seen.add(id)) { "Duplicate endorser transaction" }
            val sizeValue = value.requireUntaggedUnsigned()
            require(sizeValue <= BigInteger.valueOf(0xffffffffL))
            hash to sizeValue.toLong()
        }
    }

    fun resolve(
        certifiedEbHash: ByteArray,
        announcedSize: Long,
        body: ByteArray,
        transactionsByHash: Map<String, ByteArray>
    ): Closure {
        val refs = references(certifiedEbHash, announcedSize, body)
        val resolved = refs.map { (hash, size) ->
            val id = hash.toHexString()
            val bytes = requireNotNull(transactionsByHash[id]) { "Missing endorser transaction $id" }
            require(bytes.size.toLong() == size && Blake2b.hash256(bytes).contentEquals(hash)) { "Endorser transaction commitment mismatch" }
            Entry(hash, size, DijkstraBlockDecoder.decodeIncludedTransaction(bytes))
        }
        return Closure(certifiedEbHash.copyOf(), resolved)
    }
}
