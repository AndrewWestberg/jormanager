<template>
  <div>
    <BModal
      id="modal-send-ada"
      v-model="isVisible"
      :title="pendingSendAuth ? 'Authorize transaction' : modalTitle"
      size="xl"
      :no-close-on-backdrop="true"
      :no-close-on-esc="reviewing"
      :no-header-close="reviewing"
      :no-footer="Boolean(pendingSendAuth)"
      @ok.prevent
      @hidden="clearFormSendAda"
    >
      <template #footer="{ cancel }">
        <div class="w-100 d-flex justify-content-between align-items-center flex-wrap gap-2">
          <BButton
            variant="secondary"
            :disabled="reviewing || isDefragment"
            @click="addPaymentEntry"
          >
            <font-awesome-icon
              :icon="['fas', 'plus']"
              aria-hidden="true"
            />
            Add recipient
          </BButton>
          <div class="jm-action-group">
            <BButton
              variant="secondary"
              @click="cancel()"
            >
              Cancel
            </BButton>
            <BButton
              variant="primary"
              :disabled="reviewing || !store.connected || !sourcesReady || !feeReady"
              @click="reviewSend"
            >
              {{ reviewing ? 'Submitting…' : primaryActionLabel }}
            </BButton>
          </div>
        </div>
      </template>

      <!-- Inline Spending-Password Step (no nested modal) -->
      <SpendingPasswordStep
        v-if="pendingSendAuth"
        ref="sendAuthStepRef"
        :action-label="pendingSendAuth.actionLabel"
        :target-label="pendingSendAuth.targetLabel"
        summary-label="Amount & fee"
        :summary-value="pendingSendAuth.summaryValue"
        summary-tone="cyan"
        :busy="reviewing"
        :error-message="sendAuthError"
        :error-kind="sendAuthErrorKind"
        cancel-label="Back"
        :inline="true"
        :show-header="false"
        @submit="submitInlineSendAuth"
        @cancel="cancelInlineSendAuth"
        @clear-validation-error="clearSendValidationError"
      />

      <template v-else>
        <div
          v-if="reviewError"
          class="alert alert-danger"
          role="alert"
        >
          {{ reviewError }}
        </div>

        <!-- Transaction Telemetry Summary Strip (shown once here, not duplicated in modal title) -->
        <div class="jm-tx-strip mb-3">
          <div class="jm-sub-panel jm-tx-stat">
            <span class="jm-kpi-label">{{ formSendAda.isClaim ? 'Claiming total' : 'Available source' }}</span>
            <span class="jm-mono fw-bold">{{ formatAda(sendingAmount) }}</span>
          </div>
          <div class="jm-sub-panel jm-tx-stat">
            <span class="jm-kpi-label">Transaction fee</span>
            <span
              v-if="calculatingFee"
              class="jm-mono fw-bold jm-text-cyan"
              data-testid="fee-calculating-label"
            >Calculating…</span>
            <span
              v-else
              class="jm-mono fw-bold jm-text-amber"
            >{{ formatAda(store.txFee) }}</span>
          </div>
          <div class="jm-sub-panel jm-tx-stat">
            <span class="jm-kpi-label">Remaining change</span>
            <span
              class="jm-mono fw-bold"
              :class="remainingChangeClass"
            >{{ formatAda(remainingChangeAda) }}</span>
          </div>
        </div>

        <div
          v-if="formSendAda.isClaim && calculatingFee"
          class="jm-sub-panel mb-3 small jm-text-cyan"
          data-testid="tx-plan-loading"
          role="status"
          aria-live="polite"
        >
          <div class="d-flex flex-wrap justify-content-between align-items-center gap-2">
            <span>
              <font-awesome-icon
                :icon="['fas', 'layer-group']"
                class="me-1"
                aria-hidden="true"
              />
              <strong>Calculating claim fee…</strong>
            </span>
          </div>
          <progress
            class="jm-budget-progress mt-2"
            aria-label="Calculating claim fee"
          />
        </div>

        <BForm
          ref="sendAdaForm"
          @submit.stop.prevent
        >
          <fieldset :disabled="reviewing">
            <div
              v-if="!formSendAda.isClaim"
              class="jm-sub-panel mb-3"
            >
              <BFormGroup
                label-for="wallet-selection-mode"
                label-cols-md="3"
                label-align-md="end"
                class="mb-0"
              >
                <template #label>
                  <span>Coin selection</span>
                  <span
                    v-b-tooltip.hover.top="coinSelectionTooltip"
                    class="jm-help-tip"
                    tabindex="0"
                    role="img"
                    :aria-label="coinSelectionTooltip"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'circle-question']"
                      aria-hidden="true"
                    />
                  </span>
                </template>
                <BFormRadioGroup
                  id="wallet-selection-mode"
                  v-model="formSendAda.selectionMode"
                  aria-label="Coin selection"
                  class="pt-2"
                  data-testid="selection-mode-group"
                >
                  <BFormRadio
                    value="STANDARD"
                    class="me-4"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'dice-d20']"
                      class="me-1 jm-text-cyan"
                      aria-hidden="true"
                    />
                    Standard
                  </BFormRadio>
                  <BFormRadio
                    value="DEFRAGMENT"
                    :disabled="!canDefragmentSource"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'compress-arrows-alt']"
                      class="me-1 jm-text-cyan"
                      aria-hidden="true"
                    />
                    Defragment UTxOs
                  </BFormRadio>
                </BFormRadioGroup>
              </BFormGroup>

              <div
                v-if="calculatingFee"
                class="mt-3 pt-2 border-top small jm-text-cyan"
                data-testid="tx-plan-loading"
                role="status"
                aria-live="polite"
              >
                <div class="d-flex flex-wrap justify-content-between align-items-center gap-2">
                  <span>
                    <font-awesome-icon
                      :icon="['fas', 'layer-group']"
                      class="me-1"
                      aria-hidden="true"
                    />
                    <strong>{{ isDefragment ? 'Planning UTxO defragmentation & fee…' : 'Calculating transaction plan & fee…' }}</strong>
                  </span>
                </div>
                <progress
                  class="jm-budget-progress mt-2"
                  :aria-label="isDefragment ? 'Planning UTxO defragmentation and fee' : 'Calculating transaction plan and fee'"
                />
              </div>

              <div
                v-else-if="feeReady && store.planInputCount > 0"
                class="mt-3 pt-2 border-top small"
                :class="store.planSelectionMode === 'DEFRAGMENT' ? 'jm-text-cyan' : 'text-light'"
                data-testid="tx-plan-summary"
                role="status"
                aria-live="polite"
              >
                <div class="d-flex flex-wrap justify-content-between align-items-center gap-2">
                  <span>
                    <font-awesome-icon
                      :icon="['fas', 'layer-group']"
                      class="me-1"
                      aria-hidden="true"
                    />
                    <strong>Planned UTxOs:</strong>
                    <span class="jm-mono ms-1">{{ store.planInputCount }} input{{ store.planInputCount === 1 ? '' : 's' }} &rarr; {{ store.planOutputCount }} output{{ store.planOutputCount === 1 ? '' : 's' }}</span>
                  </span>
                  <span
                    class="jm-mono"
                    title="Compared with the default transaction size limit"
                  >
                    <strong>Estimated size:</strong> {{ store.planEstimatedTxSize.toLocaleString() }} / {{ defaultMaxTxBytes.toLocaleString() }} bytes
                    ({{ txSizePercent.toFixed(1) }}%)
                  </span>
                </div>
                <progress
                  class="jm-budget-progress mt-2"
                  :class="txSizeBarClass"
                  :value="Math.min(defaultMaxTxBytes, store.planEstimatedTxSize)"
                  :max="defaultMaxTxBytes"
                  :aria-label="`Estimated transaction size: ${store.planEstimatedTxSize.toLocaleString()} of ${defaultMaxTxBytes.toLocaleString()} bytes`"
                />
              </div>
            </div>

            <div class="jm-accordion-stack">
              <BCard
                v-for="(toAccount, index) in isDefragment ? [] : formSendAda.toAccounts"
                :key="index"
                no-body
                class="mb-3 jm-accordion-card"
                :class="{
                  'jm-accordion-card-invalid': entryHeaderStatus(index, toAccount) === 'invalid',
                  'jm-accordion-card-open': openIndex === index
                }"
              >
                <BCardHeader
                  tag="header"
                  class="p-0 jm-accordion-header"
                >
                  <button
                    type="button"
                    class="jm-accordion-trigger"
                    :aria-expanded="openIndex === index"
                    :aria-controls="'accordion-' + index"
                    @click="toggleAccordion(index)"
                  >
                    <div class="jm-accordion-summary">
                      <div class="jm-accordion-primary">
                        <font-awesome-icon
                          :icon="entryStatusIcon(index, toAccount)"
                          :class="entryStatusIconClass(index, toAccount)"
                          aria-hidden="true"
                        />
                        <span class="jm-accordion-title">{{ recipientSummaryLabel(index, toAccount) }}</span>
                        <span
                          v-if="entryAllocationLabel(index, toAccount)"
                          class="jm-mono jm-accordion-allocation"
                        >{{ entryAllocationLabel(index, toAccount) }}</span>
                        <span
                          v-if="feePayerId === toAccount.account && toAccount.destination === 'account'"
                          class="jm-pill jm-pill-cyan"
                        >Fee payer</span>
                        <span
                          v-if="entryHeaderStatus(index, toAccount) === 'invalid'"
                          class="jm-accordion-error-label"
                        >Needs attention</span>
                      </div>
                      <div class="jm-accordion-meta">
                        <span>Available <strong class="jm-mono">{{ entryAvailableLabel(index, toAccount.currency) }}</strong></span>
                        <span>Remaining <strong class="jm-mono">{{ entryRemainingLabel(index, toAccount.currency) }}</strong></span>
                      </div>
                    </div>
                    <font-awesome-icon
                      :icon="['fas', 'chevron-down']"
                      class="jm-accordion-chevron transition-transform"
                      :class="{ 'rotate-180': openIndex === index }"
                      aria-hidden="true"
                    />
                  </button>
                  <button
                    v-if="index > 0"
                    type="button"
                    class="jm-accordion-remove"
                    :aria-label="`Remove recipient ${index + 1}`"
                    :title="`Remove recipient ${index + 1}`"
                    @click.stop="removePaymentEntry(index)"
                  >
                    <font-awesome-icon
                      :icon="['fas', 'times']"
                      aria-hidden="true"
                    />
                  </button>
                </BCardHeader>
                <BCollapse
                  :id="'accordion-' + index"
                  :model-value="openIndex === index"
                >
                  <BCardBody>
                    <BFormGroup
                      label="Currency"
                      :label-for="`send-currency-${index}`"
                      label-cols-md="3"
                      label-align-md="end"
                      class="mb-3"
                    >
                      <BFormSelect
                        :id="`send-currency-${index}`"
                        v-model="toAccount.currency"
                        :options="currencyOptions"
                        @change="onCurrencyChange(toAccount)"
                      />
                    </BFormGroup>

                    <BFormGroup
                      label="Destination"
                      label-cols-md="3"
                      label-align-md="end"
                      class="mb-3"
                    >
                      <BFormRadioGroup
                        v-model="toAccount.destination"
                        class="pt-2"
                        @change="onDestinationChange(toAccount)"
                      >
                        <BFormRadio
                          value="account"
                          class="me-3"
                        >
                          Account
                        </BFormRadio>
                        <BFormRadio value="address">
                          Address
                        </BFormRadio>
                      </BFormRadioGroup>
                    </BFormGroup>

                    <BFormGroup
                      v-show="toAccount.destination === 'account'"
                      label="To account"
                      :label-for="`send-account-${index}`"
                      label-cols-md="3"
                      label-align-md="end"
                      class="mb-3"
                    >
                      <BFormSelect
                        :id="`send-account-${index}`"
                        v-model="toAccount.account"
                        :state="accountValidationState(index, toAccount)"
                        :options="paymentOptions"
                        @change="markFieldTouched(index, 'account')"
                        @blur="markFieldTouched(index, 'account')"
                      >
                        <template #first>
                          <BFormSelectOption
                            :value="null"
                            disabled
                          >
                            -- Please select an option --
                          </BFormSelectOption>
                        </template>
                      </BFormSelect>
                      <BFormInvalidFeedback>Select a destination account.</BFormInvalidFeedback>
                    </BFormGroup>

                    <BFormGroup
                      v-show="toAccount.destination === 'address'"
                      label="To address"
                      :label-for="`send-address-${index}`"
                      label-cols-md="3"
                      label-align-md="end"
                      class="mb-3"
                    >
                      <BFormInput
                        :id="`send-address-${index}`"
                        v-model.trim="toAccount.address"
                        :state="addressValidationState(index, toAccount)"
                        placeholder="e.g. addr1v805z8cn8z...xrrqj4t30l"
                        class="jm-mono"
                        autocorrect="off"
                        autocapitalize="none"
                        spellcheck="false"
                        @blur="markFieldTouched(index, 'address')"
                      />
                      <BFormInvalidFeedback>Enter a valid wallet address.</BFormInvalidFeedback>
                    </BFormGroup>

                    <BFormGroup
                      label="Entry type"
                      label-cols-md="3"
                      label-align-md="end"
                      class="mb-3"
                    >
                      <BFormRadioGroup
                        v-model="toAccount.type"
                        :state="typeValidationState(index, toAccount)"
                        class="pt-2"
                        @change="onTypeChange(index, toAccount)"
                      >
                        <BFormRadio
                          value="amount"
                          class="me-3"
                        >
                          <font-awesome-icon
                            :icon="['fas', 'weight-hanging']"
                            class="me-1 jm-text-cyan"
                            aria-hidden="true"
                          />Amount
                        </BFormRadio>
                        <BFormRadio value="percent">
                          <font-awesome-icon
                            :icon="['fas', 'balance-scale-right']"
                            class="me-1 jm-text-cyan"
                            aria-hidden="true"
                          />Percent
                        </BFormRadio>
                      </BFormRadioGroup>
                      <BFormInvalidFeedback :state="typeValidationState(index, toAccount)">
                        Select amount or percent.
                      </BFormInvalidFeedback>
                    </BFormGroup>

                    <BFormGroup
                      v-show="toAccount.type === 'amount'"
                      label="Amount"
                      :label-for="`send-amount-${index}`"
                      label-cols-md="3"
                      label-align-md="end"
                      class="mb-3"
                    >
                      <BFormInput
                        :id="`send-amount-${index}`"
                        v-model.trim="toAccount.amount"
                        :state="amountValidationState(index, toAccount)"
                        :placeholder="amountPlaceholder(toAccount.currency)"
                        class="jm-mono"
                        inputmode="decimal"
                        @blur="markFieldTouched(index, 'amount')"
                      />
                      <BFormInvalidFeedback>
                        Enter an amount between {{ minAmountLabel(toAccount.currency) }} and {{ amountRemainingLabel(index, toAccount.currency) }}
                      </BFormInvalidFeedback>
                    </BFormGroup>

                    <BFormGroup
                      v-show="toAccount.type === 'percent'"
                      label="Percent"
                      :label-for="`send-percent-${index}`"
                      label-cols-md="3"
                      label-align-md="end"
                      class="mb-0"
                    >
                      <div class="jm-percent-control">
                        <BFormInput
                          :id="`send-percent-${index}`"
                          v-model="toAccount.percent"
                          type="range"
                          min="0"
                          max="100"
                          step="1"
                          :style="{ '--jm-range-progress': `${toAccount.percent}%` }"
                          :state="percentValidationState(index, toAccount)"
                          @change="markFieldTouched(index, 'percent')"
                        />
                        <span class="jm-mono jm-percent-readout">
                          {{ percentLabel(index, toAccount.percent, toAccount.currency) }}
                        </span>
                      </div>
                      <BFormInvalidFeedback :state="percentValidationState(index, toAccount)">
                        {{ percentInvalidMessage(index, toAccount) }}
                      </BFormInvalidFeedback>
                    </BFormGroup>
                  </BCardBody>
                </BCollapse>
              </BCard>

              <!-- Metadata Card -->
              <BCard
                no-body
                class="mb-1 jm-accordion-card"
                :class="{
                  'jm-accordion-card-invalid': metadataHeaderStatus === 'invalid',
                  'jm-accordion-card-open': metadataOpen
                }"
              >
                <BCardHeader
                  tag="header"
                  class="p-0 jm-accordion-header"
                >
                  <button
                    type="button"
                    class="jm-accordion-trigger"
                    :aria-expanded="metadataOpen"
                    aria-controls="accordion-metadata"
                    @click="toggleMetadata"
                  >
                    <div class="jm-accordion-summary">
                      <div class="jm-accordion-primary">
                        <font-awesome-icon
                          v-if="metadataHeaderStatus === 'valid'"
                          :icon="['fas', 'check-circle']"
                          class="jm-text-emerald"
                          aria-hidden="true"
                        />
                        <font-awesome-icon
                          v-else-if="metadataHeaderStatus === 'invalid'"
                          :icon="['fas', 'exclamation-triangle']"
                          class="jm-text-rose"
                          aria-hidden="true"
                        />
                        <span class="jm-accordion-title">Transaction metadata (optional JSON)</span>
                        <span
                          v-if="metadataHeaderStatus === 'invalid'"
                          class="jm-accordion-error-label"
                        >Invalid JSON</span>
                      </div>
                      <div
                        v-if="metadataHeaderStatus === 'valid'"
                        class="jm-accordion-meta"
                      >
                        <span class="jm-text-emerald">JSON added</span>
                      </div>
                    </div>
                    <font-awesome-icon
                      :icon="['fas', 'chevron-down']"
                      class="jm-accordion-chevron transition-transform"
                      :class="{ 'rotate-180': metadataOpen }"
                      aria-hidden="true"
                    />
                  </button>
                </BCardHeader>
                <BCollapse
                  id="accordion-metadata"
                  v-model="metadataOpen"
                >
                  <BCardBody>
                    <BFormGroup
                      label="Metadata"
                      label-for="send-metadata"
                      label-cols-md="3"
                      label-align-md="end"
                      class="mb-0"
                    >
                      <BFormTextarea
                        id="send-metadata"
                        v-model="formSendAda.metadata"
                        :state="metadataValidationState"
                        rows="5"
                        class="jm-mono"
                        autocorrect="off"
                        autocapitalize="none"
                        spellcheck="false"
                        :placeholder="metadataPlaceholder"
                        @blur="metadataTouched = true"
                      />
                      <BFormInvalidFeedback>{{ metadataError }}</BFormInvalidFeedback>
                    </BFormGroup>
                  </BCardBody>
                </BCollapse>
              </BCard>
            </div>
          </fieldset>
        </BForm>
      </template>
    </BModal>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted, onUnmounted, watch } from 'vue'
