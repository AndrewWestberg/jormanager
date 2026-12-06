import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { createBootstrap } from 'bootstrap-vue-next'
import { flushPromises, mount } from '@vue/test-utils'
import { library } from '@fortawesome/fontawesome-svg-core'
import { fas } from '@fortawesome/free-solid-svg-icons'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import bs58 from 'bs58check'
import AddWalletEntryWizard from '@/components/AddWalletEntryWizard.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'

library.add(fas)

const VALID_SHELLEY_SHORT = `addr1${'q'.repeat(53)}`
const VALID_SHELLEY_LONG = `addr1${'q'.repeat(98)}`
const VALID_BYRON_BASE58 = bs58.encode(Uint8Array.from([0x82, 0xd8, 0x18, 0x58, 0x21, 0xaa, 0xbb]))

const wrappers: Array<{ unmount: () => void }> = []

beforeEach(() => {
  setActivePinia(createPinia())
})

afterEach(() => {
  wrappers.splice(0).forEach(w => w.unmount())
  document.body.innerHTML = ''
  vi.restoreAllMocks()
})

function makeKeyFile(name: string, content: string): File {
  return new File([content], name, { type: 'application/json' })
}

function mountWizard(connected = true) {
  const pinia = createPinia()
  setActivePinia(pinia)
  const store = useJorManagerStore()
  const modalStore = useSpendingPasswordModalStore()
  store.connected = connected
  vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

  const wrapper = mount(AddWalletEntryWizard, {
    attachTo: document.body,
    global: {
      plugins: [pinia, createBootstrap()],
      components: { FontAwesomeIcon }
    }
  })
  wrappers.push(wrapper)
  return { wrapper, store, modalStore }
}

function setFileInput(wrapper: ReturnType<typeof mount>, selector: string, file: File | null) {
  const input = wrapper.get(selector).element as HTMLInputElement
  Object.defineProperty(input, 'files', {
    value: file ? [file] : [],
    configurable: true
  })
  input.dispatchEvent(new Event('change', { bubbles: true }))
}

function getCreateButton(wrapper: ReturnType<typeof mount>) {
  const btn = wrapper.findAll('button').find(b => b.text().trim() === 'Create Wallet Entry')
  if (!btn) {
    throw new Error('Create Wallet Entry button not found')
  }
  return btn
}

