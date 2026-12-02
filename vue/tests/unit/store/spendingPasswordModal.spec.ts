import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises, mount } from '@vue/test-utils'
import { createBootstrap } from 'bootstrap-vue-next'
import { library } from '@fortawesome/fontawesome-svg-core'
import { fas } from '@fortawesome/free-solid-svg-icons'
import { FontAwesomeIcon } from '@fortawesome/vue-fontawesome'
import SpendingPasswordConfirmModal from '@/components/SpendingPasswordConfirmModal.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import {
  classifyAuthorizationError,
  useSpendingPasswordModalStore
} from '@/stores/spendingPasswordModal'

library.add(fas)

describe('classifyAuthorizationError', () => {
  it('classifies password errors by error code or message and normalizes punctuation with preserveNote', () => {
    expect(
      classifyAuthorizationError(
        Object.assign(new Error('Invalid spending password'), { code: 'INVALID_PASSWORD' }),
        'Your staged key files remain intact.'
      )
    ).toEqual({
      kind: 'password',
      message: 'Invalid spending password! Your staged key files remain intact.'
    })

    expect(
      classifyAuthorizationError(
        Object.assign(new Error('Bad credentials.'), { code: 'UNAUTHORIZED' }),
        ''
      )
    ).toEqual({
      kind: 'password',
      message: 'Bad credentials.'
    })

    expect(
      classifyAuthorizationError(new Error('Authorization required?'), 'Draft preserved.')
    ).toEqual({
      kind: 'password',
      message: 'Authorization required? Draft preserved.'
    })
  })

  it('classifies uncertain transport/timeout errors and selects duplicate-effect vs transport guidance', () => {
    const uncertainOutcome = classifyAuthorizationError(
      new Error('Disconnected; the operation outcome may be uncertain'),
      'Ignored preserve note'
    )
    expect(uncertainOutcome).toEqual({
      kind: 'uncertain',
      message:
        'Disconnected; the operation outcome may be uncertain. Verify node or wallet status before retrying to avoid duplicate effects.'
    })

    const transportDrop = classifyAuthorizationError(
      Object.assign(new Error('Request timed out!'), { code: 'TIMEOUT' }),
      ''
    )
    expect(transportDrop).toEqual({
      kind: 'uncertain',
      message:
        'Request timed out! Transport outcome could not be verified; check operation status before retrying.'
    })

    const codeOnlyUncertain = classifyAuthorizationError(
      Object.assign(new Error('Gateway closed'), { code: 'UNCERTAIN' }),
      ''
    )
    expect(codeOnlyUncertain.kind).toBe('uncertain')
    expect(codeOnlyUncertain.message).toContain('Gateway closed.')
  })

  it('classifies generic server errors, handles non-Error values, and avoids duplicating preserveNote', () => {
    expect(
      classifyAuthorizationError(new Error('Insufficient funds'), 'Draft transaction preserved.')
    ).toEqual({
      kind: 'server',
      message: 'Insufficient funds. Draft transaction preserved.'
    })

    expect(
      classifyAuthorizationError(
        new Error('Insufficient funds. Draft transaction preserved.'),
        'Draft transaction preserved.'
      )
    ).toEqual({
      kind: 'server',
      message: 'Insufficient funds. Draft transaction preserved.'
    })

    expect(classifyAuthorizationError('', '')).toEqual({
      kind: 'server',
      message: 'Operation failed'
    })

    expect(classifyAuthorizationError(new Error('   '), '')).toEqual({
      kind: 'server',
      message: 'Operation failed.'
    })
  })
})

