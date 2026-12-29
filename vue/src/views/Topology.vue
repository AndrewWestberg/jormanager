<template>
  <div class="topology-page">
    <!-- Page Header -->
    <div class="jm-page-header">
      <h1 class="jm-page-title">
        Topology
      </h1>
      <div class="jm-action-group">
        <BButton
          variant="secondary"
          :disabled="loading"
          data-testid="topology-refresh-btn"
          @click="refreshTopology"
        >
          <font-awesome-icon
            :icon="['fas', 'rotate']"
            :class="{ 'fa-spin': loading }"
            aria-hidden="true"
          />
          Refresh
        </BButton>
        <BButton
          variant="secondary"
          :disabled="managedSnapshots.length < 2"
          data-testid="topology-link-nodes-btn"
          @click="openLinkNodesModal()"
        >
          <font-awesome-icon
            :icon="['fas', 'link']"
            aria-hidden="true"
          />
          Link nodes
        </BButton>
        <BButton
          variant="secondary"
          :disabled="managedSnapshots.length === 0"
          data-testid="topology-external-peer-btn"
          @click="openExternalPeerModal"
        >
          <font-awesome-icon
            :icon="['fas', 'plus']"
            aria-hidden="true"
          />
          Add external peer
        </BButton>
        <BButton
          :variant="pendingReloadNodes.length > 0 ? 'primary' : 'secondary'"
          :disabled="pendingReloadNodes.length === 0 || applying"
          data-testid="topology-apply-changes-btn"
          @click="requestApplyChanges"
        >
          <font-awesome-icon
            :icon="['fas', 'rotate']"
            :class="{ 'fa-spin': applying }"
            aria-hidden="true"
          />
          Reload topology<template v-if="pendingReloadNodes.length > 0">
            ({{ pendingReloadNodes.length }})
          </template>
        </BButton>
      </div>
    </div>

    <!-- Error / Status Banners -->
    <div
      v-if="loadError"
      class="alert alert-danger d-flex align-items-center justify-content-between gap-2 mb-3"
      role="alert"
    >
      <div>
        <font-awesome-icon
          :icon="['fas', 'exclamation-triangle']"
          class="me-2"
          aria-hidden="true"
        />
        {{ loadError }}
      </div>
      <BButton
        size="sm"
        variant="outline-light"
        @click="refreshTopology"
      >
        Retry
      </BButton>
    </div>

    <!-- Main Split Layout -->
    <div class="topology-split">
      <!-- Left: Interactive Vue Flow + ELK Graph Canvas -->
      <section
        class="topology-canvas-panel"
        aria-label="Node topology graph"
      >
        <div
          class="topology-canvas"
          data-testid="topology-graph-canvas"
        >
          <!-- Top Overlay Bar: Legend + View Controls -->
          <div class="topology-canvas-toolbar">
            <div class="topology-legend">
              <span class="topology-legend-item">
                <span class="legend-dot legend-dot--cyan" />
                Active
              </span>
              <span class="topology-legend-item">
                <span class="legend-dot legend-dot--amber" />
                Pending reload
              </span>
              <span class="topology-legend-item">
                <span class="legend-dot legend-dot--indigo" />
                External
              </span>
              <span class="topology-legend-item topology-legend-item--muted">
                ↔ Bi / → One-way
              </span>
            </div>

            <div
              v-if="managedSnapshots.length > 0"
              class="topology-filter-group"
            >
              <button
                type="button"
                class="topology-filter-pill"
                :class="{ 'topology-filter-pill--active': focusMode }"
                :aria-pressed="focusMode"
                data-testid="topology-filter-focus"
                @click="focusMode = !focusMode"
              >
                <font-awesome-icon
                  :icon="['fas', 'eye']"
                  aria-hidden="true"
                />
                {{ focusMode ? 'Focus selected' : 'All links' }}
              </button>
              <button
                v-if="graphModel.relayMeshEdgeCount > 0"
                type="button"
                class="topology-filter-pill"
                :class="{ 'topology-filter-pill--active': showRelayMesh }"
                :aria-pressed="showRelayMesh"
                data-testid="topology-filter-mesh"
                @click="showRelayMesh = !showRelayMesh"
              >
                <font-awesome-icon
                  :icon="['fas', 'network-wired']"
                  aria-hidden="true"
                />
                Relay mesh ({{ graphModel.relayMeshEdgeCount }})
              </button>
              <button
                v-if="graphModel.externalCardCount > 0"
                type="button"
                class="topology-filter-pill"
                :class="{ 'topology-filter-pill--active': showExternal }"
                :aria-pressed="showExternal"
                data-testid="topology-filter-external"
                @click="showExternal = !showExternal"
              >
                <font-awesome-icon
                  :icon="['fas', 'layer-group']"
                  aria-hidden="true"
                />
                External ({{ graphModel.externalCardCount }})
              </button>
              <button
                type="button"
                class="topology-filter-pill"
                title="Re-run ELK auto-layout and fit graph to viewport"
                data-testid="topology-auto-layout-btn"
                @click="resetAutoLayout"
              >
                <font-awesome-icon
                  :icon="['fas', 'compress-arrows-alt']"
                  aria-hidden="true"
                />
                Auto-layout
              </button>
            </div>
          </div>

          <!-- Canvas Link Mode Banner -->
          <div
            v-if="linkSourceNodeId !== null"
            class="topology-link-banner"
          >
            <span>
              Select a target node to link from
              <strong class="jm-mono">{{ snapshotById(linkSourceNodeId)?.nodeName }}</strong>
            </span>
            <BButton
              size="sm"
              variant="secondary"
              @click="linkSourceNodeId = null"
            >
              Cancel
            </BButton>
          </div>

          <!-- Single Layout-Matched Loading Skeleton -->
          <div
            v-if="loading && managedSnapshots.length === 0"
            class="topology-loading-skeleton"
            aria-busy="true"
            aria-label="Loading topology"
          >
            <div
              v-for="col in 3"
              :key="col"
              class="topology-skeleton-column"
            >
              <div
                class="jm-skeleton-block"
                style="height: 14px; width: 45%;"
              />
              <div
                v-for="card in 2"
                :key="card"
                class="jm-card p-3"
              >
                <div
                  class="jm-skeleton-block mb-2"
                  style="height: 14px; width: 40%;"
                />
                <div
                  class="jm-skeleton-block mb-2"
                  style="height: 20px; width: 70%;"
                />
                <div
                  class="jm-skeleton-block"
                  style="height: 14px; width: 55%;"
                />
              </div>
            </div>
          </div>

          <!-- Empty State -->
          <div
            v-else-if="managedSnapshots.length === 0"
            class="topology-empty-state"
          >
            <font-awesome-icon
              :icon="['fas', 'project-diagram']"
              class="mb-2 fs-3 text-secondary"
              aria-hidden="true"
            />
            <div class="fw-semibold">
              No managed Block Producers or Relays found
            </div>
            <div class="small text-secondary">
              Add a Block Producer or Relay on the Nodes screen to configure peer topology.
            </div>
          </div>

          <!-- Vue Flow Canvas -->
          <VueFlow
            v-else
            id="jormanager-topology"
            :nodes="flowNodes"
            :edges="flowEdges"
            :min-zoom="0.25"
            :max-zoom="1.65"
            :fit-view-on-init="true"
            :nodes-connectable="false"
            :elements-selectable="true"
            class="topology-vue-flow"
            @pane-ready="handlePaneReady"
            @node-mouse-enter="handleFlowNodeEnter"
            @node-mouse-leave="handleFlowNodeLeave"
            @node-drag-stop="handleFlowNodeDragStop"
            @pane-click="handlePaneClick"
          >
            <Background
              pattern-color="rgba(148, 163, 184, 0.2)"
              :gap="24"
              :size="1.2"
            />

            <Controls
              position="bottom-left"
              :show-interactive="false"
            />

            <template #node-managed="nodeProps">
              <TopologyNodeCard
                :id="nodeProps.id"
                :data="nodeProps.data"
              />
            </template>

            <template #node-external="nodeProps">
              <TopologyExternalNode
                :id="nodeProps.id"
                :data="nodeProps.data"
              />
            </template>

            <template #edge-topology="edgeProps">
              <TopologyEdge
                :id="edgeProps.id"
                :source-x="edgeProps.sourceX"
                :source-y="edgeProps.sourceY"
                :target-x="edgeProps.targetX"
                :target-y="edgeProps.targetY"
                :source-position="edgeProps.sourcePosition"
                :target-position="edgeProps.targetPosition"
                :marker-start="edgeProps.markerStart"
                :marker-end="edgeProps.markerEnd"
                :data="edgeProps.data"
              />
            </template>
          </VueFlow>
        </div>
      </section>

      <!-- Right: Sticky Synchronized Node Inspector -->
      <aside
        class="topology-inspector-panel"
        aria-label="Topology inspector"
        data-testid="topology-inspector"
      >
        <template v-if="selectedSnapshot && selectedDraft">
          <div class="topology-inspector-header">
            <div class="min-w-0">
              <div class="topology-inspector-title text-truncate">
                <span class="jm-mono">{{ selectedSnapshot.nodeName }}</span>
                <span class="topology-inspector-file jm-mono ms-2">topology.json</span>
              </div>
              <div class="topology-inspector-sub">
                <span class="jm-mono">{{ selectedSnapshot.hostname }}:{{ selectedSnapshot.port }}</span>
                <span class="ms-2">{{ formatNodeRole(selectedSnapshot.nodeType) }}</span>
              </div>
            </div>
            <span
              v-if="isStatusException(selectedSnapshot)"
              class="jm-pill flex-shrink-0"
              :class="statusBadgeClass(selectedSnapshot)"
            >
              {{ statusBadgeText(selectedSnapshot) }}
            </span>
          </div>

          <div class="topology-inspector-body">
            <!-- Telemetry Strip -->
            <div class="topology-telemetry-grid mb-3">
              <div class="topology-telemetry-cell">
                <span class="topology-telemetry-label">Source</span>
                <span class="topology-telemetry-value">
                  {{ formatSourceLabel(selectedSnapshot.source) }}
                </span>
              </div>
              <div class="topology-telemetry-cell">
                <span class="topology-telemetry-label">PeerSharing</span>
                <span class="topology-telemetry-value">
                  {{ formatPeerSharing(selectedSnapshot.configPeerSharing) }}
                </span>
              </div>
              <div class="topology-telemetry-cell">
                <span class="topology-telemetry-label">Peer Snapshot</span>
                <span class="topology-telemetry-value">
                  {{
                    selectedSnapshot.peerSnapshotPresent === true
                      ? 'Present'
                      : selectedSnapshot.peerSnapshotPresent === false
                        ? 'Missing'
                        : '—'
                  }}
                </span>
              </div>
            </div>

            <!-- Unreachable / Missing / Drift Warnings -->
            <div
              v-if="selectedSnapshot.source === 'unreachable'"
              class="alert alert-danger py-2 px-3 small mb-3"
              role="alert"
              data-testid="topology-unreachable-warning"
            >
              <strong>Host unreachable over SSH.</strong>
              Remote <span class="jm-mono">topology.json</span> could not be verified.
              <div
                v-if="selectedSnapshot.error"
                class="jm-mono mt-1 opacity-75"
              >
                {{ selectedSnapshot.error }}
              </div>
            </div>

            <div
              v-else-if="selectedSnapshot.source === 'missing_remote'"
              class="alert alert-warning py-2 px-3 small mb-3"
              role="alert"
            >
              <strong>Remote topology.json missing.</strong>
              No <span class="jm-mono">topology.json</span> was found on the remote host.
            </div>

            <div
              v-if="selectedSnapshot.dbHashMismatch"
              class="alert alert-warning py-2 px-3 small mb-3"
              role="alert"
            >
              <strong>Database drift detected:</strong>
              The live remote <span class="jm-mono">topology.json</span> differs from the last file stored in JorManager.
            </div>

            <!-- Deduplicated Relay Drift Warning with One-Click Managed Relay Mapping -->
            <div
              v-if="selectedSnapshot.relayDrift.length > 0"
              class="alert alert-warning py-2 px-3 small mb-3 topology-drift-alert"
              role="alert"
              data-testid="topology-relay-drift-warning"
            >
              <div class="topology-drift-header">
                <strong>
                  Registered relay drift ({{ selectedSnapshot.relayDrift.length }})
                </strong>
                <BButton
                  v-if="suggestedDrifts.length > 1"
                  size="sm"
                  variant="primary"
                  :disabled="mappingAlias"
                  data-testid="topology-map-all-drift-btn"
                  @click="mapAllSuggestedDrifts"
                >
                  {{ mappingAlias ? 'Mapping…' : `Map all suggested (${suggestedDrifts.length})` }}
                </BButton>
              </div>

              <div class="topology-drift-list">
                <div
                  v-for="(drift, idx) in selectedSnapshot.relayDrift"
                  :key="`${drift.addr.toLowerCase()}:${drift.port}`"
                  class="topology-drift-item"
                >
                  <div class="topology-drift-endpoint">
                    <div class="jm-mono fw-semibold text-break">
                      {{ drift.addr }}{{ drift.port > 0 ? `:${drift.port}` : ' (SRV)' }}
                    </div>
                    <div class="topology-drift-pools">
                      {{ formatDriftPools(drift) }}
                    </div>
                  </div>
                  <div class="topology-drift-actions">
                    <BButton
                      v-if="drift.suggestedNodeId && drift.suggestedNodeName"
                      size="sm"
                      variant="secondary"
                      :disabled="mappingAlias"
                      :data-testid="`topology-map-drift-btn-${idx}`"
                      @click="mapDriftToManagedNode(drift, drift.suggestedNodeId)"
                    >
                      Map to {{ drift.suggestedNodeName }}
                    </BButton>
                    <div
                      v-else-if="relaySnapshots.length > 0"
                      class="topology-drift-manual-map"
                    >
                      <BFormSelect
                        v-model="manualDriftTargets[`${drift.addr.toLowerCase()}:${drift.port}`]"
                        size="sm"
                        :options="manualRelayMapOptions"
                        class="topology-drift-select"
                        aria-label="Select managed relay to map"
                      />
                      <BButton
                        size="sm"
                        variant="secondary"
                        :disabled="mappingAlias || !manualDriftTargets[`${drift.addr.toLowerCase()}:${drift.port}`]"
                        @click="mapDriftToManagedNode(drift, manualDriftTargets[`${drift.addr.toLowerCase()}:${drift.port}`]!)"
                      >
                        Map
                      </BButton>
                    </div>
                  </div>
                </div>
              </div>

              <div class="topology-drift-footer">
                <span class="topology-drift-hint">
                  Use <strong>Map</strong> for co-located/LAN relays; add directly only for public-dial peers.
                </span>
                <BButton
                  size="sm"
                  variant="outline-warning"
                  class="flex-shrink-0"
                  data-testid="topology-add-missing-relays-btn"
                  @click="addDriftedRelaysToLocalRoots"
                >
                  Add to localRoots
                </BButton>
              </div>
            </div>

            <!-- Public Relay Alias Editor (shown on Relay nodes) -->
            <div
              v-if="selectedSnapshot.nodeType === 'relay'"
              class="topology-section mb-3"
              data-testid="topology-public-alias-section"
            >
              <label
                for="topologyPublicAliasAddr"
                class="topology-section-label"
              >
                Public Relay Alias
              </label>
              <div
                id="topologyPublicAliasHint"
                class="topology-field-hint"
              >
                Optional on-chain DNS/IP advertised for this relay so co-located loopback links satisfy drift checks.
              </div>
              <div class="topology-alias-row">
                <BFormInput
                  id="topologyPublicAliasAddr"
                  v-model="aliasForm.publicAddress"
                  size="sm"
                  placeholder="relay0.example.com"
                  class="jm-mono topology-ap-addr"
                  :state="aliasTouched && aliasValidationError ? false : null"
                  :aria-invalid="aliasTouched && Boolean(aliasValidationError)"
                  :aria-describedby="aliasTouched && aliasValidationError ? 'topologyPublicAliasHint topologyPublicAliasError' : 'topologyPublicAliasHint'"
                  data-testid="topology-public-alias-addr"
                  @blur="aliasTouched = true"
                />
                <BFormInput
                  v-model="aliasForm.publicPort"
                  type="number"
                  min="1"
                  max="65535"
                  size="sm"
                  :placeholder="String(selectedSnapshot.port)"
                  class="jm-mono topology-ap-port"
                  :state="aliasTouched && aliasPortInvalid ? false : null"
                  :aria-invalid="aliasTouched && aliasPortInvalid"
                  aria-label="Optional public port override"
                  data-testid="topology-public-alias-port"
                  @blur="aliasTouched = true"
                />
              </div>
              <div
                v-if="aliasTouched && aliasValidationError"
                id="topologyPublicAliasError"
                class="text-danger small mt-1"
              >
                {{ aliasValidationError }}
              </div>
              <div class="d-flex align-items-center gap-2 mt-2">
                <BButton
                  size="sm"
                  variant="secondary"
                  :disabled="mappingAlias || !aliasDirty || Boolean(aliasValidationError)"
                  data-testid="topology-save-alias-btn"
                  @click="saveSelectedPublicAlias"
                >
                  {{ mappingAlias ? 'Saving…' : 'Save alias' }}
                </BButton>
                <BButton
                  v-if="selectedSnapshot.publicAddress"
                  size="sm"
                  variant="outline-secondary"
                  :disabled="mappingAlias"
                  data-testid="topology-clear-alias-btn"
                  @click="clearSelectedPublicAlias"
                >
                  Clear
                </BButton>
              </div>
            </div>

            <!-- useLedgerAfterSlot -->
            <div class="topology-section mb-3">
              <label
                for="useLedgerAfterSlotInput"
                class="topology-section-label"
              >
                useLedgerAfterSlot
                <span
                  v-b-tooltip.hover.top="'Set to -1 on Block Producers; a non-negative slot enables ledger peers.'"
                  class="jm-help-tip"
                  tabindex="0"
                  role="img"
                  aria-label="Set to -1 on Block Producers; a non-negative slot enables ledger peers"
                >
                  <font-awesome-icon
                    :icon="['fas', 'circle-question']"
                    aria-hidden="true"
                  />
                </span>
              </label>
              <BFormInput
                id="useLedgerAfterSlotInput"
                :model-value="selectedDraft.useLedgerAfterSlot ?? ''"
                type="number"
                size="sm"
                class="jm-mono"
                placeholder="-1 (disabled)"
                data-testid="topology-use-ledger-input"
                @update:model-value="updateUseLedgerAfterSlot"
              />
            </div>

            <!-- localRoots -->
            <div class="topology-section mb-3">
              <div class="topology-section-header">
                <span class="topology-section-label mb-0">
                  localRoots ({{ selectedDraft.localRoots.length }})
                </span>
                <BButton
                  size="sm"
                  variant="outline-info"
                  class="py-0 px-2"
                  data-testid="add-local-root-group-btn"
                  @click="addLocalRootGroup"
                >
                  <font-awesome-icon
                    :icon="['fas', 'plus']"
                    class="me-1"
                    aria-hidden="true"
                  />
                  Add Group
                </BButton>
              </div>

              <div
                v-if="selectedDraft.localRoots.length === 0"
                class="topology-empty-box"
              >
                No local root groups configured.
              </div>

              <div
                v-for="(group, groupIdx) in selectedDraft.localRoots"
                :key="`local-${groupIdx}`"
                class="topology-group-card"
              >
                <div class="topology-group-header">
                  <span class="small fw-semibold text-info jm-mono">
                    Local Group #{{ groupIdx + 1 }}
                  </span>
                  <button
                    type="button"
                    class="btn btn-sm btn-link text-danger p-0"
                    title="Remove local root group"
                    @click="removeLocalRootGroup(groupIdx)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'trash-alt']"
                      aria-hidden="true"
                    />
                  </button>
                </div>

                <!-- Access Points -->
                <div
                  v-for="(ap, apIdx) in group.accessPoints"
                  :key="`local-${groupIdx}-ap-${apIdx}`"
                  class="topology-ap-row"
                >
                  <BFormInput
                    v-model="ap.address"
                    size="sm"
                    placeholder="IPv4, IPv6, or DNS"
                    class="jm-mono topology-ap-addr"
                    :state="isAddressValid(ap.address) ? null : false"
                    :aria-invalid="!isAddressValid(ap.address)"
                    @update:model-value="markDraftModified"
                  />
                  <BFormInput
                    v-model.number="ap.port"
                    type="number"
                    size="sm"
                    placeholder="3001"
                    class="jm-mono topology-ap-port"
                    :state="isPortValid(ap.port) ? null : false"
                    :aria-invalid="!isPortValid(ap.port)"
                    @update:model-value="markDraftModified"
                  />
                  <button
                    type="button"
                    class="btn btn-sm btn-outline-danger px-2"
                    title="Remove access point"
                    @click="removeLocalAccessPoint(groupIdx, apIdx)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'times']"
                      aria-hidden="true"
                    />
                  </button>
                </div>

                <div class="mb-2">
                  <button
                    type="button"
                    class="btn btn-sm btn-link text-info p-0 small text-decoration-none"
                    @click="addLocalAccessPoint(groupIdx)"
                  >
                    + Add Access Point
                  </button>
                </div>

                <!-- Valency & Flags -->
                <div class="topology-valency-grid">
                  <div>
                    <label class="topology-mini-label">valency</label>
                    <BFormInput
                      v-model.number="group.valency"
                      type="number"
                      min="0"
                      size="sm"
                      class="jm-mono"
                      @update:model-value="markDraftModified"
                    />
                  </div>
                  <div>
                    <label class="topology-mini-label">warmValency</label>
                    <BFormInput
                      :model-value="group.warmValency ?? ''"
                      type="number"
                      min="0"
                      size="sm"
                      placeholder="—"
                      class="jm-mono"
                      @update:model-value="(val) => updateOptionalInt(group, 'warmValency', val)"
                    />
                  </div>
                  <div>
                    <label class="topology-mini-label">hotValency</label>
                    <BFormInput
                      :model-value="group.hotValency ?? ''"
                      type="number"
                      min="0"
                      size="sm"
                      placeholder="—"
                      class="jm-mono"
                      @update:model-value="(val) => updateOptionalInt(group, 'hotValency', val)"
                    />
                  </div>
                </div>

                <div class="d-flex flex-wrap align-items-center gap-3 mt-2">
                  <label class="form-check form-check-inline mb-0 small">
                    <input
                      v-model="group.advertise"
                      type="checkbox"
                      class="form-check-input"
                      @change="markDraftModified"
                    >
                    <span class="form-check-label">advertise</span>
                  </label>
                  <label class="form-check form-check-inline mb-0 small">
                    <input
                      v-model="group.trustable"
                      type="checkbox"
                      class="form-check-input"
                      @change="markDraftModified"
                    >
                    <span class="form-check-label">trustable</span>
                  </label>
                </div>
              </div>
            </div>

            <!-- publicRoots -->
            <div class="topology-section mb-3">
              <div class="topology-section-header">
                <span class="topology-section-label mb-0">
                  publicRoots ({{ selectedDraft.publicRoots.length }})
                </span>
                <BButton
                  size="sm"
                  variant="outline-info"
                  class="py-0 px-2"
                  data-testid="add-public-root-group-btn"
                  @click="addPublicRootGroup"
                >
                  <font-awesome-icon
                    :icon="['fas', 'plus']"
                    class="me-1"
                    aria-hidden="true"
                  />
                  Add Group
                </BButton>
              </div>

              <div
                v-if="selectedDraft.publicRoots.length === 0"
                class="topology-empty-box"
              >
                No public root groups configured.
              </div>

              <div
                v-for="(group, groupIdx) in selectedDraft.publicRoots"
                :key="`public-${groupIdx}`"
                class="topology-group-card"
              >
                <div class="topology-group-header">
                  <span class="small fw-semibold text-indigo jm-mono">
                    Public Group #{{ groupIdx + 1 }}
                  </span>
                  <button
                    type="button"
                    class="btn btn-sm btn-link text-danger p-0"
                    title="Remove public root group"
                    @click="removePublicRootGroup(groupIdx)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'trash-alt']"
                      aria-hidden="true"
                    />
                  </button>
                </div>

                <div
                  v-for="(ap, apIdx) in group.accessPoints"
                  :key="`public-${groupIdx}-ap-${apIdx}`"
                  class="topology-ap-row"
                >
                  <BFormInput
                    v-model="ap.address"
                    size="sm"
                    placeholder="backbone.cardano.iog.io"
                    class="jm-mono topology-ap-addr"
                    :state="isAddressValid(ap.address) ? null : false"
                    :aria-invalid="!isAddressValid(ap.address)"
                    @update:model-value="markDraftModified"
                  />
                  <BFormInput
                    v-model.number="ap.port"
                    type="number"
                    size="sm"
                    placeholder="3001"
                    class="jm-mono topology-ap-port"
                    :state="isPortValid(ap.port) ? null : false"
                    :aria-invalid="!isPortValid(ap.port)"
                    @update:model-value="markDraftModified"
                  />
                  <button
                    type="button"
                    class="btn btn-sm btn-outline-danger px-2"
                    title="Remove access point"
                    @click="removePublicAccessPoint(groupIdx, apIdx)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'times']"
                      aria-hidden="true"
                    />
                  </button>
                </div>

                <div class="d-flex justify-content-between align-items-center mt-2">
                  <button
                    type="button"
                    class="btn btn-sm btn-link text-info p-0 small text-decoration-none"
                    @click="addPublicAccessPoint(groupIdx)"
                  >
                    + Add Access Point
                  </button>
                  <label class="form-check form-check-inline mb-0 small">
                    <input
                      v-model="group.advertise"
                      type="checkbox"
                      class="form-check-input"
                      @change="markDraftModified"
                    >
                    <span class="form-check-label">advertise</span>
                  </label>
                </div>
              </div>
            </div>

            <!-- Collapsible bootstrapPeers -->
            <div class="topology-section mb-3">
              <button
                type="button"
                class="topology-collapse-trigger"
                @click="showBootstrapPeers = !showBootstrapPeers"
              >
                <span class="topology-section-label mb-0">
                  bootstrapPeers
                  <span class="text-secondary fw-normal">
                    ({{ selectedDraft.bootstrapPeers === null ? 'null' : selectedDraft.bootstrapPeers.length }})
                  </span>
                </span>
                <font-awesome-icon
                  :icon="['fas', 'chevron-down']"
                  class="topology-chevron"
                  :class="{ 'topology-chevron--open': showBootstrapPeers }"
                  aria-hidden="true"
                />
              </button>

              <div
                v-if="showBootstrapPeers"
                class="mt-2"
              >
                <div class="d-flex justify-content-between align-items-center mb-2">
                  <label class="form-check mb-0 small">
                    <input
                      type="checkbox"
                      class="form-check-input"
                      :checked="selectedDraft.bootstrapPeers !== null"
                      @change="toggleBootstrapPeers"
                    >
                    <span class="form-check-label">Enable bootstrapPeers list</span>
                  </label>
                  <BButton
                    v-if="selectedDraft.bootstrapPeers !== null"
                    size="sm"
                    variant="outline-info"
                    class="py-0 px-2"
                    @click="addBootstrapPeer"
                  >
                    + Add Peer
                  </BButton>
                </div>

                <div
                  v-if="selectedDraft.bootstrapPeers !== null"
                  class="topology-group-card"
                >
                  <div
                    v-if="selectedDraft.bootstrapPeers.length === 0"
                    class="small text-secondary"
                  >
                    Empty bootstrapPeers array (genesis bootstrap disabled).
                  </div>
                  <div
                    v-for="(ap, idx) in selectedDraft.bootstrapPeers"
                    :key="`boot-${idx}`"
                    class="topology-ap-row"
                  >
                    <BFormInput
                      v-model="ap.address"
                      size="sm"
                      placeholder="backbone.cardano.iog.io"
                      class="jm-mono topology-ap-addr"
                      :state="isAddressValid(ap.address) ? null : false"
                      :aria-invalid="!isAddressValid(ap.address)"
                      @update:model-value="markDraftModified"
                    />
                    <BFormInput
                      v-model.number="ap.port"
                      type="number"
                      size="sm"
                      placeholder="3001"
                      class="jm-mono topology-ap-port"
                      :state="isPortValid(ap.port) ? null : false"
                      :aria-invalid="!isPortValid(ap.port)"
                      @update:model-value="markDraftModified"
                    />
                    <button
                      type="button"
                      class="btn btn-sm btn-outline-danger px-2"
                      title="Remove bootstrap peer"
                      @click="removeBootstrapPeer(idx)"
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

            <!-- Read-only peerSnapshotFile -->
            <div class="topology-section mb-3">
              <label class="topology-section-label">
                <font-awesome-icon
                  :icon="['fas', 'lock']"
                  class="me-1 text-secondary"
                  aria-hidden="true"
                />
                peerSnapshotFile (read-only)
              </label>
              <BFormInput
                :model-value="selectedSnapshot.peerSnapshotFile || selectedDraft.peerSnapshotFile || 'Not configured'"
                size="sm"
                class="jm-mono topology-readonly-input"
                readonly
                disabled
                data-testid="topology-peer-snapshot-input"
              />
            </div>

            <!-- Validation Errors -->
            <div
              v-if="validationErrors.length > 0"
              class="alert alert-danger py-2 px-3 small mb-0"
              role="alert"
              data-testid="topology-validation-errors"
            >
              <div class="fw-semibold mb-1">
                Validation issues:
              </div>
              <ul class="mb-0 ps-3">
                <li
                  v-for="err in validationErrors"
                  :key="err"
                >
                  {{ err }}
                </li>
              </ul>
            </div>
          </div>

          <!-- Sticky Inspector Footer -->
          <div class="topology-inspector-footer">
            <BButton
              variant="secondary"
              size="sm"
              data-testid="topology-view-json-btn"
              @click="showJsonModal = true"
            >
              <font-awesome-icon
                :icon="['fas', 'eye']"
                aria-hidden="true"
              />
              View JSON
            </BButton>
            <BButton
              :variant="pendingReloadNodes.length > 0 ? 'secondary' : 'primary'"
              size="sm"
              class="flex-grow-1"
              :disabled="saving || validationErrors.length > 0"
              data-testid="topology-save-btn"
              @click="requestSaveTopology"
            >
              {{ saving ? 'Saving…' : 'Save topology' }}
            </BButton>
          </div>
        </template>

        <div
          v-else-if="loading && managedSnapshots.length === 0"
          class="p-4"
          aria-busy="true"
        >
          <div
            class="jm-skeleton-block mb-3"
            style="height: 20px; width: 60%;"
          />
          <div
            class="jm-skeleton-block mb-3"
            style="height: 54px; width: 100%;"
          />
          <div
            class="jm-skeleton-block"
            style="height: 180px; width: 100%;"
          />
        </div>

        <div
          v-else
          class="topology-empty-state"
        >
          <div class="small text-secondary">
            Select a Block Producer or Relay to edit its <span class="jm-mono">topology.json</span>.
          </div>
        </div>
      </aside>
    </div>

    <!-- Link Managed Nodes Modal -->
    <BModal
      v-model="showLinkModal"
      title="Link Managed Nodes"
      no-footer
    >
      <BFormGroup
        label="Source Node"
        class="mb-3"
      >
        <BFormSelect
          v-model="linkForm.sourceNodeId"
          :options="managedNodeOptions"
          data-testid="link-source-select"
        />
      </BFormGroup>
      <BFormGroup
        label="Target Node"
        class="mb-3"
      >
        <BFormSelect
          v-model="linkForm.targetNodeId"
          :options="managedNodeOptions"
          data-testid="link-target-select"
        />
      </BFormGroup>
      <BFormGroup
        v-if="linkNodesShareHost"
        label="Same-host Address"
        class="mb-3"
      >
        <BFormSelect
          v-model="linkForm.sameHostMode"
          :options="[
            { value: 'loopback', text: '127.0.0.1 (recommended for co-located nodes)' },
            { value: 'hostname', text: 'Host hostname' }
          ]"
          data-testid="link-same-host-mode-select"
        />
      </BFormGroup>
      <BFormGroup
        label="Direction"
        class="mb-3"
      >
        <BFormSelect
          v-model="linkForm.direction"
          :options="[
            { value: 'bidirectional', text: 'Bidirectional (add localRoots entry on both nodes)' },
            { value: 'unidirectional', text: 'Unidirectional (Source -> Target only)' }
          ]"
          data-testid="link-direction-select"
        />
      </BFormGroup>
      <BFormGroup
        label="Valency"
        class="mb-3"
      >
        <BFormInput
          v-model.number="linkForm.valency"
          type="number"
          min="1"
          class="jm-mono"
        />
      </BFormGroup>
      <div
        v-if="linkFormError"
        class="text-danger small mb-3"
      >
        {{ linkFormError }}
      </div>
      <div class="d-flex justify-content-end gap-2">
        <BButton
          variant="secondary"
          @click="showLinkModal = false"
        >
          Cancel
        </BButton>
        <BButton
          variant="primary"
          data-testid="confirm-link-nodes-btn"
          @click="confirmLinkNodes"
        >
          Add peer link
        </BButton>
      </div>
    </BModal>

    <!-- Add External Peer Modal -->
    <BModal
      v-model="showExternalPeerModal"
      title="Add External Peer"
      no-footer
    >
      <BFormGroup
        label="Managed Node"
        class="mb-3"
      >
        <BFormSelect
          v-model="externalPeerForm.nodeId"
          :options="managedNodeOptions"
        />
      </BFormGroup>
      <BFormGroup
        label="Section"
        class="mb-3"
      >
        <BFormSelect
          v-model="externalPeerForm.section"
          :options="[
            { value: 'localRoots', text: 'localRoots' },
            { value: 'publicRoots', text: 'publicRoots' },
            { value: 'bootstrapPeers', text: 'bootstrapPeers' }
          ]"
          data-testid="external-peer-section-select"
        />
      </BFormGroup>
      <BFormGroup
        label="Address (IPv4, IPv6, or DNS)"
        class="mb-3"
      >
        <BFormInput
          v-model="externalPeerForm.address"
          placeholder="backbone.cardano.iog.io"
          class="jm-mono"
          data-testid="external-peer-address-input"
        />
      </BFormGroup>
      <BFormGroup
        label="Port"
        class="mb-3"
      >
        <BFormInput
          v-model.number="externalPeerForm.port"
          type="number"
          min="1"
          max="65535"
          class="jm-mono"
          data-testid="external-peer-port-input"
        />
      </BFormGroup>
      <div
        v-if="externalPeerError"
        class="text-danger small mb-3"
      >
        {{ externalPeerError }}
      </div>
      <div class="d-flex justify-content-end gap-2">
        <BButton
          variant="secondary"
          @click="showExternalPeerModal = false"
        >
          Cancel
        </BButton>
        <BButton
          variant="primary"
          data-testid="confirm-external-peer-btn"
          @click="confirmAddExternalPeer"
        >
          Add external peer
        </BButton>
      </div>
    </BModal>

    <!-- View JSON & Diff Modal -->
    <BModal
      v-model="showJsonModal"
      :title="`${selectedSnapshot?.nodeName ?? 'Node'} topology.json`"
      size="lg"
      no-footer
    >
      <div class="d-flex justify-content-between align-items-center mb-3">
        <div
          class="btn-group btn-group-sm"
          role="group"
        >
          <button
            type="button"
            class="btn"
            :class="jsonModalTab === 'preview' ? 'btn-info' : 'btn-outline-secondary'"
            @click="jsonModalTab = 'preview'"
          >
            Formatted JSON
          </button>
          <button
            type="button"
            class="btn"
            :class="jsonModalTab === 'diff' ? 'btn-info' : 'btn-outline-secondary'"
            @click="jsonModalTab = 'diff'"
          >
            Diff vs Remote
          </button>
        </div>
        <BButton
          size="sm"
          variant="outline-secondary"
          @click="copyJsonPreview"
        >
          <font-awesome-icon
            :icon="['fas', copiedJson ? 'check' : 'copy']"
            class="me-1"
            aria-hidden="true"
          />
          {{ copiedJson ? 'Copied' : 'Copy JSON' }}
        </BButton>
      </div>

      <pre
        v-if="jsonModalTab === 'preview'"
        class="topology-json-pre jm-mono"
        data-testid="topology-json-preview"
      >{{ serializedSelectedJson }}</pre>

      <div
        v-else
        class="topology-diff-box jm-mono"
        data-testid="topology-json-diff"
      >
        <div
          v-for="(line, idx) in selectedJsonDiff"
          :key="idx"
          class="topology-diff-line"
          :class="`topology-diff-line--${line.type}`"
        >
          <span class="topology-diff-prefix">
            {{ line.type === 'added' ? '+' : line.type === 'removed' ? '-' : ' ' }}
          </span>
          <span>{{ line.text }}</span>
        </div>
      </div>

      <div class="d-flex justify-content-end mt-3">
        <BButton
          variant="secondary"
          @click="showJsonModal = false"
        >
          Close
        </BButton>
      </div>
    </BModal>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, watch, onMounted, nextTick } from 'vue'
