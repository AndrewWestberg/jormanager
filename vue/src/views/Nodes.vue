<template>
  <div>
    <div
      v-if="!showAddNodeWizard"
      id="nodes-home"
    >
      <div class="jm-page-header">
        <h1 class="jm-page-title">
          Nodes
        </h1>
        <div class="jm-action-group">
          <BButton
            v-if="hasCoreNodes"
            v-b-tooltip.hover.bottom="'Cast a governance vote across your Block Producers'"
            variant="secondary"
            @click="showGovernanceVoteModal = true"
          >
            <font-awesome-icon
              :icon="['fas', 'check-to-slot']"
              aria-hidden="true"
            />
            Cast vote
          </BButton>
          <BButton
            v-b-tooltip.hover.bottom="'Provision a new Block Producer or Relay'"
            variant="primary"
            @click="poolParentId = null; showAddNodeWizard = true"
          >
            <font-awesome-icon
              :icon="['fas', 'plus']"
              aria-hidden="true"
            />
            Add node
          </BButton>
        </div>
      </div>

      <!-- Single Layout-Matched Loading Skeleton -->
      <div
        v-if="nodesLoading && displayNodes.length === 0"
        class="jm-skeleton-table"
        aria-busy="true"
        aria-label="Loading nodes"
      >
        <div
          v-for="n in 4"
          :key="n"
          class="jm-skeleton-row"
        >
          <div
            class="jm-skeleton-block"
            style="height: 18px; width: 65%;"
          />
          <div
            class="jm-skeleton-block"
            style="height: 18px; width: 55%;"
          />
          <div
            class="jm-skeleton-block"
            style="height: 18px; width: 60%;"
          />
          <div
            class="jm-skeleton-block"
            style="height: 18px; width: 70%;"
          />
          <div
            class="jm-skeleton-block"
            style="height: 18px; width: 80%;"
          />
        </div>
      </div>

      <template v-else>
        <!-- URL-Synced Filter & Search Toolbar -->
        <div
          v-if="displayNodes.length > 0"
          class="jm-toolbar"
        >
          <div
            class="jm-chip-group"
            role="group"
            aria-label="Filter nodes by role"
          >
            <button
              v-for="tab in roleFilters"
              :key="tab.value"
              type="button"
              class="jm-chip-btn"
              :class="{ active: roleFilter === tab.value }"
              @click="roleFilter = tab.value"
            >
              {{ tab.label }} <span class="jm-mono small opacity-75">{{ tab.count }}</span>
            </button>
          </div>
          <div class="jm-search-wrap">
            <font-awesome-icon
              :icon="['fas', 'search']"
              class="jm-search-icon"
              aria-hidden="true"
            />
            <BFormInput
              v-model="searchQuery"
              type="search"
              size="sm"
              class="jm-search-input"
              placeholder="Search node, host, pool ID…"
              aria-label="Search nodes"
            />
          </div>
        </div>

        <div
          v-if="filteredNodes.length > 0"
          class="jm-table-wrapper"
          tabindex="0"
          role="region"
          aria-label="Cardano Nodes"
        >
          <BTable
            small
            hover
            striped
            :items="filteredNodes"
            :fields="fields"
          >
            <template #cell(name)="{ item, value }">
              <div class="d-flex align-items-center justify-content-between gap-2 flex-wrap">
                <div class="d-flex align-items-center gap-2">
                  <button
                    v-b-tooltip.hover.left="'Update node color'"
                    type="button"
                    class="jm-color-swatch-hit"
                    :aria-label="`Update color for ${value}`"
                    @click="openColorModal(item.id, item.color)"
                  >
                    <span
                      class="jm-color-swatch-dot"
                      :style="{
                        backgroundColor: item.color,
                        boxShadow: `0 0 0 2px ${item.color}33`
                      }"
                    >
                      <font-awesome-icon
                        v-if="item.isDefault"
                        :icon="['fas', 'check']"
                        class="jm-default-check"
                        aria-hidden="true"
                      />
                    </span>
                  </button>
                  <span class="jm-mono fw-semibold">{{ value }}</span>
                  <span
                    v-if="item.isDefault"
                    class="small text-secondary"
                  >(Default)</span>
                </div>
                <div
                  v-if="item.type !== 'relay' && item.poolId"
                  class="jm-addr-chip jm-mono"
                >
                  <span>{{ truncatePoolId(item.poolId) }}</span>
                  <button
                    v-b-tooltip.hover.right="'Copy Pool ID'"
                    type="button"
                    class="jm-icon-btn cyan jm-mini-copy"
                    :aria-label="`Copy Pool ID for ${value}`"
                    @click="copyToClipboard(item.poolId)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'copy']"
                      aria-hidden="true"
                    />
                  </button>
                </div>
              </div>
            </template>

            <template #cell(type)="{ value }">
              <span
                v-if="value === 'relay'"
                class="jm-role-label text-secondary"
              >
                <font-awesome-icon
                  :icon="['fas', 'dice-d20']"
                  aria-hidden="true"
                />
                Relay
              </span>
              <span
                v-else-if="value === 'core'"
                class="jm-role-label jm-text-emerald"
              >
                <font-awesome-icon
                  :icon="['fas', 'dice-d20']"
                  aria-hidden="true"
                />
                Block Producer
              </span>
              <span
                v-else-if="value === 'pool'"
                class="jm-role-label jm-text-cyan"
              >
                <font-awesome-icon
                  :icon="['fas', 'dice-d20']"
                  aria-hidden="true"
                />
                Stake Pool
              </span>
            </template>

            <template #cell(host)="{ value }">
              <span class="jm-mono text-secondary">{{ value || '—' }}</span>
            </template>

            <template #cell(kesExpireTimeSec)="{ item, value }">
              <div
                v-if="(value as number) > -1 || isNodePendingRestart(item) || leiosExceptionPill(item) || item.scheduledRetirementEpoch != null"
                class="d-inline-flex align-items-center gap-2 flex-wrap"
              >
                <template v-if="(value as number) > -1">
                  <span
                    v-if="kesExceptionClass(value as number, item)"
                    class="jm-pill jm-mono"
                    :class="kesExceptionClass(value as number, item)"
                  >
                    {{ formatKesExpiry(value as number) }}
                  </span>
                  <span
                    v-else
                    class="jm-mono small text-secondary"
                  >
                    {{ formatKesExpiry(value as number) }}
                  </span>
                </template>
                <span
                  v-if="isNodePendingRestart(item)"
                  class="jm-pill jm-pill-amber"
                  :data-testid="`pending-restart-pill-${item.id}`"
                >
                  Pending Restart
                </span>
                <button
                  v-if="leiosExceptionPill(item)"
                  type="button"
                  class="jm-pill jm-pill-amber jm-pill-btn"
                  :data-testid="`leios-status-pill-${item.id}`"
                  @click="leiosNodeId = item.id"
                >
                  {{ leiosExceptionPill(item) }}
                </button>
                <button
                  v-if="item.scheduledRetirementEpoch != null"
                  type="button"
                  class="jm-pill jm-pill-rose jm-pill-btn"
                  :data-testid="`retiring-pill-${item.id}`"
                  @click="openCancelRetirementModal(item.id)"
                >
                  Retiring Ep <span class="jm-mono">{{ item.scheduledRetirementEpoch }}</span>
                </button>
              </div>
              <span
                v-else
                class="text-secondary"
              >—</span>
            </template>

            <template #cell(edit)="{ item }">
              <div class="d-flex align-items-center justify-content-end gap-2 flex-nowrap">
                <!-- Single visible primary row action -->
                <BButton
                  v-if="item.type !== 'relay'"
                  size="sm"
                  :variant="kesExceptionClass(item.kesExpireTimeSec ?? -1, item) ? 'outline-warning' : 'secondary'"
                  :data-testid="`rotate-kes-btn-${item.id}`"
                  @click="rotateKesKey(item.name)"
                >
                  <font-awesome-icon
                    :icon="['fas', 'key']"
                    aria-hidden="true"
                  />
                  Rotate KES
                </BButton>
                <BButton
                  v-else
                  size="sm"
                  variant="secondary"
                  :data-testid="`restart-node-btn-${item.id}`"
                  @click="restartNode(item.name)"
                >
                  <font-awesome-icon
                    :icon="['fas', 'power-off']"
                    aria-hidden="true"
                  />
                  Restart node
                </BButton>

                <!-- Grouped secondary operations overflow menu -->
                <BDropdown
                  size="sm"
                  variant="secondary"
                  no-caret
                  placement="bottom-end"
                  :toggle-aria-label="`More operations for ${item.name}`"
                  :data-testid="`node-actions-menu-${item.id}`"
                >
                  <template #button-content>
                    <font-awesome-icon
                      :icon="['fas', 'ellipsis-vertical']"
                      aria-hidden="true"
                    />
                    <span class="visually-hidden">More operations</span>
                  </template>
                  <BDropdownItem
                    v-if="item.type === 'core' || item.type === 'relay'"
                    :data-testid="`node-config-menu-item-${item.id}`"
                    @click="configModalNodeId = item.id"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'edit']"
                      aria-hidden="true"
                    />
                    Modify / Upgrade config
                  </BDropdownItem>
                  <BDropdownItem
                    v-if="item.type === 'core'"
                    @click="restartNode(item.name)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'power-off']"
                      aria-hidden="true"
                    />
                    Restart node
                  </BDropdownItem>
                  <BDropdownItem
                    v-if="item.type !== 'relay'"
                    @click="openPoolConfigModal(item.id)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'percent']"
                      aria-hidden="true"
                    />
                    Edit pool config
                  </BDropdownItem>
                  <BDropdownItem
                    v-if="item.type !== 'relay'"
                    @click="openMetadataModal(item.id)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'info-circle']"
                      aria-hidden="true"
                    />
                    Edit metadata
                  </BDropdownItem>
                  <BDropdownItem
                    v-if="item.type !== 'relay'"
                    @click="openRelaysModal(item.id)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'project-diagram']"
                      aria-hidden="true"
                    />
                    Edit relays
                  </BDropdownItem>
                  <BDropdownItem
                    v-if="item.type !== 'relay'"
                    @click="leiosNodeId = item.id"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'key']"
                      aria-hidden="true"
                    />
                    Leios keys
                  </BDropdownItem>
                  <BDropdownItem
                    v-if="item.type === 'core' && mp"
                    @click="addPool(item.id)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'plus-circle']"
                      aria-hidden="true"
                    />
                    Add stake pool
                  </BDropdownItem>
                  <BDropdownDivider v-if="item.type !== 'relay'" />
                  <BDropdownItem
                    v-if="item.type !== 'relay'"
                    link-class="jm-dropdown-danger"
                    @click="openRetireModal(item.id)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'skull']"
                      aria-hidden="true"
                    />
                    Retire stake pool
                  </BDropdownItem>
                  <BDropdownItem
                    v-if="item.type !== 'relay'"
                    :data-testid="`cancel-retirement-menu-item-${item.id}`"
                    @click="openCancelRetirementModal(item.id)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'ban']"
                      aria-hidden="true"
                    />
                    Cancel pool retirement
                  </BDropdownItem>
                </BDropdown>
              </div>
            </template>
          </BTable>
        </div>

        <div
          v-else
          class="jm-card jm-empty-state"
        >
          <div class="jm-empty-icon">
            <font-awesome-icon
              :icon="['fas', 'dice-d20']"
              aria-hidden="true"
            />
          </div>
          <h2 class="h6 mb-1">
            {{ displayNodes.length === 0 ? 'No nodes configured' : 'No matching nodes' }}
          </h2>
          <p class="small mb-3">
            {{ displayNodes.length === 0 ? 'Add your first Relay or Block Producer.' : 'Try adjusting your role filter or search query.' }}
          </p>
          <BButton
            v-if="displayNodes.length === 0"
            variant="primary"
            @click="poolParentId = null; showAddNodeWizard = true"
          >
            <font-awesome-icon
              :icon="['fas', 'plus']"
              aria-hidden="true"
            />
            Add node
          </BButton>
        </div>
      </template>
    </div>

    <AddNodeWizard
      v-if="showAddNodeWizard"
      :parent-id="poolParentId"
      @hide-add-node-wizard="showAddNodeWizard = false"
    />

    <BModal
      :model-value="leiosNodeId !== null"
      title="Leios key lifecycle"
      size="xl"
      no-footer
      @update:model-value="value => { if (!value) leiosNodeId = null }"
    >
      <LeiosKeyPanel
        v-if="leiosNodeId !== null"
        :node-id="leiosNodeId"
      />
    </BModal>

    <NodeConfigModal
      :node-id="configModalNodeId"
      @close="configModalNodeId = null"
    />

    <!-- Edit Color Modal -->
    <BModal
      v-model="showColorModal"
      title="Edit node color"
      ok-title="Save color"
      :no-close-on-backdrop="true"
      @ok.prevent="handleSaveColor"
    >
      <div class="mb-3">
        <div class="small text-secondary mb-2">
          Quick swatches
        </div>
        <div class="d-flex gap-2 flex-wrap">
          <button
            v-for="swatch in presetSwatches"
            :key="swatch"
            type="button"
            class="jm-preset-swatch"
            :class="{ selected: editColorForm.color.toLowerCase() === swatch.toLowerCase() }"
            :style="{ backgroundColor: swatch }"
            :aria-label="`Select color ${swatch}`"
            @click="editColorForm.color = swatch"
          />
        </div>
      </div>
      <BFormGroup
        label="Custom color"
        label-cols-md="3"
      >
        <div class="d-flex align-items-center gap-3">
          <BFormInput
            v-model="editColorForm.color"
            type="color"
            class="jm-color-picker-input"
          />
          <span class="jm-mono text-secondary">{{ editColorForm.color }}</span>
        </div>
      </BFormGroup>
    </BModal>

    <!-- Edit Pool Config Modal (inline spending-password step 3) -->
    <BModal
      v-model="showPoolConfigModal"
      :title="poolConfigStep === 1 ? 'Edit pool config' : poolConfigStep === 2 ? 'Review pool config' : 'Authorize pool update'"
      size="xl"
      :no-close-on-backdrop="true"
      :no-close-on-esc="poolChangeBusy"
      :no-header-close="poolChangeBusy"
      :no-footer="poolConfigStep === 3"
      :ok-title="poolConfigStep === 1 ? 'Review changes' : 'Save pool config'"
      :ok-disabled="poolConfigStep === 2 && nodeChainUnavailable(editPoolConfigForm.nodeId)"
      :cancel-title="poolConfigStep === 1 ? 'Cancel' : 'Back'"
      @ok.prevent="handleSavePoolConfig"
      @cancel.prevent="handleCancelPoolConfig"
      @hidden="resetInlinePoolAuth"
    >
      <div v-if="poolConfigStep === 1">
        <div class="mb-4">
          <h2 class="jm-sub-panel-title">
            Account configuration
          </h2>
          <BFormGroup
            label="Fees account"
            label-cols-md="3"
            class="mb-3"
          >
            <BFormSelect
              v-model="editPoolConfigForm.registrationFeesAccount"
              :options="feeAccountOptions"
              :state="editPoolConfigForm.registrationFeesAccount != null"
            >
              <template #first>
                <BFormSelectOption
                  :value="null"
                  disabled
                >
                  -- Please select --
                </BFormSelectOption>
              </template>
            </BFormSelect>
          </BFormGroup>
          <label class="d-block mb-2 small"><input
            v-model="replacePoolOwners"
            type="checkbox"
            class="me-2"
          >Replace the entire owner set with the selected accounts</label>
          <BFormGroup
            label="Owner (pledge) accounts"
            label-cols-md="3"
            class="mb-3"
          >
            <BFormSelect
              v-model="selectedPoolOwners"
              :options="stakingAccountOptions"
              :state="!replacePoolOwners || selectedPoolOwners.length > 0"
              :disabled="!replacePoolOwners"
              multiple
            />
          </BFormGroup>
          <label class="d-block mb-2 small"><input
            v-model="changePoolReward"
            type="checkbox"
            class="me-2"
          >Change the reward account</label>
          <BFormGroup
            label="Rewards account"
            label-cols-md="3"
          >
            <BFormSelect
              v-model="editPoolConfigForm.rewardsStakingAccount"
              :options="rewardsAccountOptions"
              :state="changePoolReward ? editPoolConfigForm.rewardsStakingAccount != null : null"
              :disabled="!changePoolReward"
            >
              <template #first>
                <BFormSelectOption
                  :value="null"
                  disabled
                >
                  -- Please select --
                </BFormSelectOption>
              </template>
            </BFormSelect>
          </BFormGroup>
        </div>

        <div class="jm-section-divider">
          <h2 class="jm-sub-panel-title">
            Pledge &amp; fees
          </h2>
          <BFormGroup
            label="Pledge (lovelace)"
            label-cols-md="3"
            class="mb-3"
          >
            <BFormInput
              v-model="editPoolConfigForm.poolPledge"
              placeholder="e.g. 250000000000"
              class="jm-mono"
            />
          </BFormGroup>
          <BFormGroup
            label="Cost (lovelace)"
            label-cols-md="3"
            class="mb-3"
          >
            <BFormInput
              v-model="editPoolConfigForm.poolCost"
              placeholder="e.g. 340000000"
              class="jm-mono"
            />
          </BFormGroup>
          <BFormGroup
            label="Margin"
            label-cols-md="3"
          >
            <div class="d-flex align-items-center gap-3">
              <BFormInput
                v-model="editPoolConfigForm.poolMargin"
                type="number"
                min="0.00"
                max="1.00"
                step="0.001"
                class="jm-mono"
              />
              <span class="small jm-text-cyan jm-mono">{{ (Number(editPoolConfigForm.poolMargin || 0) * 100).toFixed(2) }}%</span>
            </div>
          </BFormGroup>
        </div>
      </div>

      <div v-else-if="poolConfigStep === 2">
        <p class="mb-2">
          Target stake pool: <strong class="jm-mono">{{ nodes.find(node => node.id === editPoolConfigForm.nodeId)?.name }}</strong> (<span class="jm-mono">{{ editPoolConfigForm.nodeId }}</span>).
        </p>
        <p class="small text-secondary mb-3">
          Owner set: {{ replacePoolOwners ? selectedPoolOwners.join(', ') : 'preserve current owners' }}. Reward account: {{ changePoolReward ? editPoolConfigForm.rewardsStakingAccount : 'preserve current reward account' }}.
        </p>
        <div class="jm-table-wrapper">
          <table class="table table-sm mb-0">
            <tbody>
              <tr>
                <th style="width: 30%">
                  Pledge
                </th>
                <td class="jm-mono">
                  {{ editPoolConfigForm.poolPledge }}
                </td>
              </tr>
              <tr>
                <th>Fixed cost</th>
                <td class="jm-mono">
                  {{ editPoolConfigForm.poolCost }}
                </td>
              </tr>
              <tr>
                <th>Margin</th>
                <td class="jm-mono">
                  {{ (Number(editPoolConfigForm.poolMargin || 0) * 100).toFixed(2) }}%
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>

      <SpendingPasswordStep
        v-else-if="pendingPoolAuth"
        ref="poolAuthStepRef"
        :action-label="pendingPoolAuth.actionLabel"
        :target-label="pendingPoolAuth.targetLabel"
        summary-label="Certificate"
        :summary-value="pendingPoolAuth.summaryValue"
        summary-tone="cyan"
        :busy="poolChangeBusy"
        :error-message="poolAuthError"
        :error-kind="poolAuthErrorKind"
        cancel-label="Back"
        :inline="true"
        :show-header="false"
        @submit="submitInlinePoolAuth"
        @cancel="poolConfigStep = 2; resetInlinePoolAuth()"
        @clear-validation-error="clearPoolAuthValidationError"
      />
    </BModal>

    <!-- Edit Metadata Modal (inline spending-password step 2) -->
    <BModal
      v-model="showMetadataModal"
      :title="metadataStep === 1 ? 'Edit metadata' : 'Authorize metadata update'"
      size="xl"
      :no-close-on-backdrop="true"
      :no-close-on-esc="poolChangeBusy"
      :no-header-close="poolChangeBusy"
      :no-footer="metadataStep === 2"
      ok-title="Save metadata"
      :ok-disabled="metadataLoading || nodeChainUnavailable(editMetadataForm.nodeId)"
      @ok.prevent="handleSaveMetadata"
      @hidden="resetInlinePoolAuth(); metadataStep = 1"
    >
      <template v-if="metadataStep === 1">
        <div
          v-if="metadataLoading"
          class="alert alert-info py-2 small mb-3"
          role="status"
        >
          Loading current stake pool metadata…
        </div>
        <div
          v-else-if="metadataLoadFailed"
          class="alert alert-warning py-2 small mb-3"
          role="alert"
        >
          Unable to load existing stake pool metadata. Submitting will replace any unshown extended metadata fields.
        </div>
        <BFormGroup
          label="Fees account"
          class="mb-3"
        >
          <BFormSelect
            v-model="poolChangeFeeAccount"
            :options="feeAccountOptions"
            :state="poolChangeFeeAccount != null"
          >
            <template #first>
              <BFormSelectOption
                :value="null"
                disabled
              >
                -- Please select --
              </BFormSelectOption>
            </template>
          </BFormSelect>
        </BFormGroup>
        <div class="jm-section-divider mb-4">
          <h2 class="jm-sub-panel-title">
            Primary (required)
          </h2>
          <BFormGroup
            label="Ticker"
            label-cols-md="2"
            class="mb-2"
          >
            <BFormInput
              v-model="editMetadataForm.ticker"
              placeholder="e.g. TICKR"
              maxlength="5"
              class="jm-mono"
            />
          </BFormGroup>
          <BFormGroup
            label="Name"
            label-cols-md="2"
            class="mb-2"
          >
            <BFormInput
              v-model="editMetadataForm.name"
              placeholder="e.g. My Awesome Pool"
              maxlength="50"
            />
          </BFormGroup>
          <BFormGroup
            label="Description"
            label-cols-md="2"
            class="mb-2"
          >
            <BFormInput
              v-model="editMetadataForm.description"
              placeholder="Pool description"
              maxlength="255"
            />
          </BFormGroup>
          <BFormGroup
            label="Homepage"
            label-cols-md="2"
          >
            <BFormInput
              v-model="editMetadataForm.homepage"
              placeholder="e.g. https://mypool.com"
              class="jm-mono"
            />
          </BFormGroup>
        </div>

        <div class="jm-section-divider">
          <h2 class="jm-sub-panel-title">
            Extended (optional)
          </h2>
          <BFormGroup
            label="Location"
            label-cols-md="2"
            class="mb-2"
          >
            <BFormInput
              v-model="editMetadataForm.location"
              placeholder="e.g. United States"
            />
          </BFormGroup>
          <BFormGroup
            label="Twitter"
            label-cols-md="2"
          >
            <BFormInput
              v-model="editMetadataForm.twitter"
              placeholder="e.g. mypool"
            />
          </BFormGroup>
        </div>
      </template>

      <SpendingPasswordStep
        v-else-if="pendingPoolAuth"
        ref="poolAuthStepRef"
        :action-label="pendingPoolAuth.actionLabel"
        :target-label="pendingPoolAuth.targetLabel"
        summary-label="Certificate"
        :summary-value="pendingPoolAuth.summaryValue"
        summary-tone="cyan"
        :busy="poolChangeBusy"
        :error-message="poolAuthError"
        :error-kind="poolAuthErrorKind"
        cancel-label="Back"
        :inline="true"
        :show-header="false"
        @submit="submitInlinePoolAuth"
        @cancel="metadataStep = 1; resetInlinePoolAuth()"
        @clear-validation-error="clearPoolAuthValidationError"
      />
    </BModal>

    <!-- Edit Relays Modal (inline spending-password step 3) -->
    <BModal
      v-model="showRelaysModal"
      :title="relaysStep === 1 ? 'Edit relays' : relaysStep === 2 ? 'Review relays' : 'Authorize relay update'"
      size="lg"
      :no-close-on-backdrop="true"
      :no-close-on-esc="poolChangeBusy"
      :no-header-close="poolChangeBusy"
      :no-footer="relaysStep === 3"
      :ok-title="relaysStep === 1 ? 'Review relays' : 'Save relays'"
      :ok-disabled="relaysStep === 2 && nodeChainUnavailable(editRelaysForm.nodeId)"
      :cancel-title="relaysStep === 1 ? 'Cancel' : 'Back'"
      @ok.prevent="handleSaveRelays"
      @cancel.prevent="handleCancelRelays"
      @hidden="resetInlinePoolAuth(); relaysStep = 1"
    >
      <template v-if="relaysStep !== 3">
        <BFormGroup
          label="Fees account"
          class="mb-3"
        >
          <BFormSelect
            v-model="poolChangeFeeAccount"
            :options="feeAccountOptions"
            :state="poolChangeFeeAccount != null"
          >
            <template #first>
              <BFormSelectOption
                :value="null"
                disabled
              >
                -- Please select --
              </BFormSelectOption>
            </template>
          </BFormSelect>
        </BFormGroup>

        <div v-if="relaysStep === 1">
          <div
            v-for="(relay, index) in editRelaysForm.relays"
            :key="index"
            class="jm-sub-panel mb-3"
          >
            <div class="d-flex justify-content-between align-items-center mb-2">
              <span class="small fw-semibold jm-text-indigo">Relay {{ index + 1 }}</span>
              <BButton
                variant="outline-danger"
                size="sm"
                aria-label="Remove relay"
                @click="editRelaysForm.relays.splice(index, 1)"
              >
                <font-awesome-icon
                  :icon="['fas', 'times']"
                  aria-hidden="true"
                />
              </BButton>
            </div>
            <BFormGroup
              label="Address"
              label-cols-md="2"
              class="mb-2"
            >
              <BFormInput
                v-model="relay.addr"
                placeholder="IPv4, IPv6, or DNS (e.g. relay1.mypool.com)"
                class="jm-mono"
              />
            </BFormGroup>
            <BFormGroup label-cols-md="2">
              <template #label>
                <span>Port</span>
                <span
                  v-b-tooltip.hover.top="'Use 1–65535 for IPv4/IPv6/DNS, or 0 for DNS SRV (multi-host) relays.'"
                  class="jm-help-tip"
                  tabindex="0"
                  role="img"
                  aria-label="Use 1 to 65535 for IPv4, IPv6, or DNS, or 0 for DNS SRV relays"
                >
                  <font-awesome-icon
                    :icon="['fas', 'circle-question']"
                    aria-hidden="true"
                  />
                </span>
              </template>
              <BFormInput
                v-model="relay.port"
                type="number"
                min="0"
                max="65535"
                placeholder="3001 (or 0 for DNS SRV)"
                class="jm-mono"
              />
            </BFormGroup>
          </div>
          <BButton
            variant="secondary"
            size="sm"
            @click="editRelaysForm.relays.push({ addr: '', port: 3001 })"
          >
            <font-awesome-icon
              :icon="['fas', 'plus']"
              aria-hidden="true"
            />
            Add relay
          </BButton>
        </div>

        <div v-else>
          <div
            v-if="editRelaysForm.relays.length > 0"
            class="jm-table-wrapper"
          >
            <table class="table table-sm mb-0">
              <thead>
                <tr>
                  <th>Address</th>
                  <th class="text-end">
                    Port
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="(relay, idx) in editRelaysForm.relays"
                  :key="idx"
                >
                  <td class="jm-mono">
                    {{ relay.addr }}
                  </td>
                  <td class="jm-mono text-end">
                    {{ relay.port }}
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
          <p
            v-else
            class="text-secondary"
          >
            No relays configured.
          </p>
          <div
            class="alert alert-warning d-flex flex-wrap align-items-center justify-content-between gap-2 mt-3 mb-0"
            role="status"
            data-testid="relays-topology-drift-notice"
          >
            <div class="small">
              Updating on-chain relays does not rewrite <span class="jm-mono">topology.json</span> on your Block Producer host. Sync <span class="jm-mono">localRoots</span> on Topology after saving.
            </div>
            <RouterLink
              :to="{ path: '/topology', query: { nodeId: String(editRelaysTargetCoreId) } }"
              class="btn btn-sm btn-secondary"
              @click="showRelaysModal = false"
            >
              Open topology
            </RouterLink>
          </div>
        </div>
      </template>

      <SpendingPasswordStep
        v-else-if="pendingPoolAuth"
        ref="poolAuthStepRef"
        :action-label="pendingPoolAuth.actionLabel"
        :target-label="pendingPoolAuth.targetLabel"
        summary-label="Certificate"
        :summary-value="pendingPoolAuth.summaryValue"
        summary-tone="cyan"
        :busy="poolChangeBusy"
        :error-message="poolAuthError"
        :error-kind="poolAuthErrorKind"
        cancel-label="Back"
        :inline="true"
        :show-header="false"
        @submit="submitInlinePoolAuth"
        @cancel="relaysStep = 2; resetInlinePoolAuth()"
        @clear-validation-error="clearPoolAuthValidationError"
      />
    </BModal>

    <!-- Retire Stake Pool Modal (inline spending-password step 2) -->
    <BModal
      v-model="showRetireModal"
      :title="retireStep === 1 ? 'Retire stake pool' : 'Authorize pool retirement'"
      :no-close-on-backdrop="true"
      no-footer
      :no-close-on-esc="retirementBusy"
      :no-header-close="retirementBusy"
      @hidden="resetRetireAuth"
    >
      <template v-if="retireStep === 1">
        <div
          class="alert alert-danger d-flex align-items-center gap-2 mb-3"
          role="alert"
        >
          <font-awesome-icon
            :icon="['fas', 'exclamation-triangle']"
            aria-hidden="true"
          />
          <span>This action schedules permanent retirement for your Stake Pool.</span>
        </div>
        <p class="mb-3">
          Target stake pool: <strong class="jm-mono">{{ nodes.find(node => node.id === retirePoolForm.id)?.name }}</strong> (<span class="jm-mono">{{ retirePoolForm.id }}</span>).
        </p>
        <BFormGroup
          label="Fees account"
          label-cols-md="4"
          class="mb-3"
        >
          <BFormSelect
            v-model="retirePoolForm.retireFeesAccount"
            :options="retireFeeAccountOptions"
            :state="retirePoolForm.retireFeesAccount !== null"
          >
            <template #first>
              <BFormSelectOption
                :value="null"
                disabled
              >
                -- Please select --
              </BFormSelectOption>
            </template>
          </BFormSelect>
        </BFormGroup>
        <BFormGroup
          label-cols-md="4"
          class="mb-3"
        >
          <template #label>
            <span>Retire in epoch</span>
            <span
              v-if="liveEpoch != null"
              v-b-tooltip.hover.top="`Current live epoch: ${liveEpoch}`"
              class="jm-help-tip"
              tabindex="0"
              role="img"
              :aria-label="`Current live epoch: ${liveEpoch}`"
            >
              <font-awesome-icon
                :icon="['fas', 'circle-question']"
                aria-hidden="true"
              />
            </span>
          </template>
          <BFormInput
            v-model="retirePoolForm.retireEpoch"
            type="number"
            :placeholder="liveEpoch != null ? `e.g. ${liveEpoch + 2}` : 'Retirement epoch'"
            class="jm-mono"
            :state="String(retirePoolForm.retireEpoch).trim() === '' ? null : /^[1-9]\d*$/.test(String(retirePoolForm.retireEpoch).trim())"
          />
        </BFormGroup>
        <p
          v-if="retirementError"
          class="jm-text-rose small mb-3"
        >
          {{ retirementError }}
        </p>
        <div class="d-flex justify-content-end gap-2">
          <BButton
            variant="secondary"
            :disabled="retirementBusy"
            @click="showRetireModal = false"
          >
            Cancel
          </BButton>
          <BButton
            variant="danger"
            :disabled="retirementBusy || nodeChainUnavailable(retirePoolForm.id)"
            @click="beginInlineRetirement"
          >
            Retire stake pool
          </BButton>
        </div>
      </template>

      <SpendingPasswordStep
        v-else-if="pendingRetirement"
        ref="retireAuthStepRef"
        action-label="Retire stake pool"
        :target-label="formatNodeTarget(pendingRetirement.nodeId)"
        summary-label="Retirement"
        :summary-value="pendingRetirementSummary"
        summary-tone="rose"
        :busy="retirementBusy"
        :error-message="retireAuthError"
        :error-kind="retireAuthErrorKind"
        cancel-label="Back"
        :inline="true"
        :show-header="false"
        @submit="submitInlineRetirement"
        @cancel="retireStep = 1; resetRetireAuthOnly()"
        @clear-validation-error="clearRetireAuthValidationError"
      />
    </BModal>

    <!-- Cancel Pool Retirement Modal -->
    <BModal
      v-model="showCancelRetireModal"
      :title="cancelRetireStep === 1 ? 'Cancel pool retirement' : 'Authorize retirement cancellation'"
      :no-close-on-backdrop="true"
      no-footer
      :no-close-on-esc="cancelRetirementBusy"
      :no-header-close="cancelRetirementBusy"
      @hidden="resetCancelRetireAuth"
    >
      <template v-if="cancelRetireStep === 1">
        <p class="mb-3">
          Target stake pool: <strong class="jm-mono">{{ nodes.find(node => node.id === cancelRetireForm.id)?.name }}</strong>
          <span
            v-if="nodes.find(node => node.id === cancelRetireForm.id)?.scheduledRetirementEpoch != null"
            class="jm-pill jm-pill-rose ms-2"
          >
            Retiring Ep <span class="jm-mono">{{ nodes.find(node => node.id === cancelRetireForm.id)?.scheduledRetirementEpoch }}</span>
          </span>
        </p>
        <BFormGroup
          label="Fees account"
          label-cols-md="4"
          class="mb-3"
        >
          <BFormSelect
            v-model="cancelRetireForm.feesAccount"
            :options="retireFeeAccountOptions"
            :state="cancelRetireForm.feesAccount !== null"
            data-testid="cancel-retire-fee-select"
          >
            <template #first>
              <BFormSelectOption
                :value="null"
                disabled
              >
                -- Please select --
              </BFormSelectOption>
            </template>
          </BFormSelect>
        </BFormGroup>
        <p
          v-if="cancelRetirementError"
          class="jm-text-rose small mb-3"
        >
          {{ cancelRetirementError }}
        </p>
        <div class="d-flex justify-content-end gap-2">
          <BButton
            variant="secondary"
            :disabled="cancelRetirementBusy"
            @click="showCancelRetireModal = false"
          >
            Close
          </BButton>
          <BButton
            variant="primary"
            :disabled="cancelRetirementBusy || cancelRetireForm.feesAccount === null"
            data-testid="cancel-retire-continue-btn"
            @click="beginInlineCancelRetirement"
          >
            Cancel pool retirement
          </BButton>
        </div>
      </template>

      <SpendingPasswordStep
        v-else-if="pendingCancelRetirement"
        ref="cancelRetireAuthStepRef"
        action-label="Cancel pool retirement"
        :target-label="formatNodeTarget(pendingCancelRetirement.nodeId)"
        summary-label="Retirement"
        :summary-value="pendingCancelRetirementSummary"
        summary-tone="amber"
        :busy="cancelRetirementBusy"
        :error-message="cancelRetireAuthError"
        :error-kind="cancelRetireAuthErrorKind"
        cancel-label="Back"
        :inline="true"
        :show-header="false"
        @submit="submitInlineCancelRetirement"
        @cancel="cancelRetireStep = 1; resetCancelRetireAuthOnly()"
        @clear-validation-error="clearCancelRetireAuthValidationError"
      />
    </BModal>

    <!-- Governance Vote Modal -->
    <GovernanceVoteModal v-model="showGovernanceVoteModal" />
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted, onUnmounted, watch } from 'vue'
import { RouterLink } from 'vue-router'
import { storeToRefs } from 'pinia'
import moment from 'moment-timezone'
import {
  BButton,
  BDropdown,
  BDropdownDivider,
  BDropdownItem,
  BTable,
  BModal,
  BFormGroup,
  BFormInput,
  BFormSelect,
  BFormSelectOption
} from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import {
  classifyAuthorizationError,
  useSpendingPasswordModalStore,
  type SpendingPasswordErrorKind
} from '@/stores/spendingPasswordModal'
import { useQueryState } from '@/composables/useQueryState'
import { generateUUID } from '@/utils/filters'
import { buildPoolRelayPayload } from '@/utils/topology'
import type { DisplayNode, PoolRegistrationResult, PoolRetirementResult } from '@/types'
import LeiosKeyPanel from '@/components/LeiosKeyPanel.vue'
import NodeConfigModal from '@/components/NodeConfigModal.vue'
import AddNodeWizard from '@/components/AddNodeWizard.vue'
import GovernanceVoteModal from '@/components/GovernanceVoteModal.vue'
import SpendingPasswordStep from '@/components/SpendingPasswordStep.vue'

