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

        <!-- TAB 2: SETTINGS EDITOR -->
        <div
          v-else-if="activeTab === 'settings' && parsedDraftObject && isDraftSchemaEnvelope"
          class="d-flex flex-column gap-3"
        >
          <div class="row g-3">
            <!-- Consensus -->
            <div class="col-md-6">
              <div class="jm-sub-panel h-100">
                <h3 class="jm-sub-panel-title">
                  Consensus
                </h3>
                <BFormGroup
                  label="ConsensusMode"
                  description="Choose PraosMode or GenesisMode for this node."
                >
                  <BFormRadioGroup
                    :model-value="editorConsensusMode"
                    data-testid="editor-consensus-mode"
                    @update:model-value="setConsensusMode"
                  >
                    <BFormRadio
                      value="GenesisMode"
                      class="me-3"
                    >
                      GenesisMode
                    </BFormRadio>
                    <BFormRadio value="PraosMode">
                      PraosMode
                    </BFormRadio>
                  </BFormRadioGroup>
                </BFormGroup>

                <BFormCheckbox
                  v-if="draftSchemaVersion >= 5"
                  :model-value="editorPreparedForging"
                  switch
                  data-testid="editor-prepared-forging"
                  @update:model-value="setPreparedForging"
                >
                  PreparedForging (prepare block 1 slot before leadership)
                </BFormCheckbox>
                <div
                  v-else
                  class="small jm-text-muted"
                >
                  <span class="jm-mono">PreparedForging</span> requires schema v5+. Upgrade this config to configure it.
                </div>
              </div>
            </div>

            <!-- Network -->
            <div class="col-md-6">
              <div class="jm-sub-panel h-100">
                <h3 class="jm-sub-panel-title">
                  Network
                </h3>
                <div class="d-flex flex-column gap-2">
                  <BFormCheckbox
                    :model-value="editorPeerSharing"
                    switch
                    data-testid="editor-peer-sharing"
                    @update:model-value="setPeerSharing"
                  >
                    PeerSharing (recommended ON for relays, OFF for core)
                  </BFormCheckbox>

                  <BFormGroup
                    label="MaxConcurrencyDeadline"
                    class="mb-0"
                  >
                    <BFormInput
                      type="number"
                      min="0"
                      size="sm"
                      :model-value="editorMaxConcurrencyDeadline"
                      :state="settingsFieldErrors.MaxConcurrencyDeadline ? false : null"
                      :placeholder="inspection?.nodeType === 'core' ? '2 (core default)' : '1 (schema default)'"
                      data-testid="editor-max-concurrency"
                      @update:model-value="setMaxConcurrencyDeadline"
                    />
                    <div
                      v-if="settingsFieldErrors.MaxConcurrencyDeadline"
                      class="small text-danger mt-1"
                    >
                      {{ settingsFieldErrors.MaxConcurrencyDeadline }}
                    </div>
                  </BFormGroup>
                </div>
              </div>
            </div>

            <!-- Storage & LedgerDB Snapshots -->
            <div class="col-md-6">
              <div class="jm-sub-panel h-100">
                <div class="d-flex align-items-center justify-content-between mb-2">
                  <h3 class="jm-sub-panel-title mb-0">
                    Storage &amp; LedgerDB Snapshots
                  </h3>
                  <BButton
                    v-if="!isMithrilSnapshots"
                    size="sm"
                    variant="outline-info"
                    @click="applyJorManagerSnapshotDefaults"
                  >
                    Apply JorManager Defaults (4320 / 2)
                  </BButton>
                </div>
                <div
                  v-if="isMithrilSnapshots"
                  class="d-flex flex-column gap-2"
                  data-testid="mithril-snapshots-notice"
                >
                  <div class="small">
                    <span class="jm-pill jm-pill-cyan me-2">Mithril</span>
                    This node uses the string <span class="jm-mono">"Mithril"</span> snapshot policy.
                  </div>
                  <div>
                    <BButton
                      size="sm"
                      variant="outline-secondary"
                      @click="applyJorManagerSnapshotDefaults"
                    >
                      Switch to custom snapshot options (4320 / 2)
                    </BButton>
                  </div>
                </div>
                <div
                  v-else
                  class="row g-2"
                >
                  <div class="col-6">
                    <BFormGroup
                      label="Interval (slots)"
                      class="mb-1"
                    >
                      <BFormInput
                        type="number"
                        min="1"
                        size="sm"
                        :model-value="editorSnapshotInterval"
                        :state="settingsFieldErrors['Snapshots.Interval'] ? false : null"
                        data-testid="editor-snapshot-interval"
                        @update:model-value="val => setSnapshotField('Interval', val)"
                      />
                      <div
                        v-if="settingsFieldErrors['Snapshots.Interval']"
                        class="small text-danger mt-1"
                      >
                        {{ settingsFieldErrors['Snapshots.Interval'] }}
                      </div>
                    </BFormGroup>
                  </div>
                  <div class="col-6">
                    <BFormGroup
                      label="NumOfDiskSnapshots"
                      class="mb-1"
                    >
                      <BFormInput
                        type="number"
                        min="0"
                        size="sm"
                        :model-value="editorNumOfDiskSnapshots"
                        :state="settingsFieldErrors['Snapshots.NumOfDiskSnapshots'] ? false : null"
                        @update:model-value="val => setSnapshotField('NumOfDiskSnapshots', val)"
                      />
                      <div
                        v-if="settingsFieldErrors['Snapshots.NumOfDiskSnapshots']"
                        class="small text-danger mt-1"
                      >
                        {{ settingsFieldErrors['Snapshots.NumOfDiskSnapshots'] }}
                      </div>
                    </BFormGroup>
                  </div>
                  <div class="col-4">
                    <BFormGroup
                      label="MinDelay (s)"
                      class="mb-0"
                    >
                      <BFormInput
                        type="number"
                        min="0"
                        size="sm"
                        :model-value="editorSnapshotMinDelay"
                        :state="settingsFieldErrors['Snapshots.MinDelay'] ? false : null"
                        placeholder="300"
                        @update:model-value="val => setSnapshotField('MinDelay', val)"
                      />
                      <div
                        v-if="settingsFieldErrors['Snapshots.MinDelay']"
                        class="small text-danger mt-1"
                      >
                        {{ settingsFieldErrors['Snapshots.MinDelay'] }}
                      </div>
                    </BFormGroup>
                  </div>
                  <div class="col-4">
                    <BFormGroup
                      label="MaxDelay (s)"
                      class="mb-0"
                    >
                      <BFormInput
                        type="number"
                        min="0"
                        size="sm"
                        :model-value="editorSnapshotMaxDelay"
                        :state="settingsFieldErrors['Snapshots.MaxDelay'] ? false : null"
                        placeholder="21600"
                        @update:model-value="val => setSnapshotField('MaxDelay', val)"
                      />
                      <div
                        v-if="settingsFieldErrors['Snapshots.MaxDelay']"
                        class="small text-danger mt-1"
                      >
                        {{ settingsFieldErrors['Snapshots.MaxDelay'] }}
                      </div>
                    </BFormGroup>
                  </div>
                  <div class="col-4">
                    <BFormGroup
                      label="Offset"
                      class="mb-0"
                    >
                      <BFormInput
                        type="number"
                        min="0"
                        size="sm"
                        :model-value="editorSnapshotOffset"
                        :state="settingsFieldErrors['Snapshots.Offset'] ? false : null"
                        placeholder="0"
                        @update:model-value="val => setSnapshotField('Offset', val)"
                      />
                      <div
                        v-if="settingsFieldErrors['Snapshots.Offset']"
                        class="small text-danger mt-1"
                      >
                        {{ settingsFieldErrors['Snapshots.Offset'] }}
                      </div>
                    </BFormGroup>
                  </div>
                </div>
              </div>
            </div>

            <!-- HermodTracing Forwarder -->
            <div class="col-md-6">
              <div class="jm-sub-panel h-100">
                <h3 class="jm-sub-panel-title">
                  HermodTracing Forwarder
                </h3>
                <div
                  v-if="isExternalHermodTracing"
                  class="small jm-text-muted"
                  data-testid="external-hermod-tracing-notice"
                >
                  Tracing is configured via external file path <span class="jm-mono text-info">{{ externalHermodTracingPath }}</span>. Edit in the JSON tab to modify.
                </div>
                <template v-else>
                  <div class="row g-2">
                    <div class="col-6">
                      <BFormGroup
                        label="queueSize"
                        class="mb-1"
                      >
                        <BFormInput
                          type="number"
                          min="1"
                          size="sm"
                          :model-value="editorForwarderQueueSize"
                          :state="settingsFieldErrors['Forwarder.queueSize'] ? false : null"
                          placeholder="128 (unset)"
                          @update:model-value="val => setForwarderField('queueSize', val)"
                        />
                        <div
                          v-if="settingsFieldErrors['Forwarder.queueSize']"
                          class="small text-danger mt-1"
                        >
                          {{ settingsFieldErrors['Forwarder.queueSize'] }}
                        </div>
                      </BFormGroup>
                    </div>
                    <div class="col-6">
                      <BFormGroup
                        label="maxReconnectDelay (s)"
                        class="mb-1"
                      >
                        <BFormInput
                          type="number"
                          min="1"
                          size="sm"
                          :model-value="editorForwarderMaxReconnectDelay"
                          :state="settingsFieldErrors['Forwarder.maxReconnectDelay'] ? false : null"
                          placeholder="30 (unset)"
                          @update:model-value="val => setForwarderField('maxReconnectDelay', val)"
                        />
                        <div
                          v-if="settingsFieldErrors['Forwarder.maxReconnectDelay']"
                          class="small text-danger mt-1"
                        >
                          {{ settingsFieldErrors['Forwarder.maxReconnectDelay'] }}
                        </div>
                      </BFormGroup>
                    </div>
                  </div>
                  <p class="small jm-text-muted mb-0 mt-1">
                    Uses the upstream 2-key <span class="jm-mono">TraceOptionForwarder</span> schema.
                  </p>
                </template>
              </div>
            </div>
          </div>

          <!-- Optional Peer Target Overrides -->
          <div class="jm-sub-panel">
            <button
              type="button"
              class="jm-collapse-toggle"
              @click="showPeerTargets = !showPeerTargets"
            >
              <font-awesome-icon
                :icon="['fas', showPeerTargets ? 'chevron-down' : 'chevron-right']"
                aria-hidden="true"
              />
              Peer Target Overrides (Optional — blank uses cardano-node built-in defaults)
            </button>
            <div
              v-if="showPeerTargets"
              class="row g-2 mt-2"
            >
              <div
                v-for="field in PEER_TARGET_FIELDS"
                :key="field"
                class="col-md-4 col-lg-3"
              >
                <BFormGroup
                  :label="field.replace('TargetNumberOf', '')"
                  class="mb-0"
                >
                  <BFormInput
                    type="number"
                    min="0"
                    size="sm"
                    placeholder="node default"
                    :model-value="getPeerTargetValue(field)"
                    :state="settingsFieldErrors[`Peer.${field}`] ? false : null"
                    @update:model-value="val => setPeerTargetValue(field, val)"
                  />
                  <div
                    v-if="settingsFieldErrors[`Peer.${field}`]"
                    class="small text-danger mt-1"
                  >
                    {{ settingsFieldErrors[`Peer.${field}`] }}
                  </div>
                </BFormGroup>
              </div>
            </div>
          </div>

          <!-- TraceOptions Override Editor -->
          <div
            v-if="!isExternalHermodTracing"
            class="jm-sub-panel"
          >
            <button
              type="button"
              class="jm-collapse-toggle"
              @click="showTraceOverrides = !showTraceOverrides"
            >
              <font-awesome-icon
                :icon="['fas', showTraceOverrides ? 'chevron-down' : 'chevron-right']"
                aria-hidden="true"
              />
              HermodTracing TraceOptions Overrides ({{ traceNamespaceEntries.length }} namespaces)
            </button>
            <div
              v-if="showTraceOverrides"
              class="mt-2 d-flex flex-column gap-2"
            >
              <div class="d-flex flex-wrap gap-2 align-items-end">
                <BFormGroup
                  label="Add / Override Namespace"
                  class="mb-0 flex-grow-1"
                >
                  <BFormInput
                    v-model="newTraceNamespace"
                    size="sm"
                    class="jm-mono"
                    placeholder="e.g. Mempool or Forge.StateInfo"
                  />
                </BFormGroup>
                <BFormGroup
                  label="Severity"
                  class="mb-0"
                >
                  <BFormSelect
                    v-model="newTraceSeverity"
                    size="sm"
                    :options="TRACE_SEVERITIES"
                  />
                </BFormGroup>
                <BButton
                  size="sm"
                  variant="outline-info"
                  :disabled="!newTraceNamespace.trim()"
                  @click="addTraceOptionOverride"
                >
                  <font-awesome-icon
                    :icon="['fas', 'plus']"
                    aria-hidden="true"
                  />
                  Set
                </BButton>
              </div>

              <div class="jm-trace-table">
                <div
                  v-for="entry in traceNamespaceEntries"
                  :key="entry.namespace"
                  class="jm-trace-row"
                >
                  <span class="jm-mono small">{{ entry.namespace }}</span>
                  <div class="d-flex align-items-center gap-2">
                    <BFormSelect
                      size="sm"
                      :model-value="entry.severity"
                      :options="TRACE_SEVERITIES"
                      @update:model-value="val => updateTraceSeverity(entry.namespace, String(val))"
                    />
                    <BButton
                      size="sm"
                      variant="outline-danger"
                      title="Remove namespace override"
                      @click="removeTraceNamespace(entry.namespace)"
                    >
                      <font-awesome-icon
                        :icon="['fas', 'times']"
                        aria-hidden="true"
                      />
                    </BButton>
                  </div>
                </div>
              </div>
            </div>
          </div>
        </div>

        <!-- TAB 3: JSON & LIVE DIFF -->
        <div
          v-else-if="activeTab === 'json'"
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
            Fix invalid numeric field(s) in the Settings Editor before saving.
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
import JSONBIG from 'json-bigint'
import {
  BButton,
  BFormCheckbox,
  BFormGroup,
  BFormInput,
  BFormRadio,
  BFormRadioGroup,
  BFormSelect,
  BFormTextarea,
  BModal,
  BSpinner
} from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import { generateUUID } from '@/utils/filters'
import NodeConfigDiffViewer from '@/components/NodeConfigDiffViewer.vue'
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

