package com.swiftmako.jormanager.repositories

import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.DecodedInput
import com.swiftmako.jormanager.model.DecodedOutput
import com.swiftmako.jormanager.model.NativeAsset
import com.swiftmako.jormanager.model.Utxo
import com.swiftmako.jormanager.services.PruneCancellation
import com.swiftmako.jormanager.tables.*
import com.swiftmako.jormanager.utils.Bech32
import com.swiftmako.jormanager.utils.rawBytes
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.math.BigDecimal
import java.math.BigInteger
import java.security.MessageDigest
import java.sql.Connection
import technology.westberg.kotlinx.cbor.model.CborDataItem

/** Maintained projections only. The coordinator owns every adoption/rollback transaction. */
object LedgerRepository {
    const val DEFAULT_PRUNE_BATCH_SIZE = 1_000
    const val DEFAULT_ARCHIVAL_PRUNE_BATCH_SIZE = 50
    const val DEFAULT_MIN_RETAINED_INCLUSIONS = 64
    private const val MAX_IN_LIST_PARAMS = 10_000

    data class PruningStats(
        val spentUtxosDeleted: Long,
        val orphanedAddressesDeleted: Long,
    )

    private val nextAssetLinkId = org.jetbrains.exposed.v1.core
        .Sequence("hibernate_sequence")
        .nextLongVal()

    class ProjectionContext(
        val network: String,
        val inclusion: Long,
        val height: BigDecimal,
        val slot: BigDecimal,
        val isNewInclusion: Boolean,
    ) {
        var nextSequence: Int = 0
        val addressIds = HashMap<String, Long>()
        val assetIds = HashMap<Pair<String, String>, Long>()

        internal class PendingInput(
            val member: Long,
            val input: DecodedInput,
            val role: String,
            val position: Int,
            val effective: Boolean,
            val resolved: Long?
        )

        internal class PendingData(
            val member: Long,
            val family: String,
            val position: Int,
            val raw: CborDataItem,
            val typed: String,
            val effective: Boolean
        )

        internal val pendingInputs = ArrayList<PendingInput>()
        internal val pendingData = ArrayList<PendingData>()
    }

    class PrunedRollbackHistoryException(
        message: String,
    ) : IllegalStateException(message)

    fun queryUtxos(
        network: String,
        addresses: Set<String>
    ): Map<String, List<Utxo>> {
        if (addresses.isEmpty()) return emptyMap()
        return transaction {
            val utxoRows =
                addresses.chunked(MAX_IN_LIST_PARAMS).flatMap { chunk ->
                    val hashes = chunk.map(::addressHash)
                    (LedgerUtxosTable innerJoin LedgerTable)
                        .select(
                            LedgerUtxosTable.id,
                            LedgerTable.address,
                            LedgerUtxosTable.txId,
                            LedgerUtxosTable.txIx,
                            LedgerUtxosTable.lovelace,
                        ).where {
                            (LedgerUtxosTable.networkKey eq network) and (LedgerTable.addressHash inList hashes) and
                                (LedgerTable.address inList chunk) and LedgerUtxosTable.spendingInclusionId.isNull()
                        }.toList()
                }
            if (utxoRows.isEmpty()) return@transaction emptyMap()
            val utxoIds = utxoRows.map { it[LedgerUtxosTable.id].value }
            val assetsByUtxoId = HashMap<Long, MutableList<NativeAsset>>(utxoIds.size)
            utxoIds.chunked(MAX_IN_LIST_PARAMS).forEach { chunk ->
                (LedgerUtxoAssetsTable innerJoin LedgerAssetsTable)
                    .select(
                        LedgerUtxoAssetsTable.ledgerUtxoId,
                        LedgerAssetsTable.name,
                        LedgerAssetsTable.policy,
                        LedgerUtxoAssetsTable.amount,
                    ).where {
                        LedgerUtxoAssetsTable.ledgerUtxoId inList chunk
                    }.orderBy(LedgerUtxoAssetsTable.id to SortOrder.ASC)
                    .forEach { asset ->
                        assetsByUtxoId
                            .getOrPut(asset[LedgerUtxoAssetsTable.ledgerUtxoId]) { ArrayList() }
                            .add(
                                NativeAsset(
                                    asset[LedgerAssetsTable.name],
                                    asset[LedgerAssetsTable.policy],
                                    BigInteger(asset[LedgerUtxoAssetsTable.amount]),
                                ),
                            )
                    }
            }
            utxoRows.groupBy(
                keySelector = { it[LedgerTable.address] },
                valueTransform = { row ->
                    val utxoId = row[LedgerUtxosTable.id].value
                    Utxo(
                        row[LedgerUtxosTable.txId],
                        row[LedgerUtxosTable.txIx].toLong(),
                        BigInteger(row[LedgerUtxosTable.lovelace]),
                        assetsByUtxoId[utxoId] ?: emptyList(),
                    )
                },
            )
        }
    }

