package com.swiftmako.jormanager.services

import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.PoolKeyObservation
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.PoolKeyObservationRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.utils.Bech32
import java.math.BigDecimal
import java.math.BigInteger
import java.time.Instant
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service

/** Query results supplement, but never replace, the adopted chain projection. */
@Service
class LeiosObservationService(
    private val eras: CardanoRepository,
    private val files: FileRepository,
    private val observations: PoolKeyObservationRepository,
    private val nodes: NodeRepository,
    private val hosts: HostRepository,
    private val json: ObjectMapper,
) {
    fun refresh(
        host: Host,
        node: Node
    ): PoolKeyObservation? {
        val nodeNetwork = eras.networkKey(node)
        val primaryObserver = when {
            node.type == "pool" -> node.parentId?.let(nodes::findByIdOrNull) ?: nodes.findDefault() ?: return null
            else -> node
        }
        val primaryHost = if (node.type == "pool") hosts.findByIdOrNull(primaryObserver.hostId) ?: return null else host
        val resolved =
            LeiosObserverResolver.resolve(
                primaryObserver = primaryObserver,
                primaryHost = primaryHost,
                network = nodeNetwork,
                nodes = nodes,
                hosts = hosts,
                eras = eras,
            )
        val observer = resolved.observer
        val queryHost = resolved.host
        val era = resolved.evidence
        if (era == null || era.era != "dijkstra") {
            return null
        }
        val pool = requireNotNull(node.poolId)
        val poolHash = if (pool.startsWith("pool1")) {
            Bech32.decode(pool).let {
                require(it.prefix == "pool" && it.bytes.size == 28)
                it.bytes.toHexString()
            }
        } else {
            pool.lowercase().also { require(it.matches(Regex("[0-9a-f]{56}"))) }
        }
        val socket = "${queryHost.nodeHomePath}/${observer.name}/db/socket"
        require(listOf(queryHost.cardanoCliPath, socket).all { it.matches(Regex("[A-Za-z0-9_./-]+")) && !it.startsWith("-") })
        val genesis = json.readTree(requireNotNull(files.findByIdOrNull(node.genesisShelleyFileId)).content)
        val network = if (genesis.path("networkId").asString().equals("Mainnet", true)) {
            listOf("--mainnet")
        } else {
            val magic = genesis.path("networkMagic").asString()
            require(magic.matches(Regex("[0-9]+")))
            listOf("--testnet-magic", magic)
        }
        val connection = HostConnection(queryHost, observer)

        fun query(
            kind: String,
            extra: List<String>
        ): JsonNode =
            json.readTree(
                connection.command(
                    listOf(queryHost.cardanoCliPath, "dijkstra", "query", kind) + extra + network + listOf("--socket-path", socket, "--output-json")
                )
            )

        fun point(tip: JsonNode): Pair<BigDecimal, ByteArray> {
            val slot = tip.path("slot")
            require(
                slot.isIntegralNumber && slot.bigIntegerValue().signum() >= 0 &&
                    slot.bigIntegerValue() <= BigInteger("18446744073709551615")
            ) { "Node tip slot unavailable" }
            val hash = tip.path("hash").asString()
            require(hash.matches(Regex("[0-9a-fA-F]{64}"))) { "Node tip hash unavailable" }
            return BigDecimal(slot.bigIntegerValue()) to hash.hexToByteArray()
        }
        val startTip = query("tip", emptyList())
        val (startSlot, startHash) = point(startTip)

        fun epoch(value: JsonNode?): BigDecimal? {
            if (value == null || value.isMissingNode || value.isNull) return null
            require(
                value.isIntegralNumber && value.bigIntegerValue().signum() >= 0 &&
                    value.bigIntegerValue() <= BigInteger("18446744073709551615")
            ) { "Invalid observed epoch" }
            return BigDecimal(value.bigIntegerValue())
        }
        val poolState = query("pool-state", listOf("--stake-pool-id", pool))
        require(poolState.isObject)
        val entries = poolState.properties().toList()
        require(entries.all { it.key.equals(poolHash, true) || it.key.equals(pool, true) }) { "Pool query returned a different target" }
        require(entries.size <= 1)
        val state = entries.singleOrNull()?.value
        if (state != null) {
            require(
                state.isObject && state.has("blsKey") &&
                    state.has("retiring") && state.has("futureStakePoolParams")
            ) { "Invalid pool-state result" }
        }

        fun publicKey(value: JsonNode?): ByteArray? {
            if (value == null || value.isMissingNode || value.isNull) return null
            val key =
                when {
                    value.isString || value.has("blsPubKey") -> value
                    value.has("key") -> value.path("key")
                    else -> value.path("bksKey")
                }
            val hexNode = if (key.isString) key else key.path("blsPubKey")
            require(hexNode.isString) { "Invalid BLS public key" }
            val hex = hexNode.asString()
            require(hex.matches(Regex("([0-9a-fA-F]{192}|[0-9a-fA-F]{384})"))) { "Invalid BLS public key" }
            return hex.hexToByteArray()
        }
        // GetStakePoolState is a map of pool IDs to flat QueryResultStakePoolState.
        // cardano-cli 12.0.0.0 emits blsKey.{key, registeredIn}; legacy 11.x emits {bksKey, bksRegisteredIn}.
        val currentState = state?.path("blsKey")
        val current = publicKey(currentState)
        val future = publicKey(state?.path("futureStakePoolParams")?.path("blsKey"))
        val effectiveEpoch = if (current != null) {
            epoch(currentState?.path("registeredIn"))
                ?: epoch(currentState?.path("bksRegisteredIn"))
                ?: throw IllegalStateException("Effective key epoch unavailable")
        } else {
            null
        }
        val retirement = epoch(state?.path("retiring"))
        val snapshot = query("stake-snapshot", listOf("--all-stake-pools"))
        require(snapshot.path("pools").isObject && snapshot.path("total").isObject) {
            "Stake snapshot unavailable"
        }
        // cardano-cli 11.8.0.0 does not expose `dijkstra query leios-committee`; treat the query as optional
        // when unsupported so pool-state and stake-snapshot observations remain available.
        val selected: Boolean? =
            try {
                val committee = query("leios-committee", emptyList())
                val setCommittee = committee.path("currentLeiosCommittee")
                val markCommittee = committee.path("futureLeiosCommittee")
                require(setCommittee.isArray && (markCommittee.isArray || markCommittee.isNull)) {
                    "Leios committee unavailable"
                }
                if (setCommittee.isEmpty) {
                    false
                } else {
                    val hasPoolIds = setCommittee.any { it.isObject && it.path("poolId").isString }
                    if (!hasPoolIds) {
                        null
                    } else {
                        setCommittee.any { entry ->
                            val poolNode = entry.path("poolId")
                            if (!poolNode.isString) return@any false
                            val entryPool = poolNode.asString().trim()
                            val normalizedEntryPool =
                                if (entryPool.startsWith("pool1", ignoreCase = true)) {
                                    runCatching {
                                        Bech32
                                            .decode(entryPool.lowercase())
                                            .takeIf { it.prefix == "pool" && it.bytes.size == 28 }
                                            ?.bytes
                                            ?.toHexString()
                                    }.getOrNull() ?: entryPool
                                } else {
                                    entryPool
                                }
                            val poolMatches =
                                normalizedEntryPool.equals(poolHash, ignoreCase = true) ||
                                    entryPool.equals(pool, ignoreCase = true)
                            val vKey = entry.path("vKey")
                            val hasVKey = !vKey.isNull && !vKey.isMissingNode && (!vKey.isString || vKey.asString().isNotBlank())
                            poolMatches && hasVKey
                        }
                    }
                }
            } catch (e: Exception) {
                if (isUnsupportedLeiosCommitteeError(e)) {
                    null
                } else {
                    throw e
                }
            }
        val (endSlot, endHash) = point(query("tip", emptyList()))
        check(startSlot == endSlot && startHash.contentEquals(endHash)) {
            "Node tip changed while observing pool and stake snapshot"
        }
        val after = eras.evidence(observer)
        check(
            after.freshness == "current" && after.networkKey == era.networkKey && after.era == era.era &&
                after.generation == era.generation && after.source == era.source
        )
        return observations.save(
            PoolKeyObservation(
                networkKey = era.networkKey,
                poolId = pool,
                observedAt = Instant.now(),
                chainSlot = endSlot,
                chainHash = endHash,
                currentPublicKey = current,
                futurePublicKey = future,
                effectiveEpoch = effectiveEpoch,
                scheduledRetirement = retirement,
                selected = selected
            )
        )
    }

    private fun isUnsupportedLeiosCommitteeError(error: Exception): Boolean {
        if (error is IllegalArgumentException && error.message == "Leios committee unavailable") {
            return false
        }
        val combined =
            generateSequence<Throwable>(error) { it.cause }
                .mapNotNull { it.message }
                .joinToString(" ")
        return combined.contains("Invalid argument", ignoreCase = true) ||
            combined.contains("Unknown command", ignoreCase = true) ||
            combined.contains("Usage: cardano-cli", ignoreCase = true)
    }
}
