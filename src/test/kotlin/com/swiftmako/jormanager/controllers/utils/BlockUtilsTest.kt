package com.swiftmako.jormanager.controllers.utils

import com.google.common.truth.Truth.assertThat
import com.muquit.libsodiumjna.SodiumLibrary
import com.swiftmako.jormanager.ktx.hexToByteArray
import com.swiftmako.jormanager.ktx.toHexString
import com.swiftmako.jormanager.model.*
import com.swiftmako.jormanager.utils.Blake2b
import com.swiftmako.jormanager.utils.CardanoLeaderElection
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.math.BigInteger
import java.nio.ByteBuffer
import java.time.Instant
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.experimental.xor

class BlockUtilsTest {
    private val byron =
        GenesisByron(
            startTime = 1506203091L,
            protocolConsts =
                ProtocolConsts(
                    k = 2160L
                ),
            blockVersionData =
                BlockVersionData(
                    slotDuration = 20000L
                )
        )

    private val shelley =
        GenesisShelley(
            activeSlotsCoeff = BigDecimal("0.05"),
            networkId = "Mainnet",
            networkMagic = 764824073L,
            slotLength = 1L,
            epochLength = 432000L,
            slotsPerKESPeriod = 129600L,
            systemStart = "2017-09-23T21:44:51Z",
            maxKESEvolutions = 62L
        )

    private val nodeStats =
        AtomicReference(
            NodeStats(
                isDefault = true,
                timestamp = 0L,
                nodeName = "",
                color = "",
                peers = 2,
                blockHeight = null,
                remainingKESPeriods = null,
                epoch = 215L,
                slot = 7938583L,
                slotInEpoch = 421783L,
                txsProcessed = 15L,
                incomingPeers = 15,
                epochLength = 432000,
            )
        )

    private val byronTest =
        GenesisByron(
            startTime = 1563999616L,
            protocolConsts =
                ProtocolConsts(
                    k = 2160L
                ),
            blockVersionData =
                BlockVersionData(
                    slotDuration = 20000L
                )
        )

    private val shelleyTest =
        GenesisShelley(
            activeSlotsCoeff = BigDecimal("0.05"),
            networkId = "Testnet",
            networkMagic = 1097911063L,
            slotLength = 1L,
            epochLength = 432000L,
            slotsPerKESPeriod = 129600L,
            systemStart = "2019-07-24T20:20:16Z",
            maxKESEvolutions = 62L
        )

    private val nodeStatsTest =
        AtomicReference(
            NodeStats(
                isDefault = true,
                timestamp = 0L,
                nodeName = "",
                color = "",
                peers = 2,
                blockHeight = null,
                remainingKESPeriods = null,
                epoch = 82L,
                slot = 5140657L,
                slotInEpoch = 86257L,
                txsProcessed = 15L,
                incomingPeers = 15,
                epochLength = 432000,
            )
        )

    private val byronGuild =
        GenesisByron(
            startTime = 1639090522L,
            protocolConsts =
                ProtocolConsts(
                    k = 36L,
                ),
            blockVersionData =
                BlockVersionData(
                    slotDuration = 100L,
                ),
        )

    private val nodeStatsGuild =
        AtomicReference(
            NodeStats(
                isDefault = true,
                timestamp = 0L,
                nodeName = "",
                color = "",
                peers = 2,
                blockHeight = null,
                remainingKESPeriods = null,
                epoch = 82L,
                slot = 82L * 3600L + 257L,
                slotInEpoch = 257L,
                txsProcessed = 15L,
                incomingPeers = 15,
                epochLength = 3600,
            )
        )

    private val shelleyGuild =
        GenesisShelley(
            activeSlotsCoeff = BigDecimal("0.05"),
            networkId = "Testnet",
            networkMagic = 141L,
            slotLength = 1L,
            epochLength = 3600L,
            slotsPerKESPeriod = 129600L,
            systemStart = "2021-12-09T22:55:22Z",
            maxKESEvolutions = 62L,
        )

    private val target = BlockUtils(nodeStats, "/usr/local/lib/libsodium.so")

    @Test
    fun `test getEpochAndSlot`() {
        val (epoch, slotInEpoch) = target.getEpochAndSlot(byron, shelley, 10_540_771L)

        assertThat(epoch).isEqualTo(221L)
        assertThat(slotInEpoch).isEqualTo(431_971L)
    }

