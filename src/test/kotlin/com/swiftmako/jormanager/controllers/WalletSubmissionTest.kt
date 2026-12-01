package com.swiftmako.jormanager.controllers

import com.squareup.moshi.JsonAdapter
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.*
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.*
import com.swiftmako.jormanager.nodeclient.protocols.fixtures.CatchupFixtures as F
import com.swiftmako.jormanager.repositories.*
import com.swiftmako.jormanager.services.SubmittedTransactionDecoder
import com.swiftmako.jormanager.services.WalletTransactionBuilder
import com.swiftmako.jormanager.utils.Bech32
import io.mockk.*
import java.math.BigInteger
import java.util.Collections
import java.util.Optional
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import tools.jackson.module.kotlin.jacksonObjectMapper

class WalletSubmissionTest {
    private fun n(value: Long) = BigInteger.valueOf(value)

    private inner class Fixture(
        val era: String,
        extraFunds: List<Utxo> = emptyList(),
    ) {
        val json = jacksonObjectMapper()
        val wallets = mockk<WalletUtils>()
        val accounts = mockk<WalletRepository>()
        val files = mockk<FileRepository>()
        val nodes = mockk<NodeRepository>()
        val hosts = mockk<HostRepository>()
        val tip = mockk<JsonAdapter<QueryTip>>()
        val genesis = mockk<JsonAdapter<GenesisShelley>>()
        val eras = mockk<CardanoRepository>()
        val parameters = mockk<ProtocolParametersRepository>()
        val node = mockk<Node>(relaxed = true)
        val host = mockk<Host>(relaxed = true)
        val key = File(1, "key", "encrypted")
        val fundsAddress = Bech32.encode("addr_test", F.address)
        val stakeAddress = Bech32.encode("addr_test", byteArrayOf(0x60) + ByteArray(28) { 0x22 })
        val funds = WalletEntry(1, "funds", "payment", fundsAddress, paymentSkey = key)
        val stake = WalletEntry(2, "stake", "stake", stakeAddress, paymentSkey = key, stakingAddr = "stake-address", stakingSkey = key, stakingVkey = key)
        val roots = mapOf(
            fundsAddress to (listOf(Utxo("11".repeat(32), 0, n(10_000_000), emptyList())) + extraFunds),
            stakeAddress to listOf(Utxo("22".repeat(32), 0, n(5_000_000), emptyList())),
        )
        val ledger = LedgerDao(eras, json, mockk(relaxed = true), MutableStateFlow(null))
        var envelope = ""
        var id = ""
        var reject = false
        var registered = false
        val commands: MutableList<List<String>> = Collections.synchronizedList(mutableListOf())
        val controller: WalletController

        init {
            every { node.hostId } returns 1
            every { node.genesisShelleyFileId } returns 1
            every { node.name } returns "node"
            every { host.cardanoCliPath } returns "cli"
            every { host.nodeHomePath } returns "/node"
            every { nodes.findDefault() } returns node
            every { hosts.findById(1) } returns Optional.of(host)
            every { files.findById(1) } returns Optional.of(key)
            every { accounts.findById(1) } returns Optional.of(funds)
            every { accounts.findById(2) } returns Optional.of(stake)
            every { genesis.fromJson(any<String>()) } returns mockk<GenesisShelley> { every { networkId } returns "mainnet" }
            every { tip.fromJson(any<String>()) } returns QueryTip(era, slot = 100)
            every { eras.getEra(any(), any(), any(), any()) } returns era
            every { eras.networkKey(node) } returns "network"
            every { parameters.query(any(), any(), any(), any(), any(), any()) } returns
                """{"maxTxSize":16384,"maxValueSize":5000,"stakeAddressDeposit":2000000,"protocolVersion":{"major":12,"minor":0}}"""
            every { wallets.isValidSpendingPassword("secret") } returns true
            every { wallets.getUtxos(any(), any(), any(), any(), any(), any()) } answers {
                val address = arg<String>(5)
                ledger.liveUtxos("network", address, roots.getValue(address))
            }
            every { wallets.getStakeAddressInfo(any(), any(), any(), any(), any(), any()) } answers {
                if (registered) listOf(StakeAddressInfo("stake-address", stakeAddressDeposit = n(2_000_000))) else emptyList()
            }
            every { wallets.queryReferenceScriptSize(any(), any(), any(), any(), any(), any()) } returns 0
            every { wallets.getSKeyContent(key, "secret") } returns "signing-key"
            val protocolAdapter = mockk<JsonAdapter<ProtocolParameters>> {
                every { fromJson(any<String>()) } returns ProtocolParameters.conwayDefaults()
            }
            controller = WalletController(wallets, accounts, files, nodes, hosts, tip, genesis, protocolAdapter, mockk(), eras, parameters, ledger, WalletTransactionBuilder(json, protocolAdapter), json)
        }

        fun balance(address: String) = ledger.liveUtxos("network", address, roots.getValue(address)).sumOf { it.lovelace }

        fun run(action: () -> Unit) {
            mockkConstructor(HostConnection::class)
            try {
                every { anyConstructed<HostConnection>().commandWriteFile(any(), any()) } returns ""
                every { anyConstructed<HostConnection>().commandWriteSecret(any(), any()) } just Runs
                every { anyConstructed<HostConnection>().commandReadFile(any()) } answers { envelope }
                every { anyConstructed<HostConnection>().commandArgs(any()) } answers {
                    val args = firstArg<List<String>>()
                    commands += args
                    when {
                        "calculate-min-required-utxo" in args -> "Lovelace 1000000"
                        "calculate-min-fee" in args -> "200000 Lovelace"
                        "txid" in args -> id
                        "submit" in args && reject -> throw IllegalStateException("node rejected registration")
                        "build-raw" in args -> {
                            val inputs = args.indices.filter { args[it] == "--tx-in" }.map {
                                val reference = args[it + 1].split('#')
                                F.input(reference[0].hexToByteArray(), reference[1].toInt())
                            }
                            val outputs = args.indices.filter { args[it] == "--tx-out" }.map {
                                val value = args[it + 1].split('+')
                                F.output(Bech32.decode(value[0]).bytes, value[1].toLong())
                            }
                            val body = F.map(
                                listOf(
                                    F.integer(0) to F.array(inputs),
                                    F.integer(1) to F.array(outputs),
                                    F.integer(2) to F.integer(args[args.indexOf("--fee") + 1].toLong())
                                )
                            )
                            val hex = (
                                if (era == "dijkstra") {
                                    F.array(body, F.map(emptyList()), byteArrayOf(0xf6.toByte()))
                                } else {
                                    F.array(body, F.map(emptyList()), byteArrayOf(0xf5.toByte()), byteArrayOf(0xf6.toByte()))
                                }
                            ).toHexString()
                            id = SubmittedTransactionDecoder.decodeSubmitted(hex, era).id
                            envelope = """{"cborHex":"$hex"}"""
                            ""
                        }
                        else -> "{}"
                    }
                }
                action()
            } finally {
                unmockkConstructor(HostConnection::class)
            }
        }
    }