interface Relay {
  addr: string
  port: number
}

const store = useJorManagerStore()
const { displayNodes, liveEpoch, mp, nodes, nodesLoading } = storeToRefs(store)
const modalStore = useSpendingPasswordModalStore()

const showAddNodeWizard = ref(false)
const poolParentId = ref<number | null>(null)
const leiosNodeId = ref<number | null>(null)
const configModalNodeId = ref<number | null>(null)

// URL-persisted filter state
const roleFilter = useQueryState<'all' | 'core' | 'pool' | 'relay'>('role', {
  defaultValue: 'all',
  parse: (raw) => (raw === 'core' || raw === 'pool' || raw === 'relay' ? raw : 'all')
})
const searchQuery = useQueryState<string>('q', {
  defaultValue: ''
})

const presetSwatches = ['#38bdf8', '#818cf8', '#a855f7', '#10b981', '#f59e0b', '#f43f5e', '#ec4899', '#14b8a6']

// Modal visibility
const showColorModal = ref(false)
const showPoolConfigModal = ref(false)
const showMetadataModal = ref(false)
const showRelaysModal = ref(false)
const showRetireModal = ref(false)
const showCancelRetireModal = ref(false)
const cancelRetireStep = ref<1 | 2>(1)
const cancelRetireAuthStepRef = ref<InstanceType<typeof SpendingPasswordStep> | null>(null)
const cancelRetireForm = ref({
  id: -1,
  feesAccount: null as number | null
})
const cancelRetirementBusy = ref(false)
const cancelRetirementError = ref('')
type CancelRetirementRequest = { requestId: string; nodeId: number; feePayerAccountId: number; keyId: null; action: 'cancel' }
const pendingCancelRetirement = ref<CancelRetirementRequest | null>(null)
const pendingCancelRetirementSummary = ref('')
const cancelRetireAuthError = ref<string | null>(null)
const cancelRetireAuthErrorKind = ref<SpendingPasswordErrorKind | null>(null)
let cancelRetirementRequestId = generateUUID()
watch(cancelRetireForm, () => { cancelRetirementRequestId = generateUUID() }, { deep: true, flush: 'sync' })
const showGovernanceVoteModal = ref(false)

