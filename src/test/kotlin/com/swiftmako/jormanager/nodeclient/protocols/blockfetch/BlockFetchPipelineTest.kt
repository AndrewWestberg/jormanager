package com.swiftmako.jormanager.nodeclient.protocols.blockfetch

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.firehose.controllers.nodeclient.protocol.Agency
import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.ChainPoint
import com.swiftmako.jormanager.nodeclient.protocols.NetworkChainSession
import com.swiftmako.jormanager.nodeclient.protocols.fixtures.CatchupFixtures as F
import com.swiftmako.jormanager.nodeclient.protocols.mux.Mux
import com.swiftmako.jormanager.nodeclient.protocols.mux.muxByteBufferPool
import com.swiftmako.jormanager.services.ChainIngestionCoordinator
import com.swiftmako.jormanager.utils.JormanagerCbor
import com.swiftmako.jormanager.utils.rawBytes
import com.swiftmako.jormanager.utils.requireUntaggedArray
import com.swiftmako.jormanager.utils.requireUntaggedInteger
import io.ktor.network.selector.ActorSelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.connection
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.withSettings
import org.slf4j.LoggerFactory

class BlockFetchPipelineTest {
    private val blocks = F.conway(70, 1).blocks

    private fun point(index: Int) = ChainPoint((index + 1).toString(), F.blockHash(blocks[index]).toHexString())

    private fun coordinator(
        adopt: (ChainPoint) -> Unit = {},
        failure: () -> Unit = {}
    ): ChainIngestionCoordinator =
        mock(
            ChainIngestionCoordinator::class.java,
            withSettings().defaultAnswer { call ->
                when (call.method.name) {
                    "adopt" -> {
                        adopt(call.arguments[4] as ChainPoint)
                        null
                    }
                    "adoptBatch" -> {
                        @Suppress("UNCHECKED_CAST")
                        val items = call.arguments[2] as List<ChainIngestionCoordinator.PendingBlock>
                        items.forEach { adopt(it.expectedPoint) }
                        null
                    }
                    "rollback" -> 2L
                    "boundaryFailure" -> {
                        failure()
                        null
                    }
                    else -> null
                }
            }
        )