    @Test fun registrationUsesEitherFeeAccountWithoutLockingRejectedFunds() {
        for (era in listOf("conway", "dijkstra")) {
            for (payer in listOf(1L, 2L)) {
                val f = Fixture(era)
                f.run {
                    val request = UpdateStakingAddressRequest(2, "secret", payer, true)
                    f.reject = true
                    assertTrue(f.controller.updateStakingAddress(request) is SocketResponse.Error)
                    assertEquals(n(10_000_000), f.balance(f.fundsAddress))
                    assertEquals(n(5_000_000), f.balance(f.stakeAddress))
                    f.reject = false
                    assertTrue(f.controller.updateStakingAddress(request) is SocketResponse.Success)
                    assertEquals(n(if (payer == 1L) 7_800_000 else 10_000_000), f.balance(f.fundsAddress))
                    assertEquals(n(if (payer == 2L) 2_800_000 else 5_000_000), f.balance(f.stakeAddress))
                    assertTrue(f.commands.any { "registration-certificate" in it && it[it.indexOf("--key-reg-deposit-amt") + 1] == "2000000" })
                }
            }
        }
    }

    @Test fun deregistrationRefundsRecordedDeposit() {
        val f = Fixture("dijkstra")
        f.registered = true
        f.run {
            assertTrue(f.controller.updateStakingAddress(UpdateStakingAddressRequest(2, "secret", 1, false)) is SocketResponse.Success)
            assertEquals(n(11_800_000), f.balance(f.fundsAddress))
        }
    }

