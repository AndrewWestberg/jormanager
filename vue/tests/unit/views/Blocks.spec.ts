import { afterEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createBootstrap, vBTooltip } from 'bootstrap-vue-next'
import { flushPromises, mount } from '@vue/test-utils'
import Blocks from '@/views/Blocks.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'

const wrappers: { unmount: () => void }[] = []
afterEach(() => {
  wrappers.splice(0).forEach(w => w.unmount())
  document.body.innerHTML = ''
  vi.restoreAllMocks()
})

describe('Blocks.vue block schedule authorization', () => {
  it('renders right-aligned numeric columns and exception-only status pills', async () => {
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
      },
      {
        id: 2,
        at: '2026-12-06T00:05:00Z',
        epoch: 512,
        slotInEpoch: 1500,
        slot: 10001500,
        pool: 'TICKR',
        status: 'missed',
        hash: ''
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

    expect(wrapper.findAll('.text-end').length).toBeGreaterThanOrEqual(4)
    expect(wrapper.findAll('.text-right')).toHaveLength(0)

    // Only abnormal status ('missed') renders a pill; normal 'forged' renders inline status text
    const pills = wrapper.findAll('tbody .jm-pill')
    expect(pills).toHaveLength(1)
    expect(pills[0].text()).toContain('Missed')
    expect(wrapper.find('tbody .jm-block-status-inline').text()).toContain('Forged')
  })

  it('authorizes block schedule inline inside modal without nesting modals and closes only after success', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = true
    store.epoch = 512
    store.nodes = [
      { id: 1, name: 'TICKR', type: 'core', hostId: 1, poolId: 'pool1tickr' },
      { id: 2, name: 'RELAY1', type: 'relay', hostId: 1, poolId: '' }
    ] as unknown as typeof store.nodes
    const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = mount(Blocks, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: { 'font-awesome-icon': true },
        directives: { 'b-tooltip': {} }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    await wrapper.findAll('button').find(b => b.text().includes('Calculate block schedule'))!.trigger('click')
    await flushPromises()

    const modal = document.querySelector('#modal-leader-logs') as HTMLElement
    const futureRadio = modal.querySelector<HTMLInputElement>('input[value="futureEpoch"]')!
    futureRadio.click()
    await flushPromises()

    const okBtn = Array.from(modal.querySelectorAll('button')).find(b => b.textContent?.trim() === 'Calculate block schedule')!
    okBtn.click()
    await flushPromises()

    // Inline step rendered — global modalStore stays closed (no nested modal!)
    expect(modalStore.isVisible).toBe(false)
    expect(modal.querySelector('[data-testid="spending-password-step"]')).not.toBeNull()
    expect(modal.querySelector('[data-testid="spending-password-action"]')?.textContent?.trim()).toBe('Calculate block schedule')
    expect(modal.querySelector('[data-testid="spending-password-target"]')?.textContent?.trim()).toBe('TICKR')
    expect(modal.querySelector('[data-testid="spending-password-detail"]')?.textContent).toContain('Future epoch (513) VRF slot schedule (1 stake pool)')

    const submitInline = async (password: string) => {
      const pwInput = modal.querySelector<HTMLInputElement>('#spending-password-input')!
      pwInput.value = password
      pwInput.dispatchEvent(new Event('input', { bubbles: true }))
      modal.querySelector<HTMLButtonElement>('#modal-confirm')!.click()
      await flushPromises()
    }

    // Wrong password keeps modal open with inline password error
    const firstSubmit = submitInline('bad-pass')
    store.handleMessage({ type: 'leaderlogs', exception: { message: 'Invalid spending password!' } })
    await firstSubmit
    expect(modal.querySelector('[data-testid="spending-password-step"]')).not.toBeNull()
    expect(modal.querySelector('[data-testid="spending-password-error"]')?.getAttribute('data-error-kind')).toBe('password')

    // Valid retry dispatches and closes modal
    const secondSubmit = submitInline('good-pass')
    expect(send).toHaveBeenLastCalledWith('/jormanager/leaderlogs', {
      requestType: 'futureEpoch',
      spendingPassword: 'good-pass'
    })
    store.handleMessage({ type: 'leaderlogs', data: 'Calculating leader logs...' })
    await secondSubmit
    expect(store.toastSuccess?.title).toBe('Block Schedule')
    expect(modal.querySelector('[data-testid="spending-password-step"]')).toBeNull()
  })

  it('shows all blocks under Current epoch filter when no live epoch sample has arrived yet', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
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
