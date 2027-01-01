<template>
  <div
    class="jm-schema-editor d-flex flex-column gap-3"
    data-testid="schema-settings-editor"
  >
    <!-- Live schema notice if fallback skeleton is active -->
    <div
      v-if="!parsedSchema.fromLiveSchema"
      class="jm-schema-fallback-notice small"
    >
      Live <span class="jm-mono">$schema</span> metadata is not loaded yet; showing core SPO controls. Click
      <strong>Validate Online ($schema)</strong> in the JSON tab to load all schema options.
    </div>

    <!-- Sticky Search & Filter Bar -->
    <search class="jm-editor-toolbar">
      <div class="jm-search-wrap">
        <label
          :for="searchInputId"
          class="visually-hidden"
        >
          Search cardano-node configuration options
        </label>
        <font-awesome-icon
          :icon="['fas', 'search']"
          class="jm-search-icon"
          aria-hidden="true"
        />
        <input
          :id="searchInputId"
          v-model="searchQuery"
          type="search"
          class="form-control form-control-sm jm-search-input"
          placeholder="Search all options by name, path, or description (e.g. TxSubmission, Mempool, Grpc, Snapshot)…"
          autocorrect="off"
          autocapitalize="none"
          spellcheck="false"
          data-testid="settings-search-input"
        >
        <button
          v-if="searchQuery"
          type="button"
          class="jm-search-clear"
          aria-label="Clear settings search"
          @click="searchQuery = ''"
        >
          <font-awesome-icon
            :icon="['fas', 'times']"
            aria-hidden="true"
          />
        </button>
      </div>

      <div
        class="jm-filter-pills"
        role="group"
        aria-label="Filter configuration options"
      >
        <button
          type="button"
          :class="['jm-filter-btn', { active: filterMode === 'common' && !isSearching }]"
          :aria-pressed="filterMode === 'common' && !isSearching"
          data-testid="settings-filter-common"
          @click="selectFilter('common')"
        >
          Common SPO
        </button>
        <button
          type="button"
          :class="['jm-filter-btn', { active: filterMode === 'configured' && !isSearching }]"
          :aria-pressed="filterMode === 'configured' && !isSearching"
          data-testid="settings-filter-configured"
          @click="selectFilter('configured')"
        >
          Configured <span class="jm-filter-count">{{ configuredCount }}</span>
        </button>
        <button
          type="button"
          :class="['jm-filter-btn', { active: filterMode === 'modified' && !isSearching }]"
          :aria-pressed="filterMode === 'modified' && !isSearching"
          data-testid="settings-filter-modified"
          @click="selectFilter('modified')"
        >
          Modified <span class="jm-filter-count">{{ modifiedCount }}</span>
        </button>
        <button
          type="button"
          :class="['jm-filter-btn', { active: filterMode === 'all' && !isSearching }]"
          :aria-pressed="filterMode === 'all' && !isSearching"
          data-testid="settings-filter-all"
          @click="selectFilter('all')"
        >
          All Options <span class="jm-filter-count">{{ totalOptionCount }}</span>
        </button>
      </div>
    </search>

    <!-- Live polite result announcement -->
    <div
      v-if="isSearching"
      class="small jm-text-muted d-flex align-items-center justify-content-between"
      role="status"
      aria-live="polite"
    >
      <span>
        Showing <strong>{{ totalVisibleItems }}</strong> matching option{{ totalVisibleItems === 1 ? '' : 's' }} across all sections for
        "<span class="jm-mono text-info">{{ searchQuery.trim() }}</span>".
      </span>
      <button
        type="button"
        class="btn btn-link btn-sm p-0 text-info"
        @click="searchQuery = ''"
      >
        Clear search
      </button>
    </div>

    <!-- Empty state -->
    <div
      v-if="visibleSections.length === 0 && !showNetworkManagedPanel"
      class="jm-sub-panel text-center py-4"
    >
      <div class="small jm-text-muted mb-2">
        <template v-if="isSearching">
          No configuration fields match "<span class="jm-mono">{{ searchQuery.trim() }}</span>".
        </template>
        <template v-else-if="filterMode === 'modified'">
          No settings have been modified relative to the node's on-disk <span class="jm-mono">config.json</span> yet.
        </template>
        <template v-else>
          No fields match the selected filter.
        </template>
      </div>
      <BButton
        size="sm"
        variant="outline-info"
        @click="searchQuery = ''; filterMode = 'all'"
      >
        Show All Options
      </BButton>
    </div>

    <!-- Normal Operator Sections -->
    <div
      v-for="section in visibleSections"
      :key="section.key"
      class="jm-sub-panel jm-section-card"
      :data-testid="`settings-section-${section.key}`"
    >
      <div class="jm-section-head">
        <button
          type="button"
          class="jm-section-toggle"
          :aria-expanded="isSectionExpanded(section.key)"
          @click="toggleSection(section.key)"
        >
          <font-awesome-icon
            :icon="['fas', isSectionExpanded(section.key) ? 'chevron-down' : 'chevron-right']"
            aria-hidden="true"
          />
          <span class="jm-section-title">{{ sectionLabel(section.key) }}</span>
          <span class="jm-mono small jm-text-muted">{{ section.key }}</span>
          <span class="jm-pill jm-pill-neutral jm-pill-xs">
            {{ section.items.length }}
          </span>
        </button>
        <ConfigFieldInfoPopover
          :dot-path="section.key"
          :fallback-label="sectionLabel(section.key)"
        />
      </div>

      <div
        v-if="isSectionExpanded(section.key)"
        class="jm-section-body mt-2 d-flex flex-column gap-2"
      >
        <template
          v-for="item in section.items"
          :key="item.id"
        >
          <!-- COMPOSITE 1: Storage.LedgerDB.Snapshots -->
          <div
            v-if="item.kind === 'composite' && item.widget === 'ledgerdb-snapshots'"
            class="jm-composite-card"
            :class="{ 'jm-field-row-modified': isPathModified(['Storage', 'LedgerDB', 'Snapshots']) }"
          >
            <div class="jm-composite-head">
              <div class="jm-field-title-wrap">
                <span class="jm-field-label">LedgerDB Snapshots</span>
                <span class="jm-field-key jm-mono">Storage.LedgerDB.Snapshots</span>
                <ConfigFieldInfoPopover
                  dot-path="Storage.LedgerDB.Snapshots"
                  :descriptor="fieldByPath('Storage.LedgerDB.Snapshots')"
                />
              </div>
              <div class="d-flex align-items-center flex-wrap gap-2">
                <BButton
                  v-if="snapshotsMode !== 'mithril'"
                  size="sm"
                  variant="outline-info"
                  @click="applyJorManagerSnapshotDefaults"
                >
                  Apply JorManager Defaults (4320 / 2)
                </BButton>
                <button
                  v-if="isPathPresent(['Storage', 'LedgerDB', 'Snapshots'])"
                  type="button"
                  class="jm-reset-btn"
                  data-testid="field-reset-btn-Storage.LedgerDB.Snapshots"
                  @click="resetPath(['Storage', 'LedgerDB', 'Snapshots'], snapshotChildPaths)"
                >
                  Reset
                </button>
              </div>
            </div>

            <fieldset class="jm-inline-fieldset mb-2">
              <legend class="visually-hidden">
                LedgerDB Snapshots policy
              </legend>
              <BFormRadioGroup
                :model-value="snapshotsMode"
                data-testid="editor-snapshots-mode"
                @update:model-value="val => setSnapshotsMode(String(val))"
              >
                <BFormRadio
                  value="default"
                  class="me-3"
                >
                  <span class="small">Node default</span>
                </BFormRadio>
                <BFormRadio
                  value="custom"
                  class="me-3"
                >
                  <span class="small">Custom options</span>
                </BFormRadio>
                <BFormRadio value="mithril">
                  <span class="small jm-mono">Mithril</span>
                </BFormRadio>
              </BFormRadioGroup>
            </fieldset>

            <div
              v-if="snapshotsMode === 'mithril'"
              class="d-flex align-items-center justify-content-between flex-wrap gap-2 small"
              data-testid="mithril-snapshots-notice"
            >
              <div>
                <span class="jm-pill jm-pill-cyan me-2">Mithril</span>
                This node uses the string <span class="jm-mono">"Mithril"</span> snapshot policy.
              </div>
              <BButton
                size="sm"
                variant="outline-secondary"
                @click="applyJorManagerSnapshotDefaults"
              >
                Switch to custom snapshot options (4320 / 2)
              </BButton>
            </div>

            <div
              v-else-if="snapshotsMode === 'custom'"
              class="row g-2"
            >
              <div
                v-for="sub in snapshotChildren"
                :key="sub.dotPath"
                class="col-md-4 col-sm-6"
              >
                <SchemaPrimitiveFieldRow
                  :field="sub"
                  :present="isPathPresent(sub.path)"
                  :value="getPathValue(sub.path)"
                  :raw-text-override="rawInputs[sub.dotPath]"
                  :modified="isPathModified(sub.path)"
                  :locked="false"
                  :local-error="fieldErrors[sub.dotPath]"
                  :server-error="serverErrorFor(sub.pointerPath)"
                  :legacy-test-id="sub.key === 'Interval' ? 'editor-snapshot-interval' : undefined"
                  @update-text="val => updatePrimitiveText(sub, val)"
                  @reset="resetSingleField(sub)"
                />
              </div>
            </div>

            <div
              v-else
              class="small jm-text-muted"
            >
              Omitted — cardano-node built-in snapshot cadence applies. Choose <strong>Custom options</strong> or click <strong>Apply JorManager Defaults</strong> to configure.
            </div>
          </div>

          <!-- COMPOSITE 2: Storage.LedgerDB.Backend -->
          <div
            v-else-if="item.kind === 'composite' && item.widget === 'ledgerdb-backend'"
            class="jm-composite-card"
            :class="{ 'jm-field-row-modified': isPathModified(['Storage', 'LedgerDB', 'Backend']) }"
          >
            <div class="jm-composite-head">
              <div class="jm-field-title-wrap">
                <span class="jm-field-label">LedgerDB Backend</span>
                <span class="jm-field-key jm-mono">Storage.LedgerDB.Backend</span>
                <ConfigFieldInfoPopover
                  dot-path="Storage.LedgerDB.Backend"
                  :descriptor="fieldByPath('Storage.LedgerDB.Backend')"
                />
              </div>
              <button
                v-if="isPathPresent(['Storage', 'LedgerDB', 'Backend'])"
                type="button"
                class="jm-reset-btn"
                data-testid="field-reset-btn-Storage.LedgerDB.Backend"
                @click="resetPath(['Storage', 'LedgerDB', 'Backend'], backendChildPaths)"
              >
                Reset
              </button>
            </div>

            <fieldset class="jm-inline-fieldset mb-2">
              <legend class="visually-hidden">
                LedgerDB Backend mode
              </legend>
              <BFormRadioGroup
                :model-value="backendMode"
                data-testid="editor-ledgerdb-backend-mode"
                @update:model-value="val => setBackendMode(String(val))"
              >
                <BFormRadio
                  value="default"
                  class="me-3"
                >
                  <span class="small">Node default (V2InMemory)</span>
                </BFormRadio>
                <BFormRadio
                  value="V2InMemory"
                  class="me-3"
                >
                  <span class="small jm-mono">V2InMemory</span>
                </BFormRadio>
                <BFormRadio value="LSM">
                  <span class="small jm-mono">LSM (on-disk NVMe)</span>
                </BFormRadio>
              </BFormRadioGroup>
            </fieldset>

            <div
              v-if="backendMode === 'LSM'"
              class="row g-2"
            >
              <div
                v-for="sub in backendLsmChildren"
                :key="sub.dotPath"
                class="col-md-6"
              >
                <SchemaPrimitiveFieldRow
                  :field="sub"
                  :present="isPathPresent(sub.path)"
                  :value="getPathValue(sub.path)"
                  :raw-text-override="rawInputs[sub.dotPath]"
                  :modified="isPathModified(sub.path)"
                  :locked="false"
                  :local-error="fieldErrors[sub.dotPath]"
                  :server-error="serverErrorFor(sub.pointerPath)"
                  @update-text="val => updatePrimitiveText(sub, val)"
                  @reset="resetSingleField(sub)"
                />
              </div>
            </div>
          </div>

          <!-- COMPOSITE 3: Storage.DatabasePath -->
          <div
            v-else-if="item.kind === 'composite' && item.widget === 'storage-database-path'"
            class="jm-composite-card"
            :class="{ 'jm-field-row-modified': isPathModified(['Storage', 'DatabasePath']) }"
          >
            <div class="jm-composite-head">
              <div class="jm-field-title-wrap">
                <span class="jm-field-label">Database Path</span>
                <span class="jm-field-key jm-mono">Storage.DatabasePath</span>
                <ConfigFieldInfoPopover
                  dot-path="Storage.DatabasePath"
                  :descriptor="fieldByPath('Storage.DatabasePath')"
                />
              </div>
              <button
                v-if="isPathPresent(['Storage', 'DatabasePath'])"
                type="button"
                class="jm-reset-btn"
                data-testid="field-reset-btn-Storage.DatabasePath"
                @click="resetPath(['Storage', 'DatabasePath'], ['Storage.DatabasePath', 'Storage.DatabasePath.ImmutablePath', 'Storage.DatabasePath.VolatilePath'])"
              >
                Reset
              </button>
            </div>

            <fieldset class="jm-inline-fieldset mb-2">
              <legend class="visually-hidden">
                DatabasePath mode
              </legend>
              <BFormRadioGroup
                :model-value="databasePathMode"
                data-testid="editor-database-path-mode"
                @update:model-value="val => setDatabasePathMode(String(val))"
              >
                <BFormRadio
                  value="default"
                  class="me-3"
                >
                  <span class="small">Node / CLI default</span>
                </BFormRadio>
                <BFormRadio
                  value="single"
                  class="me-3"
                >
                  <span class="small">Single Path</span>
                </BFormRadio>
                <BFormRadio value="split">
                  <span class="small">SplitDB (Immutable + Volatile)</span>
                </BFormRadio>
              </BFormRadioGroup>
            </fieldset>

            <div v-if="databasePathMode === 'single'">
              <label
                :for="`${uid}-db-single`"
                class="jm-field-label d-block mb-1"
              >
                Database directory path
              </label>
              <BFormInput
                :id="`${uid}-db-single`"
                type="text"
                size="sm"
                class="jm-mono"
                :model-value="singleDatabasePathValue"
                :state="fieldErrors['Storage.DatabasePath'] ? false : null"
                :aria-invalid="fieldErrors['Storage.DatabasePath'] ? 'true' : undefined"
                placeholder="db"
                autocorrect="off"
                autocapitalize="none"
                spellcheck="false"
                @update:model-value="val => updateSingleDatabasePath(String(val ?? ''))"
              />
              <div
                v-if="fieldErrors['Storage.DatabasePath']"
                class="small text-danger mt-1"
              >
                {{ fieldErrors['Storage.DatabasePath'] }}
              </div>
            </div>

            <div
              v-else-if="databasePathMode === 'split'"
              class="row g-2"
            >
              <div
                v-for="sub in databasePathChildren"
                :key="sub.dotPath"
                class="col-md-6"
              >
                <SchemaPrimitiveFieldRow
                  :field="sub"
                  :present="isPathPresent(sub.path)"
                  :value="getPathValue(sub.path)"
                  :raw-text-override="rawInputs[sub.dotPath]"
                  :modified="isPathModified(sub.path)"
                  :locked="false"
                  :local-error="fieldErrors[sub.dotPath]"
                  :server-error="serverErrorFor(sub.pointerPath)"
                  @update-text="val => updatePrimitiveText(sub, val)"
                  @reset="resetSingleField(sub)"
                />
              </div>
            </div>
          </div>

          <!-- COMPOSITE 4: Network.TxSubmissionLogic -->
          <div
            v-else-if="item.kind === 'composite' && item.widget === 'tx-submission-logic'"
            class="jm-composite-card"
            :class="{ 'jm-field-row-modified': isPathModified(['Network', 'TxSubmissionLogic']) }"
          >
            <div class="jm-composite-head">
              <div class="jm-field-title-wrap">
                <span class="jm-field-label">Tx-Submission Logic</span>
                <span class="jm-field-key jm-mono">Network.TxSubmissionLogic</span>
                <ConfigFieldInfoPopover
                  dot-path="Network.TxSubmissionLogic"
                  :descriptor="fieldByPath('Network.TxSubmissionLogic')"
                />
              </div>
              <button
                v-if="isPathPresent(['Network', 'TxSubmissionLogic'])"
                type="button"
                class="jm-reset-btn"
                data-testid="field-reset-btn-Network.TxSubmissionLogic"
                @click="resetPath(['Network', 'TxSubmissionLogic'], txSubmissionChildPaths)"
              >
                Reset
              </button>
            </div>

            <fieldset class="jm-inline-fieldset mb-2">
              <legend class="visually-hidden">
                TxSubmissionLogic version
              </legend>
              <BFormRadioGroup
                :model-value="txSubmissionMode"
                data-testid="editor-tx-submission-mode"
                @update:model-value="val => setTxSubmissionMode(String(val))"
              >
                <BFormRadio
                  value="default"
                  class="me-3"
                >
                  <span class="small">Node default (V1)</span>
                </BFormRadio>
                <BFormRadio
                  value="V1"
                  class="me-3"
                >
                  <span class="small jm-mono">V1</span>
                </BFormRadio>
                <BFormRadio value="V2">
                  <span class="small jm-mono">V2 (configurable window)</span>
                </BFormRadio>
              </BFormRadioGroup>
            </fieldset>

            <div
              v-if="txSubmissionMode === 'V2'"
              class="row g-2"
            >
              <div
                v-for="sub in txSubmissionV2Children"
                :key="sub.dotPath"
                class="col-md-6"
              >
                <SchemaPrimitiveFieldRow
                  :field="sub"
                  :present="isPathPresent(sub.path)"
                  :value="getPathValue(sub.path)"
                  :raw-text-override="rawInputs[sub.dotPath]"
                  :modified="isPathModified(sub.path)"
                  :locked="false"
                  :local-error="fieldErrors[sub.dotPath]"
                  :server-error="serverErrorFor(sub.pointerPath)"
                  @update-text="val => updatePrimitiveText(sub, val)"
                  @reset="resetSingleField(sub)"
                />
              </div>
            </div>
          </div>

          <!-- COMPOSITE 5: Network.AcceptedConnectionsLimit -->
          <div
            v-else-if="item.kind === 'composite' && item.widget === 'accepted-connections-limit'"
            class="jm-composite-card"
            :class="{ 'jm-field-row-modified': isPathModified(['Network', 'AcceptedConnectionsLimit']) }"
          >
            <div class="jm-composite-head">
              <div class="jm-field-title-wrap">
                <span class="jm-field-label">Accepted Connections Limit</span>
                <span class="jm-field-key jm-mono">Network.AcceptedConnectionsLimit</span>
                <ConfigFieldInfoPopover
                  dot-path="Network.AcceptedConnectionsLimit"
                  :descriptor="fieldByPath('Network.AcceptedConnectionsLimit')"
                />
              </div>
              <button
                v-if="isPathPresent(['Network', 'AcceptedConnectionsLimit'])"
                type="button"
                class="jm-reset-btn"
                data-testid="field-reset-btn-Network.AcceptedConnectionsLimit"
                @click="resetPath(['Network', 'AcceptedConnectionsLimit'], acceptedConnChildPaths)"
              >
                Reset
              </button>
            </div>
            <div class="row g-2">
              <div
                v-for="sub in acceptedConnChildren"
                :key="sub.dotPath"
                class="col-md-4"
              >
                <SchemaPrimitiveFieldRow
                  :field="sub"
                  :present="isPathPresent(sub.path)"
                  :value="getPathValue(sub.path)"
                  :raw-text-override="rawInputs[sub.dotPath]"
                  :modified="isPathModified(sub.path)"
                  :locked="false"
                  :local-error="fieldErrors[sub.dotPath]"
                  :server-error="serverErrorFor(sub.pointerPath)"
                  @update-text="val => updatePrimitiveText(sub, val)"
                  @reset="resetSingleField(sub)"
                />
              </div>
            </div>
          </div>

          <!-- COMPOSITE 6: Mempool Coupled Timeouts -->
          <div
            v-else-if="item.kind === 'composite' && item.widget === 'mempool-timeouts'"
            class="jm-composite-card"
            :class="{ 'jm-field-row-modified': isMempoolTimeoutsModified }"
          >
            <div class="jm-composite-head">
              <div class="jm-field-title-wrap">
                <span class="jm-field-label">Coupled Mempool Timeouts</span>
                <span class="jm-field-key jm-mono">Mempool.MempoolTimeout*</span>
                <ConfigFieldInfoPopover
                  dot-path="Mempool.Timeouts"
                  fallback-label="Coupled Mempool Timeouts"
                />
              </div>
              <div class="d-flex align-items-center gap-2">
                <BFormCheckbox
                  :model-value="mempoolTimeoutsEnabled"
                  switch
                  size="sm"
                  data-testid="editor-mempool-timeouts-toggle"
                  @update:model-value="val => toggleMempoolTimeouts(Boolean(val))"
                >
                  <span class="small">Override coupled timeouts</span>
                </BFormCheckbox>
                <button
                  v-if="mempoolTimeoutsEnabled"
                  type="button"
                  class="jm-reset-btn"
                  data-testid="field-reset-btn-Mempool.Timeouts"
                  @click="toggleMempoolTimeouts(false)"
                >
                  Reset
                </button>
              </div>
            </div>

            <div
              v-if="mempoolTimeoutsEnabled"
              class="row g-2 mt-1"
            >
              <div
                v-for="sub in mempoolTimeoutFields"
                :key="sub.dotPath"
                class="col-md-4"
              >
                <SchemaPrimitiveFieldRow
                  :field="sub"
                  :present="isPathPresent(sub.path)"
                  :value="getPathValue(sub.path)"
                  :raw-text-override="rawInputs[sub.dotPath]"
                  :modified="isPathModified(sub.path)"
                  :locked="false"
                  :local-error="fieldErrors[sub.dotPath]"
                  :server-error="serverErrorFor(sub.pointerPath)"
                  @update-text="val => updateCoupledMempoolTimeout(sub, val)"
                  @reset="toggleMempoolTimeouts(false)"
                />
              </div>
            </div>
            <div
              v-else
              class="small jm-text-muted"
            >
              Omitted — cardano-node requires all three timeouts (Soft, Hard, Capacity) to be set together or omitted together.
            </div>
          </div>

          <!-- COMPOSITE 7: LocalConnections gRPC Mode -->
          <div
            v-else-if="item.kind === 'composite' && item.widget === 'local-connections-grpc'"
            class="jm-composite-card"
            :class="{ 'jm-field-row-modified': isGrpcModified }"
          >
            <div class="jm-composite-head">
              <div class="jm-field-title-wrap">
                <span class="jm-field-label">gRPC Server Endpoint</span>
                <span class="jm-field-key jm-mono">LocalConnections.*Grpc*</span>
                <ConfigFieldInfoPopover
                  dot-path="LocalConnections.gRPC"
                  fallback-label="gRPC Server Endpoint"
                />
              </div>
              <button
                v-if="grpcMode !== 'disabled'"
                type="button"
                class="jm-reset-btn"
                data-testid="field-reset-btn-LocalConnections.gRPC"
                @click="setGrpcMode('disabled')"
              >
                Reset
              </button>
            </div>

            <fieldset class="jm-inline-fieldset mb-2">
              <legend class="visually-hidden">
                LocalConnections gRPC mode
              </legend>
              <BFormRadioGroup
                :model-value="grpcMode"
                data-testid="editor-grpc-mode"
                @update:model-value="val => setGrpcMode(String(val))"
              >
                <BFormRadio
                  value="disabled"
                  class="me-3"
                >
                  <span class="small">Disabled</span>
                </BFormRadio>
                <BFormRadio
                  value="socket"
                  class="me-3"
                >
                  <span class="small">Unix Socket</span>
                </BFormRadio>
                <BFormRadio
                  value="tcp"
                  class="me-3"
                >
                  <span class="small">TCP (HTTP/2)</span>
                </BFormRadio>
                <BFormRadio value="tls">
                  <span class="small">TCP + TLS</span>
                </BFormRadio>
              </BFormRadioGroup>
            </fieldset>

            <div
              v-if="grpcMode === 'socket' && fieldByPath('LocalConnections.GrpcSocketPath')"
              class="mt-1"
            >
              <SchemaPrimitiveFieldRow
                :field="fieldByPath('LocalConnections.GrpcSocketPath')!"
                :present="isPathPresent(['LocalConnections', 'GrpcSocketPath'])"
                :value="getPathValue(['LocalConnections', 'GrpcSocketPath'])"
                :raw-text-override="rawInputs['LocalConnections.GrpcSocketPath']"
                :modified="isPathModified(['LocalConnections', 'GrpcSocketPath'])"
                :locked="false"
                :local-error="fieldErrors['LocalConnections.GrpcSocketPath']"
                :server-error="serverErrorFor('/Configuration/LocalConnections/GrpcSocketPath')"
                placeholder-override="db/rpc.sock"
                @update-text="val => updatePrimitiveText(fieldByPath('LocalConnections.GrpcSocketPath')!, val)"
                @reset="setGrpcMode('disabled')"
              />
            </div>

            <div
              v-else-if="grpcMode === 'tcp' || grpcMode === 'tls'"
              class="d-flex flex-column gap-2 mt-1"
            >
              <div class="row g-2">
                <div
                  v-if="fieldByPath('LocalConnections.GrpcListenAddress')"
                  class="col-md-6"
                >
                  <SchemaPrimitiveFieldRow
                    :field="fieldByPath('LocalConnections.GrpcListenAddress')!"
                    :present="isPathPresent(['LocalConnections', 'GrpcListenAddress'])"
                    :value="getPathValue(['LocalConnections', 'GrpcListenAddress'])"
                    :raw-text-override="rawInputs['LocalConnections.GrpcListenAddress']"
                    :modified="isPathModified(['LocalConnections', 'GrpcListenAddress'])"
                    :locked="false"
                    :local-error="fieldErrors['LocalConnections.GrpcListenAddress']"
                    :server-error="serverErrorFor('/Configuration/LocalConnections/GrpcListenAddress')"
                    @update-text="val => updatePrimitiveText(fieldByPath('LocalConnections.GrpcListenAddress')!, val)"
                    @reset="resetSingleField(fieldByPath('LocalConnections.GrpcListenAddress')!)"
                  />
                </div>
                <div
                  v-if="fieldByPath('LocalConnections.GrpcListenPort')"
                  class="col-md-6"
                >
                  <SchemaPrimitiveFieldRow
                    :field="fieldByPath('LocalConnections.GrpcListenPort')!"
                    :present="isPathPresent(['LocalConnections', 'GrpcListenPort'])"
                    :value="getPathValue(['LocalConnections', 'GrpcListenPort'])"
                    :raw-text-override="rawInputs['LocalConnections.GrpcListenPort']"
                    :modified="isPathModified(['LocalConnections', 'GrpcListenPort'])"
                    :locked="false"
                    :local-error="fieldErrors['LocalConnections.GrpcListenPort']"
                    :server-error="serverErrorFor('/Configuration/LocalConnections/GrpcListenPort')"
                    placeholder-override="50051"
                    @update-text="val => updatePrimitiveText(fieldByPath('LocalConnections.GrpcListenPort')!, val)"
                    @reset="resetSingleField(fieldByPath('LocalConnections.GrpcListenPort')!)"
                  />
                </div>
              </div>

              <template v-if="grpcMode === 'tls'">
                <div class="row g-2">
                  <div
                    v-if="fieldByPath('LocalConnections.GrpcTlsCertificateFile')"
                    class="col-md-6"
                  >
                    <SchemaPrimitiveFieldRow
                      :field="fieldByPath('LocalConnections.GrpcTlsCertificateFile')!"
                      :present="isPathPresent(['LocalConnections', 'GrpcTlsCertificateFile'])"
                      :value="getPathValue(['LocalConnections', 'GrpcTlsCertificateFile'])"
                      :raw-text-override="rawInputs['LocalConnections.GrpcTlsCertificateFile']"
                      :modified="isPathModified(['LocalConnections', 'GrpcTlsCertificateFile'])"
                      :locked="false"
                      :local-error="fieldErrors['LocalConnections.GrpcTlsCertificateFile']"
                      :server-error="serverErrorFor('/Configuration/LocalConnections/GrpcTlsCertificateFile')"
                      placeholder-override="/etc/cardano/grpc-cert.pem"
                      @update-text="val => updatePrimitiveText(fieldByPath('LocalConnections.GrpcTlsCertificateFile')!, val)"
                      @reset="resetSingleField(fieldByPath('LocalConnections.GrpcTlsCertificateFile')!)"
                    />
                  </div>
                  <div
                    v-if="fieldByPath('LocalConnections.GrpcTlsPrivateKeyFile')"
                    class="col-md-6"
                  >
                    <SchemaPrimitiveFieldRow
                      :field="fieldByPath('LocalConnections.GrpcTlsPrivateKeyFile')!"
                      :present="isPathPresent(['LocalConnections', 'GrpcTlsPrivateKeyFile'])"
                      :value="getPathValue(['LocalConnections', 'GrpcTlsPrivateKeyFile'])"
                      :raw-text-override="rawInputs['LocalConnections.GrpcTlsPrivateKeyFile']"
                      :modified="isPathModified(['LocalConnections', 'GrpcTlsPrivateKeyFile'])"
                      :locked="false"
                      :local-error="fieldErrors['LocalConnections.GrpcTlsPrivateKeyFile']"
                      :server-error="serverErrorFor('/Configuration/LocalConnections/GrpcTlsPrivateKeyFile')"
                      placeholder-override="/etc/cardano/grpc-key.pem"
                      @update-text="val => updatePrimitiveText(fieldByPath('LocalConnections.GrpcTlsPrivateKeyFile')!, val)"
                      @reset="resetSingleField(fieldByPath('LocalConnections.GrpcTlsPrivateKeyFile')!)"
                    />
                  </div>
                </div>

                <!-- Repeatable GrpcTlsChainCertificateFiles list -->
                <div class="jm-field-row">
                  <div class="jm-field-header">
                    <div class="jm-field-title-wrap">
                      <span class="jm-field-label">TLS Chain Certificates</span>
                      <span class="jm-field-key jm-mono">GrpcTlsChainCertificateFiles</span>
                      <ConfigFieldInfoPopover
                        dot-path="LocalConnections.GrpcTlsChainCertificateFiles"
                        :descriptor="fieldByPath('LocalConnections.GrpcTlsChainCertificateFiles')"
                      />
                    </div>
                  </div>
                  <div class="d-flex gap-2 mb-2">
                    <label
                      :for="`${uid}-tls-chain-add`"
                      class="visually-hidden"
                    >
                      Add TLS chain certificate file path
                    </label>
                    <BFormInput
                      :id="`${uid}-tls-chain-add`"
                      v-model="newTlsChainCert"
                      size="sm"
                      class="jm-mono"
                      placeholder="/etc/cardano/ca-chain.pem"
                      autocorrect="off"
                      autocapitalize="none"
                      spellcheck="false"
                    />
                    <BButton
                      size="sm"
                      variant="outline-info"
                      :disabled="!newTlsChainCert.trim()"
                      @click="addTlsChainCert"
                    >
                      <font-awesome-icon
                        :icon="['fas', 'plus']"
                        aria-hidden="true"
                      />
                      Add
                    </BButton>
                  </div>
                  <div
                    v-if="grpcTlsChainCerts.length > 0"
                    class="d-flex flex-column gap-1"
                  >
                    <div
                      v-for="(certPath, idx) in grpcTlsChainCerts"
                      :key="`${certPath}-${idx}`"
                      class="jm-trace-row"
                    >
                      <span class="jm-mono small">{{ certPath }}</span>
                      <button
                        type="button"
                        class="btn btn-sm btn-outline-danger"
                        :aria-label="`Remove chain certificate ${certPath}`"
                        @click="removeTlsChainCert(idx)"
                      >
                        <font-awesome-icon
                          :icon="['fas', 'times']"
                          aria-hidden="true"
                        />
                      </button>
                    </div>
                  </div>
                </div>
              </template>
            </div>
          </div>

          <!-- COMPOSITE 8: HermodTracing Curated Panel -->
          <div
            v-else-if="item.kind === 'composite' && item.widget === 'hermod-tracing'"
            class="jm-composite-card"
            :class="{ 'jm-field-row-modified': isPathModified(['HermodTracing']) }"
          >
            <div
              v-if="externalHermodTracingPath !== null"
              class="small jm-text-muted"
              data-testid="external-hermod-tracing-notice"
            >
              Tracing is configured via external file path
              <span class="jm-mono text-info">{{ externalHermodTracingPath }}</span>. Edit in the JSON tab to modify or switch to an inline HermodTracing object.
            </div>

            <div
              v-else
              class="d-flex flex-column gap-3"
            >
              <!-- Forwarder & Metrics/Resource controls -->
              <div class="row g-2">
                <div class="col-md-3 col-sm-6">
                  <div class="jm-field-row h-100">
                    <div class="jm-field-header">
                      <div class="jm-field-title-wrap">
                        <label
                          :for="`${uid}-fwd-queue`"
                          class="jm-field-label"
                        >Forwarder Queue</label>
                        <span class="jm-field-key jm-mono">queueSize</span>
                        <ConfigFieldInfoPopover
                          dot-path="HermodTracing.TraceOptionForwarder.queueSize"
                          fallback-label="Forwarder Queue Size"
                        />
                      </div>
                    </div>
                    <BFormInput
                      :id="`${uid}-fwd-queue`"
                      type="text"
                      inputmode="numeric"
                      size="sm"
                      class="jm-mono"
                      :model-value="rawInputs['Forwarder.queueSize'] ?? forwarderQueueSize"
                      :state="fieldErrors['Forwarder.queueSize'] ? false : null"
                      placeholder="128 (unset)"
                      autocorrect="off"
                      spellcheck="false"
                      @update:model-value="val => setForwarderField('queueSize', val)"
                    />
                    <div
                      v-if="fieldErrors['Forwarder.queueSize']"
                      class="small text-danger mt-1"
                    >
                      {{ fieldErrors['Forwarder.queueSize'] }}
                    </div>
                  </div>
                </div>

                <div class="col-md-3 col-sm-6">
                  <div class="jm-field-row h-100">
                    <div class="jm-field-header">
                      <div class="jm-field-title-wrap">
                        <label
                          :for="`${uid}-fwd-delay`"
                          class="jm-field-label"
                        >Reconnect Delay</label>
                        <span class="jm-field-key jm-mono">maxReconnectDelay</span>
                        <ConfigFieldInfoPopover
                          dot-path="HermodTracing.TraceOptionForwarder.maxReconnectDelay"
                          fallback-label="Forwarder Max Reconnect Delay"
                        />
                      </div>
                    </div>
                    <BFormInput
                      :id="`${uid}-fwd-delay`"
                      type="text"
                      inputmode="numeric"
                      size="sm"
                      class="jm-mono"
                      :model-value="rawInputs['Forwarder.maxReconnectDelay'] ?? forwarderMaxReconnectDelay"
                      :state="fieldErrors['Forwarder.maxReconnectDelay'] ? false : null"
                      placeholder="30 (unset)"
                      autocorrect="off"
                      spellcheck="false"
                      @update:model-value="val => setForwarderField('maxReconnectDelay', val)"
                    />
                    <div
                      v-if="fieldErrors['Forwarder.maxReconnectDelay']"
                      class="small text-danger mt-1"
                    >
                      {{ fieldErrors['Forwarder.maxReconnectDelay'] }}
                    </div>
                  </div>
                </div>

                <div class="col-md-3 col-sm-6">
                  <div class="jm-field-row h-100">
                    <div class="jm-field-header">
                      <div class="jm-field-title-wrap">
                        <label
                          :for="`${uid}-metrics-prefix`"
                          class="jm-field-label"
                        >Metrics Prefix</label>
                        <ConfigFieldInfoPopover
                          dot-path="HermodTracing.TraceOptionMetricsPrefix"
                          fallback-label="Metrics Prefix"
                        />
                      </div>
                    </div>
                    <BFormInput
                      :id="`${uid}-metrics-prefix`"
                      type="text"
                      size="sm"
                      class="jm-mono"
                      :model-value="metricsPrefix"
                      placeholder="cardano.node.metrics."
                      autocorrect="off"
                      autocapitalize="none"
                      spellcheck="false"
                      @update:model-value="val => setHermodStringOption('TraceOptionMetricsPrefix', String(val ?? ''))"
                    />
                  </div>
                </div>

                <div class="col-md-3 col-sm-6">
                  <div class="jm-field-row h-100">
                    <div class="jm-field-header">
                      <div class="jm-field-title-wrap">
                        <label
                          :for="`${uid}-res-freq`"
                          class="jm-field-label"
                        >Resource Poll (ms)</label>
                        <ConfigFieldInfoPopover
                          dot-path="HermodTracing.TraceOptionResourceFrequency"
                          fallback-label="Resource Polling Frequency"
                        />
                      </div>
                    </div>
                    <BFormInput
                      :id="`${uid}-res-freq`"
                      type="text"
                      inputmode="numeric"
                      size="sm"
                      class="jm-mono"
                      :model-value="rawInputs['HermodTracing.TraceOptionResourceFrequency'] ?? resourceFrequency"
                      :state="fieldErrors['HermodTracing.TraceOptionResourceFrequency'] ? false : null"
                      placeholder="1000 (0 = off)"
                      autocorrect="off"
                      spellcheck="false"
                      @update:model-value="val => setResourceFrequency(String(val ?? ''))"
                    />
                    <div
                      v-if="fieldErrors['HermodTracing.TraceOptionResourceFrequency']"
                      class="small text-danger mt-1"
                    >
                      {{ fieldErrors['HermodTracing.TraceOptionResourceFrequency'] }}
                    </div>
                  </div>
                </div>
              </div>

              <!-- Root TraceOptions[""] -->
              <div class="jm-field-row">
                <div class="jm-field-header">
                  <div class="jm-field-title-wrap">
                    <span class="jm-field-label">Root Trace Defaults</span>
                    <span class="jm-field-key jm-mono">TraceOptions[""]</span>
                  </div>
                </div>
                <div class="row g-2">
                  <div class="col-md-4">
                    <div class="d-flex align-items-center gap-1 mb-1">
                      <label
                        :for="`${uid}-root-sev`"
                        class="small jm-text-muted mb-0"
                      >Severity</label>
                      <ConfigFieldInfoPopover
                        dot-path="HermodTracing.TraceOptions.root.severity"
                        fallback-label="Root Log Severity"
                      />
                    </div>
                    <BFormSelect
                      :id="`${uid}-root-sev`"
                      size="sm"
                      :model-value="rootTraceSeverity"
                      :options="TRACE_SEVERITIES"
                      @update:model-value="val => setRootTraceField('severity', String(val))"
                    />
                  </div>
                  <div class="col-md-4">
                    <div class="d-flex align-items-center gap-1 mb-1">
                      <label
                        :for="`${uid}-root-detail`"
                        class="small jm-text-muted mb-0"
                      >Detail</label>
                      <ConfigFieldInfoPopover
                        dot-path="HermodTracing.TraceOptions.root.detail"
                        fallback-label="Root Trace Detail"
                      />
                    </div>
                    <BFormSelect
                      :id="`${uid}-root-detail`"
                      size="sm"
                      :model-value="rootTraceDetail"
                      :options="[{ value: '', text: '(unset / node default)' }, ...TRACE_DETAILS.map(d => ({ value: d, text: d }))]"
                      @update:model-value="val => setRootTraceField('detail', String(val))"
                    />
                  </div>
                  <div class="col-md-4">
                    <div class="d-flex align-items-center gap-1 mb-1">
                      <label
                        :for="`${uid}-root-maxfreq`"
                        class="small jm-text-muted mb-0"
                      >Max Frequency (msg/s)</label>
                      <ConfigFieldInfoPopover
                        dot-path="HermodTracing.TraceOptions.root.maxFrequency"
                        fallback-label="Root Max Frequency"
                      />
                    </div>
                    <BFormInput
                      :id="`${uid}-root-maxfreq`"
                      type="text"
                      inputmode="decimal"
                      size="sm"
                      class="jm-mono"
                      :model-value="rawInputs['HermodTracing.root.maxFrequency'] ?? rootTraceMaxFrequency"
                      :state="fieldErrors['HermodTracing.root.maxFrequency'] ? false : null"
                      placeholder="unset"
                      autocorrect="off"
                      spellcheck="false"
                      @update:model-value="val => setRootTraceMaxFrequency(String(val ?? ''))"
                    />
                    <div
                      v-if="fieldErrors['HermodTracing.root.maxFrequency']"
                      class="small text-danger mt-1"
                    >
                      {{ fieldErrors['HermodTracing.root.maxFrequency'] }}
                    </div>
                  </div>
                </div>
              </div>

              <!-- Namespace Overrides -->
              <div class="jm-field-row">
                <button
                  type="button"
                  class="jm-collapse-toggle"
                  :aria-expanded="showTraceOverrides"
                  @click="showTraceOverrides = !showTraceOverrides"
                >
                  <font-awesome-icon
                    :icon="['fas', showTraceOverrides ? 'chevron-down' : 'chevron-right']"
                    aria-hidden="true"
                  />
                  Namespace Severity Overrides ({{ traceNamespaceEntries.length }})
                </button>
                <div
                  v-if="showTraceOverrides"
                  class="mt-2 d-flex flex-column gap-2"
                >
                  <div class="d-flex flex-wrap gap-2 align-items-end">
                    <div class="flex-grow-1">
                      <label
                        :for="`${uid}-trace-ns`"
                        class="small jm-text-muted d-block mb-1"
                      >
                        Add / Override Namespace
                      </label>
                      <BFormInput
                        :id="`${uid}-trace-ns`"
                        v-model="newTraceNamespace"
                        size="sm"
                        class="jm-mono"
                        placeholder="e.g. Mempool or Forge.StateInfo"
                        autocorrect="off"
                        autocapitalize="none"
                        spellcheck="false"
                      />
                    </div>
                    <div>
                      <label
                        :for="`${uid}-trace-sev`"
                        class="small jm-text-muted d-block mb-1"
                      >
                        Severity
                      </label>
                      <BFormSelect
                        :id="`${uid}-trace-sev`"
                        v-model="newTraceSeverity"
                        size="sm"
                        :options="TRACE_SEVERITIES"
                      />
                    </div>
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
                          :aria-label="`Severity for ${entry.namespace}`"
                          :model-value="entry.severity"
                          :options="TRACE_SEVERITIES"
                          @update:model-value="val => updateTraceSeverity(entry.namespace, String(val))"
                        />
                        <button
                          type="button"
                          class="btn btn-sm btn-outline-danger"
                          :aria-label="`Remove ${entry.namespace} override`"
                          @click="removeTraceNamespace(entry.namespace)"
                        >
                          <font-awesome-icon
                            :icon="['fas', 'times']"
                            aria-hidden="true"
                          />
                        </button>
                      </div>
                    </div>
                  </div>
                </div>
              </div>
            </div>
          </div>

          <!-- NESTED OBJECT GROUP (e.g. Consensus.LowLevelGenesisOptions, Leios.AnnouncementAgeLimits) -->
          <div
            v-else-if="item.kind === 'object'"
            class="jm-composite-card"
          >
            <div class="jm-composite-head">
              <div class="jm-field-title-wrap">
                <span class="jm-field-label">{{ curatedLabel(item.field.dotPath, item.field.title) }}</span>
                <span class="jm-field-key jm-mono">{{ item.field.dotPath }}</span>
                <ConfigFieldInfoPopover
                  :dot-path="item.field.dotPath"
                  :descriptor="item.field"
                />
              </div>
              <button
                v-if="isPathPresent(item.field.path)"
                type="button"
                class="jm-reset-btn"
                :data-testid="`field-reset-btn-${item.field.dotPath}`"
                @click="resetPath(item.field.path, item.children.map(c => c.dotPath))"
              >
                Reset group
              </button>
            </div>
            <div class="row g-2">
              <div
                v-for="sub in item.children"
                :key="sub.dotPath"
                class="col-md-6"
              >
                <SchemaPrimitiveFieldRow
                  :field="sub"
                  :present="isPathPresent(sub.path)"
                  :value="getPathValue(sub.path)"
                  :raw-text-override="rawInputs[sub.dotPath]"
                  :modified="isPathModified(sub.path)"
                  :locked="false"
                  :local-error="fieldErrors[sub.dotPath]"
                  :server-error="serverErrorFor(sub.pointerPath)"
                  @update-boolean="val => updatePrimitiveBoolean(sub, val)"
                  @update-enum="val => updatePrimitiveEnum(sub, val)"
                  @update-text="val => updateObjectChildText(item.field, sub, val)"
                  @reset="resetSingleField(sub)"
                />
              </div>
            </div>
          </div>

          <!-- STANDARD PRIMITIVE FIELD -->
          <SchemaPrimitiveFieldRow
            v-else-if="item.kind === 'primitive'"
            :field="item.field"
            :present="isPathPresent(item.field.path)"
            :value="getPathValue(item.field.path)"
            :raw-text-override="rawInputs[item.field.dotPath]"
            :modified="isPathModified(item.field.path)"
            :locked="false"
            :local-error="fieldErrors[item.field.dotPath]"
            :server-error="serverErrorFor(item.field.pointerPath)"
            :placeholder-override="placeholderForField(item.field)"
            :legacy-test-id="legacyTestIdFor(item.field.dotPath)"
            @update-boolean="val => updatePrimitiveBoolean(item.field, val)"
            @update-enum="val => updatePrimitiveEnum(item.field, val)"
            @update-text="val => updatePrimitiveText(item.field, val)"
            @reset="resetSingleField(item.field)"
          />
        </template>
      </div>
    </div>

    <!-- Network-Managed Safety Accordion (Protocol genesis/magic & Testing) -->
    <div
      v-if="showNetworkManagedPanel"
      class="jm-sub-panel jm-network-managed-panel"
      data-testid="network-managed-section"
    >
      <div class="jm-section-head">
        <button
          type="button"
          class="jm-section-toggle"
          :aria-expanded="isNetworkManagedExpanded"
          data-testid="network-managed-toggle"
          @click="networkManagedExpanded = !networkManagedExpanded"
        >
          <font-awesome-icon
            :icon="['fas', isNetworkManagedExpanded ? 'chevron-down' : 'chevron-right']"
            aria-hidden="true"
          />
          <font-awesome-icon
            :icon="['fas', 'lock']"
            class="text-warning"
            aria-hidden="true"
          />
          <span class="jm-section-title">Network-Managed (Protocol &amp; Testing)</span>
          <span :class="['jm-pill jm-pill-xs', networkManagedUnlocked ? 'jm-pill-amber' : 'jm-pill-neutral']">
            {{ networkManagedUnlocked ? 'Unlocked' : 'Locked' }}
          </span>
          <span class="jm-pill jm-pill-neutral jm-pill-xs">
            {{ networkManagedFieldCount }}
          </span>
        </button>

        <BFormCheckbox
          v-model="networkManagedUnlocked"
          switch
          size="sm"
          data-testid="network-managed-unlock"
        >
          <span class="small">Unlock editing</span>
        </BFormCheckbox>
      </div>

      <div
        v-if="isNetworkManagedExpanded"
        class="mt-2 d-flex flex-column gap-3"
      >
        <div class="small jm-text-muted">
          Genesis files, Blake2b hashes, network magic, and hard-fork test epochs are managed by upstream network catalogs.
          Click any <strong>(i)</strong> icon to inspect what a field does, or enable <strong>Unlock editing</strong> to override.
        </div>

        <div
          v-for="sec in visibleNetworkManagedSections"
          :key="sec.key"
          class="d-flex flex-column gap-2"
        >
          <div class="d-flex align-items-center gap-2">
            <span class="small fw-semibold text-uppercase jm-text-muted">{{ sectionLabel(sec.key) }}</span>
            <ConfigFieldInfoPopover
              :dot-path="sec.key"
              :fallback-label="sectionLabel(sec.key)"
            />
          </div>
          <div class="row g-2">
            <div
              v-for="field in sec.fields"
              :key="field.dotPath"
              class="col-md-6"
            >
              <SchemaPrimitiveFieldRow
                :field="field"
                :present="isPathPresent(field.path)"
                :value="getPathValue(field.path)"
                :raw-text-override="rawInputs[field.dotPath]"
                :modified="isPathModified(field.path)"
                :locked="!networkManagedUnlocked && field.dotPath !== 'Protocol.StartAsNonProducingNode'"
                :local-error="fieldErrors[field.dotPath]"
                :server-error="serverErrorFor(field.pointerPath)"
                @update-boolean="val => updatePrimitiveBoolean(field, val)"
                @update-enum="val => updatePrimitiveEnum(field, val)"
                @update-text="val => updatePrimitiveText(field, val)"
                @reset="resetSingleField(field)"
              />
            </div>
          </div>
        </div>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, provide, ref, useId, watch } from 'vue'