import { storeToRefs } from 'pinia'
import bs58 from 'bs58check'
import {
  BModal,
  BButton,
  BForm,
  BFormGroup,
  BFormInput,
  BFormSelect,
  BFormSelectOption,
  BFormRadioGroup,
  BFormRadio,
  BFormTextarea,
  BFormInvalidFeedback,
  BCard,
  BCardHeader,
  BCardBody,
  BCollapse
} from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import {
  classifyAuthorizationError,
  type SpendingPasswordErrorKind
} from '@/stores/spendingPasswordModal'
import { useEventBus } from '@/composables/useEventBus'
import { generateUUID } from '@/utils/filters'
import SpendingPasswordStep from '@/components/SpendingPasswordStep.vue'
import type { SelectionMode, WalletItem } from '@/types'

interface ToAccount {
  currency: string
  destination: 'account' | 'address'
  account: number | null
  address: string
  type: 'amount' | 'percent' | null
  amount: string | null
  percent: number
}

const defaultMaxTxBytes = 16_384

const store = useJorManagerStore()
const { walletItems } = storeToRefs(store)
const emitter = useEventBus()

const isVisible = ref(false)
const reviewing = computed(() => store.walletSubmitting)
const reviewError = ref('')

const sendAuthStepRef = ref<InstanceType<typeof SpendingPasswordStep> | null>(null)
const sendAuthError = ref<string | null>(null)
const sendAuthErrorKind = ref<SpendingPasswordErrorKind | null>(null)
interface PendingSendAuth {
  expectedFeesUUID: string
  actionLabel: string
  targetLabel: string
  summaryValue: string
}
const pendingSendAuth = ref<PendingSendAuth | null>(null)