const poolConfigStep = ref<1 | 2 | 3>(1)
const metadataStep = ref<1 | 2>(1)
const relaysStep = ref<1 | 2 | 3>(1)
const retireStep = ref<1 | 2>(1)

// Inline auth step state for pool change modals
const poolAuthStepRef = ref<InstanceType<typeof SpendingPasswordStep> | null>(null)
const retireAuthStepRef = ref<InstanceType<typeof SpendingPasswordStep> | null>(null)

// Form data
const editColorForm = ref({ nodeId: 0, color: '#38bdf8' })
const editPoolConfigForm = ref({
  nodeId: 0,
  registrationFeesAccount: null as number | null,
  ownerStakingAccount: null as number | null,
  rewardsStakingAccount: null as number | null,
  poolPledge: 0 as number | string,
  poolCost: 340 as number | string,
  poolMargin: 0.03 as number | string
})
const editMetadataForm = ref({
  nodeId: 0,
  ticker: '',
  name: '',
  description: '',
  homepage: '',
  location: '',
  twitter: ''
})
type LoadedMetadata = {
  nodeId: number
  metadata: { ticker?: string; name?: string; description?: string; homepage?: string }
  extendedMetadata?: {
    'telegram-admin-handle'?: string[]; telegramAdminHandle?: string[]
    'adapools-verify'?: string; adapoolsVerify?: string
    info?: {
      url_png_icon_64x64?: string; urlPngIcon64x64?: string
      url_png_logo?: string; urlPngLogo?: string
      location?: string; rss?: string
      social?: {
        twitter_handle?: string; twitterHandle?: string
        telegram_handle?: string; telegramHandle?: string
        facebook_handle?: string; facebookHandle?: string
        youtube_handle?: string; youtubeHandle?: string
        twitch_handle?: string; twitchHandle?: string
        discord_handle?: string; discordHandle?: string
        github_handle?: string; githubHandle?: string
      }
      company?: {
        name?: string; addr?: string; city?: string; country?: string
        company_id?: string; companyId?: string
        vat_id?: string; vatId?: string
      }
      about?: { me?: string; server?: string; company?: string }
    }
  }
}
let loadedMetadata: LoadedMetadata | null = null
const metadataLoading = ref(false)
const metadataLoadFailed = ref(false)
const editRelaysForm = ref({
  nodeId: 0,
  relays: [] as Relay[]
})
type PoolChangeRequest = { requestId: string; nodeId: number; feePayerAccountId: number; action: 'update'; keyId: null; changes: Record<string, unknown>; metadata?: unknown }
interface PendingPoolAuth {
  request: PoolChangeRequest
  actionLabel: string
  targetLabel: string
  summaryValue: string
}