import { BButton, BFormCheckbox, BFormInput, BFormRadio, BFormRadioGroup, BFormSelect } from 'bootstrap-vue-next'
import ConfigFieldInfoPopover, { ACTIVE_INFO_POPOVER_KEY } from '@/components/ConfigFieldInfoPopover.vue'
import SchemaPrimitiveFieldRow from '@/components/SchemaPrimitiveFieldRow.vue'
import {
  COMMON_SPO_PATHS,
  CURATED_FIELD_DOCS,
  SECTION_DOCS,
  resolveFieldHelp
} from '@/utils/configFieldDocs'
import {
  FORBIDDEN_PATH_SEGMENTS,
  GRPC_CONNECTION_KEYS,
  MEMPOOL_TIMEOUT_KEYS,
  deleteAtPathAndPrune,
  getAtPath,
  isModifiedFromOriginal,
  isNumericValue,
  isPlainObject,
  parseConfigSchema,
  setAtPath,
  validateNumericBounds,
  validatePathString,
  validatePrimitiveValue,
  type CompositeWidgetId,
  type SchemaFieldDescriptor
} from '@/utils/configSchemaParser'
import type { SchemaValidationIssue } from '@/types'

interface Props {
  draftObject: Record<string, unknown>
  originalObject: Record<string, unknown> | null
  schemaJson: string | null
  nodeType: string
  schemaVersion: number
  validationIssues: SchemaValidationIssue[]
  fieldErrors: Record<string, string | null>
}