function formSignature() {
  const form = formSendAda.value
  return JSON.stringify([form.fromId, form.fromIds, form.isClaim, form.selectionMode, form.toAccounts, form.metadata])
}

const primaryActionLabel = computed(() => {
  if (formSendAda.value.isClaim) return 'Claim rewards'
  if (isDefragment.value) return 'Defragment UTxOs'
  return 'Send ADA'
})

const coinSelectionTooltip = computed(() => {
  if (isDefragment.value) {
    return `Sweeps 100% of inputs back to ${fromWalletItems.value[0]?.name || 'this wallet'}, consolidating pure ADA into one UTxO and grouping native tokens by policy.`
  }
  if (!canDefragmentSource.value) {
    return 'Standard coin selection preserves wallet concurrency. This wallet already holds a single pure-ADA UTxO.'
  }
  return 'Standard coin selection preserves wallet concurrency; Defragment UTxOs consolidates fragmented inputs back into this wallet.'
})

function buildSendActionLabel(): string {
  if (formSendAda.value.isMultiClaim) return 'Claim rewards'
  if (formSendAda.value.isClaim) return 'Claim rewards'
  if (isDefragment.value) return 'Defragment UTxOs'
  return 'Send ADA'
}

function buildSendTargetLabel(): string {
  const sourceLabel = formSendAda.value.isMultiClaim
    ? `${fromWalletItems.value.length} stake accounts`
    : (fromWalletItems.value[0]?.name || 'Wallet')
  if (isDefragment.value) {
    return `${sourceLabel} → ${fromWalletItems.value[0]?.name || 'Self'} (consolidate)`
  }
  const destinations = paymentEntries.value.map((entry) => {
    if (entry.destination === 'account') {
      return walletItems.value.find(item => item.id === entry.account)?.name || `Account #${entry.account}`
    }
    const addr = entry.address.trim()
    return addr.length > 20 ? `${addr.slice(0, 12)}…${addr.slice(-6)}` : addr
  })
  const shown = destinations.slice(0, 2).join(', ')
  const extra = destinations.length > 2 ? ` +${destinations.length - 2} more` : ''
  return `${sourceLabel} → ${shown || 'Recipient'}${extra}`
}

