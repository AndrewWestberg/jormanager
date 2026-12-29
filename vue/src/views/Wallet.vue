<template>
  <div>
    <div v-if="!showAddWalletEntryWizard">
      <div class="jm-page-header">
        <h1 class="jm-page-title">
          Wallet
        </h1>
        <div class="jm-action-group">
          <BButton
            v-if="hasSelectedClaims"
            v-b-tooltip.hover.bottom.body="'Claim rewards from selected stake addresses'"
            variant="outline-primary"
            @click="claimMultipleClick"
          >
            <font-awesome-icon
              :icon="['fas', 'cash-register']"
              aria-hidden="true"
            />
            Claim selected ({{ visibleSelectedCount }})
          </BButton>
          <BButton
            v-b-tooltip.hover.bottom.body="'Download an encrypted backup of your wallet and stake pool keys'"
            variant="secondary"
            @click="backupClicked"
          >
            <font-awesome-icon
              :icon="['fas', 'file-archive']"
              aria-hidden="true"
            />
            Download backup
          </BButton>
          <BButton
            v-b-tooltip.hover.bottom.body="'Add a payment, stake, pledge, or watch-only wallet'"
            variant="primary"
            @click="showAddWalletEntryWizard = true"
          >
            <font-awesome-icon
              :icon="['fas', 'plus']"
              aria-hidden="true"
            />
            Add wallet
          </BButton>
        </div>
      </div>

      <!-- Single Layout-Matched Loading Skeleton -->
      <template v-if="walletLoading && walletItems.length === 0">
        <div
          class="jm-summary-grid-3"
          aria-busy="true"
          aria-label="Loading wallets"
        >
          <div
            v-for="n in 3"
            :key="n"
            class="jm-card jm-kpi-card"
          >
            <div
              class="jm-skeleton-block"
              style="height: 14px; width: 45%;"
            />
            <div
              class="jm-skeleton-block"
              style="height: 28px; width: 70%;"
            />
            <div
              class="jm-skeleton-block"
              style="height: 14px; width: 50%;"
            />
          </div>
        </div>
        <div class="jm-skeleton-table">
          <div
            v-for="n in 4"
            :key="n"
            class="jm-skeleton-row"
          >
            <div
              class="jm-skeleton-block"
              style="height: 18px; width: 60%;"
            />
            <div
              class="jm-skeleton-block"
              style="height: 18px; width: 50%;"
            />
            <div
              class="jm-skeleton-block"
              style="height: 18px; width: 75%;"
            />
            <div
              class="jm-skeleton-block"
              style="height: 18px; width: 55%;"
            />
            <div
              class="jm-skeleton-block"
              style="height: 18px; width: 45%;"
            />
          </div>
        </div>
      </template>

      <template v-else>
        <!-- Ledger Index Sync Status Banner (exception-only during initial sync / replay) -->
        <div
          v-if="isLedgerSyncing"
          class="jm-card jm-sync-banner mb-3"
          data-testid="wallet-sync-banner"
        >
          <div class="jm-sync-banner-main">
            <div class="jm-sync-banner-header">
              <span class="jm-pill jm-pill-amber">
                {{ ledgerSyncBadgeLabel }}
              </span>
              <span class="jm-sync-banner-title">
                {{ ledgerSyncHeadline }}
              </span>
              <span
                v-if="ledgerSyncProgressText"
                class="jm-mono jm-sync-banner-metric"
              >
                {{ ledgerSyncProgressText }}
              </span>
            </div>
            <div class="jm-sync-banner-detail">
              <template v-if="walletCliBatchActive">
                Querying
                <span class="jm-mono">{{ Math.min(walletCliBatchCompleted + 1, walletCliBatchTotal) }} / {{ walletCliBatchTotal }}</span>
                <span v-if="walletCliBatchCurrentName"> ({{ walletCliBatchCurrentName }})</span>
                via node CLI…
              </template>
              <template v-else>
                Balances populate automatically when ledger sync finishes, or query wallets directly via node CLI.
              </template>
            </div>
            <div
              v-if="syncProgressBarPercent !== null"
              class="jm-sync-progress-track"
              role="progressbar"
              :aria-valuenow="Math.round(syncProgressBarPercent)"
              aria-valuemin="0"
              aria-valuemax="100"
              :aria-label="walletCliBatchActive ? 'CLI balance query progress' : 'Ledger index sync progress'"
            >
              <div
                class="jm-sync-progress-fill"
                :style="{ width: `${syncProgressBarPercent}%` }"
              />
            </div>
          </div>
          <div
            v-if="unsyncedWalletCount > 0 || walletCliBatchActive"
            class="jm-sync-banner-actions"
          >
            <BButton
              v-if="!walletCliBatchActive"
              v-b-tooltip.hover.bottom.body="'Queries each unsynced wallet sequentially via cardano-cli (~15s per wallet on preprod/mainnet). Loads node CPU while running.'"
              variant="secondary"
              size="sm"
              :disabled="!store.connected"
              data-testid="wallet-query-all-cli-btn"
              @click="queryAllViaCliClick"
            >
              <font-awesome-icon
                :icon="['fas', 'terminal']"
                aria-hidden="true"
              />
              Query all balances
            </BButton>
            <BButton
              v-else
              variant="secondary"
              size="sm"
              data-testid="wallet-stop-cli-batch-btn"
              @click="stopCliBatchClick"
            >
              <font-awesome-icon
                :icon="['fas', 'ban']"
                aria-hidden="true"
              />
              Stop querying
            </BButton>
          </div>
        </div>

        <!-- Actionable Portfolio Summary Strip -->
        <div
          v-if="walletItems.length > 0"
          class="jm-summary-grid-3"
        >
          <div class="jm-card jm-kpi-card">
            <span class="jm-kpi-label">Total Balance</span>
            <div
              class="jm-kpi-value jm-mono jm-summary-ada"
              :class="loadedWalletCount === 0 ? 'text-secondary' : ''"
            >
              {{ loadedWalletCount === 0 ? '—' : totalPaymentBalanceFormatted }}
            </div>
            <div class="jm-kpi-foot">
              <span v-if="loadedWalletCount === 0">
                Awaiting ledger sync
              </span>
              <span v-else-if="unsyncedWalletCount > 0">
                <span class="jm-mono">{{ loadedWalletCount }}</span> of <span class="jm-mono">{{ walletItems.length }}</span> wallets queried
              </span>
              <span v-else>
                <span class="jm-mono">{{ walletItems.length }}</span> wallet{{ walletItems.length === 1 ? '' : 's' }}
              </span>
              <span
                v-if="distinctNativeAssetCount > 0"
                class="jm-text-indigo"
              >
                <span class="jm-mono">{{ distinctNativeAssetCount }}</span> native asset{{ distinctNativeAssetCount === 1 ? '' : 's' }}
              </span>
            </div>
          </div>

          <div class="jm-card jm-kpi-card">
            <span class="jm-kpi-label">Unclaimed Rewards</span>
            <div
              class="jm-kpi-value jm-mono jm-summary-ada"
              :class="loadedWalletCount === 0 ? 'text-secondary' : (claimableCount > 0 ? 'jm-text-emerald' : '')"
            >
              {{ loadedWalletCount === 0 ? '—' : totalRewardsFormatted }}
            </div>
            <div class="jm-kpi-foot">
              <span v-if="loadedWalletCount === 0">Awaiting ledger sync</span>
              <span v-else-if="claimableCount > 0">
                <span class="jm-mono">{{ claimableCount }}</span> stake account{{ claimableCount === 1 ? '' : 's' }} claimable
              </span>
              <span v-else>No rewards ready to claim</span>
            </div>
          </div>

          <div class="jm-card jm-kpi-card">
            <span class="jm-kpi-label">UTxO Health</span>
            <div class="jm-kpi-value">
              <span
                v-if="loadedWalletCount === 0"
                class="jm-mono text-secondary"
              >
                —
              </span>
              <template v-else-if="fragmentedCount > 0">
                <span class="jm-mono jm-text-amber">{{ fragmentedCount }}</span>
                <span class="jm-kpi-unit"> multi-UTxO</span>
              </template>
              <span
                v-else
                class="jm-text-emerald jm-kpi-status-text"
              >
                Consolidated
              </span>
            </div>
            <div class="jm-kpi-foot">
              <span v-if="loadedWalletCount === 0">Awaiting ledger sync</span>
              <span
                v-else-if="fragmentedCount > 0"
                class="jm-text-amber"
              >
                Eligible for UTxO defragmentation
              </span>
              <span v-else>All spendable wallets tidy</span>
            </div>
          </div>
        </div>

        <!-- URL-Synced Filter & Search Bar -->
        <div
          v-if="walletItems.length > 0"
          class="jm-toolbar"
        >
          <div
            class="jm-chip-group"
            role="group"
            aria-label="Filter wallets by type"
          >
            <button
              v-for="tab in typeFilterTabs"
              :key="tab.value"
              type="button"
              class="jm-chip-btn"
              :class="{ active: typeFilter === tab.value }"
              @click="typeFilter = tab.value"
            >
              {{ tab.label }} <span class="jm-mono small opacity-75">{{ tab.count }}</span>
            </button>
          </div>
          <div class="jm-wallet-search">
            <BInputGroup size="sm">
              <BFormInput
                id="filter-input"
                v-model="filter"
                type="search"
                placeholder="Search name, type, address…"
                aria-label="Filter wallets"
              />
              <template #append>
                <BButton
                  variant="secondary"
                  :disabled="!filter"
                  @click="filter = ''"
                >
                  Clear
                </BButton>
              </template>
            </BInputGroup>
          </div>
        </div>

        <div
          v-show="walletItems.length > 0"
          class="jm-table-wrapper"
          tabindex="0"
          role="region"
          aria-label="Wallets"
        >
          <BTable
            small
            hover
            striped
            :items="displayedWalletItems"
            :fields="fields"
          >
            <template #cell(name)="{ value }">
              <span class="jm-mono fw-semibold">{{ value }}</span>
            </template>

            <template #cell(type)="{ value }">
              <span
                class="jm-wallet-type-label text-capitalize"
                :class="walletTypeTextClass(String(value))"
              >
                {{ value }}
              </span>
            </template>

            <template #cell(paymentAddr)="{ value }">
              <div class="jm-addr-chip jm-mono">
                <span>{{ String(value).substring(0, 14) }}...</span>
                <button
                  v-b-tooltip.hover.right.body="'Copy address'"
                  type="button"
                  class="jm-icon-btn cyan jm-mini-copy"
                  aria-label="Copy payment address"
                  @click="copyToClipboard(String(value))"
                >
                  <font-awesome-icon
                    :icon="['fas', 'copy']"
                    aria-hidden="true"
                  />
                </button>
              </div>
            </template>

            <template #cell(paymentAddrUtxoCount)="{ item }">
              <span
                v-if="((item as WalletItem).paymentAddrUtxoCount ?? 0) > 20"
                v-b-tooltip.hover.bottom.body="`${(item as WalletItem).paymentAddrUtxoCount} unspent UTxOs — consider defragmenting`"
                class="jm-pill jm-pill-amber jm-mono"
              >
                {{ (item as WalletItem).paymentAddrUtxoCount }}
              </span>
              <span
                v-else-if="((item as WalletItem).paymentAddrUtxoCount ?? 0) > 1"
                class="jm-mono jm-text-amber"
              >
                {{ (item as WalletItem).paymentAddrUtxoCount }}
              </span>
              <span
                v-else-if="((item as WalletItem).paymentAddrUtxoCount ?? 0) > 0"
                class="jm-mono text-secondary"
              >
                {{ (item as WalletItem).paymentAddrUtxoCount }}
              </span>
              <span
                v-else
                class="text-secondary"
              >—</span>
            </template>

            <template #cell(paymentAddrLovelace)="{ item, value }">
              <div
                v-if="value === null"
                class="jm-balance-sync-cell"
              >
                <span class="text-secondary jm-balance-sync-label">
                  {{ isWalletQuerying((item as WalletItem).id) ? 'Querying…' : 'Syncing' }}
                </span>
                <button
                  v-b-tooltip.hover.bottom.body="'Query this wallet directly via node CLI (~15s on preprod/mainnet)'"
                  type="button"
                  class="jm-btn-ghost jm-cli-query-btn"
                  :disabled="!store.connected || isWalletQuerying((item as WalletItem).id)"
                  :aria-label="`Query balance for ${(item as WalletItem).name}`"
                  :data-testid="`query-wallet-cli-${(item as WalletItem).id}`"
                  @click="querySingleViaCliClick((item as WalletItem).id)"
                >
                  <font-awesome-icon
                    :icon="['fas', 'rotate']"
                    :spin="isWalletQuerying((item as WalletItem).id)"
                    aria-hidden="true"
                  />
                  Query balance
                </button>
              </div>
              <div
                v-else
                class="jm-balance-row"
                :class="{ 'jm-balance-row--has-actions': balanceActionSlots > 0 }"
              >
                <span class="jm-mono fw-semibold jm-balance-amount">{{ formatAda(value) }}</span>
                <span
                  v-if="balanceActionSlots > 0"
                  class="jm-balance-actions"
                  :class="{ 'jm-balance-actions--single': balanceActionSlots === 1 }"
                >
                  <button
                    v-if="canSend(item)"
                    v-b-tooltip.hover.bottom.body="'Send ADA'"
                    type="button"
                    class="jm-icon-btn emerald jm-balance-action-send"
                    aria-label="Send ADA"
                    @click="sendAdaClick(item.name)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'hand-holding-usd']"
                      aria-hidden="true"
                    />
                  </button>
                  <button
                    v-if="canDefragment(item)"
                    v-b-tooltip.hover.bottom.body="'Defragment UTxOs'"
                    type="button"
                    class="jm-icon-btn cyan jm-balance-action-defrag"
                    aria-label="Defragment UTxOs"
                    data-testid="defragment-utxos-btn"
                    @click="defragmentUtxosClick(item.name)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'compress-arrows-alt']"
                      aria-hidden="true"
                    />
                  </button>
                </span>
              </div>
              <div
                v-if="hasNativeAssets(item.name)"
                class="jm-assets-list mt-2 pt-2"
              >
                <div
                  v-for="(name, index) in getNativeAssetKeys(item.name)"
                  :key="index"
                  class="jm-asset-tag jm-mono"
                >
                  <font-awesome-icon
                    :icon="['fas', 'coins']"
                    class="jm-text-amber"
                    aria-hidden="true"
                  />
                  <span>{{ hex2ascii(name.substring(name.indexOf('.') + 1)) }}</span>
                  <span class="opacity-75">({{ name.slice(0, 8) }}…)</span>
                  <strong>{{ getNativeAssetAmount(item.name, name) }}</strong>
                </div>
              </div>
            </template>

            <template #cell(stakingAddr)="{ item, value }">
              <div
                v-if="value && String(value).length > 0"
                class="d-inline-flex align-items-center gap-2 flex-wrap"
              >
                <span class="jm-addr-chip jm-mono">{{ String(value).substring(0, 15) }}...</span>
                <button
                  v-if="balanceReady(item) && item.stakingAddrRegistered === true"
                  v-b-tooltip.hover.bottom.body="'Registered on chain. Click to deregister.'"
                  type="button"
                  class="jm-btn-ghost jm-text-emerald jm-stake-state-btn"
                  @click="deregisterStakingAddress(item.name)"
                >
                  <font-awesome-icon
                    :icon="['fas', 'link']"
                    aria-hidden="true"
                  />
                  Registered
                </button>
                <button
                  v-if="balanceReady(item) && item.stakingAddrRegistered === false"
                  v-b-tooltip.hover.bottom.body="'Not registered on chain. Click to register.'"
                  type="button"
                  class="jm-pill jm-pill-amber jm-stake-pill-btn"
                  @click="registerStakingAddress(item.name)"
                >
                  <font-awesome-icon
                    :icon="['fas', 'unlink']"
                    aria-hidden="true"
                  />
                  Unregistered
                </button>
              </div>
              <div
                v-else
                class="text-secondary"
              >
                —
              </div>
            </template>

            <template #cell(stakingAddrLovelace)="{ item, value }">
              <div
                class="jm-rewards-row"
                :class="{ 'jm-rewards-row--has-actions': showRewardClaimSlots }"
              >
                <span
                  v-if="item.type === 'stake'"
                  class="jm-mono fw-semibold jm-balance-amount"
                  :class="positive(value) ? 'jm-text-emerald' : 'text-secondary'"
                >
                  {{ value === null && isLedgerSyncing ? '—' : formatAda(value) }}
                </span>
                <span
                  v-else
                  class="text-secondary jm-balance-amount"
                >
                  —
                </span>
                <span
                  v-if="showRewardClaimSlots"
                  class="jm-rewards-actions"
                >
                  <button
                    v-if="canClaim(item)"
                    v-b-tooltip.hover.bottom.body="'Claim rewards'"
                    type="button"
                    class="jm-icon-btn emerald jm-rewards-action-claim"
                    aria-label="Claim rewards"
                    @click="claimAdaClick(item.name)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'cash-register']"
                      aria-hidden="true"
                    />
                  </button>
                  <BFormCheckbox
                    v-if="canClaim(item)"
                    v-b-tooltip.hover.bottom.body="'Select for multi-claim'"
                    :model-value="selectedClaimIds.has(item.id)"
                    class="rewards-checkbox jm-rewards-action-select"
                    @update:model-value="toggleClaimSelection(item.id)"
                  />
                </span>
              </div>
            </template>

            <template #cell(edit)="{ item }">
              <button
                v-b-tooltip.hover.left.body="'Delete wallet'"
                type="button"
                class="jm-icon-btn rose"
                :aria-label="`Delete wallet ${item.name}`"
                @click="deleteItem(item.name)"
              >
                <font-awesome-icon
                  :icon="['fas', 'trash-alt']"
                  aria-hidden="true"
                />
              </button>
            </template>
          </BTable>
        </div>

        <div
          v-if="walletItems.length === 0"
          class="jm-card jm-empty-state"
        >
          <div class="jm-empty-icon">
            <font-awesome-icon
              :icon="['fas', 'wallet']"
              aria-hidden="true"
            />
          </div>
          <h2 class="h6 mb-1">
            No wallets configured
          </h2>
          <p class="small mb-3">
            Add a payment, stake, pledge, or watch-only wallet to begin.
          </p>
          <BButton
            variant="primary"
            @click="showAddWalletEntryWizard = true"
          >
            <font-awesome-icon
              :icon="['fas', 'plus']"
              aria-hidden="true"
            />
            Add wallet
          </BButton>
        </div>
      </template>
    </div>

    <AddWalletEntryWizard
      v-if="showAddWalletEntryWizard"
      @hide-wallet-entry-wizard="showAddWalletEntryWizard = false"
    />

    <SendAdaModal />

    <!-- Stake Registration Modal (inline spending-password step, zero nesting) -->
    <BModal
      id="modal-staking-address"
      v-model="showStakingModal"
      :title="stakingStep === 1 ? stakingAddressModalTitle : 'Authorize staking update'"
      :no-close-on-backdrop="true"
      :no-close-on-esc="stakingBusy"
      :no-header-close="stakingBusy"
      :no-footer="stakingStep === 2"
      size="lg"
      @hidden="resetStaking"
    >
      <template #footer>
        <BButton
          variant="secondary"
          @click="showStakingModal = false"
        >
          Cancel
        </BButton>
        <BButton
          variant="primary"
          :disabled="stakingBusy || !store.connected || !stakingFeesAccountState"
          @click="advanceToStakingAuth"
        >
          {{ stakingAddressForm.isRegistration ? 'Register address' : 'Deregister address' }}
        </BButton>
      </template>

      <template v-if="stakingStep === 1">
        <div
          v-if="!stakingAddressForm.isRegistration"
          class="alert alert-warning py-2 small mb-3"
          role="alert"
        >
          Ensure any 500 ADA stake pool deposits have already been refunded before deregistering this stake address.
        </div>
        <fieldset :disabled="stakingBusy">
          <BFormGroup
            label="Fees account"
            label-for="staking-fees-account-select"
            label-cols-md="3"
            label-align="end"
          >
            <BFormSelect
              id="staking-fees-account-select"
              v-model="stakingAddressForm.stakingFeesAccount"
              aria-describedby="staking-fees-account-live-feedback"
              :options="stakingFeesOptions"
              :state="stakingFeesAccountState"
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
            <BFormInvalidFeedback id="staking-fees-account-live-feedback">
              Account must hold enough to pay fees and/or deposit.
            </BFormInvalidFeedback>
          </BFormGroup>
        </fieldset>
      </template>

      <SpendingPasswordStep
        v-else-if="pendingStakingAuth"
        ref="stakingAuthStepRef"
        :action-label="pendingStakingAuth.actionLabel"
        :target-label="pendingStakingAuth.targetLabel"
        summary-label="Deposit & fee"
        :summary-value="pendingStakingAuth.summaryValue"
        :summary-tone="pendingStakingAuth.summaryTone"
        :busy="stakingBusy"
        :error-message="stakingAuthError"
        :error-kind="stakingAuthErrorKind"
        cancel-label="Back"
        :inline="true"
        :show-header="false"
        @submit="submitInlineStakingAuth"
        @cancel="stakingStep = 1; clearStakingAuthError()"
        @clear-validation-error="clearStakingValidationError"
      />
    </BModal>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted, onUnmounted, watch } from 'vue'
