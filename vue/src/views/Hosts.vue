<template>
  <div>
    <div class="jm-page-header">
      <div>
        <div class="d-flex align-items-center gap-2 flex-wrap">
          <h1 class="jm-page-title">
            Hosts
          </h1>
          <span class="jm-pill jm-pill-cyan jm-mono">
            CLUSTER INFRASTRUCTURE
          </span>
        </div>
        <p class="jm-page-subtitle">
          Continuous SSH health, preflight capability checks, and host lifecycle management
        </p>
      </div>
      <div class="jm-action-group">
        <BButton
          v-if="hosts.length > 0"
          variant="outline-secondary"
          data-testid="run-all-preflights-btn"
          :disabled="isRunningAllPreflights || !connected"
          @click="runAllPreflights"
        >
          <font-awesome-icon
            :icon="['fas', 'rotate']"
            :spin="isRunningAllPreflights"
            class="me-1"
            aria-hidden="true"
          />
          {{ isRunningAllPreflights ? 'Polling Hosts…' : 'Run All Preflights' }}
        </BButton>
        <BButton
          v-b-tooltip.hover.bottom="'Add a connection to a new remote or local server.'"
          variant="primary"
          data-testid="add-host-btn"
          @click="addHostClick"
        >
          <font-awesome-icon
            :icon="['fas', 'plus']"
            class="me-1"
            aria-hidden="true"
          />
          Host
        </BButton>
      </div>
    </div>

    <div
      v-if="mismatchedHosts.length > 0"
      class="jm-security-banner mb-3"
      role="alert"
      data-testid="host-key-mismatch-banner"
    >
      <div class="jm-security-banner-head">
        <span
          class="jm-security-banner-icon"
          aria-hidden="true"
        >
          <font-awesome-icon :icon="['fas', 'exclamation-triangle']" />
        </span>
        <div>
          <h2 class="jm-security-banner-title">
            SSH Host Key Mismatch Detected — Connections Blocked
          </h2>
          <p class="jm-security-banner-desc mb-0">
            Remote SSH execution and file transfers to the affected server(s) are blocked because the presented host key does not match the database-pinned fingerprint. Verify the server identity out-of-band (<code class="jm-mono">ssh-keygen -lf /etc/ssh/ssh_host_*_key.pub</code>) before accepting or resetting.
          </p>
        </div>
      </div>

      <div class="jm-mismatch-list mt-3">
        <div
          v-for="host in mismatchedHosts"
          :key="host.id ?? host.hostname"
          class="jm-mismatch-item"
          data-testid="mismatch-host-card"
        >
          <div class="jm-mismatch-host-meta">
            <div class="d-flex align-items-center gap-2 flex-wrap">
              <span class="jm-mono fw-semibold">{{ host.hostname }}:{{ host.sshPort }}</span>
              <span class="jm-pill jm-pill-rose">
                <font-awesome-icon
                  :icon="['fas', 'shield-halved']"
                  aria-hidden="true"
                />
                Blocked
              </span>
            </div>
            <div class="jm-action-group">
              <BButton
                size="sm"
                variant="outline-success"
                data-testid="accept-mismatch-btn"
                :disabled="submittingHostId === host.id"
                @click="promptAcceptFingerprint(host)"
              >
                <font-awesome-icon
                  :icon="['fas', 'check']"
                  class="me-1"
                  aria-hidden="true"
                />
                Accept New Key
              </BButton>
              <BButton
                size="sm"
                variant="outline-secondary"
                data-testid="reset-mismatch-btn"
                :disabled="submittingHostId === host.id"
                @click="promptResetFingerprint(host)"
              >
                <font-awesome-icon
                  :icon="['fas', 'rotate']"
                  class="me-1"
                  aria-hidden="true"
                />
                Reset Fingerprint
              </BButton>
            </div>
          </div>

          <div class="jm-fingerprint-compare mt-2">
            <div class="jm-fp-box">
              <span class="jm-fp-label">Stored (Trusted) Fingerprint</span>
              <code class="jm-mono jm-fp-value">{{ host.sshFingerprint || '—' }}</code>
            </div>
            <div class="jm-fp-box mismatch">
              <span class="jm-fp-label">Received (Untrusted) Fingerprint</span>
              <code class="jm-mono jm-fp-value">{{ host.sshMismatchFingerprint }}</code>
            </div>
          </div>
        </div>
      </div>
    </div>

    <div
      v-if="hosts.length > 0"
      class="jm-hosts-master-detail"
    >
      <!-- Left Column: Host Inventory -->
      <section
        class="jm-card jm-hosts-inventory-card"
        aria-label="Configured Hosts"
      >
        <div class="jm-inventory-toolbar">
          <div
            class="jm-chip-group"
            role="tablist"
            aria-label="Filter hosts by health"
          >
            <button
              type="button"
              class="jm-chip-btn"
              :class="{ active: activeFilter === 'all' }"
              data-testid="filter-tab-all"
              @click="activeFilter = 'all'"
            >
              All
              <span class="jm-chip-count jm-mono">{{ hosts.length }}</span>
            </button>
            <button
              type="button"
              class="jm-chip-btn"
              :class="{ active: activeFilter === 'healthy' }"
              data-testid="filter-tab-healthy"
              @click="activeFilter = 'healthy'"
            >
              Healthy
              <span class="jm-chip-count jm-mono emerald">{{ healthyHostsCount }}</span>
            </button>
            <button
              type="button"
              class="jm-chip-btn"
              :class="{ active: activeFilter === 'attention' }"
              data-testid="filter-tab-attention"
              @click="activeFilter = 'attention'"
            >
              Attention
              <span
                class="jm-chip-count jm-mono"
                :class="attentionHostsCount > 0 ? 'rose' : ''"
              >{{ attentionHostsCount }}</span>
            </button>
          </div>

          <div class="jm-search-box">
            <font-awesome-icon
              :icon="['fas', 'search']"
              class="jm-search-icon"
              aria-hidden="true"
            />
            <input
              v-model="searchQuery"
              type="search"
              class="form-control form-control-sm jm-search-input"
              placeholder="Filter hosts..."
              aria-label="Filter hosts by hostname or user"
              data-testid="host-filter-input"
            >
          </div>
        </div>

        <div
          class="jm-inventory-table-wrap"
          tabindex="0"
          role="region"
          aria-label="Host Inventory Table"
        >
          <table class="table table-hover align-middle mb-0 jm-hosts-table">
            <thead>
              <tr>
                <th scope="col">
                  Hostname
                </th>
                <th scope="col">
                  SSH Trust
                </th>
                <th scope="col">
                  Nodes
                </th>
                <th scope="col">
                  Health
                </th>
                <th
                  scope="col"
                  class="text-end"
                >
                  Poll
                </th>
                <th
                  scope="col"
                  class="text-end"
                />
              </tr>
            </thead>
            <tbody v-if="sortedFilteredHosts.length > 0">
              <tr
                v-for="host in sortedFilteredHosts"
                :key="host.id ?? host.hostname"
                :data-testid="`host-row-${host.id ?? host.hostname}`"
                class="jm-host-row"
                :class="{
                  'jm-host-row-selected': isHostSelected(host),
                  'jm-host-row-blocked': Boolean(host.sshMismatchFingerprint)
                }"
                tabindex="0"
                @click="selectHost(host)"
                @keydown.enter.prevent="selectHost(host)"
              >
                <td>
                  <div class="d-flex align-items-center gap-2">
                    <span
                      class="jm-host-icon"
                      :class="hostIconClass(host)"
                      aria-hidden="true"
                    >
                      <font-awesome-icon :icon="['fas', host.type === 'local' ? 'laptop' : 'server']" />
                    </span>
                    <div class="min-w-0">
                      <div class="jm-mono fw-semibold text-truncate jm-host-name">
                        {{ host.hostname }}
                      </div>
                      <div class="jm-host-subtext jm-mono">
                        <template v-if="host.type === 'local'">
                          Local IPC · {{ host.sshUser || '—' }}
                        </template>
                        <template v-else>
                          Remote SSH · {{ host.sshUser }}@:{{ host.sshPort }}
                        </template>
                      </div>
                    </div>
                  </div>
                </td>

                <td>
                  <span
                    v-if="host.type !== 'remote'"
                    class="text-secondary jm-mono"
                  >—</span>
                  <span
                    v-else-if="host.sshMismatchFingerprint"
                    class="jm-pill jm-pill-rose"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'exclamation-triangle']"
                      aria-hidden="true"
                    />
                    Key Mismatch
                  </span>
                  <span
                    v-else-if="host.sshFingerprint"
                    class="jm-pill jm-pill-emerald"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'shield-halved']"
                      aria-hidden="true"
                    />
                    Pinned
                  </span>
                  <span
                    v-else
                    class="jm-pill jm-pill-amber"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'clock']"
                      aria-hidden="true"
                    />
                    Pending TOFU
                  </span>
                </td>

                <td>
                  <span class="jm-addr-chip jm-mono">
                    {{ countNodesForHost(host) }} {{ countNodesForHost(host) === 1 ? 'node' : 'nodes' }}
                  </span>
                </td>

                <td>
                  <span
                    class="jm-pill"
                    :class="healthBadgeClass(host)"
                  >
                    <span
                      class="jm-status-dot"
                      aria-hidden="true"
                    />
                    {{ healthBadgeLabel(host) }}
                  </span>
                </td>

                <td class="text-end jm-mono small text-secondary text-nowrap">
                  {{ formatPollAge(host.lastCheckedAt) }}
                </td>

                <td class="text-end">
                  <button
                    v-b-tooltip.hover.left="{ title: 'Host Details & Edit', variant: 'warning' }"
                    type="button"
                    class="jm-icon-btn amber"
                    aria-label="View or Edit this Host"
                    @click.stop="editHostClick(host)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'edit']"
                      aria-hidden="true"
                    />
                  </button>
                </td>
              </tr>
            </tbody>
            <tbody v-else>
              <tr>
                <td
                  colspan="6"
                  class="text-center text-secondary py-4 small"
                >
                  No hosts match the current filter.
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <div class="jm-inventory-footer">
          <div class="d-flex align-items-center gap-2 flex-wrap">
            <span>{{ hosts.length }} configured</span>
            <template v-if="remoteCount > 0">
              <span>·</span>
              <span>{{ pinnedRemoteCount }} pinned (TOFU)</span>
            </template>
            <template v-if="mismatchedHosts.length > 0">
              <span>·</span>
              <span class="jm-text-rose">{{ mismatchedHosts.length }} mismatch</span>
            </template>
            <template v-if="localCount > 0">
              <span>·</span>
              <span>{{ localCount }} local</span>
            </template>
          </div>
          <span class="jm-mono">Auto-keepalive: 60s</span>
        </div>
      </section>

      <!-- Right Column: Host Diagnostics Inspector -->
      <aside
        v-if="selectedHost"
        class="jm-card jm-diagnostics-card"
        data-testid="host-diagnostics-panel"
        aria-label="Host Diagnostics"
      >
        <div class="jm-diagnostics-header">
          <div class="d-flex align-items-center justify-content-between gap-2 flex-wrap mb-2">
            <div class="d-flex align-items-center gap-2">
              <h2 class="jm-diagnostics-title mb-0">
                Host Diagnostics
              </h2>
              <span
                class="jm-live-dot"
                :class="healthTone(selectedHost)"
                aria-hidden="true"
              />
            </div>

            <div class="d-flex align-items-center gap-2 flex-wrap">
              <BButton
                size="sm"
                variant="outline-info"
                data-testid="rerun-preflight-btn"
                :disabled="
                  selectedHost.id == null ||
                    Boolean(selectedHost.sshMismatchFingerprint) ||
                    runningPreflightHostId === selectedHost.id ||
                    isRunningAllPreflights ||
                    !connected
                "
                @click="rerunSelectedHostPreflight"
              >
                <font-awesome-icon
                  :icon="['fas', runningPreflightHostId === selectedHost.id ? 'rotate' : 'play']"
                  :spin="runningPreflightHostId === selectedHost.id"
                  class="me-1"
                  aria-hidden="true"
                />
                {{ runningPreflightHostId === selectedHost.id ? 'Probing…' : 'Re-run Preflight' }}
              </BButton>
              <BButton
                size="sm"
                variant="outline-secondary"
                data-testid="diagnostics-edit-host-btn"
                @click="editHostClick(selectedHost)"
              >
                <font-awesome-icon
                  :icon="['fas', 'edit']"
                  class="me-1"
                  aria-hidden="true"
                />
                Edit Host
              </BButton>
            </div>
          </div>

          <div class="d-flex align-items-center justify-content-between gap-2 flex-wrap">
            <span class="jm-addr-chip jm-mono">
              <font-awesome-icon
                :icon="['fas', selectedHost.type === 'local' ? 'laptop' : 'terminal']"
                class="text-info"
                aria-hidden="true"
              />
              {{ formatConnectionTarget(selectedHost) }}
            </span>
            <div class="d-flex align-items-center gap-3 jm-mono small text-secondary">
              <span>
                LATENCY:
                <strong class="text-light">{{ selectedHost.sshLatencyMs != null ? `${selectedHost.sshLatencyMs}ms` : '—' }}</strong>
              </span>
              <span>
                CHECKED:
                <strong class="text-light">{{ formatPollAge(selectedHost.lastCheckedAt) }}</strong>
              </span>
            </div>
          </div>
        </div>

        <div class="jm-diagnostics-body">
          <!-- Sanitized Diagnostic Error Banner -->
          <div
            v-if="selectedHost.sshMismatchFingerprint"
            class="jm-diag-alert rose"
            data-testid="diagnostics-mismatch-alert"
          >
            <font-awesome-icon
              :icon="['fas', 'ban']"
              class="mt-1 flex-shrink-0"
              aria-hidden="true"
            />
            <div>
              <div class="fw-semibold">
                Background Polling Paused — SSH Host Key Mismatch
              </div>
              <div class="small">
                Preflight probes skip this host to avoid exhausting SSH session pools while an untrusted host key is active. Accept or reset the key to resume polling.
              </div>
            </div>
          </div>
          <div
            v-else-if="selectedHost.preflightError"
            class="jm-diag-alert"
            :class="selectedHost.reachable === false ? 'rose' : 'amber'"
            data-testid="diagnostics-error-alert"
          >
            <font-awesome-icon
              :icon="['fas', 'exclamation-triangle']"
              class="mt-1 flex-shrink-0"
              aria-hidden="true"
            />
            <div class="min-w-0">
              <div class="fw-semibold">
                {{ selectedHost.reachable === false ? 'Host Unreachable' : 'Preflight Warning' }}
              </div>
              <div class="small jm-mono text-break">
                {{ selectedHost.preflightError }}
              </div>
            </div>
          </div>

          <!-- Pinned SSH Host Key / Local Runtime Section -->
          <div
            v-if="selectedHost.type === 'remote'"
            class="jm-diag-section"
            data-testid="diagnostics-ssh-section"
          >
            <div class="d-flex align-items-center justify-content-between gap-2 flex-wrap mb-2">
              <span class="jm-diag-section-label">Pinned SSH Host Key</span>
              <span
                v-if="selectedHost.sshMismatchFingerprint"
                class="jm-pill jm-pill-rose"
              >
                <font-awesome-icon
                  :icon="['fas', 'exclamation-triangle']"
                  aria-hidden="true"
                />
                Key Mismatch
              </span>
              <span
                v-else-if="selectedHost.sshFingerprint"
                class="jm-pill jm-pill-emerald"
              >
                <font-awesome-icon
                  :icon="['fas', 'shield-halved']"
                  aria-hidden="true"
                />
                Database-Pinned (TOFU)
              </span>
              <span
                v-else
                class="jm-pill jm-pill-amber"
              >
                <font-awesome-icon
                  :icon="['fas', 'clock']"
                  aria-hidden="true"
                />
                Pending TOFU
              </span>
            </div>

            <div class="jm-fp-display-row">
              <code
                class="jm-mono jm-fp-full"
                data-testid="diagnostics-fingerprint-code"
              >
                {{ selectedHost.sshFingerprint || 'Not yet pinned — will record automatically on first SSH handshake' }}
              </code>
              <div class="d-flex align-items-center gap-1 flex-shrink-0">
                <button
                  v-if="selectedHost.sshFingerprint"
                  v-b-tooltip.hover.top="'Copy full SSH fingerprint'"
                  type="button"
                  class="jm-icon-btn cyan"
                  :aria-label="`Copy SSH fingerprint for ${selectedHost.hostname}`"
                  @click="copyFingerprint(selectedHost)"
                >
                  <font-awesome-icon
                    :icon="['fas', copiedHostKey === (selectedHost.id ?? selectedHost.hostname) ? 'check' : 'copy']"
                    aria-hidden="true"
                  />
                </button>
                <BButton
                  v-if="selectedHost.sshMismatchFingerprint && selectedHost.id != null"
                  size="sm"
                  variant="outline-success"
                  data-testid="diagnostics-accept-key-btn"
                  :disabled="submittingHostId === selectedHost.id"
                  @click="promptAcceptFingerprint(selectedHost)"
                >
                  Accept Key
                </BButton>
                <BButton
                  v-if="(selectedHost.sshFingerprint || selectedHost.sshMismatchFingerprint) && selectedHost.id != null"
                  size="sm"
                  variant="outline-secondary"
                  data-testid="diagnostics-reset-key-btn"
                  :disabled="submittingHostId === selectedHost.id"
                  @click="promptResetFingerprint(selectedHost)"
                >
                  Reset Key
                </BButton>
              </div>
            </div>
          </div>

          <div
            v-else
            class="jm-diag-section"
            data-testid="diagnostics-local-section"
          >
            <div class="d-flex align-items-center justify-content-between gap-2 flex-wrap mb-2">
              <span class="jm-diag-section-label">Local Execution Context</span>
              <span class="jm-pill jm-pill-emerald">
                Local IPC
              </span>
            </div>
            <div class="jm-fp-display-row">
              <span class="small text-secondary">
                Systemd unit account: <code class="jm-mono text-light">{{ selectedHost.sshUser || '—' }}</code> · Direct process execution (no SSH key required)
              </span>
            </div>
          </div>

          <!-- Preflight Capabilities Section -->
          <div
            class="jm-diag-section"
            data-testid="diagnostics-capabilities-section"
          >
            <div class="d-flex align-items-center justify-content-between gap-2 mb-2">
              <span class="jm-diag-section-label">Preflight Capabilities</span>
              <span
                class="jm-mono small fw-semibold"
                :class="passedCapabilityCount(selectedHost) === 6 ? 'jm-text-emerald' : 'text-secondary'"
              >
                {{ passedCapabilityCount(selectedHost) }} / 6 Passed
              </span>
            </div>

            <div class="jm-capability-list">
              <!-- 1. OS Release -->
              <div class="jm-capability-row">
                <div class="jm-capability-label">
                  <font-awesome-icon
                    :icon="capabilityIcon(Boolean(selectedHost.osRelease), selectedHost.lastCheckedAt)"
                    :class="capabilityIconClass(Boolean(selectedHost.osRelease), selectedHost.lastCheckedAt)"
                    aria-hidden="true"
                  />
                  <span>OS Release</span>
                </div>
                <span class="jm-mono jm-capability-val">
                  {{ selectedHost.osRelease || 'Not probed' }}
                </span>
              </div>

              <!-- 2. Systemd Init -->
              <div class="jm-capability-row">
                <div class="jm-capability-label">
                  <font-awesome-icon
                    :icon="capabilityIcon(selectedHost.systemdActive, selectedHost.lastCheckedAt)"
                    :class="capabilityIconClass(selectedHost.systemdActive, selectedHost.lastCheckedAt)"
                    aria-hidden="true"
                  />
                  <span>Systemd Init</span>
                </div>
                <span
                  class="jm-mono jm-capability-val"
                  :class="{
                    'jm-text-emerald': selectedHost.systemdActive === true,
                    'jm-text-amber': selectedHost.systemdActive === false
                  }"
                >
                  {{ formatSystemdStatus(selectedHost) }}
                </span>
              </div>

              <!-- 3. Passwordless Sudo -->
              <div class="jm-capability-row">
                <div class="jm-capability-label">
                  <font-awesome-icon
                    :icon="selectedHost.passwordlessSudo === false ? ['fas', 'exclamation-triangle'] : capabilityIcon(selectedHost.passwordlessSudo, selectedHost.lastCheckedAt)"
                    :class="selectedHost.passwordlessSudo === false ? 'jm-text-amber' : capabilityIconClass(selectedHost.passwordlessSudo, selectedHost.lastCheckedAt)"
                    aria-hidden="true"
                  />
                  <span>Passwordless Sudo</span>
                </div>
                <span
                  class="jm-mono jm-capability-val"
                  :class="{
                    'jm-text-emerald': selectedHost.passwordlessSudo === true,
                    'jm-text-amber': selectedHost.passwordlessSudo === false
                  }"
                  data-testid="diagnostics-sudo-value"
                >
                  {{
                    selectedHost.passwordlessSudo === true
                      ? 'Ready (sudo -n)'
                      : selectedHost.passwordlessSudo === false
                        ? 'Password Required'
                        : 'Unverified'
                  }}
                </span>
              </div>

              <!-- 4. cardano-node binary -->
              <div class="jm-capability-row">
                <div class="jm-capability-label">
                  <font-awesome-icon
                    :icon="capabilityIcon(Boolean(selectedHost.cardanoNodeVersion), selectedHost.lastCheckedAt)"
                    :class="capabilityIconClass(Boolean(selectedHost.cardanoNodeVersion), selectedHost.lastCheckedAt)"
                    aria-hidden="true"
                  />
                  <div>
                    <div>cardano-node binary</div>
                    <div class="jm-capability-path jm-mono">
                      {{ selectedHost.cardanoNodePath }}
                    </div>
                  </div>
                </div>
                <span class="jm-mono jm-capability-val">
                  {{ selectedHost.cardanoNodeVersion || 'Not verified' }}
                </span>
              </div>

              <!-- 5. cardano-cli binary -->
              <div class="jm-capability-row">
                <div class="jm-capability-label">
                  <font-awesome-icon
                    :icon="capabilityIcon(Boolean(selectedHost.cardanoCliVersion), selectedHost.lastCheckedAt)"
                    :class="capabilityIconClass(Boolean(selectedHost.cardanoCliVersion), selectedHost.lastCheckedAt)"
                    aria-hidden="true"
                  />
                  <div>
                    <div>cardano-cli binary</div>
                    <div class="jm-capability-path jm-mono">
                      {{ selectedHost.cardanoCliPath }}
                    </div>
                  </div>
                </div>
                <span class="jm-mono jm-capability-val">
                  {{ selectedHost.cardanoCliVersion || 'Not verified' }}
                </span>
              </div>

              <!-- 6. Node Home Path -->
              <div class="jm-capability-row">
                <div class="jm-capability-label">
                  <font-awesome-icon
                    :icon="capabilityIcon(selectedHost.nodeHomeExists, selectedHost.lastCheckedAt)"
                    :class="capabilityIconClass(selectedHost.nodeHomeExists, selectedHost.lastCheckedAt)"
                    aria-hidden="true"
                  />
                  <span>Node Home Path</span>
                </div>
                <div class="text-end min-w-0">
                  <div class="jm-mono jm-capability-val text-truncate">
                    {{ selectedHost.nodeHomePath }}
                  </div>
                  <div
                    class="small jm-mono"
                    :class="{
                      'jm-text-emerald': selectedHost.nodeHomeExists === true,
                      'jm-text-rose': selectedHost.nodeHomeExists === false,
                      'text-secondary': selectedHost.nodeHomeExists == null
                    }"
                  >
                    {{
                      selectedHost.nodeHomeExists === true
                        ? 'Directory Ready'
                        : selectedHost.nodeHomeExists === false
                          ? 'Missing Directory'
                          : 'Unverified'
                    }}
                  </div>
                </div>
              </div>
            </div>
          </div>
        </div>

        <!-- Guarded Deletion Footer -->
        <div
          class="jm-diagnostics-footer"
          data-testid="diagnostics-delete-footer"
        >
          <div class="d-flex align-items-center gap-2 small text-secondary">
            <font-awesome-icon
              :icon="['fas', selectedHostNodeCount > 0 ? 'lock' : 'info-circle']"
              :class="selectedHostNodeCount > 0 ? 'jm-text-amber' : 'text-secondary'"
              aria-hidden="true"
            />
            <span v-if="selectedHostNodeCount > 0">
              Deletion locked: <strong class="text-light">{{ selectedHostNodeCount }}</strong>
              {{ selectedHostNodeCount === 1 ? 'node is' : 'nodes are' }} assigned to this host.
            </span>
            <span v-else>
              Unused host — spending password required to delete.
            </span>
          </div>

          <BButton
            size="sm"
            variant="outline-danger"
            data-testid="delete-host-btn"
            :disabled="
              selectedHost.id == null ||
                selectedHostNodeCount > 0 ||
                deletingHostId === selectedHost.id ||
                !connected
            "
            @click="promptDeleteHost(selectedHost)"
          >
            <font-awesome-icon
              :icon="['fas', 'trash-alt']"
              class="me-1"
              aria-hidden="true"
            />
            {{ deletingHostId === selectedHost.id ? 'Deleting…' : 'Delete Host' }}
          </BButton>
        </div>
      </aside>
    </div>

    <div
      v-else
      class="jm-card jm-empty-state"
    >
      <div class="jm-empty-icon">
        <font-awesome-icon
          :icon="['fas', 'server']"
          aria-hidden="true"
        />
      </div>
      <h2 class="h6 mb-1">
        No hosts configured yet
      </h2>
      <p class="small mb-3">
        Add your local server or a remote SSH host to start provisioning Cardano nodes.
      </p>
      <BButton
        variant="primary"
        size="sm"
        @click="addHostClick"
      >
        + Add Host
      </BButton>
    </div>

    <AddEditHostModal />
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { storeToRefs } from 'pinia'
import { BButton } from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'
import { useEventBus } from '@/composables/useEventBus'
import { generateUUID } from '@/utils/filters'
import AddEditHostModal from '@/components/AddEditHostModal.vue'
import type { Host } from '@/types'

