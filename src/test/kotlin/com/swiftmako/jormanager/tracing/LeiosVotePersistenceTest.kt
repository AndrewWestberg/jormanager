package com.swiftmako.jormanager.tracing

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.controllers.utils.BlockUtils
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.LeiosNodeLiveTelemetry
import com.swiftmako.jormanager.model.NodeLeiosStats
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.spring.config.Configuration
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.lang.reflect.Proxy
import java.math.BigDecimal
import java.sql.Connection
import java.sql.DatabaseMetaData
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.ResultSetMetaData
import java.sql.Statement
import java.sql.Timestamp
import java.time.Instant
import java.util.Optional
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.sql.DataSource
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.junit.jupiter.api.Test
import org.springframework.messaging.simp.SimpMessagingTemplate

class LeiosVotePersistenceTest {
    private val jsonMapper = Configuration().getJsonMapper()
    private val extractor = TraceForwardProtocol2Extractor()

    private data class VoteRow(
        val id: Long,
        val networkKey: String,
        val nodeId: Long,
        val nodeName: String,
        val slot: BigDecimal,
        val ebHash: ByteArray,
        val outcome: String,
        val seat: Long,
        val reason: String?,
        val observedAt: Timestamp,
    )

    private class StatefulVoteStore {
        val rows = mutableListOf<VoteRow>()
        val failNextSelect = AtomicBoolean(false)
        private var nextId = 1L

        fun dataSource(): DataSource =
            proxy(DataSource::class.java) { method, _ ->
                when (method.name) {
                    "getConnection" -> connection()
                    "unwrap" -> null
                    "isWrapperFor" -> false
                    else -> defaultValue(method.returnType)
                }
            }

        private fun connection(): Connection {
            var autoCommit = false
            var closed = false
            var isolation = Connection.TRANSACTION_READ_COMMITTED
            return proxy(Connection::class.java) { method, args ->
                when (method.name) {
                    "getMetaData" -> metaData()
                    "getAutoCommit" -> autoCommit
                    "setAutoCommit" -> {
                        autoCommit = args[0] as Boolean
                        null
                    }
                    "getTransactionIsolation" -> isolation
                    "setTransactionIsolation" -> {
                        isolation = args[0] as Int
                        null
                    }
                    "isClosed" -> closed
                    "close" -> {
                        closed = true
                        null
                    }
                    "commit", "rollback", "clearWarnings" -> null
                    "isReadOnly" -> false
                    "getCatalog" -> "jormanager"
                    "getSchema" -> "public"
                    "createStatement" ->
                        proxy(Statement::class.java) { stmtMethod, _ ->
                            when (stmtMethod.name) {
                                "execute" -> false
                                "close" -> null
                                else -> defaultValue(stmtMethod.returnType)
                            }
                        }
                    "prepareStatement" -> preparedStatement(args[0] as String)
                    else -> defaultValue(method.returnType)
                }
            }
        }

        private fun metaData(): DatabaseMetaData =
            proxy(DatabaseMetaData::class.java) { method, _ ->
                when (method.name) {
                    "getURL" -> "jdbc:postgresql://localhost:5432/jormanager_vote_test"
                    "getDatabaseProductName" -> "PostgreSQL"
                    "getDatabaseProductVersion" -> "16.4"
                    "getDatabaseMajorVersion" -> 16
                    "getDatabaseMinorVersion" -> 4
                    "getDriverName" -> "PostgreSQL JDBC Driver"
                    "getDriverVersion" -> "42.7.15"
                    "getJDBCMajorVersion" -> 4
                    "getJDBCMinorVersion" -> 2
                    "getIdentifierQuoteString" -> "\""
                    "getExtraNameCharacters", "getSQLKeywords" -> ""
                    "getCatalogSeparator" -> "."
                    "getSearchStringEscape" -> "\\"
                    "storesLowerCaseIdentifiers", "storesMixedCaseQuotedIdentifiers", "supportsMixedCaseQuotedIdentifiers",
                    "supportsBatchUpdates", "supportsTransactions", "supportsSelectForUpdate", "supportsGetGeneratedKeys",
                    -> true
                    "getDefaultTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED
                    else -> if (method.returnType == String::class.java) "" else defaultValue(method.returnType)
                }
            }

