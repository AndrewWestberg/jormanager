<template>
  <div>
    <div class="jm-page-header">
      <h1 class="jm-page-title">
        Hosts
      </h1>
      <div class="jm-action-group">
        <BButton
          v-if="hosts.length > 0"
          variant="secondary"
          data-testid="run-all-preflights-btn"
          :disabled="isRunningAllPreflights || !connected"
          @click="runAllPreflights"
        >
          <font-awesome-icon
            :icon="['fas', 'rotate']"
            :spin="isRunningAllPreflights"
            aria-hidden="true"
          />
          {{ isRunningAllPreflights ? 'Checking hosts…' : 'Run preflights' }}
        </BButton>
        <BButton
          v-b-tooltip.hover.bottom="'Add a local or remote host.'"
          variant="primary"
          data-testid="add-host-btn"
          @click="addHostClick"
        >
          <font-awesome-icon
            :icon="['fas', 'plus']"
            aria-hidden="true"
          />
          Add host
        </BButton>
      </div>
    </div>

    <!-- Actionable Security Mismatch Alert -->
    <div
      v-if="mismatchedHosts.length > 0"
      class="jm-security-banner mb-4"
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
            SSH Host Key Mismatch — Connections Blocked
          </h2>
          <p class="jm-security-banner-desc mb-0">
            SSH operations to the affected host(s) are blocked until the presented host key fingerprint is verified out-of-band.
            <span
              v-b-tooltip.hover.top="'Verify on the host with: ssh-keygen -lf /etc/ssh/ssh_host_*_key.pub'"
              class="jm-help-tip"
              tabindex="0"
              role="img"
              aria-label="Verify on the host with ssh-keygen -lf /etc/ssh/ssh_host_*_key.pub"
            >
              <font-awesome-icon
                :icon="['fas', 'circle-question']"
                aria-hidden="true"
              />
            </span>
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
                Key Mismatch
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
                  aria-hidden="true"
                />
                Accept new key
              </BButton>
              <BButton
                size="sm"
                variant="secondary"
                data-testid="reset-mismatch-btn"
                :disabled="submittingHostId === host.id"
                @click="promptResetFingerprint(host)"
              >
                <font-awesome-icon
                  :icon="['fas', 'rotate']"
                  aria-hidden="true"
                />
                Reset fingerprint
              </BButton>
            </div>
          </div>

          <div class="jm-fingerprint-compare mt-2">
            <div class="jm-fp-box">
              <span class="jm-fp-label">Stored fingerprint</span>
              <code class="jm-mono jm-fp-value">{{ host.sshFingerprint || '—' }}</code>
            </div>
            <div class="jm-fp-box mismatch">
              <span class="jm-fp-label">Received fingerprint</span>
              <code class="jm-mono jm-fp-value">{{ host.sshMismatchFingerprint }}</code>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- Single Layout-Matched Loading Skeleton -->
    <div
      v-if="hostsLoading && hosts.length === 0"
      class="jm-hosts-master-detail"
      aria-busy="true"
      aria-label="Loading hosts"
    >
      <div class="jm-skeleton-table">
        <div
          v-for="n in 4"
          :key="n"
          class="jm-skeleton-row"
        >
          <div
            class="jm-skeleton-block"
            style="height: 18px; width: 70%;"
          />
          <div
            class="jm-skeleton-block"
            style="height: 18px; width: 60%;"
          />
          <div
            class="jm-skeleton-block"
            style="height: 18px; width: 45%;"
          />
          <div
            class="jm-skeleton-block"
            style="height: 18px; width: 55%;"
          />
          <div
            class="jm-skeleton-block"
            style="height: 18px; width: 40%;"
          />
        </div>
      </div>
      <div class="jm-card p-4">
        <div
          class="jm-skeleton-block mb-3"
          style="height: 22px; width: 45%;"
        />
        <div
          class="jm-skeleton-block mb-3"
          style="height: 64px; width: 100%;"
        />
        <div
          class="jm-skeleton-block"
          style="height: 180px; width: 100%;"
        />
      </div>
    </div>

    <template v-else-if="hosts.length > 0">
      <!-- Borderless URL-Synced Filter Toolbar -->
      <div class="jm-toolbar">
        <div
          class="jm-chip-group"
          role="group"
          aria-label="Filter hosts by health"
        >
          <button
            type="button"
            class="jm-chip-btn"
            :class="{ active: activeFilter === 'all' }"
            data-testid="filter-tab-all"
            @click="activeFilter = 'all'"
          >
            All <span class="jm-chip-count jm-mono">{{ hosts.length }}</span>
          </button>
          <button
            type="button"
            class="jm-chip-btn"
            :class="{ active: activeFilter === 'healthy' }"
            data-testid="filter-tab-healthy"
            @click="activeFilter = 'healthy'"
          >
            Healthy <span class="jm-chip-count jm-mono">{{ healthyHostsCount }}</span>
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
              v-if="attentionHostsCount > 0"
              class="jm-chip-count jm-mono jm-text-rose"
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
            placeholder="Filter hosts…"
            aria-label="Filter hosts by hostname or user"
            data-testid="host-filter-input"
          >
        </div>
      </div>

      <div class="jm-hosts-master-detail">
        <!-- Left Column: Host Inventory Table -->
        <div
          class="jm-table-wrapper"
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
                <th
                  scope="col"
                  class="text-end"
                >
                  Nodes
                </th>
                <th scope="col">
                  Health
                </th>
                <th
                  scope="col"
                  class="text-end"
                >
                  Checked
                </th>
                <th
                  scope="col"
                  class="text-end"
                >
                  <span class="visually-hidden">Actions</span>
                </th>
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
                      <div class="jm-host-subtext">
                        <template v-if="host.type === 'local'">
                          Local, <span class="jm-mono">{{ host.sshUser || '—' }}</span>
                        </template>
                        <template v-else>
                          Remote SSH, <span class="jm-mono">{{ host.sshUser }}:{{ host.sshPort }}</span>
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
                    class="jm-inline-status jm-text-emerald"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'shield-halved']"
                      aria-hidden="true"
                    />
                    Verified
                  </span>
                  <span
                    v-else
                    class="jm-pill jm-pill-amber"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'clock']"
                      aria-hidden="true"
                    />
                    Unverified
                  </span>
                </td>

                <td class="text-end jm-mono">
                  {{ countNodesForHost(host) }}
                </td>

                <td>
                  <span
                    v-if="isHealthException(host)"
                    class="jm-pill"
                    :class="healthBadgeClass(host)"
                  >
                    {{ healthBadgeLabel(host) }}
                  </span>
                  <span
                    v-else
                    class="jm-inline-status jm-text-emerald"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'check-circle']"
                      aria-hidden="true"
                    />
                    Healthy
                  </span>
                </td>

                <td class="text-end jm-mono small text-secondary text-nowrap">
                  {{ formatPollAge(host.lastCheckedAt) }}
                </td>

                <td class="text-end text-nowrap">
                  <div class="d-inline-flex align-items-center gap-1">
                    <button
                      v-b-tooltip.hover.left="'Edit host'"
                      type="button"
                      class="jm-icon-btn"
                      :aria-label="`Edit host ${host.hostname}`"
                      @click.stop="editHostClick(host)"
                    >
                      <font-awesome-icon
                        :icon="['fas', 'edit']"
                        aria-hidden="true"
                      />
                    </button>
                    <font-awesome-icon
                      :icon="['fas', 'chevron-right']"
                      class="jm-row-chevron"
                      :class="{ active: isHostSelected(host) }"
                      aria-hidden="true"
                    />
                  </div>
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

        <!-- Right Column: Host Diagnostics Inspector -->
        <aside
          v-if="selectedHost"
          class="jm-card jm-diagnostics-card"
          data-testid="host-diagnostics-panel"
          aria-label="Host Diagnostics"
        >
          <div class="jm-diagnostics-header">
            <div class="d-flex align-items-center justify-content-between gap-2 flex-wrap mb-2">
              <div class="d-flex align-items-center gap-2 flex-wrap">
                <h2 class="jm-diagnostics-title mb-0">
                  Host Diagnostics
                </h2>
                <span
                  v-if="isHealthException(selectedHost)"
                  class="jm-pill"
                  :class="healthBadgeClass(selectedHost)"
                >
                  {{ healthBadgeLabel(selectedHost) }}
                </span>
              </div>

              <div class="jm-action-group">
                <BButton
                  size="sm"
                  variant="secondary"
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
                    aria-hidden="true"
                  />
                  {{ runningPreflightHostId === selectedHost.id ? 'Checking…' : 'Run preflight' }}
                </BButton>
                <BButton
                  size="sm"
                  variant="secondary"
                  data-testid="diagnostics-edit-host-btn"
                  @click="editHostClick(selectedHost)"
                >
                  <font-awesome-icon
                    :icon="['fas', 'edit']"
                    aria-hidden="true"
                  />
                  Edit host
                </BButton>
              </div>
            </div>

            <div class="d-flex align-items-center justify-content-between gap-2 flex-wrap">
              <span class="jm-mono small jm-text-cyan">
                <font-awesome-icon
                  :icon="['fas', selectedHost.type === 'local' ? 'laptop' : 'terminal']"
                  class="me-1"
                  aria-hidden="true"
                />
                {{ formatConnectionTarget(selectedHost) }}
              </span>
              <div class="d-flex align-items-center gap-3 small text-secondary">
                <span>
                  Latency
                  <strong class="jm-mono text-light ms-1">{{ selectedHost.sshLatencyMs != null ? `${selectedHost.sshLatencyMs}ms` : '—' }}</strong>
                </span>
                <span>
                  Checked
                  <strong class="jm-mono text-light ms-1">{{ formatPollAge(selectedHost.lastCheckedAt) }}</strong>
                </span>
              </div>
            </div>
          </div>

          <div class="jm-diagnostics-body">
            <!-- Diagnostic Alert -->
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
                  Polling paused due to SSH host key mismatch
                </div>
                <div class="small">
                  Accept or reset the key to resume background checks.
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
                  {{ selectedHost.reachable === false ? 'Host unreachable' : 'Preflight warning' }}
                </div>
                <div class="small jm-mono text-break">
                  {{ selectedHost.preflightError }}
                </div>
              </div>
            </div>

            <!-- SSH Host Key / Local Runtime Section (borderless tonal panel) -->
            <div
              v-if="selectedHost.type === 'remote'"
              class="jm-diag-section"
              data-testid="diagnostics-ssh-section"
            >
              <div class="d-flex align-items-center justify-content-between gap-2 flex-wrap mb-2">
                <span class="jm-diag-section-label">SSH Host Key</span>
                <span
                  v-if="selectedHost.sshMismatchFingerprint"
                  class="jm-pill jm-pill-rose"
                >
                  Key Mismatch
                </span>
                <span
                  v-else-if="selectedHost.sshFingerprint"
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

              <div class="jm-fp-display-row">
                <code
                  class="jm-mono jm-fp-full"
                  data-testid="diagnostics-fingerprint-code"
                >
                  {{ selectedHost.sshFingerprint || 'Recorded automatically on first SSH connection' }}
                </code>
                <div class="d-flex align-items-center gap-1 flex-shrink-0">
                  <button
                    v-if="selectedHost.sshFingerprint"
                    v-b-tooltip.hover.top="'Copy SSH fingerprint'"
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
                    Accept key
                  </BButton>
                  <BButton
                    v-if="(selectedHost.sshFingerprint || selectedHost.sshMismatchFingerprint) && selectedHost.id != null"
                    size="sm"
                    variant="secondary"
                    data-testid="diagnostics-reset-key-btn"
                    :disabled="submittingHostId === selectedHost.id"
                    @click="promptResetFingerprint(selectedHost)"
                  >
                    Reset key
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
                <span class="jm-diag-section-label">Local Runtime</span>
                <span class="small jm-text-emerald">Local</span>
              </div>
              <div class="small text-secondary">
                Service account <code class="jm-mono text-light">{{ selectedHost.sshUser || '—' }}</code>
              </div>
            </div>

            <!-- Preflight Capabilities Section -->
            <div
              class="jm-diag-section"
              data-testid="diagnostics-capabilities-section"
            >
              <div class="d-flex align-items-center justify-content-between gap-2 mb-2">
                <span class="jm-diag-section-label">Preflight Checks</span>
                <span
                  class="small fw-semibold"
                  :class="passedCapabilityCount(selectedHost) === 5 ? 'jm-text-emerald' : 'text-secondary'"
                >
                  <span class="jm-mono">{{ passedCapabilityCount(selectedHost) }} / 5</span> passed
                </span>
              </div>

              <div class="jm-capability-list">
                <div class="jm-capability-row">
                  <div class="jm-capability-label">
                    <font-awesome-icon
                      :icon="capabilityIcon(selectedHost.osRelease ? true : null, selectedHost.lastCheckedAt)"
                      :class="capabilityIconClass(selectedHost.osRelease ? true : null, selectedHost.lastCheckedAt)"
                      aria-hidden="true"
                    />
                    <span>OS Release</span>
                  </div>
                  <span class="jm-mono jm-capability-val">
                    {{ selectedHost.osRelease || 'Not checked' }}
                  </span>
                </div>

                <div class="jm-capability-row">
                  <div class="jm-capability-label">
                    <font-awesome-icon
                      :icon="capabilityIcon(selectedHost.systemdActive, selectedHost.lastCheckedAt)"
                      :class="capabilityIconClass(selectedHost.systemdActive, selectedHost.lastCheckedAt)"
                      aria-hidden="true"
                    />
                    <span>Systemd</span>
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

                <div class="jm-capability-row">
                  <div class="jm-capability-label">
                    <font-awesome-icon
                      :icon="capabilityIcon(selectedHost.cardanoNodeVersion ? true : null, selectedHost.lastCheckedAt)"
                      :class="capabilityIconClass(selectedHost.cardanoNodeVersion ? true : null, selectedHost.lastCheckedAt)"
                      aria-hidden="true"
                    />
                    <div>
                      <div>Cardano node binary</div>
                      <div class="jm-capability-path jm-mono">
                        {{ selectedHost.cardanoNodePath }}
                      </div>
                    </div>
                  </div>
                  <span class="jm-mono jm-capability-val">
                    {{ selectedHost.cardanoNodeVersion || 'Unverified' }}
                  </span>
                </div>

                <div class="jm-capability-row">
                  <div class="jm-capability-label">
                    <font-awesome-icon
                      :icon="capabilityIcon(selectedHost.cardanoCliVersion ? true : null, selectedHost.lastCheckedAt)"
                      :class="capabilityIconClass(selectedHost.cardanoCliVersion ? true : null, selectedHost.lastCheckedAt)"
                      aria-hidden="true"
                    />
                    <div>
                      <div>Cardano CLI binary</div>
                      <div class="jm-capability-path jm-mono">
                        {{ selectedHost.cardanoCliPath }}
                      </div>
                    </div>
                  </div>
                  <span class="jm-mono jm-capability-val">
                    {{ selectedHost.cardanoCliVersion || 'Unverified' }}
                  </span>
                </div>

                <div class="jm-capability-row">
                  <div class="jm-capability-label">
                    <font-awesome-icon
                      :icon="capabilityIcon(selectedHost.nodeHomeExists, selectedHost.lastCheckedAt)"
                      :class="capabilityIconClass(selectedHost.nodeHomeExists, selectedHost.lastCheckedAt)"
                      aria-hidden="true"
                    />
                    <span>Node home path</span>
                  </div>
                  <div class="text-end min-w-0">
                    <div class="jm-mono jm-capability-val text-truncate">
                      {{ selectedHost.nodeHomePath }}
                    </div>
                    <div
                      class="small"
                      :class="{
                        'jm-text-emerald': selectedHost.nodeHomeExists === true,
                        'jm-text-rose': selectedHost.nodeHomeExists === false,
                        'text-secondary': selectedHost.nodeHomeExists == null
                      }"
                    >
                      {{
                        selectedHost.nodeHomeExists === true
                          ? 'Ready'
                          : selectedHost.nodeHomeExists === false
                            ? 'Missing directory'
                            : 'Unverified'
                      }}
                    </div>
                  </div>
                </div>

                <div class="jm-capability-row">
                  <div class="jm-capability-label">
                    <font-awesome-icon
                      :icon="selectedHost.passwordlessSudo === true ? ['fas', 'check-circle'] : selectedHost.passwordlessSudo === false ? ['fas', 'info-circle'] : ['fas', 'clock']"
                      :class="selectedHost.passwordlessSudo === true ? 'jm-text-emerald' : 'text-secondary'"
                      aria-hidden="true"
                    />
                    <span>Passwordless sudo</span>
                  </div>
                  <span
                    class="jm-capability-val"
                    :class="{
                      'jm-text-emerald': selectedHost.passwordlessSudo === true,
                      'text-secondary': selectedHost.passwordlessSudo !== true
                    }"
                    data-testid="diagnostics-sudo-value"
                  >
                    {{
                      selectedHost.passwordlessSudo === true
                        ? 'Ready'
                        : selectedHost.passwordlessSudo === false
                          ? 'Password required'
                          : 'Unverified'
                    }}
                  </span>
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
                Deletion locked: <strong class="jm-mono text-light">{{ selectedHostNodeCount }}</strong>
                {{ selectedHostNodeCount === 1 ? 'node' : 'nodes' }} assigned.
              </span>
              <span v-else>
                No nodes assigned.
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
                aria-hidden="true"
              />
              {{ deletingHostId === selectedHost.id ? 'Deleting…' : 'Delete host' }}
            </BButton>
          </div>
        </aside>
      </div>
    </template>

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
        No hosts configured
      </h2>
      <p class="small mb-3">
        Add a local or remote host to begin running Cardano nodes.
      </p>
      <BButton
        variant="primary"
        @click="addHostClick"
      >
        <font-awesome-icon
          :icon="['fas', 'plus']"
          aria-hidden="true"
        />
        Add host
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
import { useQueryState } from '@/composables/useQueryState'
import { generateUUID } from '@/utils/filters'
import AddEditHostModal from '@/components/AddEditHostModal.vue'
import type { Host } from '@/types'