    @Test
    fun `test getShelleyTransitionEpoch`() {
        val mainnetTransitionEpoch = target.getShelleyTransitionEpoch(byron, shelley)
        assertThat(mainnetTransitionEpoch).isEqualTo(208)

        val testnetTransitionEpoch = target.getShelleyTransitionEpoch(byronTest, shelleyTest)
        assertThat(testnetTransitionEpoch).isEqualTo(74)

        val guildTransitionEpoch = target.getShelleyTransitionEpoch(byronGuild, shelleyGuild)
        assertThat(guildTransitionEpoch).isEqualTo(2)
    }

    @Test
    fun `slotToTimestamp is monotonic with slot`() {
        val earlier = target.slotToTimestamp(byron, shelley, 14_021_149L)
        val later = target.slotToTimestamp(byron, shelley, 14_021_150L)

        assertThat(earlier).isLessThan(later)
    }

    @Test
    fun `slotToTimestamp returns same value for same slot`() {
        val first = target.slotToTimestamp(byron, shelley, 14_021_149L)
        val second = target.slotToTimestamp(byron, shelley, 14_021_149L)

        assertThat(first).isEqualTo(second)
    }

    @Test
    fun `slotToTimestamp formats expected pattern across UTC standard time and DST transitions`() {
        val shelleyStartEpochSec = 1596059091L
        val shelleyStartSlot = 4_492_800L

        fun slotAt(isoInstant: String): Long = shelleyStartSlot + (Instant.parse(isoInstant).epochSecond - shelleyStartEpochSec)

        val originalLocale = Locale.getDefault()
        val originalTimeZone = TimeZone.getDefault()
        try {
            Locale.setDefault(Locale.UK)
            val ukTarget = BlockUtils(nodeStats, "/usr/local/lib/libsodium.so")

            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            assertThat(ukTarget.slotToTimestamp(byron, shelley, shelleyStartSlot))
                .isEqualTo("2020-07-29T09:44:51.000 PM UTC")

            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            assertThat(ukTarget.slotToTimestamp(byron, shelley, slotAt("2026-03-08T09:59:59Z")))
                .isEqualTo("2026-03-08T01:59:59.000 AM PST")
            assertThat(ukTarget.slotToTimestamp(byron, shelley, slotAt("2026-03-08T10:00:01Z")))
                .isEqualTo("2026-03-08T03:00:01.000 AM PDT")
            assertThat(ukTarget.slotToTimestamp(byron, shelley, slotAt("2026-11-01T08:59:59Z")))
                .isEqualTo("2026-11-01T01:59:59.000 AM PDT")
            assertThat(ukTarget.slotToTimestamp(byron, shelley, slotAt("2026-11-01T09:00:01Z")))
                .isEqualTo("2026-11-01T01:00:01.000 AM PST")
        } finally {
            Locale.setDefault(originalLocale)
            TimeZone.setDefault(originalTimeZone)
        }
    }

    @Test
    fun testOverlaySlot() {
        val firstSlotOfEpoch = 11404800L
        val testSlot = 11553190L
        val result = target.isOverlaySlot(firstSlotOfEpoch, testSlot, BigDecimal("0.56"))
        assertThat(result).isFalse()

        val firstSlotOfEpoch2 = 17020800L
        val testSlot2 = 17043333L
        val result2 = target.isOverlaySlot(firstSlotOfEpoch2, testSlot2, BigDecimal("0.32"))
        assertThat(result2).isFalse()
    }

    @Test
    fun `overlay retains small exact decimals at rational ceiling boundaries`() {
        val first = 10_000_000L
        val d = BigDecimal("0.0004")
        assertThat(target.isOverlaySlot(first, first, d)).isTrue()
        assertThat(target.isOverlaySlot(first, first + 2499, d)).isFalse()
        assertThat(target.isOverlaySlot(first, first + 2500, d)).isTrue()
        assertThat(target.isOverlaySlot(first, first, BigDecimal.ZERO)).isFalse()
        assertThat(target.isOverlaySlot(first, first, BigDecimal("1e-400"))).isTrue()
    }

    @Test
    fun `VRF wrappers reject the other era threshold width`() {
        val activeSlots = CardanoLeaderElection.prepareActiveSlotCoefficient(BigDecimal("0.05"))
        val stake = StakeFraction(1.toBigInteger(), 3.toBigInteger())
        val praos = CardanoLeaderElection.prepare(activeSlots, stake, 32)
        val tpraos = CardanoLeaderElection.prepare(activeSlots, stake, 64)
        assertThrows<IllegalArgumentException> {
            target.isSlotLeaderTPraos(0, praos, ByteArray(32), byteArrayOf())
        }
        assertThrows<IllegalArgumentException> {
            target.isSlotLeaderPraos(0, tpraos, ByteArray(32), byteArrayOf())
        }
    }

