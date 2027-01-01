package com.swiftmako.jormanager.services

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.ChainBlock
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.WalletEntry
import com.swiftmako.jormanager.jackson.JorManagerJackson
import com.swiftmako.jormanager.jackson.PoolLedgerParser
import com.swiftmako.jormanager.model.ChainPoint
import com.swiftmako.jormanager.model.CreateNodeRequest
import com.swiftmako.jormanager.repositories.ChainRepositoryImpl
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.DecodedGenesisOutput
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.DijkstraBlockDecoder
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.LedgerBlockDecoder
import com.swiftmako.jormanager.nodeclient.protocols.fixtures.CatchupFixtures
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.LedgerDao
import com.swiftmako.jormanager.repositories.LedgerRepository
import com.swiftmako.jormanager.repositories.LeiosKeyRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.ProtocolParametersRepository
import com.swiftmako.jormanager.repositories.WalletRepository
import com.swiftmako.jormanager.spring.config.Configuration
import com.swiftmako.jormanager.tables.ChainInclusionsTable
import com.swiftmako.jormanager.utils.JormanagerCbor
import technology.westberg.kotlinx.cbor.model.CborArray
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URI
import java.nio.file.Files
import java.sql.DriverManager
import java.util.Optional
import java.util.UUID
import liquibase.changelog.ChangeLogParameters
import liquibase.command.CommandScope
import liquibase.database.DatabaseFactory
import liquibase.database.OfflineConnection
import liquibase.database.jvm.JdbcConnection
import liquibase.parser.ChangeLogParserFactory
import liquibase.resource.ClassLoaderResourceAccessor
import liquibase.sqlgenerator.SqlGeneratorFactory
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import org.springframework.messaging.simp.SimpMessagingTemplate
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.jacksonObjectMapper

class ConwayBackwardCompatibilityTest {
    private val json = jacksonObjectMapper()

    @Test
    fun `PoolStateParser and PoolRegistrationCertificateBuilder support Conway 10x nested pool-state JSON`() {
        val poolHash = "aa".repeat(28)
        val vrfHash = "bb".repeat(32)
        val ownerHash = "cc".repeat(28)
        val rewardHash = "dd".repeat(28)
        val conwayPoolState =
            json.readTree(
                """
                {
                  "$poolHash": {
                    "stakePoolParams": {
                      "cost": 340000000,
                      "margin": 0.02,
                      "metadata": {
                        "hash": "${"11".repeat(32)}",
                        "url": "https://example.org/pool.json"
                      },
                      "owners": ["$ownerHash"],
                      "pledge": 1000000000,
                      "publicKey": "$poolHash",
                      "relays": [
                        {
                          "single host name": {
                            "dnsName": "relay.example.org",
                            "port": 3001
                          }
                        }
                      ],
                      "rewardAccount": {
                        "credential": {
                          "keyHash": "$rewardHash"
                        },
                        "network": "Mainnet"
                      },
                      "vrf": "$vrfHash"
                    },
                    "futureStakePoolParams": null,
                    "retiring": 550,
                    "deposits": 500000000
                  }
                }
                """.trimIndent(),
            )

        val parsed = PoolStateParser.parseRegistered(conwayPoolState, poolHash)
        assertThat(parsed.deposit.bigIntegerValue()).isEqualTo(BigInteger.valueOf(500_000_000L))
        assertThat(parsed.retiring.asLong()).isEqualTo(550L)
        assertThat(parsed.isFuture).isFalse()
        assertThat(parsed.effectiveParams.path("vrf").asString()).isEqualTo(vrfHash)
        assertThat(
            PoolStateParser
                .rewardAccountNode(parsed.effectiveParams, false)
                .path("credential")
                .path("keyHash")
                .asString(),
        ).isEqualTo(rewardHash)

        // Also verify PoolRegistrationCertificateBuilder runs cleanly on Conway without BLS flags.
        val files = mockk<FileRepository>()
        val wallets = mockk<WalletRepository>()
        val keys = mockk<LeiosKeyRepository>()
        val walletUtils = mockk<WalletUtils>()
        val eras = mockk<CardanoRepository>()
        val snapshots = mockk<ProtocolParametersRepository>()
        val host = Host(1L, "local", "/bin/cardano-cli", "/bin/cardano-node", "host", "user", nodeHomePath = "/nodes")
        val observer =
            Node(
                id = 1L,
                hostId = 1L,
                color = "#000",
                type = "relay",
                processorThreads = 2,
                name = "relay",
                listen = "0.0.0.0",
                port = 3001,
                promPort = 12798,
                genesisByronFileId = 1L,
                genesisShelleyFileId = 2L,
                genesisAlonzoFileId = 3L,
                genesisConwayFileId = 4L,
                configFileId = 5L,
                isDefault = true,
            )
        val pool =
            observer.copy(
                id = 2L,
                type = "core",
                name = "core",
                isDefault = false,
                poolId = poolHash,
                coreVKeyId = 10L,
                coreSKeyId = 11L,
                vrfVKeyId = 12L,
                ownerStakingAccountId = 20L,
                rewardsStakingAccountId = 21L,
            )
        val ownerWallet =
            WalletEntry(
                id = 20L,
                name = "owner",
                type = "stake",
                paymentAddr = "addr1owner",
                stakingVkey = File(30L, "owner.vkey", "{}"),
                stakingSkey = File(31L, "owner.skey", "{}"),
            )
        val rewardWallet =
            WalletEntry(
                id = 21L,
                name = "reward",
                type = "stake",
                paymentAddr = "addr1reward",
                stakingVkey = File(32L, "reward.vkey", "{}"),
                stakingSkey = File(33L, "reward.skey", "{}"),
            )
        every { walletUtils.isValidSpendingPassword("secret") } returns true
        every { eras.networkKey(any()) } returns "mainnet"
        every { wallets.findById(20L) } returns Optional.of(ownerWallet)
        every { wallets.findById(21L) } returns Optional.of(rewardWallet)
        every { wallets.findAllNotDeleted() } returns listOf(ownerWallet, rewardWallet)
        every { files.findById(10L) } returns Optional.of(File(10L, "cold.vkey", "{}"))
        every { files.findById(12L) } returns Optional.of(File(12L, "vrf.vkey", "{}"))
        every { snapshots.query(any(), any(), any(), eq("conway"), any(), any()) } returns """{"minPoolCost":170000000}"""

        val builder = PoolRegistrationCertificateBuilder(json, files, wallets, keys, walletUtils, eras, snapshots)
        val recordedCommands = mutableListOf<List<String>>()
        mockkConstructor(HostConnection::class)
        try {
            every { anyConstructed<HostConnection>().commandWriteFile(any(), any()) } returns ""
            every { anyConstructed<HostConnection>().commandArgs(any()) } answers {
                val args = firstArg<List<String>>()
                recordedCommands += args
                when {
                    "stake-pool" in args && "id" in args -> poolHash
                    "stake-address" in args && "key-hash" in args && args.any { it.endsWith("owner.vkey") } -> ownerHash
                    "stake-address" in args && "key-hash" in args && args.any { it.endsWith("reward.vkey") } -> rewardHash
                    "key-hash-VRF" in args -> vrfHash
                    else -> ""
                }
            }

            val result =
                builder.build(
                    host = host,
                    observer = observer,
                    pool = pool,
                    era = "conway",
                    networkArgs = listOf("--mainnet"),
                    poolState = conwayPoolState,
                    action = "cancel",
                    keyId = null,
                    password = "secret",
                    prefix = "/tmp/jormanager-pool-registration-${UUID.randomUUID()}",
                )

            assertThat(result.deposit).isEqualTo(BigInteger.ZERO)
            assertThat(result.targetPublicKey).isNull()
            val regCmd = recordedCommands.single { "registration-certificate" in it }
            assertThat(regCmd).contains("--pool-pledge")
            assertThat(regCmd).contains("1000000000")
            assertThat(regCmd).contains("--pool-cost")
            assertThat(regCmd).contains("340000000")
            assertThat(regCmd).contains("--pool-margin")
            assertThat(regCmd).contains("0.02")
            assertThat(regCmd).contains("--single-host-pool-relay")
            assertThat(regCmd).contains("relay.example.org")
            assertThat(regCmd).doesNotContain("--bls-signing-key-file")
        } finally {
            unmockkConstructor(HostConnection::class)
        }
    }

