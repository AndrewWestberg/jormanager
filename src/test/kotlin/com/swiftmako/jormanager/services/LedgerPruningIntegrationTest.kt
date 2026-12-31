package com.swiftmako.jormanager.services

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.ChainPoint
import com.swiftmako.jormanager.monitors.LedgerPruneMonitor
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.DecodedGenesisOutput
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.LedgerBlockDecoder
import com.swiftmako.jormanager.nodeclient.protocols.fixtures.CatchupFixtures
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.LedgerDao
import com.swiftmako.jormanager.repositories.LedgerRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.spring.config.Configuration
import com.swiftmako.jormanager.tables.ChainInclusionsTable
import com.swiftmako.jormanager.tables.LedgerAssetsTable
import com.swiftmako.jormanager.tables.LedgerTable
import com.swiftmako.jormanager.tables.LedgerUtxoAssetsTable
import com.swiftmako.jormanager.tables.LedgerUtxosTable
import com.swiftmako.jormanager.tables.SyncStatesTable
import com.swiftmako.jormanager.tables.TransactionBatchesTable
import com.swiftmako.jormanager.tables.TransactionMembersTable
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import io.mockk.every
import io.mockk.mockk
import java.math.BigDecimal
import java.math.BigInteger
import java.net.URI
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import liquibase.command.CommandScope
import liquibase.database.DatabaseFactory
import liquibase.database.jvm.JdbcConnection
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.springframework.messaging.simp.SimpMessagingTemplate
import tools.jackson.databind.json.JsonMapper

/** Opt-in real PostgreSQL verification using a disposable UUID sibling database. */
class LedgerPruningIntegrationTest {
    private val json = JsonMapper.builder().build()
    private val jsonMapper = Configuration().getJsonMapper()
    private val url = System.getenv("JORMANAGER_TEST_DATABASE_URL")

    private fun <T> withDatabase(body: (DataSource, ChainIngestionCoordinator) -> T): T {
        assumeTrue(!url.isNullOrBlank(), "Set JORMANAGER_TEST_DATABASE_URL to a disposable local PostgreSQL database")
        val target = URI(requireNotNull(url).removePrefix("jdbc:"))
        require(
            target.scheme == "postgresql" && target.host in setOf("localhost", "127.0.0.1") &&
                target.path.matches(Regex("/jormanager_test_[a-zA-Z0-9_]+"))
        ) { "Only a dedicated local jormanager_test_* database is allowed" }
        val name = "jormanager_test_prune_" + UUID.randomUUID().toString().replace("-", "")
        val sibling = "jdbc:" + URI(target.scheme, target.userInfo, target.host, target.port, "/$name", target.query, null)
        var created = false
        var pool: HikariDataSource? = null
        var db: Database? = null
        try {
            DriverManager.getConnection(url).use { conn ->
                conn.createStatement().use { stmt -> stmt.execute("CREATE DATABASE $name") }
            }
            created = true
            DriverManager.getConnection(sibling).use { conn ->
                val migration = DatabaseFactory.getInstance().findCorrectDatabaseImplementation(JdbcConnection(conn))
                CommandScope("update")
                    .addArgumentValue("database", migration)
                    .addArgumentValue("changelogFile", "db/liquibase-changelog.xml")
                    .execute()
            }
            val config = HikariConfig().apply {
                jdbcUrl = sibling
                isAutoCommit = false
                connectionTimeout = 120_000L
                maximumPoolSize = 20
                minimumIdle = 2
                maxLifetime = 600_000L
                validationTimeout = 12_000L
                idleTimeout = 12_000L
            }
            pool = HikariDataSource(config)
            db = Database.connect(pool)
            val coordinator = ChainIngestionCoordinator(
                BatchEffectProjector(json),
                mock(SimpMessagingTemplate::class.java),
                Configuration().getRefreshWalletChannel(),
                mockk<LedgerDao>(relaxed = true),
            )
            return body(pool, coordinator)
        } finally {
            db?.let { TransactionManager.closeAndUnregister(it) }
            pool?.close()
            if (created) {
                DriverManager.getConnection(url).use { conn ->
                    conn.createStatement().use { stmt -> stmt.execute("DROP DATABASE $name WITH (FORCE)") }
                }
            }
        }
    }

    private fun createService(
        dataSource: DataSource,
        batchSize: Int = 250,
        vacuumEnabled: Boolean = true,
        minRetainedInclusions: Int = 1,
    ): LedgerPruningService {
        val nodeRepository = mockk<NodeRepository>()
        every { nodeRepository.findAll() } returns emptyList()
        return LedgerPruningService(
            dataSource = dataSource,
            nodeRepository = nodeRepository,
            fileRepository = mockk<FileRepository>(relaxed = true),
            cardanoRepository = mockk<CardanoRepository>(relaxed = true),
            jsonMapper = jsonMapper,
            inactivityMinutes = 30L,
            batchSize = batchSize,
            vacuumEnabled = vacuumEnabled,
            minRetainedInclusions = minRetainedInclusions,
        )
    }

    private fun addressBytes(index: Int): ByteArray {
        val bytes = ByteArray(57)
        bytes[0] = 0x00 // testnet base address with stake credential
        for (i in 1..28) {
            bytes[i] = ((index ushr ((i % 4) * 8)) xor i).toByte()
        }
        for (i in 29..56) {
            bytes[i] = (((index + 7) ushr ((i % 4) * 8)) xor i).toByte()
        }
        return bytes
    }

    private fun txHash(seed: Int): ByteArray {
        val bytes = ByteArray(32)
        bytes[0] = (seed ushr 24).toByte()
        bytes[1] = (seed ushr 16).toByte()
        bytes[2] = (seed ushr 8).toByte()
        bytes[3] = seed.toByte()
        for (i in 4 until 32) {
            bytes[i] = (seed * 31 + i).toByte()
        }
        return bytes
    }

