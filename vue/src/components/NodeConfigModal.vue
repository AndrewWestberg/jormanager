<template>
  <BModal
    :model-value="nodeId !== null"
    :title="modalTitle"
    size="xl"
    :no-close-on-backdrop="true"
    :no-close-on-esc="applying"
    :no-header-close="applying"
    :no-footer="step === 2"
    @update:model-value="handleModalToggle"
  >
    <div
      v-if="loading"
      class="d-flex flex-column align-items-center justify-content-center py-5 gap-3"
    >
      <BSpinner variant="info" />
      <div class="small jm-text-muted">
        Inspecting live <span class="jm-mono">config.json</span> over SSH and validating against upstream schema…
      </div>
    </div>

    <div
      v-else-if="loadError"
      class="jm-sub-panel border-danger"
    >
      <div class="d-flex align-items-start justify-content-between gap-3">
        <div>
          <h3 class="h6 text-danger mb-1">
            Unable to inspect node configuration
          </h3>
          <p class="small mb-0">
            {{ loadError }}
          </p>
        </div>
        <BButton
          size="sm"
          variant="secondary"
          @click="loadInspection(false)"
        >
          <font-awesome-icon
            :icon="['fas', 'rotate']"
            aria-hidden="true"
          />
          Retry
        </BButton>
      </div>
    </div>

    <template v-else-if="inspection">
      <!-- Top Telemetry Strip -->
      <div class="jm-config-telemetry mb-3">
        <div class="d-flex align-items-center flex-wrap gap-2">
          <span class="jm-pill jm-pill-cyan jm-mono">{{ inspection.nodeName }}</span>
          <span class="jm-pill jm-pill-neutral text-uppercase">{{ inspection.nodeType }}</span>
          <span
            v-if="inspection.detectedNetwork"
            class="jm-pill jm-pill-neutral text-uppercase"
          >
            {{ inspection.detectedNetwork }}
          </span>
          <span
            :class="['jm-pill', inspection.format === 'SCHEMA_ENVELOPE' ? 'jm-pill-cyan' : 'jm-pill-amber']"
          >
            {{ inspection.format === 'SCHEMA_ENVELOPE' ? `Schema v${inspection.schemaVersion ?? '?'}` : 'Legacy Flat' }}
          </span>
          <span
            v-if="inspection.hostCardanoNodeVersion"
            class="jm-pill jm-pill-neutral jm-mono"
            title="Detected cardano-node binary on host"
          >
            node {{ inspection.hostCardanoNodeVersion }}
          </span>
          <span
            v-if="activeMinNodeVersion"
            class="jm-pill jm-pill-neutral jm-mono"
            title="MinNodeVersion declared by config"
          >
            MinNodeVersion {{ activeMinNodeVersion }}
          </span>
          <span
            v-if="validating"
            class="jm-pill jm-pill-neutral"
          >
            Validating online…
          </span>
          <span
            v-else-if="!isValidationCurrent"
            class="jm-pill jm-pill-amber"
            data-testid="node-config-unvalidated-badge"
          >
            Edited (unvalidated)
          </span>
          <span
            v-else-if="validationState.valid"
            class="jm-pill jm-pill-emerald"
            data-testid="node-config-valid-badge"
          >
            <font-awesome-icon
              :icon="['fas', 'check-circle']"
              aria-hidden="true"
            />
            Schema Valid
          </span>
          <span
            v-else
            class="jm-pill jm-pill-rose"
            data-testid="node-config-invalid-badge"
          >
            <font-awesome-icon
              :icon="['fas', 'exclamation-triangle']"
              aria-hidden="true"
            />
            {{ validationState.schemaFetchFailed ? 'Schema Fetch Offline' : `${errorCount} Validation Issue${errorCount === 1 ? '' : 's'}` }}
          </span>
        </div>

        <BButton
          size="sm"
          variant="outline-secondary"
          :disabled="loading || applying"
          title="Refresh upstream catalog from book.play.dev.cardano.org and re-inspect"
          @click="loadInspection(true)"
        >
          <font-awesome-icon
            :icon="['fas', 'rotate']"
            aria-hidden="true"
          />
          Refresh upstream
        </BButton>
      </div>

      <!-- Step 1: Workbench -->
      <div v-if="step === 1">
        <!-- Upgrade Available Banner -->
        <div
          v-if="inspection.upgradeAvailable && inspection.migrationPlan"
          class="jm-upgrade-banner mb-3"
          data-testid="node-config-upgrade-banner"
        >
          <div class="d-flex flex-wrap align-items-start justify-content-between gap-3">
            <div>
              <div class="fw-semibold text-info mb-1">
                <font-awesome-icon
                  :icon="['fas', 'arrow-up-right-from-square']"
                  aria-hidden="true"
                />
                Upgrade available to upstream {{ inspection.upstreamCatalogFileName }} (Schema v{{ inspection.upstreamSchemaVersion }}, MinNodeVersion {{ inspection.upstreamMinNodeVersion }})
              </div>
              <ul class="small mb-0 ps-3 jm-text-muted">
                <li
                  v-for="(reason, idx) in inspection.upgradeReasons"
                  :key="idx"
                >
                  {{ reason }}
                </li>
              </ul>
            </div>
            <div class="d-flex gap-2">
              <BButton
                v-if="!upgradeMode"
                size="sm"
                variant="primary"
                data-testid="plan-upgrade-btn"
                @click="activateUpgradePlan"
              >
                Plan Safe Upgrade
              </BButton>
              <BButton
                v-else-if="inspection.format === 'SCHEMA_ENVELOPE'"
                size="sm"
                variant="outline-secondary"
                @click="revertToCurrentConfig"
              >
                Edit Current Without Upgrade
              </BButton>
            </div>
          </div>
        </div>

        <!-- Tabs -->
        <div
          class="jm-workbench-tabs mb-3"
          role="tablist"
        >
          <button
            v-if="upgradeMode && inspection.migrationPlan"
            type="button"
            role="tab"
            :aria-selected="activeTab === 'migration'"
            :class="['jm-tab-btn', { active: activeTab === 'migration' }]"
            data-testid="tab-migration"
            @click="activeTab = 'migration'"
          >
            Migration Plan
            <span
              v-if="pendingUnresolvedCount > 0"
              class="jm-pill jm-pill-amber ms-1"
            >
              {{ pendingUnresolvedCount }} action{{ pendingUnresolvedCount === 1 ? '' : 's' }}
            </span>
          </button>
          <button
            type="button"
            role="tab"
            :aria-selected="activeTab === 'settings'"
            :class="['jm-tab-btn', { active: activeTab === 'settings' }]"
            :disabled="!parsedDraftObject || !isDraftSchemaEnvelope"
            data-testid="tab-settings"
            @click="activeTab = 'settings'"
          >
            Settings Editor
          </button>
          <button
            type="button"
            role="tab"
            :aria-selected="activeTab === 'json'"
            :class="['jm-tab-btn', { active: activeTab === 'json' }]"
            data-testid="tab-json"
            @click="activeTab = 'json'"
          >
            JSON &amp; Live Diff
          </button>
        </div>

        <div
          v-if="step === 1 && activeTab !== 'json' && !validating && isValidationCurrent && !validationState.valid && validationState.issues.length > 0"
          class="alert alert-danger py-2 px-3 mb-3 small"
          data-testid="step1-validation-summary"
        >
          <div class="d-flex align-items-center justify-content-between gap-2 mb-1">
            <strong>Online $schema validation failed ({{ errorCount }} issue{{ errorCount === 1 ? '' : 's' }}):</strong>
            <BButton
              size="sm"
              variant="outline-light"
              @click="activeTab = 'json'"
            >
              Inspect in JSON tab
            </BButton>
          </div>
          <ul class="mb-0 ps-3">
            <li
              v-for="(issue, idx) in validationState.issues.slice(0, 5)"
              :key="idx"
            >
              <span class="jm-mono">{{ issue.path }}</span>: {{ issue.message }}
            </li>
            <li v-if="validationState.issues.length > 5">
              …and {{ validationState.issues.length - 5 }} more in the JSON tab.
            </li>
          </ul>
        </div>

        <!-- TAB 1: MIGRATION PLAN -->
        <div
          v-if="activeTab === 'migration' && upgradeMode && inspection.migrationPlan"
          class="d-flex flex-column gap-3"
        >
          <!-- Blocking Unmapped / Ambiguous Keys -->
          <div
            v-if="inspection.migrationPlan.unresolvedItems.length > 0"
            class="jm-sub-panel jm-panel-amber"
            data-testid="unresolved-migration-section"
          >
            <div class="d-flex align-items-center justify-content-between mb-2">
              <h3 class="jm-sub-panel-title mb-0 text-warning">
                <font-awesome-icon
                  :icon="['fas', 'exclamation-triangle']"
                  aria-hidden="true"
                />
                Action Required: Unmapped / Ambiguous Keys ({{ pendingUnresolvedCount }} remaining)
              </h3>
              <span class="small jm-text-muted">
                Every item must be resolved before saving.
              </span>
            </div>

            <div class="d-flex flex-column gap-2">
              <div
                v-for="item in inspection.migrationPlan.unresolvedItems"
                :key="item.id"
                class="jm-unresolved-card"
                :data-testid="`unresolved-item-${item.id}`"
              >
                <div class="d-flex flex-wrap align-items-start justify-content-between gap-2 mb-2">
                  <div>
                    <div class="jm-mono fw-semibold">
                      {{ item.sourcePath }} = <span class="text-info">{{ item.valueJson }}</span>
                    </div>
                    <div class="small jm-text-muted">
                      {{ item.reason }}
                    </div>
                  </div>
                  <span
                    :class="[
                      'jm-pill',
                      unresolvedDecisions[item.id]?.action ? 'jm-pill-emerald' : 'jm-pill-amber'
                    ]"
                  >
                    {{ unresolvedDecisions[item.id]?.action ? `Resolved: ${unresolvedDecisions[item.id].action}` : 'Pending' }}
                  </span>
                </div>

                <div class="d-flex flex-wrap align-items-center gap-2">
                  <BButton
                    size="sm"
                    :variant="unresolvedDecisions[item.id]?.action === 'DROP' ? 'danger' : 'outline-danger'"
                    :data-testid="`resolve-drop-${item.id}`"
                    @click="resolveUnresolvedDrop(item)"
                  >
                    Drop key
                  </BButton>

                  <div class="d-flex align-items-center gap-1 flex-wrap">
                    <BFormInput
                      v-model="unresolvedTargetPaths[item.id]"
                      size="sm"
                      class="jm-mono jm-path-input"
                      placeholder="/Configuration/..."
                      :aria-label="`Target path for ${item.sourcePath}`"
                    />
                    <BButton
                      size="sm"
                      :variant="unresolvedDecisions[item.id]?.action === 'KEEP' ? 'success' : 'outline-success'"
                      :data-testid="`resolve-keep-${item.id}`"
                      @click="resolveUnresolvedKeep(item)"
                    >
                      Keep at path
                    </BButton>
                  </div>

                  <BButton
                    size="sm"
                    :variant="unresolvedDecisions[item.id]?.action === 'EDIT' ? 'info' : 'outline-info'"
                    :data-testid="`resolve-edit-${item.id}`"
                    @click="resolveUnresolvedEditInJson(item)"
                  >
                    Edit in JSON
                  </BButton>
                </div>
              </div>
            </div>
          </div>

          <!-- Companion Files & Upstream Updates -->
          <div class="row g-3">
            <div class="col-lg-6">
              <div class="jm-sub-panel h-100">
                <div class="d-flex align-items-center justify-content-between mb-2">
                  <h3 class="jm-sub-panel-title mb-0">
                    Companion Files
                  </h3>
                  <BFormCheckbox
                    v-model="deployCompanionFiles"
                    switch
                    size="sm"
                  >
                    Deploy required files
                  </BFormCheckbox>
                </div>
                <div
                  v-if="!deployCompanionFiles && pendingCompanions.length > 0"
                  class="alert alert-warning py-2 px-3 mb-2 small"
                  data-testid="companion-deploy-disabled-warning"
                >
                  Deploying required companion files is turned off. The node may fail to start unless
                  <span class="jm-mono">{{ pendingCompanions.map(c => c.filename).join(', ') }}</span>
                  is placed on the host manually.
                </div>
                <div
                  v-if="inspection.migrationPlan.companionFiles.length === 0"
                  class="small jm-text-muted"
                >
                  No additional companion files needed.
                </div>
                <div
                  v-else
                  class="d-flex flex-column gap-2"
                >
                  <div
                    v-for="file in inspection.migrationPlan.companionFiles"
                    :key="file.filename"
                    class="jm-kv-row"
                  >
                    <div>
                      <div class="jm-mono small fw-semibold">
                        {{ file.filename }}
                      </div>
                      <div
                        v-if="file.expectedHash"
                        class="jm-mono text-muted"
                        style="font-size: 0.72rem;"
                      >
                        Blake2b: {{ file.expectedHash.slice(0, 16) }}…
                      </div>
                    </div>
                    <span :class="['jm-pill', companionStatusClass(file.status)]">
                      {{ companionStatusLabel(file.status) }}
                    </span>
                  </div>
                </div>
              </div>
            </div>

            <div class="col-lg-6">
              <div class="jm-sub-panel h-100">
                <h3 class="jm-sub-panel-title">
                  Upstream Updates
                </h3>
                <div
                  v-if="inspection.migrationPlan.upstreamUpdates.length === 0"
                  class="small jm-text-muted"
                >
                  Protocol hashes and MinNodeVersion are already current.
                </div>
                <div
                  v-else
                  class="d-flex flex-column gap-2"
                >
                  <div
                    v-for="upd in inspection.migrationPlan.upstreamUpdates"
                    :key="upd.id"
                    class="small"
                  >
                    <div class="fw-semibold">
                      {{ upd.description }}
                    </div>
                    <div class="jm-mono jm-text-muted">
                      {{ upd.oldValue ?? '—' }} → <span class="text-info">{{ upd.newValue }}</span>
                    </div>
                  </div>
                </div>
              </div>
            </div>
          </div>

          <!-- Preserved & Managed Settings -->
          <div class="jm-sub-panel">
            <h3 class="jm-sub-panel-title">
              Preserved Customizations &amp; Managed Settings ({{ inspection.migrationPlan.managedSettings.length + inspection.migrationPlan.preservedCustomizations.length }})
            </h3>
            <div class="jm-mapping-list">
              <div
                v-for="item in [...inspection.migrationPlan.managedSettings, ...inspection.migrationPlan.preservedCustomizations]"
                :key="item.id"
                class="jm-mapping-row"
              >
                <div class="jm-mono small">
                  <span class="jm-text-muted">{{ item.sourcePath || 'default' }}</span>
                  <span class="mx-1 text-info">→</span>
                  <span>{{ item.targetPath }}</span>
                </div>
                <div class="small">
                  <span class="jm-mono text-info">{{ item.newValue }}</span>
                  <span class="jm-text-muted ms-2">{{ item.description }}</span>
                </div>
              </div>
            </div>
          </div>

          <!-- Obsolete Dropped Keys (Collapsible) -->
          <div
            v-if="inspection.migrationPlan.droppedObsoleteKeys.length > 0"
            class="jm-sub-panel"
          >
            <button
              type="button"
              class="jm-collapse-toggle"
              @click="showDroppedObsolete = !showDroppedObsolete"
            >
              <font-awesome-icon
                :icon="['fas', showDroppedObsolete ? 'chevron-down' : 'chevron-right']"
                aria-hidden="true"
              />
              Obsolete Legacy Keys Dropped ({{ inspection.migrationPlan.droppedObsoleteKeys.length }})
            </button>
            <div
              v-if="showDroppedObsolete"
              class="mt-2 jm-mapping-list"
            >
              <div
                v-for="item in inspection.migrationPlan.droppedObsoleteKeys"
                :key="item.id"
                class="jm-mapping-row"
              >
                <span class="jm-mono small text-warning">{{ item.sourcePath }} = {{ item.oldValue }}</span>
                <span class="small jm-text-muted">{{ item.description }}</span>
              </div>
            </div>
          </div>
        </div>

        <!-- TAB 2: SETTINGS EDITOR (kept mounted via v-show so filter/search state persists across JSON diff checks) -->
        <SchemaSettingsEditor
          v-if="parsedDraftObject && isDraftSchemaEnvelope"
          v-show="activeTab === 'settings'"
          :key="`${inspection.nodeId}-${upgradeMode ? 'upgrade' : 'edit'}`"
          :draft-object="parsedDraftObject"
          :original-object="parsedOriginalObject"
          :schema-json="activeSchemaJson"
          :node-type="inspection.nodeType"
          :schema-version="draftSchemaVersion"
          :validation-issues="validationState.issues"
          :field-errors="settingsFieldErrors"
          @mutate="handleSchemaEditorMutate"
          @update:field-errors="settingsFieldErrors = $event"
        />

        <!-- TAB 3: JSON & LIVE DIFF -->
        <div
          v-if="activeTab === 'json'"
          class="d-flex flex-column gap-3"
        >
          <div class="jm-sub-panel">
            <div class="d-flex flex-wrap align-items-center justify-content-between gap-2 mb-2">
              <h3 class="jm-sub-panel-title mb-0">
                Draft <span class="jm-mono">config.json</span>
              </h3>
              <div class="d-flex gap-2">
                <BButton
                  size="sm"
                  variant="outline-secondary"
                  @click="formatDraftJson"
                >
                  Format JSON
                </BButton>
                <BButton
                  size="sm"
                  variant="outline-info"
                  :disabled="validating"
                  data-testid="validate-schema-btn"
                  @click="runOnlineValidation(true)"
                >
                  <font-awesome-icon
                    :icon="['fas', 'check-circle']"
                    aria-hidden="true"
                  />
                  Validate Online ($schema)
                </BButton>
              </div>
            </div>

            <BFormTextarea
              v-model="draftJson"
              rows="14"
              class="jm-mono jm-json-editor"
              spellcheck="false"
              data-testid="node-config-json-textarea"
              @update:model-value="settingsFieldErrors = {}"
              @blur="runOnlineValidation(false)"
            />

            <div
              v-if="validationState.issues.length > 0"
              class="mt-2 d-flex flex-column gap-1"
              data-testid="node-config-validation-issues"
            >
              <div
                v-for="(issue, idx) in validationState.issues"
                :key="idx"
                :class="['jm-issue-row', issue.severity === 'warning' ? 'jm-issue-warn' : 'jm-issue-error']"
              >
                <span class="jm-mono fw-semibold">{{ issue.path }}</span>
                <span>{{ issue.message }}</span>
              </div>
            </div>
          </div>

          <NodeConfigDiffViewer
            :original="inspection.rawJson"
            :modified="draftJson"
          />
        </div>
      </div>

      <!-- Step 2: Review & Spending Password Authorization -->
      <div
        v-else-if="step === 2"
        class="d-flex flex-column gap-3"
      >
        <div class="jm-sub-panel">
          <h3 class="jm-sub-panel-title">
            Pre-Flight Deployment Summary
          </h3>
          <ul class="small mb-0 ps-3 d-flex flex-column gap-1">
            <li>
              Target node: <strong class="jm-mono">{{ inspection.nodeName }}</strong> ({{ inspection.nodeType }}) on <span class="jm-mono">{{ inspection.hostname }}</span>
            </li>
            <li>
              Online schema validated against: <span class="jm-mono text-info">{{ validationState.schemaUrl }}</span>
            </li>
            <li>
              Backup: A timestamped copy (<span class="jm-mono">config.json.bak.&lt;timestamp&gt;</span>) will be saved on the host before atomic replacement.
            </li>
            <li v-if="deployCompanionFiles && pendingCompanions.length > 0">
              Companion files to deploy/replace:
              <strong class="jm-mono">{{ pendingCompanions.map(c => c.filename).join(', ') }}</strong>
            </li>
            <li
              v-else-if="!upgradeMode && manualCompanionRefsChanged"
              class="text-warning"
            >
              <BFormCheckbox
                v-model="deployCompanionsOnManualEdit"
                switch
                size="sm"
              >
                Also deploy/replace companion files (<span class="jm-mono">dijkstra-genesis.json</span> / <span class="jm-mono">checkpoints.json</span>) from upstream catalog
              </BFormCheckbox>
            </li>
            <li class="text-warning">
              The node will <strong>not</strong> be restarted automatically. It will be marked <strong>Pending Restart</strong> so you can restart when safe.
            </li>
          </ul>
        </div>

        <NodeConfigDiffViewer
          :original="inspection.rawJson"
          :modified="draftJson"
        />

        <SpendingPasswordStep
          action-label="Save config.json"
          :target-label="`${inspection.nodeName} (${inspection.hostname})`"
          summary-label="Effect"
          :summary-value="
            (upgradeMode && deployCompanionFiles && pendingCompanions.length > 0)
              ? `Atomic deploy + ${pendingCompanions.length} companion file(s) • Pending Restart`
              : (!upgradeMode && manualCompanionRefsChanged && deployCompanionsOnManualEdit)
                ? 'Atomic config.json + companion file deploy • Pending Restart'
                : 'Atomic config.json deploy • Pending Restart'
          "
          summary-tone="amber"
          :inline="true"
          :busy="applying"
          :error-message="applyError"
          @submit="handleApplyConfig"
          @cancel="step = 1; applyError = null"
        />
      </div>
    </template>

    <template #footer>
      <div class="d-flex align-items-center justify-content-between w-100 flex-wrap gap-2">
        <div class="small jm-text-muted">
          <span
            v-if="pendingUnresolvedCount > 0"
            class="text-warning fw-semibold"
          >
            Resolve {{ pendingUnresolvedCount }} unmapped/ambiguous key{{ pendingUnresolvedCount === 1 ? '' : 's' }} before saving.
          </span>
          <span
            v-else-if="inspection && !parsedDraftObject"
            class="text-danger"
          >
            Fix invalid JSON syntax before saving.
          </span>
          <span
            v-else-if="inspection && !isDraftSchemaEnvelope"
            class="text-warning"
          >
            {{
              inspection.migrationPlan
                ? 'Click "Plan Safe Upgrade" to migrate this legacy config to schema v5 before saving.'
                : 'Legacy flat config detected (no matching upstream network catalog). Update to schema v5 in the JSON tab before saving.'
            }}
          </span>
          <span
            v-else-if="upgradeMode && deployCompanionFiles && missingCompanions.length > 0"
            class="text-danger fw-semibold"
          >
            Missing companion file(s) in catalog ({{ missingCompanions.map(c => c.filename).join(', ') }}). Click "Refresh upstream" before saving.
          </span>
          <span
            v-else-if="hasSettingsFieldErrors"
            class="text-danger"
          >
            Fix invalid field(s) in the Settings Editor before saving.
          </span>
          <span
            v-else-if="isValidationCurrent && !validationState.valid"
            class="text-danger"
          >
            Fix online $schema validation errors before saving.
          </span>
          <span v-else-if="hasUnsavedChanges">
            Ready to review and authorize with spending password.
          </span>
          <span v-else>
            No changes yet.
          </span>
        </div>

        <div class="d-flex gap-2">
          <BButton
            variant="secondary"
            :disabled="applying"
            @click="closeModal()"
          >
            Cancel
          </BButton>
          <BButton
            variant="primary"
            :disabled="!canProceedToReview || proceeding"
            data-testid="review-save-config-btn"
            @click="proceedToReview"
          >
            Review &amp; Save
          </BButton>
        </div>
      </div>
    </template>
  </BModal>
