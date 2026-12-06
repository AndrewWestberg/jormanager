import { afterEach, describe, it, expect, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { nextTick } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { createBootstrap } from 'bootstrap-vue-next'
import { library } from '@fortawesome/fontawesome-svg-core'
import { fas } from '@fortawesome/free-solid-svg-icons'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import SendAdaModal from '@/components/SendAdaModal.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'
import { emitter } from '@/composables/useEventBus'

library.add(fas)
afterEach(() => { document.body.innerHTML = ''; vi.restoreAllMocks() })

async function setup(claim = false) {
  const pinia = createPinia()
  setActivePinia(pinia)
  const store = useJorManagerStore()
  const modalStore = useSpendingPasswordModalStore()
  store.connected = true
  const source = { id: 1, name: 'Source', type: 'payment', paymentAddress: 'addr_source', paymentAddr: 'addr_source', hasPaymentKeys: true, stakingAddr: null, paymentAddrUtxoCount: 1, paymentAddrLovelace: '9007199254740999', stakingAddrRegistered: false, stakingAddrLovelace: '5000000', nativeAssetMap: { 'abcd.61': '9007199254740999' } }
  const destination = { ...source, id: 2, name: 'Destination', paymentAddress: 'addr_destination', paymentAddr: 'addr_destination', paymentAddrLovelace: '5000000', stakingAddrLovelace: '7000000', nativeAssetMap: {} }
  store.walletItems = [source, destination] as typeof store.walletItems
  const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})
  const wrapper = mount(SendAdaModal, { attachTo: document.body, global: { plugins: [pinia, createBootstrap()], components: { FontAwesomeIcon } } })
  emitter.emit('show-send-ada-modal', claim ? { walletItems: [source, destination], isClaim: true, isMultiClaim: true } : { walletItem: source, isClaim: false })
  await flushPromises()
  const modal = document.querySelector('#modal-send-ada') as HTMLElement
  const select = (index: number, value: string) => {
    const element = modal.querySelectorAll('select')[index] as HTMLSelectElement
    element.value = value
    element.dispatchEvent(new Event('change', { bubbles: true }))
  }
  const input = (element: HTMLInputElement, value: string) => {
    element.value = value
    element.dispatchEvent(new Event('input', { bubbles: true }))
  }
  const fee = (overrides: Record<string, unknown> = {}) => store.handleMessage({ type: 'calculatefee', data: { uuid: store.requestFeesUUID, txFee: '170000', tokenKeepFee: '0', tokenLocked: '0', tokenFees: ['0'], ...overrides } })
  const button = () => Array.from(modal.querySelectorAll('button')).find(item => item.textContent?.trim() === 'Send')!
  const confirmPassword = (password = 'secret') => modalStore.submitPassword(password)
  const cleanup = () => { wrapper.unmount() }
  return { store, modalStore, source, destination, send, modal, select, input, fee, button, confirmPassword, cleanup }
}

async function entry(ctx: { modal: HTMLElement; select: (index: number, value: string) => void; input: (element: HTMLInputElement, value: string) => void }, type: 'amount' | 'percent', value: string) {
  ctx.select(1, '2')
  ;(ctx.modal.querySelector(`input[value="${type}"]`) as HTMLInputElement).click()
  await nextTick()
  const input = ctx.modal.querySelector(type === 'amount' ? 'input[placeholder="e.g. 10.000000"]' : 'input[type="range"]') as HTMLInputElement
  ctx.input(input, value)
  await flushPromises()
}