    fun seedGenesis(
        network: String,
        outputs: List<com.swiftmako.jormanager.nodeclient.protocols.blockfetch.DecodedGenesisOutput>
    ) {
        outputs.forEach { output ->
            val ledgerId = addressId(output.address)
            LedgerUtxosTable.insert {
                it[LedgerUtxosTable.ledgerId] = ledgerId
                it[networkKey] = network
                it[txId] = output.txId.toHexString()
                it[txIx] = 0
                it[lovelace] = output.coin.toString()
                it[blockCreated] = java.math.BigDecimal.ZERO
                it[slotCreated] = java.math.BigDecimal.ZERO
                it[blockSpent] = null
                it[slotSpent] = null
                it[spendingInclusionId] = null
                it[outputOccurrenceId] = null
            }
        }
    }

    fun currentOutput(
        network: String,
        txId: ByteArray,
        index: Int
    ): ResultRow? =
        LedgerUtxosTable
            .select(LedgerUtxosTable.id, LedgerUtxosTable.outputOccurrenceId, LedgerUtxosTable.lovelace)
            .where {
                (LedgerUtxosTable.networkKey eq network) and (LedgerUtxosTable.txId eq txId.toHexString()) and
                    (LedgerUtxosTable.txIx eq index) and LedgerUtxosTable.spendingInclusionId.isNull()
            }.singleOrNull()

    fun createOutput(
        context: ProjectionContext,
        member: Long,
        txId: ByteArray,
        index: Int,
        output: DecodedOutput,
        collateral: Boolean,
        effective: Boolean
    ): Long {
        val existing = if (context.isNewInclusion) {
            null
        } else {
            OutputOccurrencesTable
                .select(OutputOccurrencesTable.id)
                .where {
                    (OutputOccurrencesTable.member eq member) and (OutputOccurrencesTable.index eq index)
                }.singleOrNull()
        }
        val outputId = existing?.get(OutputOccurrencesTable.id)?.value ?: OutputOccurrencesTable
            .insertReturning(returning = listOf(OutputOccurrencesTable.id)) {
                it[OutputOccurrencesTable.member] = member
                it[OutputOccurrencesTable.index] = index
                it[raw] = output.raw.rawBytes()
                it[address] = output.address
                it[coin] = output.coin.toBigDecimal()
                it[datum] = output.datum?.rawBytes()
                it[referenceScript] = output.referenceScript?.rawBytes()
                it[collateralReturn] = collateral
                it[OutputOccurrencesTable.effective] = effective
            }.single()[OutputOccurrencesTable.id]
            .value
        if (existing == null) {
            output.assets.chunked(256).forEach { assets ->
                OutputAssetsTable.batchInsert(assets, useMultiRowValues = true, shouldReturnGeneratedValues = false) { asset ->
                    this[OutputAssetsTable.output] = outputId
                    this[OutputAssetsTable.policy] = asset.policy
                    this[OutputAssetsTable.name] = asset.name
                    this[OutputAssetsTable.quantity] = asset.quantity.toBigDecimal()
                }
            }
        }
        if (!effective) return outputId
        check(currentOutput(context.network, txId, index) == null) { "Duplicate adopted output reference" }
        val address = addressText(output.address)
        val ledgerId = context.addressIds.getOrPut(address) { addressId(output.address, address) }
        val projectionId = LedgerUtxosTable
            .insertReturning(returning = listOf(LedgerUtxosTable.id)) {
                it[LedgerUtxosTable.ledgerId] = ledgerId
                it[networkKey] = context.network
                it[outputOccurrenceId] = outputId
                it[LedgerUtxosTable.txId] = txId.toHexString()
                it[txIx] = index
                it[lovelace] = output.coin.toString()
                it[blockCreated] = context.height
                it[slotCreated] = context.slot
                it[blockSpent] = null
                it[slotSpent] = null
                it[spendingInclusionId] = null
            }.single()[LedgerUtxosTable.id]
            .value
        val assets = output.assets.map { asset ->
            val policy = asset.policy.toHexString()
            val name = asset.name.toHexString()
            val assetId = context.assetIds.getOrPut(policy to name) {
                LedgerAssetsTable
                    .select(LedgerAssetsTable.id)
                    .where { (LedgerAssetsTable.policy eq policy) and (LedgerAssetsTable.name eq name) }
                    .firstOrNull()
                    ?.get(LedgerAssetsTable.id)
                    ?.value ?: run {
                    LedgerAssetsTable.insertIgnore {
                        it[LedgerAssetsTable.policy] = policy
                        it[LedgerAssetsTable.name] = name
                        it[image] = ""
                        it[description] = null
                    }
                    LedgerAssetsTable
                        .select(LedgerAssetsTable.id)
                        .where { (LedgerAssetsTable.policy eq policy) and (LedgerAssetsTable.name eq name) }
                        .single()[LedgerAssetsTable.id]
                        .value
                }
            }
            assetId to asset.quantity.toString()
        }
        assets.chunked(256).forEach { chunk ->
            LedgerUtxoAssetsTable.batchInsert(chunk, useMultiRowValues = true, shouldReturnGeneratedValues = false) { (assetId, amount) ->
                this[LedgerUtxoAssetsTable.id] = nextAssetLinkId
                this[LedgerUtxoAssetsTable.ledgerUtxoId] = projectionId
                this[LedgerUtxoAssetsTable.ledgerAssetId] = assetId
                this[LedgerUtxoAssetsTable.amount] = amount
            }
        }
        return outputId
    }