const props = defineProps<Props>()

const emit = defineEmits<{
  mutate: [mutator: (cfg: Record<string, unknown>) => void]
  'update:fieldErrors': [errors: Record<string, string | null>]
}>()

const uid = useId()
const searchInputId = computed(() => `cfg-search-${uid}`)

// Single active (i) popover coordination across the entire Settings Editor
const activeInfoPopoverId = ref<string | null>(null)
provide(ACTIVE_INFO_POPOVER_KEY, activeInfoPopoverId)

const filterMode = ref<'common' | 'configured' | 'modified' | 'all'>('common')
const searchQuery = ref('')
const collapsedSections = ref<Record<string, boolean>>({})
const networkManagedExpanded = ref(false)
const networkManagedUnlocked = ref(false)
const showTraceOverrides = ref(false)
const newTraceNamespace = ref('')
const newTraceSeverity = ref('Info')
const newTlsChainCert = ref('')
const rawInputs = ref<Record<string, string>>({})

const TRACE_SEVERITIES = [
  'Debug', 'Info', 'Notice', 'Warning', 'Error', 'Critical', 'Alert', 'Emergency', 'Silence'
]
const TRACE_DETAILS = ['DMinimal', 'DNormal', 'DDetailed', 'DMaximum']

// Clear raw text buffers when parent resets fieldErrors (e.g., direct JSON edit or modal reset)
watch(() => props.fieldErrors, next => {
  if (Object.keys(next).length === 0) {
    rawInputs.value = {}
  }
})

