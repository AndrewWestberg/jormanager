package com.swiftmako.jormanager.monitors

import com.swiftmako.jormanager.services.LedgerPruningService
import com.swiftmako.jormanager.services.PruneCancellation
import io.github.oshai.kotlinlogging.KotlinLogging
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.SmartLifecycle
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Component

@Component("ledgerPruneMonitor")
@Lazy(false)
class LedgerPruneMonitor(
    private val ledgerPruningService: LedgerPruningService,
    @param:Value("\${jormanager.ledger.prune.enabled:true}")
    private val enabled: Boolean = true,
    @param:Value("\${jormanager.ledger.prune.initial-delay-ms:$DEFAULT_INITIAL_DELAY_MS}")
    private val initialDelayMs: Long = DEFAULT_INITIAL_DELAY_MS,
    @param:Value("\${jormanager.ledger.prune.interval-ms:$DEFAULT_INTERVAL_MS}")
    private val intervalMs: Long = DEFAULT_INTERVAL_MS,
) : SmartLifecycle {
    private val log = KotlinLogging.logger("LedgerPruneMonitor")
    private val lifecycle = ScopedJobMonitorLifecycle(enabled = enabled)
    private val activeCancellation = AtomicReference<PruneCancellation?>(null)
    private val cancelScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        require(initialDelayMs >= 0L) { "initialDelayMs ($initialDelayMs) cannot be negative" }
        require(intervalMs > 0L) { "intervalMs ($intervalMs) must be positive" }
    }

    override fun isAutoStartup(): Boolean = lifecycle.isAutoStartup()

    override fun isRunning(): Boolean = lifecycle.isRunning()

    override fun start() {
        if (!enabled || isRunning()) return
        val cancellation = PruneCancellation()
        activeCancellation.set(cancellation)
        lifecycle.start {
            try {
                if (initialDelayMs > 0L) {
                    delay(initialDelayMs)
                }
                while (isActive && !cancellation.isCancelled) {
                    try {
                        ledgerPruningService.pruneOnce(
                            onBatchCompleted = { ensureActive() },
                            cancellation = cancellation,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (cancellation.isCancelled || !isActive) {
                            throw CancellationException("Ledger pruning stopped during shutdown", e)
                        }
                        log.error(e) { "Background ledger pruning sweep failed" }
                    }
                    delay(intervalMs)
                }
            } finally {
                activeCancellation.compareAndSet(cancellation, null)
            }
        }
    }

    override fun stop(callback: Runnable) {
        val cancellation = activeCancellation.getAndSet(null)
        if (cancellation == null) {
            lifecycle.stop(callback)
            return
        }
        cancellation.markCancelled()
        val completed = AtomicBoolean(false)
        val watcherRef = AtomicReference<Job?>(null)
        lifecycle.stop {
            completed.set(true)
            watcherRef.getAndSet(null)?.cancel()
            log.info { "LedgerPruneMonitor stopped." }
            callback.run()
        }
        if (!completed.get()) {
            val watcher =
                cancelScope.launch {
                    while (!completed.get()) {
                        cancellation.cancelActiveStatement()
                        delay(CANCEL_RETRY_INTERVAL_MS)
                    }
                }
            watcherRef.set(watcher)
            if (completed.get()) {
                watcher.cancel()
            }
        }
    }

    override fun stop() {
        val cancellation = activeCancellation.getAndSet(null)
        if (cancellation != null) {
            cancellation.markCancelled()
            cancelScope.launch {
                cancellation.cancelActiveStatement()
            }
        }
        lifecycle.stop()
    }

    companion object {
        const val DEFAULT_INITIAL_DELAY_MS = 60_000L
        const val DEFAULT_INTERVAL_MS = 600_000L
        const val CANCEL_RETRY_INTERVAL_MS = 200L
    }
}