    @Test
    fun prunesEligibleSpentUtxosAndAllOrphanedAddressesWhileProtectingRecentAndActiveState() =
        withDatabase { dataSource, coordinator ->
            val network = "testnet:42"
            val genesisHash = "aa".repeat(32)
            val activeAddrBytes = addressBytes(1)
            val oldSpentOnlyAddrBytes = addressBytes(2)
            val boundaryEligibleAddrBytes = addressBytes(3)
            val boundaryProtectedAddrBytes = addressBytes(4)
            val mixedActiveAndOldAddrBytes = addressBytes(5)
            val legacyAddrBytes = addressBytes(6)

            val genesisOutputs = listOf(
                DecodedGenesisOutput(txHash(1), activeAddrBytes, BigInteger.valueOf(10_000_000L)),
                DecodedGenesisOutput(txHash(2), oldSpentOnlyAddrBytes, BigInteger.valueOf(20_000_000L)),
                DecodedGenesisOutput(txHash(3), boundaryEligibleAddrBytes, BigInteger.valueOf(30_000_000L)),
                DecodedGenesisOutput(txHash(4), boundaryProtectedAddrBytes, BigInteger.valueOf(40_000_000L)),
                DecodedGenesisOutput(txHash(5), mixedActiveAndOldAddrBytes, BigInteger.valueOf(50_000_000L)),
                DecodedGenesisOutput(txHash(55), mixedActiveAndOldAddrBytes, BigInteger.valueOf(60_000_000L)),
            )
            coordinator.registerNetwork(network, genesisHash, genesisOutputs)

            val incOld = insertInclusion(network, slot = 200L, height = 10L)
            val incBoundaryEligible = insertInclusion(network, slot = 1_200L, height = 20L)
            val incBoundaryProtected = insertInclusion(network, slot = 1_201L, height = 21L)
            val incTip = insertInclusion(network, slot = 3_000L, height = 100L)

            transaction {
                // Spend oldSpentOnly at slot 200 (2800s ago >= 1800s) and attach an asset link to verify cascade
                val assetId = LedgerAssetsTable
                    .insert {
                        it[policy] = "bb".repeat(28)
                        it[name] = "746f6b656e"
                        it[image] = ""
                        it[description] = null
                    }[LedgerAssetsTable.id]
                    .value
                val oldUtxoId = LedgerUtxosTable
                    .selectAll()
                    .where { LedgerUtxosTable.txId eq txHash(2).toHexString() }
                    .single()[LedgerUtxosTable.id]
                    .value
                LedgerUtxoAssetsTable.insert {
                    it[ledgerUtxoId] = oldUtxoId
                    it[ledgerAssetId] = assetId
                    it[amount] = "100"
                }

                LedgerRepository.spend(
                    LedgerRepository.ProjectionContext(network, incOld, 10.toBigDecimal(), 200.toBigDecimal(), false),
                    txHash(2),
                    0,
                )
                // Spend boundaryEligible at slot 1200 (3000 - 1200 = 1800s == exactly 30m -> eligible)
                LedgerRepository.spend(
                    LedgerRepository.ProjectionContext(network, incBoundaryEligible, 20.toBigDecimal(), 1_200.toBigDecimal(), false),
                    txHash(3),
                    0,
                )
                // Spend boundaryProtected at slot 1201 (3000 - 1201 = 1799s < 30m -> MUST be retained!)
                LedgerRepository.spend(
                    LedgerRepository.ProjectionContext(network, incBoundaryProtected, 21.toBigDecimal(), 1_201.toBigDecimal(), false),
                    txHash(4),
                    0,
                )
                // Spend ONE of mixedActiveAndOldAddr's two UTxOs at slot 200; the second remains unspent
                LedgerRepository.spend(
                    LedgerRepository.ProjectionContext(network, incOld, 10.toBigDecimal(), 200.toBigDecimal(), false),
                    txHash(5),
                    0,
                )

                // Insert 600 pre-existing historical orphaned addresses across multiple batch windows
                repeat(600) { idx ->
                    LedgerTable.insert {
                        it[address] = LedgerRepository.addressText(addressBytes(1_000 + idx))
                        it[stakeAddress] = null
                    }
                }

                // Insert an unassigned legacy spent UTxO (network_key IS NULL) — must remain untouched
                val legacyLedgerId = LedgerTable
                    .insert {
                        it[address] = LedgerRepository.addressText(legacyAddrBytes)
                        it[stakeAddress] = null
                    }[LedgerTable.id]
                    .value
                LedgerUtxosTable.insert {
                    it[ledgerId] = legacyLedgerId
                    it[networkKey] = null
                    it[txId] = txHash(999).toHexString()
                    it[txIx] = 0
                    it[lovelace] = "1234567"
                    it[blockCreated] = BigDecimal.ONE
                    it[slotCreated] = BigDecimal.ONE
                    it[blockSpent] = BigDecimal.TEN
                    it[slotSpent] = BigDecimal.TEN
                    it[spendingInclusionId] = null
                    it[outputOccurrenceId] = null
                }

                SyncStatesTable.update({ SyncStatesTable.network eq network }) {
                    it[completeInclusion] = incTip
                    it[status] = "complete"
                }
            }

            val service = createService(dataSource, batchSize = 150)
            val sweep = service.pruneOnce()

            assertThat(sweep.skipped).isFalse()
            assertThat(sweep.networksEvaluated).isEqualTo(1)
            // txHash(2), txHash(3), and txHash(5) were spent >= 30 minutes ago (3 UTxOs)
            assertThat(sweep.spentUtxosDeleted).isEqualTo(3L)
            // 600 historical orphans + oldSpentOnlyAddr + boundaryEligibleAddr = 602 orphaned addresses purged in 1 sweep!
            assertThat(sweep.orphanedAddressesDeleted).isEqualTo(602L)
            assertThat(sweep.vacuumCompleted).isTrue()

            val activeAddr = LedgerRepository.addressText(activeAddrBytes)
            val oldSpentAddr = LedgerRepository.addressText(oldSpentOnlyAddrBytes)
            val boundaryEligibleAddr = LedgerRepository.addressText(boundaryEligibleAddrBytes)
            val boundaryProtectedAddr = LedgerRepository.addressText(boundaryProtectedAddrBytes)
            val mixedAddr = LedgerRepository.addressText(mixedActiveAndOldAddrBytes)
            val legacyAddr = LedgerRepository.addressText(legacyAddrBytes)

            transaction {
                val remainingAddresses = LedgerTable.selectAll().map { it[LedgerTable.address] }.toSet()
                assertThat(remainingAddresses).containsExactly(
                    activeAddr,
                    boundaryProtectedAddr,
                    mixedAddr,
                    legacyAddr,
                )
                assertThat(remainingAddresses).doesNotContain(oldSpentAddr)
                assertThat(remainingAddresses).doesNotContain(boundaryEligibleAddr)

                // Cascaded asset link for pruned UTxO is gone, while LedgerAssetsTable catalog stays intact
                assertThat(LedgerUtxoAssetsTable.selectAll().count()).isEqualTo(0L)
                assertThat(LedgerAssetsTable.selectAll().count()).isEqualTo(1L)

                // Unassigned legacy row is untouched
                assertThat(LedgerUtxosTable.selectAll().where { LedgerUtxosTable.networkKey.isNull() }.count()).isEqualTo(1L)

                // Short-range rollback of slot 1201 (< 30m old) still restores boundaryProtectedAddr's UTxO!
                LedgerRepository.rollbackProjection(network, incBoundaryProtected)
            }

            val restoredBalances = LedgerRepository.queryUtxos(
                network,
                setOf(activeAddr, boundaryProtectedAddr, mixedAddr, oldSpentAddr),
            )
            assertThat(restoredBalances.getValue(activeAddr).single().lovelace).isEqualTo(BigInteger.valueOf(10_000_000L))
            assertThat(restoredBalances.getValue(boundaryProtectedAddr).single().lovelace).isEqualTo(BigInteger.valueOf(40_000_000L))
            assertThat(restoredBalances.getValue(mixedAddr).single().lovelace).isEqualTo(BigInteger.valueOf(60_000_000L))
            assertThat(restoredBalances[oldSpentAddr]).isNull()
        }

