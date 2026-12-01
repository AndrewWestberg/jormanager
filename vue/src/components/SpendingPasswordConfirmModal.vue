<template>
  <div>
    <BModal
      id="modal-spending-password-confirm"
      :model-value="modalStore.isVisible"
      centered
      no-header
      no-footer
      modal-class="jm-spending-password-modal"
      content-class="jm-spending-password-content"
      body-class="p-0"
      :no-close-on-backdrop="true"
      :no-close-on-esc="modalStore.busy"
      @update:model-value="onModelValueUpdate"
      @shown="focusPasswordInput"
      @hidden="onHidden"
    >
      <div class="jm-sp-shell">
        <div
          class="jm-sp-accent-glow"
          aria-hidden="true"
        />

        <!-- Modal Header -->
        <div class="jm-sp-header">
          <div class="jm-sp-header-lead">
            <div
              class="jm-sp-icon-badge"
              aria-hidden="true"
            >
              <font-awesome-icon :icon="['fas', 'shield-halved']" />
            </div>
            <div>
              <h3 class="jm-sp-title">
                Confirm spending password
              </h3>
              <p class="jm-sp-subtitle">
                {{ modalStore.subtitle }}
              </p>
            </div>
          </div>
          <button
            id="modal-close"
            type="button"
            class="jm-sp-close-btn"
            aria-label="Close"
            :disabled="modalStore.busy"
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
          class="jm-sp-summary-box jm-mono"
          data-testid="spending-password-summary"
        >
          <div class="jm-sp-summary-row">
            <span class="jm-sp-summary-key">Action</span>
            <span
              class="jm-sp-summary-val jm-sp-summary-action"
              data-testid="spending-password-action"
            >
              {{ modalStore.actionLabel }}
            </span>
          </div>
          <div class="jm-sp-summary-row">
            <span class="jm-sp-summary-key">Target</span>
            <span
              class="jm-sp-summary-val jm-sp-summary-target"
              data-testid="spending-password-target"
            >
              {{ modalStore.targetLabel }}
            </span>
          </div>
          <div class="jm-sp-summary-row jm-sp-summary-row--detail">
            <span class="jm-sp-summary-key">{{ modalStore.summaryLabel }}</span>
            <span
              class="jm-sp-summary-val"
              :class="`jm-sp-tone-${modalStore.summaryTone}`"
              data-testid="spending-password-detail"
            >
              <span
                class="jm-sp-tone-dot"
                aria-hidden="true"
              />&#x2060;{{ modalStore.summaryValue }}
            </span>
          </div>
        </div>

        <!-- Inline Alert Banner -->
        <div
          v-if="modalStore.errorMessage"
          class="jm-sp-alert"
          :class="modalStore.errorKind === 'uncertain' ? 'jm-sp-alert--uncertain' : 'jm-sp-alert--danger'"
          :data-error-kind="modalStore.errorKind"
          data-testid="spending-password-error"
          role="alert"
        >
          <font-awesome-icon
            :icon="['fas', modalStore.errorKind === 'uncertain' ? 'exclamation-triangle' : 'times-circle']"
            class="jm-sp-alert-icon"
            aria-hidden="true"
          />
          <div class="jm-sp-alert-body">
            <strong
              v-if="modalStore.errorKind === 'uncertain'"
              class="jm-sp-alert-heading"
            >
              Outcome Uncertain
            </strong>
            <span>{{ modalStore.errorMessage }}</span>
          </div>
        </div>

        <!-- Spending Password Field -->
        <div class="jm-sp-field">
          <label
            class="jm-sp-label jm-mono"
            for="spending-password-input"
          >
            Spending password
          </label>
          <div class="jm-sp-input-wrap">
            <BFormInput
              id="spending-password-input"
              ref="passwordInputRef"
              v-model="spendingPassword"
              :type="showPassword ? 'text' : 'password'"
              placeholder="Enter passphrase"
              autocomplete="off"
              :disabled="modalStore.busy"
              class="jm-sp-input jm-mono"
              :class="{
                'jm-sp-input--error': Boolean(modalStore.errorMessage) && modalStore.errorKind !== 'uncertain',
                'jm-sp-input--uncertain': modalStore.errorKind === 'uncertain'
              }"
              @input="onPasswordInput"
              @keydown="handleKeydown"
            />
            <button
              id="toggle-pwd"
              type="button"
              class="jm-sp-eye-btn"
              :disabled="modalStore.busy"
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
            class="small text-warning mb-2"
            role="status"
          >
            Connection lost — authorization is paused until the server reconnects.
          </p>
          <p class="jm-sp-hint">
            Case-sensitive master password required for encryption.
          </p>
        </div>

        <!-- Modal Footer Action Buttons -->
        <div class="jm-sp-footer">
          <button
            id="modal-cancel"
            type="button"
            class="btn btn-secondary jm-sp-cancel-btn"
            :disabled="modalStore.busy"
            @click="handleCancel"
          >
            Cancel
          </button>
          <button
            id="modal-confirm"
            type="button"
            class="jm-sp-confirm-btn"
            :disabled="modalStore.busy || !connected"
            @click="confirmClicked"
          >
            <font-awesome-icon
              :icon="['fas', modalStore.busy ? 'rotate' : 'lock']"
              :spin="modalStore.busy"
              aria-hidden="true"
            />
            <span>{{ modalStore.busy ? 'Verifying…' : 'Confirm' }}</span>
          </button>
        </div>
      </div>
    </BModal>
  </div>
