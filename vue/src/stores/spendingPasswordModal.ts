import { defineStore } from 'pinia'

export type SpendingPasswordSummaryTone = 'emerald' | 'cyan' | 'amber' | 'rose' | 'slate'
export type SpendingPasswordErrorKind = 'validation' | 'password' | 'uncertain' | 'server'

export interface SpendingPasswordPromptOptions {
  action: string
  actionLabel: string
  targetLabel: string
  summaryLabel?: string
  summaryValue: string
  summaryTone?: SpendingPasswordSummaryTone
  subtitle?: string
  preserveNote?: string
  onAuthorize: (password: string) => Promise<unknown>
}

interface ActivePromptRuntime {
  onAuthorize: (password: string) => Promise<unknown>
  resolvePrompt: (confirmed: boolean) => void
}

export interface SpendingPasswordModalState {
  isVisible: boolean
  busy: boolean
  action: string
  actionLabel: string
  targetLabel: string
  summaryLabel: string
  summaryValue: string
  summaryTone: SpendingPasswordSummaryTone
  subtitle: string
  preserveNote: string
  errorMessage: string | null
  errorKind: SpendingPasswordErrorKind | null
  attemptCount: number
}

const DEFAULT_SUBTITLE = 'Authorizing cryptographic key storage & transaction signing.'

const runtimeMap = new WeakMap<object, ActivePromptRuntime | null>()

export function classifyAuthorizationError(
  error: unknown,
  preserveNote: string
): { kind: SpendingPasswordErrorKind; message: string } {
  const rawMessage = error instanceof Error ? error.message : String(error || 'Operation failed')
  const code = error && typeof error === 'object' && 'code' in error && typeof (error as { code?: unknown }).code === 'string'
    ? (error as { code: string }).code
    : undefined

  if (
    code === 'UNAUTHORIZED' ||
    code === 'INVALID_PASSWORD' ||
    code === 'AUTHORIZATION_REQUIRED' ||
    /invalid spending password|authorization required/i.test(rawMessage)
  ) {
    const normalized = /[.!?]$/.test(rawMessage.trim()) ? rawMessage.trim() : `${rawMessage.trim()}!`
    return {
      kind: 'password',
      message: preserveNote ? `${normalized} ${preserveNote}` : normalized
    }
  }

  if (
    code === 'UNCERTAIN' ||
    code === 'TIMEOUT' ||
    /uncertain|disconnected|no response|connection lost|^lost$|timed?\s*out|stompclient not connected|not connected to the server/i.test(rawMessage)
  ) {
    const detail = rawMessage.trim()
    const guidance = /uncertain/i.test(detail)
      ? 'Verify node or wallet status before retrying to avoid duplicate effects.'
      : 'Transport outcome could not be verified; check operation status before retrying.'
    return {
      kind: 'uncertain',
      message: `${detail}${/[.!?]$/.test(detail) ? '' : '.'} ${guidance}`
    }
  }

  const trimmed = rawMessage.trim() || 'Operation failed.'
  return {
    kind: 'server',
    message: preserveNote && !trimmed.includes(preserveNote)
      ? `${trimmed}${/[.!?]$/.test(trimmed) ? '' : '.'} ${preserveNote}`
      : trimmed
  }
}

function dispatchAuthorize(
  authorize: (password: string) => Promise<unknown>,
  password: string
): Promise<unknown> {
  return authorize(password)
}

export const useSpendingPasswordModalStore = defineStore('spendingPasswordModal', {
  state: (): SpendingPasswordModalState => ({
    isVisible: false,
    busy: false,
    action: '',
    actionLabel: '',
    targetLabel: '',
    summaryLabel: 'Summary',
    summaryValue: '',
    summaryTone: 'cyan',
    subtitle: DEFAULT_SUBTITLE,
    preserveNote: '',
    errorMessage: null,
    errorKind: null,
    attemptCount: 0
  }),

  actions: {
    requestConfirmation(options: SpendingPasswordPromptOptions): Promise<boolean> {
      if (this.busy) {
        return Promise.resolve(false)
      }

      const previous = runtimeMap.get(this.$state)
      if (previous) {
        runtimeMap.set(this.$state, null)
        previous.resolvePrompt(false)
      }

      this.action = options.action
      this.actionLabel = options.actionLabel
      this.targetLabel = options.targetLabel
      this.summaryLabel = options.summaryLabel || 'Summary'
      this.summaryValue = options.summaryValue
      this.summaryTone = options.summaryTone || 'cyan'
      this.subtitle = options.subtitle || DEFAULT_SUBTITLE
      this.preserveNote = options.preserveNote || ''
      this.errorMessage = null
      this.errorKind = null
      this.attemptCount = 0
      this.busy = false
      this.isVisible = true

      return new Promise<boolean>((resolve) => {
        runtimeMap.set(this.$state, {
          onAuthorize: options.onAuthorize,
          resolvePrompt: resolve
        })
      })
    },

    async submitPassword(rawPassword: string | null | undefined): Promise<boolean> {
      if (this.busy || !this.isVisible) {
        return false
      }
      const runtime = runtimeMap.get(this.$state)
      if (!runtime) {
        return false
      }

      let password = typeof rawPassword === 'string' ? rawPassword : ''
      rawPassword = undefined
      if (password.trim().length === 0) {
        password = ''
        this.errorKind = 'validation'
        this.errorMessage = 'Enter your spending password to continue.'
        return false
      }

      this.busy = true
      this.errorMessage = null
      this.errorKind = null
      this.attemptCount += 1

      try {
        const pending = dispatchAuthorize(runtime.onAuthorize, password)
        password = ''
        await pending
        runtimeMap.set(this.$state, null)
        this.resetState()
        runtime.resolvePrompt(true)
        return true
      } catch (error) {
        password = ''
        const classified = classifyAuthorizationError(error, this.preserveNote)
        this.busy = false
        this.errorKind = classified.kind
        this.errorMessage = classified.message
        this.isVisible = true
        return false
      }
    },

    clearValidationError() {
      if (this.errorKind === 'validation') {
        this.errorMessage = null
        this.errorKind = null
      }
    },

    cancel() {
      if (this.busy) return
      const runtime = runtimeMap.get(this.$state)
      runtimeMap.set(this.$state, null)
      this.resetState()
      if (runtime) {
        runtime.resolvePrompt(false)
      }
    },

    cancelIfAction(action: string) {
      if (this.busy || !this.isVisible || this.action !== action) return
      this.cancel()
    },

    handleHidden() {
      if (this.busy) {
        this.isVisible = true
        return
      }
      this.cancel()
    },

    resetState() {
      this.isVisible = false
      this.busy = false
      this.action = ''
      this.actionLabel = ''
      this.targetLabel = ''
      this.summaryLabel = 'Summary'
      this.summaryValue = ''
      this.summaryTone = 'cyan'
      this.subtitle = DEFAULT_SUBTITLE
      this.preserveNote = ''
      this.errorMessage = null
      this.errorKind = null
      this.attemptCount = 0
    }
  }
})