const parsedSchema = computed(() => parseConfigSchema(props.schemaJson))

const draftCfg = computed<Record<string, unknown>>(() =>
  isPlainObject(props.draftObject.Configuration) ? props.draftObject.Configuration : {}
)

const originalCfg = computed<Record<string, unknown> | null>(() =>
  props.originalObject && isPlainObject(props.originalObject.Configuration)
    ? props.originalObject.Configuration
    : null
)

const serverErrorsByPointer = computed<Record<string, string>>(() => {
  const map: Record<string, string> = {}
  for (const issue of props.validationIssues) {
    if (issue.severity === 'warning') continue
    if (!map[issue.path]) {
      map[issue.path] = issue.message
    }
  }
  return map
})

function serverErrorFor(pointerPath: string): string | null {
  return serverErrorsByPointer.value[pointerPath] ?? null
}

function fieldByPath(dotPath: string): SchemaFieldDescriptor | undefined {
  return parsedSchema.value.fieldsByDotPath[dotPath]
}

function isPathPresent(path: string[]): boolean {
  return getAtPath(draftCfg.value, path).present
}

function getPathValue(path: string[]): unknown {
  return getAtPath(draftCfg.value, path).value
}

function isPathModified(path: string[]): boolean {
  return isModifiedFromOriginal(draftCfg.value, originalCfg.value, path)
}

