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
      <!-- Header -->
      <div class="d-flex align-items-center justify-content-between flex-wrap gap-2 mb-3">
        <div class="min-w-0">
          <p
            v-if="node"
            class="mb-0 text-break"
          >
            Stake Pool <strong class="jm-mono">{{ node.name }}</strong>
            <span
              v-if="node.poolId"
              class="text-secondary small ms-2"
            >
              Pool ID <span class="jm-mono">{{ truncateMiddle(node.poolId, 12, 8) }}</span>
              <button
                v-b-tooltip.hover.right.body="'Copy Pool ID'"
                type="button"
                class="jm-icon-btn cyan jm-mini-copy ms-1"
                aria-label="Copy Pool ID"
                @click="copyText(node.poolId, 'Pool ID')"
              >
                <font-awesome-icon
                  :icon="['fas', 'copy']"
                  aria-hidden="true"
                />
              </button>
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
          :disabled="!node || !store.connected || isStatusLoading"
          @click="refresh"
        >
          {{ isStatusLoading ? 'Refreshing…' : 'Refresh status' }}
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

      <!-- Single Layout-Matched Loading Skeleton -->
      <div
        v-if="isStatusLoading && !status"
        class="jm-sub-panel mb-3"
        aria-busy="true"
        aria-label="Loading Leios key status"
        data-testid="leios-loading-skeleton"
      >
        <div
          class="jm-skeleton-block mb-3"
          style="height: 16px; width: 35%;"
        />
        <div class="row g-2 mb-3">
          <div
            v-for="n in 4"
            :key="n"
            class="col-sm-3"
          >
            <div
              class="jm-skeleton-block"
              style="height: 44px; width: 100%;"
            />
          </div>
        </div>
        <div
          class="jm-skeleton-block mb-2"
          style="height: 68px; width: 100%;"
        />
        <div
          class="jm-skeleton-block"
          style="height: 48px; width: 85%;"
        />
      </div>

      <template v-else>
        <!-- Non-Dijkstra Era Notice -->
        <div
          v-if="isNonDijkstraEra"
          class="alert alert-info py-2 small mb-3"
          role="status"
        >
          Leios voting keys require the Dijkstra era (current era: <strong class="jm-mono">{{ status?.era }}</strong>).
        </div>

        <p
          v-if="status && !status.era"
          class="jm-text-amber small mb-3"
        >
          Current chain era is unavailable from the observer node; Leios actions are disabled until era evidence is established.
        </p>

        <!-- Guided 4-Step Lifecycle Progress (Dijkstra Era) -->
        <div
          v-if="isDijkstraEra"
          class="jm-sub-panel mb-3"
          data-testid="leios-lifecycle-steps"
        >
          <div class="d-flex align-items-center justify-content-between flex-wrap gap-2 mb-2">
            <h2 class="jm-sub-panel-title mb-0">
              {{ hasCurrentOnChainKey ? 'Key rotation workflow' : 'Leios key setup workflow' }}
            </h2>
            <span class="small text-secondary text-break min-w-0">
              Era <span class="jm-mono text-light">{{ status?.era }}</span>, network
              <span
                class="jm-mono text-light"
                :title="status?.target?.networkKey ?? undefined"
              >{{ formatNetworkKey(status?.target?.networkKey) }}</span>
            </span>
          </div>

          <ol class="jm-leios-steps mb-2">
            <li
              v-for="step in lifecycleSteps"
              :key="step.key"
              class="jm-leios-step"
              :class="`jm-leios-step--${step.state}`"
            >
              <span class="jm-leios-step-num jm-mono">{{ step.index }}</span>
              <span class="jm-leios-step-label">{{ step.label }}</span>
            </li>
          </ol>

          <div
            v-if="nextStepGuidance"
            class="jm-leios-guidance d-flex align-items-center justify-content-between flex-wrap gap-2"
            data-testid="leios-next-step"
          >
            <span class="small">
              <strong :class="nextStepGuidance.toneClass">{{ nextStepGuidance.title }}:</strong>
              <span class="text-secondary ms-1">{{ nextStepGuidance.detail }}</span>
            </span>
            <BButton
              v-if="isPendingRestart && producerNodeId != null"
              variant="warning"
              size="sm"
              :disabled="restartingProducer || !store.connected"
              data-testid="leios-restart-producer-btn"
              @click="restartProducer"
            >
              {{ restartingProducer ? `Restarting ${producerName}…` : `Restart ${producerName}` }}
            </BButton>
          </div>
          <p
            v-if="restartMessage"
            class="jm-text-emerald small mt-2 mb-0"
          >
            {{ restartMessage }}
          </p>
          <p
            v-if="restartError"
            class="jm-text-rose small mt-2 mb-0"
          >
            {{ restartError }}
          </p>
        </div>

        <!-- Voting Keys (Prepare, Import, Install) -->
        <div
          v-if="isDijkstraEra || (status?.keys?.length ?? 0) > 0"
          class="jm-sub-panel mb-3"
        >
          <div class="d-flex align-items-center justify-content-between flex-wrap gap-2 mb-2">
            <h2 class="jm-sub-panel-title mb-0">
              Voting keys
            </h2>
            <div
              v-if="isDijkstraEra"
              class="jm-action-group"
            >
              <BButton
                :variant="validatedKeys.length === 0 ? 'primary' : 'secondary'"
                size="sm"
                :disabled="!canAct()"
                @click="requestKeyAction('prepare')"
              >
                Prepare key
              </BButton>
              <BButton
                variant="secondary"
                size="sm"
                :aria-expanded="showImportForm"
                data-testid="toggle-import-key-btn"
                @click="showImportForm = !showImportForm"
              >
                {{ showImportForm ? 'Hide import' : 'Import key…' }}
              </BButton>
            </div>
          </div>

          <!-- Target Host Readiness Strip -->
          <div
            v-if="isDijkstraEra && targetHost"
            class="d-flex align-items-center justify-content-between flex-wrap gap-2 mb-2 small"
            data-testid="leios-host-preflight-readiness"
          >
            <span class="text-secondary">
              Producer host: <code class="jm-mono text-light">{{ targetHost.hostname }}</code>
              <span
                v-if="status?.usesBulkCredentials === true"
                class="ms-2 jm-text-emerald"
                data-testid="leios-bulk-mode-label"
              >
                Bulk credentials (no sudo required)
              </span>
            </span>
            <div class="d-flex align-items-center gap-3 flex-wrap">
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
              <template v-if="status?.usesBulkCredentials !== true">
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
              </template>
            </div>
          </div>

          <!-- Inline Sudo Password Input (only when non-bulk install may require sudo) -->
          <div
            v-if="isDijkstraEra && showSudoInput"
            class="mb-3"
            data-testid="leios-sudo-input-group"
          >
            <label
              for="leios-sudo-password"
              class="form-label mb-1"
            >Sudo password for installation (if needed)</label>
            <input
              id="leios-sudo-password"
              v-model="sudoPassword"
              class="form-control"
              type="password"
              :placeholder="targetHost?.passwordlessSudo === false ? 'Enter sudo password (required on this host)' : 'Optional if passwordless sudo is configured'"
              autocomplete="off"
            >
          </div>

          <!-- Collapsible Manual Import Form -->
          <div
            v-if="isDijkstraEra && showImportForm"
            class="jm-key-entry mb-3"
            data-testid="leios-import-form"
          >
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
            class="jm-text-rose small mb-2"
          >
            {{ actionError }}
          </p>
          <p
            v-if="actionResult"
            class="jm-text-emerald small mb-2"
          >
            {{ actionResult }}
          </p>
          <p
            v-if="installResult"
            class="small mb-2 jm-mono text-break jm-text-emerald"
          >
            Installed key #{{ installResult.keyId }} (fingerprint {{ truncateMiddle(installResult.installedFingerprint ?? 'unavailable', 12, 8) }}). Restart {{ producerName }} to activate.
          </p>
          <p
            v-if="installError"
            class="jm-text-rose small mb-2"
          >
            {{ installError }}
          </p>

          <!-- Key Cards -->
          <p
            v-if="!status?.keys?.length"
            class="text-secondary small mb-0"
          >
            No public keys returned.
          </p>
          <div
            v-for="key in status?.keys"
            :key="key.keyId ?? key.publicKeyHex"
            class="jm-key-entry mb-2"
          >
            <div class="d-flex align-items-center justify-content-between flex-wrap gap-2 mb-2">
              <div class="d-flex align-items-center gap-2 flex-wrap">
                <span class="jm-mono fw-semibold">Key {{ key.keyId ?? '—' }}</span>
                <span
                  v-if="key.registration?.current"
                  class="small jm-text-emerald"
                >
                  Active on-chain<template v-if="key.registration.effectiveEpoch"> (Ep {{ key.registration.effectiveEpoch }})</template>
                </span>
                <span
                  v-else-if="key.registration?.future"
                  class="small jm-text-cyan"
                >
                  Scheduled on-chain
                </span>
                <span
                  v-else-if="isDijkstraEra"
                  class="jm-pill jm-pill-amber"
                >
                  Not registered
                </span>
                <span
                  v-if="isKeyInstalled(key) && isPendingRestart"
                  class="jm-pill jm-pill-amber"
                >
                  Restart needed
                </span>
                <span
                  v-else-if="isKeyInstalled(key)"
                  class="small jm-text-emerald"
                >
                  Installed
                </span>
                <span
                  v-else-if="isDijkstraEra && key.keyId != null"
                  class="jm-pill jm-pill-amber"
                >
                  Not installed
                </span>
                <span
                  v-if="!key.proofValidated"
                  class="jm-pill jm-pill-amber"
                >
                  Not verified
                </span>
              </div>
              <BButton
                v-if="isDijkstraEra"
                :variant="!isKeyInstalled(key) ? 'primary' : 'secondary'"
                size="sm"
                :disabled="key.keyId == null || !targetReady() || !!pending"
                @click="requestKeyAction('install', key.keyId!)"
              >
                {{ isKeyInstalled(key) ? 'Reinstall key' : 'Install key' }}
              </BButton>
            </div>

            <dl class="jm-dl-grid mb-0">
              <div class="jm-dl-full">
                <dt>Public key</dt>
                <dd class="jm-mono text-break d-flex align-items-start gap-2 flex-wrap">
                  <span>{{ isKeyExpanded(key) ? (key.publicKeyHex || 'unavailable') : truncateMiddle(key.publicKeyHex || 'unavailable', 24, 16) }}</span>
                  <button
                    v-if="(key.publicKeyHex?.length ?? 0) > 44"
                    type="button"
                    class="btn btn-link btn-sm p-0 text-decoration-none jm-text-cyan"
                    @click="toggleKeyExpanded(key)"
                  >
                    {{ isKeyExpanded(key) ? 'Hide' : 'Show full' }}
                  </button>
                  <button
                    v-if="key.publicKeyHex"
                    v-b-tooltip.hover.right.body="'Copy public key'"
                    type="button"
                    class="jm-icon-btn cyan jm-mini-copy"
                    aria-label="Copy public key"
                    @click="copyText(key.publicKeyHex, 'Public key')"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'copy']"
                      aria-hidden="true"
                    />
                  </button>
                </dd>
              </div>
              <div>
                <dt>Registration{{ statusHistorical ? ' (historical)' : '' }}</dt>
                <dd class="jm-mono text-break">
                  {{ formatRegistration(key.registration) }}
                </dd>
              </div>
              <div>
                <dt>Installation</dt>
                <dd class="jm-mono text-break">
                  {{ formatInstallation(key.installation) }}
                </dd>
              </div>
              <div v-if="key.eligibility">
                <dt>Eligibility / snapshots{{ statusHistorical ? ' (historical)' : '' }}</dt>
                <dd class="jm-mono text-break">
                  {{ formatEligibility(key.eligibility) }}
                </dd>
              </div>
              <div v-if="key.registration?.registrationEpoch">
                <dt>Registration epoch</dt>
                <dd class="jm-mono">
                  {{ key.registration.registrationEpoch }}
                </dd>
              </div>
            </dl>
          </div>
        </div>

        <!-- On-Chain Registration / Rotation (Dijkstra only) -->
        <div
          v-if="isDijkstraEra"
          class="jm-sub-panel mb-3"
          data-testid="leios-registration-panel"
        >
          <div class="d-flex align-items-center justify-content-between flex-wrap gap-2 mb-2">
            <h2 class="jm-sub-panel-title mb-0">
              {{ registrationMode === 'rotate' ? 'On-chain key rotation' : 'On-chain key registration' }}
            </h2>
            <span
              v-if="registrationMode === 'rotate'"
              class="small text-secondary"
            >
              Existing active key stays loaded in credentials until the epoch transition
            </span>
          </div>
          <div class="row g-2">
            <div class="col-md-6">
              <label class="form-label d-block">Prepared key
                <select
                  v-model="registrationKeyId"
                  class="form-select mt-1"
                  :disabled="!!pending || registrationBusy"
                  data-testid="leios-key-select"
                >
                  <option :value="null">Select a key</option>
                  <option
                    v-for="key in validatedKeys"
                    :key="key.keyId!"
                    :value="key.keyId"
                    :title="key.publicKeyHex"
                  >
                    {{ formatKeyOption(key) }}
                  </option>
                </select>
              </label>
            </div>
            <div class="col-md-6">
              <label class="form-label d-block">Fee payer
                <select
                  v-model="registrationPayer"
                  class="form-select mt-1"
                  :disabled="!!pending || registrationBusy"
                  data-testid="leios-fee-payer-select"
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
          <p
            v-if="selectedKeyUninstalledWarning"
            class="jm-text-amber small mt-2 mb-0"
            data-testid="leios-uninstalled-warning"
          >
            {{ selectedKeyUninstalledWarning }}
          </p>
          <BButton
            class="mt-3"
            :variant="isReadyForOnChainRegistration ? 'primary' : 'secondary'"
            size="sm"
            :disabled="!canSubmitRegistration"
            data-testid="leios-register-submit-btn"
            @click="requestRegistration"
          >
            {{ registrationActionLabel(registrationMode) }}
          </BButton>
          <p
            v-if="registrationError"
            class="jm-text-rose small mt-2 mb-0"
          >
            {{ registrationError }}
          </p>
        </div>

        <!-- Live Leios Kernel Participation (Dijkstra only) -->
        <div
          v-if="isDijkstraEra"
          class="jm-sub-panel mb-3"
          data-testid="leios-live-participation"
        >
          <div class="d-flex align-items-center justify-content-between flex-wrap gap-2 mb-2">
            <h2 class="jm-sub-panel-title mb-0">
              Live participation
            </h2>
            <span
              v-if="liveTelemetry?.scopedToProducer"
              class="small text-secondary"
              data-testid="leios-producer-scope-note"
            >
              Reported by producer <span class="jm-mono text-light">{{ producerName }}</span>
            </span>
          </div>

          <div
            v-if="status?.leiosTracingConfigured === false && !hasLiveTelemetryEvents"
            class="alert alert-info py-2 small mb-2"
            role="status"
            data-testid="leios-tracing-hint"
          >
            Enable Leios tracing in Node Config (<span class="jm-mono">Leios.Voting.*</span> and <span class="jm-mono">Forge.Loop.ForgedEndorserBlock</span> at <span class="jm-mono">Info</span>) and restart <strong class="jm-mono">{{ producerName }}</strong> to see live BLS votes and EB forging here. On-chain EB history still updates automatically in Blocks.
          </div>

          <dl class="jm-dl-grid mb-0">
            <div>
              <dt>BLS votes cast</dt>
              <dd class="jm-mono">
                <span :class="(liveTelemetry?.votesCast ?? 0) > 0 ? 'jm-text-emerald fw-semibold' : 'text-secondary'">
                  {{ liveTelemetry?.votesCast ?? 0 }}
                </span>
                <span
                  v-if="liveTelemetry?.lastVoteSlot != null"
                  class="text-secondary small ms-1"
                >(slot {{ liveTelemetry.lastVoteSlot.toLocaleString() }})</span>
              </dd>
            </div>
            <div>
              <dt>Votes skipped</dt>
              <dd class="jm-mono">
                <span>{{ liveTelemetry?.votesSkipped ?? 0 }}</span>
                <span
                  v-if="liveNotVotedSummary"
                  class="text-secondary small ms-1"
                >({{ liveNotVotedSummary }})</span>
              </dd>
            </div>
            <div>
              <dt>EBs forged / CertRBs</dt>
              <dd class="jm-mono">
                <span :class="(liveTelemetry?.ebsForged ?? 0) > 0 ? 'jm-text-cyan fw-semibold' : ''">
                  {{ liveTelemetry?.ebsForged ?? 0 }}
                </span>
                <span class="text-secondary"> / {{ liveTelemetry?.certRbsForged ?? 0 }}</span>
                <span
                  v-if="liveTelemetry?.lastEbForgedSlot != null"
                  class="text-secondary small ms-1"
                >(slot {{ liveTelemetry.lastEbForgedSlot.toLocaleString() }})</span>
              </dd>
            </div>
            <div>
              <dt>Leios warnings</dt>
              <dd class="jm-mono">
                <span
                  v-if="liveWarningCount > 0"
                  class="jm-pill"
                  :class="((liveTelemetry?.dbWarnings ?? 0) + (liveTelemetry?.aggregationFailures ?? 0)) > 0 ? 'jm-pill-rose' : 'jm-pill-amber'"
                >
                  {{ liveWarningCount }}<template v-if="liveTelemetry?.lastWarningDetail"> · {{ liveTelemetry.lastWarningDetail }}</template>
                </span>
                <span
                  v-else
                  class="text-secondary"
                >0</span>
              </dd>
            </div>
          </dl>
        </div>

        <!-- Collapsible Observation Diagnostics -->
        <div
          v-if="status"
          class="jm-sub-panel"
        >
          <button
            type="button"
            class="jm-disclosure-trigger d-flex align-items-center justify-content-between w-100"
            :aria-expanded="showObservationDetails"
            data-testid="toggle-observation-details-btn"
            @click="showObservationDetails = !showObservationDetails"
          >
            <span class="jm-sub-panel-title mb-0">Observation details</span>
            <span class="d-flex align-items-center gap-2">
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
              <span class="small text-secondary">{{ showObservationDetails ? 'Hide' : 'Show' }}</span>
            </span>
          </button>
          <dl
            v-if="showObservationDetails"
            class="jm-dl-grid mt-3 mb-0"
            data-testid="leios-observation-details"
          >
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
            <div class="jm-dl-full">
              <dt>Affected data</dt>
              <dd class="jm-mono">
                {{ isNonDijkstraEra ? `none (inactive in ${status.era})` : formatAffectedData(status.readState?.affectedData) }}
              </dd>
            </div>
          </dl>
        </div>
      </template>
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
import type { LeiosNodeLiveTelemetry, PoolRegistrationResult } from '@/types'