</template>

<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import {
  BButton,
  BFormCheckbox,
  BFormInput,
  BFormTextarea,
  BModal,
  BSpinner
} from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import { generateUUID } from '@/utils/filters'
import {
  FORBIDDEN_PATH_SEGMENTS,
  cloneConfigValue,
  parseConfigJson,
  stringifyConfigJson
} from '@/utils/configSchemaParser'
import NodeConfigDiffViewer from '@/components/NodeConfigDiffViewer.vue'
import SchemaSettingsEditor from '@/components/SchemaSettingsEditor.vue'
import SpendingPasswordStep from '@/components/SpendingPasswordStep.vue'
import type {
  NodeConfigInspectResponse,
  SchemaValidationIssue,
  UnresolvedMigrationItem
} from '@/types'

interface Props {
  nodeId: number | null
}

const props = defineProps<Props>()
const emit = defineEmits<{
  close: []
  applied: [nodeId: number]
}>()

const store = useJorManagerStore()

const loading = ref(false)
const loadError = ref<string | null>(null)
const inspection = ref<NodeConfigInspectResponse | null>(null)
const step = ref<1 | 2>(1)
const activeTab = ref<'migration' | 'settings' | 'json'>('settings')
const upgradeMode = ref(false)
const draftJson = ref('')
const deployCompanionFiles = ref(true)
const deployCompanionsOnManualEdit = ref(false)
const showDroppedObsolete = ref(false)
const latestValidatedSchemaJson = ref<string | null>(null)
const latestValidatedSchemaUrl = ref<string | null>(null)

