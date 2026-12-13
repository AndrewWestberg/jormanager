package com.swiftmako.jormanager.controllers

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.controllers.utils.HostKeyMismatchException
import com.swiftmako.jormanager.controllers.utils.SSHClientPool
import com.swiftmako.jormanager.controllers.utils.SshFingerprints
import com.swiftmako.jormanager.controllers.utils.WalletUtils
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.SocketResponse
import com.swiftmako.jormanager.model.HostDeleteRequest
import com.swiftmako.jormanager.model.HostFingerprintRequest
import com.swiftmako.jormanager.model.HostPreflightRequest
import com.swiftmako.jormanager.monitors.HostConnectivityMonitor
import com.swiftmako.jormanager.repositories.HostRepository
import com.swiftmako.jormanager.repositories.KeyInstallationRepository
import com.swiftmako.jormanager.repositories.NodeRepository
import com.swiftmako.jormanager.services.InMemoryHostFingerprintStore
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.slot
import io.mockk.unmockkConstructor
import io.mockk.verify
import java.io.IOException
import java.security.KeyPairGenerator
import java.util.Optional
import java.util.UUID
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.ObjectProvider
import org.springframework.data.domain.Sort
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.messaging.simp.SimpMessagingTemplate

class HostControllerTest {
    private val fpA = SshFingerprints.sha256(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public)
    private val fpB = SshFingerprints.sha256(KeyPairGenerator.getInstance("Ed25519").generateKeyPair().public)

    private val baseRemoteHost =
        Host(
            id = null,
            type = "remote",
            cardanoCliPath = "/usr/local/bin/cardano-cli",
            cardanoNodePath = "/usr/local/bin/cardano-node",
            hostname = "core.pool.example",
            sshUser = "ubuntu",
            sshPort = 22,
            sshPemPath = "/home/ubuntu/.ssh/id_ed25519",
            nodeHomePath = "/opt/cardano",
        )

    @AfterEach
    fun tearDown() {
        unmockkConstructor(HostConnection::class)
        SSHClientPool.shutdown()
        SSHClientPool.configureStore(InMemoryHostFingerprintStore())
    }

    private fun setupController(): Triple<HostController, HostRepository, WalletUtils> {
        val hostRepository = mockk<HostRepository>()
        val walletUtils = mockk<WalletUtils>()
        val messaging = mockk<SimpMessagingTemplate>(relaxed = true)
        val provider = mockk<ObjectProvider<SimpMessagingTemplate>> {
            every { ifAvailable } returns messaging
        }
        every { hostRepository.findAll(any<Sort>()) } returns emptyList()
        return Triple(HostController(hostRepository, walletUtils, provider), hostRepository, walletUtils)
    }

    @Test
    fun `addHost stores TOFU SSH fingerprint when onboarding a new remote host`() {
        val (controller, hostRepository, _) = setupController()
        val savedSlot = slot<Host>()
        every { hostRepository.save(capture(savedSlot)) } answers { savedSlot.captured.copy(id = 10L) }

        mockkConstructor(HostConnection::class)
        every { anyConstructed<HostConnection>().command(any<String>()) } returns "Ubuntu 24.04"
        every { anyConstructed<HostConnection>().commandFileExists(any()) } returns true
        every { anyConstructed<HostConnection>().pinnedSshFingerprint() } returns fpA

        val response = controller.addHost(baseRemoteHost)
        assertThat(response).isInstanceOf(SocketResponse.Success::class.java)
        assertThat(savedSlot.captured.sshFingerprint).isEqualTo(fpA)
        assertThat(savedSlot.captured.sshMismatchFingerprint).isNull()
    }

