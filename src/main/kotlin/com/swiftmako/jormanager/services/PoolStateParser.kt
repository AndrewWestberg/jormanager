package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.utils.Bech32
import tools.jackson.databind.JsonNode

/**
 * Normalizes `cardano-cli <era> query pool-state` JSON across:
 * - Conway-era `cardano-cli 11.6.x` (`QueryPoolStateResult`): top-level `stakePoolParams`, `futureStakePoolParams`, `retiring`, `deposits`
 * - Conway-era `cardano-cli 10.x` (`PoolParams` / `StakePoolState`): keyed `poolParams`/`futurePoolParams` with optional deposit and/or `sps*` fields
 * - Dijkstra-era `cardano-cli 11.7.x` (`QueryResultStakePoolState`): keyed flat params, `deposit` (singular), `accountId`/`accountAddress`, `poolId`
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

    fun isUnregistered(
        poolState: JsonNode,
        expectedPoolId: String,
    ): Boolean {
        if (!poolState.isObject) return false
        if (poolState.isEmpty) return true
        val poolHash = normalizePoolHash(expectedPoolId)
        if (isUnflattenedPoolState(poolState)) {
            val presentInAny =
                listOf("stakePoolParams", "futureStakePoolParams", "deposits", "retiring").any { section ->
                    val entry = findPoolEntry(poolState.path(section), poolHash, expectedPoolId)
                    entry != null && !entry.isMissingNode && !entry.isNull
                }
            return !presentInAny
        }
        val keyedEntry = findPoolEntry(poolState, poolHash, expectedPoolId) ?: return false
        if (keyedEntry.isNull || keyedEntry.isMissingNode) return true
        if (!keyedEntry.isObject || keyedEntry.isEmpty) return true
        val current = nestedCurrentParams(keyedEntry)
        val future = nestedFutureParams(keyedEntry)
        val hasCurrent = current != null && current.isObject && !current.isEmpty
        val hasFuture = future != null && future.isObject && !future.isEmpty
        val hasFlatVrf = paramField(keyedEntry, "vrf", "spsVrf").let { it.isString && it.asString().isNotBlank() }
        return !hasCurrent && !hasFuture && !hasFlatVrf
    }

    fun depositNode(
        entry: JsonNode,
        currentParams: JsonNode? = null,
    ): JsonNode {
        val singular = entry.path("deposit")
        if (singular.isIntegralNumber) return singular
        val plural = entry.path("deposits")
        if (plural.isIntegralNumber) return plural
        val spsDeposit = currentParams?.path("spsDeposit") ?: entry.path("spsDeposit")
        if (spsDeposit.isIntegralNumber) return spsDeposit
        return singular
    }

    fun paramField(
        state: JsonNode,
        vararg names: String,
    ): JsonNode {
        for (name in names) {
            val node = state.path(name)
            if (!node.isMissingNode) return node
        }
        return state.path(names.first())
    }

    fun parseRegistered(
        poolState: JsonNode,
        expectedPoolId: String,
        missingDepositMessage: String = "Registered pool state unavailable",
    ): NormalizedPoolState {
        require(poolState.isObject && poolState.size() > 0) { missingDepositMessage }
        val poolHash = normalizePoolHash(expectedPoolId)

        // Shape 1: Unflattened Conway `QueryPoolStateResult` (`cardano-cli 11.6.x`)
        if (isUnflattenedPoolState(poolState)) {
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
        val futureValue = nestedFutureParams(entry)
        require(futureValue == null || futureValue.isMissingNode || futureValue.isNull || futureValue.isObject) {
            "Invalid future pool parameters"
        }
        val future = futureValue?.takeIf { it.isObject }
        val nestedCurrent = nestedCurrentParams(entry)
        val hasNestedPoolParams = entry.has("poolParams") || entry.has("futurePoolParams")
        val currentParams = if (nestedCurrent != null && nestedCurrent.isObject) nestedCurrent else entry
        val effectiveParams = future ?: currentParams
        require(effectiveParams.isObject) { missingDepositMessage }
        val deposit = depositNode(entry, currentParams)
        if (!hasNestedPoolParams) {
            require(deposit.isIntegralNumber) { missingDepositMessage }
        } else {
            val hasVrf = paramField(effectiveParams, "vrf", "spsVrf").let { it.isString && it.asString().isNotBlank() }
            require(deposit.isIntegralNumber || hasVrf) { missingDepositMessage }
        }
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

    private fun isUnflattenedPoolState(poolState: JsonNode): Boolean =
        poolState.has("stakePoolParams") ||
            poolState.has("deposits") ||
            (poolState.has("futureStakePoolParams") && poolState.has("retiring"))

    private fun nestedCurrentParams(entry: JsonNode): JsonNode? = entry.get("stakePoolParams") ?: entry.get("poolParams")

    private fun nestedFutureParams(entry: JsonNode): JsonNode? = entry.get("futureStakePoolParams") ?: entry.get("futurePoolParams")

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
                listOf("accountAddress", "rewardAccount", "spsRewardAccount", "accountId", "spsAccountId")
            } else {
                listOf("accountId", "spsAccountId", "rewardAccount", "spsRewardAccount", "accountAddress")
            }
        for (field in candidates) {
            val node = state.path(field)
            if (!node.isMissingNode && !node.isNull) return node
        }
        return state.path("rewardAccount")
    }
}
