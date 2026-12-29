package com.swiftmako.jormanager.controllers.utils

import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.WalletEntry
import com.swiftmako.jormanager.jackson.JorManagerJackson
import com.swiftmako.jormanager.jackson.QueryUtxoParser
import com.swiftmako.jormanager.model.ChainPoint
import com.swiftmako.jormanager.model.ChainReadState
import com.swiftmako.jormanager.model.Utxo
import com.swiftmako.jormanager.repositories.*
import com.swiftmako.jormanager.services.ChainIngestionCoordinator
import io.mockk.*
import java.io.IOException
import java.math.BigInteger
import java.util.Optional
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder
import org.springframework.security.crypto.codec.Hex
import org.springframework.security.crypto.codec.Utf8
import org.springframework.security.crypto.encrypt.AesGcmBytesEncryptor

class WalletUtilsTest {
    private class Fixture {
        val host = mockk<Host> {
            every { id } returns 1L
            every { nodeHomePath } returns "/node"
            every { cardanoCliPath } returns "cardano-cli"
        }
        val node = mockk<Node> {
            every { hostId } returns 1L
            every { name } returns "default"
        }
        val entries = listOf(
            WalletEntry(
                101,
                "funds",
                "payment",
                "payment-address",
                paymentSkey = File(name = "payment.skey", content = "encrypted")
            )
        )
        val wallets = mockk<WalletRepository> { every { findAllNotDeleted() } returns entries }
        val cardano = mockk<CardanoRepository> { every { networkKey(node) } returns "network" }
        val jsonMapper = JorManagerJackson.createJsonMapper()
        val ledger = LedgerDao(cardano, jsonMapper, mockk(relaxed = true), MutableStateFlow(null))
        val files = mockk<FileRepository>()
        val encoder = mockk<Argon2PasswordEncoder>()
        val coordinator = mockk<ChainIngestionCoordinator> {
            val syncing = ChainReadState("network", "syncing", null, null, null, false, "1")
            every { status(any()) } returns syncing
            every { walletIndexState(any()) } returns ChainIngestionCoordinator.WalletIndexState(syncing, null)
        }
        val utils = WalletUtils(
            hostRepository = mockk { every { findById(1L) } returns Optional.of(host) },
            nodeRepository = mockk { every { findDefault() } returns node },
            walletRepository = wallets,
            fileRepository = files,
            argon2PasswordEncoder = encoder,
            spendingPasswordHash = "hash",
            jsonMapper = jsonMapper,
            queryUtxoParser = QueryUtxoParser(),
            chainIngestionCoordinator = coordinator,
            ledgerDao = ledger,
            cardanoRepository = cardano,
        )
    }

    @Test
    fun `node balance is exact and independent of authorization records`() =
        runBlocking {
            val f = Fixture()
            val amount = BigInteger("18446744073709551615")
            mockkConstructor(HostConnection::class)
            try {
                every { anyConstructed<HostConnection>().commandArgs(any()) } returns
                    """{"${"ab".repeat(32)}#0":{"value":{"lovelace":$amount}},"${"cd".repeat(32)}#1":{"value":{"lovelace":7}}}"""
                val item = f.utils.getWalletItems("--mainnet", "dijkstra").single()
                assertEquals(amount + BigInteger.valueOf(7), item.paymentAddrLovelace)
                assertEquals(2L, item.paymentAddrUtxoCount)
                assertEquals("funds", item.name)
            } finally {
                unmockkConstructor(HostConnection::class)
            }
        }

    @Test
    fun `failed query is not presented as an empty account`() =
        runBlocking<Unit> {
            val f = Fixture()
            mockkConstructor(HostConnection::class)
            try {
                every { anyConstructed<HostConnection>().commandArgs(any()) } throws IOException("node offline")
                assertThrows<IOException> { f.utils.getWalletItems("--mainnet", "dijkstra") }
            } finally {
                unmockkConstructor(HostConnection::class)
            }
        }

    @Test
    fun `invalid reference script size fails closed`() {
        val f = Fixture()
        val connection = mockk<HostConnection> {
            every { commandArgs(any()) } returns "Reference inputs scripts size is -1 bytes."
        }
        assertThrows<IOException> {
            f.utils.queryReferenceScriptSize(
                f.host,
                connection,
                "--mainnet",
                "--socket-path /node/default/db/socket",
                "conway",
                listOf(Utxo("hash", 0, BigInteger.ONE, emptyList()))
            )
        }
    }

    @Test
    fun `empty saved wallet needs no node query`() =
        runBlocking {
            val f = Fixture()
            every { f.wallets.findAllNotDeleted() } returns emptyList()
            assertEquals(emptyList<Any>(), f.utils.getWalletItems("--mainnet", "dijkstra"))
        }

