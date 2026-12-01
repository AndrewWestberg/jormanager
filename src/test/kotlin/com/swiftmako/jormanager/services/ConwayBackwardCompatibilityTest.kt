package com.swiftmako.jormanager.services

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.WalletEntry
import com.swiftmako.jormanager.model.ChainPoint
import com.swiftmako.jormanager.model.GenesisShelley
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
import com.swiftmako.jormanager.utils.CborSpans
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
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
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
        val host = Host(1L, "local", "/bin/cardano-cli", "/bin/cardano-node", "host", "user", nodeHomePath = "/nodes", jcliPath = null)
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
                    body = CborSpans.parse(bodyBytes),
                    witnesses = CborSpans.parse(witnessBytes),
                    aux = null,
                    top = true,
                    era = era,
                )
            assertThat(member.collateralInputs).isEmpty()
            assertThat(member.referenceInputs).isEmpty()
            assertThat(member.guards).hasSize(1)
            assertThat(member.witnessData.datums).hasSize(2)
        }

        // Era 6 (Conway) and Era 7 (Dijkstra) must still reject empty collateral/reference inputs.
        for (era in listOf(6, 7)) {
            assertThrows(IllegalArgumentException::class.java) {
                DijkstraBlockDecoder.member(
                    body = CborSpans.parse(bodyBytes),
                    witnesses = CborSpans.parse(witnessBytes),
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
                body = CborSpans.parse(simpleBody),
                witnesses = CborSpans.parse(invalidDatumWitness),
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
                "RequiresNetworkMagic":"RequiresMagic",
                "ByronGenesisHash":"$byronHash",
                "ShelleyGenesisHash":"$shelleyHash",
                "AlonzoGenesisHash":"$emptyHash",
                "ConwayGenesisHash":"$emptyHash"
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
        val localHost = Host(1L, "local", "/bin/cardano-cli", "/bin/cardano-node", "localhost", "user", nodeHomePath = "/nodes", jcliPath = null)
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
            val spentDeleted = LedgerRepository.pruneSpentUtxos(network, BigDecimal.valueOf(190_000L))
            assertThat(spentDeleted).isEqualTo(1L)

            val archivalPruned = LedgerRepository.pruneArchivalHistory(network, BigDecimal.valueOf(100_000L), minRetainedInclusions = 1)
            assertThat(archivalPruned).isEqualTo(1L)

            // Live UTxO at addr2 must still be queryable with full lovelace balance even after archival block 1 was pruned.
            val addr2Text = LedgerRepository.addressText(addr2)
            val live = LedgerRepository.queryUtxos(network, setOf(addr2Text))[addr2Text].orEmpty()
            assertThat(live).hasSize(1)
            assertThat(live.single().lovelace).isEqualTo(BigInteger.valueOf(49_000_000L))

            // Legacy pruning via LedgerPruningService removes the 2 legacy rows when legacyPruningEnabled = true.
            val moshi = Configuration().getMoshi()
            val pruningService =
                LedgerPruningService(
                    dataSource = pool,
                    nodeRepository = mockk<NodeRepository>(relaxed = true),
                    fileRepository = mockk<FileRepository>(relaxed = true),
                    cardanoRepository = mockk<CardanoRepository>(relaxed = true),
                    shelleyGenesisAdapter = moshi.adapter(GenesisShelley::class.java),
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