const replacePoolOwners = ref(false)
const selectedPoolOwners = ref<number[]>([])
const changePoolReward = ref(false)
const poolChangeFeeAccount = ref<number | null>(null)
const poolChangeBusy = ref(false)
const pendingPoolAuth = ref<PendingPoolAuth | null>(null)
const poolAuthError = ref<string | null>(null)
const poolAuthErrorKind = ref<SpendingPasswordErrorKind | null>(null)

const retirementBusy = ref(false)
const retirementError = ref('')
type RetirementRequest = { requestId: string; nodeId: number; feePayerAccountId: number; retireEpoch: string }
const pendingRetirement = ref<RetirementRequest | null>(null)
const pendingRetirementSummary = ref('')
const retireAuthError = ref<string | null>(null)
const retireAuthErrorKind = ref<SpendingPasswordErrorKind | null>(null)

let poolRequestId = generateUUID()
let retirementRequestId = generateUUID()
watch([editPoolConfigForm, editMetadataForm, editRelaysForm, replacePoolOwners, selectedPoolOwners, changePoolReward, poolChangeFeeAccount],
  () => { poolRequestId = generateUUID() }, { deep: true, flush: 'sync' })

function resetInlinePoolAuth() {
  pendingPoolAuth.value = null
  poolAuthError.value = null
  poolAuthErrorKind.value = null
}

