package com.swiftmako.jormanager.nodeclient.protocols

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.ChainPoint
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.LeiosFetchProtocol
import com.swiftmako.jormanager.nodeclient.protocols.chainsync.ChainSyncProtocol
import com.swiftmako.jormanager.nodeclient.protocols.fixtures.CatchupFixtures as F
import com.swiftmako.jormanager.nodeclient.protocols.mux.Mux
import com.swiftmako.jormanager.nodeclient.protocols.mux.muxByteBufferPool
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.ChainRepository
import com.swiftmako.jormanager.services.ChainIngestionCoordinator
import com.swiftmako.jormanager.services.PooltoolService
import com.swiftmako.jormanager.utils.Blake2b
import com.swiftmako.jormanager.utils.JormanagerCbor
import com.swiftmako.jormanager.utils.requireUntaggedArray
import com.swiftmako.jormanager.utils.requireUntaggedBytes
import com.swiftmako.jormanager.utils.requireUntaggedInteger
import technology.westberg.kotlinx.cbor.model.CborArray
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.selector.ActorSelectorManager
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.connection
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.mockito.Mockito.doAnswer
import org.mockito.Mockito.mock

class ChainSyncResponsivenessTest {
    companion object {
        @JvmStatic
        @org.junit.jupiter.api.BeforeAll
        fun initSodium() {
            listOf(
                "/usr/local/lib/libsodium.so",
                "/usr/lib/x86_64-linux-gnu/libsodium.so",
                "/usr/lib/x86_64-linux-gnu/libsodium.so.23",
            ).firstOrNull { java.io.File(it).exists() }?.let(com.muquit.libsodiumjna.SodiumLibrary::setLibraryPath)
        }
    }

    private val fixture = F.leios(1)
    private val firstHash = F.blockHash(fixture.blocks[0])
    private val secondHash = F.blockHash(fixture.blocks[1])
    private val origin = F.array()
    private val intersection = F.intersectFound(origin, F.tip(1, firstHash, 1))
    private val forward = F.rollForward(7, fixture.blocks[0], 2, secondHash, 2)

    private fun protocol(coordinator: ChainIngestionCoordinator): Pair<ChainSyncProtocol, NetworkChainSession> {
        val session = NetworkChainSession("responsiveness", coordinator, false, 1, 21600)
        return ChainSyncProtocol(
            mock(Host::class.java),
            ByteArray(32),
            emptyList(),
            mock(ChainRepository::class.java),
            false,
            mock(PooltoolService::class.java),
            "",
            "",
            session
        ) to session
    }

    private suspend fun send(sync: ChainSyncProtocol): ByteArray {
        val buffer = sync.sendData()
        return try {
            ByteArray(buffer.remaining()).also { buffer.get(it) }
        } finally {
            muxByteBufferPool.recycle(buffer)
        }
    }

    private fun messageId(bytes: ByteArray) =
        JormanagerCbor
            .decodeLedger(bytes)
            .requireUntaggedArray()[0]
            .requireUntaggedInteger()
            .toInt()

    private fun blockTip(
        coordinator: ChainIngestionCoordinator,
        entered: CountDownLatch,
        release: CountDownLatch,
        point: ChainPoint = ChainPoint("1", firstHash.toHexString())
    ) {
        doAnswer {
            entered.countDown()
            check(release.await(10, TimeUnit.SECONDS)) { "Tip work was not released" }
            null
        }.`when`(coordinator).observeTip("responsiveness", point, 1)
    }

    @Test
    fun intersectionAndForwardDeferWorkUntilTransmit() =
        runBlocking {
            withTimeout(10000) {
                for (isForward in listOf(false, true)) {
                    val coordinator = mock(ChainIngestionCoordinator::class.java)
                    val (sync, session) = protocol(coordinator)
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    try {
                        assertThat(messageId(send(sync))).isEqualTo(4)
                        if (isForward) {
                            sync.receiveData(ByteBuffer.wrap(intersection))
                            assertThat(messageId(send(sync))).isEqualTo(0)
                        }
                        blockTip(coordinator, entered, release, if (isForward) ChainPoint("2", secondHash.toHexString()) else ChainPoint("1", firstHash.toHexString()))
                        val reply = if (isForward) forward else intersection
                        withTimeout(2000) { withContext(Dispatchers.IO) { sync.receiveData(ByteBuffer.wrap(reply)) } }
                        val next = async(Dispatchers.IO) { send(sync) }
                        assertThat(withContext(Dispatchers.IO) { entered.await(2, TimeUnit.SECONDS) }).isTrue()
                        assertThat(next.isCompleted).isFalse()
                        release.countDown()
                        assertThat(messageId(next.await())).isEqualTo(0)
                        if (isForward) assertThat(session.next().point.hash).isEqualTo(firstHash.toHexString())
                    } finally {
                        release.countDown()
                        sync.shutdown()
                        session.close()
                    }
                }
            }
        }

    @Test
    fun shutdownOrCancellationDuringTipWriteCannotEmitRequest() =
        runBlocking {
            withTimeout(10000) {
                for (cancel in listOf(false, true)) {
                    val coordinator = mock(ChainIngestionCoordinator::class.java)
                    val (sync, session) = protocol(coordinator)
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    val exited = CountDownLatch(1)
                    val emitted = AtomicBoolean(false)
                    try {
                        send(sync)
                        sync.receiveData(ByteBuffer.wrap(intersection))
                        blockTip(coordinator, entered, release)
                        val next = async(Dispatchers.IO) {
                            try {
                                runCatching { send(sync) }.onSuccess { emitted.set(true) }
                            } finally {
                                exited.countDown()
                            }
                        }
                        assertThat(withContext(Dispatchers.IO) { entered.await(2, TimeUnit.SECONDS) }).isTrue()
                        if (cancel) next.cancel() else sync.shutdown()
                        release.countDown()
                        assertThat(withContext(Dispatchers.IO) { exited.await(2, TimeUnit.SECONDS) }).isTrue()
                        next.cancelAndJoin()
                        assertThat(emitted.get()).isFalse()
                    } finally {
                        release.countDown()
                        sync.shutdown()
                        session.close()
                    }
                }
            }
        }

    private data class Frame(
        val protocol: Int,
        val payload: ByteArray
    )

    private suspend fun readFrame(socket: Socket): Frame =
        withContext(Dispatchers.IO) {
            val input = DataInputStream(socket.getInputStream())
            input.readInt()
            val protocol = input.readUnsignedShort()
            val size = input.readUnsignedShort()
            Frame(protocol, ByteArray(size).also(input::readFully))
        }

    private suspend fun reply(
        socket: Socket,
        protocol: Int,
        payload: ByteArray
    ) = withContext(Dispatchers.IO) {
        val output = DataOutputStream(socket.getOutputStream())
        output.writeInt(0)
        output.writeShort(protocol or 0x8000)
        output.writeShort(payload.size)
        output.write(payload)
        output.flush()
    }

    @Test
    fun muxPropagatesDatabaseFailure() =
        runBlocking {
            withTimeout(10000) {
                supervisorScope {
                    val coordinator = mock(ChainIngestionCoordinator::class.java)
                    val failure = java.sql.SQLException("tip write failed")
                    doAnswer { throw failure }.`when`(coordinator).observeTip("responsiveness", ChainPoint("1", firstHash.toHexString()), 1)
                    val (sync, session) = protocol(coordinator)
                    val selector = ActorSelectorManager(Dispatchers.IO)
                    ServerSocket(0).use { server ->
                        val socket = aSocket(selector).tcp().connect(InetSocketAddress("127.0.0.1", server.localPort))
                        val peer = withContext(Dispatchers.IO) { server.accept().apply { soTimeout = 3000 } }
                        val mux = Mux(socket.connection())
                        val running = async(Dispatchers.IO) { runCatching { mux.execute(sync) }.exceptionOrNull() }
                        try {
                            assertThat(messageId(readFrame(peer).payload)).isEqualTo(4)
                            reply(peer, 2, intersection)
                            assertThat(running.await()).isInstanceOf(java.sql.SQLException::class.java)
                        } finally {
                            mux.shutdownGracefully()
                            peer.close()
                            socket.close()
                            session.close()
                            selector.close()
                            running.cancelAndJoin()
                        }
                    }
                }
            }
        }

