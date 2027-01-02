package com.swiftmako.jormanager.services

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.controllers.utils.BlockUtils
import com.swiftmako.jormanager.entities.Block
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.KeyInstallation
import com.swiftmako.jormanager.entities.LeiosVotingKey
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.PoolKeyObservation
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.ChainPoint
import com.swiftmako.jormanager.model.QueryTip
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.LedgerBlockDecoder
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.LeiosContentResolver
import com.swiftmako.jormanager.nodeclient.protocols.fixtures.CatchupFixtures
import com.swiftmako.jormanager.repositories.BlockRepository
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.ChainRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.KeyInstallationRepository
import com.swiftmako.jormanager.repositories.LedgerDao
import com.swiftmako.jormanager.repositories.LeiosKeyRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.PoolKeyObservationRepository
import com.swiftmako.jormanager.spring.config.Configuration
import com.swiftmako.jormanager.utils.Blake2b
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
import java.util.Collections
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.junit.jupiter.api.Test
import org.springframework.messaging.simp.SimpMessagingTemplate
import tools.jackson.databind.json.JsonMapper

class LeiosBlockActivityLifecycleTest {
    private val jsonMapper = Configuration().getJsonMapper()

    private data class SyncRow(
        val network: String,
        var generation: Long,
        var observedSlot: BigDecimal?,
        var observedHash: ByteArray?,
        var completeInclusion: Long?,
        var status: String,
        var reason: String?,
    )

    private data class InclusionRow(
        val id: Long,
        val network: String,
        val hash: ByteArray,
        val slot: BigDecimal,
        val height: BigDecimal,
        val previousHash: ByteArray?,
        val era: Int,
        val header: ByteArray,
        val body: ByteArray,
        var adopted: Boolean,
        var complete: Boolean,
        val source: String = "direct",
        val archivalPruned: Boolean = false,
    )

    private data class AnnouncementRow(
        val id: Long,
        val inclusion: Long,
        val hash: ByteArray,
        val size: BigDecimal,
        val raw: ByteArray,
    )

    private data class CertificationRow(
        val id: Long,
        val inclusion: Long,
        val announcementHash: ByteArray,
        val raw: ByteArray,
        val complete: Boolean,
    )

    private data class ContentRefRow(
        val id: Long,
        val certification: Long,
        val position: Int,
        val fullHash: ByteArray,
        val size: BigDecimal,
        val batch: Long,
    )

    private data class LeiosActivityRow(
        val id: Long,
        val network: String,
        val blockHash: ByteArray,
        var previousHash: ByteArray?,
        var slot: BigDecimal,
        var height: BigDecimal,
        var poolId: String,
        var announcedEbHash: ByteArray?,
        var announcedEbSize: Long?,
        var announcedEbStatus: String?,
        var announcedEbTxCount: Int? = null,
        var announcedEbTxBytes: Long? = null,
        var certifiedByBlockHash: ByteArray? = null,
        var certifiedAtSlot: BigDecimal? = null,
        var certifiedEbHash: ByteArray? = null,
        var certifiedEbTxCount: Int? = null,
        var certifiedEbTxBytes: Long? = null,
        var certifiedEbProducerPoolId: String? = null,
        var directTxCount: Int = 0,
        var endorsedTxCount: Int = 0,
    )

    private data class LeiosVoteRow(
        val id: Long,
        val network: String,
        val nodeId: Long,
        val nodeName: String,
        val slot: BigDecimal,
        val ebHash: ByteArray,
        val outcome: String,
        val seat: Long,
        val reason: String?,
        val observedAt: Timestamp,
    )

    /** Stateful in-memory JDBC store supporting ChainIngestionCoordinator + LeiosActivityService SQL queries. */
    private class StatefulLeiosStore {
        val statements = Collections.synchronizedList(mutableListOf<String>())
        val maxInBindCount = AtomicInteger(0)
        val syncStates = linkedMapOf<String, SyncRow>()
        val genesisHashes = linkedMapOf<String, ByteArray>()
        val inclusions = linkedMapOf<Long, InclusionRow>()
        val announcements = linkedMapOf<Long, AnnouncementRow>()
        val certifications = linkedMapOf<Long, CertificationRow>()
        val contentRefs = mutableListOf<ContentRefRow>()
        val directTxBatches = mutableListOf<Pair<Long, String>>()
        val leiosActivity = linkedMapOf<Long, LeiosActivityRow>()
        val leiosVoteActivity = linkedMapOf<Long, LeiosVoteRow>()
        var nextId = 100L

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
                        proxy(Statement::class.java) { stmtMethod, stmtArgs ->
                            when (stmtMethod.name) {
                                "execute" -> {
                                    statements += (stmtArgs.firstOrNull() as? String).orEmpty()
                                    false
                                }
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
                    "getURL" -> "jdbc:postgresql://localhost:5432/jormanager_test"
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
                    "storesLowerCaseIdentifiers" -> true
                    "storesMixedCaseQuotedIdentifiers" -> true
                    "supportsMixedCaseQuotedIdentifiers" -> true
                    "supportsBatchUpdates", "supportsTransactions", "supportsSelectForUpdate", "supportsGetGeneratedKeys" -> true
                    "getDefaultTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED
                    else -> if (method.returnType == String::class.java) "" else defaultValue(method.returnType)
                }
            }