    @Test
    fun reducesPhysicalDatabaseSizeUsesIndexesWithoutSeqScansAndKeepsWalletQueriesUnder200ms() =
        withDatabase { dataSource, coordinator ->
            val network = "mainnet-perf"
            val genesisHash = "cc".repeat(32)
            coordinator.registerNetwork(network, genesisHash)
            val spendInclusion = insertInclusion(network, slot = 500L, height = 50L)
            val tipInclusion = insertInclusion(network, slot = 10_000L, height = 500L)

            val walletAddresses = (1..25).map { idx -> LedgerRepository.addressText(addressBytes(idx)) }.toSet()

            // Bulk-populate 15,000 historical spent addresses/UTxOs + 500 active addresses (including 25 wallet addresses)
            transaction {
                val connection = TransactionManager.current().connection.connection as Connection
                val assetId = LedgerAssetsTable
                    .insert {
                        it[policy] = "dd".repeat(28)
                        it[name] = "636f696e"
                        it[image] = ""
                        it[description] = null
                    }[LedgerAssetsTable.id]
                    .value

                connection
                    .prepareStatement("INSERT INTO ledger (id, address, stake_address) VALUES (?, ?, ?)")
                    .use { ledgerStmt ->
                        connection
                            .prepareStatement(
                                """
                                INSERT INTO ledger_utxos
                                (id, ledger_id, tx_id, tx_ix, lovelace, block_created, slot_created, block_spent, slot_spent, network_key, spending_inclusion_id)
                                VALUES (?, ?, ?, 0, '5000000', 1, 10, ?, ?, ?, ?)
                                """.trimIndent(),
                            ).use { utxoStmt ->
                                connection
                                    .prepareStatement(
                                        "INSERT INTO ledger_utxo_assets (id, ledger_utxo_id, ledger_asset_id, amount) VALUES (?, ?, ?, '42')",
                                    ).use { assetStmt ->
                                        for (i in 1..3_000) {
                                            val id = 100_000L + i
                                            val addr = LedgerRepository.addressText(addressBytes(i))
                                            ledgerStmt.setLong(1, id)
                                            ledgerStmt.setString(2, addr)
                                            ledgerStmt.setString(3, "stake_test1_active_${i % 50}")
                                            ledgerStmt.addBatch()

                                            utxoStmt.setLong(1, id)
                                            utxoStmt.setLong(2, id)
                                            utxoStmt.setString(3, txHash(i).toHexString())
                                            utxoStmt.setBigDecimal(4, null)
                                            utxoStmt.setBigDecimal(5, null)
                                            utxoStmt.setString(6, network)
                                            utxoStmt.setObject(7, null)
                                            utxoStmt.addBatch()

                                            assetStmt.setLong(1, id)
                                            assetStmt.setLong(2, id)
                                            assetStmt.setLong(3, assetId)
                                            assetStmt.addBatch()
                                        }
                                        // Place bloated historical spent rows at higher IDs/pages (just like real append-only bloat!)
                                        for (i in 3_001..18_000) {
                                            val id = 100_000L + i
                                            val addr = "addr_test1_bloat_${i}_${"x".repeat(80)}"
                                            ledgerStmt.setLong(1, id)
                                            ledgerStmt.setString(2, addr)
                                            ledgerStmt.setString(3, "stake_test1_bloat_$i")
                                            ledgerStmt.addBatch()

                                            utxoStmt.setLong(1, id)
                                            utxoStmt.setLong(2, id)
                                            utxoStmt.setString(3, txHash(i).toHexString())
                                            utxoStmt.setBigDecimal(4, BigDecimal.valueOf(50L))
                                            utxoStmt.setBigDecimal(5, BigDecimal.valueOf(100L + (i % 1_000)))
                                            utxoStmt.setString(6, network)
                                            utxoStmt.setLong(7, spendInclusion)
                                            utxoStmt.addBatch()

                                            assetStmt.setLong(1, id)
                                            assetStmt.setLong(2, id)
                                            assetStmt.setLong(3, assetId)
                                            assetStmt.addBatch()
                                        }
                                        ledgerStmt.executeBatch()
                                        utxoStmt.executeBatch()
                                        assetStmt.executeBatch()
                                    }
                            }
                    }

                SyncStatesTable.update({ SyncStatesTable.network eq network }) {
                    it[completeInclusion] = tipInclusion
                    it[status] = "complete"
                }
            }

            val service = createService(dataSource, batchSize = 1_000)
            // Refresh planner statistics before inspecting EXPLAIN plans
            assertThat(service.vacuumLedgerTables()).isTrue()

            // Verify EXPLAIN plans BEFORE pruning (dense spent + dense orphan scenarios) have zero Seq Scans
            val spentPlanDense = explainPlan { conn ->
                conn
                    .prepareStatement(
                        """
                        EXPLAIN (ANALYZE, FORMAT TEXT)
                        SELECT u.id
                        FROM ledger_utxos u
                        WHERE u.slot_spent < ?
                          AND u.network_key = ?
                          AND u.spending_inclusion_id IS NOT NULL
                        ORDER BY u.slot_spent ASC
                        LIMIT ?
                        FOR UPDATE OF u SKIP LOCKED
                        """.trimIndent(),
                    ).apply {
                        setBigDecimal(1, BigDecimal.valueOf(8_201L))
                        setString(2, network)
                        setInt(3, 1_000)
                    }
            }
            assertThat(spentPlanDense).contains("ix_ledger_utxos_prune_spent")
            assertThat(spentPlanDense).doesNotContain("Seq Scan")

            val sizeBefore = measureStorageBytes(dataSource)
            val result = service.pruneOnce()
            val sizeAfter = measureStorageBytes(dataSource)

            assertThat(result.spentUtxosDeleted).isEqualTo(15_000L)
            assertThat(result.orphanedAddressesDeleted).isEqualTo(15_000L)
            assertThat(result.vacuumCompleted).isTrue()

            // Acceptance Criterion 1: Database and relation sizes strictly decrease after background sweep
            assertThat(sizeAfter.ledgerTablesBytes).isLessThan(sizeBefore.ledgerTablesBytes)
            assertThat(sizeAfter.databaseBytes).isLessThan(sizeBefore.databaseBytes)

            // Verify EXPLAIN plans AFTER pruning (0% spent + 0% orphan steady-state) ALSO have zero Seq Scans
            val windowBoundPlan = explainPlan { conn ->
                conn
                    .prepareStatement(
                        """
                        EXPLAIN (ANALYZE, FORMAT TEXT)
                        SELECT COALESCE(MAX(w.id), ?), COUNT(*)
                        FROM (SELECT id FROM ledger WHERE id > ? ORDER BY id ASC LIMIT ?) w
                        """.trimIndent(),
                    ).apply {
                        setLong(1, Long.MIN_VALUE)
                        setLong(2, Long.MIN_VALUE)
                        setInt(3, 1_000)
                    }
            }
            assertThat(windowBoundPlan).contains("ledger_pkey")
            assertThat(windowBoundPlan).doesNotContain("Seq Scan")

            val orphanAntiJoinPlan = explainPlan { conn ->
                conn
                    .prepareStatement(
                        """
                        EXPLAIN (ANALYZE, FORMAT TEXT)
                        SELECT l.id
                        FROM ledger l
                        WHERE l.id > ? AND l.id <= ?
                          AND NOT EXISTS (
                              SELECT 1 FROM ledger_utxos u
                              WHERE u.ledger_id = l.id AND u.ledger_id > ? AND u.ledger_id <= ?
                          )
                        ORDER BY l.id ASC
                        FOR UPDATE OF l SKIP LOCKED
                        """.trimIndent(),
                    ).apply {
                        setLong(1, 100_000L)
                        setLong(2, 100_500L)
                        setLong(3, 100_000L)
                        setLong(4, 100_500L)
                    }
            }
            assertThat(orphanAntiJoinPlan).contains("ledger_pkey")
            assertThat(orphanAntiJoinPlan).contains("idx_ledger_id")
            assertThat(orphanAntiJoinPlan).doesNotContain("Seq Scan")

            // Acceptance Criterion 3: Wallet balance queries execute in well under 200ms post-cleanup
            // Warm one query to measure steady-state wallet lookup latency, and assert BOTH first & warm < 200ms
            val firstStart = System.nanoTime()
            val firstWalletResult = LedgerRepository.queryUtxos(network, walletAddresses)
            val firstElapsedMs = (System.nanoTime() - firstStart) / 1_000_000L

            val secondStart = System.nanoTime()
            val secondWalletResult = LedgerRepository.queryUtxos(network, walletAddresses)
            val secondElapsedMs = (System.nanoTime() - secondStart) / 1_000_000L

            assertThat(firstWalletResult).hasSize(25)
            assertThat(secondWalletResult).hasSize(25)
            walletAddresses.forEach { addr ->
                val utxo = secondWalletResult.getValue(addr).single()
                assertThat(utxo.lovelace).isEqualTo(BigInteger.valueOf(5_000_000L))
                assertThat(utxo.nativeAssets).hasSize(1)
            }
            assertThat(firstElapsedMs).isLessThan(200L)
            assertThat(secondElapsedMs).isLessThan(200L)
            println(
                "METRICS: ledgerTablesBefore=${sizeBefore.ledgerTablesBytes}B, ledgerTablesAfter=${sizeAfter.ledgerTablesBytes}B, " +
                    "dbBefore=${sizeBefore.databaseBytes}B, dbAfter=${sizeAfter.databaseBytes}B, " +
                    "sweepDuration=${result.durationMillis}ms, walletQueryFirst=${firstElapsedMs}ms, walletQueryWarm=${secondElapsedMs}ms",
            )
        }

