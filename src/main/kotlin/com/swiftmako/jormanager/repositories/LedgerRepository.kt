package com.swiftmako.jormanager.repositories

import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.DecodedAsset
import com.swiftmako.jormanager.model.DecodedInput
import com.swiftmako.jormanager.model.DecodedOutput
import com.swiftmako.jormanager.model.NativeAsset
import com.swiftmako.jormanager.model.Utxo
import com.swiftmako.jormanager.services.PruneCancellation
import com.swiftmako.jormanager.tables.*
import com.swiftmako.jormanager.utils.Bech32
import com.swiftmako.jormanager.utils.rawBytes
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.statements.StatementInterceptor
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption
import org.jetbrains.exposed.v1.jdbc.*
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.math.BigDecimal
import java.math.BigInteger
import java.security.MessageDigest
import java.sql.Connection
import java.util.Collections
import java.util.WeakHashMap
import technology.westberg.kotlinx.cbor.model.CborDataItem

/** Maintained projections only. The coordinator owns every adoption/rollback transaction. */
object LedgerRepository {
    const val DEFAULT_PRUNE_BATCH_SIZE = 1_000
    const val DEFAULT_ARCHIVAL_PRUNE_BATCH_SIZE = 250
    const val DEFAULT_MIN_RETAINED_INCLUSIONS = 64
    private const val MAX_IN_LIST_PARAMS = 10_000
    private const val BULK_SQL_CHUNK_SIZE = 2_000
    private const val MAX_ASSET_CACHE_ENTRIES = 200_000

    private class BoundedLruCache<K, V>(
        private val maxEntries: Int,
    ) {
        private val map =
            object : LinkedHashMap<K, V>(256, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>): Boolean = size > maxEntries
            }

        @Synchronized
        operator fun get(key: K): V? = map[key]

        @Synchronized
        operator fun set(
            key: K,
            value: V,
        ) {
            map[key] = value
        }