const validating = ref(false)
const proceeding = ref(false)
const validationState = ref<{
  valid: boolean
  schemaUrl: string | null
  schemaFetchFailed: boolean
  issues: SchemaValidationIssue[]
}>({
  valid: false,
  schemaUrl: null,
  schemaFetchFailed: false,
  issues: []
})

const applying = ref(false)
const applyError = ref<string | null>(null)
const settingsFieldErrors = ref<Record<string, string | null>>({})
const lastValidatedJson = ref('')
let validationSeq = 0
let inspectSeq = 0
let inFlightValidationPromise: Promise<void> | null = null
let inFlightValidationSnapshot: string | null = null

interface UnresolvedDecision {
  action: 'DROP' | 'KEEP' | 'EDIT'
  targetPath?: string
  writtenValue?: unknown
  hadPriorValue?: boolean
  priorValue?: unknown
  createdAncestors?: string[][]
}

const unresolvedDecisions = ref<Record<string, UnresolvedDecision>>({})
const unresolvedTargetPaths = ref<Record<string, string>>({})

const modalTitle = computed(() => {
  if (!inspection.value) return 'Modify / Upgrade Node Config'
  return step.value === 1
    ? `Node Config — ${inspection.value.nodeName}`
    : `Authorize Config Update — ${inspection.value.nodeName}`
})