    @Test
    fun concurrentBlockAdoptionAndAutomaticBackgroundMonitorCompleteWithoutContentionOrDataLoss() =
        withDatabase { dataSource, coordinator ->
            val network = "concurrent-sync"
            val genesisHash = "ee".repeat(32)
            val seedCount = 20
            val genesisOutputs = (1..seedCount).map { idx ->
                DecodedGenesisOutput(txHash(idx), addressBytes(idx), BigInteger.valueOf(100_000_000L))
            }
            coordinator.registerNetwork(network, genesisHash, genesisOutputs)
            val generation = coordinator.beginSession(network)

            // Seed some historical orphaned addresses to exercise concurrent orphan deletion right away
            transaction {
                repeat(300) { idx ->
                    LedgerTable.insert {
                        it[address] = LedgerRepository.addressText(addressBytes(50_000 + idx))
                        it[stakeAddress] = null
                    }
                }
            }

            val baseService = createService(dataSource, batchSize = 50)
            val completedSweeps = AtomicInteger(0)
            val sweepErrors = CopyOnWriteArrayList<Throwable>()

            val monitor = LedgerPruneMonitor(
                ledgerPruningService = baseService,
                enabled = true,
                initialDelayMs = 5L,
                intervalMs = 15L,
            )

            // Track live unspent UTxO references (txHash, index, addressBytes, lovelace)
            val liveOutputs = ArrayList<Triple<ByteArray, ByteArray, BigInteger>>(seedCount)
            for (idx in 1..seedCount) {
                liveOutputs.add(Triple(txHash(idx), addressBytes(idx), BigInteger.valueOf(100_000_000L)))
            }

            var previousBlockHash: ByteArray? = null
            val blockDurationsMs = ArrayList<Long>(80)

            monitor.start()
            try {
                // Ingest 80 blocks advancing 100 slots per block (8,000 slots total > 1,800-slot cutoff!)
                // Every block spends 4 existing UTxOs and creates 4 new UTxOs across rotating & fresh addresses
                // while LedgerPruneMonitor concurrently sweeps spent UTxOs + orphaned addresses + VACUUM!
                for (blockNum in 1..80) {
                    val slot = blockNum * 100L
                    val txs = (0 until 4).map { offset ->
                        val slotIdx = ((blockNum * 4 + offset) % seedCount)
                        val (prevTxId, _, prevCoin) = liveOutputs[slotIdx]
                        // Alternate between reusing addresses (testing FOR KEY SHARE race safety!) and new addresses
                        val nextAddr = if ((blockNum + offset) % 2 == 0) {
                            addressBytes((slotIdx % 5) + 1)
                        } else {
                            addressBytes(2_000 + blockNum * 10 + offset)
                        }
                        val nextCoin = prevCoin.subtract(BigInteger.valueOf(1_000L))
                        val txBytes = CatchupFixtures.transaction(
                            inputs = listOf(CatchupFixtures.input(prevTxId, 0)),
                            outputs = listOf(
                                CatchupFixtures.output(
                                    address = nextAddr,
                                    coin = nextCoin.toLong(),
                                    assets = listOf(Triple(ByteArray(28) { 0x11 }, byteArrayOf(0x41, 0x42), 10L)),
                                ),
                            ),
                            fee = 1_000L,
                        )
                        val nextTxId = CatchupFixtures.transactionId(txBytes)
                        liveOutputs[slotIdx] = Triple(nextTxId, nextAddr, nextCoin)
                        txBytes
                    }

                    val rawBlock = CatchupFixtures.block(
                        era = 7,
                        height = slot,
                        previous = previousBlockHash,
                        transactions = txs,
                    )
                    val blockHashBytes = CatchupFixtures.blockHash(rawBlock)
                    val blockHashHex = blockHashBytes.toHexString()
                    val decodedBlock = LedgerBlockDecoder.decode(7, rawBlock)
                    val point = ChainPoint(slot.toString(), blockHashHex)
                    previousBlockHash = blockHashBytes

                    val t0 = System.nanoTime()
                    coordinator.observeTip(network, point, generation)
                    coordinator.adopt(network, generation, 7, decodedBlock, point)
                    blockDurationsMs.add((System.nanoTime() - t0) / 1_000_000L)

                    if (blockNum % 10 == 0) {
                        // Allow background monitor ticks to interleave with ongoing ingestion
                        Thread.sleep(20L)
                    }
                }

                // Wait briefly for at least one post-tip background sweep to finish
                Thread.sleep(60L)
            } catch (t: Throwable) {
                sweepErrors.add(t)
                throw t
            } finally {
                val stopped = CountDownLatch(1)
                monitor.stop { stopped.countDown() }
                assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue()
            }

            assertThat(sweepErrors).isEmpty()
            // Run one final deterministic check to verify monitor already swept or finish any tail window
            val finalSweep = baseService.pruneOnce { completedSweeps.incrementAndGet() }
            assertThat(finalSweep.skipped).isFalse()

            // Verify every single live output at chain tip is intact and matches exact expected coin!
            val expectedByAddress = liveOutputs.groupBy(
                keySelector = { LedgerRepository.addressText(it.second) },
                valueTransform = { it.first.toHexString() to it.third },
            )
            val queried = LedgerRepository.queryUtxos(network, expectedByAddress.keys)
            assertThat(queried.keys).containsExactlyElementsIn(expectedByAddress.keys)
            expectedByAddress.forEach { (addr, expectedUtxos) ->
                val actual = queried.getValue(addr).map { it.hash to it.lovelace }
                assertThat(actual).containsExactlyElementsIn(expectedUtxos)
            }

            // Verify historical orphaned addresses and spent UTxOs before slot (8000 - 1800 + 1 = 6201) are all gone!
            transaction {
                val oldSpentRemaining = LedgerUtxosTable
                    .selectAll()
                    .where { LedgerUtxosTable.networkKey eq network }
                    .count { row ->
                        val spent = row[LedgerUtxosTable.slotSpent]
                        spent != null && spent < BigDecimal.valueOf(6_201L)
                    }
                assertThat(oldSpentRemaining).isEqualTo(0)

                val orphanedCount = explainOrphanCount()
                assertThat(orphanedCount).isEqualTo(0L)
            }
        }

