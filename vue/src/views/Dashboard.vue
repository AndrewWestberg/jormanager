<template>
  <div class="jm-dashboard">
    <div class="jm-page-header">
      <h1 class="jm-page-title">
        Mission Control
      </h1>
    </div>

    <!-- Hero Telemetry Strip: 320px Epoch Gauge + 2x2 Fleet KPIs -->
    <div class="jm-dash-hero">
      <section
        class="jm-card jm-epoch-hero"
        aria-label="Epoch Time Remaining"
      >
        <div class="jm-epoch-eyebrow">
          <span>Epoch Time Remaining</span>
          <span
            v-if="isEpochStale"
            class="jm-pill jm-pill-rose"
          >Stale</span>
        </div>
        <div class="jm-epoch-ring-wrap">
          <svg
            class="jm-epoch-ring-svg"
            viewBox="0 0 180 180"
            aria-hidden="true"
          >
            <defs>
              <linearGradient
                id="jmEpochGrad"
                x1="0%"
                y1="0%"
                x2="100%"
                y2="100%"
              >
                <stop
                  offset="0%"
                  :stop-color="ringStartColor"
                />
                <stop
                  offset="100%"
                  :stop-color="ringEndColor"
                />
              </linearGradient>
            </defs>
            <circle
              cx="90"
              cy="90"
              r="76"
              fill="none"
              stroke="var(--jm-border-subtle)"
              stroke-width="11"
            />
            <circle
              cx="90"
              cy="90"
              r="76"
              fill="none"
              stroke="url(#jmEpochGrad)"
              stroke-width="11"
              stroke-linecap="round"
              :stroke-dasharray="ringCircumference"
              :stroke-dashoffset="ringDashOffset"
            />
          </svg>
          <div class="jm-epoch-ring-center">
            <span class="jm-epoch-label">Epoch</span>
            <span class="jm-epoch-number jm-mono">{{ hasEpochData ? epoch : '—' }}</span>
            <span
              v-if="hasEpochData"
              class="jm-epoch-pct jm-mono"
            >{{ epochProgressPercent.toFixed(1) }}%</span>
          </div>
        </div>
        <div
          class="jm-epoch-countdown"
          :class="[hasEpochData ? 'jm-mono' : 'text-secondary', epochRemainingClass]"
        >
          {{ hasEpochData ? epochTimeRemaining : 'Awaiting telemetry' }}
        </div>
        <div
          v-if="hasEpochData"
          class="jm-epoch-slot"
        >
          Slot <span class="jm-mono">{{ slot.toLocaleString() }}</span> / <span class="jm-mono">{{ epochLength.toLocaleString() }}</span>
        </div>
      </section>

      <div class="jm-kpi-grid">
        <!-- Active Fleet -->
        <div class="jm-card jm-kpi-card">
          <div class="jm-kpi-top">
            <span class="jm-kpi-label">Active Fleet</span>
            <span
              class="jm-kpi-icon jm-kpi-icon--cyan"
              aria-hidden="true"
            >
              <font-awesome-icon :icon="['fas', 'dice-d20']" />
            </span>
          </div>
          <div class="jm-kpi-value">
            <template v-if="activeNodeCount > 0">
              <span class="jm-mono">{{ activeNodeCount }}</span>
              <span class="jm-kpi-unit"> node{{ activeNodeCount === 1 ? '' : 's' }}</span>
            </template>
            <span
              v-else
              class="jm-mono"
            >—</span>
          </div>
          <div class="jm-kpi-foot">
            <template v-if="activeNodeCount > 0">
              <div class="jm-kpi-breakdown">
                <span class="jm-text-emerald">
                  <span class="jm-mono">{{ coreNodeCount }}</span> Block Producer{{ coreNodeCount === 1 ? '' : 's' }}
                </span>
                <span class="jm-text-secondary">
                  <span class="jm-mono">{{ relayNodeCount }}</span> Relay{{ relayNodeCount === 1 ? '' : 's' }}
                </span>
              </div>
            </template>
            <span v-else>Awaiting telemetry</span>
          </div>
        </div>

        <!-- Chain Tip Height -->
        <div class="jm-card jm-kpi-card">
          <div class="jm-kpi-top">
            <span class="jm-kpi-label">Chain Tip Height</span>
            <span
              class="jm-kpi-icon jm-kpi-icon--indigo"
              aria-hidden="true"
            >
              <font-awesome-icon :icon="['fas', 'cubes']" />
            </span>
          </div>
          <div class="jm-kpi-value jm-mono">
            {{ highestTip > 0 ? highestTip.toLocaleString() : '—' }}
          </div>
          <div class="jm-kpi-foot">
            <div class="d-flex align-items-center gap-2 flex-wrap">
              <span
                v-if="tipDelta !== null && tipDelta > 2"
                class="jm-pill jm-pill-amber"
              >
                Out of Sync (<span class="jm-mono">Δ {{ tipDelta }}</span>)
              </span>
              <span
                v-else-if="tipDelta !== null"
                class="jm-text-emerald"
              >
                Nodes in sync
              </span>
              <span v-else-if="staleNodeCount === 0">
                Awaiting telemetry
              </span>
              <span
                v-if="staleNodeCount > 0"
                class="jm-pill jm-pill-rose"
              >
                <span class="jm-mono">{{ staleNodeCount }}</span> Offline
              </span>
            </div>
            <span v-if="blockHeightSeries.length">
              <template v-if="staleNodeCount > 0">
                <span class="jm-mono">{{ latestBlockHeights.length }}</span> of <span class="jm-mono">{{ blockHeightSeries.length }}</span> reporting
              </template>
              <template v-else>
                <span class="jm-mono">{{ latestBlockHeights.length }}</span> reporting
              </template>
            </span>
          </div>
        </div>

        <!-- KES Key Readiness -->
        <div class="jm-card jm-kpi-card">
          <div class="jm-kpi-top">
            <span class="jm-kpi-label">KES Key Readiness</span>
            <span
              class="jm-kpi-icon jm-kpi-icon--emerald"
              aria-hidden="true"
            >
              <font-awesome-icon :icon="['fas', 'key']" />
            </span>
          </div>
          <div class="jm-kpi-value">
            <template v-if="minKesDays !== null">
              <span class="jm-mono">{{ minKesDays.toFixed(1) }}</span>
              <span class="jm-kpi-unit"> days min</span>
            </template>
            <span
              v-else
              class="jm-mono"
            >—</span>
          </div>
          <div class="jm-kpi-foot">
            <div class="d-flex align-items-center gap-2 flex-wrap">
              <span
                v-if="kesStatus.isException"
                class="jm-pill"
                :class="kesStatus.cls"
              >
                {{ kesStatus.label }}
              </span>
              <span
                v-else
                :class="minKesDays !== null ? 'jm-text-emerald' : ''"
              >
                {{ kesStatus.label }}
              </span>
              <router-link
                v-if="pendingRestartCount > 0"
                to="/nodes"
                class="jm-pill jm-pill-amber text-decoration-none"
                data-testid="dashboard-pending-restart-pill"
              >
                <span class="jm-mono">{{ pendingRestartCount }}</span> Pending Restart
              </router-link>
              <router-link
                v-if="leiosIncompleteCount > 0"
                to="/nodes"
                class="jm-pill jm-pill-amber text-decoration-none"
                data-testid="dashboard-leios-incomplete-pill"
              >
                <span class="jm-mono">{{ leiosIncompleteCount }}</span> Leios incomplete
              </router-link>
            </div>
            <span v-if="remainingKESSeriesCategoryLabels.length">
              <span class="jm-mono">{{ remainingKESSeriesCategoryLabels.length }}</span> Block Producer{{ remainingKESSeriesCategoryLabels.length === 1 ? '' : 's' }}
            </span>
          </div>
        </div>

        <!-- Network Peers -->
        <div class="jm-card jm-kpi-card">
          <div class="jm-kpi-top">
            <span class="jm-kpi-label">Network Peers</span>
            <span
              class="jm-kpi-icon jm-kpi-icon--amber"
              aria-hidden="true"
            >
              <font-awesome-icon :icon="['fas', 'network-wired']" />
            </span>
          </div>
          <div class="jm-kpi-value">
            <template v-if="hasPeerTelemetry">
              <span class="jm-mono">{{ totalPeers }}</span>
              <span class="jm-kpi-unit"> connected</span>
            </template>
            <span
              v-else
              class="jm-mono"
            >—</span>
          </div>
          <div class="jm-kpi-foot">
            <div
              v-if="hasPeerTelemetry"
              class="jm-kpi-breakdown"
            >
              <span class="jm-text-cyan">
                ↑ <span class="jm-mono">{{ totalOutgoingPeers }}</span> Outgoing
              </span>
              <span class="jm-text-emerald">
                ↓ <span class="jm-mono">{{ totalIncomingPeers }}</span> Incoming
              </span>
            </div>
            <span v-else>Awaiting telemetry</span>
          </div>
        </div>
      </div>
    </div>

    <!-- Leios Pipeline Health Strip (Dijkstra only) -->
    <section
      v-if="hasLeiosTelemetry"
      class="jm-leios-strip"
      aria-label="Leios Pipeline Telemetry"
      data-testid="dashboard-leios-strip"
    >
      <div class="jm-card jm-kpi-card">
        <div class="jm-kpi-top">
          <span class="jm-kpi-label">LeiosDB Endorser Blocks</span>
          <span
            class="jm-kpi-icon jm-kpi-icon--cyan"
            aria-hidden="true"
          >
            <font-awesome-icon :icon="['fas', 'cubes']" />
          </span>
        </div>
        <div class="jm-kpi-value">
          <template v-if="leiosDbReportingCount > 0">
            <span class="jm-mono">{{ leiosDbImmutableMax.toLocaleString() }}</span>
            <span class="jm-kpi-unit"> imm · </span>
            <span class="jm-mono">{{ leiosDbVolatileMax.toLocaleString() }}</span>
            <span class="jm-kpi-unit"> vol</span>
          </template>
          <span
            v-else
            class="jm-mono"
          >—</span>
        </div>
        <div class="jm-kpi-foot">
          <div class="d-flex align-items-center gap-2 flex-wrap">
            <span
              v-if="leiosDbErrorTotal > 0"
              class="jm-pill jm-pill-rose"
              data-testid="dashboard-leios-db-errors"
            >
              <span class="jm-mono">{{ leiosDbErrorTotal }}</span> DB errors
            </span>
            <span
              v-else-if="leiosDbReportingCount > 0"
              class="jm-text-emerald"
            >
              WAL <span class="jm-mono">{{ formatBytes(leiosDbWalMax) }}</span>
            </span>
            <span v-else>Awaiting LeiosDB metrics</span>
          </div>
          <span v-if="leiosDbReportingCount > 0">
            <span class="jm-mono">{{ leiosDbReportingCount }}</span> reporting
          </span>
        </div>
      </div>

      <div class="jm-card jm-kpi-card">
        <div class="jm-kpi-top">
          <span
            class="jm-kpi-label"
            data-testid="dashboard-leios-cert-label"
          >Epoch{{ leiosSummaryEpoch != null ? ` ${leiosSummaryEpoch}` : '' }} EB Certification</span>
          <span
            class="jm-kpi-icon jm-kpi-icon--emerald"
            aria-hidden="true"
          >
            <font-awesome-icon :icon="['fas', 'clipboard-list']" />
          </span>
        </div>
        <div class="jm-kpi-value">
          <template v-if="leiosNetworkSummary && leiosNetworkSummary.announcedEbs > 0">
            <span class="jm-mono">{{ leiosCertRate.toFixed(1) }}%</span>
            <span class="jm-kpi-unit"> (<span class="jm-mono">{{ leiosNetworkSummary.certifiedEbs }}/{{ leiosNetworkSummary.announcedEbs }}</span>)</span>
          </template>
          <span
            v-else
            class="jm-mono"
          >—</span>
        </div>
        <div class="jm-kpi-foot">
          <router-link
            to="/blocks?tab=endorsed"
            class="text-decoration-none jm-text-cyan"
            data-testid="dashboard-leios-blocks-link"
          >
            <template v-if="leiosMyPoolsSummary && leiosMyPoolsSummary.announcedEbs > 0">
              My Pools: <span class="jm-mono">{{ leiosMyPoolsSummary.certifiedEbs }}/{{ leiosMyPoolsSummary.announcedEbs }}</span> EBs
            </template>
            <template v-else-if="leiosMyVotesSummary && leiosMyVotesSummary.votesCast > 0">
              My Votes: <span class="jm-mono">{{ leiosMyVotesSummary.votesCast }}</span> cast
              (<span class="jm-mono">{{ leiosMyVotesDenominatorText }}</span>)
            </template>
            <template v-else>
              View endorsed blocks
            </template>
          </router-link>
          <span v-if="leiosNetworkSummary">
            <span class="jm-mono">{{ leiosNetworkSummary.endorsedTxs.toLocaleString() }}</span> endorsed txs
          </span>
        </div>
      </div>

      <div class="jm-card jm-kpi-card">
        <div class="jm-kpi-top">
          <span class="jm-kpi-label">Live BLS Voting</span>
          <span
            class="jm-kpi-icon jm-kpi-icon--indigo"
            aria-hidden="true"
          >
            <font-awesome-icon :icon="['fas', 'key']" />
          </span>
        </div>
        <div class="jm-kpi-value">
          <template v-if="hasLiveVotingCounters">
            <span class="jm-mono">{{ totalVotesCast.toLocaleString() }}</span>
            <span class="jm-kpi-unit"> cast</span>
          </template>
          <span
            v-else
            class="jm-mono"
          >—</span>
        </div>
        <div class="jm-kpi-foot">
          <div class="d-flex align-items-center gap-2 flex-wrap">
            <span
              v-if="totalLeiosWarnings > 0"
              class="jm-pill jm-pill-amber"
              data-testid="dashboard-leios-warnings"
            >
              <span class="jm-mono">{{ totalLeiosWarnings }}</span> warnings
            </span>
            <span
              v-else-if="hasLiveVotingCounters"
              class="text-secondary"
            >
              <span class="jm-mono">{{ totalVotesSkipped.toLocaleString() }}</span> skipped · <span class="jm-mono">{{ totalEbsForged }}</span> forged
            </span>
            <span v-else>Enable Leios tracing for live votes</span>
          </div>
        </div>
      </div>

      <div class="jm-card jm-kpi-card">
        <div class="jm-kpi-top">
          <span class="jm-kpi-label">LeiosFetch Payload</span>
          <span
            class="jm-kpi-icon jm-kpi-icon--amber"
            aria-hidden="true"
          >
            <font-awesome-icon :icon="['fas', 'network-wired']" />
          </span>
        </div>
        <div class="jm-kpi-value jm-mono">
          {{ leiosFetchGoodTotal > 0 ? formatBytes(leiosFetchGoodTotal) : '—' }}
        </div>
        <div class="jm-kpi-foot">
          <div class="d-flex align-items-center gap-2 flex-wrap">
            <span
              v-if="leiosFetchIssueTotal > 0"
              class="jm-pill jm-pill-amber"
            >
              <span class="jm-mono">{{ formatBytes(leiosFetchIssueTotal) }}</span> invalid/evicted
            </span>
            <span
              v-else-if="leiosFetchGoodTotal > 0"
              class="jm-text-emerald"
            >
              Clean fetch stream
            </span>
            <span v-else>Awaiting LeiosFetch metrics</span>
          </div>
        </div>
      </div>
    </section>

    <!-- Telemetry Charts Grid -->
    <div class="jm-charts-grid">
      <NodeChart
        title="Block Height"
        unit="Blocks"
        :series="blockHeightSeries"
        :colors="nodeColorMap"
        curve="stepline"
      />
      <StackedBarChart
        title="KES Days Remaining"
        :series="remainingKESSeries"
        :categories="remainingKESSeriesCategoryLabels"
      />
      <NodeChart
        title="Outgoing Peers"
        unit="Peers"
        :series="peersSeries"
        :colors="nodeColorMap"
        :min="0"
      />
      <NodeChart
        title="Incoming Peers"
        unit="Peers"
        :series="incomingPeersSeries"
        :colors="nodeColorMap"
        :min="0"
      />
      <div class="jm-chart-span-full">
        <NodeChart
          title="Transactions Processed"
          unit="Transactions"
          :series="txsProcessedSeries"
          :colors="nodeColorMap"
        />
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted } from 'vue'
import { storeToRefs } from 'pinia'
import { useJorManagerStore } from '@/stores/jormanager'
import NodeChart from '@/components/NodeChart.vue'
import StackedBarChart from '@/components/StackedBarChart.vue'