</template>

<script setup lang="ts">
import { nextTick, ref, watch, onUnmounted } from 'vue'
import { storeToRefs } from 'pinia'
import { BModal, BFormInput } from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'

const store = useJorManagerStore()
const { connected } = storeToRefs(store)
const modalStore = useSpendingPasswordModalStore()

const spendingPassword = ref<string>('')
const showPassword = ref(false)
const passwordInputRef = ref<InstanceType<typeof BFormInput> | null>(null)

function clearLocalPassword() {
  spendingPassword.value = ''
  showPassword.value = false
}

function focusPasswordInput() {
  void nextTick(() => {
    const el = passwordInputRef.value?.element || document.getElementById('spending-password-input')
    if (el && typeof el.focus === 'function') {
      el.focus()
    }
  })
}

watch(
  () => modalStore.isVisible,
  (visible) => {
    clearLocalPassword()
    if (visible) {
      focusPasswordInput()
    }
  }
)

function onPasswordInput() {
  modalStore.clearValidationError()
}

function onModelValueUpdate(nextVisible: boolean) {
  if (!nextVisible) {
    handleCancel()
  }
}

async function confirmClicked() {
  if (modalStore.busy || !store.connected) return
  const candidate = spendingPassword.value
  if (candidate.trim().length === 0) {
    await modalStore.submitPassword(candidate)
    focusPasswordInput()
    return
  }

  // Clear password string from component memory immediately upon dispatch.
  clearLocalPassword()
  const succeeded = await modalStore.submitPassword(candidate)
  if (!succeeded && modalStore.isVisible) {
    focusPasswordInput()
  }
}

function handleCancel() {
  if (modalStore.busy) return
  clearLocalPassword()
  modalStore.cancel()
}

function onHidden() {
  clearLocalPassword()
  modalStore.handleHidden()
}

function handleKeydown(event: KeyboardEvent) {
  if (event.key === 'Enter') {
    event.preventDefault()
    if (!store.connected) return
    void confirmClicked()
  }
}

onUnmounted(() => {
  clearLocalPassword()
})
</script>

<style>
.jm-spending-password-modal {
  z-index: 1080 !important;
}

.jm-spending-password-content {
  position: relative;
  max-width: 460px;
  margin-inline: auto;
  background-color: var(--jm-bg-surface) !important;
  border: 1px solid var(--jm-border-strong) !important;
  border-radius: var(--jm-radius-lg) !important;
  box-shadow: var(--jm-shadow-modal) !important;
  overflow: hidden;
}

.jm-sp-shell {
  position: relative;
  padding: 1.4rem;
  display: flex;
  flex-direction: column;
  gap: 1rem;
}

.jm-sp-accent-glow {
  position: absolute;
  top: 0;
  left: 22%;
  right: 22%;
  height: 2px;
  background: linear-gradient(90deg, transparent, var(--jm-rose), transparent);
  pointer-events: none;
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
  background: rgba(244, 63, 94, 0.16);
  border: 1px solid rgba(244, 63, 94, 0.34);
  color: #fda4af;
  display: grid;
  place-items: center;
  font-size: 1.05rem;
  flex-shrink: 0;
}

.jm-sp-title {
  margin: 0;
  font-size: 1.08rem;
  font-weight: 700;
  letter-spacing: -0.015em;
  color: var(--jm-text-primary);
}

.jm-sp-subtitle {
  margin: 0.18rem 0 0;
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
  border-radius: 8px;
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
  border: 1px solid var(--jm-border-subtle);
  border-radius: 10px;
  padding: 0.85rem 0.95rem;
  display: flex;
  flex-direction: column;
  gap: 0.5rem;
  font-size: 0.78rem;
}

