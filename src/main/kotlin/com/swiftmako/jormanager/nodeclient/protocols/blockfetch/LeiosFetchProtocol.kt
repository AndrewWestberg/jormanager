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
import kotlinx.coroutines.channels.ClosedReceiveChannelException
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
    private val wireLock = Any()
    private var pending: Request? = null

    override suspend fun sendDataOrNull(): ByteBuffer? {
        val request = requests.receiveCatching().getOrNull() ?: return null
        synchronized(wireLock) {
            if (state == State.Done) {
                request.reply.completeExceptionally(IllegalStateException("LeiosFetch connection closed"))
                return null
            }
            check(state == State.Idle) { "LeiosFetch send in unexpected state $state" }
            pending = request
            state = State.Busy
        }
        return muxByteBufferPool.borrow().also {
            it.put(request.wire)
            it.flip()
        }
    }

    override suspend fun sendData(): ByteBuffer = sendDataOrNull() ?: throw ClosedReceiveChannelException("LeiosFetch connection closed")

    override fun receiveData(payload: ByteBuffer) {
        val request =
            synchronized(wireLock) {
                if (state == State.Done) return
                pending ?: throw IllegalStateException("Unexpected LeiosFetch response")
            }
        try {
            val bytes = ByteArray(payload.remaining())
            payload.get(bytes)
            request.reply.complete(bytes)
        } catch (e: Throwable) {
            request.reply.completeExceptionally(e)
            throw e
        } finally {
            synchronized(wireLock) {
                if (pending === request) pending = null
                if (state != State.Done) state = State.Idle
            }
        }
    }

    override fun shutdown() {
        val inFlight =
            synchronized(wireLock) {
                if (state == State.Done) return
                state = State.Done
                pending.also { pending = null }
            }
        requests.close()
        while (true) {
            val queued = requests.tryReceive().getOrNull() ?: break
            queued.reply.completeExceptionally(IllegalStateException("LeiosFetch connection closed"))
        }
        inFlight?.reply?.completeExceptionally(IllegalStateException("LeiosFetch connection closed"))
    }

    suspend fun acquire(
        slot: Long,
        hash: ByteArray,
        size: Long,
        generation: Long
    ): LeiosContentResolver.Closure? =
        mutex.withLock {
            require(slot >= 0 && hash.size == 32 && size in 1L..600_000L)

            suspend fun exchange(wire: ByteArray): ByteArray? {
                if (!isCurrent(generation)) return null
                val reply = CompletableDeferred<ByteArray>()
                val response =
                    try {
                        requests.send(Request(wire, reply))
                        withTimeout(120_000) { reply.await() }
                    } catch (e: Throwable) {
                        // A timed-out, cancelled, or failed in-flight reply cannot be assigned to a later request.
                        shutdown()
                        throw e
                    }
                if (!isCurrent(generation)) return null
                return response
            }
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
            val blockResponseBytes = exchange(blockRequest) ?: return@withLock null
            val response = JormanagerCbor.decodeLedger(blockResponseBytes).requireUntaggedArray()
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
                val txResponseBytes = exchange(txRequest) ?: return@withLock null
                val txResponse = JormanagerCbor.decodeLedger(txResponseBytes).requireUntaggedArray()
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
        }
}
