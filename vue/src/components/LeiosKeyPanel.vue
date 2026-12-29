<template>
  <section class="jm-leios-panel">
    <!-- Inline Spending-Password Step (no nested modal) -->
    <SpendingPasswordStep
      v-if="pendingAuth"
      ref="authStepRef"
      :action-label="pendingAuth.actionLabel"
      :target-label="pendingAuth.targetLabel"
      :summary-label="pendingAuth.summaryLabel"
      :summary-value="pendingAuth.summaryValue"
      :summary-tone="pendingAuth.summaryTone"
      :busy="pending || registrationBusy"
      :error-message="authErrorMessage"
      :error-kind="authErrorKind"
      cancel-label="Back"
      :inline="true"
      :show-header="true"
      @submit="submitInlineAuth"
      @cancel="cancelInlineAuth"
      @clear-validation-error="clearInlineValidationError"
    />

    <template v-else>
      <div class="d-flex align-items-center justify-content-between flex-wrap gap-2 mb-3">
        <div class="min-w-0">
          <p
            v-if="node"
            class="mb-0 text-break"
          >
            Stake Pool <strong class="jm-mono">{{ node.name }}</strong>
            <span class="text-secondary small ms-2">
              Node <span class="jm-mono">{{ nodeId }}</span>, host <span class="jm-mono">{{ node.hostId }}</span>, pool ID <span class="jm-mono">{{ node.poolId || 'unavailable' }}</span>
            </span>
          </p>
          <p
            v-else
            class="jm-text-amber mb-0"
          >
            The selected node is no longer available.
          </p>
        </div>
        <BButton
          variant="secondary"
          size="sm"
          :disabled="!node || !store.connected"
          @click="refresh"
        >
          Refresh status
        </BButton>
      </div>

      <div
        v-if="!store.connected"
        class="alert alert-warning py-2 small"
        role="status"
      >
        Disconnected: status cannot be refreshed.
      </div>
      <div
        v-if="store.leiosStatusError"
        class="alert alert-danger py-2 small"
        role="alert"
      >
        {{ store.leiosStatusError }}
      </div>

      <div
        v-if="isNonDijkstraEra"
        class="alert alert-info py-2 small"
        role="status"
      >
        Leios voting keys require the Dijkstra era (current era: <strong class="jm-mono">{{ status?.era }}</strong>).
        Stake pool registration and scheduled retirement cancellation remain available below.
      </div>

      <template v-if="status">
        <div class="jm-sub-panel mb-3">
          <div class="d-flex align-items-center justify-content-between mb-2 flex-wrap gap-2">
            <h2 class="jm-sub-panel-title mb-0">
              Observation
            </h2>
            <span
              v-if="isNonDijkstraEra || statusHistorical"
              class="jm-pill"
              :class="isNonDijkstraEra ? 'jm-pill-slate' : 'jm-pill-amber'"
            >
              {{ isNonDijkstraEra ? `Inactive (${status.era})` : 'Stale' }}
            </span>
            <span
              v-else
              class="small jm-text-emerald"
            >
              {{ status.readState?.status || 'Unavailable' }}
            </span>
          </div>
          <dl class="jm-dl-grid mb-0">
            <div>
              <dt>As of</dt>
              <dd class="jm-mono">
                {{ status.readState?.asOf || 'not observed' }}
              </dd>
            </div>
            <div>
              <dt>Observed point</dt>
              <dd class="jm-mono text-break">
                {{ formatPoint(status.readState?.observedPoint) }}
              </dd>
            </div>
            <div>
              <dt>Last complete point</dt>
              <dd class="jm-mono text-break">
                {{ formatPoint(status.readState?.lastCompletePoint) }}
              </dd>
            </div>
            <div>
              <dt>Reason</dt>
              <dd class="jm-mono">
                {{ isNonDijkstraEra ? 'LEIOS_INACTIVE_IN_ERA' : (status.readState?.reasonCode || 'none reported') }}
              </dd>
            </div>
            <div>
              <dt>Affected data</dt>
              <dd class="jm-mono">
                {{ isNonDijkstraEra ? `none (inactive in ${status.era})` : formatAffectedData(status.readState?.affectedData) }}
              </dd>
            </div>
          </dl>
        </div>

        <div
          v-if="!isNonDijkstraEra || status.keys?.length"
          class="jm-sub-panel mb-3"
        >
          <h2 class="jm-sub-panel-title">
            Public key history
          </h2>
          <p
            v-if="!status.keys?.length"
            class="text-secondary small mb-0"
          >
            No public keys returned.
          </p>
          <div
            v-for="key in status.keys"
            :key="key.keyId ?? key.publicKeyHex"
            class="jm-key-entry mb-2"
          >
            <dl class="jm-dl-grid mb-2">
              <div>
                <dt>Key ID</dt>
                <dd class="jm-mono">
                  {{ key.keyId }}
                </dd>
              </div>
              <div>
                <dt>Proof validated</dt>
                <dd>
                  <span
                    v-if="key.proofValidated"
                    class="small jm-text-emerald"
                  >
                    Verified
                  </span>
                  <span
                    v-else
                    class="jm-pill jm-pill-amber"
                  >
                    Not verified
                  </span>
                </dd>
              </div>
              <div class="jm-dl-full">
                <dt>Public key</dt>
                <dd class="jm-mono text-break">
                  {{ key.publicKeyHex || 'unavailable' }}
                </dd>
              </div>
              <div>
                <dt>Registration{{ statusHistorical ? ' (historical, not current)' : '' }}</dt>
                <dd class="jm-mono text-break">
                  {{ formatRegistration(key.registration) }}
                </dd>
              </div>
              <template v-if="key.registration">
                <div>
                  <dt>Effective epoch</dt>
                  <dd class="jm-mono">
                    {{ key.registration.effectiveEpoch ?? 'unavailable' }}
                  </dd>
                </div>
                <div>
                  <dt>Registration epoch</dt>
                  <dd class="jm-mono">
                    {{ key.registration.registrationEpoch ?? 'unavailable' }}
                  </dd>
                </div>
              </template>
              <div>
                <dt>Eligibility / snapshots{{ statusHistorical ? ' (historical, not current)' : '' }}</dt>
                <dd class="jm-mono text-break">
                  {{ formatEligibility(key.eligibility) }}
                </dd>
              </div>
              <div>
                <dt>Installation / loaded fingerprint</dt>
                <dd class="jm-mono text-break">
                  {{ formatInstallation(key.installation) }}
                </dd>
              </div>
            </dl>
            <BButton
              v-if="isDijkstraEra"
              variant="secondary"
              size="sm"
              :disabled="key.keyId == null || !targetReady() || !!pending"
              @click="requestKeyAction('install', key.keyId!)"
            >
              Install key
            </BButton>
          </div>
        </div>
      </template>

      <div
        v-if="isDijkstraEra"
        class="jm-sub-panel mb-3"
      >
        <div class="d-flex align-items-center justify-content-between flex-wrap gap-2 mb-2">
          <h2 class="jm-sub-panel-title mb-0">
            Key preparation and import
          </h2>
          <span class="small text-secondary text-break min-w-0">
            Era <span class="jm-mono text-light">{{ status?.era ?? 'unavailable' }}</span>, network
            <span
              class="jm-mono text-light"
              :title="status?.target?.networkKey ?? undefined"
            >{{ formatNetworkKey(status?.target?.networkKey) }}</span>
          </span>
        </div>
        <div class="mb-2">
          <label
            for="leios-signing-key"
            class="form-label"
          >Signing key envelope for import</label>
          <textarea
            id="leios-signing-key"
            v-model="signingKey"
            class="form-control jm-mono"
            autocomplete="off"
            rows="3"
          />
        </div>
        <div class="row g-2 mb-3">
          <div class="col-md-6">
            <label
              for="leios-public-key"
              class="form-label"
            >Claimed public key (optional)</label>
            <input
              id="leios-public-key"
              v-model="publicKeyHex"
              class="form-control jm-mono"
            >
          </div>
          <div class="col-md-6">
            <label
              for="leios-proof"
              class="form-label"
            >Claimed proof (optional)</label>
            <input
              id="leios-proof"
              v-model="proofOfPossessionHex"
              class="form-control jm-mono"
            >
          </div>
        </div>
        <div class="jm-action-group">
          <BButton
            variant="secondary"
            size="sm"
            :disabled="!canAct()"
            @click="requestKeyAction('prepare')"
          >
            Prepare key
          </BButton>
          <BButton
            variant="secondary"
            size="sm"
            :disabled="!canAct() || !signingKey"
            @click="requestKeyAction('import')"
          >
            Import key
          </BButton>
        </div>
        <p
          v-if="actionError"
          class="jm-text-rose small mt-2 mb-0"
        >
          {{ actionError }}
        </p>
        <p
          v-if="actionResult"
          class="jm-text-emerald small mt-2 mb-0"
        >
          {{ actionResult }}
        </p>
      </div>

      <div
        v-if="isDijkstraEra"
        class="jm-sub-panel mb-3"
      >
        <div
          v-if="targetHost"
          class="d-flex align-items-center justify-content-between flex-wrap gap-2 mb-2"
          data-testid="leios-host-preflight-readiness"
        >
          <span class="small text-secondary">
            Target host: <code class="jm-mono text-light">{{ targetHost.hostname }}</code>
          </span>
          <div class="d-flex align-items-center gap-3 flex-wrap small">
            <span
              v-if="targetHost.reachable === true"
              class="jm-text-emerald"
            >
              Reachable
            </span>
            <span
              v-else-if="targetHost.reachable === false"
              class="jm-pill jm-pill-rose"
            >
              Offline
            </span>
            <span
              v-if="targetHost.systemdActive === true"
              class="jm-text-emerald"
            >
              Systemd active
            </span>
            <span
              v-else-if="targetHost.systemdActive === false"
              class="jm-pill jm-pill-amber"
            >
              Systemd inactive
            </span>
            <span
              v-if="targetHost.passwordlessSudo === true"
              class="jm-text-emerald"
              data-testid="leios-sudo-status-badge"
            >
              Passwordless sudo
            </span>
            <span
              v-else-if="targetHost.passwordlessSudo === false"
              class="jm-pill jm-pill-amber"
              data-testid="leios-sudo-status-badge"
            >
              Sudo password required
            </span>
            <span
              v-else
              class="text-secondary"
              data-testid="leios-sudo-status-badge"
            >
              Sudo unverified
            </span>
          </div>
        </div>
        <label class="form-label d-block mb-1">
          Sudo password for installation (if needed)
          <input
            v-model="sudoPassword"
            class="form-control mt-1"
            type="password"
            :placeholder="targetHost?.passwordlessSudo === true ? 'Optional (passwordless sudo verified)' : (targetHost?.passwordlessSudo === false ? 'Enter sudo password (required on this host)' : '')"
            autocomplete="off"
          >
        </label>
        <p
          v-if="installResult"
          class="small mt-2 mb-0 jm-mono text-break"
        >
          Installation: {{ installResult.state }}; installed fingerprint: {{ installResult.installedFingerprint ?? 'unavailable' }}; loaded fingerprint: {{ installResult.loadedFingerprint ?? 'not observed' }}.
        </p>
        <p
          v-if="installError"
          class="jm-text-rose small mt-2 mb-0"
        >
          {{ installError }}
        </p>
      </div>

      <div class="jm-sub-panel">
        <h2 class="jm-sub-panel-title">
          Registration, rotation and retirement cancellation
        </h2>
        <div class="row g-2">
          <div class="col-md-4">
            <label class="form-label d-block">Action
              <select
                v-model="registrationAction"
                class="form-select mt-1"
                :disabled="!!pending || registrationBusy"
              >
                <option value="register">Register stake pool</option>
                <option
                  v-if="status?.era === 'dijkstra'"
                  value="rotate"
                >
                  Rotate voting key
                </option>
                <option value="cancel">Cancel scheduled retirement</option>
              </select>
            </label>
          </div>
          <div
            v-if="registrationAction !== 'cancel' && status?.era === 'dijkstra'"
            class="col-md-4"
          >
            <label class="form-label d-block">Prepared key
              <select
                v-model="registrationKeyId"
                class="form-select mt-1"
                :disabled="!!pending || registrationBusy"
              >
                <option :value="null">Select a key</option>
                <option
                  v-for="key in status?.keys?.filter(item => item.keyId != null && item.proofValidated)"
                  :key="key.keyId!"
                  :value="key.keyId"
                  :title="key.publicKeyHex"
                >
                  {{ formatKeyOption(key) }}
                </option>
              </select>
            </label>
          </div>
          <div class="col-md-4">
            <label class="form-label d-block">Fee payer
              <select
                v-model="registrationPayer"
                class="form-select mt-1"
                :disabled="!!pending || registrationBusy"
              >
                <option :value="null">Select an account</option>
                <option
                  v-for="option in store.registrationFeesSelectOptions()"
                  :key="option.value"
                  :value="option.value"
                >{{ option.text }}</option>
              </select>
            </label>
          </div>
        </div>
        <BButton
          class="mt-3"
          variant="primary"
          size="sm"
          :disabled="!canSubmitRegistration"
          @click="requestRegistration"
        >
          {{ registrationActionLabel(registrationAction) }}
        </BButton>
        <p
          v-if="status && !status.era"
          class="jm-text-amber small mt-2 mb-0"
        >
          Current chain era is unavailable from the observer node; registration actions are disabled until era evidence is established.
        </p>
        <p
          v-if="registrationError"
          class="jm-text-rose small mt-2 mb-0"
        >
          {{ registrationError }}
        </p>
      </div>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { BButton } from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import {
  classifyAuthorizationError,
  type SpendingPasswordErrorKind,
  type SpendingPasswordSummaryTone
} from '@/stores/spendingPasswordModal'
import { generateUUID } from '@/utils/filters'
import SpendingPasswordStep from '@/components/SpendingPasswordStep.vue'
import type { PoolRegistrationResult } from '@/types'

