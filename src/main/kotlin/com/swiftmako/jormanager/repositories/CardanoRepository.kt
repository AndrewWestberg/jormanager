package com.swiftmako.jormanager.repositories

import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.jackson.JorManagerJackson
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.Config
import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.model.QueryTip
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Controller
import tools.jackson.databind.json.JsonMapper

/** A node response is the only authority for the current era. Block eras are refresh triggers only. */
@Controller
class CardanoRepository
    @Autowired
    constructor(
        private val jsonMapper: JsonMapper,
        @param:Qualifier("lenientJsonMapper") private val lenientJsonMapper: JsonMapper,
        private val fileRepository: FileRepository,
    ) {
        constructor(
            fileRepository: FileRepository,
            jsonMapper: JsonMapper = JorManagerJackson.createJsonMapper(),
            lenientJsonMapper: JsonMapper = JorManagerJackson.createLenientJsonMapper(),
        ) : this(jsonMapper, lenientJsonMapper, fileRepository)

        data class EraEvidence(
            val networkKey: String,
            val era: String? = null,
            val freshness: String = "unavailable",
            val source: String? = null,
            val observedPoint: ChainPoint? = null,
            val observedAt: String? = null,
            // Changes only when the actual era changes, not when provenance is refreshed.
            val generation: Long = 0,
            val reason: String? = null,
        )

        data class ChainPoint(
            val slot: String,
            val hash: String
        )

        private class Entry(
            key: String
        ) {
            var evidence = EraEvidence(key)
        }

        private data class CachedShelleyGenesis(
            val fileId: Long,
            val content: String,
            val parsed: GenesisShelley,
            val sha256Hex: String,
        )

        private data class CachedNetworkKey(
            val genesisShelleyFileId: Long,
            val configFileId: Long,
            val discriminator: String?,
            val shelleyContent: String,
            val configContent: String,
            val networkKey: String,
        )

        private val entries = ConcurrentHashMap<String, Entry>()
        private val shelleyGenesisCache = ConcurrentHashMap<Long, CachedShelleyGenesis>()
        private val networkKeyCache = ConcurrentHashMap<String, CachedNetworkKey>()

        private fun entryKey(
            key: String,
            node: Node
        ) = "$key:${node.id}"

        private fun nodeCacheKey(node: Node): String =
            node.id?.let { "node:$it" }
                ?: "transient:${node.genesisShelleyFileId}:${node.configFileId}:${node.networkKeyDiscriminator.orEmpty()}"

        private fun cachedGenesis(node: Node): CachedShelleyGenesis {
            val fileId = node.genesisShelleyFileId
            val file = fileRepository.findByIdOrNull(fileId)
            if (file == null) {
                shelleyGenesisCache.remove(fileId)
                networkKeyCache.remove(nodeCacheKey(node))
                throw IllegalArgumentException("Shelley genesis unavailable")
            }
            val existing = shelleyGenesisCache[fileId]
            if (existing != null && existing.fileId == fileId && existing.content == file.content) {
                return existing
            }
            val parsed =
                requireNotNull(jsonMapper.readValue(file.content, GenesisShelley::class.java)) {
                    "Invalid Shelley genesis"
                }
            val digest = MessageDigest
                .getInstance("SHA-256")
                .digest(file.content.toByteArray(Charsets.UTF_8))
                .toHexString()
            val updated = CachedShelleyGenesis(fileId, file.content, parsed, digest)
            shelleyGenesisCache[fileId] = updated
            return updated
        }

        /** Includes system start and genesis identity, not just the reusable network magic. */
        fun networkKey(node: Node): String = resolveNetworkKey(node, cachedGenesis(node))

        private fun resolveNetworkKey(
            node: Node,
            shelley: CachedShelleyGenesis,
        ): String {
            val configFileId = node.configFileId
            val cacheKey = nodeCacheKey(node)
            val config = fileRepository.findByIdOrNull(configFileId)
            if (config == null) {
                networkKeyCache.remove(cacheKey)
                throw IllegalArgumentException("Node configuration unavailable")
            }
            val cached = networkKeyCache[cacheKey]
            if (cached != null &&
                cached.genesisShelleyFileId == shelley.fileId &&
                cached.configFileId == configFileId &&
                cached.discriminator == node.networkKeyDiscriminator &&
                cached.shelleyContent == shelley.content &&
                cached.configContent == config.content
            ) {
                return cached.networkKey
            }
            val genesis = shelley.parsed
            val parsed =
                requireNotNull(lenientJsonMapper.readValue(config.content, Config::class.java)) {
                    "Invalid node configuration"
                }
            val byronHash = requireNotNull(parsed.byronGenesisHash) { "Byron genesis identity unavailable" }
            val requiresNetworkMagic = requireNotNull(parsed.requiresNetworkMagic) { "Incomplete network identity" }
            require(
                parsed.shelleyGenesisHash.isNotBlank() && byronHash.isNotBlank() &&
                    requiresNetworkMagic in setOf("RequiresMagic", "RequiresNoMagic") &&
                    genesis.systemStart.isNotBlank() && genesis.networkMagic != null
            ) { "Incomplete network identity" }
            val hashes = listOf(byronHash, parsed.shelleyGenesisHash, parsed.alonzoGenesisHash, parsed.conwayGenesisHash, parsed.dijkstraGenesisHash)
            require(hashes.filterNotNull().all { it.matches(HEX_64_REGEX) }) { "Invalid genesis identity" }
            // Key strictly on immutable Byron + Shelley genesis anchors so nodes whose DB config_file_id
            // snapshots come from different hard-fork eras still resolve to the same network.
            val resolved = listOf(
                genesis.networkMagic.toString(),
                genesis.systemStart,
                shelley.sha256Hex,
                requiresNetworkMagic,
                node.networkKeyDiscriminator ?: "-",
                byronHash.lowercase(),
                parsed.shelleyGenesisHash.lowercase(),
            ).joinToString(":")
            networkKeyCache[cacheKey] = CachedNetworkKey(
                genesisShelleyFileId = shelley.fileId,
                configFileId = configFileId,
                discriminator = node.networkKeyDiscriminator,
                shelleyContent = shelley.content,
                configContent = config.content,
                networkKey = resolved,
            )
            return resolved
        }

        fun networkArguments(node: Node): List<String> = magic(node).split(" ")

        private fun magic(node: Node): String = magicFromGenesis(cachedGenesis(node).parsed)

        private fun magicFromGenesis(genesis: GenesisShelley): String =
            if (genesis.networkId.equals("testnet", ignoreCase = true)) {
                "--testnet-magic ${requireNotNull(genesis.networkMagic)}"
            } else {
                require(genesis.networkId.equals("mainnet", ignoreCase = true)) { "Unknown network id" }
                "--mainnet"
            }

        private fun socket(
            host: Host,
            node: Node
        ) = "--socket-path ${host.nodeHomePath}/${node.name}/db/socket"

        fun evidence(node: Node): EraEvidence {
            val key = networkKey(node)
            val entry = entries[entryKey(key, node)] ?: return EraEvidence(key)
            return synchronized(entry) { entry.evidence }
        }

        fun reestablishTarget(
            host: Host,
            node: Node
        ) {
            getEra(host, node, magic(node), socket(host, node))
        }

        fun getEra(
            host: Host,
            node: Node,
            magicString: String,
            socketPath: String
        ): String {
            val shelley = cachedGenesis(node)
            require(host.id == node.hostId && magicString == magicFromGenesis(shelley.parsed) && socketPath == socket(host, node)) {
                "Wrong network or node socket"
            }
            val key = resolveNetworkKey(node, shelley)
            val entry = entries.computeIfAbsent(entryKey(key, node)) { Entry(key) }
            return synchronized(entry) {
                try {
                    val magicArgs = magicString.split(Regex("\\s+")).filter { it.isNotBlank() }
                    val socketArgs = socketPath.split(Regex("\\s+")).filter { it.isNotBlank() }
                    val connection = HostConnection(host, node)
                    val tipJson = try {
                        connection.commandArgs(listOf(host.cardanoCliPath, "latest", "query", "tip") + magicArgs + socketArgs + "--output-json")
                    } catch (_: Exception) {
                        connection.commandArgs(listOf(host.cardanoCliPath, "query", "tip") + magicArgs + socketArgs + "--output-json")
                    }
                    val tip =
                        requireNotNull(jsonMapper.readValue(tipJson, QueryTip::class.java)) {
                            "Node tip unavailable"
                        }
                    val era = tip.era?.lowercase()
                    require(era in setOf("byron", "shelley", "allegra", "mary", "alonzo", "babbage", "conway", "dijkstra")) { "Unknown node era" }
                    val generation = entry.evidence.generation + if (entry.evidence.era != era) 1 else 0
                    entry.evidence = EraEvidence(
                        key,
                        era,
                        "current",
                        "host:${host.id}/node:${node.id}",
                        tip.hash.takeIf { it.isNotBlank() }?.let { ChainPoint(tip.slot.toString(), it) },
                        Instant.now().toString(),
                        generation
                    )
                    requireNotNull(era)
                } catch (e: Exception) {
                    entry.evidence = entry.evidence.copy(freshness = "unavailable")
                    throw e
                }
            }
        }

        fun observeBlockEra(
            host: Host,
            node: Node,
            eraNumber: Int
        ) {
            val current = evidence(node)
            if (current.freshness != "current" || QueryTip(current.era.orEmpty()).eraNumber != eraNumber) {
                reestablishTarget(host, node)
            }
        }

        companion object {
            private val HEX_64_REGEX = Regex("[0-9a-fA-F]{64}")
        }
    }
