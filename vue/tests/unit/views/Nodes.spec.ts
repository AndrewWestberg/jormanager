import { afterEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises, mount, shallowMount } from '@vue/test-utils'
import Nodes from '@/views/Nodes.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { emitter } from '@/composables/useEventBus'
import type { DisplayNode, NodeStatEvent } from '@/types'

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
afterEach(() => { wrappers.splice(0).forEach(item => item.unmount()); vi.restoreAllMocks() })
type NodeState = {
  poolChangeFeeAccount: number | null
  editMetadataForm: { name: string }
  editColorForm: { nodeId: number; color: string }
  editRelaysForm: { nodeId: number; relays: { addr: string; port: number }[] }
  retirePoolForm: { retireFeesAccount: number | null; retireEpoch: string | number }
  showColorModal: boolean
  hasCoreNodes: boolean
  openColorModal: (nodeId: number, currentColor: string) => void
  handleSaveColor: () => void
  openRelaysModal: (nodeId: number) => void
  openMetadataModal: (nodeId: number) => void
  handleSaveMetadata: () => void
  openRetireModal: (nodeId: number) => void
  requestRetirement: () => void
  addPool: (parentId: number) => void
  poolParentId: number | null
  showAddNodeWizard: boolean
}

function setup() {
  setActivePinia(createPinia())
  const store = useJorManagerStore()
  store.connected = true
  // The fixture only supplies fields the view reads.
  store.nodes = [{ id: 1, name: 'pool', type: 'core', hostId: 2 }] as unknown as typeof store.nodes
  store.nodeIndexStatus = { 1: { readState: { networkKey: 'test' } } } as unknown as typeof store.nodeIndexStatus
  store.networkReadStates = { test: { networkKey: 'test', walletReady: true } } as unknown as typeof store.networkReadStates
  vi.spyOn(store, 'sendMessage').mockImplementation(() => {})
  const wrapper = shallowMount(Nodes, { global: { stubs: ['font-awesome-icon'], directives: { 'b-tooltip': {} } } })
  wrappers.push(wrapper)
  return { store, state: wrapper.vm as unknown as NodeState }
}

