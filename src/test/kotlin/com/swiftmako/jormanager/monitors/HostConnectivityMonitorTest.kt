package com.swiftmako.jormanager.monitors

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.SSHClientPool
import com.swiftmako.jormanager.controllers.utils.SshFingerprints
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.repositories.HostRepository
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPairGenerator
import java.util.Optional
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.domain.Sort
import org.springframework.messaging.simp.SimpMessagingTemplate

class HostConnectivityMonitorTest {
    private val fpA = SshFingerprints.sha256(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public)
    private val fpB = SshFingerprints.sha256(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public)

    @AfterEach
    fun tearDown() {
        SSHClientPool.shutdown()
    }

    @Test
    fun `parseStructuredProbeOutput extracts os-release, systemd, sudo -n, and binary versions`() {
        val host =
            Host(
                id = 1L,
                type = "remote",
                cardanoCliPath = "/usr/local/bin/cardano-cli",
                cardanoNodePath = "/usr/local/bin/cardano-node",
                hostname = "core.stakepool.io",
                sshUser = "ubuntu",
                sshPort = 22,
                sshPemPath = "/home/ubuntu/.ssh/id_ed25519",
                nodeHomePath = "/opt/cardano/cnode",
            )
        val raw =
            """
            JM_OS=Ubuntu 24.04.1 LTS
            JM_SYSD_ACTIVE=true
            JM_SYSD_VER=systemd 255 (255.4-1ubuntu8.4)
            JM_SUDO=true
            JM_HOME_EXISTS=true
            JM_CLI_EXISTS=true
            JM_CLI_RC=0
            JM_CLI_VER=cardano-cli 10.1.1.0 - linux-x86_64 - ghc-9.6
            JM_NODE_EXISTS=true
            JM_NODE_RC=0
            JM_NODE_VER=cardano-node 10.1.4 - linux-x86_64 - ghc-9.6
            """.trimIndent()

        val snapshot = HostConnectivityMonitor.parseStructuredProbeOutput(host, raw, latencyMs = 14L, nowMillis = 1_700_000_000_000L)
        assertThat(snapshot.reachable).isTrue()
        assertThat(snapshot.osRelease).isEqualTo("Ubuntu 24.04.1 LTS")
        assertThat(snapshot.systemdActive).isTrue()
        assertThat(snapshot.systemdVersion).isEqualTo("systemd 255 (255.4-1ubuntu8.4)")
        assertThat(snapshot.passwordlessSudo).isTrue()
        assertThat(snapshot.nodeHomeExists).isTrue()
        assertThat(snapshot.cardanoCliVersion).isEqualTo("cardano-cli 10.1.1.0 - linux-x86_64 - ghc-9.6")
        assertThat(snapshot.cardanoNodeVersion).isEqualTo("cardano-node 10.1.4 - linux-x86_64 - ghc-9.6")
        assertThat(snapshot.sshLatencyMs).isEqualTo(14L)
        assertThat(snapshot.preflightError).isNull()
    }