const parsedDraftObject = computed<Record<string, unknown> | null>(() => {
  try {
    const parsed = parseConfigJson(draftJson.value)
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>)
      : null
  } catch {
    return null
  }
})

const parsedOriginalObject = computed<Record<string, unknown> | null>(() => {
  const raw = inspection.value?.rawJson
  if (!raw) return null
  try {
    const parsed = parseConfigJson(raw)
    return parsed && typeof parsed === 'object' && !Array.isArray(parsed)
      ? (parsed as Record<string, unknown>)
      : null
  } catch {
    return null
  }
})

const activeSchemaJson = computed<string | null>(() => {
  const draftSchemaUrl =
    parsedDraftObject.value && typeof parsedDraftObject.value.$schema === 'string'
      ? parsedDraftObject.value.$schema.trim()
      : null
  if (draftSchemaUrl && latestValidatedSchemaUrl.value === draftSchemaUrl && latestValidatedSchemaJson.value) {
    return latestValidatedSchemaJson.value
  }
  if (upgradeMode.value && inspection.value?.migrationPlan?.targetSchemaJson) {
    return inspection.value.migrationPlan.targetSchemaJson
  }
  return inspection.value?.schemaJson ?? latestValidatedSchemaJson.value ?? null
})

const isDraftSchemaEnvelope = computed(() => {
  const obj = parsedDraftObject.value
  return Boolean(obj && typeof obj.Configuration === 'object' && obj.Configuration !== null)
})