describe('direct pool actions', () => {
  it('saves node color directly without prompting for spending password', () => {
    const { store, state } = setup()
    const updateColor = vi.spyOn(store, 'updateNodeColor').mockImplementation(() => {})
    const prompt = vi.fn()
    emitter.on('show-spending-password-modal', prompt)
    try {
      state.openColorModal(1, '#112233')
      expect(state.showColorModal).toBe(true)
      state.editColorForm.color = '#abcdef'
      state.handleSaveColor()
      expect(updateColor).toHaveBeenCalledWith({ id: 1, color: '#abcdef' })
      expect(state.showColorModal).toBe(false)
      expect(prompt).not.toHaveBeenCalled()
    } finally {
      emitter.off('show-spending-password-modal', prompt)
    }
  })

  it('pre-populates relays modal from node relays and refreshes nodes after pool update succeeds', async () => {
    const { store, state } = setup()
    store.nodes = [{
      id: 1,
      name: 'pool',
      type: 'core',
      hostId: 2,
      relays: [{ id: 9, nodeId: 1, addr: 'relay1.pool.test', port: 3001 }, { id: 10, nodeId: 1, addr: '1.2.3.4', port: 3002 }]
    }] as unknown as typeof store.nodes
    state.openRelaysModal(1)
    expect(state.editRelaysForm.relays).toEqual([
      { addr: 'relay1.pool.test', port: 3001 },
      { addr: '1.2.3.4', port: 3002 }
    ])

    const requestNodes = vi.spyOn(store, 'requestNodes').mockImplementation(() => {})
    const prompt = vi.fn()
    emitter.on('show-spending-password-modal', prompt)
    try {
      state.openMetadataModal(1)
      store.editorMetadata = {
        nodeId: 1,
        metadata: { ticker: 'POOL', name: 'Pool', description: 'desc', homepage: 'https://pool.test' },
        extendedMetadata: { info: { location: 'here', social: { twitterHandle: 'pool' } } }
      }
      await flushPromises()
      state.poolChangeFeeAccount = 7
      state.handleSaveMetadata()
      const pending = prompt.mock.calls[0][0]
      vi.spyOn(store, 'socketRequest').mockResolvedValue({
        requestId: pending.data.requestId,
        nodeId: 1,
        action: 'update',
        state: 'submitted',
        txId: 'tx123'
      })
      emitter.emit('confirm-spending-password-with-action', {
        action: pending.action,
        originalData: pending.data,
        password: 'secret'
      })
      await flushPromises()
      expect(requestNodes).toHaveBeenCalled()
    } finally {
      emitter.off('show-spending-password-modal', prompt)
    }
  })

  it('excludes deleted and relay nodes from hasCoreNodes', () => {
    const { store, state } = setup()
    store.nodes = [
      { id: 1, name: 'relay-1', type: 'relay', hostId: 2 },
      { id: 3, name: 'deleted-pool', type: 'pool', hostId: 2, isDeleted: true }
    ] as unknown as typeof store.nodes
    expect(state.hasCoreNodes).toBe(false)

    store.nodes = [
      ...store.nodes,
      { id: 4, name: 'active-pool', type: 'pool', hostId: 2, isDeleted: false }
    ] as unknown as typeof store.nodes
    expect(state.hasCoreNodes).toBe(true)
  })
  it('submits editable metadata after one password and retains its id after failure', async () => {
    const { store, state } = setup()
    const socket = vi.spyOn(store, 'socketRequest').mockRejectedValue(new Error('connection lost'))
    const prompt = vi.fn()
    emitter.on('show-spending-password-modal', prompt)
    state.openMetadataModal(1)
    store.editorMetadata = { nodeId: 1, metadata: { ticker: 'POOL', name: 'Pool', description: 'desc', homepage: 'https://pool.test' }, extendedMetadata: { info: { location: 'here', social: { twitterHandle: 'pool' } } } }
    await flushPromises()
    state.poolChangeFeeAccount = 7
    state.handleSaveMetadata()
    const first = prompt.mock.calls[0][0]
    expect(first.data.metadata.extended.info.social.twitter).toBe('pool')
    expect(first.data.changes).toEqual({})
    emitter.emit('confirm-spending-password-with-action', { action: first.action, originalData: first.data, password: 'secret' })
    await flushPromises()
    expect(socket).toHaveBeenCalledTimes(1)
    expect(socket.mock.calls[0][0]).toBe('/jormanager/leios/registration/submit')
    expect(socket.mock.calls[0][2]).toMatchObject({ spendingPassword: 'secret' })
    state.handleSaveMetadata()
    expect(prompt.mock.calls[1][0].data.requestId).toBe(first.data.requestId)
    state.editMetadataForm.name = 'Changed'
    state.handleSaveMetadata()
    expect(prompt.mock.calls[2][0].data.requestId).not.toBe(first.data.requestId)
    emitter.off('show-spending-password-modal', prompt)
  })

  it('dispatches retirement without wallet coverage readiness', async () => {
    const { store, state } = setup()
    const socket = vi.spyOn(store, 'socketRequest').mockRejectedValue(new Error('Rejected'))
    const prompt = vi.fn()
    emitter.on('show-spending-password-modal', prompt)
    state.openRetireModal(1)
    state.retirePoolForm.retireFeesAccount = 7
    state.retirePoolForm.retireEpoch = '9007199254740993'
    state.requestRetirement()
    const request = prompt.mock.calls[0][0]
    expect(request.data.retireEpoch).toBe('9007199254740993')
    store.networkInvalidations.test = 1
    emitter.emit('confirm-spending-password-with-action', { action: request.action, originalData: request.data, password: 'secret' })
    await flushPromises()
    expect(socket).toHaveBeenCalledWith('/jormanager/pool/retirement/submit', 'pool_retirement_submit', expect.objectContaining({ nodeId: 1, spendingPassword: 'secret' }))
    emitter.off('show-spending-password-modal', prompt)
  })

  it('opens the add node wizard for a child pool without draft setup context', () => {
    const { state } = setup()
    state.addPool(1)
    expect(state.poolParentId).toBe(1)
    expect(state.showAddNodeWizard).toBe(true)
  })
})