import { storeToRefs } from 'pinia'
import {
  BButton,
  BModal,
  BFormGroup,
  BFormInput,
  BFormSelect
} from 'bootstrap-vue-next'
import {
  VueFlow,
  MarkerType,
  Position,
  useVueFlow,
  type Edge,
  type Node as FlowNode,
  type NodeDragEvent,
  type NodeMouseEvent
} from '@vue-flow/core'
import { Background } from '@vue-flow/background'
import { Controls } from '@vue-flow/controls'
import '@vue-flow/core/dist/style.css'
import '@vue-flow/core/dist/theme-default.css'
import '@vue-flow/controls/dist/style.css'
import TopologyNodeCard, { type TopologyNodeCardViewData } from '@/components/topology/TopologyNodeCard.vue'
import TopologyExternalNode, { type TopologyExternalNodeViewData } from '@/components/topology/TopologyExternalNode.vue'
import TopologyEdge, { type TopologyEdgeViewData } from '@/components/topology/TopologyEdge.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'
import { useQueryState } from '@/composables/useQueryState'
import { generateUUID } from '@/utils/filters'
import {
  computeJsonDiff,
  isValidPeerAddress,
  normalizePeerAddress,
  parseTopologyDocument,
  serializeTopologyDocument,
  validateTopologyDocument
} from '@/utils/topology'
import {
  buildTopologyGraphModel,
  layoutTopologyWithElk,
  recommendedLinkAddress,
  resolveManagedTarget,
  type EdgeKind,
  type TopologyExternalNodeData,
  type TopologyLayoutResult,
  type TopologyManagedNodeData
} from '@/utils/topologyGraph'
import type {
  NodeTopologySnapshot,
  TopologyDocument,
  TopologyLocalRoot,
  TopologyRelayDrift
} from '@/types'

