<template>
  <div>
    <BModal
      id="modal-edit-host"
      v-model="isVisible"
      :title="pendingAuth ? 'Authorize SSH host key change' : (formHost.id != null ? 'Edit host' : 'Add host')"
      size="lg"
      :no-close-on-backdrop="true"
      :no-close-on-esc="authBusy"
      :no-header-close="authBusy"
      :no-footer="Boolean(pendingAuth)"
      :ok-title="isSaving ? 'Saving…' : 'Save host'"
      :ok-disabled="!store.connected || isSaving"
      @ok="handleSubmitAddHost"
      @hidden="clearFormHost"
    >
      <!-- Inline Spending-Password Step (no nested modal) -->
      <SpendingPasswordStep
        v-if="pendingAuth"
        ref="authStepRef"
        :action-label="pendingAuth.actionLabel"
        :target-label="pendingAuth.targetLabel"
        summary-label="SSH fingerprint"
        :summary-value="pendingAuth.summaryValue"
        summary-tone="amber"
        :busy="authBusy"
        :error-message="authErrorMessage"
        :error-kind="authErrorKind"
        cancel-label="Back"
        :inline="true"
        :show-header="false"
        @submit="submitInlineFingerprintAuth"
        @cancel="cancelInlineAuth"
        @clear-validation-error="clearInlineValidationError"
      />

      <BForm
        v-else
        ref="editHostFormRef"
        @submit.stop.prevent="handleValidateAndSave"
      >
        <div class="jm-modal-section mb-4">
          <h2 class="jm-sub-panel-title">
            Connection
          </h2>
          <div class="row g-3">
            <div class="col-md-6">
              <BFormGroup
                label="Type"
                label-for="type-radio"
              >
                <BFormRadioGroup
                  id="type-radio"
                  v-model="formHost.type"
                  required
                  class="pt-1"
                >
                  <BFormRadio
                    value="local"
                    class="me-3"
                  >
                    Local
                  </BFormRadio>
                  <BFormRadio value="remote">
                    Remote
                  </BFormRadio>
                </BFormRadioGroup>
              </BFormGroup>
            </div>
            <div class="col-md-6">
              <BFormGroup
                label="Hostname"
                label-for="hostname-input"
              >
                <BFormInput
                  id="hostname-input"
                  v-model="formHost.hostname"
                  placeholder="e.g. server.mystakepool.io or 192.168.0.77"
                  class="jm-mono"
                  required
                />
              </BFormGroup>
            </div>
            <div class="col-md-6">
              <BFormGroup label-for="ssh-user-input">
                <template #label>
                  <span>{{ userFormLabel }}</span>
                  <span
                    v-if="!isFormRemote"
                    v-b-tooltip.hover.top="'Systemd node services run under this local account.'"
                    class="jm-help-tip"
                    tabindex="0"
                    role="img"
                    aria-label="Systemd node services run under this local account"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'circle-question']"
                      aria-hidden="true"
                    />
                  </span>
                </template>
                <BFormInput
                  id="ssh-user-input"
                  v-model="formHost.sshUser"
                  :placeholder="isFormRemote ? 'e.g. ec2-user' : (localUser || 'e.g. cardano')"
                  class="jm-mono"
                  required
                />
              </BFormGroup>
            </div>
            <div
              v-if="isFormRemote"
              class="col-md-6"
            >
              <BFormGroup
                label="SSH port"
                label-for="ssh-port-input"
              >
                <BFormInput
                  id="ssh-port-input"
                  v-model="formHost.sshPort"
                  type="number"
                  placeholder="22"
                  class="jm-mono"
                  :required="isFormRemote"
                />
              </BFormGroup>
            </div>
            <div
              v-if="isFormRemote"
              class="col-12"
            >
              <BFormGroup
                label="SSH key path"
                label-for="ssh-key-input"
              >
                <BFormInput
                  id="ssh-key-input"
                  v-model="formHost.sshPemPath"
                  placeholder="e.g. /home/<username>/.ssh/id_rsa"
                  class="jm-mono"
                  :required="isFormRemote"
                />
              </BFormGroup>
            </div>
          </div>
        </div>

        <div
          v-if="isFormRemote"
          class="jm-modal-section jm-section-divider mb-4"
          data-testid="modal-ssh-trust-panel"
        >
          <div class="d-flex align-items-center justify-content-between flex-wrap gap-2 mb-3">
            <h2 class="jm-sub-panel-title mb-0">
              SSH Host Key
              <span
                v-b-tooltip.hover.top="'JorManager records and verifies the host SHA256 SSH fingerprint in its database on initial connection.'"
                class="jm-help-tip"
                tabindex="0"
                role="img"
                aria-label="JorManager records and verifies the host SHA256 SSH fingerprint on initial connection"
              >
                <font-awesome-icon
                  :icon="['fas', 'circle-question']"
                  aria-hidden="true"
                />
              </span>
            </h2>
            <span
              v-if="formHost.id == null"
              class="small text-secondary"
            >
              Recorded on first connect
            </span>
            <span
              v-else-if="activeMismatchFingerprint"
              class="jm-pill jm-pill-rose"
            >
              <font-awesome-icon
                :icon="['fas', 'exclamation-triangle']"
                aria-hidden="true"
              />
              Key Mismatch
            </span>
            <span
              v-else-if="activeSavedFingerprint"
              class="small jm-text-emerald"
            >
              Verified
            </span>
            <span
              v-else
              class="jm-pill jm-pill-amber"
            >
              Unverified
            </span>
          </div>

          <div v-if="formHost.id != null">
            <div
              v-if="activeMismatchFingerprint"
              class="jm-modal-mismatch-alert mb-3"
              role="alert"
              data-testid="modal-mismatch-warning"
            >
              <div class="small fw-semibold mb-2 jm-mismatch-title">
                <font-awesome-icon
                  :icon="['fas', 'exclamation-triangle']"
                  class="me-1"
                  aria-hidden="true"
                />
                Untrusted SSH host key presented. Connections are blocked until verified.
              </div>
              <div class="jm-modal-fp-grid mb-2">
                <div class="jm-modal-fp-item">
                  <span class="jm-modal-fp-label">Stored fingerprint</span>
                  <code class="jm-mono jm-modal-fp-code">{{ activeSavedFingerprint || '—' }}</code>
                </div>
                <div class="jm-modal-fp-item mismatch">
                  <span class="jm-modal-fp-label">Received fingerprint</span>
                  <code class="jm-mono jm-modal-fp-code">{{ activeMismatchFingerprint }}</code>
                </div>
              </div>
              <div class="jm-action-group">
                <BButton
                  size="sm"
                  variant="outline-success"
                  type="button"
                  data-testid="modal-accept-key-btn"
                  :disabled="isUpdatingFingerprint"
                  @click="startInlineFingerprintAction('accept', activeMismatchFingerprint)"
                >
                  <font-awesome-icon
                    :icon="['fas', 'check']"
                    aria-hidden="true"
                  />
                  Accept new key
                </BButton>
                <BButton
                  size="sm"
                  variant="secondary"
                  type="button"
                  data-testid="modal-reset-key-btn"
                  :disabled="isUpdatingFingerprint"
                  @click="startInlineFingerprintAction('reset')"
                >
                  <font-awesome-icon
                    :icon="['fas', 'rotate']"
                    aria-hidden="true"
                  />
                  Reset fingerprint
                </BButton>
              </div>
            </div>

            <div>
              <label
                class="form-label mb-1"
                for="saved-ssh-fingerprint-display"
              >Saved SSH host key fingerprint</label>
              <div class="input-group input-group-sm">
                <input
                  id="saved-ssh-fingerprint-display"
                  type="text"
                  readonly
                  class="form-control jm-mono"
                  data-testid="saved-ssh-fingerprint-input"
                  :value="activeSavedFingerprint || 'Recorded automatically on first SSH connection'"
                >
                <button
                  v-if="activeSavedFingerprint"
                  type="button"
                  class="btn btn-secondary"
                  aria-label="Copy saved SSH fingerprint"
                  @click="copySavedFingerprint"
                >
                  <font-awesome-icon
                    :icon="['fas', copied ? 'check' : 'copy']"
                    aria-hidden="true"
                  />
                </button>
                <button
                  v-if="activeSavedFingerprint && !activeMismatchFingerprint"
                  type="button"
                  class="btn btn-secondary"
                  data-testid="modal-reset-pinned-btn"
                  :disabled="isUpdatingFingerprint"
                  @click="startInlineFingerprintAction('reset')"
                >
                  <font-awesome-icon
                    :icon="['fas', 'rotate']"
                    aria-hidden="true"
                  />
                  Reset key
                </button>
              </div>
            </div>

            <div class="mt-2">
              <button
                type="button"
                class="btn btn-link btn-sm p-0 text-decoration-none"
                data-testid="toggle-manual-fingerprint-btn"
                @click="showManualFingerprint = !showManualFingerprint"
              >
                {{ showManualFingerprint ? 'Hide manual fingerprint entry' : 'Set verified SHA256 fingerprint manually' }}
              </button>
              <div
                v-if="showManualFingerprint"
                class="input-group input-group-sm mt-2"
              >
                <BFormInput
                  id="manual-fingerprint-input"
                  v-model="manualFingerprint"
                  placeholder="SHA256:43-character-base64-fingerprint"
                  class="jm-mono"
                />
                <BButton
                  size="sm"
                  variant="outline-primary"
                  type="button"
                  data-testid="save-manual-fingerprint-btn"
                  :disabled="isUpdatingFingerprint || !manualFingerprint.trim()"
                  @click="startInlineFingerprintAction('update', manualFingerprint.trim())"
                >
                  Update key
                </BButton>
              </div>
            </div>
          </div>
        </div>

        <div class="jm-modal-section jm-section-divider">
          <h2 class="jm-sub-panel-title">
            Cardano Binary &amp; Node Paths
          </h2>
          <div class="row g-3">
            <div class="col-12">
              <BFormGroup
                label="Cardano CLI path"
                label-for="cardano-cli-input"
              >
                <BFormInput
                  id="cardano-cli-input"
                  v-model="formHost.cardanoCliPath"
                  placeholder="e.g. /home/<username>/.local/bin/cardano-cli"
                  class="jm-mono"
                  required
                />
              </BFormGroup>
            </div>
            <div class="col-12">
              <BFormGroup
                label="Cardano node path"
                label-for="cardano-node-input"
              >
                <BFormInput
                  id="cardano-node-input"
                  v-model="formHost.cardanoNodePath"
                  placeholder="e.g. /home/<username>/.local/bin/cardano-node"
                  class="jm-mono"
                  required
                />
              </BFormGroup>
            </div>
            <div class="col-12">
              <BFormGroup
                label="Node home folder"
                label-for="node-home-path-input"
              >
                <BFormInput
                  id="node-home-path-input"
                  v-model="formHost.nodeHomePath"
                  placeholder="e.g. /home/<username>/haskell"
                  class="jm-mono"
                  required
                />
              </BFormGroup>
            </div>
          </div>
        </div>
      </BForm>
    </BModal>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, watch, onMounted, onUnmounted, toRaw } from 'vue'