    @Test
    fun `addHost preserves existing database-pinned fingerprint on edit and surfaces HOST_KEY_MISMATCH on key change`() {
        val (controller, hostRepository, _) = setupController()
        val existing = baseRemoteHost.copy(id = 7L, sshFingerprint = fpA, sshMismatchFingerprint = null)
        every { hostRepository.findById(7L) } returns Optional.of(existing)

        mockkConstructor(HostConnection::class)
        every { anyConstructed<HostConnection>().command(any<String>()) } throws
            HostKeyMismatchException(
                hostId = 7L,
                hostname = existing.hostname,
                sshPort = existing.sshPort,
                expectedFingerprint = fpA,
                receivedFingerprint = fpB
            )

        // Client submits edit payload without sshFingerprint; backend must still enforce existing fpA and block save
        val response = controller.addHost(existing.copy(nodeHomePath = "/opt/cardano-new", sshFingerprint = null))
        assertThat(response).isInstanceOf(SocketResponse.Error::class.java)
        val failure = (response as SocketResponse.Error).exception
        assertThat(failure.code).isEqualTo("HOST_KEY_MISMATCH")
        assertThat(failure.retryDisposition).isEqualTo("abort")
        assertThat(failure.message).contains(fpA)
        assertThat(failure.message).contains(fpB)
        verify(exactly = 0) { hostRepository.save(any()) }
    }

    @Test
    fun `updateHostFingerprint requires valid spending password and supports accept, reset, and update`() {
        val (controller, hostRepository, walletUtils) = setupController()
        var currentHost = baseRemoteHost.copy(id = 9L, sshFingerprint = fpA, sshMismatchFingerprint = fpB)
        every { hostRepository.findById(9L) } answers { Optional.of(currentHost) }
        val savedSlot = slot<Host>()
        every { hostRepository.save(capture(savedSlot)) } answers {
            currentHost = savedSlot.captured
            currentHost
        }

        every { walletUtils.isValidSpendingPassword("wrong") } returns false
        every { walletUtils.isValidSpendingPassword("correct") } returns true

        // 1. Unauthorized password rejected
        val unauthorized =
            controller.updateHostFingerprint(
                HostFingerprintRequest(UUID.randomUUID().toString(), 9L, "accept", fpB, "wrong")
            )
        assertThat(unauthorized).isInstanceOf(SocketResponse.Error::class.java)
        assertThat((unauthorized as SocketResponse.Error).exception.code).isEqualTo("UNAUTHORIZED")
        assertThat(currentHost.sshFingerprint).isEqualTo(fpA)

        // 2. TOCTOU guard rejects accepting if mismatch changed since operator opened prompt
        val staleAccept =
            controller.updateHostFingerprint(
                HostFingerprintRequest(UUID.randomUUID().toString(), 9L, "accept", fpA, "correct")
            )
        assertThat(staleAccept).isInstanceOf(SocketResponse.Error::class.java)
        assertThat((staleAccept as SocketResponse.Error).exception.code).isEqualTo("MISMATCH_CHANGED")

        // 3. Authorized accept updates sshFingerprint to fpB and clears mismatch
        val accepted =
            controller.updateHostFingerprint(
                HostFingerprintRequest(UUID.randomUUID().toString(), 9L, "accept", fpB, "correct")
            )
        assertThat(accepted).isInstanceOf(SocketResponse.Success::class.java)
        assertThat(currentHost.sshFingerprint).isEqualTo(fpB)
        assertThat(currentHost.sshMismatchFingerprint).isNull()

        // 4. Authorized reset clears saved fingerprint for fresh TOFU
        val reset =
            controller.updateHostFingerprint(
                HostFingerprintRequest(UUID.randomUUID().toString(), 9L, "reset", null, "correct")
            )
        assertThat(reset).isInstanceOf(SocketResponse.Success::class.java)
        assertThat(currentHost.sshFingerprint).isNull()
        assertThat(currentHost.sshMismatchFingerprint).isNull()

        // 5. Authorized manual update validates SHA256 format
        val invalidManual =
            controller.updateHostFingerprint(
                HostFingerprintRequest(UUID.randomUUID().toString(), 9L, "update", "invalid-fp", "correct")
            )
        assertThat(invalidManual).isInstanceOf(SocketResponse.Error::class.java)
        assertThat((invalidManual as SocketResponse.Error).exception.code).isEqualTo("INVALID_FINGERPRINT")

        val validManual =
            controller.updateHostFingerprint(
                HostFingerprintRequest(UUID.randomUUID().toString(), 9L, "update", fpA, "correct")
            )
        assertThat(validManual).isInstanceOf(SocketResponse.Success::class.java)
        assertThat(currentHost.sshFingerprint).isEqualTo(fpA)
    }

