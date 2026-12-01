package com.swiftmako.jormanager.monitors

import com.google.common.truth.Truth.assertThat
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import org.slf4j.Logger
import org.springframework.context.SmartLifecycle

class MonitorLifecycleTest {
    @Test
    fun repairModeStartupGatingAppliesAcrossBothHelpersAndAllSevenMonitors() {
        withModeProperty(null) {
            assertThat(isMonitorAutoStartupEnabled()).isTrue()
            assertThat(CoroutineMonitorLifecycle("TestMonitor").isAutoStartup()).isTrue()
            assertThat(ScopedJobMonitorLifecycle().isAutoStartup()).isTrue()
            assertThat(ScopedJobMonitorLifecycle(enabled = false).isAutoStartup()).isFalse()

            val blankKeyPooltool = createPooltoolMonitor(apiKey = "   ")
            val configuredPooltool = createPooltoolMonitor(apiKey = "pooltool-secret")
            val disabledPrune = LedgerPruneMonitor(mockk(relaxed = true), enabled = false)
            val enabledPrune = LedgerPruneMonitor(mockk(relaxed = true), enabled = true)

            assertThat(blankKeyPooltool.isAutoStartup()).isFalse()
            assertThat(configuredPooltool.isAutoStartup()).isTrue()
            assertThat(disabledPrune.isAutoStartup()).isFalse()
            assertThat(enabledPrune.isAutoStartup()).isTrue()
            assertThat(createBlockMonitor().isAutoStartup()).isTrue()
            assertThat(createWalletMonitor().isAutoStartup()).isTrue()
            assertThat(EnvironmentMonitor(mockk(relaxed = true), mockk(relaxed = true)).isAutoStartup()).isTrue()
            assertThat(createNodeMonitor().isAutoStartup()).isTrue()
            assertThat(createChainMonitor().isAutoStartup()).isTrue()
        }

        withModeProperty("repair") {
            assertThat(isMonitorAutoStartupEnabled()).isFalse()
            assertThat(CoroutineMonitorLifecycle("TestMonitor").isAutoStartup()).isFalse()
            assertThat(ScopedJobMonitorLifecycle(enabled = true).isAutoStartup()).isFalse()
            assertThat(createPooltoolMonitor(apiKey = "pooltool-secret").isAutoStartup()).isFalse()
            assertThat(LedgerPruneMonitor(mockk(relaxed = true), enabled = true).isAutoStartup()).isFalse()
            assertThat(createBlockMonitor().isAutoStartup()).isFalse()
            assertThat(createWalletMonitor().isAutoStartup()).isFalse()
            assertThat(EnvironmentMonitor(mockk(relaxed = true), mockk(relaxed = true)).isAutoStartup()).isFalse()
            assertThat(createNodeMonitor().isAutoStartup()).isFalse()
            assertThat(createChainMonitor().isAutoStartup()).isFalse()
        }
    }