    @Test
    fun muxContinuesRealLeiosExchangeWhileTipWriteIsBlocked() =
        runBlocking {
            withTimeout(10000) {
                supervisorScope {
                    val coordinator = mock(ChainIngestionCoordinator::class.java)
                    val entered = CountDownLatch(1)
                    val release = CountDownLatch(1)
                    blockTip(coordinator, entered, release)
                    val (sync, session) = protocol(coordinator)
                    val leios = LeiosFetchProtocol({ it == 1L })
                    val selector = ActorSelectorManager(Dispatchers.IO)
                    ServerSocket(0).use { server ->
                        val socket = aSocket(selector).tcp().connect(InetSocketAddress("127.0.0.1", server.localPort))
                        val peer = withContext(Dispatchers.IO) { server.accept().apply { soTimeout = 3000 } }
                        val mux = Mux(socket.connection())
                        val running = async(Dispatchers.IO) { mux.execute(sync, leios) }
                        try {
                            val find = readFrame(peer)
                            assertThat(find.protocol).isEqualTo(2)
                            assertThat(messageId(find.payload)).isEqualTo(4)
                            reply(peer, 2, intersection)
                            assertThat(withContext(Dispatchers.IO) { entered.await(2, TimeUnit.SECONDS) }).isTrue()
                            val body = requireNotNull(fixture.endorsement)
                            val hash = Blake2b.hash256(body)
                            val acquisition = async(Dispatchers.IO) { leios.acquire(1, hash, body.size.toLong(), 1) }
                            val requestBody = readFrame(peer)
                            assertThat(requestBody.protocol).isEqualTo(19)
                            assertThat(messageId(requestBody.payload)).isEqualTo(1)
                            reply(peer, 19, F.array(F.integer(2), F.tagged24(body)))
                            val requestTransactions = readFrame(peer)
                            assertThat(requestTransactions.protocol).isEqualTo(19)
                            assertThat(messageId(requestTransactions.payload)).isEqualTo(3)
                            reply(peer, 19, F.array(F.integer(4), F.array(F.tagged24(fixture.transactions.single()))))
                            val closure = requireNotNull(acquisition.await())
                            assertThat(closure.ebHash).isEqualTo(hash)
                            assertThat(closure.entries).hasSize(1)
                            assertThat(closure.entries.single().fullTransactionHash).isEqualTo(Blake2b.hash256(fixture.transactions.single()))
                            assertThat(
                                closure.entries
                                    .single()
                                    .batch.parent.bodyId
                            ).isEqualTo(F.transactionId(fixture.transactions.single()))
                            peer.soTimeout = 200
                            val noRequest = withContext(Dispatchers.IO) {
                                try {
                                    readFrame(peer)
                                    false
                                } catch (_: SocketTimeoutException) {
                                    true
                                }
                            }
                            assertThat(noRequest).isTrue()
                            peer.soTimeout = 3000
                            release.countDown()
                            val next = readFrame(peer)
                            assertThat(next.protocol).isEqualTo(2)
                            assertThat(messageId(next.payload)).isEqualTo(0)
                        } finally {
                            release.countDown()
                            mux.shutdownGracefully()
                            peer.close()
                            socket.close()
                            session.close()
                            selector.close()
                            running.cancelAndJoin()
                        }
                    }
                }
            }
        }

    private suspend fun assertAllPermitsReturned(session: NetworkChainSession) {
        withTimeout(3000) { repeat(128) { session.reserve() } }
        assertThat(
            kotlinx.coroutines.withTimeoutOrNull(100) {
                session.reserve()
                true
            }
        ).isNull()
        repeat(128) { session.release() }
    }

    @Test
    fun chainSyncPipelinesMsgRequestNextOverDuplexMuxAndPausesCleanlyOnAwaitReply() =
        runBlocking {
            withTimeout(10000) {
                supervisorScope {
                    val blocks = (1..6).map { height -> F.block(7, height.toLong()) }
                    val tipHash = F.blockHash(blocks[3])
                    val coordinator = mock(ChainIngestionCoordinator::class.java)
                    val session = NetworkChainSession("duplex-pipeline", coordinator, false, 1, 21600)
                    val sync = ChainSyncProtocol(
                        mock(Host::class.java),
                        ByteArray(32),
                        emptyList(),
                        mock(ChainRepository::class.java),
                        false,
                        mock(PooltoolService::class.java),
                        "",
                        "",
                        session,
                        maxInFlight = 6,
                    )
                    val selector = ActorSelectorManager(Dispatchers.IO)
                    ServerSocket(0).use { server ->
                        val socket = aSocket(selector).tcp().connect(InetSocketAddress("127.0.0.1", server.localPort))
                        val peer = withContext(Dispatchers.IO) { server.accept().apply { soTimeout = 3000 } }
                        val mux = Mux(socket.connection())
                        val running = async(Dispatchers.IO) { mux.execute(sync) }
                        try {
                            val find = readFrame(peer)
                            assertThat(find.protocol).isEqualTo(2)
                            assertThat(messageId(find.payload)).isEqualTo(4)

                            reply(peer, 2, F.intersectFound(origin, F.tip(4, tipHash, 4)))

                            // Without sending a single MsgRollForward reply yet, ChainSync pipelines all 6 MsgRequestNext frames!
                            repeat(6) {
                                val req = readFrame(peer)
                                assertThat(req.protocol).isEqualTo(2)
                                assertThat(messageId(req.payload)).isEqualTo(0)
                            }
                            // Bounded by maxInFlight = 6
                            peer.soTimeout = 150
                            val bounded = withContext(Dispatchers.IO) {
                                try {
                                    readFrame(peer)
                                    false
                                } catch (_: SocketTimeoutException) {
                                    true
                                }
                            }
                            assertThat(bounded).isTrue()
                            peer.soTimeout = 3000

                            // Peer streams 2 headers (not yet tip -> replenishes 2 pipelined requests) + 2 headers reaching tip + MsgAwaitReply
                            reply(peer, 2, F.rollForward(7, blocks[0], 4, tipHash, 4))
                            reply(peer, 2, F.rollForward(7, blocks[1], 4, tipHash, 4))
                            repeat(2) {
                                val replenished = readFrame(peer)
                                assertThat(replenished.protocol).isEqualTo(2)
                                assertThat(messageId(replenished.payload)).isEqualTo(0)
                            }

                            reply(peer, 2, F.rollForward(7, blocks[2], 4, tipHash, 4))
                            reply(peer, 2, F.rollForward(7, blocks[3], 4, tipHash, 4))
                            // Request #5 hits tip -> MsgAwaitReply!
                            reply(peer, 2, F.array(F.integer(1)))

                            // Even while paused on MsgAwaitReply, all 4 headers drain in order into NetworkChainSession!
                            val drainedHashes = mutableListOf<String>()
                            while (drainedHashes.size < 4) {
                                val batch = session.nextBatch(64)
                                drainedHashes.addAll(batch.map { it.point.hash })
                                repeat(batch.size) { session.release() }
                            }
                            assertThat(drainedHashes)
                                .containsExactly(
                                    F.blockHash(blocks[0]).toHexString(),
                                    F.blockHash(blocks[1]).toHexString(),
                                    F.blockHash(blocks[2]).toHexString(),
                                    F.blockHash(blocks[3]).toHexString(),
                                ).inOrder()

                            // Drain at most 1 replenishment frame if blocks[2] (pre-tip) triggered one before MsgAwaitReply arrived,
                            // then verify ChainSync stays completely paused while MustReply is active!
                            peer.soTimeout = 150
                            while (true) {
                                val maybeReplenish = withContext(Dispatchers.IO) {
                                    try {
                                        readFrame(peer)
                                    } catch (_: SocketTimeoutException) {
                                        null
                                    }
                                } ?: break
                                assertThat(maybeReplenish.protocol).isEqualTo(2)
                                assertThat(messageId(maybeReplenish.payload)).isEqualTo(0)
                            }
                            peer.soTimeout = 200
                            val paused = withContext(Dispatchers.IO) {
                                try {
                                    readFrame(peer)
                                    false
                                } catch (_: SocketTimeoutException) {
                                    true
                                }
                            }
                            assertThat(paused).isTrue()

                            // Now peer produces block 5 to satisfy MustReply -> ChainSync drains remaining in-flight without piling new requests!
                            val tip5Hash = F.blockHash(blocks[4])
                            reply(peer, 2, F.rollForward(7, blocks[4], 5, tip5Hash, 5))
                            val fifth = session.nextBatch(64)
                            assertThat(fifth.map { it.point.hash }).containsExactly(tip5Hash.toHexString())
                            repeat(fifth.size) { session.release() }

                            mux.shutdownGracefully()
                            running.cancelAndJoin()
                            assertAllPermitsReturned(session)
                        } finally {
                            mux.shutdownGracefully()
                            running.cancelAndJoin()
                            peer.close()
                            socket.close()
                            session.close()
                            selector.close()
                        }
                    }
                }
            }
        }

