import { afterEach, describe, it, expect } from 'vitest'
import { defineComponent, h } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises, mount } from '@vue/test-utils'
import Dashboard from '@/views/Dashboard.vue'
import NodeChart from '@/components/NodeChart.vue'
import StackedBarChart from '@/components/StackedBarChart.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import type { Node, NodeStatEvent } from '@/types'

function makeStatEvent(overrides: Partial<NodeStatEvent> & Pick<NodeStatEvent, 'nodeName' | 'timestamp'>): NodeStatEvent {
  return {
    blockHeight: null,
    peers: null,
    incomingPeers: null,
    remainingKESPeriods: null,
    epoch: null,
    slotInEpoch: null,
    epochLength: 432000,
    txsProcessed: null,
    color: '#38bdf8',
    ...overrides
  }
}

const wrappers: { unmount: () => void }[] = []
afterEach(() => {
  wrappers.splice(0).forEach(w => w.unmount())
})

// Test the Dashboard methods directly without full component mount
// since we want to avoid mocking the entire Pinia store
describe('Dashboard component methods', () => {
  describe('epochTimeRemaining logic', () => {
    // Test the calculation logic directly
    const calculateEpochTimeRemaining = (epochLength: number, slot: number): string => {
      const time = epochLength - slot
      const days = Math.floor(time / 60 / 60 / 24)
      const hours = Math.floor(time / 60 / 60) % 24
      const minutes = Math.floor(time / 60) % 60
      const seconds = Math.floor(time % 60)
      return days + 'd ' + hours + 'h ' + minutes + 'm ' + seconds + 's '
    }

    it('calculates 5 days correctly', () => {
      const epochLength = 432000 // 5 days in seconds
      const slot = 0
      expect(calculateEpochTimeRemaining(epochLength, slot)).toBe('5d 0h 0m 0s ')
    })

    it('calculates partial time correctly', () => {
      const epochLength = 432000
      const slot = 100000 // about 1.15 days elapsed
      const result = calculateEpochTimeRemaining(epochLength, slot)
      expect(result).toBe('3d 20h 13m 20s ')
    })

    it('handles zero seconds remaining', () => {
      expect(calculateEpochTimeRemaining(432000, 432000)).toBe('0d 0h 0m 0s ')
    })

    it('handles exactly 1 day remaining', () => {
      const oneDayInSeconds = 86400
      expect(calculateEpochTimeRemaining(oneDayInSeconds, 0)).toBe('1d 0h 0m 0s ')
    })

    it('handles complex time calculations', () => {
      // 2 days, 3 hours, 15 minutes, 30 seconds
      const time = 2 * 86400 + 3 * 3600 + 15 * 60 + 30
      expect(calculateEpochTimeRemaining(time, 0)).toBe('2d 3h 15m 30s ')
    })
  })

  describe('epochRemainingClass logic', () => {
    // Test the calculation logic directly
    const calculateEpochRemainingClass = (epochLength: number, slot: number): string => {
      const epochTimeRemainingSecs = epochLength - slot
      if ((epochTimeRemainingSecs * 1.0) / epochLength > 0.4) {
        return 'text-success'
      }
      if ((epochTimeRemainingSecs * 1.0) / epochLength > 0.2) {
        return 'text-warning'
      }
      return 'text-danger'
    }

    it('returns text-success when more than 40% remaining', () => {
      const epochLength = 100
      const slot = 50 // 50% remaining
      expect(calculateEpochRemainingClass(epochLength, slot)).toBe('text-success')
    })

    it('returns text-warning when between 20% and 40% remaining', () => {
      const epochLength = 100
      const slot = 70 // 30% remaining
      expect(calculateEpochRemainingClass(epochLength, slot)).toBe('text-warning')
    })

    it('returns text-danger when 20% or less remaining', () => {
      const epochLength = 100
      const slot = 85 // 15% remaining
      expect(calculateEpochRemainingClass(epochLength, slot)).toBe('text-danger')
    })

    it('returns text-danger at epoch boundary (exactly 20%)', () => {
      const epochLength = 100
      const slot = 80 // exactly 20% remaining
      expect(calculateEpochRemainingClass(epochLength, slot)).toBe('text-danger')
    })

    it('returns text-success at exactly 41% remaining', () => {
      const epochLength = 100
      const slot = 59 // 41% remaining
      expect(calculateEpochRemainingClass(epochLength, slot)).toBe('text-success')
    })

    it('returns text-warning at exactly 21% remaining', () => {
      const epochLength = 100
      const slot = 79 // 21% remaining
      expect(calculateEpochRemainingClass(epochLength, slot)).toBe('text-warning')
    })

    it('returns text-danger when epoch is complete', () => {
      expect(calculateEpochRemainingClass(100, 100)).toBe('text-danger')
    })
  })
})