    @Test
    fun mkInputVRFTest() {
        // {"slot": SlotNo 852974, "praosEpochNonce": Nonce "7427c5045f75518be00b21c76e44660d3cc7616ee34e91f284bb19468d3f45c2"}
        // Jun 16 12:50:14 brainy vpool-node[2955488]: {"rho'": InputVRF {unInputVRF = "0ab5f206b2a97c3c328d8600dab04c2a2a13c670114d07742e808ee4778307bf"}}
        val result =
            target
                .mkInputVRF(
                    852974L,
                    "7427c5045f75518be00b21c76e44660d3cc7616ee34e91f284bb19468d3f45c2".hexToByteArray()
                ).toHexString()
        assertThat(result).isEqualTo("0ab5f206b2a97c3c328d8600dab04c2a2a13c670114d07742e808ee4778307bf")
    }

    @Test
    fun vrfLeaderValueTest() {
        // Jun 17 13:18:53 brainy vpool-node[176000]: {"slot": SlotNo 941093, "praosEpochNonce": Nonce "6161ef68d404ab64f8f606a76a233d1868994a802ffe06dec32d6f13bbf2bde1"}
        // Jun 17 13:18:53 brainy vpool-node[176000]: {"rho'": InputVRF {unInputVRF = "52027a5b60de0f727093d0b370e8706f371991ab956a8a4ac6bef1917bc2e312"}}
        // Jun 17 13:18:53 brainy vpool-node[176000]: rho "46b9270749c6c5a8242e1e017e0c18cb137a5f2ba32263106000e6adea6cfa0f9d83c234a91dbd03d573e19bf24fd8faa74261a855feab64f45f52781f24ccba"
        // Jun 17 13:18:53 brainy vpool-node[176000]: foo 104851203780143120793757430757232003657789403622137095777340581482187202740116

        // vpool vrf skey
        val poolVrfSkey =
            "fd8b57ee76d8d9938a0fb5b61e63626e1604d900e84d0970d24bfd69b60fea98e7b493d575baa41450f7c8c82a462d6c7a5179d143536cdd1a50e8200e6db5d5".hexToByteArray()

        val result =
            target
                .mkInputVRF(
                    941093L,
                    "6161ef68d404ab64f8f606a76a233d1868994a802ffe06dec32d6f13bbf2bde1".hexToByteArray()
                ).toHexString()
        assertThat(result).isEqualTo("52027a5b60de0f727093d0b370e8706f371991ab956a8a4ac6bef1917bc2e312")

        val rho = target.vrfEvalCertified(result.hexToByteArray(), poolVrfSkey).toHexString()
        assertThat(rho).isEqualTo("46b9270749c6c5a8242e1e017e0c18cb137a5f2ba32263106000e6adea6cfa0f9d83c234a91dbd03d573e19bf24fd8faa74261a855feab64f45f52781f24ccba")

        val foo = target.vrfLeaderValue(rho.hexToByteArray()).toHexString()

//        val expected =
//            BigInteger("104851203780143120793757430757232003657789403622137095777340581482187202740116").toByteArray()
//                .toHexString()
        assertThat(foo).isEqualTo("e7cfada3aed09d74df7cbbfa633389da58943e3fbe76da3a4eabde9f56dfbf94")
    }

