import { afterEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { flushPromises, mount } from '@vue/test-utils'
import { createBootstrap, vBTooltip, vBToggle } from 'bootstrap-vue-next'
import SockJS from 'sockjs-client'
import Stomp from 'webstomp-client'
import App from '@/App.vue'
import ConnectionStatusBanner from '@/components/ConnectionStatusBanner.vue'
import AddNodeWizard from '@/components/AddNodeWizard.vue'
import AddWalletEntryWizard from '@/components/AddWalletEntryWizard.vue'
import SpendingPasswordConfirmModal from '@/components/SpendingPasswordConfirmModal.vue'
import Nodes from '@/views/Nodes.vue'
import Dashboard from '@/views/Dashboard.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'

vi.mock('sockjs-client', () => ({ default: vi.fn() }))

const wrappers: Array<{ unmount: () => void }> = []

afterEach(() => {
  wrappers.splice(0).forEach(w => w.unmount())
  document.body.innerHTML = ''
  vi.useRealTimers()
  vi.restoreAllMocks()
})

describe('ConnectionStatusBanner and persistent App shell', () => {
  it('renders plain operator copy with countdown, attempt, last live update, and triggers reconnectNow()', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-12-01T18:00:14Z'))
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = false
    store.connectionState = 'offline'
    store.retryAttempt = 2
    store.nextRetryAt = Date.now() + 2000
    store.lastLiveSyncAt = Date.now() - 14000
    const reconnectSpy = vi.spyOn(store, 'reconnectNow').mockImplementation(() => {})

    const wrapper = mount(ConnectionStatusBanner, {
      global: {
        plugins: [pinia],
        stubs: { 'font-awesome-icon': true }
      }
    })
    wrappers.push(wrapper)

    expect(wrapper.text()).toContain('Connection lost.')
    expect(wrapper.text()).toContain('Retrying in 2s (attempt 2).')
    expect(wrapper.text()).toContain('Last live update 14s ago.')
    expect(wrapper.text()).toContain('Reconnect now')
    expect(wrapper.text()).not.toMatch(/stomp|sockjs/i)

    vi.advanceTimersByTime(1000)
    await flushPromises()
    expect(wrapper.text()).toContain('Retrying in 1s (attempt 2).')

    await wrapper.find('.jm-reconnect-btn').trigger('click')
    expect(reconnectSpy).toHaveBeenCalledTimes(1)
  })

  it('keeps App shell, router-view, and step 4 AddNodeWizard inputs, key files, and requestId intact across socket drop and reconnect', async () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-12-01T18:05:00Z'))
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()

    const connectCallbacks: Array<() => void> = []
    const errorCallbacks: Array<(err: unknown) => void> = []

    vi.mocked(SockJS).mockImplementation((function () {
      return {
        readyState: 0,
        onopen: null,
        onmessage: null,
        onclose: null,
        onerror: null,
        close: vi.fn()
      }
    }) as unknown as typeof SockJS)

    vi.spyOn(Stomp, 'over').mockImplementation((ws: unknown) => {
      const client = {
        ws,
        connected: false,
        subscriptions: {},
        _cleanUp: vi.fn(),
        connect: vi.fn((_headers: unknown, onConnect: () => void, onError: (err: unknown) => void) => {
          connectCallbacks.push(() => {
            client.connected = true
            onConnect()
          })
          errorCallbacks.push(onError)
        }),
        subscribe: vi.fn(() => ({ id: 'sub-1', unsubscribe: vi.fn() })),
        send: vi.fn(),
        disconnect: vi.fn()
      }
      return client as unknown as ReturnType<typeof Stomp.over>
    })

    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        { path: '/', name: 'dashboard', component: Dashboard },
        { path: '/hosts', name: 'hosts', component: { template: '<div />' } },
        { path: '/nodes', name: 'nodes', component: Nodes },
        { path: '/blocks', name: 'blocks', component: { template: '<div />' } },
        { path: '/wallet', name: 'wallet', component: { template: '<div />' } }
      ]
    })
    await router.push('/nodes')
    await router.isReady()

    const wrapper = mount(App, {
      global: {
        plugins: [pinia, router, createBootstrap()],
        directives: { 'b-tooltip': vBTooltip, 'b-toggle': vBToggle },
        stubs: {
          'font-awesome-icon': true,
          NodeChart: true,
          StackedBarChart: true,
          Transition: false
        }
      }
    })
    wrappers.push(wrapper)

    // Initial connection succeeds
    connectCallbacks[0]()
    store.hosts = [{
      id: 1,
      type: 'local',
      hostname: 'localhost',
      sshUser: '',
      sshPort: 22,
      sshPemPath: '',
      cardanoCliPath: '/usr/local/bin/cardano-cli',
      cardanoNodePath: '/usr/local/bin/cardano-node',
      cardanoNodeVersion: '12.0.1',
      nodeHomePath: '/opt/cardano'
    }]
    store.files = [
      'musashi-byron-genesis.json',
      'musashi-shelley-genesis.json',
      'musashi-alonzo-genesis.json',
      'musashi-conway-genesis.json',
      'musashi-config.json',
      'musashi-topology.json'
    ].map((text, index) => ({ value: index + 1, text }))
    await flushPromises()

    expect(wrapper.findComponent(ConnectionStatusBanner).exists()).toBe(false)
    expect(wrapper.find('#header').exists()).toBe(true)
    expect(wrapper.find('#header .jm-conn-pill').exists()).toBe(false)

    // Open AddNodeWizard inside Nodes route
    const addNodeButton = wrapper.findAll('button').find(b => b.text().includes('Add node'))!
    await addNodeButton.trigger('click')
    await flushPromises()

    const wizardWrapper = wrapper.findComponent(AddNodeWizard)
    expect(wizardWrapper.exists()).toBe(true)

    const wizardVm = wizardWrapper.vm as unknown as {
      formNode: {
        host: number | null
        name: string
        type: 'relay' | 'core' | 'pool' | null
        listen: string
        port: number
        processorThreads: number
        genesisByron: number | null
        genesisShelley: number | null
        genesisAlonzo: number | null
        genesisConway: number | null
        config: number | null
        topology: number | null
        registrationFeesAccount: number | null
        ownerStakingAccount: number | null
        rewardsStakingAccount: number | null
        poolPledge: number | null
        poolCost: number | null
        poolMargin: number
        relays: Array<{ addr: string | null; port: number }>
        metadata: {
          ticker: string | null
          name: string | null
          description: string | null
          homepage: string | null
          extended: {
            itn: { publicKey: string | null; privateKey: string | null }
            info: { icon64: string | null; logo: string | null; [key: string]: unknown }
            telegramAdminHandle: string | null
          }
        }
      }
      fileContents: Record<string, File | null>
      onComplete: () => Promise<void>
    }

    // Populate steps 1..4 (core node + uploaded cold.vkey + relay entry on step 4)
    Object.assign(wizardVm.formNode, {
      host: 1,
      name: 'bp01',
      type: 'core',
      listen: '0.0.0.0',
      port: 3001,
      processorThreads: 4,
      genesisByron: 1,
      genesisShelley: 2,
      genesisAlonzo: 3,
      genesisConway: 4,
      config: 5,
      topology: 6,
      registrationFeesAccount: 1,
      ownerStakingAccount: 2,
      rewardsStakingAccount: 3,
      poolPledge: 100000000,
      poolCost: 340000000,
      poolMargin: 0.03,
      generateColdKeys: false,
      generateVRFKeys: true,
      generateKESKeys: true,
      relays: [{ addr: 'relay1.pool.example', port: 3001 }],
      metadata: {
        ...wizardVm.formNode.metadata,
        ticker: 'BP01',
        name: 'BP Pool',
        description: 'Block Producer',
        homepage: 'https://pool.example',
        extended: {
          ...wizardVm.formNode.metadata.extended,
          info: {
            ...wizardVm.formNode.metadata.extended.info,
            icon64: 'https://pool.example/icon.png',
            logo: 'https://pool.example/logo.png'
          }
        }
      }
    })
    const uploadedKeyFile = new File(['{"type":"StakePoolVerificationKey_ed25519"}'], 'cold.vkey', { type: 'application/json' })
    wizardVm.fileContents.coldVKey = uploadedKeyFile
    wizardVm.fileContents.coldSKey = new File(['{"type":"StakePoolSigningKey_ed25519"}'], 'cold.skey', { type: 'application/json' })
    wizardVm.fileContents.coldCounter = new File(['{"type":"NodeOperationalCertificateIssueCounter"}'], 'cold.counter', { type: 'application/json' })
    await flushPromises()

    // Capture initial requestId before disconnect via a rejected submission attempt, matching AddNodeWizard.spec.ts
    const modalStore = useSpendingPasswordModalStore()
    const socketSpy = vi.spyOn(store, 'socketRequest').mockRejectedValueOnce(new Error('socket interrupted'))
    const firstAttempt = wizardVm.onComplete()
    await flushPromises()
    expect(modalStore.isVisible).toBe(true)
    await expect(modalStore.submitPassword('secret')).resolves.toBe(false)
    modalStore.cancel()
    await firstAttempt
    await flushPromises()
    const initialRequestId = socketSpy.mock.calls[0][2].requestId
    expect(typeof initialRequestId).toBe('string')

    // Navigate wizard rail to Step 4 (index 3: Relays)
    const railButtons = wizardWrapper.findAll('.jm-wizard-step')
    await railButtons[3].trigger('click')
    await flushPromises()
    expect(wizardWrapper.find('[aria-current="step"]').text()).toContain('Relays')

    // Simulate WebSocket close during Step 4!
    errorCallbacks[0](new Error('SSH tunnel dropped'))
    await flushPromises()

    // Banner appears immediately beneath Header while Header has zero .jm-conn-pill and wizard stays mounted
    const banner = wrapper.findComponent(ConnectionStatusBanner)
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain('Connection lost.')
    expect(banner.text()).toContain('Reconnect now')
    expect(wrapper.find('#header .jm-conn-pill').exists()).toBe(false)
    expect(wrapper.findComponent(AddNodeWizard).exists()).toBe(true)
    expect(wizardWrapper.find('[aria-current="step"]').text()).toContain('Relays')
    expect(wizardVm.formNode.name).toBe('bp01')
    expect(wizardVm.formNode.relays).toEqual([{ addr: 'relay1.pool.example', port: 3001 }])
    expect(wizardVm.fileContents.coldVKey).toBe(uploadedKeyFile)

    // Restore backend availability -> automatic backoff reconnect hides banner and preserves requestId
    const retryWait = store.nextRetryAt! - Date.now()
    vi.advanceTimersByTime(retryWait)
    connectCallbacks[1]()
    await flushPromises()

    expect(wrapper.findComponent(ConnectionStatusBanner).exists()).toBe(false)
    expect(wrapper.findComponent(AddNodeWizard).exists()).toBe(true)

    socketSpy.mockResolvedValueOnce({ requestId: initialRequestId as string, nodeId: 99, message: 'Created' })
    const secondAttempt = wizardVm.onComplete()
    await flushPromises()
    expect(modalStore.isVisible).toBe(true)
    await expect(modalStore.submitPassword('secret')).resolves.toBe(true)
    await secondAttempt
    await flushPromises()
    expect(socketSpy.mock.calls[1][2].requestId).toBe(initialRequestId)
  })

  it('disables mutating submits in AddWalletEntryWizard and SpendingPasswordConfirmModal while offline', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = false
    const createWalletSpy = vi.spyOn(store, 'createWalletEntry').mockResolvedValue('Created')

    const walletWizard = mount(AddWalletEntryWizard, {
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: { 'font-awesome-icon': true }
      }
    })
    const passwordModal = mount(SpendingPasswordConfirmModal, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: { 'font-awesome-icon': true }
      }
    })
    wrappers.push(walletWizard, passwordModal)

    const createBtn = walletWizard.findAll('button').find(b => b.text().includes('Add wallet'))!
    expect(createBtn.attributes('disabled')).toBeDefined()

    // While offline, AddWalletEntryWizard stays open and does not dispatch
    await createBtn.trigger('click')
    await flushPromises()
    expect(createWalletSpy).not.toHaveBeenCalled()
    expect(walletWizard.emitted('hide-wallet-entry-wizard')).toBeUndefined()

    // Open SpendingPasswordConfirmModal and verify Enter key / Confirm is blocked while offline
    const onAuthorize = vi.fn().mockResolvedValue(undefined)
    const pendingConfirm = modalStore.requestConfirmation({
      action: 'rotate-kes',
      actionLabel: 'Rotate KES Keys',
      targetLabel: 'bp01',
      summaryValue: 'Generate a new KES key pair and operational certificate',
      onAuthorize
    })
    await flushPromises()

    const confirmBtn = document.querySelector<HTMLButtonElement>('#modal-confirm')!
    expect(confirmBtn.disabled).toBe(true)

    const pwInput = document.querySelector<HTMLInputElement>('#spending-password-input')!
    pwInput.value = 'secret'
    pwInput.dispatchEvent(new Event('input', { bubbles: true }))
    pwInput.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true }))
    await flushPromises()
    expect(onAuthorize).not.toHaveBeenCalled()

    modalStore.cancel()
    await pendingConfirm
  })
})