const store = useJorManagerStore()
const {
  nodes,
  peersSeries,
  incomingPeersSeries,
  blockHeightSeries,
  remainingKESSeries,
  remainingKESSeriesCategories,
  remainingKESSeriesCategoryLabels,
  nodeColorMap,
  nodeRemainingKESPeriods,
  txsProcessedSeries,
  epoch,
  slot,
  epochLength,
  epochStale,
  leiosActivity,
  leiosActivityLoading,
  leiosNodeMetrics,
  leiosLiveTelemetryByNode
} = storeToRefs(store)

onMounted(() => {
  if (!leiosActivity.value && !leiosActivityLoading.value) {
    store.requestLeiosActivity()
  }
})

const ringCircumference = 2 * Math.PI * 76

const hasEpochData = computed(() => epoch.value > 0 && epochLength.value > 0)

const epochProgressPercent = computed(() => {
  if (!hasEpochData.value) return 0
  const ratio = Math.max(0, Math.min(1, slot.value / epochLength.value))
  return ratio * 100
})

const ringDashOffset = computed(() => {
  return ringCircumference * (1 - epochProgressPercent.value / 100)
})

const epochRemainingClass = computed(() => {
  if (!hasEpochData.value) return ''
  const epochTimeRemainingSecs = epochLength.value - slot.value
  const ratio = epochTimeRemainingSecs / epochLength.value
  if (ratio <= 0.15) return 'jm-text-amber'
  return 'jm-text-cyan'
})

