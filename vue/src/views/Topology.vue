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
      <!-- Left: Interactive Graph Canvas -->
      <section
        class="topology-canvas-panel"
        aria-label="Node topology graph"
      >
        <div
          ref="canvasRef"
          class="topology-canvas bg-graph-grid"
          data-testid="topology-graph-canvas"
        >
          <!-- Legend -->
          <div class="topology-legend">
            <span class="topology-legend-item">
              <span class="legend-dot legend-dot--cyan" />
              Active peer
            </span>
            <span class="topology-legend-item">
              <span class="legend-dot legend-dot--amber" />
              Pending reload
            </span>
            <span class="topology-legend-item">
              <span class="legend-dot legend-dot--indigo" />
              External root
            </span>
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
            class="topology-columns"
            aria-busy="true"
            aria-label="Loading topology"
          >
            <div
              v-for="col in 3"
              :key="col"
              class="topology-column"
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

          <!-- SVG Edges Layer -->
          <svg
            v-if="managedSnapshots.length > 0"
            class="topology-edges-svg"
            :width="canvasSize.width"
            :height="canvasSize.height"
            aria-hidden="true"
          >
            <defs>
              <marker
                id="arrow-cyan"
                viewBox="0 0 10 10"
                refX="8"
                refY="5"
                markerWidth="6"
                markerHeight="6"
                orient="auto-start-reverse"
              >
                <path
                  d="M 0 1 L 10 5 L 0 9 z"
                  fill="var(--jm-cyan)"
                />
              </marker>
              <marker
                id="arrow-amber"
                viewBox="0 0 10 10"
                refX="8"
                refY="5"
                markerWidth="6"
                markerHeight="6"
                orient="auto-start-reverse"
              >
                <path
                  d="M 0 1 L 10 5 L 0 9 z"
                  fill="var(--jm-amber)"
                />
              </marker>
              <marker
                id="arrow-indigo"
                viewBox="0 0 10 10"
                refX="8"
                refY="5"
                markerWidth="6"
                markerHeight="6"
                orient="auto-start-reverse"
              >
                <path
                  d="M 0 1 L 10 5 L 0 9 z"
                  fill="var(--jm-indigo)"
                />
              </marker>
            </defs>

            <g
              v-for="edge in renderedEdges"
              :key="edge.id"
            >
              <path
                :d="edge.path"
                fill="none"
                :stroke="edge.stroke"
                :stroke-width="edge.selected ? 2.5 : 1.75"
                :stroke-dasharray="edge.dashed ? '6 4' : undefined"
                :stroke-opacity="edge.selected ? 0.95 : 0.72"
                :marker-end="`url(#${edge.marker})`"
              />
              <g :transform="`translate(${edge.labelX}, ${edge.labelY})`">
                <rect
                  :x="-edge.labelWidth / 2"
                  y="-10"
                  :width="edge.labelWidth"
                  height="20"
                  rx="10"
                  fill="var(--jm-bg-input)"
                  :stroke="edge.stroke"
                  stroke-width="1"
                  stroke-opacity="0.7"
                />
                <text
                  text-anchor="middle"
                  dominant-baseline="central"
                  fill="var(--jm-text-primary)"
                  font-size="10"
                  class="jm-mono"
                >
                  {{ edge.label }}
                </text>
              </g>
            </g>
          </svg>

          <!-- Graph Columns -->
          <div
            v-if="managedSnapshots.length > 0"
            class="topology-columns"
          >
            <!-- Column 1: Block Producers -->
            <div class="topology-column">
              <div class="topology-column-label">
                Block Producers
              </div>
              <div
                v-for="snap in coreSnapshots"
                :key="snap.nodeId"
                :ref="(el) => registerCardEl(`node-${snap.nodeId}`, el)"
                class="topology-node-card topology-node-card--core"
                :class="nodeCardClasses(snap)"
                :data-testid="`topology-node-card-${snap.nodeId}`"
                role="button"
                tabindex="0"
                @click="handleNodeCardClick(snap)"
                @keydown.enter.prevent="handleNodeCardClick(snap)"
              >
                <div class="topology-card-top">
                  <span class="topology-role-tag topology-role-tag--core">
                    Block Producer
                  </span>
                  <span
                    v-if="isStatusException(snap)"
                    class="jm-pill"
                    :class="statusBadgeClass(snap)"
                  >
                    {{ statusBadgeText(snap) }}
                  </span>
                </div>
                <div class="topology-node-name">
                  <span
                    class="topology-color-dot"
                    :style="{ backgroundColor: snap.color || 'var(--jm-cyan)' }"
                    aria-hidden="true"
                  />
                  {{ snap.nodeName }}
                </div>
                <div class="topology-node-endpoint jm-mono">
                  {{ snap.hostname }}:{{ snap.port }}
                </div>
                <div class="topology-node-meta">
                  <span class="topology-meta-plain">
                    PeerSharing {{ formatPeerSharing(snap.configPeerSharing) }}
                  </span>
                  <span
                    v-if="snap.dbHashMismatch"
                    class="jm-pill jm-pill-amber"
                  >
                    DB Drift
                  </span>
                  <span
                    v-if="snap.relayDrift.length > 0"
                    class="jm-pill jm-pill-amber"
                  >
                    Relay Drift ({{ snap.relayDrift.length }})
                  </span>
                </div>
                <div
                  v-if="snap.childPools.length > 0"
                  class="topology-child-pools"
                >
                  <span
                    v-for="pool in snap.childPools"
                    :key="pool.id"
                    class="small jm-text-indigo"
                  >
                    Stake Pool: <span class="jm-mono">{{ pool.name }}</span>
                  </span>
                </div>
                <div class="topology-card-footer">
                  <button
                    type="button"
                    class="topology-quick-link-btn"
                    @click.stop="startCanvasLink(snap.nodeId)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'link']"
                      class="me-1"
                      aria-hidden="true"
                    />
                    Link peer
                  </button>
                  <span
                    v-if="hasUnsavedDraft(snap.nodeId)"
                    class="topology-unsaved-tag"
                  >
                    Unsaved edits
                  </span>
                </div>
              </div>
              <div
                v-if="coreSnapshots.length === 0"
                class="topology-column-empty"
              >
                No Block Producers
              </div>
            </div>

            <!-- Column 2: Relays -->
            <div class="topology-column">
              <div class="topology-column-label">
                Relays
              </div>
              <div
                v-for="snap in relaySnapshots"
                :key="snap.nodeId"
                :ref="(el) => registerCardEl(`node-${snap.nodeId}`, el)"
                class="topology-node-card topology-node-card--relay"
                :class="nodeCardClasses(snap)"
                :data-testid="`topology-node-card-${snap.nodeId}`"
                role="button"
                tabindex="0"
                @click="handleNodeCardClick(snap)"
                @keydown.enter.prevent="handleNodeCardClick(snap)"
              >
                <div class="topology-card-top">
                  <span class="topology-role-tag topology-role-tag--relay">
                    Relay
                  </span>
                  <span
                    v-if="isStatusException(snap)"
                    class="jm-pill"
                    :class="statusBadgeClass(snap)"
                  >
                    {{ statusBadgeText(snap) }}
                  </span>
                </div>
                <div class="topology-node-name">
                  <span
                    class="topology-color-dot"
                    :style="{ backgroundColor: snap.color || 'var(--jm-indigo)' }"
                    aria-hidden="true"
                  />
                  {{ snap.nodeName }}
                </div>
                <div class="topology-node-endpoint jm-mono">
                  {{ snap.hostname }}:{{ snap.port }}
                </div>
                <div class="topology-node-meta">
                  <span class="topology-meta-plain">
                    PeerSharing {{ formatPeerSharing(snap.configPeerSharing) }}
                  </span>
                  <span
                    v-if="snap.dbHashMismatch"
                    class="jm-pill jm-pill-amber"
                  >
                    DB Drift
                  </span>
                </div>
                <div class="topology-card-footer">
                  <button
                    type="button"
                    class="topology-quick-link-btn"
                    @click.stop="startCanvasLink(snap.nodeId)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'link']"
                      class="me-1"
                      aria-hidden="true"
                    />
                    Link peer
                  </button>
                  <span
                    v-if="hasUnsavedDraft(snap.nodeId)"
                    class="topology-unsaved-tag"
                  >
                    Unsaved edits
                  </span>
                </div>
              </div>
              <div
                v-if="relaySnapshots.length === 0"
                class="topology-column-empty"
              >
                No Relays
              </div>
            </div>

            <!-- Column 3: External Peer Groups -->
            <div class="topology-column">
              <div class="topology-column-label">
                External Peer Groups
              </div>
              <div
                v-for="group in externalPeerCards"
                :key="group.key"
                :ref="(el) => registerCardEl(group.key, el)"
                class="topology-external-card"
                :class="{ 'topology-external-card--active': group.sourceNodeIds.includes(selectedNodeId ?? -1) }"
              >
                <div class="topology-card-top">
                  <span class="topology-role-tag topology-role-tag--external">
                    {{ group.categoryLabel }}
                  </span>
                  <span
                    v-if="group.valency !== null"
                    class="topology-valency-chip jm-mono"
                  >
                    Valency {{ group.valency }}
                  </span>
                </div>
                <div class="topology-external-title jm-mono">
                  {{ group.primaryAddress }}
                </div>
                <div
                  v-if="group.endpoints.length > 1"
                  class="topology-external-endpoints jm-mono"
                >
                  <div
                    v-for="ep in group.endpoints.slice(1, 4)"
                    :key="ep"
                    class="text-truncate"
                  >
                    {{ ep }}
                  </div>
                  <div
                    v-if="group.endpoints.length > 4"
                    class="text-secondary"
                  >
                    +{{ group.endpoints.length - 4 }} more
                  </div>
                </div>
              </div>
              <div
                v-if="externalPeerCards.length === 0"
                class="topology-column-empty"
              >
                No external peers configured
              </div>
            </div>
          </div>
        </div>
      </section>

      <!-- Right: Synchronized Node Inspector -->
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

            <div
              v-if="selectedSnapshot.relayDrift.length > 0"
              class="alert alert-warning py-2 px-3 small mb-3"
              role="alert"
              data-testid="topology-relay-drift-warning"
            >
              <div class="d-flex justify-content-between align-items-start gap-2">
                <div>
                  <strong>Registered relay drift:</strong>
                  <span
                    v-for="(drift, idx) in selectedSnapshot.relayDrift"
                    :key="`${drift.addr}:${drift.port}`"
                    class="jm-mono"
                  >
                    {{ idx > 0 ? ', ' : ' ' }}{{ drift.addr }}{{ drift.port > 0 ? `:${drift.port}` : ' (SRV)' }}
                  </span>
                  missing from <span class="jm-mono">localRoots</span>.
                </div>
                <BButton
                  size="sm"
                  variant="secondary"
                  class="flex-shrink-0"
                  @click="addDriftedRelaysToLocalRoots"
                >
                  Add missing relays
                </BButton>
              </div>
            </div>

            <!-- useLedgerAfterSlot (literal cardano-node JSON key kept per user preference; hint in tooltip) -->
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
                    :state="ap.address ? isValidPeerAddress(ap.address) : false"
                    @update:model-value="markDraftModified"
                  />
                  <BFormInput
                    v-model.number="ap.port"
                    type="number"
                    size="sm"
                    placeholder="3001"
                    class="jm-mono topology-ap-port"
                    :state="Number.isInteger(ap.port) && ap.port >= 1 && ap.port <= 65535"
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
                    :state="ap.address ? isValidPeerAddress(ap.address) : false"
                    @update:model-value="markDraftModified"
                  />
                  <BFormInput
                    v-model.number="ap.port"
                    type="number"
                    size="sm"
                    placeholder="3001"
                    class="jm-mono topology-ap-port"
                    :state="Number.isInteger(ap.port) && ap.port >= 1 && ap.port <= 65535"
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
                      :state="ap.address ? isValidPeerAddress(ap.address) : false"
                      @update:model-value="markDraftModified"
                    />
                    <BFormInput
                      v-model.number="ap.port"
                      type="number"
                      size="sm"
                      placeholder="3001"
                      class="jm-mono topology-ap-port"
                      :state="Number.isInteger(ap.port) && ap.port >= 1 && ap.port <= 65535"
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
import { ref, computed, watch, onMounted, onUnmounted, nextTick } from 'vue'
import { storeToRefs } from 'pinia'
import {
  BButton,
  BModal,
  BFormGroup,
  BFormInput,
  BFormSelect
} from 'bootstrap-vue-next'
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
import type {
  NodeTopologySnapshot,
  TopologyDocument,
  TopologyLocalRoot
} from '@/types'