const props = defineProps<{ nodeId: number }>()
const store = useJorManagerStore()
const authStepRef = ref<InstanceType<typeof SpendingPasswordStep> | null>(null)

const node = computed(() => store.nodes.find(item => item.id === props.nodeId) as
  | (typeof store.nodes[number] & { hostId: number; poolId?: string | null })
  | undefined)
const targetHost = computed(() =>
  (node.value?.hostId != null ? store.hosts.find(item => item.id === node.value?.hostId) : null) ??
  node.value?.host ??
  null
)

type KeyView = {
  keyId: number | null
  publicKeyHex: string
  proofValidated?: boolean
  registration?: { current: boolean; future: boolean; registrationEpoch: string | null; effectiveEpoch: string | null; registrationEpochReason: string | null; scheduledRetirement: string | null } | null
  eligibility?: unknown
  installation?: unknown
}
type Status = {
  target?: { nodeId?: number; hostId?: number; networkKey?: string | null }
  era?: string | null
  keys?: KeyView[]
  readState?: { status?: string; asOf?: string; observedPoint?: unknown; lastCompletePoint?: unknown; reasonCode?: string; affectedData?: unknown }
}
const status = computed(() => {
  const result = store.leiosStatus as Status | null
  return result?.target?.nodeId === props.nodeId && result.target.hostId === node.value?.hostId ? result : null
})
const statusHistorical = computed(() => !store.connected || !!store.leiosStatusError ||
  !status.value?.readState || ['stale', 'unavailable'].includes(status.value.readState.status ?? 'unavailable'))