const ringStartColor = computed(() => {
  if (!hasEpochData.value) return 'var(--jm-cyan)'
  const ratio = (epochLength.value - slot.value) / epochLength.value
  return ratio <= 0.15 ? 'var(--jm-amber)' : 'var(--jm-cyan)'
})

const ringEndColor = computed(() => {
  if (!hasEpochData.value) return 'var(--jm-indigo)'
  const ratio = (epochLength.value - slot.value) / epochLength.value
  return ratio <= 0.15 ? 'var(--jm-amber-text)' : 'var(--jm-indigo)'
})

const epochTimeRemaining = computed(() => {
  const time = Math.max(0, epochLength.value - slot.value)
  const days = Math.floor(time / 60 / 60 / 24)
  const hours = Math.floor(time / 60 / 60) % 24
  const minutes = Math.floor(time / 60) % 60
  const seconds = Math.floor(time % 60)
  return `${days}d ${hours}h ${minutes}m ${seconds}s`
})

const activeNodeCount = computed(() =>
  nodes.value.filter(n => !n.isDeleted).length
)

const coreNodeCount = computed(() =>
  nodes.value.filter(n => n.type !== 'relay' && !n.isDeleted).length
)

const relayNodeCount = computed(() =>
  nodes.value.filter(n => n.type === 'relay' && !n.isDeleted).length
)