    @Test
    fun `probeConnection executes POSIX script locally and parses os-release and binary versions`() {
        val tempDir = Files.createTempDirectory("jm-probe-local-")
        try {
            val fakeCli = tempDir.resolve("cardano-cli")
            val fakeNode = tempDir.resolve("cardano-node")
            val nodeHome = tempDir.resolve("nodes")
            Files.createDirectories(nodeHome)
            Files.writeString(fakeCli, "#!/bin/sh\necho 'cardano-cli 10.2.0'\n")
            Files.writeString(fakeNode, "#!/bin/sh\necho 'cardano-node 10.2.1'\n")
            Files.setPosixFilePermissions(fakeCli, PosixFilePermissions.fromString("rwxr-xr-x"))
            Files.setPosixFilePermissions(fakeNode, PosixFilePermissions.fromString("rwxr-xr-x"))

            val localHost =
                Host(
                    id = 2L,
                    type = "local",
                    cardanoCliPath = fakeCli.toString(),
                    cardanoNodePath = fakeNode.toString(),
                    hostname = "localhost",
                    sshUser = "jules",
                    nodeHomePath = nodeHome.toString(),
                )
            val snapshot =
                HostConnectivityMonitor.probeConnection(
                    host = localHost,
                    conn = HostConnection(localHost),
                    ensureNodeHomeDir = false,
                    nowMillis = 123_456L,
                )
            assertThat(snapshot.reachable).isTrue()
            assertThat(snapshot.osRelease).isNotEmpty()
            assertThat(snapshot.systemdActive).isNotNull()
            assertThat(snapshot.passwordlessSudo).isNotNull()
            assertThat(snapshot.nodeHomeExists).isTrue()
            assertThat(snapshot.cardanoCliVersion).isEqualTo("cardano-cli 10.2.0")
            assertThat(snapshot.cardanoNodeVersion).isEqualTo("cardano-node 10.2.1")
            assertThat(snapshot.preflightError).isNull()
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `pollAllHosts skips hosts with sshMismatchFingerprint and caps per-host concurrency to one session`() =
        runBlocking {
            val healthyRemote =
                Host(
                    id = 10L,
                    type = "remote",
                    cardanoCliPath = "/usr/local/bin/cardano-cli",
                    cardanoNodePath = "/usr/local/bin/cardano-node",
                    hostname = "healthy.pool.io",
                    sshUser = "ubuntu",
                    sshPort = 22,
                    sshPemPath = "/tmp/id_ed25519",
                    nodeHomePath = "/opt/cardano",
                    sshFingerprint = fpA,
                    sshMismatchFingerprint = null,
                )
            val mismatchedRemote =
                healthyRemote.copy(
                    id = 11L,
                    hostname = "mismatched.pool.io",
                    sshMismatchFingerprint = fpB,
                )

            val hostRepository = mockk<HostRepository>()
            val messaging = mockk<SimpMessagingTemplate>(relaxed = true)
            val provider =
                mockk<ObjectProvider<SimpMessagingTemplate>> {
                    every { ifAvailable } returns messaging
                }

            var storedHealthy = healthyRemote
            every { hostRepository.findAll(any<Sort>()) } answers { listOf(storedHealthy, mismatchedRemote) }
            every { hostRepository.findById(10L) } answers { Optional.of(storedHealthy) }
            every { hostRepository.findById(11L) } returns Optional.of(mismatchedRemote)
            val savedSlot = slot<Host>()
            every { hostRepository.save(capture(savedSlot)) } answers {
                storedHealthy = savedSlot.captured
                storedHealthy
            }

            val probedHostIds = mutableListOf<Long?>()
            val activeConcurrentForHost10 = AtomicInteger(0)
            val maxConcurrentForHost10 = AtomicInteger(0)

            val monitor =
                HostConnectivityMonitor(
                    hostRepository = hostRepository,
                    webSocketTemplateProvider = provider,
                    clockMillis = { 999_000L },
                    connectionFactory = { target ->
                        probedHostIds += target.id
                        val conn = mockk<HostConnection>()
                        every { conn.pinnedSshFingerprint() } returns fpA
                        every { conn.command(any<String>()) } answers {
                            val active = activeConcurrentForHost10.incrementAndGet()
                            maxConcurrentForHost10.accumulateAndGet(active, ::maxOf)
                            Thread.sleep(40L)
                            activeConcurrentForHost10.decrementAndGet()
                            """
                            JM_OS=Debian GNU/Linux 12
                            JM_SYSD_ACTIVE=true
                            JM_SYSD_VER=systemd 252
                            JM_SUDO=false
                            JM_HOME_EXISTS=true
                            JM_CLI_EXISTS=true
                            JM_CLI_RC=0
                            JM_CLI_VER=cardano-cli 10.1.1
                            JM_NODE_EXISTS=true
                            JM_NODE_RC=0
                            JM_NODE_VER=cardano-node 10.1.4
                            """.trimIndent()
                        }
                        conn
                    },
                )

            val (checked, skipped) = monitor.pollAllHosts(broadcast = true)
            assertThat(checked).isEqualTo(1)
            assertThat(skipped).isEqualTo(1)
            assertThat(probedHostIds).containsExactly(10L)
            assertThat(storedHealthy.osRelease).isEqualTo("Debian GNU/Linux 12")
            assertThat(storedHealthy.passwordlessSudo).isFalse()

            // Verify per-host mutex serializes concurrent probes to 1 session at a time
            val jobs =
                (1..3).map {
                    async {
                        delay(5L)
                        monitor.pollSavedHost(10L, broadcast = false)
                    }
                }
            jobs.awaitAll()
            assertThat(maxConcurrentForHost10.get()).isEqualTo(1)

            // Verify stop() shuts down SSHClientPool leaving zero stale pools
            SSHClientPool.getInstance(healthyRemote)
            assertThat(SSHClientPool.activePoolCount()).isEqualTo(1)
            monitor.stop()
            assertThat(SSHClientPool.activePoolCount()).isEqualTo(0)
        }

    @Test
    fun `pollSavedHost aborts without resurrecting a deleted host and preserves concurrent fingerprint reset`() =
        runBlocking {
            val hostId = 30L
            val initialHost =
                Host(
                    id = hostId,
                    type = "remote",
                    cardanoCliPath = "/usr/local/bin/cardano-cli",
                    cardanoNodePath = "/usr/local/bin/cardano-node",
                    hostname = "relay-race.pool.io",
                    sshUser = "cardano",
                    sshPort = 22,
                    sshPemPath = "/home/user/.ssh/id_ed25519",
                    nodeHomePath = "/home/cardano/nodes",
                    sshFingerprint = fpA,
                )

            val hostRepository = mockk<HostRepository>()
            val messaging = mockk<SimpMessagingTemplate>(relaxed = true)
            val provider =
                mockk<ObjectProvider<SimpMessagingTemplate>> {
                    every { ifAvailable } returns messaging
                }

            // Case 1: Host is deleted while probe is in flight -> pollSavedHost must return null and never call save()
            var currentRow: Host? = initialHost
            every { hostRepository.findById(hostId) } answers { Optional.ofNullable(currentRow) }
            val savedRows = mutableListOf<Host>()
            every { hostRepository.save(any()) } answers {
                val h = firstArg<Host>()
                savedRows += h
                currentRow = h
                h
            }
            val deleteMonitor =
                HostConnectivityMonitor(
                    hostRepository = hostRepository,
                    webSocketTemplateProvider = provider,
                    clockMillis = { 100_000L },
                    connectionFactory = {
                        val conn = mockk<HostConnection>()
                        every { conn.pinnedSshFingerprint() } returns null
                        every { conn.command(any<String>()) } answers {
                            currentRow = null
                            "JM_OS=Ubuntu 24.04\nJM_SYSD_ACTIVE=true\nJM_SUDO=true\nJM_HOME_EXISTS=true\nJM_CLI_EXISTS=true\nJM_CLI_RC=0\nJM_CLI_VER=11.6\nJM_NODE_EXISTS=true\nJM_NODE_RC=0\nJM_NODE_VER=11.6"
                        }
                        conn
                    },
                )
            assertThat(deleteMonitor.pollSavedHost(hostId, broadcast = false)).isNull()
            assertThat(savedRows).isEmpty()

            // Case 2: Host fingerprint is reset (sshFingerprint = null) while probe is in flight -> must not restore stale fpA
            currentRow = initialHost
            val resetMonitor =
                HostConnectivityMonitor(
                    hostRepository = hostRepository,
                    webSocketTemplateProvider = provider,
                    clockMillis = { 200_000L },
                    connectionFactory = {
                        val conn = mockk<HostConnection>()
                        every { conn.pinnedSshFingerprint() } returns null
                        every { conn.command(any<String>()) } answers {
                            currentRow = initialHost.copy(sshFingerprint = null)
                            "JM_OS=Ubuntu 24.04\nJM_SYSD_ACTIVE=true\nJM_SUDO=true\nJM_HOME_EXISTS=true\nJM_CLI_EXISTS=true\nJM_CLI_RC=0\nJM_CLI_VER=11.6\nJM_NODE_EXISTS=true\nJM_NODE_RC=0\nJM_NODE_VER=11.6"
                        }
                        conn
                    },
                )
            val savedAfterReset = resetMonitor.pollSavedHost(hostId, broadcast = false)
            assertThat(savedAfterReset).isNotNull()
            assertThat(savedAfterReset!!.sshFingerprint).isNull()
        }
}