    private class Harness(
        coordinator: ChainIngestionCoordinator,
        maxBatchSize: Int = BlockFetchProtocol.MAX_BATCH_SIZE,
    ) {
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> errors.add(e) })
        val session = NetworkChainSession("pipeline", coordinator, false, 1, 21600)
        val leios = LeiosFetchProtocol({ it == session.generation })
        val fetch = BlockFetchProtocol(session, leios, scope, maxBatchSize = maxBatchSize)

        suspend fun enqueue(point: ChainPoint) {
            session.reserve()
            session.enqueue(point)
        }

        suspend fun request(): ByteArray {
            val buffer = fetch.sendData()
            return try {
                ByteArray(buffer.remaining()).also { buffer.get(it) }
            } finally {
                muxByteBufferPool.recycle(buffer)
            }
        }

        fun receive(bytes: ByteArray) = fetch.receiveData(ByteBuffer.wrap(bytes))

        fun block(
            bytes: ByteArray,
            era: Int = 6,
        ) {
            batch(listOf(bytes), era)
        }

        fun batch(
            items: List<ByteArray>,
            era: Int = 6,
        ) {
            receive(F.startBatch())
            items.forEach { receive(F.blockReply(era, it)) }
            receive(F.batchDone())
        }

        suspend fun close() {
            fetch.shutdown()
            leios.shutdown()
            session.close()
            scope.coroutineContext[Job]!!.cancelAndJoin()
        }
    }

    private suspend fun entered(latch: CountDownLatch) =
        withContext(Dispatchers.IO) {
            assertThat(latch.await(3, TimeUnit.SECONDS)).isTrue()
        }

    private suspend fun allPermits(session: NetworkChainSession) {
        withTimeout(3000) { repeat(128) { session.reserve() } }
        assertThat(
            withTimeoutOrNull(100) {
                session.reserve()
                true
            }
        ).isNull()
        repeat(128) { session.release() }
    }

    private fun assertRange(
        bytes: ByteArray,
        first: ChainPoint,
        last: ChainPoint = first,
        firstHash: ByteArray = F.blockHash(blocks[first.slot.toInt() - 1]),
        lastHash: ByteArray = F.blockHash(blocks[last.slot.toInt() - 1]),
    ) {
        val request = JormanagerCbor.decodeLedger(bytes).requireUntaggedArray()
        assertThat(request[0].requireUntaggedInteger().toInt()).isEqualTo(0)
        assertThat(request[1].rawBytes()).isEqualTo(F.point(first.slot.toLong(), firstHash))
        assertThat(request[2].rawBytes()).isEqualTo(F.point(last.slot.toLong(), lastHash))
    }

    @Test
    fun prefetchIsBoundedAndAdoptionsStayOrdered() =
        runBlocking {
            withTimeout(10000) {
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val finished = CountDownLatch(3)
                val adopted = Collections.synchronizedList(mutableListOf<ChainPoint>())
                val h = Harness(
                    coordinator({ p ->
                        if (p == point(0)) {
                            started.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        adopted.add(p)
                        finished.countDown()
                    })
                )
                try {
                    h.enqueue(point(0))
                    assertRange(h.request(), point(0))
                    h.block(blocks[0])
                    entered(started)
                    h.enqueue(point(1))
                    assertRange(h.request(), point(1))
                    h.block(blocks[1])
                    h.enqueue(point(2))
                    val third = async(Dispatchers.IO) { h.request() }
                    assertThat(withTimeoutOrNull(150) { third.await() }).isNull()
                    release.countDown()
                    assertRange(third.await(), point(2))
                    h.block(blocks[2])
                    entered(finished)
                    assertThat(adopted.toList()).containsExactly(point(0), point(1), point(2)).inOrder()
                    allPermits(h.session)
                    assertThat(h.errors).isEmpty()
                } finally {
                    release.countDown()
                    h.close()
                }
            }
        }

    @Test
    fun drainsUpTo64ContiguousHeadersPerRangeAndAdoptsInExactOrder() =
        runBlocking {
            withTimeout(10000) {
                val finished = CountDownLatch(70)
                val adopted = Collections.synchronizedList(mutableListOf<ChainPoint>())
                val h = Harness(
                    coordinator({ p ->
                        adopted.add(p)
                        finished.countDown()
                    })
                )
                try {
                    repeat(70) { h.enqueue(point(it)) }
                    assertRange(h.request(), point(0), point(63))
                    h.batch(blocks.subList(0, 64))
                    assertRange(h.request(), point(64), point(69))
                    h.batch(blocks.subList(64, 70))
                    entered(finished)
                    assertThat(adopted.toList()).containsExactlyElementsIn((0 until 70).map(::point)).inOrder()
                    allPermits(h.session)
                    assertThat(h.errors).isEmpty()
                } finally {
                    h.close()
                }
            }
        }

    @Test
    fun defaultNetworkBatchedEnqueueWakesBlockFetchWithMultiBlockRangesAndMinimalSql() =
        runBlocking {
            withTimeout(15000) {
                listOf(
                    "/usr/local/lib/libsodium.so",
                    "/usr/lib/x86_64-linux-gnu/libsodium.so",
                    "/usr/lib/x86_64-linux-gnu/libsodium.so.23",
                ).firstOrNull { path -> java.io.File(path).exists() }
                    ?.let(com.muquit.libsodiumjna.SodiumLibrary::setLibraryPath)
                val finished = CountDownLatch(70)
                val adopted = Collections.synchronizedList(mutableListOf<ChainPoint>())
                val jdbc = com.swiftmako.jormanager.nodeclient.protocols
                    .RecordingChainJdbc()
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val coord =
                    coordinator({ p ->
                        adopted.add(p)
                        finished.countDown()
                    })
                val session = NetworkChainSession("default-pipeline", coord, true, 1, 21600)
                val leios = LeiosFetchProtocol({ it == session.generation })
                val fetch = BlockFetchProtocol(session, leios, scope)
                val sync =
                    com.swiftmako.jormanager.nodeclient.protocols.chainsync.ChainSyncProtocol(
                        mock(com.swiftmako.jormanager.entities.Host::class.java),
                        ByteArray(32) { 0x55 },
                        emptyList(),
                        jdbc.repository,
                        false,
                        mock(com.swiftmako.jormanager.services.PooltoolService::class.java),
                        "",
                        "",
                        session,
                    )
                try {
                    val tipHash = F.blockHash(blocks.last())
                    muxByteBufferPool.recycle(sync.sendData())
                    sync.receiveData(ByteBuffer.wrap(F.intersectFound(F.array(), F.tip(70, tipHash, 70))))
                    repeat(64) { muxByteBufferPool.recycle(sync.sendData()) }
                    jdbc.resetCounts()

                    // Start BlockFetch awaiting nextBatch(64) BEFORE ChainSync drains 64 default-network headers
                    val firstRange =
                        async(Dispatchers.IO) {
                            val buffer = fetch.sendData()
                            try {
                                ByteArray(buffer.remaining()).also { buffer.get(it) }
                            } finally {
                                muxByteBufferPool.recycle(buffer)
                            }
                        }
                    // Give firstRange coroutine a moment to suspend on session.nextBatch(64)
                    kotlinx.coroutines.delay(30)

                    blocks.subList(0, 64).forEach { block ->
                        sync.receiveData(ByteBuffer.wrap(F.rollForward(6, block, 70, tipHash, 70)))
                    }
                    // Draining 64 headers persists them in one SQL batch and calls enqueueAll once -> full 64-block range!
                    repeat(6) { muxByteBufferPool.recycle(sync.sendData()) }

                    assertRange(firstRange.await(), point(0), point(63))
                    fetch.receiveData(ByteBuffer.wrap(F.startBatch()))
                    blocks.subList(0, 64).forEach { fetch.receiveData(ByteBuffer.wrap(F.blockReply(6, it))) }
                    fetch.receiveData(ByteBuffer.wrap(F.batchDone()))

                    blocks.subList(64, 70).forEach { block ->
                        sync.receiveData(ByteBuffer.wrap(F.rollForward(6, block, 70, tipHash, 70)))
                    }
                    muxByteBufferPool.recycle(sync.sendData())

                    val secondBuffer = fetch.sendData()
                    val secondRange =
                        try {
                            ByteArray(secondBuffer.remaining()).also { secondBuffer.get(it) }
                        } finally {
                            muxByteBufferPool.recycle(secondBuffer)
                        }
                    assertRange(secondRange, point(64), point(69))
                    fetch.receiveData(ByteBuffer.wrap(F.startBatch()))
                    blocks.subList(64, 70).forEach { fetch.receiveData(ByteBuffer.wrap(F.blockReply(6, it))) }
                    fetch.receiveData(ByteBuffer.wrap(F.batchDone()))

                    entered(finished)
                    assertThat(adopted.toList()).containsExactlyElementsIn((0 until 70).map(::point)).inOrder()
                    // 70 headers across 2 batches = 4 SQL statements total (1 SELECT eta_v + 1 initial DELETE + 2 multi-row INSERTs)
                    assertThat(jdbc.statements).hasSize(4)
                    assertThat(jdbc.commits.get()).isEqualTo(3)
                    assertThat(jdbc.rows()).hasSize(70)

                    sync.shutdown()
                    fetch.shutdown()
                    leios.shutdown()
                    allPermits(session)
                } finally {
                    sync.shutdown()
                    fetch.shutdown()
                    leios.shutdown()
                    session.close()
                    scope.cancel()
                }
            }
        }

    @Test
    fun multiBlockBatchPreservesLeiosClosureResolutionAndSequentialAdopt() =
        runBlocking {
            withTimeout(10000) {
                kotlinx.coroutines.supervisorScope {
                    val leiosFixture = F.leios(2)
                    val firstPoint = ChainPoint("1", F.blockHash(leiosFixture.blocks[0]).toHexString())
                    val secondPoint = ChainPoint("2", F.blockHash(leiosFixture.blocks[1]).toHexString())
                    val endorsement = requireNotNull(leiosFixture.endorsement)
                    val endorsementHash = com.swiftmako.jormanager.utils.Blake2b
                        .hash256(endorsement)
                    val adopted = Collections.synchronizedList(mutableListOf<Pair<ChainPoint, Boolean>>())
                    val finished = CountDownLatch(2)
                    var firstAdopted = false

                    val coordinator =
                        mock(
                            ChainIngestionCoordinator::class.java,
                            withSettings().defaultAnswer { call ->
                                when (call.method.name) {
                                    "announcedClosure" -> {
                                        check(firstAdopted) { "Predecessor must be adopted before resolving Leios closure" }
                                        ChainIngestionCoordinator.AnnouncedClosure(1L, endorsementHash, endorsement.size.toLong())
                                    }
                                    "adopt" -> {
                                        val p = call.arguments[4] as ChainPoint
                                        val closure = call.arguments[5]
                                        if (p == firstPoint) firstAdopted = true
                                        adopted.add(p to (closure != null))
                                        finished.countDown()
                                        null
                                    }
                                    else -> null
                                }
                            }
                        )

                    val selector = ActorSelectorManager(Dispatchers.IO)
                    ServerSocket(0).use { server ->
                        val socket = aSocket(selector).tcp().connect(InetSocketAddress("127.0.0.1", server.localPort))
                        val peer = withContext(Dispatchers.IO) { server.accept().apply { soTimeout = 3000 } }
                        val mux = Mux(socket.connection())
                        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                        val session = NetworkChainSession("leios-batch", coordinator, false, 1, 21600)
                        val leios = LeiosFetchProtocol({ it == session.generation })
                        val fetch = BlockFetchProtocol(session, leios, scope)
                        session.reserve()
                        session.enqueue(firstPoint)
                        session.reserve()
                        session.enqueue(secondPoint)
                        val running = async(Dispatchers.IO) { runCatching { mux.execute(fetch, leios) } }
                        try {
                            withContext(Dispatchers.IO) {
                                val input = DataInputStream(peer.getInputStream())
                                val output = DataOutputStream(peer.getOutputStream())

                                input.readInt()
                                assertThat(input.readUnsignedShort()).isEqualTo(3)
                                val rangeBytes = ByteArray(input.readUnsignedShort()).also(input::readFully)
                                assertRange(
                                    rangeBytes,
                                    firstPoint,
                                    secondPoint,
                                    F.blockHash(leiosFixture.blocks[0]),
                                    F.blockHash(leiosFixture.blocks[1]),
                                )

                                for (payload in listOf(
                                    F.startBatch(),
                                    F.blockReply(7, leiosFixture.blocks[0]),
                                    F.blockReply(7, leiosFixture.blocks[1]),
                                    F.batchDone(),
                                )) {
                                    output.writeInt(0)
                                    output.writeShort(0x8003)
                                    output.writeShort(payload.size)
                                    output.write(payload)
                                    output.flush()
                                }

                                // Serve Leios EB body (protocol 19, message 1 -> 2)
                                input.readInt()
                                assertThat(input.readUnsignedShort()).isEqualTo(19)
                                input.readFully(ByteArray(input.readUnsignedShort()))
                                val ebReply = F.array(F.integer(2), F.tagged24(endorsement))
                                output.writeInt(0)
                                output.writeShort(0x8013)
                                output.writeShort(ebReply.size)
                                output.write(ebReply)
                                output.flush()

                                // Serve Leios transactions (protocol 19, message 3 -> 4)
                                input.readInt()
                                assertThat(input.readUnsignedShort()).isEqualTo(19)
                                input.readFully(ByteArray(input.readUnsignedShort()))
                                val txReply = F.array(F.integer(4), F.array(leiosFixture.transactions.map(F::tagged24)))
                                output.writeInt(0)
                                output.writeShort(0x8013)
                                output.writeShort(txReply.size)
                                output.write(txReply)
                                output.flush()
                            }
                            entered(finished)
                            assertThat(adopted.toList()).containsExactly(firstPoint to false, secondPoint to true).inOrder()
                            mux.shutdownGracefully()
                            running.cancelAndJoin()
                            allPermits(session)
                        } finally {
                            mux.shutdownGracefully()
                            peer.close()
                            socket.close()
                            fetch.shutdown()
                            leios.shutdown()
                            session.close()
                            scope.cancel()
                            selector.close()
                            running.cancelAndJoin()
                        }
                    }
                }
            }
        }

    @Test
    fun stalePrefetchIsDiscardedAndCurrentGenerationContinues() =
        runBlocking {
            withTimeout(10000) {
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val continued = CountDownLatch(2)
                val adopted = Collections.synchronizedList(mutableListOf<ChainPoint>())
                val h = Harness(
                    coordinator({ p ->
                        if (p == point(0)) {
                            started.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                        adopted.add(p)
                        if (p == point(4) || p == point(5)) continued.countDown()
                    })
                )
                try {
                    h.enqueue(point(0))
                    h.request()
                    h.block(blocks[0])
                    entered(started)
                    // Prefetch a 2-block batch on generation 1, plus 1 queued stale point in session
                    h.enqueue(point(1))
                    h.enqueue(point(2))
                    assertRange(h.request(), point(1), point(2))
                    h.batch(listOf(blocks[1], blocks[2]))
                    h.enqueue(point(3))
                    // Rollback advances generation and drains stale queued point(3)
                    h.session.rollback(null)
                    h.enqueue(point(4))
                    h.enqueue(point(5))
                    release.countDown()
                    assertRange(h.request(), point(4), point(5))
                    h.batch(listOf(blocks[4], blocks[5]))
                    entered(continued)
                    assertThat(adopted.toList()).containsExactly(point(0), point(4), point(5)).inOrder()
                    allPermits(h.session)
                    assertThat(h.errors).isEmpty()
                } finally {
                    release.countDown()
                    h.close()
                }
            }
        }

    @Test
    fun shutdownReleasesInflightAndQueuedOwnershipExactlyOnce() =
        runBlocking {
            withTimeout(10000) {
                val inflight = Harness(coordinator())
                try {
                    repeat(4) { inflight.enqueue(point(it)) }
                    assertRange(inflight.request(), point(0), point(3))
                    // Also leave 2 unconsumed headers in session queue before closing
                    inflight.enqueue(point(4))
                    inflight.enqueue(point(5))
                    inflight.close()
                    inflight.batch(blocks.subList(0, 4))
                    allPermits(inflight.session)
                } finally {
                    inflight.close()
                }
                val started = CountDownLatch(1)
                val release = CountDownLatch(1)
                val queued = Harness(
                    coordinator({ p ->
                        if (p == point(0)) {
                            started.countDown()
                            check(release.await(5, TimeUnit.SECONDS))
                        }
                    })
                )
                try {
                    queued.enqueue(point(0))
                    queued.enqueue(point(1))
                    queued.request()
                    queued.batch(listOf(blocks[0], blocks[1]))
                    entered(started)
                    queued.enqueue(point(2))
                    queued.enqueue(point(3))
                    queued.request()
                    queued.batch(listOf(blocks[2], blocks[3]))
                    queued.fetch.shutdown()
                    release.countDown()
                    queued.close()
                    allPermits(queued.session)
                    assertThat(queued.errors).isEmpty()
                } finally {
                    release.countDown()
                    queued.close()
                }
            }
        }

    @Test
    fun malformedTruncatedAndUnavailableRepliesNeverAdoptAndAlwaysConservePermits() =
        runBlocking {
            withTimeout(10000) {
                val logger = LoggerFactory.getLogger("LedgerDao") as Logger
                val logs = ListAppender<ILoggingEvent>().apply { start() }
                logger.addAppender(logs)
                try {
                    for (kind in listOf("unexpected", "duplicate", "empty", "truncated", "unavailable")) {
                        val adopted = Collections.synchronizedList(mutableListOf<ChainPoint>())
                        val failed = CountDownLatch(1)
                        val h = Harness(coordinator({ adopted.add(it) }, { failed.countDown() }))
                        try {
                            val count = if (kind in setOf("truncated", "unavailable")) 3 else 1
                            repeat(count) { h.enqueue(point(it)) }
                            assertRange(h.request(), point(0), point(count - 1))
                            when (kind) {
                                "unexpected" -> assertThat(runCatching { h.receive(F.batchDone()) }.isFailure).isTrue()
                                "duplicate" -> {
                                    h.receive(F.startBatch())
                                    h.receive(F.blockReply(6, blocks[0]))
                                    assertThat(runCatching { h.receive(F.blockReply(6, blocks[0])) }.isFailure).isTrue()
                                }
                                "empty" -> {
                                    h.receive(F.startBatch())
                                    h.receive(F.batchDone())
                                    entered(failed)
                                }
                                "truncated" -> {
                                    h.receive(F.startBatch())
                                    h.receive(F.blockReply(6, blocks[0]))
                                    h.receive(F.blockReply(6, blocks[1]))
                                    h.receive(F.batchDone())
                                    entered(failed)
                                }
                                else -> {
                                    h.receive(F.array(F.integer(3)))
                                    entered(failed)
                                }
                            }
                            assertThat(adopted).isEmpty()
                        } finally {
                            h.close()
                            allPermits(h.session)
                        }
                    }
                    assertThat(logs.list.filter { it.formattedMessage.startsWith("BlckFetch: Saved block:") }).isEmpty()
                } finally {
                    logger.detachAppender(logs)
                    logs.stop()
                }
            }
        }

    @Test
    fun workerFailureCancelsActualMuxWithoutAnotherHeader() =
        runBlocking {
            withTimeout(10000) {
                val selector = ActorSelectorManager(Dispatchers.IO)
                ServerSocket(0).use { server ->
                    val socket = aSocket(selector).tcp().connect(InetSocketAddress("127.0.0.1", server.localPort))
                    val peer = withContext(Dispatchers.IO) { server.accept().apply { soTimeout = 3000 } }
                    val mux = Mux(socket.connection())
                    val session = NetworkChainSession("pipeline", coordinator({ throw java.sql.SQLException("adoption failed") }), false, 1, 21600)
                    val leios = LeiosFetchProtocol({ it == session.generation })
                    session.reserve()
                    session.enqueue(point(0))
                    val running = async(Dispatchers.IO) {
                        runCatching {
                            coroutineScope {
                                val fetch = BlockFetchProtocol(session, leios, this)
                                try {
                                    mux.execute(fetch)
                                } finally {
                                    fetch.shutdown()
                                }
                            }
                        }.exceptionOrNull()
                    }
                    try {
                        withContext(Dispatchers.IO) {
                            val input = DataInputStream(peer.getInputStream())
                            input.readInt()
                            assertThat(input.readUnsignedShort()).isEqualTo(3)
                            val request = ByteArray(input.readUnsignedShort())
                            input.readFully(request)
                            assertRange(request, point(0))
                            val output = DataOutputStream(peer.getOutputStream())
                            for (payload in listOf(F.startBatch(), F.blockReply(6, blocks[0]), F.batchDone())) {
                                output.writeInt(0)
                                output.writeShort(0x8003)
                                output.writeShort(payload.size)
                                output.write(payload)
                                output.flush()
                            }
                        }
                        val failure = running.await()
                        assertThat(failure).isNotNull()
                        assertThat(generateSequence(failure) { it.cause }.any { it is java.sql.SQLException }).isTrue()
                        allPermits(session)
                    } finally {
                        mux.shutdownGracefully()
                        peer.close()
                        socket.close()
                        leios.shutdown()
                        session.close()
                        selector.close()
                        running.cancelAndJoin()
                    }
                }
            }
        }

    @Test
    fun rollbackMidLeiosAcquireDiscardsStaleBlockAndReusesConnectionForNextGeneration() =
        runBlocking {
            withTimeout(10000) {
                kotlinx.coroutines.supervisorScope {
                    val leiosFixture = F.leios(2)
                    val firstPoint = ChainPoint("1", F.blockHash(leiosFixture.blocks[0]).toHexString())
                    val secondPoint = ChainPoint("2", F.blockHash(leiosFixture.blocks[1]).toHexString())
                    val endorsement = requireNotNull(leiosFixture.endorsement)
                    val endorsementHash = com.swiftmako.jormanager.utils.Blake2b
                        .hash256(endorsement)
                    val adopted = Collections.synchronizedList(mutableListOf<Triple<Long, ChainPoint, Boolean>>())
                    val gen2Adopted = CountDownLatch(1)
                    val boundaryFailures = AtomicInteger(0)

                    val coordinator =
                        mock(
                            ChainIngestionCoordinator::class.java,
                            withSettings().defaultAnswer { call ->
                                when (call.method.name) {
                                    "announcedClosure" ->
                                        ChainIngestionCoordinator.AnnouncedClosure(1L, endorsementHash, endorsement.size.toLong())
                                    "rollback" -> 2L
                                    "boundaryFailure" -> {
                                        boundaryFailures.incrementAndGet()
                                        null
                                    }
                                    "adopt" -> {
                                        val gen = call.arguments[1] as Long
                                        val p = call.arguments[4] as ChainPoint
                                        val closure = call.arguments[5]
                                        adopted.add(Triple(gen, p, closure != null))
                                        if (gen == 2L && p == secondPoint) gen2Adopted.countDown()
                                        null
                                    }
                                    else -> null
                                }
                            }
                        )

                    val selector = ActorSelectorManager(Dispatchers.IO)
                    ServerSocket(0).use { server ->
                        val socket = aSocket(selector).tcp().connect(InetSocketAddress("127.0.0.1", server.localPort))
                        val peer = withContext(Dispatchers.IO) { server.accept().apply { soTimeout = 3000 } }
                        val mux = Mux(socket.connection())
                        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                        val session = NetworkChainSession("leios-rollback", coordinator, false, 1, 21600)
                        val leios = LeiosFetchProtocol({ it == session.generation })
                        val fetch = BlockFetchProtocol(session, leios, scope)
                        session.reserve()
                        session.enqueue(firstPoint)
                        session.reserve()
                        session.enqueue(secondPoint)
                        val running = async(Dispatchers.IO) { runCatching { mux.execute(fetch, leios) } }
                        try {
                            withContext(Dispatchers.IO) {
                                val input = DataInputStream(peer.getInputStream())
                                val output = DataOutputStream(peer.getOutputStream())

                                // Serve generation 1 blocks 0..1
                                input.readInt()
                                assertThat(input.readUnsignedShort()).isEqualTo(3)
                                input.readFully(ByteArray(input.readUnsignedShort()))
                                for (payload in listOf(
                                    F.startBatch(),
                                    F.blockReply(7, leiosFixture.blocks[0]),
                                    F.blockReply(7, leiosFixture.blocks[1]),
                                    F.batchDone(),
                                )) {
                                    output.writeInt(0)
                                    output.writeShort(0x8003)
                                    output.writeShort(payload.size)
                                    output.write(payload)
                                    output.flush()
                                }

                                // Generation 1 block 1 sends Leios EB request (msg 1). Roll back while in flight!
                                input.readInt()
                                assertThat(input.readUnsignedShort()).isEqualTo(19)
                                val firstLeiosReq = JormanagerCbor.decodeLedger(ByteArray(input.readUnsignedShort()).also(input::readFully)).requireUntaggedArray()
                                assertThat(firstLeiosReq[0].requireUntaggedInteger().toInt()).isEqualTo(1)

                                session.rollback(firstPoint)
                                assertThat(session.generation).isEqualTo(2L)

                                // Peer finishes replying to the in-flight Leios EB request.
                                val ebReply = F.array(F.integer(2), F.tagged24(endorsement))
                                output.writeInt(0)
                                output.writeShort(0x8013)
                                output.writeShort(ebReply.size)
                                output.write(ebReply)
                                output.flush()

                                // Enqueue generation 2 certified block on the SAME connection.
                                session.reserve()
                                session.enqueue(secondPoint)

                                // Serve generation 2 BlockFetch for secondPoint.
                                input.readInt()
                                assertThat(input.readUnsignedShort()).isEqualTo(3)
                                input.readFully(ByteArray(input.readUnsignedShort()))
                                for (payload in listOf(
                                    F.startBatch(),
                                    F.blockReply(7, leiosFixture.blocks[1]),
                                    F.batchDone(),
                                )) {
                                    output.writeInt(0)
                                    output.writeShort(0x8003)
                                    output.writeShort(payload.size)
                                    output.write(payload)
                                    output.flush()
                                }

                                // Generation 2 sends fresh Leios EB request (msg 1 -> 2) and tx request (msg 3 -> 4).
                                input.readInt()
                                assertThat(input.readUnsignedShort()).isEqualTo(19)
                                val secondLeiosReq = JormanagerCbor.decodeLedger(ByteArray(input.readUnsignedShort()).also(input::readFully)).requireUntaggedArray()
                                assertThat(secondLeiosReq[0].requireUntaggedInteger().toInt()).isEqualTo(1)
                                output.writeInt(0)
                                output.writeShort(0x8013)
                                output.writeShort(ebReply.size)
                                output.write(ebReply)
                                output.flush()

                                input.readInt()
                                assertThat(input.readUnsignedShort()).isEqualTo(19)
                                val txReq = JormanagerCbor.decodeLedger(ByteArray(input.readUnsignedShort()).also(input::readFully)).requireUntaggedArray()
                                assertThat(txReq[0].requireUntaggedInteger().toInt()).isEqualTo(3)
                                val txReply = F.array(F.integer(4), F.array(leiosFixture.transactions.map(F::tagged24)))
                                output.writeInt(0)
                                output.writeShort(0x8013)
                                output.writeShort(txReply.size)
                                output.write(txReply)
                                output.flush()
                            }

                            entered(gen2Adopted)
                            assertThat(leios.agency).isEqualTo(Agency.Client)
                            assertThat(boundaryFailures.get()).isEqualTo(0)
                            assertThat(adopted.toList())
                                .containsExactly(
                                    Triple(1L, firstPoint, false),
                                    Triple(2L, secondPoint, true),
                                ).inOrder()
                            mux.shutdownGracefully()
                            running.cancelAndJoin()
                            allPermits(session)
                        } finally {
                            mux.shutdownGracefully()
                            peer.close()
                            socket.close()
                            fetch.shutdown()
                            leios.shutdown()
                            session.close()
                            scope.cancel()
                            selector.close()
                            running.cancelAndJoin()
                        }
                    }
                }
            }
        }

    @Test
    fun concurrentRollbackRacingWithAdoptDiscardsStaleBlockWithoutFailingSession() =
        runBlocking {
            withTimeout(10000) {
                val adoptEntered = CountDownLatch(1)
                val rollbackInDb = CountDownLatch(1)
                val releaseRollback = CountDownLatch(1)
                val gen2Adopted = CountDownLatch(1)
                val adopted = Collections.synchronizedList(mutableListOf<Pair<Long, ChainPoint>>())
                val boundaryFailures = AtomicInteger(0)

                val coordinator =
                    mock(
                        ChainIngestionCoordinator::class.java,
                        withSettings().defaultAnswer { call ->
                            when (call.method.name) {
                                "rollback" -> {
                                    rollbackInDb.countDown()
                                    check(releaseRollback.await(5, TimeUnit.SECONDS))
                                    2L
                                }
                                "boundaryFailure" -> {
                                    boundaryFailures.incrementAndGet()
                                    null
                                }
                                "adopt" -> {
                                    val gen = call.arguments[1] as Long
                                    val p = call.arguments[4] as ChainPoint
                                    if (gen == 1L && p == point(0)) {
                                        adoptEntered.countDown()
                                        check(rollbackInDb.await(5, TimeUnit.SECONDS))
                                        throw ChainIngestionCoordinator.StaleGenerationException("Discarded old-generation block fetch")
                                    }
                                    adopted.add(gen to p)
                                    if (gen == 2L && p == point(1)) gen2Adopted.countDown()
                                    null
                                }
                                else -> null
                            }
                        }
                    )

                val h = Harness(coordinator)
                try {
                    h.enqueue(point(0))
                    assertRange(h.request(), point(0))
                    h.block(blocks[0])
                    entered(adoptEntered)

                    // Rollback enters coordinator.rollback() (DB advances to 2) while in-memory generation is still 1.
                    val rollbackJob = async(Dispatchers.IO) { h.session.rollback(null) }
                    entered(rollbackInDb)
                    assertThat(h.session.generation).isEqualTo(1L)

                    // Release rollback so session.generation transitions to 2 while save() awaits isCurrentGeneration().
                    releaseRollback.countDown()
                    rollbackJob.await()
                    assertThat(h.session.generation).isEqualTo(2L)

                    // Session remains healthy and adopts generation 2 block cleanly.
                    h.enqueue(point(1))
                    assertRange(h.request(), point(1))
                    h.block(blocks[1])
                    entered(gen2Adopted)

                    assertThat(adopted.toList()).containsExactly(2L to point(1))
                    assertThat(boundaryFailures.get()).isEqualTo(0)
                    assertThat(h.errors).isEmpty()
                    allPermits(h.session)
                } finally {
                    releaseRollback.countDown()
                    h.close()
                }
            }
        }

    @Test
    fun externalSupersessionStaleGenerationFailsSessionAndRecordsBoundaryFailure() =
        runBlocking {
            withTimeout(10000) {
                val failed = CountDownLatch(1)
                val coordinator =
                    mock(
                        ChainIngestionCoordinator::class.java,
                        withSettings().defaultAnswer { call ->
                            when (call.method.name) {
                                "adopt" -> throw ChainIngestionCoordinator.StaleGenerationException("Discarded old-generation block fetch")
                                "boundaryFailure" -> {
                                    failed.countDown()
                                    null
                                }
                                else -> null
                            }
                        }
                    )
                val h = Harness(coordinator)
                try {
                    h.enqueue(point(0))
                    assertRange(h.request(), point(0))
                    h.block(blocks[0])
                    entered(failed)
                    h.close()
                    allPermits(h.session)
                    assertThat(h.errors).isNotEmpty()
                    assertThat(h.errors.first().cause).isInstanceOf(ChainIngestionCoordinator.StaleGenerationException::class.java)
                } finally {
                    h.close()
                }
            }
        }

    @Test
    fun missingAnnouncedClosureDiscardsOnLocalRollbackAndFailsOnCurrentGeneration() =
        runBlocking {
            withTimeout(10000) {
                val leiosFixture = F.leios(2)
                val certifiedPoint = ChainPoint("2", F.blockHash(leiosFixture.blocks[1]).toHexString())

                // Case 1: Local rollback removes predecessor announcement -> discard cleanly.
                val lookupEntered = CountDownLatch(1)
                val rollbackInDb = CountDownLatch(1)
                val releaseRollback = CountDownLatch(1)
                val gen2Adopted = CountDownLatch(1)
                val boundaryFailures = AtomicInteger(0)
                val adopted = Collections.synchronizedList(mutableListOf<ChainPoint>())
                val rollbackCoord =
                    mock(
                        ChainIngestionCoordinator::class.java,
                        withSettings().defaultAnswer { call ->
                            when (call.method.name) {
                                "announcedClosure" -> {
                                    lookupEntered.countDown()
                                    check(rollbackInDb.await(5, TimeUnit.SECONDS))
                                    null
                                }
                                "rollback" -> {
                                    rollbackInDb.countDown()
                                    check(releaseRollback.await(5, TimeUnit.SECONDS))
                                    2L
                                }
                                "adopt" -> {
                                    val p = call.arguments[4] as ChainPoint
                                    adopted.add(p)
                                    if (p == point(0)) gen2Adopted.countDown()
                                    null
                                }
                                "boundaryFailure" -> {
                                    boundaryFailures.incrementAndGet()
                                    null
                                }
                                else -> null
                            }
                        }
                    )
                val rollbackHarness = Harness(rollbackCoord)
                try {
                    rollbackHarness.enqueue(certifiedPoint)
                    rollbackHarness.request()
                    rollbackHarness.block(leiosFixture.blocks[1], era = 7)
                    entered(lookupEntered)
                    val rollbackJob = async(Dispatchers.IO) { rollbackHarness.session.rollback(null) }
                    entered(rollbackInDb)
                    releaseRollback.countDown()
                    rollbackJob.await()

                    rollbackHarness.enqueue(point(0))
                    assertRange(rollbackHarness.request(), point(0))
                    rollbackHarness.block(blocks[0])
                    entered(gen2Adopted)
                    assertThat(adopted.toList()).containsExactly(point(0))
                    assertThat(boundaryFailures.get()).isEqualTo(0)
                    assertThat(rollbackHarness.errors).isEmpty()
                    allPermits(rollbackHarness.session)
                } finally {
                    releaseRollback.countDown()
                    rollbackHarness.close()
                }

                // Case 2: No rollback on current generation -> missing announcement fails session.
                val currentFailed = CountDownLatch(1)
                val currentCoord =
                    mock(
                        ChainIngestionCoordinator::class.java,
                        withSettings().defaultAnswer { call ->
                            when (call.method.name) {
                                "announcedClosure" -> null
                                "boundaryFailure" -> {
                                    currentFailed.countDown()
                                    null
                                }
                                else -> null
                            }
                        }
                    )
                val currentHarness = Harness(currentCoord)
                try {
                    currentHarness.enqueue(certifiedPoint)
                    currentHarness.request()
                    currentHarness.block(leiosFixture.blocks[1], era = 7)
                    entered(currentFailed)
                    currentHarness.close()
                    allPermits(currentHarness.session)
                    assertThat(currentHarness.errors).isNotEmpty()
                    assertThat(currentHarness.errors.first().cause).isInstanceOf(IllegalArgumentException::class.java)
                } finally {
                    currentHarness.close()
                }
            }
        }

    @Test
    fun unwrapBlockEnvelopeFastPathMatchesFullDecodeAndHandlesIndefiniteArrays() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val session = NetworkChainSession("unwrap", coordinator(), false, 1, 21600)
        val leios = LeiosFetchProtocol({ true })
        val fetch = BlockFetchProtocol(session, leios, scope)
        try {
            val conwayBody = blocks[0]
            val definiteEnvelope = byteArrayOf(0x82.toByte(), 0x07.toByte()) + conwayBody
            val (era, unwrapped) = fetch.unwrapBlockEnvelope(definiteEnvelope)
            assertThat(era).isEqualTo(6)
            assertThat(unwrapped).isEqualTo(conwayBody)

            val byronEnvelope = byteArrayOf(0x82.toByte(), 0x01.toByte()) + byteArrayOf(0x80.toByte())
            val (byronEra, byronBytes) = fetch.unwrapBlockEnvelope(byronEnvelope)
            assertThat(byronEra).isEqualTo(0)
            assertThat(byronBytes).isEqualTo(byronEnvelope)

            // Indefinite-length array falls back cleanly to full CBOR decode
            val indefiniteEnvelope = byteArrayOf(0x9f.toByte(), 0x07.toByte()) + conwayBody + byteArrayOf(0xff.toByte())
            val (indefEra, indefBytes) = fetch.unwrapBlockEnvelope(indefiniteEnvelope)
            assertThat(indefEra).isEqualTo(6)
            assertThat(indefBytes).isEqualTo(conwayBody)
        } finally {
            fetch.shutdown()
            leios.shutdown()
            session.close()
            scope.cancel()
        }
    }

    @Test
    fun supportsLargerConfiguredBatchSizeAndParallelDecodeWithExactOrderingAndErrorFencing() =
        runBlocking {
            withTimeout(15000) {
                val largeBlocks = F.conway(260, 0).blocks
                val largePoints = largeBlocks.mapIndexed { i, b -> ChainPoint((i + 1).toString(), F.blockHash(b).toHexString()) }
                val finished = CountDownLatch(260)
                val adopted = Collections.synchronizedList(mutableListOf<ChainPoint>())
                val batchSizes = Collections.synchronizedList(mutableListOf<Int>())
                val coord =
                    mock(
                        ChainIngestionCoordinator::class.java,
                        withSettings().defaultAnswer { call ->
                            when (call.method.name) {
                                "adopt" -> {
                                    adopted.add(call.arguments[4] as ChainPoint)
                                    batchSizes.add(1)
                                    finished.countDown()
                                    null
                                }
                                "adoptBatch" -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val items = call.arguments[2] as List<ChainIngestionCoordinator.PendingBlock>
                                    batchSizes.add(items.size)
                                    items.forEach {
                                        adopted.add(it.expectedPoint)
                                        finished.countDown()
                                    }
                                    null
                                }
                                else -> null
                            }
                        },
                    )
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val session = NetworkChainSession("large-batch", coord, false, 1, 21600, maxPermits = 512, maxBatchSize = 256)
                val leios = LeiosFetchProtocol({ it == session.generation })
                val fetch = BlockFetchProtocol(session, leios, scope, maxBatchSize = 256)
                try {
                    largePoints.forEach { p ->
                        session.reserve()
                        session.enqueue(p)
                    }
                    val firstBuf = fetch.sendData()
                    val firstReq = ByteArray(firstBuf.remaining()).also { firstBuf.get(it) }
                    muxByteBufferPool.recycle(firstBuf)
                    assertRange(firstReq, largePoints[0], largePoints[255], F.blockHash(largeBlocks[0]), F.blockHash(largeBlocks[255]))

                    fetch.receiveData(ByteBuffer.wrap(F.startBatch()))
                    largeBlocks.subList(0, 256).forEach { fetch.receiveData(ByteBuffer.wrap(F.blockReply(6, it))) }
                    fetch.receiveData(ByteBuffer.wrap(F.batchDone()))

                    val secondBuf = fetch.sendData()
                    val secondReq = ByteArray(secondBuf.remaining()).also { secondBuf.get(it) }
                    muxByteBufferPool.recycle(secondBuf)
                    assertRange(secondReq, largePoints[256], largePoints[259], F.blockHash(largeBlocks[256]), F.blockHash(largeBlocks[259]))

                    fetch.receiveData(ByteBuffer.wrap(F.startBatch()))
                    largeBlocks.subList(256, 260).forEach { fetch.receiveData(ByteBuffer.wrap(F.blockReply(6, it))) }
                    fetch.receiveData(ByteBuffer.wrap(F.batchDone()))

                    entered(finished)
                    assertThat(adopted.toList()).containsExactlyElementsIn(largePoints).inOrder()
                    assertThat(batchSizes.toList()).containsExactly(256, 4).inOrder()

                    // Verify all 512 permits are conserved
                    withTimeout(3000) { repeat(512) { session.reserve() } }
                    assertThat(
                        withTimeoutOrNull(100) {
                            session.reserve()
                            true
                        },
                    ).isNull()
                    repeat(512) { session.release() }
                } finally {
                    fetch.shutdown()
                    leios.shutdown()
                    session.close()
                    scope.cancel()
                }
            }
        }
}
