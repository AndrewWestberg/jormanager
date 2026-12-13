import { afterEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createBootstrap, vBTooltip } from 'bootstrap-vue-next'
import { flushPromises, mount, shallowMount } from '@vue/test-utils'
import Nodes from '@/views/Nodes.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'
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
afterEach(() => { wrappers.splice(0).forEach(item => item.unmount()); document.body.innerHTML = ''; vi.restoreAllMocks() })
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
  handleSaveMetadata: () => Promise<void>
  openRetireModal: (nodeId: number) => void
  requestRetirement: () => Promise<void>
  rotateKesKey: (nodeName: string) => Promise<void>
  addPool: (parentId: number) => void
  poolParentId: number | null
  showAddNodeWizard: boolean
}

function setup() {
  setActivePinia(createPinia())
  const store = useJorManagerStore()
  const modalStore = useSpendingPasswordModalStore()
  store.connected = true
  // The fixture only supplies fields the view reads.
  store.nodes = [{ id: 1, name: 'pool', type: 'core', hostId: 2 }] as unknown as typeof store.nodes
  store.nodeIndexStatus = { 1: { readState: { networkKey: 'test' } } } as unknown as typeof store.nodeIndexStatus
  store.networkReadStates = { test: { networkKey: 'test', walletReady: true } } as unknown as typeof store.networkReadStates
  vi.spyOn(store, 'sendMessage').mockImplementation(() => {})
  const wrapper = shallowMount(Nodes, { global: { stubs: ['font-awesome-icon'], directives: { 'b-tooltip': {} } } })
  wrappers.push(wrapper)
  return { store, modalStore, state: wrapper.vm as unknown as NodeState }
}