const draftSchemaVersion = computed(() => {
  const obj = parsedDraftObject.value
  if (!obj) return 0
  const ver = obj.Version
  if (typeof ver === 'number') return ver
  if (typeof ver === 'bigint') return Number(ver)
  return inspection.value?.schemaVersion ?? 0
})

const activeMinNodeVersion = computed(() => {
  const obj = parsedDraftObject.value
  if (obj && typeof obj.MinNodeVersion === 'string') return obj.MinNodeVersion
  return inspection.value?.minNodeVersion ?? null
})

const pendingUnresolvedCount = computed(() => {
  if (!upgradeMode.value || !inspection.value?.migrationPlan) return 0
  return inspection.value.migrationPlan.unresolvedItems.filter(
    item => !unresolvedDecisions.value[item.id]?.action
  ).length
})

const errorCount = computed(() =>
  validationState.value.issues.filter(i => i.severity !== 'warning').length
)

const pendingCompanions = computed(() => {
  if (!upgradeMode.value) return []
  return (inspection.value?.migrationPlan?.companionFiles ?? []).filter(
    c => c.status === 'WILL_DEPLOY' || c.status === 'WILL_REPLACE'
  )
})

const manualCompanionRefsChanged = computed(() => {
  if (upgradeMode.value || !inspection.value || !parsedDraftObject.value) return false
  try {
    const orig = parseConfigJson(inspection.value.rawJson) as Record<string, unknown>
    const origProto = ((orig?.Configuration as Record<string, unknown> | undefined)?.Protocol ?? orig) as Record<string, unknown> | undefined
    const draftProto = ((parsedDraftObject.value.Configuration as Record<string, unknown> | undefined)?.Protocol) as Record<string, unknown> | undefined
    if (!draftProto) return false
    const fields = ['DijkstraGenesisFile', 'DijkstraGenesisHash', 'CheckpointsFile', 'CheckpointsFileHash']
    return fields.some(f => (draftProto[f] ?? null) !== (origProto?.[f] ?? null))
  } catch {
    return false
  }
})

const missingCompanions = computed(() => {
  if (!upgradeMode.value) return []
  return (inspection.value?.migrationPlan?.companionFiles ?? []).filter(
    c => c.status === 'MISSING_IN_CATALOG'
  )
})

const hasUnsavedChanges = computed(() => {
  if (!inspection.value) return false
  return draftJson.value.trim() !== inspection.value.rawJson.trim() ||
    (deployCompanionFiles.value && pendingCompanions.value.length > 0)
})

const isValidationCurrent = computed(() => lastValidatedJson.value === draftJson.value)

const hasSettingsFieldErrors = computed(() => Object.values(settingsFieldErrors.value).some(Boolean))

const canProceedToReview = computed(() =>
  Boolean(
    inspection.value &&
    isDraftSchemaEnvelope.value &&
    pendingUnresolvedCount.value === 0 &&
    !hasSettingsFieldErrors.value &&
    !(upgradeMode.value && deployCompanionFiles.value && missingCompanions.value.length > 0) &&
    hasUnsavedChanges.value &&
    (validationState.value.valid || !isValidationCurrent.value)
  )
)

watch(() => props.nodeId, newId => {
  if (newId !== null) {
    loadInspection(false)
  } else {
    resetState()
  }
}, { immediate: true })

function resetState() {
  inspectSeq++
  validationSeq++
  inFlightValidationPromise = null
  inFlightValidationSnapshot = null
  validating.value = false
  lastValidatedJson.value = ''
  inspection.value = null
  loadError.value = null
  step.value = 1
  upgradeMode.value = false
  draftJson.value = ''
  deployCompanionFiles.value = true
  deployCompanionsOnManualEdit.value = false
  unresolvedDecisions.value = {}
  unresolvedTargetPaths.value = {}
  settingsFieldErrors.value = {}
  latestValidatedSchemaJson.value = null
  latestValidatedSchemaUrl.value = null
  applyError.value = null
  proceeding.value = false
  validationState.value = { valid: false, schemaUrl: null, schemaFetchFailed: false, issues: [] }
}

function closeModal(force = false) {
  if (applying.value && !force) return
  emit('close')
}

function handleModalToggle(open: boolean) {
  if (!open) closeModal()
}