    @Test
    fun `addHost probes edited hostname or sshPort with id=null without recording false mismatch on existing row`() {
        val hostRepository = mockk<HostRepository>()
        val walletUtils = mockk<WalletUtils>()
        val messaging = mockk<SimpMessagingTemplate>(relaxed = true)
        val provider = mockk<ObjectProvider<SimpMessagingTemplate>> {
            every { ifAvailable } returns messaging
        }
        every { hostRepository.findAll(any<Sort>()) } returns emptyList()

        val store = InMemoryHostFingerprintStore()
        SSHClientPool.configureStore(store)

        val existing = baseRemoteHost.copy(id = 7L, hostname = "old-relay.pool.example", sshPort = 22, sshFingerprint = fpA)
        store.setPinned(existing, fpA)
        SSHClientPool.getInstance(existing)
        assertThat(SSHClientPool.activePoolCount()).isEqualTo(1)

        var persistedRow = existing
        every { hostRepository.findById(7L) } answers { Optional.of(persistedRow) }
        val savedSlot = slot<Host>()
        every { hostRepository.save(capture(savedSlot)) } answers {
            persistedRow = savedSlot.captured
            persistedRow
        }

        val probedHosts = mutableListOf<Host>()
        val controller =
            HostController(
                hostRepository = hostRepository,
                walletUtils = walletUtils,
                webSocketTemplateProvider = provider,
                connectionFactory = { probeTarget ->
                    probedHosts += probeTarget
                    mockk<HostConnection> {
                        every { command(any<String>()) } answers {
                            // Simulate TOFU first-use pinning against store with the new server's key fpB
                            store.recordFirstUseFingerprint(probeTarget, fpB)
                            """
                            JM_OS=Ubuntu 24.04.1 LTS
                            JM_SYSD_ACTIVE=true
                            JM_SYSD_VER=systemd 255
                            JM_SUDO=true
                            JM_HOME_EXISTS=true
                            JM_CLI_EXISTS=true
                            JM_CLI_RC=0
                            JM_CLI_VER=cardano-cli 10.1.1.0
                            JM_NODE_EXISTS=true
                            JM_NODE_RC=0
                            JM_NODE_VER=cardano-node 10.1.4
                            """.trimIndent()
                        }
                        every { pinnedSshFingerprint() } returns fpB
                    }
                },
            )

        val editedRequest = existing.copy(hostname = "new-relay.pool.example", sshPort = 2222)
        val response = controller.addHost(editedRequest)

        assertThat(response).isInstanceOf(SocketResponse.Success::class.java)
        assertThat(probedHosts).hasSize(1)
        assertThat(probedHosts.single().id).isNull()
        assertThat(probedHosts.single().sshFingerprint).isNull()
        assertThat(store.getMismatch(existing)).isNull()
        assertThat(persistedRow.hostname).isEqualTo("new-relay.pool.example")
        assertThat(persistedRow.sshPort).isEqualTo(2222)
        assertThat(persistedRow.sshFingerprint).isEqualTo(fpB)
        assertThat(persistedRow.sshMismatchFingerprint).isNull()
        assertThat(persistedRow.osRelease).isEqualTo("Ubuntu 24.04.1 LTS")
        assertThat(persistedRow.systemdActive).isTrue()
        assertThat(persistedRow.passwordlessSudo).isTrue()
        assertThat(persistedRow.cardanoCliVersion).isEqualTo("cardano-cli 10.1.1.0")
        assertThat(persistedRow.cardanoNodeVersion).isEqualTo("cardano-node 10.1.4")
        assertThat(SSHClientPool.activePoolCount()).isEqualTo(0)
    }