interface JsonBigIntRuntime {
  parse(text: string): unknown
  stringify(value: unknown, replacer?: unknown, space?: string | number): string
}

const exactBigIntJson = (JSONBIG as unknown as (opts: { useNativeBigInt: boolean }) => JsonBigIntRuntime)({
  useNativeBigInt: true
})

function parseConfigJson(raw: string): unknown {
  return exactBigIntJson.parse(raw)
}

function stringifyConfigJson(value: unknown, space?: number): string {
  return exactBigIntJson.stringify(value, null, space)
}

function cloneConfigValue<T>(value: T): T {
  return parseConfigJson(stringifyConfigJson(value)) as T
}

function isNumericValue(value: unknown): value is number | bigint {
  return typeof value === 'number' || typeof value === 'bigint'
}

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
const showPeerTargets = ref(false)
const showTraceOverrides = ref(false)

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

const newTraceNamespace = ref('')
const newTraceSeverity = ref('Info')

const TRACE_SEVERITIES = [
  'Debug', 'Info', 'Notice', 'Warning', 'Error', 'Critical', 'Alert', 'Emergency', 'Silence'
]

const PEER_TARGET_FIELDS = [
  'DeadlineTargetNumberOfRootPeers',
  'DeadlineTargetNumberOfKnownPeers',
  'DeadlineTargetNumberOfEstablishedPeers',
  'DeadlineTargetNumberOfActivePeers',
  'SyncTargetNumberOfRootPeers',
  'SyncTargetNumberOfKnownPeers',
  'SyncTargetNumberOfEstablishedPeers',
  'SyncTargetNumberOfActivePeers'
]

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