        private fun preparedStatement(sql: String): PreparedStatement {
            val params = linkedMapOf<Int, Any?>()
            return proxy(PreparedStatement::class.java) { method, args ->
                when (method.name) {
                    "setNull" -> {
                        params[args[0] as Int] = null
                        null
                    }
                    "setObject", "setString", "setLong", "setInt", "setBigDecimal", "setBoolean", "setBytes", "setTimestamp" -> {
                        params[args[0] as Int] = args[1]
                        null
                    }
                    "clearParameters" -> {
                        params.clear()
                        null
                    }
                    "executeQuery" -> resultSet(executeSelect(sql, params))
                    "executeUpdate" -> executeMutation(sql, params)
                    "close" -> null
                    else -> defaultValue(method.returnType)
                }
            }
        }

        private fun executeMutation(
            sql: String,
            params: Map<Int, Any?>,
        ): Int {
            val normalized = sql.trim()
            if (normalized.startsWith("INSERT INTO leios_vote_activity", ignoreCase = true)) {
                val network = params[1] as String
                val nodeId = (params[2] as Number).toLong()
                val nodeName = params[3] as String
                val slot = params[4] as BigDecimal
                val ebHash = params[5] as ByteArray
                val outcome = params[6] as String
                val seat = (params[7] as Number).toLong()
                val reason = params[8] as String?
                val observedAt = params[9] as Timestamp
                val duplicate =
                    rows.any {
                        it.networkKey == network &&
                            it.nodeId == nodeId &&
                            it.ebHash.contentEquals(ebHash) &&
                            it.outcome == outcome &&
                            it.seat == seat
                    }
                if (duplicate) return 0
                rows += VoteRow(nextId++, network, nodeId, nodeName, slot, ebHash.copyOf(), outcome, seat, reason, observedAt)
                return 1
            }
            error("Unhandled mutation: $sql")
        }

        private fun executeSelect(
            sql: String,
            params: Map<Int, Any?>,
        ): List<List<Any?>> {
            if (failNextSelect.compareAndSet(true, false)) {
                throw IllegalStateException("Simulated transient DB failure")
            }
            val normalized = sql.trim()
            if (normalized.contains("GROUP BY node_id, outcome, reason", ignoreCase = true)) {
                val network = params[1] as String
                val hasSlotFilter = normalized.contains("slot >= ?", ignoreCase = true)
                val cutoffParamIdx = params.keys.max()
                val nodeIds =
                    (2 until cutoffParamIdx)
                        .mapNotNull { (params[it] as? Number)?.toLong() }
                        .toSet()
                val filtered =
                    rows.filter { row ->
                        row.networkKey == network &&
                            row.nodeId in nodeIds &&
                            if (hasSlotFilter) {
                                row.slot >= (params[cutoffParamIdx] as BigDecimal)
                            } else {
                                !row.observedAt.toInstant().isBefore((params[cutoffParamIdx] as Timestamp).toInstant())
                            }
                    }
                return filtered
                    .groupBy { Triple(it.nodeId, it.outcome, it.reason) }
                    .map { (key, group) ->
                        val maxSlot = group.maxOf { it.slot }
                        val maxObs = group.maxBy { it.observedAt.toInstant() }.observedAt
                        listOf(key.first, key.second, key.third, group.size.toLong(), maxSlot, maxObs)
                    }
            }
            if (normalized.contains("ORDER BY slot DESC, id DESC", ignoreCase = true)) {
                val network = params[1] as String
                val nodeId = (params[2] as Number).toLong()
                val hasSlotFilter = normalized.contains("slot >= ?", ignoreCase = true)
                val limit = Regex("LIMIT\\s+(\\d+)", RegexOption.IGNORE_CASE)
                    .find(normalized)
                    ?.groupValues
                    ?.get(1)
                    ?.toInt() ?: 50
                return rows
                    .filter { row ->
                        row.networkKey == network &&
                            row.nodeId == nodeId &&
                            if (hasSlotFilter) {
                                row.slot >= (params[3] as BigDecimal)
                            } else {
                                !row.observedAt.toInstant().isBefore((params[3] as Timestamp).toInstant())
                            }
                    }.sortedWith(compareByDescending<VoteRow> { it.slot }.thenByDescending { it.id })
                    .take(limit)
                    .map { listOf(it.slot, it.ebHash, it.outcome, it.seat, it.reason, it.observedAt) }
            }
            error("Unhandled select: $sql")
        }