const isDijkstraEra = computed(() => status.value?.era?.toLowerCase() === 'dijkstra')
const isNonDijkstraEra = computed(() => !!status.value?.era && status.value.era.toLowerCase() !== 'dijkstra')

function truncateMiddle(value: string, head = 12, tail = 10): string {
  if (value.length <= head + tail + 1) return value
  return `${value.slice(0, head)}…${value.slice(-tail)}`
}

function formatKeyOption(key: KeyView): string {
  return `${key.keyId} — ${truncateMiddle(key.publicKeyHex, 12, 10)}`
}

function formatNetworkKey(networkKey: string | null | undefined): string {
  if (!networkKey) return 'unavailable'
  return truncateMiddle(networkKey, 28, 10)
}

function formatPoint(point: unknown): string {
  if (point == null) return 'not observed'
  if (typeof point === 'string') return point
  if (typeof point === 'object') {
    const { slot, hash } = point as { slot?: string | number; hash?: string }
    if (slot != null && hash) return `slot ${slot} (${hash.slice(0, 12)}…)`
    if (slot != null) return `slot ${slot}`
  }
  return String(point)
}

function formatAffectedData(data: unknown): string {
  if (data == null) return 'not reported'
  if (Array.isArray(data)) return data.length ? data.join(', ') : 'none'
  return String(data)
}