    @Test fun acknowledgedSendUpdatesLiveChange() {
        val f = Fixture("dijkstra")
        f.run {
            val request = SubmitTransactionRequest(
                "secret",
                1,
                emptyList(),
                n(200_000),
                BigInteger.ZERO,
                listOf(ToAccount("ada", 2, "", n(1_000_000), null, BigInteger.ZERO)),
                false,
                null
            )
            assertTrue(f.controller.submitTransaction(request) is SocketResponse.Success)
            assertEquals(n(8_800_000), f.balance(f.fundsAddress))
            assertEquals(n(6_000_000), f.balance(f.stakeAddress))
        }
    }

    @Test
    fun stakingRegistrationPreservesTokenBearingInputWhenPureAdaIsSufficient() {
        val token = NativeAsset("01", "aa".repeat(28), BigInteger.ONE)
        val tokenInput = Utxo("33".repeat(32), 0, n(2_000_000), listOf(token))
        val f = Fixture("dijkstra", listOf(tokenInput))
        f.run {
            val response = f.controller.updateStakingAddress(UpdateStakingAddressRequest(2, "secret", 1, true))
            assertTrue(response is SocketResponse.Success)
            val remaining = f.ledger.liveUtxos("network", f.fundsAddress, f.roots.getValue(f.fundsAddress))
            assertTrue(tokenInput in remaining)
            assertEquals(n(9_800_000), f.balance(f.fundsAddress))
        }
    }

    @Test
    fun defragmentConsolidatesInputsIntoWalletChange() {
        val extraFunds = listOf(
            Utxo("33".repeat(32), 0, n(1_000_000), emptyList()),
            Utxo("44".repeat(32), 0, n(1_000_000), emptyList()),
        )
        val f = Fixture("dijkstra", extraFunds)
        f.run {
            val request = SubmitTransactionRequest(
                "secret",
                1,
                emptyList(),
                n(200_000),
                BigInteger.ZERO,
                listOf(ToAccount("ada", 1, "", n(11_800_000), 100, BigInteger.ZERO)),
                false,
                null,
                "DEFRAGMENT",
            )
            assertTrue(f.controller.submitTransaction(request) is SocketResponse.Success)
            val body = f.commands.last { "build-raw" in it }
            assertEquals(3, body.count { it == "--tx-in" })
            assertEquals(1, body.count { it == "--tx-out" })
            assertEquals(n(11_800_000), f.balance(f.fundsAddress))
        }
    }

    @Test fun decimalStringAmountsDeserializeExactly() {
        val request = jacksonObjectMapper().readValue("""{"spendingPassword":"secret","fromId":1,"txFee":"18446744073709551615","tokenKeepFee":"0","toAccounts":[{"currency":"ada","account":-1,"address":"destination","amount":"18446744073709551615","percent":null,"tokenFee":"0"}],"isClaim":false,"metadata":null}""", SubmitTransactionRequest::class.java)
        assertEquals(BigInteger("18446744073709551615"), request.txFee)
        assertEquals(request.txFee, request.toAccounts.single().amount)
    }

    @Test fun wrongPasswordDoesNotEnterSubmission() {
        val wallets = mockk<WalletUtils>()
        val ledger = mockk<LedgerDao>()
        every { wallets.isValidSpendingPassword("wrong") } returns false
        val controller = WalletController(
            wallets,
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            mockk(),
            ledger,
            mockk(),
            jacksonObjectMapper()
        )
        val request = SubmitTransactionRequest("wrong", 1, emptyList(), BigInteger.ZERO, BigInteger.ZERO, emptyList(), false, null)
        assertTrue(controller.submitTransaction(request) is SocketResponse.Error)
        verify(exactly = 0) { ledger.withSubmissionLock(any(), any<() -> String>()) }
    }

