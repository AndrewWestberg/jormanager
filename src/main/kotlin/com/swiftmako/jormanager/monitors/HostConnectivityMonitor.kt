package com.swiftmako.jormanager.monitors

import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.HostKeyMismatchException
import com.swiftmako.jormanager.controllers.utils.SSHClientPool
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.HostPreflightSnapshot
import com.swiftmako.jormanager.repositories.HostRepository
import jakarta.annotation.PreDestroy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.math.max
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import net.schmizz.sshj.common.SSHRuntimeException
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.config.ConfigurableBeanFactory
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Lazy
import org.springframework.context.annotation.Scope
import org.springframework.data.domain.Sort
import org.springframework.data.repository.findByIdOrNull
import org.springframework.messaging.simp.SimpMessagingTemplate
import org.springframework.stereotype.Component

@Component("hostConnectivityMonitor")
@Scope(ConfigurableBeanFactory.SCOPE_SINGLETON)
@Lazy(false)
class HostConnectivityMonitor(
    private val hostRepository: HostRepository,
    private val webSocketTemplateProvider: ObjectProvider<SimpMessagingTemplate>,
    private val startupDelayMillis: Long = DEFAULT_STARTUP_DELAY_MS,
    private val pollIntervalMillis: Long = DEFAULT_POLL_INTERVAL_MS,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val connectionFactory: (Host) -> HostConnection = { HostConnection(it) },
) : SmartLifecycle,
    CoroutineScope {
    @Autowired
    constructor(
        hostRepository: HostRepository,
        webSocketTemplateProvider: ObjectProvider<SimpMessagingTemplate>,
    ) : this(
        hostRepository = hostRepository,
        webSocketTemplateProvider = webSocketTemplateProvider,
        startupDelayMillis = DEFAULT_STARTUP_DELAY_MS,
        pollIntervalMillis = DEFAULT_POLL_INTERVAL_MS,
    )

    private val log by lazy { LoggerFactory.getLogger("HostConnectivityMonitor") }
    private val job = SupervisorJob()
    private val running = AtomicBoolean(false)
    private var pollLoopJob: Job? = null
    private val hostLocks = ConcurrentHashMap<Long, Mutex>()

    override val coroutineContext: CoroutineContext =
        job + Dispatchers.IO +
            CoroutineExceptionHandler { _, throwable ->
                if (throwable !is CancellationException) {
                    log.error("Uncaught coroutine exception in HostConnectivityMonitor!", throwable)
                }
            }

    init {
        require(startupDelayMillis >= 0L) { "startupDelayMillis cannot be negative" }
        require(pollIntervalMillis > 0L) { "pollIntervalMillis must be positive" }
    }

    override fun isAutoStartup(): Boolean = "repair" != System.getProperty("jormanager.mode")

    override fun getPhase(): Int = Integer.MAX_VALUE - 100

    override fun isRunning(): Boolean = running.get() && job.isActive && !job.isCompleted

    override fun start() {
        if (!running.compareAndSet(false, true)) {
            return
        }
        log.info("Starting HostConnectivityMonitor (interval=${pollIntervalMillis}ms)...")
        pollLoopJob =
            launch {
                if (startupDelayMillis > 0L) {
                    delay(startupDelayMillis)
                }
                while (isActive && running.get()) {
                    runCatching {
                        pollAllHosts(broadcast = true)
                    }.onFailure { e ->
                        if (e !is CancellationException) {
                            log.warn("Host connectivity poll cycle encountered an error", e)
                        }
                    }
                    delay(pollIntervalMillis)
                }
            }
    }

    @OptIn(DelicateCoroutinesApi::class)
    override fun stop(callback: Runnable) {
        running.set(false)
        GlobalScope.launch {
            shutdownInternal()
            callback.run()
        }
    }

    override fun stop() {
        running.set(false)
        pollLoopJob?.cancel()
        job.cancelChildren()
        SSHClientPool.shutdown()
    }

    @PreDestroy
    fun onDestroy() {
        stop()
    }

    private suspend fun shutdownInternal() {
        pollLoopJob?.cancel()
        job.cancelChildren()
        job.cancelAndJoin()
        SSHClientPool.shutdown()
        log.info("HostConnectivityMonitor stopped and SSHClientPool shut down.")
    }

    fun removeHostState(hostId: Long?) {
        if (hostId != null) {
            hostLocks.remove(hostId)
        }
    }

    suspend fun pollAllHosts(broadcast: Boolean = true): Pair<Int, Int> {
        val hosts = hostRepository.findAll(Sort.by(Sort.Direction.ASC, "hostname"))
        var checked = 0
        var skipped = 0
        for (host in hosts) {
            val hostId = host.id ?: continue
            if (isSkippedForMismatch(host)) {
                skipped++
                continue
            }
            val updated = pollSavedHost(hostId)
            if (updated != null) {
                checked++
            } else {
                skipped++
            }
        }
        if (broadcast && checked > 0) {
            broadcastHosts()
        }
        return checked to skipped
    }

    suspend fun pollSavedHost(
        hostId: Long,
        broadcast: Boolean = false
    ): Host? {
        val mutex = hostLocks.computeIfAbsent(hostId) { Mutex() }
        return mutex.withLock {
            val current = hostRepository.findByIdOrNull(hostId) ?: return@withLock null
            if (isSkippedForMismatch(current)) {
                return@withLock null
            }
            val now = clockMillis()
            val updated =
                try {
                    val conn = connectionFactory(current)
                    val snapshot = probeConnection(current, conn, ensureNodeHomeDir = false, nowMillis = now)
                    val pinnedFp =
                        if (current.isRemote) {
                            conn.pinnedSshFingerprint()
                                ?: hostRepository.findByIdOrNull(hostId)?.sshFingerprint
                                ?: current.sshFingerprint
                        } else {
                            null
                        }
                    val refreshedBase = hostRepository.findByIdOrNull(hostId) ?: current
                    snapshot.applyTo(
                        refreshedBase.copy(
                            sshFingerprint = if (refreshedBase.isRemote) pinnedFp else null,
                        )
                    )
                } catch (mismatch: HostKeyMismatchException) {
                    val refreshed = hostRepository.findByIdOrNull(hostId) ?: current
                    refreshed.copy(
                        reachable = false,
                        sshLatencyMs = null,
                        lastCheckedAt = now,
                        preflightError = sanitizeDiagnostic(refreshed, mismatch),
                    )
                } catch (e: Throwable) {
                    if (e is CancellationException) {
                        throw e
                    }
                    val refreshed = hostRepository.findByIdOrNull(hostId) ?: current
                    refreshed.copy(
                        reachable = false,
                        sshLatencyMs = null,
                        lastCheckedAt = now,
                        preflightError = sanitizeDiagnostic(refreshed, e),
                    )
                }
            val saved = hostRepository.save(updated)
            if (broadcast) {
                broadcastHosts()
            }
            saved
        }
    }

    fun probeTransientHost(
        host: Host,
        ensureNodeHomeDir: Boolean = false
    ): Pair<HostPreflightSnapshot, String?> {
        val conn = connectionFactory(host)
        val snapshot = probeConnection(host, conn, ensureNodeHomeDir = ensureNodeHomeDir, nowMillis = clockMillis())
        val pinnedFp = if (host.isRemote) conn.pinnedSshFingerprint() else null
        return snapshot to pinnedFp
    }

    private fun broadcastHosts() {
        runCatching {
            val sorted = hostRepository.findAll(Sort.by(Sort.Direction.ASC, "hostname"))
            webSocketTemplateProvider.ifAvailable?.convertAndSend(
                "/topic/messages",
                SocketResponse.Success(type = "hosts", data = sorted),
            )
        }.onFailure { e ->
            log.warn("Unable to broadcast hosts snapshot from HostConnectivityMonitor", e)
        }
    }

    companion object {
        const val DEFAULT_STARTUP_DELAY_MS: Long = 5_000L
        const val DEFAULT_POLL_INTERVAL_MS: Long = 60_000L

        private const val POSIX_PREFLIGHT_SCRIPT: String =
            "os=\"\"; " +
                "if [ -r /etc/os-release ]; then . /etc/os-release; os=\"\${PRETTY_NAME:-\${NAME:-} \${VERSION_ID:-}}\"; fi; " +
                "if [ -z \"\${os# }\" ]; then os=\$(uname -sr 2>/dev/null || echo Linux); fi; " +
                "printf \"JM_OS=%s\\n\" \"\$os\"; " +
                "pid1=\$(ps --no-headers -o comm 1 2>/dev/null || ps -p 1 -o comm= 2>/dev/null || true); " +
                "sysd_active=false; " +
                "if [ \"\$pid1\" = \"systemd\" ] || [ -d /run/systemd/system ]; then sysd_active=true; fi; " +
                "printf \"JM_SYSD_ACTIVE=%s\\n\" \"\$sysd_active\"; " +
                "sysd_ver=\$(systemctl --version 2>/dev/null | head -n 1 || true); " +
                "printf \"JM_SYSD_VER=%s\\n\" \"\$sysd_ver\"; " +
                "if sudo -n -- true >/dev/null 2>&1; then printf \"JM_SUDO=true\\n\"; else printf \"JM_SUDO=false\\n\"; fi; " +
                "if [ \"\$4\" = \"mkdir\" ]; then mkdir -p -- \"\$3\" 2>/dev/null || true; fi; " +
                "if [ -d \"\$3\" ]; then printf \"JM_HOME_EXISTS=true\\n\"; else printf \"JM_HOME_EXISTS=false\\n\"; fi; " +
                "if [ -x \"\$1\" ]; then printf \"JM_CLI_EXISTS=true\\n\"; " +
                "if cli_out=\$(\"${'$'}1\" --version 2>&1); then printf \"JM_CLI_RC=0\\nJM_CLI_VER=%s\\n\" \"\$(printf \"%s\\n\" \"\$cli_out\" | head -n 1)\"; " +
                "else printf \"JM_CLI_RC=1\\nJM_CLI_ERR=%s\\n\" \"\$(printf \"%s\\n\" \"\$cli_out\" | head -n 1)\"; fi; " +
                "elif [ -e \"\$1\" ]; then printf \"JM_CLI_EXISTS=not_exec\\n\"; " +
                "else printf \"JM_CLI_EXISTS=false\\n\"; fi; " +
                "if [ -x \"\$2\" ]; then printf \"JM_NODE_EXISTS=true\\n\"; " +
                "if node_out=\$(\"${'$'}2\" --version 2>&1); then printf \"JM_NODE_RC=0\\nJM_NODE_VER=%s\\n\" \"\$(printf \"%s\\n\" \"\$node_out\" | head -n 1)\"; " +
                "else printf \"JM_NODE_RC=1\\nJM_NODE_ERR=%s\\n\" \"\$(printf \"%s\\n\" \"\$node_out\" | head -n 1)\"; fi; " +
                "elif [ -e \"\$2\" ]; then printf \"JM_NODE_EXISTS=not_exec\\n\"; " +
                "else printf \"JM_NODE_EXISTS=false\\n\"; fi"

        fun isSkippedForMismatch(host: Host): Boolean = host.isRemote && !host.sshMismatchFingerprint.isNullOrBlank()

        fun buildPosixProbeCommand(
            host: Host,
            ensureNodeHomeDir: Boolean
        ): String {
            val mode = if (ensureNodeHomeDir) "mkdir" else "check"
            return "/bin/sh -c '$POSIX_PREFLIGHT_SCRIPT' sh " +
                "'${host.cardanoCliPath}' '${host.cardanoNodePath}' '${host.nodeHomePath}' '$mode'"
        }

        fun probeConnection(
            host: Host,
            conn: HostConnection,
            ensureNodeHomeDir: Boolean,
            nowMillis: Long = System.currentTimeMillis()
        ): HostPreflightSnapshot {
            val startedNs = System.nanoTime()
            val rawOutput = conn.command(buildPosixProbeCommand(host, ensureNodeHomeDir))
            val latencyMs = max(0L, (System.nanoTime() - startedNs) / 1_000_000L)

            if (rawOutput.lineSequence().any { it.startsWith("JM_OS=") || it.startsWith("JM_SYSD_ACTIVE=") }) {
                return parseStructuredProbeOutput(host, rawOutput, latencyMs, nowMillis)
            }

            // Fallback path for mocked HostConnection.command(...) unit tests returning plain OS strings
            if (ensureNodeHomeDir) {
                conn.command("mkdir -p ${host.nodeHomePath}")
            }
            val cliExists = conn.commandFileExists(host.cardanoCliPath)
            val cliVersion =
                if (cliExists) {
                    conn
                        .command("${host.cardanoCliPath} --version")
                        .lineSequence()
                        .firstOrNull()
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            val nodeExists = conn.commandFileExists(host.cardanoNodePath)
            val nodeVersion =
                if (nodeExists) {
                    conn
                        .command("${host.cardanoNodePath} --version")
                        .lineSequence()
                        .firstOrNull()
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                } else {
                    null
                }
            val homeExists = if (ensureNodeHomeDir) true else conn.commandFileExists(host.nodeHomePath)
            return HostPreflightSnapshot(
                reachable = true,
                osRelease =
                    rawOutput
                        .lineSequence()
                        .firstOrNull()
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() },
                systemdActive = null,
                systemdVersion = null,
                passwordlessSudo = null,
                cardanoNodeVersion = nodeVersion,
                cardanoCliVersion = cliVersion,
                nodeHomeExists = homeExists,
                sshLatencyMs = latencyMs,
                lastCheckedAt = nowMillis,
                preflightError = buildCapabilityWarning(host, cliVersion, nodeVersion, homeExists, null, null),
                cliMissingReason = if (!cliExists) "File at '${host.cardanoCliPath}' does not exist." else null,
                nodeMissingReason = if (!nodeExists) "File at '${host.cardanoNodePath}' does not exist." else null,
            )
        }

        fun parseStructuredProbeOutput(
            host: Host,
            rawOutput: String,
            latencyMs: Long,
            nowMillis: Long
        ): HostPreflightSnapshot {
            val kv = LinkedHashMap<String, String>()
            rawOutput.lineSequence().forEach { line ->
                val idx = line.indexOf('=')
                if (idx > 0) {
                    val key = line.substring(0, idx).trim()
                    val value = line.substring(idx + 1).trim()
                    kv[key] = value
                }
            }
            val osRelease = kv["JM_OS"]?.takeIf { it.isNotBlank() }?.take(255)
            val systemdActive = kv["JM_SYSD_ACTIVE"]?.equals("true", ignoreCase = true)
            val systemdVersion = kv["JM_SYSD_VER"]?.takeIf { it.isNotBlank() }?.take(128)
            val passwordlessSudo = kv["JM_SUDO"]?.equals("true", ignoreCase = true)
            val nodeHomeExists = kv["JM_HOME_EXISTS"]?.equals("true", ignoreCase = true)

            val cliExistsState = kv["JM_CLI_EXISTS"]
            val cliRc = kv["JM_CLI_RC"]
            val cardanoCliVersion =
                if (cliExistsState == "true" && cliRc == "0") {
                    kv["JM_CLI_VER"]?.takeIf { it.isNotBlank() }?.take(255)
                } else {
                    null
                }
            val cliMissingReason =
                when {
                    cliExistsState == "false" -> "cardano-cli binary at '${host.cardanoCliPath}' does not exist."
                    cliExistsState == "not_exec" -> "cardano-cli binary at '${host.cardanoCliPath}' is not executable."
                    cliRc != null && cliRc != "0" ->
                        "cardano-cli at '${host.cardanoCliPath}' failed '--version': ${kv["JM_CLI_ERR"].orEmpty().take(180)}"
                    cardanoCliVersion == null -> "cardano-cli at '${host.cardanoCliPath}' did not report a version."
                    else -> null
                }

            val nodeExistsState = kv["JM_NODE_EXISTS"]
            val nodeRc = kv["JM_NODE_RC"]
            val cardanoNodeVersion =
                if (nodeExistsState == "true" && nodeRc == "0") {
                    kv["JM_NODE_VER"]?.takeIf { it.isNotBlank() }?.take(255)
                } else {
                    null
                }
            val nodeMissingReason =
                when {
                    nodeExistsState == "false" -> "cardano-node binary at '${host.cardanoNodePath}' does not exist."
                    nodeExistsState == "not_exec" -> "cardano-node binary at '${host.cardanoNodePath}' is not executable."
                    nodeRc != null && nodeRc != "0" ->
                        "cardano-node at '${host.cardanoNodePath}' failed '--version': ${kv["JM_NODE_ERR"].orEmpty().take(180)}"
                    cardanoNodeVersion == null -> "cardano-node at '${host.cardanoNodePath}' did not report a version."
                    else -> null
                }

            return HostPreflightSnapshot(
                reachable = true,
                osRelease = osRelease,
                systemdActive = systemdActive,
                systemdVersion = systemdVersion,
                passwordlessSudo = passwordlessSudo,
                cardanoNodeVersion = cardanoNodeVersion,
                cardanoCliVersion = cardanoCliVersion,
                nodeHomeExists = nodeHomeExists,
                sshLatencyMs = latencyMs,
                lastCheckedAt = nowMillis,
                preflightError =
                    buildCapabilityWarning(
                        host = host,
                        cliVersion = cardanoCliVersion,
                        nodeVersion = cardanoNodeVersion,
                        nodeHomeExists = nodeHomeExists,
                        cliMissingReason = cliMissingReason,
                        nodeMissingReason = nodeMissingReason,
                    ),
                cliMissingReason = cliMissingReason,
                nodeMissingReason = nodeMissingReason,
            )
        }

        private fun buildCapabilityWarning(
            host: Host,
            cliVersion: String?,
            nodeVersion: String?,
            nodeHomeExists: Boolean?,
            cliMissingReason: String?,
            nodeMissingReason: String?,
        ): String? {
            val issues = mutableListOf<String>()
            if (nodeVersion == null) {
                issues += nodeMissingReason ?: "cardano-node unavailable at '${host.cardanoNodePath}'."
            }
            if (cliVersion == null) {
                issues += cliMissingReason ?: "cardano-cli unavailable at '${host.cardanoCliPath}'."
            }
            if (nodeHomeExists == false) {
                issues += "Node home directory '${host.nodeHomePath}' does not exist."
            }
            return issues.takeIf { it.isNotEmpty() }?.joinToString(" ")?.take(512)
        }

        fun sanitizeDiagnostic(
            host: Host,
            error: Throwable
        ): String {
            var current: Throwable? = error
            val visited = HashSet<Throwable>()
            while (current != null && visited.add(current)) {
                if (current is HostKeyMismatchException) {
                    return current.message ?: HostKeyMismatchException.buildMessage(
                        current.hostname,
                        current.sshPort,
                        current.expectedFingerprint,
                        current.receivedFingerprint,
                    )
                }
                current = current.cause
            }
            val rootMessage =
                generateSequence(error) { it.cause }
                    .mapNotNull { it.message?.trim()?.takeIf(String::isNotEmpty) }
                    .lastOrNull()
            val targetLabel = if (host.isRemote) "${host.hostname}:${host.sshPort}" else host.hostname.ifBlank { "localhost" }
            val detail =
                rootMessage
                    ?.replace(Regex("[\\r\\n]+"), " ")
                    ?.take(360)
            return when {
                detail.isNullOrBlank() && error is SSHRuntimeException ->
                    "Unable to establish SSH session with $targetLabel."
                detail.isNullOrBlank() ->
                    "Unable to probe host $targetLabel (${error.javaClass.simpleName})."
                else -> detail
            }.take(512)
        }
    }
}