function formatRegistration(registration: KeyView['registration']): string {
  if (!registration) return 'not observed'
  const states: string[] = []
  if (registration.current) states.push('current')
  if (registration.future) states.push('future')
  if (registration.scheduledRetirement) states.push(`retiring epoch ${registration.scheduledRetirement}`)
  return states.length ? states.join(', ') : 'not registered'
}

function formatEligibility(eligibility: unknown): string {
  if (!eligibility) return 'not observed'
  if (typeof eligibility === 'string') return eligibility
  if (typeof eligibility === 'object') {
    const e = eligibility as { eligible?: boolean | null; selected?: boolean | null; expired?: boolean | null; markEpoch?: string | null; setEpoch?: string | null }
    const parts: string[] = []
    if (e.eligible != null) parts.push(`eligible: ${e.eligible ? 'yes' : 'no'}`)
    if (e.selected != null) parts.push(`selected: ${e.selected ? 'yes' : 'no'}`)
    if (e.expired != null) parts.push(`expired: ${e.expired ? 'yes' : 'no'}`)
    if (e.markEpoch) parts.push(`mark: ${e.markEpoch}`)
    if (e.setEpoch) parts.push(`set: ${e.setEpoch}`)
    return parts.length ? parts.join(', ') : 'not observed'
  }
  return String(eligibility)
}