        private fun resultSet(rows: List<List<Any?>>): ResultSet {
            var cursor = -1
            var lastNull = false
            val meta =
                proxy(ResultSetMetaData::class.java) { method, _ ->
                    when (method.name) {
                        "getColumnCount" -> rows.firstOrNull()?.size ?: 0
                        "getColumnName", "getColumnLabel" -> "col"
                        else -> if (method.returnType == String::class.java) "" else defaultValue(method.returnType)
                    }
                }
            return proxy(ResultSet::class.java) { method, args ->
                when (method.name) {
                    "next" -> {
                        cursor++
                        cursor < rows.size
                    }
                    "wasNull" -> lastNull
                    "close" -> null
                    "getMetaData" -> meta
                    "getString" -> {
                        val value = rows[cursor][(args[0] as Int) - 1] as String?
                        lastNull = value == null
                        value
                    }
                    "getBytes" -> {
                        val value = rows[cursor][(args[0] as Int) - 1] as ByteArray?
                        lastNull = value == null
                        value
                    }
                    "getBigDecimal" -> {
                        val value = rows[cursor][(args[0] as Int) - 1] as BigDecimal?
                        lastNull = value == null
                        value
                    }
                    "getLong" -> {
                        val value = rows[cursor][(args[0] as Int) - 1] as Number?
                        lastNull = value == null
                        value?.toLong() ?: 0L
                    }
                    "getInt" -> {
                        val value = rows[cursor][(args[0] as Int) - 1] as Number?
                        lastNull = value == null
                        value?.toInt() ?: 0
                    }
                    "getTimestamp" -> {
                        val value = rows[cursor][(args[0] as Int) - 1] as Timestamp?
                        lastNull = value == null
                        value
                    }
                    else -> defaultValue(method.returnType)
                }
            }
        }

        private fun <T> proxy(
            type: Class<T>,
            handler: (java.lang.reflect.Method, Array<Any?>) -> Any?,
        ): T =
            type.cast(
                Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, rawArgs ->
                    val args = rawArgs ?: emptyArray()
                    when (method.name) {
                        "toString" -> "${type.simpleName}Proxy"
                        "hashCode" -> System.identityHashCode(this)
                        "equals" -> false
                        else -> handler(method, args)
                    }
                },
            )