const props = defineProps<{ nodeId: number }>()
const store = useJorManagerStore()
const authStepRef = ref<InstanceType<typeof SpendingPasswordStep> | null>(null)

const node = computed(() => store.nodes.find(item => item.id === props.nodeId) as
  | (typeof store.nodes[number] & { hostId: number; poolId?: string | null; parentId?: number | null })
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
  installation?: { state?: string; installedFingerprint?: string | null; loadedFingerprint?: string | null; stale?: boolean; error?: string | null } | string | null
}
type Status = {
  target?: { nodeId?: number; hostId?: number; networkKey?: string | null }
  era?: string | null
  keys?: KeyView[]
  readState?: { status?: string; asOf?: string; observedPoint?: unknown; lastCompletePoint?: unknown; reasonCode?: string; affectedData?: unknown }
  producerNodeId?: number | null
  producerNodeName?: string | null
  usesBulkCredentials?: boolean | null
  pendingRestart?: boolean
  liveTelemetry?: LeiosNodeLiveTelemetry | null
  leiosTracingConfigured?: boolean | null
}
const status = computed(() => {
  const result = store.leiosStatus as Status | null
  return result?.target?.nodeId === props.nodeId && result.target.hostId === node.value?.hostId ? result : null
})
const isStatusLoading = computed(() =>
  store.leiosStatusRequest?.nodeId === props.nodeId && store.leiosStatusRequest?.hostId === node.value?.hostId
)
const statusHistorical = computed(() => !store.connected || !!store.leiosStatusError ||
  !status.value?.readState || ['stale', 'unavailable'].includes(status.value.readState.status ?? 'unavailable'))
