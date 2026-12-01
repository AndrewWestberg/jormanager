package com.swiftmako.jormanager.controllers

import com.google.common.truth.Truth.assertThat
import com.squareup.moshi.JsonAdapter
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.WalletEntry
import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.model.QueryTip
import com.swiftmako.jormanager.model.Utxo
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.LedgerDao
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.ProtocolParametersRepository
import com.swiftmako.jormanager.repositories.WalletRepository
import com.swiftmako.jormanager.services.WalletTransactionBuilder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.math.BigInteger
import java.util.Optional
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.module.kotlin.jacksonObjectMapper

class AdminCliTransactionSupportTest {
    private val json = jacksonObjectMapper()

    private fun host(id: Long = 1L) =
        Host(
            id = id,
            type = "local",
            cardanoCliPath = "/bin/cardano-cli",
            cardanoNodePath = "/bin/cardano-node",
            hostname = "host",
            sshUser = "user",
            nodeHomePath = "/nodes",
        )

    private fun node(
        id: Long = 1L,
        name: String = "observer",
        poolId: String? = null,
        isDeleted: Boolean = false,
        genesisFileId: Long = 5L,
    ) = Node(
        id = id,
        hostId = 1L,
        color = "#112233",
        type = if (poolId == null) "relay" else "core",
        processorThreads = 2,
        name = name,
        listen = "0.0.0.0",
        port = 3001,
        promPort = 12798,
        genesisByronFileId = 1L,
        genesisShelleyFileId = genesisFileId,
        genesisAlonzoFileId = 2L,
        genesisConwayFileId = 3L,
        configFileId = 4L,
        poolId = poolId,
        isDefault = id == 1L,
        isDeleted = isDeleted,
    )

    private class Fixture {
        val json = jacksonObjectMapper()
        val nodes = mockk<NodeRepository>()
        val hosts = mockk<HostRepository>()
        val files = mockk<FileRepository>()
        val wallets = mockk<WalletRepository>()
        val eras = mockk<CardanoRepository>()
        val parameters = mockk<ProtocolParametersRepository>()
        val walletUtils = mockk<WalletUtils>()
        val builder = mockk<WalletTransactionBuilder>()
        val ledger = mockk<LedgerDao>()
        val genesisAdapter = mockk<JsonAdapter<GenesisShelley>>()
        val tipAdapter = mockk<JsonAdapter<QueryTip>>()

        fun support(withAdapters: Boolean = false) =
            AdminCliTransactionSupport(
                json = json,
                nodes = nodes,
                hosts = hosts,
                files = files,
                wallets = wallets,
                eras = eras,
                parameters = parameters,
                walletUtils = walletUtils,
                builder = builder,
                ledger = ledger,
                genesisAdapter = if (withAdapters) genesisAdapter else null,
                tipAdapter = if (withAdapters) tipAdapter else null,
            )
    }