function buildSendSummaryValue(): string {
  const feeText = `fee ${formatAda(store.txFee)}`
  if (isDefragment.value) {
    return `Sweep ${formatAda(sendingAmount.value)} (${store.planInputCount} → ${store.planOutputCount} UTxOs), ${feeText}`
  }
  let totalAdaOut = 0n
  let tokenOutputs = 0
  paymentEntries.value.forEach((entry, index) => {
    const entryAmount = calculateSpent(index + 1).amount[entry.currency] || 0n
    if (entry.currency === 'ada') {
      totalAdaOut += entryAmount
    } else {
      tokenOutputs += 1
    }
  })
  if (totalAdaOut > 0n && tokenOutputs > 0) {
    return `${formatAda(totalAdaOut)} + ${tokenOutputs} token output${tokenOutputs === 1 ? '' : 's'}, ${feeText}`
  }
  if (tokenOutputs > 0) {
    return `${tokenOutputs} token output${tokenOutputs === 1 ? '' : 's'}, ${feeText}`
  }
  return `${formatAda(totalAdaOut)}, ${feeText}`
}

function cancelInlineSendAuth() {
  if (reviewing.value) return
  pendingSendAuth.value = null
  sendAuthError.value = null
  sendAuthErrorKind.value = null
}

function clearSendValidationError() {
  if (sendAuthErrorKind.value === 'validation') {
    sendAuthError.value = null
    sendAuthErrorKind.value = null
  }
}

function reviewSend() {
  if (reviewing.value || !store.connected || !sourcesReady.value || !feeReady.value) return
  const firstInvalidIndex = isDefragment.value
    ? -1
    : paymentEntries.value.findIndex((entry, index) => !isEntryValid(index, entry))
  if (!metadataState.value || firstInvalidIndex !== -1) {
    submitAttempted.value = true
    if (firstInvalidIndex !== -1) {
      openIndex.value = firstInvalidIndex
      metadataOpen.value = false
    } else if (!metadataState.value) {
      metadataTouched.value = true
      openIndex.value = -1
      metadataOpen.value = true
    }
    reviewError.value = 'Complete all payment entries and correct any invalid metadata.'
    return
  }
  reviewError.value = ''
  sendAuthError.value = null
  sendAuthErrorKind.value = null
  pendingSendAuth.value = {
    expectedFeesUUID: store.responseFeesUUID,
    actionLabel: buildSendActionLabel(),
    targetLabel: buildSendTargetLabel(),
    summaryValue: buildSendSummaryValue()
  }
}

async function submitInlineSendAuth(rawPassword: string) {
  if (!pendingSendAuth.value || reviewing.value) return
  if (rawPassword.trim().length === 0) {
    sendAuthErrorKind.value = 'validation'
    sendAuthError.value = 'Enter your spending password to continue.'
    sendAuthStepRef.value?.focusInput()
    return
  }

  const { expectedFeesUUID } = pendingSendAuth.value
  if (
    !isVisible.value ||
    !store.connected ||
    !sourcesReady.value ||
    !feeReady.value ||
    store.responseFeesUUID !== expectedFeesUUID ||
    !metadataState.value ||
    (!isDefragment.value && paymentEntries.value.some((entry, index) => !isEntryValid(index, entry)))
  ) {
    reviewError.value = 'Transaction fee quote or wallet balances changed; go back to review and submit again.'
    sendAuthErrorKind.value = 'server'
    sendAuthError.value = reviewError.value
    return
  }

  sendAuthError.value = null
  sendAuthErrorKind.value = null
  try {
    const toAccounts = paymentEntries.value.map((entry, index) => ({
      currency: entry.currency,
      account: entry.destination === 'account' ? entry.account : -1,
      address: entry.destination === 'address' ? entry.address : '',
      type: entry.type,
      amount: String(calculateSpent(index + 1).amount[entry.currency] || 0n),
      percent: entry.type === 'percent' ? Number(entry.percent) : null,
      tokenFee: store.tokenFees[index] || '0'
    }))
    await store.submitTransaction({
      spendingPassword: rawPassword,
      fromId: formSendAda.value.fromId,
      fromIds: [...formSendAda.value.fromIds],
      isClaim: formSendAda.value.isClaim,
      selectionMode: formSendAda.value.selectionMode,
      txFee: store.txFee,
      tokenKeepFee: store.tokenKeepFee,
      toAccounts,
      metadata: formSendAda.value.metadata
    })
    pendingSendAuth.value = null
  } catch (error) {
    const classified = classifyAuthorizationError(error, '')
    sendAuthErrorKind.value = classified.kind
    sendAuthError.value = classified.message
    sendAuthStepRef.value?.focusInput()
  }
}

watch(() => store.toastSuccess, toast => {
  if (toast?.title === 'Ada Sent') isVisible.value = false
})

const feeReady = computed(() => !!store.requestFeesUUID && store.requestFeesUUID === store.responseFeesUUID &&
  store.planSelectionMode === formSendAda.value.selectionMode)

const calculatingFee = computed(() => isVisible.value && store.connected && !!store.requestFeesUUID &&
  store.requestFeesUUID !== store.responseFeesUUID)

const txSizePercent = computed(() => (store.planEstimatedTxSize / defaultMaxTxBytes) * 100)

const txSizeBarClass = computed(() => {
  if (txSizePercent.value >= 90) return 'danger'
  if (txSizePercent.value >= 70) return 'warning'
  return 'normal'
})

const formSendAda = ref({
  fromId: null as number | null,
  fromIds: [] as number[],
  isClaim: false,
  isMultiClaim: false,
  selectionMode: 'STANDARD' as SelectionMode,
  toAccounts: [] as ToAccount[],
  metadata: null as string | null
})

const isDefragment = computed(() => formSendAda.value.selectionMode === 'DEFRAGMENT')
const paymentEntries = computed<ToAccount[]>(() => isDefragment.value
  ? [{ ...createEmptyToAccount(), account: formSendAda.value.fromId, type: 'percent', percent: 100 }]
  : formSendAda.value.toAccounts)