        private fun preparedStatement(sql: String): PreparedStatement {
            val params = linkedMapOf<Int, Any?>()
            var generatedKey: Long? = null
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
                    "addBatch", "clearBatch" -> null
                    "executeBatch" -> IntArray(0)
                    "executeQuery" -> {
                        statements += sql
                        trackInCount(sql)
                        resultSet(executeSelect(sql, params))
                    }
                    "executeUpdate" -> {
                        statements += sql
                        executeMutation(sql, params) { generatedKey = it }
                    }
                    "getGeneratedKeys" -> {
                        val key = generatedKey
                        resultSet(if (key != null) listOf(listOf(key)) else emptyList())
                    }
                    "execute" -> {
                        statements += sql
                        if (sql.trimStart().startsWith("SELECT", ignoreCase = true)) {
                            true
                        } else {
                            executeMutation(sql, params) { generatedKey = it }
                            false
                        }
                    }
                    "close" -> null
                    else -> defaultValue(method.returnType)
                }
            }
        }

        private fun trackInCount(sql: String) {
            val inMatch = Regex("(?is)\\bIN\\s*\\(([^)]+)\\)").find(sql) ?: return
            val count = inMatch.groupValues[1].split(',').count { it.isNotBlank() }
            maxInBindCount.accumulateAndGet(count, ::maxOf)
        }

        private fun extractLongInIds(
            normalized: String,
            params: Map<Int, Any?>,
        ): Set<Long> {
            val fromParams = params.values
                .filterIsInstance<Number>()
                .map { it.toLong() }
                .toSet()
            if (fromParams.isNotEmpty()) return fromParams
            val inMatch = Regex("(?is)\\bIN\\s*\\(([^)]+)\\)").find(normalized) ?: return emptySet()
            return inMatch.groupValues[1]
                .split(',')
                .mapNotNull { it.trim().toLongOrNull() }
                .toSet()
        }

        private fun parseProjectedColumns(sql: String): List<String> {
            val selectBody =
                Regex("(?is)^\\s*SELECT\\s+(.*?)\\s+FROM\\s+").find(sql)?.groupValues?.get(1)
                    ?: error("Unable to parse SELECT clause: $sql")
            return selectBody.split(',').map { it.trim().removeSurrounding("\"") }
        }

        private fun extractLimit(sql: String): Int? =
            Regex("(?is)\\bLIMIT\\s+(\\d+)")
                .find(sql)
                ?.groupValues
                ?.get(1)
                ?.toInt()

        private fun executeSelect(
            sql: String,
            params: Map<Int, Any?>,
        ): List<List<Any?>> {
            val normalized = sql.replace("\"", "")

            // Raw JDBC slot-bounds query in LeiosActivityService
            if (normalized.contains("SELECT MIN(slot), MAX(slot) FROM leios_block_activity", ignoreCase = true)) {
                val network = params[1] as String
                val slots = leiosActivity.values.filter { it.network == network }.map { it.slot }
                return if (slots.isEmpty()) {
                    listOf(listOf(null, null))
                } else {
                    listOf(listOf(slots.min(), slots.max()))
                }
            }

            if (normalized.contains("SELECT MIN(slot), MAX(slot) FROM leios_vote_activity", ignoreCase = true)) {
                val network = params[1] as String
                val slots = leiosVoteActivity.values.filter { it.network == network }.map { it.slot }
                return if (slots.isEmpty()) {
                    listOf(listOf(null, null))
                } else {
                    listOf(listOf(slots.min(), slots.max()))
                }
            }

            if (normalized.contains("FROM leios_vote_activity", ignoreCase = true) &&
                normalized.contains("GROUP BY outcome, reason", ignoreCase = true)
            ) {
                val network = params[1] as String
                val startSlot = params[2] as? BigDecimal
                val endSlot = params[3] as? BigDecimal
                val matching =
                    leiosVoteActivity.values.filter { row ->
                        row.network == network &&
                            (startSlot == null || row.slot >= startSlot) &&
                            (endSlot == null || row.slot < endSlot)
                    }
                return matching
                    .groupBy { it.outcome to it.reason }
                    .map { (key, rows) ->
                        val maxSlot = rows.maxOf { it.slot }
                        val maxObs = rows.maxBy { it.observedAt.toInstant() }.observedAt
                        listOf(key.first, key.second, rows.size, maxSlot, maxObs)
                    }
            }

            if (normalized.contains("SELECT COUNT(DISTINCT eb_hash)", ignoreCase = true) &&
                normalized.contains("FROM leios_vote_activity", ignoreCase = true)
            ) {
                val network = params[1] as String
                val startSlot = params[2] as? BigDecimal
                val endSlot = params[3] as? BigDecimal
                val distinctCount =
                    leiosVoteActivity.values
                        .filter { row ->
                            row.network == network &&
                                row.outcome == "voted" &&
                                (startSlot == null || row.slot >= startSlot) &&
                                (endSlot == null || row.slot < endSlot)
                        }.map { it.ebHash.toHexString() }
                        .distinct()
                        .size
                return listOf(listOf(distinctCount))
            }

            if (normalized.contains("FROM leios_vote_activity", ignoreCase = true) &&
                normalized.contains("eb_hash IN (", ignoreCase = true)
            ) {
                val network = params[1] as String
                val requestedHashes =
                    params.entries
                        .filter { it.key >= 2 }
                        .mapNotNull { it.value as? ByteArray }
                        .map { it.toHexString() }
                        .toSet()
                return leiosVoteActivity.values
                    .filter { row -> row.network == network && row.ebHash.toHexString() in requestedHashes }
                    .map { row -> listOf(row.ebHash, row.outcome, row.seat, row.reason, row.nodeName) }
            }

            // Raw JDBC SQL GROUP BY pool_id aggregation in LeiosActivityService
            if (normalized.contains("FROM leios_block_activity", ignoreCase = true) &&
                normalized.contains("GROUP BY pool_id", ignoreCase = true)
            ) {
                val network = params[1] as String
                val startSlot = params[2] as? BigDecimal
                val endSlot = params[3] as? BigDecimal
                val matching =
                    leiosActivity.values.filter { row ->
                        row.network == network &&
                            (startSlot == null || row.slot >= startSlot) &&
                            (endSlot == null || row.slot < endSlot)
                    }
                return matching
                    .groupBy { it.poolId }
                    .map { (poolId, rows) ->
                        val announced = rows.count { it.announcedEbHash != null }
                        val certified = rows.count { it.announcedEbHash != null && it.announcedEbStatus == "certified" }
                        val uncertified = rows.count { it.announcedEbHash != null && it.announcedEbStatus == "uncertified" }
                        val pending =
                            rows.count {
                                it.announcedEbHash != null &&
                                    (it.announcedEbStatus == null || it.announcedEbStatus !in setOf("certified", "uncertified"))
                            }
                        val certRbs = rows.count { it.certifiedEbHash != null }
                        val endorsedTxs =
                            rows.filter { it.certifiedEbHash != null }.sumOf { (it.certifiedEbTxCount ?: it.endorsedTxCount).toLong() }
                        val directTxs = rows.sumOf { it.directTxCount.toLong() }
                        val endorsedBytes =
                            rows.filter { it.certifiedEbHash != null }.sumOf { it.certifiedEbTxBytes ?: 0L }
                        listOf(poolId, announced, certified, uncertified, pending, certRbs, endorsedTxs, directTxs, endorsedBytes)
                    }
            }

            val columns = parseProjectedColumns(normalized)
            return when {
                normalized.contains("FROM sync_states", ignoreCase = true) -> {
                    val network = params[1] as String
                    val state = syncStates[network] ?: return emptyList()
                    listOf(
                        columns.map { col ->
                            when (col.substringAfterLast('.')) {
                                "network_key" -> state.network
                                "generation" -> state.generation
                                "observed_slot" -> state.observedSlot
                                "observed_hash" -> state.observedHash
                                "complete_inclusion_id" -> state.completeInclusion
                                "status" -> state.status
                                "reason" -> state.reason
                                else -> error("Unexpected sync_states column '$col'")
                            }
                        },
                    )
                }
                normalized.contains("FROM network_genesis", ignoreCase = true) -> {
                    val network = params[1] as String
                    val hash = genesisHashes[network] ?: return emptyList()
                    listOf(
                        columns.map { col ->
                            when (col.substringAfterLast('.')) {
                                "network_key" -> network
                                "genesis_hash" -> hash
                                "seeded" -> true
                                else -> error("Unexpected network_genesis column '$col'")
                            }
                        },
                    )
                }
                normalized.contains("FROM chain_inclusions", ignoreCase = true) -> {
                    val limit = extractLimit(normalized)
                    var matched =
                        when {
                            normalized.contains("WHERE chain_inclusions.id = ?", ignoreCase = true) -> {
                                val id = (params[1] as Number).toLong()
                                listOfNotNull(inclusions[id])
                            }
                            normalized.contains("chain_inclusions.era = ?", ignoreCase = true) -> {
                                val network = params[1] as String
                                val era = (params[2] as Number).toInt()
                                val cursorSlot = params[3] as? BigDecimal
                                val cursorId = (params[5] as? Number)?.toLong()
                                inclusions.values
                                    .filter { row ->
                                        row.network == network &&
                                            row.era == era &&
                                            row.adopted &&
                                            row.complete &&
                                            (
                                                cursorSlot == null ||
                                                    row.slot > cursorSlot ||
                                                    (row.slot.compareTo(cursorSlot) == 0 && cursorId != null && row.id > cursorId)
                                            )
                                    }.sortedWith(compareBy<InclusionRow> { it.slot }.thenBy { it.id })
                            }
                            normalized.contains("chain_inclusions.slot = ?", ignoreCase = true) -> {
                                val network = params[1] as String
                                val hash = params[2] as ByteArray
                                val slot = params[3] as BigDecimal
                                val adoptedOnly = normalized.contains("chain_inclusions.adopted = TRUE", ignoreCase = true)
                                inclusions.values.filter {
                                    it.network == network &&
                                        it.hash.contentEquals(hash) &&
                                        it.slot.compareTo(slot) == 0 &&
                                        (!adoptedOnly || it.adopted)
                                }
                            }
                            normalized.contains("chain_inclusions.header_hash = ?", ignoreCase = true) -> {
                                val network = params[1] as String
                                val hash = params[2] as ByteArray
                                val adoptedOnly = normalized.contains("chain_inclusions.adopted = TRUE", ignoreCase = true)
                                inclusions.values.filter {
                                    it.network == network &&
                                        it.hash.contentEquals(hash) &&
                                        (!adoptedOnly || it.adopted)
                                }
                            }
                            else -> error("Unhandled chain_inclusions SELECT: $sql")
                        }
                    if (limit != null) matched = matched.take(limit)
                    matched.map { row ->
                        columns.map { col ->
                            when (col.substringAfterLast('.')) {
                                "id" -> row.id
                                "network_key" -> row.network
                                "header_hash" -> row.hash
                                "slot" -> row.slot
                                "height" -> row.height
                                "previous_hash" -> row.previousHash
                                "era" -> row.era
                                "raw_header" -> row.header
                                "raw_body" -> row.body
                                "adopted" -> row.adopted
                                "complete" -> row.complete
                                "source" -> row.source
                                "archival_pruned" -> row.archivalPruned
                                else -> error("Unexpected chain_inclusions column '$col'")
                            }
                        }
                    }
                }
                normalized.contains("FROM leios_announcements", ignoreCase = true) -> {
                    val matched =
                        if (normalized.contains("IN (", ignoreCase = true)) {
                            val ids = extractLongInIds(normalized, params)
                            announcements.values.filter { it.inclusion in ids }
                        } else {
                            val incId = (params[1] as Number).toLong()
                            announcements.values.filter { it.inclusion == incId }
                        }
                    matched.map { row ->
                        columns.map { col ->
                            when (col.substringAfterLast('.')) {
                                "id" -> row.id
                                "inclusion_id" -> row.inclusion
                                "eb_hash" -> row.hash
                                "eb_size" -> row.size
                                "raw_announcement" -> row.raw
                                else -> error("Unexpected leios_announcements column '$col'")
                            }
                        }
                    }
                }
                normalized.contains("FROM leios_certifications", ignoreCase = true) -> {
                    val matched =
                        if (normalized.contains("IN (", ignoreCase = true)) {
                            val ids = extractLongInIds(normalized, params)
                            certifications.values.filter { it.inclusion in ids }
                        } else {
                            val incId = (params[1] as Number).toLong()
                            certifications.values.filter { it.inclusion == incId }
                        }
                    matched.map { row ->
                        columns.map { col ->
                            when (col.substringAfterLast('.')) {
                                "id" -> row.id
                                "inclusion_id" -> row.inclusion
                                "announcement_hash" -> row.announcementHash
                                "raw_certificate" -> row.raw
                                "complete" -> row.complete
                                else -> error("Unexpected leios_certifications column '$col'")
                            }
                        }
                    }
                }
                normalized.contains("FROM leios_content_references", ignoreCase = true) -> {
                    val certIds = extractLongInIds(normalized, params)
                    contentRefs
                        .filter { it.certification in certIds }
                        .map { row ->
                            columns.map { col ->
                                when (col.substringAfterLast('.')) {
                                    "id" -> row.id
                                    "certification_id" -> row.certification
                                    "position" -> row.position
                                    "full_hash" -> row.fullHash
                                    "tx_size" -> row.size
                                    "batch_id" -> row.batch
                                    else -> error("Unexpected leios_content_references column '$col'")
                                }
                            }
                        }
                }
                normalized.contains("FROM transaction_batches", ignoreCase = true) -> {
                    val ids = extractLongInIds(normalized, params)
                    val sourceKind = params.values.filterIsInstance<String>().firstOrNull()
                    directTxBatches
                        .filter { (incId, kind) -> incId in ids && (sourceKind == null || kind == sourceKind) }
                        .map { (incId, _) -> listOf(incId) }
                }
                normalized.contains("FROM leios_block_activity", ignoreCase = true) -> {
                    val limit = extractLimit(normalized)
                    val network = params[1] as? String
                    val byteList = params.values.filterIsInstance<ByteArray>()
                    val bigDecimals = params.values.filterIsInstance<BigDecimal>()
                    val requireAnnounced = normalized.contains("announced_eb_hash IS NOT NULL", ignoreCase = true)
                    var rows =
                        leiosActivity.values.filter { row ->
                            (network == null || row.network == network) &&
                                (!requireAnnounced || row.announcedEbHash != null) &&
                                (byteList.isEmpty() || byteList.any { it.contentEquals(row.blockHash) }) &&
                                (
                                    bigDecimals.size < 2 ||
                                        (row.slot >= bigDecimals[0] && row.slot < bigDecimals[1])
                                )
                        }
                    if (normalized.contains("ORDER BY", ignoreCase = true) && normalized.contains("DESC", ignoreCase = true)) {
                        rows = rows.sortedWith(compareByDescending<LeiosActivityRow> { it.slot }.thenByDescending { it.id })
                    }
                    if (limit != null) rows = rows.take(limit)
                    rows.map { row ->
                        columns.map { col ->
                            when (col.substringAfterLast('.')) {
                                "id" -> row.id
                                "network_key" -> row.network
                                "block_hash" -> row.blockHash
                                "previous_hash" -> row.previousHash
                                "slot" -> row.slot
                                "height" -> row.height
                                "pool_id" -> row.poolId
                                "announced_eb_hash" -> row.announcedEbHash
                                "announced_eb_size" -> row.announcedEbSize
                                "announced_eb_status" -> row.announcedEbStatus
                                "announced_eb_tx_count" -> row.announcedEbTxCount
                                "announced_eb_tx_bytes" -> row.announcedEbTxBytes
                                "certified_by_block_hash" -> row.certifiedByBlockHash
                                "certified_at_slot" -> row.certifiedAtSlot
                                "certified_eb_hash" -> row.certifiedEbHash
                                "certified_eb_tx_count" -> row.certifiedEbTxCount
                                "certified_eb_tx_bytes" -> row.certifiedEbTxBytes
                                "certified_eb_producer_pool_id" -> row.certifiedEbProducerPoolId
                                "direct_tx_count" -> row.directTxCount
                                "endorsed_tx_count" -> row.endorsedTxCount
                                else -> error("Unexpected leios_block_activity column '$col' in SQL: $sql")
                            }
                        }
                    }
                }
                normalized.contains("FROM input_occurrences", ignoreCase = true) -> listOf(listOf(0L))
                normalized.contains("FROM reversible_changes", ignoreCase = true) ||
                    normalized.contains("FROM output_occurrences", ignoreCase = true) -> emptyList()
                else -> error("Unhandled SELECT in StatefulLeiosStore: $sql")
            }
        }

        private fun executeMutation(
            sql: String,
            params: Map<Int, Any?>,
            onGeneratedKey: (Long) -> Unit = {},
        ): Int {
            val normalized = sql.replace("\"", "")
            return when {
                normalized.startsWith("INSERT INTO sync_states", ignoreCase = true) -> {
                    val network = params[1] as String
                    if (network in syncStates) {
                        0
                    } else {
                        syncStates[network] =
                            SyncRow(
                                network = network,
                                generation = (params[2] as Number).toLong(),
                                observedSlot = params[5] as BigDecimal?,
                                observedHash = params[6] as ByteArray?,
                                completeInclusion = (params[7] as Number?)?.toLong(),
                                status = params[3] as String,
                                reason = params[4] as String?,
                            )
                        1
                    }
                }
                normalized.startsWith("UPDATE sync_states", ignoreCase = true) -> {
                    val setClause =
                        Regex("(?is)UPDATE\\s+sync_states\\s+SET\\s+(.*?)\\s+WHERE").find(normalized)?.groupValues?.get(1)
                            ?: error("Unable to parse UPDATE sync_states: $sql")
                    val assignments = setClause.split(',').map { it.substringBefore('=').trim() }
                    val network = params[assignments.size + 1] as String
                    val row = requireNotNull(syncStates[network]) { "Missing sync_states row for $network" }
                    assignments.forEachIndexed { idx, col ->
                        val value = params[idx + 1]
                        when (col) {
                            "generation" -> row.generation = (value as Number).toLong()
                            "observed_slot" -> row.observedSlot = value as BigDecimal?
                            "observed_hash" -> row.observedHash = value as ByteArray?
                            "complete_inclusion_id" -> row.completeInclusion = (value as Number?)?.toLong()
                            "status" -> row.status = value as String
                            "reason" -> row.reason = value as String?
                        }
                    }
                    1
                }
                normalized.startsWith("INSERT INTO chain_inclusions", ignoreCase = true) -> {
                    val id = ++nextId
                    val colList =
                        Regex("(?is)INSERT\\s+INTO\\s+chain_inclusions\\s*\\((.*?)\\)\\s*VALUES")
                            .find(normalized)
                            ?.groupValues
                            ?.get(1)
                            ?.split(',')
                            ?.map { it.trim() }
                            ?: error("Unable to parse INSERT INTO chain_inclusions: $sql")
                    val byCol = colList.mapIndexed { idx, col -> col to params[idx + 1] }.toMap()
                    inclusions[id] =
                        InclusionRow(
                            id = id,
                            network = byCol["network_key"] as String,
                            hash = byCol["header_hash"] as ByteArray,
                            slot = byCol["slot"] as BigDecimal,
                            height = byCol["height"] as BigDecimal,
                            previousHash = byCol["previous_hash"] as ByteArray?,
                            era = (byCol["era"] as Number).toInt(),
                            header = byCol["raw_header"] as ByteArray,
                            body = byCol["raw_body"] as ByteArray,
                            adopted = byCol["adopted"] as Boolean,
                            complete = byCol["complete"] as Boolean,
                            source = byCol["source"] as String,
                            archivalPruned = (byCol["archival_pruned"] as? Boolean) ?: false,
                        )
                    onGeneratedKey(id)
                    1
                }
                normalized.startsWith("UPDATE chain_inclusions", ignoreCase = true) -> {
                    val setClause =
                        Regex("(?is)UPDATE\\s+chain_inclusions\\s+SET\\s+(.*?)\\s+WHERE").find(normalized)?.groupValues?.get(1)
                            ?: error("Unable to parse UPDATE chain_inclusions: $sql")
                    val assignments = setClause.split(',').map { it.substringBefore('=').trim() }
                    val id = (params[assignments.size + 1] as Number).toLong()
                    val row = requireNotNull(inclusions[id])
                    assignments.forEachIndexed { idx, col ->
                        val value = params[idx + 1]
                        when (col) {
                            "complete" -> row.complete = value as Boolean
                            "adopted" -> row.adopted = value as Boolean
                        }
                    }
                    1
                }
                normalized.startsWith("INSERT INTO leios_announcements", ignoreCase = true) -> {
                    val id = ++nextId
                    announcements[id] =
                        AnnouncementRow(
                            id = id,
                            inclusion = (params[1] as Number).toLong(),
                            hash = params[2] as ByteArray,
                            size = params[3] as BigDecimal,
                            raw = params[4] as ByteArray,
                        )
                    onGeneratedKey(id)
                    1
                }
                normalized.startsWith("INSERT INTO leios_certifications", ignoreCase = true) -> {
                    val id = ++nextId
                    certifications[id] =
                        CertificationRow(
                            id = id,
                            inclusion = (params[1] as Number).toLong(),
                            announcementHash = params[2] as ByteArray,
                            raw = params[3] as ByteArray,
                            complete = params[4] as Boolean,
                        )
                    onGeneratedKey(id)
                    1
                }
                normalized.startsWith("INSERT INTO leios_block_activity", ignoreCase = true) -> {
                    val colList =
                        Regex("(?is)INSERT\\s+INTO\\s+leios_block_activity\\s*\\((.*?)\\)\\s*VALUES")
                            .find(normalized)
                            ?.groupValues
                            ?.get(1)
                            ?.split(',')
                            ?.map { it.trim() }
                            ?: error("Unable to parse INSERT INTO leios_block_activity: $sql")
                    val byCol = colList.mapIndexed { idx, col -> col to params[idx + 1] }.toMap()
                    val network = byCol["network_key"] as String
                    val blockHash = byCol["block_hash"] as ByteArray
                    check(leiosActivity.values.none { it.network == network && it.blockHash.contentEquals(blockHash) }) {
                        "Unique constraint violation on (network_key, block_hash) for ${blockHash.toHexString()}"
                    }
                    val id = ++nextId
                    leiosActivity[id] =
                        LeiosActivityRow(
                            id = id,
                            network = network,
                            blockHash = blockHash,
                            previousHash = byCol["previous_hash"] as ByteArray?,
                            slot = byCol["slot"] as BigDecimal,
                            height = byCol["height"] as BigDecimal,
                            poolId = byCol["pool_id"] as String,
                            announcedEbHash = byCol["announced_eb_hash"] as ByteArray?,
                            announcedEbSize = (byCol["announced_eb_size"] as Number?)?.toLong(),
                            announcedEbStatus = byCol["announced_eb_status"] as String?,
                            certifiedEbHash = byCol["certified_eb_hash"] as ByteArray?,
                            certifiedEbTxCount = (byCol["certified_eb_tx_count"] as Number?)?.toInt(),
                            certifiedEbTxBytes = (byCol["certified_eb_tx_bytes"] as Number?)?.toLong(),
                            certifiedEbProducerPoolId = byCol["certified_eb_producer_pool_id"] as String?,
                            directTxCount = (byCol["direct_tx_count"] as Number?)?.toInt() ?: 0,
                            endorsedTxCount = (byCol["endorsed_tx_count"] as Number?)?.toInt() ?: 0,
                        )
                    onGeneratedKey(id)
                    1
                }
                normalized.startsWith("UPDATE leios_block_activity", ignoreCase = true) -> {
                    val setClause =
                        Regex("(?is)UPDATE\\s+leios_block_activity\\s+SET\\s+(.*?)\\s+WHERE").find(normalized)?.groupValues?.get(1)
                            ?: error("Unable to parse UPDATE leios_block_activity: $sql")
                    val assignments = setClause.split(',').map { it.substringBefore('=').trim() }
                    val targets =
                        if (normalized.contains("WHERE leios_block_activity.id = ?", ignoreCase = true)) {
                            val id = (params[assignments.size + 1] as Number).toLong()
                            listOfNotNull(leiosActivity[id])
                        } else {
                            val network = params[assignments.size + 1] as String
                            val hash = params[assignments.size + 2] as ByteArray
                            val statusFilter = params[assignments.size + 3] as? String
                            val requireAnnounced = normalized.contains("announced_eb_hash IS NOT NULL", ignoreCase = true)
                            leiosActivity.values.filter { row ->
                                row.network == network &&
                                    row.blockHash.contentEquals(hash) &&
                                    (!requireAnnounced || row.announcedEbHash != null) &&
                                    (statusFilter == null || row.announcedEbStatus == statusFilter)
                            }
                        }
                    for (row in targets) {
                        assignments.forEachIndexed { idx, col ->
                            val value = params[idx + 1]
                            when (col) {
                                "previous_hash" -> row.previousHash = value as ByteArray?
                                "slot" -> row.slot = value as BigDecimal
                                "height" -> row.height = value as BigDecimal
                                "pool_id" -> row.poolId = value as String
                                "announced_eb_hash" -> row.announcedEbHash = value as ByteArray?
                                "announced_eb_size" -> row.announcedEbSize = (value as Number?)?.toLong()
                                "announced_eb_status" -> row.announcedEbStatus = value as String?
                                "announced_eb_tx_count" -> row.announcedEbTxCount = (value as Number?)?.toInt()
                                "announced_eb_tx_bytes" -> row.announcedEbTxBytes = (value as Number?)?.toLong()
                                "certified_by_block_hash" -> row.certifiedByBlockHash = value as ByteArray?
                                "certified_at_slot" -> row.certifiedAtSlot = value as BigDecimal?
                                "certified_eb_hash" -> row.certifiedEbHash = value as ByteArray?
                                "certified_eb_tx_count" -> row.certifiedEbTxCount = (value as Number?)?.toInt()
                                "certified_eb_tx_bytes" -> row.certifiedEbTxBytes = (value as Number?)?.toLong()
                                "certified_eb_producer_pool_id" -> row.certifiedEbProducerPoolId = value as String?
                                "direct_tx_count" -> row.directTxCount = (value as Number?)?.toInt() ?: 0
                                "endorsed_tx_count" -> row.endorsedTxCount = (value as Number?)?.toInt() ?: 0
                            }
                        }
                    }
                    targets.size
                }
                normalized.startsWith("DELETE FROM leios_block_activity", ignoreCase = true) -> {
                    val network = params[1] as String
                    val hash = params[2] as ByteArray
                    val ids = leiosActivity.values.filter { it.network == network && it.blockHash.contentEquals(hash) }.map { it.id }
                    ids.forEach { leiosActivity.remove(it) }
                    ids.size
                }
                normalized.startsWith("INSERT INTO leios_vote_activity", ignoreCase = true) -> {
                    val network = params[1] as String
                    val nodeId = (params[2] as Number).toLong()
                    val nodeName = params[3] as String
                    val slot = params[4] as BigDecimal
                    val ebHash = params[5] as ByteArray
                    val outcome = params[6] as String
                    val seat = (params[7] as Number).toLong()
                    val reason = params[8] as String?
                    val observedAt = params[9] as Timestamp
                    val exists =
                        leiosVoteActivity.values.any {
                            it.network == network &&
                                it.nodeId == nodeId &&
                                it.ebHash.contentEquals(ebHash) &&
                                it.outcome == outcome &&
                                it.seat == seat
                        }
                    if (exists) {
                        0
                    } else {
                        val id = nextId++
                        leiosVoteActivity[id] = LeiosVoteRow(id, network, nodeId, nodeName, slot, ebHash.copyOf(), outcome, seat, reason, observedAt)
                        onGeneratedKey(id)
                        1
                    }
                }
                normalized.startsWith("DELETE FROM leios_vote_activity", ignoreCase = true) -> {
                    val network = params[1] as String
                    val beforeSlot = params[2] as BigDecimal
                    val limit = (params[3] as Number).toInt()
                    val victimIds =
                        leiosVoteActivity.values
                            .filter { it.network == network && it.slot < beforeSlot }
                            .sortedBy { it.slot }
                            .take(limit)
                            .map { it.id }
                    victimIds.forEach { leiosVoteActivity.remove(it) }
                    victimIds.size
                }
                normalized.startsWith("DELETE FROM reversible_changes", ignoreCase = true) ||
                    normalized.startsWith("DELETE FROM ", ignoreCase = true) ||
                    normalized.startsWith("UPDATE ledger_utxos", ignoreCase = true) ||
                    normalized.startsWith("INSERT INTO ", ignoreCase = true) -> 0
                else -> error("Unhandled mutation in StatefulLeiosStore: $sql")
            }
        }

        private fun resultSet(rows: List<List<Any?>>): ResultSet {
            var cursor = -1
            var lastNull = false
            val meta =
                proxy(ResultSetMetaData::class.java) { method, _ ->
                    when (method.name) {
                        "getColumnCount" -> rows.firstOrNull()?.size ?: 0
                        "getColumnName", "getColumnLabel" -> "id"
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
                    "findColumn" -> 1
                    "getObject" -> {
                        val value = rows[cursor][(args[0] as Int) - 1]
                        lastNull = value == null
                        value
                    }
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
                    "getBoolean" -> {
                        val value = rows[cursor][(args[0] as Int) - 1] as Boolean?
                        lastNull = value == null
                        value ?: false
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
                    when (method.name) {
                        "toString" -> "Stateful${type.simpleName}"
                        "hashCode" -> System.identityHashCode(this)
                        "equals" -> false
                        else -> handler(method, rawArgs ?: emptyArray())
                    }
                },
            )

        private fun defaultValue(returnType: Class<*>): Any? =
            when (returnType) {
                java.lang.Boolean.TYPE -> false
                java.lang.Integer.TYPE -> 0
                java.lang.Long.TYPE -> 0L
                java.lang.Short.TYPE -> 0.toShort()
                java.lang.Byte.TYPE -> 0.toByte()
                java.lang.Double.TYPE -> 0.0
                java.lang.Float.TYPE -> 0f
                else -> null
            }
    }

    private fun <T> withStatefulStore(
        fastCatchupEnabled: Boolean = true,
        listener: LeiosActivityChangeListener? = null,
        body: (StatefulLeiosStore, ChainIngestionCoordinator) -> T,
    ): T {
        val store = StatefulLeiosStore()
        val db = Database.connect(store.dataSource())
        val projector = mockk<BatchEffectProjector>(relaxed = true)
        val messages = mockk<SimpMessagingTemplate>(relaxed = true)
        val coordinator =
            ChainIngestionCoordinator(
                projector = projector,
                messages = messages,
                walletRefresh = Configuration().getRefreshWalletChannel(),
                walletLedger = mockk<LedgerDao>(relaxed = true),
                archivalPruningEnabled = true,
                archivalRetentionMinutes = 1L,
                inactivityMinutes = 1L,
                fastCatchupEnabled = fastCatchupEnabled,
                leiosActivityListener = listener,
            )
        try {
            return body(store, coordinator)
        } finally {
            TransactionManager.closeAndUnregister(db)
        }
    }

    @Test
    fun dijkstraAnnouncementCertifiesAndRevertsToPendingOnRollback() =
        withStatefulStore(fastCatchupEnabled = false) { store, coordinator ->
            val network = "leios-net"
            store.genesisHashes[network] = ByteArray(32)
            val generation = coordinator.beginSession(network)

            val replay = CatchupFixtures.leios(count = 2)
            val firstRaw = replay.blocks[0]
            val secondRaw = replay.blocks[1]
            val firstDecoded = LedgerBlockDecoder.decode(QueryTip.ERA_DIJKSTRA, firstRaw)
            val secondDecoded = LedgerBlockDecoder.decode(QueryTip.ERA_DIJKSTRA, secondRaw)
            val firstHash = CatchupFixtures.blockHash(firstRaw)
            val secondHash = CatchupFixtures.blockHash(secondRaw)
            val endorsement = requireNotNull(replay.endorsement)
            val closure =
                LeiosContentResolver.resolve(
                    Blake2b.hash256(endorsement),
                    endorsement.size.toLong(),
                    endorsement,
                    replay.transactions.associateBy { Blake2b.hash256(it).toHexString() },
                )

            coordinator.adopt(network, generation, QueryTip.ERA_DIJKSTRA, firstDecoded, ChainPoint("1", firstHash.toHexString()))
            val firstRow = store.leiosActivity.values.single { it.blockHash.contentEquals(firstHash) }
            assertThat(firstRow.announcedEbStatus).isEqualTo("pending")
            assertThat(firstRow.announcedEbHash).isEqualTo(closure.ebHash)

            coordinator.adopt(network, generation, QueryTip.ERA_DIJKSTRA, secondDecoded, ChainPoint("2", secondHash.toHexString()), closure)
            assertThat(firstRow.announcedEbStatus).isEqualTo("certified")
            assertThat(firstRow.announcedEbTxCount).isEqualTo(2)
            assertThat(firstRow.certifiedByBlockHash).isEqualTo(secondHash)
            val secondRow = store.leiosActivity.values.single { it.blockHash.contentEquals(secondHash) }
            assertThat(secondRow.certifiedEbHash).isEqualTo(closure.ebHash)
            assertThat(secondRow.certifiedEbTxCount).isEqualTo(2)

            // Roll back to block 1 -> child row removed and block 1 reverts to pending
            coordinator.rollback(network, ChainPoint("1", firstHash.toHexString()), generation)
            assertThat(store.leiosActivity.values).hasSize(1)
            assertThat(firstRow.announcedEbStatus).isEqualTo("pending")
            assertThat(firstRow.announcedEbTxCount).isNull()
            assertThat(firstRow.certifiedByBlockHash).isNull()
        }

    @Test
    fun fastCatchupPlainDijkstraBlockMarksPredecessorAnnouncementUncertified() {
        val touched = mutableListOf<List<String>>()
        withStatefulStore(
            fastCatchupEnabled = true,
            listener = { _, hashes, _ -> touched += hashes },
        ) { store, coordinator ->
            val network = "fast-leios-net"
            store.genesisHashes[network] = ByteArray(32)
            val generation = coordinator.beginSession(network)
            // Observe tip far ahead so slots 1..2 are below fastCatchupCutoffSlot
            coordinator.observeTip(network, ChainPoint("500000", "ff".repeat(32)), generation)

            val replay = CatchupFixtures.leios(count = 1)
            val announcingRaw = replay.blocks[0]
            val announcingDecoded = LedgerBlockDecoder.decode(QueryTip.ERA_DIJKSTRA, announcingRaw)
            val announcingHash = CatchupFixtures.blockHash(announcingRaw)

            // Block 1 announces an EB -> uses full adoption path -> inserted as pending
            coordinator.adopt(network, generation, QueryTip.ERA_DIJKSTRA, announcingDecoded, ChainPoint("1", announcingHash.toHexString()))
            val announcedRow = store.leiosActivity.values.single { it.blockHash.contentEquals(announcingHash) }
            assertThat(announcedRow.announcedEbStatus).isEqualTo("pending")

            // Block 2 is a plain Dijkstra RB (no announcement, no cert) -> enters fast-catchup path!
            val plainRaw = CatchupFixtures.block(era = QueryTip.ERA_DIJKSTRA, height = 2L, previous = announcingHash)
            val plainDecoded = LedgerBlockDecoder.decode(QueryTip.ERA_DIJKSTRA, plainRaw)
            val plainHash = CatchupFixtures.blockHash(plainRaw)
            coordinator.adopt(network, generation, QueryTip.ERA_DIJKSTRA, plainDecoded, ChainPoint("2", plainHash.toHexString()))

            assertThat(announcedRow.announcedEbStatus).isEqualTo("uncertified")
            assertThat(touched.flatten()).contains(announcingHash.toHexString())
        }
    }

    @Test
    fun snapshotAggregatesFullEpochBeyond2000RowsAndSupportsPerEpochHistoricalBrowsing() =
        withStatefulStore { store, _ ->
            val network = "164:2026:net"
            val myPoolHash = "aa".repeat(28)
            val otherPoolHash = "bb".repeat(28)

            // Seed 2,600 rows in Epoch 5 (slots 50_000..52_599) + 10 rows in Epoch 4 (slots 40_000..40_009)
            for (i in 0 until 2_600) {
                val isMine = i % 10 == 0 // 260 rows for my pool, 2,340 for other pool
                val hash = ByteArray(32).apply {
                    this[0] = (i ushr 8).toByte()
                    this[1] = (i and 0xff).toByte()
                    this[31] = 5
                }
                val certified = i % 4 != 0 // 75% certified (1950 network, 195 mine), 25% uncertified
                val id = ++store.nextId
                store.leiosActivity[id] =
                    LeiosActivityRow(
                        id = id,
                        network = network,
                        blockHash = hash,
                        previousHash = null,
                        slot = BigDecimal.valueOf(50_000L + i),
                        height = BigDecimal.valueOf(5_000L + i),
                        poolId = if (isMine) myPoolHash else otherPoolHash,
                        announcedEbHash = ByteArray(32) { 0x11 },
                        announcedEbSize = 4096L,
                        announcedEbStatus = if (certified) "certified" else "uncertified",
                        certifiedEbHash = if (certified) ByteArray(32) { 0x22 } else null,
                        certifiedEbTxCount = if (certified) 10 else null,
                        certifiedEbTxBytes = if (certified) 1024L else null,
                        directTxCount = 2,
                        endorsedTxCount = if (certified) 10 else 0,
                    )
            }
            for (i in 0 until 10) {
                val hash = ByteArray(32).apply {
                    this[1] = i.toByte()
                    this[31] = 4
                }
                val id = ++store.nextId
                store.leiosActivity[id] =
                    LeiosActivityRow(
                        id = id,
                        network = network,
                        blockHash = hash,
                        previousHash = null,
                        slot = BigDecimal.valueOf(40_000L + i),
                        height = BigDecimal.valueOf(4_000L + i),
                        poolId = myPoolHash,
                        announcedEbHash = ByteArray(32) { 0x33 },
                        announcedEbSize = 2048L,
                        announcedEbStatus = "certified",
                        certifiedEbHash = ByteArray(32) { 0x44 },
                        certifiedEbTxCount = 5,
                        certifiedEbTxBytes = 512L,
                        directTxCount = 1,
                        endorsedTxCount = 5,
                    )
            }

            val service = createActivityService(network, myPoolHash)

            // Current snapshot (no requestedEpoch) aggregates ALL 2,600 rows of Epoch 5 (not capped at 2,000!)
            val current = service.snapshot(requestId = "req-current", requestedEpoch = null)
            assertThat(current.requestedEpoch).isNull()
            assertThat(current.availableEpochs).containsExactly(5L, 4L).inOrder()
            assertThat(current.summary.epoch).isEqualTo(5L)
            assertThat(current.summary.network.announcedEbs).isEqualTo(2_600)
            assertThat(current.summary.network.certifiedEbs).isEqualTo(1_950)
            assertThat(current.summary.network.uncertifiedEbs).isEqualTo(650)
            assertThat(current.summary.network.endorsedTxs).isEqualTo(19_500L)
            assertThat(current.summary.network.directTxs).isEqualTo(5_200L)
            assertThat(current.summary.myPools.announcedEbs).isEqualTo(260)
            // Among i % 10 == 0 (260 rows), exactly half (130) have i % 4 != 0 (i.e. i % 20 == 10)
            assertThat(current.summary.myPools.certifiedEbs).isEqualTo(130)
            assertThat(current.summary.myPools.uncertifiedEbs).isEqualTo(130)
            assertThat(current.recent).hasSize(200)

            // Option 9B: Historical epoch request echoes requestedEpoch=4 and scopes summary + recent cleanly
            val epoch4 = service.snapshot(requestId = "req-ep4", requestedEpoch = 4L)
            assertThat(epoch4.requestId).isEqualTo("req-ep4")
            assertThat(epoch4.requestedEpoch).isEqualTo(4L)
            assertThat(epoch4.summary.epoch).isEqualTo(4L)
            assertThat(epoch4.summary.network.announcedEbs).isEqualTo(10)
            assertThat(epoch4.summary.myPools.announcedEbs).isEqualTo(10)
            assertThat(epoch4.recent).hasSize(10)
        }

    @Test
    fun chunkedIdempotentBackfillHandlesOver500InclusionsWithPreExistingLiveRowAndSyncLock() =
        withStatefulStore { store, _ ->
            val network = "backfill-net"
            store.syncStates[network] =
                SyncRow(
                    network = network,
                    generation = 1L,
                    observedSlot = BigDecimal.valueOf(1_000),
                    observedHash = ByteArray(32),
                    completeInclusion = null,
                    status = "complete",
                    reason = null,
                )

            // Create 600 adopted complete Dijkstra inclusions (spans 2 chunks of 500 + 100)
            var prevHash: ByteArray? = null
            lateinit var lastBlockHash: ByteArray
            for (i in 1..600) {
                val hash = ByteArray(32).apply {
                    this[0] = (i ushr 8).toByte()
                    this[1] = (i and 0xff).toByte()
                }
                val incId = i.toLong()
                store.inclusions[incId] =
                    InclusionRow(
                        id = incId,
                        network = network,
                        hash = hash,
                        slot = BigDecimal.valueOf(i.toLong()),
                        height = BigDecimal.valueOf(i.toLong()),
                        previousHash = prevHash,
                        era = QueryTip.ERA_DIJKSTRA,
                        header = ByteArray(0),
                        body = ByteArray(0),
                        adopted = true,
                        complete = true,
                    )
                val ebHash = ByteArray(32).apply {
                    this[0] = (i and 0xff).toByte()
                    this[31] = 0x77
                }
                store.announcements[incId] =
                    AnnouncementRow(
                        id = incId,
                        inclusion = incId,
                        hash = ebHash,
                        size = BigDecimal.valueOf(4096),
                        raw = ByteArray(0),
                    )
                prevHash = hash
                lastBlockHash = hash
            }

            // Simulate SmartLifecycle live ingestion having already written block 600 BEFORE ApplicationReadyEvent!
            val preExistingId = ++store.nextId
            store.leiosActivity[preExistingId] =
                LeiosActivityRow(
                    id = preExistingId,
                    network = network,
                    blockHash = lastBlockHash,
                    previousHash = store.inclusions[599L]!!.hash,
                    slot = BigDecimal.valueOf(600),
                    height = BigDecimal.valueOf(600),
                    poolId = "poollive",
                    announcedEbHash = store.announcements[600L]!!.hash,
                    announcedEbSize = 4096L,
                    announcedEbStatus = "pending",
                )

            val service = createActivityService(network, "poollive")
            val firstInserted = service.backfillFromRetainedInclusions(network)

            // All 599 missing rows inserted; pre-existing row 600 was preserved without duplication!
            assertThat(firstInserted).isEqualTo(599)
            assertThat(store.leiosActivity).hasSize(600)
            // Every chunk's IN (...) list stayed <= 500 parameters
            assertThat(store.maxInBindCount.get()).isAtMost(500)
            // SyncStatesTable row was locked with FOR UPDATE during backfill
            assertThat(store.statements.any { it.contains("sync_states", ignoreCase = true) && it.contains("FOR UPDATE", ignoreCase = true) }).isTrue()
            // Predecessors 1..599 were resolved to uncertified by their plain successors, while tip 600 remains pending
            val row1 = store.leiosActivity.values.single { it.slot.longValueExact() == 1L }
            val row600 = store.leiosActivity.values.single { it.slot.longValueExact() == 600L }
            assertThat(row1.announcedEbStatus).isEqualTo("uncertified")
            assertThat(row600.announcedEbStatus).isEqualTo("pending")

            // Idempotent re-run inserts 0 rows
            assertThat(service.backfillFromRetainedInclusions(network)).isEqualTo(0)
        }

    @Test
    fun onActivityChangedThrottlesWithoutDbWorkDuringSyncAndDispatchesOffThreadWhenCaughtUp() =
        withStatefulStore { store, _ ->
            val network = "164:2026:net"
            val blockHash = "11".repeat(32)
            val id = ++store.nextId
            store.leiosActivity[id] =
                LeiosActivityRow(
                    id = id,
                    network = network,
                    blockHash = ByteArray(32) { 0x11 },
                    previousHash = null,
                    slot = BigDecimal.valueOf(50_005),
                    height = BigDecimal.valueOf(100),
                    poolId = "aa".repeat(28),
                    announcedEbHash = ByteArray(32) { 0x22 },
                    announcedEbSize = 4096L,
                    announcedEbStatus = "certified",
                )

            val ws = mockk<SimpMessagingTemplate>(relaxed = true)
            val blockRepo = mockk<BlockRepository>()
            every { blockRepo.findByHashIn(any()) } returns
                listOf(
                    Block(
                        id = 1L,
                        at = "2026-11-20T00:00:00Z",
                        pool = "TICKR",
                        host = "bp-1",
                        slot = 50_005L,
                        epoch = 5L,
                        slotInEpoch = 5L,
                        hash = blockHash,
                        status = "forged",
                    ),
                )

            val dispatchedTasks = mutableListOf<() -> Unit>()
            var nowNs = 10_000_000_000L
            val service = createActivityService(network, "aa".repeat(28), ws = ws, blockRepo = blockRepo)
            service.clock = { nowNs }
            service.broadcastDispatcher = { task -> dispatchedTasks += task }

            // First call enqueues 1 off-thread broadcast (zero synchronous DB work on caller thread!)
            service.onActivityChanged(network, listOf(blockHash), caughtUp = false)
            assertThat(dispatchedTasks).hasSize(1)
            verify(exactly = 0) { ws.convertAndSend(any<String>(), any<Any>()) }

            // Run the background task
            dispatchedTasks.removeFirst().invoke()
            verify(exactly = 2) { ws.convertAndSend("/topic/messages", any<SocketResponse.Success<*>>()) } // 1 block + 1 leios_activity

            // Subsequent !caughtUp calls within 2s throttle window do NOT enqueue or touch DB/WS
            nowNs += 500_000_000L
            service.onActivityChanged(network, listOf("22".repeat(32)), caughtUp = false)
            assertThat(dispatchedTasks).isEmpty()

            // Caught-up call bypasses throttle and dispatches immediately off-thread
            service.onActivityChanged(network, listOf(blockHash), caughtUp = true)
            assertThat(dispatchedTasks).hasSize(1)
            dispatchedTasks.removeFirst().invoke()
            verify(exactly = 4) { ws.convertAndSend("/topic/messages", any<SocketResponse.Success<*>>()) }
        }

    @Test
    fun startupBackfillRetriesLazilyAfterCooldownWhenInitialStartupHadNoDefaultNode() =
        withStatefulStore { store, _ ->
            val network = "retry-net"
            val hash = ByteArray(32) { 0x42 }
            store.inclusions[1L] =
                InclusionRow(
                    id = 1L,
                    network = network,
                    hash = hash,
                    slot = BigDecimal.ONE,
                    height = BigDecimal.ONE,
                    previousHash = null,
                    era = QueryTip.ERA_DIJKSTRA,
                    header = ByteArray(0),
                    body = ByteArray(0),
                    adopted = true,
                    complete = true,
                )
            store.announcements[1L] =
                AnnouncementRow(
                    id = 1L,
                    inclusion = 1L,
                    hash = ByteArray(32) { 0x99.toByte() },
                    size = BigDecimal.valueOf(2048),
                    raw = ByteArray(0),
                )

            val defaultNode =
                Node(
                    id = 1L,
                    hostId = 1L,
                    color = "#10b981",
                    type = "core",
                    processorThreads = 2,
                    name = "TICKR",
                    listen = "0.0.0.0",
                    port = 3001,
                    promPort = 12798,
                    genesisByronFileId = 1L,
                    genesisShelleyFileId = 2L,
                    genesisAlonzoFileId = 3L,
                    genesisConwayFileId = 4L,
                    configFileId = 5L,
                    isDefault = true,
                    poolId = "aa".repeat(28),
                )
            var currentDefault: Node? = null
            val nodeRepo = mockk<NodeRepository>()
            every { nodeRepo.findDefault() } answers { currentDefault }
            every { nodeRepo.findAll() } answers { listOfNotNull(currentDefault) }
            val cardanoRepo = mockk<CardanoRepository>()
            every { cardanoRepo.networkKey(any()) } returns network
            every { cardanoRepo.evidence(any()) } returns
                CardanoRepository.EraEvidence(
                    networkKey = network,
                    era = "dijkstra",
                    freshness = "current",
                    generation = 1L,
                    source = "host:1/node:1",
                )

            val service =
                LeiosActivityService(
                    nodeRepository = nodeRepo,
                    fileRepository = mockk(relaxed = true),
                    blockRepository = mockk(relaxed = true),
                    chainRepository = mockk(relaxed = true),
                    cardanoRepository = cardanoRepo,
                    blockUtils = mockk(relaxed = true),
                    jsonMapper = jsonMapper,
                    webSocketTemplate = mockk(relaxed = true),
                )
            val dispatched = mutableListOf<() -> Unit>()
            var nowNs = 1_000_000_000L
            service.clock = { nowNs }
            service.broadcastDispatcher = { task -> dispatched += task }

            // Initial ApplicationReadyEvent runs while no default node exists yet
            service.backfillOnStartup()
            assertThat(store.leiosActivity).isEmpty()

            // Default node is now configured; within 60s cooldown, snapshot does not re-dispatch yet
            currentDefault = defaultNode
            nowNs += 10_000_000_000L
            service.snapshot()
            assertThat(dispatched).isEmpty()

            // After 60s cooldown, snapshot lazily schedules async retry and backfills the missing row
            nowNs += 60_000_000_000L
            service.snapshot()
            assertThat(dispatched).hasSize(1)
            dispatched.removeFirst().invoke()
            assertThat(store.leiosActivity).hasSize(1)

            // Once completed, further snapshot calls do not schedule additional backfills
            nowNs += 120_000_000_000L
            service.snapshot()
            assertThat(dispatched).isEmpty()
        }

    @Test
    fun snapshotJoinsPerEbVotesAggregatesLargeEpochsPreservesVotesOnRollbackAndComputesReadiness() =
        withStatefulStore { store, _ ->
            val network = "2:2022:preview"
            val myPoolHash = "aa".repeat(28)
            val otherPoolHash = "bb".repeat(28)
            val eb1 = ByteArray(32) { 0x11 }
            val eb2 = ByteArray(32) { 0x22 }
            val rb1 = ByteArray(32) { 0x01 }
            val rb2 = ByteArray(32) { 0x02 }
            val rb3 = ByteArray(32) { 0x03 }

            // Epoch 1529 slots: 15_290_000..15_299_999 (epochLength = 10_000)
            store.leiosActivity[1L] =
                LeiosActivityRow(
                    id = 1L,
                    network = network,
                    blockHash = rb1,
                    previousHash = null,
                    slot = BigDecimal.valueOf(15_290_100L),
                    height = BigDecimal.valueOf(100L),
                    poolId = otherPoolHash,
                    announcedEbHash = eb1,
                    announcedEbSize = 4096L,
                    announcedEbStatus = "certified",
                    announcedEbTxCount = 200,
                    announcedEbTxBytes = 100_000L,
                )
            // CertRB-only row (announcedEbHash == null) must have myVotes == null
            store.leiosActivity[2L] =
                LeiosActivityRow(
                    id = 2L,
                    network = network,
                    blockHash = rb2,
                    previousHash = rb1,
                    slot = BigDecimal.valueOf(15_290_120L),
                    height = BigDecimal.valueOf(101L),
                    poolId = otherPoolHash,
                    announcedEbHash = null,
                    announcedEbSize = null,
                    announcedEbStatus = null,
                    certifiedEbHash = eb1,
                    certifiedEbTxCount = 200,
                    certifiedEbTxBytes = 100_000L,
                )
            // Second announced EB with a NotVoted skip
            store.leiosActivity[3L] =
                LeiosActivityRow(
                    id = 3L,
                    network = network,
                    blockHash = rb3,
                    previousHash = rb2,
                    slot = BigDecimal.valueOf(15_290_200L),
                    height = BigDecimal.valueOf(102L),
                    poolId = otherPoolHash,
                    announcedEbHash = eb2,
                    announcedEbSize = 2048L,
                    announcedEbStatus = "uncertified",
                )

            // Multi-seat bulk votes on eb1 (seats 32 and 66) + NotVoted on eb2 + >2,000 extra epoch votes for scale math
            store.leiosVoteActivity[1L] =
                LeiosVoteRow(1L, network, 1L, "prevp", BigDecimal.valueOf(15_290_100L), eb1, "voted", 32L, null, Timestamp.from(Instant.parse("2027-01-01T22:34:21Z")))
            store.leiosVoteActivity[2L] =
                LeiosVoteRow(2L, network, 1L, "prevp", BigDecimal.valueOf(15_290_100L), eb1, "voted", 66L, null, Timestamp.from(Instant.parse("2027-01-01T22:34:21.250Z")))
            store.leiosVoteActivity[3L] =
                LeiosVoteRow(3L, network, 1L, "prevp", BigDecimal.valueOf(15_290_200L), eb2, "not_voted", -1L, "AnnouncedLate", Timestamp.from(Instant.parse("2027-01-01T22:35:00Z")))
            for (i in 0 until 2_100) {
                val hash = ByteArray(32) { idx -> if (idx < 4) ((i + 500) shr (idx * 8)).toByte() else 0x77 }
                val id = 100L + i
                store.leiosVoteActivity[id] =
                    LeiosVoteRow(
                        id = id,
                        network = network,
                        nodeId = 1L,
                        nodeName = "prevp",
                        slot = BigDecimal.valueOf(15_290_300L + (i % 5_000)),
                        ebHash = hash,
                        outcome = "voted",
                        seat = 32L,
                        reason = null,
                        observedAt = Timestamp.from(Instant.parse("2027-01-01T22:36:00Z").plusSeconds(i.toLong())),
                    )
            }

            // Build service with 2 pools (core prevp + bulk child prevp1), tracing configured, committee selected = true, child pending restart
            val coreNode =
                Node(
                    id = 1L,
                    hostId = 1L,
                    color = "#10b981",
                    type = "core",
                    processorThreads = 2,
                    name = "prevp",
                    listen = "0.0.0.0",
                    port = 3001,
                    promPort = 12798,
                    genesisByronFileId = 1L,
                    genesisShelleyFileId = 2L,
                    genesisAlonzoFileId = 3L,
                    genesisConwayFileId = 4L,
                    configFileId = 5L,
                    isDefault = true,
                    poolId = myPoolHash,
                )
            val childPoolHash = "cc".repeat(28)
            val childNode = coreNode.copy(id = 2L, parentId = 1L, type = "pool", name = "prevp1", isDefault = false, poolId = childPoolHash)
            val nodeRepo = mockk<NodeRepository>()
            val fileRepo = mockk<FileRepository>()
            val chainRepo = mockk<ChainRepository>(relaxed = true)
            val cardanoRepo = mockk<CardanoRepository>()
            val blockUtils = mockk<BlockUtils>()
            val leiosKeyRepo = mockk<LeiosKeyRepository>()
            val keyInstallRepo = mockk<KeyInstallationRepository>()
            val obsRepo = mockk<PoolKeyObservationRepository>()
            val pendingRestart = ConcurrentHashMap.newKeySet<Long>().apply { add(2L) } // child pool ID only!

            val blsKey1 = ByteArray(192) { 0x1a }
            val blsKey2 = ByteArray(192) { 0x2b }
            every { nodeRepo.findDefault() } returns coreNode
            every { nodeRepo.findAll() } returns listOf(coreNode, childNode)
            every { cardanoRepo.networkKey(any()) } returns network
            every { cardanoRepo.evidence(any()) } returns CardanoRepository.EraEvidence(networkKey = network, era = "dijkstra", freshness = "current", source = "host:1/node:1", generation = 1L)
            every { fileRepo.findById(1L) } returns Optional.of(File(1L, "byron.json", """{"startTime":1700000000,"protocolConsts":{"k":100},"blockVersionData":{"slotDuration":20000}}"""))
            every { fileRepo.findById(2L) } returns Optional.of(File(2L, "shelley.json", """{"activeSlotsCoeff":0.05,"epochLength":10000,"slotLength":1,"slotsPerKESPeriod":129600,"maxKESEvolutions":62,"systemStart":"2023-11-14T22:13:20Z","networkMagic":2,"networkId":"Testnet"}"""))
            every { fileRepo.findById(5L) } returns
                Optional.of(
                    File(
                        5L,
                        "config.json",
                        """{"Configuration":{"HermodTracing":{"TraceOptions":{"Leios.Voting.Voted":{"severity":"Info"},"Forge.Loop.ForgedEndorserBlock":{"severity":"Info"}}}}}""",
                    ),
                )
            every { blockUtils.getShelleyTransitionEpoch(any(), any()) } returns 0L
            every { blockUtils.getEpoch(any(), any()) } returns 1530L // quiet current epoch!
            every { blockUtils.getEpochAndSlot(any(), any(), any()) } answers {
                val slot = thirdArg<Long>()
                (slot / 10_000L) to (slot % 10_000L)
            }
            every { blockUtils.slotToTimestamp(any(), any(), any()) } returns "2027-01-01T22:34:21Z"
            every { leiosKeyRepo.findAll() } returns
                listOf(
                    LeiosVotingKey(id = 10L, networkKey = network, poolId = myPoolHash, publicKey = blsKey1, proof = ByteArray(96), preparedAt = Instant.now(), validationProvenance = "cli"),
                    LeiosVotingKey(id = 20L, networkKey = network, poolId = childPoolHash, publicKey = blsKey2, proof = ByteArray(96), preparedAt = Instant.now(), validationProvenance = "cli"),
                )
            every { keyInstallRepo.findAll() } returns
                listOf(
                    KeyInstallation(id = 100L, keyId = 10L, nodeId = 1L, hostId = 1L, configurationFingerprint = "f1", state = "installed", observedAt = Instant.now()),
                    KeyInstallation(id = 200L, keyId = 20L, nodeId = 2L, hostId = 1L, configurationFingerprint = "f2", state = "installed", observedAt = Instant.now()),
                )
            every { obsRepo.findAll() } returns
                listOf(
                    PoolKeyObservation(id = 1L, networkKey = network, poolId = myPoolHash, observedAt = Instant.now(), currentPublicKey = blsKey1, selected = true),
                    PoolKeyObservation(id = 2L, networkKey = network, poolId = childPoolHash, observedAt = Instant.now(), currentPublicKey = blsKey2, selected = true),
                )

            val service =
                LeiosActivityService(
                    nodeRepository = nodeRepo,
                    fileRepository = fileRepo,
                    blockRepository = mockk(relaxed = true),
                    chainRepository = chainRepo,
                    cardanoRepository = cardanoRepo,
                    blockUtils = blockUtils,
                    jsonMapper = jsonMapper,
                    webSocketTemplate = mockk(relaxed = true),
                    leiosKeyRepository = leiosKeyRepo,
                    keyInstallationRepository = keyInstallRepo,
                    poolKeyObservationRepository = obsRepo,
                    leiosPendingRestartNodeIds = pendingRestart,
                )

            val snap = service.snapshot()
            // Quiet current epoch 1530 vs latest activity epoch 1529
            assertThat(snap.currentEpoch).isEqualTo(1530L)
            assertThat(snap.summary.epoch).isEqualTo(1529L)
            assertThat(snap.availableEpochs).containsExactly(1530L, 1529L).inOrder()

            // Epoch 1529 vote summary aggregates all 2,102 voted + 1 not_voted rows
            assertThat(snap.summary.myVotes.votesCast).isEqualTo(2_102)
            assertThat(snap.summary.myVotes.distinctEbsVoted).isEqualTo(2_101)
            assertThat(snap.summary.myVotes.votesSkipped).isEqualTo(1)
            assertThat(snap.summary.myVotes.skipReasons).containsExactly("AnnouncedLate", 1)
            assertThat(store.maxInBindCount.get()).isAtMost(500)

            // Per-EB vote join: rb1 has 2 seats, rb2 (CertRB-only) has null, rb3 has NotVoted skip
            val entry1 = snap.recent.single { it.blockHash == rb1.toHexString() }
            assertThat(entry1.myVotes?.votesCast).isEqualTo(2)
            assertThat(entry1.myVotes?.seats).containsExactly(32L, 66L).inOrder()
            assertThat(entry1.myVotes?.nodeNames).containsExactly("prevp")

            val entry2 = snap.recent.single { it.blockHash == rb2.toHexString() }
            assertThat(entry2.myVotes).isNull()

            val entry3 = snap.recent.single { it.blockHash == rb3.toHexString() }
            assertThat(entry3.myVotes?.votesCast).isEqualTo(0)
            assertThat(entry3.myVotes?.votesSkipped).isEqualTo(1)
            assertThat(entry3.myVotes?.skipReasons).containsExactly("AnnouncedLate")

            // Pool readiness: child pool 2 is pending restart so 1/2 pools BLS active + 1 pending restart producer;
            // clearing pendingRestart promotes readiness to 2/2 pools BLS active + 0 pending restart
            val readiness = requireNotNull(snap.readiness)
            assertThat(readiness.totalPools).isEqualTo(2)
            assertThat(readiness.blsActivePools).isEqualTo(1)
            assertThat(readiness.committeeCheckedPools).isEqualTo(2)
            assertThat(readiness.committeeSelectedPools).isEqualTo(2)
            assertThat(readiness.totalProducers).isEqualTo(1)
            assertThat(readiness.tracingConfiguredProducers).isEqualTo(1)
            assertThat(readiness.pendingRestartProducers).isEqualTo(1)

            pendingRestart.clear()
            val afterRestartReadiness = requireNotNull(service.snapshot().readiness)
            assertThat(afterRestartReadiness.blsActivePools).isEqualTo(2)
            assertThat(afterRestartReadiness.pendingRestartProducers).isEqualTo(0)

            // Pre-Shelley invalid epoch returns empty LeiosVoteSummary instead of all-time votes
            every { blockUtils.getShelleyTransitionEpoch(any(), any()) } returns 10L
            val preShelley = service.snapshot(requestedEpoch = 2L)
            assertThat(preShelley.summary.myVotes.votesCast).isEqualTo(0)
            assertThat(preShelley.summary.myVotes.votesSkipped).isEqualTo(0)

            // Simulate rollback removing rb3 from leios_block_activity -> leios_vote_activity retains the local vote row
            store.leiosActivity.remove(3L)
            every { blockUtils.getShelleyTransitionEpoch(any(), any()) } returns 0L
            val afterRollback = service.snapshot()
            assertThat(afterRollback.recent.none { it.blockHash == rb3.toHexString() }).isTrue()
            assertThat(afterRollback.summary.myVotes.votesSkipped).isEqualTo(1)

            // Verify LedgerPruningService.pruneLeiosVoteActivity deletes only rows older than cutoff in batches
            val pruningService =
                LedgerPruningService(
                    dataSource = store.dataSource(),
                    nodeRepository = nodeRepo,
                    fileRepository = fileRepo,
                    cardanoRepository = cardanoRepo,
                    jsonMapper = jsonMapper,
                    leiosVoteRetentionEpochs = 64L,
                )
            val batchCallbacks = AtomicInteger(0)
            val pruned =
                pruningService.pruneLeiosVoteActivity(
                    network = network,
                    beforeSlot = BigDecimal.valueOf(15_290_250L),
                    batchSize = 2,
                    onBatchCompleted = { batchCallbacks.incrementAndGet() },
                )
            assertThat(pruned).isEqualTo(3L) // rows at slots 15_290_100 (x2) and 15_290_200 (x1)
            assertThat(batchCallbacks.get()).isEqualTo(2) // 2 batches: 2 rows + 1 row
            assertThat(store.leiosVoteActivity.size).isEqualTo(2_100)
        }

    @Test
    fun onVotesRecordedCoalescesBurstsFlushesTrailingVotesAndPreemptsStaleTimersOnCaughtUpBlock() =
        withStatefulStore { _, _ ->
            val network = "2:2022:preview"
            val ws = mockk<SimpMessagingTemplate>(relaxed = true)
            val service = createActivityService(network, "aa".repeat(28), ws = ws)
            var nowNs = 10_000_000_000L
            service.clock = { nowNs }

            val immediateQueue = mutableListOf<() -> Unit>()
            val delayedQueue = mutableListOf<Pair<Long, () -> Unit>>()
            service.broadcastDispatcher = { task -> immediateQueue += task }
            service.delayedBroadcastDispatcher = { delayMs, task -> delayedQueue += delayMs to task }

            // 1. Announcing RB arrives caught up -> broadcasts immediately at t=10s
            service.onActivityChanged(network, listOf("11".repeat(32)), caughtUp = true)
            assertThat(immediateQueue).hasSize(1)
            immediateQueue.removeAt(0).invoke()
            verify(exactly = 1) { ws.convertAndSend("/topic/messages", any<SocketResponse.Success<*>>()) }

            // 2. Two bulk seats vote at t=10.5s (within 2s throttle window) -> coalesced into ONE delayed timer (~1500ms)
            nowNs += 500_000_000L
            service.onVotesRecorded(network)
            service.onVotesRecorded(network)
            assertThat(immediateQueue).isEmpty()
            assertThat(delayedQueue).hasSize(1)
            assertThat(delayedQueue.single().first).isEqualTo(1_500L)

            // 3. Delayed timer fires at t=12s -> trailing vote refresh is delivered (never dropped!)
            nowNs += 1_500_000_000L
            delayedQueue.removeAt(0).second.invoke()
            verify(exactly = 2) { ws.convertAndSend("/topic/messages", any<SocketResponse.Success<*>>()) }

            // 4. Vote arrives at t=12.5s (schedules Timer A), then caught-up CertRB arrives at t=12.7s -> preempts immediately!
            nowNs += 500_000_000L
            service.onVotesRecorded(network)
            assertThat(delayedQueue).hasSize(1)
            val staleTimerA = delayedQueue.removeAt(0).second

            nowNs += 200_000_000L
            service.onActivityChanged(network, listOf("22".repeat(32)), caughtUp = true)
            assertThat(immediateQueue).hasSize(1)
            immediateQueue.removeAt(0).invoke()
            verify(exactly = 3) { ws.convertAndSend("/topic/messages", any<SocketResponse.Success<*>>()) }

            // 5. Even if another throttled hash arrives before stale Timer A fires, Timer A's generation is stale -> ignored!
            service.onActivityChanged(network, listOf("33".repeat(32)), caughtUp = false)
            staleTimerA.invoke()
            verify(exactly = 3) { ws.convertAndSend("/topic/messages", any<SocketResponse.Success<*>>()) }

            // 6. Synchronous dispatcher failure unlocks state.scheduled so future events are not wedged
            service.broadcastDispatcher = { throw IllegalStateException("dispatcher failed") }
            nowNs += 3_000_000_000L
            org.junit.jupiter.api.assertThrows<IllegalStateException> {
                service.onVotesRecorded(network)
            }
            service.broadcastDispatcher = { task -> immediateQueue += task }
            service.onVotesRecorded(network)
            assertThat(immediateQueue).hasSize(1)
            immediateQueue.removeAt(0).invoke()
            verify(exactly = 4) { ws.convertAndSend("/topic/messages", any<SocketResponse.Success<*>>()) }
        }

    private fun createActivityService(
        networkKey: String,
        myPoolHash: String,
        ws: SimpMessagingTemplate = mockk(relaxed = true),
        blockRepo: BlockRepository = mockk(relaxed = true),
    ): LeiosActivityService {
        val defaultNode =
            Node(
                id = 1L,
                hostId = 1L,
                color = "#10b981",
                type = "core",
                processorThreads = 2,
                name = "TICKR",
                listen = "0.0.0.0",
                port = 3001,
                promPort = 12798,
                genesisByronFileId = 1L,
                genesisShelleyFileId = 2L,
                genesisAlonzoFileId = 3L,
                genesisConwayFileId = 4L,
                configFileId = 5L,
                isDefault = true,
                poolId = myPoolHash,
            )
        val nodeRepo = mockk<NodeRepository>()
        val fileRepo = mockk<FileRepository>()
        val chainRepo = mockk<ChainRepository>(relaxed = true)
        val cardanoRepo = mockk<CardanoRepository>()
        val blockUtils = mockk<BlockUtils>()

        every { nodeRepo.findDefault() } returns defaultNode
        every { nodeRepo.findAll() } returns listOf(defaultNode)
        every { cardanoRepo.networkKey(defaultNode) } returns networkKey
        every { cardanoRepo.evidence(defaultNode) } returns
            CardanoRepository.EraEvidence(
                networkKey = networkKey,
                era = "dijkstra",
                freshness = "current",
                generation = 1L,
                source = "host:1/node:1",
            )
        every { fileRepo.findById(1L) } returns
            Optional.of(
                File(
                    id = 1L,
                    name = "byron.json",
                    content = """{"startTime":1700000000,"protocolConsts":{"k":100},"blockVersionData":{"slotDuration":20000}}""",
                ),
            )
        every { fileRepo.findById(2L) } returns
            Optional.of(
                File(
                    id = 2L,
                    name = "shelley.json",
                    content = """{"activeSlotsCoeff":0.05,"epochLength":10000,"slotLength":1,"slotsPerKESPeriod":129600,"maxKESEvolutions":62,"systemStart":"2023-11-14T22:13:20Z","networkMagic":164,"networkId":"Testnet"}""",
                ),
            )
        every { blockUtils.getShelleyTransitionEpoch(any(), any()) } returns 0L
        every { blockUtils.getEpochAndSlot(any(), any(), any()) } answers {
            val slot = thirdArg<Long>()
            (slot / 10_000L) to (slot % 10_000L)
        }
        every { blockUtils.slotToTimestamp(any(), any(), any()) } returns "2026-11-20T00:00:00Z"

        return LeiosActivityService(
            nodeRepository = nodeRepo,
            fileRepository = fileRepo,
            blockRepository = blockRepo,
            chainRepository = chainRepo,
            cardanoRepository = cardanoRepo,
            blockUtils = blockUtils,
            jsonMapper = jsonMapper,
            webSocketTemplate = ws,
        )
    }
}