const staleNodeNames = computed(() => {
  const latestByNode = new Map<string, { ts: number; hasNull: boolean }>()
  for (const seriesGroup of [blockHeightSeries.value, peersSeries.value, incomingPeersSeries.value]) {
    for (const s of seriesGroup) {
      const last = s.data[s.data.length - 1]
      if (!last) continue
      const [ts, val] = last
      const prev = latestByNode.get(s.name)
      if (!prev || ts > prev.ts) {
        latestByNode.set(s.name, { ts, hasNull: val === null })
      } else if (ts === prev.ts && val === null) {
        prev.hasNull = true
      }
    }
  }
  const stale = new Set<string>()
  for (const [name, info] of latestByNode.entries()) {
    if (info.hasNull) stale.add(name)
  }
  return stale
})

const staleNodeCount = computed(() => staleNodeNames.value.size)

const isEpochStale = computed(() => {
  if (epochStale.value) return true
  const defaultNode = nodes.value.find(n => !n.isDeleted && n.isDefault)
  if (defaultNode) {
    const defaultSeries = blockHeightSeries.value.find(s => s.name === defaultNode.name)
    const last = defaultSeries?.data[defaultSeries.data.length - 1]
    if (last && last[1] === null) return true
  } else if (blockHeightSeries.value.length > 0) {
    const allNull = blockHeightSeries.value.every(s => {
      const last = s.data[s.data.length - 1]
      return Boolean(last && last[1] === null)
    })
    if (allNull) return true
  }
  return false
})