import { storeToRefs } from 'pinia'
import {
  BButton,
  BModal,
  BForm,
  BFormGroup,
  BFormInput,
  BFormRadioGroup,
  BFormRadio,
  type BvTriggerableEvent
} from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import {
  classifyAuthorizationError,
  type SpendingPasswordErrorKind
} from '@/stores/spendingPasswordModal'
import { useEventBus } from '@/composables/useEventBus'
import { generateUUID } from '@/utils/filters'
import SpendingPasswordStep from '@/components/SpendingPasswordStep.vue'
import type { Host } from '@/types'

const store = useJorManagerStore()
const { hosts, localUser, toastSuccess } = storeToRefs(store)
const emitter = useEventBus()

const editHostFormRef = ref<InstanceType<typeof BForm> | null>(null)
const authStepRef = ref<InstanceType<typeof SpendingPasswordStep> | null>(null)
const isVisible = ref(false)
const isUpdatingFingerprint = ref(false)
const copied = ref(false)
const showManualFingerprint = ref(false)
const manualFingerprint = ref('')

interface PendingFingerprintAuth {
  action: 'reset' | 'accept' | 'update'
  fingerprint?: string | null
  requestId: string
  hostId: number
  actionLabel: string
  targetLabel: string
  summaryValue: string
}