const store = useJorManagerStore()
const modalStore = useSpendingPasswordModalStore()
const { topologySnapshots, connected } = storeToRefs(store)
const { fitView } = useVueFlow('jormanager-topology')

const loading = ref(false)
const loadError = ref<string | null>(null)
const saving = ref(false)
const applying = ref(false)
const mappingAlias = ref(false)

const selectedNodeId = useQueryState<number | null>('nodeId', {
  defaultValue: null,
  parse: (raw) => {
    const num = Number(raw)
    return Number.isFinite(num) ? num : null
  }
})
const drafts = ref<Record<number, TopologyDocument>>({})
const dirtyDraftIds = ref<Set<number>>(new Set())
const showBootstrapPeers = ref(false)

// Canvas view & interaction state
const focusMode = ref(true)
const showRelayMesh = ref(true)
const showExternal = ref(true)
const hoveredFlowNodeId = ref<string | null>(null)
const linkSourceNodeId = ref<number | null>(null)
const manualDragOccurred = ref(false)
const manualNodePositions = ref<Record<string, { x: number; y: number }>>({})
const layoutResult = ref<TopologyLayoutResult>({ positions: {}, edgeRoutes: {} })
let layoutRunId = 0

// Public relay alias form state
const aliasForm = ref({
  publicAddress: '',
  publicPort: ''
})
const aliasTouched = ref(false)
const manualDriftTargets = ref<Record<string, number | null>>({})