async function loadInspection(refreshCatalog: boolean) {
  if (props.nodeId === null) return
  const seq = ++inspectSeq
  const requestedNodeId = props.nodeId
  loading.value = true
  validating.value = false
  loadError.value = null
  step.value = 1
  applyError.value = null
  try {
    const res = await store.inspectNodeConfig(generateUUID(), requestedNodeId, refreshCatalog)
    if (seq !== inspectSeq || props.nodeId !== requestedNodeId) return
    inspection.value = res
    latestValidatedSchemaJson.value = null
    latestValidatedSchemaUrl.value = null
    unresolvedDecisions.value = {}
    unresolvedTargetPaths.value = {}
    deployCompanionFiles.value = true
    deployCompanionsOnManualEdit.value = false

    if (res.migrationPlan) {
      res.migrationPlan.unresolvedItems.forEach(item => {
        unresolvedTargetPaths.value[item.id] = item.suggestedTargetPaths[0] ?? `/Configuration/Network/${item.sourcePath.replace(/^\//, '')}`
      })
    }

    if (res.format === 'LEGACY_FLAT' && res.migrationPlan) {
      upgradeMode.value = true
      draftJson.value = res.migrationPlan.proposedJson
      activeTab.value = 'migration'
      await runOnlineValidation(false)
    } else {
      upgradeMode.value = false
      draftJson.value = res.rawJson
      activeTab.value = res.format === 'SCHEMA_ENVELOPE' ? 'settings' : 'json'
      lastValidatedJson.value = res.rawJson
      validationState.value = {
        valid: res.validationValid,
        schemaUrl: res.schemaUrl ?? null,
        schemaFetchFailed: res.validationSchemaFetchFailed,
        issues: res.validationIssues
      }
    }
  } catch (err) {
    if (seq !== inspectSeq) return
    loadError.value = err instanceof Error ? err.message : String(err)
  } finally {
    if (seq === inspectSeq) {
      loading.value = false
    }
  }
}

async function activateUpgradePlan() {
  if (!inspection.value?.migrationPlan) return
  upgradeMode.value = true
  draftJson.value = inspection.value.migrationPlan.proposedJson
  unresolvedDecisions.value = {}
  unresolvedTargetPaths.value = {}
  settingsFieldErrors.value = {}
  inspection.value.migrationPlan.unresolvedItems.forEach(item => {
    unresolvedTargetPaths.value[item.id] = item.suggestedTargetPaths[0] ?? `/Configuration/Network/${item.sourcePath.replace(/^\//, '')}`
  })
  deployCompanionFiles.value = true
  deployCompanionsOnManualEdit.value = false
  activeTab.value = 'migration'
  await runOnlineValidation(false)
}

async function revertToCurrentConfig() {
  if (!inspection.value) return
  upgradeMode.value = false
  draftJson.value = inspection.value.rawJson
  unresolvedDecisions.value = {}
  settingsFieldErrors.value = {}
  deployCompanionsOnManualEdit.value = false
  activeTab.value = 'settings'
  await runOnlineValidation(false)
}

async function runOnlineValidation(forceRefreshSchema: boolean) {
  if (!inspection.value) return
  const snapshot = draftJson.value
  if (!forceRefreshSchema && inFlightValidationPromise && inFlightValidationSnapshot === snapshot) {
    await inFlightValidationPromise
    return
  }
  const seq = ++validationSeq
  validating.value = true
  inFlightValidationSnapshot = snapshot
  const run = (async () => {
    try {
      const res = await store.validateNodeConfig(
        generateUUID(),
        inspection.value!.nodeId,
        snapshot,
        forceRefreshSchema
      )
      if (seq !== validationSeq) return
      lastValidatedJson.value = snapshot
      if (res.schemaJson) {
        latestValidatedSchemaJson.value = res.schemaJson
        latestValidatedSchemaUrl.value = res.schemaUrl ?? null
      }
      validationState.value = {
        valid: res.valid,
        schemaUrl: res.schemaUrl ?? null,
        schemaFetchFailed: res.schemaFetchFailed,
        issues: res.issues
      }
    } catch (err) {
      if (seq !== validationSeq) return
      lastValidatedJson.value = snapshot
      validationState.value = {
        valid: false,
        schemaUrl: null,
        schemaFetchFailed: true,
        issues: [{ path: '/$schema', message: err instanceof Error ? err.message : String(err), severity: 'error' }]
      }
    } finally {
      if (seq === validationSeq) {
        validating.value = false
        inFlightValidationPromise = null
        inFlightValidationSnapshot = null
      }
    }
  })()
  inFlightValidationPromise = run
  await run
}

function mutateRoot(mutator: (root: Record<string, unknown>) => boolean | void): boolean {
  const parsed = parsedDraftObject.value
  if (!parsed) return false
  const clone = cloneConfigValue(parsed)
  const result = mutator(clone)
  if (result === false) return false
  draftJson.value = stringifyConfigJson(clone, 2) + '\n'
  void runOnlineValidation(false)
  return true
}

function mutateDraft(mutator: (root: Record<string, unknown>, config: Record<string, unknown>) => boolean | void): boolean {
  const parsed = parsedDraftObject.value
  if (!parsed || typeof parsed.Configuration !== 'object' || parsed.Configuration === null || Array.isArray(parsed.Configuration)) {
    return false
  }
  return mutateRoot((clone) => mutator(clone, clone.Configuration as Record<string, unknown>))
}

function handleSchemaEditorMutate(mutator: (cfg: Record<string, unknown>) => void) {
  mutateDraft((_, cfg) => mutator(cfg))
}

function parseJsonPointerSegments(rawPath: string): string[] | null {
  const trimmed = rawPath.trim()
  if (!trimmed.startsWith('/') || trimmed === '/' || trimmed.endsWith('/')) return null
  const segments = trimmed
    .slice(1)
    .split('/')
    .map(seg => seg.replace(/~1/g, '/').replace(/~0/g, '~'))
  if (segments.length === 0) return null
  for (let i = 0; i < segments.length; i++) {
    const seg = segments[i]
    if (FORBIDDEN_PATH_SEGMENTS.has(seg)) return null
    if (seg.length === 0) {
      // RFC 6901 allows an empty segment "" for root TraceOptions[""] (e.g. /Configuration/HermodTracing/TraceOptions//severity)
      const isRootTraceNamespace = i > 0 && segments[i - 1] === 'TraceOptions' && i < segments.length - 1
      if (!isRootTraceNamespace) return null
    }
  }
  return segments
}

function pathsOverlap(a: string[], b: string[]): boolean {
  const minLen = Math.min(a.length, b.length)
  for (let i = 0; i < minLen; i++) {
    if (a[i] !== b[i]) return false
  }
  return true
}

