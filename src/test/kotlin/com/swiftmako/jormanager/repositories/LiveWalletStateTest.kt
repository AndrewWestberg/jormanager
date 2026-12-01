package com.swiftmako.jormanager.repositories

import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.Utxo
import com.swiftmako.jormanager.nodeclient.protocols.fixtures.CatchupFixtures as F
import com.swiftmako.jormanager.services.SubmittedTransactionDecoder
import com.swiftmako.jormanager.utils.Bech32
import io.mockk.*
import java.math.BigInteger
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.databind.ObjectMapper

class LiveWalletStateTest {
    private val address = Bech32.encode("addr_test", F.address)
    private val root = Utxo("11".repeat(32), 0, BigInteger.valueOf(10_000_000), emptyList())

    private class MutableClock(
        initial: Instant = Instant.parse("2026-12-01T00:00:00Z")
    ) : Clock() {
        private val current = AtomicReference(initial)

        fun advanceSeconds(seconds: Long) {
            current.updateAndGet { it.plusSeconds(seconds) }
        }

        override fun getZone() = ZoneOffset.UTC

        override fun withZone(zone: java.time.ZoneId) = this

        override fun instant(): Instant = current.get()
    }

    private class Fixture(
        val clock: MutableClock = MutableClock()
    ) {
        val host = mockk<Host> {
            every { cardanoCliPath } returns "cli"
            every { nodeHomePath } returns "/node"
        }
        val node = mockk<Node> { every { name } returns "relay" }
        val eras = mockk<CardanoRepository> {
            every { networkKey(node) } returns "test-network"
            every { networkArguments(node) } returns listOf("--testnet-magic", "164")
        }
        val jdbc = mockk<org.springframework.jdbc.core.JdbcTemplate>(relaxed = true)
        val refresh = MutableStateFlow<Long?>(null)
        val ledger = LedgerDao(eras, ObjectMapper(), jdbc, refresh, clock)
    }

    private fun transaction(
        input: Utxo,
        coin: Long,
        era: String
    ): Pair<String, String> {
        val body = F.map(
            listOf(
                F.integer(0) to F.array(F.input(input.hash.hexToByteArray(), input.ix.toInt())),
                F.integer(1) to F.array(F.output(coin = coin)),
                F.integer(2) to F.integer(200_000)
            )
        )
        val hex = (
            if (era == "dijkstra") {
                F.array(body, F.map(emptyList()), byteArrayOf(0xf6.toByte()))
            } else {
                F.array(body, F.map(emptyList()), byteArrayOf(0xf5.toByte()), byteArrayOf(0xf6.toByte()))
            }
        ).toHexString()
        return SubmittedTransactionDecoder.decodeSubmitted(hex, era).id to """{"cborHex":"$hex"}"""
    }

    @Test
    fun `accepted change replaces inputs until confirmation in both transaction encodings`() {
        for (era in listOf("conway", "dijkstra")) {
            val f = Fixture()
            val (id, envelope) = transaction(root, 9_800_000, era)
            val change = root.copy(hash = id, lovelace = BigInteger.valueOf(9_800_000))
            assertEquals(listOf(root), f.ledger.liveUtxos("test-network", address, listOf(root)))
            f.ledger.recordSubmitted(f.host, f.node, era, id, envelope)
            assertEquals(listOf(change), f.ledger.liveUtxos("test-network", address, listOf(root)))
            assertEquals(listOf(change), f.ledger.liveUtxos("test-network", address, listOf(change)))
            assertEquals(listOf(root), f.ledger.liveUtxos("another-network", address, listOf(root)))
            f.ledger.confirmed("test-network", BigInteger.TEN, listOf(id))
            assertEquals(listOf(change), f.ledger.liveUtxos("test-network", address, listOf(change)))
            assertEquals(emptyList<Utxo>(), f.ledger.liveUtxos("test-network", address, emptyList()))
            val restarted = LedgerDao(f.eras, ObjectMapper(), f.jdbc, MutableStateFlow(null))
            assertEquals(listOf(root), restarted.liveUtxos("test-network", address, listOf(root)))
        }
    }

