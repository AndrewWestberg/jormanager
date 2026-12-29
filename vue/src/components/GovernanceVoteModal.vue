<template>
  <BModal
    :model-value="modelValue"
    :title="pendingVote ? 'Authorize governance vote' : 'Cast governance vote'"
    size="lg"
    :no-close-on-backdrop="true"
    :no-close-on-esc="busy"
    :no-header-close="busy"
    :no-footer="Boolean(pendingVote)"
    @update:model-value="emit('update:modelValue', $event)"
    @hidden="resetForm"
  >
    <!-- Inline Spending-Password Step (no nested modal) -->
    <SpendingPasswordStep
      v-if="pendingVote"
      ref="authStepRef"
      action-label="Cast vote"
      :target-label="pendingVote.shortGovId"
      summary-label="Votes & fee"
      :summary-value="pendingVote.summaryValue"
      summary-tone="cyan"
      :busy="busy"
      :error-message="authErrorMessage"
      :error-kind="authErrorKind"
      cancel-label="Back"
      :inline="true"
      :show-header="false"
      @submit="submitInlineVote"
      @cancel="cancelInlineVote"
      @clear-validation-error="clearInlineValidationError"
    />

    <template v-else>
      <div
        v-if="reviewError"
        class="alert alert-danger"
        role="alert"
      >
        {{ reviewError }}
      </div>
      <fieldset :disabled="busy">
        <div class="mb-4">
          <BFormGroup
            label="Fees account"
            label-cols-md="4"
            class="mb-3"
          >
            <BFormSelect
              v-model="feesAccountId"
              :options="feeAccountOptions"
              :state="feesAccountId !== null"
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
              <span>Governance action ID</span>
              <span
                v-b-tooltip.hover.top="'Bech32 governance action identifier starting with gov_action1.'"
                class="jm-help-tip"
                tabindex="0"
                role="img"
                aria-label="Bech32 governance action identifier starting with gov_action1"
              >
                <font-awesome-icon
                  :icon="['fas', 'circle-question']"
                  aria-hidden="true"
                />
              </span>
            </template>
            <BFormInput
              v-model="govActionId"
              placeholder="gov_action1..."
              class="jm-mono"
              :state="govActionIdState"
            />
            <BFormInvalidFeedback>
              Invalid format. Must be bech32 format starting with "gov_action1"
            </BFormInvalidFeedback>
          </BFormGroup>

          <BFormGroup
            label-for="governance-vote-rationale"
            label-cols-md="4"
          >
            <template #label>
              <span>Rationale (optional)</span>
              <span
                v-b-tooltip.hover.top="'Published publicly and attached to every Stake Pool vote below, even if choices differ. Publication may remain if the transaction fails.'"
                class="jm-help-tip"
                tabindex="0"
                role="img"
                aria-label="Published publicly and attached to every Stake Pool vote below"
              >
                <font-awesome-icon
                  :icon="['fas', 'circle-question']"
                  aria-hidden="true"
                />
              </span>
            </template>
            <BFormTextarea
              id="governance-vote-rationale"
              v-model="rationale"
              rows="3"
            />
          </BFormGroup>
        </div>

        <div class="jm-section-divider">
          <div class="d-flex align-items-center justify-content-between flex-wrap gap-2 mb-3">
            <h2 class="jm-sub-panel-title mb-0">
              Block Producer votes
            </h2>
            <div class="d-flex align-items-center gap-3 small text-secondary flex-wrap">
              <span>Yes <strong class="jm-mono jm-text-emerald">{{ voteTally.YES }}</strong></span>
              <span>No <strong class="jm-mono text-light">{{ voteTally.NO }}</strong></span>
              <span>Abstain <strong class="jm-mono text-light">{{ voteTally.ABSTAIN }}</strong></span>
            </div>
          </div>

          <div
            v-if="coreNodes.length > 1"
            class="d-flex align-items-center gap-2 mb-3 flex-wrap"
          >
            <span class="small text-secondary">Set all:</span>
            <BButton
              variant="secondary"
              size="sm"
              @click="setAllVotes('YES')"
            >
              All Yes
            </BButton>
            <BButton
              variant="secondary"
              size="sm"
              @click="setAllVotes('NO')"
            >
              All No
            </BButton>
            <BButton
              variant="secondary"
              size="sm"
              @click="setAllVotes('ABSTAIN')"
            >
              All Abstain
            </BButton>
          </div>

          <div
            class="jm-table-wrapper"
            tabindex="0"
            role="region"
            aria-label="Stake Pool votes"
          >
            <BTable
              :items="coreNodesWithVotes"
              :fields="nodeFields"
              small
              striped
              hover
              responsive
            >
              <template #cell(name)="{ item }">
                <span class="d-inline-flex align-items-center gap-2">
                  <span
                    class="jm-dot"
                    :style="{ backgroundColor: item.color }"
                    aria-hidden="true"
                  />
                  <strong class="jm-mono">{{ item.name }}</strong>
                </span>
              </template>
              <template #cell(poolId)="{ item }">
                <span class="jm-mono text-secondary small">{{ truncatePoolId(item.poolId) }}</span>
              </template>
              <template #cell(vote)="{ item }">
                <BFormSelect
                  v-model="nodeVotes[item.id]"
                  :options="voteOptions"
                  size="sm"
                  :state="nodeVotes[item.id] !== undefined"
                />
              </template>
            </BTable>
          </div>
        </div>
      </fieldset>
    </template>

    <template #footer>
      <BButton
        variant="secondary"
        @click="handleCancel"
      >
        Cancel
      </BButton>
      <BButton
        variant="primary"
        :disabled="busy || !walletReady || !isValidGovActionId || feesAccountId === null || !coreNodes.length"
        @click="reviewVote"
      >
        Cast vote
      </BButton>
    </template>
  </BModal>