type HostHealthKind = 'healthy' | 'degraded' | 'unreachable' | 'blocked' | 'pending'

const FINGERPRINT_CONFIRM_ACTION = 'hosts-view-fingerprint-action'
const DELETE_HOST_CONFIRM_ACTION = 'hosts-view-delete-host'

const store = useJorManagerStore()
const { connected, hosts, mismatchedHosts, nodes } = storeToRefs(store)
const modalStore = useSpendingPasswordModalStore()
const emitter = useEventBus()

const activeFilter = ref<'all' | 'healthy' | 'attention'>('all')
const searchQuery = ref('')
const selectedHostKey = ref<number | string | null>(null)
const submittingHostId = ref<number | null>(null)
const runningPreflightHostId = ref<number | null>(null)
const isRunningAllPreflights = ref(false)
const deletingHostId = ref<number | null>(null)
const copiedHostKey = ref<number | string | null>(null)
const nowMs = ref(Date.now())
let ageTimer: number | null = null

const remoteCount = computed(() => hosts.value.filter(h => h.type === 'remote').length)
const localCount = computed(() => hosts.value.filter(h => h.type === 'local').length)
const pinnedRemoteCount = computed(
  () => hosts.value.filter(h => h.type === 'remote' && Boolean(h.sshFingerprint) && !h.sshMismatchFingerprint).length
)