    @Test
    fun midCatchupRollbackDrainsInFlightRepliesSkipsStaleBatchesAndConservesPermits() =
        runBlocking {
            withTimeout(10000) {
                supervisorScope {
                    val forkA = F.conway(4, 1).blocks
                    val forkB3 = F.block(6, 3, previous = F.blockHash(forkA[1]))
                    val forkB4 = F.block(6, 4, previous = F.blockHash(forkB3))
                    val adopted = java.util.Collections.synchronizedList(mutableListOf<ChainPoint>())
                    val forkBDone = CountDownLatch(2)
                    var nextGen = 1L

                    val coordinator = mock(
                        ChainIngestionCoordinator::class.java,
                        org.mockito.Mockito.withSettings().defaultAnswer { call ->
                            when (call.method.name) {
                                "rollback" -> ++nextGen
                                "adopt" -> {
                                    val p = call.arguments[4] as ChainPoint
                                    adopted.add(p)
                                    if (p.hash == F.blockHash(forkB3).toHexString() || p.hash == F.blockHash(forkB4).toHexString()) {
                                        forkBDone.countDown()
                                    }
                                    null
                                }
                                "adoptBatch" -> {
                                    @Suppress("UNCHECKED_CAST")
                                    val items = call.arguments[2] as List<ChainIngestionCoordinator.PendingBlock>
                                    items.forEach { block ->
                                        val p = block.expectedPoint
                                        adopted.add(p)
                                        if (p.hash == F.blockHash(forkB3).toHexString() || p.hash == F.blockHash(forkB4).toHexString()) {
                                            forkBDone.countDown()
                                        }
                                    }
                                    null
                                }
                                else -> null
                            }
                        }
                    )

                    val session = NetworkChainSession("duplex-rollback", coordinator, false, 1, 21600)
                    val leios = LeiosFetchProtocol({ it == session.generation })
                    val sync = ChainSyncProtocol(
                        mock(Host::class.java),
                        ByteArray(32),
                        emptyList(),
                        mock(ChainRepository::class.java),
                        false,
                        mock(PooltoolService::class.java),
                        "",
                        "",
                        session,
                        maxInFlight = 5,
                    )
                    val fetch = com.swiftmako.jormanager.nodeclient.protocols.blockfetch
                        .BlockFetchProtocol(session, leios, this)
                    val selector = ActorSelectorManager(Dispatchers.IO)
                    ServerSocket(0).use { server ->
                        val socket = aSocket(selector).tcp().connect(InetSocketAddress("127.0.0.1", server.localPort))
                        val peer = withContext(Dispatchers.IO) { server.accept().apply { soTimeout = 3000 } }
                        val mux = Mux(socket.connection())
                        val running = async(Dispatchers.IO) { mux.execute(sync, fetch, leios) }
                        try {
                            assertThat(messageId(readFrame(peer).payload)).isEqualTo(4)
                            reply(peer, 2, F.intersectFound(origin, F.tip(4, F.blockHash(forkA[3]), 4)))

                            // Drain initial 5 pipelined MsgRequestNext frames
                            repeat(5) {
                                val frame = readFrame(peer)
                                assertThat(frame.protocol).isEqualTo(2)
                                assertThat(messageId(frame.payload)).isEqualTo(0)
                            }

                            // Replies #1..#2: Fork A blocks 1..2; Reply #3: Fork A block 3 (stale); Reply #4: Rollback to block 2; Reply #5: Fork B block 3
                            // First send blocks 1..2 on Fork A so BlockFetch adopts 1..2, then block 3 + rollback + Fork B blocks 3..4!
                            reply(peer, 2, F.rollForward(6, forkA[0], 4, F.blockHash(forkA[3]), 4))
                            reply(peer, 2, F.rollForward(6, forkA[1], 4, F.blockHash(forkA[3]), 4))
                            reply(peer, 2, F.rollForward(6, forkA[2], 4, F.blockHash(forkA[3]), 4))
                            reply(
                                peer,
                                2,
                                F.array(
                                    F.integer(3),
                                    F.point(2, F.blockHash(forkA[1])),
                                    F.tip(4, F.blockHash(forkB4), 4),
                                ),
                            )
                            reply(peer, 2, F.rollForward(6, forkB3, 4, F.blockHash(forkB4), 4))

                            // Serve BlockFetch requests as they arrive while also answering subsequent ChainSync requests
                            var sentForkB4Header = false
                            var peerAwaitingReply = false
                            peer.soTimeout = 100
                            val deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                            while (forkBDone.count > 0 && System.nanoTime() < deadlineNanos) {
                                val frame =
                                    withContext(Dispatchers.IO) {
                                        try {
                                            readFrame(peer)
                                        } catch (_: SocketTimeoutException) {
                                            null
                                        }
                                    } ?: continue
                                when (frame.protocol) {
                                    2 -> {
                                        assertThat(messageId(frame.payload)).isEqualTo(0)
                                        if (!sentForkB4Header) {
                                            sentForkB4Header = true
                                            reply(peer, 2, F.rollForward(6, forkB4, 4, F.blockHash(forkB4), 4))
                                        } else if (!peerAwaitingReply) {
                                            peerAwaitingReply = true
                                            reply(peer, 2, F.array(F.integer(1))) // MsgAwaitReply at Fork B tip
                                        }
                                    }
                                    3 -> {
                                        val req = JormanagerCbor.decodeLedger(frame.payload).requireUntaggedArray()
                                        val startHash = req[1].requireUntaggedArray()[1].requireUntaggedBytes().toHexString()
                                        val endHash = req[2].requireUntaggedArray()[1].requireUntaggedBytes().toHexString()
                                        val blocksByHash = listOf(forkA[0], forkA[1], forkA[2], forkB3, forkB4)
                                            .associateBy { F.blockHash(it).toHexString() }
                                        val sequence = when {
                                            startHash == F.blockHash(forkB3).toHexString() && endHash == F.blockHash(forkB4).toHexString() ->
                                                listOf(forkB3, forkB4)
                                            startHash == endHash -> listOf(requireNotNull(blocksByHash[startHash]))
                                            startHash == F.blockHash(forkA[0]).toHexString() && endHash == F.blockHash(forkA[2]).toHexString() ->
                                                listOf(forkA[0], forkA[1], forkA[2])
                                            startHash == F.blockHash(forkA[0]).toHexString() && endHash == F.blockHash(forkA[1]).toHexString() ->
                                                listOf(forkA[0], forkA[1])
                                            else -> error("Unexpected range $startHash..$endHash")
                                        }
                                        reply(peer, 3, F.startBatch())
                                        sequence.forEach { reply(peer, 3, F.blockReply(6, it)) }
                                        reply(peer, 3, F.batchDone())
                                    }
                                }
                            }

                            assertThat(withContext(Dispatchers.IO) { forkBDone.await(3, TimeUnit.SECONDS) }).isTrue()
                            assertThat(session.generation).isEqualTo(2L)
                            assertThat(adopted.map { it.hash })
                                .containsAtLeast(
                                    F.blockHash(forkB3).toHexString(),
                                    F.blockHash(forkB4).toHexString(),
                                ).inOrder()

                            mux.shutdownGracefully()
                            sync.shutdown()
                            fetch.shutdown()
                            leios.shutdown()
                            running.cancelAndJoin()
                            session.close()
                            assertAllPermitsReturned(session)
                        } finally {
                            mux.shutdownGracefully()
                            sync.shutdown()
                            fetch.shutdown()
                            leios.shutdown()
                            running.cancelAndJoin()
                            peer.close()
                            socket.close()
                            session.close()
                            selector.close()
                        }
                    }
                }
            }
        }

    @Test
    fun nonPipelinedProtocolsPreserveHalfDuplexAgencyAndChainSyncShutdownConservesPermits() =
        runBlocking {
            val coordinator = mock(ChainIngestionCoordinator::class.java)
            val (sync, session) = protocol(coordinator)
            val leios = LeiosFetchProtocol({ true })
            val fetch = com.swiftmako.jormanager.nodeclient.protocols.blockfetch
                .BlockFetchProtocol(session, leios, this)
            val keepAlive = com.swiftmako.jormanager.nodeclient.protocols.keepalive
                .KeepAliveProtocol()
            val pooltoolSync =
                ChainSyncProtocol(
                    mock(Host::class.java),
                    ByteArray(32),
                    emptyList(),
                    mock(ChainRepository::class.java),
                    true,
                    mock(PooltoolService::class.java),
                    "",
                    "",
                    null,
                )

            try {
                assertThat(sync.duplex).isTrue()
                assertThat(pooltoolSync.duplex).isFalse()
                assertThat(fetch.duplex).isFalse()
                assertThat(leios.duplex).isFalse()
                assertThat(keepAlive.duplex).isFalse()

                // Send intersection + pipeline 5 MsgRequestNext frames directly, receive 2 replies into pendingUpdates without draining TX,
                // then shutdown() and verify all 128 NetworkChainSession permits are conserved.
                assertThat(messageId(send(sync))).isEqualTo(4)
                sync.receiveData(ByteBuffer.wrap(F.intersectFound(origin, F.tip(4, secondHash, 4))))
                repeat(5) {
                    assertThat(messageId(send(sync))).isEqualTo(0)
                }
                sync.receiveData(ByteBuffer.wrap(forward))
                sync.receiveData(
                    ByteBuffer.wrap(
                        F.array(
                            F.integer(3),
                            F.point(1, firstHash),
                            F.tip(4, secondHash, 4),
                        ),
                    ),
                )
                sync.shutdown()
                fetch.shutdown()
                leios.shutdown()
                keepAlive.shutdown()
                pooltoolSync.shutdown()
                assertAllPermitsReturned(session)
            } finally {
                sync.shutdown()
                fetch.shutdown()
                leios.shutdown()
                keepAlive.shutdown()
                pooltoolSync.shutdown()
                session.close()
            }
        }