    @Test
    fun coroutineMonitorLifecycleLogsUncaughtExceptionsIgnoresCancellationAndKeepsSiblingsAlive() {
        val logger = mockk<Logger>(relaxed = true)
        val lifecycle = CoroutineMonitorLifecycle(monitorName = "TestMonitor", logger = logger)
        val siblingStarted = CountDownLatch(1)
        val cancellationHandled = CountDownLatch(1)
        val uncaughtHandled = CountDownLatch(1)
        val boom = IllegalStateException("boom")

        lifecycle.launch {
            siblingStarted.countDown()
            awaitCancellation()
        }
        assertThat(siblingStarted.await(2, TimeUnit.SECONDS)).isTrue()

        lifecycle
            .launch {
                throw CancellationException("expected cancellation")
            }.invokeOnCompletion { cancellationHandled.countDown() }

        lifecycle
            .launch {
                throw boom
            }.invokeOnCompletion { uncaughtHandled.countDown() }

        assertThat(cancellationHandled.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(uncaughtHandled.await(2, TimeUnit.SECONDS)).isTrue()

        waitUntil {
            runCatching {
                verify(exactly = 1) { logger.error("Uncaught coroutine exception!", boom) }
            }.isSuccess
        }
        verify(exactly = 0) { logger.error("Uncaught coroutine exception!", match { it is CancellationException }) }
        assertThat(lifecycle.isRunning()).isTrue()

        val stopped = CountDownLatch(1)
        lifecycle.stop { stopped.countDown() }
        assertThat(stopped.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(lifecycle.isRunning()).isFalse()
    }

    @Test
    fun coroutineMonitorLifecycleReportsIsRunningLogsMessagesAndKeepsNoArgStopAsNoOp() {
        val logger = mockk<Logger>(relaxed = true)
        val lifecycle = CoroutineMonitorLifecycle(monitorName = "SampleMonitor", logger = logger)

        assertThat(lifecycle.isRunning()).isFalse()
        verify { logger.info("SampleMonitor isRunning: false") }

        val started = CountDownLatch(1)
        lifecycle.launch {
            started.countDown()
            awaitCancellation()
        }
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue()

        assertThat(lifecycle.isRunning()).isTrue()
        verify { logger.info("SampleMonitor isRunning: true") }

        lifecycle.stop()
        assertThat(lifecycle.isRunning()).isTrue()

        val stopped = CountDownLatch(1)
        lifecycle.stop { stopped.countDown() }
        assertThat(stopped.await(2, TimeUnit.SECONDS)).isTrue()

        assertThat(lifecycle.isShuttingDown).isTrue()
        assertThat(lifecycle.isRootJobActive).isFalse()
        assertThat(lifecycle.isRunning()).isFalse()
        verify { logger.info("SampleMonitor stopped.") }
    }

    @Test
    fun coroutineMonitorLifecyclePreservesSynchronousFlagResetBeforeCancelHookAndRootCancelMode() {
        val events = CopyOnWriteArrayList<String>()
        val runningFlag = AtomicBoolean(true)
        val lifecycle =
            CoroutineMonitorLifecycle(
                monitorName = "WalletLikeMonitor",
                onStop = {
                    runningFlag.set(false)
                    events += "onStop"
                },
                beforeCancel = {
                    events += "beforeCancel"
                },
                shutdownMode = MonitorShutdownMode.CancelAndJoinRoot,
            )

        val childStarted = CountDownLatch(1)
        lifecycle.launch {
            childStarted.countDown()
            try {
                awaitCancellation()
            } finally {
                events += "childCancelled"
            }
        }
        assertThat(childStarted.await(2, TimeUnit.SECONDS)).isTrue()

        val stopped = CountDownLatch(1)
        lifecycle.stop {
            events += "callback"
            stopped.countDown()
        }

        assertThat(runningFlag.get()).isFalse()
        assertThat(lifecycle.isShuttingDown).isTrue()
        assertThat(stopped.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(lifecycle.isRootJobActive).isFalse()
        assertThat(lifecycle.isRunning()).isFalse()
        assertThat(events).containsExactly("onStop", "beforeCancel", "childCancelled", "callback").inOrder()
    }

    @Test
    fun coroutineMonitorLifecyclePreservesDrainDelayAndChildOnlyCancellation() {
        val drainMillis = 80L
        val lifecycle =
            CoroutineMonitorLifecycle(
                monitorName = "BlockLikeMonitor",
                shutdownMode = MonitorShutdownMode.DrainAndCancelChildren(drainMillis = drainMillis),
            )

        val childStarted = CountDownLatch(1)
        val childCancelledAtNanos = AtomicBoolean(false)
        lifecycle.launch {
            childStarted.countDown()
            try {
                awaitCancellation()
            } finally {
                childCancelledAtNanos.set(true)
            }
        }
        assertThat(childStarted.await(2, TimeUnit.SECONDS)).isTrue()

        val stopStartNanos = System.nanoTime()
        val stopped = CountDownLatch(1)
        lifecycle.stop { stopped.countDown() }

        assertThat(lifecycle.isShuttingDown).isTrue()
        assertThat(stopped.await(2, TimeUnit.SECONDS)).isTrue()
        val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - stopStartNanos)

        assertThat(elapsedMillis).isAtLeast(drainMillis - 15L)
        assertThat(childCancelledAtNanos.get()).isTrue()
        assertThat(lifecycle.isRootJobActive).isTrue()
        assertThat(lifecycle.isRunning()).isFalse()
    }

    @Test
    fun scopedJobMonitorLifecycleManagesFreshScopesStopCallbacksAndImmediateStopReset() {
        val lifecycle = ScopedJobMonitorLifecycle()

        val idleCallback = AtomicBoolean(false)
        lifecycle.stop { idleCallback.set(true) }
        assertThat(idleCallback.get()).isTrue()
        assertThat(lifecycle.isRunning()).isFalse()

        val launches = AtomicInteger(0)
        val firstStarted = CountDownLatch(1)
        val firstCleanedUp = AtomicBoolean(false)
        lifecycle.start {
            launches.incrementAndGet()
            firstStarted.countDown()
            try {
                awaitCancellation()
            } finally {
                firstCleanedUp.set(true)
            }
        }
        assertThat(firstStarted.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(lifecycle.isRunning()).isTrue()

        lifecycle.start {
            launches.incrementAndGet()
        }
        assertThat(launches.get()).isEqualTo(1)

        val firstStopped = CountDownLatch(1)
        lifecycle.stop { firstStopped.countDown() }
        assertThat(lifecycle.isRunning()).isFalse()
        assertThat(firstStopped.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(firstCleanedUp.get()).isTrue()

        val secondStarted = CountDownLatch(1)
        val secondCancelled = CountDownLatch(1)
        lifecycle.start {
            launches.incrementAndGet()
            secondStarted.countDown()
            try {
                awaitCancellation()
            } finally {
                secondCancelled.countDown()
            }
        }
        assertThat(secondStarted.await(2, TimeUnit.SECONDS)).isTrue()
        assertThat(launches.get()).isEqualTo(2)
        assertThat(lifecycle.isRunning()).isTrue()

        lifecycle.stop()
        assertThat(lifecycle.isRunning()).isFalse()
        assertThat(secondCancelled.await(2, TimeUnit.SECONDS)).isTrue()

        val disabledLifecycle = ScopedJobMonitorLifecycle(enabled = false)
        disabledLifecycle.start { launches.incrementAndGet() }
        assertThat(disabledLifecycle.isRunning()).isFalse()
        assertThat(launches.get()).isEqualTo(2)
    }

    @Test
    fun allSevenMonitorsPreserveExactPublicSupertypeContracts() {
        val coroutineMonitors =
            listOf(
                BlockMonitor::class.java,
                WalletMonitor::class.java,
                EnvironmentMonitor::class.java,
                NodeMonitor::class.java,
                PooltoolMonitor::class.java,
            )
        coroutineMonitors.forEach { monitorClass ->
            assertThat(monitorClass.superclass).isEqualTo(Any::class.java)
            assertThat(monitorClass.interfaces.toList())
                .containsExactly(SmartLifecycle::class.java, CoroutineScope::class.java)
        }

        val scopedMonitors =
            listOf(
                ChainMonitor::class.java,
                LedgerPruneMonitor::class.java,
            )
        scopedMonitors.forEach { monitorClass ->
            assertThat(monitorClass.superclass).isEqualTo(Any::class.java)
            assertThat(monitorClass.interfaces.toList())
                .containsExactly(SmartLifecycle::class.java)
        }
    }

    @Test
    fun walletEnvironmentPooltoolAndChainMonitorsStartReportRunningAndStopCleanly() {
        val walletMonitor = createWalletMonitor()
        assertThat(walletMonitor.isRunning()).isFalse()
        walletMonitor.start()
        waitUntil { walletMonitor.isRunning() }
        walletMonitor.stop()
        assertThat(walletMonitor.isRunning()).isTrue()
        awaitStop(walletMonitor)
        assertThat(walletMonitor.isRunning()).isFalse()

        val call = mockk<Call>()
        every { call.execute() } throws IOException("offline")
        val builtClient = mockk<OkHttpClient>()
        every { builtClient.newCall(any()) } returns call
        val builder = mockk<OkHttpClient.Builder>()
        every { builder.followRedirects(false) } returns builder
        every { builder.followSslRedirects(false) } returns builder
        every { builder.build() } returns builtClient
        val okHttpClient = mockk<OkHttpClient>()
        every { okHttpClient.newBuilder() } returns builder

        val environmentMonitor = EnvironmentMonitor(okHttpClient = okHttpClient, fileRepository = mockk(relaxed = true))
        assertThat(environmentMonitor.isRunning()).isFalse()
        environmentMonitor.start()
        waitUntil { environmentMonitor.isRunning() }
        environmentMonitor.stop()
        assertThat(environmentMonitor.isRunning()).isTrue()
        awaitStop(environmentMonitor)
        assertThat(environmentMonitor.isRunning()).isFalse()

        val pooltoolMonitor = createPooltoolMonitor(apiKey = "pooltool-secret")
        assertThat(pooltoolMonitor.isRunning()).isFalse()
        pooltoolMonitor.start()
        waitUntil { pooltoolMonitor.isRunning() }
        pooltoolMonitor.stop()
        assertThat(pooltoolMonitor.isRunning()).isTrue()
        awaitStop(pooltoolMonitor)
        assertThat(pooltoolMonitor.isRunning()).isFalse()

        val chainMonitor = createChainMonitor()
        assertThat(chainMonitor.isRunning()).isFalse()
        chainMonitor.start()
        assertThat(chainMonitor.isRunning()).isTrue()
        awaitStop(chainMonitor)
        assertThat(chainMonitor.isRunning()).isFalse()

        chainMonitor.start()
        assertThat(chainMonitor.isRunning()).isTrue()
        chainMonitor.stop()
        assertThat(chainMonitor.isRunning()).isFalse()
    }

    private fun awaitStop(lifecycle: SmartLifecycle) {
        val stopped = CountDownLatch(1)
        lifecycle.stop { stopped.countDown() }
        assertThat(stopped.await(2, TimeUnit.SECONDS)).isTrue()
    }

    private fun createBlockMonitor() =
        BlockMonitor(
            blockRepository = mockk(relaxed = true),
            chainRepository = mockk(relaxed = true),
            nodeRepository = mockk(relaxed = true),
            webSocketTemplate = mockk(relaxed = true),
            nodesChannel = MutableSharedFlow(extraBufferCapacity = 1),
        )

    private fun createWalletMonitor() =
        WalletMonitor(
            nodeRepository = mockk(relaxed = true),
            fileRepository = mockk(relaxed = true),
            walletUtils = mockk(relaxed = true),
            webSocketTemplate = mockk(relaxed = true),
            refreshWalletChannel = MutableStateFlow(null),
            shelleyGenesisAdapter = mockk(relaxed = true),
            hostRepository = mockk(relaxed = true),
            cardanoRepository = mockk(relaxed = true),
        )

    private fun createNodeMonitor() =
        NodeMonitor(
            hostRepository = mockk(relaxed = true),
            nodeRepository = mockk(relaxed = true),
            fileRepository = mockk(relaxed = true),
            chainRepository = mockk(relaxed = true),
            cardanoRepository = mockk(relaxed = true),
            webSocketTemplate = mockk(relaxed = true),
            shelleyGenesisAdapter = mockk(relaxed = true),
            moshi = mockk(relaxed = true),
            nodesChannel = MutableSharedFlow(extraBufferCapacity = 1),
            latestNodeStats = AtomicReference(),
            tracingDashboardSignalService = mockk(relaxed = true),
        )

    private fun createPooltoolMonitor(apiKey: String) =
        PooltoolMonitor(
            chainRepository = mockk(relaxed = true),
            hostRepository = mockk(relaxed = true),
            fileRepository = mockk(relaxed = true),
            shelleyShelleyGenesisAdapter = mockk(relaxed = true),
            configAdapter = mockk(relaxed = true),
            nodesChannel = MutableSharedFlow(extraBufferCapacity = 1),
            pooltoolService = mockk(relaxed = true),
            pooltoolApiKey = apiKey,
        )

    private fun createChainMonitor() =
        ChainMonitor(
            chainRepository = mockk(relaxed = true),
            hostRepository = mockk(relaxed = true),
            nodeRepository = mockk(relaxed = true),
            fileRepository = mockk(relaxed = true),
            shelleyGenesisAdapter = mockk(relaxed = true),
            configAdapter = mockk(relaxed = true),
            pooltoolService = mockk(relaxed = true),
            cardanoRepository = mockk(relaxed = true),
            coordinator = mockk(relaxed = true),
            byronGenesisAdapter = mockk(relaxed = true),
            moshi = mockk(relaxed = true),
        )

    private fun withModeProperty(
        value: String?,
        block: () -> Unit,
    ) {
        val previous = System.getProperty("jormanager.mode")
        try {
            if (value == null) {
                System.clearProperty("jormanager.mode")
            } else {
                System.setProperty("jormanager.mode", value)
            }
            block()
        } finally {
            if (previous == null) {
                System.clearProperty("jormanager.mode")
            } else {
                System.setProperty("jormanager.mode", previous)
            }
        }
    }

    private fun waitUntil(
        timeoutMillis: Long = 2_000L,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        while (System.nanoTime() < deadline) {
            if (condition()) {
                return
            }
            Thread.sleep(10L)
        }
        check(condition()) { "Timed out waiting for condition" }
    }
}
