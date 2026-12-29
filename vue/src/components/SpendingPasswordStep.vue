<template>
  <div
    class="jm-sp-shell"
    :class="{ 'jm-sp-shell--danger': isDestructive, 'jm-sp-shell--inline': inline }"
    data-testid="spending-password-step"
  >
    <div
      v-if="!inline"
      class="jm-sp-accent-glow"
      :class="{ 'jm-sp-accent-glow--danger': isDestructive }"
      aria-hidden="true"
    />

    <!-- Header -->
    <div
      v-if="showHeader"
      class="jm-sp-header"
    >
      <div class="jm-sp-header-lead">
        <div
          class="jm-sp-icon-badge"
          :class="{ 'jm-sp-icon-badge--danger': isDestructive }"
          aria-hidden="true"
        >
          <font-awesome-icon :icon="['fas', 'shield-halved']" />
        </div>
        <div>
          <h3 class="jm-sp-title">
            Confirm spending password
          </h3>
          <p
            v-if="subtitle"
            class="jm-sp-subtitle"
          >
            {{ subtitle }}
          </p>
        </div>
      </div>
      <button
        v-if="showClose"
        id="modal-close"
        type="button"
        class="jm-sp-close-btn"
        aria-label="Close"
        :disabled="busy"
        @click="handleCancel"
      >
        <font-awesome-icon
          :icon="['fas', 'times']"
          aria-hidden="true"
        />
      </button>
    </div>

    <!-- Recessed Operation Summary Box -->
    <div
      class="jm-sp-summary-box"
      data-testid="spending-password-summary"
    >
      <div class="jm-sp-summary-row">
        <span class="jm-sp-summary-key">Action</span>
        <span
          class="jm-sp-summary-val jm-sp-summary-action"
          data-testid="spending-password-action"
        >
          {{ actionLabel }}
        </span>
      </div>
      <div class="jm-sp-summary-row">
        <span class="jm-sp-summary-key">Target</span>
        <span
          class="jm-sp-summary-val jm-sp-summary-target jm-mono"
          data-testid="spending-password-target"
        >
          {{ targetLabel }}
        </span>
      </div>
      <div class="jm-sp-summary-row jm-sp-summary-row--detail">
        <span class="jm-sp-summary-key">{{ summaryLabel }}</span>
        <span
          class="jm-sp-summary-val jm-mono"
          :class="`jm-sp-tone-${summaryTone}`"
          data-testid="spending-password-detail"
        >
          {{ summaryValue }}
        </span>
      </div>
    </div>

    <!-- Inline Alert Banner -->
    <div
      v-if="errorMessage"
      class="jm-sp-alert"
      :class="errorKind === 'uncertain' ? 'jm-sp-alert--uncertain' : 'jm-sp-alert--danger'"
      :data-error-kind="errorKind"
      data-testid="spending-password-error"
      role="alert"
    >
      <font-awesome-icon
        :icon="['fas', errorKind === 'uncertain' ? 'exclamation-triangle' : 'times-circle']"
        class="jm-sp-alert-icon"
        aria-hidden="true"
      />
      <div class="jm-sp-alert-body">
        <strong
          v-if="errorKind === 'uncertain'"
          class="jm-sp-alert-heading"
        >
          Outcome Uncertain
        </strong>
        <span>{{ errorMessage }}</span>
      </div>
    </div>

    <!-- Spending Password Field (single plain label, tooltip for context) -->
    <div class="jm-sp-field">
      <label
        class="jm-sp-label"
        :for="inputId"
      >
        Spending password
        <span
          v-b-tooltip.hover.top="'Case-sensitive master password required for cryptographic signing and key storage.'"
          class="jm-help-tip"
          tabindex="0"
          role="img"
          aria-label="Case-sensitive master password required for cryptographic signing and key storage"
        >
          <font-awesome-icon
            :icon="['fas', 'circle-question']"
            aria-hidden="true"
          />
        </span>
      </label>
      <div class="jm-sp-input-wrap">
        <BFormInput
          :id="inputId"
          ref="passwordInputRef"
          v-model="spendingPassword"
          :type="showPassword ? 'text' : 'password'"
          placeholder="Enter passphrase"
          autocomplete="off"
          :disabled="busy"
          class="jm-sp-input jm-mono"
          :class="{
            'jm-sp-input--error': Boolean(errorMessage) && errorKind !== 'uncertain',
            'jm-sp-input--uncertain': errorKind === 'uncertain'
          }"
          @input="onPasswordInput"
          @keydown="handleKeydown"
        />
        <button
          id="toggle-pwd"
          type="button"
          class="jm-sp-eye-btn"
          :disabled="busy"
          :aria-label="showPassword ? 'Hide password' : 'Show password'"
          :title="showPassword ? 'Hide password' : 'Show password'"
          @click="showPassword = !showPassword"
        >
          <font-awesome-icon
            :icon="['fas', showPassword ? 'eye-slash' : 'eye']"
            aria-hidden="true"
          />
        </button>
      </div>
      <p
        v-if="!connected"
        class="small jm-text-amber mb-0"
        role="status"
      >
        Connection lost — authorization is paused until the server reconnects.
      </p>
    </div>

    <!-- Footer Action Buttons -->
    <div class="jm-sp-footer">
      <button
        id="modal-cancel"
        type="button"
        class="btn btn-secondary"
        :disabled="busy"
        @click="handleCancel"
      >
        {{ cancelLabel }}
      </button>
      <button
        id="modal-confirm"
        type="button"
        class="btn"
        :class="isDestructive ? 'btn-danger' : 'btn-primary'"
        :disabled="busy || !connected"
        @click="confirmClicked"
      >
        <font-awesome-icon
          :icon="['fas', busy ? 'rotate' : 'lock']"
          :spin="busy"
          aria-hidden="true"
        />
        <span>{{ busy ? 'Verifying…' : confirmText }}</span>
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref } from 'vue'
import { storeToRefs } from 'pinia'
import { BFormInput } from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import type {
  SpendingPasswordErrorKind,
  SpendingPasswordSummaryTone
} from '@/stores/spendingPasswordModal'

