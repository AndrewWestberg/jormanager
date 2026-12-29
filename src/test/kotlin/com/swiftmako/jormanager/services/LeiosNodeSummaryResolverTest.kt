package com.swiftmako.jormanager.services

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.entities.KeyInstallation
import com.swiftmako.jormanager.entities.LeiosVotingKey
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.entities.PoolKeyObservation
import com.swiftmako.jormanager.repositories.CardanoRepository
import com.swiftmako.jormanager.repositories.KeyInstallationRepository
import com.swiftmako.jormanager.repositories.LeiosKeyRepository
import com.swiftmako.jormanager.repositories.PoolKeyObservationRepository
import io.mockk.every
import io.mockk.mockk
import java.math.BigDecimal
import java.time.Instant
import org.junit.jupiter.api.Test

class LeiosNodeSummaryResolverTest {
    private val cardano = mockk<CardanoRepository>()
    private val keysRepo = mockk<LeiosKeyRepository>()
    private val installsRepo = mockk<KeyInstallationRepository>()
    private val obsRepo = mockk<PoolKeyObservationRepository>()

    private fun node(
        id: Long,
        type: String,
        poolId: String? = "pool$id",
        parentId: Long? = null,
        isDefault: Boolean = false,
    ): Node =
        Node(
            id = id,
            hostId = 1L,
            parentId = parentId,
            color = "#10b981",
            type = type,
            processorThreads = 2,
            name = "node$id",
            listen = "127.0.0.1",
            port = 3001,
            promPort = 12798,
            genesisByronFileId = 1L,
            genesisShelleyFileId = 2L,
            genesisAlonzoFileId = 3L,
            genesisConwayFileId = 4L,
            configFileId = 5L,
            poolId = poolId,
            isDefault = isDefault,
        )

    @Test
    fun `derives accurate Dijkstra lifecycle states and suppresses badges on Conway and relays`() {
        val relay = node(1L, "relay", poolId = null, isDefault = true)
        val missingPool = node(2L, "core", poolId = "pool-missing")
        val preparedPool = node(3L, "pool", poolId = "pool-prepared", parentId = 2L)
        val restartPool = node(4L, "core", poolId = "pool-restart")
        val unregisteredPool = node(5L, "core", poolId = "pool-unregistered")
        val activePool = node(6L, "core", poolId = "pool-active")
        val rotatingPool = node(7L, "core", poolId = "pool-rotating")
        val conwayPool = node(8L, "core", poolId = "pool-conway")

        val allNodes = listOf(relay, missingPool, preparedPool, restartPool, unregisteredPool, activePool, rotatingPool, conwayPool)

        allNodes.forEach { n ->
            val net = if (n.id == 8L) "conway-net" else "preview-net"
            val era = if (n.id == 8L) "conway" else "dijkstra"
            every { cardano.networkKey(n) } returns net
            every { cardano.evidence(n) } returns CardanoRepository.EraEvidence(net, era, "current", "host:1/node:${n.id}")
        }

        val pubPrepared = ByteArray(96) { 1 }
        val pubUnregistered = ByteArray(96) { 2 }
        val pubActive = ByteArray(96) { 3 }
        val pubRotCurrent = ByteArray(96) { 4 }
        val pubRotFuture = ByteArray(96) { 5 }

        every { keysRepo.findAll() } returns
            listOf(
                LeiosVotingKey(11L, "preview-net", "pool-prepared", pubPrepared, ByteArray(48) { 1 }, 100L, Instant.now(), "cli"),
                LeiosVotingKey(12L, "preview-net", "pool-unregistered", pubUnregistered, ByteArray(48) { 2 }, 101L, Instant.now(), "cli"),
                LeiosVotingKey(13L, "preview-net", "pool-active", pubActive, ByteArray(48) { 3 }, 102L, Instant.now(), "cli"),
                LeiosVotingKey(14L, "preview-net", "pool-rotating", pubRotCurrent, ByteArray(48) { 4 }, 103L, Instant.now(), "cli"),
                LeiosVotingKey(15L, "preview-net", "pool-rotating", pubRotFuture, ByteArray(48) { 5 }, 104L, Instant.now(), "cli"),
            )
        every { installsRepo.findAll() } returns
            listOf(
                KeyInstallation(1L, 12L, 5L, 1L, "fp", "ip", null, "user:600", "installed", Instant.now(), null),
                KeyInstallation(2L, 13L, 6L, 1L, "fp", "ip", null, "user:600", "installed", Instant.now(), null),
                KeyInstallation(3L, 14L, 7L, 1L, "fp", "ip", null, "user:600", "installed", Instant.now(), null),
                KeyInstallation(4L, 15L, 7L, 1L, "fp", "ip", null, "user:600", "installed", Instant.now(), null),
            )
        every { obsRepo.findAll() } returns
            listOf(
                PoolKeyObservation(
                    id = 1L,
                    networkKey = "preview-net",
                    poolId = "pool-active",
                    observedAt = Instant.now(),
                    chainSlot = BigDecimal.ONE,
                    chainHash = ByteArray(32),
                    currentPublicKey = pubActive,
                    effectiveEpoch = BigDecimal.TEN,
                ),
                PoolKeyObservation(
                    id = 2L,
                    networkKey = "preview-net",
                    poolId = "pool-rotating",
                    observedAt = Instant.now(),
                    chainSlot = BigDecimal.ONE,
                    chainHash = ByteArray(32),
                    currentPublicKey = pubRotCurrent,
                    futurePublicKey = pubRotFuture,
                    effectiveEpoch = BigDecimal.TEN,
                    scheduledRetirement = BigDecimal.valueOf(1550),
                ),
                PoolKeyObservation(
                    id = 3L,
                    networkKey = "conway-net",
                    poolId = "pool-conway",
                    observedAt = Instant.now(),
                    chainSlot = BigDecimal.ONE,
                    chainHash = ByteArray(32),
                    scheduledRetirement = BigDecimal.valueOf(520),
                ),
            )

        val summary =
            LeiosNodeSummaryResolver.summarize(
                activeNodes = allNodes,
                cardanoRepository = cardano,
                leiosPendingRestartNodeIds = setOf(4L),
                leiosKeyRepository = keysRepo,
                keyInstallationRepository = installsRepo,
                poolKeyObservationRepository = obsRepo,
            )

        assertThat(summary[1L]?.leiosKeyStatus).isNull()
        assertThat(summary[2L]?.leiosKeyStatus).isEqualTo("missing")
        assertThat(summary[3L]?.leiosKeyStatus).isEqualTo("prepared")
        assertThat(summary[4L]?.leiosKeyStatus).isEqualTo("pending_restart")
        assertThat(summary[4L]?.leiosPendingRestart).isTrue()
        assertThat(summary[5L]?.leiosKeyStatus).isEqualTo("unregistered")
        assertThat(summary[6L]?.leiosKeyStatus).isEqualTo("active")
        assertThat(summary[7L]?.leiosKeyStatus).isEqualTo("rotation_pending")
        assertThat(summary[7L]?.scheduledRetirementEpoch).isEqualTo(1550L)
        assertThat(summary[8L]?.leiosKeyStatus).isNull()
        assertThat(summary[8L]?.scheduledRetirementEpoch).isEqualTo(520L)
    }
}