// Modals
const showLinkModal = ref(false)
const linkForm = ref({
  sourceNodeId: null as number | null,
  targetNodeId: null as number | null,
  sameHostMode: 'loopback' as 'loopback' | 'hostname',
  direction: 'bidirectional' as 'bidirectional' | 'unidirectional',
  valency: 1
})
const linkFormError = ref<string | null>(null)

const showExternalPeerModal = ref(false)
const externalPeerForm = ref({
  nodeId: null as number | null,
  section: 'publicRoots' as 'localRoots' | 'publicRoots' | 'bootstrapPeers',
  address: '',
  port: 3001
})
const externalPeerError = ref<string | null>(null)

const showJsonModal = ref(false)
const jsonModalTab = ref<'preview' | 'diff'>('preview')
const copiedJson = ref(false)

const managedSnapshots = computed(() =>
  topologySnapshots.value.filter(
    (snap) => snap.nodeType === 'core' || snap.nodeType === 'relay'
  )
)

const relaySnapshots = computed(() =>
  managedSnapshots.value.filter((snap) => snap.nodeType === 'relay')
)

const pendingReloadNodes = computed(() =>
  managedSnapshots.value.filter((snap) => snap.dirty)
)

function formatNodeRole(type: string): string {
  return type === 'core' ? 'Block Producer' : 'Relay'
}