const latestBlockHeights = computed(() =>
  blockHeightSeries.value
    .filter(s => !staleNodeNames.value.has(s.name))
    .map(s => s.data[s.data.length - 1]?.[1])
    .filter((v): v is number => typeof v === 'number' && Number.isFinite(v))
)

const highestTip = computed(() =>
  latestBlockHeights.value.length ? Math.max(...latestBlockHeights.value) : 0
)

const tipDelta = computed(() => {
  if (latestBlockHeights.value.length === 0) return null
  return highestTip.value - Math.min(...latestBlockHeights.value)
})

const minKesDays = computed(() => {
  const count = remainingKESSeriesCategoryLabels.value.length
  if (count === 0) return null
  const lows = remainingKESSeries.value[0]?.data ?? []
  const oks = remainingKESSeries.value[1]?.data ?? []
  const goods = remainingKESSeries.value[2]?.data ?? []
  const totals: number[] = []
  for (let i = 0; i < count; i++) {
    const sum = (lows[i] ?? 0) + (oks[i] ?? 0) + (goods[i] ?? 0)
    if (sum >= 0) totals.push(sum)
  }
  return totals.length ? Math.min(...totals) : null
})

const kesStatus = computed(() => {
  if (minKesDays.value === null) {
    return { cls: '', label: 'Awaiting telemetry', isException: false }
  }
  if (minKesDays.value <= 0) {
    return { cls: 'jm-pill-rose', label: 'KES Expired', isException: true }
  }
  if (minKesDays.value <= 5) {
    return { cls: 'jm-pill-rose', label: 'KES Expiring', isException: true }
  }
  if (minKesDays.value <= 20) {
    return { cls: 'jm-pill-amber', label: 'KES Expiring Soon', isException: true }
  }
  return { cls: '', label: 'All keys healthy', isException: false }
})