function ensureSection(parent: Record<string, unknown>, key: string): Record<string, unknown> {
  if (!parent[key] || typeof parent[key] !== 'object' || Array.isArray(parent[key])) {
    parent[key] = {}
  }
  return parent[key] as Record<string, unknown>
}

// Structured Editor accessors
const editorConsensusMode = computed(() => {
  const cfg = parsedDraftObject.value?.Configuration as Record<string, unknown> | undefined
  const consensus = cfg?.Consensus as Record<string, unknown> | undefined
  return typeof consensus?.ConsensusMode === 'string' ? consensus.ConsensusMode : 'PraosMode'
})

function setConsensusMode(value: unknown) {
  if (value !== 'PraosMode' && value !== 'GenesisMode') return
  mutateDraft((_, cfg) => {
    ensureSection(cfg, 'Consensus').ConsensusMode = value
  })
}

const editorPreparedForging = computed(() => {
  const cfg = parsedDraftObject.value?.Configuration as Record<string, unknown> | undefined
  const consensus = cfg?.Consensus as Record<string, unknown> | undefined
  return typeof consensus?.PreparedForging === 'boolean' ? consensus.PreparedForging : true
})

function setPreparedForging(value: unknown) {
  mutateDraft((_, cfg) => {
    ensureSection(cfg, 'Consensus').PreparedForging = Boolean(value)
  })
}