    @Test
    fun `chained accepted change is not counted twice and rollback replays only acknowledged transactions`() {
        val f = Fixture()
        val (first, firstEnvelope) = transaction(root, 9_800_000, "dijkstra")
        val firstChange = root.copy(hash = first, lovelace = BigInteger.valueOf(9_800_000))
        val (second, secondEnvelope) = transaction(firstChange, 9_600_000, "dijkstra")
        val secondChange = root.copy(hash = second, lovelace = BigInteger.valueOf(9_600_000))
        f.ledger.recordSubmitted(f.host, f.node, "dijkstra", first, firstEnvelope)
        f.ledger.recordSubmitted(f.host, f.node, "dijkstra", second, secondEnvelope)
        assertEquals(listOf(secondChange), f.ledger.liveUtxos("test-network", address, listOf(root)))
        f.ledger.confirmed("test-network", BigInteger.TEN, listOf(first, second))
        val replayed = mutableListOf<String>()
        mockkConstructor(HostConnection::class)
        try {
            every { anyConstructed<HostConnection>().commandWriteFile(any(), any()) } answers {
                replayed += secondArg<String>()
                ""
            }
            every { anyConstructed<HostConnection>().commandArgs(any()) } returns ""
            f.ledger.rollback("another-network", BigInteger.ZERO)
            assertTrue(replayed.isEmpty())
            f.ledger.rollback("test-network", BigInteger.ONE)
            assertEquals(listOf(firstEnvelope, secondEnvelope), replayed)
            assertEquals(listOf(secondChange), f.ledger.liveUtxos("test-network", address, listOf(root)))
        } finally {
            unmockkConstructor(HostConnection::class)
        }
    }