const props = withDefaults(
  defineProps<{
    actionLabel: string
    targetLabel: string
    summaryLabel?: string
    summaryValue: string
    summaryTone?: SpendingPasswordSummaryTone
    subtitle?: string
    busy?: boolean
    errorMessage?: string | null
    errorKind?: SpendingPasswordErrorKind | null
    cancelLabel?: string
    showHeader?: boolean
    showClose?: boolean
    inline?: boolean
    inputId?: string
  }>(),
  {
    summaryLabel: 'Summary',
    summaryTone: 'cyan',
    subtitle: '',
    busy: false,
    errorMessage: null,
    errorKind: null,
    cancelLabel: 'Back',
    showHeader: true,
    showClose: false,
    inline: true,
    inputId: 'spending-password-input'
  }
)

const emit = defineEmits<{
  (e: 'submit', password: string): void
  (e: 'cancel'): void
  (e: 'clear-validation-error'): void
}>()

const store = useJorManagerStore()
const { connected } = storeToRefs(store)

const spendingPassword = ref('')
const showPassword = ref(false)
const passwordInputRef = ref<InstanceType<typeof BFormInput> | null>(null)

const isDestructive = computed(() => props.summaryTone === 'rose')
const confirmText = computed(() => props.actionLabel || 'Authorize')

function clearPassword() {
  spendingPassword.value = ''
  showPassword.value = false
}

function focusInput() {
  void nextTick(() => {
    const el = passwordInputRef.value?.element || document.getElementById(props.inputId)
    if (el && typeof el.focus === 'function') {
      el.focus()
    }
  })
}

function onPasswordInput() {
  emit('clear-validation-error')
}

function confirmClicked() {
  if (props.busy || !connected.value) return
  const candidate = spendingPassword.value
  // Clear password string from component memory immediately upon dispatch.
  clearPassword()
  emit('submit', candidate)
}

function handleCancel() {
  if (props.busy) return
  clearPassword()
  emit('cancel')
}

function handleKeydown(event: KeyboardEvent) {
  if (event.key === 'Enter') {
    event.preventDefault()
    if (!connected.value) return
    confirmClicked()
  }
}

onMounted(() => {
  focusInput()
})

onUnmounted(() => {
  clearPassword()
})

defineExpose({
  focusInput,
  clearPassword
})
</script>

<style scoped>
.jm-sp-shell {
  position: relative;
  padding: 1.5rem;
  display: flex;
  flex-direction: column;
  gap: 1rem;
}

.jm-sp-shell--inline {
  padding: 0;
}

.jm-sp-accent-glow {
  position: absolute;
  top: 0;
  left: 22%;
  right: 22%;
  height: 2px;
  background: linear-gradient(90deg, transparent, var(--jm-cyan), transparent);
  pointer-events: none;
}

.jm-sp-accent-glow--danger {
  background: linear-gradient(90deg, transparent, var(--jm-rose), transparent);
}

.jm-sp-header {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 0.75rem;
}

.jm-sp-header-lead {
  display: flex;
  align-items: flex-start;
  gap: 0.75rem;
}

.jm-sp-icon-badge {
  width: 40px;
  height: 40px;
  border-radius: 10px;
  background: var(--jm-cyan-soft);
  border: 1px solid var(--jm-border-accent);
  color: var(--jm-cyan-text);
  display: grid;
  place-items: center;
  font-size: 1.05rem;
  flex-shrink: 0;
}

.jm-sp-icon-badge--danger {
  background: var(--jm-rose-soft);
  border-color: var(--jm-border-rose);
  color: var(--jm-rose-text);
}

