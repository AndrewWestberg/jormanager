<template>
  <div>
    <div class="jm-page-header">
      <h1 class="jm-page-title">
        Blocks
      </h1>
      <div class="jm-action-group">
        <BButton
          v-b-tooltip.hover.bottom="'Calculate the VRF block production schedule for your Stake Pools'"
          variant="primary"
          @click="showLeaderLogsModal"
        >
          <font-awesome-icon
            :icon="['fas', 'clipboard-list']"
            aria-hidden="true"
          />
          Calculate block schedule
        </BButton>
      </div>
    </div>

    <!-- Single Layout-Matched Loading Skeleton -->
    <div
      v-if="blocksLoading && blocks.length === 0"
      class="jm-skeleton-table"
      aria-busy="true"
      aria-label="Loading blocks"
    >
      <div
        v-for="n in 5"
        :key="n"
        class="jm-skeleton-row"
      >
        <div
          class="jm-skeleton-block"
          style="height: 18px; width: 45%;"
        />
        <div
          class="jm-skeleton-block"
          style="height: 18px; width: 70%;"
        />
        <div
          class="jm-skeleton-block"
          style="height: 18px; width: 85%;"
        />
        <div
          class="jm-skeleton-block"
          style="height: 18px; width: 50%;"
        />
        <div
          class="jm-skeleton-block"
          style="height: 18px; width: 65%;"
        />
      </div>
    </div>

    <template v-else>
      <!-- Borderless Inline URL-Synced Filter Toolbar -->
      <div class="jm-blocks-toolbar">
        <div class="jm-blocks-selects">
          <div class="jm-inline-field">
            <label
              for="blocks-epoch-select"
              class="jm-inline-label"
            >Epoch</label>
            <BFormSelect
              id="blocks-epoch-select"
              v-model="selectedEpoch"
              size="sm"
              class="jm-inline-select"
              :options="epochOptions"
            >
              <template #first>
                <BFormSelectOption :value="null">
                  Current
                </BFormSelectOption>
              </template>
            </BFormSelect>
          </div>
          <div class="jm-inline-field">
            <label
              for="blocks-pool-select"
              class="jm-inline-label"
            >Stake Pool</label>
            <BFormSelect
              id="blocks-pool-select"
              v-model="selectedPool"
              size="sm"
              class="jm-inline-select"
              :options="coreNodeOptions"
            >
              <template #first>
                <BFormSelectOption :value="null">
                  All
                </BFormSelectOption>
              </template>
            </BFormSelect>
          </div>
        </div>

        <div
          class="jm-chip-group"
          role="group"
          aria-label="Filter blocks by status"
        >
          <button
            v-for="tab in statusTabs"
            :key="tab.key"
            type="button"
            class="jm-chip-btn"
            :class="{ active: statusFilter === tab.key }"
            @click="statusFilter = tab.key"
          >
            {{ tab.label }}
            <span
              class="jm-mono small ms-1"
              :class="tab.count > 0 ? tab.countClass : 'opacity-50'"
            >{{ tab.count }}</span>
          </button>
        </div>

        <div
          v-if="totalRows > 0"
          class="jm-blocks-summary"
        >
          <span
            v-if="finalizedRows > 0"
            class="small jm-text-emerald"
          >
            <span class="jm-mono fw-semibold">{{ successRate.toFixed(1) }}%</span>
            (<span class="jm-mono">{{ forgedRows + completedRows }}/{{ finalizedRows }}</span>)
          </span>
          <span
            v-else
            class="small text-secondary"
          >
            <span class="jm-mono">{{ pendingRows }}</span> pending
          </span>
          <div
            class="jm-dist-bar"
            aria-hidden="true"
          >
            <div
              v-if="forgedRows"
              :style="{ width: pct(forgedRows), background: 'var(--jm-emerald)' }"
            />
            <div
              v-if="completedRows"
              :style="{ width: pct(completedRows), background: 'var(--jm-cyan)' }"
            />
            <div
              v-if="pendingRows"
              :style="{ width: pct(pendingRows), background: 'var(--jm-text-muted)' }"
            />
            <div
              v-if="orphanedRows"
              :style="{ width: pct(orphanedRows), background: 'var(--jm-amber)' }"
            />
            <div
              v-if="missedRows"
              :style="{ width: pct(missedRows), background: 'var(--jm-rose)' }"
            />
          </div>
        </div>
      </div>

      <!-- Dominant Focal Point: Block History Table -->
      <div
        v-if="displayedBlocks.length > 0"
        class="jm-table-wrapper"
        tabindex="0"
        role="region"
        aria-label="Block Production Schedule"
      >
        <BTable
          small
          hover
          striped
          :items="displayedBlocks"
          :fields="fields"
        >
          <template #cell(num)="{ index }">
            <span class="jm-mono text-secondary">{{ displayedBlocks.length - index }}</span>
          </template>
          <template #cell(status)="{ value }">
            <span
              v-if="isStatusException(String(value))"
              class="jm-pill"
              :class="blockExceptionPillClass(String(value))"
            >
              <font-awesome-icon
                :icon="blockIcon(String(value))"
                aria-hidden="true"
              />
              {{ startCase(String(value)) }}
            </span>
            <span
              v-else
              class="jm-block-status-inline"
              :class="blockStatusTextClass(String(value))"
            >
              <font-awesome-icon
                :icon="blockIcon(String(value))"
                aria-hidden="true"
              />
              {{ startCase(String(value)) }}
            </span>
          </template>
          <template #cell(at)="{ value }">
            <span class="jm-mono small">{{ value }}</span>
          </template>
          <template #cell(epoch)="{ value }">
            <span class="jm-mono">{{ value }}</span>
          </template>
          <template #cell(slotInEpoch)="{ value }">
            <span class="jm-mono">{{ Number(value).toLocaleString() }}</span>
          </template>
          <template #cell(slot)="{ value }">
            <span class="jm-mono text-secondary">{{ Number(value).toLocaleString() }}</span>
          </template>
          <template #cell(pool)="{ value }">
            <span class="jm-mono fw-semibold">{{ value }}</span>
          </template>
          <template #cell(hash)="{ value }">
            <a
              v-if="value && String(value) !== '' && blockExplorerUrl(String(value))"
              class="jm-addr-chip jm-mono text-decoration-none"
              :href="blockExplorerUrl(String(value))!"
              target="_explorer"
              rel="noopener noreferrer"
            >
              <span>{{ String(value).substring(0, 8) }}…</span>
              <font-awesome-icon
                :icon="['fas', 'arrow-up-right-from-square']"
                class="small jm-text-cyan"
                aria-hidden="true"
              />
            </a>
            <span
              v-else-if="value && String(value) !== ''"
              class="jm-addr-chip jm-mono"
              :title="String(value)"
            >
              {{ String(value).substring(0, 8) }}…
            </span>
            <span
              v-else
              class="text-secondary"
            >—</span>
          </template>
        </BTable>
      </div>

      <div
        v-else
        class="jm-card jm-empty-state"
      >
        <div class="jm-empty-icon">
          <font-awesome-icon
            :icon="['fas', 'cubes']"
            aria-hidden="true"
          />
        </div>
        <h2 class="h6 mb-1">
          No blocks to display
        </h2>
        <p class="small mb-3">
          {{ blocks.length === 0 ? 'Calculate the block schedule to populate upcoming slots for your Stake Pools.' : 'No blocks match the current epoch, Stake Pool, and status filters.' }}
        </p>
        <BButton
          v-if="statusFilter !== 'all'"
          variant="secondary"
          size="sm"
          @click="statusFilter = 'all'"
        >
          Show all statuses
        </BButton>
        <BButton
          v-else-if="blocks.length === 0"
          variant="primary"
          @click="showLeaderLogsModal"
        >
          <font-awesome-icon
            :icon="['fas', 'clipboard-list']"
            aria-hidden="true"
          />
          Calculate block schedule
        </BButton>
      </div>
    </template>

    <!-- Calculate Block Schedule Modal (inline spending-password step, zero nesting) -->
    <BModal
      id="modal-leader-logs"
      v-model="showLeaderLogs"
      :title="scheduleStep === 1 ? 'Calculate block schedule' : 'Authorize block schedule'"
      :no-close-on-backdrop="true"
      :no-close-on-esc="scheduleBusy"
      :no-header-close="scheduleBusy"
      :no-footer="scheduleStep === 2"
      ok-title="Calculate block schedule"
      @ok.prevent="advanceToScheduleAuth"
      @hidden="resetScheduleModal"
    >
      <BFormGroup
        v-if="scheduleStep === 1"
        label="Epoch scope"
      >
        <BFormRadioGroup v-model="formLeaderLogs.requestType">
          <BFormRadio
            value="currentEpoch"
            class="me-3"
          >
            <font-awesome-icon
              :icon="['fas', 'clipboard-list']"
              class="me-1"
              aria-hidden="true"
            />Current epoch
          </BFormRadio>
          <BFormRadio value="futureEpoch">
            <font-awesome-icon
              :icon="['fas', 'hat-wizard']"
              class="me-1"
              aria-hidden="true"
            />Future epoch
          </BFormRadio>
        </BFormRadioGroup>
      </BFormGroup>

      <SpendingPasswordStep
        v-else
        ref="authStepRef"
        action-label="Calculate block schedule"
        :target-label="pendingScheduleTarget"
        summary-label="Epoch scope"
        :summary-value="pendingScheduleSummary"
        summary-tone="cyan"
        :busy="scheduleBusy"
        :error-message="scheduleAuthError"
        :error-kind="scheduleAuthErrorKind"
        cancel-label="Back"
        :inline="true"
        :show-header="false"
        @submit="submitInlineScheduleAuth"
        @cancel="scheduleStep = 1; clearScheduleAuthError()"
        @clear-validation-error="clearScheduleValidationError"
      />
    </BModal>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted, onUnmounted } from 'vue'