watch(formSignature, scheduleFeeCalculation, { flush: 'sync' })

const fromWalletItems = computed(() => formSendAda.value.fromIds
  .map(id => walletItems.value.find(item => item.id === id))
  .filter((item): item is NonNullable<typeof item> => item != null))
const fromWalletItem = computed(() => fromWalletItems.value[0] ?? {
  id: 0, paymentAddrLovelace: null, paymentAddrUtxoCount: null, stakingAddrLovelace: null, nativeAssetMap: null
})
const canDefragmentSource = computed(() => {
  const item = fromWalletItem.value
  const hasNativeAssets = Object.keys(item.nativeAssetMap || {}).length > 0
  return hasNativeAssets || item.paymentAddrUtxoCount == null || item.paymentAddrUtxoCount > 1
})
const sourcesReady = computed(() => formSendAda.value.fromIds.length > 0 &&
  fromWalletItems.value.length === formSendAda.value.fromIds.length &&
  fromWalletItems.value.every(item => formSendAda.value.isClaim
    ? item.stakingAddrLovelace !== null
    : item.paymentAddrLovelace !== null && item.nativeAssetMap !== null))

const metadataPlaceholder = `{
  "411": [
    "Strings must be less than 64",
    "Characters in length"
  ],
  "500": {
    "The": "first level must be a number",
    "and": "the max size of metadata is",
    "sixteen": "kilobytes."
  }
}`

const currencyOptions = computed(() => {
  const options = [{ value: 'ada', text: '₳ - Ada' }]
  if (fromWalletItem.value?.nativeAssetMap) {
    Object.keys(fromWalletItem.value.nativeAssetMap).forEach(key => {
      const assetName = key.substring(key.indexOf('.') + 1)
      let decoded = assetName
      try {
        decoded = store.hex2ascii(assetName)
      } catch { /* use original */ }
      options.push({ value: key, text: decoded })
    })
  }
  return options
})

const paymentOptions = computed(() => walletItems.value.map(item => ({
  value: item.id,
  text: `${item.name} - ${formatAda(item.paymentAddrLovelace)}`
})).sort((a, b) => a.text.localeCompare(b.text)))

function integer(value: string | number | bigint | null | undefined): bigint {
  if (value == null) return 0n
  const text = String(value)
  if (!/^-?\d+$/.test(text) || (typeof value === 'number' && !Number.isSafeInteger(value))) {
    throw new Error('Amount is not an exact integer')
  }
  return BigInt(text)
}

function formatAda(value: bigint | string | number | null): string {
  if (value === null) return 'Unavailable'
  const amount = integer(value)
  const sign = amount < 0n ? '-' : ''
  const absolute = amount < 0n ? -amount : amount
  return `${sign}₳${absolute / 1000000n}.${(absolute % 1000000n).toString().padStart(6, '0')}`
}

const sendingAmount = computed(() => formSendAda.value.isMultiClaim
  ? fromWalletItems.value.reduce((sum, item) => sum + integer(item.stakingAddrLovelace), 0n)
  : integer(formSendAda.value.isClaim ? fromWalletItem.value.stakingAddrLovelace : fromWalletItem.value.paymentAddrLovelace))

const modalTitle = computed(() => {
  if (formSendAda.value.isMultiClaim) {
    return `Claim rewards (${fromWalletItems.value.length} accounts)`
  }
  if (formSendAda.value.isClaim) return 'Claim rewards'
  if (isDefragment.value) return 'Defragment UTxOs'
  return 'Send ADA'
})

// Pure computed metadata validation (resolves vue/no-side-effects-in-computed-properties warnings)
const metadataValidation = computed<{ valid: boolean; error: string | null }>(() => {
  if (!formSendAda.value.metadata) return { valid: true, error: null }
  try {
    const parsed = JSON.parse(formSendAda.value.metadata)
    const error = validateMetadataItem(parsed)
    return error ? { valid: false, error } : { valid: true, error: null }
  } catch {
    return { valid: false, error: 'Invalid JSON' }
  }
})

const metadataState = computed(() => metadataValidation.value.valid)
const metadataError = computed(() => metadataValidation.value.error)

type TouchedField = 'account' | 'address' | 'type' | 'amount' | 'percent'

const openIndex = ref<number>(0)
const metadataOpen = ref(false)
const submitAttempted = ref(false)
const metadataTouched = ref(false)
const touchedEntries = ref<Array<Partial<Record<TouchedField, boolean>>>>([{}])

const remainingChangeAda = computed(() => calculateSpent(paymentEntries.value.length).remaining.ada || 0n)
const remainingChangeClass = computed(() => remainingChangeAda.value < 0n ? 'jm-text-rose' : 'jm-text-emerald')

const metadataHasContent = computed(() => Boolean(formSendAda.value.metadata && formSendAda.value.metadata.trim().length > 0))
const metadataValidationState = computed<boolean | null>(() => {
  if (!metadataHasContent.value) return null
  if (metadataState.value) return null
  return (metadataTouched.value || submitAttempted.value) ? false : null
})
const metadataHeaderStatus = computed<'empty' | 'valid' | 'invalid'>(() => {
  if (!metadataHasContent.value) return 'empty'
  if (metadataState.value) return 'valid'
  return (metadataTouched.value || submitAttempted.value) ? 'invalid' : 'empty'
})

function markFieldTouched(index: number, field: TouchedField) {
  while (touchedEntries.value.length <= index) {
    touchedEntries.value.push({})
  }
  touchedEntries.value[index][field] = true
}

function isFieldTouched(index: number, field: TouchedField): boolean {
  return Boolean(touchedEntries.value[index]?.[field])
}

function clearFormSendAda() {
  pendingSendAuth.value = null
  sendAuthError.value = null
  sendAuthErrorKind.value = null
  reviewError.value = ''
  submitAttempted.value = false
  metadataTouched.value = false
  touchedEntries.value = [{}]
  formSendAda.value = {
    fromId: null,
    fromIds: [],
    isClaim: false,
    isMultiClaim: false,
    selectionMode: 'STANDARD',
    toAccounts: [createEmptyToAccount()],
    metadata: null
  }
  openIndex.value = 0
  metadataOpen.value = false
  store.invalidateSendAdaFees()
  store.txFee = '0'
  store.tokenFees = []
  store.tokenKeepFee = '0'
  store.tokenLocked = '0'
}

function createEmptyToAccount(): ToAccount {
  return {
    currency: 'ada',
    destination: 'account',
    account: null,
    address: '',
    type: null,
    amount: null,
    percent: 0
  }
}

function showSendAdaModal(walletItem: WalletItem, isClaim: boolean, isDefragment?: boolean) {
  clearFormSendAda()
  formSendAda.value.fromId = walletItem.id
  formSendAda.value.fromIds = [walletItem.id]
  formSendAda.value.isClaim = isClaim
  if (!isClaim && isDefragment) formSendAda.value.selectionMode = 'DEFRAGMENT'
  isVisible.value = true
  scheduleFeeCalculation()
}

