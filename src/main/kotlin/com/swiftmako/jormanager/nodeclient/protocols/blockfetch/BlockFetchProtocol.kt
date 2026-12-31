package com.swiftmako.jormanager.nodeclient.protocols.blockfetch

import com.firehose.controllers.nodeclient.protocol.Agency
import com.swiftmako.jormanager.ktx.elementToByteArray
import com.swiftmako.jormanager.ktx.elementToLong
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.DecodedLedgerBlock
import com.swiftmako.jormanager.nodeclient.protocols.MiniProtocol
import com.swiftmako.jormanager.nodeclient.protocols.NetworkChainSession
import com.swiftmako.jormanager.nodeclient.protocols.mux.muxByteBufferPool
import com.swiftmako.jormanager.services.ChainIngestionCoordinator
import com.swiftmako.jormanager.utils.JormanagerCbor
import com.swiftmako.jormanager.utils.rawBytes
import com.swiftmako.jormanager.utils.requireUntaggedArray
import com.swiftmako.jormanager.utils.requireUntaggedInteger
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.floor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import org.slf4j.LoggerFactory
import technology.westberg.kotlinx.cbor.model.CborArray

/** Fetches exactly the headers delivered on this connection, never from a global tip. */
class BlockFetchProtocol(
    private val session: NetworkChainSession,
    private val leios: LeiosFetchProtocol,
    scope: CoroutineScope,
    private val maxBatchSize: Int = session.maxBatchSize,
) : MiniProtocol(protocolId = 0x0003.toShort()) {
    companion object {
        const val MAX_BATCH_SIZE = NetworkChainSession.MAX_BATCH_SIZE
        private val DECODE_PARALLELISM = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
    }

    private val log = LoggerFactory.getLogger("LedgerDao")
    private var nextLogTime = Long.MIN_VALUE
    override val rxBufferSize = 8_388_608

    private enum class State { Idle, Busy, Streaming, Done }

    @Volatile private var state = State.Idle
        set(value) {
            field = value
            agencyUpdates.tryEmit(agency)
        }
    private val agencyUpdates = MutableSharedFlow<Agency>(replay = 1, extraBufferCapacity = 4).apply { tryEmit(agency) }
    override val agencyFlow: Flow<Agency> = agencyUpdates
    override val agency: Agency get() = when (state) {
        State.Idle -> Agency.Client
        State.Busy, State.Streaming -> Agency.Server
        State.Done -> Agency.None
    }

    private data class FetchedBatch(
        val requests: List<NetworkChainSession.Request>,
        val payloads: Result<List<Pair<Int, ByteArray>>>,
    )

    private data class DecodedBatch(
        val requests: List<NetworkChainSession.Request>,
        val decoded: Result<List<Result<Pair<Int, DecodedLedgerBlock>>>>,
    )

    private val permits = Semaphore(2)
    private val wireLock = Any()
    private var current: List<NetworkChainSession.Request>? = null
    private var receivedCount = 0
    private val pending = mutableListOf<Pair<Int, ByteArray>>()

    init {
        require(maxBatchSize in 1..session.maxBatchSize) { "Invalid maxBatchSize $maxBatchSize" }
    }

    private fun releaseBatch(sessionCount: Int) {
        repeat(sessionCount) { session.release() }
        permits.release()
    }

    private val batches = Channel<FetchedBatch>(2, onUndeliveredElement = { releaseBatch(it.requests.size) })
    private val decodedBatches = Channel<DecodedBatch>(2, onUndeliveredElement = { releaseBatch(it.requests.size) })

    private val decodeWorker = scope.launch(Dispatchers.Default) {
        for (batch in batches) {
            var handedOff = false
            try {
                val first = batch.requests.first()
                val decoded =
                    if (first.generation != session.generation) {
                        Result.success(emptyList())
                    } else {
                        batch.payloads.map { blocks ->
                            decodeBatchInParallel(blocks, first.generation)
                        }
                    }
                decodedBatches.send(DecodedBatch(batch.requests, decoded))
                handedOff = true
            } finally {
                if (!handedOff) releaseBatch(batch.requests.size)
            }
        }
    }

    private val worker = scope.launch(Dispatchers.IO) {
        for (batch in decodedBatches) {
            var remainingSessionPermits = batch.requests.size
            try {
                val first = batch.requests.first()
                if (first.generation == session.generation) {
                    val blocks =
                        try {
                            batch.decoded.getOrThrow()
                        } catch (e: Exception) {
                            if (!session.isCurrentGeneration(first.generation)) continue
                            throw recordFailure(first, null, e)
                        }
                    if (blocks.size == batch.requests.size) {
                        var index = 0
                        while (index < batch.requests.size) {
                            val request = batch.requests[index]
                            if (request.generation != session.generation) break
                            val (era, decoded) =
                                try {
                                    blocks[index].getOrThrow()
                                } catch (e: CancellationException) {
                                    if (!session.isCurrentGeneration(request.generation)) break
                                    throw e
                                } catch (e: Exception) {
                                    if (!session.isCurrentGeneration(request.generation)) break
                                    throw recordFailure(request, null, e)
                                }
                            if (requiresSingleBlockAdoption(decoded)) {
                                if (!saveDecoded(request, era, decoded)) break
                                session.release()
                                remainingSessionPermits--
                                index++
                            } else {
                                val run = ArrayList<ChainIngestionCoordinator.PendingBlock>()
                                var lastBlockNumber = blockNumberOf(decoded)
                                run.add(ChainIngestionCoordinator.PendingBlock(era, decoded, request.point))
                                var nextIndex = index + 1
                                while (nextIndex < batch.requests.size) {
                                    val nextReq = batch.requests[nextIndex]
                                    if (nextReq.generation != request.generation) break
                                    val nextPair = blocks[nextIndex].getOrNull() ?: break
                                    if (requiresSingleBlockAdoption(nextPair.second)) break
                                    run.add(ChainIngestionCoordinator.PendingBlock(nextPair.first, nextPair.second, nextReq.point))
                                    lastBlockNumber = blockNumberOf(nextPair.second)
                                    nextIndex++
                                }
                                currentCoroutineContext().ensureActive()
                                val adopted =
                                    try {
                                        session.adoptBatch(request.generation, run)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        throw recordFailure(request, null, e)
                                    }
                                if (!adopted) break
                                logSavedBlock(lastBlockNumber)
                                repeat(run.size) { session.release() }
                                remainingSessionPermits -= run.size
                                index = nextIndex
                            }
                        }
                    }
                }
            } finally {
                releaseBatch(remainingSessionPermits)
            }
        }
    }

    private suspend fun decodeBatchInParallel(
        blocks: List<Pair<Int, ByteArray>>,
        expectedGeneration: Long,
    ): List<Result<Pair<Int, DecodedLedgerBlock>>> {
        if (blocks.isEmpty()) return emptyList()
        if (blocks.size == 1) {
            val (era, bytes) = blocks[0]
            return listOf(runCatching { era to LedgerBlockDecoder.decode(era, bytes, session.byronEpochSlots) })
        }
        val parallelism = minOf(blocks.size, DECODE_PARALLELISM)
        val results = arrayOfNulls<Result<Pair<Int, DecodedLedgerBlock>>>(blocks.size)
        val nextIndex = AtomicInteger(0)
        coroutineScope {
            repeat(parallelism) {
                launch {
                    while (true) {
                        if (expectedGeneration != session.generation) break
                        val idx = nextIndex.getAndIncrement()
                        if (idx >= blocks.size) break
                        val (era, bytes) = blocks[idx]
                        results[idx] = runCatching {
                            era to LedgerBlockDecoder.decode(era, bytes, session.byronEpochSlots)
                        }
                    }
                }
            }
        }
        return results.map { it ?: Result.failure(CancellationException("Stale generation during block decode")) }
    }

    private fun requiresSingleBlockAdoption(decoded: DecodedLedgerBlock): Boolean = decoded.leiosCertificate != null || decoded.headerDetails?.announcement != null

    private fun blockNumberOf(decoded: DecodedLedgerBlock): Long = (decoded.byronHeader?.blockNumber ?: requireNotNull(decoded.headerDetails).blockNumber).longValueExact()

    internal fun unwrapBlockEnvelope(encoded: ByteArray): Pair<Int, ByteArray> {
        // Fast path for the standard 2-element definite-length CBOR array [tag, block].
        if (encoded.size > 2 && encoded[0] == 0x82.toByte()) {
            val tag = encoded[1].toInt() and 0xff
            if (tag in 0..8) {
                val era = if (tag < 2) 0 else tag - 1
                val block = if (era == 0) encoded else encoded.copyOfRange(2, encoded.size)
                return era to block
            }
        }
        val envelope = JormanagerCbor.decodeLedger(encoded).requireUntaggedArray()
        require(envelope.size == 2) { "Invalid Cardano block envelope" }
        // Cardano's disk-compatible block tags reserve 0 and 1 for Byron blocks.
        val tag = envelope[0].requireUntaggedInteger().intValueExact()
        require(tag in 0..8) { "Unknown Cardano block tag $tag" }
        val era = if (tag < 2) 0 else tag - 1
        val block = if (era == 0) encoded else envelope[1].rawBytes()
        return era to block
    }

    override suspend fun sendData(): ByteBuffer {
        check(state == State.Idle)
        permits.acquire()
        var batch: List<NetworkChainSession.Request>? = null
        var buffer: ByteBuffer? = null
        var handedOff = false
        try {
            batch = session.nextBatch(maxBatchSize)
            currentCoroutineContext().ensureActive()
            val firstPoint = batch
                .first()
                .point.slot
                .toLong() to batch
                .first()
                .point.hash
                .hexToByteArray()
            val lastPoint = batch
                .last()
                .point.slot
                .toLong() to batch
                .last()
                .point.hash
                .hexToByteArray()
            buffer = muxByteBufferPool.borrow()
            MsgRequestRange(firstPoint, lastPoint).writeToBuffer(buffer)
            buffer.flip()
            currentCoroutineContext().ensureActive()
            synchronized(wireLock) {
                check(state == State.Idle) { "Block fetch is shut down" }
                current = batch
                receivedCount = 0
                pending.clear()
                state = State.Busy
                handedOff = true
            }
            return buffer
        } finally {
            if (!handedOff) {
                buffer?.let { muxByteBufferPool.recycle(it) }
                releaseBatch(batch?.size ?: 0)
            }
        }
    }

    override fun receiveData(payload: ByteBuffer) {
        while (payload.hasRemaining()) {
            val message = JormanagerCbor.protocolCodec.decodeFirst(payload) as CborArray
            val id = message.elementToLong(0)
            when (state) {
                State.Busy -> when (id) {
                    MsgStartBatch.MESSAGE_ID -> synchronized(wireLock) {
                        if (current != null) state = State.Streaming
                    }
                    MsgNoBlocks.MESSAGE_ID -> transfer { requests ->
                        Result.failure(
                            IllegalStateException(
                                "Requested block range unavailable at ${requests.first().point}..${requests.last().point}"
                            )
                        )
                    }
                    else -> error("Unexpected block fetch message $id")
                }
                State.Streaming -> when (id) {
                    MsgBlock.MESSAGE_ID -> {
                        val activeBatch = synchronized(wireLock) {
                            val requests = current ?: return@synchronized null
                            check(receivedCount < requests.size) {
                                "More blocks returned than requested (${requests.size})"
                            }
                            receivedCount++
                            requests
                        } ?: continue
                        if (activeBatch.first().generation == session.generation) {
                            val encoded = message.elementToByteArray(1)
                            val unwrapped = unwrapBlockEnvelope(encoded)
                            synchronized(wireLock) {
                                if (current === activeBatch) pending.add(unwrapped)
                            }
                        }
                    }
                    MsgBatchDone.MESSAGE_ID -> transfer { requests ->
                        when {
                            receivedCount != requests.size ->
                                Result.failure(
                                    IllegalStateException(
                                        "Truncated block batch at ${requests[receivedCount].point}: expected ${requests.size}, received $receivedCount"
                                    )
                                )
                            requests.first().generation != session.generation -> Result.success(emptyList())
                            pending.size != requests.size -> Result.success(emptyList())
                            else -> Result.success(pending.toList())
                        }
                    }
                    else -> error("Unexpected streaming block fetch message $id")
                }
                State.Done -> return
                else -> error("Unexpected block fetch response in $state")
            }
        }
    }

    private fun transfer(payloads: (List<NetworkChainSession.Request>) -> Result<List<Pair<Int, ByteArray>>>) {
        var failed = false
        synchronized(wireLock) {
            val requests = current ?: return
            val item = FetchedBatch(requests, payloads(requests))
            current = null
            pending.clear()
            receivedCount = 0
            if (batches.trySend(item).isSuccess) {
                state = State.Idle
            } else {
                releaseBatch(requests.size)
                failed = true
            }
        }
        check(!failed) { "Block fetch processing channel closed or full" }
    }

    private fun recordFailure(
        request: NetworkChainSession.Request,
        commitment: String?,
        cause: Exception,
    ): IllegalStateException {
        val content = commitment?.let { "Leios commitment $it" } ?: "Block"
        val contextual = IllegalStateException("$content at ${request.point}: ${cause.message ?: "acquisition failed"}", cause)
        if (session.isCurrentGeneration(request.generation)) {
            session.coordinator.boundaryFailure(session.networkKey, requireNotNull(contextual.message), request.generation)
        }
        return contextual
    }

    private suspend fun saveDecoded(
        request: NetworkChainSession.Request,
        era: Int,
        decoded: DecodedLedgerBlock,
    ): Boolean {
        var fetchingLeios = false
        var commitment: String? = null

        try {
            val closure = if (decoded.leiosCertificate != null) {
                val previous = requireNotNull(decoded.headerDetails?.previousHash).toHexString()
                fetchingLeios = true
                val announced = session.requireAnnouncedClosure(previous, request.generation) ?: return false
                commitment = announced.hash.toHexString()
                leios.acquire(announced.slot, announced.hash, announced.size, request.generation) ?: return false
            } else {
                null
            }
            currentCoroutineContext().ensureActive()
            if (!session.adopt(request.generation, era, decoded, request.point, closure)) return false
            logSavedBlock(blockNumberOf(decoded))
            return true
        } catch (e: CancellationException) {
            if (currentCoroutineContext().isActive && fetchingLeios) throw recordFailure(request, commitment, e)
            throw e
        } catch (e: Exception) {
            throw recordFailure(request, commitment, e)
        }
    }

    internal fun logSavedBlock(
        blockNumber: Long,
        now: Long = System.nanoTime()
    ) {
        if (!log.isInfoEnabled) return
        val periodic = now >= nextLogTime
        val tip = maxOf(blockNumber, session.tipBlockNumber)
        if (!periodic && blockNumber < tip) return
        if (periodic) nextLogTime = now + 10_000_000_000L
        val percent = if (tip == 0L) 100.0 else floor(blockNumber.toDouble() / tip * 10000.0) / 100.0
        log.info("BlckFetch: Saved block: $blockNumber of $tip, %.2f%% synced".format(Locale.ROOT, percent))
    }

    override fun shutdown() {
        var inFlightCount: Int? = null
        synchronized(wireLock) {
            state = State.Done
            val active = current
            if (active != null) {
                current = null
                pending.clear()
                receivedCount = 0
                inFlightCount = active.size
            }
        }
        inFlightCount?.let { releaseBatch(it) }
        batches.cancel()
        decodedBatches.cancel()
        decodeWorker.cancel()
        worker.cancel()
    }
}