function hostIdentity(host: Host): number | string {
  return host.id ?? host.hostname
}

function classifyHostHealth(host: Host): HostHealthKind {
  if (host.type === 'remote' && host.sshMismatchFingerprint) {
    return 'blocked'
  }
  if (host.reachable === false) {
    return 'unreachable'
  }
  if (host.reachable === true) {
    const allPassed =
      Boolean(host.osRelease) &&
      host.systemdActive === true &&
      host.passwordlessSudo === true &&
      Boolean(host.cardanoNodeVersion) &&
      Boolean(host.cardanoCliVersion) &&
      host.nodeHomeExists === true &&
      !host.preflightError
    return allPassed ? 'healthy' : 'degraded'
  }
  return 'pending'
}

const healthyHostsCount = computed(
  () => hosts.value.filter(h => classifyHostHealth(h) === 'healthy').length
)

const attentionHostsCount = computed(
  () => hosts.value.filter(h => {
    const state = classifyHostHealth(h)
    return state === 'blocked' || state === 'unreachable' || state === 'degraded'
  }).length
)

const sortedHosts = computed(() =>
  [...hosts.value].sort((a, b) => a.hostname.localeCompare(b.hostname))
)

const sortedFilteredHosts = computed(() => {
  const q = searchQuery.value.trim().toLowerCase()
  return sortedHosts.value.filter((host) => {
    const state = classifyHostHealth(host)
    if (activeFilter.value === 'healthy' && state !== 'healthy') return false
    if (activeFilter.value === 'attention' && state !== 'blocked' && state !== 'unreachable' && state !== 'degraded') {
      return false
    }
    if (!q) return true
    return (
      host.hostname.toLowerCase().includes(q) ||
      host.sshUser.toLowerCase().includes(q) ||
      host.type.toLowerCase().includes(q) ||
      (host.osRelease ?? '').toLowerCase().includes(q)
    )
  })
})