.jm-sp-title {
  margin: 0;
  font-size: 1.05rem;
  font-weight: 700;
  letter-spacing: -0.015em;
  color: var(--jm-text-primary);
}

.jm-sp-subtitle {
  margin: 0.25rem 0 0;
  font-size: 0.8rem;
  line-height: 1.4;
  color: var(--jm-text-secondary);
}

.jm-sp-close-btn {
  appearance: none;
  background: transparent;
  border: 1px solid transparent;
  color: var(--jm-text-secondary);
  width: 32px;
  height: 32px;
  border-radius: var(--jm-radius-sm);
  display: inline-grid;
  place-items: center;
  cursor: pointer;
  flex-shrink: 0;
  transition: background-color 0.15s ease, color 0.15s ease;
}

.jm-sp-close-btn:hover:not(:disabled) {
  background: var(--jm-bg-hover);
  color: var(--jm-text-primary);
}

.jm-sp-close-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.jm-sp-summary-box {
  background: var(--jm-bg-input);
  border-radius: var(--jm-radius-md);
  padding: 0.875rem 1rem;
  display: flex;
  flex-direction: column;
  gap: 0.5rem;
  font-size: 0.82rem;
}

.jm-sp-summary-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 1rem;
}

.jm-sp-summary-key {
  color: var(--jm-text-secondary);
  flex-shrink: 0;
  font-weight: 500;
}

.jm-sp-summary-val {
  text-align: right;
  overflow-wrap: anywhere;
  line-height: 1.4;
}

.jm-sp-summary-action {
  color: var(--jm-text-primary);
  font-weight: 600;
}

.jm-sp-summary-target {
  color: var(--jm-cyan-text);
  font-weight: 600;
}

.jm-sp-tone-emerald { color: var(--jm-emerald-text); }
.jm-sp-tone-cyan { color: var(--jm-cyan-text); }
.jm-sp-tone-amber { color: var(--jm-amber-text); }
.jm-sp-tone-rose { color: var(--jm-rose-text); }
.jm-sp-tone-slate { color: var(--jm-text-slate); }

.jm-sp-alert {
  border-radius: var(--jm-radius-sm);
  padding: 0.75rem 0.875rem;
  display: flex;
  align-items: flex-start;
  gap: 0.625rem;
  font-size: 0.82rem;
  line-height: 1.45;
}

.jm-sp-alert--danger {
  background: var(--jm-rose-soft);
  border: 1px solid var(--jm-border-rose);
  color: var(--jm-rose-surface-text);
}

.jm-sp-alert--danger .jm-sp-alert-icon {
  color: var(--jm-rose-text);
}

.jm-sp-alert--uncertain {
  background: var(--jm-amber-soft);
  border: 1px solid var(--jm-border-amber);
  color: var(--jm-amber-surface-text);
}

.jm-sp-alert--uncertain .jm-sp-alert-icon {
  color: var(--jm-amber-text);
}

.jm-sp-alert-icon {
  margin-top: 0.15rem;
  flex-shrink: 0;
}

.jm-sp-alert-body {
  display: flex;
  flex-direction: column;
  gap: 0.15rem;
  overflow-wrap: anywhere;
}

.jm-sp-alert-heading {
  font-size: 0.74rem;
  text-transform: uppercase;
  letter-spacing: 0.05em;
  color: var(--jm-amber-text);
}

.jm-sp-field {
  display: flex;
  flex-direction: column;
  gap: 0.375rem;
}

.jm-sp-label {
  margin: 0;
  font-size: 0.83rem;
  font-weight: 600;
  color: var(--jm-text-secondary);
}

.jm-sp-input-wrap {
  position: relative;
  display: flex;
  align-items: center;
}

.jm-sp-input {
  padding: 0.625rem 2.5rem 0.625rem 0.875rem !important;
  font-size: 0.9rem !important;
  background-color: var(--jm-bg-input) !important;
}

.jm-sp-input--error {
  border-color: var(--jm-rose) !important;
  box-shadow: 0 0 0 2px rgba(244, 63, 94, 0.24) !important;
}

.jm-sp-input--uncertain {
  border-color: var(--jm-amber) !important;
  box-shadow: 0 0 0 2px rgba(245, 158, 11, 0.24) !important;
}

.jm-sp-eye-btn {
  position: absolute;
  right: 0.5rem;
  appearance: none;
  background: transparent;
  border: none;
  color: var(--jm-text-secondary);
  width: 28px;
  height: 28px;
  border-radius: var(--jm-radius-sm);
  display: inline-grid;
  place-items: center;
  cursor: pointer;
}

.jm-sp-eye-btn:hover:not(:disabled) {
  color: var(--jm-text-primary);
}

.jm-sp-eye-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.jm-sp-footer {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 0.5rem;
  padding-top: 0.5rem;
}
</style>