    @Test
    fun `legacy wallet key is migrated to current encryption when read`() {
        val password = "compatibility-password"
        val cleartext = """{"type":"PaymentSigningKeyShelley_ed25519","cborHex":"deadbeef"}"""
        val legacyFile = File(
            name = "payment.skey",
            content =
                "000102030405060708090a0b0c0d0e0f6a3c09e6bec9ee57bdf6ad1a34954615" +
                    "c56248020ec947b6ef5bff2b34f485d645c276912001b5dd2d14117b121773e2" +
                    "49b0562d6d20e412288c55dba35a612dfbd8b0c37d11ace443e5431c3944771a"
        )
        val f = Fixture()
        lateinit var migrated: File
        every { f.files.save(any()) } answers { firstArg<File>().also { migrated = it } }
        every { f.encoder.matches(password, "hash") } returns true
        assertEquals(cleartext, f.utils.getSKeyContent(legacyFile, password))
        val current = AesGcmBytesEncryptor.withPassword(password, WalletUtils.S).build()
        assertEquals(cleartext, Utf8.decode(current.decrypt(Hex.decode(migrated.content))))
        assertEquals(cleartext, f.utils.getSKeyContent(migrated, password))
        verify(exactly = 1) { f.files.save(any()) }
    }

    @Test
    fun `indexed UTxO fast-path skips CLI UTxO scan when index matches live node tip`() {
        val f = Fixture()
        val tipPoint = ChainPoint("12345", "ab".repeat(32))
        val readyState = ChainReadState("network", "complete", null, tipPoint, tipPoint, true, "2")
        every { f.coordinator.walletIndexState("network") } returns ChainIngestionCoordinator.WalletIndexState(readyState, 500L)
        val indexedUtxo = Utxo("11".repeat(32), 0, BigInteger.valueOf(5_000_000L), emptyList())
        val connection = mockk<HostConnection> {
            every { commandArgs(match { "tip" in it }) } returns """{"era":"Dijkstra","block":500,"hash":"${tipPoint.hash}","slot":12345}"""
        }
        mockkObject(LedgerRepository)
        try {
            every { LedgerRepository.queryUtxos("network", setOf("payment-address")) } returns mapOf("payment-address" to listOf(indexedUtxo))
            val result = f.utils.getUtxos(f.host, connection, "--mainnet", "--socket-path /node/default/db/socket", "dijkstra", "payment-address")
            assertEquals(listOf(indexedUtxo), result)
            verify(exactly = 0) { connection.commandArgs(match { "utxo" in it }) }
        } finally {
            unmockkObject(LedgerRepository)
        }
    }

    @Test
    fun `indexed UTxO fast-path tolerates being 1 block behind tip and falls back at 2 blocks behind`() {
        val f = Fixture()
        val completePoint = ChainPoint("12345", "ab".repeat(32))
        val observedPoint = ChainPoint("12365", "cd".repeat(32))
        val followingState = ChainReadState("network", "syncing", "Following adopted chain", observedPoint, completePoint, true, "2")
        every { f.coordinator.walletIndexState("network") } returns ChainIngestionCoordinator.WalletIndexState(followingState, 500L)
        val indexedUtxo = Utxo("11".repeat(32), 0, BigInteger.valueOf(5_000_000L), emptyList())
        val cliUtxoHash = "22".repeat(32)
        val connection = mockk<HostConnection> {
            every { commandArgs(match { "tip" in it }) } returnsMany
                listOf(
                    """{"era":"dijkstra","block":501,"hash":"${observedPoint.hash}","slot":12365}""",
                    """{"era":"dijkstra","block":502,"hash":"${"ef".repeat(32)}","slot":12385}""",
                )
            every { commandArgs(match { "utxo" in it }) } returns """{"$cliUtxoHash#0":{"value":{"lovelace":9000000}}}"""
        }
        mockkObject(LedgerRepository)
        try {
            every { LedgerRepository.queryUtxos("network", setOf("payment-address")) } returns mapOf("payment-address" to listOf(indexedUtxo))

            // 1 block behind tip -> uses indexed PostgreSQL UTxOs without calling CLI query utxo
            val oneBehind = f.utils.getUtxos(f.host, connection, "--mainnet", "--socket-path /node/default/db/socket", "dijkstra", "payment-address")
            assertEquals(listOf(indexedUtxo), oneBehind)
            verify(exactly = 0) { connection.commandArgs(match { "utxo" in it }) }

            // 2 blocks behind tip -> falls back to CLI query utxo
            val twoBehind = f.utils.getUtxos(f.host, connection, "--mainnet", "--socket-path /node/default/db/socket", "dijkstra", "payment-address")
            assertEquals(listOf(Utxo(cliUtxoHash, 0, BigInteger.valueOf(9_000_000L), emptyList())), twoBehind)
            verify(exactly = 1) { connection.commandArgs(match { "utxo" in it }) }
        } finally {
            unmockkObject(LedgerRepository)
        }
    }