const selectedHost = computed<Host | null>(() => {
  if (hosts.value.length === 0) return null
  if (selectedHostKey.value != null) {
    const match = hosts.value.find(h => hostIdentity(h) === selectedHostKey.value)
    if (match) return match
  }
  return sortedFilteredHosts.value[0] ?? sortedHosts.value[0] ?? null
})

watch(sortedHosts, (list) => {
  if (list.length === 0) {
    selectedHostKey.value = null
    return
  }
  if (selectedHostKey.value == null || !list.some(h => hostIdentity(h) === selectedHostKey.value)) {
    selectedHostKey.value = hostIdentity(list[0])
  }
}, { immediate: true })

function selectHost(host: Host) {
  selectedHostKey.value = hostIdentity(host)
}

function isHostSelected(host: Host): boolean {
  return selectedHost.value != null && hostIdentity(selectedHost.value) === hostIdentity(host)
}

function countNodesForHost(host: Host): number {
  if (host.id == null) return 0
  return nodes.value.filter(n => !n.isDeleted && (n.hostId === host.id || n.host?.id === host.id)).length
}

const selectedHostNodeCount = computed(() =>
  selectedHost.value ? countNodesForHost(selectedHost.value) : 0
)

function passedCapabilityCount(host: Host): number {
  let passed = 0
  if (host.osRelease) passed += 1
  if (host.systemdActive === true) passed += 1
  if (host.passwordlessSudo === true) passed += 1
  if (host.cardanoNodeVersion) passed += 1
  if (host.cardanoCliVersion) passed += 1
  if (host.nodeHomeExists === true) passed += 1
  return passed
}

