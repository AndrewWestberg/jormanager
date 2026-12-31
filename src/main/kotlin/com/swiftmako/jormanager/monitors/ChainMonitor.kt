package com.swiftmako.jormanager.monitors

import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.model.Config
import com.swiftmako.jormanager.model.GenesisByron
import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.monitors.utils.ChainRepositoryHelper.getChainBlocksForSyncStart
import com.swiftmako.jormanager.nodeclient.protocols.NetworkChainSession
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.GenesisLedgerDecoder
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.BlockFetchProtocol
import com.swiftmako.jormanager.nodeclient.protocols.blockfetch.LeiosFetchProtocol
import com.swiftmako.jormanager.nodeclient.protocols.chainsync.ChainSyncProtocol
import com.swiftmako.jormanager.nodeclient.protocols.handshake.HandshakeProtocol
import com.swiftmako.jormanager.nodeclient.protocols.handshake.HandshakeRefusedException
import com.swiftmako.jormanager.nodeclient.protocols.handshake.MsgProposeVersions
import com.swiftmako.jormanager.nodeclient.protocols.keepalive.KeepAliveProtocol
import com.swiftmako.jormanager.nodeclient.protocols.mux.Mux
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.ChainRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.services.ChainIngestionCoordinator
import com.swiftmako.jormanager.services.PooltoolService
import com.swiftmako.jormanager.utils.Blake2b
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.network.selector.ActorSelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.TypeOfService
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.connection
import kotlinx.coroutines.*
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Lazy
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper

@Component("chainMonitor")
@Lazy(false)
class ChainMonitor(
    private val chainRepository: ChainRepository,
    private val hostRepository: HostRepository,
    private val nodeRepository: NodeRepository,
    private val fileRepository: FileRepository,
    private val jsonMapper: JsonMapper,
    @param:Qualifier("lenientJsonMapper") private val lenientJsonMapper: JsonMapper,
    private val pooltoolService: PooltoolService,
    private val cardanoRepository: CardanoRepository,
    private val coordinator: ChainIngestionCoordinator,
    @param:Value("\${jormanager.chain.max-batch-size:256}")
    private val maxBatchSize: Int = 256,
    @param:Value("\${jormanager.chain.max-permits:512}")
    private val maxPermits: Int = 512,
) : SmartLifecycle {
    private val log = KotlinLogging.logger("ChainMonitor")
    private val lifecycle = ScopedJobMonitorLifecycle()

    override fun isAutoStartup() = lifecycle.isAutoStartup()

    override fun isRunning() = lifecycle.isRunning()

    override fun start() =
        lifecycle.start {
            val observers = mutableMapOf<String, Pair<Node, Job>>()
            try {
                while (isActive) {
                    try {
                        val nodes = nodeRepository.findAll().filter(Node::hasStandaloneProcess).sortedWith(Node.OBSERVER_PRIORITY)
                        val selected = linkedMapOf<String, Node>()
                        for (node in nodes) {
                            try {
                                selected.putIfAbsent(cardanoRepository.networkKey(node), node)
                            } catch (e: Exception) {
                                log.warn(e) { "Unable to identify network for node ${node.id}" }
                            }
                        }
                        for ((key, pair) in observers.toMap()) {
                            if (selected[key] != pair.first || !pair.second.isActive) {
                                pair.second.cancelAndJoin()
                                observers.remove(key)
                            }
                        }
                        for ((key, node) in selected) {
                            if (key !in observers) {
                                observers[key] =
                                    node to
                                    launch {
                                        coroutineScope {
                                            if (node.isDefault) {
                                                launch { observeDefaultHeaders(key, node) }
                                            }
                                            observe(key, node)
                                        }
                                    }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        log.error(e) { "Unable to enumerate chain observers" }
                    }
                    delay(10_000)
                }
            } finally {
                observers.values.forEach { it.second.cancel() }
            }
        }

    private suspend fun observeDefaultHeaders(
        key: String,
        node: Node,
    ) {
        var handshakeVersions = MsgProposeVersions.SUPPORTED_VERSIONS
        while (currentCoroutineContext().isActive) {
            var mux: Mux? = null
            var cancelled = false
            var retryImmediately = false
            val selector = ActorSelectorManager(currentCoroutineContext())
            try {
                val host = requireNotNull(hostRepository.findByIdOrNull(node.hostId))
                val genesis = requireNotNull(fileRepository.findByIdOrNull(node.genesisShelleyFileId))
                val shelley = requireNotNull(jsonMapper.readValue(genesis.content, GenesisShelley::class.java))
                val config = requireNotNull(fileRepository.findByIdOrNull(node.configFileId))
                val byronFile = requireNotNull(fileRepository.findByIdOrNull(node.genesisByronFileId))
                val byron = requireNotNull(jsonMapper.readValue(byronFile.content, GenesisByron::class.java))
                val epochSlots = Math.multiplyExact(byron.protocolConsts.k, 10L)
                require(epochSlots > 0)
                val genesisHash =
                    requireNotNull(lenientJsonMapper.readValue(config.content, Config::class.java))
                        .shelleyGenesisHash
                        .hexToByteArray()
                require(Blake2b.hash256(genesis.content.toByteArray(Charsets.UTF_8)).contentEquals(genesisHash)) { "Shelley genesis hash mismatch" }
                // Load intersection candidates before connecting so slow cold-start DB queries
                // cannot exceed cardano-node's post-handshake protocolIdleTimeout.
                val chainBlocks = getChainBlocksForSyncStart(chainRepository)
                aSocket(selector)
                    .tcp()
                    .connect(InetSocketAddress(host.dialAddress(node.listen), node.port)) {
                        noDelay = true
                        keepAlive = true
                        lingerSeconds = 0
                        typeOfService = TypeOfService.IPTOS_LOWDELAY
                    }.use { socket ->
                        val connectionMux = Mux(socket.connection())
                        mux = connectionMux
                        connectionMux.execute(HandshakeProtocol(requireNotNull(shelley.networkMagic), handshakeVersions))
                        // Handshake succeeded; restore full version list for future reconnects after in-place node upgrades.
                        handshakeVersions = MsgProposeVersions.SUPPORTED_VERSIONS
                        var executionFailure: Throwable? = null
                        try {
                            connectionMux.execute(
                                KeepAliveProtocol(),
                                ChainSyncProtocol(
                                    host = host,
                                    shelleyGenesisHash = genesisHash,
                                    chainBlocks = chainBlocks,
                                    chainRepository = chainRepository,
                                    isPooltool = false,
                                    pooltoolService = pooltoolService,
                                    pooltoolApiKey = "",
                                    poolId = "",
                                    headerOnly = true,
                                    byronEpochSlots = epochSlots,
                                ),
                            )
                        } catch (failure: Throwable) {
                            executionFailure = failure
                            throw failure
                        } finally {
                            try {
                                connectionMux.shutdownGracefully()
                            } catch (failure: Throwable) {
                                val original = executionFailure
                                if (original == null) throw failure
                                original.addSuppressed(failure)
                            }
                        }
                    }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } catch (e: HandshakeRefusedException) {
                currentCoroutineContext().ensureActive()
                val steppedDown = e.refuse.stepDownVersions(handshakeVersions)
                if (steppedDown != null) {
                    log.warn { "Peer refused NodeToNodeV_${e.refuse.failedVersion} decode for header sync on $key; retrying with $steppedDown" }
                    handshakeVersions = steppedDown
                    retryImmediately = true
                } else {
                    handshakeVersions = MsgProposeVersions.SUPPORTED_VERSIONS
                    log.warn(e) { "Header sync handshake failed for network $key" }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                handshakeVersions = MsgProposeVersions.SUPPORTED_VERSIONS
                log.warn(e) { "Header sync observer failed for network $key" }
            } finally {
                try {
                    try {
                        mux?.shutdownGracefully()
                    } finally {
                        selector.close()
                    }
                } catch (failure: Throwable) {
                    if (!cancelled) {
                        currentCoroutineContext().ensureActive()
                        throw failure
                    }
                }
            }
            if (!retryImmediately) {
                delay(10_000)
            }
        }
    }

    private suspend fun observe(
        key: String,
        node: Node
    ) {
        var handshakeVersions = MsgProposeVersions.SUPPORTED_VERSIONS
        while (currentCoroutineContext().isActive) {
            var mux: Mux? = null
            var session: NetworkChainSession? = null
            var cancelled = false
            var retryImmediately = false
            val selector = ActorSelectorManager(currentCoroutineContext())
            try {
                val host = requireNotNull(hostRepository.findByIdOrNull(node.hostId))
                val genesis = requireNotNull(fileRepository.findByIdOrNull(node.genesisShelleyFileId))
                val shelley = requireNotNull(jsonMapper.readValue(genesis.content, GenesisShelley::class.java))
                val config = requireNotNull(fileRepository.findByIdOrNull(node.configFileId))
                val byronFile = requireNotNull(fileRepository.findByIdOrNull(node.genesisByronFileId))
                val byron = requireNotNull(jsonMapper.readValue(byronFile.content, GenesisByron::class.java))
                val epochSlots = Math.multiplyExact(byron.protocolConsts.k, 10L)
                require(epochSlots > 0)
                session =
                    NetworkChainSession(
                        networkKey = key,
                        coordinator = coordinator,
                        defaultNetwork = node.isDefault,
                        generation = coordinator.beginSession(key),
                        byronEpochSlots = epochSlots,
                        maxPermits = maxPermits,
                        maxBatchSize = maxBatchSize,
                    )
                val configValues = lenientJsonMapper.readValue(config.content, Map::class.java)
                val byronGenesisHash = requireNotNull(configValues?.get("ByronGenesisHash") as? String) { "Byron genesis hash missing" }
                require(GenesisLedgerDecoder.verifyByronGenesisHash(byronFile.content, byronGenesisHash.hexToByteArray())) { "Byron genesis hash mismatch" }
                val byronMagic = when (configValues.get("RequiresNetworkMagic")) {
                    "RequiresNoMagic" -> null
                    "RequiresMagic" -> requireNotNull(shelley.networkMagic)
                    else -> throw IllegalArgumentException("Byron network magic policy missing or invalid")
                }
                val genesisOutputs = GenesisLedgerDecoder.byron(byronFile.content, byronMagic) +
                    if (!shelley.networkId.equals("mainnet", ignoreCase = true) &&
                        (configValues.get("TestShelleyHardForkAtEpoch") as? Number)?.toLong() == 0L
                    ) {
                        GenesisLedgerDecoder.shelley(genesis.content)
                    } else {
                        emptyList()
                    }
                val genesisHash =
                    requireNotNull(lenientJsonMapper.readValue(config.content, Config::class.java))
                        .shelleyGenesisHash
                        .hexToByteArray()
                require(Blake2b.hash256(genesis.content.toByteArray(Charsets.UTF_8)).contentEquals(genesisHash)) { "Shelley genesis hash mismatch" }
                coordinator.registerNetwork(key, byronGenesisHash.lowercase(), genesisOutputs)
                // Reestablish target metadata and load intersection points before connecting so slow
                // startup queries or remote checks cannot exceed cardano-node's post-handshake protocolIdleTimeout.
                cardanoRepository.reestablishTarget(host, node)
                val intersectionPoints = coordinator.intersectionPoints(key)
                aSocket(selector)
                    .tcp()
                    .connect(InetSocketAddress(host.dialAddress(node.listen), node.port)) {
                        noDelay = true
                        keepAlive = true
                        lingerSeconds = 0
                        typeOfService = TypeOfService.IPTOS_LOWDELAY
                    }.use { socket ->
                        val connectionMux = Mux(socket.connection())
                        mux = connectionMux
                        connectionMux.execute(HandshakeProtocol(requireNotNull(shelley.networkMagic), handshakeVersions))
                        // Handshake succeeded; restore full version list for future reconnects after in-place node upgrades.
                        handshakeVersions = MsgProposeVersions.SUPPORTED_VERSIONS
                        coroutineScope {
                            var executionFailure: Throwable? = null
                            try {
                                val active = requireNotNull(session)
                                val leios = LeiosFetchProtocol(isCurrent = active::isCurrentGeneration)
                                connectionMux.execute(
                                    KeepAliveProtocol(),
                                    ChainSyncProtocol(
                                        host,
                                        genesisHash,
                                        emptyList(),
                                        chainRepository,
                                        false,
                                        pooltoolService,
                                        "",
                                        "",
                                        active,
                                        node,
                                        cardanoRepository,
                                        intersectionPoints,
                                        persistChainHeaders = !node.isDefault,
                                    ),
                                    BlockFetchProtocol(active, leios, this, maxBatchSize = maxBatchSize),
                                    leios,
                                )
                            } catch (failure: Throwable) {
                                executionFailure = failure
                                throw failure
                            } finally {
                                try {
                                    connectionMux.shutdownGracefully()
                                } catch (failure: Throwable) {
                                    val original = executionFailure
                                    if (original == null) throw failure
                                    original.addSuppressed(failure)
                                }
                            }
                        }
                    }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } catch (e: HandshakeRefusedException) {
                currentCoroutineContext().ensureActive()
                val steppedDown = e.refuse.stepDownVersions(handshakeVersions)
                if (steppedDown != null) {
                    log.warn { "Peer refused NodeToNodeV_${e.refuse.failedVersion} decode for network $key; retrying with $steppedDown" }
                    handshakeVersions = steppedDown
                    retryImmediately = true
                } else {
                    handshakeVersions = MsgProposeVersions.SUPPORTED_VERSIONS
                    log.warn(e) { "Chain observer failed for network $key" }
                    try {
                        session?.let { coordinator.boundaryFailure(key, e.message ?: "Chain connection failed", it.generation) }
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        log.warn(failure) { "Unable to record chain failure" }
                    }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                handshakeVersions = MsgProposeVersions.SUPPORTED_VERSIONS
                log.warn(e) { "Chain observer failed for network $key" }
                try {
                    session?.let { coordinator.boundaryFailure(key, e.message ?: "Chain connection failed", it.generation) }
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    log.warn(failure) { "Unable to record chain failure" }
                }
            } finally {
                try {
                    try {
                        mux?.shutdownGracefully()
                    } finally {
                        try {
                            session?.close()
                        } finally {
                            selector.close()
                        }
                    }
                } catch (failure: Throwable) {
                    if (!cancelled) {
                        currentCoroutineContext().ensureActive()
                        throw failure
                    }
                }
            }
            if (!retryImmediately) {
                delay(10_000)
            }
        }
    }

    override fun stop(callback: Runnable) = lifecycle.stop(callback)

    override fun stop() = lifecycle.stop()
}