    @Test
    fun `resolveTarget honors strictGenesis and mainnet fallback flags as well as observer deletion flag`() {
        val f = Fixture()
        val localHost = host()
        val activeObserver = node(id = 1L, name = "relay", isDeleted = false, genesisFileId = 10L)
        val deletedObserver = node(id = 2L, name = "deleted-relay", isDeleted = true, genesisFileId = 11L)
        val poolHash = "a".repeat(56)
        val pool = node(id = 3L, name = "pool", poolId = poolHash, isDeleted = false, genesisFileId = 10L)

        every { f.hosts.findById(1L) } returns Optional.of(localHost)
        every { f.nodes.findDefault() } returns activeObserver
        every { f.nodes.findById(2L) } returns Optional.of(deletedObserver)
        every { f.nodes.findById(3L) } returns Optional.of(pool)
        every { f.eras.networkKey(any()) } returns "net"
        every { f.eras.getEra(any(), any(), any(), any()) } returns "conway"

        // 1. strictGenesis = true accepts testnet numeric magic, rejects non-numeric magic and unknown networkId
        every { f.files.findById(10L) } returns Optional.of(File(10L, "shelley", """{"networkId":"Testnet","networkMagic":42}"""))
        val strictSupport = f.support(withAdapters = false)
        val testnetTarget = strictSupport.resolveTarget(poolId = 3L, requireObserverNotDeleted = true, strictGenesis = true)
        assertThat(testnetTarget.network).containsExactly("--testnet-magic", "42").inOrder()
        assertThat(testnetTarget.magic).isEqualTo("--testnet-magic 42")
        assertThat(testnetTarget.socket).isEqualTo("--socket-path /nodes/relay/db/socket")
        assertThat(testnetTarget.requiredPool).isEqualTo(pool)

        every { f.files.findById(10L) } returns Optional.of(File(10L, "shelley", """{"networkId":"Testnet","networkMagic":"bad"}"""))
        assertThrows<IllegalArgumentException> {
            strictSupport.resolveTarget(poolId = 3L, requireObserverNotDeleted = true, strictGenesis = true)
        }

        every { f.files.findById(10L) } returns Optional.of(File(10L, "shelley", """{"networkId":"privatenet"}"""))
        assertThrows<IllegalArgumentException> {
            strictSupport.resolveTarget(poolId = 3L, requireObserverNotDeleted = true, strictGenesis = true)
        }

        // 2. strictGenesis = false falls back to --mainnet when networkId is blank/custom via genesisAdapter
        every { f.files.findById(10L) } returns Optional.of(File(10L, "shelley", "opaque-genesis"))
        every { f.genesisAdapter.fromJson("opaque-genesis") } returns mockk<GenesisShelley>(relaxed = true)
        val fallbackSupport = f.support(withAdapters = true)
        val fallbackTarget = fallbackSupport.resolveTarget(requireObserverNotDeleted = false, strictGenesis = false)
        assertThat(fallbackTarget.network).containsExactly("--mainnet")
        assertThat(fallbackTarget.magic).isEqualTo("--mainnet")

        // 3. requireObserverNotDeleted = true rejects deleted observer, whereas false allows it
        every { f.files.findById(11L) } returns Optional.of(File(11L, "shelley", """{"networkId":"mainnet"}"""))
        assertThrows<IllegalArgumentException> {
            strictSupport.resolveTarget(poolId = 3L, observerId = 2L, requireObserverNotDeleted = true, strictGenesis = true)
        }
        val relaxedObserverTarget =
            strictSupport.resolveTarget(poolId = 3L, observerId = 2L, requireObserverNotDeleted = false, strictGenesis = true)
        assertThat(relaxedObserverTarget.observer).isEqualTo(deletedObserver)
    }

    @Test
    fun `queryRegisteredPoolState delegates Conway and Dijkstra shapes to PoolStateParser`() {
        val f = Fixture()
        val localHost = host()
        val poolHash = "b".repeat(56)
        val observer = node(id = 1L, name = "relay")
        val pool = node(id = 2L, name = "pool", poolId = poolHash)
        val connection = mockk<HostConnection>()
        val target =
            AdminCliTransactionSupport.Target(
                observer = observer,
                pool = pool,
                host = localHost,
                connection = connection,
                era = "conway",
                network = listOf("--mainnet"),
                magic = "--mainnet",
                socketArgs = listOf("--socket-path", "/nodes/relay/db/socket"),
                socket = "--socket-path /nodes/relay/db/socket",
            )
        val support = f.support()

        every {
            connection.commandArgs(
                listOf(
                    "/bin/cardano-cli",
                    "conway",
                    "query",
                    "pool-state",
                    "--stake-pool-id",
                    poolHash,
                    "--mainnet",
                    "--socket-path",
                    "/nodes/relay/db/socket",
                    "--output-json",
                ),
            )
        } returnsMany
            listOf(
                """{"stakePoolParams":{"$poolHash":{"pledge":100,"margin":0.025}},"retiring":{"$poolHash":610},"deposits":{"$poolHash":500000000}}""",
                """{"$poolHash":{"pledge":200,"margin":0.03,"deposit":500000000}}""",
                """{}""",
            )

        val conway = support.queryRegisteredPoolState(target)
        assertThat(conway.normalized.poolHash).isEqualTo(poolHash)
        assertThat(conway.normalized.deposit.bigIntegerValue()).isEqualTo(BigInteger.valueOf(500_000_000L))
        assertThat(conway.normalized.retiring.asLong()).isEqualTo(610L)
        assertThat(
            conway.normalized.effectiveParams
                .path("margin")
                .decimalValue()
                .toPlainString()
        ).isEqualTo("0.025")

        val dijkstra = support.queryRegisteredPoolState(target)
        assertThat(dijkstra.normalized.deposit.bigIntegerValue()).isEqualTo(BigInteger.valueOf(500_000_000L))
        assertThat(
            dijkstra.normalized.effectiveParams
                .path("pledge")
                .asLong()
        ).isEqualTo(200L)

        val err =
            assertThrows<IllegalArgumentException> {
                support.queryRegisteredPoolState(target, missingDepositMessage = "Custom missing pool message")
            }
        assertThat(err).hasMessageThat().isEqualTo("Custom missing pool message")
    }