    private fun addressId(
        bytes: ByteArray,
        address: String = addressText(bytes)
    ): Long {
        val hash = addressHash(address)
        selectAddressId(address, hash)?.let { return it }
        LedgerTable.insertIgnore {
            it[LedgerTable.address] = address
            it[stakeAddress] = if (bytes.size == 57 && (bytes[0].toInt() and 0xf0) < 0x40) {
                val stake = byteArrayOf(((bytes[0].toInt() and 15) or if ((bytes[0].toInt() and 0x20) == 0) 0xe0 else 0xf0).toByte()) + bytes.copyOfRange(29, 57)
                Bech32.encode(if ((stake[0].toInt() and 15) == 1) "stake" else "stake_test", stake)
            } else {
                null
            }
        }
        return requireNotNull(selectAddressId(address, hash)) { "Failed to resolve ledger id for address $address" }
    }

    private fun selectAddressId(
        address: String,
        hash: ByteArray = addressHash(address),
    ): Long? {
        val baseQuery = LedgerTable
            .select(LedgerTable.id)
            .where { (LedgerTable.addressHash eq hash) and (LedgerTable.address eq address) }
        val vendor = TransactionManager.current().db.vendor
        val lockedQuery = if (vendor.equals("postgresql", ignoreCase = true)) {
            baseQuery.forUpdate(ForUpdateOption.PostgreSQL.ForKeyShare)
        } else {
            baseQuery
        }
        return lockedQuery.singleOrNull()?.get(LedgerTable.id)?.value
    }