    @Test
    fun `DijkstraBlockDecoder accepts historical Alonzo and Babbage empty collateral and reference inputs, duplicate untagged sets, and large Plutus bignums`() {
        val txHash = ByteArray(32) { 0x11 }
        val addr = byteArrayOf(0x61) + ByteArray(28) { 0x22 }
        val vkey = ByteArray(32) { 0x33 }
        val sig = ByteArray(64) { 0x44 }
        val keyHash = ByteArray(28) { 0x55 }

        // Body map with:
        // 0: inputs (1 input), 1: outputs (1 output), 2: fee, 13: [] (empty collateral), 14: [keyHash, keyHash] (duplicate untagged), 18: [] (empty ref inputs)
        val bodyBytes =
            cborMap(
                0 to cborArray(cborArray(cborBytes(txHash), cborUint(0))),
                1 to cborArray(cborArray(cborBytes(addr), cborUint(2_000_000))),
                2 to cborUint(170_000),
                13 to cborArray(),
                14 to cborArray(cborBytes(keyHash), cborBytes(keyHash)),
                18 to cborArray(),
            )
        // Witness map with duplicate untagged vkey witnesses (0) and a 128-byte CBOR tag 2 bignum inside Plutus datum (4)
        val vkeyWitness = cborArray(cborBytes(vkey), cborBytes(sig))
        val bigPositiveInt = cborTag(2, cborBytes(ByteArray(128) { 0x7f }))
        val bigNegativeInt = cborTag(3, cborBytes(ByteArray(96) { 0x2a }))
        val witnessBytes =
            cborMap(
                0 to cborArray(vkeyWitness, vkeyWitness),
                4 to cborArray(bigPositiveInt, bigPositiveInt, bigNegativeInt),
            )

        // Era 4 (Alonzo) and Era 5 (Babbage) must decode cleanly.
        for (era in listOf(4, 5)) {
            val member =
                DijkstraBlockDecoder.member(
                    body = JormanagerCbor.decodeLedger(bodyBytes),
                    witnesses = JormanagerCbor.decodeLedger(witnessBytes),
                    aux = null,
                    top = true,
                    era = era,
                )
            assertThat(member.collateralInputs).isEmpty()
            assertThat(member.referenceInputs).isEmpty()
            assertThat(member.guards).hasSize(1)
            assertThat(member.witnessData.datums).hasSize(2)
        }

        // Era 7 (Dijkstra) must still reject empty collateral/reference inputs and untagged duplicate sets.
        for (era in listOf(7)) {
            assertThrows(IllegalArgumentException::class.java) {
                DijkstraBlockDecoder.member(
                    body = JormanagerCbor.decodeLedger(bodyBytes),
                    witnesses = JormanagerCbor.decodeLedger(witnessBytes),
                    aux = null,
                    top = true,
                    era = era,
                )
            }
        }

        // Regular definite-length Plutus B ByteString > 64 bytes (without tag 2/3) must still be rejected.
        val invalidDatumWitness = cborMap(4 to cborArray(cborBytes(ByteArray(65) { 0x01 })))
        val simpleBody =
            cborMap(
                0 to cborArray(cborArray(cborBytes(txHash), cborUint(0))),
                1 to cborArray(cborArray(cborBytes(addr), cborUint(2_000_000))),
                2 to cborUint(170_000),
            )
        assertThrows(IllegalArgumentException::class.java) {
            DijkstraBlockDecoder.member(
                body = JormanagerCbor.decodeLedger(simpleBody),
                witnesses = JormanagerCbor.decodeLedger(invalidDatumWitness),
                aux = null,
                top = true,
                era = 5,
            )
        }
    }

    @Test
    fun `NodeConfigurationFiles accepts Conway V2 peer-snapshot while still rejecting mismatched V23 snapshots`() {
        val validator = NodeConfigurationFiles(mockk())
        val emptyHash = "c09da522dac261c3d2566230bed10d2f3ef13f8e7654576c12e857e07f786098"
        val baseAssets =
            mutableMapOf(
                "byron-genesis.json" to """{"protocolConsts":{"protocolMagic":1},"startTime":0}""".toByteArray(),
                "shelley-genesis.json" to """{"networkMagic":1,"systemStart":"1970-01-01T00:00:00Z"}""".toByteArray(),
                "alonzo-genesis.json" to "{}".toByteArray(),
                "conway-genesis.json" to "{}".toByteArray(),
                "config.json" to
                    """{
                        "RequiresNetworkMagic":"RequiresMagic",
                        "ByronGenesisHash":"140f3b1e8704c0f964e369b80be930f0d6fb16a72c46c9bf5a229d571e67c93e",
                        "ShelleyGenesisHash":"df2de6498db49d13cb5fd5911f74a8526681f29a8f5e6f40b5727ff16dc21570",
                        "AlonzoGenesisHash":"$emptyHash",
                        "ConwayGenesisHash":"$emptyHash"
                    }""".toByteArray(),
                "topology.json" to """{"peerSnapshotFile":"preprod-peer-snapshot.json","localRoots":[]}""".toByteArray(),
                "peer-snapshot.json" to """{"version":2,"slotNo":85000000,"bigLedgerPools":[]}""".toByteArray(),
            )
        // Compute exact hashes for the fixture genesis files
        val byronHash =
            com.swiftmako.jormanager.nodeclient.protocols.blockfetch.GenesisLedgerDecoder
                .byronGenesisHash(baseAssets.getValue("byron-genesis.json").toString(Charsets.UTF_8))
        val shelleyHash =
            com.swiftmako.jormanager.utils.Blake2b
                .hash256(baseAssets.getValue("shelley-genesis.json"))
                .joinToString("") { "%02x".format(it) }
        baseAssets["config.json"] =
            """{
                "${'$'}schema":"https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
                "Version":5,
                "MinNodeVersion":"12.0.0",
                "Configuration":{
                    "Protocol":{
                        "RequiresNetworkMagic":"RequiresMagic",
                        "ByronGenesisHash":"$byronHash",
                        "ShelleyGenesisHash":"$shelleyHash",
                        "AlonzoGenesisHash":"$emptyHash",
                        "ConwayGenesisHash":"$emptyHash"
                    }
                }
            }""".toByteArray()

        // Conway V2 peer-snapshot must validate cleanly.
        validator.validate(baseAssets)
        assertThat(JsonMapper().readTree(validator.renderTopology(baseAssets)).path("peerSnapshotFile").asString())
            .isEqualTo("peer-snapshot.json")

        // Mismatched V23 NetworkMagic must still fail.
        val wrongV23 = baseAssets.toMutableMap().apply {
            put("peer-snapshot.json", """{"NetworkMagic":2,"Point":{},"bigLedgerPools":[]}""".toByteArray())
        }
        assertThrows(IllegalArgumentException::class.java) { validator.validate(wrongV23) }
    }

    @Test
    fun `HostConnection commandWriteSecret allows nested tmp pool directory and rejects traversal`() {
        val localHost = Host(1L, "local", "/bin/cardano-cli", "/bin/cardano-node", "localhost", "user", nodeHomePath = "/nodes")
        val connection = HostConnection(localHost)
        val dir = Files.createTempDirectory("jormanager-pool-test-")
        val secretFile = dir.resolve("cold.skey")
        try {
            connection.commandWriteSecret(secretFile.toString(), """{"type":"NodeSigningKey"}""")
            assertThat(Files.readString(secretFile)).isEqualTo("""{"type":"NodeSigningKey"}""")
            assertThrows(IllegalArgumentException::class.java) {
                connection.commandWriteSecret("/tmp/../etc/passwd", "bad")
            }
            assertThrows(IllegalArgumentException::class.java) {
                connection.commandWriteSecret("/etc/jormanager.skey", "bad")
            }
        } finally {
            Files.deleteIfExists(secretFile)
            Files.deleteIfExists(dir)
        }
    }

    @Test
    fun `Liquibase 044 combines ledger_utxos alterations and 051 widens genesis_dijkstra_file_id`() {
        val accessor = ClassLoaderResourceAccessor()
        val database =
            DatabaseFactory.getInstance().findCorrectDatabaseImplementation(
                OfflineConnection("offline:postgresql", accessor),
            )
        val master =
            ChangeLogParserFactory
                .getInstance()
                .getParser("db/liquibase-changelog.xml", accessor)
                .parse("db/liquibase-changelog.xml", ChangeLogParameters(database), accessor)

        val paths = master.changeSets.map { it.filePath }
        val idx044 = paths.indexOfFirst { it.endsWith("044-dijkstra-ledger.xml") }
        val idx050 = paths.indexOfFirst { it.endsWith("050-host-ssh-fingerprints.xml") }
        val idx051 = paths.indexOfFirst { it.endsWith("051-compatibility-hardening.xml") }
        assertTrue(idx044 >= 0)
        assertTrue(idx051 > idx050)

        val cs044 = master.changeSets[idx044]
        assertThat(cs044.validCheckSums.map { it.toString() }.any { it.endsWith("ANY") }).isTrue()
        val sql044 =
            cs044.changes
                .flatMap { SqlGeneratorFactory.getInstance().generateSql(it, database).map { s -> s.toSql() } }
                .joinToString("\n")
        assertEquals(1, Regex("ALTER TABLE ledger_utxos", RegexOption.IGNORE_CASE).findAll(sql044).count())
        assertThat(sql044).doesNotContain("uq_ledger_asset_identity")

        val sql051 =
            master.changeSets[idx051]
                .changes
                .flatMap { SqlGeneratorFactory.getInstance().generateSql(it, database).map { s -> s.toSql() } }
                .joinToString("\n")
        assertThat(sql051).contains("ALTER TABLE nodes ALTER COLUMN genesis_dijkstra_file_id TYPE bigint")
        assertThat(sql051).contains("ix_ledger_utxos_prune_spent")
    }