const isDijkstraEra = computed(() => status.value?.era?.toLowerCase() === 'dijkstra')
const isNonDijkstraEra = computed(() => !!status.value?.era && status.value.era.toLowerCase() !== 'dijkstra')

const producerNodeId = computed(() => {
  if (status.value?.producerNodeId != null) return status.value.producerNodeId
  if (node.value?.type === 'pool' && node.value.parentId != null) return node.value.parentId
  return node.value?.id ?? null
})
const producerName = computed(() => {
  if (status.value?.producerNodeName) return status.value.producerNodeName
  if (producerNodeId.value != null) {
    return store.nodes.find(n => n.id === producerNodeId.value)?.name ?? node.value?.name ?? 'Block Producer'
  }
  return node.value?.name ?? 'Block Producer'
})
const isPendingRestart = computed(() =>
  status.value?.pendingRestart === true ||
  node.value?.leiosPendingRestart === true ||
  (producerNodeId.value != null && store.nodes.find(n => n.id === producerNodeId.value)?.leiosPendingRestart === true)
)

const liveTelemetry = computed<LeiosNodeLiveTelemetry | null>(() => {
  const fromStore = producerNodeId.value != null ? store.leiosLiveTelemetryByNode[producerNodeId.value] : undefined
  const fromStatus = status.value?.liveTelemetry ?? null
  if (fromStore) {
    return {
      ...fromStore,
      scopedToProducer: fromStore.scopedToProducer || fromStatus?.scopedToProducer || node.value?.type === 'pool'
    }
  }
  return fromStatus
})