.jm-sp-summary-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 0.85rem;
}

.jm-sp-summary-key {
  color: var(--jm-text-secondary);
  flex-shrink: 0;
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
  color: #7dd3fc;
  font-weight: 600;
}

.jm-sp-tone-dot {
  display: inline-block;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  vertical-align: middle;
  margin-inline-end: 0.42rem;
  margin-block-end: 0.08rem;
  background: currentColor;
}

.jm-sp-tone-emerald { color: #6ee7b7; }
.jm-sp-tone-cyan { color: #7dd3fc; }
.jm-sp-tone-amber { color: #fcd34d; }
.jm-sp-tone-rose { color: #fda4af; }
.jm-sp-tone-slate { color: #cbd5e1; }

.jm-sp-alert {
  border-radius: 10px;
  padding: 0.72rem 0.85rem;
  display: flex;
  align-items: flex-start;
  gap: 0.6rem;
  font-size: 0.8rem;
  line-height: 1.45;
}

.jm-sp-alert--danger {
  background: rgba(147, 0, 10, 0.34);
  border: 1px solid rgba(244, 63, 94, 0.45);
  color: #ffe4e6;
}

.jm-sp-alert--danger .jm-sp-alert-icon {
  color: #fda4af;
}

.jm-sp-alert--uncertain {
  background: rgba(245, 158, 11, 0.16);
  border: 1px solid rgba(245, 158, 11, 0.48);
  color: #fef3c7;
}

.jm-sp-alert--uncertain .jm-sp-alert-icon {
  color: #fcd34d;
}

.jm-sp-alert-icon {
  margin-top: 0.16rem;
  flex-shrink: 0;
}

.jm-sp-alert-body {
  display: flex;
  flex-direction: column;
  gap: 0.12rem;
  overflow-wrap: anywhere;
}

.jm-sp-alert-heading {
  font-size: 0.74rem;
  text-transform: uppercase;
  letter-spacing: 0.05em;
  color: #fcd34d;
}

.jm-sp-field {
  display: flex;
  flex-direction: column;
  gap: 0.38rem;
}

.jm-sp-label {
  margin: 0;
  font-size: 0.68rem;
  font-weight: 600;
  text-transform: uppercase;
  letter-spacing: 0.07em;
  color: var(--jm-text-primary);
}

.jm-sp-input-wrap {
  position: relative;
  display: flex;
  align-items: center;
}

.jm-sp-input {
  padding: 0.62rem 2.5rem 0.62rem 0.85rem !important;
  font-size: 0.9rem !important;
  background-color: var(--jm-bg-input) !important;
}

.jm-sp-input--error {
  border-color: #fb7185 !important;
  box-shadow: 0 0 0 2px rgba(244, 63, 94, 0.28), 0 0 16px -4px rgba(244, 63, 94, 0.35) !important;
}

.jm-sp-input--uncertain {
  border-color: #f59e0b !important;
  box-shadow: 0 0 0 2px rgba(245, 158, 11, 0.24) !important;
}

.jm-sp-eye-btn {
  position: absolute;
  right: 0.55rem;
  appearance: none;
  background: transparent;
  border: none;
  color: var(--jm-text-secondary);
  width: 28px;
  height: 28px;
  border-radius: 6px;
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

.jm-sp-hint {
  margin: 0;
  font-size: 0.76rem;
  color: var(--jm-text-muted);
}

.jm-sp-footer {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 0.55rem;
  padding: 0.55rem;
  border-radius: 10px;
  background: rgba(21, 30, 48, 0.45);
}

.jm-sp-cancel-btn {
  padding: 0.48rem 0.95rem;
  font-size: 0.8rem;
}

.jm-sp-confirm-btn {
  appearance: none;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 0.42rem;
  padding: 0.48rem 1.15rem;
  font-size: 0.8rem;
  font-weight: 600;
  line-height: 1.5;
  border-radius: var(--jm-radius-sm);
  background: #fda4af;
  border: 1px solid #fecdd3;
  color: #4c0519;
  box-shadow: 0 6px 18px rgba(147, 0, 10, 0.38);
  transition: background-color 0.15s ease, border-color 0.15s ease, opacity 0.15s ease;
}

.jm-sp-confirm-btn:hover:not(:disabled) {
  background: #fecdd3;
  border-color: #ffe4e6;
  color: #4c0519;
}

.jm-sp-confirm-btn:disabled {
  opacity: 0.65;
  cursor: not-allowed;
}
</style>