    @Test
    fun `PostgreSQL upgrade from v1140 with duplicate legacy UTxOs succeeds and archival plus legacy pruning frees history safely`() {
        val url = System.getenv("JORMANAGER_TEST_DATABASE_URL")
        assumeTrue(!url.isNullOrBlank(), "Set JORMANAGER_TEST_DATABASE_URL to a disposable local PostgreSQL database")
        val target = URI(requireNotNull(url).removePrefix("jdbc:"))
        require(
            target.scheme == "postgresql" &&
                target.host in setOf("localhost", "127.0.0.1") &&
                target.path.matches(Regex("/jormanager_test_[a-zA-Z0-9_]+")),
        )
        val dbName = "jormanager_test_compat_" + UUID.randomUUID().toString().replace("-", "")
        val sibling = "jdbc:" + URI(target.scheme, target.userInfo, target.host, target.port, "/$dbName", target.query, null)
        var created = false
        var pool: HikariDataSource? = null
        var db: Database? = null
        try {
            DriverManager.getConnection(url).use { it.createStatement().use { s -> s.execute("CREATE DATABASE $dbName") } }
            created = true

            // 1. Run Liquibase changelogs 001..042 (exact v11.4.0 schema), then insert duplicate legacy ledger_utxos rows.
            DriverManager.getConnection(sibling).use { conn ->
                val migration = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(JdbcConnection(conn))
                val accessor = ClassLoaderResourceAccessor()
                val master =
                    ChangeLogParserFactory
                        .getInstance()
                        .getParser("db/liquibase-changelog.xml", accessor)
                        .parse("db/liquibase-changelog.xml", ChangeLogParameters(migration), accessor)
                val v1140Count = master.changeSets.indexOfFirst { it.filePath.endsWith("043-operational-schema.xml") }
                assertTrue(v1140Count > 0)
                CommandScope("updateCount")
                    .addArgumentValue("database", migration)
                    .addArgumentValue("changelogFile", "db/liquibase-changelog.xml")
                    .addArgumentValue("count", v1140Count)
                    .execute()

                conn.createStatement().use { s ->
                    val legacyLedgerId =
                        s
                            .executeQuery(
                                "INSERT INTO ledger (id, address, stake_address) VALUES (nextval('hibernate_sequence'), 'addr1legacy', NULL) RETURNING id",
                            ).use { rs ->
                                assertTrue(rs.next())
                                rs.getLong(1)
                            }
                    // Intentionally duplicate (tx_id, tx_ix) rows as could exist in v11.4.0 before migration 044.
                    s.execute(
                        """
                        INSERT INTO ledger_utxos (id, ledger_id, tx_id, tx_ix, lovelace, block_created, slot_created, block_spent, slot_spent)
                        VALUES
                          (nextval('hibernate_sequence'), $legacyLedgerId, '${"aa".repeat(32)}', 0, '5000000', 100, 1000, 110, 1100),
                          (nextval('hibernate_sequence'), $legacyLedgerId, '${"aa".repeat(32)}', 0, '5000000', 100, 1000, 110, 1100)
                        """.trimIndent(),
                    )
                }

                // 2. Upgrade through 043..051 — must succeed cleanly despite legacy duplicates.
                CommandScope("update")
                    .addArgumentValue("database", migration)
                    .addArgumentValue("changelogFile", "db/liquibase-changelog.xml")
                    .execute()

                conn.createStatement().use { s ->
                    s
                        .executeQuery(
                            "SELECT data_type FROM information_schema.columns WHERE table_name='nodes' AND column_name='genesis_dijkstra_file_id'",
                        ).use { rs ->
                            assertTrue(rs.next())
                            assertEquals("bigint", rs.getString(1))
                        }
                }
            }

            // 3. Ingest blocks and verify archival pruning + legacy pruning work without violating any FK constraints.
            val config =
                HikariConfig().apply {
                    jdbcUrl = sibling
                    isAutoCommit = false
                    maximumPoolSize = 10
                }
            pool = HikariDataSource(config)
            db = Database.connect(pool)

            val coordinator =
                ChainIngestionCoordinator(
                    BatchEffectProjector(json),
                    mock(SimpMessagingTemplate::class.java),
                    Configuration().getRefreshWalletChannel(),
                    mockk<LedgerDao>(relaxed = true),
                )
            val network = "conway-compat-net"
            val genesisHash = ByteArray(32) { 0x10 }
            val addr1 = byteArrayOf(0x61) + ByteArray(28) { 0x01 }
            val addr2 = byteArrayOf(0x61) + ByteArray(28) { 0x02 }
            val seedTxId = ByteArray(32) { 0x20 }
            coordinator.registerNetwork(
                network,
                genesisHash.joinToString("") { "%02x".format(it) },
                listOf(DecodedGenesisOutput(seedTxId, addr1, BigInteger.valueOf(50_000_000L))),
            )
            val gen = coordinator.beginSession(network)

            val tx1 =
                CatchupFixtures.transaction(
                    inputs = listOf(CatchupFixtures.input(seedTxId, 0)),
                    outputs = listOf(CatchupFixtures.output(addr2, 49_000_000L)),
                    fee = 1_000_000L,
                )
            val block1Bytes = CatchupFixtures.block(6, 100L, null, listOf(tx1))
            val block1 = LedgerBlockDecoder.decode(6, block1Bytes)
            val block1Hash = CatchupFixtures.blockHash(block1Bytes)
            coordinator.adopt(network, gen, 6, block1, ChainPoint("100", block1Hash.joinToString("") { "%02x".format(it) }))

            val block2Bytes = CatchupFixtures.block(6, 200_000L, block1Hash, emptyList())
            val block2 = LedgerBlockDecoder.decode(6, block2Bytes)
            val block2Hash = CatchupFixtures.blockHash(block2Bytes)
            coordinator.observeTip(network, ChainPoint("200000", block2Hash.joinToString("") { "%02x".format(it) }), gen)
            coordinator.adopt(network, gen, 6, block2, ChainPoint("200000", block2Hash.joinToString("") { "%02x".format(it) }))

            // Keep minRetainedInclusions = 1 directly via repository to verify block 1 archival history is pruned while block 2 & live UTxO survive.
            val spentDeleted = LedgerRepository.pruneSpentUtxos(network, BigDecimal.valueOf(190_000L), minRetainedInclusions = 1)
            assertThat(spentDeleted).isEqualTo(1L)

            val archivalPruned = LedgerRepository.pruneArchivalHistory(network, BigDecimal.valueOf(100_000L), minRetainedInclusions = 1)
            assertThat(archivalPruned).isEqualTo(1L)

            // Live UTxO at addr2 must still be queryable with full lovelace balance even after archival block 1 was pruned.
            val addr2Text = LedgerRepository.addressText(addr2)
            val live = LedgerRepository.queryUtxos(network, setOf(addr2Text))[addr2Text].orEmpty()
            assertThat(live).hasSize(1)
            assertThat(live.single().lovelace).isEqualTo(BigInteger.valueOf(49_000_000L))

            // Legacy pruning via LedgerPruningService removes the 2 legacy rows when legacyPruningEnabled = true.
            val pruningService =
                LedgerPruningService(
                    dataSource = pool,
                    nodeRepository = mockk<NodeRepository>(relaxed = true),
                    fileRepository = mockk<FileRepository>(relaxed = true),
                    cardanoRepository = mockk<CardanoRepository>(relaxed = true),
                    jsonMapper = Configuration().getJsonMapper(),
                    inactivityMinutes = 30L,
                    archivalPruningEnabled = true,
                    archivalRetentionMinutes = 1_440L,
                    legacyPruningEnabled = true,
                    vacuumEnabled = true,
                )
            val sweep = pruningService.pruneOnce()
            assertThat(sweep.legacyUtxosDeleted).isEqualTo(2L)
            assertThat(sweep.orphanedAddressesDeleted).isAtLeast(1L)
            assertThat(sweep.vacuumCompleted).isTrue()

            // Verify only block 2 remains in chain_inclusions and 0 legacy rows remain.
            transaction {
                val inclusions = ChainInclusionsTable.select(ChainInclusionsTable.slot).map { it[ChainInclusionsTable.slot].toLong() }
                assertThat(inclusions).containsExactly(200_000L)
            }
        } finally {
            db?.let { TransactionManager.closeAndUnregister(it) }
            pool?.close()
            if (created) {
                DriverManager.getConnection(url).use { it.createStatement().use { s -> s.execute("DROP DATABASE $dbName WITH (FORCE)") } }
            }
        }
    }

