package com.swiftmako.jormanager.monitors

import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import org.slf4j.Logger
import org.slf4j.LoggerFactory

private const val JORMANAGER_MODE_PROPERTY = "jormanager.mode"
private const val REPAIR_MODE = "repair"

internal fun isMonitorAutoStartupEnabled(extraPredicate: () -> Boolean = { true }): Boolean = System.getProperty(JORMANAGER_MODE_PROPERTY) != REPAIR_MODE && extraPredicate()

internal sealed interface MonitorShutdownMode {
    data object CancelChildrenAndJoinRoot : MonitorShutdownMode

    data object CancelAndJoinRoot : MonitorShutdownMode

    data class DrainAndCancelChildren(
        val drainMillis: Long,
    ) : MonitorShutdownMode
}

internal class CoroutineMonitorLifecycle(
    private val monitorName: String,
    logger: Logger? = null,
    private val autoStartup: () -> Boolean = { true },
    private val onStop: () -> Unit = {},
    private val beforeCancel: suspend () -> Unit = {},
    private val shutdownMode: MonitorShutdownMode = MonitorShutdownMode.CancelChildrenAndJoinRoot,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    shutdownDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : CoroutineScope {
    private val log: Logger by lazy { logger ?: LoggerFactory.getLogger(monitorName) }

    private val job = SupervisorJob()
    private val shutdownScope = CoroutineScope(SupervisorJob() + shutdownDispatcher)

    override val coroutineContext: CoroutineContext =
        job + dispatcher +
            CoroutineExceptionHandler { _, throwable ->
                if (throwable !is CancellationException) {
                    log.error("Uncaught coroutine exception!", throwable)
                }
            }

    @Volatile
    var isShuttingDown: Boolean = false
        private set

    internal val isRootJobActive: Boolean
        get() = job.isActive

    fun isAutoStartup(): Boolean = isMonitorAutoStartupEnabled(autoStartup)

    fun isRunning(): Boolean {
        val isRunning = job.isActive && !job.isCompleted && job.children.count() > 0
        log.info("$monitorName isRunning: $isRunning")
        return isRunning
    }

    fun stop(callback: Runnable) {
        isShuttingDown = true
        onStop()
        shutdownScope.launch {
            beforeCancel()
            when (val mode = shutdownMode) {
                MonitorShutdownMode.CancelChildrenAndJoinRoot -> {
                    job.cancelChildren()
                    job.cancelAndJoin()
                }

                MonitorShutdownMode.CancelAndJoinRoot -> {
                    job.cancelAndJoin()
                }

                is MonitorShutdownMode.DrainAndCancelChildren -> {
                    delay(mode.drainMillis)
                    try {
                        while (true) {
                            val children = job.children.toList()
                            if (children.isEmpty()) break
                            job.cancelChildren()
                            children.joinAll()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                    }
                }
            }
            log.info("$monitorName stopped.")
            callback.run()
        }
    }

    fun stop() {
    }
}

internal class ScopedJobMonitorLifecycle(
    private val enabled: Boolean = true,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    @Volatile
    private var root: Job? = null

    fun isAutoStartup(): Boolean = isMonitorAutoStartupEnabled { enabled }

    fun isRunning(): Boolean = root?.isActive == true

    fun start(block: suspend CoroutineScope.() -> Unit) {
        if (!enabled || isRunning()) return
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        root = scope.coroutineContext[Job]
        scope.launch(block = block)
    }

    fun stop(callback: Runnable) {
        val job = root
        root = null
        if (job == null) {
            callback.run()
        } else {
            job.invokeOnCompletion { callback.run() }
            job.cancel()
        }
    }

    fun stop() {
        root?.cancel()
        root = null
    }
}