    @Test
    fun `buildAdminTransaction and signAndSubmit propagate CliBody fee and delete secrets before outer cleanup`() {
        val f = Fixture()
        val localHost = host()
        val observer = node(id = 1L, name = "relay")
        val payerKey = File(4L, "pay.skey", "enc-pay")
        val coldKey = File(5L, "cold.skey", "enc-cold")
        val payer = WalletEntry(id = 2L, name = "payer", type = "payment", paymentAddr = "addr1_payer", paymentSkey = payerKey)
        val utxos = listOf(Utxo("c".repeat(64), 0, BigInteger.valueOf(10_000_000L), emptyList()))
        val expectedFee = BigInteger.valueOf(184_321L)
        val protocol = """{"maxTxSize":16384}"""
        val recordedOperations = mutableListOf<String>()
        val connection = mockk<HostConnection>()
        val target =
            AdminCliTransactionSupport.Target(
                observer = observer,
                pool = null,
                host = localHost,
                connection = connection,
                era = "conway",
                network = listOf("--mainnet"),
                magic = "--mainnet",
                socketArgs = listOf("--socket-path", "/nodes/relay/db/socket"),
                socket = "--socket-path /nodes/relay/db/socket",
            )

        every { connection.commandWriteFile(any(), any()) } answers {
            recordedOperations += "write:${firstArg<String>()}"
            ""
        }
        every { connection.commandWriteSecret(any(), any()) } answers {
            recordedOperations += "secret:${firstArg<String>()}"
        }
        every { connection.commandReadFile("/tmp/jm-test.signed") } returns """{"cborHex":"84a0a0f5f6"}"""
        every { connection.commandArgs(any()) } answers {
            val args = firstArg<List<String>>()
            recordedOperations += args.joinToString(" ")
            ""
        }

        every { f.walletUtils.queryReferenceScriptSize(any(), any(), any(), any(), any(), any()) } returns 0L
        every { f.walletUtils.getSKeyContent(payerKey, "pw") } returns "plain-pay"
        every { f.walletUtils.getSKeyContent(coldKey, "pw") } returns "plain-cold"
        every { f.builder.selectAdminInputs(utxos, "addr1_payer", protocol, 22600L, 2, 128, BigInteger.ZERO) } returns utxos
        every {
            f.builder.build(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
            )
        } returns
            WalletTransactionBuilder.CliBody(
                // Intentionally non-CBOR textEnvelope to prove CliBody.fee is used directly without CborSpans re-parsing
                textEnvelope = """{"type":"TxBodyConway","cborHex":"not-parsed-here"}""",
                txId = "f".repeat(64),
                fee = expectedFee,
            )
        every { f.builder.validateSignedEnvelopeSize("""{"cborHex":"84a0a0f5f6"}""", protocol) } returns Unit
        every { f.ledger.recordSubmitted(localHost, observer, "conway", "f".repeat(64), """{"cborHex":"84a0a0f5f6"}""") } returns Unit

        val support = f.support()
        val feeString =
            try {
                val built =
                    support.buildAdminTransaction(
                        target = target,
                        payer = payer,
                        utxos = utxos,
                        protocolParameters = protocol,
                        protocolPath = "/tmp/jm-test.params",
                        bodyPath = "/tmp/jm-test.body",
                        validUntil = support.ttlFromSlot(1000L),
                        witnessCount = 2,
                        extraPayloadBytes = 128,
                        extraArgs = listOf("--certificate-file", "/tmp/jm-test.cert"),
                    )
                assertThat(built.fee).isEqualTo(expectedFee)
                support.signAndSubmit(
                    target = target,
                    built = built,
                    protocolParameters = protocol,
                    bodyPath = "/tmp/jm-test.body",
                    signedPath = "/tmp/jm-test.signed",
                    keyPathPrefix = "/tmp/jm-test.",
                    signingKeys = listOf(payerKey, coldKey),
                    spendingPassword = "pw",
                ) { submitted ->
                    recordedOperations += "callback:${submitted.fee}"
                    submitted.fee.toString()
                }
            } finally {
                support.cleanup(target, listOf("/tmp/jm-test.body", "/tmp/jm-test.params", "/tmp/jm-test.cert"))
            }

        assertThat(feeString).isEqualTo("184321")
        val secretCleanupIndex =
            recordedOperations.indexOf("rm -f /tmp/jm-test.signed /tmp/jm-test.0.skey /tmp/jm-test.1.skey")
        val outerCleanupIndex =
            recordedOperations.indexOf("rm -f /tmp/jm-test.body /tmp/jm-test.params /tmp/jm-test.cert")
        val callbackIndex = recordedOperations.indexOf("callback:184321")
        assertThat(callbackIndex).isGreaterThan(0)
        assertThat(secretCleanupIndex).isGreaterThan(callbackIndex)
        assertThat(outerCleanupIndex).isGreaterThan(secretCleanupIndex)
        verify(exactly = 1) { f.ledger.recordSubmitted(localHost, observer, "conway", "f".repeat(64), """{"cborHex":"84a0a0f5f6"}""") }
    }