function showMultiClaimModal(items: WalletItem[]) {
  clearFormSendAda()
  formSendAda.value.fromId = items[0].id
  formSendAda.value.fromIds = items.map(item => item.id)
  formSendAda.value.isClaim = true
  formSendAda.value.isMultiClaim = true
  isVisible.value = true
  scheduleFeeCalculation()
}

function addPaymentEntry() {
  formSendAda.value.toAccounts.push(createEmptyToAccount())
  touchedEntries.value.push({})
  openIndex.value = formSendAda.value.toAccounts.length - 1
  metadataOpen.value = false
}

function toggleAccordion(index: number) {
  openIndex.value = openIndex.value === index ? -1 : index
  if (openIndex.value !== -1) {
    metadataOpen.value = false
  }
}

function toggleMetadata() {
  metadataOpen.value = !metadataOpen.value
  if (metadataOpen.value) {
    openIndex.value = -1
  }
}

function removePaymentEntry(index: number) {
  formSendAda.value.toAccounts.splice(index, 1)
  touchedEntries.value.splice(index, 1)
  if (openIndex.value === index) {
    openIndex.value = -1
  } else if (openIndex.value > index) {
    openIndex.value--
  }
}

function currencyState(currency: string): boolean {
  return currency != null
}

function destinationState(destination: string): boolean {
  return destination != null
}

function accountState(toAccount: ToAccount): boolean {
  if (toAccount.destination === 'address') return true
  if (toAccount.destination === 'account') return toAccount.account != null
  return false
}

function addressState(toAccount: ToAccount): boolean | null {
  if (toAccount.destination === 'account') return true
  if (toAccount.destination === 'address' && toAccount.address) {
    const bech32Regex = /^.*1(?=[qpzry9x8gf2tvdw0s3jn54khce6mua7l]+)(?:.{53}|.{98})$/
    if (bech32Regex.test(toAccount.address)) return true
    try {
      bs58.decode(toAccount.address)
      return true
    } catch {
      return false
    }
  }
  return null
}

function typeState(type: string | null): boolean {
  return type != null
}

function amountState(index: number, amount: string | null, currency: string): boolean | null {
  if (amount != null && amount !== '') {
    const tokens = parseAmount(amount, currency)
    const remaining = calculateSpent(index + 1).remaining[currency] || 0n
    return tokens !== null && tokens > 0n && remaining >= 0n
  }
  return null
}

function percentState(index: number, percent: number, currency: string): boolean | null {
  if (percent != null && Number.isInteger(Number(percent)) && percent > 0 && percent <= 100) {
    const spent = calculateSpent(index + 1)
    const tokens = spent.amount[currency] || 0n
    const remaining = spent.remaining[currency] || 0n
    return tokens > 0n && remaining >= 0n
  }
  return null
}

function accountValidationState(index: number, toAccount: ToAccount): boolean | null {
  if (toAccount.destination !== 'account') return null
  if (accountState(toAccount)) return null
  return (submitAttempted.value || isFieldTouched(index, 'account')) ? false : null
}

function addressValidationState(index: number, toAccount: ToAccount): boolean | null {
  if (toAccount.destination !== 'address') return null
  if (addressState(toAccount) === true) return null
  return (submitAttempted.value || isFieldTouched(index, 'address')) ? false : null
}

function typeValidationState(index: number, toAccount: ToAccount): boolean | null {
  if (typeState(toAccount.type)) return null
  return (submitAttempted.value || isFieldTouched(index, 'type')) ? false : null
}

function amountValidationState(index: number, toAccount: ToAccount): boolean | null {
  if (toAccount.type !== 'amount') return null
  if (amountState(index, toAccount.amount, toAccount.currency) === true) return null
  return (submitAttempted.value || isFieldTouched(index, 'amount')) ? false : null
}

function percentValidationState(index: number, toAccount: ToAccount): boolean | null {
  if (toAccount.type !== 'percent') return null
  if (percentState(index, toAccount.percent, toAccount.currency) === true) return null
  return (submitAttempted.value || isFieldTouched(index, 'percent')) ? false : null
}

function parseAmount(amount: string | null, currency: string): bigint | null {
  if (!amount) return null
  const match = currency === 'ada' ? /^(\d+)(?:\.(\d{1,6}))?$/.exec(amount.trim()) : /^(\d+)$/.exec(amount.trim())
  if (!match) return null
  return currency === 'ada'
    ? BigInt(match[1]) * 1000000n + BigInt((match[2] || '').padEnd(6, '0'))
    : BigInt(match[1])
}

function isEntryValid(index: number, toAccount: ToAccount): boolean {
  return Boolean(
    currencyState(toAccount.currency) &&
    destinationState(toAccount.destination) &&
    (toAccount.destination === 'account' ? accountState(toAccount) : true) &&
    (toAccount.destination === 'address' ? addressState(toAccount) : true) &&
    typeState(toAccount.type) &&
    (toAccount.type === 'amount' ? amountState(index, toAccount.amount, toAccount.currency) : true) &&
    (toAccount.type === 'percent' ? percentState(index, toAccount.percent, toAccount.currency) : true)
  )
}

function entryHasActiveError(index: number, toAccount: ToAccount): boolean {
  return accountValidationState(index, toAccount) === false ||
    addressValidationState(index, toAccount) === false ||
    typeValidationState(index, toAccount) === false ||
    amountValidationState(index, toAccount) === false ||
    percentValidationState(index, toAccount) === false
}

function entryHeaderStatus(index: number, toAccount: ToAccount): 'valid' | 'invalid' | 'incomplete' {
  if (isEntryValid(index, toAccount)) return 'valid'
  if (submitAttempted.value || entryHasActiveError(index, toAccount)) return 'invalid'
  return 'incomplete'
}

function entryStatusIcon(index: number, toAccount: ToAccount): [string, string] {
  const status = entryHeaderStatus(index, toAccount)
  if (status === 'valid') return ['fas', 'check-circle']
  if (status === 'invalid') return ['fas', 'exclamation-triangle']
  return ['fas', 'circle']
}

function entryStatusIconClass(index: number, toAccount: ToAccount): string {
  const status = entryHeaderStatus(index, toAccount)
  if (status === 'valid') return 'jm-text-emerald'
  if (status === 'invalid') return 'jm-text-rose'
  return 'jm-accordion-status-idle'
}

function recipientSummaryLabel(index: number, toAccount: ToAccount): string {
  if (toAccount.destination === 'account' && toAccount.account != null) {
    return walletItems.value.find(item => item.id === toAccount.account)?.name || `Account #${toAccount.account}`
  }
  if (toAccount.destination === 'address' && toAccount.address.trim()) {
    const addr = toAccount.address.trim()
    return addr.length > 20 ? `${addr.slice(0, 12)}…${addr.slice(-6)}` : addr
  }
  return `Recipient ${index + 1}`
}

function currencyDisplayLabel(currency: string): string {
  if (currency === 'ada') return 'ADA'
  return currencyOptions.value.find(option => option.value === currency)?.text || currency
}