function capabilityIcon(value: boolean | null | undefined, lastCheckedAt?: number | null): [string, string] {
  if (value === true) return ['fas', 'check-circle']
  if (value === false) return ['fas', 'times-circle']
  return lastCheckedAt != null ? ['fas', 'times-circle'] : ['fas', 'clock']
}

function capabilityIconClass(value: boolean | null | undefined, lastCheckedAt?: number | null): string {
  if (value === true) return 'jm-text-emerald'
  if (value === false) return 'jm-text-rose'
  return lastCheckedAt != null ? 'jm-text-rose' : 'text-secondary'
}

function formatSystemdStatus(host: Host): string {
  if (host.systemdActive === true) {
    return host.systemdVersion ? `Active (${host.systemdVersion})` : 'Active'
  }
  if (host.systemdActive === false) {
    return 'Inactive'
  }
  return 'Not probed'
}

function formatConnectionTarget(host: Host): string {
  if (host.type === 'local') {
    return `${host.sshUser || 'local'}@${host.hostname} (Local)`
  }
  return `${host.sshUser}@${host.hostname}:${host.sshPort}`
}

function formatPollAge(lastCheckedAt?: number | null): string {
  if (lastCheckedAt == null || lastCheckedAt <= 0) return 'Never'
  const elapsedSec = Math.max(0, Math.floor((nowMs.value - lastCheckedAt) / 1000))
  if (elapsedSec < 5) return 'Just now'
  if (elapsedSec < 60) return `${elapsedSec}s ago`
  const elapsedMin = Math.floor(elapsedSec / 60)
  if (elapsedMin < 60) return `${elapsedMin}m ago`
  const elapsedHr = Math.floor(elapsedMin / 60)
  if (elapsedHr < 24) return `${elapsedHr}h ago`
  return `${Math.floor(elapsedHr / 24)}d ago`
}