const editorPeerSharing = computed(() => {
  const cfg = parsedDraftObject.value?.Configuration as Record<string, unknown> | undefined
  const net = cfg?.Network as Record<string, unknown> | undefined
  return Boolean(net?.PeerSharing)
})

function setPeerSharing(value: unknown) {
  mutateDraft((_, cfg) => {
    ensureSection(cfg, 'Network').PeerSharing = Boolean(value)
  })
}

const editorMaxConcurrencyDeadline = computed(() => {
  const cfg = parsedDraftObject.value?.Configuration as Record<string, unknown> | undefined
  const net = cfg?.Network as Record<string, unknown> | undefined
  return isNumericValue(net?.MaxConcurrencyDeadline) ? String(net.MaxConcurrencyDeadline) : ''
})

const UINT64_MAX = 18446744073709551615n
const INT64_MAX = 9223372036854775807n

function parseBoundedInteger(str: string, min: bigint, max: bigint): number | bigint | null {
  if (!/^\d+$/.test(str)) return null
  try {
    const val = BigInt(str)
    if (val < min || val > max) return null
    return val <= BigInt(Number.MAX_SAFE_INTEGER) ? Number(val) : val
  } catch {
    return null
  }
}

function setMaxConcurrencyDeadline(value: unknown) {
  const str = String(value ?? '').trim()
  if (!str) {
    settingsFieldErrors.value = { ...settingsFieldErrors.value, MaxConcurrencyDeadline: null }
    mutateDraft((_, cfg) => {
      const net = cfg.Network as Record<string, unknown> | undefined
      if (net && typeof net === 'object') {
        delete net.MaxConcurrencyDeadline
      }
    })
    return
  }
  const num = parseBoundedInteger(str, 0n, UINT64_MAX)
  if (num === null) {
    settingsFieldErrors.value = { ...settingsFieldErrors.value, MaxConcurrencyDeadline: 'Must be an integer >= 0 (not saved to draft)' }
    return
  }
  settingsFieldErrors.value = { ...settingsFieldErrors.value, MaxConcurrencyDeadline: null }
  mutateDraft((_, cfg) => {
    ensureSection(cfg, 'Network').MaxConcurrencyDeadline = num
  })
}