function clearPoolAuthValidationError() {
  if (poolAuthErrorKind.value === 'validation') {
    poolAuthError.value = null
    poolAuthErrorKind.value = null
  }
}

function resetRetireAuthOnly() {
  pendingRetirement.value = null
  pendingRetirementSummary.value = ''
  retireAuthError.value = null
  retireAuthErrorKind.value = null
}

function resetRetireAuth() {
  retireStep.value = 1
  resetRetireAuthOnly()
}

function clearRetireAuthValidationError() {
  if (retireAuthErrorKind.value === 'validation') {
    retireAuthError.value = null
    retireAuthErrorKind.value = null
  }
}

function nodeChainUnavailable(_nodeId: number) {
  return !store.connected
}

function formatNodeTarget(nodeId: number): string {
  const node = nodes.value.find((n) => n.id === nodeId)
  if (!node) return `Node #${nodeId}`
  return node.poolId ? `${node.name} (${truncatePoolId(node.poolId)})` : node.name
}

function feePayerLabel(accountId: number, options: Array<{ value: string | number; text: string }>): string {
  return options.find(opt => Number(opt.value) === accountId)?.text || `Account #${accountId}`
}

function prepareInlinePoolChange(
  nodeId: number,
  feePayerAccountId: number | null,
  changes: Record<string, unknown>,
  metadata?: unknown
): boolean {
  if (feePayerAccountId == null || poolChangeBusy.value) {
    store.toastError = { title: 'Pool update', message: 'Select a fee payer account.' }
    return false
  }
  if (nodeChainUnavailable(nodeId)) return false
  const data: PoolChangeRequest = JSON.parse(JSON.stringify({ requestId: poolRequestId, nodeId, feePayerAccountId, action: 'update', keyId: null, changes, metadata }))
  const payerText = feePayerLabel(feePayerAccountId, feeAccountOptions.value)
  let actionLabel = 'Save pool config'
  let summaryValue = ''
  if (metadata !== undefined) {
    actionLabel = 'Save metadata'
    const meta = metadata as { ticker?: string; name?: string }
    summaryValue = `Ticker ${meta.ticker || '—'} ("${meta.name || '—'}"), fee payer ${payerText}`
  } else if ('relays' in changes) {
    actionLabel = 'Save relays'
    const relayCount = Array.isArray(changes.relays) ? changes.relays.length : 0
    summaryValue = `${relayCount} relay endpoint${relayCount === 1 ? '' : 's'}, fee payer ${payerText}`
  } else {
    const marginPct = typeof changes.margin === 'string' || typeof changes.margin === 'number'
      ? `${(Number(changes.margin) * 100).toFixed(2)}%`
      : '—'
    summaryValue = `Pledge ${changes.pledge ?? 0} lovelace, cost ${changes.cost ?? 0}, margin ${marginPct}, fee payer ${payerText}`
  }
  poolAuthError.value = null
  poolAuthErrorKind.value = null
  pendingPoolAuth.value = {
    request: data,
    actionLabel,
    targetLabel: formatNodeTarget(nodeId),
    summaryValue
  }
  return true
}