import { storeToRefs } from 'pinia'
import {
  BButton,
  BFormGroup,
  BInputGroup,
  BFormInput,
  BTable,
  BModal,
  BFormSelect,
  BFormSelectOption,
  BFormInvalidFeedback,
  BFormCheckbox
} from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import {
  classifyAuthorizationError,
  useSpendingPasswordModalStore,
  type SpendingPasswordErrorKind,
  type SpendingPasswordSummaryTone
} from '@/stores/spendingPasswordModal'
import { useEventBus } from '@/composables/useEventBus'
import { useQueryState } from '@/composables/useQueryState'
import { hex2ascii } from '@/utils/filters'
import AddWalletEntryWizard from '@/components/AddWalletEntryWizard.vue'
import SendAdaModal from '@/components/SendAdaModal.vue'
import SpendingPasswordStep from '@/components/SpendingPasswordStep.vue'
import type { WalletItem } from '@/types'

type WalletTypeFilter = 'all' | 'payment' | 'stake' | 'pledge' | 'address'

const store = useJorManagerStore()
const {
  walletItems,
  walletLoading,
  chainReadState,
  walletCliQueryingIds,
  walletCliBatchActive,
  walletCliBatchCompleted,
  walletCliBatchTotal,
  walletCliBatchCurrentName
} = storeToRefs(store)
const modalStore = useSpendingPasswordModalStore()
const emitter = useEventBus()

