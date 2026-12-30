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
  const wrapper = mount(SendAdaModal, { attachTo: document.body, global: { plugins: [pinia, createBootstrap()], directives: { 'b-tooltip': {} }, components: { FontAwesomeIcon } } })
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
  const button = () => Array.from(modal.querySelectorAll('button')).find(item => ['Send ADA', 'Claim rewards', 'Defragment UTxOs'].includes(item.textContent?.trim() ?? ''))!
  const confirmPassword = async (password = 'secret') => {
    const pwInput = modal.querySelector<HTMLInputElement>('#spending-password-input')!
    pwInput.value = password
    pwInput.dispatchEvent(new Event('input', { bubbles: true }))
    modal.querySelector<HTMLButtonElement>('#modal-confirm')!.click()
    await nextTick()
  }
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

    const headers = c.modal.querySelectorAll('header.card-header.p-0.jm-accordion-header')
    const entryHeader = headers[0] as HTMLElement | undefined
    const metadataHeader = headers[1] as HTMLElement | undefined
    expect(entryHeader).toBeDefined()
    expect(metadataHeader).toBeDefined()
    expect(c.modal.querySelector('[header-tag]')).toBeNull()
    expect(c.modal.querySelector('[block]')).toBeNull()
    expect(c.modal.querySelector('[accordion]')).toBeNull()
    expect(c.modal.querySelector('[trim]')).toBeNull()
    expect(c.modal.querySelector('[role="tab"]')).toBeNull()
    expect(c.modal.querySelector('header.card-header.p-1')).toBeNull()
    expect(c.modal.querySelectorAll('.is-valid')).toHaveLength(0)
    expect(c.modal.querySelectorAll('.is-invalid')).toHaveLength(0)

    const entryTrigger = entryHeader!.querySelector('button.jm-accordion-trigger') as HTMLButtonElement
    const metadataTrigger = metadataHeader!.querySelector('button.jm-accordion-trigger') as HTMLButtonElement
    expect(entryTrigger.getAttribute('aria-expanded')).toBe('true')
    expect(entryTrigger.getAttribute('aria-controls')).toBe('accordion-0')
    expect(metadataTrigger.getAttribute('aria-expanded')).toBe('false')
    expect(metadataTrigger.getAttribute('aria-controls')).toBe('accordion-metadata')

    expect(c.modal.querySelectorAll('.text-md-end').length).toBeGreaterThanOrEqual(9)
    expect(c.modal.querySelectorAll('.text-md-right')).toHaveLength(0)

    const entryCollapse = c.modal.querySelector('#accordion-0') as HTMLElement
    const metadataCollapse = c.modal.querySelector('#accordion-metadata') as HTMLElement
    expect(entryCollapse.style.display).not.toBe('none')
    expect(metadataCollapse.style.display).toBe('none')
    const flushCollapseFrame = async () => {
      await flushPromises()
      await new Promise<void>(resolve => requestAnimationFrame(() => resolve()))
      await flushPromises()
    }
    metadataTrigger.click()
    await flushCollapseFrame()
    expect(metadataCollapse.style.display).not.toBe('none')
    expect(entryCollapse.style.display).toBe('none')
    expect(metadataTrigger.getAttribute('aria-expanded')).toBe('true')
    expect(entryTrigger.getAttribute('aria-expanded')).toBe('false')
    entryTrigger.click()
    await flushCollapseFrame()
    expect(entryCollapse.style.display).not.toBe('none')
    expect(metadataCollapse.style.display).toBe('none')
    expect(entryTrigger.getAttribute('aria-expanded')).toBe('true')
    expect(metadataTrigger.getAttribute('aria-expanded')).toBe('false')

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
    expect(c.modal.querySelectorAll('.is-valid')).toHaveLength(0)
    expect(c.modal.querySelectorAll('.is-invalid')).toHaveLength(0)
    expect(entryTrigger.textContent).toContain('₳12.500000')
    expect(c.send).toHaveBeenLastCalledWith('/jormanager/calculatefee', expect.objectContaining({
      toAccounts: [expect.objectContaining({ address: validAddr, amount: '12500000' })]
    }))
    c.cleanup()
  })

  it('gates a fixed exact amount on a matching fee and dispatches once with inline spending-password step', async () => {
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
    expect(c.modal.textContent).toContain('₳0.170000')
    c.button().click()
    await nextTick()

    expect(c.modalStore.isVisible).toBe(false)
    expect(c.modal.querySelector('[data-testid="spending-password-step"]')).not.toBeNull()
    expect(c.modal.querySelector('[data-testid="spending-password-action"]')?.textContent?.trim()).toBe('Send ADA')
    expect(c.modal.querySelector('[data-testid="spending-password-target"]')?.textContent?.trim()).toBe('Source → Destination')
    expect(c.modal.querySelector('[data-testid="spending-password-detail"]')?.textContent?.trim()).toBe('₳10.000000, fee ₳0.170000')

    await c.confirmPassword()
    expect(submit).toHaveBeenCalledTimes(1)
    expect(submit).toHaveBeenCalledWith(expect.objectContaining({
      spendingPassword: 'secret', selectionMode: 'STANDARD', txFee: '170000',
      toAccounts: [expect.objectContaining({ amount: '10000000' })]
    }))
    c.store.handleMessage({ type: 'submittransaction', exception: { message: 'Invalid spending password!' } })
    await flushPromises()
    expect(c.store.toastError?.message).toBe('Invalid spending password!')
    expect(c.modal.querySelector('[data-testid="spending-password-step"]')).not.toBeNull()
    expect(c.modal.querySelector('[data-testid="spending-password-error"]')?.getAttribute('data-error-kind')).toBe('password')

    await c.confirmPassword('correct-secret')
    c.store.handleMessage({ type: 'submittransaction', data: 'Submitted' })
    await flushPromises()
    expect(submit).toHaveBeenCalledTimes(2)
    expect(c.modal.querySelector('[data-testid="spending-password-step"]')).toBeNull()
    c.cleanup()
  })

  it('calculates 100 percent exactly after fee and reserved asset change', async () => {
    const c = await setup()
    await entry(c, 'percent', '100')
    c.fee({ tokenKeepFee: '1500000', tokenLocked: '2000000', tokenFees: ['0'] })
    await nextTick()
    expect(c.modal.textContent).toContain('Available')
    expect(c.modal.textContent).toContain('Remaining')
    c.button().click()
    await nextTick()
    await c.confirmPassword()
    expect(c.send).toHaveBeenCalledWith('/jormanager/submittransaction', expect.objectContaining({ toAccounts: [expect.objectContaining({ amount: '9007199251070999' })] }))
    c.store.handleMessage({ type: 'submittransaction', data: 'Submitted' })
    await flushPromises()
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
    expect(c.modal.querySelector('[data-testid="spending-password-detail"]')?.textContent).toContain('1 token output, fee ₳0.170000')
    await c.confirmPassword()
    expect(c.send).toHaveBeenCalledWith('/jormanager/submittransaction', expect.objectContaining({ toAccounts: [expect.objectContaining({ amount: '9007199254740999' })] }))
    c.store.handleMessage({ type: 'submittransaction', data: 'Submitted' })
    await flushPromises()
    c.cleanup()
  })

  it('combines multi-claim rewards and identifies the selected fee payer', async () => {
    const c = await setup(true)
    await entry(c, 'percent', '100')
    expect(c.modal.querySelector('[data-testid="selection-mode-group"]')).toBeNull()
    c.fee()
    await nextTick()
    expect(c.modal.textContent).toContain('Fee payer')
    const headerSummary = c.modal.querySelector('.jm-accordion-trigger')?.textContent ?? ''
    expect(headerSummary).toContain('Destination')
    expect(headerSummary).toContain('100% (₳12.000000)')
    expect(headerSummary).toContain('Fee payer')
    expect(c.modal.querySelector('.jm-accordion-trigger.btn-success')).toBeNull()
    c.button().click()
    await nextTick()
    expect(c.modal.querySelector('[data-testid="spending-password-action"]')?.textContent?.trim()).toBe('Claim rewards')
    expect(c.modal.querySelector('[data-testid="spending-password-target"]')?.textContent?.trim()).toBe('2 stake accounts → Destination')
    await c.confirmPassword()
    expect(c.send).toHaveBeenCalledWith('/jormanager/submittransaction', expect.objectContaining({
      isClaim: true, selectionMode: 'STANDARD', fromIds: [1, 2], toAccounts: [expect.objectContaining({ amount: '12000000' })]
    }))
    c.store.handleMessage({ type: 'submittransaction', data: 'Submitted' })
    await flushPromises()
    c.cleanup()
  })

  it('replans on mode change, preserving the payment draft without submitting a stale authorization', async () => {
    const c = await setup()
    await entry(c, 'amount', '10')
    c.fee({ inputCount: 1, outputCount: 2, estimatedTxSize: 224 })
    await nextTick()
    expect(c.modal.querySelector('[data-testid="tx-plan-summary"]')?.textContent).toContain('1 input')
    c.button().click()
    await nextTick()
    expect(c.modal.querySelector('[data-testid="spending-password-step"]')).not.toBeNull()

    // Go back from inline auth step and switch to DEFRAGMENT
    c.modal.querySelector<HTMLButtonElement>('#modal-cancel')!.click()
    await flushPromises()
    ;(c.modal.querySelector('input[value="DEFRAGMENT"]') as HTMLInputElement).click()
    await flushPromises()
    expect(c.modal.querySelector('[data-testid="tx-plan-summary"]')).toBeNull()
    expect(c.send).toHaveBeenLastCalledWith('/jormanager/calculatefee', expect.objectContaining({
      selectionMode: 'DEFRAGMENT',
      toAccounts: [expect.objectContaining({ account: 1, percent: 100 })]
    }))
    c.fee({ selectionMode: 'DEFRAGMENT' })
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