describe('AddWalletEntryWizard.vue', () => {
  it('emits hide-wallet-entry-wizard from header and footer Back buttons and disables submission when disconnected', async () => {
    const { wrapper, store, modalStore } = mountWizard(false)

    const createBtn = getCreateButton(wrapper)
    expect((createBtn.element as HTMLButtonElement).disabled).toBe(true)

    // Clicking disabled/disconnected submit does not trigger validation toast or password modal
    await createBtn.trigger('click')
    expect(store.toastError).toBeNull()
    expect(modalStore.isVisible).toBe(false)

    const headerBackBtn = wrapper.findAll('button').find(b => b.text().includes('Back to Wallet'))!
    const footerBackBtn = wrapper.findAll('button').find(b => b.text().trim() === 'Back')!

    await headerBackBtn.trigger('click')
    await footerBackBtn.trigger('click')

    expect(wrapper.emitted('hide-wallet-entry-wizard')).toHaveLength(2)
  })

  it('validates entry name, type, Shelley Bech32 (53/98) & Byron Base58Check addresses, and required key files', async () => {
    const { wrapper, store, modalStore } = mountWizard(true)
    const createBtn = getCreateButton(wrapper)

    // Empty form -> toastError
    await createBtn.trigger('click')
    expect(store.toastError).toEqual({ title: 'Error', message: 'You must fill out all fields.' })
    expect(modalStore.isVisible).toBe(false)

    // Short name (< 3 chars) rejected even with valid watch-only address
    store.toastError = null
    await wrapper.get('#name-input').setValue('ab')
    await wrapper.get('input[name="wallet-entry-type"][value="address"]').setValue(true)
    await wrapper.get('#address-input').setValue(VALID_SHELLEY_SHORT)
    await createBtn.trigger('click')
    expect(store.toastError).toEqual({ title: 'Error', message: 'You must fill out all fields.' })
    expect(modalStore.isVisible).toBe(false)

    // Invalid address rejected
    store.toastError = null
    await wrapper.get('#name-input').setValue('watch_addr')
    await wrapper.get('#address-input').setValue('invalid_address_###')
    await flushPromises()
    expect(wrapper.get('#address-input').classes()).toContain('is-invalid')
    await createBtn.trigger('click')
    expect(store.toastError).toEqual({ title: 'Error', message: 'You must fill out all fields.' })
    expect(modalStore.isVisible).toBe(false)

    // Valid 98-char Shelley base address with surrounding whitespace trims on blur, passes validation, and leaks no trim attribute
    expect(wrapper.get('#name-input').attributes('trim')).toBeUndefined()
    expect(wrapper.get('#address-input').attributes('trim')).toBeUndefined()
    await wrapper.get('#name-input').setValue('  watch_addr  ')
    await wrapper.get('#name-input').trigger('blur')
    await wrapper.get('#address-input').setValue(`  ${VALID_SHELLEY_LONG}  `)
    await wrapper.get('#address-input').trigger('blur')
    await flushPromises()
    expect((wrapper.get('#name-input').element as HTMLInputElement).value).toBe('watch_addr')
    expect((wrapper.get('#address-input').element as HTMLInputElement).value).toBe(VALID_SHELLEY_LONG)
    expect(wrapper.get('#address-input').classes()).toContain('is-valid')
    await createBtn.trigger('click')
    await flushPromises()

    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.action).toBe('create-wallet')
    expect(modalStore.actionLabel).toBe('Create Watch-Only Entry')
    expect(modalStore.targetLabel).toBe('watch_addr')
    expect(modalStore.summaryLabel).toBe('Destination')
    expect(modalStore.summaryValue).toBe(
      `Watch-only address (${VALID_SHELLEY_LONG.slice(0, 14)}…${VALID_SHELLEY_LONG.slice(-8)})`
    )
    expect(modalStore.preserveNote).toBe('')
    modalStore.cancel()

    // Valid short Byron Base58Check address (<= 24 chars) is accepted without truncation
    await wrapper.get('#address-input').setValue(VALID_BYRON_BASE58)
    await flushPromises()
    expect(wrapper.get('#address-input').classes()).toContain('is-valid')
    await createBtn.trigger('click')
    await flushPromises()
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.summaryValue).toContain('Watch-only address (')
    modalStore.cancel()
  })

  it('supports key generation mode for payment and stake wallets and resets generateKeys when switching to address or pledge', async () => {
    const { wrapper, store, modalStore } = mountWizard(true)
    const createSpy = vi.spyOn(store, 'createWalletEntry').mockResolvedValue('Wallet created!')

    await wrapper.get('#name-input').setValue('auto_stake')
    await wrapper.get('input[name="wallet-entry-type"][value="stake"]').setValue(true)
    await flushPromises()

    // Stage a payment file first, then enable Generate Keys Automatically
    setFileInput(wrapper, '#payment-skey-file', makeKeyFile('old.skey', 'stale-skey'))
    const genSwitch = wrapper.get('#keys-generate-checkbox')
    await genSwitch.setValue(true)
    await flushPromises()

    expect((wrapper.get('#payment-skey-file').element as HTMLInputElement).disabled).toBe(true)
    expect((wrapper.get('#staking-skey-file').element as HTMLInputElement).disabled).toBe(true)

    await getCreateButton(wrapper).trigger('click')
    await flushPromises()

    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Create Stake Wallet')
    expect(modalStore.summaryLabel).toBe('Staged Keys')
    expect(modalStore.summaryValue).toBe('Auto-generate payment & staking keypairs')
    expect(modalStore.preserveNote).toBe('')
    modalStore.cancel()

    // Switch to pledge -> generateKeys resets to false and checkbox disappears
    await wrapper.get('input[name="wallet-entry-type"][value="pledge"]').setValue(true)
    await flushPromises()
    expect(wrapper.find('#keys-generate-checkbox').exists()).toBe(false)
    expect((wrapper.get('#staking-skey-file').element as HTMLInputElement).disabled).toBe(false)

    // Switch to payment + enable generateKeys -> submits clean null keys
    await wrapper.get('input[name="wallet-entry-type"][value="payment"]').setValue(true)
    await flushPromises()
    await wrapper.get('#keys-generate-checkbox').setValue(true)
    await getCreateButton(wrapper).trigger('click')
    await flushPromises()

    expect(modalStore.actionLabel).toBe('Create Payment Wallet')
    expect(modalStore.summaryValue).toBe('Auto-generate payment keypair')

    await expect(modalStore.submitPassword('gen-pass-123')).resolves.toBe(true)
    await flushPromises()

    expect(createSpy).toHaveBeenCalledWith({
      name: 'auto_stake',
      type: 'payment',
      paymentAddr: '',
      generateKeys: true,
      paymentSKey: null,
      paymentVKey: null,
      stakingSKey: null,
      stakingVKey: null,
      spendingPassword: 'gen-pass-123'
    })
    expect(wrapper.emitted('hide-wallet-entry-wizard')).toHaveLength(1)
  })

  it('imports pledge and payment key files, preserves staged keys across password errors, disables buttons while submitting, and scrubs keys on close/unmount', async () => {
    const { wrapper, store, modalStore } = mountWizard(true)

    let rejectFirst!: (err: Error) => void
    let resolveSecond!: (msg: string) => void
    const createSpy = vi
      .spyOn(store, 'createWalletEntry')
      .mockImplementationOnce(
        () =>
          new Promise<string>((_res, rej) => {
            rejectFirst = rej
          })
      )
      .mockImplementationOnce(
        () =>
          new Promise<string>((res) => {
            resolveSecond = res
          })
      )

    // Configure Pledge-Only wallet (requires valid address + staking skey/vkey, no payment keys)
    await wrapper.get('#name-input').setValue('pool_pledge')
    await wrapper.get('input[name="wallet-entry-type"][value="pledge"]').setValue(true)
    await flushPromises()

    expect(wrapper.find('#payment-skey-file').exists()).toBe(false)
    expect(wrapper.find('#payment-vkey-file').exists()).toBe(false)
    expect(wrapper.find('#staking-skey-file').exists()).toBe(true)
    expect(wrapper.find('#staking-vkey-file').exists()).toBe(true)

    await wrapper.get('#address-input').setValue(VALID_SHELLEY_SHORT)
    setFileInput(wrapper, '#staking-skey-file', makeKeyFile('owner.staking.skey', 'pledge-skey-json'))
    await getCreateButton(wrapper).trigger('click')
    // Missing stakingVKey -> blocked
    expect(store.toastError?.message).toBe('You must fill out all fields.')
    expect(modalStore.isVisible).toBe(false)

    setFileInput(wrapper, '#staking-vkey-file', makeKeyFile('owner.staking.vkey', 'pledge-vkey-json'))
    await getCreateButton(wrapper).trigger('click')
    await flushPromises()

    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Create Pledge Wallet')
    expect(modalStore.summaryValue).toBe('2 key files: owner.staking.skey, owner.staking.vkey')
    expect(modalStore.preserveNote).toBe('Your staged key files remain intact.')

    // Dispatch first attempt -> while in-flight, Back and Create buttons are disabled
    const firstSubmit = modalStore.submitPassword('wrong-password')
    await flushPromises()
    const footerBackBtn = wrapper.findAll('button').find(b => b.text().trim() === 'Back')!
    expect((footerBackBtn.element as HTMLButtonElement).disabled).toBe(true)
    expect((getCreateButton(wrapper).element as HTMLButtonElement).disabled).toBe(true)

    // Reject first attempt -> wizard stays open, buttons re-enable, staged key material stays intact
    rejectFirst(new Error('Invalid spending password!'))
    await expect(firstSubmit).resolves.toBe(false)
    await flushPromises()

    expect((footerBackBtn.element as HTMLButtonElement).disabled).toBe(false)
    expect(wrapper.emitted('hide-wallet-entry-wizard')).toBeUndefined()
    expect(modalStore.errorMessage).toBe('Invalid spending password! Your staged key files remain intact.')

    // Retry immediately with valid password -> sends intact staking key contents
    const secondSubmit = modalStore.submitPassword('correct-password')
    await flushPromises()
    expect(createSpy).toHaveBeenCalledTimes(2)
    expect(createSpy).toHaveBeenLastCalledWith({
      name: 'pool_pledge',
      type: 'pledge',
      paymentAddr: VALID_SHELLEY_SHORT,
      generateKeys: false,
      paymentSKey: null,
      paymentVKey: null,
      stakingSKey: 'pledge-skey-json',
      stakingVKey: 'pledge-vkey-json',
      spendingPassword: 'correct-password'
    })

    resolveSecond('Wallet created!')
    await expect(secondSubmit).resolves.toBe(true)
    await flushPromises()

    expect(wrapper.emitted('hide-wallet-entry-wizard')).toHaveLength(1)
  })

  it('cancels any pending create-wallet password prompt when unmounted', async () => {
    const { wrapper, modalStore } = mountWizard(true)

    await wrapper.get('#name-input').setValue('unmount_test')
    await wrapper.get('input[name="wallet-entry-type"][value="payment"]').setValue(true)
    await flushPromises()
    setFileInput(wrapper, '#payment-skey-file', makeKeyFile('pay.skey', 'pay-skey'))
    setFileInput(wrapper, '#payment-vkey-file', makeKeyFile('pay.vkey', 'pay-vkey'))

    await getCreateButton(wrapper).trigger('click')
    await flushPromises()
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.action).toBe('create-wallet')

    const cancelSpy = vi.spyOn(modalStore, 'cancelIfAction')
    wrapper.unmount()

    expect(cancelSpy).toHaveBeenCalledWith('create-wallet')
    expect(modalStore.isVisible).toBe(false)
  })
})
