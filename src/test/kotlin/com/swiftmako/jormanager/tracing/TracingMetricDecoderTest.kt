package com.swiftmako.jormanager.tracing

import com.google.common.truth.Truth.assertThat
import org.junit.jupiter.api.Test

class TracingMetricDecoderTest {
    private val decoder = TracingMetricDecoder()

    @Test
    fun decodeBuildsTypedMetricFamiliesFromRawCapture() {
        val snapshot = decoder.decode(fullMetricMap())

        assertThat(snapshot.chain)
            .isEqualTo(
                TracingChainMetrics(
                    blockNum = 7_403_221L,
                    slotNum = 7_403_221L,
                    slotInEpoch = 321L,
                    epoch = 490L,
                    density = 0.55,
                    tipBlock = "hash-123",
                )
            )
        assertThat(snapshot.kes)
            .isEqualTo(
                TracingKesMetrics(
                    operationalCertificateStartKesPeriod = 10L,
                    operationalCertificateExpiryKesPeriod = 72L,
                    currentKesPeriod = 36L,
                    remainingKesPeriods = 36L,
                )
            )
        assertThat(snapshot.forge)
            .isEqualTo(
                TracingForgeMetrics(
                    forgingEnabled = 1L,
                    aboutToLead = 2L,
                    nodeNotLeader = 3L,
                    nodeIsLeader = 4L,
                    forgedSlotLast = 7_403_221L,
                    forged = 5L,
                    adopted = 6L,
                )
            )
        assertThat(snapshot.mempool)
            .isEqualTo(
                TracingMempoolMetrics(
                    txsInMempool = 8L,
                    mempoolBytes = 9L,
                    txsProcessedNum = 123_456L,
                    txsSyncDuration = 10L,
                    txsSyncDurationTotal = 11L,
                    txsMempoolTimeoutSoft = 12L,
                )
            )
        assertThat(snapshot.peers)
            .isEqualTo(
                TracingPeerMetrics(
                    outgoingConnections = 13L,
                    incomingConnections = 14L,
                )
            )
    }

    @Test
    fun toNodeStateMetricsFallsBackToZeroWhenOptionalDashboardMetricsAreMissing() {
        val snapshot =
            decoder.decode(
                fullMetricMap().filterKeys {
                    it != TracingMetricDecoder.TXS_PROCESSED_NUM
                }
            )

        assertThat(snapshot.toNodeStateMetrics(peers = 0, incomingPeers = 0))
            .isEqualTo(
                NodeStateMetrics(
                    peers = 13,
                    incomingPeers = 14,
                    blockHeight = 7_403_221L,
                    remainingKESPeriods = 36,
                    epoch = 490L,
                    slot = 7_403_221L,
                    slotInEpoch = 321L,
                    txsProcessed = 0L,
                )
            )
    }

    @Test
    fun toNodeStateMetricsFallsBackToZeroWhenKesMetricsAreMissing() {
        val snapshot =
            decoder.decode(
                fullMetricMap().filterKeys {
                    it != TracingMetricDecoder.REMAINING_KES_PERIODS &&
                        it != TracingMetricDecoder.OPERATIONAL_CERTIFICATE_START_KES_PERIOD &&
                        it != TracingMetricDecoder.OPERATIONAL_CERTIFICATE_EXPIRY_KES_PERIOD &&
                        it != TracingMetricDecoder.CURRENT_KES_PERIOD
                }
            )

        assertThat(snapshot.toNodeStateMetrics(peers = 0, incomingPeers = 0))
            .isEqualTo(
                NodeStateMetrics(
                    peers = 13,
                    incomingPeers = 14,
                    blockHeight = 7_403_221L,
                    remainingKESPeriods = 0,
                    epoch = 490L,
                    slot = 7_403_221L,
                    slotInEpoch = 321L,
                    txsProcessed = 123_456L,
                )
            )
    }

    @Test
    fun decodeIgnoresWrongRawValueTagsAndKeepsOptionalLabelBackedFieldsSafe() {
        val snapshot =
            decoder.decode(
                fullMetricMap() +
                    mapOf(
                        TracingMetricDecoder.DENSITY to TracingRawMetricValue.Counter(99),
                        TracingMetricDecoder.TIP_BLOCK to TracingRawMetricValue.IntGauge(1),
                        TracingMetricDecoder.FORGE_FORGED to TracingRawMetricValue.IntGauge(7),
                    )
            )

        assertThat(snapshot.chain?.density).isNull()
        assertThat(snapshot.chain?.tipBlock).isNull()
        assertThat(snapshot.forge.forged).isNull()
        assertThat(snapshot.toNodeStateMetrics(peers = 0, incomingPeers = 0))
            .isEqualTo(
                NodeStateMetrics(
                    peers = 13,
                    incomingPeers = 14,
                    blockHeight = 7_403_221L,
                    remainingKESPeriods = 36,
                    epoch = 490L,
                    slot = 7_403_221L,
                    slotInEpoch = 321L,
                    txsProcessed = 123_456L,
                )
            )
    }