</template>

<script setup lang="ts">
import { generateUUID } from '@/utils/filters'
import { ref, computed, watch, onMounted, onUnmounted } from 'vue'
import { storeToRefs } from 'pinia'
import {
  BModal,
  BFormGroup,
  BFormInput,
  BFormTextarea,
  BFormSelect,
  BFormSelectOption,
  BFormInvalidFeedback,
  BTable,
  BButton
} from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import {
  classifyAuthorizationError,
  type SpendingPasswordErrorKind
} from '@/stores/spendingPasswordModal'
import SpendingPasswordStep from '@/components/SpendingPasswordStep.vue'

const props = defineProps<{
  modelValue: boolean
}>()

const emit = defineEmits<{
  (e: 'update:modelValue', value: boolean): void
}>()

const store = useJorManagerStore()
const { nodes } = storeToRefs(store)

const authStepRef = ref<InstanceType<typeof SpendingPasswordStep> | null>(null)

// Form state
const govActionId = ref('')
const rationale = ref('')
const nodeVotes = ref<Record<number, 'YES' | 'NO' | 'ABSTAIN'>>({})
const feesAccountId = ref<number | null>(null)
const reviewError = ref('')
const busy = ref(false)
const walletReady = computed(() => store.connected)
let reviewGeneration = 0
let requestId = ''

interface PendingVoteAuth {
  requestId: string
  signature: string
  generation: number
  shortGovId: string
  summaryValue: string
  request: {
    govActionId: string
    votes: Array<{ nodeId: number | undefined; vote: 'YES' | 'NO' | 'ABSTAIN' }>
    feesAccountId: number
    rationale: string | null
  }
}

const pendingVote = ref<PendingVoteAuth | null>(null)
const authErrorMessage = ref<string | null>(null)
const authErrorKind = ref<SpendingPasswordErrorKind | null>(null)

function formSignature() {
  return JSON.stringify([govActionId.value, rationale.value, feesAccountId.value, nodeVotes.value])
}
watch(formSignature, () => { requestId = '' }, { flush: 'sync' })

function reviewVote() {
  if (busy.value || !walletReady.value || !isValidGovActionId.value || feesAccountId.value === null ||
      !feeAccountOptions.value.some(option => option.value === feesAccountId.value) ||
      !coreNodes.value.length || coreNodes.value.some(node => !node.id || !nodeVotes.value[node.id])) return
  requestId ||= generateUUID()
  const req = {
    govActionId: govActionId.value.trim(),
    votes: coreNodes.value.map(node => ({ nodeId: node.id, vote: nodeVotes.value[node.id!] })),
    feesAccountId: feesAccountId.value,
    rationale: rationale.value.trim() || null
  }
  const rawId = req.govActionId
  const shortGovId = rawId.length > 26 ? `${rawId.slice(0, 16)}…${rawId.slice(-8)}` : rawId
  const feePayerText = feeAccountOptions.value.find(o => o.value === feesAccountId.value)?.text || `Account #${feesAccountId.value}`
  const summaryValue = `${coreNodes.value.length} stake pool${coreNodes.value.length === 1 ? '' : 's'} (Yes ${voteTally.value.YES}, No ${voteTally.value.NO}, Abstain ${voteTally.value.ABSTAIN}), fee payer ${feePayerText}`

  authErrorMessage.value = null
  authErrorKind.value = null
  pendingVote.value = {
    requestId,
    signature: formSignature(),
    generation: reviewGeneration,
    shortGovId,
    summaryValue,
    request: req
  }
}

function cancelInlineVote() {
  if (busy.value) return
  pendingVote.value = null
  authErrorMessage.value = null
  authErrorKind.value = null
}

function clearInlineValidationError() {
  if (authErrorKind.value === 'validation') {
    authErrorMessage.value = null
    authErrorKind.value = null
  }
}