describe('Dashboard.vue rendering', () => {
  function mountDashboard(nodes: Node[] = []) {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.connected = true
    store.epoch = 512
    store.slot = 108000
    store.epochLength = 432000
    store.nodes = nodes

    const wrapper = mount(Dashboard, {
      global: {
        stubs: {
          'font-awesome-icon': true,
          NodeChart: true,
          StackedBarChart: true
        }
      }
    })
    wrappers.push(wrapper)
    return { wrapper, store }
  }

  it('renders page header without redundant epoch/node action-group pills', () => {
    const { wrapper } = mountDashboard([
      { id: 1, name: 'bp-1', color: '#38bdf8', type: 'pool' },
      { id: 2, name: 'relay-1', color: '#10b981', type: 'relay' }
    ])

    const pageHeader = wrapper.find('.jm-page-header')
    expect(pageHeader.exists()).toBe(true)
    expect(pageHeader.find('.jm-page-title').text()).toBe('Mission Control')
    expect(pageHeader.find('.jm-action-group').exists()).toBe(false)
    expect(pageHeader.findAll('.jm-pill')).toHaveLength(0)

    const epochHero = wrapper.find('.jm-epoch-hero')
    expect(epochHero.find('.jm-epoch-number').text()).toBe('512')
    expect(epochHero.find('.jm-epoch-pct').text()).toBe('25.0%')
  })

  it('renders Active Fleet KPI card with canonical Block Producer and Relay labels and zero rose/normal pills', () => {
    const { wrapper } = mountDashboard([
      { id: 1, name: 'bp-1', color: '#38bdf8', type: 'pool' },
      { id: 2, name: 'relay-1', color: '#10b981', type: 'relay' }
    ])

    const fleetCard = wrapper.findAll('.jm-kpi-card')[0]
    expect(fleetCard.text()).toContain('Active Fleet')
    expect(fleetCard.text()).toContain('2')
    expect(fleetCard.text()).toContain('1 Block Producer')
    expect(fleetCard.text()).toContain('1 Relay')
    expect(fleetCard.findAll('.jm-pill-rose')).toHaveLength(0)
    expect(fleetCard.findAll('.jm-dot')).toHaveLength(0)
  })

  it('excludes stale nodes from Chain Tip Height sync and Network Peers totals and displays Stale epoch badge', async () => {
    const { wrapper, store } = mountDashboard([
      { id: 1, name: 'alpha-core', color: '#38bdf8', type: 'core', isDefault: true },
      { id: 2, name: 'relay-1', color: '#10b981', type: 'relay' }
    ])

    // Initial live samples for both nodes (alpha-core had higher tip & peers before disconnecting)
    store.saveNodeStats([
      makeStatEvent({
        timestamp: 1000,
        nodeName: 'alpha-core',
        color: '#38bdf8',
        isDefault: true,
        epoch: 512,
        slotInEpoch: 108000,
        epochLength: 432000,
        blockHeight: 11250,
        peers: 10,
        incomingPeers: 5,
        remainingKESPeriods: 40,
        txsProcessed: 12
      }),
      makeStatEvent({
        timestamp: 1000,
        nodeName: 'relay-1',
        color: '#10b981',
        blockHeight: 11199,
        peers: 4,
        incomingPeers: 2,
        txsProcessed: 25
      })
    ])

    // Next tick: alpha-core disconnects while relay-1 advances cleanly
    store.saveNodeStats([
      makeStatEvent({
        timestamp: 2000,
        nodeName: 'alpha-core',
        color: '#38bdf8',
        isDefault: true
      }),
      makeStatEvent({
        timestamp: 2000,
        nodeName: 'relay-1',
        color: '#10b981',
        blockHeight: 11200,
        peers: 4,
        incomingPeers: 2,
        txsProcessed: 30
      })
    ])

    await wrapper.vm.$nextTick()

    const epochHero = wrapper.find('.jm-epoch-hero')
    expect(epochHero.text()).toContain('Stale')

    const kpiCards = wrapper.findAll('.jm-kpi-card')
    const tipCard = kpiCards[1]
    expect(tipCard.text()).toContain('Chain Tip Height')
    expect(tipCard.text()).toContain('11,200')
    expect(tipCard.text()).toContain('Nodes in sync')
    expect(tipCard.text()).toContain('1 Offline')
    expect(tipCard.text()).toContain('1 of 2 reporting')

    const peersCard = kpiCards[3]
    expect(peersCard.text()).toContain('Network Peers')
    expect(peersCard.find('.jm-kpi-value').text()).toContain('6')
    expect(peersCard.text()).toContain('↑ 4 Outgoing')
    expect(peersCard.text()).toContain('↓ 2 Incoming')
  })

  it('retains zero-day expired KES in minKesDays and renders Pending Restart badge', async () => {
    const nowSec = Math.floor(Date.now() / 1000)
    const { wrapper, store } = mountDashboard([
      {
        id: 1,
        name: 'alpha-core',
        color: '#38bdf8',
        type: 'core',
        kesExpireTimeSec: nowSec + 93 * 86400,
        kesPendingRestart: true
      },
      {
        id: 2,
        name: 'omega-core',
        color: '#f43f5e',
        type: 'core',
        kesExpireTimeSec: nowSec - 86400
      }
    ])

    store.saveNodeStats([
      makeStatEvent({
        timestamp: 1000,
        nodeName: 'alpha-core',
        color: '#38bdf8',
        remainingKESPeriods: 4
      }),
      makeStatEvent({
        timestamp: 1000,
        nodeName: 'omega-core',
        color: '#f43f5e',
        remainingKESPeriods: 0
      })
    ])

    await wrapper.vm.$nextTick()

    const kesCard = wrapper.findAll('.jm-kpi-card')[2]
    expect(kesCard.text()).toContain('KES Key Readiness')
    expect(kesCard.text()).toContain('0.0 days min')
    expect(kesCard.text()).toContain('KES Expired')
    expect(kesCard.text()).toContain('1 Pending Restart')
  })

  it('does not repeat Paused pills across Dashboard cards when disconnected (ConnectionStatusBanner owns connection state)', async () => {
    const { wrapper, store } = mountDashboard([
      { id: 1, name: 'bp-1', color: '#38bdf8', type: 'pool' },
      { id: 2, name: 'relay-1', color: '#10b981', type: 'relay' }
    ])
    store.saveNodeStats([
      {
        nodeName: 'bp-1',
        timestamp: 1000,
        blockHeight: 11482910,
        peers: 18,
        incomingPeers: 24,
        remainingKESPeriods: 32,
        epoch: 512,
        slotInEpoch: 108000,
        epochLength: 432000,
        txsProcessed: 12,
        color: '#38bdf8',
        isDefault: true
      }
    ])

    store.connected = false
    await wrapper.vm.$nextTick()

    expect(wrapper.find('.jm-page-header').findAll('.jm-pill')).toHaveLength(0)
    expect(wrapper.find('.jm-page-header').find('.jm-action-group').exists()).toBe(false)
    expect(wrapper.findAll('.jm-paused-badge')).toHaveLength(0)

    // Normal/healthy states never render emerald pills (exception-only badges)
    const tipFoot = wrapper.findAll('.jm-kpi-card')[1].find('.jm-kpi-foot')
    expect(tipFoot.findAll('.jm-pill-emerald')).toHaveLength(0)

    store.connected = true
    await wrapper.vm.$nextTick()
    expect(wrapper.findAll('.jm-paused-badge')).toHaveLength(0)
    expect(tipFoot.findAll('.jm-pill-emerald')).toHaveLength(0)
    expect(tipFoot.text()).toContain('Nodes in sync')
  })
})