    @Test
    fun `signAndSubmit cleans up staged secret keys even when envelope validation fails`() {
        val f = Fixture()
        val localHost = host()
        val observer = node(id = 1L, name = "relay")
        val payerKey = File(4L, "pay.skey", "enc-pay")
        val connection = mockk<HostConnection>(relaxed = true)
        val target =
            AdminCliTransactionSupport.Target(
                observer = observer,
                pool = null,
                host = localHost,
                connection = connection,
                era = "conway",
                network = listOf("--mainnet"),
                magic = "--mainnet",
                socketArgs = listOf("--socket-path", "/nodes/relay/db/socket"),
                socket = "--socket-path /nodes/relay/db/socket",
            )
        every { f.walletUtils.getSKeyContent(payerKey, "pw") } returns "plain-pay"
        every { connection.commandReadFile("/tmp/jm-fail.signed") } returns """{"cborHex":"00"}"""
        every { f.builder.validateSignedEnvelopeSize(any(), any()) } throws IllegalArgumentException("Signed transaction exceeds maximum transaction size")

        val support = f.support()
        val built = WalletTransactionBuilder.CliBody("{}", "a".repeat(64), BigInteger.valueOf(170_000L))
        assertThrows<IllegalArgumentException> {
            support.signAndSubmit(
                target = target,
                built = built,
                protocolParameters = """{"maxTxSize":1}""",
                bodyPath = "/tmp/jm-fail.body",
                signedPath = "/tmp/jm-fail.signed",
                keyPathPrefix = "/tmp/jm-fail-",
                signingKeys = listOf(payerKey),
                spendingPassword = "pw",
            ) { it.fee }
        }
        verify(exactly = 1) { connection.commandArgs(listOf("rm", "-f", "/tmp/jm-fail.signed", "/tmp/jm-fail-0.skey")) }
        verify(exactly = 0) { f.ledger.recordSubmitted(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `resolveFeePayer and queryTipExpiry preserve exception types and +21600 TTL rules`() {
        val f = Fixture()
        val key = File(4L, "pay.skey", "enc")
        val deletedPayer =
            WalletEntry(id = 10L, name = "deleted", type = "payment", paymentAddr = "addr1", paymentSkey = key, deleted = true)
        every { f.wallets.findById(99L) } returns Optional.empty()
        every { f.wallets.findById(10L) } returns Optional.of(deletedPayer)

        val support = f.support(withAdapters = true)
        assertThrows<IllegalStateException> { support.resolveFeePayer(99L, requirePayerNotDeleted = false) }
        assertThrows<IllegalArgumentException> { support.resolveFeePayer(99L, requirePayerNotDeleted = true) }
        assertThat(support.resolveFeePayer(10L, requirePayerNotDeleted = false)).isEqualTo(deletedPayer)
        assertThrows<IllegalArgumentException> { support.resolveFeePayer(10L, requirePayerNotDeleted = true) }

        val connection = mockk<HostConnection>()
        val target =
            AdminCliTransactionSupport.Target(
                observer = node(),
                pool = null,
                host = host(),
                connection = connection,
                era = "conway",
                network = listOf("--mainnet"),
                magic = "--mainnet",
                socketArgs = listOf("--socket-path", "/nodes/observer/db/socket"),
                socket = "--socket-path /nodes/observer/db/socket",
            )
        every { connection.commandArgs(any()) } returnsMany
            listOf(
                """{"slot":500,"era":"conway","hash":"${"a".repeat(64)}","epoch":12}""",
                """{"slot":500,"era":"babbage","hash":"${"a".repeat(64)}"}""",
                "",
            )
        every { f.tipAdapter.fromJson("") } returns QueryTip(era = "conway", slot = 900L)

        assertThat(support.queryTipExpiry(target, validateTipMetadata = true)).isEqualTo(22_100L)
        assertThrows<IllegalArgumentException> { support.queryTipExpiry(target, validateTipMetadata = true) }
        assertThat(support.queryTipExpiry(target, validateTipMetadata = false)).isEqualTo(22_500L)
    }
}