function pathExistsInBaseProposed(pathSegments: string[]): boolean {
  const baseRaw = inspection.value?.migrationPlan?.proposedJson
  if (!baseRaw) return false
  try {
    let cur: unknown = parseConfigJson(baseRaw)
    for (const seg of pathSegments) {
      if (!cur || typeof cur !== 'object' || Array.isArray(cur)) return false
      if (!Object.prototype.hasOwnProperty.call(cur, seg)) return false
      cur = (cur as Record<string, unknown>)[seg]
    }
    return true
  } catch {
    return false
  }
}

function applyRevertToRoot(root: Record<string, unknown>, prev: UnresolvedDecision | undefined) {
  if (!prev || prev.action !== 'KEEP' || !prev.targetPath) return
  const segments = parseJsonPointerSegments(prev.targetPath)
  if (!segments) return
  let cursor: Record<string, unknown> = root
  for (let i = 0; i < segments.length - 1; i++) {
    const next = cursor[segments[i]]
    if (!next || typeof next !== 'object' || Array.isArray(next)) return
    cursor = next as Record<string, unknown>
  }
  const leaf = segments[segments.length - 1]
  // Only revert the leaf if it still matches what KEEP originally wrote (do not clobber later user edits)
  const leafMatchesWritten =
    Object.prototype.hasOwnProperty.call(cursor, leaf) &&
    stringifyConfigJson(cursor[leaf]) === stringifyConfigJson(prev.writtenValue)
  if (leafMatchesWritten) {
    if (prev.hadPriorValue) {
      cursor[leaf] = cloneConfigValue(prev.priorValue)
    } else {
      delete cursor[leaf]
    }
  }
  // Prune any empty ancestor objects not present in the base proposedJson (handles cross-item shared sections)
  for (let depth = segments.length - 1; depth >= 1; depth--) {
    const ancPath = segments.slice(0, depth)
    if (ancPath.length === 1 && ancPath[0] === 'Configuration') continue
    if (pathExistsInBaseProposed(ancPath)) continue
    let parent: Record<string, unknown> = root
    let valid = true
    for (let i = 0; i < ancPath.length - 1; i++) {
      const next = parent[ancPath[i]]
      if (!next || typeof next !== 'object' || Array.isArray(next)) {
        valid = false
        break
      }
      parent = next as Record<string, unknown>
    }
    if (!valid) continue
    const ancKey = ancPath[ancPath.length - 1]
    const ancObj = parent[ancKey]
    if (ancObj && typeof ancObj === 'object' && !Array.isArray(ancObj) && Object.keys(ancObj).length === 0) {
      delete parent[ancKey]
    }
  }
}

function revertPreviousKeep(itemId: string): boolean {
  const prev = unresolvedDecisions.value[itemId]
  if (!prev || prev.action !== 'KEEP' || !prev.targetPath) return true
  if (!parseJsonPointerSegments(prev.targetPath)) return true
  return mutateRoot((root) => {
    applyRevertToRoot(root, prev)
  })
}

// Unresolved migration item actions
function resolveUnresolvedDrop(item: UnresolvedMigrationItem) {
  if (!revertPreviousKeep(item.id)) {
    store.toastError = { title: 'Invalid JSON', message: 'Fix JSON syntax errors in the JSON tab before changing migration resolutions.' }
    return
  }
  unresolvedDecisions.value = {
    ...unresolvedDecisions.value,
    [item.id]: { action: 'DROP' }
  }
}

function resolveUnresolvedKeep(item: UnresolvedMigrationItem) {
  const rawPath = (unresolvedTargetPaths.value[item.id] ?? '').trim()
  const segments = parseJsonPointerSegments(rawPath)
  if (!segments) {
    store.toastError = { title: 'Invalid target path', message: 'Target path must start with "/" (e.g. /Configuration/Network/Key).' }
    return
  }

  let parsedValue: unknown = item.valueJson
  try {
    parsedValue = parseConfigJson(item.valueJson)
  } catch {
    // keep string fallback
  }

  if (segments.length === 1 && segments[0] === 'Configuration' && (typeof parsedValue !== 'object' || parsedValue === null || Array.isArray(parsedValue))) {
    store.toastError = { title: 'Invalid target path', message: '/Configuration must remain a JSON object.' }
    return
  }

  const conflictingItem = Object.entries(unresolvedDecisions.value).find(([otherId, dec]) => {
    if (otherId === item.id || dec.action !== 'KEEP' || !dec.targetPath) return false
    const otherSegs = parseJsonPointerSegments(dec.targetPath)
    return otherSegs !== null && pathsOverlap(segments, otherSegs)
  })
  if (conflictingItem) {
    store.toastError = {
      title: 'Target path conflict',
      message: `Target path ${rawPath} conflicts with another placed migration item (${conflictingItem[1].targetPath}). Choose a non-overlapping path or edit in the JSON tab.`
    }
    return
  }

  const prev = unresolvedDecisions.value[item.id]
  let hadPriorValue = false
  let priorValue: unknown = undefined
  const createdAncestors: string[][] = []
  let blockedPath: string | null = null

  // Atomically revert any prior KEEP + validate new target + write new value in a single clone
  const mutated = mutateRoot((root) => {
    if (typeof root.Configuration !== 'object' || root.Configuration === null || Array.isArray(root.Configuration)) {
      return false
    }
    applyRevertToRoot(root, prev)

    // Pre-check that intermediate segments do not collide with existing non-object values
    let checkCursor: Record<string, unknown> = root
    for (let i = 0; i < segments.length - 1; i++) {
      const seg = segments[i]
      if (Object.prototype.hasOwnProperty.call(checkCursor, seg)) {
        const existing = checkCursor[seg]
        if (!existing || typeof existing !== 'object' || Array.isArray(existing)) {
          blockedPath = '/' + segments.slice(0, i + 1).join('/')
          return false
        }
        checkCursor = existing as Record<string, unknown>
      } else {
        break
      }
    }

    let cursor: Record<string, unknown> = root
    for (let i = 0; i < segments.length - 1; i++) {
      const seg = segments[i]
      if (!Object.prototype.hasOwnProperty.call(cursor, seg)) {
        createdAncestors.push(segments.slice(0, i + 1))
        cursor[seg] = {}
      }
      cursor = cursor[seg] as Record<string, unknown>
    }
    const leaf = segments[segments.length - 1]
    if (Object.prototype.hasOwnProperty.call(cursor, leaf)) {
      hadPriorValue = true
      priorValue = cloneConfigValue(cursor[leaf])
    }
    cursor[leaf] = parsedValue
  })

  if (blockedPath) {
    store.toastError = {
      title: 'Invalid target path',
      message: `Cannot place key under non-object value at ${blockedPath}. Choose another path or edit in the JSON tab.`
    }
    return
  }

  if (!mutated) {
    store.toastError = { title: 'Invalid JSON', message: 'Fix JSON syntax errors in the JSON tab before placing keys.' }
    return
  }

  unresolvedDecisions.value = {
    ...unresolvedDecisions.value,
    [item.id]: {
      action: 'KEEP',
      targetPath: rawPath,
      writtenValue: cloneConfigValue(parsedValue),
      hadPriorValue,
      priorValue,
      createdAncestors
    }
  }
}