    fun pruneSpentUtxos(
        network: String,
        beforeSlot: BigDecimal,
        minRetainedInclusions: Int = DEFAULT_MIN_RETAINED_INCLUSIONS,
        batchSize: Int = DEFAULT_PRUNE_BATCH_SIZE,
        cancellation: PruneCancellation = PruneCancellation(),
        onBatchCompleted: () -> Unit = {},
    ): Long {
        require(network.isNotBlank()) { "network must not be blank" }
        require(minRetainedInclusions >= 1) { "minRetainedInclusions ($minRetainedInclusions) must be at least 1" }
        require(batchSize > 0) { "batchSize ($batchSize) must be positive" }
        if (beforeSlot <= BigDecimal.ZERO) return 0L

        var totalDeleted = 0L
        while (true) {
            cancellation.checkCancelled()
            val (candidateCount, deletedCount) = transaction {
                val connection = TransactionManager.current().connection.connection as Connection
                connection
                    .prepareStatement("SELECT 1 FROM sync_states WHERE network_key = ? FOR UPDATE")
                    .use { stmt ->
                        stmt.setString(1, network)
                        cancellation.withCancellableStatement(stmt) { it.executeQuery() }.use { rs ->
                            while (rs.next()) {
                                // Serialize spent-UTxO pruning against live ChainIngestionCoordinator adopt/rollback.
                            }
                        }
                    }
                val candidateIds = ArrayList<Long>(batchSize)
                connection
                    .prepareStatement(
                        """
                        WITH protected AS (
                            SELECT id
                            FROM chain_inclusions
                            WHERE network_key = ? AND adopted = true AND complete = true
                            ORDER BY slot DESC, id DESC
                            LIMIT ?
                        )
                        SELECT u.id
                        FROM ledger_utxos u
                        WHERE u.slot_spent < ?
                          AND u.network_key = ?
                          AND u.spending_inclusion_id IS NOT NULL
                          AND u.spending_inclusion_id NOT IN (SELECT id FROM protected)
                        ORDER BY u.slot_spent ASC
                        LIMIT ?
                        FOR UPDATE OF u SKIP LOCKED
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setString(1, network)
                        statement.setInt(2, minRetainedInclusions)
                        statement.setBigDecimal(3, beforeSlot)
                        statement.setString(4, network)
                        statement.setInt(5, batchSize)
                        cancellation.withCancellableStatement(statement) { it.executeQuery() }.use { rs ->
                            while (rs.next()) {
                                candidateIds.add(rs.getLong(1))
                            }
                        }
                    }
                if (candidateIds.isEmpty()) {
                    0 to 0
                } else {
                    val idArray = connection.createArrayOf("bigint", candidateIds.toTypedArray())
                    val deleted = try {
                        connection
                            .prepareStatement(
                                """
                                DELETE FROM ledger_utxos u
                                WHERE u.id = ANY(?)
                                  AND u.network_key = ?
                                  AND u.spending_inclusion_id IS NOT NULL
                                  AND u.slot_spent < ?
                                """.trimIndent(),
                            ).use { statement ->
                                statement.setArray(1, idArray)
                                statement.setString(2, network)
                                statement.setBigDecimal(3, beforeSlot)
                                cancellation.withCancellableStatement(statement) { it.executeUpdate() }
                            }
                    } finally {
                        idArray.free()
                    }
                    candidateIds.size to deleted
                }
            }
            totalDeleted += deletedCount
            if (candidateCount > 0) {
                onBatchCompleted()
            }
            if (candidateCount < batchSize) {
                break
            }
        }
        return totalDeleted
    }

    fun pruneOrphanedAddresses(
        batchSize: Int = DEFAULT_PRUNE_BATCH_SIZE,
        cancellation: PruneCancellation = PruneCancellation(),
        onBatchCompleted: () -> Unit = {},
    ): Long {
        require(batchSize > 0) { "batchSize ($batchSize) must be positive" }

        var cursor = Long.MIN_VALUE
        var totalDeleted = 0L
        while (true) {
            cancellation.checkCancelled()
            val (nextCursor, windowCount, deletedCount) = transaction {
                val connection = TransactionManager.current().connection.connection as Connection
                var maxId = cursor
                var count = 0
                connection
                    .prepareStatement(
                        """
                        SELECT COALESCE(MAX(w.id), ?), COUNT(*)
                        FROM (SELECT id FROM ledger WHERE id > ? ORDER BY id ASC LIMIT ?) w
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setLong(1, cursor)
                        statement.setLong(2, cursor)
                        statement.setInt(3, batchSize)
                        cancellation.withCancellableStatement(statement) { it.executeQuery() }.use { rs ->
                            if (rs.next()) {
                                maxId = rs.getLong(1)
                                count = rs.getInt(2)
                            }
                        }
                    }
                if (count == 0) {
                    Triple(cursor, 0, 0)
                } else {
                    val candidateIds = ArrayList<Long>(count)
                    connection
                        .prepareStatement(
                            """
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
                        ).use { statement ->
                            statement.setLong(1, cursor)
                            statement.setLong(2, maxId)
                            statement.setLong(3, cursor)
                            statement.setLong(4, maxId)
                            cancellation.withCancellableStatement(statement) { it.executeQuery() }.use { rs ->
                                while (rs.next()) {
                                    candidateIds.add(rs.getLong(1))
                                }
                            }
                        }
                    val deleted = if (candidateIds.isEmpty()) {
                        0
                    } else {
                        val idArray = connection.createArrayOf("bigint", candidateIds.toTypedArray())
                        try {
                            connection
                                .prepareStatement(
                                    """
                                    DELETE FROM ledger l
                                    WHERE l.id = ANY(?)
                                      AND NOT EXISTS (
                                          SELECT 1 FROM ledger_utxos u WHERE u.ledger_id = l.id
                                      )
                                    """.trimIndent(),
                                ).use { statement ->
                                    statement.setArray(1, idArray)
                                    cancellation.withCancellableStatement(statement) { it.executeUpdate() }
                                }
                        } finally {
                            idArray.free()
                        }
                    }
                    Triple(maxId, count, deleted)
                }
            }
            totalDeleted += deletedCount
            cursor = nextCursor
            if (windowCount > 0) {
                onBatchCompleted()
            }
            if (windowCount < batchSize) {
                break
            }
        }
        return totalDeleted
    }

    /**
     * Prunes heavy archival block/transaction/member payload history older than [beforeSlot]
     * while preserving at least [minRetainedInclusions] most recent adopted+complete inclusions,
     * `sync_states.complete_inclusion_id`, and any inclusions still referenced by unpruned spent UTxOs.
     */
    fun pruneArchivalHistory(
        network: String,
        beforeSlot: BigDecimal,
        minRetainedInclusions: Int = DEFAULT_MIN_RETAINED_INCLUSIONS,
        batchSize: Int = DEFAULT_ARCHIVAL_PRUNE_BATCH_SIZE,
        cancellation: PruneCancellation = PruneCancellation(),
        onBatchCompleted: () -> Unit = {},
    ): Long {
        require(network.isNotBlank()) { "network must not be blank" }
        require(minRetainedInclusions >= 1) { "minRetainedInclusions ($minRetainedInclusions) must be at least 1" }
        require(batchSize > 0) { "batchSize ($batchSize) must be positive" }
        if (beforeSlot <= BigDecimal.ZERO) return 0L

        var totalPruned = 0L
        while (true) {
            cancellation.checkCancelled()
            val (candidateCount, prunedCount) = transaction {
                val connection = TransactionManager.current().connection.connection as Connection
                // Serialize each bounded archival prune batch against ChainIngestionCoordinator for this network
                // so live block adoption and archival cleanup never race on output_occurrences, transaction_members,
                // derived_account_governance_states, or reversible_changes foreign keys.
                connection
                    .prepareStatement("SELECT 1 FROM sync_states WHERE network_key = ? FOR UPDATE")
                    .use { stmt ->
                        stmt.setString(1, network)
                        cancellation.withCancellableStatement(stmt) { it.executeQuery() }.use { rs ->
                            while (rs.next()) {
                                // Lock acquired for the duration of this bounded batch transaction.
                            }
                        }
                    }
                val candidateIds = ArrayList<Long>(batchSize)
                connection
                    .prepareStatement(
                        """
                        WITH protected AS (
                            SELECT id
                            FROM chain_inclusions
                            WHERE network_key = ? AND adopted = true AND complete = true
                            ORDER BY slot DESC, id DESC
                            LIMIT ?
                        )
                        SELECT c.id
                        FROM chain_inclusions c
                        WHERE c.network_key = ?
                          AND c.slot < ?
                          AND c.id NOT IN (SELECT id FROM protected)
                          AND NOT EXISTS (
                              SELECT 1 FROM sync_states s WHERE s.complete_inclusion_id = c.id
                          )
                          AND NOT EXISTS (
                              SELECT 1 FROM ledger_utxos u
                              WHERE u.spending_inclusion_id IS NOT NULL
                                AND u.spending_inclusion_id = c.id
                          )
                          AND (
                              octet_length(c.raw_body) > 0
                              OR octet_length(c.raw_header) > 0
                              OR EXISTS (SELECT 1 FROM transaction_batches b WHERE b.inclusion_id = c.id)
                              OR EXISTS (SELECT 1 FROM reversible_changes r WHERE r.inclusion_id = c.id)
                              OR EXISTS (SELECT 1 FROM leios_announcements a WHERE a.inclusion_id = c.id)
                              OR EXISTS (SELECT 1 FROM leios_certifications lc WHERE lc.inclusion_id = c.id)
                              OR (
                                  NOT EXISTS (SELECT 1 FROM derived_account_governance_states d WHERE d.inclusion_id = c.id)
                                  AND NOT EXISTS (
                                      SELECT 1 FROM reversible_changes r
                                      WHERE r.prior_inclusion_id IS NOT NULL
                                        AND r.prior_inclusion_id = c.id
                                  )
                              )
                          )
                        ORDER BY c.slot ASC, c.id ASC
                        LIMIT ?
                        FOR UPDATE OF c SKIP LOCKED
                        """.trimIndent(),
                    ).use { statement ->
                        statement.setString(1, network)
                        statement.setInt(2, minRetainedInclusions)
                        statement.setString(3, network)
                        statement.setBigDecimal(4, beforeSlot)
                        statement.setInt(5, batchSize)
                        cancellation.withCancellableStatement(statement) { it.executeQuery() }.use { rs ->
                            while (rs.next()) {
                                candidateIds.add(rs.getLong(1))
                            }
                        }
                    }
                if (candidateIds.isEmpty()) {
                    0 to 0
                } else {
                    val inclusionArray = connection.createArrayOf("bigint", candidateIds.toTypedArray())
                    try {
                        val batchIds = ArrayList<Long>()
                        connection
                            .prepareStatement("SELECT id FROM transaction_batches WHERE inclusion_id = ANY(?)")
                            .use { stmt ->
                                stmt.setArray(1, inclusionArray)
                                cancellation.withCancellableStatement(stmt) { it.executeQuery() }.use { rs ->
                                    while (rs.next()) batchIds.add(rs.getLong(1))
                                }
                            }
                        if (batchIds.isNotEmpty()) {
                            val batchArray = connection.createArrayOf("bigint", batchIds.toTypedArray())
                            try {
                                val memberIds = ArrayList<Long>()
                                connection
                                    .prepareStatement("SELECT id FROM transaction_members WHERE batch_id = ANY(?)")
                                    .use { stmt ->
                                        stmt.setArray(1, batchArray)
                                        cancellation.withCancellableStatement(stmt) { it.executeQuery() }.use { rs ->
                                            while (rs.next()) memberIds.add(rs.getLong(1))
                                        }
                                    }
                                if (memberIds.isNotEmpty()) {
                                    val memberArray = connection.createArrayOf("bigint", memberIds.toTypedArray())
                                    try {
                                        val outputIds = ArrayList<Long>()
                                        connection
                                            .prepareStatement("SELECT id FROM output_occurrences WHERE member_id = ANY(?)")
                                            .use { stmt ->
                                                stmt.setArray(1, memberArray)
                                                cancellation.withCancellableStatement(stmt) { it.executeQuery() }.use { rs ->
                                                    while (rs.next()) outputIds.add(rs.getLong(1))
                                                }
                                            }
                                        if (outputIds.isNotEmpty()) {
                                            val outputArray = connection.createArrayOf("bigint", outputIds.toTypedArray())
                                            try {
                                                connection
                                                    .prepareStatement(
                                                        """
                                                        UPDATE ledger_utxos
                                                        SET output_occurrence_id = NULL
                                                        WHERE output_occurrence_id IS NOT NULL
                                                          AND output_occurrence_id = ANY(?)
                                                        """.trimIndent(),
                                                    ).use { stmt ->
                                                        stmt.setArray(1, outputArray)
                                                        cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                                                    }
                                                connection
                                                    .prepareStatement(
                                                        """
                                                        UPDATE input_occurrences
                                                        SET resolved_output_id = NULL
                                                        WHERE resolved_output_id IS NOT NULL
                                                          AND resolved_output_id = ANY(?)
                                                        """.trimIndent(),
                                                    ).use { stmt ->
                                                        stmt.setArray(1, outputArray)
                                                        cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                                                    }
                                                connection
                                                    .prepareStatement("DELETE FROM output_assets WHERE output_id = ANY(?)")
                                                    .use { stmt ->
                                                        stmt.setArray(1, outputArray)
                                                        cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                                                    }
                                            } finally {
                                                outputArray.free()
                                            }
                                        }
                                        connection
                                            .prepareStatement(
                                                """
                                                UPDATE derived_account_governance_states
                                                SET member_id = NULL
                                                WHERE member_id IS NOT NULL
                                                  AND member_id = ANY(?)
                                                """.trimIndent(),
                                            ).use { stmt ->
                                                stmt.setArray(1, memberArray)
                                                cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                                            }
                                        connection
                                            .prepareStatement(
                                                """
                                                UPDATE reversible_changes
                                                SET prior_member_id = NULL
                                                WHERE prior_member_id IS NOT NULL
                                                  AND prior_member_id = ANY(?)
                                                """.trimIndent(),
                                            ).use { stmt ->
                                                stmt.setArray(1, memberArray)
                                                cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                                            }
                                        listOf(
                                            "DELETE FROM member_data WHERE member_id = ANY(?)",
                                            "DELETE FROM input_occurrences WHERE member_id = ANY(?)",
                                            "DELETE FROM output_occurrences WHERE member_id = ANY(?)",
                                            "DELETE FROM account_effects WHERE member_id = ANY(?)",
                                            "DELETE FROM certificate_governance_effects WHERE member_id = ANY(?)",
                                        ).forEach { sql ->
                                            connection.prepareStatement(sql).use { stmt ->
                                                stmt.setArray(1, memberArray)
                                                cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                                            }
                                        }
                                    } finally {
                                        memberArray.free()
                                    }
                                }
                                connection
                                    .prepareStatement(
                                        """
                                        UPDATE leios_content_references
                                        SET batch_id = NULL
                                        WHERE batch_id IS NOT NULL
                                          AND batch_id = ANY(?)
                                        """.trimIndent(),
                                    ).use { stmt ->
                                        stmt.setArray(1, batchArray)
                                        cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                                    }
                                connection
                                    .prepareStatement(
                                        "DELETE FROM transaction_members WHERE batch_id = ANY(?) AND parent_id IS NOT NULL",
                                    ).use { stmt ->
                                        stmt.setArray(1, batchArray)
                                        cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                                    }
                                connection
                                    .prepareStatement("DELETE FROM transaction_members WHERE batch_id = ANY(?)")
                                    .use { stmt ->
                                        stmt.setArray(1, batchArray)
                                        cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                                    }
                            } finally {
                                batchArray.free()
                            }
                        }
                        connection.prepareStatement("DELETE FROM reversible_changes WHERE inclusion_id = ANY(?)").use { stmt ->
                            stmt.setArray(1, inclusionArray)
                            cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                        }
                        listOf(
                            "DELETE FROM leios_content_references WHERE certification_id IN (SELECT id FROM leios_certifications WHERE inclusion_id = ANY(?))",
                            "DELETE FROM leios_certifications WHERE inclusion_id = ANY(?)",
                            "DELETE FROM leios_announcements WHERE inclusion_id = ANY(?)",
                            "DELETE FROM transaction_batches WHERE inclusion_id = ANY(?)",
                        ).forEach { sql ->
                            connection.prepareStatement(sql).use { stmt ->
                                stmt.setArray(1, inclusionArray)
                                cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                            }
                        }
                        val deletedInclusions =
                            connection
                                .prepareStatement(
                                    """
                                    DELETE FROM chain_inclusions c
                                    WHERE c.id = ANY(?)
                                      AND NOT EXISTS (
                                          SELECT 1 FROM derived_account_governance_states d WHERE d.inclusion_id = c.id
                                      )
                                      AND NOT EXISTS (
                                          SELECT 1 FROM reversible_changes r
                                          WHERE r.prior_inclusion_id IS NOT NULL
                                            AND r.prior_inclusion_id = c.id
                                      )
                                    """.trimIndent(),
                                ).use { stmt ->
                                    stmt.setArray(1, inclusionArray)
                                    cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                                }
                        val compactedInclusions =
                            connection
                                .prepareStatement(
                                    """
                                    UPDATE chain_inclusions
                                    SET raw_header = ''::bytea, raw_body = ''::bytea
                                    WHERE id = ANY(?)
                                      AND (octet_length(raw_header) > 0 OR octet_length(raw_body) > 0)
                                    """.trimIndent(),
                                ).use { stmt ->
                                    stmt.setArray(1, inclusionArray)
                                    cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                                }
                        candidateIds.size to (deletedInclusions + compactedInclusions)
                    } finally {
                        inclusionArray.free()
                    }
                }
            }
            totalPruned += prunedCount
            if (candidateCount > 0) {
                onBatchCompleted()
            }
            if (candidateCount < batchSize) {
                break
            }
        }
        return totalPruned
    }

    /** Deletes legacy v11.4.0 unassigned `ledger_utxos` rows (`network_key IS NULL`) in bounded batches. */
    fun pruneLegacyUnassignedUtxos(
        batchSize: Int = DEFAULT_PRUNE_BATCH_SIZE,
        cancellation: PruneCancellation = PruneCancellation(),
        onBatchCompleted: () -> Unit = {},
    ): Long {
        require(batchSize > 0) { "batchSize ($batchSize) must be positive" }
        var totalDeleted = 0L
        while (true) {
            cancellation.checkCancelled()
            val (candidateCount, deletedCount) = transaction {
                val connection = TransactionManager.current().connection.connection as Connection
                val candidateIds = ArrayList<Long>(batchSize)
                connection
                    .prepareStatement(
                        """
                        SELECT u.id
                        FROM ledger_utxos u
                        WHERE u.network_key IS NULL
                        ORDER BY u.id ASC
                        LIMIT ?
                        FOR UPDATE OF u SKIP LOCKED
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.setInt(1, batchSize)
                        cancellation.withCancellableStatement(stmt) { it.executeQuery() }.use { rs ->
                            while (rs.next()) candidateIds.add(rs.getLong(1))
                        }
                    }
                if (candidateIds.isEmpty()) {
                    0 to 0
                } else {
                    val idArray = connection.createArrayOf("bigint", candidateIds.toTypedArray())
                    val deleted =
                        try {
                            connection
                                .prepareStatement("DELETE FROM ledger_utxos WHERE id = ANY(?) AND network_key IS NULL")
                                .use { stmt ->
                                    stmt.setArray(1, idArray)
                                    cancellation.withCancellableStatement(stmt) { it.executeUpdate() }
                                }
                        } finally {
                            idArray.free()
                        }
                    candidateIds.size to deleted
                }
            }
            totalDeleted += deletedCount
            if (candidateCount > 0) {
                onBatchCompleted()
            }
            if (candidateCount < batchSize) {
                break
            }
        }
        return totalDeleted
    }

    fun spend(
        context: ProjectionContext,
        txId: ByteArray,
        index: Int
    ): Long? {
        val current = LedgerUtxosTable
            .updateReturning(
                returning = listOf(LedgerUtxosTable.outputOccurrenceId),
                where = {
                    (LedgerUtxosTable.networkKey eq context.network) and (LedgerUtxosTable.txId eq txId.toHexString()) and
                        (LedgerUtxosTable.txIx eq index) and LedgerUtxosTable.spendingInclusionId.isNull()
                },
            ) {
                it[spendingInclusionId] = context.inclusion
                it[blockSpent] = context.height
                it[slotSpent] = context.slot
            }.singleOrNull() ?: throw IllegalStateException("Referenced input is outside complete indexed coverage")
        return current[LedgerUtxosTable.outputOccurrenceId]
    }

    fun rollbackProjection(
        network: String,
        inclusion: Long
    ) {
        val expectedRestored =
            (InputOccurrencesTable innerJoin TransactionMembersTable innerJoin TransactionBatchesTable)
                .select(InputOccurrencesTable.id)
                .where { (TransactionBatchesTable.inclusion eq inclusion) and (InputOccurrencesTable.effective eq true) }
                .count()
        val restored =
            LedgerUtxosTable.update({ (LedgerUtxosTable.networkKey eq network) and (LedgerUtxosTable.spendingInclusionId eq inclusion) }) {
                it[spendingInclusionId] = null
                it[blockSpent] = null
                it[slotSpent] = null
            }
        if (restored.toLong() < expectedRestored) {
            throw PrunedRollbackHistoryException(
                "Rollback at inclusion $inclusion crossed pruned spent-UTxO history ($restored of $expectedRestored restored)",
            )
        }
        val outputs = (OutputOccurrencesTable innerJoin TransactionMembersTable innerJoin TransactionBatchesTable)
            .select(OutputOccurrencesTable.id)
            .where { TransactionBatchesTable.inclusion eq inclusion }
            .map { it[OutputOccurrencesTable.id].value }
        outputs.chunked(MAX_IN_LIST_PARAMS).forEach { chunk ->
            LedgerUtxosTable.deleteWhere { (networkKey eq network) and (outputOccurrenceId inList chunk) }
        }
    }

    internal fun addressHash(address: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(address.toByteArray(Charsets.UTF_8))

    internal fun addressText(address: ByteArray): String {
        require(address.isNotEmpty()) { "Empty output address" }
        return if ((address[0].toInt() and 0xf0) == 0x80) {
            // Byron base58 is presentation only; binary identity remains in the occurrence.
            base58(address)
        } else {
            Bech32.encode(if ((address[0].toInt() and 15) == 1) "addr" else "addr_test", address)
        }
    }

    private fun base58(bytes: ByteArray): String {
        val alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
        val scratch = bytes.copyOf()
        val encoded = CharArray(bytes.size * 2)
        var position = encoded.size
        var zeros = 0
        while (zeros < bytes.size && bytes[zeros] == 0.toByte()) zeros++
        var start = zeros
        while (start < scratch.size) {
            var remainder = 0
            for (i in start until scratch.size) {
                val value = remainder * 256 + (scratch[i].toInt() and 255)
                scratch[i] = (value / 58).toByte()
                remainder = value % 58
            }
            encoded[--position] = alphabet[remainder]
            while (start < scratch.size && scratch[start] == 0.toByte()) start++
        }
        repeat(zeros) { encoded[--position] = '1' }
        return String(encoded, position, encoded.size - position)
    }
}