type HostHealthKind = 'healthy' | 'degraded' | 'unreachable' | 'blocked' | 'pending'
type HostFilter = 'all' | 'healthy' | 'attention'

const FINGERPRINT_CONFIRM_ACTION = 'hosts-view-fingerprint-action'
const DELETE_HOST_CONFIRM_ACTION = 'hosts-view-delete-host'

const store = useJorManagerStore()
const { connected, hosts, hostsLoading, mismatchedHosts, nodes } = storeToRefs(store)
const modalStore = useSpendingPasswordModalStore()
const emitter = useEventBus()

const activeFilter = useQueryState<HostFilter>('health', {
  defaultValue: 'all',
  parse: (raw) => (raw === 'healthy' || raw === 'attention' ? raw : 'all')
})
const searchQuery = useQueryState<string>('q', {
  defaultValue: ''
})
const selectedHostKey = useQueryState<number | string | null>('host', {
  defaultValue: null,
  parse: (raw) => {
    const num = Number(raw)
    return Number.isFinite(num) && String(num) === raw ? num : raw || null
  }
})

const submittingHostId = ref<number | null>(null)
const runningPreflightHostId = ref<number | null>(null)
const isRunningAllPreflights = ref(false)
const deletingHostId = ref<number | null>(null)
const copiedHostKey = ref<number | string | null>(null)
const nowMs = ref(Date.now())
let ageTimer: number | null = null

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
      Boolean(host.cardanoNodeVersion) &&
      Boolean(host.cardanoCliVersion) &&
      host.nodeHomeExists === true &&
      !host.preflightError
    return allPassed ? 'healthy' : 'degraded'
  }
  return 'pending'
}