    private fun byronRollForward(
        height: Long,
        slot: Long,
        previousHash: ByteArray,
        tipSlot: Long,
        tipHash: ByteArray,
        tipHeight: Long,
        epochSlots: Long = 21600,
    ): Pair<ByteArray, ByteArray> {
        val epoch = slot / epochSlots
        val relativeSlot = slot % epochSlots
        val headerBytes =
            F.array(
                F.integer(0),
                F.bytes(previousHash),
                F.bytes(ByteArray(32)),
                F.array(
                    F.array(F.integer(epoch), F.integer(relativeSlot)),
                    F.bytes(ByteArray(32)),
                    F.array(F.integer(height)),
                    F.bytes(ByteArray(32)),
                ),
                F.array(),
            )
        val headerHash = Blake2b.hash256(byteArrayOf(0x82.toByte(), 1), headerBytes)
        val rollForward =
            F.array(
                F.integer(2),
                F.array(
                    F.integer(0),
                    F.array(
                        F.array(F.integer(1)),
                        F.tagged24(headerBytes),
                    ),
                ),
                F.tip(tipSlot, tipHash, tipHeight),
            )
        return rollForward to headerHash
    }

    private fun expectedEtaVs(
        genesisHash: ByteArray,
        blocks: List<ByteArray>,
        era: Int,
    ): List<String> {
        var prev = genesisHash
        return blocks.map { block ->
            val forwardBytes = F.rollForward(era, block, 1, F.blockHash(block), 1)
            val cbor = JormanagerCbor.decodeProtocol(forwardBytes) as CborArray
            val msg =
                com.swiftmako.jormanager.nodeclient.protocols.chainsync.MsgRollForwardAdapter
                    .fromCborArray(cbor)
                    .orElseThrow()
            val eta =
                com.muquit.libsodiumjna.SodiumLibrary
                    .cryptoBlake2bHash(
                        ByteArray(msg.etaVrf.length / 2) { i ->
                            msg.etaVrf
                                .substring(i * 2, i * 2 + 2)
                                .toInt(16)
                                .toByte()
                        },
                        null
                    )
            prev =
                com.muquit.libsodiumjna.SodiumLibrary
                    .cryptoBlake2bHash(prev + eta, null)
            prev.toHexString()
        }
    }

    @Test
    fun defaultNetworkBatchesContiguousHeadersRollsEtaVWithExactParityAndReducesSqlWaterfalls() =
        runBlocking {
            withTimeout(15000) {
                val genesisHash = ByteArray(32) { (it + 7).toByte() }
                val blocks = F.conway(512, 0).blocks
                val tipBlock = blocks.last()
                val tipHash = F.blockHash(tipBlock)
                val jdbc = RecordingChainJdbc()
                val coordinator = mock(ChainIngestionCoordinator::class.java)
                val session = NetworkChainSession("batch-parity", coordinator, true, 1, 21600)
                val sync =
                    ChainSyncProtocol(
                        mock(Host::class.java),
                        genesisHash,
                        emptyList(),
                        jdbc.repository,
                        false,
                        mock(PooltoolService::class.java),
                        "",
                        "",
                        session,
                    )
                try {
                    assertThat(messageId(send(sync))).isEqualTo(4)
                    sync.receiveData(ByteBuffer.wrap(F.intersectFound(origin, F.tip(512, tipHash, 512))))
                    // Drain intersection update and pipeline initial 64 MsgRequestNext frames
                    repeat(64) {
                        assertThat(messageId(send(sync))).isEqualTo(0)
                    }
                    jdbc.resetCounts()

                    val enqueuedHashes = mutableListOf<String>()
                    for (batchIndex in 0 until 8) {
                        val slice = blocks.subList(batchIndex * 64, (batchIndex + 1) * 64)
                        slice.forEach { block ->
                            sync.receiveData(ByteBuffer.wrap(F.rollForward(6, block, 512, tipHash, 512)))
                        }
                        if (batchIndex < 7) {
                            repeat(64) {
                                assertThat(messageId(send(sync))).isEqualTo(0)
                            }
                        } else {
                            // Final batch drains all 64 headers together before emitting the tip MsgRequestNext
                            assertThat(messageId(send(sync))).isEqualTo(0)
                        }
                        val drained = session.nextBatch(64)
                        assertThat(drained).hasSize(64)
                        enqueuedHashes.addAll(drained.map { it.point.hash })
                        repeat(drained.size) { session.release() }
                    }

                    // 8 batches of 64 headers = 10 SQL statements (1 SELECT eta_v + 1 reconcile SELECT + 8 multi-row INSERTs) and 9 commits!
                    assertThat(jdbc.statements).hasSize(10)
                    assertThat(jdbc.commits.get()).isEqualTo(9)
                    assertThat(jdbc.statements.count { it.startsWith("DELETE") }).isEqualTo(0)
                    assertThat(jdbc.statements.count { it.startsWith("INSERT INTO chain") }).isEqualTo(8)

                    val saved = jdbc.rows()
                    assertThat(saved).hasSize(512)
                    assertThat(saved.map { it.blockNumber }).containsExactlyElementsIn((1L..512L).toList()).inOrder()
                    assertThat(saved.map { it.id }).containsExactlyElementsIn((1L..512L).toList()).inOrder()
                    assertThat(saved.map { it.etaV }).containsExactlyElementsIn(expectedEtaVs(genesisHash, blocks, 6)).inOrder()
                    assertThat(enqueuedHashes).containsExactlyElementsIn(blocks.map { F.blockHash(it).toHexString() }).inOrder()

                    sync.shutdown()
                    assertAllPermitsReturned(session)
                } finally {
                    sync.shutdown()
                    session.close()
                }
            }
        }