const hasLiveTelemetryEvents = computed(() => {
  const t = liveTelemetry.value
  if (!t) return false
  return (
    t.votesCast +
    t.votesSkipped +
    t.ebsForged +
    t.certRbsForged +
    t.quorumCertified +
    t.quorumMissed +
    t.aggregationFailures +
    t.dbWarnings
  ) > 0
})

const liveWarningCount = computed(() =>
  (liveTelemetry.value?.aggregationFailures ?? 0) +
  (liveTelemetry.value?.quorumMissed ?? 0) +
  (liveTelemetry.value?.dbWarnings ?? 0)
)

const liveNotVotedSummary = computed(() => {
  const reasons = liveTelemetry.value?.votesSkippedByReason
  if (!reasons) return ''
  return Object.entries(reasons)
    .filter(([, count]) => count > 0)
    .sort((a, b) => b[1] - a[1])
    .slice(0, 3)
    .map(([reason, count]) => `${reason}: ${count}`)
    .join(', ')
})

const validatedKeys = computed(() => (status.value?.keys ?? []).filter(item => item.keyId != null && item.proofValidated))
const hasCurrentOnChainKey = computed(() => (status.value?.keys ?? []).some(k => k.registration?.current === true))
const hasRegisteredOnChainKey = computed(() => (status.value?.keys ?? []).some(k => k.registration?.current === true || k.registration?.future === true))

