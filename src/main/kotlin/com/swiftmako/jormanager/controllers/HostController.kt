package com.swiftmako.jormanager.controllers

import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.HostKeyMismatchException
import com.swiftmako.jormanager.controllers.utils.SSHClientPool
import com.swiftmako.jormanager.controllers.utils.SshFingerprints
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.HostDefaultsResponse
import com.swiftmako.jormanager.model.HostDeleteRequest
import com.swiftmako.jormanager.model.HostDeleteResult
import com.swiftmako.jormanager.model.HostFingerprintRequest
import com.swiftmako.jormanager.model.HostFingerprintResult
import com.swiftmako.jormanager.model.HostPreflightRequest
import com.swiftmako.jormanager.model.HostPreflightResult
import com.swiftmako.jormanager.monitors.HostConnectivityMonitor
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.KeyInstallationRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.runBlocking
import net.schmizz.sshj.common.SSHRuntimeException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.ConfigurableBeanFactory.SCOPE_SINGLETON
import org.springframework.context.annotation.Scope
import org.springframework.data.domain.Sort
import org.springframework.data.repository.findByIdOrNull
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.messaging.handler.annotation.MessageMapping
import org.springframework.messaging.handler.annotation.SendTo
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.stereotype.Controller
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

@Controller
@Scope(SCOPE_SINGLETON)
class HostController(
    private val hostRepository: HostRepository,
    private val walletUtils: WalletUtils,
    private val webSocketTemplateProvider: ObjectProvider<SimpMessagingTemplate>,
    private val nodeRepository: NodeRepository? = null,
    private val keyInstallationRepository: KeyInstallationRepository? = null,
    private val jdbcTemplate: JdbcTemplate? = null,
    private val hostConnectivityMonitorProvider: ObjectProvider<HostConnectivityMonitor>? = null,
    private val connectionFactory: (Host) -> HostConnection = { HostConnection(it) },
) {
    @Autowired
    constructor(
        hostRepository: HostRepository,
        walletUtils: WalletUtils,
        webSocketTemplateProvider: ObjectProvider<SimpMessagingTemplate>,
        nodeRepository: NodeRepository,
        keyInstallationRepository: KeyInstallationRepository,
        jdbcTemplate: JdbcTemplate,
        hostConnectivityMonitorProvider: ObjectProvider<HostConnectivityMonitor>,
    ) : this(
        hostRepository = hostRepository,
        walletUtils = walletUtils,
        webSocketTemplateProvider = webSocketTemplateProvider,
        nodeRepository = nodeRepository,
        keyInstallationRepository = keyInstallationRepository,
        jdbcTemplate = jdbcTemplate,
        hostConnectivityMonitorProvider = hostConnectivityMonitorProvider,
        connectionFactory = { HostConnection(it) },
    )

    constructor(
        hostRepository: HostRepository,
        walletUtils: WalletUtils,
        webSocketTemplateProvider: ObjectProvider<SimpMessagingTemplate>,
    ) : this(
        hostRepository = hostRepository,
        walletUtils = walletUtils,
        webSocketTemplateProvider = webSocketTemplateProvider,
        nodeRepository = null,
        keyInstallationRepository = null,
        jdbcTemplate = null,
        hostConnectivityMonitorProvider = null,
        connectionFactory = { HostConnection(it) },
    )

    private val log by lazy { LoggerFactory.getLogger("HostController") }

    private fun sortedHosts(): List<Host> = hostRepository.findAll(Sort.by(Sort.Direction.ASC, "hostname"))

    private fun runAfterCommit(action: () -> Unit) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                object : TransactionSynchronization {
                    override fun afterCommit() {
                        action()
                    }
                }
            )
        } else {
            action()
        }
    }

    private fun broadcastHosts() {
        runCatching {
            webSocketTemplateProvider.ifAvailable?.convertAndSend(
                "/topic/messages",
                SocketResponse.Success(type = "hosts", data = sortedHosts()),
            )
        }.onFailure { e ->
            log.warn("Unable to broadcast hosts update", e)
        }
    }

    @MessageMapping("/hosts")
    @SendTo("/topic/messages")
    fun getHosts(): SocketResponse<List<Host>> = SocketResponse.Success(type = "hosts", data = sortedHosts())

    @MessageMapping("/host/defaults")
    @SendTo("/topic/messages")
    fun getHostDefaults(): SocketResponse<HostDefaultsResponse> =
        SocketResponse.Success(
            type = "host_defaults",
            data = HostDefaultsResponse(localUser = resolveLocalRuntimeUser()),
        )

    @MessageMapping("/addhost")
    @SendTo("/topic/messages")
    @Transactional
    fun addHost(host: Host): SocketResponse<String> {
        val normalizedType = host.type.trim().lowercase()
        if (normalizedType != "local" && normalizedType != "remote") {
            return addHostFailure("INVALID_HOST_CONFIG", "Host type must be 'local' or 'remote'.", "abort")
        }
        val normalizedHostname = host.hostname.trim()
        if (normalizedHostname.isBlank() || normalizedHostname.any { it.isWhitespace() || it.isISOControl() }) {
            return addHostFailure("INVALID_HOST_CONFIG", "Hostname is required and cannot contain whitespace.", "abort")
        }
        val normalizedUser = host.sshUser.trim()
        if (normalizedUser.isBlank() || normalizedUser.any { it.isWhitespace() || it.isISOControl() }) {
            return addHostFailure(
                "INVALID_HOST_CONFIG",
                if (normalizedType == "remote") {
                    "SSH user is required for remote hosts."
                } else {
                    "Runtime user is required for local hosts so systemd services run under a valid account."
                },
                "abort",
            )
        }
        if (normalizedType == "remote" && host.sshPort !in 1..65535) {
            return addHostFailure("INVALID_HOST_CONFIG", "SSH port must be between 1 and 65535.", "abort")
        }
        val normalizedPem = if (normalizedType == "remote") host.sshPemPath.trim() else ""
        if (normalizedType == "remote" && normalizedPem.isBlank()) {
            return addHostFailure("INVALID_HOST_CONFIG", "SSH private key path is required for remote hosts.", "abort")
        }
        val normalizedCliPath = host.cardanoCliPath.trim()
        val normalizedNodePath = host.cardanoNodePath.trim()
        val normalizedHomePath = host.nodeHomePath.trim()
        val invalidPathMessage =
            validateHostPath("cardano-cli path", normalizedCliPath)
                ?: validateHostPath("cardano-node path", normalizedNodePath)
                ?: validateHostPath("Node home path", normalizedHomePath)
        if (invalidPathMessage != null) {
            return addHostFailure("INVALID_HOST_CONFIG", invalidPathMessage, "abort")
        }

        val requestedId = host.id
        val existingHost =
            if (requestedId != null) {
                hostRepository.findByIdOrNull(requestedId)
                    ?: return addHostFailure("HOST_NOT_FOUND", "Host not found.", "abort")
            } else {
                null
            }

        val normalizedHost =
            host.copy(
                type = normalizedType,
                hostname = normalizedHostname,
                sshUser = normalizedUser,
                sshPort = if (normalizedType == "remote") host.sshPort else 22,
                sshPemPath = normalizedPem,
                cardanoCliPath = normalizedCliPath,
                cardanoNodePath = normalizedNodePath,
                nodeHomePath = normalizedHomePath,
            )

        // When creating a new host or editing a host's remote endpoint (type, hostname, or sshPort),
        // probe with id = null so TOFU validation never writes a false sshMismatchFingerprint onto the
        // existing database row before save. When hostname and sshPort are unchanged on an existing
        // remote host, preserve existingHost.id and existingHost.sshFingerprint so key rotation still
        // triggers HOST_KEY_MISMATCH.
        val remoteEndpointChanged =
            existingHost == null ||
                !existingHost.isRemote ||
                existingHost.hostname != normalizedHost.hostname ||
                existingHost.sshPort != normalizedHost.sshPort
        val existingPoolConfigChanged =
            existingHost != null &&
                (
                    !normalizedHost.isRemote ||
                        remoteEndpointChanged ||
                        existingHost.sshUser != normalizedHost.sshUser ||
                        existingHost.sshPemPath != normalizedHost.sshPemPath
                )

        val probeHost =
            when {
                !normalizedHost.isRemote ->
                    normalizedHost.copy(
                        id = existingHost?.id,
                        sshFingerprint = null,
                        sshMismatchFingerprint = null,
                    )
                remoteEndpointChanged ->
                    normalizedHost
                        .copy(
                            id = null,
                            sshFingerprint = null,
                            sshMismatchFingerprint = null,
                        ).also { SSHClientPool.evict(it) }
                else -> {
                    if (existingHost.sshUser != normalizedHost.sshUser ||
                        existingHost.sshPemPath != normalizedHost.sshPemPath
                    ) {
                        SSHClientPool.evictForHost(existingHost.id)
                    }
                    normalizedHost.copy(
                        id = existingHost.id,
                        sshFingerprint = existingHost.sshFingerprint,
                        sshMismatchFingerprint = existingHost.sshMismatchFingerprint,
                    )
                }
            }

        try {
            val hostConnection = connectionFactory(probeHost)
            val snapshot =
                HostConnectivityMonitor.probeConnection(
                    host = probeHost,
                    conn = hostConnection,
                    ensureNodeHomeDir = true,
                )

            if (snapshot.cardanoCliVersion.isNullOrBlank()) {
                evictProbePool(probeHost)
                return addHostFailure(
                    "BINARY_VALIDATION_FAILED",
                    snapshot.cliMissingReason ?: "File at '${probeHost.cardanoCliPath}' does not exist or failed '--version'.",
                    "abort",
                )
            }
            if (snapshot.cardanoNodeVersion.isNullOrBlank()) {
                evictProbePool(probeHost)
                return addHostFailure(
                    "BINARY_VALIDATION_FAILED",
                    snapshot.nodeMissingReason ?: "File at '${probeHost.cardanoNodePath}' does not exist or failed '--version'.",
                    "abort",
                )
            }

            val pinnedFingerprint =
                if (probeHost.isRemote) {
                    hostConnection.pinnedSshFingerprint()
                        ?: existingHost?.takeIf { !remoteEndpointChanged }?.let {
                            hostRepository.findByIdOrNull(it.id!!)?.sshFingerprint ?: it.sshFingerprint
                        }
                        ?: probeHost.sshFingerprint
                        ?: throw SSHRuntimeException("Failed to record SSH host key fingerprint for ${probeHost.hostname}!")
                } else {
                    null
                }

            val cleanSnapshot = snapshot.copy(preflightError = null)
            if (existingHost != null) {
                hostRepository.save(
                    cleanSnapshot.applyTo(
                        existingHost.copy(
                            type = normalizedHost.type,
                            hostname = normalizedHost.hostname,
                            sshUser = normalizedHost.sshUser,
                            sshPort = normalizedHost.sshPort,
                            sshPemPath = normalizedHost.sshPemPath,
                            cardanoCliPath = normalizedHost.cardanoCliPath,
                            cardanoNodePath = normalizedHost.cardanoNodePath,
                            nodeHomePath = normalizedHost.nodeHomePath,
                            sshFingerprint = pinnedFingerprint,
                            sshMismatchFingerprint = null,
                        )
                    )
                )
                runAfterCommit {
                    if (existingPoolConfigChanged) {
                        SSHClientPool.evictForHost(existingHost.id)
                    }
                    SSHClientPool.currentStore().invalidateCache(existingHost.id)
                    broadcastHosts()
                }
            } else {
                hostRepository.save(
                    cleanSnapshot.applyTo(
                        normalizedHost.copy(
                            id = null,
                            sshFingerprint = pinnedFingerprint,
                            sshMismatchFingerprint = null,
                        )
                    )
                )
                runAfterCommit {
                    broadcastHosts()
                }
            }
            val hostInfo =
                buildString {
                    append(snapshot.osRelease ?: normalizedHost.hostname)
                    append(" | cardano-cli: ")
                    append(snapshot.cardanoCliVersion)
                    append(" | cardano-node: ")
                    append(snapshot.cardanoNodeVersion)
                }
            return SocketResponse.Success(type = "addhost", data = hostInfo)
        } catch (e: Throwable) {
            evictProbePool(probeHost)
            log.error("Error validating host ${normalizedHost.hostname}", e)
            if (hasHostKeyMismatch(e)) {
                return SocketResponse.Error(type = "addhost", exception = e)
            }
            val code =
                when (e) {
                    is SSHRuntimeException, is IOException -> "HOST_CONNECTION_FAILED"
                    is IllegalArgumentException -> "INVALID_HOST_CONFIG"
                    else -> "HOST_VALIDATION_FAILED"
                }
            return addHostFailure(
                code = code,
                message = HostConnectivityMonitor.sanitizeDiagnostic(probeHost, e),
                retryDisposition = "retry",
            )
        } finally {
            if (probeHost.isRemote && probeHost.id == null) {
                SSHClientPool.evict(probeHost)
            }
        }
    }

    @MessageMapping("/host/preflight")
    @SendTo("/topic/messages")
    fun runHostPreflight(request: HostPreflightRequest): SocketResponse<HostPreflightResult> {
        val responseType = "host_preflight"
        if (!isValidUuid(request.requestId)) {
            return preflightFailure(request.requestId, null, "INVALID_REQUEST", "Invalid request identifier.")
        }

        val monitor =
            hostConnectivityMonitorProvider?.ifAvailable
                ?: HostConnectivityMonitor(hostRepository, webSocketTemplateProvider)

        if (request.hostId != null) {
            val existing =
                hostRepository.findByIdOrNull(request.hostId)
                    ?: return preflightFailure(request.requestId, request.hostId, "HOST_NOT_FOUND", "Host not found.")
            if (HostConnectivityMonitor.isSkippedForMismatch(existing)) {
                return preflightFailure(
                    request.requestId,
                    request.hostId,
                    "HOST_KEY_MISMATCH",
                    "Preflight blocked for ${existing.hostname}: resolve the SSH host key mismatch before polling.",
                )
            }
            val updated = runBlocking { monitor.pollSavedHost(request.hostId, broadcast = true) }
            if (updated == null) {
                return preflightFailure(
                    request.requestId,
                    request.hostId,
                    "PREFLIGHT_SKIPPED",
                    "Host ${existing.hostname} could not be probed.",
                )
            }
            val message =
                if (updated.reachable == true) {
                    "Preflight completed for ${updated.hostname}."
                } else {
                    "Host ${updated.hostname} is unreachable: ${updated.preflightError ?: "connection failed"}"
                }
            return SocketResponse.Success(
                type = responseType,
                data =
                    HostPreflightResult(
                        requestId = request.requestId,
                        hostId = request.hostId,
                        checkedCount = 1,
                        skippedCount = 0,
                        message = message,
                    ),
            )
        }

        val (checked, skipped) = runBlocking { monitor.pollAllHosts(broadcast = true) }
        if (checked == 0) {
            broadcastHosts()
        }
        val summary =
            if (skipped > 0) {
                "Completed preflight on $checked host(s) ($skipped skipped due to SSH key mismatch)."
            } else {
                "Completed preflight on $checked host(s)."
            }
        return SocketResponse.Success(
            type = responseType,
            data =
                HostPreflightResult(
                    requestId = request.requestId,
                    hostId = null,
                    checkedCount = checked,
                    skippedCount = skipped,
                    message = summary,
                ),
        )
    }

    @MessageMapping("/host/delete")
    @SendTo("/topic/messages")
    @Transactional
    fun deleteHost(request: HostDeleteRequest): SocketResponse<HostDeleteResult> {
        if (!isValidUuid(request.requestId)) {
            return deleteFailure(request.requestId, request.hostId, "INVALID_REQUEST", "Invalid request identifier.")
        }
        if (!walletUtils.isValidSpendingPassword(request.spendingPassword)) {
            return deleteFailure(request.requestId, request.hostId, "UNAUTHORIZED", "Invalid spending password!")
        }
        val existing =
            hostRepository.findByIdOrNull(request.hostId)
                ?: return deleteFailure(request.requestId, request.hostId, "HOST_NOT_FOUND", "Host not found.")

        val hostId = requireNotNull(existing.id)
        val nodeCount = nodeRepository?.countActiveForHost(hostId)?.toLong() ?: 0L
        val keyInstallationCount = keyInstallationRepository?.countByHostId(hostId) ?: 0L
        val activeLeiosPreviewCount =
            jdbcTemplate?.queryForObject(
                "SELECT COUNT(*) FROM leios_install_previews WHERE host_id = ? AND state NOT IN ('installed', 'failed')",
                Long::class.java,
                hostId,
            ) ?: 0L

        if (nodeCount > 0L || keyInstallationCount > 0L || activeLeiosPreviewCount > 0L) {
            val reasons = mutableListOf<String>()
            if (nodeCount > 0L) {
                reasons += "$nodeCount node record(s)"
            }
            if (keyInstallationCount > 0L) {
                reasons += "$keyInstallationCount Leios key installation(s)"
            }
            if (activeLeiosPreviewCount > 0L) {
                reasons += "$activeLeiosPreviewCount active Leios installation preview(s)"
            }
            return deleteFailure(
                requestId = request.requestId,
                hostId = hostId,
                code = "HOST_IN_USE",
                message =
                    "Cannot delete ${existing.hostname} while ${reasons.joinToString(", ")} reference this host.",
            )
        }

        jdbcTemplate?.update(
            "DELETE FROM leios_install_previews WHERE host_id = ? AND state IN ('installed', 'failed')",
            hostId,
        )
        hostRepository.delete(existing)
        runAfterCommit {
            SSHClientPool.evictForHost(hostId)
            hostConnectivityMonitorProvider?.ifAvailable?.removeHostState(hostId)
            broadcastHosts()
        }
        log.info("Deleted host ${existing.hostname} (id=$hostId)")
        return SocketResponse.Success(
            type = "host_deleted",
            data =
                HostDeleteResult(
                    requestId = request.requestId,
                    hostId = hostId,
                    message = "Deleted host ${existing.hostname}.",
                ),
        )
    }

    @MessageMapping("/host/fingerprint")
    @SendTo("/topic/messages")
    @Transactional
    fun updateHostFingerprint(request: HostFingerprintRequest): SocketResponse<HostFingerprintResult> {
        val responseType = "host_fingerprint_updated"
        if (!isValidUuid(request.requestId)) {
            return fingerprintFailure(request.requestId, "INVALID_REQUEST", "Invalid request identifier.")
        }

        if (!walletUtils.isValidSpendingPassword(request.spendingPassword)) {
            return fingerprintFailure(request.requestId, "UNAUTHORIZED", "Invalid spending password!")
        }

        val existing =
            hostRepository.findByIdOrNull(request.hostId)
                ?: return fingerprintFailure(request.requestId, "HOST_NOT_FOUND", "Host not found.")

        if (!existing.isRemote) {
            return fingerprintFailure(request.requestId, "INVALID_HOST_TYPE", "Local hosts do not use SSH host key fingerprints.")
        }

        return when (request.action) {
            "reset" -> {
                val saved =
                    hostRepository.save(
                        existing.copy(
                            sshFingerprint = null,
                            sshMismatchFingerprint = null,
                        )
                    )
                runAfterCommit {
                    SSHClientPool.evictForHost(saved.id)
                    broadcastHosts()
                }
                log.info("Reset SSH host key fingerprint for ${saved.hostname}:${saved.sshPort} (id=${saved.id})")
                SocketResponse.Success(
                    type = responseType,
                    data =
                        HostFingerprintResult(
                            requestId = request.requestId,
                            hostId = requireNotNull(saved.id),
                            action = "reset",
                            sshFingerprint = null,
                            message = "SSH host key fingerprint reset for ${saved.hostname}. Next connection will record a fresh fingerprint (TOFU).",
                        ),
                )
            }

            "accept" -> {
                val mismatchFp = existing.sshMismatchFingerprint
                val requestedFp = request.fingerprint?.trim()
                if (mismatchFp.isNullOrBlank()) {
                    return fingerprintFailure(
                        request.requestId,
                        "NO_ACTIVE_MISMATCH",
                        "No pending mismatched SSH fingerprint exists for ${existing.hostname}.",
                    )
                }
                if (!requestedFp.isNullOrBlank() && !SshFingerprints.matches(mismatchFp, requestedFp)) {
                    return fingerprintFailure(
                        request.requestId,
                        "MISMATCH_CHANGED",
                        "The received SSH fingerprint changed since you opened this prompt; review the latest fingerprint before accepting.",
                    )
                }
                if (!SshFingerprints.isValidSha256Fingerprint(mismatchFp)) {
                    return fingerprintFailure(
                        request.requestId,
                        "INVALID_FINGERPRINT",
                        "Received SSH fingerprint format is invalid.",
                    )
                }
                val saved =
                    hostRepository.save(
                        existing.copy(
                            sshFingerprint = mismatchFp,
                            sshMismatchFingerprint = null,
                        )
                    )
                runAfterCommit {
                    SSHClientPool.evictForHost(saved.id)
                    broadcastHosts()
                }
                log.info("Accepted updated SSH host key fingerprint for ${saved.hostname}:${saved.sshPort} (id=${saved.id}): $mismatchFp")
                SocketResponse.Success(
                    type = responseType,
                    data =
                        HostFingerprintResult(
                            requestId = request.requestId,
                            hostId = requireNotNull(saved.id),
                            action = "accept",
                            sshFingerprint = saved.sshFingerprint,
                            message = "Updated trusted SSH host key fingerprint for ${saved.hostname}.",
                        ),
                )
            }

            "update" -> {
                val newFp = request.fingerprint?.trim().orEmpty()
                if (!SshFingerprints.isValidSha256Fingerprint(newFp)) {
                    return fingerprintFailure(
                        request.requestId,
                        "INVALID_FINGERPRINT",
                        "Invalid SSH fingerprint format. Expected 'SHA256:<43-char-base64>'.",
                    )
                }
                val saved =
                    hostRepository.save(
                        existing.copy(
                            sshFingerprint = newFp,
                            sshMismatchFingerprint = null,
                        )
                    )
                runAfterCommit {
                    SSHClientPool.evictForHost(saved.id)
                    broadcastHosts()
                }
                log.info("Manually updated SSH host key fingerprint for ${saved.hostname}:${saved.sshPort} (id=${saved.id}): $newFp")
                SocketResponse.Success(
                    type = responseType,
                    data =
                        HostFingerprintResult(
                            requestId = request.requestId,
                            hostId = requireNotNull(saved.id),
                            action = "update",
                            sshFingerprint = saved.sshFingerprint,
                            message = "Saved SSH host key fingerprint for ${saved.hostname}.",
                        ),
                )
            }

            else ->
                fingerprintFailure(
                    request.requestId,
                    "INVALID_ACTION",
                    "Unsupported fingerprint action '${request.action}'.",
                )
        }
    }

    private fun evictProbePool(probeHost: Host) {
        if (!probeHost.isRemote) return
        if (probeHost.id != null) {
            SSHClientPool.evictForHost(probeHost.id)
        } else {
            SSHClientPool.evict(probeHost)
        }
    }

    private fun validateHostPath(
        label: String,
        path: String
    ): String? {
        if (path.isBlank()) {
            return "$label is required."
        }
        if (path.any { it == '\'' || it.isISOControl() }) {
            return "$label contains unsupported control or quote characters."
        }
        return null
    }

    private fun isValidUuid(value: String): Boolean =
        try {
            UUID.fromString(value)
            true
        } catch (_: IllegalArgumentException) {
            false
        }

    private fun hasHostKeyMismatch(error: Throwable?): Boolean {
        var current = error
        val visited = HashSet<Throwable>()
        while (current != null && visited.add(current)) {
            if (current is HostKeyMismatchException) {
                return true
            }
            current = current.cause
        }
        return false
    }

    private fun addHostFailure(
        code: String,
        message: String,
        retryDisposition: String,
    ): SocketResponse.Error =
        SocketResponse.Error(
            type = "addhost",
            exception =
                SocketResponse.PublicFailure(
                    code = code,
                    message = message,
                    operation = "addhost",
                    retryDisposition = retryDisposition,
                ),
        )

    private fun preflightFailure(
        requestId: String,
        hostId: Long?,
        code: String,
        message: String,
    ): SocketResponse.Error =
        SocketResponse.Error(
            type = "host_preflight",
            exception =
                SocketResponse.PublicFailure(
                    code = code,
                    message = message,
                    operation = "host_preflight",
                    retryDisposition = "abort",
                    requestId = requestId.takeIf { it.isNotBlank() },
                    target = hostId?.let { "host:$it" },
                ),
        )

    private fun deleteFailure(
        requestId: String,
        hostId: Long,
        code: String,
        message: String,
    ): SocketResponse.Error =
        SocketResponse.Error(
            type = "host_deleted",
            exception =
                SocketResponse.PublicFailure(
                    code = code,
                    message = message,
                    operation = "host_deleted",
                    retryDisposition = "abort",
                    requestId = requestId.takeIf { it.isNotBlank() },
                    target = if (hostId >= 0L) "host:$hostId" else null,
                ),
        )

    private fun fingerprintFailure(
        requestId: String,
        code: String,
        message: String
    ): SocketResponse.Error =
        SocketResponse.Error(
            type = "host_fingerprint_updated",
            exception =
                SocketResponse.PublicFailure(
                    code = code,
                    message = message,
                    operation = "host_fingerprint_updated",
                    retryDisposition = "abort",
                    requestId = requestId,
                ),
        )

    companion object {
        fun resolveLocalRuntimeUser(): String =
            System
                .getProperty("user.name")
                .orEmpty()
                .trim()
                .ifBlank { System.getenv("USER").orEmpty().trim() }
    }
}