async function submitInlinePoolAuth(rawPassword: string) {
  if (!pendingPoolAuth.value || poolChangeBusy.value) return
  if (rawPassword.trim().length === 0) {
    poolAuthErrorKind.value = 'validation'
    poolAuthError.value = 'Enter your spending password to continue.'
    poolAuthStepRef.value?.focusInput()
    return
  }

  const request = pendingPoolAuth.value.request
  if (!(showPoolConfigModal.value || showRelaysModal.value || showMetadataModal.value) || request.requestId !== poolRequestId || nodeChainUnavailable(request.nodeId)) {
    poolAuthErrorKind.value = 'server'
    poolAuthError.value = 'Pool update state changed; go back to review and submit again.'
    return
  }

  poolChangeBusy.value = true
  poolAuthError.value = null
  poolAuthErrorKind.value = null
  try {
    const result = await store.socketRequest<PoolRegistrationResult>(
      '/jormanager/leios/registration/submit',
      'leios_registration_submitted',
      { ...request, spendingPassword: rawPassword }
    )
    if (result.requestId !== request.requestId || result.nodeId !== request.nodeId || result.action !== 'update') {
      throw new Error('Submission target does not match')
    }
    if (!['submitted', 'confirmed'].includes(result.state)) {
      throw new Error(`Transaction outcome: ${result.state}`)
    }
    if (poolRequestId === request.requestId) {
      showPoolConfigModal.value = false
      showRelaysModal.value = false
      showMetadataModal.value = false
      poolConfigStep.value = 1
      metadataStep.value = 1
      relaysStep.value = 1
      resetInlinePoolAuth()
      poolRequestId = generateUUID()
    }
    store.requestNodes()
    store.toastSuccess = { title: 'Pool update submitted', message: result.txId }
  } catch (error) {
    const classified = classifyAuthorizationError(error, '')
    poolAuthErrorKind.value = classified.kind
    poolAuthError.value = classified.message
    store.toastError = { title: 'Pool update failed', message: error instanceof Error ? error.message : String(error) }
    poolAuthStepRef.value?.focusInput()
  } finally {
    poolChangeBusy.value = false
  }
}

const retirePoolForm = ref({
  id: 0,
  retireFeesAccount: null as number | null,
  retireEpoch: 0 as number | string
})
watch(retirePoolForm, () => { retirementRequestId = generateUUID() }, { deep: true, flush: 'sync' })

// Select options
const feeAccountOptions = computed(() => store.registrationFeesSelectOptions())
const retireFeeAccountOptions = computed(() => store.reregistrationFeesSelectOptions())
const stakingAccountOptions = computed(() => store.stakingSelectOptions())
const rewardsAccountOptions = computed(() => store.rewardsSelectOptions())

const hasCoreNodes = computed(() => {
  return nodes.value.some((node) => node.type !== 'relay' && !node.isDeleted)
})

const roleFilters = computed(() => {
  const all = displayNodes.value
  return [
    { value: 'all' as const, label: 'All', count: all.length },
    { value: 'core' as const, label: 'Block Producers', count: all.filter(n => n.type === 'core').length },
    { value: 'pool' as const, label: 'Stake Pools', count: all.filter(n => n.type === 'pool').length },
    { value: 'relay' as const, label: 'Relays', count: all.filter(n => n.type === 'relay').length }
  ]
})

const filteredNodes = computed(() => {
  const list = displayNodes.value
  const query = searchQuery.value.trim().toLowerCase()
  return list.filter(item => {
    const matchRole = roleFilter.value === 'all' || item.type === roleFilter.value
    const matchQuery = !query || [item.name, item.host, item.poolId].some(v => String(v || '').toLowerCase().includes(query))
    return matchRole && matchQuery
  })
})

const fields = [
  { key: 'name', label: 'Node / Pool ID', sortable: true },
  { key: 'type', label: 'Role', sortable: true },
  { key: 'host', label: 'Host', sortable: true },
  { key: 'kesExpireTimeSec', label: 'KES Expiry' },
  { key: 'edit', label: 'Actions', thClass: 'text-end', tdClass: 'text-end' }
]

function truncatePoolId(poolId?: string | null): string {
  if (!poolId || poolId.length < 18) return poolId || ''
  return `${poolId.slice(0, 10)}…${poolId.slice(-5)}`
}

function formatKesExpiry(timestamp: number): string {
  const date = moment.unix(timestamp)
  return `${date.format('YYYY-MM-DD h:mma UTCZ')} (${date.fromNow()})`
}

function liveKesDaysForNodeName(nodeName: string): number | undefined {
  if (store.nodeRemainingKESPeriods[nodeName] !== undefined) {
    return store.nodeRemainingKESPeriods[nodeName] * 1.5
  }
  const idx = store.remainingKESSeriesCategories.indexOf(nodeName)
  if (idx >= 0) {
    const low = store.remainingKESSeries[0]?.data[idx] ?? 0
    const ok = store.remainingKESSeries[1]?.data[idx] ?? 0
    const good = store.remainingKESSeries[2]?.data[idx] ?? 0
    return low + ok + good
  }
  return undefined
}

function resolveLiveKesDays(item: DisplayNode): number | undefined {
  const direct = liveKesDaysForNodeName(item.name)
  if (direct !== undefined) return direct
  const rawNode = nodes.value.find((n) => n.id === item.id)
  if (rawNode?.type === 'pool' && rawNode.parentId != null) {
    const parentNode = nodes.value.find((n) => n.id === rawNode.parentId)
    if (parentNode) {
      return liveKesDaysForNodeName(parentNode.name)
    }
  }
  return undefined
}

function isKesPendingRestart(item: DisplayNode): boolean {
  const rawNode = nodes.value.find((n) => n.id === item.id)
  if (item.kesPendingRestart === true || rawNode?.kesPendingRestart === true) {
    return true
  }
  if (rawNode?.type === 'core') {
    const hasPendingChild = nodes.value.some(
      n => !n.isDeleted && n.parentId === rawNode.id && n.kesPendingRestart === true
    )
    if (hasPendingChild) return true
  }
  const expireSec = item.kesExpireTimeSec ?? rawNode?.kesExpireTimeSec
  if (typeof expireSec === 'number' && expireSec > 0) {
    const liveDays = resolveLiveKesDays(item)
    if (liveDays !== undefined) {
      const dbDaysLeft = (expireSec - Math.floor(Date.now() / 1000)) / 86400
      if (dbDaysLeft - liveDays > 2.25) {
        return true
      }
    }
  }
  return false
}

function isLeiosPendingRestart(item: DisplayNode): boolean {
  const rawNode = nodes.value.find((n) => n.id === item.id)
  if (item.leiosPendingRestart === true || rawNode?.leiosPendingRestart === true) {
    return true
  }
  if (rawNode?.type === 'core') {
    return nodes.value.some(
      n => !n.isDeleted && n.parentId === rawNode.id && n.leiosPendingRestart === true
    )
  }
  return false
}

function isConfigPendingRestart(item: DisplayNode): boolean {
  const rawNode = nodes.value.find((n) => n.id === item.id)
  if (item.configPendingRestart === true || rawNode?.configPendingRestart === true) {
    return true
  }
  if (rawNode?.type === 'core') {
    return nodes.value.some(
      n => !n.isDeleted && n.parentId === rawNode.id && n.configPendingRestart === true
    )
  }
  if (rawNode?.type === 'pool' && rawNode.parentId != null) {
    const parent = nodes.value.find(n => n.id === rawNode.parentId && !n.isDeleted)
    if (parent?.configPendingRestart === true) return true
  }
  return false
}

function isNodePendingRestart(item: DisplayNode): boolean {
  return isKesPendingRestart(item) || isLeiosPendingRestart(item) || isConfigPendingRestart(item)
}

function leiosExceptionPill(item: DisplayNode): string | null {
  const rawNode = nodes.value.find((n) => n.id === item.id)
  const status = item.leiosKeyStatus ?? rawNode?.leiosKeyStatus
  switch (status) {
    case 'missing': return 'Leios: Setup needed'
    case 'prepared': return 'Leios: Install key'
    case 'unregistered': return 'Leios: Register key'
    case 'rotation_pending': return 'Leios: Rotating'
    default: return null
  }
}

/**
 * Exception-only KES badge class: returns null when healthy (> 20d and no pending restart).
 */
function kesExceptionClass(timestamp: number, item?: DisplayNode): string | null {
  if (timestamp <= -1) return null
  if (item && isKesPendingRestart(item)) return 'jm-pill-amber'
  const dbDaysLeft = (timestamp - Math.floor(Date.now() / 1000)) / 86400
  const liveDays = item ? resolveLiveKesDays(item) : undefined
  const daysLeft = liveDays !== undefined ? Math.min(dbDaysLeft, liveDays) : dbDaysLeft
  if (daysLeft <= 5) return 'jm-pill-rose'
  if (daysLeft <= 20) return 'jm-pill-amber'
  return null
}

function openColorModal(nodeId: number, currentColor: string) {
  editColorForm.value = { nodeId, color: currentColor }
  showColorModal.value = true
}

function handleSaveColor() {
  store.updateNodeColor({ id: editColorForm.value.nodeId, color: editColorForm.value.color })
  showColorModal.value = false
}

function openPoolConfigModal(nodeId: number) {
  const node = nodes.value.find((n) => n.id === nodeId)
  if (node) {
    editPoolConfigForm.value = {
      nodeId,
      registrationFeesAccount:
        node.registrationFeesAccountId != null && node.registrationFeesAccountId > 0 ? node.registrationFeesAccountId : null,
      ownerStakingAccount:
        node.ownerStakingAccountId != null && node.ownerStakingAccountId > 0 ? node.ownerStakingAccountId : null,
      rewardsStakingAccount:
        node.rewardsStakingAccountId != null && node.rewardsStakingAccountId > 0 ? node.rewardsStakingAccountId : null,
      poolPledge: node.poolPledge ?? 0,
      poolCost: node.poolCost ?? 0,
      poolMargin: node.poolMargin ?? 0
    }
  }
  poolConfigStep.value = 1
  replacePoolOwners.value = false
  selectedPoolOwners.value = []
  changePoolReward.value = false
  resetInlinePoolAuth()
  showPoolConfigModal.value = true
}