const showAddWalletEntryWizard = ref(false)
const showStakingModal = ref(false)
const stakingStep = ref<1 | 2>(1)
const stakingAddressModalTitle = ref('')
const stakingAuthStepRef = ref<InstanceType<typeof SpendingPasswordStep> | null>(null)
const stakingAuthError = ref<string | null>(null)
const stakingAuthErrorKind = ref<SpendingPasswordErrorKind | null>(null)

interface PendingStakingAuth {
  formSnapshot: { id: number; stakingFeesAccount: number | null; isRegistration: boolean }
  actionLabel: string
  targetLabel: string
  summaryValue: string
  summaryTone: SpendingPasswordSummaryTone
}
const pendingStakingAuth = ref<PendingStakingAuth | null>(null)

const filter = useQueryState<string>('q', {
  defaultValue: ''
})
const typeFilter = useQueryState<WalletTypeFilter>('type', {
  defaultValue: 'all',
  parse: (raw) => {
    const allowed: WalletTypeFilter[] = ['all', 'payment', 'stake', 'pledge', 'address']
    return allowed.includes(raw as WalletTypeFilter) ? (raw as WalletTypeFilter) : 'all'
  }
})
const filterOn = ref<string[]>(['name', 'type', 'paymentAddr', 'stakingAddr'])
const selectedClaimIds = ref<Set<number>>(new Set())
const stakingBusy = computed(() => store.stakingSubmitting)

