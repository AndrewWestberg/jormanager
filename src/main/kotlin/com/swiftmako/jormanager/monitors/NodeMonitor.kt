package com.swiftmako.jormanager.monitors

import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.model.NodeStats
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.ChainRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.KeyInstallationRepository
import com.swiftmako.jormanager.repositories.LeiosKeyRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.PoolKeyObservationRepository
import com.swiftmako.jormanager.repositories.RelayRepository
import com.swiftmako.jormanager.services.LeiosNodeSummaryResolver
import com.swiftmako.jormanager.services.PoolStateParser
import com.swiftmako.jormanager.tracing.LeiosLiveTelemetryService
import com.swiftmako.jormanager.tracing.TracingDashboardSignalService
import java.io.IOException
import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.Channel.Factory.BUFFERED
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Lazy
import org.springframework.context.annotation.Scope
import org.springframework.data.repository.findByIdOrNull
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.stereotype.Component
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Component("nodeMonitor")
@Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
@Lazy(false)
class NodeMonitor
    @Autowired
    constructor(
        private val hostRepository: HostRepository,
        private val nodeRepository: NodeRepository,
        private val fileRepository: FileRepository,
        private val chainRepository: ChainRepository,
        private val cardanoRepository: CardanoRepository,
        private val webSocketTemplate: SimpMessagingTemplate,
        private val jsonMapper: JsonMapper,
        @param:Qualifier("nodesChannel") private val nodesChannel: MutableSharedFlow<Node>,
        @param:Qualifier("latestNodeStats") private val latestNodeStats: AtomicReference<NodeStats>,
        private val tracingDashboardSignalService: TracingDashboardSignalService,
        private val startupDelayMillis: Long = STARTUP_DELAY_MS,
        private val sampleIntervalMillis: Long = SAMPLE_INTERVAL_MS,
        private val publishDelayMillis: Long = PUBLISH_DELAY_MS,
        private val rawSnapshotMaxAge: Duration = Duration.ofSeconds(15),
        @param:Qualifier("kesPendingRestartNodeIds") private val kesPendingRestartNodeIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
        private val relayRepository: RelayRepository? = null,
        @param:Qualifier("leiosPendingRestartNodeIds") private val leiosPendingRestartNodeIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
        private val leiosKeyRepository: LeiosKeyRepository? = null,
        private val keyInstallationRepository: KeyInstallationRepository? = null,
        private val poolKeyObservationRepository: PoolKeyObservationRepository? = null,
        @param:Qualifier("configPendingRestartNodeIds") private val configPendingRestartNodeIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
        private val leiosLiveTelemetryService: LeiosLiveTelemetryService? = null,
    ) : SmartLifecycle,
        CoroutineScope {
        private val log by lazy { LoggerFactory.getLogger("NodeMonitor") }

        private val eventsChannel = Channel<NodeStats>(BUFFERED)
        private val mutex = Mutex()
        private val monitorJobMap: MutableMap<Long, Job> = mutableMapOf()
        private var nodeCollectorJob: Job? = null
        private var seedJob: Job? = null
        private val lifecycle =
            CoroutineMonitorLifecycle(
                monitorName = "NodeMonitor",
                beforeCancel = {
                    seedJob?.cancel()
                    nodeCollectorJob?.cancel()
                },
            )

        init {
            require(sampleIntervalMillis > 0) { "sampleIntervalMillis must be positive" }
            require(publishDelayMillis >= 0) { "publishDelayMillis cannot be negative" }
            require(startupDelayMillis >= 0) { "startupDelayMillis cannot be negative" }
        }

        override val coroutineContext: CoroutineContext
            get() = lifecycle.coroutineContext

        override fun isAutoStartup() = lifecycle.isAutoStartup()

        override fun isRunning() = lifecycle.isRunning()

        override fun start() {
            log.info("Starting NodeMonitor...")

            loadLedgerValuesIfNecessary()
            monitorNodes()
            seedNodes()
            collectAndGroupStats()
        }

        override fun stop(callback: Runnable) = lifecycle.stop(callback)

        override fun stop() = lifecycle.stop()

        /**
         * Load some values from ledger state into our db if they don't exist already
         */
        private fun loadLedgerValuesIfNecessary() {
            launch {
                try {
                    // core nodes that need updating from the ledger state
                    val coreNodes =
                        nodeRepository
                            .findAll()
                            .filter { !it.isDeleted && it.type != "relay" && (it.poolPledge == null || it.poolCost == null || it.poolMargin == null) }
                    if (coreNodes.isEmpty()) {
                        return@launch
                    }

                    nodeRepository.findDefault()?.let { defaultNode ->
                        fileRepository.findByIdOrNull(defaultNode.genesisShelleyFileId)?.let { genesisShelleyFile ->
                            val genesisShelley =
                                requireNotNull(jsonMapper.readValue(genesisShelleyFile.content, GenesisShelley::class.java))
                            val magicArgs =
                                if (genesisShelley.networkId.equals("testnet", ignoreCase = true)) {
                                    listOf("--testnet-magic", requireNotNull(genesisShelley.networkMagic).toString())
                                } else {
                                    listOf("--mainnet")
                                }
                            val magicString = magicArgs.joinToString(" ")
                            hostRepository.findByIdOrNull(defaultNode.hostId)?.let { defaultHost ->
                                val defaultHostConnection = HostConnection(defaultHost, defaultNode)
                                val socketFile = "${defaultHost.nodeHomePath}/${defaultNode.name}/db/socket"
                                val socketPath = "--socket-path $socketFile"
                                val era = cardanoRepository.getEra(defaultHost, defaultNode, magicString, socketPath)
                                val defaultNetworkKey = cardanoRepository.networkKey(defaultNode)
                                val poolStateReader = jsonMapper.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)

                                coreNodes
                                    .filter { !it.poolId.isNullOrBlank() && cardanoRepository.networkKey(it) == defaultNetworkKey }
                                    .forEach { coreNode ->
                                        val poolId = requireNotNull(coreNode.poolId)
                                        try {
                                            val rawPoolState =
                                                defaultHostConnection
                                                    .commandArgs(
                                                        listOf(
                                                            defaultHost.cardanoCliPath,
                                                            era,
                                                            "query",
                                                            "pool-state",
                                                            "--stake-pool-id",
                                                            poolId,
                                                        ) + magicArgs + listOf("--socket-path", socketFile, "--output-json"),
                                                    ).trim()
                                            val poolStateJson = poolStateReader.readTree(rawPoolState)
                                            if (PoolStateParser.isUnregistered(poolStateJson, poolId)) {
                                                log.debug("Pool ${coreNode.name} ($poolId) is not registered on chain; skipping ledger parameter backfill.")
                                                return@forEach
                                            }
                                            val effective = PoolStateParser.parseRegistered(poolStateJson, poolId).effectiveParams
                                            val pledge =
                                                parsePoolInteger(PoolStateParser.paramField(effective, "pledge", "spsPledge"))
                                                    ?: coreNode.poolPledge
                                            val cost =
                                                parsePoolInteger(PoolStateParser.paramField(effective, "cost", "spsCost"))
                                                    ?: coreNode.poolCost
                                            val margin =
                                                parsePoolMargin(PoolStateParser.paramField(effective, "margin", "spsMargin"))
                                                    ?: coreNode.poolMargin
                                            val updatedCoreNode =
                                                nodeRepository.save(
                                                    coreNode.copy(
                                                        poolPledge = pledge,
                                                        poolCost = cost,
                                                        poolMargin = margin,
                                                    )
                                                )
                                            log.warn("Updated ${updatedCoreNode.name} based on Pool State: pledge: ${updatedCoreNode.poolPledge}, cost: ${updatedCoreNode.poolCost}, margin: ${updatedCoreNode.poolMargin}")
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Throwable) {
                                            log.error("Error updating ${coreNode.name} pool parameters from pool-state!", e)
                                        }
                                    }
                            }
                        }
                    }
                } catch (e: Throwable) {
                    log.error("Error updating core node values from ledger!", e)
                }
            }
        }

        private fun parsePoolInteger(node: JsonNode): BigInteger? =
            when {
                node.isIntegralNumber -> node.bigIntegerValue()
                node.isString -> node.asString().trim().toBigIntegerOrNull()
                else -> null
            }

        private fun parsePoolMargin(node: JsonNode): String? =
            when {
                node.isNull || node.isMissingNode -> null
                node.isObject -> {
                    val numerator = parsePoolInteger(node.path("numerator")) ?: return null
                    val denominator = parsePoolInteger(node.path("denominator")) ?: return null
                    if (denominator == BigInteger.ZERO) {
                        null
                    } else {
                        BigDecimal(numerator)
                            .divide(BigDecimal(denominator), 6, RoundingMode.HALF_UP)
                            .stripTrailingZeros()
                            .toPlainString()
                    }
                }
                node.isNumber -> node.decimalValue().stripTrailingZeros().toPlainString()
                node.isString -> node.asString().trim().takeIf { it.isNotEmpty() }
                else -> null
            }

        private fun monitorNodes() {
            nodeCollectorJob =
                launch {
                    nodesChannel.collect { node ->
                        refreshNode(node)
                    }
                }
        }

        private fun seedNodes() {
            seedJob =
                launch {
                    nodeRepository.findAll().forEach { node ->
                        refreshNode(node)
                    }
                }
        }

        private suspend fun refreshNode(node: Node) {
            val nodeId = node.id ?: return
            if (node.kesPendingRestart) {
                kesPendingRestartNodeIds.add(nodeId)
            }

            mutex.withLock {
                val existingJob = monitorJobMap[nodeId]
                if (!shouldMonitorNode(node)) {
                    existingJob?.cancel()
                    monitorJobMap.remove(nodeId)
                    return
                }

                existingJob?.cancel()
                monitorJobMap[nodeId] =
                    launch {
                        monitorNode(nodeId)
                    }
            }
        }

        private suspend fun monitorNode(nodeId: Long) {
            if (startupDelayMillis > 0) {
                delay(startupDelayMillis)
            }

            var node = nodeRepository.findByIdOrNull(nodeId) ?: return
            if (!shouldMonitorNode(node)) {
                return
            }
            if (node.kesPendingRestart) {
                kesPendingRestartNodeIds.add(nodeId)
            }

            log.info("Start NodeMonitor for: ${node.name}")

            val genesisShelley = resolveGenesisShelley(node.genesisShelleyFileId)
            val epochLength = genesisShelley?.epochLength ?: DEFAULT_EPOCH_LENGTH
            val kesPeriodSeconds =
                genesisShelley
                    ?.let { it.slotLength * it.slotsPerKESPeriod }
                    ?.takeIf { it > 0L }
                    ?: DEFAULT_KES_PERIOD_SECONDS

            while (true) {
                val waitMillis = nextAlignedDelay(sampleIntervalMillis)
                val now = System.currentTimeMillis() + waitMillis
                try {
                    delay(waitMillis)
                    node = nodeRepository.findByIdOrNull(nodeId) ?: return
                    if (!shouldMonitorNode(node)) {
                        log.warn("Node deleted. Stop Monitoring...")
                        return
                    }
                    val nodeStats = loadNodeStats(node, now, epochLength, kesPeriodSeconds)
                    eventsChannel.send(nodeStats)
                    if (node.isDefault && nodeStats.blockHeight != null) {
                        latestNodeStats.set(nodeStats)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    eventsChannel.send(nullNodeStats(node, now, epochLength))
                    log.error("Error communicating with node-state endpoint!", e)
                } catch (e: Throwable) {
                    eventsChannel.send(nullNodeStats(node, now, epochLength))
                    log.error("Fatal node-state monitoring error for ${node.name}", e)
                }
            }
        }

        private suspend fun loadNodeStats(
            node: Node,
            timestamp: Long,
            epochLength: Long,
            kesPeriodSeconds: Long = DEFAULT_KES_PERIOD_SECONDS,
        ): NodeStats {
            if (hostRepository.findByIdOrNull(node.hostId) == null || node.tracingPort == null) {
                if (com.swiftmako.jormanager.tracing
                        .isTracingDebugEnabled()
                ) {
                    log.info("Tracing debug: loadNodeStats node=${node.name} returning nullNodeStats because host missing or tracingPort null")
                }
                return nullNodeStats(node, timestamp, epochLength)
            }

            val metrics = loadNodeStateMetrics(node, epochLength)
            if (com.swiftmako.jormanager.tracing
                    .isTracingDebugEnabled()
            ) {
                log.info("Tracing debug: loadNodeStats node=${node.name} metrics=$metrics epochLength=$epochLength")
            }
            return if (metrics != null && metrics.blockHeight > 0L) {
                val mergedLeios =
                    node.id?.let { id ->
                        leiosLiveTelemetryService?.mergeIntoNodeLeiosStats(id, metrics.leios)
                    } ?: metrics.leios
                val stats =
                    metrics
                        .copy(leios = mergedLeios)
                        .toNodeStats(
                            timestamp = timestamp,
                            nodeName = node.name,
                            color = node.color,
                            isDefault = node.isDefault,
                            epochLength = epochLength,
                        )
                if (node.type == "relay") {
                    stats.copy(remainingKESPeriods = null)
                } else {
                    clearPendingKesRestartIfAligned(node, stats.remainingKESPeriods, timestamp, kesPeriodSeconds)
                    stats
                }
            } else {
                if (com.swiftmako.jormanager.tracing
                        .isTracingDebugEnabled()
                ) {
                    log.info("Tracing debug: loadNodeStats node=${node.name} returning nullNodeStats because metrics=${metrics ?: "null"}")
                }
                nullNodeStats(node, timestamp, epochLength)
            }
        }

        private fun clearPendingKesRestartIfAligned(
            node: Node,
            liveRemainingPeriods: Int?,
            timestampMillis: Long,
            kesPeriodSeconds: Long,
        ) {
            val nodeId = node.id ?: return
            if (liveRemainingPeriods == null || kesPeriodSeconds <= 0L || kesPendingRestartNodeIds.isEmpty()) {
                return
            }

            val allActiveNodes = nodeRepository.findAll().filter { !it.isDeleted }
            val activeChildren = allActiveNodes.filter { it.parentId == nodeId }
            val candidateIds =
                buildSet {
                    add(nodeId)
                    activeChildren.mapNotNullTo(this) { it.id }
                }
            if (candidateIds.none { it in kesPendingRestartNodeIds }) {
                return
            }

            val positiveExpiries =
                buildList {
                    if (node.kesExpireTimeSec > 0L) add(node.kesExpireTimeSec)
                    activeChildren.forEach { child ->
                        if (child.kesExpireTimeSec > 0L) add(child.kesExpireTimeSec)
                    }
                }
            if (positiveExpiries.isEmpty()) {
                return
            }

            val effectiveExpireTimeSec = positiveExpiries.min()
            val nowSec = timestampMillis / 1000L
            val expectedPeriods =
                (effectiveExpireTimeSec - nowSec).coerceAtLeast(0L).toDouble() / kesPeriodSeconds.toDouble()
            if (expectedPeriods - liveRemainingPeriods.toDouble() <= KES_ALIGNMENT_TOLERANCE_PERIODS) {
                val removedAny = candidateIds.count { kesPendingRestartNodeIds.remove(it) } > 0
                if (removedAny) {
                    val relaysByNodeId = relayRepository?.findAll()?.groupBy { it.nodeId }.orEmpty()
                    val sortedActive = allActiveNodes.sortedBy { it.name }
                    val leiosSummaries =
                        LeiosNodeSummaryResolver.summarize(
                            activeNodes = sortedActive,
                            cardanoRepository = cardanoRepository,
                            leiosPendingRestartNodeIds = leiosPendingRestartNodeIds,
                            leiosKeyRepository = leiosKeyRepository,
                            keyInstallationRepository = keyInstallationRepository,
                            poolKeyObservationRepository = poolKeyObservationRepository,
                        )
                    val updatedNodes =
                        sortedActive.map { activeNode ->
                            val leiosSummary = activeNode.id?.let { leiosSummaries[it] }
                            activeNode.copy(
                                relays = activeNode.id?.let { relaysByNodeId[it] }.orEmpty(),
                                kesPendingRestart = activeNode.id != null && activeNode.id in kesPendingRestartNodeIds,
                                leiosPendingRestart = leiosSummary?.leiosPendingRestart ?: (activeNode.id != null && activeNode.id in leiosPendingRestartNodeIds),
                                configPendingRestart = activeNode.id != null && activeNode.id in configPendingRestartNodeIds,
                                leiosKeyStatus = leiosSummary?.leiosKeyStatus ?: activeNode.leiosKeyStatus,
                                scheduledRetirementEpoch = leiosSummary?.scheduledRetirementEpoch ?: activeNode.scheduledRetirementEpoch,
                            )
                        }
                    webSocketTemplate.convertAndSend(
                        "/topic/messages",
                        SocketResponse.Success(type = "nodes", data = updatedNodes),
                    )
                }
            }
        }

        private fun loadNodeStateMetrics(
            node: Node,
            epochLength: Long,
        ) = node.id?.let { nodeId ->
            tracingDashboardSignalService.loadSignals(nodeId, epochLength, rawSnapshotMaxAge)?.nodeStateMetrics
        }

        private fun resolveGenesisShelley(genesisShelleyFileId: Long): GenesisShelley? =
            fileRepository
                .findByIdOrNull(genesisShelleyFileId)
                ?.let { runCatching { jsonMapper.readValue(it.content, GenesisShelley::class.java) }.getOrNull() }

        private fun nullNodeStats(
            node: Node,
            timestamp: Long,
            epochLength: Long,
        ): NodeStats =
            NodeStats(
                isDefault = node.isDefault,
                timestamp = timestamp,
                nodeName = node.name,
                color = node.color,
                peers = null,
                incomingPeers = null,
                blockHeight = null,
                remainingKESPeriods = null,
                epoch = null,
                slot = null,
                slotInEpoch = null,
                txsProcessed = null,
                epochLength = epochLength,
            )

        private fun shouldMonitorNode(node: Node): Boolean = !node.isDeleted && node.type in setOf("core", "relay") && node.tracingPort != null

        private fun nextAlignedDelay(intervalMillis: Long): Long {
            val now = System.currentTimeMillis()
            val remainder = now % intervalMillis
            return if (remainder == 0L) intervalMillis else intervalMillis - remainder
        }

        private fun collectAndGroupStats() {
            val collectMutex = Mutex()
            val nodeStatEvents = mutableListOf<NodeStats>()
            launch {
                eventsChannel.consumeEach { nodeStats ->
                    collectMutex.withLock {
                        nodeStatEvents.add(nodeStats)
                    }
                }
            }

            launch {
                while (true) {
                    delay(nextAlignedDelay(sampleIntervalMillis) + publishDelayMillis)
                    collectMutex.withLock {
                        if (nodeStatEvents.isNotEmpty()) {
                            webSocketTemplate.convertAndSend(
                                "/topic/messages",
                                SocketResponse.Success(type = "nodestats", data = nodeStatEvents.toList())
                            )
                            nodeStatEvents.clear()
                        }
                    }
                }
            }
        }

        companion object {
            private const val DEFAULT_EPOCH_LENGTH = 432000L
            private const val DEFAULT_KES_PERIOD_SECONDS = 129600L
            private const val KES_ALIGNMENT_TOLERANCE_PERIODS = 1.5
            private const val STARTUP_DELAY_MS = 5000L
            private const val SAMPLE_INTERVAL_MS = 5000L
            private const val PUBLISH_DELAY_MS = 3000L
        }
    }