function isHealthException(host: Host): boolean {
  return classifyHostHealth(host) !== 'healthy'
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
    const match = hosts.value.find(h => String(hostIdentity(h)) === String(selectedHostKey.value))
    if (match) return match
  }
  return sortedFilteredHosts.value[0] ?? sortedHosts.value[0] ?? null
})

watch(sortedHosts, (list) => {
  if (list.length === 0) {
    return
  }
  if (selectedHostKey.value != null && !list.some(h => String(hostIdentity(h)) === String(selectedHostKey.value))) {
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
  return 'Not checked'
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

function hostIconClass(host: Host): string {
  if (host.type === 'remote' && host.sshMismatchFingerprint) return 'rose'
  if (host.reachable === false) return 'rose'
  return host.type === 'local' ? 'emerald' : 'cyan'
}

function healthBadgeClass(host: Host): string {
  const kind = classifyHostHealth(host)
  if (kind === 'degraded') return 'jm-pill-amber'
  if (kind === 'blocked' || kind === 'unreachable') return 'jm-pill-rose'
  return 'jm-pill-slate'
}

function healthBadgeLabel(host: Host): string {
  const kind = classifyHostHealth(host)
  if (kind === 'healthy') return 'Healthy'
  if (kind === 'degraded') return 'Degraded'
  if (kind === 'blocked') return 'Blocked'
  if (kind === 'unreachable') return 'Offline'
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
    actionLabel: 'Delete host',
    targetLabel: host.type === 'remote' ? `${host.hostname}:${host.sshPort}` : host.hostname,
    summaryLabel: 'Host removal',
    summaryValue: `Remove ${host.hostname} (0 nodes assigned)`,
    summaryTone: 'rose',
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
    actionLabel: 'Reset SSH host key',
    targetLabel: `${host.hostname}:${host.sshPort}`,
    summaryLabel: 'SSH fingerprint',
    summaryValue: `Clear ${currentFp} (re-verified on next connect)`,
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
    actionLabel: 'Accept SSH host key',
    targetLabel: `${host.hostname}:${host.sshPort}`,
    summaryLabel: 'SSH fingerprint',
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
  gap: 1rem;
  align-items: start;
}

.jm-chip-count {
  display: inline-block;
  margin-left: 0.25rem;
  font-size: 0.72rem;
  opacity: 0.85;
}

.jm-search-box {
  position: relative;
  min-width: 200px;
  flex: 0 1 260px;
}

.jm-search-icon {
  position: absolute;
  left: 0.7rem;
  top: 50%;
  transform: translateY(-50%);
  color: var(--jm-text-muted);
  font-size: 0.78rem;
  pointer-events: none;
}

.jm-search-input {
  padding-left: 2rem;
}

.jm-host-row {
  cursor: pointer;
  transition: background-color 0.14s ease;
}

.jm-host-row-selected {
  background-color: var(--jm-cyan-soft);
}

.jm-host-row-blocked {
  background-color: rgba(244, 63, 94, 0.06);
}

.jm-host-row-blocked.jm-host-row-selected {
  background-color: var(--jm-rose-soft);
}

.jm-host-icon {
  width: 32px;
  height: 32px;
  border-radius: var(--jm-radius-sm);
  display: grid;
  place-items: center;
  flex-shrink: 0;
  font-size: 0.85rem;
}

.jm-host-icon.cyan {
  background: var(--jm-cyan-soft);
  color: var(--jm-cyan-text);
}

.jm-host-icon.emerald {
  background: var(--jm-emerald-soft);
  color: var(--jm-emerald-text);
}

.jm-host-icon.rose {
  background: var(--jm-rose-soft);
  color: var(--jm-rose-text);
}

.jm-host-name {
  font-size: 0.86rem;
  color: var(--jm-text-primary);
}

.jm-host-subtext {
  font-size: 0.74rem;
  color: var(--jm-text-secondary);
}

.jm-inline-status {
  display: inline-flex;
  align-items: center;
  gap: 0.375rem;
  font-size: 0.82rem;
  font-weight: 500;
  white-space: nowrap;
}

.jm-row-chevron {
  font-size: 0.72rem;
  color: var(--jm-text-muted);
  margin-inline-start: 0.25rem;
  transition: color 0.15s ease, transform 0.15s ease;
}

.jm-host-row:hover .jm-row-chevron,
.jm-row-chevron.active {
  color: var(--jm-cyan-text);
  transform: translateX(2px);
}

/* Diagnostics Inspector Card */
.jm-diagnostics-card {
  display: flex;
  flex-direction: column;
  overflow: hidden;
  position: sticky;
  top: 4.75rem;
}

.jm-diagnostics-header {
  padding: 1rem 1.25rem;
  background: rgba(21, 30, 48, 0.55);
  border-bottom: 1px solid var(--jm-border-subtle);
}

.jm-diagnostics-title {
  font-size: 1rem;
  font-weight: 700;
  color: var(--jm-text-primary);
}

.jm-diagnostics-body {
  padding: 1rem 1.25rem;
  display: flex;
  flex-direction: column;
  gap: 1rem;
}

.jm-diag-alert {
  display: flex;
  align-items: flex-start;
  gap: 0.625rem;
  padding: 0.75rem 0.875rem;
  border-radius: var(--jm-radius-sm);
  font-size: 0.82rem;
}

.jm-diag-alert.rose {
  background: var(--jm-rose-soft);
  color: var(--jm-rose-surface-text);
}

.jm-diag-alert.amber {
  background: var(--jm-amber-soft);
  color: var(--jm-amber-surface-text);
}

.jm-diag-section {
  background: var(--jm-bg-input);
  border-radius: var(--jm-radius-md);
  padding: 0.875rem 1rem;
}

.jm-diag-section-label {
  font-size: 0.72rem;
  font-weight: 600;
  text-transform: uppercase;
  letter-spacing: 0.06em;
  color: var(--jm-text-secondary);
}

.jm-fp-display-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.625rem;
}

.jm-fp-full {
  font-size: 0.76rem;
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
  padding: 0.5rem 0;
  border-bottom: 1px solid var(--jm-border-subtle);
  font-size: 0.82rem;
}

.jm-capability-row:last-child {
  border-bottom: none;
  padding-bottom: 0;
}

.jm-capability-label {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  color: var(--jm-text-secondary);
  min-width: 0;
}

.jm-capability-path {
  font-size: 0.7rem;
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
  padding: 0.875rem 1.25rem;
  background: rgba(11, 17, 29, 0.72);
  border-top: 1px solid var(--jm-border-subtle);
  flex-wrap: wrap;
}

/* Security Mismatch Banner (no colored left border — uniform 1px edge) */
.jm-security-banner {
  background: linear-gradient(180deg, rgba(244, 63, 94, 0.14), rgba(15, 22, 36, 0.94));
  border: 1px solid var(--jm-border-rose);
  border-radius: var(--jm-radius-lg);
  padding: 1.25rem;
  box-shadow: var(--jm-shadow-card);
}

.jm-security-banner-head {
  display: flex;
  align-items: flex-start;
  gap: 0.875rem;
}

.jm-security-banner-icon {
  width: 36px;
  height: 36px;
  border-radius: 10px;
  background: var(--jm-rose-soft);
  color: var(--jm-rose-text);
  display: grid;
  place-items: center;
  flex-shrink: 0;
  font-size: 1rem;
}

.jm-security-banner-title {
  margin: 0 0 0.25rem;
  font-size: 0.98rem;
  font-weight: 700;
  color: var(--jm-rose-surface-text);
}

.jm-security-banner-desc {
  font-size: 0.83rem;
  color: var(--jm-text-slate);
  line-height: 1.45;
}

.jm-mismatch-list {
  display: flex;
  flex-direction: column;
  gap: 0.75rem;
}

.jm-mismatch-item {
  background: rgba(8, 12, 20, 0.72);
  border-radius: var(--jm-radius-md);
  padding: 0.875rem 1rem;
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
  background: var(--jm-bg-surface);
  border-radius: var(--jm-radius-sm);
  padding: 0.5rem 0.75rem;
  display: flex;
  flex-direction: column;
  gap: 0.2rem;
  min-width: 0;
}

.jm-fp-box.mismatch {
  background: var(--jm-rose-soft);
}

.jm-fp-label {
  font-size: 0.7rem;
  font-weight: 600;
  text-transform: uppercase;
  letter-spacing: 0.05em;
  color: var(--jm-text-secondary);
}

.jm-fp-box.mismatch .jm-fp-label {
  color: var(--jm-rose-text);
}

.jm-fp-value {
  font-size: 0.76rem;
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

@media (max-width: 720px) {
  .jm-fingerprint-compare {
    grid-template-columns: 1fr;
  }
}
</style>