function formatInstallation(installation: unknown): string {
  if (!installation) return 'not observed'
  if (typeof installation === 'string') return installation
  if (typeof installation === 'object') {
    const inst = installation as { state?: string; installedFingerprint?: string | null; loadedFingerprint?: string | null; stale?: boolean; error?: string | null }
    const parts: string[] = []
    if (inst.state) parts.push(inst.state)
    if (inst.stale) parts.push('stale')
    if (inst.installedFingerprint) parts.push(`installed: ${inst.installedFingerprint.slice(0, 12)}…`)
    if (inst.loadedFingerprint) parts.push(`loaded: ${inst.loadedFingerprint.slice(0, 12)}…`)
    if (inst.error) parts.push(`error: ${inst.error}`)
    return parts.length ? parts.join(', ') : 'not observed'
  }
  return String(installation)
}

const sudoPassword = ref('')
const signingKey = ref('')
const publicKeyHex = ref('')
const proofOfPossessionHex = ref('')
const pending = ref(false)
const actionError = ref('')
const actionResult = ref('')

type Target = { nodeId: number; hostId: number; poolId?: string; networkKey?: string }
type KeyAction = {
  intent: 'prepare' | 'import' | 'install'; requestId: string; target: Target; generation: number
  keyId?: number; signingKey?: string; publicKeyHex?: string; proofOfPossessionHex?: string; sudoPassword?: string
}
type KeyResult = { requestId: string; target: Target; key: KeyView }
type InstallResult = { requestId: string; target: Target; keyId: number; state: string; installedFingerprint: string | null; loadedFingerprint: string | null }
const installResult = ref<InstallResult | null>(null)
const installError = ref('')
let lastIntent = ''
let lastRequestId = ''
let clearingSecrets = false

watch([signingKey, publicKeyHex, proofOfPossessionHex], () => {
  if (!clearingSecrets) { lastIntent = ''; lastRequestId = '' }
}, { flush: 'sync' })

type RegistrationRequest = { requestId: string; nodeId: number; hostId: number; poolId: string | null; era: string; networkKey: string; generation: number; feePayerAccountId: number; keyId: number | null; action: 'register' | 'rotate' | 'cancel' }
const registrationAction = ref<'register' | 'rotate' | 'cancel'>('register')
const registrationKeyId = ref<number | null>(null)
const registrationPayer = ref<number | null>(null)
const registrationBusy = ref(false)
const registrationError = ref('')
let registrationRequestId = generateUUID()