    @Test
    fun archivalPruningUsesIndexesAndMonitorStopCancelsActivePostgresStatementCleanly() =
        withDatabase { dataSource, _ ->
            // Verify all 7 indexes from 052-archival-prune-indexes.xml exist and match archival SQL predicates
            val expectedIndexes = setOf(
                "ix_chain_inclusions_network_slot_id",
                "ix_chain_inclusions_archival_pending",
                "ix_ledger_utxos_live_ref",
                "ix_transaction_members_parent_id",
                "ix_derived_account_governance_states_inclusion",
                "ix_derived_account_governance_states_member",
                "ix_reversible_changes_prior_inclusion",
                "ix_reversible_changes_prior_member",
                "ix_leios_content_references_batch",
            )
            val droppedIndexes = setOf(
                "idx_block_created",
                "idx_spent",
                "idx_slot_spent",
                "ix_adopted_chain_slot",
                "idx_tx_id_tx_ix",
                "ix_member_txid",
            )
            val existingIndexes =
                transaction {
                    val conn = TransactionManager.current().connection.connection as Connection
                    val names = HashSet<String>()
                    conn
                        .prepareStatement("SELECT indexname FROM pg_indexes WHERE schemaname = current_schema()")
                        .use { stmt ->
                            stmt.executeQuery().use { rs ->
                                while (rs.next()) names += rs.getString(1)
                            }
                        }
                    names
                }
            assertThat(existingIndexes).containsAtLeastElementsIn(expectedIndexes)
            assertThat(existingIndexes).containsNoneIn(droppedIndexes)

            // With enable_seqscan = off, PostgreSQL can only pick a partial index if the SQL predicates strictly imply it
            fun explainWithIndexesOnly(
                sql: String,
                bind: (java.sql.PreparedStatement, Connection) -> Unit = { _, _ -> },
            ): String =
                transaction {
                    val conn = TransactionManager.current().connection.connection as Connection
                    conn.createStatement().use { it.execute("SET LOCAL enable_seqscan = off") }
                    conn.prepareStatement("EXPLAIN (FORMAT TEXT) $sql").use { stmt ->
                        bind(stmt, conn)
                        stmt.executeQuery().use { rs ->
                            buildString {
                                while (rs.next()) appendLine(rs.getString(1))
                            }
                        }
                    }
                }

            val ledgerUtxoNullPlan =
                explainWithIndexesOnly(
                    "UPDATE ledger_utxos SET output_occurrence_id = NULL WHERE output_occurrence_id IS NOT NULL AND output_occurrence_id = ANY(?)",
                ) { stmt, conn ->
                    val arr = conn.createArrayOf("bigint", arrayOf(1L, 2L))
                    stmt.setArray(1, arr)
                }
            assertThat(ledgerUtxoNullPlan).contains("uq_projection_occurrence")

            val inputOccNullPlan =
                explainWithIndexesOnly(
                    "UPDATE input_occurrences SET resolved_output_id = NULL WHERE resolved_output_id IS NOT NULL AND resolved_output_id = ANY(?)",
                ) { stmt, conn ->
                    val arr = conn.createArrayOf("bigint", arrayOf(1L, 2L))
                    stmt.setArray(1, arr)
                }
            assertThat(inputOccNullPlan).contains("ix_input_occurrences_resolved_output")

            val derivedMemberPlan =
                explainWithIndexesOnly(
                    "UPDATE derived_account_governance_states SET member_id = NULL WHERE member_id IS NOT NULL AND member_id = ANY(?)",
                ) { stmt, conn ->
                    val arr = conn.createArrayOf("bigint", arrayOf(1L, 2L))
                    stmt.setArray(1, arr)
                }
            assertThat(derivedMemberPlan).contains("ix_derived_account_governance_states_member")

            val reversiblePriorMemberPlan =
                explainWithIndexesOnly(
                    "UPDATE reversible_changes SET prior_member_id = NULL WHERE prior_member_id IS NOT NULL AND prior_member_id = ANY(?)",
                ) { stmt, conn ->
                    val arr = conn.createArrayOf("bigint", arrayOf(1L, 2L))
                    stmt.setArray(1, arr)
                }
            assertThat(reversiblePriorMemberPlan).contains("ix_reversible_changes_prior_member")

            val reversiblePriorInclusionPlan =
                explainWithIndexesOnly(
                    "DELETE FROM reversible_changes WHERE prior_inclusion_id IS NOT NULL AND prior_inclusion_id = ANY(?)",
                ) { stmt, conn ->
                    val arr = conn.createArrayOf("bigint", arrayOf(1L, 2L))
                    stmt.setArray(1, arr)
                }
            assertThat(reversiblePriorInclusionPlan).contains("ix_reversible_changes_prior_inclusion")

            val leiosBatchPlan =
                explainWithIndexesOnly(
                    "UPDATE leios_content_references SET batch_id = NULL WHERE batch_id IS NOT NULL AND batch_id = ANY(?)",
                ) { stmt, conn ->
                    val arr = conn.createArrayOf("bigint", arrayOf(1L, 2L))
                    stmt.setArray(1, arr)
                }
            assertThat(leiosBatchPlan).contains("ix_leios_content_references_batch")

            // Verify real PostgreSQL Statement.cancel() aborts an active blocking statement via LedgerPruneMonitor.stop()
            val queryStarted = CountDownLatch(1)
            val service = mockk<LedgerPruningService>()
            every { service.pruneOnce(any(), any()) } answers {
                val cancellation = firstArg<PruneCancellation>()
                transaction {
                    val conn = TransactionManager.current().connection.connection as Connection
                    conn.prepareStatement("SELECT pg_sleep(30)").use { stmt ->
                        queryStarted.countDown()
                        cancellation.withCancellableStatement(stmt) { it.executeQuery() }.use { rs ->
                            rs.next()
                        }
                    }
                }
                LedgerPruningService.SweepResult(
                    skipped = false,
                    networksEvaluated = 1,
                    spentUtxosDeleted = 0L,
                    orphanedAddressesDeleted = 0L,
                    vacuumCompleted = false,
                    durationMillis = 0L,
                )
            }

            val monitor = LedgerPruneMonitor(
                ledgerPruningService = service,
                enabled = true,
                initialDelayMs = 0L,
                intervalMs = 60_000L,
            )
            monitor.start()
            assertThat(queryStarted.await(5, TimeUnit.SECONDS)).isTrue()
            // Give pg_sleep a moment to enter active execution on the backend
            Thread.sleep(150L)

            val stopped = CountDownLatch(1)
            val stopStartedNanos = System.nanoTime()
            monitor.stop { stopped.countDown() }

            assertThat(stopped.await(5, TimeUnit.SECONDS)).isTrue()
            val elapsedMs = (System.nanoTime() - stopStartedNanos) / 1_000_000L
            assertThat(elapsedMs).isLessThan(5_000L)
            assertThat(monitor.isRunning).isFalse()
            assertThat((dataSource as HikariDataSource).hikariPoolMXBean.activeConnections).isEqualTo(0)
        }