function clearStakingAuthError() {
  stakingAuthError.value = null
  stakingAuthErrorKind.value = null
}

function clearStakingValidationError() {
  if (stakingAuthErrorKind.value === 'validation') {
    clearStakingAuthError()
  }
}

function resetStaking() {
  stakingAddressForm.value.stakingFeesAccount = null
  stakingStep.value = 1
  pendingStakingAuth.value = null
  clearStakingAuthError()
}

function advanceToStakingAuth() {
  if (stakingBusy.value || !store.connected || !stakingTargetReady() || !stakingFeesAccountState.value) return
  const formSnapshot = { ...stakingAddressForm.value }
  const item = walletItems.value.find(entry => entry.id === formSnapshot.id)
  if (!item) return
  const feeOption = stakingFeesOptions.value.find(opt => opt.value === formSnapshot.stakingFeesAccount)
  const stakeSuffix = item.stakingAddr ? ` (${item.stakingAddr.slice(0, 15)}…)` : ''

  clearStakingAuthError()
  pendingStakingAuth.value = {
    formSnapshot,
    actionLabel: formSnapshot.isRegistration ? 'Register address' : 'Deregister address',
    targetLabel: `${item.name}${stakeSuffix}`,
    summaryValue: `${formSnapshot.isRegistration ? '2 ADA deposit + tx fee' : '2 ADA deposit refund − tx fee'}, fee payer ${feeOption?.text || `Account #${formSnapshot.stakingFeesAccount}`}`,
    summaryTone: formSnapshot.isRegistration ? 'emerald' : 'amber'
  }
  stakingStep.value = 2
}