    @Test
    fun `addHost rejects blank sshUser for local and remote hosts and returns structured PublicFailure on probe errors`() {
        val (controller, hostRepository, _) = setupController()

        val blankLocal =
            Host(
                id = null,
                type = "local",
                cardanoCliPath = "/usr/local/bin/cardano-cli",
                cardanoNodePath = "/usr/local/bin/cardano-node",
                hostname = "localhost",
                sshUser = "   ",
                nodeHomePath = "/opt/cardano",
            )
        val localResp = controller.addHost(blankLocal)
        assertThat(localResp).isInstanceOf(SocketResponse.Error::class.java)
        assertThat((localResp as SocketResponse.Error).exception.code).isEqualTo("INVALID_HOST_CONFIG")
        assertThat(localResp.exception.message).contains("Runtime user is required")

        // Failed remote probe evicts pool and returns actionable diagnostic instead of generic masked message
        mockkConstructor(HostConnection::class)
        every { anyConstructed<HostConnection>().command(any<String>()) } answers {
            SSHClientPool.getInstance(baseRemoteHost)
            throw IOException("Connection refused on port 22")
        }

        val failedRemote = controller.addHost(baseRemoteHost)
        assertThat(failedRemote).isInstanceOf(SocketResponse.Error::class.java)
        val failure = (failedRemote as SocketResponse.Error).exception
        assertThat(failure.code).isEqualTo("HOST_CONNECTION_FAILED")
        assertThat(failure.message).contains("Connection refused on port 22")
        assertThat(SSHClientPool.activePoolCount()).isEqualTo(0)
        verify(exactly = 0) { hostRepository.save(any()) }
    }

    @Test
    fun `runHostPreflight and deleteHost enforce mismatch blocks, spending password, FK guards, and terminal preview cleanup`() {
        val hostRepository = mockk<HostRepository>()
        val walletUtils = mockk<WalletUtils>()
        val nodeRepository = mockk<NodeRepository>()
        val keyInstallationRepository = mockk<KeyInstallationRepository>()
        val jdbcTemplate = mockk<JdbcTemplate>(relaxed = true)
        val messaging = mockk<SimpMessagingTemplate>(relaxed = true)
        val wsProvider =
            mockk<ObjectProvider<SimpMessagingTemplate>> {
                every { ifAvailable } returns messaging
            }

        val cleanRemote = baseRemoteHost.copy(id = 21L, sshFingerprint = fpA)
        val mismatchedRemote = baseRemoteHost.copy(id = 22L, hostname = "blocked.pool.example", sshFingerprint = fpA, sshMismatchFingerprint = fpB)
        every { hostRepository.findAll(any<Sort>()) } returns listOf(cleanRemote, mismatchedRemote)
        every { hostRepository.findById(21L) } returns Optional.of(cleanRemote)
        every { hostRepository.findById(22L) } returns Optional.of(mismatchedRemote)
        every { hostRepository.save(any()) } answers { firstArg() }
        every { hostRepository.delete(any()) } returns Unit

        val monitor =
            HostConnectivityMonitor(
                hostRepository = hostRepository,
                webSocketTemplateProvider = wsProvider,
                connectionFactory = {
                    mockk<HostConnection>().also { conn ->
                        every { conn.pinnedSshFingerprint() } returns fpA
                        every { conn.command(any<String>()) } returns "JM_OS=Ubuntu 24.04\nJM_SYSD_ACTIVE=true\nJM_SUDO=true\nJM_HOME_EXISTS=true\nJM_CLI_EXISTS=true\nJM_CLI_RC=0\nJM_CLI_VER=10.1\nJM_NODE_EXISTS=true\nJM_NODE_RC=0\nJM_NODE_VER=10.1"
                    }
                },
            )
        val monitorProvider =
            mockk<ObjectProvider<HostConnectivityMonitor>> {
                every { ifAvailable } returns monitor
            }

        val controller =
            HostController(
                hostRepository = hostRepository,
                walletUtils = walletUtils,
                webSocketTemplateProvider = wsProvider,
                nodeRepository = nodeRepository,
                keyInstallationRepository = keyInstallationRepository,
                jdbcTemplate = jdbcTemplate,
                hostConnectivityMonitorProvider = monitorProvider,
            )

        // Preflight on mismatched host returns HOST_KEY_MISMATCH
        val blockedPreflight = controller.runHostPreflight(HostPreflightRequest(UUID.randomUUID().toString(), 22L))
        assertThat(blockedPreflight).isInstanceOf(SocketResponse.Error::class.java)
        assertThat((blockedPreflight as SocketResponse.Error).exception.code).isEqualTo("HOST_KEY_MISMATCH")

        // Preflight on all hosts checks cleanRemote and skips mismatchedRemote
        val allPreflight = controller.runHostPreflight(HostPreflightRequest(UUID.randomUUID().toString(), null))
        assertThat(allPreflight).isInstanceOf(SocketResponse.Success::class.java)
        val preflightData = (allPreflight as SocketResponse.Success).data
        assertThat(preflightData.checkedCount).isEqualTo(1)
        assertThat(preflightData.skippedCount).isEqualTo(1)

        // Delete requires valid spending password
        every { walletUtils.isValidSpendingPassword("bad") } returns false
        every { walletUtils.isValidSpendingPassword("good") } returns true
        val unauthDelete = controller.deleteHost(HostDeleteRequest(UUID.randomUUID().toString(), 21L, "bad"))
        assertThat((unauthDelete as SocketResponse.Error).exception.code).isEqualTo("UNAUTHORIZED")

        // Delete blocked when active nodes exist
        every { nodeRepository.countActiveForHost(21L) } returns 2
        every { keyInstallationRepository.countByHostId(21L) } returns 0L
        every {
            jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM leios_install_previews WHERE host_id = ? AND state NOT IN ('installed', 'failed')",
                Long::class.java,
                21L,
            )
        } returns 0L
        val inUseDelete = controller.deleteHost(HostDeleteRequest(UUID.randomUUID().toString(), 21L, "good"))
        assertThat((inUseDelete as SocketResponse.Error).exception.code).isEqualTo("HOST_IN_USE")

