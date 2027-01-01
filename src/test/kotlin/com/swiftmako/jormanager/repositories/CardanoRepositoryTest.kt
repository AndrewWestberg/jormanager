package com.swiftmako.jormanager.repositories

import com.google.common.truth.Truth.assertThat
import com.swiftmako.jormanager.controllers.utils.HostConnection
import com.swiftmako.jormanager.entities.File
import com.swiftmako.jormanager.entities.Host
import com.swiftmako.jormanager.entities.Node
import com.swiftmako.jormanager.model.Config
import com.swiftmako.jormanager.model.GenesisShelley
import com.swiftmako.jormanager.spring.config.Configuration
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.spyk
import io.mockk.unmockkConstructor
import io.mockk.verify
import java.util.Optional
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class CardanoRepositoryTest {
    private val configuration = Configuration()
    private val jsonMapper = configuration.getJsonMapper()
    private val lenientJsonMapper = configuration.getLenientJsonMapper()
    private val files = mockk<FileRepository>()
    private val repository = CardanoRepository(
        jsonMapper,
        lenientJsonMapper,
        files,
    )

    private val host = Host(
        id = 1,
        type = "remote",
        cardanoCliPath = "/bin/cardano-cli",
        cardanoNodePath = "/bin/cardano-node",
        hostname = "example",
        sshUser = "operator",
        nodeHomePath = "/nodes",
    )
    private val node = Node(
        id = 2,
        hostId = 1,
        color = "",
        type = "core",
        processorThreads = 1,
        name = "core",
        listen = "127.0.0.1",
        port = 3001,
        promPort = 12798,
        genesisByronFileId = 1,
        genesisShelleyFileId = 2,
        genesisAlonzoFileId = 3,
        genesisConwayFileId = 4,
        configFileId = 5,
        poolId = "pool",
        isDefault = true,
    )

    private fun stubNodeFiles() {
        val hash = "a".repeat(64)
        every { files.findById(2) } returns Optional.of(
            File(
                id = 2,
                name = "shelley-genesis.json",
                content = """{
                    "activeSlotsCoeff":0.05,
                    "networkId":"Testnet",
                    "networkMagic":164,
                    "slotLength":1,
                    "epochLength":432000,
                    "slotsPerKESPeriod":129600,
                    "systemStart":"2026-10-18T00:00:00Z",
                    "maxKESEvolutions":62
                }""",
            ),
        )
        every { files.findById(5) } returns Optional.of(
            File(
                id = 5,
                name = "config.json",
                content = """{
                    "RequiresNetworkMagic":"RequiresMagic",
                    "ByronGenesisHash":"$hash",
                    "ShelleyGenesisHash":"$hash",
                    "AlonzoGenesisHash":"$hash",
                    "ConwayGenesisHash":"$hash",
                    "DijkstraGenesisHash":"$hash"
                }""",
            ),
        )
    }

    @Test
    fun `getEra invokes cardano-cli latest query tip first without blank arguments`() {
        stubNodeFiles()
        val invocations = mutableListOf<List<String>>()
        mockkConstructor(HostConnection::class)
        try {
            every { anyConstructed<HostConnection>().commandArgs(any()) } answers {
                val args = firstArg<List<String>>()
                invocations += args
                """{"era":"Dijkstra","slot":1234,"hash":"${"b".repeat(64)}","epoch":5,"block":42}"""
            }

            val era = repository.getEra(host, node, "--testnet-magic 164", "--socket-path /nodes/core/db/socket")
            assertThat(era).isEqualTo("dijkstra")
            assertThat(invocations).containsExactly(
                listOf(
                    "/bin/cardano-cli",
                    "latest",
                    "query",
                    "tip",
                    "--testnet-magic",
                    "164",
                    "--socket-path",
                    "/nodes/core/db/socket",
                    "--output-json",
                ),
            )
            val evidence = repository.evidence(node)
            assertThat(evidence.freshness).isEqualTo("current")
            assertThat(evidence.era).isEqualTo("dijkstra")
        } finally {
            unmockkConstructor(HostConnection::class)
        }
    }

    @Test
    fun `getEra falls back to legacy query tip when latest query tip fails and marks unavailable if both fail`() {
        stubNodeFiles()
        val invocations = mutableListOf<List<String>>()
        mockkConstructor(HostConnection::class)
        try {
            every { anyConstructed<HostConnection>().commandArgs(any()) } answers {
                val args = firstArg<List<String>>()
                invocations += args
                if (args.getOrNull(1) == "latest") {
                    throw RuntimeException("Invalid argument `latest'")
                }
                """{"era":"Conway","slot":999,"hash":"${"c".repeat(64)}","epoch":2,"block":10}"""
            }

            val era = repository.getEra(host, node, "--testnet-magic 164", "--socket-path /nodes/core/db/socket")
            assertThat(era).isEqualTo("conway")
            assertThat(invocations).hasSize(2)
            assertThat(invocations[0].subList(0, 4)).isEqualTo(listOf("/bin/cardano-cli", "latest", "query", "tip"))
            assertThat(invocations[1].subList(0, 3)).isEqualTo(listOf("/bin/cardano-cli", "query", "tip"))
            assertThat(repository.evidence(node).freshness).isEqualTo("current")

            every { anyConstructed<HostConnection>().commandArgs(any()) } throws RuntimeException("socket unavailable")
            assertThrows<RuntimeException> {
                repository.getEra(host, node, "--testnet-magic 164", "--socket-path /nodes/core/db/socket")
            }
            assertThat(repository.evidence(node).freshness).isEqualTo("unavailable")
        } finally {
            unmockkConstructor(HostConnection::class)
        }
    }

    @Test
    fun `networkKey caches file digests when unchanged and invalidates when node files or discriminator change`() {
        val shelleySpy = spyk(jsonMapper)
        val configSpy = spyk(lenientJsonMapper)
        val cachedRepo = CardanoRepository(
            shelleySpy,
            configSpy,
            files,
        )
        val hashA = "a".repeat(64)
        val hashB = "b".repeat(64)
        val hashC = "c".repeat(64)
        var shelleyContent =
            """{
                "activeSlotsCoeff":0.05,
                "networkId":"Testnet",
                "networkMagic":164,
                "slotLength":1,
                "epochLength":432000,
                "slotsPerKESPeriod":129600,
                "systemStart":"2026-10-18T00:00:00Z",
                "maxKESEvolutions":62
            }"""
        var configContent =
            """{
                "RequiresNetworkMagic":"RequiresMagic",
                "ByronGenesisHash":"$hashA",
                "ShelleyGenesisHash":"$hashA",
                "AlonzoGenesisHash":"$hashA",
                "ConwayGenesisHash":"$hashA",
                "DijkstraGenesisHash":"$hashA"
            }"""
        every { files.findById(2) } answers { Optional.of(File(id = 2, name = "shelley-genesis.json", content = shelleyContent)) }
        every { files.findById(5) } answers { Optional.of(File(id = 5, name = "config.json", content = configContent)) }
        every { files.findById(22) } returns Optional.of(
            File(
                id = 22,
                name = "shelley-genesis-2.json",
                content = shelleyContent.replace("2026-10-18T00:00:00Z", "2026-11-01T00:00:00Z"),
            ),
        )
        every { files.findById(55) } returns Optional.of(
            File(
                id = 55,
                name = "config-2.json",
                content = configContent.replace(hashA, hashC),
            ),
        )

        val key1 = cachedRepo.networkKey(node)
        repeat(10) {
            assertThat(cachedRepo.networkKey(node)).isEqualTo(key1)
        }
        verify(exactly = 1) { shelleySpy.readValue(any<String>(), GenesisShelley::class.java) }
        verify(exactly = 1) { configSpy.readTree(any<String>()) }

        // Discriminator change invalidates cached networkKey without re-parsing unchanged Shelley genesis
        val keyDisc = cachedRepo.networkKey(node.copy(networkKeyDiscriminator = "fork-1"))
        assertThat(keyDisc).isNotEqualTo(key1)
        verify(exactly = 1) { shelleySpy.readValue(any<String>(), GenesisShelley::class.java) }
        verify(exactly = 2) { configSpy.readTree(any<String>()) }

        // Shelley content change invalidates both genesis digest and networkKey
        shelleyContent = shelleyContent.replace("\"networkMagic\":164", "\"networkMagic\":165")
        val keyShelleyChanged = cachedRepo.networkKey(node)
        assertThat(keyShelleyChanged).isNotEqualTo(key1)
        verify(exactly = 2) { shelleySpy.readValue(any<String>(), GenesisShelley::class.java) }
        verify(exactly = 3) { configSpy.readTree(any<String>()) }

        // Upgrading config from legacy flat to schema v5 envelope keeps the exact same networkKey
        configContent =
            """{
                "${'$'}schema":"https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json",
                "Version":5,
                "MinNodeVersion":"12.0.0",
                "Configuration":{
                    "Protocol":{
                        "RequiresNetworkMagic":"RequiresMagic",
                        "ByronGenesisHash":"$hashA",
                        "ShelleyGenesisHash":"$hashA",
                        "AlonzoGenesisHash":"$hashA",
                        "ConwayGenesisHash":"$hashA",
                        "DijkstraGenesisHash":"$hashA"
                    }
                }
            }"""
        assertThat(cachedRepo.networkKey(node)).isEqualTo(keyShelleyChanged)

        // Config content change invalidates networkKey
        configContent = configContent.replace(hashA, hashB)
        val keyConfigChanged = cachedRepo.networkKey(node)
        assertThat(keyConfigChanged).isNotEqualTo(keyShelleyChanged)

        // File ID changes invalidate immediately
        val keyNewGenesisId = cachedRepo.networkKey(node.copy(genesisShelleyFileId = 22))
        assertThat(keyNewGenesisId).isNotEqualTo(keyConfigChanged)
        val keyNewConfigId = cachedRepo.networkKey(node.copy(configFileId = 55))
        assertThat(keyNewConfigId).isNotEqualTo(keyConfigChanged)
    }

    @Test
    fun `networkKey stays identical across pre-Conway Conway and Dijkstra config snapshots of the same network`() {
        val byronHash = "1".repeat(64)
        val shelleyHash = "2".repeat(64)
        val alonzoHash = "3".repeat(64)
        val conwayHash = "4".repeat(64)
        val dijkstraHash = "5".repeat(64)
        every { files.findById(2) } returns Optional.of(
            File(
                id = 2,
                name = "mainnet-shelley-genesis.json",
                content = """{
                    "activeSlotsCoeff":0.05,
                    "networkId":"Mainnet",
                    "networkMagic":764824073,
                    "slotLength":1,
                    "epochLength":432000,
                    "slotsPerKESPeriod":129600,
                    "systemStart":"2017-09-23T21:44:51Z",
                    "maxKESEvolutions":62
                }""",
            ),
        )
        every { files.findById(101) } returns Optional.of(
            File(
                id = 101,
                name = "legacy-pre-conway-config.json",
                content = """{
                    "RequiresNetworkMagic":"RequiresNoMagic",
                    "ByronGenesisHash":"$byronHash",
                    "ShelleyGenesisHash":"$shelleyHash",
                    "AlonzoGenesisHash":"$alonzoHash"
                }""",
            ),
        )
        every { files.findById(102) } returns Optional.of(
            File(
                id = 102,
                name = "conway-config.json",
                content = """{
                    "RequiresNetworkMagic":"RequiresNoMagic",
                    "ByronGenesisHash":"$byronHash",
                    "ShelleyGenesisHash":"$shelleyHash",
                    "AlonzoGenesisHash":"$alonzoHash",
                    "ConwayGenesisHash":"$conwayHash"
                }""",
            ),
        )
        every { files.findById(103) } returns Optional.of(
            File(
                id = 103,
                name = "dijkstra-config.json",
                content = """{
                    "RequiresNetworkMagic":"RequiresNoMagic",
                    "ByronGenesisHash":"$byronHash",
                    "ShelleyGenesisHash":"$shelleyHash",
                    "AlonzoGenesisHash":"$alonzoHash",
                    "ConwayGenesisHash":"$conwayHash",
                    "DijkstraGenesisHash":"$dijkstraHash"
                }""",
            ),
        )

        val preConwayNode = node.copy(id = 10, configFileId = 101)
        val conwayNode = node.copy(id = 11, configFileId = 102)
        val dijkstraNode = node.copy(id = 12, configFileId = 103)

        val preConwayKey = repository.networkKey(preConwayNode)
        assertThat(repository.networkKey(conwayNode)).isEqualTo(preConwayKey)
        assertThat(repository.networkKey(dijkstraNode)).isEqualTo(preConwayKey)
    }
}
