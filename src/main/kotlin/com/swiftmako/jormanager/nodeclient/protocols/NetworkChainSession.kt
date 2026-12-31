package com.swiftmako.jormanager.nodeclient.protocols

import com.swiftmako.jormanager.model.ChainPoint
import com.swiftmako.jormanager.model.DecodedLedgerBlock
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.LeiosContentResolver
import com.swiftmako.jormanager.services.ChainIngestionCoordinator
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore

/** Connection-local work, fenced by the persisted network delivery generation. */
class NetworkChainSession(
    val networkKey: String,
    val coordinator: ChainIngestionCoordinator,
    val defaultNetwork: Boolean,
    generation: Long,
    val byronEpochSlots: Long,
    val maxPermits: Int = MAX_PERMITS,
    val maxBatchSize: Int = MAX_BATCH_SIZE,
) {
    companion object {
        const val MAX_PERMITS = 128
        const val MAX_BATCH_SIZE = 64
        const val MAX_ALLOWED_PERMITS = 2048
    }

    init {
        require(maxPermits in 1..MAX_ALLOWED_PERMITS) { "Invalid maxPermits $maxPermits" }
        require(maxBatchSize in 1..maxPermits) { "Invalid maxBatchSize $maxBatchSize for maxPermits $maxPermits" }
    }

    data class Request(
        val point: ChainPoint,
        val generation: Long
    )

    private val permits = Semaphore(maxPermits)
    private val queueLock = Any()
    private val requests = ArrayDeque<Request>(maxPermits)
    private var closed = false
    private val wakeup = MutableStateFlow(0L)

    @Volatile var generation: Long = generation
        private set

    @Volatile var tipBlockNumber: Long = 0

    suspend fun reserve() = permits.acquire()

    fun tryReserve(): Boolean = permits.tryAcquire()

    fun release() = permits.release()

    fun enqueue(point: ChainPoint) = enqueueAll(listOf(point))

    fun enqueueAll(points: List<ChainPoint>) {
        if (points.isEmpty()) return
        synchronized(queueLock) {
            check(!closed && requests.size + points.size <= maxPermits) { "Chain fetch queue closed or full" }
            val currentGeneration = generation
            for (point in points) {
                requests.addLast(Request(point, currentGeneration))
            }
            wakeup.value++
        }
    }

    suspend fun next(): Request = nextBatch(1).single()

    suspend fun nextBatch(maxSize: Int = maxBatchSize): List<Request> {
        require(maxSize in 1..maxBatchSize) { "Invalid batch size $maxSize" }
        while (true) {
            var staleCount = 0
            var batch: List<Request>? = null
            var isClosed = false
            synchronized(queueLock) {
                while (requests.isNotEmpty() && requests.first().generation != generation) {
                    requests.removeFirst()
                    staleCount++
                }
                if (requests.isNotEmpty()) {
                    val batchGeneration = requests.first().generation
                    val drained = ArrayList<Request>(minOf(maxSize, requests.size))
                    while (drained.size < maxSize && requests.isNotEmpty() && requests.first().generation == batchGeneration) {
                        drained.add(requests.removeFirst())
                    }
                    batch = drained
                } else if (closed) {
                    isClosed = true
                }
            }
            repeat(staleCount) { permits.release() }
            if (batch != null) return batch
            if (isClosed) throw ClosedReceiveChannelException("Channel was closed")
            wakeup.first {
                synchronized(queueLock) { closed || requests.isNotEmpty() }
            }
        }
    }

    @Synchronized
    fun isCurrentGeneration(expectedGeneration: Long): Boolean = !closed && generation == expectedGeneration

    fun requireAnnouncedClosure(
        previousHash: String,
        expectedGeneration: Long,
    ): ChainIngestionCoordinator.AnnouncedClosure? {
        if (generation != expectedGeneration) return null
        val announced = coordinator.announcedClosure(networkKey, previousHash)
        if (announced != null) return announced
        if (!isCurrentGeneration(expectedGeneration)) return null
        throw IllegalArgumentException("Certified predecessor announcement unavailable at $previousHash")
    }

    fun adopt(
        expectedGeneration: Long,
        era: Int,
        decoded: DecodedLedgerBlock,
        expectedPoint: ChainPoint,
        resolvedLeios: LeiosContentResolver.Closure? = null,
    ): Boolean {
        if (generation != expectedGeneration) return false
        return try {
            coordinator.adopt(networkKey, expectedGeneration, era, decoded, expectedPoint, resolvedLeios)
            true
        } catch (e: ChainIngestionCoordinator.StaleGenerationException) {
            if (!isCurrentGeneration(expectedGeneration)) return false
            throw e
        }
    }

    fun adoptBatch(
        expectedGeneration: Long,
        blocks: List<ChainIngestionCoordinator.PendingBlock>,
    ): Boolean {
        if (blocks.isEmpty()) return true
        if (generation != expectedGeneration) return false
        if (blocks.size == 1) {
            val only = blocks.single()
            return adopt(expectedGeneration, only.era, only.decoded, only.expectedPoint, only.resolvedLeios)
        }
        return try {
            coordinator.adoptBatch(networkKey, expectedGeneration, blocks)
            true
        } catch (e: ChainIngestionCoordinator.StaleGenerationException) {
            if (!isCurrentGeneration(expectedGeneration)) return false
            throw e
        }
    }

    @Synchronized
    fun rollback(point: ChainPoint?) {
        var staleCount = 0
        try {
            val nextGeneration = coordinator.rollback(networkKey, point, generation)
            synchronized(queueLock) {
                generation = nextGeneration
                while (requests.isNotEmpty() && requests.first().generation != generation) {
                    requests.removeFirst()
                    staleCount++
                }
                wakeup.value++
            }
        } catch (e: ChainIngestionCoordinator.ReplayRequiredException) {
            synchronized(queueLock) {
                generation = Math.addExact(generation, 1L)
                while (requests.isNotEmpty() && requests.first().generation != generation) {
                    requests.removeFirst()
                    staleCount++
                }
                wakeup.value++
            }
            throw e
        } finally {
            repeat(staleCount) { permits.release() }
        }
    }

    @Synchronized
    fun close() {
        var remainingCount = 0
        synchronized(queueLock) {
            if (!closed) {
                closed = true
                remainingCount = requests.size
                requests.clear()
                wakeup.value++
            }
        }
        try {
            coordinator.endSession(networkKey, generation)
        } finally {
            repeat(remainingCount) { permits.release() }
        }
    }
}