function healthTone(host: Host): string {
  const kind = classifyHostHealth(host)
  if (kind === 'healthy') return 'emerald'
  if (kind === 'degraded') return 'amber'
  if (kind === 'blocked' || kind === 'unreachable') return 'rose'
  return 'slate'
}

function hostIconClass(host: Host): string {
  if (host.type === 'remote' && host.sshMismatchFingerprint) return 'rose'
  if (host.reachable === false) return 'rose'
  return host.type === 'local' ? 'emerald' : 'cyan'
}

function healthBadgeClass(host: Host): string {
  const kind = classifyHostHealth(host)
  if (kind === 'healthy') return 'jm-pill-emerald'
  if (kind === 'degraded') return 'jm-pill-amber'
  if (kind === 'blocked' || kind === 'unreachable') return 'jm-pill-rose'
  return 'jm-pill-slate'
}

function healthBadgeLabel(host: Host): string {
  const kind = classifyHostHealth(host)
  if (kind === 'healthy') return 'Healthy'
  if (kind === 'degraded') return 'Degraded'
  if (kind === 'blocked') return 'Blocked'
  if (kind === 'unreachable') return 'Unreachable'
  return 'Unprobed'
}

async function copyFingerprint(host: Host) {
  if (!host.sshFingerprint || !navigator?.clipboard?.writeText) return
  try {
    await navigator.clipboard.writeText(host.sshFingerprint)
    copiedHostKey.value = hostIdentity(host)
    window.setTimeout(() => {
      if (copiedHostKey.value === hostIdentity(host)) {
        copiedHostKey.value = null
      }
    }, 1800)
  } catch {
    // Clipboard unavailable in non-secure context
  }
}

function addHostClick() {
  emitter.emit('add-host')
}

function editHostClick(host: Host) {
  emitter.emit('edit-host', host)
}

async function runAllPreflights() {
  if (isRunningAllPreflights.value) return
  isRunningAllPreflights.value = true
  try {
    await store.runHostPreflight(generateUUID(), null)
    nowMs.value = Date.now()
  } catch {
    // Error toast is already surfaced by store.handleMessage
  } finally {
    isRunningAllPreflights.value = false
  }
}

async function rerunSelectedHostPreflight() {
  const target = selectedHost.value
  if (!target || target.id == null || target.sshMismatchFingerprint) return
  runningPreflightHostId.value = target.id
  try {
    await store.runHostPreflight(generateUUID(), target.id)
    nowMs.value = Date.now()
  } catch {
    // Error toast is already surfaced by store.handleMessage
  } finally {
    runningPreflightHostId.value = null
  }
}

async function promptDeleteHost(host: Host) {
  if (host.id == null || countNodesForHost(host) > 0) return
  const hostId = host.id
  const requestId = generateUUID()
  await modalStore.requestConfirmation({
    action: DELETE_HOST_CONFIRM_ACTION,
    actionLabel: 'Delete Host',
    targetLabel: host.type === 'remote' ? `${host.hostname}:${host.sshPort}` : host.hostname,
    summaryLabel: 'Host Removal',
    summaryValue: `Remove ${host.hostname} from JorManager (0 nodes assigned)`,
    summaryTone: 'amber',
    onAuthorize: async (password) => {
      deletingHostId.value = hostId
      try {
        await store.deleteHost(requestId, hostId, password)
        store.requestHosts()
      } finally {
        deletingHostId.value = null
      }
    }
  })
}

async function promptResetFingerprint(host: Host) {
  if (host.id == null) return
  const hostId = host.id
  const requestId = generateUUID()
  const currentFp = host.sshFingerprint || host.sshMismatchFingerprint || 'SHA256 fingerprint'
  await modalStore.requestConfirmation({
    action: FINGERPRINT_CONFIRM_ACTION,
    actionLabel: 'Reset SSH Host Key',
    targetLabel: `${host.hostname}:${host.sshPort}`,
    summaryLabel: 'SSH Fingerprint',
    summaryValue: `Clear ${currentFp} (re-pin via TOFU on next connect)`,
    summaryTone: 'amber',
    onAuthorize: async (password) => {
      submittingHostId.value = hostId
      try {
        await store.updateHostFingerprint(requestId, {
          hostId,
          action: 'reset',
          spendingPassword: password
        })
        store.requestHosts()
      } finally {
        submittingHostId.value = null
      }
    }
  })
}