import { storeToRefs } from 'pinia'
import {
  BButton,
  BFormGroup,
  BFormSelect,
  BFormSelectOption,
  BTable,
  BModal,
  BFormRadioGroup,
  BFormRadio,
  type TableFieldRaw
} from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import {
  classifyAuthorizationError,
  type SpendingPasswordErrorKind
} from '@/stores/spendingPasswordModal'
import { useQueryState } from '@/composables/useQueryState'
import { startCase } from '@/utils/filters'
import SpendingPasswordStep from '@/components/SpendingPasswordStep.vue'
import type { Block } from '@/types'

type BlockStatusFilter = 'all' | 'pending' | 'completed' | 'forged' | 'orphaned' | 'missed'

const store = useJorManagerStore()
const { blocks, blocksLoading, liveEpoch } = storeToRefs(store)

const selectedEpoch = useQueryState<number | null>('epoch', {
  defaultValue: null,
  parse: (raw) => {
    const num = Number(raw)
    return Number.isFinite(num) ? num : null
  }
})
const selectedPool = useQueryState<string | null>('pool', {
  defaultValue: null,
  parse: (raw) => raw || null
})
const statusFilter = useQueryState<BlockStatusFilter>('status', {
  defaultValue: 'all',
  parse: (raw) => {
    const allowed: BlockStatusFilter[] = ['all', 'pending', 'completed', 'forged', 'orphaned', 'missed']
    return allowed.includes(raw as BlockStatusFilter) ? (raw as BlockStatusFilter) : 'all'
  }
})