    @Test
    fun `PoolStateParser detects unregistered cardano-cli 11-6 QueryPoolStateResult and supports 10x poolParams and sps fields`() {
        val poolHash = "aa".repeat(28)
        val vrfHash = "bb".repeat(32)
        val ownerHash = "cc".repeat(28)
        val rewardHash = "dd".repeat(28)

        // cardano-cli 11.6.0.0 unregistered QueryPoolStateResult has 4 empty maps (not `{}`)
        val cli116Unregistered =
            json.readTree(
                """
                {
                  "deposits": {},
                  "futureStakePoolParams": {},
                  "retiring": {},
                  "stakePoolParams": {}
                }
                """.trimIndent(),
            )
        assertTrue(PoolStateParser.isUnregistered(cli116Unregistered, poolHash))
        assertTrue(PoolStateParser.isUnregistered(json.readTree("{}"), poolHash))

        // cardano-cli 11.6.0.0 registered QueryPoolStateResult with accountAddress
        val cli116Registered =
            json.readTree(
                """
                {
                  "stakePoolParams": {
                    "$poolHash": {
                      "poolId": "$poolHash",
                      "vrf": "$vrfHash",
                      "pledge": 1000000000,
                      "cost": 340000000,
                      "margin": 0.02,
                      "accountAddress": { "network": "Mainnet", "credential": { "keyHash": "$rewardHash" } },
                      "owners": ["$ownerHash"],
                      "relays": [],
                      "metadata": null
                    }
                  },
                  "futureStakePoolParams": {},
                  "retiring": {},
                  "deposits": { "$poolHash": 500000000 }
                }
                """.trimIndent(),
            )
        assertFalse(PoolStateParser.isUnregistered(cli116Registered, poolHash))
        val parsed116 = PoolStateParser.parseRegistered(cli116Registered, poolHash)
        assertThat(parsed116.effectiveParams.path("vrf").asString()).isEqualTo(vrfHash)
        assertThat(
            PoolStateParser
                .rewardAccountNode(parsed116.effectiveParams, false)
                .path("credential")
                .path("keyHash")
                .asString()
        ).isEqualTo(rewardHash)

        // Legacy 10.x poolParams without deposit field
        val cli10Registered =
            json.readTree(
                """
                {
                  "$poolHash": {
                    "poolParams": {
                      "publicKey": "$poolHash",
                      "vrf": "$vrfHash",
                      "pledge": 1000000000,
                      "cost": 340000000,
                      "margin": 0.02,
                      "rewardAccount": { "network": "Mainnet", "credential": { "key hash": "$rewardHash" } },
                      "owners": ["$ownerHash"],
                      "relays": [],
                      "metadata": null
                    },
                    "futurePoolParams": null,
                    "retiring": null
                  }
                }
                """.trimIndent(),
            )
        assertFalse(PoolStateParser.isUnregistered(cli10Registered, poolHash))
        val parsed10 = PoolStateParser.parseRegistered(cli10Registered, poolHash)
        assertThat(PoolStateParser.paramField(parsed10.effectiveParams, "vrf", "spsVrf").asString()).isEqualTo(vrfHash)

        // StakePoolState sps* fields
        val spsRegistered =
            json.readTree(
                """
                {
                  "$poolHash": {
                    "poolParams": {
                      "spsVrf": "$vrfHash",
                      "spsPledge": 2000000000,
                      "spsCost": 340000000,
                      "spsMargin": 0.01,
                      "spsAccountId": { "keyHash": "$rewardHash" },
                      "spsOwners": ["$ownerHash"],
                      "spsRelays": [],
                      "spsMetadata": null,
                      "spsDeposit": 500000000
                    },
                    "futurePoolParams": null,
                    "retiring": null
                  }
                }
                """.trimIndent(),
            )
        val parsedSps = PoolStateParser.parseRegistered(spsRegistered, poolHash)
        assertThat(parsedSps.deposit.bigIntegerValue()).isEqualTo(BigInteger.valueOf(500_000_000L))
        assertThat(PoolStateParser.paramField(parsedSps.effectiveParams, "vrf", "spsVrf").asString()).isEqualTo(vrfHash)
        assertThat(PoolStateParser.rewardAccountNode(parsedSps.effectiveParams, false).path("keyHash").asString()).isEqualTo(rewardHash)
    }

    @Test
    fun `CreateNodeRequest deserializes null topology for child pools under JorManagerJackson`() {
        val mapper = JorManagerJackson.createJsonMapper()
        val payload =
            """
            {
              "requestId": "${UUID.randomUUID()}",
              "spendingPassword": "secret",
              "color": "#00ff00",
              "host": 1,
              "parentId": 10,
              "name": "child-pool",
              "isDefault": false,
              "type": "pool",
              "processorThreads": 2,
              "listen": "0.0.0.0",
              "port": 3001,
              "genesisByron": 1,
              "genesisShelley": 2,
              "genesisAlonzo": 3,
              "genesisConway": 4,
              "genesisDijkstra": null,
              "config": 5,
              "topology": null,
              "peerSnapshot": null,
              "generateColdKeys": true,
              "coldSKey": null,
              "coldVKey": null,
              "coldCounter": null,
              "generateVRFKeys": true,
              "vrfSKey": null,
              "vrfVKey": null,
              "generateKESKeys": true,
              "kesSKey": null,
              "kesVKey": null,
              "registrationFeesAccount": 1,
              "ownerStakingAccount": 1,
              "rewardsStakingAccount": 1,
              "poolPledge": 1000000000,
              "poolCost": 340000000,
              "poolMargin": "0.02",
              "relays": [],
              "metadata": null,
              "sudoPassword": ""
            }
            """.trimIndent()
        val decoded = mapper.readValue(payload, CreateNodeRequest::class.java)
        assertThat(decoded.parentId).isEqualTo(10L)
        assertThat(decoded.topologyFileId).isNull()
    }

    @Test
    fun `PoolDeploymentService rewrites systemd and startNode scripts without blank lines or dangling continuations`() {
        val systemdWithTracing =
            """
            [Service]
            ExecStart=/usr/local/bin/cardano-node \
              run \
              --topology ${'$'}{TOPOLOGY} \
              --config ${'$'}{CONFIG} \
              --shelley-kes-key ${'$'}{SHELLEY_KES_KEY} \
              --shelley-vrf-key ${'$'}{SHELLEY_VRF_KEY} \
              --shelley-operational-certificate ${'$'}{SHELLEY_OPCERT} \
              --tracer-socket-network-accept ${'$'}{TRACING_HOST}:${'$'}{TRACING_PORT}
            KillSignal=SIGINT
            """.trimIndent() + "\n"
        val rewrittenTracing = PoolDeploymentService.rewriteStartupForBulkCredentials(systemdWithTracing)
        assertThat(rewrittenTracing).isEqualTo(
            """
            [Service]
            ExecStart=/usr/local/bin/cardano-node \
              run \
              --topology ${'$'}{TOPOLOGY} \
              --config ${'$'}{CONFIG} \
              --bulk-credentials-file ${'$'}{BULK_CREDENTIALS} \
              --tracer-socket-network-accept ${'$'}{TRACING_HOST}:${'$'}{TRACING_PORT}
            KillSignal=SIGINT
            """.trimIndent() + "\n",
        )

        val systemdWithoutTracing =
            """
            [Service]
            ExecStart=/usr/local/bin/cardano-node \
              run \
              --config ${'$'}{CONFIG} \
              --shelley-kes-key ${'$'}{SHELLEY_KES_KEY} \
              --shelley-vrf-key ${'$'}{SHELLEY_VRF_KEY} \
              --shelley-operational-certificate ${'$'}{SHELLEY_OPCERT}
            KillSignal=SIGINT
            """.trimIndent() + "\n"
        val rewrittenNoTracing = PoolDeploymentService.rewriteStartupForBulkCredentials(systemdWithoutTracing)
        assertThat(rewrittenNoTracing).isEqualTo(
            """
            [Service]
            ExecStart=/usr/local/bin/cardano-node \
              run \
              --config ${'$'}{CONFIG} \
              --bulk-credentials-file ${'$'}{BULK_CREDENTIALS}
            KillSignal=SIGINT
            """.trimIndent() + "\n",
        )

        val singleLineScript =
            "nohup /usr/local/bin/cardano-node run --config \${CONFIG} --shelley-kes-key \${SHELLEY_KES_KEY} --shelley-vrf-key \${SHELLEY_VRF_KEY} --shelley-operational-certificate \${SHELLEY_OPCERT} > node.log 2>&1 &\n"
        val rewrittenSingleLine = PoolDeploymentService.rewriteStartupForBulkCredentials(singleLineScript)
        assertThat(rewrittenSingleLine).isEqualTo(
            "nohup /usr/local/bin/cardano-node run --config \${CONFIG} --bulk-credentials-file \${BULK_CREDENTIALS} > node.log 2>&1 &\n",
        )
    }

    @Test
    fun `PoolLedgerParser parses Conway stateBefore certState pstate with sps fields`() {
        val mapper = JorManagerJackson.createJsonMapper()
        val poolId = "aa".repeat(28)
        val conwayLedgerState =
            """
            {
              "stateBefore": {
                "esLState": {
                  "certState": {
                    "pstate": {
                      "pParams": {
                        "$poolId": { "spsCost": 340000000, "spsMargin": 0.025, "spsPledge": 100000000000 }
                      },
                      "fPParams": {
                        "$poolId": { "spsCost": 350000000, "spsMargin": 0.03, "spsPledge": 200000000000 }
                      }
                    }
                  }
                }
              }
            }
            """.trimIndent()
        val parsed = PoolLedgerParser(mapper, setOf(poolId)).parse(conwayLedgerState)
        assertThat(parsed.poolIdToLedgerParams[poolId]?.cost).isEqualTo(BigInteger.valueOf(340_000_000L))
        assertThat(parsed.poolIdToFutureLedgerParams[poolId]?.pledge).isEqualTo(BigInteger.valueOf(200_000_000_000L))
        assertThat(parsed.poolIdToFutureLedgerParams[poolId]?.margin).isEqualTo(0.03)
    }

