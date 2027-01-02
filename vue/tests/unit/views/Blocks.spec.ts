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

  it('auto-selects My Votes when My Produced is 0, displays per-row vote badges, readiness strip, quiet-epoch note, and contextual empty states', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    store.epoch = 1530
    store.leiosActivity = {
      networkKey: '2:2022:preview',
      era: 'dijkstra',
      currentEpoch: 1530,
      availableEpochs: [1530, 1529],
      readiness: {
        totalPools: 2,
        blsActivePools: 2,
        committeeSelectedPools: 2,
        committeeCheckedPools: 2,
        tracingConfiguredProducers: 1,
        totalProducers: 1,
        pendingRestartProducers: 0
      },
      summary: {
        epoch: 1529,
        myPools: { announcedEbs: 0, certifiedEbs: 0, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 0, endorsedTxs: 0, directTxs: 0, endorsedBytes: 0 },
        network: { announcedEbs: 9, certifiedEbs: 5, uncertifiedEbs: 4, pendingEbs: 0, certRbs: 5, endorsedTxs: 1294, directTxs: 0, endorsedBytes: 1226833 },
        myVotes: { votesCast: 18, distinctEbsVoted: 9, votesSkipped: 1, skipReasons: { AnnouncedLate: 1 }, lastVoteAt: '2027-01-01T22:38:25Z', lastVoteSlot: 132187102 }
      },
      recent: [
        {
          slot: 132187162,
          epoch: 1529,
          slotInEpoch: 87162,
          at: '2027-01-01T22:39:22Z',
          height: 5022300,
          blockHash: 'acdcc6fb00000000',
          poolId: '2afbef2f8a',
          poolName: null,
          isMine: false,
          leios: { certifiedEbHash: 'f85fe20d00000000', certifiedEbTxCount: 202, certifiedEbTxBytes: 191488 },
          myVotes: null
        },
        {
          slot: 132187102,
          epoch: 1529,
          slotInEpoch: 87102,
          at: '2027-01-01T22:38:22Z',
          height: 5022299,
          blockHash: 'dae4d07d00000000',
          poolId: 'e283fd58d5',
          poolName: null,
          isMine: false,
          leios: { announcedEbHash: 'f85fe20d00000000', announcedEbStatus: 'certified', announcedEbTxCount: 202, announcedEbTxBytes: 191488 },
          myVotes: { votesCast: 2, seats: [32, 66], votesSkipped: 0, skipReasons: [], nodeNames: ['prevp'] }
        },
        {
          slot: 132187096,
          epoch: 1529,
          slotInEpoch: 87096,
          at: '2027-01-01T22:38:16Z',
          height: 5022298,
          blockHash: '9065a66b00000000',
          poolId: '2afbef2f8a',
          poolName: null,
          isMine: false,
          leios: { announcedEbHash: '9c390b8300000000', announcedEbStatus: 'uncertified', announcedEbSize: 10137 },
          myVotes: { votesCast: 0, seats: [], votesSkipped: 1, skipReasons: ['AnnouncedLate'], nodeNames: ['prevp'] }
        },
        {
          slot: 132187050,
          epoch: 1529,
          slotInEpoch: 87050,
          at: '2027-01-01T22:37:30Z',
          height: 5022297,
          blockHash: '1122334400000000',
          poolId: '5107766450',
          poolName: null,
          isMine: false,
          leios: { announcedEbHash: 'ab12cd3400000000', announcedEbStatus: 'certified', announcedEbTxCount: 100, announcedEbTxBytes: 50000 },
          myVotes: { votesCast: 2, seats: [], votesSkipped: 0, skipReasons: [], nodeNames: ['prevp'] }
        }
      ]
    }
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = mount(Blocks, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: {
          'font-awesome-icon': true,
          'router-link': { template: '<a :href="to"><slot /></a>', props: ['to'] }
        },
        directives: { 'b-tooltip': vBTooltip }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    await wrapper.get('[data-testid="blocks-tab-endorsed"]').trigger('click')
    await flushPromises()

    // Immediate smart default selects My Votes (3 rows with votes/skips; CertRB-only excluded)
    expect(wrapper.get('[data-testid="endorsed-scope-voted"]').attributes('aria-pressed')).toBe('true')
    expect(wrapper.findAll('tbody tr')).toHaveLength(3)
    expect(wrapper.find('tbody').text()).toContain('Voted · 2 seats')
    expect(wrapper.find('tbody').text()).toContain('Voted · 2 votes')
    expect(wrapper.find('tbody').text()).toContain('Skipped: AnnouncedLate')

    // Latest activity dropdown label + quiet current epoch readiness strip
    const epochSelect = wrapper.get('[data-testid="endorsed-epoch-select"]')
    expect(epochSelect.text()).toContain('Latest activity (Ep 1529)')
    expect(epochSelect.text()).toContain('1530 (current)')
    const readiness = wrapper.get('[data-testid="endorsed-readiness-strip"]')
    expect(readiness.text()).toContain('BLS active on 2/2 pools')
    expect(readiness.text()).toContain('2/2 on Leios committee')
    expect(readiness.text()).toContain('Epoch 1530 has 0 network EBs so far')
    expect(wrapper.find('[data-testid="endorsed-readiness-bls-warning"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="endorsed-my-votes-summary"]').text()).toContain('My Votes: 18 cast')
    expect(wrapper.get('[data-testid="endorsed-my-votes-summary"]').text()).toContain('9/9 EBs')

    // Clicking My Produced shows reassuring vote participation empty state + View my votes CTA
    await wrapper.get('[data-testid="endorsed-scope-mine"]').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('No endorsed blocks produced by your pools')
    expect(wrapper.text()).toContain('Your pools cast 18 BLS votes across 9 Endorser Blocks in Epoch 1529')
    await wrapper.get('[data-testid="endorsed-empty-view-votes-btn"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-testid="endorsed-scope-voted"]').attributes('aria-pressed')).toBe('true')

    // Switching to All Network shows CertRB-only row with '—' in My Votes column
    await wrapper.get('[data-testid="endorsed-scope-all"]').trigger('click')
    await flushPromises()
    expect(wrapper.findAll('tbody tr')).toHaveLength(4)

    // Actionable readiness pills appear when BLS is incomplete or tracing disabled, without duplicate emerald label
    store.leiosActivity = {
      ...store.leiosActivity!,
      readiness: {
        totalPools: 2,
        blsActivePools: 1,
        committeeSelectedPools: 1,
        committeeCheckedPools: 2,
        tracingConfiguredProducers: 0,
        totalProducers: 1,
        pendingRestartProducers: 1
      }
    }
    await flushPromises()
    expect(wrapper.get('[data-testid="endorsed-readiness-bls-warning"]').text()).toContain('1/2 pools BLS active')
    expect(wrapper.get('[data-testid="endorsed-readiness-restart-warning"]').text()).toContain('1 pending restart')
    expect(wrapper.get('[data-testid="endorsed-readiness-tracing-warning"]').text()).toContain('Enable Leios tracing')
    expect(wrapper.get('[data-testid="endorsed-readiness-strip"]').text()).not.toContain('BLS active on 1/2')

    // Selecting Epoch 1530 (while loading) does NOT flash quiet-epoch note; once loaded empty, shows Epoch 1530 empty state
    store.stompClient = { connected: true } as unknown as typeof store.stompClient
    await epochSelect.setValue('1530')
    await flushPromises()
    expect(wrapper.find('[data-testid="endorsed-quiet-epoch-note"]').exists()).toBe(false)

    store.handleMessage({
      type: 'leios_activity',
      data: {
        requestId: store.leiosEpochActivityRequestId,
        requestedEpoch: 1530,
        networkKey: '2:2022:preview',
        era: 'dijkstra',
        currentEpoch: 1530,
        availableEpochs: [1530, 1529],
        readiness: store.leiosActivity!.readiness,
        summary: {
          epoch: 1530,
          myPools: { announcedEbs: 0, certifiedEbs: 0, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 0, endorsedTxs: 0, directTxs: 0, endorsedBytes: 0 },
          network: { announcedEbs: 0, certifiedEbs: 0, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 0, endorsedTxs: 0, directTxs: 0, endorsedBytes: 0 },
          myVotes: { votesCast: 0, distinctEbsVoted: 0, votesSkipped: 0 }
        },
        recent: []
      }
    })
    await flushPromises()
    expect(wrapper.get('[data-testid="endorsed-quiet-epoch-note"]').text()).toContain('Epoch 1530 has 0 network EBs so far')
    expect(wrapper.text()).toContain('No endorsed blocks recorded in Epoch 1530 yet')

    // Network change resets endorsedEpoch back to null
    store.leiosActivity = {
      ...store.leiosActivity!,
      networkKey: '1:2022:preprod',
      availableEpochs: [100],
      currentEpoch: 100,
      summary: { ...store.leiosActivity!.summary, epoch: 100 },
      recent: []
    }
    await flushPromises()
    expect(store.leiosEpochActivityRequestId).toBeNull()
    expect((epochSelect.element as HTMLSelectElement).selectedIndex).toBe(0)
  })
})