        @Synchronized
        fun putAll(entries: Map<K, V>) {
            map.putAll(entries)
        }
    }

    private class TxAssetCache(
        private val committed: BoundedLruCache<Pair<String, String>, Long>,
    ) : StatementInterceptor {
        private val pending = HashMap<Pair<String, String>, Long>()

        operator fun get(key: Pair<String, String>): Long? = pending[key] ?: committed[key]

        operator fun set(
            key: Pair<String, String>,
            value: Long,
        ) {
            pending[key] = value
        }

        override fun afterCommit(transaction: Transaction) {
            if (pending.isNotEmpty()) {
                committed.putAll(pending)
                pending.clear()
            }
        }

        override fun afterRollback(transaction: Transaction) {
            pending.clear()
        }
    }

    // Scoped per Exposed Database instance so disposable test DBs never share IDs,
    // and staged per Transaction so rolled-back asset inserts are never retained.
    private val assetCachesByDb = Collections.synchronizedMap(WeakHashMap<Database, BoundedLruCache<Pair<String, String>, Long>>())
    private val txAssetCaches = Collections.synchronizedMap(WeakHashMap<Transaction, TxAssetCache>())

    private fun currentAssetCache(): TxAssetCache {
        val tx = TransactionManager.current()
        val committed = synchronized(assetCachesByDb) {
            assetCachesByDb.getOrPut(tx.db) { BoundedLruCache(MAX_ASSET_CACHE_ENTRIES) }
        }
        return synchronized(txAssetCaches) {
            txAssetCaches.getOrPut(tx) {
                TxAssetCache(committed).also { tx.registerInterceptor(it) }
            }
        }
    }

    class ByteArrayKey(
        val bytes: ByteArray,
    ) {
        private val hash: Int = bytes.contentHashCode()

        override fun equals(other: Any?): Boolean = this === other || (other is ByteArrayKey && bytes.contentEquals(other.bytes))

        override fun hashCode(): Int = hash
    }

    data class FastCreatedOutput(
        val txId: String,
        val txIx: Int,
        val addressBytes: ByteArray,
        val addressText: String,
        val coin: BigInteger,
        val assets: List<DecodedAsset>,
        val blockCreated: BigDecimal,
        val slotCreated: BigDecimal,
    )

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
        if (!context.isNewInclusion) {
            check(currentOutput(context.network, txId, index) == null) { "Duplicate adopted output reference" }
        }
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
        val assetCache = currentAssetCache()
        val assets = output.assets.map { asset ->
            val policy = asset.policy.toHexString()
            val name = asset.name.toHexString()
            val key = policy to name
            val assetId = context.assetIds.getOrPut(key) {
                assetCache[key] ?: run {
                    val resolved =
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
                    assetCache[key] = resolved
                    resolved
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

    private fun stakeAddressText(bytes: ByteArray): String? =
        if (bytes.size == 57 && (bytes[0].toInt() and 0xf0) < 0x40) {
            val stake = byteArrayOf(((bytes[0].toInt() and 15) or if ((bytes[0].toInt() and 0x20) == 0) 0xe0 else 0xf0).toByte()) + bytes.copyOfRange(29, 57)
            Bech32.encode(if ((stake[0].toInt() and 15) == 1) "stake" else "stake_test", stake)
        } else {
            null
        }

    private fun addressId(
        bytes: ByteArray,
        address: String = addressText(bytes)
    ): Long {
        val hash = addressHash(address)
        selectAddressId(address, hash)?.let { return it }
        LedgerTable.insertIgnore {
            it[LedgerTable.address] = address
            it[stakeAddress] = stakeAddressText(bytes)
        }
        return requireNotNull(selectAddressId(address, hash)) { "Failed to resolve ledger id for address $address" }
    }

    internal fun deleteSpentBatch(
        network: String,
        refs: Collection<Pair<String, Int>>,
    ): Int {
        if (refs.isEmpty()) return 0
        val connection = TransactionManager.current().connection.connection as Connection
        var totalDeleted = 0
        refs.chunked(BULK_SQL_CHUNK_SIZE).forEach { chunk ->
            val txIds = Array(chunk.size) { chunk[it].first }
            val txIxs = Array(chunk.size) { chunk[it].second }
            val txIdArray = connection.createArrayOf("text", txIds)
            val txIxArray = connection.createArrayOf("integer", txIxs)
            try {
                connection
                    .prepareStatement(
                        """
                        DELETE FROM ledger_utxos u
                        USING unnest(?::text[], ?::int[]) AS s(tx_id, tx_ix)
                        WHERE u.network_key = ?
                          AND u.spending_inclusion_id IS NULL
                          AND u.tx_id = s.tx_id
                          AND u.tx_ix = s.tx_ix
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.setArray(1, txIdArray)
                        stmt.setArray(2, txIxArray)
                        stmt.setString(3, network)
                        totalDeleted += stmt.executeUpdate()
                    }
            } finally {
                txIdArray.free()
                txIxArray.free()
            }
        }
        return totalDeleted
    }

    internal fun resolveAddressIdsBatch(addresses: Map<String, ByteArray>): Map<String, Long> {
        if (addresses.isEmpty()) return emptyMap()
        val connection = TransactionManager.current().connection.connection as Connection
        val result = HashMap<String, Long>(addresses.size * 2)

        fun selectExisting(subset: List<String>) {
            subset.chunked(BULK_SQL_CHUNK_SIZE).forEach { chunk ->
                val hashes = Array(chunk.size) { addressHash(chunk[it]) }
                val texts = Array(chunk.size) { chunk[it] }
                val hashArray = connection.createArrayOf("bytea", hashes)
                val textArray = connection.createArrayOf("text", texts)
                try {
                    connection
                        .prepareStatement(
                            """
                            SELECT id, address
                            FROM ledger
                            WHERE address_hash = ANY(?) AND address = ANY(?)
                            FOR KEY SHARE
                            """.trimIndent(),
                        ).use { stmt ->
                            stmt.setArray(1, hashArray)
                            stmt.setArray(2, textArray)
                            stmt.executeQuery().use { rs ->
                                while (rs.next()) {
                                    result[rs.getString(2)] = rs.getLong(1)
                                }
                            }
                        }
                } finally {
                    hashArray.free()
                    textArray.free()
                }
            }
        }

        val allKeys = addresses.keys.toList()
        selectExisting(allKeys)
        val missing = allKeys.filter { it !in result }
        if (missing.isNotEmpty()) {
            missing.chunked(BULK_SQL_CHUNK_SIZE).forEach { chunk ->
                val texts = Array(chunk.size) { chunk[it] }
                val stakes = Array(chunk.size) { stakeAddressText(addresses.getValue(chunk[it])) }
                val textArray = connection.createArrayOf("text", texts)
                val stakeArray = connection.createArrayOf("text", stakes)
                try {
                    connection
                        .prepareStatement(
                            """
                            INSERT INTO ledger (id, address, stake_address)
                            SELECT nextval('hibernate_sequence'), t.address, t.stake_address
                            FROM unnest(?::text[], ?::text[]) AS t(address, stake_address)
                            ON CONFLICT (address_hash) DO NOTHING
                            """.trimIndent(),
                        ).use { stmt ->
                            stmt.setArray(1, textArray)
                            stmt.setArray(2, stakeArray)
                            stmt.executeUpdate()
                        }
                } finally {
                    textArray.free()
                    stakeArray.free()
                }
            }
            selectExisting(missing)
        }
        check(result.size == addresses.size) { "Failed to resolve all ledger address IDs (${result.size}/${addresses.size})" }
        return result
    }

    internal fun resolveAssetIdsBatch(assets: Set<Pair<String, String>>): Map<Pair<String, String>, Long> {
        if (assets.isEmpty()) return emptyMap()
        val cache = currentAssetCache()
        val result = HashMap<Pair<String, String>, Long>(assets.size * 2)
        val misses = ArrayList<Pair<String, String>>()
        for (asset in assets) {
            val cached = cache[asset]
            if (cached != null) {
                result[asset] = cached
            } else {
                misses.add(asset)
            }
        }
        if (misses.isEmpty()) return result

        val connection = TransactionManager.current().connection.connection as Connection

        fun selectExisting(subset: List<Pair<String, String>>) {
            subset.chunked(BULK_SQL_CHUNK_SIZE).forEach { chunk ->
                val policies = Array(chunk.size) { chunk[it].first }
                val names = Array(chunk.size) { chunk[it].second }
                val policyArray = connection.createArrayOf("text", policies)
                val nameArray = connection.createArrayOf("text", names)
                try {
                    connection
                        .prepareStatement(
                            """
                            SELECT a.id, a.policy, a.name
                            FROM ledger_assets a
                            JOIN unnest(?::text[], ?::text[]) AS t(policy, name)
                              ON a.policy = t.policy AND a.name = t.name
                            """.trimIndent(),
                        ).use { stmt ->
                            stmt.setArray(1, policyArray)
                            stmt.setArray(2, nameArray)
                            stmt.executeQuery().use { rs ->
                                while (rs.next()) {
                                    val key = rs.getString(2) to rs.getString(3)
                                    val id = rs.getLong(1)
                                    result[key] = id
                                    cache[key] = id
                                }
                            }
                        }
                } finally {
                    policyArray.free()
                    nameArray.free()
                }
            }
        }

        selectExisting(misses)
        val stillMissing = misses.filter { it !in result }
        if (stillMissing.isNotEmpty()) {
            stillMissing.chunked(BULK_SQL_CHUNK_SIZE).forEach { chunk ->
                val policies = Array(chunk.size) { chunk[it].first }
                val names = Array(chunk.size) { chunk[it].second }
                val policyArray = connection.createArrayOf("text", policies)
                val nameArray = connection.createArrayOf("text", names)
                try {
                    connection
                        .prepareStatement(
                            """
                            INSERT INTO ledger_assets (id, policy, name, image, description)
                            SELECT nextval('hibernate_sequence'), t.policy, t.name, '', NULL
                            FROM unnest(?::text[], ?::text[]) AS t(policy, name)
                            ON CONFLICT (policy, name) DO NOTHING
                            """.trimIndent(),
                        ).use { stmt ->
                            stmt.setArray(1, policyArray)
                            stmt.setArray(2, nameArray)
                            stmt.executeUpdate()
                        }
                } finally {
                    policyArray.free()
                    nameArray.free()
                }
            }
            selectExisting(stillMissing)
        }
        check(result.size == assets.size) { "Failed to resolve all ledger asset IDs (${result.size}/${assets.size})" }
        return result
    }

    internal fun insertLiveUtxosBatch(
        network: String,
        outputs: List<FastCreatedOutput>,
        addressIds: Map<String, Long>,
        assetIds: Map<Pair<String, String>, Long>,
    ) {
        if (outputs.isEmpty()) return
        val connection = TransactionManager.current().connection.connection as Connection
        val pendingAssetUtxoIds = ArrayList<Long>()
        val pendingAssetRefIds = ArrayList<Long>()
        val pendingAssetAmounts = ArrayList<String>()

        outputs.chunked(BULK_SQL_CHUNK_SIZE).forEach { chunk ->
            val ledgerIds = Array(chunk.size) { addressIds.getValue(chunk[it].addressText) }
            val txIds = Array(chunk.size) { chunk[it].txId }
            val txIxs = Array(chunk.size) { chunk[it].txIx }
            val lovelaces = Array(chunk.size) { chunk[it].coin.toString() }
            val blocksCreated = Array(chunk.size) { chunk[it].blockCreated }
            val slotsCreated = Array(chunk.size) { chunk[it].slotCreated }

            val ledgerIdArray = connection.createArrayOf("bigint", ledgerIds)
            val txIdArray = connection.createArrayOf("text", txIds)
            val txIxArray = connection.createArrayOf("integer", txIxs)
            val lovelaceArray = connection.createArrayOf("text", lovelaces)
            val blockArray = connection.createArrayOf("numeric", blocksCreated)
            val slotArray = connection.createArrayOf("numeric", slotsCreated)
            val insertedIds = HashMap<Pair<String, Int>, Long>(chunk.size * 2)
            try {
                connection
                    .prepareStatement(
                        """
                        INSERT INTO ledger_utxos (
                            id, ledger_id, network_key, output_occurrence_id,
                            tx_id, tx_ix, lovelace, block_created, slot_created,
                            block_spent, slot_spent, spending_inclusion_id
                        )
                        SELECT
                            nextval('hibernate_sequence'), t.ledger_id, ?, NULL,
                            t.tx_id, t.tx_ix, t.lovelace, t.block_created, t.slot_created,
                            NULL, NULL, NULL
                        FROM unnest(
                            ?::bigint[], ?::text[], ?::int[], ?::text[], ?::numeric[], ?::numeric[]
                        ) AS t(ledger_id, tx_id, tx_ix, lovelace, block_created, slot_created)
                        RETURNING id, tx_id, tx_ix
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.setString(1, network)
                        stmt.setArray(2, ledgerIdArray)
                        stmt.setArray(3, txIdArray)
                        stmt.setArray(4, txIxArray)
                        stmt.setArray(5, lovelaceArray)
                        stmt.setArray(6, blockArray)
                        stmt.setArray(7, slotArray)
                        stmt.executeQuery().use { rs ->
                            while (rs.next()) {
                                insertedIds[rs.getString(2) to rs.getInt(3)] = rs.getLong(1)
                            }
                        }
                    }
            } finally {
                ledgerIdArray.free()
                txIdArray.free()
                txIxArray.free()
                lovelaceArray.free()
                blockArray.free()
                slotArray.free()
            }

            for (output in chunk) {
                if (output.assets.isEmpty()) continue
                val utxoId = insertedIds.getValue(output.txId to output.txIx)
                for (asset in output.assets) {
                    val assetKey = asset.policy.toHexString() to asset.name.toHexString()
                    pendingAssetUtxoIds.add(utxoId)
                    pendingAssetRefIds.add(assetIds.getValue(assetKey))
                    pendingAssetAmounts.add(asset.quantity.toString())
                }
            }
        }

        if (pendingAssetUtxoIds.isNotEmpty()) {
            var offset = 0
            while (offset < pendingAssetUtxoIds.size) {
                val end = minOf(offset + BULK_SQL_CHUNK_SIZE, pendingAssetUtxoIds.size)
                val size = end - offset
                val utxoIds = Array(size) { pendingAssetUtxoIds[offset + it] }
                val refIds = Array(size) { pendingAssetRefIds[offset + it] }
                val amounts = Array(size) { pendingAssetAmounts[offset + it] }
                val utxoArray = connection.createArrayOf("bigint", utxoIds)
                val refArray = connection.createArrayOf("bigint", refIds)
                val amountArray = connection.createArrayOf("text", amounts)
                try {
                    connection
                        .prepareStatement(
                            """
                            INSERT INTO ledger_utxo_assets (id, ledger_utxo_id, ledger_asset_id, amount)
                            SELECT nextval('hibernate_sequence'), t.utxo_id, t.asset_id, t.amount
                            FROM unnest(?::bigint[], ?::bigint[], ?::text[]) AS t(utxo_id, asset_id, amount)
                            """.trimIndent(),
                        ).use { stmt ->
                            stmt.setArray(1, utxoArray)
                            stmt.setArray(2, refArray)
                            stmt.setArray(3, amountArray)
                            stmt.executeUpdate()
                        }
                } finally {
                    utxoArray.free()
                    refArray.free()
                    amountArray.free()
                }
                offset = end
            }
        }
    }

    internal fun upsertGovernanceStatesBatch(
        network: String,
        inclusionId: Long,
        deltas: Map<Pair<String, ByteArrayKey>, BigInteger>,
        overwrites: Map<Pair<String, ByteArrayKey>, String>,
    ) {
        if (deltas.isEmpty() && overwrites.isEmpty()) return
        val connection = TransactionManager.current().connection.connection as Connection
        val upserts = LinkedHashMap<Pair<String, ByteArrayKey>, String>(deltas.size + overwrites.size)
        upserts.putAll(overwrites)

        if (deltas.isNotEmpty()) {
            val existing = HashMap<Pair<String, ByteArrayKey>, BigInteger>(deltas.size * 2)
            deltas.keys.toList().chunked(BULK_SQL_CHUNK_SIZE).forEach { chunk ->
                val families = Array(chunk.size) { chunk[it].first }
                val keys = Array(chunk.size) { chunk[it].second.bytes }
                val familyArray = connection.createArrayOf("text", families)
                val keyArray = connection.createArrayOf("bytea", keys)
                try {
                    connection
                        .prepareStatement(
                            """
                            SELECT d.family, d.state_key, d.state_value
                            FROM derived_account_governance_states d
                            JOIN unnest(?::text[], ?::bytea[]) AS t(family, state_key)
                              ON d.family = t.family AND d.state_key = t.state_key
                            WHERE d.network_key = ?
                            """.trimIndent(),
                        ).use { stmt ->
                            stmt.setArray(1, familyArray)
                            stmt.setArray(2, keyArray)
                            stmt.setString(3, network)
                            stmt.executeQuery().use { rs ->
                                while (rs.next()) {
                                    val pair = rs.getString(1) to ByteArrayKey(rs.getBytes(2))
                                    existing[pair] = BigInteger(rs.getString(3))
                                }
                            }
                        }
                } finally {
                    familyArray.free()
                    keyArray.free()
                }
            }
            deltas.forEach { (key, delta) ->
                val prior = existing[key] ?: BigInteger.ZERO
                upserts[key] = (prior + delta).toString()
            }
        }

        upserts.entries.toList().chunked(BULK_SQL_CHUNK_SIZE).forEach { chunk ->
            val families = Array(chunk.size) { chunk[it].key.first }
            val keys = Array(chunk.size) { chunk[it].key.second.bytes }
            val values = Array(chunk.size) { chunk[it].value }
            val familyArray = connection.createArrayOf("text", families)
            val keyArray = connection.createArrayOf("bytea", keys)
            val valueArray = connection.createArrayOf("text", values)
            try {
                connection
                    .prepareStatement(
                        """
                        INSERT INTO derived_account_governance_states (
                            network_key, family, state_key, state_value, inclusion_id, member_id
                        )
                        SELECT ?, t.family, t.state_key, t.state_value, ?, NULL
                        FROM unnest(?::text[], ?::bytea[], ?::text[]) AS t(family, state_key, state_value)
                        ON CONFLICT (network_key, family, state_key)
                        DO UPDATE SET
                            state_value = EXCLUDED.state_value,
                            inclusion_id = EXCLUDED.inclusion_id,
                            member_id = NULL
                        """.trimIndent(),
                    ).use { stmt ->
                        stmt.setString(1, network)
                        stmt.setLong(2, inclusionId)
                        stmt.setArray(3, familyArray)
                        stmt.setArray(4, keyArray)
                        stmt.setArray(5, valueArray)
                        stmt.executeUpdate()
                    }
            } finally {
                familyArray.free()
                keyArray.free()
                valueArray.free()
            }
        }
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
                          AND NOT c.archival_pruned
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
                                    SET raw_header = ''::bytea, raw_body = ''::bytea, archival_pruned = true
                                    WHERE id = ANY(?)
                                      AND (NOT archival_pruned OR octet_length(raw_header) > 0 OR octet_length(raw_body) > 0)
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