interface PendingLeiosAuth {
  kind: 'registration' | 'key'
  actionLabel: string
  targetLabel: string
  summaryLabel: string
  summaryValue: string
  summaryTone: SpendingPasswordSummaryTone
  preserveNote: string
  registration?: RegistrationRequest
  keyAction?: KeyAction
}

const pendingAuth = ref<PendingLeiosAuth | null>(null)
const authErrorMessage = ref<string | null>(null)
const authErrorKind = ref<SpendingPasswordErrorKind | null>(null)

watch([registrationAction, registrationKeyId, registrationPayer, () => props.nodeId], () => {
  registrationRequestId = generateUUID()
}, { flush: 'sync' })

watch(() => status.value?.era, era => {
  if (era && era !== 'dijkstra' && registrationAction.value === 'rotate') {
    registrationAction.value = 'cancel'
  }
}, { immediate: true })

const canSubmitRegistration = computed(() => !!node.value && store.connected && !store.leiosStatusError && !pending.value && !registrationBusy.value &&
  ['dijkstra', 'conway'].includes(status.value?.era ?? '') && !!status.value?.target?.networkKey &&
  registrationPayer.value != null &&
  (status.value.era === 'conway'
    ? registrationAction.value !== 'rotate'
    : (registrationAction.value === 'cancel' || registrationKeyId.value != null)))

function registrationActionLabel(action: RegistrationRequest['action']): string {
  switch (action) {
    case 'rotate': return 'Rotate voting key'
    case 'cancel': return 'Cancel retirement'
    default: return 'Register stake pool'
  }
}

function cancelInlineAuth() {
  if (pending.value || registrationBusy.value) return
  pendingAuth.value = null
  authErrorMessage.value = null
  authErrorKind.value = null
}

function clearInlineValidationError() {
  if (authErrorKind.value === 'validation') {
    authErrorMessage.value = null
    authErrorKind.value = null
  }
}

function requestRegistration() {
  if (!canSubmitRegistration.value || !node.value || !status.value?.target?.networkKey || registrationPayer.value == null) return
  const networkKey = status.value.target.networkKey
  const data: RegistrationRequest = {
    requestId: registrationRequestId, nodeId: props.nodeId, hostId: node.value.hostId, poolId: node.value.poolId ?? null, era: status.value.era!, networkKey,
    generation: store.networkInvalidations[networkKey] ?? 0, feePayerAccountId: registrationPayer.value,
    keyId: registrationAction.value === 'cancel' || status.value.era === 'conway' ? null : registrationKeyId.value,
    action: registrationAction.value
  }
  const poolSuffix = node.value.poolId ? `${node.value.poolId.slice(0, 12)}…` : `node ${props.nodeId}`
  const feePayerText = store.registrationFeesSelectOptions().find(opt => opt.value === data.feePayerAccountId)?.text || `Account #${data.feePayerAccountId}`
  const summaryValue = data.keyId != null
    ? `Key #${data.keyId}, era ${data.era}, fee payer ${feePayerText}`
    : `Era ${data.era}, fee payer ${feePayerText}`

  authErrorMessage.value = null
  authErrorKind.value = null
  pendingAuth.value = {
    kind: 'registration',
    actionLabel: registrationActionLabel(data.action),
    targetLabel: `${node.value.name} (${poolSuffix})`,
    summaryLabel: 'Registration',
    summaryValue,
    summaryTone: data.action === 'cancel' ? 'amber' : 'cyan',
    preserveNote: '',
    registration: data
  }
}