const managedNodeOptions = computed(() =>
  managedSnapshots.value.map((snap) => ({
    value: snap.nodeId,
    text: `${snap.nodeName} (${formatNodeRole(snap.nodeType)}, ${snap.hostname}:${snap.port})`
  }))
)

const manualRelayMapOptions = computed(() => [
  { value: null, text: 'Select relay…' },
  ...relaySnapshots.value.map((snap) => ({
    value: snap.nodeId,
    text: `${snap.nodeName} (${snap.hostname}:${snap.port})`
  }))
])

function snapshotById(nodeId: number): NodeTopologySnapshot | undefined {
  return managedSnapshots.value.find((snap) => snap.nodeId === nodeId)
}

const selectedSnapshot = computed(() =>
  selectedNodeId.value !== null ? snapshotById(selectedNodeId.value) ?? null : null
)

const selectedDraft = computed(() =>
  selectedNodeId.value !== null ? drafts.value[selectedNodeId.value] ?? null : null
)

const linkNodesShareHost = computed(() => {
  if (linkForm.value.sourceNodeId === null || linkForm.value.targetNodeId === null) return false
  const src = snapshotById(linkForm.value.sourceNodeId)
  const dst = snapshotById(linkForm.value.targetNodeId)
  return Boolean(src && dst && src.hostId === dst.hostId)
})

const suggestedDrifts = computed(() =>
  (selectedSnapshot.value?.relayDrift ?? []).filter(
    (d): d is TopologyRelayDrift & { suggestedNodeId: number; suggestedNodeName: string } =>
      Boolean(d.suggestedNodeId && d.suggestedNodeName)
  )
)

const validationErrors = computed(() =>
  selectedDraft.value ? validateTopologyDocument(selectedDraft.value) : []
)

const serializedSelectedJson = computed(() => {
  if (!selectedDraft.value || !selectedSnapshot.value) return '{}'
  return serializeTopologyDocument(
    selectedDraft.value,
    selectedSnapshot.value.peerSnapshotFile
  )
})

const selectedJsonDiff = computed(() => {
  const before = selectedSnapshot.value?.remoteTopologyJson ?? selectedSnapshot.value?.dbTopologyJson ?? ''
  return computeJsonDiff(before, serializedSelectedJson.value)
})

function hasUnsavedDraft(nodeId: number): boolean {
  return dirtyDraftIds.value.has(nodeId)
}

function isAddressValid(raw: string): boolean {
  return Boolean(raw.trim()) && isValidPeerAddress(raw)
}

function isPortValid(port: unknown): boolean {
  const num = Number(port)
  return Number.isInteger(num) && num >= 1 && num <= 65535
}

const aliasPortInvalid = computed(() => {
  const raw = String(aliasForm.value.publicPort ?? '').trim()
  if (!raw) return false
  return !isPortValid(Number(raw))
})

const aliasValidationError = computed(() => {
  const addr = aliasForm.value.publicAddress.trim()
  if (!addr) {
    if (String(aliasForm.value.publicPort ?? '').trim()) {
      return 'Enter a public DNS name or IP when specifying a public port.'
    }
    return null
  }
  if (!isValidPeerAddress(addr)) {
    return 'Enter a valid IPv4, IPv6, or DNS hostname.'
  }
  if (aliasPortInvalid.value) {
    return 'Public port must be between 1 and 65535.'
  }
  return null
})

const aliasDirty = computed(() => {
  const snap = selectedSnapshot.value
  if (!snap) return false
  const currentAddr = snap.publicAddress ?? ''
  const currentPort = snap.publicPort != null ? String(snap.publicPort) : ''
  return (
    aliasForm.value.publicAddress.trim() !== currentAddr ||
    String(aliasForm.value.publicPort ?? '').trim() !== currentPort
  )
})

watch(
  selectedSnapshot,
  (snap) => {
    aliasForm.value = {
      publicAddress: snap?.publicAddress ?? '',
      publicPort: snap?.publicPort != null ? String(snap.publicPort) : ''
    }
    aliasTouched.value = false
    manualDriftTargets.value = {}
  },
  { immediate: true }
)

// Graph model + ELK layout pipeline
const graphModel = computed(() =>
  buildTopologyGraphModel(
    managedSnapshots.value,
    drafts.value,
    dirtyDraftIds.value,
    {
      showRelayMesh: showRelayMesh.value,
      showExternal: showExternal.value
    }
  )
)

const layoutSignature = computed(() => {
  const nodeSig = graphModel.value.nodes
    .map((n) => `${n.id}:${n.width}x${n.height}`)
    .join('|')
  const edgeSig = graphModel.value.edges
    .map((e) => `${e.id}:${e.source}->${e.target}`)
    .join('|')
  return `${nodeSig}##${edgeSig}`
})

function scheduleFitView(duration = 180) {
  window.setTimeout(() => {
    window.requestAnimationFrame(() => {
      void fitView({ padding: 0.14, maxZoom: 1.0, duration })
    })
  }, 40)
}

function handlePaneReady() {
  scheduleFitView(0)
}

async function runElkLayout(shouldFitView = true) {
  const currentRun = ++layoutRunId
  const { nodes, edges } = graphModel.value
  if (nodes.length === 0) {
    layoutResult.value = { positions: {}, edgeRoutes: {} }
    return
  }

  const nextLayout = await layoutTopologyWithElk(nodes, edges)
  if (currentRun !== layoutRunId) return

  layoutResult.value = nextLayout
  manualDragOccurred.value = false
  manualNodePositions.value = {}

  if (shouldFitView) {
    await nextTick()
    scheduleFitView(180)
  }
}

watch(
  layoutSignature,
  () => {
    void runElkLayout(true)
  },
  { immediate: true }
)

function resetAutoLayout() {
  void runElkLayout(true)
}

const activeFocusFlowId = computed<string | null>(() => {
  if (hoveredFlowNodeId.value) return hoveredFlowNodeId.value
  if (selectedNodeId.value !== null) return `node-${selectedNodeId.value}`
  return null
})

const connectedFlowNodeIds = computed<Set<string>>(() => {
  const focusId = activeFocusFlowId.value
  const set = new Set<string>()
  if (!focusId) return set
  set.add(focusId)
  for (const edge of graphModel.value.edges) {
    if (edge.source === focusId) set.add(edge.target)
    if (edge.target === focusId) set.add(edge.source)
  }
  return set
})

const shouldApplyDimming = computed(() => {
  if (hoveredFlowNodeId.value !== null) return true
  return focusMode.value && activeFocusFlowId.value !== null
})

function edgeMarkerColor(kind: EdgeKind): string {
  if (kind === 'dirty') return '#f59e0b'
  if (kind === 'external') return '#818cf8'
  return '#38bdf8'
}

const flowNodes = computed<FlowNode<TopologyNodeCardViewData | TopologyExternalNodeViewData>[]>(() =>
  graphModel.value.nodes.map((node) => {
    const pos =
      manualNodePositions.value[node.id] ??
      layoutResult.value.positions[node.id] ?? { x: node.tier * 360, y: 24 }

    const dimmed = shouldApplyDimming.value && !connectedFlowNodeIds.value.has(node.id)

    if (node.type === 'managed') {
      const managedData = node.data as TopologyManagedNodeData
      return {
        id: node.id,
        type: 'managed',
        position: pos,
        sourcePosition: Position.Right,
        targetPosition: Position.Left,
        data: {
          ...managedData,
          selected: selectedNodeId.value === managedData.nodeId,
          dimmed,
          isLinkSource: linkSourceNodeId.value === managedData.nodeId,
          onSelect: handleNodeCardClick,
          onStartLink: startCanvasLink
        }
      }
    }

    const externalData = node.data as TopologyExternalNodeData
    const active =
      (selectedNodeId.value !== null && externalData.sourceNodeIds.includes(selectedNodeId.value)) ||
      hoveredFlowNodeId.value === node.id
    return {
      id: node.id,
      type: 'external',
      position: pos,
      sourcePosition: Position.Right,
      targetPosition: Position.Left,
      data: {
        ...externalData,
        active,
        dimmed
      }
    }
  })
)

