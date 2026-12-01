package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.utils.Bech32
import tools.jackson.databind.JsonNode

/**
 * Normalizes `cardano-cli <era> query pool-state` JSON across both:
 * - Conway-era `cardano-cli` (10.x): nested `stakePoolParams`, `deposits` (plural), `rewardAccount`, `publicKey`
 * - Dijkstra-era `cardano-cli` (`QueryResultStakePoolState`): flat current params, `deposit` (singular), `accountId`/`accountAddress`, `poolId`
 */
object PoolStateParser {
    data class NormalizedPoolState(
        val poolHash: String,
        val entry: JsonNode,
        val currentParams: JsonNode,
        val futureParams: JsonNode?,
        val effectiveParams: JsonNode,
        val isFuture: Boolean,
        val deposit: JsonNode,
        val retiring: JsonNode,
    )

    fun normalizePoolHash(poolId: String): String =
        if (poolId.startsWith("pool1")) {
            Bech32.decode(poolId).let {
                require(it.prefix == "pool" && it.bytes.size == 28) { "Invalid pool ID" }
                it.bytes.toHexString()
            }
        } else {
            poolId.lowercase().also { require(it.matches(Regex("[0-9a-f]{56}"))) { "Invalid pool ID" } }
        }

    fun depositNode(entry: JsonNode): JsonNode {
        val singular = entry.path("deposit")
        if (singular.isIntegralNumber) return singular
        val plural = entry.path("deposits")
        if (plural.isIntegralNumber) return plural
        return singular
    }

    fun parseRegistered(
        poolState: JsonNode,
        expectedPoolId: String,
        missingDepositMessage: String = "Registered pool state unavailable",
    ): NormalizedPoolState {
        require(poolState.isObject && poolState.size() > 0) { missingDepositMessage }
        val poolHash = normalizePoolHash(expectedPoolId)

        // Shape 1: Unflattened Conway `query pool-state` where top-level keys are `stakePoolParams`, `futureStakePoolParams`, `retiring`, `deposits`
        if (poolState.has("stakePoolParams") || poolState.has("deposits")) {
            val currentMap = poolState.path("stakePoolParams")
            val futureMap = poolState.path("futureStakePoolParams")
            val retiringMap = poolState.path("retiring")
            val depositsMap = poolState.path("deposits")
            val deposit = findPoolEntry(depositsMap, poolHash, expectedPoolId)
            require(deposit != null && deposit.isIntegralNumber) { missingDepositMessage }
            val currentParams = findPoolEntry(currentMap, poolHash, expectedPoolId)
            val futureValue = findPoolEntry(futureMap, poolHash, expectedPoolId)
            require(futureValue == null || futureValue.isMissingNode || futureValue.isNull || futureValue.isObject) {
                "Invalid future pool parameters"
            }
            val future = futureValue?.takeIf { it.isObject }
            val effectiveParams = future ?: currentParams
            require(effectiveParams != null && effectiveParams.isObject) { missingDepositMessage }
            validateFuturePoolId(future, poolHash)
            val retiring = findPoolEntry(retiringMap, poolHash, expectedPoolId) ?: poolState.path("__missing__")
            return NormalizedPoolState(
                poolHash = poolHash,
                entry = poolState,
                currentParams = currentParams ?: effectiveParams,
                futureParams = future,
                effectiveParams = effectiveParams,
                isFuture = future != null,
                deposit = deposit,
                retiring = retiring,
            )
        }

        // Shape 2 & 3: Single-pool keyed object `{ "<poolHash>": { ... } }` (Conway nested entry or Dijkstra flat entry)
        require(poolState.size() == 1) { missingDepositMessage }
        val property = poolState.properties().first()
        require(property.key.equals(poolHash, true) || property.key.equals(expectedPoolId, true)) {
            "Pool query returned a different target"
        }
        val entry = property.value
        require(entry.isObject) { missingDepositMessage }
        val deposit = depositNode(entry)
        require(deposit.isIntegralNumber) { missingDepositMessage }
        val futureValue = entry.path("futureStakePoolParams")
        require(futureValue.isMissingNode || futureValue.isNull || futureValue.isObject) {
            "Invalid future pool parameters"
        }
        val future = futureValue.takeIf { it.isObject }
        val nestedCurrent = entry.path("stakePoolParams")
        val currentParams = if (nestedCurrent.isObject) nestedCurrent else entry
        val effectiveParams = future ?: currentParams
        require(effectiveParams.isObject) { missingDepositMessage }
        validateFuturePoolId(future, poolHash)
        return NormalizedPoolState(
            poolHash = poolHash,
            entry = entry,
            currentParams = currentParams,
            futureParams = future,
            effectiveParams = effectiveParams,
            isFuture = future != null,
            deposit = deposit,
            retiring = entry.path("retiring"),
        )
    }

    private fun findPoolEntry(
        mapNode: JsonNode,
        poolHash: String,
        expectedPoolId: String,
    ): JsonNode? {
        if (!mapNode.isObject) return null
        return mapNode
            .properties()
            .firstOrNull { it.key.equals(poolHash, true) || it.key.equals(expectedPoolId, true) }
            ?.value
    }

    private fun validateFuturePoolId(
        future: JsonNode?,
        poolHash: String,
    ) {
        if (future != null) {
            val futurePoolId =
                future.path("poolId").takeIf { it.isString && it.asString().isNotBlank() }
                    ?: future.path("publicKey").takeIf { it.isString && it.asString().isNotBlank() }
            if (futurePoolId != null) {
                require(futurePoolId.asString().equals(poolHash, true)) {
                    "Scheduled parameters belong to a different pool"
                }
            }
        }
    }

    fun rewardAccountNode(
        state: JsonNode,
        isFuture: Boolean,
    ): JsonNode {
        val candidates =
            if (isFuture) {
                listOf("accountAddress", "rewardAccount", "accountId")
            } else {
                listOf("accountId", "rewardAccount", "accountAddress")
            }
        for (field in candidates) {
            val node = state.path(field)
            if (!node.isMissingNode && !node.isNull) return node
        }
        return state.path("rewardAccount")
    }
}