async function submitInlineStakingAuth(rawPassword: string) {
  if (!pendingStakingAuth.value || stakingBusy.value) return
  if (rawPassword.trim().length === 0) {
    stakingAuthErrorKind.value = 'validation'
    stakingAuthError.value = 'Enter your spending password to continue.'
    stakingAuthStepRef.value?.focusInput()
    return
  }

  const { formSnapshot } = pendingStakingAuth.value
  if (!showStakingModal.value || !store.connected || !stakingTargetReady() || !stakingFeesAccountState.value) {
    stakingAuthErrorKind.value = 'server'
    stakingAuthError.value = 'Staking form state changed; go back to review and submit again.'
    return
  }

  clearStakingAuthError()
  try {
    await store.updateStakingAddress({ ...formSnapshot, spendingPassword: rawPassword })
    showStakingModal.value = false
    resetStaking()
  } catch (error) {
    const classified = classifyAuthorizationError(error, '')
    stakingAuthErrorKind.value = classified.kind
    stakingAuthError.value = classified.message
    stakingAuthStepRef.value?.focusInput()
  }
}

function stakingTargetReady() {
  const form = stakingAddressForm.value
  const item = walletItems.value.find(entry => entry.id === form.id)
  return !!item && item.stakingAddrRegistered === !form.isRegistration
}

watch(() => store.toastSuccess, toast => {
  if (toast?.title === 'Update Staking Address') showStakingModal.value = false
})

const stakingAddressForm = ref({
  id: -1,
  stakingFeesAccount: null as number | null,
  isRegistration: false
})

const fields = [
  { key: 'name', label: 'Name', sortable: true },
  { key: 'type', label: 'Type', sortable: true },
  { key: 'paymentAddr', label: 'Payment Address' },
  { key: 'paymentAddrUtxoCount', label: 'UTxOs', thClass: 'text-end', tdClass: 'text-end', sortable: true },
  { key: 'paymentAddrLovelace', label: 'Balance', thClass: 'text-end', tdClass: 'text-end', sortable: true },
  { key: 'stakingAddr', label: 'Reward Address' },
  { key: 'stakingAddrLovelace', label: 'Rewards', thClass: 'text-end', tdClass: 'text-end' },
  { key: 'edit', label: '', thClass: 'text-end', tdClass: 'text-end' }
]