    @Test
    fun `readers and confirmations finish under 1ms with zero BLOCKED threads during 1500ms submission hold`() {
        val f = Fixture()
        val (pendingId, pendingEnvelope) = transaction(root, 9_800_000, "dijkstra")
        val pendingChange = root.copy(hash = pendingId, lovelace = BigInteger.valueOf(9_800_000))
        f.ledger.recordSubmitted(f.host, f.node, "dijkstra", pendingId, pendingEnvelope)

        // Warm up JIT before measured contention window
        repeat(200) {
            f.ledger.liveUtxos("test-network", address, listOf(root))
            f.ledger.pendingOutput("test-network", pendingId, 0)
            f.ledger.confirmed("test-network", BigInteger.ONE, listOf("ff".repeat(32)))
        }

        val holdStarted = CountDownLatch(1)
        val holdActive = AtomicBoolean(true)
        val blockedStatesObserved = Collections.synchronizedList(mutableListOf<String>())
        val liveLatenciesNs = Collections.synchronizedList(mutableListOf<Long>())
        val pendingLatenciesNs = Collections.synchronizedList(mutableListOf<Long>())
        val confirmedLatenciesNs = Collections.synchronizedList(mutableListOf<Long>())
        val readerThreads = Collections.synchronizedList(mutableListOf<Thread>())

        val executor = Executors.newFixedThreadPool(6)
        try {
            val holder =
                executor.submit {
                    f.ledger.withSubmissionLock("test-network") {
                        holdStarted.countDown()
                        Thread.sleep(1_500)
                    }
                    holdActive.set(false)
                }
            assertTrue(holdStarted.await(5, TimeUnit.SECONDS))

            val crossNetworkStartNs = System.nanoTime()
            val crossNetworkResult =
                executor
                    .submit<String> {
                        f.ledger.withSubmissionLock("another-network") { "ok" }
                    }.get(1, TimeUnit.SECONDS)
            val crossNetworkElapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - crossNetworkStartNs)
            assertEquals("ok", crossNetworkResult)
            assertTrue(crossNetworkElapsedMs < 200, "Cross-network submission lock took ${crossNetworkElapsedMs}ms")

            val readersStarted = CountDownLatch(3)
            val liveReader =
                executor.submit {
                    readerThreads += Thread.currentThread()
                    readersStarted.countDown()
                    while (holdActive.get()) {
                        val t0 = System.nanoTime()
                        val utxos = f.ledger.liveUtxos("test-network", address, listOf(root))
                        liveLatenciesNs += (System.nanoTime() - t0)
                        assertEquals(listOf(pendingChange), utxos)
                    }
                }
            val pendingReader =
                executor.submit {
                    readerThreads += Thread.currentThread()
                    readersStarted.countDown()
                    while (holdActive.get()) {
                        val t0 = System.nanoTime()
                        val out = f.ledger.pendingOutput("test-network", pendingId, 0)
                        pendingLatenciesNs += (System.nanoTime() - t0)
                        assertNotNull(out)
                    }
                }
            val confirmWriter =
                executor.submit {
                    readerThreads += Thread.currentThread()
                    readersStarted.countDown()
                    while (holdActive.get()) {
                        val t0 = System.nanoTime()
                        f.ledger.confirmed("test-network", BigInteger.ONE, listOf("ff".repeat(32)))
                        confirmedLatenciesNs += (System.nanoTime() - t0)
                    }
                }

            assertTrue(readersStarted.await(5, TimeUnit.SECONDS))
            val sampler =
                executor.submit {
                    while (holdActive.get()) {
                        for (t in readerThreads.toList()) {
                            if (t.state == Thread.State.BLOCKED) {
                                blockedStatesObserved += "${t.name}:${t.state}"
                            }
                        }
                        Thread.sleep(1)
                    }
                }

            holder.get(5, TimeUnit.SECONDS)
            liveReader.get(5, TimeUnit.SECONDS)
            pendingReader.get(5, TimeUnit.SECONDS)
            confirmWriter.get(5, TimeUnit.SECONDS)
            sampler.get(5, TimeUnit.SECONDS)

            assertTrue(blockedStatesObserved.isEmpty(), "Expected zero BLOCKED reader threads, got $blockedStatesObserved")
            assertTrue(liveLatenciesNs.isNotEmpty() && pendingLatenciesNs.isNotEmpty() && confirmedLatenciesNs.isNotEmpty())

            fun p99Ns(samples: List<Long>): Long {
                val sorted = samples.sorted()
                val idx = ((sorted.size - 1) * 99) / 100
                return sorted[idx]
            }

            val oneMsNs = TimeUnit.MILLISECONDS.toNanos(1)
            assertTrue(p99Ns(liveLatenciesNs) < oneMsNs, "liveUtxos p99=${p99Ns(liveLatenciesNs)}ns exceeded 1ms")
            assertTrue(p99Ns(pendingLatenciesNs) < oneMsNs, "pendingOutput p99=${p99Ns(pendingLatenciesNs)}ns exceeded 1ms")
            assertTrue(p99Ns(confirmedLatenciesNs) < oneMsNs, "confirmed p99=${p99Ns(confirmedLatenciesNs)}ns exceeded 1ms")
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `rollback replays in order without blocking readers and skips concurrently confirmed entries`() {
        val f = Fixture()
        val (tx1, env1) = transaction(root, 9_800_000, "dijkstra")
        val change1 = root.copy(hash = tx1, lovelace = BigInteger.valueOf(9_800_000))
        val (tx2, env2) = transaction(change1, 9_600_000, "dijkstra")
        val change2 = root.copy(hash = tx2, lovelace = BigInteger.valueOf(9_600_000))
        val (tx3, env3) = transaction(change2, 9_400_000, "dijkstra")
        val change3 = root.copy(hash = tx3, lovelace = BigInteger.valueOf(9_400_000))

        f.ledger.recordSubmitted(f.host, f.node, "dijkstra", tx1, env1)
        f.ledger.recordSubmitted(f.host, f.node, "dijkstra", tx2, env2)
        f.ledger.recordSubmitted(f.host, f.node, "dijkstra", tx3, env3)
        f.ledger.confirmed("test-network", BigInteger.TEN, listOf(tx1, tx2, tx3))

        // Warm up reader/confirmed paths
        repeat(100) {
            f.ledger.liveUtxos("another-network", address, listOf(root))
            f.ledger.confirmed("another-network", BigInteger.TEN, listOf("aa".repeat(32)))
        }

        val firstReplayStarted = CountDownLatch(1)
        val allowFirstReplayContinue = CountDownLatch(1)
        val replayed = Collections.synchronizedList(mutableListOf<String>())
        val executor = Executors.newSingleThreadExecutor()
        mockkConstructor(HostConnection::class)
        try {
            every { anyConstructed<HostConnection>().commandWriteFile(any(), any()) } answers {
                val env = secondArg<String>()
                replayed += env
                if (env == env1) {
                    firstReplayStarted.countDown()
                    assertTrue(allowFirstReplayContinue.await(5, TimeUnit.SECONDS))
                }
                ""
            }
            every { anyConstructed<HostConnection>().commandArgs(any()) } returns ""

            val rollbackFuture = executor.submit { f.ledger.rollback("test-network", BigInteger.ONE) }
            assertTrue(firstReplayStarted.await(5, TimeUnit.SECONDS))

            val oneMsNs = TimeUnit.MILLISECONDS.toNanos(1)
            val crossLiveSamples =
                (1..50)
                    .map {
                        val t0 = System.nanoTime()
                        assertEquals(listOf(root), f.ledger.liveUtxos("another-network", address, listOf(root)))
                        System.nanoTime() - t0
                    }.sorted()
            val crossConfirmSamples =
                (1..50)
                    .map {
                        val t0 = System.nanoTime()
                        f.ledger.confirmed("another-network", BigInteger.TEN, listOf("bb".repeat(32)))
                        System.nanoTime() - t0
                    }.sorted()
            assertTrue(crossLiveSamples[crossLiveSamples.size / 2] < oneMsNs)
            assertTrue(crossConfirmSamples[crossConfirmSamples.size / 2] < oneMsNs)

            // Confirm tx1 and tx2 while tx1 replay is still in progress; tx2 must be skipped when replay advances.
            f.ledger.confirmed("test-network", BigInteger.valueOf(20), listOf(tx1, tx2))
            allowFirstReplayContinue.countDown()
            rollbackFuture.get(5, TimeUnit.SECONDS)

            assertEquals(listOf(env1, env3), replayed)
            assertEquals(listOf(change3), f.ledger.liveUtxos("test-network", address, listOf(change2)))
        } finally {
            unmockkConstructor(HostConnection::class)
            executor.shutdownNow()
        }
    }

    @Test
    fun `expired entries are filtered under read lock and pruned with excess entries on write`() {
        val f = Fixture()
        val (firstId, firstEnvelope) = transaction(root, 9_800_000, "dijkstra")
        val firstChange = root.copy(hash = firstId, lovelace = BigInteger.valueOf(9_800_000))
        f.ledger.recordSubmitted(f.host, f.node, "dijkstra", firstId, firstEnvelope)

        f.clock.advanceSeconds(86_400)
        assertEquals(listOf(firstChange), f.ledger.liveUtxos("test-network", address, listOf(root)))
        assertNotNull(f.ledger.pendingOutput("test-network", firstId, 0))

        f.clock.advanceSeconds(1)
        assertEquals(listOf(root), f.ledger.liveUtxos("test-network", address, listOf(root)))
        assertNull(f.ledger.pendingOutput("test-network", firstId, 0))

        // Insert 105 fresh entries and verify oldest 5 are pruned (keeping max 100)
        val ids =
            (1..105).map { i ->
                val input = Utxo(i.toString(16).padStart(64, '0'), 0, BigInteger.valueOf(5_000_000L + i), emptyList())
                val (txId, env) = transaction(input, 4_800_000L + i, "dijkstra")
                f.ledger.recordSubmitted(f.host, f.node, "dijkstra", txId, env)
                txId
            }
        ids.take(5).forEach { evicted ->
            assertNull(f.ledger.pendingOutput("test-network", evicted, 0))
        }
        ids.drop(5).forEach { retained ->
            assertNotNull(f.ledger.pendingOutput("test-network", retained, 0))
        }
    }

    @Test
    fun `recordSubmitted releases state write lock before jdbc history write`() {
        val f = Fixture()
        val (txId, envelope) = transaction(root, 9_800_000, "dijkstra")
        val change = root.copy(hash = txId, lovelace = BigInteger.valueOf(9_800_000))
        val inJdbc = CountDownLatch(1)
        val releaseJdbc = CountDownLatch(1)
        every { f.jdbc.update(any<String>(), any<String>(), any<String>()) } answers {
            inJdbc.countDown()
            assertTrue(releaseJdbc.await(5, TimeUnit.SECONDS))
            1
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit { f.ledger.recordSubmitted(f.host, f.node, "dijkstra", txId, envelope) }
            assertTrue(inJdbc.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(change), f.ledger.liveUtxos("test-network", address, listOf(root)))
            assertNotNull(f.ledger.pendingOutput("test-network", txId, 0))
            assertNull(f.refresh.value)
            releaseJdbc.countDown()
            future.get(5, TimeUnit.SECONDS)
            assertEquals(1L, f.refresh.value)
        } finally {
            executor.shutdownNow()
        }
    }
}