const flowEdges = computed<Edge<TopologyEdgeViewData>[]>(() => {
  const focusId = activeFocusFlowId.value
  return graphModel.value.edges.map((edge) => {
    const isIncidentToFocus =
      focusId !== null && (edge.source === focusId || edge.target === focusId)
    const focused = isIncidentToFocus
    const dimmed = shouldApplyDimming.value && !isIncidentToFocus
    const color = edgeMarkerColor(edge.kind)
    const marker = {
      type: MarkerType.ArrowClosed,
      color,
      width: 14,
      height: 14
    }

    return {
      id: edge.id,
      source: edge.source,
      target: edge.target,
      sourceHandle: 'right-source',
      targetHandle: 'left-target',
      type: 'topology',
      zIndex: focused ? 6 : 1,
      markerStart: edge.bidirectional ? marker : undefined,
      markerEnd: marker,
      data: {
        relation: edge.relation,
        kind: edge.kind,
        bidirectional: edge.bidirectional,
        label: edge.label,
        detail: edge.detail,
        elkPoints: layoutResult.value.edgeRoutes[edge.id],
        useElkRoute: !manualDragOccurred.value,
        focused,
        dimmed
      }
    }
  })
})

function handleFlowNodeEnter(event: NodeMouseEvent) {
  hoveredFlowNodeId.value = event.node.id
}

function handleFlowNodeLeave() {
  hoveredFlowNodeId.value = null
}

function handleFlowNodeDragStop(event: NodeDragEvent) {
  manualDragOccurred.value = true
  manualNodePositions.value = {
    ...manualNodePositions.value,
    [event.node.id]: {
      x: Math.round(event.node.position.x),
      y: Math.round(event.node.position.y)
    }
  }
}

function handlePaneClick() {
  if (linkSourceNodeId.value !== null) {
    linkSourceNodeId.value = null
  }
}

function syncDraftsFromSnapshots(snapshots: NodeTopologySnapshot[]) {
  const nextDrafts: Record<number, TopologyDocument> = { ...drafts.value }
  for (const snap of snapshots) {
    if (!dirtyDraftIds.value.has(snap.nodeId) || !nextDrafts[snap.nodeId]) {
      const sourceJson = snap.remoteTopologyJson ?? snap.dbTopologyJson
      nextDrafts[snap.nodeId] = parseTopologyDocument(sourceJson, snap.peerSnapshotFile)
    }
  }
  drafts.value = nextDrafts

  if (
    selectedNodeId.value === null ||
    !snapshots.some((s) => s.nodeId === selectedNodeId.value)
  ) {
    selectedNodeId.value = snapshots[0]?.nodeId ?? null
  }
}

watch(
  managedSnapshots,
  (snapshots) => {
    syncDraftsFromSnapshots(snapshots)
  },
  { immediate: true }
)

async function refreshTopology() {
  loading.value = true
  loadError.value = null
  try {
    await store.fetchTopology(generateUUID())
    dirtyDraftIds.value = new Set()
    syncDraftsFromSnapshots(managedSnapshots.value)
  } catch (error) {
    loadError.value = error instanceof Error ? error.message : 'Failed to fetch live topology.'
  } finally {
    loading.value = false
  }
}

function isStatusException(snap: NodeTopologySnapshot): boolean {
  return (
    snap.source === 'unreachable' ||
    snap.dirty ||
    hasUnsavedDraft(snap.nodeId) ||
    snap.source === 'missing_remote' ||
    snap.dbHashMismatch ||
    snap.relayDrift.length > 0
  )
}

function statusBadgeText(snap: NodeTopologySnapshot): string {
  if (snap.source === 'unreachable') return 'Offline'
  if (snap.dirty) return 'Pending Reload'
  if (hasUnsavedDraft(snap.nodeId)) return 'Draft'
  if (snap.source === 'missing_remote') return 'Missing'
  if (snap.dbHashMismatch || snap.relayDrift.length > 0) return 'Drift'
  return 'Synced'
}

function statusBadgeClass(snap: NodeTopologySnapshot): string {
  if (snap.source === 'unreachable') return 'jm-pill-rose'
  if (
    snap.dirty ||
    hasUnsavedDraft(snap.nodeId) ||
    snap.source === 'missing_remote' ||
    snap.dbHashMismatch ||
    snap.relayDrift.length > 0
  ) {
    return 'jm-pill-amber'
  }
  return 'jm-pill-emerald'
}

function formatPeerSharing(value?: boolean | null): string {
  if (value === true) return 'ON'
  if (value === false) return 'OFF'
  return 'Unknown'
}

function formatSourceLabel(source: NodeTopologySnapshot['source']): string {
  if (source === 'remote') return 'Live SSH'
  if (source === 'missing_remote') return 'Missing Remote'
  return 'Unreachable'
}

function formatDriftPools(drift: TopologyRelayDrift): string {
  const pools = drift.poolNames && drift.poolNames.length > 0 ? drift.poolNames : [drift.poolName]
  if (pools.length === 1) return `Pool: ${pools[0]}`
  return `${pools.length} pools: ${pools.join(', ')}`
}

function handleNodeCardClick(snap: NodeTopologySnapshot) {
  if (linkSourceNodeId.value !== null) {
    if (linkSourceNodeId.value === snap.nodeId) {
      linkSourceNodeId.value = null
      return
    }
    openLinkNodesModal(linkSourceNodeId.value, snap.nodeId)
    linkSourceNodeId.value = null
    return
  }
  selectedNodeId.value = snap.nodeId
}

function startCanvasLink(nodeId: number) {
  selectedNodeId.value = nodeId
  linkSourceNodeId.value = nodeId
}

function markDraftModified() {
  if (selectedNodeId.value === null) return
  const next = new Set(dirtyDraftIds.value)
  next.add(selectedNodeId.value)
  dirtyDraftIds.value = next
}

async function mapDriftToManagedNode(drift: TopologyRelayDrift, targetNodeId: number) {
  const target = snapshotById(targetNodeId)
  if (!target) return
  mappingAlias.value = true
  try {
    await store.updateNodePublicAlias(generateUUID(), {
      nodeId: targetNodeId,
      publicAddress: normalizePeerAddress(drift.addr),
      publicPort: drift.port > 0 && drift.port !== target.port ? drift.port : null
    })
    await store.fetchTopology(generateUUID())
    syncDraftsFromSnapshots(managedSnapshots.value)
  } finally {
    mappingAlias.value = false
  }
}

async function mapAllSuggestedDrifts() {
  const items = suggestedDrifts.value
  if (items.length === 0) return
  mappingAlias.value = true
  try {
    for (const drift of items) {
      const target = snapshotById(drift.suggestedNodeId)
      if (!target) continue
      await store.updateNodePublicAlias(generateUUID(), {
        nodeId: drift.suggestedNodeId,
        publicAddress: normalizePeerAddress(drift.addr),
        publicPort: drift.port > 0 && drift.port !== target.port ? drift.port : null
      })
    }
    await store.fetchTopology(generateUUID())
    syncDraftsFromSnapshots(managedSnapshots.value)
  } finally {
    mappingAlias.value = false
  }
}

async function saveSelectedPublicAlias() {
  aliasTouched.value = true
  if (!selectedSnapshot.value || aliasValidationError.value) return
  const addr = aliasForm.value.publicAddress.trim()
  const portRaw = String(aliasForm.value.publicPort ?? '').trim()
  const parsedPort = portRaw ? Number(portRaw) : null

  mappingAlias.value = true
  try {
    await store.updateNodePublicAlias(generateUUID(), {
      nodeId: selectedSnapshot.value.nodeId,
      publicAddress: addr ? normalizePeerAddress(addr) : null,
      publicPort: addr ? parsedPort : null
    })
    await store.fetchTopology(generateUUID())
    syncDraftsFromSnapshots(managedSnapshots.value)
  } finally {
    mappingAlias.value = false
  }
}

async function clearSelectedPublicAlias() {
  if (!selectedSnapshot.value) return
  mappingAlias.value = true
  try {
    await store.updateNodePublicAlias(generateUUID(), {
      nodeId: selectedSnapshot.value.nodeId,
      publicAddress: null,
      publicPort: null
    })
    await store.fetchTopology(generateUUID())
    syncDraftsFromSnapshots(managedSnapshots.value)
  } finally {
    mappingAlias.value = false
  }
}

function updateUseLedgerAfterSlot(raw: string | number | null) {
  if (!selectedDraft.value) return
  const str = raw == null ? '' : String(raw).trim()
  selectedDraft.value.useLedgerAfterSlot = str === '' ? null : Number(str)
  markDraftModified()
}

function updateOptionalInt(
  group: TopologyLocalRoot,
  field: 'warmValency' | 'hotValency',
  raw: string | number | null
) {
  const str = raw == null ? '' : String(raw).trim()
  group[field] = str === '' ? null : Number(str)
  markDraftModified()
}

function addLocalRootGroup() {
  if (!selectedDraft.value) return
  selectedDraft.value.localRoots.push({
    accessPoints: [{ address: '', port: 3001 }],
    advertise: false,
    valency: 1,
    warmValency: null,
    hotValency: null,
    trustable: false
  })
  markDraftModified()
}

function removeLocalRootGroup(idx: number) {
  if (!selectedDraft.value) return
  selectedDraft.value.localRoots.splice(idx, 1)
  markDraftModified()
}

function addLocalAccessPoint(groupIdx: number) {
  if (!selectedDraft.value) return
  selectedDraft.value.localRoots[groupIdx].accessPoints.push({ address: '', port: 3001 })
  markDraftModified()
}

function removeLocalAccessPoint(groupIdx: number, apIdx: number) {
  if (!selectedDraft.value) return
  selectedDraft.value.localRoots[groupIdx].accessPoints.splice(apIdx, 1)
  markDraftModified()
}

function addPublicRootGroup() {
  if (!selectedDraft.value) return
  selectedDraft.value.publicRoots.push({
    accessPoints: [{ address: '', port: 3001 }],
    advertise: false,
    valency: null
  })
  markDraftModified()
}

function removePublicRootGroup(idx: number) {
  if (!selectedDraft.value) return
  selectedDraft.value.publicRoots.splice(idx, 1)
  markDraftModified()
}

function addPublicAccessPoint(groupIdx: number) {
  if (!selectedDraft.value) return
  selectedDraft.value.publicRoots[groupIdx].accessPoints.push({ address: '', port: 3001 })
  markDraftModified()
}