async function promptAcceptFingerprint(host: Host) {
  if (host.id == null || !host.sshMismatchFingerprint) return
  const hostId = host.id
  const fingerprint = host.sshMismatchFingerprint
  const requestId = generateUUID()
  await modalStore.requestConfirmation({
    action: FINGERPRINT_CONFIRM_ACTION,
    actionLabel: 'Accept SSH Host Key',
    targetLabel: `${host.hostname}:${host.sshPort}`,
    summaryLabel: 'SSH Fingerprint',
    summaryValue: fingerprint,
    summaryTone: 'amber',
    onAuthorize: async (password) => {
      submittingHostId.value = hostId
      try {
        await store.updateHostFingerprint(requestId, {
          hostId,
          action: 'accept',
          fingerprint,
          spendingPassword: password
        })
        store.requestHosts()
      } finally {
        submittingHostId.value = null
      }
    }
  })
}

onMounted(() => {
  store.requestHosts()
  store.requestHostDefaults()
  store.requestNodes()
  ageTimer = window.setInterval(() => {
    nowMs.value = Date.now()
  }, 15000)
})

onUnmounted(() => {
  modalStore.cancelIfAction(FINGERPRINT_CONFIRM_ACTION)
  modalStore.cancelIfAction(DELETE_HOST_CONFIRM_ACTION)
  if (ageTimer != null) {
    clearInterval(ageTimer)
    ageTimer = null
  }
})
</script>

<style scoped>
.jm-hosts-master-detail {
  display: grid;
  grid-template-columns: minmax(0, 7fr) minmax(0, 5fr);
  gap: 1.15rem;
  align-items: start;
}

.jm-hosts-inventory-card {
  display: flex;
  flex-direction: column;
  overflow: hidden;
}

.jm-inventory-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  padding: 0.85rem 1rem;
  border-bottom: 1px solid var(--jm-border-subtle);
  background: rgba(21, 30, 48, 0.45);
  flex-wrap: wrap;
}

.jm-chip-count {
  display: inline-block;
  margin-left: 0.3rem;
  font-size: 0.72rem;
  opacity: 0.85;
}

.jm-chip-count.emerald {
  color: #6ee7b7;
}

.jm-chip-count.rose {
  color: #fda4af;
}

.jm-search-box {
  position: relative;
  min-width: 190px;
  flex: 0 1 230px;
}

.jm-search-icon {
  position: absolute;
  left: 0.65rem;
  top: 50%;
  transform: translateY(-50%);
  color: var(--jm-text-muted);
  font-size: 0.78rem;
  pointer-events: none;
}

.jm-search-input {
  padding-left: 1.95rem;
  background-color: var(--jm-bg-input);
  border-color: var(--jm-border-subtle);
  color: var(--jm-text-primary);
  font-size: 0.8rem;
}

.jm-inventory-table-wrap {
  overflow-x: auto;
}

.jm-hosts-table {
  --bs-table-bg: transparent;
  --bs-table-hover-bg: rgba(56, 189, 248, 0.06);
  --bs-table-border-color: var(--jm-border-subtle);
  --bs-table-color: var(--jm-text-primary);
  font-size: 0.84rem;
}

.jm-hosts-table > thead > tr > th {
  background: #121b2d;
  color: var(--jm-text-secondary);
  font-size: 0.7rem;
  font-weight: 700;
  text-transform: uppercase;
  letter-spacing: 0.06em;
  padding: 0.65rem 0.85rem;
  border-bottom: 1px solid var(--jm-border-subtle);
  white-space: nowrap;
}

.jm-hosts-table > tbody > tr > td {
  padding: 0.75rem 0.85rem;
}

.jm-host-row {
  cursor: pointer;
  transition: background-color 0.14s ease;
}

.jm-host-row-selected {
  background-color: rgba(56, 189, 248, 0.09);
  box-shadow: inset 3px 0 0 var(--jm-cyan);
}

.jm-host-row-blocked {
  background-color: rgba(244, 63, 94, 0.05);
}

.jm-host-row-blocked.jm-host-row-selected {
  background-color: rgba(244, 63, 94, 0.11);
  box-shadow: inset 3px 0 0 var(--jm-rose);
}

.jm-host-icon {
  width: 32px;
  height: 32px;
  border-radius: 8px;
  display: grid;
  place-items: center;
  flex-shrink: 0;
  font-size: 0.85rem;
  border: 1px solid transparent;
}

.jm-host-icon.cyan {
  background: var(--jm-cyan-soft);
  color: #7dd3fc;
  border-color: rgba(56, 189, 248, 0.3);
}

.jm-host-icon.emerald {
  background: var(--jm-emerald-soft);
  color: #6ee7b7;
  border-color: rgba(16, 185, 129, 0.3);
}

.jm-host-icon.rose {
  background: var(--jm-rose-soft);
  color: #fda4af;
  border-color: rgba(244, 63, 94, 0.35);
}

.jm-host-name {
  font-size: 0.85rem;
  color: var(--jm-text-primary);
}

.jm-host-subtext {
  font-size: 0.72rem;
  color: var(--jm-text-secondary);
}

.jm-status-dot {
  width: 6px;
  height: 6px;
  border-radius: 999px;
  background: currentColor;
}

.jm-inventory-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  padding: 0.68rem 1rem;
  background: rgba(11, 17, 29, 0.65);
  border-top: 1px solid var(--jm-border-subtle);
  font-size: 0.76rem;
  color: var(--jm-text-secondary);
  flex-wrap: wrap;
}

/* Diagnostics Inspector Card */
.jm-diagnostics-card {
  display: flex;
  flex-direction: column;
  overflow: hidden;
  position: sticky;
  top: 1rem;
}

.jm-diagnostics-header {
  padding: 0.95rem 1.15rem;
  background: rgba(21, 30, 48, 0.55);
  border-bottom: 1px solid var(--jm-border-subtle);
}

.jm-diagnostics-title {
  font-size: 1rem;
  font-weight: 700;
  color: var(--jm-text-primary);
}