describe('useSpendingPasswordModalStore', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  afterEach(() => {
    document.body.innerHTML = ''
    vi.restoreAllMocks()
  })

  it('populates default prompt metadata, supersedes prior non-busy prompts, and rejects prompts requested while busy', async () => {
    const modalStore = useSpendingPasswordModalStore()
    const firstAuthorize = vi.fn().mockResolvedValue(undefined)

    const firstPrompt = modalStore.requestConfirmation({
      action: 'first-action',
      actionLabel: 'First Action',
      targetLabel: 'target-1',
      summaryValue: 'First summary',
      onAuthorize: firstAuthorize
    })

    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.summaryLabel).toBe('Summary')
    expect(modalStore.summaryTone).toBe('cyan')
    expect(modalStore.subtitle).toBe('Authorizing cryptographic key storage & transaction signing.')
    expect(modalStore.preserveNote).toBe('')

    // Superseding an idle prompt resolves the previous caller with false
    let releaseSecond!: () => void
    const secondAuthorize = vi.fn(
      () =>
        new Promise<void>((resolve) => {
          releaseSecond = resolve
        })
    )
    const secondPrompt = modalStore.requestConfirmation({
      action: 'second-action',
      actionLabel: 'Second Action',
      targetLabel: 'target-2',
      summaryLabel: 'Staged Keys',
      summaryValue: '2 key files',
      summaryTone: 'emerald',
      subtitle: 'Custom subtitle',
      preserveNote: 'Keys preserved.',
      onAuthorize: secondAuthorize
    })

    await expect(firstPrompt).resolves.toBe(false)
    expect(modalStore.action).toBe('second-action')
    expect(modalStore.summaryLabel).toBe('Staged Keys')
    expect(modalStore.summaryTone).toBe('emerald')
    expect(modalStore.subtitle).toBe('Custom subtitle')

    // Start authorization so store becomes busy
    const submitPromise = modalStore.submitPassword('secret-passphrase')
    expect(modalStore.busy).toBe(true)

    // Requesting another confirmation while busy returns false without replacing active prompt
    const rejectedWhileBusy = await modalStore.requestConfirmation({
      action: 'intruder-action',
      actionLabel: 'Intruder',
      targetLabel: 'target-3',
      summaryValue: 'Ignored',
      onAuthorize: vi.fn().mockResolvedValue(undefined)
    })
    expect(rejectedWhileBusy).toBe(false)
    expect(modalStore.action).toBe('second-action')

    releaseSecond()
    await expect(submitPromise).resolves.toBe(true)
    await expect(secondPrompt).resolves.toBe(true)
    expect(modalStore.isVisible).toBe(false)
    expect(modalStore.busy).toBe(false)
  })

  it('enforces blank/whitespace/null validation inline and clears only validation errors on input', async () => {
    const modalStore = useSpendingPasswordModalStore()
    const onAuthorize = vi.fn().mockRejectedValueOnce(new Error('Invalid spending password'))

    // Submitting when hidden returns false immediately
    await expect(modalStore.submitPassword('secret')).resolves.toBe(false)

    const promptPromise = modalStore.requestConfirmation({
      action: 'rotate-kes',
      actionLabel: 'Rotate KES Keys',
      targetLabel: 'core-1',
      summaryValue: 'Period 42',
      onAuthorize
    })

    for (const invalidInput of ['', '   \t\n  ', null, undefined]) {
      const ok = await modalStore.submitPassword(invalidInput)
      expect(ok).toBe(false)
      expect(modalStore.errorKind).toBe('validation')
      expect(modalStore.errorMessage).toBe('Enter your spending password to continue.')
      expect(modalStore.attemptCount).toBe(0)
      expect(onAuthorize).not.toHaveBeenCalled()
    }

    // Typing clears validation error
    modalStore.clearValidationError()
    expect(modalStore.errorKind).toBeNull()
    expect(modalStore.errorMessage).toBeNull()

    // Non-validation error (e.g. password rejection) is NOT cleared by clearValidationError
    await expect(modalStore.submitPassword('wrong-pass')).resolves.toBe(false)
    expect(modalStore.errorKind).toBe('password')
    expect(modalStore.attemptCount).toBe(1)

    modalStore.clearValidationError()
    expect(modalStore.errorKind).toBe('password')
    expect(modalStore.errorMessage).toContain('Invalid spending password!')

    modalStore.cancel()
    await expect(promptPromise).resolves.toBe(false)
  })

  it('guards cancel, cancelIfAction, and handleHidden while busy and resolves cleanly once idle', async () => {
    const modalStore = useSpendingPasswordModalStore()
    let rejectInFlight!: (reason?: unknown) => void
    const onAuthorize = vi.fn(
      () =>
        new Promise<void>((_resolve, reject) => {
          rejectInFlight = reject
        })
    )

    const promptPromise = modalStore.requestConfirmation({
      action: 'delete-host',
      actionLabel: 'Delete Host',
      targetLabel: 'relay-1',
      summaryValue: 'Remove host record',
      onAuthorize
    })

    // Mismatched action is ignored by cancelIfAction
    modalStore.cancelIfAction('other-action')
    expect(modalStore.isVisible).toBe(true)

    // Start in-flight submission
    const pendingSubmit = modalStore.submitPassword('operator-secret')
    expect(modalStore.busy).toBe(true)

    // Duplicate submit, cancel, cancelIfAction, and handleHidden are blocked while busy
    await expect(modalStore.submitPassword('another-secret')).resolves.toBe(false)
    modalStore.cancel()
    modalStore.cancelIfAction('delete-host')
    modalStore.isVisible = false
    modalStore.handleHidden()
    expect(modalStore.isVisible).toBe(true)
    expect(onAuthorize).toHaveBeenCalledTimes(1)

    // Reject with transport disconnect -> busy clears, uncertain warning surfaces
    rejectInFlight(new Error('stompClient not connected'))
    await expect(pendingSubmit).resolves.toBe(false)
    expect(modalStore.busy).toBe(false)
    expect(modalStore.errorKind).toBe('uncertain')
    expect(modalStore.isVisible).toBe(true)

    // Matching cancelIfAction now cancels and resets state
    modalStore.cancelIfAction('delete-host')
    await expect(promptPromise).resolves.toBe(false)
    expect(modalStore.isVisible).toBe(false)
    expect(modalStore.action).toBe('')
    expect(modalStore.errorMessage).toBeNull()
  })

  it('resolves false on handleHidden when idle and never stores plaintext passwords in Pinia state or DOM after dispatch', async () => {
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

    const secret = 'UltraSecretSpendingPassphrase!2026'
    let inspectDuringAuthorize!: () => void
    const onAuthorize = vi.fn(
      () =>
        new Promise<void>((resolve) => {
          inspectDuringAuthorize = resolve
        })
    )

    const firstPrompt = modalStore.requestConfirmation({
      action: 'backup-keys',
      actionLabel: 'Download Backup',
      targetLabel: 'Workspace',
      summaryValue: 'Encrypted archive',
      onAuthorize
    })
    await flushPromises()

    // Toggle eye button to show plaintext, type password, and submit via Enter key
    const toggleBtn = document.getElementById('toggle-pwd') as HTMLButtonElement
    const pwdInput = document.getElementById('spending-password-input') as HTMLInputElement
    toggleBtn.click()
    await flushPromises()
    expect(pwdInput.type).toBe('text')

    pwdInput.value = secret
    pwdInput.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()

    pwdInput.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }))
    await flushPromises()

    // Immediately scrubbed from DOM input, visibility reset to password, and absent from store $state
    expect(pwdInput.value).toBe('')
    expect(pwdInput.type).toBe('password')
    expect(JSON.stringify(modalStore.$state)).not.toContain(secret)

    inspectDuringAuthorize()
    await expect(firstPrompt).resolves.toBe(true)
    expect(JSON.stringify(modalStore.$state)).not.toContain(secret)

    // Verify handleHidden cancels an idle prompt cleanly
    const secondPrompt = modalStore.requestConfirmation({
      action: 'backup-keys',
      actionLabel: 'Download Backup',
      targetLabel: 'Workspace',
      summaryValue: 'Encrypted archive',
      onAuthorize: vi.fn().mockResolvedValue(undefined)
    })
    await flushPromises()
    modalStore.handleHidden()
    await expect(secondPrompt).resolves.toBe(false)
    expect(modalStore.isVisible).toBe(false)

    wrapper.unmount()
  })
})
