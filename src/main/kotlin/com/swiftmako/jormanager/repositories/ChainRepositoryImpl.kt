package com.swiftmako.jormanager.repositories

import com.swiftmako.jormanager.entities.ChainBlock
import com.swiftmako.jormanager.model.ChainPoint
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional

@Repository
@Transactional
class ChainRepositoryImpl(
    private val jdbcTemplate: JdbcTemplate,
) : ChainRepositoryCustom {
    companion object {
        private const val MAX_INSERT_ROWS = 1_000
    }

    @Transactional(readOnly = true)
    override fun findEtaVByBlockNumber(blockNumber: Long): String? =
        jdbcTemplate
            .query(
                "SELECT eta_v FROM chain WHERE block_number = ? LIMIT 1",
                { rs, _ -> rs.getString(1) },
                blockNumber,
            ).firstOrNull()

    override fun saveHeaderBatch(
        headers: List<ChainBlock>,
        reconcile: Boolean,
    ): Long? {
        if (headers.isEmpty()) return null
        var remainingMaxBlockAboveBatch: Long? = null
        val toInsert =
            if (reconcile) {
                val minBlock = headers.minOf { it.blockNumber }
                val maxBlock = headers.maxOf { it.blockNumber }
                val existingByBlockNumber =
                    jdbcTemplate
                        .query(
                            "SELECT block_number, slot_number, hash, prev_hash FROM chain WHERE block_number BETWEEN ? AND ? OR block_number = (SELECT MAX(block_number) FROM chain)",
                            { rs, _ ->
                                rs.getLong(1) to ExistingHeader(
                                    slotNumber = rs.getLong(2),
                                    hash = rs.getString(3),
                                    prevHash = rs.getString(4),
                                )
                            },
                            minBlock,
                            maxBlock + 1L,
                        ).toMap()
                if (existingByBlockNumber.isEmpty()) {
                    headers
                } else {
                    val firstDivergent =
                        headers.firstOrNull { header ->
                            val existing = existingByBlockNumber[header.blockNumber]
                            existing != null &&
                                (
                                    existing.slotNumber != header.slotNumber ||
                                        existing.hash != header.hash ||
                                        existing.prevHash != header.prevHash
                                )
                        }
                    val lastHeader = headers.maxBy { it.blockNumber }
                    val existingSuccessor = existingByBlockNumber[maxBlock + 1L]
                    val successorDiverges =
                        existingSuccessor != null &&
                            existingSuccessor.prevHash.isNotEmpty() &&
                            existingSuccessor.prevHash != lastHeader.hash
                    when {
                        firstDivergent != null -> {
                            jdbcTemplate.update(
                                "DELETE FROM chain WHERE block_number >= ?",
                                firstDivergent.blockNumber,
                            )
                            headers.filter { it.blockNumber >= firstDivergent.blockNumber }
                        }
                        successorDiverges -> {
                            jdbcTemplate.update(
                                "DELETE FROM chain WHERE block_number >= ?",
                                minBlock,
                            )
                            headers
                        }
                        else -> {
                            remainingMaxBlockAboveBatch =
                                existingByBlockNumber.keys.maxOrNull()?.takeIf { it > maxBlock }
                            headers.filter { it.blockNumber !in existingByBlockNumber }
                        }
                    }
                }
            } else {
                headers
            }
        if (toInsert.isEmpty()) return remainingMaxBlockAboveBatch
        for (chunk in toInsert.chunked(MAX_INSERT_ROWS)) {
            val sql = buildInsertSql(chunk.size)
            jdbcTemplate.update(sql) { ps ->
                var paramIndex = 1
                for (header in chunk) {
                    ps.setLong(paramIndex++, header.blockNumber)
                    ps.setLong(paramIndex++, header.slotNumber)
                    ps.setString(paramIndex++, header.hash)
                    ps.setString(paramIndex++, header.prevHash)
                    ps.setString(paramIndex++, header.etaV)
                    ps.setString(paramIndex++, header.poolId)
                    ps.setString(paramIndex++, header.leaderVrf)
                }
            }
        }
        return remainingMaxBlockAboveBatch
    }

    override fun rollbackHeaders(point: ChainPoint?) {
        // Never wipe pre-existing synced headers on Origin (e.g. initial backfill after upgrade).
        if (point == null) {
            return
        }
        val anchor =
            jdbcTemplate
                .query(
                    "SELECT block_number, hash FROM chain WHERE slot_number = ? LIMIT 1",
                    { rs, _ -> rs.getLong(1) to rs.getString(2) },
                    point.slot.toLong(),
                ).firstOrNull()
        if (anchor != null) {
            if (anchor.second == point.hash) {
                jdbcTemplate.update(
                    "DELETE FROM chain WHERE block_number >= ?",
                    anchor.first + 1,
                )
            } else {
                jdbcTemplate.update(
                    "DELETE FROM chain WHERE block_number >= ?",
                    anchor.first,
                )
            }
        }
    }

    private data class ExistingHeader(
        val slotNumber: Long,
        val hash: String,
        val prevHash: String,
    )

    private fun buildInsertSql(rowCount: Int): String =
        buildString(128 + rowCount * 46) {
            append("INSERT INTO chain (id, block_number, slot_number, hash, prev_hash, eta_v, pool_id, leader_vrf) VALUES ")
            repeat(rowCount) { index ->
                if (index > 0) append(", ")
                append("(nextval('hibernate_sequence'), ?, ?, ?, ?, ?, ?, ?)")
            }
        }
}