function getRawSnapshots(): unknown {
  const cfg = parsedDraftObject.value?.Configuration as Record<string, unknown> | undefined
  const storage = cfg?.Storage as Record<string, unknown> | undefined
  const ledgerDb = storage?.LedgerDB as Record<string, unknown> | undefined
  return ledgerDb?.Snapshots
}

const isMithrilSnapshots = computed(() => getRawSnapshots() === 'Mithril')

function getSnapshotObj(): Record<string, unknown> | undefined {
  const snapshots = getRawSnapshots()
  return snapshots && typeof snapshots === 'object' ? (snapshots as Record<string, unknown>) : undefined
}

const editorSnapshotInterval = computed(() => {
  const val = getSnapshotObj()?.Interval
  return isNumericValue(val) ? String(val) : ''
})
const editorNumOfDiskSnapshots = computed(() => {
  const val = getSnapshotObj()?.NumOfDiskSnapshots
  return isNumericValue(val) ? String(val) : ''
})
const editorSnapshotMinDelay = computed(() => {
  const val = getSnapshotObj()?.MinDelay
  return isNumericValue(val) ? String(val) : ''
})
const editorSnapshotMaxDelay = computed(() => {
  const val = getSnapshotObj()?.MaxDelay
  return isNumericValue(val) ? String(val) : ''
})
const editorSnapshotOffset = computed(() => {
  const val = getSnapshotObj()?.Offset
  return isNumericValue(val) ? String(val) : ''
})