function liveKesDaysForNodeName(nodeName: string): number | undefined {
  if (nodeRemainingKESPeriods.value[nodeName] !== undefined) {
    return nodeRemainingKESPeriods.value[nodeName] * 1.5
  }
  const idx = remainingKESSeriesCategories.value.indexOf(nodeName)
  if (idx >= 0) {
    const low = remainingKESSeries.value[0]?.data[idx] ?? 0
    const ok = remainingKESSeries.value[1]?.data[idx] ?? 0
    const good = remainingKESSeries.value[2]?.data[idx] ?? 0
    return low + ok + good
  }
  return undefined
}

const pendingRestartCount = computed(() => {
  const nowSec = Math.floor(Date.now() / 1000)
  return nodes.value.filter(n => {
    if (n.isDeleted) return false
    const parentNode = n.type === 'pool' && n.parentId != null
      ? nodes.value.find(p => p.id === n.parentId)
      : undefined
    if (n.configPendingRestart === true || parentNode?.configPendingRestart === true) return true
    if (n.type === 'relay') return false
    if (n.kesPendingRestart === true || n.leiosPendingRestart === true) return true
    if (typeof n.kesExpireTimeSec === 'number' && n.kesExpireTimeSec > 0) {
      const parentName = parentNode?.name
      const liveDays = liveKesDaysForNodeName(n.name) ?? (parentName ? liveKesDaysForNodeName(parentName) : undefined)
      if (liveDays !== undefined) {
        const dbDays = (n.kesExpireTimeSec - nowSec) / 86400
        if (dbDays - liveDays > 2.25) return true
      }
    }
    return false
  }).length
})

const leiosIncompleteCount = computed(() =>
  nodes.value.filter(n =>
    !n.isDeleted &&
    n.type !== 'relay' &&
    (n.leiosKeyStatus === 'missing' || n.leiosKeyStatus === 'prepared' || n.leiosKeyStatus === 'unregistered')
  ).length
)

const hasPeerTelemetry = computed(() =>
  [...peersSeries.value, ...incomingPeersSeries.value].some(s => {
    if (staleNodeNames.value.has(s.name)) return false
    const val = s.data[s.data.length - 1]?.[1]
    return typeof val === 'number' && Number.isFinite(val)
  })
)

const totalOutgoingPeers = computed(() =>
  peersSeries.value.reduce((acc, s) => {
    if (staleNodeNames.value.has(s.name)) return acc
    const val = s.data[s.data.length - 1]?.[1]
    return acc + (typeof val === 'number' && Number.isFinite(val) ? val : 0)
  }, 0)
)

const totalIncomingPeers = computed(() =>
  incomingPeersSeries.value.reduce((acc, s) => {
    if (staleNodeNames.value.has(s.name)) return acc
    const val = s.data[s.data.length - 1]?.[1]
    return acc + (typeof val === 'number' && Number.isFinite(val) ? val : 0)
  }, 0)
)

const totalPeers = computed(() => totalOutgoingPeers.value + totalIncomingPeers.value)