    @Test
    fun prunesArchivalHistoryWithNestedDijkstraTransactionMembers() =
        withDatabase { _, coordinator ->
            val network = "dijkstra-nested-prune"
            val genesisHash = "ee".repeat(32)
            val parentSeedAddr = addressBytes(501)
            val child1SeedAddr = addressBytes(502)
            val child2SeedAddr = addressBytes(503)
            val parentDestAddr = addressBytes(504)
            val child1DestAddr = addressBytes(505)
            val child2DestAddr = addressBytes(506)

            val genesisOutputs = listOf(
                DecodedGenesisOutput(txHash(501), parentSeedAddr, BigInteger.valueOf(15_000_000L)),
                DecodedGenesisOutput(txHash(502), child1SeedAddr, BigInteger.valueOf(10_000_000L)),
                DecodedGenesisOutput(txHash(503), child2SeedAddr, BigInteger.valueOf(12_000_000L)),
            )
            coordinator.registerNetwork(network, genesisHash, genesisOutputs)
            val generation = coordinator.beginSession(network)

            val child1Tx = CatchupFixtures.transaction(
                inputs = listOf(CatchupFixtures.input(txHash(502), 0)),
                outputs = listOf(CatchupFixtures.output(child1DestAddr, 9_500_000L)),
            )
            val child2Tx = CatchupFixtures.transaction(
                inputs = listOf(CatchupFixtures.input(txHash(503), 0)),
                outputs = listOf(CatchupFixtures.output(child2DestAddr, 11_500_000L)),
            )
            val parentTx = CatchupFixtures.transaction(
                inputs = listOf(CatchupFixtures.input(txHash(501), 0)),
                outputs = listOf(CatchupFixtures.output(parentDestAddr, 14_000_000L)),
                fee = 1_000_000L,
                children = listOf(child1Tx, child2Tx),
            )

            val block1Bytes = CatchupFixtures.block(7, 100L, null, listOf(parentTx))
            val block1Hash = CatchupFixtures.blockHash(block1Bytes)
            val block1Point = ChainPoint("100", block1Hash.toHexString())
            coordinator.observeTip(network, block1Point, generation)
            coordinator.adopt(network, generation, 7, LedgerBlockDecoder.decode(7, block1Bytes), block1Point)

            val block2Bytes = CatchupFixtures.block(7, 200_000L, block1Hash, emptyList())
            val block2Hash = CatchupFixtures.blockHash(block2Bytes)
            val block2Point = ChainPoint("200000", block2Hash.toHexString())
            coordinator.observeTip(network, block2Point, generation)
            coordinator.adopt(network, generation, 7, LedgerBlockDecoder.decode(7, block2Bytes), block2Point)

            // Confirm the nested batch created 1 parent member (parent_id IS NULL) and 2 child members (parent_id IS NOT NULL)
            transaction {
                val members = TransactionMembersTable.selectAll().toList()
                assertThat(members).hasSize(3)
                assertThat(members.count { it[TransactionMembersTable.parent] == null && it[TransactionMembersTable.childPosition] == null })
                    .isEqualTo(1)
                assertThat(members.count { it[TransactionMembersTable.parent] != null && it[TransactionMembersTable.childPosition] != null })
                    .isEqualTo(2)
            }

            // Prune spent UTxOs from block 1 first so block 1 is no longer referenced by spending_inclusion_id
            val spentDeleted = LedgerRepository.pruneSpentUtxos(network, BigDecimal.valueOf(190_000L), minRetainedInclusions = 1)
            assertThat(spentDeleted).isEqualTo(3L)

            // Archival pruning must delete child and parent transaction_members without violating transaction_members_check or uq_batch_parent
            val archivalPruned = LedgerRepository.pruneArchivalHistory(
                network = network,
                beforeSlot = BigDecimal.valueOf(100_000L),
                minRetainedInclusions = 1,
            )
            assertThat(archivalPruned).isEqualTo(1L)

            transaction {
                assertThat(TransactionMembersTable.selectAll().count()).isEqualTo(0L)
                assertThat(TransactionBatchesTable.selectAll().count()).isEqualTo(0L)
                val remainingSlots = ChainInclusionsTable.selectAll().map { it[ChainInclusionsTable.slot].toLong() }
                assertThat(remainingSlots).containsExactly(200_000L)
            }

            // All 3 live outputs created by the parent and both child sub-transactions must remain intact
            val parentDest = LedgerRepository.addressText(parentDestAddr)
            val child1Dest = LedgerRepository.addressText(child1DestAddr)
            val child2Dest = LedgerRepository.addressText(child2DestAddr)
            val live = LedgerRepository.queryUtxos(network, setOf(parentDest, child1Dest, child2Dest))
            assertThat(live.getValue(parentDest).single().lovelace).isEqualTo(BigInteger.valueOf(14_000_000L))
            assertThat(live.getValue(child1Dest).single().lovelace).isEqualTo(BigInteger.valueOf(9_500_000L))
            assertThat(live.getValue(child2Dest).single().lovelace).isEqualTo(BigInteger.valueOf(11_500_000L))
        }