    @Test
    fun `mkSeed and mkInputVRF match golden vectors and libsodium across boundary slots`() {
        val testnetNonce = "70c0f591099a8de944e02585841d602479493f2d7e360f04c8b8cf990988eda3".hexToByteArray()
        val firstSeed = target.mkSeed(7397153L, testnetNonce)
        assertThat(firstSeed.toHexString()).isEqualTo("7e2a4eff14e47fa5d8df184a1d6c3e8906837224a7f9392d1994293a4bc6d709")
        firstSeed.fill(0)
        assertThat(target.mkSeed(7397153L, testnetNonce).toHexString())
            .isEqualTo("7e2a4eff14e47fa5d8df184a1d6c3e8906837224a7f9392d1994293a4bc6d709")

        val seedL = SodiumLibrary.cryptoBlake2bHash(ByteBuffer.allocate(8).putLong(1L).array(), null)
        assertThat(seedL.toHexString()).isEqualTo("12dd0a6a7d0e222a97926da03adb5a7768d31cc7c5c2bd6828e14a7d25fa3a60")

        val boundarySlots =
            listOf(
                0L,
                1L,
                255L,
                256L,
                852974L,
                941093L,
                7397153L,
                14398146L,
                50670495L,
                Int.MAX_VALUE.toLong(),
                Int.MAX_VALUE.toLong() + 1L,
                Long.MAX_VALUE,
                -1L,
                Long.MIN_VALUE,
            )
        for (slot in boundarySlots) {
            val concat =
                ByteBuffer
                    .allocate(8 + testnetNonce.size)
                    .putLong(slot)
                    .put(testnetNonce)
                    .array()
            val expectedInputVrf = SodiumLibrary.cryptoBlake2bHash(concat, null)
            val expectedSeed = ByteArray(expectedInputVrf.size) { i -> expectedInputVrf[i] xor seedL[i] }
            assertThat(target.mkInputVRF(slot, testnetNonce)).isEqualTo(expectedInputVrf)
            assertThat(target.mkSeed(slot, testnetNonce)).isEqualTo(expectedSeed)
        }
    }

    @Test
    fun `mkSeed and mkInputVRF isolate ThreadLocal slot buffers across concurrent threads`() {
        val nonce = "6161ef68d404ab64f8f606a76a233d1868994a802ffe06dec32d6f13bbf2bde1".hexToByteArray()
        val seedL = Blake2b.hash256(ByteBuffer.allocate(8).putLong(1L).array())
        val threadCount = 8
        val iterationsPerThread = 1000
        val barrier = CyclicBarrier(threadCount)
        val executor = Executors.newFixedThreadPool(threadCount)
        try {
            val futures =
                (0 until threadCount).map { threadIndex ->
                    executor.submit(
                        Callable {
                            barrier.await(10, TimeUnit.SECONDS)
                            for (step in 0 until iterationsPerThread) {
                                val slot = (threadIndex.toLong() + 1L) * 0x0102030405060708L + step.toLong()
                                val expectedInput =
                                    Blake2b.hash256(
                                        ByteBuffer
                                            .allocate(8 + nonce.size)
                                            .putLong(slot)
                                            .put(nonce)
                                            .array()
                                    )
                                val expectedSeed = ByteArray(expectedInput.size) { i -> expectedInput[i] xor seedL[i] }
                                assertThat(target.mkInputVRF(slot, nonce)).isEqualTo(expectedInput)
                                assertThat(target.mkSeed(slot, nonce)).isEqualTo(expectedSeed)
                            }
                        }
                    )
                }
            futures.forEach { it.get(30, TimeUnit.SECONDS) }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `VRF wrappers match BigInteger threshold evaluation in both eras`() {
        val poolVrfSkey =
            "fd8b57ee76d8d9938a0fb5b61e63626e1604d900e84d0970d24bfd69b60fea98e7b493d575baa41450f7c8c82a462d6c7a5179d143536cdd1a50e8200e6db5d5".hexToByteArray()
        val eta0 = "6161ef68d404ab64f8f606a76a233d1868994a802ffe06dec32d6f13bbf2bde1".hexToByteArray()
        val activeSlots = CardanoLeaderElection.prepareActiveSlotCoefficient(BigDecimal("0.5"))
        val stake = StakeFraction(2.toBigInteger(), 3.toBigInteger())
        val praosThreshold = CardanoLeaderElection.prepare(activeSlots, stake, 32)
        val tpraosThreshold = CardanoLeaderElection.prepare(activeSlots, stake, 64)

        for (slot in 941090L..941105L) {
            val tpraosCert = BigInteger(1, target.vrfEvalCertified(target.mkSeed(slot, eta0), poolVrfSkey))
            val praosCert = BigInteger(1, target.vrfLeaderValue(target.vrfEvalCertified(target.mkInputVRF(slot, eta0), poolVrfSkey)))
            assertThat(target.isSlotLeaderTPraos(slot, tpraosThreshold, eta0, poolVrfSkey))
                .isEqualTo(tpraosThreshold.isLeader(tpraosCert))
            assertThat(target.isSlotLeaderPraos(slot, praosThreshold, eta0, poolVrfSkey))
                .isEqualTo(praosThreshold.isLeader(praosCert))
        }
    }
}