function handleSavePoolConfig() {
  const pledge = String(editPoolConfigForm.value.poolPledge).trim()
  const cost = String(editPoolConfigForm.value.poolCost).trim()
  const margin = String(editPoolConfigForm.value.poolMargin).trim()
  if (!/^(0|[1-9]\d*)$/.test(pledge) || !/^(0|[1-9]\d*)$/.test(cost) || !/^(?:0(?:\.\d+)?|1(?:\.0+)?)$/.test(margin)) {
    store.toastError = { title: 'Pool review', message: 'Use whole lovelace amounts and a margin between 0 and 1.' }
    return
  }
  const changes: Record<string, unknown> = { pledge, cost, margin }
  if (replacePoolOwners.value) {
    if (selectedPoolOwners.value.length === 0) {
      store.toastError = { title: 'Pool review', message: 'Select at least one replacement owner account.' }
      return
    }
    changes.ownerAccountIds = [...selectedPoolOwners.value]
  }
  if (changePoolReward.value) {
    if (editPoolConfigForm.value.rewardsStakingAccount == null) {
      store.toastError = { title: 'Pool review', message: 'Select the replacement reward account.' }
      return
    }
    changes.rewardAccountId = editPoolConfigForm.value.rewardsStakingAccount
  }
  if (poolConfigStep.value === 1) {
    editPoolConfigForm.value.poolPledge = pledge
    editPoolConfigForm.value.poolCost = cost
    editPoolConfigForm.value.poolMargin = margin
    poolConfigStep.value = 2
    return
  }
  if (prepareInlinePoolChange(editPoolConfigForm.value.nodeId, editPoolConfigForm.value.registrationFeesAccount, changes)) {
    poolConfigStep.value = 3
  }
}

function handleCancelPoolConfig() {
  if (poolConfigStep.value === 2) {
    poolConfigStep.value = 1
  } else {
    showPoolConfigModal.value = false
    poolConfigStep.value = 1
    resetInlinePoolAuth()
  }
}

watch(() => store.editorMetadata, value => {
  if (!showMetadataModal.value || !value || typeof value !== 'object' || !('nodeId' in value) || value.nodeId !== editMetadataForm.value.nodeId || !('metadata' in value)) return
  const response = value as LoadedMetadata
  if (!response.metadata || typeof response.metadata !== 'object') return
  loadedMetadata = response
  metadataLoading.value = false
  metadataLoadFailed.value = false
  const metadata = response.metadata
  const info = response.extendedMetadata?.info
  if (editMetadataForm.value.ticker || editMetadataForm.value.name || editMetadataForm.value.description || editMetadataForm.value.homepage || editMetadataForm.value.location || editMetadataForm.value.twitter) return
  editMetadataForm.value = {
    nodeId: editMetadataForm.value.nodeId,
    ticker: metadata.ticker || '', name: metadata.name || '', description: metadata.description || '',
    homepage: metadata.homepage || '', location: info?.location || '',
    twitter: info?.social?.twitter_handle || info?.social?.twitterHandle || ''
  }
})

watch(() => store.toastError, toast => {
  if (showMetadataModal.value && metadataLoading.value && toast) {
    metadataLoading.value = false
    metadataLoadFailed.value = true
  }
})

function openMetadataModal(nodeId: number) {
  poolChangeFeeAccount.value = null
  loadedMetadata = null
  metadataLoading.value = true
  metadataLoadFailed.value = false
  metadataStep.value = 1
  resetInlinePoolAuth()
  store.editorMetadata = null
  editMetadataForm.value = { nodeId, ticker: '', name: '', description: '', homepage: '', location: '', twitter: '' }
  showMetadataModal.value = true
  store.requestMetadata(nodeId)
}

function utf8ByteLength(value: string): number {
  return new TextEncoder().encode(value).length
}

function handleSaveMetadata() {
  const { nodeId } = editMetadataForm.value
  const ticker = editMetadataForm.value.ticker.trim()
  const name = editMetadataForm.value.name.trim()
  const description = editMetadataForm.value.description.trim()
  const homepage = editMetadataForm.value.homepage.trim()
  const location = editMetadataForm.value.location.trim() || null
  const twitter = editMetadataForm.value.twitter.trim() || null
  if (!ticker || !name || !description || !homepage) {
    store.toastError = { title: 'Pool update', message: 'Complete the required metadata fields.' }
    return
  }
  if (!/^[A-Za-z0-9]{3,5}$/.test(ticker)) {
    store.toastError = { title: 'Pool update', message: 'Ticker must be 3 to 5 alphanumeric characters.' }
    return
  }
  if (utf8ByteLength(name) > 50 || utf8ByteLength(description) > 255) {
    store.toastError = { title: 'Pool update', message: 'Name (max 50 bytes) or description (max 255 bytes) exceeds Cardano metadata limits.' }
    return
  }
  if (!homepage.startsWith('https://') || utf8ByteLength(homepage) > 64) {
    store.toastError = { title: 'Pool update', message: 'Homepage must start with https:// and be at most 64 bytes.' }
    return
  }
  const current = loadedMetadata?.extendedMetadata
  const info = current?.info
  const social = info?.social
  const telegramAdmins = current?.['telegram-admin-handle'] ?? current?.telegramAdminHandle
  const extended = {
    itn: null,
    telegramAdminHandle: telegramAdmins?.[0] ?? null,
    adapoolsVerify: current?.['adapools-verify'] ?? current?.adapoolsVerify ?? null,
    info: {
      icon64: info?.url_png_icon_64x64 ?? info?.urlPngIcon64x64 ?? null,
      logo: info?.url_png_logo ?? info?.urlPngLogo ?? null,
      location,
      social: {
        twitter,
        telegram: social?.telegram_handle ?? social?.telegramHandle ?? null,
        facebook: social?.facebook_handle ?? social?.facebookHandle ?? null,
        youtube: social?.youtube_handle ?? social?.youtubeHandle ?? null,
        twitch: social?.twitch_handle ?? social?.twitchHandle ?? null,
        discord: social?.discord_handle ?? social?.discordHandle ?? null,
        github: social?.github_handle ?? social?.githubHandle ?? null
      },
      company: info?.company
        ? {
            name: info.company.name,
            addr: info.company.addr,
            city: info.company.city,
            country: info.company.country,
            company_id: info.company.company_id ?? info.company.companyId,
            vat_id: info.company.vat_id ?? info.company.vatId
          }
        : null,
      about: info?.about ?? null,
      rss: info?.rss ?? null
    }
  }
  if (prepareInlinePoolChange(nodeId, poolChangeFeeAccount.value, {}, { ticker, name, description, homepage, extended })) {
    metadataStep.value = 2
  }
}

function openRelaysModal(nodeId: number) {
  poolChangeFeeAccount.value = null
  const node = nodes.value.find((n) => n.id === nodeId)
  editRelaysForm.value = {
    nodeId,
    relays: node?.relays?.map((r) => ({ addr: r.addr, port: r.port })) || []
  }
  relaysStep.value = 1
  resetInlinePoolAuth()
  showRelaysModal.value = true
}

const editRelaysTargetCoreId = computed(() => {
  const node = nodes.value.find((n) => n.id === editRelaysForm.value.nodeId)
  if (node?.type === 'pool' && node.parentId != null) {
    return node.parentId
  }
  return editRelaysForm.value.nodeId
})

function handleSaveRelays() {
  if (relaysStep.value === 1) {
    const check = buildPoolRelayPayload(editRelaysForm.value.relays)
    if (check.error) {
      store.toastError = { title: 'Pool review', message: check.error }
      return
    }
    relaysStep.value = 2
    return
  }
  const built = buildPoolRelayPayload(editRelaysForm.value.relays)
  if (built.error || !built.payload) {
    store.toastError = { title: 'Pool review', message: built.error || 'Invalid relays.' }
    return
  }
  if (prepareInlinePoolChange(editRelaysForm.value.nodeId, poolChangeFeeAccount.value, { relays: built.payload })) {
    relaysStep.value = 3
  }
}

function handleCancelRelays() {
  if (relaysStep.value === 2) {
    relaysStep.value = 1
  } else {
    showRelaysModal.value = false
    relaysStep.value = 1
    resetInlinePoolAuth()
  }
}

function openRetireModal(nodeId: number) {
  retirementError.value = ''
  resetRetireAuth()
  retirePoolForm.value = {
    id: nodeId,
    retireFeesAccount: null,
    retireEpoch: store.liveEpoch != null ? store.liveEpoch + 1 : ''
  }
  showRetireModal.value = true
}

function resetCancelRetireAuthOnly() {
  cancelRetireAuthError.value = null
  cancelRetireAuthErrorKind.value = null
}

function resetCancelRetireAuth() {
  resetCancelRetireAuthOnly()
  pendingCancelRetirement.value = null
  pendingCancelRetirementSummary.value = ''
  cancelRetireStep.value = 1
}

function clearCancelRetireAuthValidationError() {
  if (cancelRetireAuthErrorKind.value === 'validation') {
    cancelRetireAuthError.value = null
    cancelRetireAuthErrorKind.value = null
  }
}