function entryAllocationLabel(index: number, toAccount: ToAccount): string | null {
  const allocated = calculateSpent(index + 1).amount[toAccount.currency] || 0n
  if (allocated <= 0n) return null
  const formatted = toAccount.currency === 'ada'
    ? formatAda(allocated)
    : `${allocated} ${currencyDisplayLabel(toAccount.currency)}`
  if (toAccount.type === 'percent' && toAccount.percent > 0) {
    return `${toAccount.percent}% (${formatted})`
  }
  return formatted
}

function entryAvailableLabel(index: number, currency: string): string {
  const value = calculateSpent(index).remaining[currency] || 0n
  return currency === 'ada' ? formatAda(value) : String(value)
}

function entryRemainingLabel(index: number, currency: string): string {
  const value = calculateSpent(index + 1).remaining[currency] || 0n
  return currency === 'ada' ? formatAda(value) : String(value)
}

function amountPlaceholder(currency: string): string {
  return currency === 'ada' ? 'e.g. 10.000000' : 'e.g. 100'
}

function minAmountLabel(currency: string): string {
  return currency === 'ada' ? '₳0.000001' : '1'
}

function amountRemainingLabel(index: number, currency: string): string {
  const spent = calculateSpent(index)
  return currency === 'ada' ? formatAda(spent.remaining['ada'] || 0n) : String(spent.remaining[currency] || 0n)
}

function percentLabel(index: number, percent: number, currency: string): string {
  const amount = calculateSpent(index + 1).amount[currency] || 0n
  const formatted = currency === 'ada' ? formatAda(amount) : String(amount)
  return `${percent}% - ${formatted}`
}

function percentInvalidMessage(index: number, toAccount: ToAccount): string {
  if (!Number.isInteger(Number(toAccount.percent)) || toAccount.percent <= 0) {
    return 'Choose a percentage greater than 0%.'
  }
  const available = calculateSpent(index).remaining[toAccount.currency] || 0n
  if (available <= 0n) {
    return 'No remaining balance is available for this recipient.'
  }
  return 'Allocated percentage exceeds the remaining balance.'
}

function onCurrencyChange(toAccount: ToAccount) {
  toAccount.amount = null
  toAccount.percent = 0
  scheduleFeeCalculation()
}

function onDestinationChange(toAccount: ToAccount) {
  if (toAccount.destination === 'account') {
    toAccount.address = ''
  } else {
    toAccount.account = null
  }
}

function onTypeChange(index: number, toAccount: ToAccount) {
  markFieldTouched(index, 'type')
  if (toAccount.type === 'amount') {
    toAccount.percent = 0
  } else {
    toAccount.amount = null
  }
}

const feePayerId = computed(() => formSendAda.value.isClaim
  ? formSendAda.value.toAccounts.map(entry => entry.destination === 'account' ? walletItems.value.find(item => item.id === entry.account) : undefined)
    .find(item => item?.hasPaymentKeys && item.paymentAddrLovelace !== null && integer(item.paymentAddrLovelace) >= 1000000n)?.id
  : fromWalletItem.value.id)

function calculateSpent(index: number): { remaining: Record<string, bigint>, amount: Record<string, bigint> } {
  const baseAmount: Record<string, bigint> = {}
  for (const [asset, quantity] of Object.entries(fromWalletItem.value.nativeAssetMap || {})) {
    baseAmount[asset] = integer(quantity)
  }
  const rewards = formSendAda.value.isMultiClaim
    ? fromWalletItems.value.reduce((sum, item) => sum + integer(item.stakingAddrLovelace), 0n)
    : integer(fromWalletItem.value.stakingAddrLovelace)
  baseAmount.ada = formSendAda.value.isClaim
    ? rewards
    : integer(fromWalletItem.value.paymentAddrLovelace) - integer(store.txFee) - integer(store.tokenKeepFee) -
      integer(store.tokenLocked) - store.tokenFees.reduce((sum, fee) => sum + integer(fee), 0n)
  if (isDefragment.value && baseAmount.ada < 0n) baseAmount.ada = 0n

  const spentPercentages: Record<string, number> = {}
  const amount: Record<string, bigint> = {}
  for (let i = 0; i < index; i++) {
    const account = paymentEntries.value[i]
    const currency = account.currency
    amount[currency] = 0n
    if (account.type === 'amount') {
      amount[currency] = parseAmount(account.amount, currency) ?? 0n
      spentPercentages[currency] = 0
    } else if (account.type === 'percent' && account.percent > 0) {
      const previous = spentPercentages[currency] || 0
      if (previous < 100) {
        const denominator = BigInt(100 - previous)
        const numerator = (baseAmount[currency] || 0n) * BigInt(account.percent)
        amount[currency] = (numerator + denominator / 2n) / denominator
        spentPercentages[currency] = previous + Number(account.percent)
      }
    }
    baseAmount[currency] = (baseAmount[currency] || 0n) - amount[currency]
  }
  return { remaining: baseAmount, amount }
}

function validateMetadataItem(field: unknown): string | null {
  if (Array.isArray(field)) {
    for (const item of field) {
      const error = validateMetadataItem(item)
      if (error) return error
    }
  } else if (typeof field === 'string') {
    if (field.length >= 64) return 'Metadata strings must be less than 64 characters.'
  } else if (field && typeof field === 'object') {
    for (const key in field as Record<string, unknown>) {
      const error = validateMetadataItem((field as Record<string, unknown>)[key])
      if (error) return error
    }
  }
  return null
}

let feeCalculationVersion = 0
function scheduleFeeCalculation() {
  store.invalidateSendAdaFees()
  const version = ++feeCalculationVersion
  queueMicrotask(() => {
    if (version === feeCalculationVersion) prepareCalculateSendAdaFees()
  })
}

function prepareCalculateSendAdaFees() {
  store.invalidateSendAdaFees()
  if (!isVisible.value || !store.connected || !sourcesReady.value || !metadataState.value ||
      paymentEntries.value.some(entry => !currencyState(entry.currency) || !destinationState(entry.destination) ||
        !accountState(entry) || !addressState(entry) || !typeState(entry.type) ||
        (entry.type === 'amount' && (parseAmount(entry.amount, entry.currency) ?? 0n) <= 0n) ||
        (entry.type === 'percent' && (!Number.isInteger(Number(entry.percent)) || entry.percent <= 0 || entry.percent > 100)))) return
  const toAccounts = paymentEntries.value.map((entry, index) => ({
    currency: entry.currency,
    account: entry.destination === 'account' ? entry.account : -1,
    address: entry.destination === 'address' ? entry.address : '',
    amount: String(calculateSpent(index + 1).amount[entry.currency] || 0n),
    percent: entry.type === 'percent' ? Number(entry.percent) : null
  }))
  const destinations = new Set(toAccounts.map(entry => `${entry.account}:${entry.address}`))
  store.calculateSendAdaFees({
    fromId: formSendAda.value.fromId, fromIds: [...formSendAda.value.fromIds], toAccounts,
    txOut: destinations.size + (calculateSpent(toAccounts.length).remaining.ada > 0n ? 1 : 0),
    isClaim: formSendAda.value.isClaim, selectionMode: formSendAda.value.selectionMode,
    metadata: formSendAda.value.metadata, uuid: generateUUID()
  })
}