function setFieldError(key: string, message: string | null) {
  emit('update:fieldErrors', {
    ...props.fieldErrors,
    [key]: message
  })
}

function clearFieldErrors(keys: string[]) {
  const next = { ...props.fieldErrors }
  for (const k of keys) {
    delete next[k]
    delete rawInputs.value[k]
  }
  emit('update:fieldErrors', next)
}

function sectionLabel(key: string): string {
  return SECTION_DOCS[key]?.label ?? key
}

function curatedLabel(dotPath: string, fallback: string): string {
  return CURATED_FIELD_DOCS[dotPath]?.label ?? fallback
}

function legacyTestIdFor(dotPath: string): string | undefined {
  switch (dotPath) {
    case 'Consensus.ConsensusMode':
      return 'editor-consensus-mode'
    case 'Consensus.PreparedForging':
      return 'editor-prepared-forging'
    case 'Network.PeerSharing':
      return 'editor-peer-sharing'
    case 'Network.MaxConcurrencyDeadline':
      return 'editor-max-concurrency'
    default:
      return undefined
  }
}

function placeholderForField(field: SchemaFieldDescriptor): string | undefined {
  if (field.dotPath === 'Network.MaxConcurrencyDeadline') {
    return props.nodeType === 'core' ? '2 (core default)' : '1 (schema default)'
  }
  return undefined
}

function selectFilter(mode: 'common' | 'configured' | 'modified' | 'all') {
  filterMode.value = mode
  searchQuery.value = ''
}

const isSearching = computed(() => searchQuery.value.trim().length > 0)

function isSectionExpanded(secKey: string): boolean {
  if (isSearching.value) return true
  return collapsedSections.value[secKey] !== true
}

function toggleSection(secKey: string) {
  collapsedSections.value = {
    ...collapsedSections.value,
    [secKey]: isSectionExpanded(secKey)
  }
}

// Structured render items per section
type RenderItem =
  | { id: string; kind: 'primitive'; field: SchemaFieldDescriptor }
  | { id: string; kind: 'object'; field: SchemaFieldDescriptor; children: SchemaFieldDescriptor[] }
  | { id: string; kind: 'composite'; widget: CompositeWidgetId; dotPath: string; path: string[]; childPaths: SchemaFieldDescriptor[] }

const snapshotChildren = computed(() => fieldByPath('Storage.LedgerDB.Snapshots')?.children ?? [])
const snapshotChildPaths = computed(() => ['Storage.LedgerDB.Snapshots', ...snapshotChildren.value.map(c => c.dotPath)])
const backendLsmChildren = computed(() => fieldByPath('Storage.LedgerDB.Backend')?.children ?? [])
const backendChildPaths = computed(() => ['Storage.LedgerDB.Backend', ...backendLsmChildren.value.map(c => c.dotPath)])
const databasePathChildren = computed(() => fieldByPath('Storage.DatabasePath')?.children ?? [])
const txSubmissionV2Children = computed(() => fieldByPath('Network.TxSubmissionLogic')?.children ?? [])
const txSubmissionChildPaths = computed(() => ['Network.TxSubmissionLogic', ...txSubmissionV2Children.value.map(c => c.dotPath)])
const acceptedConnChildren = computed(() => fieldByPath('Network.AcceptedConnectionsLimit')?.children ?? [])
const acceptedConnChildPaths = computed(() => ['Network.AcceptedConnectionsLimit', ...acceptedConnChildren.value.map(c => c.dotPath)])

const mempoolTimeoutFields = computed(() =>
  MEMPOOL_TIMEOUT_KEYS
    .map(k => fieldByPath(`Mempool.${k}`))
    .filter((f): f is SchemaFieldDescriptor => Boolean(f))
)

const grpcFields = computed(() =>
  GRPC_CONNECTION_KEYS
    .map(k => fieldByPath(`LocalConnections.${k}`))
    .filter((f): f is SchemaFieldDescriptor => Boolean(f))
)

function buildOperatorItemsForSection(sectionKey: string, fields: SchemaFieldDescriptor[]): RenderItem[] {
  const items: RenderItem[] = []
  let mempoolWidgetAdded = false
  let grpcWidgetAdded = false

  const walk = (list: SchemaFieldDescriptor[]) => {
    for (const field of list) {
      if (sectionKey === 'Mempool' && (MEMPOOL_TIMEOUT_KEYS as readonly string[]).includes(field.key)) {
        if (!mempoolWidgetAdded) {
          mempoolWidgetAdded = true
          items.push({
            id: 'composite:mempool-timeouts',
            kind: 'composite',
            widget: 'mempool-timeouts',
            dotPath: 'Mempool.Timeouts',
            path: ['Mempool'],
            childPaths: mempoolTimeoutFields.value
          })
        }
        continue
      }

      if (sectionKey === 'LocalConnections' && (GRPC_CONNECTION_KEYS as readonly string[]).includes(field.key)) {
        if (!grpcWidgetAdded) {
          grpcWidgetAdded = true
          items.push({
            id: 'composite:local-connections-grpc',
            kind: 'composite',
            widget: 'local-connections-grpc',
            dotPath: 'LocalConnections.gRPC',
            path: ['LocalConnections'],
            childPaths: grpcFields.value
          })
        }
        continue
      }

      if (field.kind === 'composite' && field.compositeWidget) {
        items.push({
          id: `composite:${field.dotPath}`,
          kind: 'composite',
          widget: field.compositeWidget,
          dotPath: field.dotPath,
          path: field.path,
          childPaths: field.children
        })
        continue
      }

      // Storage.LedgerDB is a container whose children include composite widgets (Snapshots, Backend) + primitives (QueryBatchSize)
      if (field.dotPath === 'Storage.LedgerDB' && field.children.length > 0) {
        walk(field.children)
        continue
      }

      if (field.kind === 'object' && field.children.length > 0) {
        items.push({
          id: `object:${field.dotPath}`,
          kind: 'object',
          field,
          children: field.children
        })
        continue
      }

      items.push({
        id: `primitive:${field.dotPath}`,
        kind: 'primitive',
        field
      })
    }
  }

  walk(fields)
  return items
}