        private fun defaultValue(returnType: Class<*>): Any? =
            when (returnType) {
                Boolean::class.javaPrimitiveType -> false
                Byte::class.javaPrimitiveType -> 0.toByte()
                Short::class.javaPrimitiveType -> 0.toShort()
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                Float::class.javaPrimitiveType -> 0f
                Double::class.javaPrimitiveType -> 0.0
                Char::class.javaPrimitiveType -> '\u0000'
                else -> null
            }
    }

    private fun withDatabase(
        store: StatefulVoteStore,
        block: () -> Unit,
    ) {
        val previous = runCatching { TransactionManager.defaultDatabase }.getOrNull()
        val db = Database.connect(store.dataSource())
        TransactionManager.defaultDatabase = db
        try {
            block()
        } finally {
            TransactionManager.defaultDatabase = previous
        }
    }

    private fun coreNode(
        id: Long,
        name: String,
    ): Node =
        Node(
            id = id,
            hostId = 1L,
            color = "#10b981",
            type = "core",
            processorThreads = 2,
            name = name,
            listen = "0.0.0.0",
            port = 3001,
            promPort = 12798,
            genesisByronFileId = 1L,
            genesisShelleyFileId = 2L,
            genesisAlonzoFileId = 3L,
            genesisConwayFileId = 4L,
            configFileId = 5L,
            isDefault = id == 10L,
            poolId = "aa".repeat(28),
        )

    private fun mockRepos(
        nodes: List<Node>,
        networkKey: String,
        currentEpochRef: AtomicLong,
    ): Triple<NodeRepository, FileRepository, Pair<CardanoRepository, BlockUtils>> {
        val nodeRepo = mockk<NodeRepository>()
        val fileRepo = mockk<FileRepository>()
        val cardanoRepo = mockk<CardanoRepository>()
        val blockUtils = mockk<BlockUtils>()

        every { nodeRepo.findAll() } returns nodes
        nodes.forEach { n ->
            every { nodeRepo.findById(n.id!!) } returns Optional.of(n)
            every { cardanoRepo.networkKey(n) } returns networkKey
        }
        every { fileRepo.findById(1L) } returns
            Optional.of(
                File(1L, "byron.json", """{"startTime":1700000000,"protocolConsts":{"k":100},"blockVersionData":{"slotDuration":20000}}"""),
            )
        every { fileRepo.findById(2L) } returns
            Optional.of(
                File(2L, "shelley.json", """{"activeSlotsCoeff":0.05,"epochLength":10000,"slotLength":1,"slotsPerKESPeriod":129600,"maxKESEvolutions":62,"systemStart":"2023-11-14T22:13:20Z","networkMagic":2,"networkId":"Testnet"}"""),
            )
        every { blockUtils.getShelleyTransitionEpoch(any(), any()) } returns 0L
        every { blockUtils.getEpoch(any(), any()) } answers { currentEpochRef.get() }
        return Triple(nodeRepo, fileRepo, cardanoRepo to blockUtils)
    }

    @Test
    fun persistsRaw1201VotesDeduplicatesIntraAndCrossBatchAndHydratesCurrentEpochOnly() {
        val store = StatefulVoteStore()
        val networkKey = "2:2022:preview"
        val currentEpoch = AtomicLong(1530L)
        val producer = coreNode(10L, "prevp")
        val quietProducer = coreNode(11L, "quiet-bp")
        val (nodeRepo, fileRepo, pair) = mockRepos(listOf(producer, quietProducer), networkKey, currentEpoch)
        val (cardanoRepo, blockUtils) = pair

        val eb1 = "11".repeat(32)
        val eb2 = "22".repeat(32)
        val ebOld = "33".repeat(32)
        val rb1 = "aa".repeat(32)

        withDatabase(store) {
            val ws1 = mockk<SimpMessagingTemplate>(relaxed = true)
            val notifiedNetworks = mutableListOf<String>()
            val service1 =
                LeiosLiveTelemetryService(
                    webSocketTemplate = ws1,
                    nodeRepository = nodeRepo,
                    fileRepository = fileRepo,
                    cardanoRepository = cardanoRepo,
                    blockUtils = blockUtils,
                    jsonMapper = jsonMapper,
                    voteActivityListener = { notifiedNetworks += it },
                )

            // Parse real cardano-node 12.0.1 trace JSON including multi-seat bulk votes, intra-batch duplicate,
            // Haskell Show NotVoted strings, and a prior-epoch vote (slot 15_290_500 < 15_300_000).
            val rawEvents =
                listOf(
                    """{"at":"2027-01-01T22:34:21Z","ns":"Leios.Voting.Voted","data":{"ebHash":"$ebOld","kind":"Voted","rbHash":"$rb1","seat":32,"slot":15290500},"sev":"Info","host":"clockwork"}""",
                    """{"at":"2027-01-02T10:00:00Z","ns":"Leios.Voting.Voted","data":{"ebHash":"$eb1","kind":"Voted","rbHash":"$rb1","seat":32,"slot":15300100},"sev":"Info","host":"clockwork"}""",
                    // Intra-batch duplicate of seat 32 on eb1
                    """{"at":"2027-01-02T10:00:00Z","ns":"Leios.Voting.Voted","data":{"ebHash":"$eb1","kind":"Voted","rbHash":"$rb1","seat":32,"slot":15300100},"sev":"Info","host":"clockwork"}""",
                    // Second seat (bulk credentials) on eb1 with variable-precision fractional seconds
                    """{"at":"2027-01-02T10:00:00.123456+00:00","ns":"Leios.Voting.Voted","data":{"ebHash":"$eb1","kind":"Voted","rbHash":"$rb1","seat":66,"slot":15300100},"sev":"Info","host":"clockwork"}""",
                    // Real Haskell Show string in NotVoted
                    """{"at":"2027-01-02T10:01:00Z","ns":"Leios.Voting.NotVoted","data":{"ebHash":"$eb2","kind":"NotVoted","reason":"AnnouncedLate 0.0421","slot":15300200},"sev":"Info","host":"clockwork"}""",
                    // Duplicate NotVoted on same eb2 (seat=-1 sentinel dedup)
                    """{"at":"2027-01-02T10:01:01Z","ns":"Leios.Voting.NotVoted","data":{"ebHash":"$eb2","kind":"NotVoted","reason":"Superseded 555123","slot":15300200},"sev":"Info","host":"clockwork"}""",
                ).mapNotNull(extractor::decodeLeiosEvent)

            assertThat(rawEvents).hasSize(6)

            val snap1 = requireNotNull(service1.recordEvents(10L, "prevp", networkKey, rawEvents))
            // 4 unique rows persisted: ebOld(32), eb1(32), eb1(66), eb2(not_voted)
            assertThat(store.rows).hasSize(4)
            // Current epoch in-memory counters exclude ebOld and deduplicate intra-batch seat 32 + eb2 NotVoted
            assertThat(snap1.votesCast).isEqualTo(2L)
            assertThat(snap1.votesSkipped).isEqualTo(1L)
            assertThat(snap1.votesSkippedByReason).containsExactly("AnnouncedLate", 1L)
            assertThat(notifiedNetworks).containsExactly(networkKey)
            verify(exactly = 1) { ws1.convertAndSend("/topic/messages", any<SocketResponse.Success<*>>()) }

            // Cross-batch full replay: zero new rows, zero counter bumps, zero WS broadcast, zero listener notifications
            notifiedNetworks.clear()
            service1.recordEvents(10L, "prevp", networkKey, rawEvents)
            assertThat(store.rows).hasSize(4)
            val afterReplay = requireNotNull(service1.snapshot(10L))
            assertThat(afterReplay.votesCast).isEqualTo(2L)
            assertThat(afterReplay.votesSkipped).isEqualTo(1L)
            assertThat(notifiedNetworks).isEmpty()
            verify(exactly = 1) { ws1.convertAndSend("/topic/messages", any<SocketResponse.Success<*>>()) }

            // Replay-only batch on quietProducer (already-present or prior-epoch vote) must not create phantom 0-vote state
            val oldOnlyEvent =
                requireNotNull(
                    extractor.decodeLeiosEvent(
                        """{"at":"2027-01-01T22:34:21Z","ns":"Leios.Voting.Voted","data":{"ebHash":"$ebOld","kind":"Voted","rbHash":"$rb1","seat":9,"slot":15290500},"sev":"Info","host":"clockwork"}""",
                    ),
                )
            service1.recordEvents(11L, "quiet-bp", networkKey, listOf(oldOnlyEvent))
            assertThat(service1.snapshot(11L)).isNull()

            // Simulate JorManager restart: new service hydrates ONLY current epoch (1530) and NOT quietProducer (0 current-epoch rows)
            val ws2 = mockk<SimpMessagingTemplate>(relaxed = true)
            val service2 =
                LeiosLiveTelemetryService(
                    webSocketTemplate = ws2,
                    nodeRepository = nodeRepo,
                    fileRepository = fileRepo,
                    cardanoRepository = cardanoRepo,
                    blockUtils = blockUtils,
                    jsonMapper = jsonMapper,
                )
            // Live event arrives BEFORE ApplicationReadyEvent (SmartLifecycle ordering) -> lazy ensureHydrated() runs first
            val eb3 = "44".repeat(32)
            val liveAfterRestart =
                requireNotNull(
                    extractor.decodeLeiosEvent(
                        """{"at":"2027-01-02T10:05:00Z","ns":"Leios.Voting.Voted","data":{"ebHash":"$eb3","kind":"Voted","rbHash":"$rb1","seat":32,"slot":15300300},"sev":"Info","host":"clockwork"}""",
                    ),
                )
            service2.recordEvents(10L, "prevp", networkKey, listOf(liveAfterRestart))
            service2.hydrateOnStartup() // must be a no-op with zero double-counting

            val hydratedSnap = requireNotNull(service2.snapshot(10L))
            assertThat(hydratedSnap.votesCast).isEqualTo(3L) // 2 hydrated from Ep 1530 + 1 new live
            assertThat(hydratedSnap.votesSkipped).isEqualTo(1L)
            assertThat(hydratedSnap.votesSkippedByReason).containsExactly("AnnouncedLate", 1L)
            // Newest-first order in recentEvents: slot 15300300 first, then 15300200, then 15300100
            assertThat(hydratedSnap.recentEvents.first().slot).isEqualTo(15300300L)
            assertThat(hydratedSnap.recentEvents[1].slot).isEqualTo(15300200L)
            assertThat(hydratedSnap.recentEvents[2].slot).isEqualTo(15300100L)
            // quietProducer had 0 rows in Ep 1530 -> MUST stay null (C4)
            assertThat(service2.snapshot(11L)).isNull()
            // lastVoteAt must be strictly from Voted (never overwritten by NotVoted) and compare Instants chronologically
            assertThat(hydratedSnap.lastVoteSlot).isEqualTo(15300300L)

            // Epoch rollover without restart: advance to epoch 1531 and trigger NodeMonitor mergeIntoNodeLeiosStats
            currentEpoch.set(1531L)
            val broadcasts = mutableListOf<SocketResponse.Success<*>>()
            val merged =
                requireNotNull(
                    service2.mergeIntoNodeLeiosStats(10L, NodeLeiosStats(dbImmutableEbs = 89L)),
                )
            assertThat(merged.votesCast).isEqualTo(0L)
            assertThat(merged.votesSkipped).isEqualTo(0L)
            assertThat(merged.lastVoteAt).isNull()
            verify(atLeast = 2) { ws2.convertAndSend("/topic/messages", capture(broadcasts)) }
            val rolledOverData = broadcasts.last().data as LeiosNodeLiveTelemetry
            assertThat(rolledOverData.votesCast).isEqualTo(0L)
            assertThat(rolledOverData.votesSkipped).isEqualTo(0L)
            assertThat(rolledOverData.scopedToProducer).isFalse()
        }
    }

    @Test
    fun hydrationRetriesAfterTransientFailureWithoutWipingLiveNonVoteCountersAndRespectsInstantOrder() {
        val store = StatefulVoteStore()
        val networkKey = "2:2022:preview"
        val currentEpoch = AtomicLong(1530L)
        val producer = coreNode(10L, "prevp")
        val (nodeRepo, fileRepo, pair) = mockRepos(listOf(producer), networkKey, currentEpoch)
        val (cardanoRepo, blockUtils) = pair

        // Pre-populate 2 persisted votes with variable-precision timestamps where lexicographical order ('Z' > '.') disagrees with Instant order
        store.rows +=
            VoteRow(
                id = 1L,
                networkKey = networkKey,
                nodeId = 10L,
                nodeName = "prevp",
                slot = BigDecimal.valueOf(15300100L),
                ebHash = ByteArray(32) { 1 },
                outcome = "voted",
                seat = 32L,
                reason = null,
                observedAt = Timestamp.from(Instant.parse("2027-01-02T10:00:00Z")),
            )
        store.rows +=
            VoteRow(
                id = 2L,
                networkKey = networkKey,
                nodeId = 10L,
                nodeName = "prevp",
                slot = BigDecimal.valueOf(15300100L),
                ebHash = ByteArray(32) { 1 },
                outcome = "voted",
                seat = 66L,
                reason = null,
                observedAt = Timestamp.from(Instant.parse("2027-01-02T10:00:00.250Z")),
            )
        // Add 34 distinct NotVoted reasons to verify 32-key + "Other" cap during hydration
        for (i in 1..34) {
            store.rows +=
                VoteRow(
                    id = 10L + i,
                    networkKey = networkKey,
                    nodeId = 10L,
                    nodeName = "prevp",
                    slot = BigDecimal.valueOf(15300200L + i),
                    ebHash = ByteArray(32) { (i + 10).toByte() },
                    outcome = "not_voted",
                    seat = -1L,
                    reason = "Reason$i",
                    observedAt = Timestamp.from(Instant.parse("2027-01-02T10:01:00Z").plusSeconds(i.toLong())),
                )
        }

        withDatabase(store) {
            var nowNs = 0L // explicitly test nanoTime == 0L on first attempt!
            val service =
                LeiosLiveTelemetryService(
                    webSocketTemplate = mockk(relaxed = true),
                    nodeRepository = nodeRepo,
                    fileRepository = fileRepo,
                    cardanoRepository = cardanoRepo,
                    blockUtils = blockUtils,
                    jsonMapper = jsonMapper,
                )
            service.clock = { nowNs }

            // Attempt 1 fails transiently
            store.failNextSelect.set(true)
            service.hydrateOnStartup()
            assertThat(service.snapshot(10L)).isNull()

            // During cooldown, a live non-vote event (ForgedEndorserBlock) arrives
            val forged =
                ForwardedLeiosEvent.EndorserBlockForged(
                    namespace = "Forge.Loop.ForgedEndorserBlock",
                    timestamp = "2027-01-02T10:00:10Z",
                    hostname = "clockwork",
                    slot = 15300110L,
                    rbHash = "bb".repeat(32),
                    ebHash = "cc".repeat(32),
                    txCount = 50L,
                    ebSize = 4096L,
                    txReferencesSize = 2048L,
                )
            service.recordEvents(10L, "prevp", networkKey, listOf(forged))
            assertThat(requireNotNull(service.snapshot(10L)).ebsForged).isEqualTo(1L)

            // Advance past 30s cooldown -> retry succeeds, reconciles votes WITHOUT wiping ebsForged
            nowNs += LeiosLiveTelemetryService.HYDRATION_RETRY_COOLDOWN_NANOS + 1L
            val recovered = requireNotNull(service.snapshot(10L))
            assertThat(recovered.ebsForged).isEqualTo(1L)
            assertThat(recovered.votesCast).isEqualTo(2L)
            assertThat(recovered.votesSkipped).isEqualTo(34L)
            // Instant comparison picks 10:00:00.250Z over 10:00:00Z (and ignores later 10:01:34Z NotVoted!)
            assertThat(recovered.lastVoteAt).isEqualTo("2027-01-02T10:00:00.250Z")
            // 32 distinct reasons + "Other" bucket = 33 keys, with "Other" holding 2 overflowed reasons
            assertThat(recovered.votesSkippedByReason).hasSize(33)
            assertThat(recovered.votesSkippedByReason[LeiosLiveTelemetryService.OVERFLOW_REASON_KEY]).isEqualTo(2L)
        }
    }
}