describe('KES Pending Restart indicator', () => {
  function mountNodesTable() {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.connected = true
    store.hosts = [{ id: 2, hostname: 'prod-1.internal' }] as unknown as typeof store.hosts
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = mount(Nodes, {
      global: {
        stubs: {
          'font-awesome-icon': true,
          LeiosKeyPanel: true,
          AddNodeWizard: true,
          GovernanceVoteModal: true
        },
        directives: {
          'b-tooltip': {}
        }
      }
    })
    wrappers.push(wrapper)
    return {
      wrapper,
      store,
      vm: wrapper.vm as unknown as {
        isKesPendingRestart: (item: DisplayNode) => boolean
        kesPillClass: (timestamp: number, item?: DisplayNode) => string
      }
    }
  }

  it('renders Pending Restart amber badge when kesPendingRestart is true on core or child pool', async () => {
    const nowSec = Math.floor(Date.now() / 1000)
    const { wrapper, store, vm } = mountNodesTable()

    store.nodes = [
      {
        id: 1,
        name: 'alpha-core',
        type: 'core',
        hostId: 2,
        color: '#38bdf8',
        kesExpireTimeSec: nowSec + 93 * 86400,
        kesPendingRestart: false
      },
      {
        id: 2,
        name: 'alpha-pool-b',
        type: 'pool',
        parentId: 1,
        hostId: 2,
        color: '#818cf8',
        kesExpireTimeSec: nowSec + 93 * 86400,
        kesPendingRestart: true
      }
    ] as unknown as typeof store.nodes

    await flushPromises()

    // Both the rotated child pool and its parent core node require restarting cardano-node
    const displayItems = store.displayNodes
    expect(vm.isKesPendingRestart(displayItems[0])).toBe(true)
    expect(vm.isKesPendingRestart(displayItems[1])).toBe(true)
    expect(vm.kesPillClass(nowSec + 93 * 86400, displayItems[0])).toBe('jm-pill-amber')

    const pendingPills = wrapper.findAll('.jm-pill-amber').filter(el => el.text() === 'Pending Restart')
    expect(pendingPills).toHaveLength(2)
  })

  it('detects Pending Restart from live KES lag against kesExpireTimeSec and clears once aligned', async () => {
    const nowSec = Math.floor(Date.now() / 1000)
    const futureExpiry = nowSec + 93 * 86400
    const { wrapper, store, vm } = mountNodesTable()

    store.nodes = [
      {
        id: 1,
        name: 'alpha-core',
        type: 'core',
        hostId: 2,
        color: '#38bdf8',
        kesExpireTimeSec: futureExpiry
      }
    ] as unknown as typeof store.nodes

    // Live node still reports old KES key (2 periods = 3 days remaining while DB expiry is 93 days out)
    store.saveNodeStats([
      makeStatEvent({
        timestamp: 1000,
        nodeName: 'alpha-core',
        color: '#38bdf8',
        remainingKESPeriods: 2
      })
    ])
    await flushPromises()

    expect(vm.isKesPendingRestart(store.displayNodes[0])).toBe(true)
    expect(vm.kesPillClass(futureExpiry, store.displayNodes[0])).toBe('jm-pill-amber')
    expect(wrapper.text()).toContain('Pending Restart')

    // After cardano-node restarts, live remainingKESPeriods aligns with the rotated 62-period key
    store.saveNodeStats([
      makeStatEvent({
        timestamp: 2000,
        nodeName: 'alpha-core',
        color: '#38bdf8',
        remainingKESPeriods: 62
      })
    ])
    await flushPromises()

    expect(vm.isKesPendingRestart(store.displayNodes[0])).toBe(false)
    expect(vm.kesPillClass(futureExpiry, store.displayNodes[0])).toBe('jm-pill-emerald')
    expect(wrapper.text()).not.toContain('Pending Restart')
  })
})