    @Test
    fun byronToShelleyBatchSkipsEraZeroWritesSeedsShelleyGenesisEtaVAndEnqueuesAllPointsInOrder() =
        runBlocking {
            withTimeout(10000) {
                val genesisHash = ByteArray(32) { (0x40 + it).toByte() }
                val shelleyBlocks = F.conway(3, 0).blocks
                val tipHash = F.blockHash(shelleyBlocks.last())
                val (byron1, byron1Hash) = byronRollForward(1, 1, ByteArray(32), 5, tipHash, 5)
                val (byron2, byron2Hash) = byronRollForward(2, 2, byron1Hash, 5, tipHash, 5)
                val shelley3 = F.block(6, 3, previous = byron2Hash)
                val shelley4 = F.block(6, 4, previous = F.blockHash(shelley3))
                val shelley5 = F.block(6, 5, previous = F.blockHash(shelley4))
                val finalTipHash = F.blockHash(shelley5)
                val (byron1Final, _) = byronRollForward(1, 1, ByteArray(32), 5, finalTipHash, 5)
                val (byron2Final, _) = byronRollForward(2, 2, byron1Hash, 5, finalTipHash, 5)

                val jdbc = RecordingChainJdbc()
                val coordinator = mock(ChainIngestionCoordinator::class.java)
                val session = NetworkChainSession("byron-shelley", coordinator, true, 1, 21600)
                val sync =
                    ChainSyncProtocol(
                        mock(Host::class.java),
                        genesisHash,
                        emptyList(),
                        jdbc.repository,
                        false,
                        mock(PooltoolService::class.java),
                        "",
                        "",
                        session,
                    )
                try {
                    assertThat(messageId(send(sync))).isEqualTo(4)
                    sync.receiveData(ByteBuffer.wrap(F.intersectFound(origin, F.tip(5, finalTipHash, 5))))
                    repeat(5) {
                        assertThat(messageId(send(sync))).isEqualTo(0)
                    }
                    jdbc.resetCounts()

                    sync.receiveData(ByteBuffer.wrap(byron1Final))
                    sync.receiveData(ByteBuffer.wrap(byron2Final))
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, shelley3, 5, finalTipHash, 5)))
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, shelley4, 5, finalTipHash, 5)))
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, shelley5, 5, finalTipHash, 5)))

                    assertThat(messageId(send(sync))).isEqualTo(0)

                    // Only non-Byron blocks 3..5 are persisted to chain, seeded from shelleyGenesisHash
                    val saved = jdbc.rows()
                    assertThat(saved.map { it.blockNumber }).containsExactly(3L, 4L, 5L).inOrder()
                    assertThat(saved.map { it.etaV })
                        .containsExactlyElementsIn(expectedEtaVs(genesisHash, listOf(shelley3, shelley4, shelley5), 6))
                        .inOrder()

                    // All 5 points (Byron 1..2 + Shelley 3..5) are enqueued in order in a single batch
                    val batch = session.nextBatch(64)
                    assertThat(batch.map { it.point.hash })
                        .containsExactly(
                            byron1Hash.toHexString(),
                            byron2Hash.toHexString(),
                            F.blockHash(shelley3).toHexString(),
                            F.blockHash(shelley4).toHexString(),
                            finalTipHash.toHexString(),
                        ).inOrder()
                    repeat(batch.size) { session.release() }

                    sync.shutdown()
                    assertAllPermitsReturned(session)
                } finally {
                    sync.shutdown()
                    session.close()
                }
            }
        }

    @Test
    fun startupIntersectBlockGapAndRollbackReconcileStaleChainRowsAndResetCachedEtaV() =
        runBlocking {
            withTimeout(10000) {
                val genesisHash = ByteArray(32) { (0x10 + it).toByte() }
                val forkA = F.conway(6, 0).blocks
                val expectedForkAEta = expectedEtaVs(genesisHash, forkA, 6)
                val jdbc = RecordingChainJdbc()
                // Pre-seed blocks 1..4 so intersection at block 2 must delete stale blocks 3..4
                for (i in 0 until 4) {
                    jdbc.seed(
                        com.swiftmako.jormanager.entities.ChainBlock(
                            blockNumber = i + 1L,
                            slotNumber = i + 1L,
                            hash = F.blockHash(forkA[i]).toHexString(),
                            prevHash = if (i == 0) "" else F.blockHash(forkA[i - 1]).toHexString(),
                            etaV = expectedForkAEta[i],
                            poolId = "aa".repeat(28),
                            leaderVrf = "bb".repeat(32),
                        ),
                    )
                }

                var nextGen = 1L
                val coordinator =
                    mock(
                        ChainIngestionCoordinator::class.java,
                        org.mockito.Mockito.withSettings().defaultAnswer { call ->
                            if (call.method.name == "rollback") ++nextGen else null
                        },
                    )
                val intersectBlock2 = ChainPoint("2", F.blockHash(forkA[1]).toHexString())
                val intersectBlock3 = ChainPoint("3", F.blockHash(forkA[2]).toHexString())
                val session = NetworkChainSession("reconcile-cleanup", coordinator, true, 1, 21600)
                val sync =
                    ChainSyncProtocol(
                        mock(Host::class.java),
                        genesisHash,
                        emptyList(),
                        jdbc.repository,
                        false,
                        mock(PooltoolService::class.java),
                        "",
                        "",
                        session,
                        intersectionPoints = listOf(intersectBlock3, intersectBlock2),
                    )
                try {
                    // 1. MsgIntersectFound at block 2 (differs from first intersectionPoint block 3) -> deletes stale 3..4
                    assertThat(messageId(send(sync))).isEqualTo(4)
                    val tipHash = F.blockHash(forkA[5])
                    sync.receiveData(
                        ByteBuffer.wrap(
                            F.intersectFound(
                                F.point(2, F.blockHash(forkA[1])),
                                F.tip(6, tipHash, 6),
                            ),
                        ),
                    )
                    repeat(4) {
                        assertThat(messageId(send(sync))).isEqualTo(0)
                    }
                    assertThat(jdbc.rows().map { it.blockNumber }).containsExactly(1L, 2L).inOrder()

                    // 2. Forward block 3 then a block-number gap jumping to block 5 (with stale row seeded at 6)
                    jdbc.seed(
                        com.swiftmako.jormanager.entities.ChainBlock(
                            blockNumber = 6L,
                            slotNumber = 6L,
                            hash = "ff".repeat(32),
                            prevHash = "ee".repeat(32),
                            etaV = "dd".repeat(32),
                            poolId = "cc".repeat(28),
                            leaderVrf = "bb".repeat(32),
                        ),
                    )
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, forkA[2], 6, tipHash, 6)))
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, forkA[4], 6, tipHash, 6)))
                    repeat(2) {
                        assertThat(messageId(send(sync))).isEqualTo(0)
                    }
                    // Block 3 continued from block 2's etaV; gap block 5 reconciled (deleting stale 6) and fell back to genesisHash since block 4 was absent
                    val afterGap = jdbc.rows()
                    assertThat(afterGap.map { it.blockNumber }).containsExactly(1L, 2L, 3L, 5L).inOrder()
                    assertThat(afterGap[2].etaV).isEqualTo(expectedForkAEta[2])
                    assertThat(afterGap[3].etaV).isEqualTo(expectedEtaVs(genesisHash, listOf(forkA[4]), 6).single())

                    val firstDrain = session.nextBatch(64)
                    assertThat(firstDrain).hasSize(2)
                    repeat(firstDrain.size) { session.release() }

                    // 3. MsgRollBackward to block 2 deletes 3 and 5, clears cached etaV, and Fork B block 3 rolls cleanly from block 2
                    val forkB3 = F.block(6, 3, previous = F.blockHash(forkA[1]))
                    val forkB3Hash = F.blockHash(forkB3)
                    sync.receiveData(
                        ByteBuffer.wrap(
                            F.array(
                                F.integer(3),
                                F.point(2, F.blockHash(forkA[1])),
                                F.tip(3, forkB3Hash, 3),
                            ),
                        ),
                    )
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, forkB3, 3, forkB3Hash, 3)))
                    assertThat(sync.sendDataOrNull()).isNull()

                    val afterForkB = jdbc.rows()
                    assertThat(afterForkB.map { it.blockNumber }).containsExactly(1L, 2L, 3L).inOrder()
                    val expectedForkB3Eta = expectedEtaVs(ByteArray(32) { i -> expectedForkAEta[1].substring(i * 2, i * 2 + 2).toInt(16).toByte() }, listOf(forkB3), 6).single()
                    assertThat(afterForkB[2].etaV).isEqualTo(expectedForkB3Eta)
                    assertThat(afterForkB[2].hash).isEqualTo(forkB3Hash.toHexString())

                    val forkBDrain = session.nextBatch(64)
                    assertThat(forkBDrain.map { it.point.hash }).containsExactly(forkB3Hash.toHexString())
                    repeat(forkBDrain.size) { session.release() }

                    // 4. Origin rollback on remaining in-flight request preserves existing chain rows (protecting backfill/leader-log history)
                    sync.receiveData(
                        ByteBuffer.wrap(
                            F.array(
                                F.integer(3),
                                origin,
                                F.tip(3, forkB3Hash, 3),
                            ),
                        ),
                    )
                    assertThat(sync.sendDataOrNull()).isNull()
                    assertThat(jdbc.rows().map { it.blockNumber }).containsExactly(1L, 2L, 3L).inOrder()

                    sync.shutdown()
                    assertAllPermitsReturned(session)
                } finally {
                    sync.shutdown()
                    session.close()
                }
            }
        }

    @Test
    fun saveHeaderBatchFailurePreservesCachedEtaVReleasesPermitsAndDrainsBeforePermitBlock() =
        runBlocking {
            withTimeout(10000) {
                val genesisHash = ByteArray(32) { (0x20 + it).toByte() }
                val blocks = F.conway(4, 0).blocks
                val expectedEta = expectedEtaVs(genesisHash, blocks, 6)
                val tipHash = F.blockHash(blocks.last())
                val jdbc = RecordingChainJdbc()
                var nextGen = 1L
                val coordinator =
                    mock(
                        ChainIngestionCoordinator::class.java,
                        org.mockito.Mockito.withSettings().defaultAnswer { call ->
                            if (call.method.name == "rollback") ++nextGen else null
                        },
                    )
                val session = NetworkChainSession("failure-and-permits", coordinator, true, 1, 21600)
                val sync =
                    ChainSyncProtocol(
                        mock(Host::class.java),
                        genesisHash,
                        emptyList(),
                        jdbc.repository,
                        false,
                        mock(PooltoolService::class.java),
                        "",
                        "",
                        session,
                    )
                try {
                    assertThat(messageId(send(sync))).isEqualTo(4)
                    sync.receiveData(ByteBuffer.wrap(F.intersectFound(origin, F.tip(4, tipHash, 4))))
                    repeat(4) {
                        assertThat(messageId(send(sync))).isEqualTo(0)
                    }

                    // Batch 1 (blocks 1..2) succeeds and caches block 2's etaV
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, blocks[0], 4, tipHash, 4)))
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, blocks[1], 4, tipHash, 4)))
                    repeat(2) {
                        assertThat(messageId(send(sync))).isEqualTo(0)
                    }
                    val batch1 = session.nextBatch(64)
                    assertThat(batch1).hasSize(2)
                    repeat(batch1.size) { session.release() }

                    // Batch 2 (blocks 3..4) fails inside saveHeaderBatch -> transaction rolls back, cached etaV stays at block 2, permits released
                    jdbc.resetCounts()
                    jdbc.failNextInsert = java.sql.SQLException("simulated insert failure")
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, blocks[2], 4, tipHash, 4)))
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, blocks[3], 4, tipHash, 4)))
                    assertThat(runCatching { send(sync) }.exceptionOrNull()).isNotNull()
                    assertThat(jdbc.rollbacks.get()).isEqualTo(1)
                    assertThat(jdbc.rows().map { it.blockNumber }).containsExactly(1L, 2L).inOrder()

                    // Retrying blocks 3..4 succeeds using preserved cached block-2 etaV WITHOUT querying findEtaVByBlockNumber or DELETE!
                    // (inFlight is 2 from lines 1069..1080 because the failed send(sync) threw before emitting MsgRequestNext)
                    jdbc.resetCounts()
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, blocks[2], 4, tipHash, 4)))
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, blocks[3], 4, tipHash, 4)))
                    assertThat(messageId(send(sync))).isEqualTo(0)
                    assertThat(jdbc.statements).hasSize(1)
                    assertThat(jdbc.statements.single()).startsWith("INSERT INTO chain")
                    assertThat(jdbc.rows().map { it.etaV }).containsExactlyElementsIn(expectedEta).inOrder()

                    val batch2 = session.nextBatch(64)
                    assertThat(batch2).hasSize(2)
                    repeat(batch2.size) { session.release() }

                    // Verify reservePermit() drains newly arrived updates when all 128 permits are exhausted (1 already in-flight)
                    repeat(127) { session.reserve() } // 0 permits free!
                    val waitingSend = async(Dispatchers.IO) { send(sync) }
                    kotlinx.coroutines.delay(30)
                    assertThat(waitingSend.isCompleted).isFalse()
                    // Deliver a rollback reply (holds 1 permit and releases it when drained) while waitingSend is suspended for a permit
                    sync.receiveData(
                        ByteBuffer.wrap(
                            F.array(
                                F.integer(3),
                                F.point(2, F.blockHash(blocks[1])),
                                F.tip(4, tipHash, 4),
                            ),
                        ),
                    )
                    // waitingSend wakes on txWakeup, drains the rollback (deleting blocks 3..4 and releasing its permit), and emits MsgRequestNext!
                    assertThat(messageId(waitingSend.await())).isEqualTo(0)
                    assertThat(jdbc.rows().map { it.blockNumber }).containsExactly(1L, 2L).inOrder()
                    repeat(127) { session.release() }

                    // Queue an un-drained MsgRollForward (1 inFlight request from waitingSend) and immediately shut down:
                    // shutdown() must leave persisted rows/cached etaV untouched and release all unqueued permits
                    jdbc.resetCounts()
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, blocks[2], 4, tipHash, 4)))
                    sync.shutdown()
                    assertThat(jdbc.statements).isEmpty()
                    assertThat(jdbc.rows().map { it.blockNumber }).containsExactly(1L, 2L).inOrder()
                    assertAllPermitsReturned(session)
                } finally {
                    sync.shutdown()
                    session.close()
                }
            }
        }

    @Test
    fun defaultNetworkDuplexMuxPreservesMultiBlockFetchRangesAndRollingEtaV() =
        runBlocking {
            withTimeout(15000) {
                supervisorScope {
                    val genesisHash = ByteArray(32) { (0x33 + it).toByte() }
                    val blocks = F.conway(128, 0).blocks
                    val blocksByHash = blocks.associateBy { F.blockHash(it).toHexString() }
                    val blockIndexByHash = blocks.mapIndexed { idx, b -> F.blockHash(b).toHexString() to idx }.toMap()
                    val tipHash = F.blockHash(blocks.last())
                    val jdbc = RecordingChainJdbc()
                    val adopted = java.util.Collections.synchronizedList(mutableListOf<ChainPoint>())
                    val done = CountDownLatch(blocks.size)
                    val rangeSizes = java.util.Collections.synchronizedList(mutableListOf<Int>())

                    val coordinator =
                        mock(
                            ChainIngestionCoordinator::class.java,
                            org.mockito.Mockito.withSettings().defaultAnswer { call ->
                                when (call.method.name) {
                                    "adopt" -> {
                                        adopted.add(call.arguments[4] as ChainPoint)
                                        done.countDown()
                                    }
                                    "adoptBatch" -> {
                                        @Suppress("UNCHECKED_CAST")
                                        val items = call.arguments[2] as List<ChainIngestionCoordinator.PendingBlock>
                                        items.forEach {
                                            adopted.add(it.expectedPoint)
                                            done.countDown()
                                        }
                                    }
                                }
                                null
                            },
                        )

                    val session = NetworkChainSession("mux-default-ranges", coordinator, true, 1, 21600)
                    val leios = LeiosFetchProtocol({ it == session.generation })
                    val sync =
                        ChainSyncProtocol(
                            mock(Host::class.java),
                            genesisHash,
                            emptyList(),
                            jdbc.repository,
                            false,
                            mock(PooltoolService::class.java),
                            "",
                            "",
                            session,
                        )
                    val fetch =
                        com.swiftmako.jormanager.nodeclient.protocols.blockfetch
                            .BlockFetchProtocol(session, leios, this)
                    val selector = ActorSelectorManager(Dispatchers.IO)
                    ServerSocket(0).use { server ->
                        val socket = aSocket(selector).tcp().connect(InetSocketAddress("127.0.0.1", server.localPort))
                        val peer = withContext(Dispatchers.IO) { server.accept().apply { soTimeout = 3000 } }
                        val mux = Mux(socket.connection())
                        val running = async(Dispatchers.IO) { mux.execute(sync, fetch, leios) }
                        try {
                            assertThat(messageId(readFrame(peer).payload)).isEqualTo(4)
                            reply(peer, 2, F.intersectFound(origin, F.tip(128, tipHash, 128)))

                            // Wait for initial 64 pipelined MsgRequestNext frames before streaming bursts
                            repeat(64) {
                                val frame = readFrame(peer)
                                assertThat(frame.protocol).isEqualTo(2)
                                assertThat(messageId(frame.payload)).isEqualTo(0)
                            }
                            jdbc.resetCounts()

                            var nextHeaderToSend = 0
                            var sentAwaitReply = false
                            // Stream first 64 headers back-to-back in one socket flush so ChainSync coalesces them
                            withContext(Dispatchers.IO) {
                                val out = DataOutputStream(peer.getOutputStream())
                                while (nextHeaderToSend < 64) {
                                    val payload = F.rollForward(6, blocks[nextHeaderToSend++], 128, tipHash, 128)
                                    out.writeInt(0)
                                    out.writeShort(2 or 0x8000)
                                    out.writeShort(payload.size)
                                    out.write(payload)
                                }
                                out.flush()
                            }

                            var pendingNextRequests = 0
                            peer.soTimeout = 100
                            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
                            while (done.count > 0 && System.nanoTime() < deadline) {
                                val frame =
                                    withContext(Dispatchers.IO) {
                                        try {
                                            readFrame(peer)
                                        } catch (_: SocketTimeoutException) {
                                            null
                                        }
                                    }
                                if (frame == null) {
                                    if (pendingNextRequests > 0 && nextHeaderToSend < blocks.size) {
                                        val count = minOf(pendingNextRequests, blocks.size - nextHeaderToSend)
                                        withContext(Dispatchers.IO) {
                                            val out = DataOutputStream(peer.getOutputStream())
                                            repeat(count) {
                                                val payload = F.rollForward(6, blocks[nextHeaderToSend++], 128, tipHash, 128)
                                                out.writeInt(0)
                                                out.writeShort(2 or 0x8000)
                                                out.writeShort(payload.size)
                                                out.write(payload)
                                            }
                                            out.flush()
                                        }
                                        pendingNextRequests -= count
                                    }
                                    continue
                                }
                                when (frame.protocol) {
                                    2 -> {
                                        assertThat(messageId(frame.payload)).isEqualTo(0)
                                        pendingNextRequests++
                                        if (nextHeaderToSend < blocks.size && pendingNextRequests >= minOf(64, blocks.size - nextHeaderToSend)) {
                                            val count = minOf(pendingNextRequests, blocks.size - nextHeaderToSend)
                                            withContext(Dispatchers.IO) {
                                                val out = DataOutputStream(peer.getOutputStream())
                                                repeat(count) {
                                                    val payload = F.rollForward(6, blocks[nextHeaderToSend++], 128, tipHash, 128)
                                                    out.writeInt(0)
                                                    out.writeShort(2 or 0x8000)
                                                    out.writeShort(payload.size)
                                                    out.write(payload)
                                                }
                                                out.flush()
                                            }
                                            pendingNextRequests -= count
                                        } else if (nextHeaderToSend == blocks.size && !sentAwaitReply) {
                                            sentAwaitReply = true
                                            pendingNextRequests--
                                            reply(peer, 2, F.array(F.integer(1)))
                                        }
                                    }
                                    3 -> {
                                        val req = JormanagerCbor.decodeLedger(frame.payload).requireUntaggedArray()
                                        val startHash = req[1].requireUntaggedArray()[1].requireUntaggedBytes().toHexString()
                                        val endHash = req[2].requireUntaggedArray()[1].requireUntaggedBytes().toHexString()
                                        val startIdx = requireNotNull(blockIndexByHash[startHash])
                                        val endIdx = requireNotNull(blockIndexByHash[endHash])
                                        val slice = blocks.subList(startIdx, endIdx + 1)
                                        rangeSizes.add(slice.size)
                                        withContext(Dispatchers.IO) {
                                            val out = DataOutputStream(peer.getOutputStream())
                                            for (msg in buildList {
                                                add(F.startBatch())
                                                slice.forEach { add(F.blockReply(6, it)) }
                                                add(F.batchDone())
                                            }) {
                                                out.writeInt(0)
                                                out.writeShort(3 or 0x8000)
                                                out.writeShort(msg.size)
                                                out.write(msg)
                                            }
                                            out.flush()
                                        }
                                    }
                                }
                            }

                            assertThat(withContext(Dispatchers.IO) { done.await(3, TimeUnit.SECONDS) }).isTrue()
                            assertThat(adopted.map { it.hash }).containsExactlyElementsIn(blocksByHash.keys).inOrder()
                            assertThat(rangeSizes.max()).isGreaterThan(1)
                            assertThat(rangeSizes.size).isLessThan(32)
                            assertThat(jdbc.statements.count { it.startsWith("DELETE") }).isEqualTo(0)
                            assertThat(jdbc.statements.count { it.startsWith("SELECT") }).isEqualTo(2)
                            assertThat(jdbc.rows().map { it.etaV }).containsExactlyElementsIn(expectedEtaVs(genesisHash, blocks, 6)).inOrder()

                            mux.shutdownGracefully()
                            sync.shutdown()
                            fetch.shutdown()
                            leios.shutdown()
                            running.cancelAndJoin()
                            session.close()
                            assertAllPermitsReturned(session)
                        } finally {
                            mux.shutdownGracefully()
                            sync.shutdown()
                            fetch.shutdown()
                            leios.shutdown()
                            running.cancelAndJoin()
                            peer.close()
                            socket.close()
                            session.close()
                            selector.close()
                        }
                    }
                }
            }
        }

    @Test
    fun postgresLiquibaseChainRepositoryBatchAndRollbackParity() {
        val url = System.getenv("JORMANAGER_TEST_DATABASE_URL")
        org.junit.jupiter.api.Assumptions
            .assumeTrue(!url.isNullOrBlank(), "Set JORMANAGER_TEST_DATABASE_URL to run PostgreSQL chain batch test")
        val target = java.net.URI(requireNotNull(url).removePrefix("jdbc:"))
        require(
            target.scheme == "postgresql" &&
                target.host in setOf("localhost", "127.0.0.1") &&
                target.path.matches(Regex("/jormanager_test_[a-zA-Z0-9_]+")),
        ) { "Only a dedicated local jormanager_test_* database is allowed" }
        val dbName = "jormanager_test_chainsync_" + java.util.UUID
            .randomUUID()
            .toString()
            .replace("-", "")
        val siblingUrl = "jdbc:" + java.net.URI(target.scheme, target.userInfo, target.host, target.port, "/$dbName", target.query, null)
        var created = false
        var pool: com.zaxxer.hikari.HikariDataSource? = null
        try {
            java.sql.DriverManager.getConnection(url).use { conn ->
                conn.createStatement().use { stmt -> stmt.execute("CREATE DATABASE $dbName") }
            }
            created = true
            java.sql.DriverManager.getConnection(siblingUrl).use { conn ->
                val database =
                    liquibase.database.DatabaseFactory
                        .getInstance()
                        .findCorrectDatabaseImplementation(liquibase.database.jvm.JdbcConnection(conn))
                liquibase.command
                    .CommandScope("update")
                    .addArgumentValue("database", database)
                    .addArgumentValue("changelogFile", "db/liquibase-changelog.xml")
                    .execute()
            }
            pool =
                com.zaxxer.hikari.HikariDataSource(
                    com.zaxxer.hikari.HikariConfig().apply {
                        jdbcUrl = siblingUrl
                        isAutoCommit = false
                        maximumPoolSize = 5
                    },
                )
            val statements = java.util.concurrent.atomic
                .AtomicInteger()
            val commits = java.util.concurrent.atomic
                .AtomicInteger()
            val wrappedDs =
                java.lang.reflect.Proxy.newProxyInstance(
                    javax.sql.DataSource::class.java.classLoader,
                    arrayOf(javax.sql.DataSource::class.java),
                ) { _, m, args ->
                    val res = m.invoke(pool, *(args ?: emptyArray()))
                    if (m.name == "getConnection" && res is java.sql.Connection) {
                        java.lang.reflect.Proxy.newProxyInstance(
                            java.sql.Connection::class.java.classLoader,
                            arrayOf(java.sql.Connection::class.java),
                        ) { _, cm, cargs ->
                            if (cm.name == "commit") commits.incrementAndGet()
                            val cres = cm.invoke(res, *(cargs ?: emptyArray()))
                            when (cres) {
                                is java.sql.PreparedStatement ->
                                    java.lang.reflect.Proxy.newProxyInstance(
                                        java.sql.PreparedStatement::class.java.classLoader,
                                        arrayOf(java.sql.PreparedStatement::class.java),
                                    ) { _, sm, sargs ->
                                        if (sm.name in setOf("execute", "executeQuery", "executeUpdate")) statements.incrementAndGet()
                                        sm.invoke(cres, *(sargs ?: emptyArray()))
                                    }
                                is java.sql.Statement ->
                                    java.lang.reflect.Proxy.newProxyInstance(
                                        java.sql.Statement::class.java.classLoader,
                                        arrayOf(java.sql.Statement::class.java),
                                    ) { _, sm, sargs ->
                                        if (sm.name in setOf("execute", "executeQuery", "executeUpdate")) statements.incrementAndGet()
                                        sm.invoke(cres, *(sargs ?: emptyArray()))
                                    }
                                else -> cres
                            }
                        }
                    } else {
                        res
                    }
                } as javax.sql.DataSource

            val springContext =
                org.springframework.context.annotation.AnnotationConfigApplicationContext().apply {
                    registerBean(javax.sql.DataSource::class.java, java.util.function.Supplier { wrappedDs })
                    registerBean(
                        org.springframework.jdbc.core.JdbcTemplate::class.java,
                        java.util.function.Supplier {
                            org.springframework.jdbc.core
                                .JdbcTemplate(wrappedDs)
                        },
                    )
                    register(PostgresChainRepoTestConfig::class.java)
                    refresh()
                }
            try {
                val repo = springContext.getBean(ChainRepository::class.java)
                val jdbcTemplate = springContext.getBean(org.springframework.jdbc.core.JdbcTemplate::class.java)
                val txManager = springContext.getBean(org.springframework.transaction.PlatformTransactionManager::class.java)

                runBlocking {
                    val genesisHash = ByteArray(32) { (0x70 + it).toByte() }
                    val blocks = F.conway(512, 0).blocks
                    val tipHash = F.blockHash(blocks.last())
                    var nextGen = 1L
                    val coordinator =
                        mock(
                            ChainIngestionCoordinator::class.java,
                            org.mockito.Mockito.withSettings().defaultAnswer { call ->
                                if (call.method.name == "rollback") ++nextGen else null
                            },
                        )
                    val session = NetworkChainSession("pg-parity", coordinator, true, 1, 21600)
                    val sync =
                        ChainSyncProtocol(
                            mock(Host::class.java),
                            genesisHash,
                            emptyList(),
                            repo,
                            false,
                            mock(PooltoolService::class.java),
                            "",
                            "",
                            session,
                        )
                    try {
                        send(sync)
                        sync.receiveData(ByteBuffer.wrap(F.intersectFound(origin, F.tip(512, tipHash, 512))))
                        repeat(64) { send(sync) }
                        statements.set(0)
                        commits.set(0)

                        for (b in 0 until 8) {
                            blocks.subList(b * 64, (b + 1) * 64).forEach { block ->
                                sync.receiveData(ByteBuffer.wrap(F.rollForward(6, block, 512, tipHash, 512)))
                            }
                            if (b < 7) repeat(64) { send(sync) } else send(sync)
                            val drained = session.nextBatch(64)
                            assertThat(drained).hasSize(64)
                            repeat(drained.size) { session.release() }
                        }

                        // Exact PostgreSQL 16 counts through real Spring Data JPA + JpaTransactionManager:
                        // 10 SQL statements and 9 commits across 512 headers!
                        assertThat(statements.get()).isEqualTo(10)
                        assertThat(commits.get()).isEqualTo(9)

                        val persistedEtaVs =
                            org.springframework.transaction.support.TransactionTemplate(txManager).execute {
                                jdbcTemplate.query("SELECT eta_v FROM chain ORDER BY block_number ASC") { rs, _ -> rs.getString(1) }
                            }
                        assertThat(persistedEtaVs).containsExactlyElementsIn(expectedEtaVs(genesisHash, blocks, 6)).inOrder()

                        // Verify downstream JPA readers on the same ChainRepository bean read identical columns
                        val tipBlock = repo.findTipBlock()
                        assertThat(tipBlock).isNotNull()
                        assertThat(tipBlock!!.blockNumber).isEqualTo(512L)
                        assertThat(tipBlock.hash).isEqualTo(tipHash.toHexString())
                        val syncStartBlocks =
                            com.swiftmako.jormanager.monitors.utils.ChainRepositoryHelper
                                .getChainBlocksForSyncStart(repo)
                        assertThat(syncStartBlocks.first().blockNumber).isEqualTo(512L)

                        // Verify rollbackHeaders against real PostgreSQL idx_chain_slot_number & idx_chain_block_number
                        sync.receiveData(
                            ByteBuffer.wrap(
                                F.array(
                                    F.integer(3),
                                    F.point(256, F.blockHash(blocks[255])),
                                    F.tip(512, tipHash, 512),
                                ),
                            ),
                        )
                        send(sync)
                        val remainingCount =
                            org.springframework.transaction.support.TransactionTemplate(txManager).execute {
                                jdbcTemplate.queryForObject("SELECT COUNT(*) FROM chain", Long::class.java)
                            }
                        assertThat(remainingCount).isEqualTo(256L)
                    } finally {
                        sync.shutdown()
                        session.close()
                    }
                }
            } finally {
                springContext.close()
            }
        } finally {
            pool?.close()
            if (created) {
                java.sql.DriverManager.getConnection(url).use { conn ->
                    conn.createStatement().use { stmt -> stmt.execute("DROP DATABASE $dbName WITH (FORCE)") }
                }
            }
        }
    }

    @Test
    fun historicalConwaySyncStopsEraQueriesWhenNodeTipIsAlreadyDijkstra() =
        runBlocking {
            withTimeout(10_000L) {
                val coordinator = mock(ChainIngestionCoordinator::class.java)
                val host = mock(Host::class.java)
                val node = mock(Node::class.java)
                val cardanoRepository = mock(CardanoRepository::class.java)
                val calls = AtomicInteger(0)
                val firstCallDone = CountDownLatch(1)
                doAnswer {
                    calls.incrementAndGet()
                    firstCallDone.countDown()
                    null
                }.`when`(cardanoRepository).observeBlockEra(host, node, 6)
                Mockito
                    .`when`(cardanoRepository.evidence(node))
                    .thenReturn(CardanoRepository.EraEvidence("net", "dijkstra", "current", "host:1/node:1", generation = 1L))

                val session = NetworkChainSession("net", coordinator, false, 1L, 21600L)
                val sync =
                    ChainSyncProtocol(
                        host = host,
                        shelleyGenesisHash = ByteArray(32),
                        chainBlocks = emptyList(),
                        chainRepository = mock(ChainRepository::class.java),
                        isPooltool = false,
                        pooltoolService = mock(PooltoolService::class.java),
                        pooltoolApiKey = "",
                        poolId = "",
                        session = session,
                        node = node,
                        cardanoRepository = cardanoRepository,
                        eraRefreshRetryBackoffNanos = 0L,
                    )
                try {
                    send(sync)
                    sync.receiveData(ByteBuffer.wrap(intersection))
                    send(sync)

                    var prevHash: ByteArray? = null
                    val conwayBlocks =
                        (1L..5L).map { slot ->
                            val blk = F.block(6, slot, prevHash, emptyList())
                            prevHash = F.blockHash(blk)
                            blk
                        }
                    val tipHash = F.blockHash(conwayBlocks.last())

                    // First Conway header triggers one era observation; Dijkstra tip (>= 6) confirms era 6 immediately.
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(6, conwayBlocks[0], 5L, tipHash, 5L)))
                    send(sync)
                    assertThat(withContext(Dispatchers.IO) { firstCallDone.await(2, TimeUnit.SECONDS) }).isTrue()
                    // Give the era coroutine a brief moment to commit confirmedObservedEra = 6.
                    delay(50)

                    // Subsequent Conway headers must not trigger additional era queries.
                    for (idx in 1 until conwayBlocks.size) {
                        sync.receiveData(ByteBuffer.wrap(F.rollForward(6, conwayBlocks[idx], 5L, tipHash, 5L)))
                        send(sync)
                    }
                    delay(100)
                    assertThat(calls.get()).isEqualTo(1)
                } finally {
                    sync.shutdown()
                    session.close()
                }
            }
        }

    @Test
    fun transientEraRefreshFailureRetriesUntilConfirmedThenStops() =
        runBlocking {
            withTimeout(10_000L) {
                val coordinator = mock(ChainIngestionCoordinator::class.java)
                val host = mock(Host::class.java)
                val node = mock(Node::class.java)
                val cardanoRepository = mock(CardanoRepository::class.java)
                val calls = AtomicInteger(0)
                val attempt1Done = CountDownLatch(1)
                val attempt2Done = CountDownLatch(1)
                val attempt3Done = CountDownLatch(1)
                var currentEvidence = CardanoRepository.EraEvidence("net", null, "unavailable", null, generation = 0L)

                doAnswer {
                    when (calls.incrementAndGet()) {
                        1 -> {
                            currentEvidence = CardanoRepository.EraEvidence("net", null, "unavailable", null, generation = 0L)
                            attempt1Done.countDown()
                            throw IllegalStateException("transient ssh error")
                        }
                        2 -> {
                            currentEvidence = CardanoRepository.EraEvidence("net", "conway", "current", "host:1/node:1", generation = 1L)
                            attempt2Done.countDown()
                        }
                        else -> {
                            currentEvidence = CardanoRepository.EraEvidence("net", "dijkstra", "current", "host:1/node:1", generation = 2L)
                            attempt3Done.countDown()
                        }
                    }
                    null
                }.`when`(cardanoRepository).observeBlockEra(host, node, 7)
                doAnswer { currentEvidence }.`when`(cardanoRepository).evidence(node)

                val session = NetworkChainSession("net", coordinator, false, 1L, 21600L)
                val sync =
                    ChainSyncProtocol(
                        host = host,
                        shelleyGenesisHash = ByteArray(32),
                        chainBlocks = emptyList(),
                        chainRepository = mock(ChainRepository::class.java),
                        isPooltool = false,
                        pooltoolService = mock(PooltoolService::class.java),
                        pooltoolApiKey = "",
                        poolId = "",
                        session = session,
                        node = node,
                        cardanoRepository = cardanoRepository,
                        eraRefreshRetryBackoffNanos = 0L,
                    )
                try {
                    send(sync)
                    sync.receiveData(ByteBuffer.wrap(intersection))
                    send(sync)

                    var prevHash: ByteArray? = null
                    val dijkstraBlocks =
                        (1L..4L).map { slot ->
                            val blk = F.block(7, slot, prevHash, emptyList())
                            prevHash = F.blockHash(blk)
                            blk
                        }
                    val tipHash = F.blockHash(dijkstraBlocks.last())

                    // Header 1: transient failure -> not confirmed
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(7, dijkstraBlocks[0], 4L, tipHash, 4L)))
                    send(sync)
                    assertThat(withContext(Dispatchers.IO) { attempt1Done.await(2, TimeUnit.SECONDS) }).isTrue()
                    delay(50)

                    // Header 2: node still lagging in Conway (6 < 7) -> retries again
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(7, dijkstraBlocks[1], 4L, tipHash, 4L)))
                    send(sync)
                    assertThat(withContext(Dispatchers.IO) { attempt2Done.await(2, TimeUnit.SECONDS) }).isTrue()
                    delay(50)

                    // Header 3: node reports Dijkstra (7 >= 7) -> confirmed
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(7, dijkstraBlocks[2], 4L, tipHash, 4L)))
                    send(sync)
                    assertThat(withContext(Dispatchers.IO) { attempt3Done.await(2, TimeUnit.SECONDS) }).isTrue()
                    delay(50)

                    // Header 4: already confirmed -> must NOT invoke observeBlockEra again
                    sync.receiveData(ByteBuffer.wrap(F.rollForward(7, dijkstraBlocks[3], 4L, tipHash, 4L)))
                    send(sync)
                    delay(100)

                    assertThat(calls.get()).isEqualTo(3)
                } finally {
                    sync.shutdown()
                    session.close()
                }
            }
        }

    @org.springframework.context.annotation.Configuration
    @org.springframework.transaction.annotation.EnableTransactionManagement
    @org.springframework.data.jpa.repository.config.EnableJpaRepositories(
        basePackageClasses = [ChainRepository::class],
    )
    @org.springframework.context.annotation.Import(com.swiftmako.jormanager.repositories.ChainRepositoryImpl::class)
    private open class PostgresChainRepoTestConfig {
        @org.springframework.context.annotation.Bean
        open fun entityManagerFactory(
            dataSource: javax.sql.DataSource,
        ): org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean =
            org.springframework.orm.jpa.LocalContainerEntityManagerFactoryBean().apply {
                this.dataSource = dataSource
                setPackagesToScan("com.swiftmako.jormanager.entities")
                jpaVendorAdapter =
                    org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter().apply {
                        setDatabasePlatform("org.hibernate.dialect.PostgreSQLDialect")
                    }
            }

        @org.springframework.context.annotation.Bean
        open fun transactionManager(
            entityManagerFactory: jakarta.persistence.EntityManagerFactory,
        ): org.springframework.transaction.PlatformTransactionManager =
            org.springframework.orm.jpa
                .JpaTransactionManager(entityManagerFactory)
    }
}