async function submitRegistration(request: RegistrationRequest, password: string) {
  if (!canSubmitRegistration.value || request.requestId !== registrationRequestId || request.nodeId !== props.nodeId ||
      request.hostId !== node.value?.hostId || request.poolId !== (node.value?.poolId ?? null) || request.era !== status.value?.era || request.networkKey !== status.value?.target?.networkKey) {
    throw new Error('Pool registration context changed; review and submit again.')
  }
  registrationBusy.value = true
  registrationError.value = ''
  try {
    const { hostId: _hostId, poolId: _poolId, era: _era, networkKey, generation: _generation, ...payload } = request
    const result = await store.socketRequest<PoolRegistrationResult>(
      '/jormanager/leios/registration/submit', 'leios_registration_submitted', { ...payload, spendingPassword: password })
    if (result.requestId !== request.requestId || result.nodeId !== request.nodeId || result.networkKey !== networkKey ||
        result.action !== request.action || result.keyId !== request.keyId) throw new Error('Submission target does not match')
    if (!['submitted', 'confirmed'].includes(result.state)) throw new Error(`Transaction outcome: ${result.state}`)
    store.toastSuccess = { title: 'Pool action submitted', message: result.txId }
    if (registrationRequestId === request.requestId) registrationRequestId = generateUUID()
    pendingAuth.value = null
    refresh()
  } catch (error) {
    registrationError.value = error instanceof Error ? error.message : String(error)
    throw error
  } finally {
    registrationBusy.value = false
  }
}

function targetReady() {
  return !!node.value && store.connected && !store.leiosStatusError && !registrationBusy.value && status.value?.era === 'dijkstra' && !!status.value.target?.networkKey
}

function selectedTarget(): Target | null {
  if (!node.value || !status.value?.target?.networkKey) return null
  return { nodeId: props.nodeId, hostId: node.value.hostId, poolId: node.value.poolId || undefined, networkKey: status.value.target.networkKey }
}

function canAct() {
  return targetReady() && !pending.value
}

function keyActionLabel(intent: KeyAction['intent']): string {
  switch (intent) {
    case 'prepare': return 'Prepare Leios key'
    case 'import': return 'Import Leios key'
    case 'install': return 'Install Leios key'
  }
}

function keyActionSummary(intent: KeyAction['intent'], target: Target, keyId?: number): string {
  const networkLabel = target.networkKey ? formatNetworkKey(target.networkKey) : 'network'
  switch (intent) {
    case 'prepare':
      return `Generate new Leios keypair on ${networkLabel}`
    case 'import':
      return `Import staged signing key envelope (${networkLabel})`
    case 'install':
      return `Install key #${keyId ?? '—'} on node ${target.nodeId}${sudoPassword.value ? ' (sudo staged)' : ''}`
  }
}

function requestKeyAction(intent: KeyAction['intent'], keyId?: number) {
  const target = selectedTarget()
  if (!target || !canAct() || (intent === 'import' && !signingKey.value)) return
  const request: KeyAction = {
    intent, target, keyId, requestId: '', generation: store.networkInvalidations[target.networkKey!] ?? 0,
    ...(intent === 'import' ? { signingKey: signingKey.value, publicKeyHex: publicKeyHex.value || undefined,
      proofOfPossessionHex: proofOfPossessionHex.value || undefined } : {}),
    ...(intent === 'install' ? { sudoPassword: sudoPassword.value || undefined } : {})
  }
  const signature = JSON.stringify({ intent, target, keyId, generation: request.generation,
    publicKeyHex: request.publicKeyHex, proofOfPossessionHex: request.proofOfPossessionHex })
  if (signature !== lastIntent) {
    lastIntent = signature
    lastRequestId = generateUUID()
  }
  request.requestId = lastRequestId
  const nodeName = node.value?.name ?? `Node #${props.nodeId}`

  authErrorMessage.value = null
  authErrorKind.value = null
  pendingAuth.value = {
    kind: 'key',
    actionLabel: keyActionLabel(intent),
    targetLabel: `${nodeName} @ Host #${target.hostId}`,
    summaryLabel: 'Key material',
    summaryValue: keyActionSummary(intent, target, keyId),
    summaryTone: intent === 'install' ? 'amber' : 'emerald',
    preserveNote: intent === 'prepare' ? '' : 'Your staged key and sudo credentials remain intact.',
    keyAction: request
  }
}