    @Test
    fun archivalPruningPreservesReversibleChangesForProtectedTipBlocksReferencingOlderPriorInclusion() =
        withDatabase { dataSource, coordinator ->
            val network = "conway-archival-rollback"
            val genesisHash = "ee".repeat(32)
            coordinator.registerNetwork(network, genesisHash)

            val oldInclusion = insertInclusion(network, slot = 100L, height = 10L)
            val tipInclusion = insertInclusion(network, slot = 100_000L, height = 1_000L)

            transaction {
                val conn = TransactionManager.current().connection.connection as Connection
                val poolKey = "pool_abc".toByteArray()
                conn
                    .prepareStatement(
                        """
                        INSERT INTO derived_account_governance_states
                        (network_key, family, state_key, inclusion_id, state_value)
                        VALUES (?, 'POOL_REGISTRATION', ?, ?, 'updated-at-tip')
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.setString(1, network)
                        stmt.setBytes(2, poolKey)
                        stmt.setLong(3, tipInclusion)
                        stmt.executeUpdate()
                    }
                conn
                    .prepareStatement(
                        """
                        INSERT INTO reversible_changes
                        (inclusion_id, sequence, family, state_key, prior_inclusion_id, prior_value)
                        VALUES (?, 0, 'POOL_REGISTRATION', ?, ?, 'original-at-old')
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.setLong(1, tipInclusion)
                        stmt.setBytes(2, poolKey)
                        stmt.setLong(3, oldInclusion)
                        stmt.executeUpdate()
                    }
                SyncStatesTable.update({ SyncStatesTable.network eq network }) {
                    it[completeInclusion] = tipInclusion
                    it[status] = "complete"
                }
            }

            transaction {
                LedgerRepository.pruneArchivalHistory(
                    network = network,
                    beforeSlot = 90_000L.toBigDecimal(),
                    minRetainedInclusions = 1,
                    batchSize = 100,
                )
            }

            transaction {
                val conn = TransactionManager.current().connection.connection as Connection
                val remainingJournalCount =
                    conn.prepareStatement("SELECT COUNT(*) FROM reversible_changes WHERE inclusion_id = ?").use { stmt ->
                        stmt.setLong(1, tipInclusion)
                        stmt.executeQuery().use { rs ->
                            check(rs.next())
                            rs.getLong(1)
                        }
                    }
                assertThat(remainingJournalCount).isEqualTo(1L)

                // Old inclusion must be compacted (header/body cleared, archival_pruned = true) so it is never re-scanned
                val (headerLen, bodyLen, prunedFlag) =
                    conn.prepareStatement("SELECT octet_length(raw_header), octet_length(raw_body), archival_pruned FROM chain_inclusions WHERE id = ?").use { stmt ->
                        stmt.setLong(1, oldInclusion)
                        stmt.executeQuery().use { rs ->
                            check(rs.next())
                            Triple(rs.getInt(1), rs.getInt(2), rs.getBoolean(3))
                        }
                    }
                assertThat(headerLen).isEqualTo(0)
                assertThat(bodyLen).isEqualTo(0)
                assertThat(prunedFlag).isTrue()
            }

            // Re-running archival pruning immediately returns 0 without re-scanning compacted rows
            val secondPass = LedgerRepository.pruneArchivalHistory(
                network = network,
                beforeSlot = 90_000L.toBigDecimal(),
                minRetainedInclusions = 1,
                batchSize = 100,
            )
            assertThat(secondPass).isEqualTo(0L)
        }

    @Test
    fun archivalPruningSkipsCompactedStubsViaPartialIndexAndDefersMaintenanceWhileSyncing() =
        withDatabase { dataSource, coordinator ->
            val network = "syncing-defer-prune"
            val genesisHash = "ef".repeat(32)
            coordinator.registerNetwork(network, genesisHash)

            val pinnedInclusions = (1..200).map { i -> insertInclusion(network, slot = i * 10L, height = i.toLong()) }
            val tipInclusion = insertInclusion(network, slot = 200_000L, height = 2_000L)

            transaction {
                val conn = TransactionManager.current().connection.connection as Connection
                conn
                    .prepareStatement(
                        """
                        INSERT INTO derived_account_governance_states
                        (network_key, family, state_key, state_value, inclusion_id)
                        VALUES (?, 'STAKE_REGISTRATION', ?, '{}', ?)
                        """.trimIndent(),
                    ).use { stmt ->
                        pinnedInclusions.forEachIndexed { idx, incId ->
                            stmt.setString(1, network)
                            stmt.setBytes(2, txHash(idx + 1))
                            stmt.setLong(3, incId)
                            stmt.addBatch()
                        }
                        stmt.executeBatch()
                    }
                // Insert an orphaned address to verify orphan scan is deferred while status == 'syncing'
                LedgerTable.insert {
                    it[address] = LedgerRepository.addressText(addressBytes(9999))
                    it[stakeAddress] = null
                }
                SyncStatesTable.update({ SyncStatesTable.network eq network }) {
                    it[completeInclusion] = tipInclusion
                    it[status] = "syncing"
                }
            }

            val nodeRepository = mockk<NodeRepository>()
            every { nodeRepository.findAll() } returns emptyList()
            val service =
                LedgerPruningService(
                    dataSource = dataSource,
                    nodeRepository = nodeRepository,
                    fileRepository = mockk<FileRepository>(relaxed = true),
                    cardanoRepository = mockk<CardanoRepository>(relaxed = true),
                    jsonMapper = jsonMapper,
                    inactivityMinutes = 30L,
                    archivalPruningEnabled = true,
                    archivalRetentionMinutes = 1_440L,
                    deferMaintenanceWhileSyncing = true,
                    vacuumEnabled = true,
                    minRetainedInclusions = 1,
                )

            val firstSweep = service.pruneOnce()
            assertThat(firstSweep.archivalInclusionsPruned).isEqualTo(200L)
            assertThat(firstSweep.orphanedAddressesDeleted).isEqualTo(0L)
            assertThat(firstSweep.vacuumCompleted).isFalse()

            // Verify EXPLAIN uses ix_chain_inclusions_archival_pending (0 rows returned on second pass)
            val plan = explainPlan { conn ->
                conn.createStatement().use { it.execute("SET LOCAL enable_seqscan = off") }
                conn
                    .prepareStatement(
                        """
                        EXPLAIN (ANALYZE, FORMAT TEXT)
                        SELECT c.id
                        FROM chain_inclusions c
                        WHERE c.network_key = ?
                          AND NOT c.archival_pruned
                          AND c.slot < ?
                        ORDER BY c.slot ASC, c.id ASC
                        LIMIT 50
                        """.trimIndent(),
                    ).apply {
                        setString(1, network)
                        setBigDecimal(2, BigDecimal.valueOf(100_000L))
                    }
            }
            assertThat(plan).contains("ix_chain_inclusions_archival_pending")

            // Once status transitions to complete, orphan cleanup and VACUUM execute cleanly
            transaction {
                SyncStatesTable.update({ SyncStatesTable.network eq network }) {
                    it[status] = "complete"
                }
            }
            val completeSweep = service.pruneOnce()
            assertThat(completeSweep.archivalInclusionsPruned).isEqualTo(0L)
            assertThat(completeSweep.orphanedAddressesDeleted).isEqualTo(1L)
            assertThat(completeSweep.vacuumCompleted).isTrue()
        }