function removePublicAccessPoint(groupIdx: number, apIdx: number) {
  if (!selectedDraft.value) return
  selectedDraft.value.publicRoots[groupIdx].accessPoints.splice(apIdx, 1)
  markDraftModified()
}

function toggleBootstrapPeers(event: Event) {
  if (!selectedDraft.value) return
  const checked = (event.target as HTMLInputElement).checked
  selectedDraft.value.bootstrapPeers = checked ? [] : null
  markDraftModified()
}

function addBootstrapPeer() {
  if (!selectedDraft.value) return
  if (!selectedDraft.value.bootstrapPeers) {
    selectedDraft.value.bootstrapPeers = []
  }
  selectedDraft.value.bootstrapPeers.push({ address: '', port: 3001 })
  markDraftModified()
}

function removeBootstrapPeer(idx: number) {
  if (!selectedDraft.value?.bootstrapPeers) return
  selectedDraft.value.bootstrapPeers.splice(idx, 1)
  markDraftModified()
}

function addDriftedRelaysToLocalRoots() {
  if (!selectedSnapshot.value || !selectedDraft.value) return
  const points = selectedSnapshot.value.relayDrift
    .filter((d) => d.addr && d.port > 0)
    .map((d) => ({ address: normalizePeerAddress(d.addr), port: d.port }))
  if (points.length === 0) return

  if (selectedDraft.value.localRoots.length === 0) {
    selectedDraft.value.localRoots.push({
      accessPoints: points,
      advertise: false,
      valency: points.length,
      warmValency: null,
      hotValency: null,
      trustable: false
    })
  } else {
    const targetGroup = selectedDraft.value.localRoots[0]
    for (const pt of points) {
      const exists = targetGroup.accessPoints.some(
        (ap) =>
          normalizePeerAddress(ap.address).toLowerCase() === pt.address.toLowerCase() &&
          ap.port === pt.port
      )
      if (!exists) {
        targetGroup.accessPoints.push(pt)
      }
    }
    targetGroup.valency = Math.max(targetGroup.valency, targetGroup.accessPoints.length)
  }
  markDraftModified()
}

function openLinkNodesModal(sourceId?: number, targetId?: number) {
  linkFormError.value = null
  const firstId = sourceId ?? selectedNodeId.value ?? managedSnapshots.value[0]?.nodeId ?? null
  const secondId =
    targetId ??
    managedSnapshots.value.find((s) => s.nodeId !== firstId)?.nodeId ??
    null
  linkForm.value = {
    sourceNodeId: firstId,
    targetNodeId: secondId,
    sameHostMode: 'loopback',
    direction: 'bidirectional',
    valency: 1
  }
  showLinkModal.value = true
}

function appendManagedLocalRoot(
  fromSnap: NodeTopologySnapshot,
  targetSnap: NodeTopologySnapshot,
  valency: number,
  useLoopbackWhenSameHost: boolean
) {
  const doc = drafts.value[fromSnap.nodeId]
  if (!doc) return
  const addr = useLoopbackWhenSameHost
    ? recommendedLinkAddress(fromSnap, targetSnap)
    : normalizePeerAddress(targetSnap.hostname)
  const port = targetSnap.port

  const alreadyLinked = doc.localRoots.some((group) =>
    group.accessPoints.some((ap) => {
      if (
        normalizePeerAddress(ap.address).toLowerCase() === addr.toLowerCase() &&
        ap.port === port
      ) {
        return true
      }
      const resolved = resolveManagedTarget(fromSnap, ap.address, ap.port, managedSnapshots.value)
      return resolved?.target.nodeId === targetSnap.nodeId
    })
  )

  if (!alreadyLinked) {
    if (doc.localRoots.length === 0) {
      doc.localRoots.push({
        accessPoints: [{ address: addr, port }],
        advertise: false,
        valency: Math.max(1, valency),
        warmValency: null,
        hotValency: null,
        trustable: false
      })
    } else {
      doc.localRoots[0].accessPoints.push({ address: addr, port })
      doc.localRoots[0].valency = Math.max(
        doc.localRoots[0].valency,
        doc.localRoots[0].accessPoints.length
      )
    }
  }
  const next = new Set(dirtyDraftIds.value)
  next.add(fromSnap.nodeId)
  dirtyDraftIds.value = next
}

function confirmLinkNodes() {
  linkFormError.value = null
  const srcId = linkForm.value.sourceNodeId
  const dstId = linkForm.value.targetNodeId
  if (srcId === null || dstId === null || srcId === dstId) {
    linkFormError.value = 'Select two distinct managed nodes.'
    return
  }
  const srcSnap = snapshotById(srcId)
  const dstSnap = snapshotById(dstId)
  if (!srcSnap || !dstSnap) {
    linkFormError.value = 'Selected nodes are no longer available.'
    return
  }

  const useLoopback = linkForm.value.sameHostMode === 'loopback'
  appendManagedLocalRoot(srcSnap, dstSnap, linkForm.value.valency, useLoopback)
  if (linkForm.value.direction === 'bidirectional') {
    appendManagedLocalRoot(dstSnap, srcSnap, linkForm.value.valency, useLoopback)
  }
  selectedNodeId.value = srcId
  showLinkModal.value = false
}

function openExternalPeerModal() {
  externalPeerError.value = null
  externalPeerForm.value = {
    nodeId: selectedNodeId.value ?? managedSnapshots.value[0]?.nodeId ?? null,
    section: 'publicRoots',
    address: '',
    port: 3001
  }
  showExternalPeerModal.value = true
}

function confirmAddExternalPeer() {
  externalPeerError.value = null
  const nodeId = externalPeerForm.value.nodeId
  if (nodeId === null || !drafts.value[nodeId]) {
    externalPeerError.value = 'Select a managed node.'
    return
  }
  const addr = normalizePeerAddress(externalPeerForm.value.address)
  const port = Number(externalPeerForm.value.port)
  if (!isValidPeerAddress(addr)) {
    externalPeerError.value = 'Enter a valid IPv4, IPv6, or DNS address.'
    return
  }
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    externalPeerError.value = 'Port must be between 1 and 65535.'
    return
  }

  const doc = drafts.value[nodeId]
  if (externalPeerForm.value.section === 'localRoots') {
    doc.localRoots.push({
      accessPoints: [{ address: addr, port }],
      advertise: false,
      valency: 1,
      warmValency: null,
      hotValency: null,
      trustable: false
    })
  } else if (externalPeerForm.value.section === 'publicRoots') {
    if (doc.publicRoots.length === 0) {
      doc.publicRoots.push({
        accessPoints: [{ address: addr, port }],
        advertise: false,
        valency: null
      })
    } else {
      doc.publicRoots[0].accessPoints.push({ address: addr, port })
    }
  } else {
    if (!doc.bootstrapPeers) {
      doc.bootstrapPeers = []
    }
    doc.bootstrapPeers.push({ address: addr, port })
    showBootstrapPeers.value = true
  }

  selectedNodeId.value = nodeId
  const next = new Set(dirtyDraftIds.value)
  next.add(nodeId)
  dirtyDraftIds.value = next
  showExternalPeerModal.value = false
}

function requestSaveTopology() {
  if (!selectedSnapshot.value || !selectedDraft.value || validationErrors.value.length > 0) return
  const snap = selectedSnapshot.value
  const topologyJson = serializedSelectedJson.value

  modalStore.requestConfirmation({
    action: 'save-topology',
    actionLabel: 'Save topology',
    targetLabel: `${snap.nodeName} (${snap.hostname})`,
    summaryLabel: 'Write mode',
    summaryValue: 'Atomic SSH write (marks pending reload)',
    summaryTone: 'amber',
    onAuthorize: async (spendingPassword: string) => {
      saving.value = true
      try {
        await store.saveNodeTopology(generateUUID(), {
          nodeId: snap.nodeId,
          topologyJson,
          spendingPassword
        })
        const next = new Set(dirtyDraftIds.value)
        next.delete(snap.nodeId)
        dirtyDraftIds.value = next
      } finally {
        saving.value = false
      }
    }
  })
}

function requestApplyChanges() {
  const dirtyNodes = pendingReloadNodes.value
  if (dirtyNodes.length === 0) return

  modalStore.requestConfirmation({
    action: 'apply-topology-sighup',
    actionLabel: 'Reload topology',
    targetLabel: dirtyNodes.map((n) => n.nodeName).join(', '),
    summaryLabel: 'Reload scope',
    summaryValue: `Reload topology on ${dirtyNodes.length} node(s) without restarting`,
    summaryTone: 'amber',
    onAuthorize: async (spendingPassword: string) => {
      applying.value = true
      try {
        await store.applyTopologyChanges(generateUUID(), {
          nodeIds: dirtyNodes.map((n) => n.nodeId),
          spendingPassword
        })
      } finally {
        applying.value = false
      }
    }
  })
}

async function copyJsonPreview() {
  try {
    await navigator.clipboard.writeText(serializedSelectedJson.value)
    copiedJson.value = true
    window.setTimeout(() => {
      copiedJson.value = false
    }, 1500)
  } catch {
    // Ignore clipboard error in restricted contexts
  }
}

onMounted(() => {
  if (connected.value) {
    void refreshTopology()
  }
})

watch(connected, (isConnected, wasConnected) => {
  if (isConnected && !wasConnected) {
    void refreshTopology()
  }
})
</script>

<style scoped>
.topology-page {
  width: 100%;
}

.topology-split {
  display: grid;
  grid-template-columns: minmax(0, 2fr) minmax(350px, 1fr);
  gap: 1rem;
  align-items: start;
}

@media (max-width: 1100px) {
  .topology-split {
    grid-template-columns: 1fr;
  }
}

/* Canvas Panel */
.topology-canvas-panel {
  border-radius: var(--jm-radius-lg);
  border: 1px solid var(--jm-border-subtle);
  background: var(--jm-bg-canvas);
  overflow: hidden;
}

.topology-canvas {
  position: relative;
  height: clamp(580px, calc(100vh - 175px), 880px);
  width: 100%;
  background: var(--jm-bg-canvas);
}

.topology-vue-flow {
  width: 100%;
  height: 100%;
  background: var(--jm-bg-canvas);
}