function exactInteger(value: unknown): bigint | null {
  if (typeof value === 'number') return Number.isSafeInteger(value) ? BigInt(value) : null
  if (typeof value !== 'string' && typeof value !== 'bigint') return null
  const text = String(value)
  return /^-?\d+$/.test(text) ? BigInt(text) : null
}

function positive(value: unknown): boolean {
  const amount = exactInteger(value)
  return amount !== null && amount > 0n
}

function balanceReady(item: WalletItem): boolean {
  return store.connected && item.paymentAddrLovelace !== null
}

function canSend(item: WalletItem): boolean {
  return balanceReady(item) && item.type !== 'address' && item.type !== 'pledge' && positive(item.paymentAddrLovelace)
}

function canDefragment(item: WalletItem): boolean {
  return canSend(item) && item.hasPaymentKeys === true && item.nativeAssetMap !== null && (item.paymentAddrUtxoCount ?? 0) > 1
}

function canClaim(item: WalletItem): boolean {
  return balanceReady(item) && item.type === 'stake' && positive(item.stakingAddrLovelace)
}

function formatAda(value: unknown): string {
  const amount = exactInteger(value)
  if (amount === null) return 'Unavailable'
  const sign = amount < 0n ? '-' : ''
  const absolute = amount < 0n ? -amount : amount
  return `${sign}₳${absolute / 1000000n}.${(absolute % 1000000n).toString().padStart(6, '0')}`
}

function formatAdaGrouped(amount: bigint): string {
  const sign = amount < 0n ? '-' : ''
  const absolute = amount < 0n ? -amount : amount
  const whole = (absolute / 1000000n).toString().replace(/\B(?=(\d{3})+(?!\d))/g, ',')
  const fraction = (absolute % 1000000n).toString().padStart(6, '0')
  return `${sign}₳${whole}.${fraction}`
}

function walletTypeTextClass(type: string): string {
  switch (type) {
    case 'stake': return 'jm-text-emerald'
    case 'pledge': return 'jm-text-indigo'
    case 'payment': return 'jm-text-cyan'
    default: return 'text-secondary'
  }
}

const loadedWalletCount = computed(() => walletItems.value.filter(item => item.paymentAddrLovelace !== null).length)
const unsyncedWalletCount = computed(() => walletItems.value.length - loadedWalletCount.value)
const isLedgerSyncing = computed(() =>
  (chainReadState.value != null && !chainReadState.value.walletReady) || unsyncedWalletCount.value > 0
)

const ledgerSyncPercent = computed<number | null>(() => {
  const synced = chainReadState.value?.syncedBlockHeight
  const tip = chainReadState.value?.observedTipHeight
  if (typeof synced !== 'number' || typeof tip !== 'number' || tip <= 0) return null
  return Math.max(0, Math.min(100, (synced / tip) * 100))
})

const ledgerSyncBadgeLabel = computed(() => {
  const status = chainReadState.value?.status
  if (status === 'unavailable' || status === 'incomplete') return 'Index Unavailable'
  return 'Ledger Syncing'
})

const ledgerSyncHeadline = computed(() => {
  if (ledgerSyncPercent.value !== null) return 'Ledger index syncing'
  const reason = chainReadState.value?.reason?.trim()
  if (reason) return reason
  return 'Ledger index syncing'
})

const ledgerSyncProgressText = computed<string | null>(() => {
  if (ledgerSyncPercent.value === null) return null
  const synced = chainReadState.value!.syncedBlockHeight!.toLocaleString('en-US')
  const tip = chainReadState.value!.observedTipHeight!.toLocaleString('en-US')
  return `${ledgerSyncPercent.value.toFixed(2)}% (${synced} / ${tip} blocks)`
})

const syncProgressBarPercent = computed<number | null>(() => {
  if (walletCliBatchActive.value && walletCliBatchTotal.value > 0) {
    return Math.max(0, Math.min(100, (walletCliBatchCompleted.value / walletCliBatchTotal.value) * 100))
  }
  return ledgerSyncPercent.value
})

function isWalletQuerying(walletId: number): boolean {
  return walletCliQueryingIds.value.includes(walletId)
}

function querySingleViaCliClick(walletId: number) {
  store.queryWalletEntryViaCli(walletId).catch(() => {
    // Error toast is already handled by the store action
  })
}

function queryAllViaCliClick() {
  void store.queryAllWalletsViaCli()
}

function stopCliBatchClick() {
  store.stopWalletCliBatch()
}

const totalPaymentBalanceFormatted = computed(() => {
  const sum = walletItems.value.reduce((acc, item) => acc + (exactInteger(item.paymentAddrLovelace) ?? 0n), 0n)
  return formatAdaGrouped(sum)
})

const totalRewardsFormatted = computed(() => {
  const sum = walletItems.value.reduce((acc, item) => {
    if (item.type !== 'stake') return acc
    return acc + (exactInteger(item.stakingAddrLovelace) ?? 0n)
  }, 0n)
  return formatAdaGrouped(sum)
})

const claimableCount = computed(() => walletItems.value.filter(item => canClaim(item)).length)

const fragmentedCount = computed(() => walletItems.value.filter(item => canDefragment(item)).length)

const distinctNativeAssetCount = computed(() => {
  const set = new Set<string>()
  for (const item of walletItems.value) {
    for (const key of Object.keys(item.nativeAssetMap || {})) set.add(key)
  }
  return set.size
})

