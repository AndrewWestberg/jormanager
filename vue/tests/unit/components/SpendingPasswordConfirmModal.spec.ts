import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createBootstrap } from 'bootstrap-vue-next'
import { library } from '@fortawesome/fontawesome-svg-core'
import { fas } from '@fortawesome/free-solid-svg-icons'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import SpendingPasswordConfirmModal from '@/components/SpendingPasswordConfirmModal.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'

library.add(fas)

afterEach(() => {
  document.body.innerHTML = ''
  vi.restoreAllMocks()
})

function mountModal() {
  const pinia = createPinia()
  setActivePinia(pinia)
  const store = useJorManagerStore()
  store.connected = true
  const modalStore = useSpendingPasswordModalStore()
  const wrapper = mount(SpendingPasswordConfirmModal, {
    attachTo: document.body,
    global: {
      plugins: [pinia, createBootstrap()],
      components: { FontAwesomeIcon }
    }
  })
  return { wrapper, modalStore }
}

describe('SpendingPasswordConfirmModal & useSpendingPasswordModalStore', () => {
  it('renders action, target, and consequence summary and blocks blank submissions inline', async () => {
    const { wrapper, modalStore } = mountModal()
    const onAuthorize = vi.fn().mockResolvedValue(undefined)

    const confirmationPromise = modalStore.requestConfirmation({
      action: 'create-wallet',
      actionLabel: 'Create Stake Wallet',
      targetLabel: 'tickr_owner',
      summaryValue: '4 key files staged (payment.skey, payment.vkey, stake.skey, stake.vkey)',
      summaryTone: 'emerald',
      preserveNote: 'Your staged key files remain intact.',
      onAuthorize
    })
    await flushPromises()

    expect(document.querySelector('[data-testid="spending-password-action"]')?.textContent?.trim()).toBe('Create Stake Wallet')
    expect(document.querySelector('[data-testid="spending-password-target"]')?.textContent?.trim()).toBe('tickr_owner')
    expect(document.querySelector('[data-testid="spending-password-detail"]')?.textContent).toContain(
      '4 key files staged (payment.skey, payment.vkey, stake.skey, stake.vkey)'
    )

    const confirmBtn = document.getElementById('modal-confirm') as HTMLButtonElement
    confirmBtn.click()
    await flushPromises()

    expect(onAuthorize).not.toHaveBeenCalled()
    expect(modalStore.isVisible).toBe(true)
    const alert = document.querySelector('[data-testid="spending-password-error"]') as HTMLElement
    expect(alert).not.toBeNull()
    expect(alert.getAttribute('data-error-kind')).toBe('validation')
    expect(alert.textContent).toContain('Enter your spending password to continue.')

    const cancelBtn = document.getElementById('modal-cancel') as HTMLButtonElement
    cancelBtn.click()
    await flushPromises()
    await expect(confirmationPromise).resolves.toBe(false)

    wrapper.unmount()
  })

  it('clears password on dispatch, disables controls while busy, shows inline password error, and succeeds on retry', async () => {
    const { wrapper, modalStore } = mountModal()
    let rejectFirst!: (reason?: unknown) => void
    const onAuthorize = vi
      .fn<(password: string) => Promise<void>>()
      .mockImplementationOnce(
        () =>
          new Promise<void>((_resolve, reject) => {
            rejectFirst = reject
          })
      )
      .mockResolvedValueOnce(undefined)

    const confirmationPromise = modalStore.requestConfirmation({
      action: 'create-wallet',
      actionLabel: 'Create Stake Wallet',
      targetLabel: 'tickr_owner',
      summaryValue: '4 key files staged (payment.skey, payment.vkey, stake.skey, stake.vkey)',
      summaryTone: 'emerald',
      preserveNote: 'Your staged key files remain intact.',
      onAuthorize
    })
    await flushPromises()

    const pwdInput = document.getElementById('spending-password-input') as HTMLInputElement
    pwdInput.value = 'wrong-pass'
    pwdInput.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()

    const confirmBtn = document.getElementById('modal-confirm') as HTMLButtonElement
    const cancelBtn = document.getElementById('modal-cancel') as HTMLButtonElement
    confirmBtn.click()
    await flushPromises()

    // Password input is wiped immediately upon request dispatch and controls are disabled while busy
    expect(pwdInput.value).toBe('')
    expect(modalStore.busy).toBe(true)
    expect(confirmBtn.disabled).toBe(true)
    expect(cancelBtn.disabled).toBe(true)
    expect(pwdInput.disabled).toBe(true)
    expect(onAuthorize).toHaveBeenCalledWith('wrong-pass')

    rejectFirst(new Error('Invalid spending password!'))
    await flushPromises()

    expect(modalStore.busy).toBe(false)
    expect(modalStore.isVisible).toBe(true)
    const alert = document.querySelector('[data-testid="spending-password-error"]') as HTMLElement
    expect(alert.getAttribute('data-error-kind')).toBe('password')
    expect(alert.textContent).toContain('Invalid spending password! Your staged key files remain intact.')

    // Retry immediately with valid password
    pwdInput.value = 'correct-pass'
    pwdInput.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()
    confirmBtn.click()
    await flushPromises()

    expect(onAuthorize).toHaveBeenCalledTimes(2)
    expect(onAuthorize).toHaveBeenLastCalledWith('correct-pass')
    await expect(confirmationPromise).resolves.toBe(true)
    expect(modalStore.isVisible).toBe(false)

    wrapper.unmount()
  })

  it('distinguishes uncertain transport disconnect/timeout outcomes from definite password rejections', async () => {
    const { wrapper, modalStore } = mountModal()
    const onAuthorize = vi.fn().mockRejectedValue(new Error('Disconnected before receiving response'))

    const confirmationPromise = modalStore.requestConfirmation({
      action: 'submit-wallet-send',
      actionLabel: 'Send Transaction',
      targetLabel: 'Source → Destination',
      summaryValue: '₳10.000000 • Fee ₳0.170000',
      summaryTone: 'cyan',
      onAuthorize
    })
    await flushPromises()

    const pwdInput = document.getElementById('spending-password-input') as HTMLInputElement
    pwdInput.value = 'operator-pass'
    pwdInput.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()

    const confirmBtn = document.getElementById('modal-confirm') as HTMLButtonElement
    confirmBtn.click()
    await flushPromises()

    const alert = document.querySelector('[data-testid="spending-password-error"]') as HTMLElement
    expect(alert.getAttribute('data-error-kind')).toBe('uncertain')
    expect(alert.textContent).toContain('Outcome Uncertain')
    expect(alert.textContent).toContain('Transport outcome could not be verified')

    modalStore.cancel()
    await expect(confirmationPromise).resolves.toBe(false)
    wrapper.unmount()
  })
})
