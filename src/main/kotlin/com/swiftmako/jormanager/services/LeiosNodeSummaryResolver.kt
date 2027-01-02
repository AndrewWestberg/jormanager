package com.swiftmako.jormanager.services

import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.KeyInstallationRepository
import com.swiftmako.jormanager.repositories.LeiosKeyRepository
import com.swiftmako.jormanager.repositories.PoolKeyObservationRepository

/**
 * Computes zero-CLI-overhead Leios voting key readiness, pending-restart, and scheduled retirement
 * summaries for active nodes from persisted database state and cached era evidence.
 */
object LeiosNodeSummaryResolver {
    data class Summary(
        val leiosPendingRestart: Boolean,
        val leiosKeyStatus: String?,
        val scheduledRetirementEpoch: Long?,
        val committeeSelected: Boolean? = null,
    )

    fun summarize(
        activeNodes: List<Node>,
        cardanoRepository: CardanoRepository,
        leiosPendingRestartNodeIds: Set<Long>,
        leiosKeyRepository: LeiosKeyRepository?,
        keyInstallationRepository: KeyInstallationRepository?,
        poolKeyObservationRepository: PoolKeyObservationRepository?,
    ): Map<Long, Summary> {
        if (activeNodes.isEmpty()) return emptyMap()
        val hasPoolNodes = activeNodes.any { it.type in setOf("core", "pool") && !it.poolId.isNullOrBlank() }
        val keysByPool =
            if (hasPoolNodes) {
                runCatching { leiosKeyRepository?.findAll().orEmpty() }
                    .getOrDefault(emptyList())
                    .groupBy { it.networkKey to it.poolId }
            } else {
                emptyMap()
            }
        val installedKeyIdsByNode =
            if (hasPoolNodes) {
                runCatching { keyInstallationRepository?.findAll().orEmpty() }
                    .getOrDefault(emptyList())
                    .filter { it.state == "installed" }
                    .groupBy({ it.nodeId }, { it.keyId })
                    .mapValues { (_, ids) -> ids.toSet() }
            } else {
                emptyMap()
            }
        val latestObsByPool =
            if (hasPoolNodes) {
                runCatching { poolKeyObservationRepository?.findAll().orEmpty() }
                    .getOrDefault(emptyList())
                    .groupBy { it.networkKey to it.poolId }
                    .mapValues { (_, list) -> list.maxByOrNull { it.observedAt } }
            } else {
                emptyMap()
            }

        val defaultNode = activeNodes.firstOrNull { it.isDefault && !it.isDeleted }
        val defaultNetwork = defaultNode?.let { runCatching { cardanoRepository.networkKey(it) }.getOrNull() }
        val defaultEra = defaultNode?.let { runCatching { cardanoRepository.evidence(it).era }.getOrNull() }

        val nodesById = activeNodes.mapNotNull { n -> n.id?.let { it to n } }.toMap()
        val result = HashMap<Long, Summary>(activeNodes.size)

        for (node in activeNodes) {
            val nodeId = node.id ?: continue
            val isLeiosPendingRestart =
                node.leiosPendingRestart || (nodeId in leiosPendingRestartNodeIds)
            if (node.type !in setOf("core", "pool") || node.poolId.isNullOrBlank()) {
                result[nodeId] = Summary(isLeiosPendingRestart, null, null)
                continue
            }
            val network = runCatching { cardanoRepository.networkKey(node) }.getOrNull()
            if (network == null) {
                result[nodeId] = Summary(isLeiosPendingRestart, null, null)
                continue
            }
            val poolId = node.poolId
            val obs = latestObsByPool[network to poolId]
            val scheduledRetirementEpoch = obs?.scheduledRetirement?.toLong()

            val nodeEra =
                runCatching { cardanoRepository.evidence(node).era }.getOrNull()
                    ?: node.parentId?.let { nodesById[it] }?.let { parent ->
                        runCatching { cardanoRepository.evidence(parent).era }.getOrNull()
                    }
                    ?: if (network == defaultNetwork) defaultEra else null

            if (!nodeEra.equals("dijkstra", ignoreCase = true)) {
                result[nodeId] = Summary(isLeiosPendingRestart, null, scheduledRetirementEpoch, obs?.selected)
                continue
            }

            if (leiosKeyRepository == null && keyInstallationRepository == null && poolKeyObservationRepository == null) {
                val status = if (isLeiosPendingRestart) "pending_restart" else null
                result[nodeId] = Summary(isLeiosPendingRestart, status, scheduledRetirementEpoch, obs?.selected)
                continue
            }

            val poolKeys = keysByPool[network to poolId].orEmpty()
            val installedKeyIds = installedKeyIdsByNode[nodeId].orEmpty()
            val currentHex = obs?.currentPublicKey?.toHexString()
            val futureHex = obs?.futurePublicKey?.toHexString()
            val hasCurrentOnChain = !currentHex.isNullOrBlank()
            val hasFutureOnChain = !futureHex.isNullOrBlank() && !futureHex.equals(currentHex, ignoreCase = true)
            val currentKeyInstalled =
                hasCurrentOnChain &&
                    poolKeys.any { it.publicKey.toHexString().equals(currentHex, ignoreCase = true) && it.id in installedKeyIds }
            val futureKeyInstalled =
                hasFutureOnChain &&
                    poolKeys.any { it.publicKey.toHexString().equals(futureHex, ignoreCase = true) && it.id in installedKeyIds }
            val hasNewerUnregisteredKey =
                hasCurrentOnChain &&
                    poolKeys.any {
                        val hex = it.publicKey.toHexString()
                        !hex.equals(currentHex, ignoreCase = true) && !hex.equals(futureHex, ignoreCase = true)
                    }

            val status =
                when {
                    isLeiosPendingRestart -> "pending_restart"
                    hasCurrentOnChain ->
                        when {
                            !currentKeyInstalled -> "prepared"
                            hasFutureOnChain && !futureKeyInstalled -> "prepared"
                            hasFutureOnChain || hasNewerUnregisteredKey -> "rotation_pending"
                            else -> "active"
                        }
                    hasFutureOnChain ->
                        if (!futureKeyInstalled) "prepared" else "active"
                    poolKeys.isEmpty() -> "missing"
                    poolKeys.none { it.id in installedKeyIds } -> "prepared"
                    else -> "unregistered"
                }

            result[nodeId] = Summary(isLeiosPendingRestart, status, scheduledRetirementEpoch, obs?.selected)
        }
        return result
    }
}
