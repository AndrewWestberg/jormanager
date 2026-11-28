import { afterEach, describe, expect, it, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createBootstrap, vBTooltip } from 'bootstrap-vue-next'
import { library } from '@fortawesome/fontawesome-svg-core'
import { fas } from '@fortawesome/free-solid-svg-icons'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import Wallet from '@/views/Wallet.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { emitter } from '@/composables/useEventBus'

library.add(fas)
afterEach(() => { document.body.innerHTML = ''; vi.restoreAllMocks() })

describe('wallet', () => {
  it('shows one exact balance and sends registration through the password prompt', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})
    const prompt = vi.fn()
    emitter.on('show-spending-password-modal', prompt)
    const wrapper = mount(Wallet, { attachTo: document.body, global: { plugins: [pinia, createBootstrap()], components: { FontAwesomeIcon }, directives: { 'b-tooltip': vBTooltip } } })
    store.handleMessage({ type: 'wallet', data: [{ id: 1, name: 'Stake', type: 'stake', paymentAddress: 'addr', paymentAddr: 'addr', stakingAddr: 'stake', hasPaymentKeys: true, paymentAddrLovelace: '9007199254740993', stakingAddrLovelace: '1000000', stakingAddrRegistered: false, nativeAssetMap: {} }] })
    await flushPromises()
    expect(wrapper.text()).toContain('₳9007199254.740993')
    expect(wrapper.text()).toContain('Balance')
    expect(wrapper.text()).not.toContain('On-chain balance')
    expect(wrapper.text()).not.toContain('Available to spend')
    expect(wrapper.text()).not.toContain('Delegate')
    wrapper.find('[data-icon="unlink"]').trigger('click')
    await flushPromises()
    const modal = document.querySelector('#modal-staking-address')!
    const select = modal.querySelector('select')!
    select.value = '1'
    select.dispatchEvent(new Event('change', { bubbles: true }))
    await flushPromises()
    Array.from(modal.querySelectorAll('button')).find(button => button.textContent?.trim() === 'Submit')!.click()
    await flushPromises()
    expect(prompt).toHaveBeenCalledWith({ action: 'submit-wallet-stake' })
    emitter.emit('confirm-spending-password-with-action', { action: 'submit-wallet-stake', password: 'secret', originalData: null })
    expect(send).toHaveBeenCalledWith('/jormanager/updatestakingaddress', { id: 1, stakingFeesAccount: 1, isRegistration: true, spendingPassword: 'secret' })
    store.handleMessage({ type: 'updatestakingaddress', exception: { message: 'Rejected' } })
    expect(store.toastError?.message).toBe('Rejected')
    expect(store.stakingSubmitting).toBe(false)
    emitter.off('show-spending-password-modal', prompt)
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
})