.topology-canvas-toolbar {
  position: absolute;
  top: 0.85rem;
  left: 0.85rem;
  right: 0.85rem;
  z-index: 6;
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 0.5rem;
  pointer-events: none;
}

.topology-legend,
.topology-filter-group {
  pointer-events: auto;
}

.topology-legend {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.85rem;
  padding: 0.35rem 0.75rem;
  border-radius: var(--jm-radius-pill);
  background: rgba(15, 22, 36, 0.92);
  border: 1px solid var(--jm-border-subtle);
  font-size: 0.73rem;
  color: var(--jm-text-slate);
}

.topology-legend-item {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
}

.topology-legend-item--muted {
  color: var(--jm-text-secondary);
  font-size: 0.7rem;
}

.legend-dot {
  width: 8px;
  height: 8px;
  border-radius: 999px;
}

.legend-dot--cyan {
  background: var(--jm-cyan);
}

.legend-dot--amber {
  background: var(--jm-amber);
}

.legend-dot--indigo {
  background: var(--jm-indigo);
}

.topology-filter-group {
  display: inline-flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.35rem;
}

.topology-filter-pill {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
  padding: 0.3rem 0.65rem;
  border-radius: var(--jm-radius-pill);
  border: 1px solid var(--jm-border-subtle);
  background: rgba(15, 22, 36, 0.92);
  color: var(--jm-text-secondary);
  font-size: 0.72rem;
  font-weight: 600;
  cursor: pointer;
  transition: border-color 0.15s ease, color 0.15s ease, background-color 0.15s ease;
}

.topology-filter-pill:hover {
  border-color: var(--jm-border-strong);
  color: var(--jm-text-primary);
}

.topology-filter-pill--active {
  border-color: var(--jm-border-accent);
  background: var(--jm-cyan-soft);
  color: var(--jm-cyan-text);
}

.topology-link-banner {
  position: absolute;
  bottom: 1rem;
  right: 1rem;
  z-index: 7;
  display: inline-flex;
  align-items: center;
  gap: 0.75rem;
  padding: 0.4rem 0.8rem;
  border-radius: var(--jm-radius-sm);
  background: var(--jm-bg-elevated);
  border: 1px solid var(--jm-border-accent);
  color: var(--jm-text-primary);
  font-size: 0.8rem;
  box-shadow: var(--jm-shadow-card);
}

.topology-loading-skeleton {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 2.5rem;
  padding: 4rem 1.5rem 2rem;
}

.topology-skeleton-column {
  display: flex;
  flex-direction: column;
  gap: 1rem;
}

.topology-empty-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  height: 100%;
  min-height: 420px;
  padding: 2rem;
}

/* Vue Flow Dark Theme Controls Override */
:deep(.vue-flow__controls) {
  background: rgba(15, 22, 36, 0.92);
  border: 1px solid var(--jm-border-subtle);
  border-radius: var(--jm-radius-sm);
  box-shadow: var(--jm-shadow-card);
  overflow: hidden;
}

:deep(.vue-flow__controls-button) {
  background: transparent;
  border-bottom: 1px solid var(--jm-border-subtle);
  fill: var(--jm-text-slate);
  color: var(--jm-text-slate);
}

:deep(.vue-flow__controls-button:hover) {
  background: var(--jm-bg-hover);
  fill: var(--jm-cyan);
}

:deep(.vue-flow__controls-button:last-child) {
  border-bottom: none;
}

:deep(.vue-flow__node) {
  padding: 0;
  border: none;
  background: transparent;
  box-shadow: none;
}

/* Inspector Panel */
.topology-inspector-panel {
  position: sticky;
  top: 1rem;
  border-radius: var(--jm-radius-lg);
  border: 1px solid var(--jm-border-subtle);
  background: var(--jm-bg-surface);
  display: flex;
  flex-direction: column;
  max-height: calc(100vh - 2rem);
  overflow: hidden;
  box-shadow: var(--jm-shadow-card);
}

@media (max-width: 1100px) {
  .topology-inspector-panel {
    position: static;
    max-height: none;
  }
}

.topology-inspector-header {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 0.75rem;
  padding: 1rem 1.25rem;
  border-bottom: 1px solid var(--jm-border-subtle);
  background: var(--jm-bg-elevated);
}

.topology-inspector-title {
  font-size: 0.95rem;
  font-weight: 700;
  color: var(--jm-text-primary);
}

.topology-inspector-file {
  font-size: 0.78rem;
  font-weight: 500;
  color: var(--jm-text-muted);
}

.topology-inspector-sub {
  font-size: 0.76rem;
  color: var(--jm-text-secondary);
  margin-top: 0.2rem;
}

.topology-inspector-body {
  padding: 1rem 1.25rem;
  overflow-y: auto;
  flex: 1 1 auto;
}

.topology-inspector-footer {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  padding: 0.875rem 1.25rem;
  border-top: 1px solid var(--jm-border-subtle);
  background: var(--jm-bg-elevated);
}

.topology-telemetry-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 0.5rem;
}

.topology-telemetry-cell {
  border-radius: var(--jm-radius-sm);
  background: var(--jm-bg-input);
  padding: 0.5rem 0.625rem;
  display: flex;
  flex-direction: column;
}

.topology-telemetry-label {
  font-size: 0.68rem;
  text-transform: uppercase;
  letter-spacing: 0.06em;
  color: var(--jm-text-muted);
}

.topology-telemetry-value {
  font-size: 0.8rem;
  font-weight: 600;
  color: var(--jm-text-primary);
  margin-top: 0.15rem;
}

/* Drift Alert Layout */
.topology-drift-alert {
  display: flex;
  flex-direction: column;
  gap: 0.6rem;
}

.topology-drift-header {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 0.5rem;
}

.topology-drift-list {
  display: flex;
  flex-direction: column;
  gap: 0.45rem;
}

.topology-drift-item {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 0.45rem;
  padding: 0.45rem 0.55rem;
  border-radius: var(--jm-radius-sm);
  background: rgba(8, 12, 20, 0.35);
  border: 1px solid rgba(245, 158, 11, 0.25);
}

.topology-drift-endpoint {
  min-width: 0;
  flex: 1 1 150px;
}

.topology-drift-pools {
  font-size: 0.7rem;
  opacity: 0.85;
  margin-top: 0.1rem;
}

.topology-drift-actions {
  display: flex;
  align-items: center;
  gap: 0.35rem;
  flex-shrink: 0;
}

.topology-drift-manual-map {
  display: flex;
  align-items: center;
  gap: 0.3rem;
}

.topology-drift-select {
  max-width: 135px;
  font-size: 0.74rem;
}

.topology-drift-footer {
  display: flex;
  flex-wrap: wrap;
  justify-content: space-between;
  align-items: center;
  gap: 0.5rem;
  padding-top: 0.4rem;
  border-top: 1px solid rgba(245, 158, 11, 0.22);
}

.topology-drift-hint {
  font-size: 0.7rem;
  opacity: 0.88;
  flex: 1 1 160px;
}

.topology-field-hint {
  font-size: 0.72rem;
  color: var(--jm-text-secondary);
  margin-bottom: 0.4rem;
}

.topology-alias-row {
  display: flex;
  align-items: center;
  gap: 0.4rem;
}

.topology-section-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 0.5rem;
}

.topology-section-label {
  display: block;
  font-size: 0.76rem;
  font-weight: 600;
  color: var(--jm-text-slate);
  margin-bottom: 0.375rem;
}

.topology-empty-box {
  border: 1px dashed var(--jm-border-subtle);
  border-radius: var(--jm-radius-sm);
  padding: 0.625rem;
  font-size: 0.78rem;
  color: var(--jm-text-muted);
  text-align: center;
}

.topology-group-card {
  border-radius: var(--jm-radius-sm);
  background: var(--jm-bg-input);
  padding: 0.75rem;
  margin-bottom: 0.625rem;
}

.topology-group-header {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 0.5rem;
}

.topology-ap-row {
  display: flex;
  align-items: center;
  gap: 0.4rem;
  margin-bottom: 0.4rem;
}

.topology-ap-addr {
  flex: 1 1 auto;
  min-width: 0;
}

.topology-ap-port {
  width: 96px;
  flex: 0 0 96px;
}

.topology-valency-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 0.5rem;
}

.topology-mini-label {
  display: block;
  font-size: 0.7rem;
  color: var(--jm-text-secondary);
  margin-bottom: 0.2rem;
}

.topology-collapse-trigger {
  width: 100%;
  display: flex;
  justify-content: space-between;
  align-items: center;
  border: 1px solid var(--jm-border-subtle);
  border-radius: var(--jm-radius-sm);
  background: var(--jm-bg-input);
  padding: 0.5rem 0.75rem;
  cursor: pointer;
}

.topology-chevron {
  color: var(--jm-text-secondary);
  transition: transform 0.15s ease;
}

.topology-chevron--open {
  transform: rotate(180deg);
}

.topology-readonly-input {
  opacity: 0.75;
}

.text-indigo {
  color: var(--jm-indigo-text);
}

.topology-json-pre {
  background: var(--jm-bg-canvas);
  border: 1px solid var(--jm-border-subtle);
  border-radius: var(--jm-radius-sm);
  padding: 1rem;
  max-height: 440px;
  overflow: auto;
  font-size: 0.8rem;
  color: var(--jm-text-primary);
  margin-bottom: 0;
}

.topology-diff-box {
  background: var(--jm-bg-canvas);
  border: 1px solid var(--jm-border-subtle);
  border-radius: var(--jm-radius-sm);
  padding: 0.75rem 0;
  max-height: 440px;
  overflow: auto;
  font-size: 0.8rem;
}

.topology-diff-line {
  padding: 0.08rem 0.85rem;
  white-space: pre;
}

.topology-diff-line--added {
  background: var(--jm-emerald-soft);
  color: var(--jm-emerald-text);
}

.topology-diff-line--removed {
  background: var(--jm-rose-soft);
  color: var(--jm-rose-text);
}

.topology-diff-line--same {
  color: var(--jm-text-secondary);
}

.topology-diff-prefix {
  display: inline-block;
  width: 1.1rem;
  user-select: none;
}
</style>