const leiosMetricEntries = computed(() => Object.values(leiosNodeMetrics.value))
const leiosLiveEntries = computed(() => Object.values(leiosLiveTelemetryByNode.value))
const leiosSummaryEpoch = computed(() => leiosActivity.value?.summary?.epoch ?? null)
const leiosNetworkSummary = computed(() => leiosActivity.value?.summary?.network ?? null)
const leiosMyPoolsSummary = computed(() => leiosActivity.value?.summary?.myPools ?? null)
const leiosMyVotesSummary = computed(() => leiosActivity.value?.summary?.myVotes ?? null)
const leiosMyVotesDenominatorText = computed(() => {
  const votes = leiosMyVotesSummary.value
  if (!votes) return ''
  const announced = leiosNetworkSummary.value?.announcedEbs ?? 0
  if (announced >= votes.distinctEbsVoted && announced > 0) {
    return `${votes.distinctEbsVoted}/${announced} EBs`
  }
  return `${votes.distinctEbsVoted} EB${votes.distinctEbsVoted === 1 ? '' : 's'}`
})

const isKnownNonDijkstraEra = computed(() => {
  const era = leiosActivity.value?.era?.trim().toLowerCase()
  return Boolean(era) && era !== 'dijkstra'
})

const hasLeiosTelemetry = computed(() => {
  if (isKnownNonDijkstraEra.value) return false
  return (
    leiosMetricEntries.value.length > 0 ||
    leiosLiveEntries.value.length > 0 ||
    leiosActivity.value?.era?.toLowerCase() === 'dijkstra' ||
    (leiosActivity.value?.recent?.length ?? 0) > 0
  )
})

const leiosDbReportingCount = computed(() =>
  leiosMetricEntries.value.filter(m =>
    m.dbVolatileEbs != null || m.dbImmutableEbs != null || m.dbWalBytes != null
  ).length
)

const leiosDbImmutableMax = computed(() =>
  leiosMetricEntries.value.reduce((max, m) => Math.max(max, m.dbImmutableEbs ?? 0), 0)
)

const leiosDbVolatileMax = computed(() =>
  leiosMetricEntries.value.reduce((max, m) => Math.max(max, m.dbVolatileEbs ?? 0), 0)
)

const leiosDbWalMax = computed(() =>
  leiosMetricEntries.value.reduce((max, m) => Math.max(max, m.dbWalBytes ?? 0), 0)
)

const leiosDbErrorTotal = computed(() =>
  leiosMetricEntries.value.reduce((sum, m) => sum + (m.dbWritesAbandoned ?? 0), 0)
)

const leiosCertRate = computed(() => {
  const s = leiosNetworkSummary.value
  if (!s || s.announcedEbs <= 0) return 0
  return (s.certifiedEbs / s.announcedEbs) * 100
})

interface LeiosParticipationSample {
  votesCast: number
  votesSkipped: number
  ebsForged: number
  warnings: number
}

const mergedLeiosParticipation = computed<LeiosParticipationSample[]>(() => {
  const samples: LeiosParticipationSample[] = []
  const coveredNodeNames = new Set<string>()
  const coveredNodeIds = new Set<number>()

  for (const [idStr, live] of Object.entries(leiosLiveTelemetryByNode.value)) {
    const nodeId = Number(idStr)
    coveredNodeIds.add(nodeId)
    const matchedName = live.nodeName ?? nodes.value.find(n => n.id === nodeId)?.name
    if (matchedName) coveredNodeNames.add(matchedName)
    samples.push({
      votesCast: live.votesCast ?? 0,
      votesSkipped: live.votesSkipped ?? 0,
      ebsForged: live.ebsForged ?? 0,
      warnings: (live.aggregationFailures ?? 0) + (live.quorumMissed ?? 0) + (live.dbWarnings ?? 0)
    })
  }

  for (const [nodeName, metrics] of Object.entries(leiosNodeMetrics.value)) {
    if (coveredNodeNames.has(nodeName)) continue
    const matchedNode = nodes.value.find(n => !n.isDeleted && n.name === nodeName)
    if (matchedNode && coveredNodeIds.has(matchedNode.id)) continue
    const hasParticipation =
      metrics.votesCast != null ||
      metrics.votesSkipped != null ||
      metrics.ebsForged != null ||
      metrics.certRbsForged != null ||
      metrics.quorumMissed != null ||
      metrics.aggregationFailures != null ||
      metrics.dbWarnings != null
    if (!hasParticipation) continue
    samples.push({
      votesCast: metrics.votesCast ?? 0,
      votesSkipped: metrics.votesSkipped ?? 0,
      ebsForged: metrics.ebsForged ?? 0,
      warnings: (metrics.aggregationFailures ?? 0) + (metrics.quorumMissed ?? 0) + (metrics.dbWarnings ?? 0)
    })
  }

  return samples
})

const totalVotesCast = computed(() =>
  mergedLeiosParticipation.value.reduce((sum, s) => sum + s.votesCast, 0)
)