async function submitKeyAction(request: KeyAction, password: string) {
  const network = request.target.networkKey!
  if (!password || !canAct() || JSON.stringify(request.target) !== JSON.stringify(selectedTarget()) ||
      (store.networkInvalidations[network] ?? 0) !== request.generation ||
      (request.intent === 'import' && (request.signingKey !== signingKey.value ||
        request.publicKeyHex !== (publicKeyHex.value || undefined) ||
        request.proofOfPossessionHex !== (proofOfPossessionHex.value || undefined))) ||
      (request.intent === 'install' && request.sudoPassword !== (sudoPassword.value || undefined))) {
    throw new Error('Key action target or staged inputs changed; submit again.')
  }
  pending.value = true
  actionError.value = ''; actionResult.value = ''; installError.value = ''; installResult.value = null
  const { generation: _generation, ...payload } = request
  const responseType = request.intent === 'install' ? 'leios_key_installation' :
    request.intent === 'prepare' ? 'leios_key_prepared' : 'leios_key_imported'
  const { intent, ...installPayload } = payload
  try {
    const result = await store.socketRequest<KeyResult | InstallResult>(
      `/jormanager/leios/key/${intent}`,
      responseType,
      { ...(intent === 'install' ? installPayload : payload), spendingPassword: password }
    )
    if (result.requestId !== request.requestId || result.target.nodeId !== request.target.nodeId ||
        result.target.hostId !== request.target.hostId || result.target.poolId !== request.target.poolId ||
        result.target.networkKey !== network || (intent === 'install' && (result as InstallResult).keyId !== request.keyId)) {
      throw new Error('Action target does not match')
    }
    payload.signingKey = undefined; payload.sudoPassword = undefined
    installPayload.signingKey = undefined; installPayload.sudoPassword = undefined
    request.signingKey = undefined; request.sudoPassword = undefined
    clearingSecrets = true
    signingKey.value = ''; sudoPassword.value = ''
    clearingSecrets = false
    if (intent === 'install') installResult.value = result as InstallResult
    else if (intent === 'import') actionResult.value = `Key ${(result as KeyResult).key?.keyId ?? 'unavailable'} imported.`
    else actionResult.value = `Key ${(result as KeyResult).key?.keyId ?? 'unavailable'} prepared.`
    lastIntent = ''; lastRequestId = ''
    pendingAuth.value = null
    refresh()
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error)
    if (intent === 'install') installError.value = message
    else actionError.value = message
    throw error
  } finally {
    pending.value = false
  }
}

async function submitInlineAuth(rawPassword: string) {
  if (!pendingAuth.value || pending.value || registrationBusy.value) return
  if (rawPassword.trim().length === 0) {
    authErrorKind.value = 'validation'
    authErrorMessage.value = 'Enter your spending password to continue.'
    authStepRef.value?.focusInput()
    return
  }

  const auth = pendingAuth.value
  authErrorMessage.value = null
  authErrorKind.value = null
  try {
    if (auth.kind === 'registration' && auth.registration) {
      await submitRegistration(auth.registration, rawPassword)
    } else if (auth.kind === 'key' && auth.keyAction) {
      await submitKeyAction(auth.keyAction, rawPassword)
    }
  } catch (error) {
    const classified = classifyAuthorizationError(error, auth.preserveNote)
    authErrorKind.value = classified.kind
    authErrorMessage.value = classified.message
    authStepRef.value?.focusInput()
  }
}

function refresh() {
  if (!node.value || !store.connected) return
  store.requestLeiosStatus({ nodeId: props.nodeId, hostId: node.value.hostId, poolId: node.value.poolId || undefined })
}

onMounted(() => {
  refresh()
})
watch(() => store.connected, connected => { if (connected) refresh() })
onUnmounted(() => {
  pendingAuth.value = null
  clearingSecrets = true
  signingKey.value = ''
  sudoPassword.value = ''
  clearingSecrets = false
})
</script>

<style scoped>
.jm-dl-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0.65rem 1rem;
}

.jm-dl-full {
  grid-column: 1 / -1;
}

.jm-dl-grid dt {
  font-size: 0.72rem;
  text-transform: uppercase;
  letter-spacing: 0.05em;
  color: var(--jm-text-muted);
  font-weight: 600;
}

.jm-dl-grid dd {
  margin: 0.1rem 0 0;
  font-size: 0.83rem;
  color: var(--jm-text-primary);
}

.jm-key-entry {
  background: var(--jm-bg-surface);
  border-radius: var(--jm-radius-sm);
  padding: 0.875rem;
}
</style>
