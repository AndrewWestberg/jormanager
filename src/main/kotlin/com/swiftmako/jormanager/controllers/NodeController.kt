package com.swiftmako.jormanager.controllers

import tools.jackson.databind.JsonNode
import tools.jackson.databind.SerializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.InvalidSpendingPasswordException
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.CardanoNodeConfig
import com.swiftmako.jormanager.model.CardanoVersionComparator
import com.swiftmako.jormanager.model.CreateNodeRequest
import com.swiftmako.jormanager.model.GenesisByron
import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.model.NodeConfigApplyRequest
import com.swiftmako.jormanager.model.NodeConfigInspectRequest
import com.swiftmako.jormanager.model.NodeConfigValidateRequest
import com.swiftmako.jormanager.model.RotateKesRequest
import com.swiftmako.jormanager.model.TopologyApplyNodeResult
import com.swiftmako.jormanager.model.TopologyApplyRequest
import com.swiftmako.jormanager.model.TopologyApplyResult
import com.swiftmako.jormanager.model.TopologyFetchRequest
import com.swiftmako.jormanager.model.TopologySaveRequest
import com.swiftmako.jormanager.model.TopologySnapshotResponse
import com.swiftmako.jormanager.model.TopologyUpdatePublicAliasRequest
import com.swiftmako.jormanager.model.UpdateColorRequest
import com.swiftmako.jormanager.model.key.Key
import com.swiftmako.jormanager.model.metadata.pool.ExtendedMetadata
import com.swiftmako.jormanager.model.metadata.pool.Metadata
import com.swiftmako.jormanager.model.metadata.pool.About
import com.swiftmako.jormanager.model.metadata.pool.Company
import com.swiftmako.jormanager.model.metadata.pool.Info
import com.swiftmako.jormanager.model.metadata.pool.Itn
import com.swiftmako.jormanager.model.metadata.pool.Social
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.KeyInstallationRepository
import com.swiftmako.jormanager.repositories.LeiosKeyRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.PoolKeyObservationRepository
import com.swiftmako.jormanager.repositories.RelayRepository
import com.swiftmako.jormanager.services.CardanoConfigSchemaValidator
import com.swiftmako.jormanager.services.LeiosNodeSummaryResolver
import com.swiftmako.jormanager.services.MetadataService
import com.swiftmako.jormanager.services.NodeConfigCustomizationOptions
import com.swiftmako.jormanager.services.NodeConfigCustomizer
import com.swiftmako.jormanager.services.NodeConfigService
import com.swiftmako.jormanager.services.NodeConfigurationFiles
import com.swiftmako.jormanager.services.NodePreFlightValidationException
import com.swiftmako.jormanager.services.PoolDeploymentService
import com.swiftmako.jormanager.services.TopologyService
import com.swiftmako.jormanager.spring.config.Configuration
import com.swiftmako.jormanager.spring.config.JdkBackedRestClientBuilder
import com.swiftmako.jormanager.utils.CardanoNetworkEpochs
import com.swiftmako.jormanager.utils.Blake2b
import java.io.File
import java.io.IOException
import java.net.URI
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableSharedFlow
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.config.ConfigurableBeanFactory.SCOPE_SINGLETON
import org.springframework.context.annotation.Scope
import org.springframework.data.domain.Sort
import org.springframework.data.repository.findByIdOrNull
import org.springframework.http.HttpHeaders
import org.springframework.http.client.JdkClientHttpRequestFactory
import org.springframework.messaging.handler.annotation.MessageMapping
import org.springframework.messaging.handler.annotation.SendTo
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException

@Controller
@Scope(SCOPE_SINGLETON)
class NodeController
    @Autowired
    constructor(
        private val nodeRepository: NodeRepository,
        private val hostRepository: HostRepository,
        private val fileRepository: FileRepository,
        private val walletUtils: WalletUtils,
        private val webSocketTemplate: SimpMessagingTemplate,
        @param:Qualifier("nodesChannel") private val nodesChannel: MutableSharedFlow<Node>,
        private val metadataService: MetadataService,
        restClientBuilder: RestClient.Builder,
        @Qualifier("noRedirectRestClientBuilder")
        noRedirectRestClientBuilder: RestClient.Builder = Configuration.createNoRedirectRestClientBuilder(),
        private val jsonMapper: JsonMapper,
        private val cardanoRepository: CardanoRepository,
        private val nodeConfigurationFiles: NodeConfigurationFiles,
        private val relayRepository: RelayRepository,
        @param:Qualifier("kesPendingRestartNodeIds") private val kesPendingRestartNodeIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
        @param:Qualifier("topologyPendingReloadNodeIds") private val topologyPendingReloadNodeIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
        @param:Qualifier("leiosPendingRestartNodeIds") private val leiosPendingRestartNodeIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
        private val leiosKeyRepository: LeiosKeyRepository? = null,
        private val keyInstallationRepository: KeyInstallationRepository? = null,
        private val poolKeyObservationRepository: PoolKeyObservationRepository? = null,
        private val topologyService: TopologyService =
            TopologyService(
                nodeRepository = nodeRepository,
                hostRepository = hostRepository,
                fileRepository = fileRepository,
                relayRepository = relayRepository,
                walletUtils = walletUtils,
                nodeConfigurationFiles = nodeConfigurationFiles,
                jsonMapper = jsonMapper,
                topologyPendingReloadNodeIds = topologyPendingReloadNodeIds,
            ),
        @param:Qualifier("configPendingRestartNodeIds") private val configPendingRestartNodeIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
        private val nodeConfigCustomizer: NodeConfigCustomizer = NodeConfigCustomizer(),
        private val cardanoConfigSchemaValidator: CardanoConfigSchemaValidator? = null,
        private val nodeConfigService: NodeConfigService? = null,
        // @param:Value("\${jormanager.era}") private val eraString: String,
    ) {
        private val log by lazy { LoggerFactory.getLogger("NodeController") }
        internal var clock: Clock = Clock.systemUTC()
        private val objectMapper by lazy {
            JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build()
        }
        private val metadataHttpClient: RestClient =
            restClientBuilder
                .clone()
                .build()
        private val rationaleHttpClient: RestClient =
            noRedirectRestClientBuilder
                .clone()
                .also { builder ->
                    (builder as? JdkBackedRestClientBuilder)?.httpClient?.let { httpClient ->
                        builder.requestFactory(
                            JdkClientHttpRequestFactory(httpClient).apply {
                                setReadTimeout(Duration.ofSeconds(Configuration.DEFAULT_HTTP_TIMEOUT_SECONDS))
                                enableCompression(false)
                            },
                        )
                    }
                }.build()
        private val rationaleUrlPattern =
            Regex("""https://cardanostakehouse\.com/(?:[A-Za-z0-9._~/-]|%[0-9A-Fa-f]{2})+""")

        fun activeNodesWithRelays(): List<Node> {
            val nodes = nodeRepository.findAll(Sort.by(Sort.Direction.ASC, "name")).filter { !it.isDeleted }
            if (nodes.isEmpty()) return emptyList()
            val relaysByNodeId = relayRepository.findAll().groupBy { it.nodeId }
            val leiosSummaries =
                LeiosNodeSummaryResolver.summarize(
                    activeNodes = nodes,
                    cardanoRepository = cardanoRepository,
                    leiosPendingRestartNodeIds = leiosPendingRestartNodeIds,
                    leiosKeyRepository = leiosKeyRepository,
                    keyInstallationRepository = keyInstallationRepository,
                    poolKeyObservationRepository = poolKeyObservationRepository,
                )
            return nodes.map { node ->
                val isPending =
                    node.kesPendingRestart ||
                        (node.id != null && node.id in kesPendingRestartNodeIds)
                val isTopologyDirty =
                    node.topologyPendingReload ||
                        (node.id != null && node.id in topologyPendingReloadNodeIds)
                val isConfigPending =
                    node.configPendingRestart ||
                        (node.id != null && node.id in configPendingRestartNodeIds)
                val leiosSummary = node.id?.let { leiosSummaries[it] }
                node.copy(
                    relays = node.id?.let { relaysByNodeId[it] }.orEmpty(),
                    kesPendingRestart = isPending,
                    topologyPendingReload = isTopologyDirty,
                    leiosPendingRestart = leiosSummary?.leiosPendingRestart ?: (node.leiosPendingRestart || (node.id != null && node.id in leiosPendingRestartNodeIds)),
                    configPendingRestart = isConfigPending,
                    leiosKeyStatus = leiosSummary?.leiosKeyStatus ?: node.leiosKeyStatus,
                    scheduledRetirementEpoch = leiosSummary?.scheduledRetirementEpoch ?: node.scheduledRetirementEpoch,
                )
            }
        }

        @MessageMapping("/nodes")
        @SendTo("/topic/messages")
        fun getNodes(): SocketResponse<List<Node>> = SocketResponse.Success(type = "nodes", data = activeNodesWithRelays())

        @MessageMapping("/restartnode")
        @SendTo("/topic/messages")
        @Synchronized
        fun restartNode(nodeId: Long): SocketResponse<String> =
            try {
                val node = nodeRepository.findByIdOrNull(nodeId) ?: throw IllegalArgumentException("Node not found!")
                require(!node.isDeleted) { "Node not found!" }
                require(node.hasStandaloneProcess) {
                    "Child pool shares its parent core node process; restart the parent core node instead."
                }
                val host = hostRepository.findByIdOrNull(node.hostId) ?: throw IllegalArgumentException("Host not found!")
                val hostConnection = HostConnection(host)
                if (!hostConnection.hasSystemd) {
                    throw IllegalAccessError("This node does not support automatic restart.")
                }
                val unitName = "${node.name}-node.service"

                fun currentMainPid(): Long? =
                    hostConnection
                        .commandArgs(listOf("systemctl", "show", "--property", "MainPID", "--value", unitName))
                        .trim()
                        .toLongOrNull()
                        ?.takeIf { it > 1L }

                val pid = currentMainPid() ?: throw IllegalStateException("Node service $unitName is not currently running.")
                hostConnection.commandArgs(listOf("kill", "-INT", pid.toString()))
                for (signal in listOf("-TERM", "-KILL")) {
                    Thread.sleep(1_000)
                    if (currentMainPid() != pid) break
                    try {
                        hostConnection.commandArgs(listOf("kill", signal, pid.toString()))
                    } catch (t: Throwable) {
                        log.debug("kill command error!", t)
                    }
                }
                topologyPendingReloadNodeIds.remove(nodeId)
                val clearedLeiosIds =
                    buildList {
                        add(nodeId)
                        runCatching { nodeRepository.findByParentId(nodeId) }
                            .getOrDefault(emptyList())
                            .mapNotNull { it.id }
                            .forEach(::add)
                    }
                val removedLeios = clearedLeiosIds.count { leiosPendingRestartNodeIds.remove(it) } > 0
                val removedConfig = clearedLeiosIds.count { configPendingRestartNodeIds.remove(it) } > 0
                if (removedLeios || removedConfig) {
                    webSocketTemplate.convertAndSend(
                        "/topic/messages",
                        SocketResponse.Success("nodes", activeNodesWithRelays()),
                    )
                }
                SocketResponse.Success(type = "restartnode", data = "triggered")
            } catch (e: Throwable) {
                log.error("Error Restarting Node!", e)
                SocketResponse.Error(type = "restartnode", exception = e)
            }

        @MessageMapping("/node/config/inspect")
        @SendTo("/topic/messages")
        fun inspectNodeConfig(request: NodeConfigInspectRequest): SocketResponse<com.swiftmako.jormanager.model.NodeConfigInspectResponse> =
            try {
                val service =
                    requireNotNull(nodeConfigService) {
                        "Node config management service is unavailable"
                    }
                SocketResponse.Success(type = "node_config_inspect", data = service.inspect(request))
            } catch (e: Throwable) {
                log.error("Error inspecting node config!", e)
                SocketResponse.Error(
                    type = "node_config_inspect",
                    exception =
                        SocketResponse.PublicFailure(
                            code = "NODE_CONFIG_INSPECT_FAILED",
                            message = e.message ?: "Failed to inspect node configuration",
                            operation = "node_config_inspect",
                            retryDisposition = "retry",
                            requestId = request.requestId,
                            target = "node:${request.nodeId}",
                        ),
                )
            }

        @MessageMapping("/node/config/validate")
        @SendTo("/topic/messages")
        fun validateNodeConfig(request: NodeConfigValidateRequest): SocketResponse<com.swiftmako.jormanager.model.NodeConfigValidateResponse> =
            try {
                val service =
                    requireNotNull(nodeConfigService) {
                        "Node config management service is unavailable"
                    }
                SocketResponse.Success(type = "node_config_validate", data = service.validate(request))
            } catch (e: Throwable) {
                log.error("Error validating node config!", e)
                SocketResponse.Error(
                    type = "node_config_validate",
                    exception =
                        SocketResponse.PublicFailure(
                            code = "NODE_CONFIG_VALIDATE_FAILED",
                            message = e.message ?: "Failed to validate node configuration",
                            operation = "node_config_validate",
                            retryDisposition = "retry",
                            requestId = request.requestId,
                            target = "node:${request.nodeId}",
                        ),
                )
            }

        @MessageMapping("/node/config/apply")
        @Synchronized
        fun applyNodeConfig(request: NodeConfigApplyRequest) {
            try {
                val service =
                    requireNotNull(nodeConfigService) {
                        "Node config management service is unavailable"
                    }
                val result = service.apply(request)
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(type = "nodes", data = activeNodesWithRelays()),
                )
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(type = "node_config_apply", data = result),
                )
            } catch (e: Throwable) {
                log.error("Error applying node config!", e)
                val isAuthError =
                    e is InvalidSpendingPasswordException ||
                        e.message?.contains("Invalid spending password", ignoreCase = true) == true
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Error(
                        type = "node_config_apply",
                        exception =
                            SocketResponse.PublicFailure(
                                code = if (isAuthError) "UNAUTHORIZED" else "NODE_CONFIG_APPLY_FAILED",
                                message = e.message ?: "Failed to apply node configuration",
                                operation = "node_config_apply",
                                retryDisposition = if (isAuthError) "none" else "retry",
                                requestId = request.requestId,
                                target = "node:${request.nodeId}",
                            ),
                    ),
                )
            }
        }

        @MessageMapping("/topology")
        @SendTo("/topic/messages")
        fun fetchTopology(request: TopologyFetchRequest): SocketResponse<TopologySnapshotResponse> =
            try {
                UUID.fromString(request.requestId)
                val snapshots = topologyService.fetchSnapshots(request.nodeId)
                SocketResponse.Success(
                    type = "topology_snapshot",
                    data = TopologySnapshotResponse(requestId = request.requestId, nodes = snapshots),
                )
            } catch (e: Throwable) {
                log.error("Error fetching topology snapshot!", e)
                SocketResponse.Error(
                    type = "topology_snapshot",
                    exception =
                        SocketResponse.PublicFailure(
                            code = "TOPOLOGY_FETCH_FAILED",
                            message = e.message ?: "Failed to fetch node topology",
                            operation = "topology_snapshot",
                            retryDisposition = "retry",
                            requestId = request.requestId,
                            target = request.nodeId?.let { "node:$it" } ?: "topology",
                        ),
                )
            }

        @MessageMapping("/topology/save")
        fun saveTopology(request: TopologySaveRequest) {
            try {
                val result = topologyService.saveTopology(request)
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(type = "nodes", data = activeNodesWithRelays()),
                )
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(type = "topology_saved", data = result),
                )
            } catch (e: Throwable) {
                log.error("Error saving topology.json!", e)
                val code =
                    if (e.message?.contains("spending password", ignoreCase = true) == true) {
                        "UNAUTHORIZED"
                    } else {
                        "TOPOLOGY_SAVE_FAILED"
                    }
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Error(
                        type = "topology_saved",
                        exception =
                            SocketResponse.PublicFailure(
                                code = code,
                                message = e.message ?: "Failed to save topology.json",
                                operation = "topology_saved",
                                retryDisposition = "retry",
                                requestId = request.requestId,
                                target = "node:${request.nodeId}",
                            ),
                    ),
                )
            }
        }

        @MessageMapping("/topology/public-alias")
        fun updateTopologyPublicAlias(request: TopologyUpdatePublicAliasRequest) {
            try {
                val result = topologyService.updatePublicAlias(request)
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(type = "nodes", data = activeNodesWithRelays()),
                )
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(type = "topology_public_alias_updated", data = result),
                )
            } catch (e: Throwable) {
                log.error("Error updating topology public alias!", e)
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Error(
                        type = "topology_public_alias_updated",
                        exception =
                            SocketResponse.PublicFailure(
                                code = "TOPOLOGY_ALIAS_UPDATE_FAILED",
                                message = e.message ?: "Failed to update node public alias",
                                operation = "topology_public_alias_updated",
                                retryDisposition = "retry",
                                requestId = request.requestId,
                                target = "node:${request.nodeId}",
                            ),
                    ),
                )
            }
        }

        @MessageMapping("/topology/apply")
        @Synchronized
        fun applyTopologyChanges(request: TopologyApplyRequest) {
            try {
                UUID.fromString(request.requestId)
                require(walletUtils.isValidSpendingPassword(request.spendingPassword)) { "Invalid spending password!" }
                val targetIds =
                    request.nodeIds
                        ?.distinct()
                        ?.takeIf { it.isNotEmpty() }
                        ?: topologyPendingReloadNodeIds.toList().sorted()
                require(targetIds.isNotEmpty()) { "No pending nodes to reload." }

                val results =
                    targetIds.map { nodeId ->
                        val node = nodeRepository.findByIdOrNull(nodeId)
                        if (node == null || node.isDeleted) {
                            return@map TopologyApplyNodeResult(
                                nodeId = nodeId,
                                nodeName = "node-$nodeId",
                                reloaded = false,
                                error = "Node not found!",
                            )
                        }
                        if (!node.hasStandaloneProcess) {
                            return@map TopologyApplyNodeResult(
                                nodeId = nodeId,
                                nodeName = node.name,
                                reloaded = false,
                                error = "Child pool shares its parent core node process; reload the parent core node instead.",
                            )
                        }
                        val host = hostRepository.findByIdOrNull(node.hostId)
                        if (host == null) {
                            return@map TopologyApplyNodeResult(
                                nodeId = nodeId,
                                nodeName = node.name,
                                reloaded = false,
                                error = "Host not found!",
                            )
                        }
                        try {
                            val hostConnection = HostConnection(host, node)
                            if (!hostConnection.hasSystemd) {
                                throw IllegalStateException("This node does not support automatic SIGHUP reload without systemd.")
                            }
                            val unitName = "${node.name}-node.service"

                            fun currentMainPid(): Long? =
                                hostConnection
                                    .commandArgs(listOf("systemctl", "show", "--property", "MainPID", "--value", unitName))
                                    .trim()
                                    .toLongOrNull()
                                    ?.takeIf { it > 1L }

                            val pid =
                                currentMainPid()
                                    ?: throw IllegalStateException("Node service $unitName is not currently running.")
                            hostConnection.commandArgs(listOf("kill", "-HUP", pid.toString()))
                            val postPid = currentMainPid()
                            if (postPid != pid) {
                                throw IllegalStateException(
                                    "Node service $unitName PID changed or exited after SIGHUP (was $pid, now ${postPid ?: "stopped"}).",
                                )
                            }
                            topologyPendingReloadNodeIds.remove(nodeId)
                            TopologyApplyNodeResult(
                                nodeId = nodeId,
                                nodeName = node.name,
                                reloaded = true,
                                pid = pid,
                            )
                        } catch (e: Throwable) {
                            log.error("Error applying topology SIGHUP to node ${node.name}!", e)
                            TopologyApplyNodeResult(
                                nodeId = nodeId,
                                nodeName = node.name,
                                reloaded = false,
                                error = e.message ?: "Failed to send SIGHUP",
                            )
                        }
                    }

                val succeeded = results.count { it.reloaded }
                val failed = results.size - succeeded
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(type = "nodes", data = activeNodesWithRelays()),
                )
                val summaryMessage =
                    when {
                        failed == 0 -> "Sent SIGHUP to $succeeded ${if (succeeded == 1) "node" else "nodes"}; topology reloaded without restart."
                        succeeded == 0 -> "Failed to reload topology for $failed ${if (failed == 1) "node" else "nodes"}."
                        else -> "Reloaded $succeeded ${if (succeeded == 1) "node" else "nodes"}; $failed failed and remain Dirty."
                    }
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(
                        type = "topology_applied",
                        data =
                            TopologyApplyResult(
                                requestId = request.requestId,
                                results = results,
                                message = summaryMessage,
                            ),
                    ),
                )
            } catch (e: Throwable) {
                log.error("Error applying topology changes!", e)
                val code =
                    if (e.message?.contains("spending password", ignoreCase = true) == true) {
                        "UNAUTHORIZED"
                    } else {
                        "TOPOLOGY_APPLY_FAILED"
                    }
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Error(
                        type = "topology_applied",
                        exception =
                            SocketResponse.PublicFailure(
                                code = code,
                                message = e.message ?: "Failed to apply topology changes",
                                operation = "topology_applied",
                                retryDisposition = "retry",
                                requestId = request.requestId,
                                target = "topology",
                            ),
                    ),
                )
            }
        }

        @MessageMapping("/updatenodecolor")
        @Transactional
        fun updateNodeColor(request: UpdateColorRequest) {
            try {
                val node = nodeRepository.findByIdOrNull(request.id) ?: throw IllegalArgumentException("Node not found!")
                nodeRepository.save(node.copy(color = request.color))

                // send all to the client for ui updates
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(type = "nodes", data = activeNodesWithRelays())
                )

                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success("updatenodecolor", "Updated successfully!")
                )
            } catch (e: Throwable) {
                log.error("Error Updating Node color!", e)
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Error(type = "updatenodecolor", exception = e)
                )
                // rethrow so db transaction is rolled back
                throw RuntimeException(e)
            }
        }

        @Transactional
        fun createNode(input: CreateNodeRequest) {
            var writing = false
            var cleanupConnection: HostConnection? = null
            var cleanupFolder: String? = null
            var cleanupServiceName: String? = null
            try {
                UUID.fromString(input.requestId)
                require(input.type == NODE_TYPE_RELAY) { "Producer creation uses pool setup" }
                if (!walletUtils.isValidSpendingPassword(input.spendingPassword)) {
                    throw InvalidSpendingPasswordException()
                }
                require(input.enableTracingListener) { "Tracing listener must be enabled!" }
                require(input.name.matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]*"))) { "Invalid node name" }
                require(input.processorThreads > 0 && input.port in 1..65535) { "Invalid threads or port" }
                require(
                    listOfNotNull(input.listen, input.prometheusListen, input.tracingListen).all {
                        it.matches(Regex("[A-Za-z0-9.:-]+"))
                    }
                ) { "Invalid listen address" }
                val assets = nodeConfigurationFiles.resolve(input)
                val topology = nodeConfigurationFiles.renderTopology(assets)
                val host = hostRepository.findByIdOrNull(input.hostId)
                    ?: throw IOException("Invalid HostId: ${input.hostId}")

                fun safePath(path: String) {
                    require(
                        path.matches(Regex("[A-Za-z0-9_./-]+")) && !path.startsWith("-") &&
                            !path.split('/').contains("..")
                    ) { "Invalid host path" }
                }
                safePath(host.nodeHomePath)
                safePath(host.cardanoNodePath)
                safePath(host.cardanoCliPath)
                val nodeFolder = "${host.nodeHomePath}${File.separator}${input.name}"
                val tracingListen = input.tracingListen ?: if (host.isRemote) "0.0.0.0" else "127.0.0.1"
                val hostConnection = HostConnection(host)
                hostConnection.sudoCommand("pwd", input.sudoPassword)
                val selectedConfig = CardanoNodeConfig.parse(assets.getValue("config.json").toString(Charsets.UTF_8))
                verifyNewNodeHostVersion(host, hostConnection, selectedConfig.minNodeVersion, input.overrideNodeVersionWarning)
                require(!hostConnection.commandFileExists(nodeFolder)) { "Node directory already exists" }
                require(!hostConnection.commandFileExists("/etc/systemd/system/${input.name}-node.service")) {
                    "Node service already exists"
                }
                require(!isPortUsed(hostConnection, input.port)) { "The selected node port is unavailable" }
                val promPort = allocatePrometheusPort(input.hostId, hostConnection)
                require(promPort in 1..65535 && promPort != input.port) { "Prometheus and node ports conflict" }
                val tracingPort = allocateTracingPort(promPort) { it == input.port || isPortUsed(hostConnection, it) }
                require(tracingPort in 1..65535) { "Tracing port is unavailable" }
                val config =
                    renderManagedConfig(
                        assets.getValue("config.json").toString(Charsets.UTF_8),
                        input.type,
                        "4",
                        true,
                        input.prometheusListen,
                        promPort,
                        input.consensusMode,
                    )
                validateRenderedConfigOnline(config)

                writing = true
                cleanupConnection = hostConnection
                cleanupFolder = nodeFolder
                cleanupServiceName = "${input.name}-node.service"
                createNodeFolders(hostConnection, nodeFolder)
                assets.filterKeys { it != "config.json" && it != "topology.json" }.forEach { (name, bytes) ->
                    hostConnection.commandWriteFile("$nodeFolder/$name", bytes.toString(Charsets.UTF_8))
                }
                hostConnection.commandWriteFile("$nodeFolder/config.json", config)
                hostConnection.commandWriteFile("$nodeFolder/topology.json", topology)
                assets.filterKeys { it != "config.json" && it != "topology.json" }.forEach { (name, bytes) ->
                    require(hostConnection.commandReadFile("$nodeFolder/$name") == bytes.toString(Charsets.UTF_8)) {
                        "Installed $name does not match its validated selection"
                    }
                }
                require(hostConnection.commandReadFile("$nodeFolder/config.json") == config) { "Installed config differs from selection" }
                require(hostConnection.commandReadFile("$nodeFolder/topology.json") == topology) { "Installed topology differs from selection" }
                createEnvFile(hostConnection, input.type, input.name, nodeFolder, input.listen, input.port, tracingListen, tracingPort)
                createSystemdFile(input, input.type, host, hostConnection, input.name, input.processorThreads, tracingListen, tracingPort)
                createManualStartupScripts(input, input.type, host, hostConnection, tracingListen, tracingPort)

                if (input.isDefault) {
                    nodeRepository.findDefault()?.let { nodeRepository.save(it.copy(isDefault = false)) }
                }
                val savedNode = nodeRepository.save(
                    Node(
                        hostId = host.id!!,
                        color = input.color,
                        type = input.type,
                        processorThreads = input.processorThreads,
                        name = input.name,
                        listen = input.listen,
                        port = input.port,
                        promPort = promPort,
                        tracingHost = tracingListen,
                        tracingPort = tracingPort,
                        isDefault = input.isDefault,
                        genesisByronFileId = input.genesisByronFileId,
                        genesisShelleyFileId = input.genesisShelleyFileId,
                        genesisAlonzoFileId = input.genesisAlonzoFileId,
                        genesisConwayFileId = input.genesisConwayFileId,
                        genesisDijkstraFileId = input.genesisDijkstraFileId,
                        configFileId = input.configFileId,
                        topologyFileId = input.topologyFileId,
                        peerSnapshotFileId = input.peerSnapshotFileId,
                    )
                )
                nodesChannel.tryEmit(savedNode)
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(type = "nodes", data = activeNodesWithRelays())
                )
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(
                        "createnode",
                        com.swiftmako.jormanager.model
                            .CreateNodeResult(input.requestId, requireNotNull(savedNode.id), "${input.name} created successfully!")
                    )
                )
            } catch (e: Throwable) {
                log.error("Error Creating Node!", e)
                if (writing && cleanupConnection != null) {
                    if (cleanupConnection.hasSystemd && cleanupServiceName != null) {
                        runBestEffort { cleanupConnection.sudoCommand(listOf("systemctl", "stop", cleanupServiceName), input.sudoPassword) }
                        runBestEffort { cleanupConnection.sudoCommand(listOf("systemctl", "disable", cleanupServiceName), input.sudoPassword) }
                        runBestEffort { cleanupConnection.sudoCommand(listOf("rm", "-f", "/etc/systemd/system/$cleanupServiceName"), input.sudoPassword) }
                        runBestEffort { cleanupConnection.sudoCommand(listOf("systemctl", "daemon-reload"), input.sudoPassword) }
                    }
                    if (cleanupFolder != null) {
                        runBestEffort { cleanupConnection.commandArgs(listOf("rm", "-rf", cleanupFolder)) }
                    }
                }
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.errorOrInvalidPassword("createnode", e, input.requestId) {
                        val preFlightMessage =
                            (e as? NodePreFlightValidationException)?.message
                                ?: (e.cause as? NodePreFlightValidationException)?.message
                        SocketResponse.PublicFailure(
                            "NODE_CREATION_FAILED",
                            when {
                                writing -> "Node setup failed; host changes were rolled back."
                                preFlightMessage != null -> preFlightMessage
                                else -> "Node setup validation failed."
                            },
                            "createnode",
                            "retry",
                            input.requestId
                        )
                    }
                )
                throw RuntimeException(e)
            }
        }

        @MessageMapping("/rotatekes")
        @Transactional
        fun rotateKes(request: RotateKesRequest) {
            try {
                if (!walletUtils.isValidSpendingPassword(request.spendingPassword)) {
                    throw InvalidSpendingPasswordException()
                }
                val node = nodeRepository.findByIdOrNull(request.id) ?: throw IOException("Invalid node id: ${request.id}")
                require(!node.isDeleted && node.type in setOf(NODE_TYPE_CORE, NODE_TYPE_POOL)) {
                    "KES rotation requires an active core or pool node!"
                }
                val defaultNode = nodeRepository.findDefault() ?: throw IOException("Default node not found!")
                require(!defaultNode.isDeleted && cardanoRepository.networkKey(node) == cardanoRepository.networkKey(defaultNode)) {
                    "Node and default node are on different networks!"
                }
                val genesisFile =
                    fileRepository.findByIdOrNull(node.genesisShelleyFileId)
                        ?: throw IOException("Genesis shelley not found!")
                val genesisShelley = requireNotNull(jsonMapper.readValue(genesisFile.content, GenesisShelley::class.java))
                val byronToShelleyEpochs = CardanoNetworkEpochs.byronToShelleyEpochs(genesisShelley)
                val magicString =
                    if (genesisShelley.networkId.equals("testnet", ignoreCase = true)) {
                        "--testnet-magic ${genesisShelley.networkMagic}"
                    } else {
                        "--mainnet"
                    }

                val genesisByronFile =
                    fileRepository.findByIdOrNull(node.genesisByronFileId)
                        ?: throw IOException("Genesis byron not found!")
                val genesisByron = requireNotNull(jsonMapper.readValue(genesisByronFile.content, GenesisByron::class.java))

                val defaultHost =
                    hostRepository.findByIdOrNull(defaultNode.hostId)
                        ?: throw IOException("Default host not found!")
                val defaultHostConnection = HostConnection(defaultHost, defaultNode)
                val host = hostRepository.findByIdOrNull(node.hostId) ?: throw IOException("Host not found!")
                val hostConnection = HostConnection(host, node)
                try {
                    hostConnection.bashCommand("echo 'SSH connectivity verified'", 5L)
                } catch (e: Exception) {
                    throw IOException("Pre-flight check failed: Remote host is unreachable.", e)
                }
                val socketPath = "--socket-path ${defaultHost.nodeHomePath}/${defaultNode.name}/db/socket"
                val prefix = "/tmp/jormanager-kes-${UUID.randomUUID()}"
                val coldSkeyPath = "$prefix.node.skey"
                val counterPath = "$prefix.node.counter"
                val kesSkeyPath = "$prefix.kes.skey"
                val kesVkeyPath = "$prefix.kes.vkey"
                val opcertPath = "$prefix.node.opcert"
                try {
                    val era = cardanoRepository.getEra(defaultHost, defaultNode, magicString, socketPath)
                    // fetch cold keys and vrf
                    val coreSKeyContent =
                        fileRepository.findByIdOrNull(node.coreSKeyId)?.let { coreSKey ->
                            walletUtils.getSKeyContent(coreSKey, request.spendingPassword)
                        } ?: throw IOException("Could not find core skey!")
                    defaultHostConnection.commandWriteSecret(coldSkeyPath, coreSKeyContent)
                    val coreCounter =
                        fileRepository.findByIdOrNull(node.coreCounterId)
                            ?: throw IOException("Could not find core counter!")
                    defaultHostConnection.commandWriteFile(
                        counterPath,
                        coreCounter.content
                    )
                    val vrfSKeyContent =
                        fileRepository.findByIdOrNull(node.vrfSKeyId)?.let { vrfSKey ->
                            walletUtils.getSKeyContent(vrfSKey, request.spendingPassword)
                        } ?: throw IOException("Could not find vrf skey!")

                    // generate new KES keys
                    defaultHostConnection.command(
                        "${defaultHost.cardanoCliPath} $era node key-gen-KES --verification-key-file $kesVkeyPath --signing-key-file $kesSkeyPath"
                    )
                    defaultHostConnection.commandArgs(listOf("chmod", "600", kesSkeyPath))
                    val kesSKeyContent = defaultHostConnection.commandReadFile(kesSkeyPath)
                    val kesVKeyContent = defaultHostConnection.commandReadFile(kesVkeyPath)
                    val kesSKey =
                        com.swiftmako.jormanager.entities.File(
                            name = "${node.name}.kes.skey",
                            content =
                                walletUtils.encryptSKeyContent(
                                    kesSKeyContent,
                                    request.spendingPassword
                                )
                        )
                    fileRepository.findByIdOrNull(node.kesSKeyId)?.let { oldKesSkey ->
                        fileRepository.save(oldKesSkey.copy(name = "${oldKesSkey.name}-${System.currentTimeMillis()}"))
                    }
                    val kesVKey =
                        com.swiftmako.jormanager.entities.File(
                            name = "${node.name}.kes.vkey",
                            content = kesVKeyContent
                        )
                    fileRepository.findByIdOrNull(node.kesVKeyId)?.let { oldKesVkey ->
                        fileRepository.save(oldKesVkey.copy(name = "${oldKesVkey.name}-${System.currentTimeMillis()}"))
                    }
                    val kesSKeyId = fileRepository.save(kesSKey).id!!
                    val kesVKeyId = fileRepository.save(kesVKey).id!!

                    // calculate current kes period from observed chain tip slot (with pure java.time fallback)
                    val currentTimeSec = clock.instant().epochSecond
                    val slotsPerKESPeriod = genesisShelley.slotsPerKESPeriod
                    val observedSlot =
                        runCatching {
                            cardanoRepository
                                .evidence(defaultNode)
                                .observedPoint
                                ?.slot
                                ?.toLongOrNull()
                        }.getOrNull()
                    val currentSlot =
                        observedSlot ?: run {
                            val slotLength = maxOf(1L, genesisShelley.slotLength)
                            val epochLength = genesisShelley.epochLength
                            val startTimeSec = Instant.parse(genesisShelley.systemStart).epochSecond
                            val transTimeEnd = startTimeSec + (byronToShelleyEpochs * epochLength)
                            val transSlots = (byronToShelleyEpochs * epochLength) / 20L
                            if (currentTimeSec < transTimeEnd) {
                                (currentTimeSec - startTimeSec) / 20L
                            } else {
                                transSlots + ((currentTimeSec - transTimeEnd) / slotLength)
                            }
                        }
                    val currentKESPeriod = maxOf(0L, currentSlot / maxOf(1L, slotsPerKESPeriod))
                    val maxKESEvolutions = genesisShelley.maxKESEvolutions
                    val expiresKESPeriod = currentKESPeriod + maxKESEvolutions
                    val (kesExpireTimeSec, kesExpireDate) =
                        PoolDeploymentService
                            .computeKesExpiration(
                                slotLengthSec = genesisShelley.slotLength.toDouble(),
                                slotsPerKesPeriod = slotsPerKESPeriod,
                                maxKesEvolutions = maxKESEvolutions,
                                nowEpochSec = currentTimeSec,
                            ).let { (sec, formatted) ->
                                requireNotNull(sec) { "Invalid KES expiration parameters" } to
                                    requireNotNull(formatted) { "Invalid KES expiration parameters" }
                            }
                    log.warn(
                        "RotatingKES: currentKESPeriod: $currentKESPeriod, expiresKESPeriod: $expiresKESPeriod, expireDate: $kesExpireDate"
                    )

                    defaultHostConnection.command(
                        "${defaultHost.cardanoCliPath} $era node issue-op-cert --hot-kes-verification-key-file $kesVkeyPath --cold-signing-key-file $coldSkeyPath --operational-certificate-issue-counter $counterPath --kes-period $currentKESPeriod --out-file $opcertPath"
                    )
                    val opcertContent = defaultHostConnection.commandReadFile(opcertPath)
                    val opcertFile =
                        com.swiftmako.jormanager.entities.File(
                            name = "${node.name}.node.opcert",
                            content = opcertContent
                        )
                    val opcertId = fileRepository.save(opcertFile).id!!
                    fileRepository.findByIdOrNull(node.opcertId)?.let { oldOpcertFile ->
                        fileRepository.save(oldOpcertFile.copy(name = "${oldOpcertFile.name}-${System.currentTimeMillis()}"))
                    }

                    val coreCounterContent = defaultHostConnection.commandReadFile(counterPath)
                    fileRepository.save(coreCounter.copy(content = coreCounterContent))

                    val updatedNode =
                        nodeRepository.save(
                            node.copy(
                                kesSKeyId = kesSKeyId,
                                kesVKeyId = kesVKeyId,
                                opcertId = opcertId,
                                kesExpireDate = kesExpireDate,
                                kesExpireTimeSec = kesExpireTimeSec,
                                kesPendingRestart = true,
                            )
                        )

                    // upload kes and opcert
                    // 13. Create and Save node information
                    val (coreNode, nodeFolder, isUpdateBulkCredentials) =
                        if (updatedNode.type == "core") {
                            val nodeFolder = "${host.nodeHomePath}${File.separator}${updatedNode.name}"
                            createKesVrfOpcert(
                                updatedNode.name,
                                kesSKeyContent,
                                vrfSKeyContent,
                                opcertContent,
                                hostConnection,
                                nodeFolder
                            )
                            val hasChildren =
                                nodeRepository.findByParentId(updatedNode.id!!).isNotEmpty()
                            Triple(updatedNode, nodeFolder, hasChildren)
                        } else {
                            // node.type == "pool"
                            val coreNode =
                                nodeRepository.findByIdOrNull(updatedNode.parentId!!)
                                    ?: throw IOException("pool does not have a parent!")
                            require(!coreNode.isDeleted) {
                                "Parent core node is unavailable!"
                            }
                            val nodeFolder = "${host.nodeHomePath}${File.separator}${coreNode.name}"
                            createKesVrfOpcert(
                                updatedNode.name,
                                kesSKeyContent,
                                vrfSKeyContent,
                                opcertContent,
                                hostConnection,
                                nodeFolder
                            )
                            Triple(coreNode, nodeFolder, true)
                        }

                    if (isUpdateBulkCredentials) {
                        val credentials = mutableListOf<MutableList<Key>>()
                        // core node's pool
                        credentials.add(
                            mutableListOf(
                                requireNotNull(jsonMapper.readValue(fileRepository.findByIdOrNull(coreNode.opcertId)!!.content, Key::class.java)),
                                requireNotNull(
                                    jsonMapper.readValue(
                                        walletUtils.getSKeyContent(
                                            fileRepository.findByIdOrNull(
                                                coreNode.vrfSKeyId
                                            )!!,
                                            request.spendingPassword
                                        ),
                                        Key::class.java,
                                    )
                                ),
                                requireNotNull(
                                    jsonMapper.readValue(
                                        walletUtils.getSKeyContent(
                                            fileRepository.findByIdOrNull(
                                                coreNode.kesSKeyId
                                            )!!,
                                            request.spendingPassword
                                        ),
                                        Key::class.java,
                                    )
                                ),
                            )
                        )
                        // all active child pools (including the one being updated)
                        nodeRepository
                            .findByParentId(coreNode.id!!)
                            .filter { !it.isDeleted }
                            .map { if (it.id == updatedNode.id) updatedNode else it }
                            .forEach { pool ->
                                credentials.add(
                                    mutableListOf(
                                        requireNotNull(jsonMapper.readValue(fileRepository.findByIdOrNull(pool.opcertId)!!.content, Key::class.java)),
                                        requireNotNull(
                                            jsonMapper.readValue(
                                                walletUtils.getSKeyContent(
                                                    fileRepository.findByIdOrNull(
                                                        pool.vrfSKeyId
                                                    )!!,
                                                    request.spendingPassword
                                                ),
                                                Key::class.java,
                                            )
                                        ),
                                        requireNotNull(
                                            jsonMapper.readValue(
                                                walletUtils.getSKeyContent(
                                                    fileRepository.findByIdOrNull(
                                                        pool.kesSKeyId
                                                    )!!,
                                                    request.spendingPassword
                                                ),
                                                Key::class.java,
                                            )
                                        ),
                                    )
                                )
                            }
                        createBulkCredentials(hostConnection, nodeFolder, credentials)
                    }
                    updatedNode.id?.let(kesPendingRestartNodeIds::add)
                    coreNode.id?.let(kesPendingRestartNodeIds::add)
                } finally {
                    // cleanup
                    defaultHostConnection.commandArgs(
                        listOf("rm", "-f", coldSkeyPath, counterPath, kesSkeyPath, kesVkeyPath, opcertPath)
                    )
                }

                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(type = "nodes", data = activeNodesWithRelays())
                )
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success("rotatekes", "KES rotated successfully, restart node to activate!")
                )
            } catch (e: Throwable) {
                log.error("Error Rotating KES!", e)
                webSocketTemplate.convertAndSend("/topic/messages", SocketResponse.Error(type = "rotatekes", exception = e))
                // rethrow so db transaction is rolled back
                throw RuntimeException(e)
            }
        }

        @MessageMapping("/getmetadata")
        fun getMetadata(nodeId: Long) {
            try {
                val node = nodeRepository.findByIdOrNull(nodeId) ?: throw IOException("Node id not found!")
                val metadataUrl =
                    node.metadataUrl?.trim()?.takeIf { it.isNotEmpty() }
                        ?: throw IOException("Pool metadata URL is not configured!")
                val metadata =
                    try {
                        metadataHttpClient
                            .get()
                            .uri(URI.create(metadataUrl))
                            .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                            .exchange { _, response ->
                                response.use {
                                    if (!it.statusCode.is2xxSuccessful) {
                                        throw IOException("Unable to download metadata!")
                                    }
                                    it.body.use { stream ->
                                        jsonMapper.readValue(stream, Metadata::class.java)
                                    }
                                }
                            } ?: throw IOException("Unable to download metadata!")
                    } catch (e: RestClientException) {
                        throw IOException("Unable to download metadata!", e)
                    }
                val extendedMetadataUrl =
                    node.extendedMetadataUrl?.trim()?.takeIf { it.isNotEmpty() }
                        ?: metadata.extended?.trim()?.takeIf { it.isNotEmpty() }
                val extendedMetadata =
                    extendedMetadataUrl?.let { url ->
                        try {
                            metadataHttpClient
                                .get()
                                .uri(URI.create(url))
                                .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                                .exchange { _, response ->
                                    response.use {
                                        if (!it.statusCode.is2xxSuccessful) {
                                            throw IOException("Unable to download extendedmetadata!")
                                        }
                                        it.body.use { stream ->
                                            jsonMapper.readValue(stream, ExtendedMetadata::class.java)
                                        }
                                    }
                                }
                        } catch (e: Exception) {
                            log.warn("Unable to download extended metadata from $url; continuing with primary metadata", e)
                            null
                        }
                    }
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Success(
                        type = "getmetadata",
                        data =
                            mapOf(
                                "nodeId" to nodeId,
                                "metadata" to metadata,
                                "extendedMetadata" to extendedMetadata,
                            ),
                    ),
                )
            } catch (e: Throwable) {
                log.error("Error fetching metadata!", e)
                webSocketTemplate.convertAndSend(
                    "/topic/messages",
                    SocketResponse.Error(type = "getmetadata", exception = e)
                )
            }
        }

        private fun uploadMetadata(metadataJson: String): String {
            try {
                val metadataPostInfo = metadataService.getMetadataPostInfo()
                val response =
                    metadataService.saveMetadataFile(
                        metadataPostInfo = metadataPostInfo,
                        metadataBytes = metadataJson.toByteArray(Charsets.UTF_8),
                    )
                if (response.statusCode.is2xxSuccessful) {
                    return "https://cardanostakehouse.com/${metadataPostInfo.fields.key}"
                }
                throw IOException("Could not upload json file!")
            } catch (e: RestClientException) {
                throw IOException("Could not upload json file!", e)
            }
        }

        data class PreparedPoolMetadata(
            val url: String,
            val hash: String,
            val extendedUrl: String,
            val encryptedItnPrivateKey: String?,
            val itnPublicKey: String?,
        )

        data class PublishedPoolMetadata(
            val url: String,
            val hash: String,
            val extendedUrl: String,
            val itnPrivateKeyId: Long?,
            val itnPublicKeyId: Long?,
        )

        fun publishPoolMetadataMaterial(
            poolId: String,
            targetHostId: Long,
            observer: Node,
            metadata: com.swiftmako.jormanager.model.Metadata,
            spendingPassword: String,
            retainedPrivateKeyId: Long = -1,
            retainedPublicKeyId: Long = -1,
            targetNodeForItnConnection: Node? = null,
            observerEvidence: CardanoRepository.EraEvidence? = null,
        ): PreparedPoolMetadata {
            if (!walletUtils.isValidSpendingPassword(spendingPassword)) {
                throw InvalidSpendingPasswordException()
            }
            val name = requireNotNull(metadata.name)
            val description = requireNotNull(metadata.description)
            val ticker = requireNotNull(metadata.ticker)
            val homepage = requireNotNull(metadata.homepage)
            require(name.isNotBlank() && name.toByteArray(Charsets.UTF_8).size <= 50) { "Invalid pool name" }
            require(description.toByteArray(Charsets.UTF_8).size <= 255) { "Invalid pool description" }
            require(ticker.length in 3..5 && ticker.all { it.code in 33..126 }) { "Invalid pool ticker" }
            require(
                homepage.toByteArray(Charsets.UTF_8).size <= 64 &&
                    java.net.URI(homepage).let { it.scheme in setOf("http", "https") && !it.host.isNullOrBlank() }
            ) { "Invalid homepage" }
            require(!observer.isDeleted)
            val observerHost = requireNotNull(hostRepository.findByIdOrNull(observer.hostId))
            val evidence = observerEvidence ?: cardanoRepository.evidence(observer)
            require(evidence.freshness == "current" && evidence.source == "host:${observerHost.id ?: observer.hostId}/node:${observer.id}")
            val era = requireNotNull(evidence.era)
            require(observerHost.cardanoCliPath.matches(Regex("[A-Za-z0-9_./-]+")) && !observerHost.cardanoCliPath.startsWith("-"))
            val observerConnection = HostConnection(observerHost, observer)
            val prefix = "/tmp/jormanager-metadata-${UUID.randomUUID()}"
            val importedSecret = metadata.extended
                ?.itn
                ?.privateKey
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val importedPublic = metadata.extended
                ?.itn
                ?.publicKey
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            val retainedSecret = retainedPrivateKeyId.takeIf { it >= 0 }?.let {
                requireNotNull(fileRepository.findByIdOrNull(it)) { "ITN private key not found" }
            }
            val secret = importedSecret ?: retainedSecret?.let { walletUtils.getSKeyContent(it, spendingPassword) }
            val owner = importedPublic ?: retainedPublicKeyId.takeIf { it >= 0 }?.let {
                requireNotNull(fileRepository.findByIdOrNull(it)) { "ITN public key not found" }.content.trim()
            }
            var itnConnection: HostConnection? = null
            try {
                val witness = secret?.let {
                    val itnHost =
                        if (targetHostId == observer.hostId) {
                            observerHost
                        } else {
                            hostRepository.findByIdOrNull(targetHostId) ?: observerHost
                        }
                    val jcli = "jcli"
                    require(!owner.isNullOrBlank()) { "ITN public key is required" }
                    val conn =
                        if (itnHost === observerHost || itnHost.id == observerHost.id) {
                            observerConnection
                        } else {
                            HostConnection(itnHost, targetNodeForItnConnection).also { c -> itnConnection = c }
                        }
                    conn.commandWriteFile("$prefix.pool", poolId)
                    conn.commandWriteSecret("$prefix.skey", it)
                    conn
                        .commandArgs(listOf(jcli, "key", "sign", "--secret-key", "$prefix.skey", "$prefix.pool"))
                        .trim()
                        .also { value -> require(value.isNotBlank()) { "Empty ITN witness" } }
                }
                val info = metadata.extended?.info
                val social = info?.social
                val company = info?.company
                val about = info?.about
                val extended = ExtendedMetadata(
                    itn = witness?.let { Itn(owner = owner, witness = it) },
                    info = Info(
                        urlPngIcon64x64 = info?.icon64,
                        urlPngLogo = info?.logo,
                        location = info?.location,
                        social = Social(
                            social?.twitter,
                            social?.telegram,
                            social?.facebook,
                            social?.youtube,
                            social?.twitch,
                            social?.discord,
                            social?.github
                        ),
                        company = Company(company?.name, company?.addr, company?.city, company?.country, company?.companyId, company?.vatId),
                        about = About(about?.me, about?.server, about?.company),
                        rss = info?.rss
                    ),
                    telegramAdminHandle = listOfNotNull(metadata.extended?.telegramAdminHandle),
                    myPoolIds = listOf(poolId),
                    adapoolsVerify = metadata.extended?.adapoolsVerify,
                )
                val extendedUrl = uploadMetadata(jsonMapper.writerWithDefaultPrettyPrinter().writeValueAsString(extended))
                require(rationaleUrlPattern.matches(extendedUrl)) { "Invalid extended metadata URL" }
                val primary = jsonMapper.writeValueAsString(Metadata(name, description, ticker, homepage, extendedUrl))
                val bytes = primary.toByteArray(Charsets.UTF_8)
                require(bytes.size <= 512) { "Pool metadata exceeds 512 bytes" }
                val url = uploadMetadata(primary)
                require(rationaleUrlPattern.matches(url) && url.toByteArray(Charsets.UTF_8).size <= 64) { "Invalid pool metadata URL" }
                val actual =
                    try {
                        rationaleHttpClient
                            .get()
                            .uri(URI.create(url))
                            .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                            .exchange { _, response ->
                                response.use {
                                    check(it.statusCode.is2xxSuccessful) { "Could not retrieve pool metadata" }
                                    it.body.use { stream -> stream.readNBytes(bytes.size + 1) }
                                }
                            } ?: error("Could not retrieve pool metadata")
                    } catch (e: RestClientException) {
                        throw IOException("Could not retrieve pool metadata", e)
                    }
                check(actual.contentEquals(bytes)) { "Uploaded pool metadata differs from submitted document" }
                val hash = Blake2b.hash256(bytes).toHexString()
                observerConnection.commandWriteFile("$prefix.json", primary)
                val cliHash = observerConnection
                    .commandArgs(
                        listOf(
                            observerHost.cardanoCliPath,
                            era,
                            "stake-pool",
                            "metadata-hash",
                            "--pool-metadata-file",
                            "$prefix.json"
                        )
                    ).trim()
                check(cliHash.equals(hash, true)) { "Pool metadata hash differs from CLI" }
                val encryptedSecret = importedSecret?.let { walletUtils.encryptSKeyContent(it, spendingPassword) }
                return PreparedPoolMetadata(url, hash, extendedUrl, encryptedSecret, importedPublic)
            } finally {
                itnConnection?.commandArgs(listOf("rm", "-f", "$prefix.pool", "$prefix.skey"))
                observerConnection.commandArgs(listOf("rm", "-f", "$prefix.pool", "$prefix.skey", "$prefix.json"))
            }
        }

        fun publishPoolMetadata(
            node: Node,
            metadata: com.swiftmako.jormanager.model.Metadata,
            spendingPassword: String
        ): PublishedPoolMetadata {
            val pool = requireNotNull(node.poolId)
            val nodeNetwork = cardanoRepository.networkKey(node)
            val primaryObserver =
                when (node.type) {
                    NODE_TYPE_POOL ->
                        requireNotNull(node.parentId?.let(nodeRepository::findByIdOrNull) ?: nodeRepository.findDefault())
                    else -> node
                }
            val primaryEvidence =
                if (!primaryObserver.isDeleted && cardanoRepository.networkKey(primaryObserver) == nodeNetwork) {
                    cardanoRepository.evidence(primaryObserver)
                } else {
                    null
                }
            val (observer, resolvedEvidence) =
                if (primaryEvidence?.freshness == "current") {
                    primaryObserver to primaryEvidence
                } else {
                    val fallback =
                        nodeRepository
                            .findDefault()
                            ?.takeIf { !it.isDeleted && cardanoRepository.networkKey(it) == nodeNetwork }
                    if (fallback != null && fallback.id != primaryObserver.id) {
                        fallback to null
                    } else {
                        primaryObserver to primaryEvidence
                    }
                }
            require(!observer.isDeleted && cardanoRepository.networkKey(observer) == nodeNetwork)
            val prepared =
                publishPoolMetadataMaterial(
                    poolId = pool,
                    targetHostId = node.hostId,
                    observer = observer,
                    metadata = metadata,
                    spendingPassword = spendingPassword,
                    retainedPrivateKeyId = node.itnPrivateKeyId,
                    retainedPublicKeyId = node.itnPublicKeyId,
                    targetNodeForItnConnection = node,
                    observerEvidence = resolvedEvidence,
                )
            val privateId = prepared.encryptedItnPrivateKey?.let {
                fileRepository
                    .save(
                        com.swiftmako.jormanager.entities
                            .File(name = "${node.name}.itn.skey", content = it)
                    ).id
            } ?: node.itnPrivateKeyId.takeIf { it >= 0 }
            val publicId = prepared.itnPublicKey?.let {
                fileRepository
                    .save(
                        com.swiftmako.jormanager.entities
                            .File(name = "${node.name}.itn.vkey", content = it)
                    ).id
            } ?: node.itnPublicKeyId.takeIf { it >= 0 }
            return PublishedPoolMetadata(prepared.url, prepared.hash, prepared.extendedUrl, privateId, publicId)
        }

        internal fun uploadGovernanceRationale(rationale: String?): Pair<String, String>? {
            if (rationale.isNullOrBlank()) {
                return null
            }

            val context =
                objectMapper.createObjectNode().apply {
                    put(
                        "hashAlgorithm",
                        "https://github.com/cardano-foundation/CIPs/blob/master/CIP-0100/README.md#hashAlgorithm",
                    )
                    set(
                        "authors",
                        objectMapper.createObjectNode().apply {
                            put("@id", "https://github.com/cardano-foundation/CIPs/blob/master/CIP-0100/README.md#authors")
                            put("@container", "@set")
                        },
                    )
                    set(
                        "body",
                        objectMapper.createObjectNode().apply {
                            put("@id", "https://github.com/cardano-foundation/CIPs/blob/master/CIP-0100/README.md#body")
                            set(
                                "@context",
                                objectMapper.createObjectNode().apply {
                                    put(
                                        "comment",
                                        "https://github.com/cardano-foundation/CIPs/blob/master/CIP-0100/README.md#comment",
                                    )
                                },
                            )
                        },
                    )
                }
            val document =
                objectMapper.createObjectNode().apply {
                    set("@context", context)
                    put("hashAlgorithm", "blake2b-256")
                    putArray("authors")
                    set(
                        "body",
                        objectMapper.createObjectNode().apply {
                            put("comment", rationale)
                        },
                    )
                }
            val json = objectMapper.writeValueAsString(document) + "\n"
            val expectedBytes = json.toByteArray(Charsets.UTF_8)
            val url = uploadMetadata(json)

            if (url.toByteArray(Charsets.UTF_8).size > 128 || !rationaleUrlPattern.matches(url)) {
                throw IOException("Invalid rationale anchor URL returned by metadata storage!")
            }

            val actualBytes =
                try {
                    rationaleHttpClient
                        .get()
                        .uri(URI.create(url))
                        .header(HttpHeaders.CACHE_CONTROL, "no-cache")
                        .exchange { _, response ->
                            response.use {
                                if (!it.statusCode.is2xxSuccessful) {
                                    throw IOException("Could not retrieve uploaded rationale!")
                                }
                                it.body.use { stream -> stream.readNBytes(expectedBytes.size + 1) }
                            }
                        } ?: throw IOException("Could not retrieve uploaded rationale!")
                } catch (e: RestClientException) {
                    throw IOException("Could not retrieve uploaded rationale!", e)
                }
            if (!actualBytes.contentEquals(expectedBytes)) {
                throw IOException("Uploaded rationale does not match the submitted document!")
            }

            return url to Blake2b.hash256(expectedBytes).toHexString()
        }

        private fun createManualStartupScripts(
            request: CreateNodeRequest,
            startupNodeType: String,
            host: Host,
            hostConnection: HostConnection,
            tracingHost: String,
            tracingPort: Int?,
        ) {
            val startNodeContent =
                renderManualStartupScript(
                    request = request,
                    startupNodeType = startupNodeType,
                    host = host,
                    tracingHost = tracingHost,
                    tracingPort = tracingPort,
                )

            hostConnection.commandWriteFile("${host.nodeHomePath}/${request.name}/startNode.sh", startNodeContent)
            hostConnection.command("chmod 555 ${host.nodeHomePath}/${request.name}/startNode.sh")

            val stopNodeContent =
                """
            |#!/bin/bash
            |OLDPWD=`pwd`
            |cd ${host.nodeHomePath}/${request.name}
            |PID=`cat ${request.name}.pid`
            |kill -s INT ${'$'}PID >/dev/null 2>&1
            |sleep 3
            |kill -s KILL ${'$'}PID >/dev/null 2>&1
            |rm -f ${request.name}.pid
            |cd ${'$'}OLDPWD
                """.trimMargin()
            hostConnection.commandWriteFile("${host.nodeHomePath}/${request.name}/stopNode.sh", stopNodeContent)
            hostConnection.command("chmod 555 ${host.nodeHomePath}/${request.name}/stopNode.sh")
        }

        private fun createSystemdFile(
            request: CreateNodeRequest,
            startupNodeType: String,
            host: Host,
            hostConnection: HostConnection,
            name: String,
            processorThreads: Int,
            tracingHost: String,
            tracingPort: Int?,
        ) {
            val systemdContent =
                renderSystemdContent(
                    startupNodeType = startupNodeType,
                    host = host,
                    name = name,
                    processorThreads = processorThreads,
                    tracingHost = tracingHost,
                    tracingPort = tracingPort,
                )

            hostConnection.sudoCommandWriteFile(
                "/etc/systemd/system/$name-node.service",
                systemdContent,
                request.sudoPassword
            )

            if (hostConnection.hasSystemd) {
                hostConnection.sudoCommand("systemctl daemon-reload", request.sudoPassword)
                hostConnection.sudoCommand("systemctl stop $name-node.service", request.sudoPassword)
                hostConnection.sudoCommand("systemctl start $name-node.service", request.sudoPassword)
                hostConnection.sudoCommand("systemctl enable $name-node.service", request.sudoPassword)
            }
        }

        private fun createEnvFile(
            hostConnection: HostConnection,
            nodeType: String,
            nodeName: String,
            nodeFolder: String,
            listen: String,
            port: Int,
            tracingHost: String,
            tracingPort: Int?,
        ): String {
            hostConnection.commandWriteFile(
                "$nodeFolder/env",
                renderEnvContent(
                    nodeType = nodeType,
                    nodeName = nodeName,
                    nodeFolder = nodeFolder,
                    listen = listen,
                    port = port,
                    tracingHost = tracingHost,
                    tracingPort = tracingPort,
                )
            )
            return hostConnection.command("chmod 400 $nodeFolder/env")
        }

        internal fun renderEnvContent(
            nodeType: String,
            nodeName: String,
            nodeFolder: String,
            listen: String,
            port: Int,
            tracingHost: String,
            tracingPort: Int?,
        ): String {
            val tracingEnv =
                tracingPort?.let {
                    "|TRACING_HOST=$tracingHost\n|TRACING_PORT=$tracingPort\n"
                } ?: ""

            return when (nodeType) {
                NODE_TYPE_RELAY -> {
                    """
                |TOPOLOGY=$nodeFolder/topology.json
                |DATABASE_PATH=$nodeFolder/db
                |SOCKET_PATH=$nodeFolder/db/socket
                |HOST_ADDR=$listen
                |PORT=$port
                |CONFIG=$nodeFolder/config.json
                $tracingEnv
                    """.trimMargin()
                }

                NODE_TYPE_CORE -> {
                    """
                |TOPOLOGY=$nodeFolder/topology.json
                |DATABASE_PATH=$nodeFolder/db
                |SOCKET_PATH=$nodeFolder/db/socket
                |HOST_ADDR=$listen
                |PORT=$port
                |CONFIG=$nodeFolder/config.json
                |SHELLEY_KES_KEY=$nodeFolder/$nodeName.kes.skey
                |SHELLEY_VRF_KEY=$nodeFolder/$nodeName.vrf.skey
                |SHELLEY_OPCERT=$nodeFolder/$nodeName.node.opcert
                $tracingEnv
                    """.trimMargin()
                }

                else -> {
                    """
                |TOPOLOGY=$nodeFolder/topology.json
                |DATABASE_PATH=$nodeFolder/db
                |SOCKET_PATH=$nodeFolder/db/socket
                |HOST_ADDR=$listen
                |PORT=$port
                |CONFIG=$nodeFolder/config.json
                |BULK_CREDENTIALS=$nodeFolder/credentials.json
                $tracingEnv
                    """.trimMargin()
                }
            }
        }

        private fun createBulkCredentials(
            hostConnection: HostConnection,
            nodeFolder: String,
            credentials: MutableList<MutableList<Key>>
        ) {
            val path = "$nodeFolder/credentials.json"
            val existingBls = mutableMapOf<String, JsonNode>()
            if (hostConnection.commandFileExists(path)) {
                val existing = objectMapper.readTree(hostConnection.commandReadFile(path))
                require(existing.isArray) { "Invalid existing bulk credentials" }
                existing.forEach { entry ->
                    require(entry.isArray && entry.size() in 3..4) { "Invalid existing bulk credential entry" }
                    val vrf = entry[1].path("cborHex").asString()
                    require(vrf.isNotEmpty()) { "Invalid existing VRF envelope" }
                    if (entry.size() == 4 && !entry[3].isNull) {
                        val bls = entry[3]
                        val keys = if (bls.isArray) bls.toList() else listOf(bls)
                        keys.forEach { key ->
                            require(PoolDeploymentService.isValidBlsSigningEnvelope(key)) {
                                "Invalid BLS envelope in existing bulk credentials"
                            }
                        }
                        require(existingBls.put(vrf, bls.deepCopy()) == null) { "Duplicate VRF in bulk credentials" }
                    }
                }
            }
            val output = objectMapper.createArrayNode()
            credentials.forEach { triple ->
                require(triple.size == 3) { "Invalid bulk credential entry" }
                val entry = objectMapper.createArrayNode()
                triple.forEach { entry.add(objectMapper.valueToTree<JsonNode>(it)) }
                existingBls.remove(triple[1].cborHex)?.let { entry.add(it) }
                output.add(entry)
            }
            require(existingBls.isEmpty()) { "Refusing to discard BLS keys from existing bulk credentials" }
            writePrivateNodeFile(hostConnection, path, objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(output))
        }

        private fun writePrivateNodeFile(
            hostConnection: HostConnection,
            path: String,
            content: String
        ) {
            val staged = "/tmp/jormanager-credentials-${UUID.randomUUID()}"
            try {
                hostConnection.commandWriteSecret(staged, content)
                hostConnection.command(listOf("chmod", "400", staged))
                hostConnection.command(listOf("mv", "-f", staged, path))
            } finally {
                hostConnection.command(listOf("rm", "-f", staged))
            }
        }

        private fun createKesVrfOpcert(
            nodeName: String,
            kesSKeyContent: String,
            vrfSKeyContent: String,
            opcertContent: String,
            hostConnection: HostConnection,
            nodeFolder: String
        ) {
            writePrivateNodeFile(hostConnection, "$nodeFolder/$nodeName.kes.skey", kesSKeyContent)
            writePrivateNodeFile(hostConnection, "$nodeFolder/$nodeName.vrf.skey", vrfSKeyContent)

            if (hostConnection.commandFileExists("$nodeFolder/$nodeName.node.opcert")) {
                hostConnection.command("chmod 600 $nodeFolder/$nodeName.node.opcert")
            }
            hostConnection.commandWriteFile("$nodeFolder/$nodeName.node.opcert", opcertContent)
            hostConnection.command("chmod 400 $nodeFolder/$nodeName.node.opcert")
        }

        internal fun allocatePrometheusPort(
            hostId: Long,
            hostConnection: HostConnection,
            isPortUsed: (Int) -> Boolean = { port -> isPortUsed(hostConnection, port) },
        ): Int {
            var promPort = 12789 + nodeRepository.countForHost(hostId)
            while (isPortUsed(promPort)) {
                promPort++
            }

            return promPort
        }

        internal fun validateRenderedConfigOnline(renderedConfig: String) {
            cardanoConfigSchemaValidator?.let { validator ->
                val validation = validator.validate(renderedConfig)
                if (!validation.valid) {
                    val details = validation.issues.joinToString("; ") { "${it.path}: ${it.message}" }
                    throw NodePreFlightValidationException("Rendered config.json failed online schema validation: $details")
                }
            }
        }

        internal fun verifyNewNodeHostVersion(
            host: Host,
            hostConnection: HostConnection,
            configMinNodeVersion: String?,
            overrideWarning: Boolean,
        ) {
            if (overrideWarning) return
            require(
                host.cardanoNodePath.matches(Regex("[A-Za-z0-9_./-]+")) &&
                    !host.cardanoNodePath.startsWith("-") &&
                    !host.cardanoNodePath.split('/').contains(".."),
            ) { "Invalid host cardano-node path" }
            val requiredVersion =
                CardanoVersionComparator.maxVersion(
                    CardanoVersionComparator.MIN_SUPPORTED_NEW_NODE_VERSION,
                    configMinNodeVersion,
                )
            val reportedVersion =
                runCatching {
                    hostConnection
                        .commandArgs(listOf(host.cardanoNodePath, "--version"))
                        .lineSequence()
                        .firstOrNull()
                        ?.trim()
                }.getOrNull()?.takeIf { it.isNotBlank() } ?: host.cardanoNodeVersion
            if (!CardanoVersionComparator.isAtLeast(reportedVersion, requiredVersion)) {
                throw NodePreFlightValidationException(
                    "Host ${host.hostname} reports cardano-node '${reportedVersion ?: "unknown"}', " +
                        "but new node creation requires cardano-node >= $requiredVersion. " +
                        "Upgrade cardano-node on the host or explicitly override the version warning.",
                )
            }
        }

        internal fun renderManagedConfig(
            templateContent: String,
            nodeType: String,
            maxConcurrencyDeadline: String,
            peerSharing: Boolean,
            prometheusListen: String,
            promPort: Int,
            consensusMode: String? = null,
            enableForwarder: Boolean = nodeType in setOf(NODE_TYPE_CORE, NODE_TYPE_RELAY),
        ): String =
            nodeConfigCustomizer.renderManagedConfig(
                templateContent = templateContent,
                options =
                    NodeConfigCustomizationOptions(
                        nodeType = nodeType,
                        prometheusListen = prometheusListen,
                        promPort = promPort,
                        enableForwarder = enableForwarder,
                        consensusMode = consensusMode,
                        peerSharing = peerSharing,
                        maxConcurrencyDeadline = maxConcurrencyDeadline.toInt(),
                    ),
            )

        private fun isPortUsed(
            hostConnection: HostConnection,
            port: Int
        ): Boolean = Regex("[:.]$port(?:\\s|$)").containsMatchIn(hostConnection.commandArgs(listOf("ss", "-tulw")))

        internal fun allocateTracingPort(
            promPort: Int,
            isPortUsed: (Int) -> Boolean,
        ): Int {
            var tracingPort = promPort + 1
            while (isPortUsed(tracingPort)) {
                tracingPort++
            }
            return tracingPort
        }

        internal fun renderTracingListenerArgument(
            tracingHost: String,
            tracingPort: Int?,
        ): String? {
            if (tracingPort == null) {
                return null
            }

            return "--tracer-socket-network-accept ${'$'}{TRACING_HOST}:${'$'}{TRACING_PORT}"
        }

        internal fun renderManualStartupScript(
            request: CreateNodeRequest,
            startupNodeType: String,
            host: Host,
            tracingHost: String,
            tracingPort: Int?,
        ): String {
            val listenerArgument = renderTracingListenerArgument(tracingHost, tracingPort)
            val commonArgs =
                mutableListOf(
                    "+RTS -N${request.processorThreads} -RTS run",
                    "--topology \${TOPOLOGY}",
                    "--database-path \${DATABASE_PATH}",
                    "--socket-path \${SOCKET_PATH}",
                    "--host-addr \${HOST_ADDR}",
                    "--port \${PORT}",
                    "--config \${CONFIG}",
                )
            when (startupNodeType) {
                NODE_TYPE_RELAY -> Unit
                NODE_TYPE_CORE -> {
                    commonArgs += "--shelley-kes-key \${SHELLEY_KES_KEY}"
                    commonArgs += "--shelley-vrf-key \${SHELLEY_VRF_KEY}"
                    commonArgs += "--shelley-operational-certificate \${SHELLEY_OPCERT}"
                }
                else -> {
                    commonArgs += "--bulk-credentials-file \${BULK_CREDENTIALS}"
                }
            }
            if (listenerArgument != null) {
                commonArgs += listenerArgument
            }
            val renderedArgs = commonArgs.joinToString("\n") { "  $it \\" }
            return buildString {
                appendLine("#!/bin/bash")
                appendLine("OLDPWD=`pwd`")
                appendLine("cd ${host.nodeHomePath}/${request.name}")
                appendLine("source ${host.nodeHomePath}/${request.name}/env")
                appendLine("nohup ${host.cardanoNodePath} \\")
                appendLine(renderedArgs)
                appendLine("  > ${request.name}.log 2>&1 &")
                appendLine("echo \$! > ${request.name}.pid")
                appendLine("cd \$OLDPWD")
                append("echo \"Started with logfile ${request.name}.log\"")
            }
        }

        internal fun renderSystemdContent(
            startupNodeType: String,
            host: Host,
            name: String,
            processorThreads: Int,
            tracingHost: String,
            tracingPort: Int?,
        ): String {
            val listenerArgument = renderTracingListenerArgument(tracingHost, tracingPort)
            val commonArgs =
                mutableListOf(
                    "+RTS -N$processorThreads -RTS run",
                    "--topology \${TOPOLOGY}",
                    "--database-path \${DATABASE_PATH}",
                    "--socket-path \${SOCKET_PATH}",
                    "--host-addr \${HOST_ADDR}",
                    "--port \${PORT}",
                    "--config \${CONFIG}",
                )
            when (startupNodeType) {
                NODE_TYPE_RELAY -> Unit
                NODE_TYPE_CORE -> {
                    commonArgs += "--shelley-kes-key \${SHELLEY_KES_KEY}"
                    commonArgs += "--shelley-vrf-key \${SHELLEY_VRF_KEY}"
                    commonArgs += "--shelley-operational-certificate \${SHELLEY_OPCERT}"
                }
                else -> {
                    commonArgs += "--bulk-credentials-file \${BULK_CREDENTIALS}"
                }
            }
            if (listenerArgument != null) {
                commonArgs += listenerArgument
            }
            val renderedArgs = commonArgs.joinToString(" \\\n") { "  $it" }
            return buildString {
                appendLine("[Unit]")
                appendLine("Description=Cardano Haskell Node - $name")
                appendLine("After=syslog.target")
                appendLine("StartLimitIntervalSec=0")
                appendLine()
                appendLine("[Service]")
                appendLine("Type=simple")
                appendLine("Restart=always")
                appendLine("RestartSec=5")
                appendLine("User=${host.sshUser}")
                appendLine("LimitNOFILE=131072")
                appendLine("WorkingDirectory=${host.nodeHomePath}/$name")
                appendLine("EnvironmentFile=${host.nodeHomePath}/$name/env")
                appendLine("ExecStart=${host.cardanoNodePath} \\")
                appendLine(renderedArgs)
                appendLine("KillSignal=SIGINT")
                appendLine("SyslogIdentifier=$name-node")
                appendLine()
                appendLine("[Install]")
                append("WantedBy=multi-user.target")
            }
        }

        private fun createNodeFolders(
            hostConnection: HostConnection,
            nodeFolder: String
        ) {
            hostConnection.command("mkdir $nodeFolder")
            hostConnection.command("mkdir $nodeFolder/db")
            hostConnection.command("mkdir $nodeFolder/logs")
        }

        private inline fun runBestEffort(block: () -> Unit) {
            try {
                block()
            } catch (_: Throwable) {
            }
        }

        companion object {
            const val NODE_TYPE_RELAY = "relay"
            const val NODE_TYPE_CORE = "core"
            const val NODE_TYPE_POOL = "pool"
        }
    }