function isKeyInstalled(key: KeyView): boolean {
  if (!key.installation || typeof key.installation !== 'object') return false
  return key.installation.state === 'installed'
}

const hasAnyInstalledKey = computed(() => validatedKeys.value.some(isKeyInstalled))
const showSudoInput = computed(() =>
  status.value?.usesBulkCredentials !== true && targetHost.value?.passwordlessSudo !== true
)

const registrationMode = computed<'register' | 'rotate'>(() => (hasCurrentOnChainKey.value ? 'rotate' : 'register'))

type StepState = 'done' | 'current' | 'warning' | 'pending'
const lifecycleSteps = computed<Array<{ key: string; index: number; label: string; state: StepState }>>(() => {
  const prepared = validatedKeys.value.length > 0
  const installed = hasAnyInstalledKey.value
  const restarted = installed && !isPendingRestart.value
  const registered = hasRegisteredOnChainKey.value && installed

  return [
    { key: 'prepare', index: 1, label: 'Prepare key', state: prepared ? 'done' : 'current' },
    { key: 'install', index: 2, label: 'Install on producer', state: installed ? 'done' : (prepared ? 'current' : 'pending') },
    { key: 'restart', index: 3, label: `Restart ${producerName.value}`, state: restarted ? 'done' : (isPendingRestart.value ? 'warning' : 'pending') },
    { key: 'register', index: 4, label: registrationMode.value === 'rotate' ? 'Rotate on-chain' : 'Register on-chain', state: registered && !isPendingRestart.value ? 'done' : (restarted ? 'current' : 'pending') }
  ]
})

