import { beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createBootstrap } from 'bootstrap-vue-next'
import { flushPromises, mount, shallowMount } from '@vue/test-utils'
import { nextTick } from 'vue'
import AddNodeWizard from '@/components/AddNodeWizard.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'

const files = [
  'musashi-byron-genesis.json', 'musashi-shelley-genesis.json', 'musashi-alonzo-genesis.json',
  'musashi-conway-genesis.json', 'musashi-dijkstra-genesis.json', 'musashi-config.json',
  'musashi-topology.json', 'musashi-peer-snapshot.json', 'other-config.json'
].map((text, index) => ({ value: index + 1, text }))
type WizardState = {
  formNode: Record<string, unknown>
  fileContents: Record<string, File | null>
  validateStep1: () => boolean
  validateStep2: () => boolean
  onComplete: () => Promise<void>
}

function makeFakeFile(name: string, content: string): File {
  return new File([content], name, { type: 'application/json' })
}

describe('node file selection', () => {
  beforeEach(() => setActivePinia(createPinia()))

  it('permits a first relay with independently selected files and clearable optional files', async () => {
    const store = useJorManagerStore()
    store.files = files
    vi.spyOn(store, 'requestHosts').mockImplementation(() => {})
    vi.spyOn(store, 'requestFileOptions').mockImplementation(() => {})
    const wrapper = shallowMount(AddNodeWizard, { global: { stubs: ['font-awesome-icon'] } })
    const state = wrapper.vm as unknown as WizardState
    Object.assign(state.formNode, { host: 1, name: 'relay', type: 'relay', listen: '0.0.0.0', port: 3001, processorThreads: 2, genesisByron: 1 })
    await nextTick()
    expect(state.formNode.genesisShelley).toBe(2)
    expect(state.formNode.config).toBe(6)
    state.formNode.config = 9
    state.formNode.genesisDijkstra = null
    state.formNode.peerSnapshot = null
    expect(state.validateStep1()).toBe(true)
    wrapper.unmount()
  })

  it('requires config and topology for a standalone node', async () => {
    const store = useJorManagerStore()
    vi.spyOn(store, 'requestHosts').mockImplementation(() => {})
    vi.spyOn(store, 'requestFileOptions').mockImplementation(() => {})
    const wrapper = shallowMount(AddNodeWizard, { global: { stubs: ['font-awesome-icon'] } })
    const state = wrapper.vm as unknown as WizardState
    Object.assign(state.formNode, { host: 1, name: 'relay', type: 'relay', listen: '0.0.0.0', port: 3001, processorThreads: 2, genesisByron: 1, genesisShelley: 2, genesisAlonzo: 3, genesisConway: 4 })
    await nextTick()
    expect(state.validateStep1()).toBe(false)
    state.formNode.config = 6
    expect(state.validateStep1()).toBe(false)
    state.formNode.topology = 7
    expect(state.validateStep1()).toBe(true)
    wrapper.unmount()
  })

  it('validates Pool Keys in validateStep2 when key generation is off', () => {
    const store = useJorManagerStore()
    vi.spyOn(store, 'requestHosts').mockImplementation(() => {})
    vi.spyOn(store, 'requestFileOptions').mockImplementation(() => {})
    const wrapper = shallowMount(AddNodeWizard, { global: { stubs: ['font-awesome-icon'] } })
    const state = wrapper.vm as unknown as WizardState
    state.formNode.type = 'core'

    expect(state.validateStep2()).toBe(false)
    expect(store.toastError?.message).toContain('Pool COLD keys')
    expect(store.toastError?.message).toContain('Pool VRF keys')
    expect(store.toastError?.message).toContain('Pool KES keys')

    // Supply COLD files and enable VRF/KES generation
    state.fileContents.coldSKey = makeFakeFile('cold.skey', 'cold-skey-data')
    state.fileContents.coldVKey = makeFakeFile('cold.vkey', 'cold-vkey-data')
    expect(state.validateStep2()).toBe(false)
    state.fileContents.coldCounter = makeFakeFile('cold.counter', 'cold-counter-data')
    state.formNode.generateVRFKeys = true
    state.formNode.generateKESKeys = true
    expect(state.validateStep2()).toBe(true)

    wrapper.unmount()
  })

  it('submits once after password and retains the request id after a lost reply', async () => {
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = true
    vi.spyOn(store, 'requestHosts').mockImplementation(() => {})
    vi.spyOn(store, 'requestFileOptions').mockImplementation(() => {})
    const socket = vi.spyOn(store, 'socketRequest').mockRejectedValue(new Error('connection lost'))
    const wrapper = shallowMount(AddNodeWizard, { global: { stubs: ['font-awesome-icon'] } })
    const state = wrapper.vm as unknown as WizardState
    Object.assign(state.formNode, { host: 1, name: 'relay', type: 'relay', listen: '0.0.0.0', port: 3001, processorThreads: 2, genesisByron: 1, genesisShelley: 2, genesisAlonzo: 3, genesisConway: 4, config: 6, topology: 7 })
    void state.onComplete()
    await flushPromises()
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Create Relay')
    expect(modalStore.summaryValue).toContain('0.0.0.0:3001')

    const firstAttempt = modalStore.submitPassword('secret')
    void modalStore.submitPassword('secret')
    await firstAttempt
    await flushPromises()
    expect(socket).toHaveBeenCalledTimes(1)
    const first = socket.mock.calls[0][2]
    expect(first.spendingPassword).toBe('secret')
    expect(wrapper.emitted('hide-add-node-wizard')).toBeUndefined()

    await modalStore.submitPassword('secret')
    await flushPromises()
    expect(socket.mock.calls[1][2].requestId).toBe(first.requestId)
    wrapper.unmount()
  })

  it('preserves staged private keys and sudoPassword across failed password attempts and wipes them on success', async () => {
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = true
    vi.spyOn(store, 'requestHosts').mockImplementation(() => {})
    vi.spyOn(store, 'requestFileOptions').mockImplementation(() => {})
    const socket = vi
      .spyOn(store, 'socketRequest')
      .mockRejectedValueOnce(new Error('Authorization required'))
      .mockImplementationOnce(async (_dest, _type, payload) => ({
        requestId: payload.requestId as string,
        nodeId: 42,
        message: 'Pool created!'
      }))

    const wrapper = shallowMount(AddNodeWizard, { global: { stubs: ['font-awesome-icon'] } })
    const state = wrapper.vm as unknown as WizardState
    state.fileContents.coldSKey = makeFakeFile('cold.skey', 'secret-cold-skey')
    state.fileContents.coldVKey = makeFakeFile('cold.vkey', 'public-cold-vkey')
    state.fileContents.coldCounter = makeFakeFile('cold.counter', 'cold-counter')
    Object.assign(state.formNode, {
      host: 1, name: 'pool', type: 'core', listen: '0.0.0.0', port: 3001, processorThreads: 2,
      genesisByron: 1, genesisShelley: 2, genesisAlonzo: 3, genesisConway: 4, config: 6, topology: 7,
      generateColdKeys: false, generateVRFKeys: true, generateKESKeys: true,
      sudoPassword: 'host-sudo-password',
      registrationFeesAccount: 1, ownerStakingAccount: 2, rewardsStakingAccount: 3,
      poolPledge: 0, poolCost: 340, poolMargin: 0.05,
      metadata: {
        ticker: 'POOL', name: 'Pool', description: 'Pool', homepage: 'https://pool.test',
        extended: {
          itn: { publicKey: null, privateKey: null },
          info: {
            icon64: 'https://pool.test/icon.png', logo: 'https://pool.test/logo.png', location: null,
            social: { twitter: null, telegram: null, facebook: null, youtube: null, twitch: null, discord: null, github: null },
            company: { name: null, addr: null, city: null, country: null, company_id: null, vat_id: null },
            about: { me: null, server: null, company: null },
            rss: null
          },
          telegramAdminHandle: null
        }
      }
    })
    await nextTick()
    void state.onComplete()
    await flushPromises()
    expect(modalStore.isVisible).toBe(true)

    // First attempt with wrong spending password fails, preserving sudoPassword and staged key files
    const failed = await modalStore.submitPassword('wrong-spending-pass')
    await flushPromises()
    expect(failed).toBe(false)
    expect(state.formNode.sudoPassword).toBe('host-sudo-password')
    expect(state.fileContents.coldSKey).not.toBeNull()
    expect(wrapper.emitted('hide-add-node-wizard')).toBeUndefined()

    // Second attempt succeeds with intact coldSKey and sudoPassword, then wipes secrets and closes wizard
    const succeeded = await modalStore.submitPassword('correct-spending-pass')
    await flushPromises()
    expect(succeeded).toBe(true)
    expect(socket).toHaveBeenCalledTimes(2)
    const payload = socket.mock.calls[1][2]
    expect(payload.coldSKey).toBe('secret-cold-skey')
    expect(payload.sudoPassword).toBe('host-sudo-password')
    expect(payload.spendingPassword).toBe('correct-spending-pass')
    expect(payload).not.toHaveProperty('resumeNodeId')
    expect(payload).not.toHaveProperty('keyId')
    expect(state.formNode.sudoPassword).toBeNull()
    expect(state.fileContents.coldSKey).toBeNull()
    expect(wrapper.emitted('hide-add-node-wizard')).toHaveLength(1)
    wrapper.unmount()
  })

  it('displays persisted target host sudo readiness badges on the review step', async () => {
    const store = useJorManagerStore()
    store.hosts = [
      {
        id: 1,
        type: 'remote',
        hostname: 'relay1.pool.io',
        sshUser: 'cardano',
        sshPort: 22,
        sshPemPath: '/home/cardano/.ssh/id_ed25519',
        cardanoCliPath: '/usr/local/bin/cardano-cli',
        cardanoNodePath: '/usr/local/bin/cardano-node',
        nodeHomePath: '/opt/cardano',
        reachable: true,
        systemdActive: true,
        passwordlessSudo: true
      },
      {
        id: 2,
        type: 'local',
        hostname: 'localhost',
        sshUser: 'cardano',
        sshPort: 22,
        sshPemPath: '',
        cardanoCliPath: '/usr/local/bin/cardano-cli',
        cardanoNodePath: '/usr/local/bin/cardano-node',
        nodeHomePath: '/opt/cardano',
        reachable: true,
        systemdActive: true,
        passwordlessSudo: false
      }
    ]
    vi.spyOn(store, 'requestHosts').mockImplementation(() => {})
    vi.spyOn(store, 'requestFileOptions').mockImplementation(() => {})

    const wrapper = mount(AddNodeWizard, {
      global: {
        stubs: {
          'font-awesome-icon': true,
          StepWizard: {
            template: '<div><slot name="review" /></div>'
          }
        }
      }
    })
    const state = wrapper.vm as unknown as WizardState
    state.formNode.host = 1
    await nextTick()
    expect(wrapper.find('[data-testid="wizard-sudo-status-badge"]').text()).toBe('Passwordless sudo')

    state.formNode.host = 2
    await nextTick()
    expect(wrapper.find('[data-testid="wizard-sudo-status-badge"]').text()).toBe('Sudo password required')
    wrapper.unmount()
  })

  it('populates child pool fields from the parent node when parentId prop is provided', () => {
    const store = useJorManagerStore()
    store.nodes = [
      {
        id: 7,
        name: 'parent',
        type: 'core',
        color: '#10b981',
        hostId: 3,
        processorThreads: 4,
        listen: '127.0.0.1',
        port: 6000,
        genesisByronFileId: 1,
        genesisShelleyFileId: 2,
        genesisAlonzoFileId: 3,
        genesisConwayFileId: 4,
        genesisDijkstraFileId: 5,
        configFileId: 6,
        topologyFileId: 7,
        peerSnapshotFileId: 8,
        poolPledge: 500000000,
        poolCost: 340000000,
        poolMargin: 0.02
      }
    ]
    vi.spyOn(store, 'requestHosts').mockImplementation(() => {})
    vi.spyOn(store, 'requestFileOptions').mockImplementation(() => {})

    const wrapper = shallowMount(AddNodeWizard, {
      props: { parentId: 7 },
      global: { stubs: ['font-awesome-icon'] }
    })
    const state = wrapper.vm as unknown as WizardState
    expect(state.formNode).toMatchObject({
      parentId: 7,
      color: '#10b981',
      type: 'pool',
      host: 3,
      processorThreads: 4,
      listen: '127.0.0.1',
      port: 6000,
      genesisByron: 1,
      genesisShelley: 2,
      genesisAlonzo: 3,
      genesisConway: 4,
      genesisDijkstra: 5,
      config: 6,
      topology: 7,
      peerSnapshot: 8,
      poolPledge: 500000000,
      poolCost: 340000000,
      poolMargin: 0.02
    })
    wrapper.unmount()
  })

  it('disables finish submission while offline and restores submission on reconnect without losing inputs', async () => {
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = true
    vi.spyOn(store, 'requestHosts').mockImplementation(() => {})
    vi.spyOn(store, 'requestFileOptions').mockImplementation(() => {})
    const wrapper = shallowMount(AddNodeWizard, { global: { stubs: ['font-awesome-icon'] } })
    const state = wrapper.vm as unknown as WizardState
    Object.assign(state.formNode, {
      host: 1,
      name: 'relay',
      type: 'relay',
      listen: '0.0.0.0',
      port: 3001,
      processorThreads: 2,
      genesisByron: 1,
      genesisShelley: 2,
      genesisAlonzo: 3,
      genesisConway: 4,
      config: 6,
      topology: 7
    })

    store.connected = false
    await nextTick()
    const stepWizard = wrapper.findComponent({ name: 'StepWizard' })
    expect(stepWizard.props('finishDisabled')).toBe(true)

    await state.onComplete()
    expect(modalStore.isVisible).toBe(false)
    expect(state.formNode.name).toBe('relay')

    store.connected = true
    await nextTick()
    expect(stepWizard.props('finishDisabled')).toBe(false)
    const pendingConfirm = state.onComplete()
    await flushPromises()
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.action).toBe('create-node')
    modalStore.cancel()
    await pendingConfirm

    wrapper.unmount()
  })

  it('trims surrounding whitespace on blur across BFormInput fields without leaking trim attributes', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    vi.spyOn(store, 'requestHosts').mockImplementation(() => {})
    vi.spyOn(store, 'requestFileOptions').mockImplementation(() => {})

    const wrapper = mount(AddNodeWizard, {
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: {
          'font-awesome-icon': true,
          StepWizard: {
            template: '<div><slot name="basics" /><slot name="metadata" /></div>'
          }
        }
      }
    })
    const state = wrapper.vm as unknown as WizardState

    expect(wrapper.findAll('input[trim]')).toHaveLength(0)

    const nameInput = wrapper.get('input[placeholder="e.g. tickr, relay2, etc..."]')
    const homepageInput = wrapper.get('input[placeholder="e.g. https://flippin-stakes.com"]')
    await nameInput.setValue('  tickr  ')
    await nameInput.trigger('blur')
    await homepageInput.setValue('  https://flippin-stakes.com  ')
    await homepageInput.trigger('blur')
    await flushPromises()

    expect((nameInput.element as HTMLInputElement).value).toBe('tickr')
    expect(state.formNode.name).toBe('tickr')
    expect((homepageInput.element as HTMLInputElement).value).toBe('https://flippin-stakes.com')
    expect((state.formNode.metadata as { homepage: string | null }).homepage).toBe('https://flippin-stakes.com')

    wrapper.unmount()
  })

  it('clears optional Dijkstra and peer-snapshot slots when switching Byron genesis to a Conway network, locks relay tracing, and rejects blank pledge or cost', async () => {
    const store = useJorManagerStore()
    store.files = [
      ...files,
      { value: 20, text: 'preprod-byron-genesis.json' },
      { value: 21, text: 'preprod-shelley-genesis.json' },
      { value: 22, text: 'preprod-alonzo-genesis.json' },
      { value: 23, text: 'preprod-conway-genesis.json' },
      { value: 24, text: 'preprod-config.json' },
      { value: 25, text: 'preprod-topology.json' }
    ]
    vi.spyOn(store, 'requestHosts').mockImplementation(() => {})
    vi.spyOn(store, 'requestFileOptions').mockImplementation(() => {})

    const wrapper = shallowMount(AddNodeWizard, { global: { stubs: ['font-awesome-icon'] } })
    const state = wrapper.vm as unknown as WizardState & {
      poolPledgeState: boolean
      poolCostState: boolean
    }

    // Selecting Musashi populates genesisDijkstra (5) and peerSnapshot (8)
    state.formNode.genesisByron = 1
    await nextTick()
    expect(state.formNode.genesisDijkstra).toBe(5)
    expect(state.formNode.peerSnapshot).toBe(8)

    // Switching Byron genesis to Conway preprod atomically updates matched files and clears unmatched optional slots
    state.formNode.genesisByron = 20
    await nextTick()
    expect(state.formNode.genesisShelley).toBe(21)
    expect(state.formNode.genesisAlonzo).toBe(22)
    expect(state.formNode.genesisConway).toBe(23)
    expect(state.formNode.config).toBe(24)
    expect(state.formNode.topology).toBe(25)
    expect(state.formNode.genesisDijkstra).toBeNull()
    expect(state.formNode.peerSnapshot).toBeNull()

    // Switching node type from core (with tracing unchecked) to relay forces enableTracingListener = true
    state.formNode.type = 'core'
    await nextTick()
    state.formNode.enableTracingListener = false
    state.formNode.type = 'relay'
    await nextTick()
    expect(state.formNode.enableTracingListener).toBe(true)

    // Cleared empty-string pledge/cost inputs fail validation, while '0' and '340000000' pass
    state.formNode.poolPledge = ''
    state.formNode.poolCost = ''
    await nextTick()
    expect(state.poolPledgeState).toBe(false)
    expect(state.poolCostState).toBe(false)

    state.formNode.poolPledge = '0'
    state.formNode.poolCost = '340000000'
    await nextTick()
    expect(state.poolPledgeState).toBe(true)
    expect(state.poolCostState).toBe(true)

    wrapper.unmount()
  })

  it('treats Step 5 icon64 and logo as optional, rejects invalid poolMargin, and allows 1-thread child pools', async () => {
    const store = useJorManagerStore()
    store.nodes = [
      {
        id: 50,
        name: 'core1',
        type: 'core',
        hostId: 1,
        color: '#fff',
        processorThreads: 1,
        listen: '0.0.0.0',
        port: 3001,
        genesisByronFileId: 1,
        genesisShelleyFileId: 2,
        genesisAlonzoFileId: 3,
        genesisConwayFileId: 4,
        configFileId: 6
      }
    ]
    vi.spyOn(store, 'requestHosts').mockImplementation(() => {})
    vi.spyOn(store, 'requestFileOptions').mockImplementation(() => {})

    const wrapper = shallowMount(AddNodeWizard, {
      props: { parentId: 50 },
      global: { stubs: ['font-awesome-icon'] }
    })
    const state = wrapper.vm as unknown as WizardState & {
      processorThreadsState: boolean
      poolMarginState: boolean
      validateStep5: () => boolean
    }
    await flushPromises()

    // Child pool inheriting a 1-thread parent core passes processorThreadsState
    expect(state.formNode.processorThreads).toBe(1)
    expect(state.processorThreadsState).toBe(true)

    // Empty and leading-dot margins are rejected; canonical decimals pass
    state.formNode.poolMargin = ''
    await nextTick()
    expect(state.poolMarginState).toBe(false)
    state.formNode.poolMargin = '.05'
    await nextTick()
    expect(state.poolMarginState).toBe(false)
    state.formNode.poolMargin = '0.05'
    await nextTick()
    expect(state.poolMarginState).toBe(true)

    // Step 5 succeeds with empty icon64/logo, rejects non-https values when populated
    const metadata = state.formNode.metadata as {
      ticker: string | null
      name: string | null
      description: string | null
      homepage: string | null
      extended: { info: { icon64: string | null; logo: string | null } }
    }
    metadata.ticker = 'PREV'
    metadata.name = 'Preview Pool'
    metadata.description = 'Preview Conway pool'
    metadata.homepage = 'https://preview.example.org'
    metadata.extended.info.icon64 = ''
    metadata.extended.info.logo = null
    await nextTick()
    expect(state.validateStep5()).toBe(true)

    metadata.extended.info.icon64 = 'http://insecure.example.org/icon.png'
    await nextTick()
    expect(state.validateStep5()).toBe(false)

    metadata.extended.info.icon64 = 'https://preview.example.org/icon.png'
    await nextTick()
    expect(state.validateStep5()).toBe(true)

    wrapper.unmount()
  })

  it('excludes auxiliary db-sync/backup files, supports ConsensusMode selection, and gates cardano-node < 12.0.1 with explicit override', async () => {
    const store = useJorManagerStore()
    store.files = [
      ...files,
      { value: 30, text: 'mainnet-db-sync-config.json' },
      { value: 31, text: 'mainnet-config.json.5.bak' },
      { value: 32, text: 'mainnet-config.json' }
    ]
    store.hosts = [
      {
        id: 1,
        type: 'remote',
        hostname: 'old-node.example',
        sshUser: 'cardano',
        sshPort: 22,
        sshPemPath: '/key',
        cardanoCliPath: '/bin/cardano-cli',
        cardanoNodePath: '/bin/cardano-node',
        cardanoNodeVersion: '10.7.0',
        nodeHomePath: '/opt/cardano'
      },
      {
        id: 2,
        type: 'remote',
        hostname: 'new-node.example',
        sshUser: 'cardano',
        sshPort: 22,
        sshPemPath: '/key',
        cardanoCliPath: '/bin/cardano-cli',
        cardanoNodePath: '/bin/cardano-node',
        cardanoNodeVersion: '12.0.1',
        nodeHomePath: '/opt/cardano'
      }
    ]
    vi.spyOn(store, 'requestHosts').mockImplementation(() => {})
    vi.spyOn(store, 'requestFileOptions').mockImplementation(() => {})

    const wrapper = shallowMount(AddNodeWizard, { global: { stubs: ['font-awesome-icon'] } })
    const state = wrapper.vm as unknown as WizardState & { jsonFileOptions: Array<{ value: number; text: string }> }

    expect(state.jsonFileOptions.map(f => f.text)).not.toContain('mainnet-db-sync-config.json')
    expect(state.jsonFileOptions.map(f => f.text)).not.toContain('mainnet-config.json.5.bak')
    expect(state.jsonFileOptions.map(f => f.text)).toContain('mainnet-config.json')

    Object.assign(state.formNode, {
      host: 1,
      name: 'rel1',
      type: 'relay',
      listen: '0.0.0.0',
      port: 3001,
      processorThreads: 2,
      consensusMode: 'PraosMode',
      genesisByron: 1,
      genesisShelley: 2,
      genesisAlonzo: 3,
      genesisConway: 4,
      config: 6,
      topology: 7
    })
    await nextTick()

    // Host 1 reports 10.7.0 (< 12.0.1): blocked until explicitly overridden
    expect(state.validateStep1()).toBe(false)
    state.formNode.overrideNodeVersionWarning = true
    expect(state.validateStep1()).toBe(true)

    // Switching to host 2 (12.0.1) resets override and passes directly
    state.formNode.host = 2
    await nextTick()
    expect(state.formNode.overrideNodeVersionWarning).toBe(false)
    expect(state.validateStep1()).toBe(true)

    wrapper.unmount()
  })
})