    @Test
    fun `25-wallet refresh during sync and at 2-block lag batches query utxo and deduplicates stake queries`() =
        runBlocking {
            val f = Fixture()
            val key = File(name = "payment.skey", content = "encrypted")
            val entries25 =
                (0 until 25).map { idx ->
                    val rawAddrBytes = byteArrayOf(0x61) + ByteArray(28) { (idx + 1).toByte() }
                    val canonicalBech32 = LedgerRepository.addressText(rawAddrBytes)
                    val paymentAddr = if (idx % 3 == 0) canonicalBech32.uppercase() else canonicalBech32
                    val type =
                        when {
                            idx < 5 -> "payment"
                            idx % 2 == 0 -> "stake"
                            else -> "pledge"
                        }
                    val stakingAddr = if (type == "payment") null else "stake1u_shared_${idx % 6}"
                    WalletEntry(
                        id = (idx + 1).toLong(),
                        name = "wallet-$idx",
                        type = type,
                        paymentAddr = paymentAddr,
                        paymentSkey = if (type != "pledge") key else null,
                        stakingAddr = stakingAddr,
                    )
                }
            every { f.wallets.findAllNotDeleted() } returns entries25

            val utxoJsonEntries =
                entries25.mapIndexed { idx, _ ->
                    val rawAddrBytes = byteArrayOf(0x61) + ByteArray(28) { (idx + 1).toByte() }
                    val addressField =
                        if (idx % 2 == 0) {
                            rawAddrBytes.joinToString("") { "%02x".format(it) }
                        } else {
                            LedgerRepository.addressText(rawAddrBytes)
                        }
                    val txHash = "%02x".format(idx + 1).repeat(32)
                    val lovelace = (idx + 1) * 1_000_000L
                    """"$txHash#0":{"address":"$addressField","value":{"lovelace":$lovelace}}"""
                }
            val batchedUtxoJson = "{${utxoJsonEntries.joinToString(",")}}"

            val cliCommands = CopyOnWriteArrayList<List<String>>()
            val connection = mockk<HostConnection> {
                every { commandArgs(any()) } answers {
                    val args = firstArg<List<String>>()
                    cliCommands += args
                    when {
                        "utxo" in args -> batchedUtxoJson
                        "stake-address-info" in args -> {
                            val addr = args[args.indexOf("--address") + 1]
                            val groupIdx = addr.substringAfterLast('_').toInt()
                            if (groupIdx == 5) "[]" else """[{"address":"$addr","rewardAccountBalance":${(groupIdx + 1) * 500_000L}}]"""
                        }
                        "tip" in args -> """{"era":"Dijkstra","block":502,"hash":"${"ef".repeat(32)}","slot":12385}"""
                        else -> error("Unexpected CLI command: $args")
                    }
                }
            }

            // Case 1: During sync (walletReady = false) -> 0 query tip, 1 multi-address query utxo, 6 deduplicated stake queries
            val syncItems = f.utils.getWalletItems("--mainnet", "dijkstra", f.node, f.host, connection)
            assertEquals(25, syncItems.size)
            assertEquals(0, cliCommands.count { "tip" in it })
            val syncUtxoCalls = cliCommands.filter { "utxo" in it }
            assertEquals(1, syncUtxoCalls.size)
            assertEquals(25, syncUtxoCalls.single().count { it == "--address" })
            assertEquals(6, cliCommands.count { "stake-address-info" in it })
            verify(exactly = 1) { f.cardano.networkKey(f.node) }

            entries25.forEachIndexed { idx, entry ->
                val item = syncItems[idx]
                assertEquals(entry.id, item.id)
                assertEquals(BigInteger.valueOf((idx + 1) * 1_000_000L), item.paymentAddrLovelace)
                assertEquals(1L, item.paymentAddrUtxoCount)
                if (entry.type == "payment") {
                    assertEquals(false, item.stakingAddrRegistered)
                    assertEquals(BigInteger.ZERO, item.stakingAddrLovelace)
                } else {
                    val groupIdx = idx % 6
                    assertEquals(groupIdx != 5, item.stakingAddrRegistered)
                    val expectedReward = if (groupIdx == 5) BigInteger.ZERO else BigInteger.valueOf((groupIdx + 1) * 500_000L)
                    assertEquals(expectedReward, item.stakingAddrLovelace)
                }
            }

            // Case 2: Wallet-ready at 2-block lag -> 1 query tip total (0 per-wallet query tip), 1 multi-address query utxo
            cliCommands.clear()
            val completePoint = ChainPoint("12345", "ab".repeat(32))
            val observedPoint = ChainPoint("12385", "ef".repeat(32))
            val laggingReadyState = ChainReadState("network", "syncing", "Following adopted chain", observedPoint, completePoint, true, "3")
            every { f.coordinator.walletIndexState("network") } returns ChainIngestionCoordinator.WalletIndexState(laggingReadyState, 500L)

            val lagItems = f.utils.getWalletItems("--mainnet", "dijkstra", f.node, f.host, connection)
            assertEquals(syncItems, lagItems)
            assertEquals(1, cliCommands.count { "tip" in it })
            assertEquals(1, cliCommands.count { "utxo" in it })
            assertEquals(6, cliCommands.count { "stake-address-info" in it })
        }

