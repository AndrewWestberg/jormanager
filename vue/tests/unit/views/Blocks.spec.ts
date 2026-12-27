import { afterEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createBootstrap, vBTooltip } from 'bootstrap-vue-next'
import { flushPromises, mount, shallowMount } from '@vue/test-utils'
import Blocks from '@/views/Blocks.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'

const wrappers: { unmount: () => void }[] = []
afterEach(() => {
  wrappers.splice(0).forEach(w => w.unmount())
  document.body.innerHTML = ''
  vi.restoreAllMocks()
})

type BlocksState = {
  showLeaderLogs: boolean
  formLeaderLogs: { requestType: string }
  handleLeaderLogs: () => Promise<void>
}

describe('Blocks.vue leader logs authorization', () => {
  it('renders .text-end filter labels and plain status tooltips without leaked variant attributes', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    store.epoch = 512
    store.blocks = [
      {
        id: 1,
        at: '2026-12-06T00:00:00Z',
        epoch: 512,
        slotInEpoch: 1200,
        slot: 10001200,
        pool: 'TICKR',
        status: 'forged',
        hash: 'abcdef1234567890'
      }
    ] as unknown as typeof store.blocks
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = mount(Blocks, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: { 'font-awesome-icon': true },
        directives: { 'b-tooltip': vBTooltip }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    expect(wrapper.findAll('.text-end').length).toBeGreaterThanOrEqual(2)
    expect(wrapper.findAll('.text-right')).toHaveLength(0)

    const statusPill = wrapper.find('tbody .jm-pill')
    statusPill.element.dispatchEvent(new Event('pointerenter'))
    await flushPromises()

    const tooltips = Array.from(document.querySelectorAll('[role="tooltip"]'))
    expect(tooltips.some(el => el.textContent?.trim() === 'Forged')).toBe(true)
    for (const tooltip of tooltips) {
      expect(tooltip.getAttribute('variant')).toBeNull()
    }
  })

  it('shows pool and epoch context in spending password modal and closes leader logs modal only after success', async () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = true
    store.epoch = 512
    store.nodes = [
      { id: 1, name: 'TICKR', type: 'core', hostId: 1, poolId: 'pool1tickr' },
      { id: 2, name: 'RELAY1', type: 'relay', hostId: 1, poolId: '' }
    ] as unknown as typeof store.nodes
    const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = shallowMount(Blocks, {
      global: {
        stubs: ['font-awesome-icon'],
        directives: { 'b-tooltip': {} }
      }
    })
    wrappers.push(wrapper)
    const state = wrapper.vm as unknown as BlocksState

    state.showLeaderLogs = true
    state.formLeaderLogs.requestType = 'futureEpoch'
    void state.handleLeaderLogs()

    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Calculate Leader Logs')
    expect(modalStore.targetLabel).toBe('TICKR')
    expect(modalStore.summaryLabel).toBe('Epoch Scope')
    expect(modalStore.summaryValue).toContain('Future epoch (513) VRF slot schedule (1 pool)')

    // Wrong password keeps both modals open for inline retry
    const failed = modalStore.submitPassword('bad-pass')
    store.handleMessage({ type: 'leaderlogs', exception: { message: 'Invalid spending password!' } })
    await expect(failed).resolves.toBe(false)
    await flushPromises()
    expect(state.showLeaderLogs).toBe(true)
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.errorKind).toBe('password')

    // Valid retry closes both modals
    const succeeded = modalStore.submitPassword('good-pass')
    expect(send).toHaveBeenLastCalledWith('/jormanager/leaderlogs', {
      requestType: 'futureEpoch',
      spendingPassword: 'good-pass'
    })
    store.handleMessage({ type: 'leaderlogs', data: 'Calculating leader logs...' })
    await expect(succeeded).resolves.toBe(true)
    await flushPromises()
    expect(state.showLeaderLogs).toBe(false)
    expect(modalStore.isVisible).toBe(false)
  })

  it('shows all blocks under Current epoch filter when no live epoch sample has arrived yet', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    // Initial state: epoch === 0, epochNodeName === null -> liveEpoch === null
    store.blocks = [
      {
        id: 1,
        at: '2026-12-06T00:00:00Z',
        epoch: 512,
        slotInEpoch: 1200,
        slot: 10001200,
        pool: 'TICKR',
        status: 'forged',
        hash: 'abcdef1234567890'
      },
      {
        id: 2,
        at: '2026-12-05T00:00:00Z',
        epoch: 511,
        slotInEpoch: 900,
        slot: 9900900,
        pool: 'TICKR',
        status: 'completed',
        hash: '1234567890abcdef'
      }
    ] as unknown as typeof store.blocks
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = mount(Blocks, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: { 'font-awesome-icon': true },
        directives: { 'b-tooltip': vBTooltip }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    expect(wrapper.findAll('tbody tr')).toHaveLength(2)
  })

  it('builds network-aware Cardanoscan block URLs for mainnet, preview, and preprod, and omits links for private networks', async () => {
    const cases: Array<{ networkKey: string; expectedHref: string | null }> = [
      { networkKey: '764824073:2017:abc:RequiresNoMagic:-:b:s', expectedHref: 'https://cardanoscan.io/block/abcdef1234567890' },
      { networkKey: '2:2022:abc:RequiresMagic:-:b:s', expectedHref: 'https://preview.cardanoscan.io/block/abcdef1234567890' },
      { networkKey: '1:2022:abc:RequiresMagic:-:b:s', expectedHref: 'https://preprod.cardanoscan.io/block/abcdef1234567890' },
      { networkKey: '164:2026:abc:RequiresMagic:-:b:s', expectedHref: null }
    ]

    for (const testCase of cases) {
      const pinia = createPinia()
      setActivePinia(pinia)
      const store = useJorManagerStore()
      store.connected = true
      store.epoch = 512
      store.walletNetworkKey = testCase.networkKey
      store.blocks = [
        {
          id: 1,
          at: '2026-12-06T00:00:00Z',
          epoch: 512,
          slotInEpoch: 1200,
          slot: 10001200,
          pool: 'TICKR',
          status: 'forged',
          hash: 'abcdef1234567890'
        }
      ] as unknown as typeof store.blocks
      vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

      const wrapper = mount(Blocks, {
        attachTo: document.body,
        global: {
          plugins: [pinia, createBootstrap()],
          stubs: { 'font-awesome-icon': true },
          directives: { 'b-tooltip': vBTooltip }
        }
      })
      wrappers.push(wrapper)
      await flushPromises()

      const link = wrapper.find('tbody a.jm-addr-chip')
      if (testCase.expectedHref) {
        expect(link.exists()).toBe(true)
        expect(link.attributes('href')).toBe(testCase.expectedHref)
      } else {
        expect(link.exists()).toBe(false)
        expect(wrapper.find('tbody span.jm-addr-chip').text()).toContain('abcdef12…')
      }
      wrapper.unmount()
    }
  })
})