const typeFilterTabs = computed(() => [
  { value: 'all' as const, label: 'All', count: walletItems.value.length },
  { value: 'payment' as const, label: 'Payment', count: walletItems.value.filter(i => i.type === 'payment').length },
  { value: 'stake' as const, label: 'Stake', count: walletItems.value.filter(i => i.type === 'stake').length },
  { value: 'pledge' as const, label: 'Pledge', count: walletItems.value.filter(i => i.type === 'pledge').length },
  { value: 'address' as const, label: 'Address', count: walletItems.value.filter(i => i.type === 'address').length }
])

const stakingFeesAccountState = computed(() => stakingFeesOptions.value.some(option => option.value === stakingAddressForm.value.stakingFeesAccount))
const stakingFeesOptions = computed(() => walletItems.value
  .filter(item => item.type !== 'address' && item.hasPaymentKeys && positive(item.paymentAddrLovelace))
  .map(item => ({ value: item.id, text: `${item.name} - ${formatAda(item.paymentAddrLovelace)}` }))
  .sort((a, b) => a.text.localeCompare(b.text)))

const filteredWalletItems = computed(() => {
  const byType = typeFilter.value === 'all'
    ? walletItems.value
    : walletItems.value.filter(item => item.type === typeFilter.value)
  if (!filter.value) return byType
  const searchLower = filter.value.toLowerCase()
  return byType.filter(item => {
    const searchableFields = filterOn.value.length > 0 ? filterOn.value : Object.keys(item)
    return searchableFields.some(field => {
      const val = item[field]
      return val && String(val).toLowerCase().includes(searchLower)
    })
  })
})

const displayedWalletItems = computed(() => filteredWalletItems.value)

const balanceActionSlots = computed(() => {
  if (displayedWalletItems.value.some(item => canDefragment(item))) return 2
  if (displayedWalletItems.value.some(item => canSend(item))) return 1
  return 0
})

const showRewardClaimSlots = computed(() => displayedWalletItems.value.some(item => canClaim(item)))

const visibleSelectedCount = computed(() => {
  return filteredWalletItems.value.filter(item =>
    selectedClaimIds.value.has(item.id) && canClaim(item)
  ).length
})

const hasSelectedClaims = computed(() => visibleSelectedCount.value > 0)

watch([filter, typeFilter], () => {
  selectedClaimIds.value = new Set()
})

watch(() => store.connected, connected => {
  if (connected) store.fetchWalletItems()
})

function findWalletItemByName(name: string): WalletItem | undefined {
  return walletItems.value.find((item) => item.name === name)
}

function hasNativeAssets(name: string): boolean {
  const item = findWalletItemByName(name)
  return item ? Object.keys(item.nativeAssetMap || {}).length > 0 : false
}

function getNativeAssetKeys(name: string): string[] {
  const item = findWalletItemByName(name)
  return item ? Object.keys(item.nativeAssetMap || {}).sort() : []
}

function getNativeAssetAmount(name: string, assetName: string): string {
  const item = findWalletItemByName(name)
  return String(item?.nativeAssetMap?.[assetName] ?? 'Unavailable')
}

function copyToClipboard(value: string) {
  navigator.clipboard.writeText(value).then(
    () => {
      store.toastInfo = { title: 'Payment Address', message: 'Copied to clipboard' }
    },
    () => {
      store.toastError = { title: 'Payment Address', message: 'Copy to clipboard failed.' }
    }
  )
}

function sendAdaClick(name: string) {
  const item = findWalletItemByName(name)
  if (item && canSend(item)) {
    emitter.emit('show-send-ada-modal', { walletItem: item, isClaim: false })
  }
}

function defragmentUtxosClick(name: string) {
  const item = findWalletItemByName(name)
  if (item && canDefragment(item)) {
    emitter.emit('show-send-ada-modal', { walletItem: item, isClaim: false, isDefragment: true })
  }
}

function claimAdaClick(name: string) {
  const item = findWalletItemByName(name)
  if (item && canClaim(item)) {
    emitter.emit('show-send-ada-modal', { walletItem: item, isClaim: true })
  }
}

function toggleClaimSelection(id: number) {
  const item = walletItems.value.find(item => item.id === id)
  if (!item || !canClaim(item)) return
  const newSet = new Set(selectedClaimIds.value)
  if (newSet.has(id)) {
    newSet.delete(id)
  } else {
    newSet.add(id)
  }
  selectedClaimIds.value = newSet
}

function claimMultipleClick() {
  const items = filteredWalletItems.value.filter(item =>
    selectedClaimIds.value.has(item.id) && canClaim(item)
  )
  if (items.length > 0) {
    emitter.emit('show-send-ada-modal', { walletItems: items, isClaim: true, isMultiClaim: true })
    selectedClaimIds.value = new Set()
  }
}

async function deleteItem(name: string) {
  const item = findWalletItemByName(name)
  if (!item) return
  await modalStore.requestConfirmation({
    action: 'delete-wallet-item',
    actionLabel: 'Delete wallet',
    targetLabel: item.name,
    summaryLabel: 'Wallet & balance',
    summaryValue: `Remove ${item.type} wallet, balance ${formatAda(item.paymentAddrLovelace)}`,
    summaryTone: 'rose',
    preserveNote: 'Your wallets remain intact.',
    onAuthorize: async (password) => {
      await store.deleteWalletItem({
        id: item.id,
        spendingPassword: password
      })
    }
  })
}

async function backupClicked() {
  await modalStore.requestConfirmation({
    action: 'backup',
    actionLabel: 'Download backup',
    targetLabel: 'Encrypted Key Archive (jormanager_backup.tar.age)',
    summaryLabel: 'Archive scope',
    summaryValue: `Export ${walletItems.value.length} wallet${walletItems.value.length === 1 ? '' : 's'} and stake pool keys`,
    summaryTone: 'amber',
    onAuthorize: async (password) => {
      await store.downloadBackup(password)
    }
  })
}