    @Test
    fun `stake-address-info concurrency is bounded to 4 and fails closed on CLI failure`() =
        runBlocking {
            val f = Fixture()
            val stakeAddresses = (1..24).map { "stake1u_distinct_${it % 12}" }
            val active = AtomicInteger(0)
            val maxActive = AtomicInteger(0)
            val totalInvocations = AtomicInteger(0)
            val connection = mockk<HostConnection> {
                every { commandArgs(match { "stake-address-info" in it }) } answers {
                    val args = firstArg<List<String>>()
                    val addr = args[args.indexOf("--address") + 1]
                    totalInvocations.incrementAndGet()
                    val current = active.incrementAndGet()
                    maxActive.accumulateAndGet(current, ::maxOf)
                    try {
                        Thread.sleep(35L)
                        """[{"address":"$addr","rewardAccountBalance":10}]"""
                    } finally {
                        active.decrementAndGet()
                    }
                }
            }

            val result =
                f.utils.getStakeAddressInfoByAddress(
                    f.host,
                    connection,
                    "--mainnet",
                    "--socket-path /node/default/db/socket",
                    "dijkstra",
                    stakeAddresses,
                )
            assertEquals(12, result.size)
            assertEquals(12, totalInvocations.get())
            assertTrue(maxActive.get() in 2..WalletUtils.STAKE_QUERY_CONCURRENCY, "Expected bounded concurrency in 2..4, got ${maxActive.get()}")

            val failingConnection = mockk<HostConnection> {
                every { commandArgs(match { "stake-address-info" in it }) } answers {
                    val args = firstArg<List<String>>()
                    val addr = args[args.indexOf("--address") + 1]
                    if (addr.endsWith("_3")) throw IOException("stake query failed")
                    """[{"address":"$addr","rewardAccountBalance":10}]"""
                }
            }
            assertThrows<IOException> {
                f.utils.getStakeAddressInfoByAddress(
                    f.host,
                    failingConnection,
                    "--mainnet",
                    "--socket-path /node/default/db/socket",
                    "dijkstra",
                    stakeAddresses,
                )
            }
            Unit
        }

    @Test
    fun `getWalletItems with allowCliFallback false skips CLI queries during sync and returns saved metadata`() =
        runBlocking {
            val f = Fixture()
            val stakeEntry =
                WalletEntry(
                    id = 202,
                    name = "pool-owner",
                    type = "stake",
                    paymentAddr = "addr_test1q_owner",
                    paymentSkey = File(name = "owner.skey", content = "encrypted"),
                    stakingAddr = "stake_test1u_owner",
                )
            every { f.wallets.findAllNotDeleted() } returns listOf(f.entries.single(), stakeEntry)
            val connection = mockk<HostConnection>()

            val items =
                f.utils.getWalletItems(
                    magicString = "--testnet-magic 1",
                    era = "conway",
                    node = f.node,
                    host = f.host,
                    connection = connection,
                    allowCliFallback = false,
                )

            assertEquals(2, items.size)
            assertEquals("funds", items[0].name)
            assertEquals(null, items[0].paymentAddrLovelace)
            assertEquals(null, items[0].paymentAddrUtxoCount)
            assertEquals(null, items[0].nativeAssetMap)
            assertEquals("pool-owner", items[1].name)
            assertEquals("stake_test1u_owner", items[1].stakingAddr)
            assertEquals(null, items[1].stakingAddrRegistered)
            assertEquals(null, items[1].stakingAddrLovelace)
            verify(exactly = 0) { connection.commandArgs(any()) }
        }
}
