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

  it('hides Leios UI on Conway and renders EB badges + Endorsed Blocks tab on Dijkstra', async () => {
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

    // Conway: no Leios tablist or Leios column
    expect(wrapper.find('[data-testid="blocks-leios-tablist"]').exists()).toBe(false)
    expect(wrapper.find('thead').text()).not.toContain('Leios')

    // Dijkstra: enriched blocks + leiosActivity
    store.blocks = [
      {
        id: 1,
        at: '2026-12-06T00:00:00Z',
        epoch: 512,
        slotInEpoch: 1200,
        slot: 10001200,
        pool: 'TICKR',
        status: 'forged',
        hash: 'abcdef1234567890',
        leios: {
          announcedEbHash: '1122334455667788',
          announcedEbSize: 4096,
          announcedEbStatus: 'certified',
          announcedEbTxCount: 142,
          announcedEbTxBytes: 86016,
          certifiedEbHash: '9988776655443322',
          certifiedEbTxCount: 118,
          certifiedEbTxBytes: 51200,
          directTxCount: 4,
          endorsedTxCount: 118
        }
      },
      {
        id: 2,
        at: '2026-12-06T00:05:00Z',
        epoch: 512,
        slotInEpoch: 1500,
        slot: 10001500,
        pool: 'TICKR',
        status: 'forged',
        hash: 'fedcba0987654321',
        leios: {
          announcedEbHash: 'aabbccddeeff0011',
          announcedEbSize: 2048,
          announcedEbStatus: 'uncertified',
          directTxCount: 2,
          endorsedTxCount: 0
        }
      }
    ] as unknown as typeof store.blocks
    store.leiosActivity = {
      networkKey: '164:2026:abc',
      era: 'dijkstra',
      availableEpochs: [512, 511],
      summary: {
        epoch: 512,
        myPools: { announcedEbs: 2, certifiedEbs: 1, uncertifiedEbs: 1, pendingEbs: 0, certRbs: 1, endorsedTxs: 118, directTxs: 6, endorsedBytes: 51200 },
        network: { announcedEbs: 10, certifiedEbs: 9, uncertifiedEbs: 1, pendingEbs: 0, certRbs: 9, endorsedTxs: 900, directTxs: 40, endorsedBytes: 409600 }
      },
      recent: [
        {
          slot: 10001200,
          epoch: 512,
          slotInEpoch: 1200,
          at: '2026-12-06T00:00:00Z',
          height: 500,
          blockHash: 'abcdef1234567890',
          poolId: 'poolhash1',
          poolName: 'TICKR',
          isMine: true,
          leios: { announcedEbHash: '1122334455667788', announcedEbStatus: 'certified', announcedEbTxCount: 142, announcedEbTxBytes: 86016 }
        },
        {
          slot: 10001300,
          epoch: 512,
          slotInEpoch: 1300,
          at: '2026-12-06T00:02:00Z',
          height: 501,
          blockHash: '2222333344445555',
          poolId: 'otherpoolhash',
          poolName: null,
          isMine: false,
          leios: { certifiedEbHash: '1122334455667788', certifiedEbTxCount: 142, certifiedEbTxBytes: 86016 }
        }
      ]
    }
    await flushPromises()

    expect(wrapper.find('[data-testid="blocks-leios-tablist"]').exists()).toBe(true)
    expect(wrapper.find('thead').text()).toContain('Leios')
    expect(wrapper.text()).toContain('EB Certified')
    expect(wrapper.text()).toContain('142 txs')
    expect(wrapper.text()).toContain('CertRB')
    expect(wrapper.text()).toContain('EB Uncertified')
    expect(wrapper.get('[data-testid="blocks-eb-inline-summary"]').text()).toContain('1/2 EBs certified')

    // Switch to Endorsed Blocks tab and verify My Pools vs All Network filtering
    const sendSpy = vi.spyOn(store, 'sendMessage')
    sendSpy.mockClear()
    await wrapper.get('[data-testid="blocks-tab-endorsed"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="blocks-endorsed-panel"]').exists()).toBe(true)
    expect(wrapper.findAll('tbody tr')).toHaveLength(1)
    expect(wrapper.find('tbody').text()).toContain('TICKR')
    // Switching tabs does not leak Schedule epoch filter into global /leios/activity
    expect(sendSpy).not.toHaveBeenCalled()

    await wrapper.get('[data-testid="endorsed-scope-all"]').trigger('click')
    await flushPromises()
    expect(wrapper.findAll('tbody tr')).toHaveLength(2)
    expect(wrapper.get('[data-testid="endorsed-summary-strip"]').text()).toContain('90.0%')

    // Option 9B: Endorsed tab Epoch dropdown requests isolated leiosEpochActivity without mutating global leiosActivity
    const epochSelect = wrapper.get('[data-testid="endorsed-epoch-select"]')
    store.stompClient = { connected: true } as unknown as typeof store.stompClient
    await epochSelect.setValue('511')
    await flushPromises()
    expect(store.leiosEpochActivityRequestId).toBeTruthy()
    expect(wrapper.find('[data-testid="endorsed-epoch-table-loading"]').exists()).toBe(true)
    expect(wrapper.findAll('tbody tr')).toHaveLength(0)
    expect(sendSpy).toHaveBeenCalledWith('/jormanager/leios/activity', {
      requestId: store.leiosEpochActivityRequestId,
      epoch: 511
    })

    store.handleMessage({
      type: 'leios_activity',
      data: {
        requestId: store.leiosEpochActivityRequestId,
        requestedEpoch: 511,
        networkKey: '164:2026:abc',
        era: 'dijkstra',
        availableEpochs: [512, 511],
        summary: {
          epoch: 511,
          myPools: { announcedEbs: 1, certifiedEbs: 1, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 1, endorsedTxs: 55, directTxs: 2, endorsedBytes: 12000 },
          network: { announcedEbs: 4, certifiedEbs: 4, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 4, endorsedTxs: 200, directTxs: 10, endorsedBytes: 64000 }
        },
        recent: [
          {
            slot: 9500100,
            epoch: 511,
            slotInEpoch: 100,
            at: '2026-12-01T00:00:00Z',
            height: 400,
            blockHash: '5110000011112222',
            poolId: 'poolhash1',
            poolName: 'TICKR',
            isMine: true,
            leios: { announcedEbHash: 'eb51100011112222', announcedEbStatus: 'certified', announcedEbTxCount: 55, announcedEbTxBytes: 12000 }
          }
        ]
      }
    })
    await flushPromises()
    expect(wrapper.get('[data-testid="endorsed-summary-strip"]').text()).toContain('Epoch 511')
    expect(wrapper.get('[data-testid="endorsed-summary-strip"]').text()).toContain('100.0%')
    expect(wrapper.findAll('tbody tr')).toHaveLength(1)
    // Global leiosActivity remains untouched on Epoch 512 for Dashboard / other tabs
    expect(store.leiosActivity?.summary.epoch).toBe(512)

    // Explicit Conway era hides Leios UI even when blocks/recent still have entries
    store.leiosActivity = {
      ...store.leiosActivity!,
      era: 'conway'
    }
    await flushPromises()
    expect(wrapper.find('[data-testid="blocks-leios-tablist"]').exists()).toBe(false)
  })
})