describe('direct pool actions', () => {
  it('saves node color directly without prompting for spending password', () => {
    const { store, modalStore, state } = setup()
    const updateColor = vi.spyOn(store, 'updateNodeColor').mockImplementation(() => {})
    state.openColorModal(1, '#112233')
    expect(state.showColorModal).toBe(true)
    state.editColorForm.color = '#abcdef'
    state.handleSaveColor()
    expect(updateColor).toHaveBeenCalledWith({ id: 1, color: '#abcdef' })
    expect(state.showColorModal).toBe(false)
    expect(modalStore.isVisible).toBe(false)
  })

  it('pre-populates relays modal from node relays and refreshes nodes after pool update succeeds', async () => {
    const { store, modalStore, state } = setup()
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
    state.openMetadataModal(1)
    store.editorMetadata = {
      nodeId: 1,
      metadata: { ticker: 'POOL', name: 'Pool', description: 'desc', homepage: 'https://pool.test' },
      extendedMetadata: { info: { location: 'here', social: { twitter_handle: 'pool' } } }
    }
    await flushPromises()
    state.poolChangeFeeAccount = 7
    void state.handleSaveMetadata()
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Update Pool Metadata')
    expect(modalStore.targetLabel).toBe('pool')
    expect(modalStore.summaryValue).toContain('Ticker POOL ("Pool")')

    vi.spyOn(store, 'socketRequest').mockImplementation(async (_dest, _type, payload) => ({
      requestId: payload.requestId as string,
      nodeId: 1,
      action: 'update',
      state: 'submitted',
      txId: 'tx123'
    }) as never)
    await expect(modalStore.submitPassword('secret')).resolves.toBe(true)
    await flushPromises()
    expect(requestNodes).toHaveBeenCalled()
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
    const { store, modalStore, state } = setup()
    const socket = vi.spyOn(store, 'socketRequest').mockRejectedValue(new Error('connection lost'))
    state.openMetadataModal(1)
    store.editorMetadata = {
      nodeId: 1,
      metadata: { ticker: 'POOL', name: 'Pool', description: 'desc', homepage: 'https://pool.test' },
      extendedMetadata: {
        'telegram-admin-handle': ['admin_tg'],
        'adapools-verify': 'verify-hash',
        info: {
          url_png_icon_64x64: 'https://pool.test/icon64.png',
          url_png_logo: 'https://pool.test/logo.png',
          location: 'here',
          rss: 'https://pool.test/rss.xml',
          social: {
            twitter_handle: 'pool',
            telegram_handle: 'pool_tg',
            facebook_handle: 'pool_fb',
            youtube_handle: 'pool_yt',
            twitch_handle: 'pool_tw',
            discord_handle: 'pool_dc',
            github_handle: 'pool_gh'
          },
          company: {
            name: 'Pool LLC',
            addr: '123 Main',
            city: 'Denver',
            country: 'US',
            company_id: 'CID-1',
            vat_id: 'VAT-1'
          },
          about: { me: 'me', server: 'srv', company: 'co' }
        }
      }
    }
    await flushPromises()
    state.poolChangeFeeAccount = 7
    void state.handleSaveMetadata()
    expect(modalStore.isVisible).toBe(true)

    await expect(modalStore.submitPassword('secret')).resolves.toBe(false)
    await flushPromises()
    expect(socket).toHaveBeenCalledTimes(1)
    expect(socket.mock.calls[0][0]).toBe('/jormanager/leios/registration/submit')
    const firstPayload = socket.mock.calls[0][2] as {
      requestId: string
      changes: Record<string, unknown>
      metadata: {
        extended: {
          telegramAdminHandle: string | null
          adapoolsVerify: string | null
          info: {
            icon64: string | null
            logo: string | null
            social: {
              twitter: string
              telegram: string | null
              facebook: string | null
              youtube: string | null
              twitch: string | null
              discord: string | null
              github: string | null
            }
            company: { company_id: string; vat_id: string } | null
          }
        }
      }
      spendingPassword: string
    }
    expect(firstPayload.metadata.extended.telegramAdminHandle).toBe('admin_tg')
    expect(firstPayload.metadata.extended.adapoolsVerify).toBe('verify-hash')
    expect(firstPayload.metadata.extended.info.icon64).toBe('https://pool.test/icon64.png')
    expect(firstPayload.metadata.extended.info.logo).toBe('https://pool.test/logo.png')
    expect(firstPayload.metadata.extended.info.social).toEqual({
      twitter: 'pool',
      telegram: 'pool_tg',
      facebook: 'pool_fb',
      youtube: 'pool_yt',
      twitch: 'pool_tw',
      discord: 'pool_dc',
      github: 'pool_gh'
    })
    expect(firstPayload.metadata.extended.info.company?.company_id).toBe('CID-1')
    expect(firstPayload.metadata.extended.info.company?.vat_id).toBe('VAT-1')
    expect(firstPayload.changes).toEqual({})
    expect(firstPayload.spendingPassword).toBe('secret')
    expect(modalStore.errorKind).toBe('uncertain')

    await modalStore.submitPassword('secret')
    await flushPromises()
    expect((socket.mock.calls[1][2] as { requestId: string }).requestId).toBe(firstPayload.requestId)

    modalStore.cancel()
    state.editMetadataForm.name = 'Changed'
    void state.handleSaveMetadata()
    await modalStore.submitPassword('secret')
    await flushPromises()
    expect((socket.mock.calls[2][2] as { requestId: string }).requestId).not.toBe(firstPayload.requestId)
  })

  it('dispatches retirement without wallet coverage readiness and shows target & epoch summary', async () => {
    const { store, modalStore, state } = setup()
    const socket = vi.spyOn(store, 'socketRequest').mockRejectedValue(new Error('Rejected'))
    state.openRetireModal(1)
    state.retirePoolForm.retireFeesAccount = 7
    state.retirePoolForm.retireEpoch = '9007199254740993'
    void state.requestRetirement()
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Retire Stake Pool')
    expect(modalStore.summaryValue).toContain('9007199254740993')

    store.networkInvalidations.test = 1
    await expect(modalStore.submitPassword('secret')).resolves.toBe(false)
    await flushPromises()
    expect(socket).toHaveBeenCalledWith(
      '/jormanager/pool/retirement/submit',
      'pool_retirement_submit',
      expect.objectContaining({ nodeId: 1, retireEpoch: '9007199254740993', spendingPassword: 'secret' })
    )
  })

  it('authorizes KES rotation with target host context and inline retry', async () => {
    const { store, modalStore, state } = setup()
    store.hosts = [{ id: 2, hostname: 'bp1.stakepool.io' }] as unknown as typeof store.hosts
    const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})
    void state.rotateKesKey('pool')
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Rotate KES Keys')
    expect(modalStore.targetLabel).toBe('pool @ bp1.stakepool.io')
    expect(modalStore.summaryValue).toContain('KES keypair')

    const failedAttempt = modalStore.submitPassword('wrong-pass')
    store.handleMessage({ type: 'rotatekes', exception: { message: 'Invalid spending password!' } })
    await expect(failedAttempt).resolves.toBe(false)
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.errorKind).toBe('password')

    const retryAttempt = modalStore.submitPassword('valid-pass')
    store.handleMessage({ type: 'rotatekes', data: 'Rotated' })
    await expect(retryAttempt).resolves.toBe(true)
    expect(send).toHaveBeenLastCalledWith('/jormanager/rotatekes', { id: 1, spendingPassword: 'valid-pass' })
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

  it('renders plain tooltip text on node role pills and action buttons without leaked variant attributes', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    store.hosts = [{ id: 2, hostname: 'prod-1.internal' }] as unknown as typeof store.hosts
    store.nodes = [{
      id: 1,
      name: 'alpha-core',
      type: 'core',
      hostId: 2,
      poolId: 'pool1alphacore000000000000000000000000',
      color: '#38bdf8',
      kesExpireTimeSec: Math.floor(Date.now() / 1000) + 30 * 86400
    }] as unknown as typeof store.nodes
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = mount(Nodes, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: {
          'font-awesome-icon': true,
          LeiosKeyPanel: true,
          AddNodeWizard: true,
          GovernanceVoteModal: true
        },
        directives: { 'b-tooltip': vBTooltip }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    wrapper.find('button[aria-label="Edit Metadata"]').element.dispatchEvent(new Event('pointerenter'))
    await flushPromises()

    const tooltips = Array.from(document.querySelectorAll('[role="tooltip"]'))
    expect(tooltips.some(el => el.textContent?.trim() === 'Core Node')).toBe(true)
    expect(tooltips.some(el => el.textContent?.trim() === 'Edit Metadata')).toBe(true)
    for (const tooltip of tooltips) {
      expect(tooltip.getAttribute('variant')).toBeNull()
    }
  })

  it('normalizes -1 staking account sentinels to null when opening pool config modal', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    store.hosts = [{ id: 1, type: 'local', hostname: 'localhost', cardanoCliPath: '/bin/cardano-cli', cardanoNodePath: '/bin/cardano-node', sshUser: 'cardano', sshPort: 22, sshPemPath: '', nodeHomePath: '/nodes' }]
    store.nodes = [
      {
        id: 77,
        hostId: 1,
        name: 'legacy-pool',
        type: 'core',
        color: '#22d3ee',
        poolId: 'a'.repeat(56),
        poolPledge: 1000000000,
        poolCost: 170000000,
        poolMargin: 0.02,
        registrationFeesAccountId: -1,
        ownerStakingAccountId: -1,
        rewardsStakingAccountId: -1
      }
    ]
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = mount(Nodes, {
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: {
          'font-awesome-icon': true,
          LeiosKeyPanel: true,
          AddNodeWizard: true,
          GovernanceVoteModal: true
        },
        directives: { 'b-tooltip': vBTooltip }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    await wrapper.find('button[aria-label="Edit Pool Config"]').trigger('click')
    await flushPromises()

    const vm = wrapper.vm as unknown as {
      editPoolConfigForm: {
        registrationFeesAccount: number | null
        ownerStakingAccount: number | null
        rewardsStakingAccount: number | null
      }
    }
    expect(vm.editPoolConfigForm.registrationFeesAccount).toBeNull()
    expect(vm.editPoolConfigForm.ownerStakingAccount).toBeNull()
    expect(vm.editPoolConfigForm.rewardsStakingAccount).toBeNull()
  })
})