.jm-live-dot {
  width: 8px;
  height: 8px;
  border-radius: 999px;
  display: inline-block;
}

.jm-live-dot.emerald {
  background: var(--jm-emerald);
  box-shadow: 0 0 0 3px rgba(16, 185, 129, 0.22);
}

.jm-live-dot.amber {
  background: var(--jm-amber);
  box-shadow: 0 0 0 3px rgba(245, 158, 11, 0.22);
}

.jm-live-dot.rose {
  background: var(--jm-rose);
  box-shadow: 0 0 0 3px rgba(244, 63, 94, 0.22);
}

.jm-live-dot.slate {
  background: var(--jm-text-muted);
}

.jm-diagnostics-body {
  padding: 1rem 1.15rem;
  display: flex;
  flex-direction: column;
  gap: 0.95rem;
}

.jm-diag-alert {
  display: flex;
  align-items: flex-start;
  gap: 0.65rem;
  padding: 0.75rem 0.85rem;
  border-radius: var(--jm-radius-sm);
  border: 1px solid transparent;
  font-size: 0.82rem;
}

.jm-diag-alert.rose {
  background: rgba(244, 63, 94, 0.12);
  border-color: rgba(244, 63, 94, 0.4);
  color: #ffe4e6;
}

.jm-diag-alert.amber {
  background: rgba(245, 158, 11, 0.12);
  border-color: rgba(245, 158, 11, 0.38);
  color: #fef3c7;
}

.jm-diag-section {
  background: rgba(11, 17, 29, 0.65);
  border: 1px solid var(--jm-border-subtle);
  border-radius: var(--jm-radius-md);
  padding: 0.85rem 0.95rem;
}

.jm-diag-section-label {
  font-size: 0.7rem;
  font-weight: 700;
  text-transform: uppercase;
  letter-spacing: 0.06em;
  color: var(--jm-text-secondary);
}

.jm-fp-display-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.65rem;
  background: var(--jm-bg-input);
  border: 1px solid var(--jm-border-subtle);
  border-radius: var(--jm-radius-sm);
  padding: 0.5rem 0.7rem;
}

.jm-fp-full {
  font-size: 0.75rem;
  color: var(--jm-text-primary);
  overflow-wrap: anywhere;
  min-width: 0;
}

.jm-capability-list {
  display: flex;
  flex-direction: column;
}

.jm-capability-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  padding: 0.52rem 0;
  border-bottom: 1px solid rgba(148, 163, 184, 0.1);
  font-size: 0.82rem;
}

.jm-capability-row:last-child {
  border-bottom: none;
  padding-bottom: 0;
}

.jm-capability-label {
  display: flex;
  align-items: center;
  gap: 0.55rem;
  color: var(--jm-text-secondary);
  min-width: 0;
}

.jm-capability-path {
  font-size: 0.68rem;
  color: var(--jm-text-muted);
  overflow-wrap: anywhere;
}

.jm-capability-val {
  font-size: 0.78rem;
  color: var(--jm-text-primary);
  text-align: right;
  overflow-wrap: anywhere;
}

.jm-diagnostics-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  padding: 0.8rem 1.15rem;
  background: rgba(11, 17, 29, 0.72);
  border-top: 1px solid var(--jm-border-subtle);
  flex-wrap: wrap;
}

.jm-text-emerald {
  color: #6ee7b7;
}

.jm-text-amber {
  color: #fcd34d;
}

.jm-text-rose {
  color: #fda4af;
}

/* Security Mismatch Banner */
.jm-security-banner {
  background: linear-gradient(180deg, rgba(244, 63, 94, 0.14), rgba(15, 22, 36, 0.94));
  border: 1px solid rgba(244, 63, 94, 0.45);
  border-left: 4px solid var(--jm-rose);
  border-radius: var(--jm-radius-lg);
  padding: 1.15rem 1.25rem;
  box-shadow: var(--jm-shadow-card);
}

.jm-security-banner-head {
  display: flex;
  align-items: flex-start;
  gap: 0.85rem;
}

.jm-security-banner-icon {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  background: var(--jm-rose-soft);
  border: 1px solid rgba(244, 63, 94, 0.4);
  color: #fda4af;
  display: grid;
  place-items: center;
  flex-shrink: 0;
  font-size: 1rem;
}

.jm-security-banner-title {
  margin: 0 0 0.25rem;
  font-size: 0.98rem;
  font-weight: 700;
  color: #ffe4e6;
}

.jm-security-banner-desc {
  font-size: 0.83rem;
  color: #cbd5e1;
  line-height: 1.45;
}

.jm-mismatch-list {
  display: flex;
  flex-direction: column;
  gap: 0.75rem;
}

.jm-mismatch-item {
  background: rgba(8, 12, 20, 0.72);
  border: 1px solid rgba(244, 63, 94, 0.28);
  border-radius: var(--jm-radius-md);
  padding: 0.9rem 1rem;
}

.jm-mismatch-host-meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  flex-wrap: wrap;
}

.jm-fingerprint-compare {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 0.75rem;
}

.jm-fp-box {
  background: var(--jm-bg-input);
  border: 1px solid var(--jm-border-subtle);
  border-radius: var(--jm-radius-sm);
  padding: 0.55rem 0.75rem;
  display: flex;
  flex-direction: column;
  gap: 0.2rem;
  min-width: 0;
}

.jm-fp-box.mismatch {
  border-color: rgba(244, 63, 94, 0.45);
  background: rgba(244, 63, 94, 0.08);
}

.jm-fp-label {
  font-size: 0.7rem;
  font-weight: 600;
  text-transform: uppercase;
  letter-spacing: 0.05em;
  color: var(--jm-text-secondary);
}

.jm-fp-box.mismatch .jm-fp-label {
  color: #fda4af;
}

.jm-fp-value {
  font-size: 0.78rem;
  color: var(--jm-text-primary);
  overflow-wrap: anywhere;
}

@media (max-width: 1080px) {
  .jm-hosts-master-detail {
    grid-template-columns: 1fr;
  }

  .jm-diagnostics-card {
    position: static;
  }
}

@media (max-width: 820px) {
  .jm-fingerprint-compare {
    grid-template-columns: 1fr;
  }
}
</style>