describe('send form fees', () => {
  it('renders clean BootstrapVueNext DOM markup, end-aligned horizontal labels, blur-trimmed inputs, and coordinated accordions', async () => {
    const c = await setup()
    const validAddr = `addr1${'q'.repeat(53)}`

    // Card headers render semantic <header> tags with zero leaked BootstrapVue 2 attributes
    const entryHeader = c.modal.querySelector('header.card-header.p-0[role="tab"]')
    const metadataHeader = c.modal.querySelector('header.card-header.p-1[role="tab"]')
    expect(entryHeader).not.toBeNull()
    expect(metadataHeader).not.toBeNull()
    expect(c.modal.querySelector('[header-tag]')).toBeNull()
    expect(c.modal.querySelector('[block]')).toBeNull()
    expect(c.modal.querySelector('[accordion]')).toBeNull()
    expect(c.modal.querySelector('[trim]')).toBeNull()

    // Horizontal BFormGroup labels/legends use Bootstrap 5 .text-md-end rather than .text-md-right
    expect(c.modal.querySelectorAll('.text-md-end').length).toBeGreaterThanOrEqual(9)
    expect(c.modal.querySelectorAll('.text-md-right')).toHaveLength(0)

    // Entry and metadata accordions remain mutually exclusive without the removed accordion prop
    const entryCollapse = c.modal.querySelector('#accordion-0') as HTMLElement
    const metadataCollapse = c.modal.querySelector('#accordion-metadata') as HTMLElement
    expect(entryCollapse.style.display).not.toBe('none')
    expect(metadataCollapse.style.display).toBe('none')
    const flushCollapseFrame = async () => {
      await flushPromises()
      await new Promise<void>(resolve => requestAnimationFrame(() => resolve()))
      await flushPromises()
    }
    ;(metadataHeader!.querySelector('button') as HTMLButtonElement).click()
    await flushCollapseFrame()
    expect(metadataCollapse.style.display).not.toBe('none')
    expect(entryCollapse.style.display).toBe('none')
    ;(entryHeader!.querySelector('button') as HTMLButtonElement).click()
    await flushCollapseFrame()
    expect(entryCollapse.style.display).not.toBe('none')
    expect(metadataCollapse.style.display).toBe('none')

    // Destination address and amount BFormInput fields strip surrounding whitespace on blur
    ;(c.modal.querySelector('input[value="address"]') as HTMLInputElement).click()
    ;(c.modal.querySelector('input[value="amount"]') as HTMLInputElement).click()
    await nextTick()
    const addrInput = c.modal.querySelector('input[placeholder="e.g. addr1v805z8cn8z...xrrqj4t30l"]') as HTMLInputElement
    const amtInput = c.modal.querySelector('input[placeholder="e.g. 10.000000"]') as HTMLInputElement
    c.input(addrInput, `  ${validAddr}  `)
    addrInput.dispatchEvent(new Event('blur', { bubbles: true }))
    c.input(amtInput, '  12.5  ')
    amtInput.dispatchEvent(new Event('blur', { bubbles: true }))
    await flushPromises()

    expect(addrInput.value).toBe(validAddr)
    expect(amtInput.value).toBe('12.5')
    expect(c.send).toHaveBeenLastCalledWith('/jormanager/calculatefee', expect.objectContaining({
      toAccounts: [expect.objectContaining({ address: validAddr, amount: '12500000' })]
    }))
    c.cleanup()
  })

  it('gates a fixed exact amount on a matching fee and dispatches once with inline retry support', async () => {
    const c = await setup()
    const submit = vi.spyOn(c.store, 'submitTransaction')
    await entry(c, 'amount', '10')
    expect(c.send).toHaveBeenLastCalledWith('/jormanager/calculatefee', expect.objectContaining({ selectionMode: 'STANDARD' }))
    expect(c.button().disabled).toBe(true)
    c.fee({ uuid: 'old' })
    await nextTick()
    expect(c.button().disabled).toBe(true)
    c.fee()
    await nextTick()
    expect(c.modal.textContent).toContain('TxFee: ₳0.170000')
    c.button().click()
    await nextTick()
    expect(c.modalStore.isVisible).toBe(true)
    expect(c.modalStore.actionLabel).toBe('Send Transaction')
    expect(c.modalStore.targetLabel).toBe('Source → Destination')
    expect(c.modalStore.summaryValue).toBe('₳10.000000 • Fee ₳0.170000')
    const firstSubmit = c.confirmPassword()
    void c.confirmPassword()
    await nextTick()
    expect(submit).toHaveBeenCalledTimes(1)
    expect(submit).toHaveBeenCalledWith(expect.objectContaining({
      spendingPassword: 'secret', selectionMode: 'STANDARD', txFee: '170000',
      toAccounts: [expect.objectContaining({ amount: '10000000' })]
    }))
    c.store.handleMessage({ type: 'submittransaction', exception: { message: 'Invalid spending password!' } })
    await expect(firstSubmit).resolves.toBe(false)
    expect(c.store.toastError?.message).toBe('Invalid spending password!')
    expect(c.modalStore.isVisible).toBe(true)
    expect(c.modalStore.errorKind).toBe('password')

    const retrySubmit = c.confirmPassword('correct-secret')
    c.store.handleMessage({ type: 'submittransaction', data: 'Submitted' })
    await expect(retrySubmit).resolves.toBe(true)
    expect(submit).toHaveBeenCalledTimes(2)
    expect(c.modalStore.isVisible).toBe(false)
    c.cleanup()
  })

  it('calculates 100 percent exactly after fee and reserved asset change', async () => {
    const c = await setup()
    await entry(c, 'percent', '100')
    c.fee({ tokenKeepFee: '1500000', tokenLocked: '2000000', tokenFees: ['0'] })
    await nextTick()
    expect(c.modal.textContent).toContain('Available:')
    expect(c.modal.textContent).toContain('Remaining:')
    c.button().click()
    await nextTick()
    const pending = c.confirmPassword()
    expect(c.send).toHaveBeenCalledWith('/jormanager/submittransaction', expect.objectContaining({ toAccounts: [expect.objectContaining({ amount: '9007199251070999' })] }))
    c.store.handleMessage({ type: 'submittransaction', data: 'Submitted' })
    await pending
    c.cleanup()
  })

  it('sends exact asset units and reserves the destination minimum ADA', async () => {
    const c = await setup()
    c.select(0, 'abcd.61')
    await entry(c, 'percent', '100')
    c.fee({ tokenFees: ['1500000'], tokenKeepFee: '0' })
    await nextTick()
    c.button().click()
    await nextTick()
    expect(c.modalStore.summaryValue).toContain('1 token output • Fee ₳0.170000')
    const pending = c.confirmPassword()
    expect(c.send).toHaveBeenCalledWith('/jormanager/submittransaction', expect.objectContaining({ toAccounts: [expect.objectContaining({ amount: '9007199254740999' })] }))
    c.store.handleMessage({ type: 'submittransaction', data: 'Submitted' })
    await pending
    c.cleanup()
  })

  it('combines multi-claim rewards and identifies the selected fee payer', async () => {
    const c = await setup(true)
    await entry(c, 'percent', '100')
    expect(c.modal.querySelector('[data-testid="selection-mode-group"]')).toBeNull()
    c.fee()
    await nextTick()
    expect(c.modal.textContent).toContain('Fee payer')
    c.button().click()
    await nextTick()
    expect(c.modalStore.actionLabel).toBe('Claim Staking Rewards (Multi)')
    expect(c.modalStore.targetLabel).toBe('2 stake accounts → Destination')
    const pending = c.confirmPassword()
    expect(c.send).toHaveBeenCalledWith('/jormanager/submittransaction', expect.objectContaining({
      isClaim: true, selectionMode: 'STANDARD', fromIds: [1, 2], toAccounts: [expect.objectContaining({ amount: '12000000' })]
    }))
    c.store.handleMessage({ type: 'submittransaction', data: 'Submitted' })
    await pending
    c.cleanup()
  })

  it('replans on mode change, preserving the payment draft without submitting an old password prompt', async () => {
    const c = await setup()
    await entry(c, 'amount', '10')
    c.fee({ inputCount: 1, outputCount: 2, estimatedTxSize: 224 })
    await nextTick()
    expect(c.modal.querySelector('[data-testid="tx-plan-summary"]')?.textContent).toContain('1 input')
    c.button().click()
    await nextTick()
    expect(c.modalStore.isVisible).toBe(true)

    ;(c.modal.querySelector('input[value="DEFRAGMENT"]') as HTMLInputElement).click()
    await flushPromises()
    expect(c.modal.querySelector('[data-testid="tx-plan-summary"]')).toBeNull()
    expect(c.send).toHaveBeenLastCalledWith('/jormanager/calculatefee', expect.objectContaining({
      selectionMode: 'DEFRAGMENT',
      toAccounts: [expect.objectContaining({ account: 1, percent: 100 })]
    }))
    c.fee({ selectionMode: 'DEFRAGMENT' })
    await expect(c.confirmPassword()).resolves.toBe(false)
    expect(c.send).not.toHaveBeenCalledWith('/jormanager/submittransaction', expect.anything())

    ;(c.modal.querySelector('input[value="STANDARD"]') as HTMLInputElement).click()
    await flushPromises()
    expect(c.send).toHaveBeenLastCalledWith('/jormanager/calculatefee', expect.objectContaining({
      selectionMode: 'STANDARD',
      toAccounts: [expect.objectContaining({ account: 2, amount: '10000000', percent: null })]
    }))
    c.cleanup()
  })
})