function setSnapshotField(field: string, raw: unknown) {
  const errKey = `Snapshots.${field}`
  const str = String(raw ?? '').trim()
  if (!str) {
    settingsFieldErrors.value = { ...settingsFieldErrors.value, [errKey]: null }
    mutateDraft((_, cfg) => {
      const storage = cfg.Storage as Record<string, unknown> | undefined
      const ledgerDb = storage?.LedgerDB as Record<string, unknown> | undefined
      const snapshots = ledgerDb?.Snapshots as Record<string, unknown> | undefined
      if (snapshots && typeof snapshots === 'object') {
        delete snapshots[field]
      }
    })
    return
  }
  const minVal = field === 'Interval' ? 1n : 0n
  const num = parseBoundedInteger(str, minVal, UINT64_MAX)
  if (num === null) {
    settingsFieldErrors.value = { ...settingsFieldErrors.value, [errKey]: `Must be an integer >= ${minVal} (not saved)` }
    return
  }
  settingsFieldErrors.value = { ...settingsFieldErrors.value, [errKey]: null }
  mutateDraft((_, cfg) => {
    const ledgerDb = ensureSection(ensureSection(cfg, 'Storage'), 'LedgerDB')
    ensureSection(ledgerDb, 'Snapshots')[field] = num
  })
}

function applyJorManagerSnapshotDefaults() {
  mutateDraft((_, cfg) => {
    const ledgerDb = ensureSection(ensureSection(cfg, 'Storage'), 'LedgerDB')
    const snapshots = ensureSection(ledgerDb, 'Snapshots')
    snapshots.Interval = 4320
    snapshots.NumOfDiskSnapshots = 2
  })
}

const externalHermodTracingPath = computed(() => {
  const cfg = parsedDraftObject.value?.Configuration as Record<string, unknown> | undefined
  return typeof cfg?.HermodTracing === 'string' ? cfg.HermodTracing : null
})
const isExternalHermodTracing = computed(() => externalHermodTracingPath.value !== null)

function getForwarderObj(): Record<string, unknown> | undefined {
  const cfg = parsedDraftObject.value?.Configuration as Record<string, unknown> | undefined
  const tracing = cfg?.HermodTracing as Record<string, unknown> | undefined
  if (!tracing || typeof tracing !== 'object') return undefined
  const fwd = tracing.TraceOptionForwarder
  return fwd && typeof fwd === 'object' ? (fwd as Record<string, unknown>) : undefined
}

const editorForwarderQueueSize = computed(() => {
  const val = getForwarderObj()?.queueSize
  return isNumericValue(val) ? String(val) : ''
})
const editorForwarderMaxReconnectDelay = computed(() => {
  const val = getForwarderObj()?.maxReconnectDelay
  return isNumericValue(val) ? String(val) : ''
})

