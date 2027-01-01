package com.swiftmako.jormanager.controllers

import com.swiftmako.jormanager.controllers.utils.InvalidSpendingPasswordException
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.LeiosActivityRequest
import com.swiftmako.jormanager.model.LeiosActivityScopeSummary
import com.swiftmako.jormanager.model.LeiosActivitySnapshot
import com.swiftmako.jormanager.model.LeiosActivitySummary
import com.swiftmako.jormanager.model.LeiosInstallRequest
import com.swiftmako.jormanager.model.LeiosKeyRequest
import com.swiftmako.jormanager.model.LeiosNodeLiveTelemetry
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.FileRepository
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.KeyInstallationRepository
import com.swiftmako.jormanager.repositories.LeiosKeyRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.repositories.PoolKeyObservationRepository
import com.swiftmako.jormanager.services.ChainIngestionCoordinator
import com.swiftmako.jormanager.services.LeiosActivityService
import com.swiftmako.jormanager.services.LeiosInstallationService
import com.swiftmako.jormanager.services.LeiosKeyService
import com.swiftmako.jormanager.services.LeiosObservationService
import com.swiftmako.jormanager.services.LeiosObserverResolver
import com.swiftmako.jormanager.tracing.LeiosLiveTelemetryService
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.ConcurrentHashMap
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.data.repository.findByIdOrNull
import org.springframework.messaging.handler.annotation.MessageMapping
import org.springframework.messaging.handler.annotation.SendTo
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.stereotype.Controller
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Controller
class LeiosController(
    private val hosts: HostRepository,
    private val nodes: NodeRepository,
    private val eras: CardanoRepository,
    private val keys: LeiosKeyRepository,
    private val observations: PoolKeyObservationRepository,
    private val keyService: LeiosKeyService,
    private val observationService: LeiosObservationService,
    private val installationService: LeiosInstallationService,
    private val installations: KeyInstallationRepository,
    private val chainCoordinator: ChainIngestionCoordinator,
    @param:Qualifier("leiosPendingRestartNodeIds")
    private val leiosPendingRestartNodeIds: MutableSet<Long> = ConcurrentHashMap.newKeySet(),
    private val nodeController: NodeController? = null,
    private val messages: SimpMessagingTemplate? = null,
    private val leiosActivityService: LeiosActivityService? = null,
    private val leiosLiveTelemetryService: LeiosLiveTelemetryService? = null,
    private val files: FileRepository? = null,
    private val jsonMapper: JsonMapper? = null,
) {
    private val log = KotlinLogging.logger("LeiosController")

    data class Target(
        val hostId: Long,
        val nodeId: Long,
        val poolId: String? = null,
        val networkKey: String? = null
    )

    data class StatusRequest(
        val requestId: String,
        val target: Target
    )

    data class Point(
        val slot: String,
        val hash: String
    )

    data class ReadState(
        val status: String,
        val asOf: String?,
        val observedPoint: Point?,
        val lastCompletePoint: Point?,
        val reasonCode: String,
        val affectedData: List<String>
    )

    data class Registration(
        val current: Boolean,
        val future: Boolean,
        val registrationEpoch: String?,
        val effectiveEpoch: String?,
        val registrationEpochReason: String?,
        val scheduledRetirement: String?
    )

    data class Eligibility(
        val markEpoch: String?,
        val setEpoch: String?,
        val eligible: Boolean?,
        val selected: Boolean?,
        val expired: Boolean?
    )

    data class Installation(
        val state: String,
        val installedFingerprint: String?,
        val loadedFingerprint: String?,
        val permissionResult: String?,
        val observedAt: String,
        val stale: Boolean,
        val error: String?
    )

    data class KeyView(
        val keyId: Long?,
        val publicKeyHex: String,
        val proofOfPossessionHex: String?,
        val proofValidated: Boolean,
        val registration: Registration?,
        val eligibility: Eligibility?,
        val installation: Installation?
    )

    data class Status(
        val requestId: String,
        val target: Target,
        val keys: List<KeyView>,
        val readState: ReadState,
        val era: String?,
        val producerNodeId: Long? = null,
        val producerNodeName: String? = null,
        val usesBulkCredentials: Boolean? = null,
        val pendingRestart: Boolean = false,
        val liveTelemetry: LeiosNodeLiveTelemetry? = null,
        val leiosTracingConfigured: Boolean? = null,
    )

    data class KeyResult(
        val requestId: String,
        val target: Target,
        val key: KeyView
    )

    private fun failure(
        type: String,
        requestId: String,
        message: String,
        disposition: String = "retry"
    ) = SocketResponse.Error(
        type,
        SocketResponse.PublicFailure(
            code = "LeiosOperationFailed",
            message = message,
            operation = type,
            retryDisposition = disposition,
            requestId = requestId,
        ),
    )

    private fun keyOperation(
        request: LeiosKeyRequest,
        intent: String,
        responseType: String
    ): SocketResponse<KeyResult> =
        try {
            require(request.requestId.isNotBlank() && request.intent == intent)
            val node = requireNotNull(nodes.findByIdOrNull(request.target.nodeId))
            val host = requireNotNull(hosts.findByIdOrNull(request.target.hostId))
            val key = keyService.prepare(request, host, node)
            val target = Target(request.target.hostId, request.target.nodeId, key.poolId, key.networkKey)
            if (nodeController != null && messages != null) {
                messages.convertAndSend("/topic/messages", SocketResponse.Success("nodes", nodeController.activeNodesWithRelays()))
            }
            SocketResponse.Success(
                responseType,
                KeyResult(
                    request.requestId,
                    target,
                    KeyView(key.id, key.publicKey.toHexString(), key.proof.toHexString(), true, null, null, null)
                )
            )
        } catch (e: Exception) {
            if (e !is InvalidSpendingPasswordException) {
                log.warn(e) {
                    "Leios key $intent failed for node=${request.target.nodeId} host=${request.target.hostId} requestId=${request.requestId}"
                }
            }
            SocketResponse.errorOrInvalidPassword(responseType, e, request.requestId) {
                SocketResponse.PublicFailure(
                    code = "LeiosOperationFailed",
                    message = "Key operation failed; check the target and authorization",
                    operation = responseType,
                    retryDisposition = "retry",
                    requestId = request.requestId,
                )
            }
        }

    @MessageMapping("/leios/key/prepare")
    @SendTo("/topic/messages")
    fun prepare(request: LeiosKeyRequest): SocketResponse<KeyResult> = keyOperation(request, "prepare", "leios_key_prepared")

    @MessageMapping("/leios/key/import")
    @SendTo("/topic/messages")
    fun importKey(request: LeiosKeyRequest): SocketResponse<KeyResult> = keyOperation(request, "import", "leios_key_imported")

    @MessageMapping("/leios/key/install")
    @SendTo("/topic/messages")
    fun install(request: LeiosInstallRequest): SocketResponse<LeiosInstallationService.Result> =
        try {
            val result = installationService.install(request)
            if (nodeController != null && messages != null) {
                messages.convertAndSend("/topic/messages", SocketResponse.Success("nodes", nodeController.activeNodesWithRelays()))
            }
            SocketResponse.Success("leios_key_installation", result)
        } catch (error: Exception) {
            if (error !is InvalidSpendingPasswordException) {
                log.warn(error) {
                    "Leios key installation failed for node=${request.target.nodeId} host=${request.target.hostId} keyId=${request.keyId} requestId=${request.requestId}"
                }
            }
            SocketResponse.errorOrInvalidPassword("leios_key_installation", error, request.requestId) {
                val safeReasons = setOf(
                    "Authorization required",
                    "Invalid signing key",
                    "Installation request ID belongs to another action",
                    "Installation request ID belongs to another target",
                    "Installation target has changed",
                    "Producer service user differs from the credential owner",
                    "Unsupported producer startup configuration",
                    "Pool child requires bulk credentials"
                )
                val message = if (error is LeiosInstallationService.InstallationFailure) {
                    error.message
                } else {
                    error.message?.takeIf { it in safeReasons }
                }
                SocketResponse.PublicFailure(
                    code = "LeiosOperationFailed",
                    message = message ?: "Installation target or authorization is invalid",
                    operation = "leios_key_installation",
                    retryDisposition = (error as? LeiosInstallationService.InstallationFailure)?.disposition ?: "retry",
                    requestId = request.requestId,
                )
            }
        }

    @MessageMapping("/leios/status")
    @SendTo("/topic/messages")
    fun status(request: StatusRequest): SocketResponse<Status> =
        try {
            require(request.requestId.isNotBlank())
            val node = requireNotNull(nodes.findByIdOrNull(request.target.nodeId))
            val host = requireNotNull(hosts.findByIdOrNull(request.target.hostId))
            require(!node.isDeleted && node.hostId == host.id && node.type in setOf("core", "pool"))
            val pool = requireNotNull(node.poolId)
            val network = eras.networkKey(node)
            require(request.target.poolId == null || request.target.poolId == pool)
            require(request.target.networkKey == null || request.target.networkKey == network)
            val target = Target(request.target.hostId, request.target.nodeId, pool, network)
            val era = try {
                val primaryObserver = when {
                    node.type == "pool" -> node.parentId?.let(nodes::findByIdOrNull) ?: nodes.findDefault()
                    else -> node
                }
                val primaryHost =
                    primaryObserver?.let {
                        if (it.hostId == host.id) host else hosts.findByIdOrNull(it.hostId)
                    }
                if (primaryObserver != null && primaryHost != null) {
                    LeiosObserverResolver
                        .resolve(
                            primaryObserver = primaryObserver,
                            primaryHost = primaryHost,
                            network = network,
                            nodes = nodes,
                            hosts = hosts,
                            eras = eras,
                            reestablishPreferDefault = true,
                        ).evidence
                        ?.era
                } else {
                    null
                }
            } catch (_: Exception) {
                null
            }
            val refreshed = try {
                observationService.refresh(host, node)
            } catch (_: Exception) {
                null
            }
            val observation = refreshed ?: observations.findFirstByNetworkKeyAndPoolIdOrderByObservedAtDesc(network, pool)
            val allInstalled = installations.findByNodeIdAndHostIdOrderByObservedAtDesc(request.target.nodeId, request.target.hostId)
            val latestInstallation = allInstalled.firstOrNull()
            val installed = allInstalled.groupBy { it.keyId }
            val current = observation?.currentPublicKey?.toHexString()
            val future = observation?.futurePublicKey?.toHexString()

            fun registration(hex: String) =
                observation?.takeIf { hex == current || hex == future }?.let {
                    Registration(
                        hex == current,
                        hex == future,
                        it.registrationEpoch?.toPlainString(),
                        if (hex == current) it.effectiveEpoch?.toPlainString() else null,
                        if (it.registrationEpoch == null) "NODE_QUERY_EXPOSES_EFFECTIVE_EPOCH_ONLY" else null,
                        it.scheduledRetirement?.toPlainString()
                    )
                }

            fun eligibility(hex: String) =
                observation?.takeIf { hex == current }?.let {
                    Eligibility(it.markEpoch?.toPlainString(), it.setEpoch?.toPlainString(), it.eligible, it.selected, it.expired)
                }
            val views = keys
                .findByNetworkKeyAndPoolId(network, pool)
                .map { key ->
                    val hex = key.publicKey.toHexString()
                    val installation = installed[key.id]?.firstOrNull()?.let {
                        val isLatestInstallation = latestInstallation != null &&
                            if (it.id != null || latestInstallation.id != null) {
                                it.id == latestInstallation.id
                            } else {
                                it === latestInstallation
                            }
                        val stale = refreshed == null ||
                            !isLatestInstallation ||
                            it.state != "installed" ||
                            (it.loadedFingerprint != null && it.loadedFingerprint != it.installedFingerprint)
                        Installation(it.state, it.installedFingerprint, it.loadedFingerprint, it.permissionResult, it.observedAt.toString(), stale, it.sanitizedError)
                    }
                    KeyView(key.id, hex, key.proof.toHexString(), true, registration(hex), eligibility(hex), installation)
                }.toMutableList()
            listOfNotNull(current, future).distinct().filter { hex -> views.none { it.publicKeyHex == hex } }.forEach { hex ->
                views.add(KeyView(null, hex, null, false, registration(hex), eligibility(hex), null))
            }
            val point = observation?.let { o ->
                val slot = o.chainSlot
                val hash = o.chainHash
                if (slot != null && hash != null) Point(slot.toPlainString(), hash.toHexString()) else null
            }
            val lastComplete = try {
                chainCoordinator.status(network).lastCompletePoint?.let { Point(it.slot, it.hash) }
            } catch (_: Exception) {
                null
            }
            val affected = mutableListOf<String>()
            if (observation?.registrationEpoch == null) affected.add("registrationEpoch")
            if (observation?.markEpoch == null || observation.setEpoch == null) affected.add("snapshotEpochs")
            if (observation?.eligible == null || observation.expired == null) affected.add("eligibility")
            if (observation?.selected == null) affected.add("selection")
            affected.add("loadedKey")
            val state = ReadState(
                when {
                    observation == null -> "unavailable"
                    refreshed == null -> "stale"
                    affected.isNotEmpty() -> "incomplete"
                    else -> "complete"
                },
                observation?.observedAt?.toString(),
                point,
                lastComplete,
                when {
                    observation == null -> "POOL_OBSERVATION_UNAVAILABLE"
                    refreshed == null -> "POOL_OBSERVATION_NOT_REFRESHED"
                    affected.isNotEmpty() -> "POOL_OBSERVATION_PARTIAL"
                    else -> "POOL_OBSERVATION_CURRENT"
                },
                affected
            )
            val producerNode =
                if (node.type == "pool") {
                    node.parentId?.let(nodes::findByIdOrNull) ?: node
                } else {
                    node
                }
            val usesBulkCredentials =
                if (era.equals("dijkstra", true)) {
                    runCatching { installationService.detectBulkCredentials(host, node, producerNode) }.getOrNull()
                } else {
                    null
                }
            val pendingRestart =
                (node.id != null && node.id in leiosPendingRestartNodeIds) ||
                    (producerNode.id != null && producerNode.id in leiosPendingRestartNodeIds)
            val liveTelemetry =
                leiosLiveTelemetryService?.let { telemetryService ->
                    producerNode.id?.let { id ->
                        val scopedToProducer =
                            node.type == "pool" ||
                                runCatching {
                                    nodes.findAll().any { !it.isDeleted && it.type == "pool" && it.parentId == id }
                                }.getOrDefault(false)
                        telemetryService.snapshot(id, producerNode.name, scopedToProducer)
                    }
                }
            val leiosTracingConfigured =
                if (era.equals("dijkstra", true)) {
                    isLeiosKernelTracingConfigured(producerNode)
                } else {
                    null
                }
            SocketResponse.Success(
                "leios_status",
                Status(
                    requestId = request.requestId,
                    target = target,
                    keys = views,
                    readState = state,
                    era = era,
                    producerNodeId = producerNode.id,
                    producerNodeName = producerNode.name,
                    usesBulkCredentials = usesBulkCredentials,
                    pendingRestart = pendingRestart,
                    liveTelemetry = liveTelemetry,
                    leiosTracingConfigured = leiosTracingConfigured,
                ),
            )
        } catch (e: Exception) {
            log.warn(e) {
                "Leios status failed for node=${request.target.nodeId} host=${request.target.hostId} requestId=${request.requestId}"
            }
            failure("leios_status", request.requestId, "Leios target or observations unavailable")
        }

    @MessageMapping("/leios/activity")
    @SendTo("/topic/messages")
    fun activity(request: LeiosActivityRequest?): SocketResponse<LeiosActivitySnapshot> =
        try {
            val snapshot =
                leiosActivityService?.snapshot(
                    requestId = request?.requestId,
                    requestedEpoch = request?.epoch,
                ) ?: LeiosActivitySnapshot(
                    requestId = request?.requestId,
                    requestedEpoch = request?.epoch,
                    networkKey = null,
                    era = null,
                    availableEpochs = emptyList(),
                    summary =
                        LeiosActivitySummary(
                            epoch = request?.epoch,
                            myPools = LeiosActivityScopeSummary(),
                            network = LeiosActivityScopeSummary(),
                        ),
                    recent = emptyList(),
                )
            SocketResponse.Success("leios_activity", snapshot)
        } catch (e: Exception) {
            log.warn(e) { "Leios activity query failed for requestId=${request?.requestId}" }
            failure("leios_activity", request?.requestId.orEmpty(), "Leios activity unavailable")
        }

    private fun isLeiosKernelTracingConfigured(producerNode: Node): Boolean? {
        val fileRepo = files ?: return null
        val mapper = jsonMapper ?: return null
        val configFile = fileRepo.findByIdOrNull(producerNode.configFileId) ?: return null
        return runCatching {
            val root = mapper.readTree(configFile.content)
            val traceOptions =
                root
                    .path("Configuration")
                    .path("HermodTracing")
                    .path("TraceOptions")
                    .takeIf { it.isObject }
                    ?: root.path("TraceOptions").takeIf { it.isObject }
                    ?: return@runCatching false

            fun effectiveSeverityAllowsInfo(namespace: String): Boolean {
                val parts = namespace.split('.').filter { it.isNotEmpty() }
                val candidates =
                    buildList {
                        for (length in parts.size downTo 1) {
                            add(parts.subList(0, length).joinToString("."))
                        }
                        add("")
                    }
                for (candidate in candidates) {
                    val severity =
                        traceOptions
                            .get(candidate)
                            ?.path("severity")
                            ?.takeIf { it.isString }
                            ?.asString()
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                    if (severity != null) {
                        return severity.equals("Info", ignoreCase = true) ||
                            severity.equals("Debug", ignoreCase = true)
                    }
                }
                return false
            }

            effectiveSeverityAllowsInfo("Leios.Voting.Voted") &&
                effectiveSeverityAllowsInfo("Forge.Loop.ForgedEndorserBlock")
        }.getOrNull()
    }
}