watch(
  () => {
    if (!isVisible.value) return null
    return JSON.stringify([
      store.connected,
      fromWalletItems.value.map(item => ({
        id: item.id,
        paymentAddrLovelace: item.paymentAddrLovelace,
        paymentAddrUtxoCount: item.paymentAddrUtxoCount,
        stakingAddrLovelace: item.stakingAddrLovelace,
        nativeAssetMap: item.nativeAssetMap
      }))
    ])
  },
  (next, prev) => {
    if (next !== null && next !== prev) scheduleFeeCalculation()
  },
  { flush: 'sync' }
)

function onShowSendAdaModal(data: { walletItem?: WalletItem; walletItems?: WalletItem[]; isClaim: boolean; isMultiClaim?: boolean; isDefragment?: boolean }) {
  if (data.isMultiClaim && data.walletItems && data.walletItems.length > 0) {
    showMultiClaimModal(data.walletItems)
  } else if (data.walletItem) {
    showSendAdaModal(data.walletItem, data.isClaim, data.isDefragment)
  }
}

onMounted(() => {
  clearFormSendAda()
  emitter.on('show-send-ada-modal', onShowSendAdaModal)
})

onUnmounted(() => {
  pendingSendAuth.value = null
  emitter.off('show-send-ada-modal', onShowSendAdaModal)
})
</script>

<style scoped>
.jm-tx-strip {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 0.75rem;
}

.jm-tx-stat {
  display: flex;
  flex-direction: column;
  gap: 0.2rem;
  padding: 0.75rem 0.95rem;
}

.jm-accordion-card {
  border-radius: var(--jm-radius-md);
  border: 1px solid var(--jm-border-subtle);
  background-color: var(--jm-bg-surface);
  box-shadow: none;
  overflow: hidden;
  transition: border-color 0.15s ease;
}

.jm-accordion-card-invalid {
  border-color: var(--jm-border-rose);
}

.jm-accordion-header {
  display: flex;
  align-items: stretch;
  background-color: var(--jm-bg-elevated);
  border-bottom: 0;
  border-radius: 0;
}

.jm-accordion-card-open > .jm-accordion-header {
  border-bottom: 1px solid var(--jm-border-subtle);
}

.jm-accordion-trigger {
  appearance: none;
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  padding: 0.75rem 1rem;
  border: 0;
  background: transparent;
  color: var(--jm-text-primary);
  font-family: var(--jm-font-sans);
  font-size: 0.875rem;
  text-align: left;
  cursor: pointer;
  transition: background-color 0.15s ease, color 0.15s ease;
}

.jm-accordion-trigger:hover {
  background-color: var(--jm-bg-hover);
}

.jm-accordion-trigger:focus-visible {
  outline: 2px solid var(--jm-cyan);
  outline-offset: -2px;
}

.jm-accordion-summary {
  display: flex;
  flex: 1 1 auto;
  min-width: 0;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 0.5rem 1rem;
}

.jm-accordion-primary {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 0.5rem 0.65rem;
  min-width: 0;
}

.jm-accordion-title {
  font-weight: 600;
  color: var(--jm-text-primary);
}

.jm-accordion-allocation {
  font-size: 0.83rem;
  font-weight: 600;
  color: var(--jm-text-slate);
}

.jm-accordion-error-label {
  font-size: 0.75rem;
  font-weight: 600;
  color: var(--jm-rose-text);
}

.jm-accordion-status-idle {
  font-size: 0.55rem;
  color: var(--jm-text-muted);
}

.jm-accordion-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 0.35rem 1rem;
  font-size: 0.8rem;
  color: var(--jm-text-secondary);
}

.jm-accordion-meta strong {
  color: var(--jm-text-slate);
  font-weight: 600;
}

.jm-accordion-chevron {
  flex-shrink: 0;
  color: var(--jm-text-secondary);
  font-size: 0.82rem;
}

.jm-accordion-remove {
  appearance: none;
  flex: 0 0 auto;
  display: inline-grid;
  place-items: center;
  min-width: 42px;
  padding: 0 0.75rem;
  border: 0;
  border-inline-start: 1px solid var(--jm-border-subtle);
  background: transparent;
  color: var(--jm-rose-text);
  cursor: pointer;
  transition: background-color 0.15s ease, color 0.15s ease;
}

.jm-accordion-remove:hover {
  background-color: var(--jm-rose-soft);
  color: var(--jm-rose-surface-text);
}

.jm-accordion-remove:focus-visible {
  outline: 2px solid var(--jm-cyan);
  outline-offset: -2px;
}

.jm-percent-control {
  display: flex;
  align-items: center;
  gap: 1rem;
  padding-top: 0.35rem;
}

.jm-percent-control :deep(.form-range) {
  flex: 1 1 auto;
}

.jm-percent-readout {
  flex: 0 0 auto;
  font-size: 0.85rem;
  font-weight: 600;
  color: var(--jm-text-primary);
  white-space: nowrap;
}

@media (max-width: 576px) {
  .jm-percent-control {
    flex-direction: column;
    align-items: stretch;
    gap: 0.4rem;
  }

  .jm-percent-readout {
    text-align: end;
  }
}

.jm-budget-progress {
  display: block;
  width: 100%;
  height: 7px;
  appearance: none;
  border: 0 solid;
  border-radius: 99px;
  overflow: clip;
  container-type: inline-size;
  background: rgba(148, 163, 184, 0.18);
  --progress-bar-radius: 99px;
  --progress-bar-fill: linear-gradient(90deg, var(--jm-cyan), var(--jm-indigo));
  --progress-bar-indeterminate-size: 32%;
  --progress-bar-indeterminate-animation-duration: 1.4s;
}

.jm-budget-progress.warning {
  --progress-bar-fill: var(--jm-amber);
}

.jm-budget-progress.danger {
  --progress-bar-fill: var(--jm-rose);
}

.jm-budget-progress:indeterminate {
  --progress-bar-animation: var(
    --progress-bar-indeterminate-animation,
    jm-progress-indeterminate var(--progress-bar-indeterminate-animation-duration) infinite linear
  );
}

.jm-budget-progress:dir(rtl) {
  --progress-bar-indeterminate-animation: jm-progress-indeterminate var(--progress-bar-indeterminate-animation-duration) infinite linear reverse;
}

@media (prefers-reduced-motion: reduce) {
  .jm-budget-progress {
    --progress-bar-indeterminate-animation-duration: 10s;
  }
}

.jm-budget-progress::-webkit-progress-bar {
  background: transparent;
}

.jm-budget-progress::-webkit-progress-value {
  background: var(--progress-bar-fill);
  border-radius: var(--progress-bar-radius);
  transition: inline-size 0.25s ease;
  animation: var(--progress-bar-animation, revert-rule);
}

.jm-budget-progress::-moz-progress-bar {
  background: var(--progress-bar-fill);
  border-radius: var(--progress-bar-radius);
  transition: inline-size 0.25s ease;
  animation: var(--progress-bar-animation, revert-rule);
}

@media (max-width: 720px) {
  .jm-tx-strip {
    grid-template-columns: 1fr;
  }
}
</style>

<style>
@keyframes jm-progress-indeterminate {
  from,
  to {
    inline-size: var(--progress-bar-indeterminate-size);
    margin-right: auto;
  }

  from {
    translate: -100%;
  }

  to {
    translate: 100cqi;
  }
}
</style>