function resolveUnresolvedEditInJson(item: UnresolvedMigrationItem) {
  if (!revertPreviousKeep(item.id)) {
    store.toastError = { title: 'Invalid JSON', message: 'Fix JSON syntax errors in the JSON tab before changing migration resolutions.' }
    return
  }
  unresolvedDecisions.value = {
    ...unresolvedDecisions.value,
    [item.id]: { action: 'EDIT' }
  }
  activeTab.value = 'json'
}

function formatDraftJson() {
  const parsed = parsedDraftObject.value
  if (!parsed) return
  draftJson.value = stringifyConfigJson(parsed, 2) + '\n'
}

async function proceedToReview() {
  if (proceeding.value) return
  proceeding.value = true
  try {
    await runOnlineValidation(false)
    if (!isValidationCurrent.value || !validationState.value.valid || !canProceedToReview.value) return
    applyError.value = null
    step.value = 2
  } finally {
    proceeding.value = false
  }
}

async function handleApplyConfig(spendingPassword: string) {
  if (!inspection.value) return
  applying.value = true
  applyError.value = null
  try {
    await store.applyNodeConfig(generateUUID(), {
      nodeId: inspection.value.nodeId,
      spendingPassword,
      expectedCurrentSha256: inspection.value.sha256,
      draftJson: draftJson.value,
      deployCompanionFiles: upgradeMode.value ? deployCompanionFiles.value : deployCompanionsOnManualEdit.value,
      targetCatalogFileId: upgradeMode.value ? (inspection.value.upstreamCatalogFileId ?? null) : null
    })
    applying.value = false
    emit('applied', inspection.value.nodeId)
    closeModal(true)
  } catch (err) {
    applyError.value = err instanceof Error ? err.message : String(err)
  } finally {
    applying.value = false
  }
}

function companionStatusLabel(status: string): string {
  switch (status) {
    case 'ALREADY_PRESENT_MATCHING': return 'Up to date'
    case 'WILL_DEPLOY': return 'Will deploy'
    case 'WILL_REPLACE': return 'Will replace (hash updated)'
    case 'MISSING_IN_CATALOG': return 'Missing in catalog'
    default: return status
  }
}

function companionStatusClass(status: string): string {
  switch (status) {
    case 'ALREADY_PRESENT_MATCHING': return 'jm-pill-emerald'
    case 'WILL_DEPLOY': return 'jm-pill-cyan'
    case 'WILL_REPLACE': return 'jm-pill-amber'
    default: return 'jm-pill-rose'
  }
}
</script>

<style scoped>
.jm-config-telemetry {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 0.75rem;
  padding: 0.75rem 1rem;
  border-radius: 0.65rem;
  background: rgba(15, 23, 42, 0.7);
  border: 1px solid rgba(148, 163, 184, 0.2);
}

.jm-upgrade-banner {
  padding: 0.85rem 1rem;
  border-radius: 0.65rem;
  background: rgba(14, 165, 233, 0.1);
  border: 1px solid rgba(56, 189, 248, 0.35);
}

.jm-workbench-tabs {
  display: flex;
  gap: 0.5rem;
  border-bottom: 1px solid rgba(148, 163, 184, 0.2);
  padding-bottom: 0.5rem;
}

.jm-tab-btn {
  background: transparent;
  border: 1px solid transparent;
  color: #94a3b8;
  padding: 0.45rem 0.9rem;
  border-radius: 0.5rem;
  font-size: 0.85rem;
  font-weight: 600;
  cursor: pointer;
  transition: all 0.15s ease;
}

.jm-tab-btn:hover:not(:disabled) {
  color: #e2e8f0;
  background: rgba(51, 65, 85, 0.5);
}

.jm-tab-btn.active {
  color: #38bdf8;
  background: rgba(14, 165, 233, 0.14);
  border-color: rgba(56, 189, 248, 0.35);
}

.jm-tab-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.jm-panel-amber {
  border-color: rgba(245, 158, 11, 0.45);
  background: rgba(245, 158, 11, 0.06);
}

.jm-unresolved-card {
  padding: 0.75rem;
  border-radius: 0.5rem;
  background: rgba(15, 23, 42, 0.75);
  border: 1px solid rgba(148, 163, 184, 0.2);
}

.jm-path-input {
  min-width: 240px;
}

.jm-kv-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  padding: 0.45rem 0.6rem;
  border-radius: 0.45rem;
  background: rgba(15, 23, 42, 0.55);
}

.jm-mapping-list {
  display: flex;
  flex-direction: column;
  gap: 0.4rem;
  max-height: 220px;
  overflow: auto;
}

.jm-mapping-row {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  gap: 0.5rem;
  padding: 0.4rem 0.6rem;
  border-radius: 0.4rem;
  background: rgba(15, 23, 42, 0.5);
}

.jm-collapse-toggle {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  background: transparent;
  border: none;
  color: #cbd5e1;
  font-size: 0.85rem;
  font-weight: 600;
  padding: 0;
  cursor: pointer;
}

.jm-trace-table {
  display: flex;
  flex-direction: column;
  gap: 0.35rem;
  max-height: 240px;
  overflow: auto;
}

.jm-trace-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  padding: 0.35rem 0.55rem;
  border-radius: 0.4rem;
  background: rgba(15, 23, 42, 0.55);
}

.jm-json-editor {
  font-size: 0.8rem;
  line-height: 1.45;
  background: rgba(15, 23, 42, 0.9);
  color: #e2e8f0;
}

.jm-issue-row {
  display: flex;
  gap: 0.75rem;
  padding: 0.45rem 0.65rem;
  border-radius: 0.45rem;
  font-size: 0.8rem;
}

.jm-issue-error {
  background: rgba(244, 63, 94, 0.14);
  color: #fecdd3;
  border: 1px solid rgba(244, 63, 94, 0.35);
}

.jm-issue-warn {
  background: rgba(245, 158, 11, 0.14);
  color: #fde68a;
  border: 1px solid rgba(245, 158, 11, 0.35);
}
</style>