const nextStepGuidance = computed<{ title: string; detail: string; toneClass: string } | null>(() => {
  if (!isDijkstraEra.value) return null
  if (validatedKeys.value.length === 0) {
    return {
      title: 'Step 1 — Prepare a voting key',
      detail: 'Generate a new Leios BLS keypair (or import an existing envelope), then install it on the Block Producer before registering on-chain.',
      toneClass: 'jm-text-cyan'
    }
  }
  if (!hasAnyInstalledKey.value) {
    return {
      title: 'Step 2 — Install key on producer',
      detail: `Install a prepared key onto ${producerName.value} so cardano-node has the signing key before voting begins.`,
      toneClass: 'jm-text-amber'
    }
  }
  if (isPendingRestart.value) {
    return {
      title: `Step 3 — Restart ${producerName.value}`,
      detail: `A newly installed Leios key is on disk. Restart ${producerName.value} so cardano-node loads it.`,
      toneClass: 'jm-text-amber'
    }
  }
  if (!hasRegisteredOnChainKey.value) {
    return {
      title: 'Step 4 — Register key on-chain',
      detail: 'Your voting key is installed on the Block Producer. Select it below and submit the pool registration transaction.',
      toneClass: 'jm-text-cyan'
    }
  }
  return {
    title: 'Active',
    detail: 'Voting key is installed and registered on-chain. To rotate later, prepare and install a new key, restart the producer, then submit a rotation.',
    toneClass: 'jm-text-emerald'
  }
})

