package com.swiftmako.jormanager.repositories

import com.swiftmako.jormanager.entities.ChainBlock
import com.swiftmako.jormanager.model.ChainPoint

interface ChainRepositoryCustom {
    fun findEtaVByBlockNumber(blockNumber: Long): String?

    fun saveHeaderBatch(
        headers: List<ChainBlock>,
        reconcile: Boolean,
    ): Long?

    fun rollbackHeaders(point: ChainPoint?)
}