        // Delete succeeds when only soft-deleted nodes remain (countForHost > 0, countActiveForHost == 0), cleaning terminal previews and evicting pool
        every { nodeRepository.countForHost(21L) } returns 2
        every { nodeRepository.countActiveForHost(21L) } returns 0
        SSHClientPool.getInstance(cleanRemote)
        assertThat(SSHClientPool.activePoolCount()).isEqualTo(1)

        val deleted = controller.deleteHost(HostDeleteRequest(UUID.randomUUID().toString(), 21L, "good"))
        assertThat(deleted).isInstanceOf(SocketResponse.Success::class.java)
        verify(exactly = 1) {
            jdbcTemplate.update(
                "DELETE FROM leios_install_previews WHERE host_id = ? AND state IN ('installed', 'failed')",
                21L,
            )
        }
        verify(exactly = 1) { hostRepository.delete(cleanRemote) }
        assertThat(SSHClientPool.activePoolCount()).isEqualTo(0)

        // When inside an active Spring transaction, deleteHost defers SSH pool eviction and STOMP broadcast until afterCommit
        SSHClientPool.getInstance(cleanRemote)
        assertThat(SSHClientPool.activePoolCount()).isEqualTo(1)
        org.springframework.transaction.support.TransactionSynchronizationManager
            .initSynchronization()
        try {
            val txDeleted = controller.deleteHost(HostDeleteRequest(UUID.randomUUID().toString(), 21L, "good"))
            assertThat(txDeleted).isInstanceOf(SocketResponse.Success::class.java)
            // Before commit, pool has NOT been evicted yet
            assertThat(SSHClientPool.activePoolCount()).isEqualTo(1)
            org.springframework.transaction.support.TransactionSynchronizationManager
                .getSynchronizations()
                .forEach { it.afterCommit() }
            assertThat(SSHClientPool.activePoolCount()).isEqualTo(0)
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager
                .clearSynchronization()
        }
    }
}