const isReadyForOnChainRegistration = computed(() =>
  hasAnyInstalledKey.value && !isPendingRestart.value && !hasRegisteredOnChainKey.value
)

const selectedKeyUninstalledWarning = computed(() => {
  if (registrationKeyId.value == null) return ''
  const selected = validatedKeys.value.find(k => k.keyId === registrationKeyId.value)
  if (!selected || isKeyInstalled(selected)) return ''
  return `Key #${selected.keyId} is not installed on ${producerName.value} yet. Installing and restarting before submitting on-chain is recommended.`
})

const showImportForm = ref(false)
const showObservationDetails = ref(false)
const expandedKeys = ref<Record<string, boolean>>({})
const restartingProducer = ref(false)
const restartMessage = ref('')
const restartError = ref('')

function keyExpandId(key: KeyView): string {
  return String(key.keyId ?? key.publicKeyHex)
}

function isKeyExpanded(key: KeyView): boolean {
  return expandedKeys.value[keyExpandId(key)] === true
}

function toggleKeyExpanded(key: KeyView) {
  const id = keyExpandId(key)
  expandedKeys.value = { ...expandedKeys.value, [id]: !expandedKeys.value[id] }
}

function copyText(value: string, label: string) {
  navigator.clipboard?.writeText(value).then(
    () => { store.toastInfo = { title: label, message: 'Copied to clipboard' } },
    () => { store.toastError = { title: label, message: 'Copy to clipboard failed.' } }
  )
}

function truncateMiddle(value: string, head = 12, tail = 10): string {
  if (value.length <= head + tail + 1) return value
  return `${value.slice(0, head)}…${value.slice(-tail)}`
}

