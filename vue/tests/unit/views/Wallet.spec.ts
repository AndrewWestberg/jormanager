import { afterEach, describe, expect, it, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createBootstrap, vBTooltip } from 'bootstrap-vue-next'
import { library } from '@fortawesome/fontawesome-svg-core'
import { fas } from '@fortawesome/free-solid-svg-icons'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import Wallet from '@/views/Wallet.vue'
import SpendingPasswordConfirmModal from '@/components/SpendingPasswordConfirmModal.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'

library.add(fas)
afterEach(() => { document.body.innerHTML = ''; vi.restoreAllMocks() })

function makeKeyFile(name: string, content: string): File {
  return new File([content], name, { type: 'application/json' })
}

describe('wallet', () => {
  it('shows one exact balance and sends registration through the password prompt', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = true
    const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})
    const wrapper = mount(Wallet, { attachTo: document.body, global: { plugins: [pinia, createBootstrap()], components: { FontAwesomeIcon }, directives: { 'b-tooltip': vBTooltip } } })
    store.handleMessage({ type: 'wallet', data: [{ id: 1, name: 'Stake', type: 'stake', paymentAddress: 'addr', paymentAddr: 'addr', stakingAddr: 'stake1u805z8cn8zxxxx', hasPaymentKeys: true, paymentAddrLovelace: '9007199254740993', stakingAddrLovelace: '1000000', stakingAddrRegistered: false, nativeAssetMap: {} }] })
    await flushPromises()
    expect(wrapper.text()).toContain('₳9007199254.740993')
    expect(wrapper.text()).toContain('Balance')
    expect(wrapper.text()).not.toContain('On-chain balance')
    expect(wrapper.text()).not.toContain('Available to spend')
    expect(wrapper.text()).not.toContain('Delegate')
    await wrapper.find('[data-icon="unlink"]').trigger('click')
    await flushPromises()
    const modal = document.querySelector('#modal-staking-address')!
    expect(modal.querySelectorAll('.text-end').length).toBeGreaterThanOrEqual(1)
    expect(modal.querySelectorAll('.text-right')).toHaveLength(0)
    const select = modal.querySelector('select')!
    select.value = '1'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await flushPromises()
    Array.from(modal.querySelectorAll('button')).find(button => button.textContent?.trim() === 'Register address')!.click()
    await flushPromises()

    // Inline step inside modal — no stacked SpendingPasswordConfirmModal
    expect(modalStore.isVisible).toBe(false)
    expect(modal.querySelector('[data-testid="spending-password-step"]')).not.toBeNull()
    expect(modal.querySelector('[data-testid="spending-password-action"]')?.textContent?.trim()).toBe('Register address')
    expect(modal.querySelector('[data-testid="spending-password-target"]')?.textContent).toContain('Stake')
    expect(modal.querySelector('[data-testid="spending-password-detail"]')?.textContent).toContain('2 ADA deposit + tx fee')

    const pwInput = modal.querySelector<HTMLInputElement>('#spending-password-input')!
    pwInput.value = 'secret'
    pwInput.dispatchEvent(new Event('input', { bubbles: true }))
    modal.querySelector<HTMLButtonElement>('#modal-confirm')!.click()
    await flushPromises()

    expect(send).toHaveBeenCalledWith('/jormanager/updatestakingaddress', { id: 1, stakingFeesAccount: 1, isRegistration: true, spendingPassword: 'secret' })
    store.handleMessage({ type: 'updatestakingaddress', exception: { message: 'Rejected' } })
    await flushPromises()
    expect(store.toastError?.message).toBe('Rejected')
    expect(store.stakingSubmitting).toBe(false)
    expect(modal.querySelector('[data-testid="spending-password-step"]')).not.toBeNull()
    wrapper.unmount()
  })

  it('keeps wallet entries visible on failed delete instead of rendering empty state and removes entry after valid retry', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = true
    const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = mount(Wallet, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        components: { FontAwesomeIcon },
        directives: { 'b-tooltip': vBTooltip }
      }
    })
    const passwordModal = mount(SpendingPasswordConfirmModal, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        components: { FontAwesomeIcon }
      }
    })

    store.handleMessage({
      type: 'wallet',
      data: [
        {
          id: 11,
          name: 'tickr_owner',
          type: 'stake',
          paymentAddress: 'addr_test1qztickr',
          paymentAddr: 'addr_test1qztickr',
          stakingAddr: 'stake_test1uztickr',
          hasPaymentKeys: true,
          paymentAddrLovelace: '25000000',
          stakingAddrLovelace: '0',
          stakingAddrRegistered: true,
          nativeAssetMap: {}
        }
      ]
    })
    await flushPromises()

    await wrapper.find('button[aria-label="Delete wallet tickr_owner"]').trigger('click')
    await flushPromises()

    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Delete wallet')
    expect(modalStore.targetLabel).toBe('tickr_owner')
    expect(modalStore.summaryValue).toContain('₳25.000000')

    // Wrong password rejects inline; walletItems MUST remain intact (never flashing empty state)
    const failedDelete = modalStore.submitPassword('wrong-password')
    expect(store.walletItems).toHaveLength(1)
    expect(wrapper.text()).not.toContain('No wallets configured')
    store.handleMessage({ type: 'deletewalletentry', exception: { message: 'Invalid spending password!' } })
    await expect(failedDelete).resolves.toBe(false)

    expect(store.walletItems).toHaveLength(1)
    expect(wrapper.text()).toContain('tickr_owner')
    expect(wrapper.text()).not.toContain('No wallets configured')
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.errorMessage).toContain('Invalid spending password! Your wallets remain intact.')

    // Immediate retry with valid password succeeds
    const validDelete = modalStore.submitPassword('correct-password')
    expect(send).toHaveBeenCalledWith('/jormanager/deletewalletentry', {
      id: 11,
      spendingPassword: 'correct-password'
    })
    store.handleMessage({ type: 'deletewalletentry', data: 'Deleted' })
    await expect(validDelete).resolves.toBe(true)
    expect(store.walletItems).toHaveLength(0)
    expect(modalStore.isVisible).toBe(false)

    passwordModal.unmount()
    wrapper.unmount()
  })

  it('keeps AddWalletEntryWizard mounted with staged key files intact on wrong password and closes only after createwalletentry succeeds', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = true
    const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = mount(Wallet, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        components: { FontAwesomeIcon },
        directives: { 'b-tooltip': vBTooltip }
      }
    })
    await flushPromises()

    const createBtn = wrapper.findAll('button').find(btn => btn.text().includes('Add wallet'))!
    await createBtn.trigger('click')
    await flushPromises()
    expect(wrapper.find('#add_wallet').exists()).toBe(true)

    await wrapper.get('#name-input').setValue('tickr_owner')
    await wrapper.get('input[name="wallet-entry-type"][value="stake"]').setValue(true)
    await flushPromises()

    const setFile = (selector: string, file: File) => {
      const el = wrapper.get(selector).element as HTMLInputElement
      Object.defineProperty(el, 'files', { value: [file], configurable: true })
      el.dispatchEvent(new Event('change', { bubbles: true }))
    }
    setFile('#payment-skey-file', makeKeyFile('payment.skey', 'pay-skey-cbor'))
    setFile('#payment-vkey-file', makeKeyFile('payment.vkey', 'pay-vkey-cbor'))
    setFile('#staking-skey-file', makeKeyFile('staking.skey', 'stake-skey-cbor'))
    setFile('#staking-vkey-file', makeKeyFile('staking.vkey', 'stake-vkey-cbor'))
    await flushPromises()

    const submitWizardBtn = wrapper.findAll('#add_wallet button').find(btn => btn.text().trim() === 'Add wallet')!
    await submitWizardBtn.trigger('click')
    await flushPromises()

    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Add stake wallet')
    expect(modalStore.targetLabel).toBe('tickr_owner')
    expect(modalStore.summaryLabel).toBe('Staged Keys')
    expect(modalStore.summaryValue).toBe('4 key files: payment.skey, payment.vkey, staking.skey, staking.vkey')

    // Wrong password keeps wizard mounted and staged key contents intact
    const failedCreate = modalStore.submitPassword('typo-pass')
    store.handleMessage({ type: 'createwalletentry', exception: { message: 'Invalid spending password!' } })
    await expect(failedCreate).resolves.toBe(false)
    await flushPromises()

    expect(wrapper.find('#add_wallet').exists()).toBe(true)
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.errorMessage).toBe('Invalid spending password! Your staged key files remain intact.')

    // Immediate retry dispatches full staged key material and closes wizard upon server confirmation
    const validCreate = modalStore.submitPassword('master-pass')
    expect(send).toHaveBeenLastCalledWith('/jormanager/createwalletentry', expect.objectContaining({
      name: 'tickr_owner',
      type: 'stake',
      paymentSKey: 'pay-skey-cbor',
      paymentVKey: 'pay-vkey-cbor',
      stakingSKey: 'stake-skey-cbor',
      stakingVKey: 'stake-vkey-cbor',
      spendingPassword: 'master-pass'
    }))
    store.handleMessage({ type: 'createwalletentry', data: 'Wallet created!' })
    await expect(validCreate).resolves.toBe(true)
    await flushPromises()

    expect(wrapper.find('#add_wallet').exists()).toBe(false)
    expect(modalStore.isVisible).toBe(false)
    wrapper.unmount()
  })

  it('aligns balance and reward action tracks across rows without injecting tooltip siblings into grid containers', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    vi.spyOn(store, 'fetchWalletItems').mockImplementation(() => {})

    const wrapper = mount(Wallet, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        components: { FontAwesomeIcon },
        directives: { 'b-tooltip': vBTooltip }
      }
    })

    store.handleMessage({
      type: 'wallet',
      data: [
        {
          id: 1,
          name: 'funds',
          type: 'payment',
          paymentAddress: 'addr_test1vq5l62qysq3j6u4jsw0u73e8teus5x36ghd04lv0vsvqvys9km6at',
          paymentAddr: 'addr_test1vq5l62qysq3j6u4jsw0u73e8teus5x36ghd04lv0vsvqvys9km6at',
          paymentAddrUtxoCount: 1,
          hasPaymentKeys: true,
          paymentAddrLovelace: '9997159471',
          stakingAddr: '',
          stakingAddrLovelace: '0',
          nativeAssetMap: {}
        },
        {
          id: 2,
          name: 'dojo_owner',
          type: 'stake',
          paymentAddress: 'addr_test1qz2c62qysq3j6u4jsw0u73e8teus5x36ghd04lv0vsvqvys9km6at',
          paymentAddr: 'addr_test1qz2c62qysq3j6u4jsw0u73e8teus5x36ghd04lv0vsvqvys9km6at',
          paymentAddrUtxoCount: 2,
          hasPaymentKeys: true,
          paymentAddrLovelace: '10000000000',
          stakingAddr: 'stake_test1uzqexxxxxxxxxxxxxxxxxxxxx',
          stakingAddrRegistered: true,
          stakingAddrLovelace: '0',
          nativeAssetMap: {}
        },
        {
          id: 3,
          name: 'pool_rewards',
          type: 'stake',
          paymentAddress: 'addr_test1qxyz62qysq3j6u4jsw0u73e8teus5x36ghd04lv0vsvqvys9km6at',
          paymentAddr: 'addr_test1qxyz62qysq3j6u4jsw0u73e8teus5x36ghd04lv0vsvqvys9km6at',
          paymentAddrUtxoCount: 1,
          hasPaymentKeys: false,
          paymentAddrLovelace: '5000000',
          stakingAddr: 'stake_test1uxyzxxxxxxxxxxxxxxxxxxxxx',
          stakingAddrRegistered: true,
          stakingAddrLovelace: '125500000',
          nativeAssetMap: {}
        }
      ]
    })
    await flushPromises()

    // Every row reserves the same 2-slot balance action track so decimal points and icons line up.
    const balanceRows = wrapper.findAll('.jm-balance-row')
    expect(balanceRows).toHaveLength(3)
    for (const row of balanceRows) {
      expect(row.classes()).toContain('jm-balance-row--has-actions')
      const actions = row.find('.jm-balance-actions')
      expect(actions.exists()).toBe(true)
      expect(actions.classes()).not.toContain('jm-balance-actions--single')
      // Tooltip hosts mount on document.body, never as flex/grid sibling spans inside .jm-balance-actions.
      expect(actions.element.querySelectorAll(':scope > span')).toHaveLength(0)
    }
    expect(balanceRows[0].findAll('.jm-balance-actions > button')).toHaveLength(1)
    expect(balanceRows[1].findAll('.jm-balance-actions > button')).toHaveLength(2)
    expect(balanceRows[1].find('[data-testid="defragment-utxos-btn"]').classes()).toContain('jm-balance-action-defrag')

    // Action tooltips render plain string text with zero leaked variant attributes on [role="tooltip"].
    balanceRows[1].find('[data-testid="defragment-utxos-btn"]').element.dispatchEvent(new Event('pointerenter'))
    await flushPromises()
    const tooltips = Array.from(document.querySelectorAll('[role="tooltip"]'))
    expect(tooltips.some(el => el.textContent?.trim() === 'Defragment UTxOs')).toBe(true)
    for (const tooltip of tooltips) {
      expect(tooltip.getAttribute('variant')).toBeNull()
    }

    // Every row reserves the same rewards action track when at least one wallet has claimable rewards.
    const rewardsRows = wrapper.findAll('.jm-rewards-row')
    expect(rewardsRows).toHaveLength(3)
    for (const row of rewardsRows) {
      expect(row.classes()).toContain('jm-rewards-row--has-actions')
      const actions = row.find('.jm-rewards-actions')
      expect(actions.exists()).toBe(true)
      expect(actions.element.querySelectorAll(':scope > span')).toHaveLength(0)
    }
    expect(rewardsRows[0].findAll('.jm-rewards-actions > *')).toHaveLength(0)
    expect(rewardsRows[1].findAll('.jm-rewards-actions > *')).toHaveLength(0)
    expect(rewardsRows[2].find('.jm-rewards-action-claim').exists()).toBe(true)
    expect(rewardsRows[2].find('.jm-rewards-action-select').exists()).toBe(true)

    // Filtering to Payment hides multi-UTxO and claimable rows, collapsing tracks cleanly.
    const paymentTab = wrapper.findAll('.jm-chip-btn').find(btn => btn.text().startsWith('Payment'))!
    await paymentTab.trigger('click')
    await flushPromises()

    expect(wrapper.findAll('.jm-balance-actions--single')).toHaveLength(1)
    expect(wrapper.findAll('.jm-rewards-actions')).toHaveLength(0)

    wrapper.unmount()
  })

  it('prompts for Encrypted Key Archive (jormanager_backup.tar.age), surfaces HTTP 401 and 500 inline in SpendingPasswordConfirmModal, and downloads Blob on 200', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = true
    vi.spyOn(store, 'fetchWalletItems').mockImplementation(() => {})
    const windowOpenSpy = vi.spyOn(window, 'open').mockImplementation(() => null)
    vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:wallet-backup')
    vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    let clickedDownloadName = ''
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      clickedDownloadName = this.download
    })

    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)

    const wrapper = mount(Wallet, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        components: { FontAwesomeIcon },
        directives: { 'b-tooltip': vBTooltip }
      }
    })
    const passwordModal = mount(SpendingPasswordConfirmModal, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        components: { FontAwesomeIcon }
      }
    })
    await flushPromises()

    const saveBackupBtn = wrapper.findAll('button').find(btn => btn.text().includes('Download backup'))!
    await saveBackupBtn.trigger('click')
    await flushPromises()

    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Download backup')
    expect(modalStore.targetLabel).toBe('Encrypted Key Archive (jormanager_backup.tar.age)')

    // 1. HTTP 401 keeps SpendingPasswordConfirmModal open and shows inline password error
    fetchMock.mockResolvedValueOnce(
      new Response(JSON.stringify({ code: 'INVALID_PASSWORD', message: 'Invalid spending password!' }), {
        status: 401,
        headers: { 'Content-Type': 'application/json' }
      })
    )
    await expect(modalStore.submitPassword('bad-password')).resolves.toBe(false)
    await flushPromises()
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.errorKind).toBe('password')
    expect(document.querySelector('[data-testid="spending-password-error"]')?.textContent).toContain('Invalid spending password!')

    // 2. HTTP 500 keeps SpendingPasswordConfirmModal open and shows inline server error
    fetchMock.mockResolvedValueOnce(
      new Response(JSON.stringify({ code: 'BACKUP_FAILED', message: 'Failed to generate key backup archive.' }), {
        status: 500,
        headers: { 'Content-Type': 'application/json' }
      })
    )
    await expect(modalStore.submitPassword('correct-password')).resolves.toBe(false)
    await flushPromises()
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.errorKind).toBe('server')
    expect(document.querySelector('[data-testid="spending-password-error"]')?.textContent).toContain('Failed to generate key backup archive.')

    // 3. HTTP 200 triggers jormanager_backup.tar.age Blob download and closes modal
    fetchMock.mockResolvedValueOnce(
      new Response(new Uint8Array([0x61, 0x67, 0x65]), {
        status: 200,
        headers: { 'Content-Type': 'application/octet-stream' }
      })
    )
    await expect(modalStore.submitPassword('correct-password')).resolves.toBe(true)
    await flushPromises()
    expect(clickedDownloadName).toBe('jormanager_backup.tar.age')
    expect(windowOpenSpy).not.toHaveBeenCalled()
    expect(modalStore.isVisible).toBe(false)

    passwordModal.unmount()
    wrapper.unmount()
  })

  it('shows syncing banner with block progress and supports per-wallet and sequential CLI fallback queries', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    store.stompClient = { connected: true } as typeof store.stompClient
    const sent: Array<{ endpoint: string; payload: unknown }> = []
    vi.spyOn(store, 'sendMessage').mockImplementation((endpoint, payload) => {
      sent.push({ endpoint, payload })
    })

    const wrapper = mount(Wallet, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        components: { FontAwesomeIcon },
        directives: { 'b-tooltip': vBTooltip }
      }
    })

    store.handleMessage({
      type: 'chainstatus',
      data: {
        networkKey: 'preprod-net',
        status: 'syncing',
        reason: 'Following adopted chain',
        observedTip: { slot: '142887496', hash: 'a'.repeat(64) },
        lastCompletePoint: { slot: '300000', hash: 'b'.repeat(64) },
        walletReady: false,
        generation: '1',
        syncedBlockHeight: 14939,
        observedTipHeight: 5588503,
        defaultNetwork: true
      }
    })
    store.handleMessage({
      type: 'wallet',
      data: [
        {
          id: 1,
          name: 'testfunds',
          type: 'payment',
          paymentAddr: 'addr_test1testfunds',
          hasPaymentKeys: true,
          paymentAddrUtxoCount: null,
          paymentAddrLovelace: null,
          stakingAddr: null,
          stakingAddrRegistered: null,
          stakingAddrLovelace: null,
          nativeAssetMap: null
        },
        {
          id: 2,
          name: 'pool_owner',
          type: 'stake',
          paymentAddr: 'addr_test1poolowner',
          hasPaymentKeys: true,
          paymentAddrUtxoCount: null,
          paymentAddrLovelace: null,
          stakingAddr: 'stake_test1poolowner',
          stakingAddrRegistered: null,
          stakingAddrLovelace: null,
          nativeAssetMap: null
        }
      ]
    })
    await flushPromises()

    const banner = wrapper.find('[data-testid="wallet-sync-banner"]')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain('Ledger Syncing')
    expect(banner.text()).toContain('0.27%')
    expect(banner.text()).toContain('14,939 / 5,588,503 blocks')
    expect(wrapper.find('[data-testid="wallet-query-all-cli-btn"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="query-wallet-cli-1"]').exists()).toBe(true)

    // 1. Trigger single-wallet CLI query
    await wrapper.find('[data-testid="query-wallet-cli-1"]').trigger('click')
    await flushPromises()
    const query1 = sent.find(call => call.endpoint === '/jormanager/wallet/query')
    expect(query1).toBeTruthy()
    const query1Payload = query1!.payload as { requestId: string; walletIds: number[] }
    expect(query1Payload.walletIds).toEqual([1])

    store.handleMessage({
      type: 'wallet_query',
      data: {
        requestId: query1Payload.requestId,
        items: [
          {
            id: 1,
            name: 'testfunds',
            type: 'payment',
            paymentAddr: 'addr_test1testfunds',
            hasPaymentKeys: true,
            paymentAddrUtxoCount: 1,
            paymentAddrLovelace: '50000000',
            stakingAddr: null,
            stakingAddrRegistered: false,
            stakingAddrLovelace: '0',
            nativeAssetMap: {}
          }
        ]
      }
    })
    await flushPromises()
    expect(wrapper.text()).toContain('₳50.000000')
    expect(wrapper.find('[data-testid="query-wallet-cli-1"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="query-wallet-cli-2"]').exists()).toBe(true)

    // 2. Trigger Query all balances (should only query remaining unsynced wallet #2)
    await wrapper.find('[data-testid="wallet-query-all-cli-btn"]').trigger('click')
    await flushPromises()
    const queryCalls = sent.filter(call => call.endpoint === '/jormanager/wallet/query')
    expect(queryCalls).toHaveLength(2)
    const query2Payload = queryCalls[1].payload as { requestId: string; walletIds: number[] }
    expect(query2Payload.walletIds).toEqual([2])
    expect(wrapper.find('[data-testid="wallet-stop-cli-batch-btn"]').exists()).toBe(true)

    store.handleMessage({
      type: 'wallet_query',
      data: {
        requestId: query2Payload.requestId,
        items: [
          {
            id: 2,
            name: 'pool_owner',
            type: 'stake',
            paymentAddr: 'addr_test1poolowner',
            hasPaymentKeys: true,
            paymentAddrUtxoCount: 1,
            paymentAddrLovelace: '12000000',
            stakingAddr: 'stake_test1poolowner',
            stakingAddrRegistered: true,
            stakingAddrLovelace: '3000000',
            nativeAssetMap: {}
          }
        ]
      }
    })
    await flushPromises()
    expect(wrapper.text()).toContain('₳12.000000')
    expect(wrapper.text()).toContain('₳3.000000')

    // 3. Once chainstatus flips walletReady=true, syncing banner disappears
    store.handleMessage({
      type: 'chainstatus',
      data: {
        networkKey: 'preprod-net',
        status: 'complete',
        reason: null,
        observedTip: { slot: '142887500', hash: 'c'.repeat(64) },
        lastCompletePoint: { slot: '142887500', hash: 'c'.repeat(64) },
        walletReady: true,
        generation: '1',
        syncedBlockHeight: 5588503,
        observedTipHeight: 5588503,
        defaultNetwork: true
      }
    })
    await flushPromises()
    expect(wrapper.find('[data-testid="wallet-sync-banner"]').exists()).toBe(false)

    wrapper.unmount()
  })
})