const showLeaderLogs = ref(false)
const scheduleStep = ref<1 | 2>(1)
const scheduleBusy = ref(false)
const scheduleAuthError = ref<string | null>(null)
const scheduleAuthErrorKind = ref<SpendingPasswordErrorKind | null>(null)
const authStepRef = ref<InstanceType<typeof SpendingPasswordStep> | null>(null)
const pendingScheduleTarget = ref('')
const pendingScheduleSummary = ref('')

const formLeaderLogs = ref({
  requestType: 'currentEpoch'
})

const fields: TableFieldRaw<Block>[] = [
  { key: 'num', label: '#', thClass: 'text-end', tdClass: 'text-end' },
  { key: 'status', label: 'Status' },
  { key: 'at', label: 'Timestamp' },
  { key: 'epoch', label: 'Epoch', thClass: 'text-end', tdClass: 'text-end' },
  { key: 'slotInEpoch', label: 'Slot', thClass: 'text-end', tdClass: 'text-end' },
  { key: 'slot', label: 'Full Slot', thClass: 'text-end', tdClass: 'text-end' },
  { key: 'pool', label: 'Stake Pool' },
  {
    key: 'hash',
    label: 'Block Hash',
    formatter: ({ value }) => (value ? String(value).replace(/"/g, '') : '')
  }
]

const epochOptions = computed(() => store.epochSelectOptions)
const coreNodeOptions = computed(() => store.coreNodeSelectOptions)

const cardanoscanBaseUrl = computed<string | null>(() => {
  const defaultNode = store.nodes.find((n) => n.isDefault && !n.isDeleted) ?? store.nodes.find((n) => !n.isDeleted)
  const networkKey =
    (defaultNode?.id != null ? store.nodeIndexStatus[defaultNode.id]?.readState?.networkKey : null) ??
    store.walletNetworkKey ??
    store.chainReadState?.networkKey ??
    Object.keys(store.networkReadStates)[0] ??
    null
  if (networkKey) {
    const magic = networkKey.split(':')[0]
    if (magic === '764824073') return 'https://cardanoscan.io'
    if (magic === '2') return 'https://preview.cardanoscan.io'
    if (magic === '1') return 'https://preprod.cardanoscan.io'
    return null
  }
  const shelleyFile = defaultNode?.genesisShelleyFileId != null
    ? store.files.find((f) => f.id === defaultNode.genesisShelleyFileId)
    : null
  const filename = typeof shelleyFile?.name === 'string' ? shelleyFile.name.toLowerCase() : ''
  if (filename.includes('preview')) return 'https://preview.cardanoscan.io'
  if (filename.includes('preprod')) return 'https://preprod.cardanoscan.io'
  if (filename.includes('mainnet')) return 'https://cardanoscan.io'
  return null
})

function blockExplorerUrl(hash: string): string | null {
  const base = cardanoscanBaseUrl.value
  return base ? `${base}/block/${encodeURIComponent(hash)}` : null
}

const filteredBlocks = computed(() => {
  const targetEpoch = selectedEpoch.value ?? liveEpoch.value
  return blocks.value.filter((block: Block) => {
    const matchPool = selectedPool.value == null || block.pool === selectedPool.value
    const matchEpoch = targetEpoch == null || block.epoch === targetEpoch
    return matchPool && matchEpoch
  })
})

const totalRows = computed(() => filteredBlocks.value.length)
const pendingRows = computed(() => filteredBlocks.value.filter((b: Block) => b.status === 'pending').length)
const forgedRows = computed(() => filteredBlocks.value.filter((b: Block) => b.status === 'forged').length)
const orphanedRows = computed(() => filteredBlocks.value.filter((b: Block) => b.status === 'orphaned').length)
const completedRows = computed(() => filteredBlocks.value.filter((b: Block) => b.status === 'completed').length)
const missedRows = computed(() => filteredBlocks.value.filter((b: Block) => {
  const status = b.status ?? ''
  return status === 'missed' || !['pending', 'forged', 'orphaned', 'completed'].includes(status)
}).length)

const finalizedRows = computed(() => totalRows.value - pendingRows.value)
const successRate = computed(() =>
  finalizedRows.value > 0 ? ((forgedRows.value + completedRows.value) / finalizedRows.value) * 100 : 0
)

const displayedBlocks = computed(() => {
  if (statusFilter.value === 'all') return filteredBlocks.value
  if (statusFilter.value === 'missed') {
    return filteredBlocks.value.filter((b: Block) => {
      const s = b.status ?? ''
      return s === 'missed' || !['pending', 'forged', 'orphaned', 'completed'].includes(s)
    })
  }
  return filteredBlocks.value.filter((b: Block) => b.status === statusFilter.value)
})

const statusTabs = computed(() => [
  { key: 'all' as const, label: 'All', count: totalRows.value, countClass: 'opacity-75' },
  { key: 'pending' as const, label: 'Pending', count: pendingRows.value, countClass: 'opacity-75' },
  { key: 'completed' as const, label: 'Completed', count: completedRows.value, countClass: 'jm-text-cyan' },
  { key: 'forged' as const, label: 'Forged', count: forgedRows.value, countClass: 'jm-text-emerald' },
  { key: 'orphaned' as const, label: 'Orphaned', count: orphanedRows.value, countClass: 'jm-text-amber' },
  { key: 'missed' as const, label: 'Missed', count: missedRows.value, countClass: 'jm-text-rose' }
])

function pct(count: number): string {
  return totalRows.value > 0 ? `${(count / totalRows.value) * 100}%` : '0%'
}

function showLeaderLogsModal() {
  resetScheduleModal()
  showLeaderLogs.value = true
}

function clearScheduleAuthError() {
  scheduleAuthError.value = null
  scheduleAuthErrorKind.value = null
}

function clearScheduleValidationError() {
  if (scheduleAuthErrorKind.value === 'validation') {
    clearScheduleAuthError()
  }
}

function resetScheduleModal() {
  scheduleStep.value = 1
  scheduleBusy.value = false
  clearScheduleAuthError()
  pendingScheduleTarget.value = ''
  pendingScheduleSummary.value = ''
}

function advanceToScheduleAuth() {
  const poolNames = coreNodeOptions.value
    .map(opt => String((opt as { text?: string }).text ?? '').trim())
    .filter(Boolean)
  pendingScheduleTarget.value = poolNames.length > 0 ? poolNames.join(', ') : 'All Stake Pools'
  const requestType = formLeaderLogs.value.requestType
  const isFuture = requestType === 'futureEpoch'
  const epochDesc = isFuture
    ? `Future epoch${liveEpoch.value != null ? ` (${liveEpoch.value + 1})` : ''}`
    : `Current epoch${liveEpoch.value != null ? ` (${liveEpoch.value})` : ''}`
  const poolCountDesc = poolNames.length > 0
    ? `${poolNames.length} stake pool${poolNames.length === 1 ? '' : 's'}`
    : 'active stake pools'
  pendingScheduleSummary.value = `${epochDesc} VRF slot schedule (${poolCountDesc})`
  clearScheduleAuthError()
  scheduleStep.value = 2
}

async function submitInlineScheduleAuth(rawPassword: string) {
  if (scheduleBusy.value) return
  if (rawPassword.trim().length === 0) {
    scheduleAuthErrorKind.value = 'validation'
    scheduleAuthError.value = 'Enter your spending password to continue.'
    authStepRef.value?.focusInput()
    return
  }

  scheduleBusy.value = true
  clearScheduleAuthError()
  try {
    await store.requestLeaderLogs({
      requestType: formLeaderLogs.value.requestType,
      spendingPassword: rawPassword
    })
    showLeaderLogs.value = false
    resetScheduleModal()
  } catch (error) {
    const classified = classifyAuthorizationError(error, '')
    scheduleAuthErrorKind.value = classified.kind
    scheduleAuthError.value = classified.message
    authStepRef.value?.focusInput()
  } finally {
    scheduleBusy.value = false
  }
}

function isStatusException(value: string): boolean {
  return value === 'orphaned' || value === 'missed' || !['pending', 'forged', 'completed'].includes(value)
}

function blockExceptionPillClass(value: string): string {
  return value === 'orphaned' ? 'jm-pill-amber' : 'jm-pill-rose'
}

function blockStatusTextClass(value: string): string {
  switch (value) {
    case 'forged': return 'jm-text-emerald'
    case 'completed': return 'jm-text-cyan'
    default: return 'text-secondary'
  }
}

function blockIcon(value: string): [string, string] {
  switch (value) {
    case 'pending': return ['fas', 'clock']
    case 'forged': return ['fas', 'hammer']
    case 'orphaned': return ['fas', 'ghost']
    case 'completed': return ['fas', 'cube']
    case 'missed':
    default: return ['fas', 'dumpster-fire']
  }
}

onMounted(() => {
  store.requestBlocks()
  store.requestNodes()
})

onUnmounted(() => {
  resetScheduleModal()
})
</script>

<style scoped>
.jm-blocks-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 1rem;
  margin-block-end: 1rem;
  flex-wrap: wrap;
}

.jm-blocks-selects {
  display: flex;
  align-items: center;
  gap: 1rem;
  flex-wrap: wrap;
}

.jm-inline-field {
  display: inline-flex;
  align-items: center;
  gap: 0.5rem;
}

.jm-inline-label {
  font-size: 0.8rem;
  font-weight: 600;
  color: var(--jm-text-secondary);
  white-space: nowrap;
  margin: 0;
}

.jm-inline-select {
  width: auto;
  min-width: 130px;
}

.jm-blocks-summary {
  display: flex;
  align-items: center;
  gap: 0.75rem;
}

.jm-dist-bar {
  width: 120px;
  height: 8px;
  border-radius: var(--jm-radius-pill);
  overflow: hidden;
  display: flex;
  gap: 2px;
  background: var(--jm-bg-input);
}

.jm-block-status-inline {
  display: inline-flex;
  align-items: center;
  gap: 0.375rem;
  font-size: 0.84rem;
  font-weight: 500;
  white-space: nowrap;
}
</style>