function registerStakingAddress(name: string) {
  const item = findWalletItemByName(name)
  if (!item || !balanceReady(item) || item.stakingAddrRegistered !== false) return
  resetStaking()
  stakingAddressForm.value.id = item.id
  stakingAddressForm.value.isRegistration = true
  stakingAddressModalTitle.value = 'Register staking address'
  showStakingModal.value = true
}

function deregisterStakingAddress(name: string) {
  const item = findWalletItemByName(name)
  if (!item || !balanceReady(item) || item.stakingAddrRegistered !== true) return
  resetStaking()
  stakingAddressForm.value.id = item.id
  stakingAddressForm.value.isRegistration = false
  stakingAddressModalTitle.value = 'Deregister staking address'
  showStakingModal.value = true
}

onMounted(() => {
  store.fetchWalletItems()
})

onUnmounted(() => {
  modalStore.cancelIfAction('delete-wallet-item')
  modalStore.cancelIfAction('backup')
  resetStaking()
})
</script>

<style scoped>
.jm-summary-ada {
  font-size: 1.35rem;
}

.jm-sync-banner {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 1rem;
  padding: 1rem 1.25rem;
}

.jm-sync-banner-main {
  flex: 1 1 360px;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 0.45rem;
}

.jm-sync-banner-header {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.6rem;
}

.jm-sync-banner-title {
  font-size: 0.92rem;
  font-weight: 600;
  color: var(--jm-text-primary);
}

.jm-sync-banner-metric {
  font-size: 0.84rem;
  color: var(--jm-cyan);
}

.jm-sync-banner-detail {
  font-size: 0.82rem;
  color: var(--jm-text-secondary);
}

.jm-sync-progress-track {
  width: 100%;
  max-width: 460px;
  height: 4px;
  border-radius: 999px;
  background: var(--jm-bg-input);
  overflow: hidden;
  margin-top: 0.15rem;
}

.jm-sync-progress-fill {
  height: 100%;
  border-radius: 999px;
  background: var(--jm-cyan);
  transition: width 0.25s ease;
}

.jm-sync-banner-actions {
  display: flex;
  align-items: center;
  gap: 0.5rem;
  flex-shrink: 0;
}

.jm-balance-sync-cell {
  display: inline-flex;
  align-items: center;
  justify-content: flex-end;
  gap: 0.6rem;
  white-space: nowrap;
}

.jm-balance-sync-label {
  font-size: 0.8rem;
}

.jm-cli-query-btn {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
  font-size: 0.78rem;
  padding: 0.2rem 0.55rem;
  border-radius: 6px;
  border: 1px solid var(--jm-border-strong);
  background: var(--jm-bg-elevated);
  color: var(--jm-text-primary);
}

.jm-cli-query-btn:hover:not(:disabled) {
  background: var(--jm-bg-hover);
  border-color: var(--jm-border-accent);
  color: var(--jm-cyan);
}

.jm-cli-query-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.jm-kpi-unit {
  font-size: 0.88rem;
  font-weight: 500;
  color: var(--jm-text-secondary);
}

.jm-kpi-status-text {
  font-size: 1.25rem;
  font-weight: 700;
}

.jm-wallet-search {
  min-width: 240px;
  flex: 0 1 320px;
}

.jm-wallet-type-label {
  font-size: 0.84rem;
  font-weight: 500;
}

.jm-mini-copy {
  min-width: 24px;
  min-height: 24px;
  width: 24px;
  height: 24px;
  font-size: 0.72rem;
}

.jm-stake-state-btn {
  font-size: 0.78rem;
  padding: 0.2rem 0.5rem;
}

.jm-stake-pill-btn {
  appearance: none;
  cursor: pointer;
}

.jm-balance-row,
.jm-rewards-row {
  display: grid;
  grid-template-columns: auto;
  justify-content: end;
  align-items: center;
  column-gap: 0.5rem;
  white-space: nowrap;
}

.jm-balance-row--has-actions,
.jm-rewards-row--has-actions {
  grid-template-columns: auto max-content;
}

.jm-balance-amount {
  justify-self: end;
  text-align: end;
}

.jm-balance-actions {
  display: grid;
  grid-template-columns: repeat(2, 30px);
  align-items: center;
  justify-items: center;
  column-gap: 0.25rem;
  inline-size: calc(30px * 2 + 0.25rem);
}

.jm-balance-actions--single {
  grid-template-columns: 30px;
  inline-size: 30px;
}

.jm-balance-action-send {
  grid-column: 1;
}

.jm-balance-action-defrag {
  grid-column: 2;
}

.jm-rewards-actions {
  display: grid;
  grid-template-columns: 30px 20px;
  align-items: center;
  justify-items: center;
  column-gap: 0.35rem;
  inline-size: calc(30px + 20px + 0.35rem);
}

.jm-rewards-action-claim {
  grid-column: 1;
}

.jm-rewards-action-select {
  grid-column: 2;
}

.jm-assets-list {
  display: flex;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 0.5rem;
  border-top: 1px dashed var(--jm-border-subtle);
}

.jm-asset-tag {
  display: inline-flex;
  align-items: center;
  gap: 0.35rem;
  font-size: 0.76rem;
  color: var(--jm-indigo-text);
}

.rewards-checkbox {
  position: relative !important;
  display: inline-flex !important;
  align-items: center;
  justify-content: center;
  min-block-size: auto !important;
  margin: 0 !important;
  padding: 0 !important;
}

.rewards-checkbox :deep(.form-check-input) {
  position: relative !important;
  float: none !important;
  margin: 0 !important;
}
</style>