const ApexChartStub = defineComponent({
  name: 'ApexChartStub',
  props: {
    type: { type: String, default: '' },
    height: { type: [String, Number], default: '' },
    options: { type: Object, default: () => ({}) },
    series: { type: Array, default: () => [] }
  },
  setup(props) {
    return () => h('div', { class: 'apexchart-stub' }, JSON.stringify({ colors: props.options.colors, series: props.series }))
  }
})

describe('NodeChart.vue', () => {
  it('renders a Stale pill when latest sample is null and resolves colors by node name', () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.nodeColorMap = {
      'alpha-core': '#38bdf8',
      'relay-1': '#10b981'
    }

    const wrapper = mount(NodeChart, {
      props: {
        title: 'Transactions Processed',
        series: [
          { name: 'relay-1', data: [[1000, 42]] },
          { name: 'alpha-core', data: [[1000, 12], [2000, null]] }
        ],
        colors: store.nodeColorMap
      },
      global: {
        stubs: {
          apexchart: ApexChartStub,
          'font-awesome-icon': true
        }
      }
    })
    wrappers.push(wrapper)

    const entries = wrapper.findAll('.jm-legend-entry')
    expect(entries).toHaveLength(2)
    expect(entries[0].text()).toContain('relay-1')
    expect(entries[0].text()).toContain('42')
    expect(entries[0].classes()).not.toContain('jm-pill-rose')
    expect(entries[0].find('.jm-dot').attributes('style')).toContain('rgb(16, 185, 129)')

    expect(entries[1].text()).toContain('alpha-core')
    expect(entries[1].text()).toContain('Stale')
    expect(entries[1].classes()).toContain('jm-pill-rose')
    expect(entries[1].find('.jm-dot').attributes('style')).toContain('rgb(56, 189, 248)')

    const apexStub = wrapper.findComponent(ApexChartStub)
    expect(apexStub.props('options').colors).toEqual(['#10b981', '#38bdf8'])
  })
})