const pendingAuth = ref<PendingFingerprintAuth | null>(null)
const authBusy = ref(false)
const authErrorMessage = ref<string | null>(null)
const authErrorKind = ref<SpendingPasswordErrorKind | null>(null)

interface HostForm {
  id?: number
  type: 'local' | 'remote'
  hostname: string
  sshUser: string
  sshPort: number
  sshPemPath: string
  cardanoCliPath: string
  cardanoNodePath: string
  nodeHomePath: string
  sshFingerprint?: string | null
  sshMismatchFingerprint?: string | null
}

const defaultFormHost: HostForm = {
  type: 'remote',
  hostname: '',
  sshUser: '',
  sshPort: 22,
  sshPemPath: '',
  cardanoCliPath: '',
  cardanoNodePath: '',
  nodeHomePath: '',
  sshFingerprint: null,
  sshMismatchFingerprint: null
}

const formHost = ref<HostForm>({ ...defaultFormHost })
const isSaving = ref(false)

const isFormRemote = computed(() => formHost.value.type === 'remote')
const userFormLabel = computed(() => isFormRemote.value ? 'SSH user' : 'Runtime user')

const liveHost = computed(() => {
  if (formHost.value.id == null) return null
  return hosts.value.find(h => h.id === formHost.value.id) ?? null
})