async function submitInlineVote(rawPassword: string) {
  if (!pendingVote.value || busy.value) return
  if (rawPassword.trim().length === 0) {
    authErrorKind.value = 'validation'
    authErrorMessage.value = 'Enter your spending password to continue.'
    authStepRef.value?.focusInput()
    return
  }

  const pending = pendingVote.value
  if (
    !props.modelValue ||
    !walletReady.value ||
    pending.generation !== reviewGeneration ||
    pending.requestId !== requestId ||
    pending.signature !== formSignature() ||
    !feeAccountOptions.value.some(option => option.value === feesAccountId.value) ||
    !coreNodes.value.length ||
    JSON.stringify(coreNodes.value.map(node => ({ nodeId: node.id, vote: nodeVotes.value[node.id!] }))) !==
      JSON.stringify(pending.request.votes)
  ) {
    authErrorKind.value = 'server'
    authErrorMessage.value = 'Vote selection or wallet state changed; go back to review and submit again.'
    return
  }

  busy.value = true
  reviewError.value = ''
  authErrorMessage.value = null
  authErrorKind.value = null
  try {
    const result = await store.submitGovernance(pending.requestId, pending.request, rawPassword)
    if (result.state !== 'submitted' && result.state !== 'confirmed') {
      throw new Error(`Transaction ${result.txId}: ${result.state}`)
    }
    if (pending.generation === reviewGeneration) {
      store.toastInfo = { title: 'Vote submitted', message: result.txId }
      emit('update:modelValue', false)
    }
  } catch (e) {
    if (pending.generation === reviewGeneration) {
      const classified = classifyAuthorizationError(e, '')
      authErrorKind.value = classified.kind
      authErrorMessage.value = classified.message
      reviewError.value = e instanceof Error ? e.message : String(e)
      authStepRef.value?.focusInput()
    }
  } finally {
    if (pending.generation === reviewGeneration) busy.value = false
  }
}

const voteOptions = [
  { value: 'YES', text: 'Yes' },
  { value: 'NO', text: 'No' },
  { value: 'ABSTAIN', text: 'Abstain' }
]

const nodeFields = [
  { key: 'name', label: 'Block Producer', sortable: true },
  { key: 'poolId', label: 'Pool ID' },
  { key: 'vote', label: 'Vote', thClass: 'text-center', tdClass: 'text-center' }
]

const coreNodes = computed(() => {
  return nodes.value.filter((node) => node.type !== 'relay' && !node.isDeleted)
})

const coreNodesWithVotes = computed(() => {
  return coreNodes.value.map((node) => ({
    id: node.id,
    name: node.name,
    color: node.color,
    poolId: node.poolId,
    vote: nodeVotes.value[node.id!] || 'ABSTAIN'
  }))
})

const voteTally = computed(() => {
  const counts = { YES: 0, NO: 0, ABSTAIN: 0 }
  for (const node of coreNodes.value) {
    const choice = nodeVotes.value[node.id!] || 'ABSTAIN'
    counts[choice] += 1
  }
  return counts
})

function setAllVotes(choice: 'YES' | 'NO' | 'ABSTAIN') {
  for (const node of coreNodes.value) {
    if (node.id != null) nodeVotes.value[node.id] = choice
  }
}

const feeAccountOptions = computed(() => store.walletItems
  .filter(item => item.type !== 'address' && item.hasPaymentKeys)
  .map(item => {
    const value = String(item.paymentAddrLovelace)
    const amount = typeof item.paymentAddrLovelace === 'string' && /^\d+$/.test(value)
      ? BigInt(value) : null
    const balance = amount === null ? 'Unavailable' : `₳${amount / 1000000n}.${(amount % 1000000n).toString().padStart(6, '0')}`
    return { value: item.id, text: `${item.name} - ${balance}` }
  }).sort((a, b) => a.text.localeCompare(b.text)))

const isValidGovActionId = computed(() => {
  const id = govActionId.value.trim()
  if (!id) return false
  return /^gov_action1[a-z0-9]{50,}$/i.test(id)
})

const govActionIdState = computed(() => {
  if (!govActionId.value) return null
  return isValidGovActionId.value
})

function truncatePoolId(poolId?: string | null): string {
  if (!poolId || poolId.length < 20) return poolId || '-'
  return `${poolId.substring(0, 10)}...${poolId.substring(poolId.length - 6)}`
}

function initializeDefaultVotes() {
  coreNodes.value.forEach((node) => {
    if (nodeVotes.value[node.id!] === undefined) {
      nodeVotes.value[node.id!] = 'ABSTAIN'
    }
  })
}

function resetForm() {
  reviewGeneration++
  busy.value = false
  requestId = ''
  reviewError.value = ''
  pendingVote.value = null
  authErrorMessage.value = null
  authErrorKind.value = null
  govActionId.value = ''
  rationale.value = ''
  nodeVotes.value = {}
  feesAccountId.value = null
  initializeDefaultVotes()
}

function handleCancel() {
  emit('update:modelValue', false)
}

watch(
  () => props.modelValue,
  (newValue) => {
    if (newValue) {
      initializeDefaultVotes()
    }
  }
)

onMounted(() => {
  initializeDefaultVotes()
})
onUnmounted(() => {
  pendingVote.value = null
})
</script>
