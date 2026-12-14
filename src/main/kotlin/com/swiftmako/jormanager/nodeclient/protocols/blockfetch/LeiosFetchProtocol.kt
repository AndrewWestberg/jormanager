package com.swiftmako.jormanager.nodeclient.protocols.blockfetch

import com.firehose.controllers.nodeclient.protocol.Agency
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.nodeclient.protocols.MiniProtocol
import com.swiftmako.jormanager.nodeclient.protocols.mux.muxByteBufferPool
import com.swiftmako.jormanager.utils.JormanagerCbor
import com.swiftmako.jormanager.utils.requireOutermostTag
import com.swiftmako.jormanager.utils.requireUntaggedArray
import com.swiftmako.jormanager.utils.requireUntaggedBytes
import com.swiftmako.jormanager.utils.requireUntaggedInteger
import java.math.BigInteger
import java.nio.ByteBuffer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import technology.westberg.kotlinx.cbor.dsl.cborBytes

/** Node-to-node LeiosFetch (mini-protocol 19). One request at a time per connection. */
class LeiosFetchProtocol(
    private val isCurrent: (Long) -> Boolean,
    private val maxClosureBytes: Long = 256L * 1024 * 1024
) : MiniProtocol(19) {
    override val rxBufferSize = 1_048_576

    private enum class State { Idle, Busy, Done }

    @Volatile private var state = State.Idle
        set(value) {
            field = value
            updates.tryEmit(agency)
        }
    private val updates = MutableSharedFlow<Agency>(replay = 1, extraBufferCapacity = 4).apply { tryEmit(Agency.Client) }
    override val agencyFlow: Flow<Agency> = updates
    override val agency: Agency get() = when (state) {
        State.Idle -> Agency.Client
        State.Busy -> Agency.Server
        State.Done -> Agency.None
    }

    private data class Request(
        val wire: ByteArray,
        val reply: CompletableDeferred<ByteArray>
    )

    private val requests = Channel<Request>(1)
    private val mutex = Mutex()

    @Volatile private var pending: Request? = null

    override suspend fun sendData(): ByteBuffer {
        val request = requests.receive()
        check(state == State.Idle)
        pending = request
        state = State.Busy
        return muxByteBufferPool.borrow().also {
            it.put(request.wire)
            it.flip()
        }
    }

    override fun receiveData(payload: ByteBuffer) {
        val request = pending ?: throw IllegalStateException("Unexpected LeiosFetch response")
        try {
            val bytes = ByteArray(payload.remaining())
            payload.get(bytes)
            request.reply.complete(bytes)
        } catch (e: Throwable) {
            request.reply.completeExceptionally(e)
            throw e
        } finally {
            pending = null
            if (state != State.Done) state = State.Idle
        }
    }

    override fun shutdown() {
        state = State.Done
        requests.close()
        pending?.reply?.completeExceptionally(IllegalStateException("LeiosFetch connection closed"))
    }

    suspend fun acquire(
        slot: Long,
        hash: ByteArray,
        size: Long,
        generation: Long
    ): LeiosContentResolver.Closure =
        mutex.withLock {
            require(slot >= 0 && hash.size == 32 && size in 1L..600_000L)

            suspend fun exchange(wire: ByteArray): ByteArray {
                check(isCurrent(generation)) { "Stale LeiosFetch generation" }
                val reply = CompletableDeferred<ByteArray>()
                requests.send(Request(wire, reply))
                val response = withTimeout(120_000) { reply.await() }
                check(isCurrent(generation)) { "Stale LeiosFetch generation" }
                return response
            }
            try {
                val blockRequest =
                    cborBytes {
                        array(2) {
                            int(1)
                            array(2) {
                                uint(slot.toULong())
                                bytes(hash)
                            }
                        }
                    }
                val response = JormanagerCbor.decodeLedger(exchange(blockRequest)).requireUntaggedArray()
                require(response.size == 2 && response[0].requireUntaggedInteger() == BigInteger.TWO) { "Invalid Leios block response" }
                val body = response[1].requireOutermostTag(24).requireUntaggedBytes { "Invalid Leios block payload" }
                require(body.size <= 600_000)
                val refs = LeiosContentResolver.references(hash, size, body)
                require(refs.isNotEmpty() && refs.size <= 17142)
                require(maxClosureBytes > 0 && refs.sumOf { it.second } <= maxClosureBytes) { "Leios closure exceeds configured memory limit" }
                val transactions = HashMap<String, ByteArray>()
                var first = 0
                while (first < refs.size) {
                    val offsets = ArrayList<Int>()
                    var total = 0L
                    var next = first
                    while (next < refs.size) {
                        val n = refs[next].second
                        require(n in 1L..500_000L) { "Leios transaction too large or empty" }
                        if (offsets.isNotEmpty() && total + n > 500_000) break
                        offsets.add(next++)
                        total += n
                    }
                    val groups = offsets.groupBy { it / 64 }
                    val txRequest =
                        cborBytes {
                            array(3) {
                                int(3)
                                array(2) {
                                    uint(slot.toULong())
                                    bytes(hash)
                                }
                                map(groups.size) {
                                    for ((group, members) in groups) {
                                        var bits = 0UL
                                        for (offset in members) bits = bits or (1UL shl (63 - (offset % 64)))
                                        val mask = ByteArray(8) { i -> ((bits shr ((7 - i) * 8)) and 0xffUL).toByte() }
                                        entry(group.toULong()) {
                                            bytes(mask)
                                        }
                                    }
                                }
                            }
                        }
                    val txResponse = JormanagerCbor.decodeLedger(exchange(txRequest)).requireUntaggedArray()
                    require(txResponse.size == 2 && txResponse[0].requireUntaggedInteger() == BigInteger.valueOf(4)) { "Invalid Leios transaction response" }
                    val txs = txResponse[1].requireUntaggedArray()
                    require(txs.size == offsets.size) { "Incomplete Leios closure" }
                    for ((position, offset) in offsets.withIndex()) {
                        val key = refs[offset].first
                        val txBytes = txs[position].requireOutermostTag(24).requireUntaggedBytes()
                        require(transactions.put(key.toHexString(), txBytes) == null) { "Duplicate Leios transaction" }
                    }
                    first = next
                }
                LeiosContentResolver.resolve(hash, size, body, transactions)
            } catch (e: Throwable) {
                // A timed-out or cancelled in-flight reply cannot be assigned to a later request.
                shutdown()
                throw e
            }
        }
}