const activeSavedFingerprint = computed(
  () => liveHost.value?.sshFingerprint ?? formHost.value.sshFingerprint ?? null
)

const activeMismatchFingerprint = computed(
  () => liveHost.value?.sshMismatchFingerprint ?? formHost.value.sshMismatchFingerprint ?? null
)

function clearInlineAuth() {
  pendingAuth.value = null
  authBusy.value = false
  authErrorMessage.value = null
  authErrorKind.value = null
}

function clearFormHost() {
  formHost.value = { ...defaultFormHost }
  isSaving.value = false
  showManualFingerprint.value = false
  manualFingerprint.value = ''
  copied.value = false
  clearInlineAuth()
}

function getFormElement(): HTMLFormElement | null {
  if (!editHostFormRef.value) return null
  if (editHostFormRef.value instanceof HTMLFormElement) return editHostFormRef.value
  return editHostFormRef.value.element ?? null
}

function checkFormValidity(): boolean {
  if (!editHostFormRef.value) return false
  const formEl = getFormElement()
  if (formEl && typeof formEl.checkValidity === 'function') {
    return formEl.checkValidity()
  }
  return true
}

function reportFormValidity() {
  if (!editHostFormRef.value) return
  const formEl = getFormElement()
  if (formEl && typeof formEl.reportValidity === 'function') {
    formEl.reportValidity()
  }
}

function applyLocalHostDefaults() {
  if (formHost.value.type !== 'local') return
  if (!formHost.value.hostname.trim()) {
    formHost.value.hostname = 'localhost'
  }
  if (!formHost.value.sshUser.trim() && localUser.value.trim()) {
    formHost.value.sshUser = localUser.value.trim()
  }
}

function clickAddHost() {
  clearFormHost()
  if (!localUser.value && store.connected) {
    store.requestHostDefaults()
  }
  isVisible.value = true
}

function clickEditHost(host: Host) {
  clearFormHost()
  if (!localUser.value && store.connected) {
    store.requestHostDefaults()
  }
  formHost.value = structuredClone(toRaw(host)) as HostForm
  applyLocalHostDefaults()
  isVisible.value = true
}

async function copySavedFingerprint() {
  const fp = activeSavedFingerprint.value
  if (!fp || !navigator?.clipboard?.writeText) return
  try {
    await navigator.clipboard.writeText(fp)
    copied.value = true
    window.setTimeout(() => {
      copied.value = false
    }, 1800)
  } catch {
    // Ignore clipboard failure
  }
}

function modalFingerprintActionLabel(action: 'reset' | 'accept' | 'update'): string {
  switch (action) {
    case 'accept': return 'Accept SSH host key'
    case 'update': return 'Update SSH host key'
    case 'reset': return 'Reset SSH host key'
  }
}

function startInlineFingerprintAction(
  action: 'reset' | 'accept' | 'update',
  fingerprint?: string | null
) {
  if (formHost.value.id == null) return
  const currentFp = activeSavedFingerprint.value || activeMismatchFingerprint.value || 'SHA256 fingerprint'
  const summaryValue = action === 'reset'
    ? `Clear ${currentFp} (re-verified on next connect)`
    : (fingerprint || 'SHA256 fingerprint')
  authErrorMessage.value = null
  authErrorKind.value = null
  pendingAuth.value = {
    action,
    fingerprint,
    requestId: generateUUID(),
    hostId: formHost.value.id,
    actionLabel: modalFingerprintActionLabel(action),
    targetLabel: `${formHost.value.hostname}:${formHost.value.sshPort}`,
    summaryValue
  }
}

function cancelInlineAuth() {
  if (authBusy.value) return
  clearInlineAuth()
}

function clearInlineValidationError() {
  if (authErrorKind.value === 'validation') {
    authErrorMessage.value = null
    authErrorKind.value = null
  }
}