describe('StackedBarChart.vue', () => {
  it('renders a visible stub bar and Expired tooltip for zero-day KES entries', () => {
    const wrapper = mount(StackedBarChart, {
      props: {
        title: 'KES Days Remaining',
        categories: ['alpha-core', 'omega-core'],
        series: [
          { name: 'Low', data: [5, 0] },
          { name: 'Ok', data: [15, 0] },
          { name: 'Good', data: [37, 0] }
        ]
      },
      global: {
        stubs: {
          apexchart: ApexChartStub,
          'font-awesome-icon': true
        }
      }
    })
    wrappers.push(wrapper)

    expect(wrapper.find('.jm-chart-empty').exists()).toBe(false)
    expect(wrapper.text()).toContain('1 Expired')

    const apexStub = wrapper.findComponent(ApexChartStub)
    expect(apexStub.props('series')).toEqual([
      { name: 'Low', data: [5, 1.5] },
      { name: 'Ok', data: [15, 0] },
      { name: 'Good', data: [37, 0] }
    ])

    const formatter = apexStub.props('options').tooltip.y.formatter as (
      val: number,
      opts?: { dataPointIndex?: number; seriesIndex?: number }
    ) => string
    expect(formatter(1.5, { dataPointIndex: 1, seriesIndex: 0 })).toBe('Expired (0.0 days)')
    expect(formatter(5, { dataPointIndex: 0, seriesIndex: 0 })).toBe('5.0 days')
  })

  it('surfaces Leios pending restart and incomplete Leios key pills only when actionable', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    const healthyKes = Math.floor(Date.now() / 1000) + 60 * 86400
    store.nodes = [
      { id: 1, hostId: 1, name: 'prevp', type: 'core', color: '#10b981', kesExpireTimeSec: healthyKes, leiosKeyStatus: 'active', leiosPendingRestart: false },
      { id: 2, hostId: 1, name: 'prevp1', parentId: 1, type: 'pool', color: '#38bdf8', kesExpireTimeSec: healthyKes, leiosKeyStatus: 'prepared', leiosPendingRestart: false },
      { id: 3, hostId: 1, name: 'prevp2', type: 'core', color: '#f59e0b', kesExpireTimeSec: healthyKes, leiosKeyStatus: 'pending_restart', leiosPendingRestart: true }
    ]

    const wrapper = mount(Dashboard, {
      global: {
        plugins: [pinia],
        stubs: {
          'font-awesome-icon': true,
          'router-link': { template: '<a><slot /></a>' },
          apexchart: ApexChartStub
        }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    expect(wrapper.text()).toContain('1 Pending Restart')
    expect(wrapper.get('[data-testid="dashboard-leios-incomplete-pill"]').text()).toContain('1 Leios incomplete')

    // When all keys are active and restarted, exception pills disappear
    store.nodes = [
      { id: 1, hostId: 1, name: 'prevp', type: 'core', color: '#10b981', kesExpireTimeSec: healthyKes, leiosKeyStatus: 'active', leiosPendingRestart: false }
    ]
    await flushPromises()
    expect(wrapper.find('[data-testid="dashboard-leios-incomplete-pill"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('Pending Restart')
  })

  it('hides the Leios Pipeline strip on Conway, renders 12.0.1 metrics/epoch label on Dijkstra, and merges live + metric-only producers without dropping or double-counting', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    store.nodes = [
      { id: 1, hostId: 1, name: 'bp-1', type: 'core', color: '#10b981' },
      { id: 2, hostId: 1, name: 'bp-2', type: 'core', color: '#38bdf8' }
    ]

    const wrapper = mount(Dashboard, {
      global: {
        plugins: [pinia],
        stubs: {
          'font-awesome-icon': true,
          'router-link': { template: '<a><slot /></a>' },
          apexchart: ApexChartStub
        }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    expect(wrapper.find('[data-testid="dashboard-leios-strip"]').exists()).toBe(false)

    // Producer bp-1 has BOTH live telemetry (15 votes) and nodeMetrics (12 votes -> should NOT double-count);
    // Producer bp-2 has ONLY nodeMetrics (8 votes -> should NOT be dropped!).
    store.leiosLiveTelemetryByNode = {
      1: {
        nodeId: 1,
        nodeName: 'bp-1',
        ebsForged: 1,
        certRbsForged: 1,
        votesCast: 15,
        votesSkipped: 2,
        votesSkippedByReason: { NotOnCommittee: 2 },
        quorumCertified: 10,
        quorumMissed: 1,
        aggregationFailures: 0,
        dbWarnings: 0,
        recentEvents: []
      }
    }
    store.saveNodeStats([
      makeStatEvent({
        nodeName: 'bp-1',
        timestamp: 2000,
        blockHeight: 500,
        leios: {
          dbVolatileEbs: 3,
          dbImmutableEbs: 120,
          dbWalBytes: 32768,
          dbWritesAbandoned: 1,
          dbWarnings: 1,
          fetchBodyGoodBytes: 65536,
          fetchTxsGoodBytes: 131072,
          votesCast: 12,
          votesSkipped: 1,
          ebsForged: 1,
          quorumMissed: 1
        }
      }),
      makeStatEvent({
        nodeName: 'bp-2',
        timestamp: 2000,
        blockHeight: 500,
        leios: {
          dbVolatileEbs: 2,
          dbImmutableEbs: 118,
          dbWalBytes: 16384,
          votesCast: 8,
          votesSkipped: 3,
          ebsForged: 2,
          aggregationFailures: 1
        }
      })
    ])
    store.leiosActivity = {
      networkKey: '164:2026:abc',
      era: 'dijkstra',
      availableEpochs: [12, 11],
      summary: {
        epoch: 12,
        myPools: { announcedEbs: 2, certifiedEbs: 2, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 1, endorsedTxs: 90, directTxs: 5, endorsedBytes: 40960 },
        network: { announcedEbs: 20, certifiedEbs: 19, uncertifiedEbs: 1, pendingEbs: 0, certRbs: 19, endorsedTxs: 1200, directTxs: 80, endorsedBytes: 512000 }
      },
      recent: []
    }
    await flushPromises()

    const strip = wrapper.get('[data-testid="dashboard-leios-strip"]')
    expect(strip.text()).toContain('120')
    expect(strip.get('[data-testid="dashboard-leios-cert-label"]').text()).toBe('Epoch 12 EB Certification')
    expect(strip.text()).toContain('95.0%')
    expect(strip.text()).toContain('My Pools: 2/2 EBs')
    // 15 (bp-1 live) + 8 (bp-2 metrics) = 23 votes cast; warnings = 1 (bp-1 quorumMissed) + 1 (bp-2 aggregationFailures) = 2
    expect(strip.text()).toContain('23')
    // dbWritesAbandoned=1 + dbWarnings=1 must NOT double-count (reports 1 DB error, not 2)
    expect(strip.get('[data-testid="dashboard-leios-db-errors"]').text()).toContain('1 DB errors')
    expect(strip.get('[data-testid="dashboard-leios-warnings"]').text()).toContain('2 warnings')

    // Explicit Conway era hides the Leios strip even when metrics/recent caches are non-empty
    store.leiosActivity = {
      ...store.leiosActivity,
      era: 'conway'
    }
    await flushPromises()
    expect(wrapper.find('[data-testid="dashboard-leios-strip"]').exists()).toBe(false)
  })

  it('shows My Votes on Epoch EB Certification footer when My Pools announced 0 EBs, guarding against 0 denominator', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    store.leiosActivity = {
      networkKey: '2:2022:preview',
      era: 'dijkstra',
      currentEpoch: 1530,
      availableEpochs: [1530, 1529],
      summary: {
        epoch: 1529,
        myPools: { announcedEbs: 0, certifiedEbs: 0, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 0, endorsedTxs: 0, directTxs: 0, endorsedBytes: 0 },
        network: { announcedEbs: 9, certifiedEbs: 5, uncertifiedEbs: 4, pendingEbs: 0, certRbs: 5, endorsedTxs: 1294, directTxs: 0, endorsedBytes: 1226833 },
        myVotes: { votesCast: 18, distinctEbsVoted: 9, votesSkipped: 0 }
      },
      recent: []
    }

    const wrapper = mount(Dashboard, {
      global: {
        plugins: [pinia],
        stubs: {
          'font-awesome-icon': true,
          'router-link': { template: '<a><slot /></a>' },
          apexchart: ApexChartStub
        }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    expect(wrapper.get('[data-testid="dashboard-leios-blocks-link"]').text()).toContain('My Votes: 18 cast')
    expect(wrapper.get('[data-testid="dashboard-leios-blocks-link"]').text()).toContain('9/9 EBs')

    // When network.announcedEbs === 0 (e.g. rolled-back RB), must render '(1 EB)' instead of '(1/0 EBs)'
    store.leiosActivity = {
      ...store.leiosActivity!,
      summary: {
        epoch: 1530,
        myPools: { announcedEbs: 0, certifiedEbs: 0, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 0, endorsedTxs: 0, directTxs: 0, endorsedBytes: 0 },
        network: { announcedEbs: 0, certifiedEbs: 0, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 0, endorsedTxs: 0, directTxs: 0, endorsedBytes: 0 },
        myVotes: { votesCast: 2, distinctEbsVoted: 1, votesSkipped: 0 }
      }
    }
    await flushPromises()
    const footerText = wrapper.get('[data-testid="dashboard-leios-blocks-link"]').text()
    expect(footerText).toContain('My Votes: 2 cast')
    expect(footerText).toContain('(1 EB)')
    expect(footerText).not.toContain('/0')
  })
})