function setForwarderField(field: 'queueSize' | 'maxReconnectDelay', raw: unknown) {
  if (isExternalHermodTracing.value) return
  const errKey = `Forwarder.${field}`
  const str = String(raw ?? '').trim()
  if (!str) {
    settingsFieldErrors.value = { ...settingsFieldErrors.value, [errKey]: null }
    mutateDraft((_, cfg) => {
      const tracing = cfg.HermodTracing as Record<string, unknown> | undefined
      const fwd = tracing?.TraceOptionForwarder as Record<string, unknown> | undefined
      if (fwd && typeof fwd === 'object') {
        delete fwd[field]
        if (field === 'queueSize') {
          delete fwd.connQueueSize
          delete fwd.disconnQueueSize
        }
        if (Object.keys(fwd).length === 0 && tracing) {
          delete tracing.TraceOptionForwarder
        }
      }
    })
    return
  }
  const num = Number(str)
  if (!Number.isSafeInteger(num) || num < 1) {
    settingsFieldErrors.value = { ...settingsFieldErrors.value, [errKey]: 'Must be an integer >= 1 (not saved)' }
    return
  }
  settingsFieldErrors.value = { ...settingsFieldErrors.value, [errKey]: null }
  mutateDraft((_, cfg) => {
    const tracing = ensureSection(cfg, 'HermodTracing')
    const fwd = ensureSection(tracing, 'TraceOptionForwarder')
    const legacyQueue = Math.max(Number(fwd.connQueueSize ?? 0), Number(fwd.disconnQueueSize ?? 0))
    delete fwd.connQueueSize
    delete fwd.disconnQueueSize
    if (!isNumericValue(fwd.queueSize)) fwd.queueSize = legacyQueue > 0 ? legacyQueue : 128
    if (!isNumericValue(fwd.maxReconnectDelay)) fwd.maxReconnectDelay = 30
    fwd[field] = num
  })
}

function getPeerTargetValue(field: string): string {
  const cfg = parsedDraftObject.value?.Configuration as Record<string, unknown> | undefined
  const net = cfg?.Network as Record<string, unknown> | undefined
  const val = net?.[field]
  return isNumericValue(val) ? String(val) : ''
}

function setPeerTargetValue(field: string, raw: unknown) {
  const errKey = `Peer.${field}`
  const str = String(raw ?? '').trim()
  if (!str) {
    settingsFieldErrors.value = { ...settingsFieldErrors.value, [errKey]: null }
    mutateDraft((_, cfg) => {
      const net = ensureSection(cfg, 'Network')
      delete net[field]
    })
    return
  }
  const num = parseBoundedInteger(str, 0n, INT64_MAX)
  if (num === null) {
    settingsFieldErrors.value = { ...settingsFieldErrors.value, [errKey]: 'Must be an integer >= 0 (not saved)' }
    return
  }
  settingsFieldErrors.value = { ...settingsFieldErrors.value, [errKey]: null }
  mutateDraft((_, cfg) => {
    const net = ensureSection(cfg, 'Network')
    net[field] = num
  })
}

const traceNamespaceEntries = computed(() => {
  const cfg = parsedDraftObject.value?.Configuration as Record<string, unknown> | undefined
  const tracing = cfg?.HermodTracing as Record<string, unknown> | undefined
  const traceOpts = tracing?.TraceOptions as Record<string, Record<string, unknown>> | undefined
  if (!traceOpts || typeof traceOpts !== 'object') return []
  return Object.entries(traceOpts)
    .filter(([ns]) => ns !== '')
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([namespace, entry]) => ({
      namespace,
      severity: typeof entry?.severity === 'string' ? entry.severity : 'Notice'
    }))
})

function addTraceOptionOverride() {
  const ns = newTraceNamespace.value.trim()
  if (!ns || FORBIDDEN_PATH_SEGMENTS.has(ns)) return
  mutateDraft((_, cfg) => {
    const traceOpts = ensureSection(ensureSection(cfg, 'HermodTracing'), 'TraceOptions')
    ensureSection(traceOpts, ns).severity = newTraceSeverity.value
  })
  newTraceNamespace.value = ''
}

function updateTraceSeverity(namespace: string, severity: string) {
  mutateDraft((_, cfg) => {
    const traceOpts = ensureSection(ensureSection(cfg, 'HermodTracing'), 'TraceOptions')
    ensureSection(traceOpts, namespace).severity = severity
  })
}

function removeTraceNamespace(namespace: string) {
  mutateDraft((_, cfg) => {
    const traceOpts = ensureSection(ensureSection(cfg, 'HermodTracing'), 'TraceOptions')
    delete traceOpts[namespace]
  })
}

const FORBIDDEN_PATH_SEGMENTS = new Set(['__proto__', 'constructor', 'prototype'])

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