const totalVotesSkipped = computed(() =>
  mergedLeiosParticipation.value.reduce((sum, s) => sum + s.votesSkipped, 0)
)

const totalEbsForged = computed(() =>
  mergedLeiosParticipation.value.reduce((sum, s) => sum + s.ebsForged, 0)
)

const totalLeiosWarnings = computed(() =>
  mergedLeiosParticipation.value.reduce((sum, s) => sum + s.warnings, 0)
)

const hasLiveVotingCounters = computed(() => mergedLeiosParticipation.value.length > 0)

const leiosFetchGoodTotal = computed(() =>
  leiosMetricEntries.value.reduce((sum, m) => sum + (m.fetchBodyGoodBytes ?? 0) + (m.fetchTxsGoodBytes ?? 0), 0)
)

const leiosFetchIssueTotal = computed(() =>
  leiosMetricEntries.value.reduce(
    (sum, m) =>
      sum +
      (m.fetchBodyInvalidBytes ?? 0) +
      (m.fetchBodyEvictedBytes ?? 0) +
      (m.fetchTxsInvalidBytes ?? 0) +
      (m.fetchTxsEvictedBytes ?? 0),
    0
  )
)

function formatBytes(bytes: number): string {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`
}
</script>

<style scoped>
.jm-dash-hero {
  display: grid;
  grid-template-columns: 320px minmax(0, 1fr);
  gap: 1rem;
  margin-block-end: 1.5rem;
}

.jm-epoch-hero {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 1.5rem 1.25rem;
  text-align: center;
  background:
    radial-gradient(circle at 50% 0%, rgba(56, 189, 248, 0.12), transparent 65%),
    var(--jm-bg-surface);
}

.jm-epoch-eyebrow {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 0.5rem;
  flex-wrap: wrap;
  font-size: 0.74rem;
  font-weight: 600;
  text-transform: uppercase;
  letter-spacing: 0.08em;
  color: var(--jm-text-secondary);
}

.jm-epoch-ring-wrap {
  position: relative;
  width: 172px;
  height: 172px;
  display: grid;
  place-items: center;
  margin: 0.5rem 0 0.75rem;
}

.jm-epoch-ring-svg {
  width: 172px;
  height: 172px;
  transform: rotate(-90deg);
}

.jm-epoch-ring-center {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
}

.jm-epoch-label {
  font-size: 0.7rem;
  text-transform: uppercase;
  letter-spacing: 0.1em;
  color: var(--jm-text-secondary);
  font-weight: 600;
}

.jm-epoch-number {
  font-size: 1.95rem;
  font-weight: 700;
  line-height: 1.1;
  color: var(--jm-text-primary);
}

.jm-epoch-pct {
  font-size: 0.76rem;
  color: var(--jm-cyan);
  margin-top: 0.2rem;
  font-weight: 600;
}

.jm-epoch-countdown {
  font-size: 1.2rem;
  font-weight: 700;
  letter-spacing: -0.01em;
}

.jm-epoch-slot {
  margin-top: 0.35rem;
  font-size: 0.78rem;
  color: var(--jm-text-secondary);
}

.jm-kpi-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 1rem;
}

.jm-kpi-icon--cyan {
  background: var(--jm-cyan-soft);
  color: var(--jm-cyan);
}

.jm-kpi-icon--indigo {
  background: var(--jm-indigo-soft);
  color: var(--jm-indigo);
}

.jm-kpi-icon--emerald {
  background: var(--jm-emerald-soft);
  color: var(--jm-emerald);
}

.jm-kpi-icon--amber {
  background: var(--jm-amber-soft);
  color: var(--jm-amber);
}

.jm-kpi-unit {
  font-size: 0.88rem;
  font-weight: 500;
  color: var(--jm-text-secondary);
}

.jm-kpi-breakdown {
  display: flex;
  align-items: center;
  gap: 0.75rem;
  flex-wrap: wrap;
}

.jm-text-secondary {
  color: var(--jm-text-secondary);
}

.jm-charts-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 1rem;
}

.jm-leios-strip {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 1rem;
  margin-block-end: 1.5rem;
}

.jm-chart-span-full {
  grid-column: 1 / -1;
}

@media (max-width: 1200px) {
  .jm-leios-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 1080px) {
  .jm-dash-hero,
  .jm-charts-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 640px) {
  .jm-kpi-grid,
  .jm-leios-strip {
    grid-template-columns: 1fr;
  }
}
</style>