interface ExternalPeerCard {
  key: string
  categoryLabel: string
  primaryAddress: string
  endpoints: string[]
  valency: number | null
  sourceNodeIds: number[]
}

interface RenderedEdge {
  id: string
  path: string
  stroke: string
  marker: string
  dashed: boolean
  selected: boolean
  label: string
  labelX: number
  labelY: number
  labelWidth: number
}

const store = useJorManagerStore()
const modalStore = useSpendingPasswordModalStore()
const { topologySnapshots, connected } = storeToRefs(store)

const loading = ref(false)
const loadError = ref<string | null>(null)
const saving = ref(false)
const applying = ref(false)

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

// Canvas link mode
const linkSourceNodeId = ref<number | null>(null)

// Modals
const showLinkModal = ref(false)
const linkForm = ref({
  sourceNodeId: null as number | null,
  targetNodeId: null as number | null,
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

// Canvas geometry measurement for SVG edges
const canvasRef = ref<HTMLElement | null>(null)
const canvasSize = ref({ width: 800, height: 600 })
const cardElements = new Map<string, HTMLElement>()
const layoutTick = ref(0)
let resizeObserver: ResizeObserver | null = null

const managedSnapshots = computed(() =>
  topologySnapshots.value.filter(
    (snap) => snap.nodeType === 'core' || snap.nodeType === 'relay'
  )
)

const coreSnapshots = computed(() =>
  managedSnapshots.value.filter((snap) => snap.nodeType === 'core')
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

function snapshotById(nodeId: number): NodeTopologySnapshot | undefined {
  return managedSnapshots.value.find((snap) => snap.nodeId === nodeId)
}

const selectedSnapshot = computed(() =>
  selectedNodeId.value !== null ? snapshotById(selectedNodeId.value) ?? null : null
)

const selectedDraft = computed(() =>
  selectedNodeId.value !== null ? drafts.value[selectedNodeId.value] ?? null : null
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

function resolveManagedTarget(address: string, port: number): NodeTopologySnapshot | undefined {
  const normalized = normalizePeerAddress(address).toLowerCase()
  return managedSnapshots.value.find((snap) => {
    const hostMatch = snap.hostname.toLowerCase() === normalized || snap.listen.toLowerCase() === normalized
    return hostMatch && snap.port === port
  })
}

const externalPeerCards = computed<ExternalPeerCard[]>(() => {
  const groups = new Map<string, ExternalPeerCard>()

  for (const snap of managedSnapshots.value) {
    const doc = drafts.value[snap.nodeId]
    if (!doc) continue

    doc.localRoots.forEach((group, idx) => {
      const externalPoints = group.accessPoints.filter(
        (ap) => ap.address.trim() && !resolveManagedTarget(ap.address, ap.port)
      )
      if (externalPoints.length === 0) return
      const endpoints = externalPoints.map((ap) => `${normalizePeerAddress(ap.address)}:${ap.port}`)
      const key = `ext-local-${endpoints.slice().sort().join('|')}-${idx}`
      const existing = groups.get(key)
      if (existing) {
        if (!existing.sourceNodeIds.includes(snap.nodeId)) {
          existing.sourceNodeIds.push(snap.nodeId)
        }
      } else {
        groups.set(key, {
          key,
          categoryLabel: 'LOCAL EXTERNAL ROOT',
          primaryAddress: endpoints[0],
          endpoints,
          valency: group.valency,
          sourceNodeIds: [snap.nodeId]
        })
      }
    })

    doc.publicRoots.forEach((group) => {
      const externalPoints = group.accessPoints.filter(
        (ap) => ap.address.trim() && !resolveManagedTarget(ap.address, ap.port)
      )
      if (externalPoints.length === 0) return
      const endpoints = externalPoints.map((ap) => `${normalizePeerAddress(ap.address)}:${ap.port}`)
      const key = `ext-public-${endpoints.slice().sort().join('|')}`
      const existing = groups.get(key)
      if (existing) {
        if (!existing.sourceNodeIds.includes(snap.nodeId)) {
          existing.sourceNodeIds.push(snap.nodeId)
        }
      } else {
        groups.set(key, {
          key,
          categoryLabel: 'PUBLIC ROOTS',
          primaryAddress: endpoints[0],
          endpoints,
          valency: group.valency ?? null,
          sourceNodeIds: [snap.nodeId]
        })
      }
    })

    if (Array.isArray(doc.bootstrapPeers) && doc.bootstrapPeers.length > 0) {
      const endpoints = doc.bootstrapPeers
        .filter((ap) => ap.address.trim())
        .map((ap) => `${normalizePeerAddress(ap.address)}:${ap.port}`)
      if (endpoints.length > 0) {
        const key = `ext-bootstrap-${endpoints.slice().sort().join('|')}`
        const existing = groups.get(key)
        if (existing) {
          if (!existing.sourceNodeIds.includes(snap.nodeId)) {
            existing.sourceNodeIds.push(snap.nodeId)
          }
        } else {
          groups.set(key, {
            key,
            categoryLabel: 'BOOTSTRAP PEERS',
            primaryAddress: endpoints[0],
            endpoints,
            valency: null,
            sourceNodeIds: [snap.nodeId]
          })
        }
      }
    }
  }

  return Array.from(groups.values())
})

function registerCardEl(key: string, el: unknown) {
  if (el instanceof HTMLElement) {
    cardElements.set(key, el)
  } else {
    cardElements.delete(key)
  }
}

function bumpLayout() {
  if (canvasRef.value) {
    canvasSize.value = {
      width: canvasRef.value.clientWidth || 800,
      height: canvasRef.value.clientHeight || 600
    }
  }
  layoutTick.value += 1
}

const renderedEdges = computed<RenderedEdge[]>(() => {
  // Depend on layoutTick so ResizeObserver / DOM updates recompute paths
  void layoutTick.value
  const canvasEl = canvasRef.value
  if (!canvasEl) return []

  const canvasRect = canvasEl.getBoundingClientRect()
  const edges: RenderedEdge[] = []
  const seen = new Set<string>()

  const getAnchor = (key: string) => {
    const el = cardElements.get(key)
    if (!el) return null
    const rect = el.getBoundingClientRect()
    return {
      left: rect.left - canvasRect.left,
      right: rect.right - canvasRect.left,
      top: rect.top - canvasRect.top,
      bottom: rect.bottom - canvasRect.top,
      centerX: rect.left - canvasRect.left + rect.width / 2,
      centerY: rect.top - canvasRect.top + rect.height / 2
    }
  }

  const pushEdge = (
    id: string,
    fromKey: string,
    toKey: string,
    label: string,
    kind: 'active' | 'dirty' | 'external',
    selected: boolean,
    curveOffset = 0
  ) => {
    if (seen.has(id)) return
    seen.add(id)
    const from = getAnchor(fromKey)
    const to = getAnchor(toKey)
    if (!from || !to) return

    const leftToRight = from.centerX <= to.centerX
    const startX = leftToRight ? from.right : from.left
    const startY = from.centerY + curveOffset
    const endX = leftToRight ? to.left : to.right
    const endY = to.centerY + curveOffset
    const dx = Math.max(48, Math.abs(endX - startX) * 0.45)
    const c1x = leftToRight ? startX + dx : startX - dx
    const c2x = leftToRight ? endX - dx : endX + dx
    const path = `M ${startX} ${startY} C ${c1x} ${startY}, ${c2x} ${endY}, ${endX} ${endY}`

    const labelX = (startX + endX) / 2
    const labelY = (startY + endY) / 2 + curveOffset * 0.4
    const stroke =
      kind === 'dirty' ? 'var(--jm-amber)' : kind === 'external' ? 'var(--jm-indigo)' : 'var(--jm-cyan)'
    const marker =
      kind === 'dirty' ? 'arrow-amber' : kind === 'external' ? 'arrow-indigo' : 'arrow-cyan'

    edges.push({
      id,
      path,
      stroke,
      marker,
      dashed: kind === 'external',
      selected,
      label,
      labelX,
      labelY,
      labelWidth: Math.max(66, label.length * 6.6 + 18)
    })
  }

  for (const snap of managedSnapshots.value) {
    const doc = drafts.value[snap.nodeId]
    if (!doc) continue
    const isDirty = snap.dirty || hasUnsavedDraft(snap.nodeId)
    const isSelected = selectedNodeId.value === snap.nodeId

    doc.localRoots.forEach((group, idx) => {
      group.accessPoints.forEach((ap) => {
        if (!ap.address.trim()) return
        const target = resolveManagedTarget(ap.address, ap.port)
        if (target && target.nodeId !== snap.nodeId) {
          const edgeKind = isDirty || target.dirty ? 'dirty' : 'active'
          const curve = snap.nodeId < target.nodeId ? -18 : 18
          pushEdge(
            `managed-${snap.nodeId}-${target.nodeId}-${ap.port}`,
            `node-${snap.nodeId}`,
            `node-${target.nodeId}`,
            `:${ap.port} (V${group.valency})`,
            edgeKind,
            isSelected || selectedNodeId.value === target.nodeId,
            curve
          )
        } else {
          const externalPoints = group.accessPoints
            .filter((p) => p.address.trim() && !resolveManagedTarget(p.address, p.port))
            .map((p) => `${normalizePeerAddress(p.address)}:${p.port}`)
          if (externalPoints.length > 0) {
            const extKey = `ext-local-${externalPoints.slice().sort().join('|')}-${idx}`
            pushEdge(
              `ext-${snap.nodeId}-${extKey}`,
              `node-${snap.nodeId}`,
              extKey,
              `:${ap.port} (V${group.valency})`,
              'external',
              isSelected
            )
          }
        }
      })
    })

    doc.publicRoots.forEach((group) => {
      const externalPoints = group.accessPoints
        .filter((p) => p.address.trim() && !resolveManagedTarget(p.address, p.port))
        .map((p) => `${normalizePeerAddress(p.address)}:${p.port}`)
      if (externalPoints.length === 0) return
      const extKey = `ext-public-${externalPoints.slice().sort().join('|')}`
      const firstPort = group.accessPoints[0]?.port ?? 3001
      const label =
        group.valency != null
          ? `:${firstPort} (V${group.valency})`
          : `:${firstPort} (Public)`
      pushEdge(
        `pub-${snap.nodeId}-${extKey}`,
        `node-${snap.nodeId}`,
        extKey,
        label,
        'external',
        isSelected
      )
    })

    if (Array.isArray(doc.bootstrapPeers) && doc.bootstrapPeers.length > 0) {
      const endpoints = doc.bootstrapPeers
        .filter((p) => p.address.trim())
        .map((p) => `${normalizePeerAddress(p.address)}:${p.port}`)
      if (endpoints.length > 0) {
        const extKey = `ext-bootstrap-${endpoints.slice().sort().join('|')}`
        pushEdge(
          `boot-${snap.nodeId}-${extKey}`,
          `node-${snap.nodeId}`,
          extKey,
          `:${doc.bootstrapPeers[0].port} (Bootstrap)`,
          'external',
          isSelected
        )
      }
    }
  }

  return edges
})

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
  nextTick(() => bumpLayout())
}

watch(
  managedSnapshots,
  (snapshots) => {
    syncDraftsFromSnapshots(snapshots)
  },
  { immediate: true }
)

watch(
  () => [selectedNodeId.value, drafts.value],
  () => {
    nextTick(() => bumpLayout())
  },
  { deep: true }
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

function nodeCardClasses(snap: NodeTopologySnapshot) {
  return {
    'topology-node-card--selected': selectedNodeId.value === snap.nodeId,
    'topology-node-card--dirty': snap.dirty || hasUnsavedDraft(snap.nodeId),
    'topology-node-card--unreachable': snap.source === 'unreachable',
    'topology-node-card--link-source': linkSourceNodeId.value === snap.nodeId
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
  if (snap.dirty || hasUnsavedDraft(snap.nodeId) || snap.source === 'missing_remote' || snap.dbHashMismatch || snap.relayDrift.length > 0) {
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
    .map((d) => ({ address: d.addr, port: d.port }))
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
        (ap) => normalizePeerAddress(ap.address).toLowerCase() === pt.address.toLowerCase() && ap.port === pt.port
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
    direction: 'bidirectional',
    valency: 1
  }
  showLinkModal.value = true
}

function appendManagedLocalRoot(fromNodeId: number, targetSnap: NodeTopologySnapshot, valency: number) {
  const doc = drafts.value[fromNodeId]
  if (!doc) return
  const addr = normalizePeerAddress(targetSnap.hostname)
  const port = targetSnap.port

  const alreadyLinked = doc.localRoots.some((group) =>
    group.accessPoints.some(
      (ap) => normalizePeerAddress(ap.address).toLowerCase() === addr.toLowerCase() && ap.port === port
    )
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
      doc.localRoots[0].valency = Math.max(doc.localRoots[0].valency, doc.localRoots[0].accessPoints.length)
    }
  }
  const next = new Set(dirtyDraftIds.value)
  next.add(fromNodeId)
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

  appendManagedLocalRoot(srcId, dstSnap, linkForm.value.valency)
  if (linkForm.value.direction === 'bidirectional') {
    appendManagedLocalRoot(dstId, srcSnap, linkForm.value.valency)
  }
  selectedNodeId.value = srcId
  showLinkModal.value = false
  nextTick(() => bumpLayout())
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
  nextTick(() => bumpLayout())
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
  if (typeof ResizeObserver !== 'undefined' && canvasRef.value) {
    resizeObserver = new ResizeObserver(() => bumpLayout())
    resizeObserver.observe(canvasRef.value)
  }
})

watch(connected, (isConnected, wasConnected) => {
  if (isConnected && !wasConnected) {
    void refreshTopology()
  }
})

onUnmounted(() => {
  if (resizeObserver) {
    resizeObserver.disconnect()
    resizeObserver = null
  }
})
</script>

<style scoped>
.topology-page {
  width: 100%;
}

.topology-split {
  display: grid;
  grid-template-columns: minmax(0, 2fr) minmax(340px, 1fr);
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
  min-height: 600px;
  padding: 3.5rem 1.5rem 2rem;
  overflow-x: auto;
}

.bg-graph-grid {
  background-color: var(--jm-bg-canvas);
  background-image: radial-gradient(rgba(148, 163, 184, 0.16) 1px, transparent 1px);
  background-size: 24px 24px;
}

.topology-legend {
  position: absolute;
  top: 1rem;
  left: 1rem;
  z-index: 3;
  display: inline-flex;
  align-items: center;
  gap: 1rem;
  padding: 0.375rem 0.75rem;
  border-radius: var(--jm-radius-pill);
  background: rgba(15, 22, 36, 0.9);
  border: 1px solid var(--jm-border-subtle);
  font-size: 0.75rem;
  color: var(--jm-text-slate);
}

.topology-legend-item {
  display: inline-flex;
  align-items: center;
  gap: 0.375rem;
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

.topology-link-banner {
  position: absolute;
  top: 1rem;
  right: 1rem;
  z-index: 4;
  display: inline-flex;
  align-items: center;
  gap: 0.75rem;
  padding: 0.375rem 0.75rem;
  border-radius: var(--jm-radius-sm);
  background: var(--jm-cyan-soft);
  border: 1px solid var(--jm-border-accent);
  color: var(--jm-text-primary);
  font-size: 0.8rem;
}

.topology-edges-svg {
  position: absolute;
  inset: 0;
  pointer-events: none;
  z-index: 3;
}

.topology-columns {
  position: relative;
  z-index: 2;
  display: grid;
  grid-template-columns: repeat(3, minmax(190px, 1fr));
  gap: 4.5rem;
  align-items: start;
}

.topology-column {
  display: flex;
  flex-direction: column;
  gap: 1rem;
}

.topology-column-label {
  font-size: 0.72rem;
  font-weight: 600;
  text-transform: uppercase;
  letter-spacing: 0.08em;
  color: var(--jm-text-muted);
  margin-bottom: 0.25rem;
}

.topology-column-empty {
  border: 1px dashed var(--jm-border-subtle);
  border-radius: var(--jm-radius-md);
  padding: 1.25rem 1rem;
  text-align: center;
  font-size: 0.8rem;
  color: var(--jm-text-muted);
}

.topology-node-card {
  border-radius: var(--jm-radius-md);
  background: rgba(15, 22, 36, 0.94);
  border: 1px solid var(--jm-border-subtle);
  padding: 0.875rem 1rem;
  cursor: pointer;
  transition: border-color 0.15s ease, box-shadow 0.15s ease, transform 0.15s ease;
}

.topology-node-card:hover {
  border-color: var(--jm-border-accent);
  transform: translateY(-1px);
}

.topology-node-card--selected {
  border-color: var(--jm-cyan);
  box-shadow: 0 0 0 1px var(--jm-border-accent), var(--jm-shadow-card);
}

.topology-node-card--dirty {
  border-color: var(--jm-border-amber);
}

.topology-node-card--dirty.topology-node-card--selected {
  border-color: var(--jm-amber);
  box-shadow: 0 0 0 1px var(--jm-border-amber), var(--jm-shadow-card);
}

.topology-node-card--unreachable {
  border-color: var(--jm-border-rose);
}

.topology-node-card--link-source {
  box-shadow: 0 0 0 2px var(--jm-cyan);
}

.topology-card-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 0.5rem;
  margin-bottom: 0.4rem;
}

.topology-role-tag {
  font-size: 0.68rem;
  font-weight: 600;
  letter-spacing: 0.06em;
  text-transform: uppercase;
}

.topology-role-tag--core {
  color: var(--jm-emerald-text);
}

.topology-role-tag--relay {
  color: var(--jm-text-secondary);
}

.topology-role-tag--external {
  color: var(--jm-indigo-text);
}

.topology-node-name {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  font-size: 0.98rem;
  font-weight: 700;
  color: var(--jm-text-primary);
}

.topology-color-dot {
  width: 9px;
  height: 9px;
  border-radius: 999px;
  flex-shrink: 0;
}

.topology-node-endpoint {
  font-size: 0.78rem;
  color: var(--jm-text-secondary);
  margin-top: 0.15rem;
}

.topology-node-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.4rem;
  margin-top: 0.5rem;
}

.topology-meta-plain {
  font-size: 0.74rem;
  color: var(--jm-text-secondary);
}

.topology-child-pools {
  display: flex;
  flex-wrap: wrap;
  gap: 0.375rem;
  margin-top: 0.5rem;
}

.topology-card-footer {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-top: 0.625rem;
  padding-top: 0.5rem;
  border-top: 1px solid var(--jm-border-subtle);
}

.topology-quick-link-btn {
  border: none;
  background: transparent;
  color: var(--jm-cyan-text);
  font-size: 0.76rem;
  font-weight: 600;
  padding: 0;
  cursor: pointer;
}

.topology-quick-link-btn:hover {
  color: var(--jm-cyan);
}

.topology-unsaved-tag {
  font-size: 0.72rem;
  color: var(--jm-amber-text);
}

.topology-external-card {
  border-radius: var(--jm-radius-md);
  background: rgba(15, 22, 36, 0.72);
  border: 1px dashed var(--jm-border-indigo);
  padding: 0.85rem 0.95rem;
}

.topology-external-card--active {
  border-color: var(--jm-indigo);
  background: var(--jm-indigo-soft);
}

.topology-external-title {
  font-size: 0.82rem;
  font-weight: 600;
  color: var(--jm-text-primary);
  word-break: break-all;
}

.topology-external-endpoints {
  margin-top: 0.35rem;
  font-size: 0.72rem;
  color: var(--jm-text-secondary);
}

.topology-valency-chip {
  font-size: 0.7rem;
  color: var(--jm-indigo-text);
}

.topology-empty-state {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
  min-height: 420px;
  padding: 2rem;
}

/* Inspector Panel */
.topology-inspector-panel {
  border-radius: var(--jm-radius-lg);
  border: 1px solid var(--jm-border-subtle);
  background: var(--jm-bg-surface);
  display: flex;
  flex-direction: column;
  max-height: 760px;
  overflow: hidden;
  box-shadow: var(--jm-shadow-card);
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
}

.topology-ap-port {
  width: 88px;
  flex: 0 0 88px;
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