    @Test
    fun decodeSupportsClockworkPrefixedPeerMetricNames() {
        val snapshot =
            decoder.decode(
                fullMetricMap() +
                    mapOf(
                        TracingMetricDecoder.OUTBOUND_CONNS to TracingRawMetricValue.IntGauge(21L),
                        TracingMetricDecoder.INBOUND_CONNS to TracingRawMetricValue.IntGauge(22L),
                    ),
            )

        assertThat(snapshot.peers)
            .isEqualTo(
                TracingPeerMetrics(
                    outgoingConnections = 21L,
                    incomingConnections = 22L,
                )
            )
        assertThat(snapshot.toNodeStateMetrics(peers = 0, incomingPeers = 0)?.peers).isEqualTo(21)
        assertThat(snapshot.toNodeStateMetrics(peers = 0, incomingPeers = 0)?.incomingPeers).isEqualTo(22)
    }

    @Test
    fun decodeExtractsLeiosDbAndFetchMetricsAcrossIntAndCounterVariantsAndOmitsOnConway() {
        val conwaySnapshot = decoder.decode(fullMetricMap())
        assertThat(conwaySnapshot.leios).isNull()
        assertThat(conwaySnapshot.toNodeStateMetrics(peers = 0, incomingPeers = 0)?.leios).isNull()

        val dijkstraMetrics =
            fullMetricMap() +
                mapOf(
                    "cardano.node.metrics.leiosDbVolatileEbs_int" to TracingRawMetricValue.IntGauge(4L),
                    "cardano.node.metrics.leiosDbImmutableEbs_int" to TracingRawMetricValue.IntGauge(215L),
                    "cardano.node.metrics.leiosDbCopiedEbs_counter" to TracingRawMetricValue.Counter(212L),
                    "cardano.node.metrics.leiosDbEvictedEbs_counter" to TracingRawMetricValue.Counter(3L),
                    "cardano.node.metrics.leiosDbWalBytes_int" to TracingRawMetricValue.IntGauge(65_536L),
                    "cardano.node.metrics.leiosDbWritesAbandoned_counter" to TracingRawMetricValue.Counter(2L),
                    "cardano.node.metrics.leiosFetchBodyGoodBytes_counter" to TracingRawMetricValue.Counter(128_000L),
                    "cardano.node.metrics.leiosFetchBodyExtraBytes_counter" to TracingRawMetricValue.Counter(1_024L),
                    "cardano.node.metrics.leiosFetchBodyInvalidBytes_counter" to TracingRawMetricValue.Counter(0L),
                    "cardano.node.metrics.leiosFetchBodyEvictedBytes_counter" to TracingRawMetricValue.Counter(512L),
                    "cardano.node.metrics.leiosFetchTxsGoodBytes_counter" to TracingRawMetricValue.Counter(512_000L),
                    "cardano.node.metrics.leiosFetchTxsExtraBytes_counter" to TracingRawMetricValue.Counter(2_048L),
                    "cardano.node.metrics.leiosFetchTxsInvalidBytes_counter" to TracingRawMetricValue.Counter(0L),
                    "cardano.node.metrics.leiosFetchTxsEvictedBytes_counter" to TracingRawMetricValue.Counter(256L),
                )

        val snapshot = decoder.decode(dijkstraMetrics)
        assertThat(snapshot.leios).isNotNull()
        assertThat(snapshot.leios?.dbVolatileEbs).isEqualTo(4L)
        assertThat(snapshot.leios?.dbImmutableEbs).isEqualTo(215L)
        assertThat(snapshot.leios?.dbCopiedEbs).isEqualTo(212L)
        assertThat(snapshot.leios?.dbEvictedEbs).isEqualTo(3L)
        assertThat(snapshot.leios?.dbWalBytes).isEqualTo(65_536L)
        assertThat(snapshot.leios?.dbWritesAbandoned).isEqualTo(2L)
        assertThat(snapshot.leios?.fetchBodyGoodBytes).isEqualTo(128_000L)
        assertThat(snapshot.leios?.fetchTxsGoodBytes).isEqualTo(512_000L)

        val nodeLeios = snapshot.toNodeStateMetrics(peers = 0, incomingPeers = 0)?.leios
        assertThat(nodeLeios).isNotNull()
        assertThat(nodeLeios?.dbImmutableEbs).isEqualTo(215L)
        assertThat(nodeLeios?.dbWritesAbandoned).isEqualTo(2L)
        assertThat(nodeLeios?.fetchTxsEvictedBytes).isEqualTo(256L)
        assertThat(TracingMetricDecoder.DASHBOARD_REQUEST_NAMES).contains("cardano.node.metrics.leiosDbVolatileEbs_int")
        assertThat(TracingMetricDecoder.DASHBOARD_REQUEST_NAMES).contains("cardano.node.metrics.leiosFetchTxsGoodBytes_counter")
        assertThat(TracingMetricDecoder.DASHBOARD_REQUEST_NAMES).doesNotContain("cardano.node.metrics.leiosDbCopyErrors_counter")
        assertThat(TracingMetricDecoder.DASHBOARD_REQUEST_NAMES).doesNotContain("cardano.node.metrics.leiosDbSweepErrors_counter")
        assertThat(TracingMetricDecoder.DASHBOARD_REQUEST_NAMES).doesNotContain("cardano.node.metrics.leiosDbFillsRejected_counter")
    }