function matchesSearch(dotPath: string, descriptor?: SchemaFieldDescriptor | null): boolean {
  const q = searchQuery.value.trim().toLowerCase()
  if (!q) return true
  const help = resolveFieldHelp(dotPath, descriptor ?? null)
  const haystack = [
    dotPath,
    descriptor?.key ?? '',
    descriptor?.description ?? '',
    help.title,
    help.summary,
    help.spoAdvice ?? '',
    help.couplingNote ?? ''
  ]
    .join(' ')
    .toLowerCase()
  return haystack.includes(q)
}

function itemIsPresent(item: RenderItem): boolean {
  if (item.kind === 'primitive') return isPathPresent(item.field.path)
  if (item.kind === 'object') {
    return isPathPresent(item.field.path) || item.children.some(c => isPathPresent(c.path))
  }
  if (item.widget === 'mempool-timeouts') return mempoolTimeoutsEnabled.value
  if (item.widget === 'local-connections-grpc') return grpcMode.value !== 'disabled'
  return isPathPresent(item.path)
}

function itemIsModified(item: RenderItem): boolean {
  if (item.kind === 'primitive') return isPathModified(item.field.path)
  if (item.kind === 'object') {
    return isPathModified(item.field.path) || item.children.some(c => isPathModified(c.path))
  }
  if (item.widget === 'mempool-timeouts') return isMempoolTimeoutsModified.value
  if (item.widget === 'local-connections-grpc') return isGrpcModified.value
  return isPathModified(item.path)
}

function itemMatchesFilter(item: RenderItem): boolean {
  if (isSearching.value) {
    if (item.kind === 'primitive') return matchesSearch(item.field.dotPath, item.field)
    if (item.kind === 'object') {
      return (
        matchesSearch(item.field.dotPath, item.field) ||
        item.children.some(c => matchesSearch(c.dotPath, c))
      )
    }
    return (
      matchesSearch(item.dotPath, fieldByPath(item.dotPath)) ||
      item.childPaths.some(c => matchesSearch(c.dotPath, c))
    )
  }

  switch (filterMode.value) {
    case 'common':
      if (item.kind === 'primitive') return COMMON_SPO_PATHS.has(item.field.dotPath)
      if (item.kind === 'composite') return COMMON_SPO_PATHS.has(item.dotPath)
      return false
    case 'configured':
      return itemIsPresent(item)
    case 'modified':
      return itemIsModified(item)
    case 'all':
      return true
  }
}

const visibleSections = computed(() => {
  const result: Array<{ key: string; items: RenderItem[] }> = []

  for (const section of parsedSchema.value.sections) {
    if (section.networkManaged) {
      // Surface Protocol.StartAsNonProducingNode unlocked in Common SPO view!
      if (section.key === 'Protocol') {
        const standby = section.fields.find(f => f.dotPath === 'Protocol.StartAsNonProducingNode')
        if (standby) {
          const item: RenderItem = { id: `primitive:${standby.dotPath}`, kind: 'primitive', field: standby }
          if (!isSearching.value && filterMode.value === 'common') {
            result.push({ key: 'Protocol', items: [item] })
          }
        }
      }
      continue
    }

    const allItems = buildOperatorItemsForSection(section.key, section.fields)
    const filtered = allItems.filter(itemMatchesFilter)
    if (filtered.length > 0) {
      result.push({ key: section.key, items: filtered })
    }
  }

  return result
})

const visibleNetworkManagedSections = computed(() => {
  const sections: Array<{ key: string; fields: SchemaFieldDescriptor[] }> = []
  for (const section of parsedSchema.value.sections) {
    if (!section.networkManaged) continue
    const matching = section.fields.filter(field => {
      if (isSearching.value) {
        return matchesSearch(field.dotPath, field)
      }
      switch (filterMode.value) {
        case 'common':
          return false
        case 'configured':
          return isPathPresent(field.path)
        case 'modified':
          return isPathModified(field.path)
        case 'all':
          return true
      }
    })
    if (matching.length > 0) {
      sections.push({ key: section.key, fields: matching })
    }
  }
  return sections
})

const networkManagedFieldCount = computed(() =>
  visibleNetworkManagedSections.value.reduce((acc, s) => acc + s.fields.length, 0)
)

const showNetworkManagedPanel = computed(() => networkManagedFieldCount.value > 0)

const isNetworkManagedExpanded = computed(() => isSearching.value || networkManagedExpanded.value)

const totalVisibleItems = computed(() =>
  visibleSections.value.reduce((acc, s) => acc + s.items.length, 0) + networkManagedFieldCount.value
)

const totalOptionCount = computed(() => parsedSchema.value.allLeafFields.length)

const configuredCount = computed(() =>
  parsedSchema.value.allLeafFields.filter(f => isPathPresent(f.path)).length
)

const modifiedCount = computed(() =>
  parsedSchema.value.allLeafFields.filter(f => isPathModified(f.path)).length
)

// Primitive mutations
function updatePrimitiveBoolean(field: SchemaFieldDescriptor, value: boolean) {
  emit('mutate', cfg => {
    setAtPath(cfg, field.path, value)
  })
}

function updatePrimitiveEnum(field: SchemaFieldDescriptor, value: string) {
  const res = validatePrimitiveValue(field, value)
  if (!res.valid) {
    setFieldError(field.dotPath, res.error ?? 'Invalid option')
    return
  }
  setFieldError(field.dotPath, null)
  emit('mutate', cfg => {
    setAtPath(cfg, field.path, res.parsed)
  })
}

function updatePrimitiveText(field: SchemaFieldDescriptor, raw: string) {
  const trimmed = raw.trim()
  if (!trimmed && !field.required) {
    delete rawInputs.value[field.dotPath]
    setFieldError(field.dotPath, null)
    emit('mutate', cfg => {
      deleteAtPathAndPrune(cfg, field.path, 0)
    })
    return
  }

  rawInputs.value = { ...rawInputs.value, [field.dotPath]: raw }
  const res = validatePrimitiveValue(field, field.kind === 'path' || field.kind === 'string' ? raw : trimmed)
  if (!res.valid) {
    setFieldError(field.dotPath, res.error ?? 'Invalid value')
    return
  }
  delete rawInputs.value[field.dotPath]
  setFieldError(field.dotPath, null)
  emit('mutate', cfg => {
    setAtPath(cfg, field.path, res.parsed)
  })
}

function updateObjectChildText(parent: SchemaFieldDescriptor, child: SchemaFieldDescriptor, raw: string) {
  // Leios.AnnouncementAgeLimits requires both Receive and Send together when present
  if (parent.dotPath === 'Leios.AnnouncementAgeLimits') {
    const trimmed = raw.trim()
    if (!trimmed) {
      delete rawInputs.value[child.dotPath]
      setFieldError(child.dotPath, null)
      emit('mutate', cfg => {
        deleteAtPathAndPrune(cfg, parent.path, 0)
      })
      return
    }
    rawInputs.value = { ...rawInputs.value, [child.dotPath]: raw }
    const res = validatePrimitiveValue(child, trimmed)
    if (!res.valid) {
      setFieldError(child.dotPath, res.error ?? 'Invalid value')
      return
    }
    delete rawInputs.value[child.dotPath]
    setFieldError(child.dotPath, null)
    emit('mutate', cfg => {
      const existing = getAtPath(cfg, parent.path).value
      if (!isPlainObject(existing)) {
        setAtPath(cfg, parent.path, { Send: 300, Receive: 600 })
      }
      setAtPath(cfg, child.path, res.parsed)
    })
    return
  }
  updatePrimitiveText(child, raw)
}

function resetSingleField(field: SchemaFieldDescriptor) {
  clearFieldErrors([field.dotPath])
  emit('mutate', cfg => {
    deleteAtPathAndPrune(cfg, field.path, 0)
  })
}

function resetPath(path: string[], errorKeys: string[]) {
  clearFieldErrors(errorKeys)
  emit('mutate', cfg => {
    deleteAtPathAndPrune(cfg, path, 0)
  })
}

// COMPOSITE 1: Storage.LedgerDB.Snapshots
const snapshotsMode = computed<'default' | 'custom' | 'mithril'>(() => {
  const state = getAtPath(draftCfg.value, ['Storage', 'LedgerDB', 'Snapshots'])
  if (!state.present) return 'default'
  if (state.value === 'Mithril') return 'mithril'
  if (isPlainObject(state.value)) return 'custom'
  return 'default'
})

function setSnapshotsMode(mode: string) {
  clearFieldErrors(snapshotChildPaths.value)
  if (mode === 'default') {
    emit('mutate', cfg => {
      deleteAtPathAndPrune(cfg, ['Storage', 'LedgerDB', 'Snapshots'], 0)
    })
  } else if (mode === 'mithril') {
    emit('mutate', cfg => {
      setAtPath(cfg, ['Storage', 'LedgerDB', 'Snapshots'], 'Mithril')
    })
  } else if (mode === 'custom') {
    emit('mutate', cfg => {
      const current = getAtPath(cfg, ['Storage', 'LedgerDB', 'Snapshots']).value
      if (!isPlainObject(current)) {
        setAtPath(cfg, ['Storage', 'LedgerDB', 'Snapshots'], { Interval: 4320, NumOfDiskSnapshots: 2 })
      }
    })
  }
}

function applyJorManagerSnapshotDefaults() {
  clearFieldErrors(snapshotChildPaths.value)
  emit('mutate', cfg => {
    const existing = getAtPath(cfg, ['Storage', 'LedgerDB', 'Snapshots']).value
    const next = isPlainObject(existing) ? { ...existing } : {}
    next.Interval = 4320
    next.NumOfDiskSnapshots = 2
    setAtPath(cfg, ['Storage', 'LedgerDB', 'Snapshots'], next)
  })
}

// COMPOSITE 2: Storage.LedgerDB.Backend
const backendMode = computed<'default' | 'V2InMemory' | 'LSM'>(() => {
  const state = getAtPath(draftCfg.value, ['Storage', 'LedgerDB', 'Backend'])
  if (!state.present) return 'default'
  if (state.value === 'V2InMemory') return 'V2InMemory'
  if (isPlainObject(state.value) && isPlainObject(state.value.LSM)) return 'LSM'
  return 'default'
})

function setBackendMode(mode: string) {
  clearFieldErrors(backendChildPaths.value)
  if (mode === 'default') {
    emit('mutate', cfg => {
      deleteAtPathAndPrune(cfg, ['Storage', 'LedgerDB', 'Backend'], 0)
    })
  } else if (mode === 'V2InMemory') {
    emit('mutate', cfg => {
      setAtPath(cfg, ['Storage', 'LedgerDB', 'Backend'], 'V2InMemory')
    })
  } else if (mode === 'LSM') {
    emit('mutate', cfg => {
      setAtPath(cfg, ['Storage', 'LedgerDB', 'Backend'], { LSM: {} })
    })
  }
}

// COMPOSITE 3: Storage.DatabasePath
const databasePathMode = computed<'default' | 'single' | 'split'>(() => {
  const state = getAtPath(draftCfg.value, ['Storage', 'DatabasePath'])
  if (!state.present) return 'default'
  if (typeof state.value === 'string') return 'single'
  if (isPlainObject(state.value)) return 'split'
  return 'default'
})

const singleDatabasePathValue = computed(() => {
  if (rawInputs.value['Storage.DatabasePath'] !== undefined) {
    return rawInputs.value['Storage.DatabasePath']
  }
  const val = getPathValue(['Storage', 'DatabasePath'])
  return typeof val === 'string' ? val : ''
})