async function submitInlineFingerprintAuth(rawPassword: string) {
  if (!pendingAuth.value || authBusy.value) return
  if (rawPassword.trim().length === 0) {
    authErrorKind.value = 'validation'
    authErrorMessage.value = 'Enter your spending password to continue.'
    authStepRef.value?.focusInput()
    return
  }

  const req = pendingAuth.value
  authBusy.value = true
  isUpdatingFingerprint.value = true
  authErrorMessage.value = null
  authErrorKind.value = null

  try {
    const result = await store.updateHostFingerprint(req.requestId, {
      hostId: req.hostId,
      action: req.action,
      fingerprint: req.fingerprint,
      spendingPassword: rawPassword
    })
    formHost.value.sshFingerprint = result.sshFingerprint
    formHost.value.sshMismatchFingerprint = null
    if (req.action === 'update') {
      manualFingerprint.value = ''
      showManualFingerprint.value = false
    }
    store.requestHosts()
    clearInlineAuth()
  } catch (error) {
    const classified = classifyAuthorizationError(error, '')
    authErrorKind.value = classified.kind
    authErrorMessage.value = classified.message
    authStepRef.value?.focusInput()
  } finally {
    authBusy.value = false
    isUpdatingFingerprint.value = false
  }
}

function handleValidateAndSave(event?: Event) {
  if (event) event.preventDefault()

  formHost.value.hostname = formHost.value.hostname.trim()
  formHost.value.sshUser = formHost.value.sshUser.trim()
  formHost.value.sshPemPath = isFormRemote.value ? formHost.value.sshPemPath.trim() : ''
  formHost.value.cardanoCliPath = formHost.value.cardanoCliPath.trim()
  formHost.value.cardanoNodePath = formHost.value.cardanoNodePath.trim()
  formHost.value.nodeHomePath = formHost.value.nodeHomePath.trim()

  if (!checkFormValidity()) {
    reportFormValidity()
    return
  }
  if (!formHost.value.hostname || !formHost.value.sshUser) {
    store.toastError = {
      title: 'Host Validation Error',
      message: isFormRemote.value
        ? 'Hostname and SSH user are required.'
        : 'Hostname and local runtime user are required.'
    }
    return
  }
  if (isSaving.value || !store.connected) {
    return
  }
  isSaving.value = true
  store.addHost({
    ...formHost.value,
    sshPort: isFormRemote.value ? Number(formHost.value.sshPort) || 22 : 22
  } as Host)
}

function handleSubmitAddHost(event: BvTriggerableEvent | Event) {
  event.preventDefault()
  handleValidateAndSave()
}

watch(() => formHost.value.type, (nextType) => {
  if (nextType === 'local') {
    if (!localUser.value && store.connected) {
      store.requestHostDefaults()
    }
    applyLocalHostDefaults()
  }
})

watch(localUser, () => {
  if (isVisible.value) {
    applyLocalHostDefaults()
  }
})

watch(toastSuccess, (toast) => {
  if (toast?.title === 'Host Saved') {
    isSaving.value = false
    isVisible.value = false
    clearFormHost()
    store.requestHosts()
  }
})

watch(() => store.toastError, () => {
  if (isSaving.value) {
    isSaving.value = false
  }
})

watch(() => store.connected, (connected) => {
  if (!connected && isSaving.value) {
    isSaving.value = false
  }
})

onMounted(() => {
  clearFormHost()
  emitter.on('edit-host', (host) => {
    clickEditHost(host as Host)
  })
  emitter.on('add-host', () => {
    clickAddHost()
  })
})

onUnmounted(() => {
  clearInlineAuth()
  emitter.off('edit-host')
  emitter.off('add-host')
})
</script>

<style scoped>
.jm-modal-mismatch-alert {
  background: var(--jm-rose-soft);
  border-radius: var(--jm-radius-sm);
  padding: 0.875rem;
}

.jm-mismatch-title {
  color: var(--jm-rose-surface-text);
}

.jm-modal-fp-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0.625rem;
}

.jm-modal-fp-item {
  background: var(--jm-bg-input);
  border-radius: var(--jm-radius-sm);
  padding: 0.5rem 0.75rem;
  display: flex;
  flex-direction: column;
  gap: 0.15rem;
  min-width: 0;
}

.jm-modal-fp-item.mismatch {
  background: rgba(244, 63, 94, 0.14);
}

.jm-modal-fp-label {
  font-size: 0.68rem;
  font-weight: 600;
  text-transform: uppercase;
  letter-spacing: 0.05em;
  color: var(--jm-text-secondary);
}

.jm-modal-fp-item.mismatch .jm-modal-fp-label {
  color: var(--jm-rose-text);
}

.jm-modal-fp-code {
  font-size: 0.76rem;
  color: var(--jm-text-primary);
  overflow-wrap: anywhere;
}

@media (max-width: 720px) {
  .jm-modal-fp-grid {
    grid-template-columns: 1fr;
  }
}
</style>
