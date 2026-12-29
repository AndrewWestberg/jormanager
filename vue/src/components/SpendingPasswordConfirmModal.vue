<template>
  <div>
    <BModal
      id="modal-spending-password-confirm"
      :model-value="modalStore.isVisible"
      centered
      no-header
      no-footer
      modal-class="jm-spending-password-modal"
      content-class="jm-spending-password-content"
      body-class="p-0"
      :no-close-on-backdrop="true"
      :no-close-on-esc="modalStore.busy"
      @update:model-value="onModelValueUpdate"
      @shown="focusPasswordInput"
      @hidden="onHidden"
    >
      <SpendingPasswordStep
        v-if="modalStore.isVisible"
        ref="stepRef"
        :action-label="modalStore.actionLabel"
        :target-label="modalStore.targetLabel"
        :summary-label="modalStore.summaryLabel"
        :summary-value="modalStore.summaryValue"
        :summary-tone="modalStore.summaryTone"
        :subtitle="modalStore.subtitle"
        :busy="modalStore.busy"
        :error-message="modalStore.errorMessage"
        :error-kind="modalStore.errorKind"
        cancel-label="Cancel"
        :inline="false"
        :show-header="true"
        :show-close="true"
        @submit="onSubmit"
        @cancel="handleCancel"
        @clear-validation-error="modalStore.clearValidationError()"
      />
    </BModal>
  </div>
</template>

<script setup lang="ts">
import { ref, watch } from 'vue'
import { BModal } from 'bootstrap-vue-next'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'
import SpendingPasswordStep from '@/components/SpendingPasswordStep.vue'

const modalStore = useSpendingPasswordModalStore()
const stepRef = ref<InstanceType<typeof SpendingPasswordStep> | null>(null)

function focusPasswordInput() {
  stepRef.value?.focusInput()
}

watch(
  () => modalStore.isVisible,
  (visible) => {
    if (visible) {
      focusPasswordInput()
    }
  }
)

function onModelValueUpdate(nextVisible: boolean) {
  if (!nextVisible) {
    handleCancel()
  }
}

async function onSubmit(password: string) {
  const succeeded = await modalStore.submitPassword(password)
  if (!succeeded && modalStore.isVisible) {
    focusPasswordInput()
  }
}

function handleCancel() {
  if (modalStore.busy) return
  stepRef.value?.clearPassword()
  modalStore.cancel()
}

function onHidden() {
  stepRef.value?.clearPassword()
  modalStore.handleHidden()
}
</script>

<style>
.jm-spending-password-modal {
  z-index: 1080 !important;
}

.jm-spending-password-content {
  position: relative;
  max-width: 460px;
  margin-inline: auto;
  background-color: var(--jm-bg-surface) !important;
  border: 1px solid var(--jm-border-strong) !important;
  border-radius: var(--jm-radius-lg) !important;
  box-shadow: var(--jm-shadow-modal) !important;
  overflow: hidden;
}
</style>