    private fun fullMetricMap(): Map<String, TracingRawMetricValue> =
        mapOf(
            TracingMetricDecoder.BLOCK_NUM to TracingRawMetricValue.IntGauge(7_403_221L),
            TracingMetricDecoder.SLOT_NUM to TracingRawMetricValue.IntGauge(7_403_221L),
            TracingMetricDecoder.SLOT_IN_EPOCH to TracingRawMetricValue.IntGauge(321L),
            TracingMetricDecoder.EPOCH to TracingRawMetricValue.IntGauge(490L),
            TracingMetricDecoder.DENSITY to TracingRawMetricValue.Label("0.55"),
            TracingMetricDecoder.TIP_BLOCK to TracingRawMetricValue.Label("hash-123"),
            TracingMetricDecoder.FORGING_ENABLED to TracingRawMetricValue.IntGauge(1L),
            TracingMetricDecoder.FORGE_ABOUT_TO_LEAD to TracingRawMetricValue.Counter(2L),
            TracingMetricDecoder.FORGE_NODE_NOT_LEADER to TracingRawMetricValue.Counter(3L),
            TracingMetricDecoder.FORGE_NODE_IS_LEADER to TracingRawMetricValue.Counter(4L),
            TracingMetricDecoder.FORGED_SLOT_LAST to TracingRawMetricValue.IntGauge(7_403_221L),
            TracingMetricDecoder.FORGE_FORGED to TracingRawMetricValue.Counter(5L),
            TracingMetricDecoder.FORGE_ADOPTED to TracingRawMetricValue.Counter(6L),
            TracingMetricDecoder.OPERATIONAL_CERTIFICATE_START_KES_PERIOD to TracingRawMetricValue.IntGauge(10L),
            TracingMetricDecoder.OPERATIONAL_CERTIFICATE_EXPIRY_KES_PERIOD to TracingRawMetricValue.IntGauge(72L),
            TracingMetricDecoder.CURRENT_KES_PERIOD to TracingRawMetricValue.IntGauge(36L),
            TracingMetricDecoder.REMAINING_KES_PERIODS to TracingRawMetricValue.IntGauge(36L),
            TracingMetricDecoder.TXS_IN_MEMPOOL to TracingRawMetricValue.IntGauge(8L),
            TracingMetricDecoder.MEMPOOL_BYTES to TracingRawMetricValue.IntGauge(9L),
            TracingMetricDecoder.TXS_PROCESSED_NUM to TracingRawMetricValue.Counter(123_456L),
            TracingMetricDecoder.TXS_SYNC_DURATION to TracingRawMetricValue.IntGauge(10L),
            TracingMetricDecoder.TXS_SYNC_DURATION_TOTAL to TracingRawMetricValue.Counter(11L),
            TracingMetricDecoder.TXS_MEMPOOL_TIMEOUT_SOFT to TracingRawMetricValue.Counter(12L),
            TracingMetricDecoder.OUTBOUND_CONNS to TracingRawMetricValue.IntGauge(13L),
            TracingMetricDecoder.INBOUND_CONNS to TracingRawMetricValue.IntGauge(14L),
        )
}