    @Test
    fun concurrentSameNetworkSubmissionsSerializeAndChainProvisionalChange() {
        val f = Fixture("dijkstra")
        val firstSubmitting = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val allowFirstFinish = CountDownLatch(1)
        val submitCalls = java.util.concurrent.atomic
            .AtomicInteger(0)
        val executor = Executors.newFixedThreadPool(2)
        try {
            mockkConstructor(HostConnection::class)
            try {
                every { anyConstructed<HostConnection>().commandWriteFile(any(), any()) } returns ""
                every { anyConstructed<HostConnection>().commandWriteSecret(any(), any()) } just Runs
                every { anyConstructed<HostConnection>().commandReadFile(any()) } answers { f.envelope }
                every { anyConstructed<HostConnection>().commandArgs(any()) } answers {
                    val args = firstArg<List<String>>()
                    f.commands += args
                    when {
                        "calculate-min-required-utxo" in args -> "Lovelace 1000000"
                        "calculate-min-fee" in args -> "200000 Lovelace"
                        "txid" in args -> f.id
                        "submit" in args -> {
                            if (submitCalls.incrementAndGet() == 1) {
                                firstSubmitting.countDown()
                                assertTrue(allowFirstFinish.await(5, TimeUnit.SECONDS))
                            }
                            ""
                        }
                        "build-raw" in args -> {
                            val inputs =
                                args.indices.filter { args[it] == "--tx-in" }.map {
                                    val reference = args[it + 1].split('#')
                                    F.input(reference[0].hexToByteArray(), reference[1].toInt())
                                }
                            val outputs =
                                args.indices.filter { args[it] == "--tx-out" }.map {
                                    val value = args[it + 1].split('+')
                                    F.output(Bech32.decode(value[0]).bytes, value[1].toLong())
                                }
                            val body =
                                F.map(
                                    listOf(
                                        F.integer(0) to F.array(inputs),
                                        F.integer(1) to F.array(outputs),
                                        F.integer(2) to F.integer(args[args.indexOf("--fee") + 1].toLong()),
                                    )
                                )
                            val hex = F.array(body, F.map(emptyList()), byteArrayOf(0xf6.toByte())).toHexString()
                            f.id = SubmittedTransactionDecoder.decodeSubmitted(hex, "dijkstra").id
                            f.envelope = """{"cborHex":"$hex"}"""
                            ""
                        }
                        else -> "{}"
                    }
                }

                val request =
                    SubmitTransactionRequest(
                        "secret",
                        1,
                        emptyList(),
                        n(200_000),
                        BigInteger.ZERO,
                        listOf(ToAccount("ada", 2, "", n(1_000_000), null, BigInteger.ZERO)),
                        false,
                        null,
                    )
                val firstFuture = executor.submit<SocketResponse<String>> { f.controller.submitTransaction(request) }
                assertTrue(firstSubmitting.await(5, TimeUnit.SECONDS))

                val secondFuture =
                    executor.submit<SocketResponse<String>> {
                        secondStarted.countDown()
                        f.controller.submitTransaction(request)
                    }
                assertTrue(secondStarted.await(5, TimeUnit.SECONDS))
                Thread.sleep(50)

                val readStartNs = System.nanoTime()
                assertEquals(n(10_000_000), f.balance(f.fundsAddress))
                assertTrue(System.nanoTime() - readStartNs < TimeUnit.MILLISECONDS.toNanos(50))

                allowFirstFinish.countDown()
                val firstResponse = firstFuture.get(5, TimeUnit.SECONDS)
                val secondResponse = secondFuture.get(5, TimeUnit.SECONDS)
                assertTrue(firstResponse is SocketResponse.Success)
                assertTrue(secondResponse is SocketResponse.Success)

                val firstTxId = (firstResponse as SocketResponse.Success).data.substringAfter("transaction succeeded: ")
                val buildCommands = f.commands.filter { "build-raw" in it }
                val secondTxInputs =
                    buildCommands.last().let { cmd ->
                        cmd.indices.filter { cmd[it] == "--tx-in" }.map { cmd[it + 1] }
                    }
                assertTrue(secondTxInputs.any { it.startsWith("$firstTxId#") })
                assertEquals(n(7_600_000), f.balance(f.fundsAddress))
                assertEquals(n(7_000_000), f.balance(f.stakeAddress))
            } finally {
                unmockkConstructor(HostConnection::class)
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun claimSubmissionDeduplicatesSharedPaymentAndStakingAddressesUnderSubmissionLock() {
        val f = Fixture("dijkstra")
        val lowAddress = Bech32.encode("addr_test", byteArrayOf(0x60) + ByteArray(28) { 0x33 })
        val lowCandidate = WalletEntry(3, "low", "payment", lowAddress, paymentSkey = f.key)
        val duplicatePaymentCandidate = WalletEntry(4, "dup-payer", "payment", f.fundsAddress, paymentSkey = f.key)
        val sharedStakeSecond = WalletEntry(5, "stake-dup", "pledge", f.stakeAddress, stakingAddr = "stake-address", stakingSkey = f.key, stakingVkey = f.key)
        val otherStake = WalletEntry(6, "stake-other", "stake", f.stakeAddress, stakingAddr = "stake-other", stakingSkey = f.key, stakingVkey = f.key)

        every { f.accounts.findById(3) } returns Optional.of(lowCandidate)
        every { f.accounts.findById(4) } returns Optional.of(duplicatePaymentCandidate)
        every { f.accounts.findById(5) } returns Optional.of(sharedStakeSecond)
        every { f.accounts.findById(6) } returns Optional.of(otherStake)

        every { f.wallets.getUtxosByAddress(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            val addrs = arg<Collection<String>>(5)
            addrs.associateWith { addr ->
                when (addr) {
                    lowAddress -> listOf(Utxo("99".repeat(32), 0, n(500_000), emptyList()))
                    else -> f.ledger.liveUtxos("network", addr, f.roots.getValue(addr))
                }
            }
        }
        coEvery { f.wallets.getStakeAddressInfoByAddress(any(), any(), any(), any(), any(), any()) } answers {
            arg<Collection<String>>(5).associateWith { addr ->
                when (addr) {
                    "stake-address" -> listOf(StakeAddressInfo("stake-address", rewardAccountBalance = n(2_000_000)))
                    "stake-other" -> listOf(StakeAddressInfo("stake-other", rewardAccountBalance = n(3_000_000)))
                    else -> emptyList()
                }
            }
        }

        f.run {
            val request = SubmitTransactionRequest(
                spendingPassword = "secret",
                fromId = 2,
                fromIds = listOf(2, 5, 6),
                txFee = n(200_000),
                tokenKeepFee = BigInteger.ZERO,
                toAccounts = listOf(
                    ToAccount("ada", 3, "", n(1_000_000), null, BigInteger.ZERO),
                    ToAccount("ada", 1, "", n(2_000_000), null, BigInteger.ZERO),
                    ToAccount("ada", 4, "", n(1_800_000), null, BigInteger.ZERO),
                ),
                isClaim = true,
                metadata = null,
            )
            val result = f.controller.submitTransaction(request)
            assertTrue(result is SocketResponse.Success)
            verify(exactly = 1) {
                f.wallets.getUtxosByAddress(any(), any(), any(), any(), any(), listOf(lowAddress, f.fundsAddress), f.node, any())
            }
            verify(exactly = 0) { f.wallets.getUtxos(any(), any(), any(), any(), any(), any()) }
            coVerify(exactly = 1) {
                f.wallets.getStakeAddressInfoByAddress(any(), any(), any(), any(), any(), listOf("stake-address", "stake-other"))
            }
            verify(exactly = 0) { f.wallets.getStakeAddressInfo(any(), any(), any(), any(), any(), any()) }

            val buildCmd = f.commands.last { "build-raw" in it }
            val withdrawals = buildCmd.indices.filter { buildCmd[it] == "--withdrawal" }.map { buildCmd[it + 1] }
            assertEquals(listOf("stake-address+2000000", "stake-other+3000000"), withdrawals)
            val signCmd = f.commands.last { "sign" in it }
            assertEquals(3, signCmd.count { it == "--signing-key-file" })
        }
    }
}