function openCancelRetirementModal(nodeId: number) {
  cancelRetirementError.value = ''
  resetCancelRetireAuth()
  cancelRetireForm.value = {
    id: nodeId,
    feesAccount: null
  }
  showCancelRetireModal.value = true
}

function beginInlineCancelRetirement() {
  const { id: nodeId, feesAccount: feePayerAccountId } = cancelRetireForm.value
  if (cancelRetirementBusy.value) return
  if (feePayerAccountId === null) {
    cancelRetirementError.value = 'Select a fee account.'
    return
  }
  cancelRetirementError.value = ''
  const payerText = feePayerLabel(feePayerAccountId, retireFeeAccountOptions.value)
  pendingCancelRetirement.value = {
    requestId: cancelRetirementRequestId,
    nodeId,
    feePayerAccountId,
    keyId: null,
    action: 'cancel'
  }
  pendingCancelRetirementSummary.value = `Cancel scheduled retirement, fee payer ${payerText}`
  cancelRetireAuthError.value = null
  cancelRetireAuthErrorKind.value = null
  cancelRetireStep.value = 2
}

async function submitInlineCancelRetirement(rawPassword: string) {
  if (!pendingCancelRetirement.value || cancelRetirementBusy.value) return
  if (rawPassword.trim().length === 0) {
    cancelRetireAuthErrorKind.value = 'validation'
    cancelRetireAuthError.value = 'Enter your spending password to continue.'
    cancelRetireAuthStepRef.value?.focusInput()
    return
  }
  const request = pendingCancelRetirement.value
  if (!showCancelRetireModal.value || request.requestId !== cancelRetirementRequestId) {
    cancelRetireAuthErrorKind.value = 'server'
    cancelRetireAuthError.value = 'Retirement cancellation state changed; go back to review and submit again.'
    return
  }
  cancelRetirementBusy.value = true
  cancelRetirementError.value = ''
  cancelRetireAuthError.value = null
  cancelRetireAuthErrorKind.value = null
  try {
    const result = await store.socketRequest<PoolRegistrationResult>(
      '/jormanager/leios/registration/submit',
      'leios_registration_submitted',
      { ...request, spendingPassword: rawPassword }
    )
    if (result.requestId !== request.requestId || result.nodeId !== request.nodeId || result.action !== 'cancel') {
      throw new Error('Submission target does not match')
    }
    if (!['submitted', 'confirmed'].includes(result.state)) {
      throw new Error(`Transaction outcome: ${result.state}`)
    }
    if (cancelRetirementRequestId === request.requestId) {
      showCancelRetireModal.value = false
      resetCancelRetireAuth()
      cancelRetirementRequestId = generateUUID()
    }
    store.toastSuccess = { title: 'Pool retirement canceled', message: result.txId }
  } catch (error) {
    const classified = classifyAuthorizationError(error, '')
    cancelRetireAuthErrorKind.value = classified.kind
    cancelRetireAuthError.value = classified.message
    cancelRetirementError.value = error instanceof Error ? error.message : String(error)
    cancelRetireAuthStepRef.value?.focusInput()
  } finally {
    cancelRetirementBusy.value = false
  }
}

function beginInlineRetirement() {
  const { id: nodeId, retireFeesAccount: feePayerAccountId, retireEpoch } = retirePoolForm.value
  const trimmedEpoch = String(retireEpoch).trim()
  if (retirementBusy.value || nodeChainUnavailable(nodeId)) return
  if (feePayerAccountId === null || !/^[1-9]\d*$/.test(trimmedEpoch)) {
    retirementError.value = 'Select a fee account and a valid retirement epoch.'
    return
  }
  retirementError.value = ''
  const payerText = feePayerLabel(feePayerAccountId, retireFeeAccountOptions.value)
  pendingRetirement.value = {
    requestId: retirementRequestId,
    nodeId,
    feePayerAccountId,
    retireEpoch: trimmedEpoch
  }
  pendingRetirementSummary.value = `Schedule retirement in Epoch ${trimmedEpoch}, fee payer ${payerText}`
  retireAuthError.value = null
  retireAuthErrorKind.value = null
  retireStep.value = 2
}

async function submitInlineRetirement(rawPassword: string) {
  if (!pendingRetirement.value || retirementBusy.value) return
  if (rawPassword.trim().length === 0) {
    retireAuthErrorKind.value = 'validation'
    retireAuthError.value = 'Enter your spending password to continue.'
    retireAuthStepRef.value?.focusInput()
    return
  }
  const request = pendingRetirement.value
  if (!showRetireModal.value || request.requestId !== retirementRequestId || nodeChainUnavailable(request.nodeId)) {
    retireAuthErrorKind.value = 'server'
    retireAuthError.value = 'Pool retirement state changed; go back to review and submit again.'
    return
  }
  retirementBusy.value = true
  retirementError.value = ''
  retireAuthError.value = null
  retireAuthErrorKind.value = null
  try {
    const result = await store.socketRequest<PoolRetirementResult>(
      '/jormanager/pool/retirement/submit',
      'pool_retirement_submit',
      { ...request, spendingPassword: rawPassword }
    )
    if (result.requestId !== request.requestId || result.nodeId !== request.nodeId) {
      throw new Error('Submission target does not match')
    }
    if (!['submitted', 'confirmed'].includes(result.state)) {
      throw new Error(`Transaction outcome: ${result.state}`)
    }
    if (retirementRequestId === request.requestId) {
      showRetireModal.value = false
      resetRetireAuth()
      retirementRequestId = generateUUID()
    }
    store.toastSuccess = { title: 'Pool retirement submitted', message: result.txId }
  } catch (error) {
    const classified = classifyAuthorizationError(error, '')
    retireAuthErrorKind.value = classified.kind
    retireAuthError.value = classified.message
    retirementError.value = error instanceof Error ? error.message : String(error)
    retireAuthStepRef.value?.focusInput()
  } finally {
    retirementBusy.value = false
  }
}

function copyToClipboard(value?: string | null) {
  if (!value) return
  navigator.clipboard.writeText(value).then(
    () => { store.toastInfo = { title: 'Pool ID', message: 'Copied to clipboard' } },
    () => { store.toastError = { title: 'Pool ID', message: 'Copy to clipboard failed.' } }
  )
}

async function rotateKesKey(nodeName: string) {
  const dn = displayNodes.value.find(n => n.name === nodeName)
  const targetLabel = dn?.host ? `${nodeName} @ ${dn.host}` : nodeName
  await modalStore.requestConfirmation({
    action: 'rotate-kes',
    actionLabel: 'Rotate KES',
    targetLabel,
    summaryLabel: 'KES rotation',
    summaryValue: 'Generate new KES keypair and increment operational certificate counter',
    summaryTone: 'amber',
    onAuthorize: async (password) => {
      await store.rotateKesByName({ name: nodeName, spendingPassword: password })
    }
  })
}

function restartNode(nodeName: string) {
  store.restartNodeByName(nodeName)
}

function addPool(parentId: number) {
  poolParentId.value = parentId
  showAddNodeWizard.value = true
}

onMounted(() => {
  store.requestNodes()
  store.requestHosts()
  store.fetchWalletItems()
})

onUnmounted(() => {
  modalStore.cancelIfAction('rotate-kes')
  resetInlinePoolAuth()
  resetRetireAuth()
})
</script>

<style scoped>
.jm-search-wrap {
  position: relative;
  min-width: 240px;
  flex: 0 1 300px;
}

.jm-search-icon {
  position: absolute;
  left: 0.72rem;
  top: 50%;
  transform: translateY(-50%);
  color: var(--jm-text-muted);
  font-size: 0.8rem;
  pointer-events: none;
}

.jm-search-input {
  padding-left: 2.1rem;
}

.jm-color-swatch-hit {
  appearance: none;
  background: transparent;
  border: none;
  width: 26px;
  height: 26px;
  padding: 0;
  border-radius: 50%;
  display: inline-grid;
  place-items: center;
  cursor: pointer;
  flex-shrink: 0;
}

.jm-color-swatch-dot {
  width: 16px;
  height: 16px;
  border-radius: 50%;
  display: inline-grid;
  place-items: center;
  transition: transform 0.15s ease;
}

.jm-color-swatch-hit:hover .jm-color-swatch-dot {
  transform: scale(1.15);
}

.jm-default-check {
  font-size: 0.56rem;
  color: var(--jm-cyan-ink);
}

.jm-mini-copy {
  min-width: 24px;
  min-height: 24px;
  width: 24px;
  height: 24px;
  font-size: 0.72rem;
}

.jm-role-label {
  display: inline-flex;
  align-items: center;
  gap: 0.375rem;
  font-size: 0.84rem;
  font-weight: 500;
  white-space: nowrap;
}

.jm-preset-swatch {
  width: 30px;
  height: 30px;
  border-radius: 50%;
  border: 2px solid transparent;
  cursor: pointer;
  padding: 0;
  transition: transform 0.15s ease, border-color 0.15s ease;
}

.jm-preset-swatch:hover {
  transform: scale(1.1);
}

.jm-preset-swatch.selected {
  border-color: var(--jm-text-primary);
  box-shadow: 0 0 0 2px var(--jm-bg-surface), 0 0 0 4px var(--jm-cyan);
}

.jm-color-picker-input {
  width: 56px;
  height: 38px;
  padding: 2px;
}

.jm-pill-btn {
  border: 0;
  cursor: pointer;
}
</style>