    @Test
    fun archivalPruningSerializesWithLiveBlockAdoptionViaSyncStatesLock() =
        withDatabase { dataSource, coordinator ->
            val network = "conway-archival-sync-lock"
            val genesisHash = "dd".repeat(32)
            coordinator.registerNetwork(network, genesisHash)

            val oldInclusion = insertInclusion(network, slot = 100L, height = 10L)
            val tipInclusion = insertInclusion(network, slot = 200_000L, height = 2_000L)
            transaction {
                SyncStatesTable.update({ SyncStatesTable.network eq network }) {
                    it[completeInclusion] = tipInclusion
                    it[status] = "complete"
                }
            }

            val lockHeld = CountDownLatch(1)
            val releaseLock = CountDownLatch(1)
            val pruneStarted = CountDownLatch(1)
            val pruneFinished = CountDownLatch(1)
            val errors = CopyOnWriteArrayList<Throwable>()
            val prunedCount = AtomicInteger(-1)

            val holderThread = Thread {
                try {
                    dataSource.connection.use { conn ->
                        conn.autoCommit = false
                        conn.prepareStatement("SELECT 1 FROM sync_states WHERE network_key = ? FOR UPDATE").use { stmt ->
                            stmt.setString(1, network)
                            stmt.executeQuery().use { rs -> check(rs.next()) }
                        }
                        lockHeld.countDown()
                        assertThat(releaseLock.await(10, TimeUnit.SECONDS)).isTrue()
                        conn.commit()
                    }
                } catch (t: Throwable) {
                    errors += t
                    lockHeld.countDown()
                }
            }

            val prunerThread = Thread {
                try {
                    assertThat(lockHeld.await(10, TimeUnit.SECONDS)).isTrue()
                    pruneStarted.countDown()
                    val pruned = LedgerRepository.pruneArchivalHistory(
                        network = network,
                        beforeSlot = 100_000L.toBigDecimal(),
                        minRetainedInclusions = 1,
                        batchSize = 50,
                    )
                    prunedCount.set(pruned.toInt())
                } catch (t: Throwable) {
                    errors += t
                } finally {
                    pruneFinished.countDown()
                }
            }

            holderThread.start()
            prunerThread.start()
            assertThat(pruneStarted.await(10, TimeUnit.SECONDS)).isTrue()
            // While sync_states is held by live ingestion, archival pruning must wait instead of racing.
            assertThat(pruneFinished.await(250, TimeUnit.MILLISECONDS)).isFalse()
            releaseLock.countDown()
            assertThat(pruneFinished.await(10, TimeUnit.SECONDS)).isTrue()
            holderThread.join(10_000L)
            prunerThread.join(10_000L)

            assertThat(errors).isEmpty()
            assertThat(prunedCount.get()).isEqualTo(1)
            transaction {
                val remainingIds = ChainInclusionsTable.selectAll().map { it[ChainInclusionsTable.id].value }
                assertThat(remainingIds).containsExactly(tipInclusion)
                assertThat(remainingIds).doesNotContain(oldInclusion)
            }
        }

    private data class StorageSizes(
        val databaseBytes: Long,
        val ledgerTablesBytes: Long,
    )

    private fun measureStorageBytes(dataSource: DataSource): StorageSizes =
        dataSource.connection.use { conn ->
            conn
                .prepareStatement(
                    """
                    SELECT pg_database_size(current_database()),
                           pg_total_relation_size('ledger') +
                           pg_total_relation_size('ledger_utxos') +
                           pg_total_relation_size('ledger_utxo_assets')
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.executeQuery().use { rs ->
                        check(rs.next())
                        StorageSizes(
                            databaseBytes = rs.getLong(1),
                            ledgerTablesBytes = rs.getLong(2),
                        )
                    }
                }
        }

    private fun explainPlan(statementBuilder: (Connection) -> java.sql.PreparedStatement): String =
        transaction {
            val conn = TransactionManager.current().connection.connection as Connection
            statementBuilder(conn).use { stmt ->
                stmt.executeQuery().use { rs ->
                    buildString {
                        while (rs.next()) {
                            appendLine(rs.getString(1))
                        }
                    }
                }
            }
        }

    private fun explainOrphanCount(): Long {
        val conn = TransactionManager.current().connection.connection as Connection
        return conn
            .prepareStatement(
                "SELECT COUNT(*) FROM ledger l WHERE NOT EXISTS (SELECT 1 FROM ledger_utxos u WHERE u.ledger_id = l.id)",
            ).use { stmt ->
                stmt.executeQuery().use { rs ->
                    check(rs.next())
                    rs.getLong(1)
                }
            }
    }

    private fun insertInclusion(
        network: String,
        slot: Long,
        height: Long,
    ): Long =
        transaction {
            ChainInclusionsTable
                .insert {
                    it[ChainInclusionsTable.network] = network
                    it[hash] = txHash(slot.toInt())
                    it[ChainInclusionsTable.slot] = slot.toBigDecimal()
                    it[ChainInclusionsTable.height] = height.toBigDecimal()
                    it[previousHash] = null
                    it[era] = 7
                    it[header] = byteArrayOf(1)
                    it[body] = byteArrayOf(2)
                    it[adopted] = true
                    it[complete] = true
                    it[sourceKind] = "direct"
                }[ChainInclusionsTable.id]
                .value
        }
}