    @Test
    fun `DijkstraBlockDecoder accepts Conway empty optional collections and pre-Conway duplicate map keys while keeping Dijkstra strict`() {
        val txHash = ByteArray(32) { 0x11 }
        val addrBytes = ByteArray(29).also { it[0] = 0x61 }
        val inputPair = cborArray(cborBytes(txHash), cborUint(0))
        val output = cborArray(cborBytes(addrBytes), cborUint(2_000_000))
        val emptyMap = cborHead(5, 0)
        val emptyArray = cborHead(4, 0)
        val conwayBodyBytes =
            cborMap(
                0 to cborTag(258, cborArray(inputPair)),
                1 to cborArray(output),
                2 to cborUint(170_000),
                4 to cborTag(258, emptyArray),
                5 to emptyMap,
                13 to cborTag(258, emptyArray),
                18 to cborTag(258, emptyArray),
                19 to emptyMap,
                20 to cborTag(258, emptyArray),
            )
        val emptyWitnesses = JormanagerCbor.decodeLedger(emptyMap)
        val conwayDecoded = DijkstraBlockDecoder.member(JormanagerCbor.decodeLedger(conwayBodyBytes), emptyWitnesses, null, era = 6, top = true)
        assertThat(conwayDecoded.collateralInputs).isEmpty()
        assertThat(conwayDecoded.referenceInputs).isEmpty()
        assertThat(conwayDecoded.certificates).isEmpty()
        assertThat(conwayDecoded.withdrawals).isEmpty()
        assertThat(conwayDecoded.votes).isEmpty()
        assertThat(conwayDecoded.proposals).isEmpty()

        // Dijkstra (era = 7) still rejects empty optional collections
        assertThrows(IllegalArgumentException::class.java) {
            DijkstraBlockDecoder.member(JormanagerCbor.decodeLedger(conwayBodyBytes), emptyWitnesses, null, era = 7, top = true)
        }

        // Pre-Conway (era = 5) allows duplicate metadata labels and duplicate withdrawal keys (last-value-wins)
        val rewardAddr = ByteArray(29).also { it[0] = 0xe1.toByte() }
        val dupWithdrawals =
            cborHead(5, 2) +
                cborBytes(rewardAddr) + cborUint(100) +
                cborBytes(rewardAddr) + cborUint(250)
        val babbageBodyBytes =
            cborMap(
                0 to cborArray(inputPair),
                1 to cborArray(output),
                2 to cborUint(170_000),
                5 to dupWithdrawals,
            )
        val dupMetaMap =
            cborHead(5, 2) +
                cborUint(674) + cborUint(1) +
                cborUint(674) + cborUint(2)
        val babbageDecoded =
            DijkstraBlockDecoder.member(
                JormanagerCbor.decodeLedger(babbageBodyBytes),
                emptyWitnesses,
                JormanagerCbor.decodeLedger(dupMetaMap),
                era = 5,
                top = true,
            )
        assertThat(babbageDecoded.withdrawals).hasSize(1)
        assertThat(babbageDecoded.withdrawals.single().amount).isEqualTo(BigInteger.valueOf(250))
    }

    @Test
    fun `ChainRepositoryImpl preserves existing matching headers on backfill and Origin rollback`() {
        val jdbcTemplate = mockk<JdbcTemplate>(relaxed = true)
        val repo = ChainRepositoryImpl(jdbcTemplate)

        // Origin rollback (point == null) must never DELETE FROM chain
        repo.rollbackHeaders(null)
        io.mockk.verify(exactly = 0) { jdbcTemplate.update("DELETE FROM chain") }

        // Unknown Byron backfill slot not present in `chain` must not DELETE FROM chain
        every {
            jdbcTemplate.query(
                match<String> { it.contains("SELECT block_number, hash FROM chain WHERE slot_number = ?") },
                any<RowMapper<Pair<Long, String>>>(),
                eq(42L),
            )
        } returns emptyList()
        repo.rollbackHeaders(ChainPoint("42", "aa".repeat(32)))
        io.mockk.verify(exactly = 0) { jdbcTemplate.update("DELETE FROM chain") }

        // Matching existing headers during reconcile backfill must neither DELETE nor INSERT
        val existingRow =
            ChainBlock(
                blockNumber = 100L,
                slotNumber = 1000L,
                hash = "aa".repeat(32),
                prevHash = "bb".repeat(32),
                etaV = "cc".repeat(32),
                poolId = "dd".repeat(28),
                leaderVrf = "ee".repeat(32),
            )
        every {
            jdbcTemplate.query(
                match<String> { it.contains("SELECT block_number, slot_number, hash, prev_hash FROM chain WHERE block_number BETWEEN") },
                any<RowMapper<Any>>(),
                eq(100L),
                eq(101L),
            )
        } answers {
            val mapper = secondArg<RowMapper<Any>>()
            val rs = mockk<java.sql.ResultSet>()
            every { rs.getLong(1) } returns 100L
            every { rs.getLong(2) } returns 1000L
            every { rs.getString(3) } returns "aa".repeat(32)
            every { rs.getString(4) } returns "bb".repeat(32)
            listOf(mapper.mapRow(rs, 0))
        }
        repo.saveHeaderBatch(listOf(existingRow), reconcile = true)
        io.mockk.verify(exactly = 0) { jdbcTemplate.update(match<String> { it.startsWith("DELETE FROM chain") }, any<Long>()) }
        io.mockk.verify(exactly = 0) { jdbcTemplate.update(match<String> { it.startsWith("INSERT INTO chain") }, any<org.springframework.jdbc.core.PreparedStatementSetter>()) }
    }

    @Test
    fun `Liquibase changelog 053 widens Shelley Alonzo and Conway genesis file IDs to bigint`() {
        val sql =
            requireNotNull(
                javaClass.classLoader.getResourceAsStream("db/changelog/053-conway-compat-hardening.xml"),
            ).bufferedReader().readText()
        assertThat(sql).contains("ALTER COLUMN genesis_shelley_file_id TYPE bigint")
        assertThat(sql).contains("ALTER COLUMN genesis_alonzo_file_id TYPE bigint")
        assertThat(sql).contains("ALTER COLUMN genesis_conway_file_id TYPE bigint")
    }

    @Test
    fun `Liquibase changelog 054 widens ledger address and stake_address to text`() {
        val sql =
            requireNotNull(
                javaClass.classLoader.getResourceAsStream("db/changelog/054-widen-ledger-address.xml"),
            ).bufferedReader().readText()
        assertThat(sql).contains("ALTER COLUMN address TYPE text")
        assertThat(sql).contains("ALTER COLUMN stake_address TYPE text")
    }

    @Test
    fun `Liquibase changelog 058 replaces ledger address btree index with SHA-256 address_hash unique index`() {
        val accessor = ClassLoaderResourceAccessor()
        val database =
            DatabaseFactory.getInstance().findCorrectDatabaseImplementation(
                OfflineConnection("offline:postgresql", accessor),
            )
        val master =
            ChangeLogParserFactory
                .getInstance()
                .getParser("db/liquibase-changelog.xml", accessor)
                .parse("db/liquibase-changelog.xml", ChangeLogParameters(database), accessor)

        val paths = master.changeSets.map { it.filePath }
        val idx057 = paths.indexOfFirst { it.endsWith("057-node-public-address.xml") }
        val idx058 = paths.indexOfFirst { it.endsWith("058-ledger-address-hash-index.xml") }
        assertTrue(idx057 >= 0)
        assertTrue(idx058 > idx057)

        val sql058 =
            master.changeSets[idx058]
                .changes
                .flatMap { SqlGeneratorFactory.getInstance().generateSql(it, database).map { s -> s.toSql() } }
                .joinToString("\n")
        assertThat(sql058).contains("DROP INDEX IF EXISTS idx_ledger_address")
        assertThat(sql058).contains("ADD COLUMN IF NOT EXISTS address_hash bytea")
        assertThat(sql058).contains("sha256(convert_to(address, 'UTF8'))")
        assertThat(sql058).contains("CREATE OR REPLACE FUNCTION ledger_set_address_hash()")
        assertThat(sql058).contains("CREATE TRIGGER trg_ledger_set_address_hash")
        assertThat(sql058).contains("CREATE UNIQUE INDEX IF NOT EXISTS idx_ledger_address_hash ON ledger (address_hash)")
    }