function formatKeyOption(key: KeyView): string {
  const tags: string[] = []
  if (key.registration?.current) tags.push('Active')
  else if (key.registration?.future) tags.push('Scheduled')
  if (isKeyInstalled(key)) tags.push('Installed')
  const suffix = tags.length ? ` (${tags.join(', ')})` : ''
  return `${key.keyId} — ${truncateMiddle(key.publicKeyHex, 12, 10)}${suffix}`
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

type RegistrationRequest = { requestId: string; nodeId: number; hostId: number; poolId: string | null; era: string; networkKey: string; generation: number; feePayerAccountId: number; keyId: number | null; action: 'register' | 'rotate' }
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

watch([registrationMode, registrationKeyId, registrationPayer, () => props.nodeId], () => {
  registrationRequestId = generateUUID()
}, { flush: 'sync' })

watch(validatedKeys, keys => {
  if (registrationKeyId.value != null && !keys.some(k => k.keyId === registrationKeyId.value)) {
    registrationKeyId.value = null
  }
  if (registrationKeyId.value == null && keys.length > 0) {
    const preferred =
      keys.find(k => isKeyInstalled(k) && !k.registration?.current) ??
      keys.find(k => !k.registration?.current) ??
      keys[0]
    if (preferred?.keyId != null) registrationKeyId.value = preferred.keyId
  }
}, { immediate: true })

const canSubmitRegistration = computed(() =>
  !!node.value &&
  store.connected &&
  !store.leiosStatusError &&
  !pending.value &&
  !registrationBusy.value &&
  isDijkstraEra.value &&
  !!status.value?.target?.networkKey &&
  registrationPayer.value != null &&
  registrationKeyId.value != null
)

function registrationActionLabel(action: RegistrationRequest['action']): string {
  return action === 'rotate' ? 'Rotate voting key' : 'Register voting key'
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

function restartProducer() {
  if (producerNodeId.value == null || restartingProducer.value || !store.connected) return
  restartingProducer.value = true
  restartMessage.value = ''
  restartError.value = ''
  try {
    store.sendMessage('/jormanager/restartnode', String(producerNodeId.value))
    restartMessage.value = `Restart triggered for ${producerName.value}.`
  } catch (error) {
    restartError.value = error instanceof Error ? error.message : String(error)
  } finally {
    restartingProducer.value = false
  }
}

function requestRegistration() {
  if (!canSubmitRegistration.value || !node.value || !status.value?.target?.networkKey || registrationPayer.value == null || registrationKeyId.value == null) return
  const networkKey = status.value.target.networkKey
  const action = registrationMode.value
  const data: RegistrationRequest = {
    requestId: registrationRequestId,
    nodeId: props.nodeId,
    hostId: node.value.hostId,
    poolId: node.value.poolId ?? null,
    era: status.value.era!,
    networkKey,
    generation: store.networkInvalidations[networkKey] ?? 0,
    feePayerAccountId: registrationPayer.value,
    keyId: registrationKeyId.value,
    action
  }
  const poolSuffix = node.value.poolId ? `${node.value.poolId.slice(0, 12)}…` : `node ${props.nodeId}`
  const feePayerText = store.registrationFeesSelectOptions().find(opt => opt.value === data.feePayerAccountId)?.text || `Account #${data.feePayerAccountId}`
  const summaryValue = `Key #${data.keyId}, era ${data.era}, fee payer ${feePayerText}`

  authErrorMessage.value = null
  authErrorKind.value = null
  pendingAuth.value = {
    kind: 'registration',
    actionLabel: registrationActionLabel(data.action),
    targetLabel: `${node.value.name} (${poolSuffix})`,
    summaryLabel: 'Registration',
    summaryValue,
    summaryTone: 'cyan',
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
      return `Install key #${keyId ?? '—'} on ${producerName.value}${sudoPassword.value ? ' (sudo staged)' : ''}`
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
    else if (intent === 'import') {
      actionResult.value = `Key ${(result as KeyResult).key?.keyId ?? 'unavailable'} imported.`
      showImportForm.value = false
    } else {
      actionResult.value = `Key ${(result as KeyResult).key?.keyId ?? 'unavailable'} prepared.`
    }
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

.jm-leios-steps {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 0.5rem;
  list-style: none;
  padding: 0;
}

@media (max-width: 720px) {
  .jm-leios-steps {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

.jm-leios-step {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  padding: 0.5rem 0.65rem;
  border-radius: var(--jm-radius-sm);
  background: var(--jm-bg-surface);
  color: var(--jm-text-muted);
  font-size: 0.8rem;
}

.jm-leios-step-num {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 1.35rem;
  height: 1.35rem;
  border-radius: 999px;
  font-size: 0.72rem;
  font-weight: 600;
  background: var(--jm-bg-elevated);
  color: var(--jm-text-secondary);
  flex-shrink: 0;
}

.jm-leios-step--done {
  color: var(--jm-text-primary);
}

.jm-leios-step--done .jm-leios-step-num {
  background: var(--jm-emerald-soft);
  color: var(--jm-emerald);
}

.jm-leios-step--current {
  color: var(--jm-text-primary);
}

.jm-leios-step--current .jm-leios-step-num {
  background: var(--jm-cyan-soft);
  color: var(--jm-cyan);
}

.jm-leios-step--warning {
  color: var(--jm-text-primary);
}

.jm-leios-step--warning .jm-leios-step-num {
  background: var(--jm-amber-soft);
  color: var(--jm-amber);
}

.jm-leios-guidance {
  padding: 0.6rem 0.75rem;
  border-radius: var(--jm-radius-sm);
  background: var(--jm-bg-surface);
}

.jm-disclosure-trigger {
  background: transparent;
  border: 0;
  padding: 0;
  color: inherit;
  text-align: left;
}
</style>