function setDatabasePathMode(mode: string) {
  clearFieldErrors(['Storage.DatabasePath', 'Storage.DatabasePath.ImmutablePath', 'Storage.DatabasePath.VolatilePath'])
  if (mode === 'default') {
    emit('mutate', cfg => {
      deleteAtPathAndPrune(cfg, ['Storage', 'DatabasePath'], 0)
    })
  } else if (mode === 'single') {
    emit('mutate', cfg => {
      setAtPath(cfg, ['Storage', 'DatabasePath'], 'db')
    })
  } else if (mode === 'split') {
    emit('mutate', cfg => {
      setAtPath(cfg, ['Storage', 'DatabasePath'], {
        ImmutablePath: 'db/immutable',
        VolatilePath: 'db/volatile'
      })
    })
  }
}

function updateSingleDatabasePath(raw: string) {
  rawInputs.value = { ...rawInputs.value, 'Storage.DatabasePath': raw }
  const res = validatePathString(raw)
  if (!res.valid) {
    setFieldError('Storage.DatabasePath', res.error ?? 'Invalid path')
    return
  }
  delete rawInputs.value['Storage.DatabasePath']
  setFieldError('Storage.DatabasePath', null)
  emit('mutate', cfg => {
    setAtPath(cfg, ['Storage', 'DatabasePath'], res.parsed)
  })
}

// COMPOSITE 4: Network.TxSubmissionLogic
const txSubmissionMode = computed<'default' | 'V1' | 'V2'>(() => {
  const state = getAtPath(draftCfg.value, ['Network', 'TxSubmissionLogic'])
  if (!state.present) return 'default'
  if (state.value === 'V1') return 'V1'
  if (isPlainObject(state.value) && isPlainObject(state.value.V2)) return 'V2'
  return 'default'
})

function setTxSubmissionMode(mode: string) {
  clearFieldErrors(txSubmissionChildPaths.value)
  if (mode === 'default') {
    emit('mutate', cfg => {
      deleteAtPathAndPrune(cfg, ['Network', 'TxSubmissionLogic'], 0)
    })
  } else if (mode === 'V1') {
    emit('mutate', cfg => {
      setAtPath(cfg, ['Network', 'TxSubmissionLogic'], 'V1')
    })
  } else if (mode === 'V2') {
    emit('mutate', cfg => {
      setAtPath(cfg, ['Network', 'TxSubmissionLogic'], {
        V2: { MaxTxIdsToRequest: 10, MaxUnacknowledgedTxIds: 10 }
      })
    })
  }
}

// COMPOSITE 6: Mempool Coupled Timeouts
const mempoolTimeoutsEnabled = computed(() =>
  MEMPOOL_TIMEOUT_KEYS.some(k => isPathPresent(['Mempool', k]))
)

const isMempoolTimeoutsModified = computed(() =>
  MEMPOOL_TIMEOUT_KEYS.some(k => isPathModified(['Mempool', k]))
)

function toggleMempoolTimeouts(enabled: boolean) {
  clearFieldErrors(MEMPOOL_TIMEOUT_KEYS.map(k => `Mempool.${k}`))
  if (!enabled) {
    emit('mutate', cfg => {
      for (const k of MEMPOOL_TIMEOUT_KEYS) {
        deleteAtPathAndPrune(cfg, ['Mempool', k], 0)
      }
    })
  } else {
    emit('mutate', cfg => {
      setAtPath(cfg, ['Mempool', 'MempoolTimeoutSoft'], 1.0)
      setAtPath(cfg, ['Mempool', 'MempoolTimeoutHard'], 1.5)
      setAtPath(cfg, ['Mempool', 'MempoolTimeoutCapacity'], 5.0)
    })
  }
}

function updateCoupledMempoolTimeout(field: SchemaFieldDescriptor, raw: string) {
  const trimmed = raw.trim()
  rawInputs.value = { ...rawInputs.value, [field.dotPath]: raw }
  const res = validatePrimitiveValue(field, trimmed)
  if (!res.valid) {
    setFieldError(field.dotPath, res.error ?? 'Must be a valid number')
    return
  }
  delete rawInputs.value[field.dotPath]
  setFieldError(field.dotPath, null)
  emit('mutate', cfg => {
    if (!getAtPath(cfg, ['Mempool', 'MempoolTimeoutSoft']).present) setAtPath(cfg, ['Mempool', 'MempoolTimeoutSoft'], 1.0)
    if (!getAtPath(cfg, ['Mempool', 'MempoolTimeoutHard']).present) setAtPath(cfg, ['Mempool', 'MempoolTimeoutHard'], 1.5)
    if (!getAtPath(cfg, ['Mempool', 'MempoolTimeoutCapacity']).present) setAtPath(cfg, ['Mempool', 'MempoolTimeoutCapacity'], 5.0)
    setAtPath(cfg, field.path, res.parsed)
  })
}

// COMPOSITE 7: LocalConnections gRPC Mode
const grpcMode = computed<'disabled' | 'socket' | 'tcp' | 'tls'>(() => {
  const enabled = getPathValue(['LocalConnections', 'EnableGrpc']) === true
  const hasSocket = isPathPresent(['LocalConnections', 'GrpcSocketPath'])
  const hasTls =
    isPathPresent(['LocalConnections', 'GrpcTlsCertificateFile']) ||
    isPathPresent(['LocalConnections', 'GrpcTlsPrivateKeyFile']) ||
    isPathPresent(['LocalConnections', 'GrpcTlsChainCertificateFiles'])
  const hasTcp =
    isPathPresent(['LocalConnections', 'GrpcListenPort']) ||
    isPathPresent(['LocalConnections', 'GrpcListenAddress'])

  if (!enabled && !hasSocket && !hasTcp && !hasTls) return 'disabled'
  if (hasSocket) return 'socket'
  if (hasTls) return 'tls'
  if (hasTcp || enabled) return 'tcp'
  return 'disabled'
})

const isGrpcModified = computed(() =>
  GRPC_CONNECTION_KEYS.some(k => isPathModified(['LocalConnections', k]))
)

const grpcTlsChainCerts = computed<string[]>(() => {
  const val = getPathValue(['LocalConnections', 'GrpcTlsChainCertificateFiles'])
  return Array.isArray(val) ? val.filter((v): v is string => typeof v === 'string') : []
})

function setGrpcMode(mode: string) {
  clearFieldErrors(GRPC_CONNECTION_KEYS.map(k => `LocalConnections.${k}`))
  emit('mutate', cfg => {
    // Clean all gRPC keys first to guarantee zero mutual-exclusion conflicts
    for (const k of GRPC_CONNECTION_KEYS) {
      deleteAtPathAndPrune(cfg, ['LocalConnections', k], 0)
    }
    if (mode === 'socket') {
      setAtPath(cfg, ['LocalConnections', 'EnableGrpc'], true)
      setAtPath(cfg, ['LocalConnections', 'GrpcSocketPath'], 'db/rpc.sock')
    } else if (mode === 'tcp') {
      setAtPath(cfg, ['LocalConnections', 'EnableGrpc'], true)
      setAtPath(cfg, ['LocalConnections', 'GrpcListenAddress'], '127.0.0.1')
      setAtPath(cfg, ['LocalConnections', 'GrpcListenPort'], 50051)
    } else if (mode === 'tls') {
      setAtPath(cfg, ['LocalConnections', 'EnableGrpc'], true)
      setAtPath(cfg, ['LocalConnections', 'GrpcListenAddress'], '127.0.0.1')
      setAtPath(cfg, ['LocalConnections', 'GrpcListenPort'], 50051)
      setAtPath(cfg, ['LocalConnections', 'GrpcTlsCertificateFile'], '/etc/cardano/grpc-cert.pem')
      setAtPath(cfg, ['LocalConnections', 'GrpcTlsPrivateKeyFile'], '/etc/cardano/grpc-key.pem')
    }
  })
}

function addTlsChainCert() {
  const res = validatePathString(newTlsChainCert.value)
  if (!res.valid || !res.parsed) return
  const nextPath = res.parsed
  emit('mutate', cfg => {
    const existing = getAtPath(cfg, ['LocalConnections', 'GrpcTlsChainCertificateFiles']).value
    const list = Array.isArray(existing) ? [...existing, nextPath] : [nextPath]
    setAtPath(cfg, ['LocalConnections', 'GrpcTlsChainCertificateFiles'], list)
  })
  newTlsChainCert.value = ''
}

function removeTlsChainCert(index: number) {
  emit('mutate', cfg => {
    const existing = getAtPath(cfg, ['LocalConnections', 'GrpcTlsChainCertificateFiles']).value
    if (!Array.isArray(existing)) return
    const next = existing.filter((_, idx) => idx !== index)
    if (next.length === 0) {
      deleteAtPathAndPrune(cfg, ['LocalConnections', 'GrpcTlsChainCertificateFiles'], 0)
    } else {
      setAtPath(cfg, ['LocalConnections', 'GrpcTlsChainCertificateFiles'], next)
    }
  })
}

// COMPOSITE 8: HermodTracing
const externalHermodTracingPath = computed(() => {
  const val = draftCfg.value.HermodTracing
  return typeof val === 'string' ? val : null
})

function getHermodObj(): Record<string, unknown> | undefined {
  const val = draftCfg.value.HermodTracing
  return isPlainObject(val) ? val : undefined
}

const forwarderQueueSize = computed(() => {
  const fwd = getHermodObj()?.TraceOptionForwarder
  const val = isPlainObject(fwd) ? fwd.queueSize : undefined
  return isNumericValue(val) ? String(val) : ''
})

const forwarderMaxReconnectDelay = computed(() => {
  const fwd = getHermodObj()?.TraceOptionForwarder
  const val = isPlainObject(fwd) ? fwd.maxReconnectDelay : undefined
  return isNumericValue(val) ? String(val) : ''
})

const metricsPrefix = computed(() => {
  const val = getHermodObj()?.TraceOptionMetricsPrefix
  return typeof val === 'string' ? val : ''
})

const resourceFrequency = computed(() => {
  const val = getHermodObj()?.TraceOptionResourceFrequency
  return isNumericValue(val) ? String(val) : ''
})

const rootTraceEntry = computed<Record<string, unknown> | undefined>(() => {
  const opts = getHermodObj()?.TraceOptions
  if (!isPlainObject(opts)) return undefined
  return isPlainObject(opts['']) ? opts[''] : undefined
})

const rootTraceSeverity = computed(() =>
  typeof rootTraceEntry.value?.severity === 'string' ? rootTraceEntry.value.severity : 'Notice'
)

const rootTraceDetail = computed(() =>
  typeof rootTraceEntry.value?.detail === 'string' ? rootTraceEntry.value.detail : ''
)

const rootTraceMaxFrequency = computed(() => {
  const val = rootTraceEntry.value?.maxFrequency
  return isNumericValue(val) ? String(val) : ''
})

const traceNamespaceEntries = computed(() => {
  const opts = getHermodObj()?.TraceOptions
  if (!isPlainObject(opts)) return []
  return Object.entries(opts)
    .filter(([ns]) => ns !== '')
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([namespace, entry]) => ({
      namespace,
      severity: isPlainObject(entry) && typeof entry.severity === 'string' ? entry.severity : 'Notice'
    }))
})