    @Test
    fun `LedgerRepository addressHash produces 32-byte SHA-256 digest even for oversized Byron addresses`() {
        assertThat(LedgerRepository.addressHash("abc").toHexString())
            .isEqualTo("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        val oversizedByronBytes = ByteArray(8_000) { i -> if (i == 0) 0x82.toByte() else ((i * 31) and 0xff).toByte() }
        val oversizedByronText = LedgerRepository.addressText(oversizedByronBytes)
        assertThat(oversizedByronText.length).isGreaterThan(8_191)
        val hash = LedgerRepository.addressHash(oversizedByronText)
        assertThat(hash).hasLength(32)
        assertThat(LedgerRepository.addressHash(oversizedByronText).contentEquals(hash)).isTrue()
    }

    @Test
    fun `QueryTip tolerates explicit JSON nulls during Origin and Byron sync`() {
        val mapper = JorManagerJackson.createJsonMapper()
        val originTip = mapper.readValue("""{"block":null,"epoch":null,"era":null,"hash":null,"slot":null}""", com.swiftmako.jormanager.model.QueryTip::class.java)
        assertThat(originTip.era).isNull()
        assertThat(originTip.epoch).isEqualTo(0L)
        assertThat(originTip.block).isEqualTo(0L)
        assertThat(originTip.slot).isEqualTo(0L)
        assertThat(originTip.hash).isEmpty()

        val byronTip = mapper.readValue("""{"block":123,"epoch":null,"era":"Byron","hash":"abcd","slot":456}""", com.swiftmako.jormanager.model.QueryTip::class.java)
        assertThat(byronTip.era).isEqualTo("Byron")
        assertThat(byronTip.eraNumber).isEqualTo(com.swiftmako.jormanager.model.QueryTip.ERA_BYRON)
        assertThat(byronTip.epoch).isEqualTo(0L)
        assertThat(byronTip.block).isEqualTo(123L)
        assertThat(byronTip.slot).isEqualTo(456L)
        assertThat(byronTip.hash).isEqualTo("abcd")
    }

    @Test
    fun `ChainSyncProtocol multi-batch backfill across pre-existing chain rows inserts zero duplicates`() {
        com.muquit.libsodiumjna.SodiumLibrary
            .setLibraryPath("/usr/local/lib/libsodium.so")
        val jdbc = com.swiftmako.jormanager.nodeclient.protocols
            .RecordingChainJdbc()
        val b1 = CatchupFixtures.block(6, 1, previous = ByteArray(32) { 0x01 })
        val h1 = CatchupFixtures.blockHash(b1)
        val b2 = CatchupFixtures.block(6, 2, previous = h1)
        val h2 = CatchupFixtures.blockHash(b2)
        val b3 = CatchupFixtures.block(6, 3, previous = h2)
        val h3 = CatchupFixtures.blockHash(b3)
        val b4 = CatchupFixtures.block(6, 4, previous = h3)
        val h4 = CatchupFixtures.blockHash(b4)

        // Pre-seed blocks 3 and 4 (simulating upgraded v11.4.0 chain starting after a Byron gap!)
        fun toMsg(
            block: ByteArray,
            height: Long,
            hash: ByteArray,
        ): com.swiftmako.jormanager.nodeclient.protocols.chainsync.MsgRollForward {
            val frame = CatchupFixtures.rollForward(6, block, height, hash, height)
            val arr = JormanagerCbor.decodeProtocol(frame) as CborArray
            return com.swiftmako.jormanager.nodeclient.protocols.chainsync.MsgRollForwardAdapter
                .fromCborArray(arr, 21600L)
                .orElseThrow()
        }

        val m1 = toMsg(b1, 1L, h1)
        val m2 = toMsg(b2, 2L, h2)
        val m3 = toMsg(b3, 3L, h3)
        val m4 = toMsg(b4, 4L, h4)

        jdbc.seed(
            ChainBlock(blockNumber = 3L, slotNumber = m3.slotNumber, hash = m3.hash, prevHash = m3.prevHash, etaV = "11".repeat(32), poolId = "p", leaderVrf = "v"),
            ChainBlock(blockNumber = 4L, slotNumber = m4.slotNumber, hash = m4.hash, prevHash = m4.prevHash, etaV = "22".repeat(32), poolId = "p", leaderVrf = "v"),
        )

        val host = Host(id = 1L, type = "local", cardanoCliPath = "/bin/true", cardanoNodePath = "/bin/true", hostname = "localhost", sshUser = "", sshPort = 22, sshPemPath = "", nodeHomePath = "/tmp")
        val sync =
            com.swiftmako.jormanager.nodeclient.protocols.chainsync.ChainSyncProtocol(
                host = host,
                shelleyGenesisHash = ByteArray(32),
                chainBlocks = emptyList(),
                chainRepository = jdbc.repository,
                isPooltool = false,
                pooltoolService = mockk(relaxed = true),
                pooltoolApiKey = "",
                poolId = "",
                headerOnly = true,
            )
        try {
            val saveMethod =
                sync.javaClass.getDeclaredMethod("saveHeaderRuns", List::class.java).apply {
                    isAccessible = true
                }
            // Batch 1 (blocks 1..2 before the existing Shelley rows 3..4)
            saveMethod.invoke(sync, listOf(m1, m2))
            // Batch 2 (blocks 3..4 overlapping existing rows!) — must NOT insert duplicate rows
            saveMethod.invoke(sync, listOf(m3, m4))

            val rows = jdbc.rows()
            assertThat(rows.map { it.blockNumber }).containsExactly(1L, 2L, 3L, 4L).inOrder()
            assertThat(rows.map { it.blockNumber }.distinct()).hasSize(4)
        } finally {
            sync.shutdown()
        }
    }

    @Test
    fun `DijkstraBlockDecoder accepts Conway tagged witness and redeemer duplicates and Shelley oversized metadata strings while keeping later eras strict`() {
        val txHash = ByteArray(32) { 0x11 }
        val addr = byteArrayOf(0x61) + ByteArray(28) { 0x22 }
        val vkey = ByteArray(32) { 0x33 }
        val sig = ByteArray(64) { 0x44 }
        val simpleBody =
            cborMap(
                0 to cborArray(cborArray(cborBytes(txHash), cborUint(0))),
                1 to cborArray(cborArray(cborBytes(addr), cborUint(2_000_000))),
                2 to cborUint(170_000),
            )

        // 1. Conway (era = 6): #6.258-tagged duplicate witnesses on keys 0 and 4 + duplicate map-redeemer pointers (last-entry-wins)
        val vkeyWitness = cborArray(cborBytes(vkey), cborBytes(sig))
        val datum = cborUint(42)
        val redeemerPtr = cborArray(cborUint(0), cborUint(0))
        val redeemerFirst = cborArray(cborUint(10), cborArray(cborUint(100), cborUint(200)))
        val redeemerSecond = cborArray(cborUint(20), cborArray(cborUint(300), cborUint(400)))
        val dupRedeemerMap =
            cborHead(5, 2) +
                redeemerPtr + redeemerFirst +
                redeemerPtr + redeemerSecond
        val conwayWitnesses =
            cborMap(
                0 to cborTag(258, cborArray(vkeyWitness, vkeyWitness)),
                4 to cborTag(258, cborArray(datum, datum)),
                5 to dupRedeemerMap,
            )
        val conwayMember =
            DijkstraBlockDecoder.member(
                body = JormanagerCbor.decodeLedger(simpleBody),
                witnesses = JormanagerCbor.decodeLedger(conwayWitnesses),
                aux = null,
                top = true,
                era = 6,
            )
        assertThat(conwayMember.witnessData.datums).hasSize(1)
        assertThat(conwayMember.witnessData.redeemers).hasSize(1)
        assertThat(
            conwayMember.witnessData.redeemers
                .single()
                .memory
        ).isEqualTo(BigInteger.valueOf(300))
        assertThat(
            conwayMember.witnessData.redeemers
                .single()
                .steps
        ).isEqualTo(BigInteger.valueOf(400))

        // Dijkstra (era = 7) still rejects #6.258-tagged duplicate witnesses and duplicate redeemer pointers
        assertThrows(IllegalArgumentException::class.java) {
            DijkstraBlockDecoder.member(
                body = JormanagerCbor.decodeLedger(simpleBody),
                witnesses = JormanagerCbor.decodeLedger(conwayWitnesses),
                aux = null,
                top = true,
                era = 7,
            )
        }

        // 2. Shelley (era = 1) allowed >64-byte metadata strings; Allegra..Dijkstra (era >= 2) enforce <= 64 bytes
        val longBytes = ByteArray(80) { 0x61 }
        val longMetaMap = cborHead(5, 1) + cborUint(1) + cborBytes(longBytes)
        val emptyWitnesses = JormanagerCbor.decodeLedger(cborHead(5, 0))
        val shelleyMember =
            DijkstraBlockDecoder.member(
                body = JormanagerCbor.decodeLedger(simpleBody),
                witnesses = emptyWitnesses,
                aux = JormanagerCbor.decodeLedger(longMetaMap),
                top = true,
                era = 1,
            )
        assertThat(shelleyMember.auxiliaryData).isNotNull()

        for (era in 2..7) {
            assertThrows(IllegalArgumentException::class.java) {
                DijkstraBlockDecoder.member(
                    body = JormanagerCbor.decodeLedger(simpleBody),
                    witnesses = emptyWitnesses,
                    aux = JormanagerCbor.decodeLedger(longMetaMap),
                    top = true,
                    era = era,
                )
            }
        }
    }

    @Test
    fun `Liquibase changelog 055 widens nodes pool_cost and kes_expire_time_sec to bigint`() {
        val sql =
            requireNotNull(
                javaClass.classLoader.getResourceAsStream("db/changelog/055-widen-node-numeric-columns.xml"),
            ).bufferedReader().readText()
        assertThat(sql).contains("ALTER COLUMN pool_cost TYPE bigint")
        assertThat(sql).contains("ALTER COLUMN kes_expire_time_sec TYPE bigint")
    }

    @Test
    fun `Liquibase changelog 056 and DijkstraBlockDecoder support Musashi uncompressed 192B BLS keys and 96B proofs`() {
        val sql =
            requireNotNull(
                javaClass.classLoader.getResourceAsStream("db/changelog/056-dijkstra-bls-uncompressed-lengths.xml"),
            ).bufferedReader().readText()
        assertThat(sql).contains("octet_length(public_key) IN (96, 192)")
        assertThat(sql).contains("octet_length(proof) IN (48, 96)")

        val txHash = ByteArray(32) { 0x11 }
        val addr = byteArrayOf(0x61) + ByteArray(28) { 0x22 }
        val rewardAddr = byteArrayOf(0xe0.toByte()) + ByteArray(28) { 0x33 }
        val poolOp = ByteArray(28) { 0x44 }
        val vrf = ByteArray(32) { 0x55 }
        val owner = ByteArray(28) { 0x66 }
        val blsPub192 = ByteArray(192) { 0x77 }
        val blsProof96 = ByteArray(96) { 0x88.toByte() }
        val poolRegCert =
            cborArray(
                cborUint(3),
                cborBytes(poolOp),
                cborBytes(vrf),
                cborArray(cborBytes(blsPub192), cborBytes(blsProof96)),
                cborUint(1_000_000_000),
                cborUint(170_000_000),
                cborTag(30, cborArray(cborUint(1), cborUint(20))),
                cborBytes(rewardAddr),
                cborTag(258, cborArray(cborBytes(owner))),
                cborArray(),
                byteArrayOf(0xf6.toByte()),
            )
        val bodyBytes =
            cborMap(
                0 to cborTag(258, cborArray(cborArray(cborBytes(txHash), cborUint(0)))),
                1 to cborArray(cborArray(cborBytes(addr), cborUint(2_000_000))),
                2 to cborUint(170_000),
                4 to cborTag(258, cborArray(poolRegCert)),
            )
        val decoded =
            DijkstraBlockDecoder.member(
                body = JormanagerCbor.decodeLedger(bodyBytes),
                witnesses = JormanagerCbor.decodeLedger(cborHead(5, 0)),
                aux = null,
                top = true,
                era = 7,
            )
        val params = requireNotNull(decoded.certificates.single().poolParameters)
        assertThat(params.blsPublicKey).isEqualTo(blsPub192)
        assertThat(params.blsProof).isEqualTo(blsProof96)

        // Mismatched (192B pubkey paired with 48B compressed proof) is rejected
        val badCert =
            cborArray(
                cborUint(3),
                cborBytes(poolOp),
                cborBytes(vrf),
                cborArray(cborBytes(blsPub192), cborBytes(ByteArray(48) { 0x88.toByte() })),
                cborUint(1_000_000_000),
                cborUint(170_000_000),
                cborTag(30, cborArray(cborUint(1), cborUint(20))),
                cborBytes(rewardAddr),
                cborTag(258, cborArray(cborBytes(owner))),
                cborArray(),
                byteArrayOf(0xf6.toByte()),
            )
        val badBody =
            cborMap(
                0 to cborTag(258, cborArray(cborArray(cborBytes(txHash), cborUint(0)))),
                1 to cborArray(cborArray(cborBytes(addr), cborUint(2_000_000))),
                2 to cborUint(170_000),
                4 to cborTag(258, cborArray(badCert)),
            )
        assertThrows(IllegalArgumentException::class.java) {
            DijkstraBlockDecoder.member(
                body = JormanagerCbor.decodeLedger(badBody),
                witnesses = JormanagerCbor.decodeLedger(cborHead(5, 0)),
                aux = null,
                top = true,
                era = 7,
            )
        }
    }

    @Test
    fun `Host dialAddress, Node OBSERVER_PRIORITY, and CardanoNetworkEpochs handle local LAN hosts, virtual pools, and Musashi magic 164`() {
        val localLanHost = Host(1L, "local", "/bin/cli", "/bin/node", "192.168.1.50", "user", nodeHomePath = "/nodes")
        val remoteHost = localLanHost.copy(id = 2L, type = "remote")
        assertThat(localLanHost.dialAddress(null)).isEqualTo("127.0.0.1")
        assertThat(localLanHost.dialAddress("0.0.0.0")).isEqualTo("127.0.0.1")
        assertThat(localLanHost.dialAddress("::")).isEqualTo("127.0.0.1")
        assertThat(localLanHost.dialAddress("127.0.0.5")).isEqualTo("127.0.0.5")
        assertThat(remoteHost.dialAddress("127.0.0.1")).isEqualTo("192.168.1.50")

        fun node(
            id: Long,
            type: String,
            isDefault: Boolean = false,
            isDeleted: Boolean = false,
        ) = Node(
            id = id,
            hostId = 1L,
            color = "#000",
            type = type,
            processorThreads = 2,
            name = "n$id",
            listen = "0.0.0.0",
            port = 3001,
            promPort = 12798,
            genesisByronFileId = 1L,
            genesisShelleyFileId = 2L,
            genesisAlonzoFileId = 3L,
            genesisConwayFileId = 4L,
            configFileId = 5L,
            isDefault = isDefault,
            isDeleted = isDeleted,
        )

        val candidates =
            listOf(
                node(1L, "pool", isDefault = true),
                node(2L, "relay", isDeleted = true, isDefault = true),
                node(3L, "core", isDefault = false),
                node(4L, "relay", isDefault = false),
                node(5L, "core", isDefault = true),
            )
        val ranked = candidates.filter(Node::hasStandaloneProcess).sortedWith(Node.OBSERVER_PRIORITY)
        assertThat(ranked.map { it.id }).containsExactly(5L, 4L, 3L).inOrder()

        fun shelley(
            networkId: String,
            magic: Long,
        ) = com.swiftmako.jormanager.model.GenesisShelley(
            activeSlotsCoeff = BigDecimal("0.05"),
            networkId = networkId,
            networkMagic = magic,
            slotLength = 1L,
            epochLength = 432_000L,
            slotsPerKESPeriod = 129_600L,
            systemStart = "2026-01-01T00:00:00Z",
            maxKESEvolutions = 62L,
        )
        assertThat(
            com.swiftmako.jormanager.utils.CardanoNetworkEpochs
                .byronToShelleyEpochs(shelley("Testnet", 164L))
        ).isEqualTo(0L)
        assertThat(
            com.swiftmako.jormanager.utils.CardanoNetworkEpochs
                .byronToShelleyEpochs(shelley("Testnet", 2L))
        ).isEqualTo(0L)
        assertThat(
            com.swiftmako.jormanager.utils.CardanoNetworkEpochs
                .byronToShelleyEpochs(shelley("Testnet", 1L))
        ).isEqualTo(4L)
        assertThat(
            com.swiftmako.jormanager.utils.CardanoNetworkEpochs
                .byronToShelleyEpochs(shelley("Testnet", 1_097_911_063L))
        ).isEqualTo(74L)
        assertThat(
            com.swiftmako.jormanager.utils.CardanoNetworkEpochs
                .byronToShelleyEpochs(shelley("Mainnet", 764_824_073L))
        ).isEqualTo(208L)
    }

    @Test
    fun `PoolRegistrationCertificateBuilder recovers staking accounts by key-hash when stored IDs are -1 or soft-deleted and PoolLedgerParser parses 11x keys`() {
        val poolHash = "aa".repeat(28)
        val ownerHash = "bb".repeat(28)
        val rewardHash = "cc".repeat(28)
        val vrfHash = "dd".repeat(32)

        // 1. PoolLedgerParser 11.x "stakePools" and "futureStakePoolParams" keys
        val ledgerJson =
            """
            {
              "stateBefore": {
                "esLState": {
                  "certState": {
                    "pstate": {
                      "stakePools": {
                        "$poolHash": {"pledge": 1000000000, "cost": 340000000, "margin": 0.02}
                      },
                      "futureStakePoolParams": {
                        "$poolHash": {"pledge": 2500000000, "cost": 340000000, "margin": 0.01}
                      }
                    }
                  }
                }
              }
            }
            """.trimIndent()
        val parsedLedger = PoolLedgerParser(JorManagerJackson.createJsonMapper(), setOf(poolHash)).parse(ledgerJson)
        assertThat(parsedLedger.poolIdToLedgerParams[poolHash]?.pledge).isEqualTo(BigInteger.valueOf(1_000_000_000L))
        assertThat(parsedLedger.poolIdToFutureLedgerParams[poolHash]?.pledge).isEqualTo(BigInteger.valueOf(2_500_000_000L))

        // 2. PoolRegistrationCertificateBuilder recovers owner (-1) and reward (soft-deleted ID 21 -> active ID 25)
        val poolState =
            json.readTree(
                """
                {
                  "$poolHash": {
                    "futureStakePoolParams": null,
                    "stakePoolParams": {
                      "cost": 340000000,
                      "margin": 0.02,
                      "metadata": null,
                      "owners": ["$ownerHash"],
                      "pledge": 1000000000,
                      "publicKey": "$poolHash",
                      "relays": [],
                      "rewardAccount": {"credential": {"keyHash": "$rewardHash"}, "network": "Mainnet"},
                      "vrf": "$vrfHash"
                    },
                    "retiring": null,
                    "deposits": 500000000
                  }
                }
                """.trimIndent(),
            )
        val files = mockk<FileRepository>()
        val wallets = mockk<WalletRepository>()
        val keys = mockk<LeiosKeyRepository>()
        val walletUtils = mockk<WalletUtils>()
        val eras = mockk<CardanoRepository>()
        val snapshots = mockk<ProtocolParametersRepository>()
        val host = Host(1L, "local", "/bin/cardano-cli", "/bin/cardano-node", "host", "user", nodeHomePath = "/nodes")
        val observer =
            Node(
                id = 1L,
                hostId = 1L,
                color = "#000",
                type = "relay",
                processorThreads = 2,
                name = "relay",
                listen = "127.0.0.1",
                port = 3001,
                promPort = 12798,
                genesisByronFileId = 1L,
                genesisShelleyFileId = 2L,
                genesisAlonzoFileId = 3L,
                genesisConwayFileId = 4L,
                configFileId = 5L,
                isDefault = true,
            )
        val legacyPool =
            observer.copy(
                id = 2L,
                type = "core",
                name = "core",
                isDefault = false,
                poolId = poolHash,
                coreVKeyId = 10L,
                coreSKeyId = 11L,
                vrfVKeyId = 12L,
                ownerStakingAccountId = -1L,
                rewardsStakingAccountId = 21L,
            )
        val deletedReward =
            WalletEntry(
                id = 21L,
                name = "old-reward",
                type = "stake",
                paymentAddr = "addr1old",
                stakingVkey = File(31L, "old-reward.vkey", "{}"),
                deleted = true,
            )
        val reimportedOwner =
            WalletEntry(
                id = 24L,
                name = "owner",
                type = "stake",
                paymentAddr = "addr1owner",
                stakingVkey = File(34L, "owner.vkey", """{"key":"owner"}"""),
                stakingSkey = File(35L, "owner.skey", "{}"),
            )
        val reimportedReward =
            WalletEntry(
                id = 25L,
                name = "reward",
                type = "stake",
                paymentAddr = "addr1reward",
                stakingVkey = File(36L, "reward.vkey", """{"key":"reward"}"""),
                stakingSkey = File(37L, "reward.skey", "{}"),
            )

        every { walletUtils.isValidSpendingPassword("secret") } returns true
        every { eras.networkKey(any()) } returns "mainnet"
        every { wallets.findById(21L) } returns Optional.of(deletedReward)
        every { wallets.findAllNotDeleted() } returns listOf(reimportedOwner, reimportedReward)
        every { files.findById(10L) } returns Optional.of(File(10L, "cold.vkey", "{}"))
        every { files.findById(12L) } returns Optional.of(File(12L, "vrf.vkey", "{}"))
        every { snapshots.query(any(), any(), any(), eq("conway"), any(), any()) } returns """{"minPoolCost":170000000}"""

        val writtenFiles = mutableMapOf<String, String>()
        mockkConstructor(HostConnection::class)
        try {
            every { anyConstructed<HostConnection>().commandWriteFile(any(), any()) } answers {
                writtenFiles[firstArg()] = secondArg()
                ""
            }
            every { anyConstructed<HostConnection>().commandArgs(any()) } answers {
                val args = firstArg<List<String>>()
                when {
                    "stake-pool" in args && "id" in args -> poolHash
                    "key-hash-VRF" in args -> vrfHash
                    "stake-address" in args && "key-hash" in args -> {
                        val vkeyPath = args.last()
                        if (writtenFiles[vkeyPath]?.contains("owner") == true) ownerHash else rewardHash
                    }
                    else -> ""
                }
            }

            val builder = PoolRegistrationCertificateBuilder(json, files, wallets, keys, walletUtils, eras, snapshots)
            val result =
                builder.build(
                    host = host,
                    observer = observer,
                    pool = legacyPool,
                    era = "conway",
                    networkArgs = listOf("--mainnet"),
                    poolState = poolState,
                    action = "update",
                    keyId = null,
                    password = "secret",
                    prefix = "/tmp/jormanager-pool-registration-${UUID.randomUUID()}",
                )
            assertThat(result.ownerAccountIds).containsExactly(24L)
            assertThat(result.rewardAccountId).isEqualTo(25L)
            assertThat(result.signingFileIds).containsExactly(11L, 35L).inOrder()
        } finally {
            unmockkConstructor(HostConnection::class)
        }
    }

    @Test
    fun `NodeConfigurationFiles resolves CheckpointsFile via declared filename fallback when custom config name lacks matching prefix`() {
        val emptyJsonHash =
            com.swiftmako.jormanager.utils.Blake2b
                .hash256("{}".toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        val shelleyContent = """{"networkMagic":2,"systemStart":"1970-01-01T00:00:00Z"}"""
        val shelleyHash =
            com.swiftmako.jormanager.utils.Blake2b
                .hash256(shelleyContent.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        val customConfigContent =
            """{
                "${'$'}schema":"https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
                "Version":5,
                "MinNodeVersion":"12.0.0",
                "Configuration":{
                    "Protocol":{
                        "RequiresNetworkMagic":"RequiresMagic",
                        "ShelleyGenesisHash":"$shelleyHash",
                        "AlonzoGenesisHash":"$emptyJsonHash",
                        "ConwayGenesisHash":"$emptyJsonHash",
                        "CheckpointsFile":"preview-checkpoints.json"
                    }
                }
            }"""
        val storedFiles =
            mapOf(
                1L to File(1L, "preview-byron-genesis.json", """{"protocolConsts":{"protocolMagic":2},"startTime":0}"""),
                2L to File(2L, "preview-shelley-genesis.json", shelleyContent),
                3L to File(3L, "preview-alonzo-genesis.json", "{}"),
                4L to File(4L, "preview-conway-genesis.json", "{}"),
                5L to File(5L, "custom-operator-config.json", customConfigContent),
                6L to File(6L, "preview-topology.json", """{"localRoots":[],"publicRoots":[]}"""),
            )
        val repo = mockk<FileRepository>()
        every { repo.findById(any()) } answers { Optional.ofNullable(storedFiles[firstArg()]) }
        every { repo.findByName("custom-operator-checkpoints.json") } returns null
        every { repo.findByName("preview-checkpoints.json") } returns File(7L, "preview-checkpoints.json", """{"checkpoints":[]}""")

        val resolved =
            NodeConfigurationFiles(repo).resolve(
                CreateNodeRequest(
                    requestId = UUID.randomUUID().toString(),
                    spendingPassword = "secret",
                    color = "#123456",
                    hostId = 1L,
                    parentId = null,
                    name = "relay1",
                    isDefault = true,
                    type = "relay",
                    processorThreads = 2,
                    listen = "0.0.0.0",
                    port = 3001,
                    genesisByronFileId = 1L,
                    genesisShelleyFileId = 2L,
                    genesisAlonzoFileId = 3L,
                    genesisConwayFileId = 4L,
                    configFileId = 5L,
                    topologyFileId = 6L,
                    generateColdKeys = false,
                    coldSKey = null,
                    coldVKey = null,
                    coldCounter = null,
                    generateVRFKeys = false,
                    vrfSKey = null,
                    vrfVKey = null,
                    generateKESKeys = false,
                    kesSKey = null,
                    kesVKey = null,
                    registrationFeesAccount = null,
                    ownerStakingAccount = null,
                    rewardsStakingAccount = null,
                    poolPledge = null,
                    poolCost = null,
                    poolMargin = "0.0",
                    relays = null,
                    metadata = null,
                    sudoPassword = "",
                ),
            )
        assertThat(resolved["checkpoints.json"]?.toString(Charsets.UTF_8)).isEqualTo("""{"checkpoints":[]}""")
    }

    // Minimal CBOR encoding helpers for historical block decoder tests
    private fun cborHead(
        major: Int,
        value: Long
    ): ByteArray {
        val out = ByteArrayOutputStream()
        val prefix = major shl 5
        when {
            value < 24 -> out.write(prefix or value.toInt())
            value <= 0xff -> {
                out.write(prefix or 24)
                out.write(value.toInt())
            }
            value <= 0xffff -> {
                out.write(prefix or 25)
                out.write((value shr 8).toInt())
                out.write(value.toInt())
            }
            else -> {
                out.write(prefix or 26)
                for (shift in 24 downTo 0 step 8) out.write((value shr shift).toInt())
            }
        }
        return out.toByteArray()
    }

    private fun cborUint(value: Long): ByteArray = cborHead(0, value)

    private fun cborBytes(bytes: ByteArray): ByteArray = cborHead(2, bytes.size.toLong()) + bytes

    private fun cborArray(vararg items: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(cborHead(4, items.size.toLong()))
        items.forEach(out::write)
        return out.toByteArray()
    }

    private fun cborMap(vararg entries: Pair<Int, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(cborHead(5, entries.size.toLong()))
        entries.forEach { (k, v) ->
            out.write(cborUint(k.toLong()))
            out.write(v)
        }
        return out.toByteArray()
    }

    private fun cborTag(
        tag: Long,
        inner: ByteArray
    ): ByteArray = cborHead(6, tag) + inner
}