function setForwarderField(field: 'queueSize' | 'maxReconnectDelay', raw: unknown) {
  if (externalHermodTracingPath.value !== null) return
  const errKey = `Forwarder.${field}`
  const str = String(raw ?? '').trim()
  if (!str) {
    delete rawInputs.value[errKey]
    setFieldError(errKey, null)
    emit('mutate', cfg => {
      const tracing = cfg.HermodTracing
      if (!isPlainObject(tracing) || !isPlainObject(tracing.TraceOptionForwarder)) return
      const fwd = tracing.TraceOptionForwarder
      delete fwd[field]
      if (field === 'queueSize') {
        delete fwd.connQueueSize
        delete fwd.disconnQueueSize
      }
      if (Object.keys(fwd).length === 0) {
        delete tracing.TraceOptionForwarder
      }
    })
    return
  }
  rawInputs.value = { ...rawInputs.value, [errKey]: String(raw ?? '') }
  const res = validateNumericBounds(str, { isInteger: true, min: 1n, max: BigInt(Number.MAX_SAFE_INTEGER) })
  if (!res.valid || res.parsed === undefined) {
    setFieldError(errKey, res.error ?? 'Must be an integer >= 1')
    return
  }
  delete rawInputs.value[errKey]
  setFieldError(errKey, null)
  emit('mutate', cfg => {
    if (!isPlainObject(cfg.HermodTracing)) cfg.HermodTracing = {}
    const tracing = cfg.HermodTracing as Record<string, unknown>
    if (!isPlainObject(tracing.TraceOptionForwarder)) tracing.TraceOptionForwarder = {}
    const fwd = tracing.TraceOptionForwarder as Record<string, unknown>
    const legacyQueue = Math.max(Number(fwd.connQueueSize ?? 0), Number(fwd.disconnQueueSize ?? 0))
    delete fwd.connQueueSize
    delete fwd.disconnQueueSize
    if (!isNumericValue(fwd.queueSize)) fwd.queueSize = legacyQueue > 0 ? legacyQueue : 128
    if (!isNumericValue(fwd.maxReconnectDelay)) fwd.maxReconnectDelay = 30
    fwd[field] = res.parsed
  })
}

function setHermodStringOption(key: string, raw: string) {
  if (externalHermodTracingPath.value !== null) return
  if (!raw.trim()) {
    emit('mutate', cfg => {
      deleteAtPathAndPrune(cfg, ['HermodTracing', key], 0)
    })
    return
  }
  emit('mutate', cfg => {
    setAtPath(cfg, ['HermodTracing', key], raw)
  })
}

function setResourceFrequency(raw: string) {
  if (externalHermodTracingPath.value !== null) return
  const errKey = 'HermodTracing.TraceOptionResourceFrequency'
  const trimmed = raw.trim()
  if (!trimmed) {
    delete rawInputs.value[errKey]
    setFieldError(errKey, null)
    emit('mutate', cfg => {
      deleteAtPathAndPrune(cfg, ['HermodTracing', 'TraceOptionResourceFrequency'], 0)
    })
    return
  }
  rawInputs.value = { ...rawInputs.value, [errKey]: raw }
  const res = validateNumericBounds(trimmed, { isInteger: true, min: 0n, max: BigInt(Number.MAX_SAFE_INTEGER) })
  if (!res.valid || res.parsed === undefined) {
    setFieldError(errKey, res.error ?? 'Must be an integer >= 0')
    return
  }
  delete rawInputs.value[errKey]
  setFieldError(errKey, null)
  emit('mutate', cfg => {
    setAtPath(cfg, ['HermodTracing', 'TraceOptionResourceFrequency'], res.parsed)
  })
}

function setRootTraceField(key: 'severity' | 'detail', value: string) {
  if (externalHermodTracingPath.value !== null) return
  emit('mutate', cfg => {
    if (!isPlainObject(cfg.HermodTracing)) cfg.HermodTracing = {}
    const tracing = cfg.HermodTracing as Record<string, unknown>
    if (!isPlainObject(tracing.TraceOptions)) tracing.TraceOptions = {}
    const opts = tracing.TraceOptions as Record<string, unknown>
    if (!isPlainObject(opts[''])) opts[''] = {}
    const root = opts[''] as Record<string, unknown>
    if (!value) {
      delete root[key]
    } else {
      root[key] = value
    }
  })
}

function setRootTraceMaxFrequency(raw: string) {
  if (externalHermodTracingPath.value !== null) return
  const errKey = 'HermodTracing.root.maxFrequency'
  const trimmed = raw.trim()
  if (!trimmed) {
    delete rawInputs.value[errKey]
    setFieldError(errKey, null)
    emit('mutate', cfg => {
      const tracing = cfg.HermodTracing
      if (!isPlainObject(tracing) || !isPlainObject(tracing.TraceOptions)) return
      const root = tracing.TraceOptions['']
      if (isPlainObject(root)) delete root.maxFrequency
    })
    return
  }
  rawInputs.value = { ...rawInputs.value, [errKey]: raw }
  const res = validateNumericBounds(trimmed, { isInteger: false, min: 0 })
  if (!res.valid || res.parsed === undefined) {
    setFieldError(errKey, res.error ?? 'Must be a number >= 0')
    return
  }
  delete rawInputs.value[errKey]
  setFieldError(errKey, null)
  emit('mutate', cfg => {
    if (!isPlainObject(cfg.HermodTracing)) cfg.HermodTracing = {}
    const tracing = cfg.HermodTracing as Record<string, unknown>
    if (!isPlainObject(tracing.TraceOptions)) tracing.TraceOptions = {}
    const opts = tracing.TraceOptions as Record<string, unknown>
    if (!isPlainObject(opts[''])) opts[''] = {}
    ;(opts[''] as Record<string, unknown>).maxFrequency = res.parsed
  })
}

function addTraceOptionOverride() {
  const ns = newTraceNamespace.value.trim()
  if (!ns || FORBIDDEN_PATH_SEGMENTS.has(ns)) return
  emit('mutate', cfg => {
    if (!isPlainObject(cfg.HermodTracing)) cfg.HermodTracing = {}
    const tracing = cfg.HermodTracing as Record<string, unknown>
    if (!isPlainObject(tracing.TraceOptions)) tracing.TraceOptions = {}
    const opts = tracing.TraceOptions as Record<string, unknown>
    if (!isPlainObject(opts[ns])) opts[ns] = {}
    ;(opts[ns] as Record<string, unknown>).severity = newTraceSeverity.value
  })
  newTraceNamespace.value = ''
}

function updateTraceSeverity(namespace: string, severity: string) {
  emit('mutate', cfg => {
    if (!isPlainObject(cfg.HermodTracing)) cfg.HermodTracing = {}
    const tracing = cfg.HermodTracing as Record<string, unknown>
    if (!isPlainObject(tracing.TraceOptions)) tracing.TraceOptions = {}
    const opts = tracing.TraceOptions as Record<string, unknown>
    if (!isPlainObject(opts[namespace])) opts[namespace] = {}
    ;(opts[namespace] as Record<string, unknown>).severity = severity
  })
}

function removeTraceNamespace(namespace: string) {
  emit('mutate', cfg => {
    const tracing = cfg.HermodTracing
    if (!isPlainObject(tracing) || !isPlainObject(tracing.TraceOptions)) return
    delete (tracing.TraceOptions as Record<string, unknown>)[namespace]
  })
}
</script>

<style scoped>
.jm-schema-fallback-notice {
  padding: 0.55rem 0.8rem;
  border-radius: 0.5rem;
  background: rgba(56, 189, 248, 0.08);
  border: 1px solid rgba(56, 189, 248, 0.28);
  color: #bae6fd;
}

.jm-editor-toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 0.65rem;
  padding: 0.65rem 0.75rem;
  border-radius: 0.6rem;
  background: rgba(15, 23, 42, 0.85);
  border: 1px solid rgba(148, 163, 184, 0.22);
}

.jm-search-wrap {
  position: relative;
  flex: 1 1 280px;
  min-width: 220px;
}

.jm-search-icon {
  position: absolute;
  inset-inline-start: 0.65rem;
  inset-block-start: 50%;
  transform: translateY(-50%);
  color: #64748b;
  font-size: 0.8rem;
  pointer-events: none;
}

.jm-search-input {
  padding-inline-start: 2rem;
  padding-inline-end: 2rem;
  background: rgba(15, 23, 42, 0.9);
  border-color: rgba(148, 163, 184, 0.3);
  color: #f8fafc;
}

.jm-search-clear {
  position: absolute;
  inset-inline-end: 0.25rem;
  inset-block-start: 50%;
  transform: translateY(-50%);
  min-inline-size: 24px;
  min-block-size: 24px;
  border: none;
  background: transparent;
  color: #94a3b8;
  cursor: pointer;
}

.jm-search-clear:hover {
  color: #f8fafc;
}

.jm-filter-pills {
  display: flex;
  flex-wrap: wrap;
  gap: 0.35rem;
}

.jm-filter-btn {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
  padding: 0.3rem 0.65rem;
  border-radius: 999px;
  border: 1px solid rgba(148, 163, 184, 0.28);
  background: rgba(30, 41, 59, 0.65);
  color: #cbd5e1;
  font-size: 0.78rem;
  font-weight: 600;
  cursor: pointer;
  transition: all 0.15s ease;
}

.jm-filter-btn:hover {
  color: #f8fafc;
  border-color: rgba(56, 189, 248, 0.45);
}

.jm-filter-btn.active {
  color: #38bdf8;
  background: rgba(14, 165, 233, 0.16);
  border-color: rgba(56, 189, 248, 0.55);
}

.jm-filter-btn:focus-visible {
  outline: 2px solid #38bdf8;
  outline-offset: 2px;
}

.jm-filter-count {
  font-size: 0.7rem;
  padding: 0.02rem 0.35rem;
  border-radius: 999px;
  background: rgba(15, 23, 42, 0.75);
  color: #94a3b8;
}

.jm-filter-btn.active .jm-filter-count {
  color: #bae6fd;
}

.jm-section-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 0.5rem;
}

.jm-section-toggle {
  display: inline-flex;
  align-items: center;
  gap: 0.5rem;
  background: transparent;
  border: none;
  color: #f1f5f9;
  padding: 0.15rem 0;
  cursor: pointer;
}

.jm-section-toggle:focus-visible {
  outline: 2px solid #38bdf8;
  outline-offset: 2px;
  border-radius: 0.25rem;
}

.jm-section-title {
  font-size: 0.88rem;
  font-weight: 700;
}

.jm-composite-card {
  padding: 0.7rem 0.8rem;
  border-radius: 0.55rem;
  background: rgba(15, 23, 42, 0.62);
  border: 1px solid rgba(148, 163, 184, 0.2);
}

.jm-composite-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 0.5rem;
  margin-bottom: 0.45rem;
}

.jm-field-row {
  padding: 0.6rem 0.75rem;
  border-radius: 0.5rem;
  background: rgba(15, 23, 42, 0.58);
  border: 1px solid rgba(148, 163, 184, 0.16);
}

.jm-field-row-modified {
  border-color: rgba(245, 158, 11, 0.45);
}

.jm-field-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 0.4rem;
  margin-bottom: 0.35rem;
}

.jm-field-title-wrap {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 0.35rem;
}

.jm-field-label {
  font-size: 0.82rem;
  font-weight: 600;
  color: #e2e8f0;
  margin: 0;
}

.jm-field-key {
  font-size: 0.72rem;
  color: #94a3b8;
}

.jm-pill-xs {
  font-size: 0.66rem;
  padding: 0.1rem 0.42rem;
}

.jm-reset-btn {
  border: 1px solid rgba(148, 163, 184, 0.32);
  background: transparent;
  color: #cbd5e1;
  border-radius: 0.35rem;
  padding: 0.1rem 0.45rem;
  font-size: 0.7rem;
  font-weight: 600;
  min-block-size: 24px;
  cursor: pointer;
}

.jm-reset-btn:hover {
  color: #f8fafc;
  border-color: rgba(56, 189, 248, 0.5);
  background: rgba(56, 189, 248, 0.12);
}

.jm-inline-fieldset {
  border: 0;
  margin: 0;
  padding: 0;
}

.jm-collapse-toggle {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  background: transparent;
  border: none;
  color: #cbd5e1;
  font-size: 0.82rem;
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

.jm-network-managed-panel {
  border-color: rgba(245, 158, 11, 0.32);
  background: rgba(15, 23, 42, 0.55);
}
</style>
