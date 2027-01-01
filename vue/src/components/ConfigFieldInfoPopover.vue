<template>
  <BPopover
    :id="popoverId"
    :model-value="isOpen"
    :manual="true"
    placement="top"
    teleport-to="body"
    class="jm-field-popover"
    body-class="jm-field-popover-body"
    title-class="jm-field-popover-header"
    @update:model-value="handleModelUpdate"
  >
    <template #target>
      <button
        ref="triggerRef"
        type="button"
        class="jm-info-trigger"
        :aria-label="`About ${help.title} (${fieldKey})`"
        :aria-expanded="isOpen ? 'true' : 'false'"
        :aria-controls="popoverId"
        :data-testid="`field-info-btn-${dotPath}`"
        @click.stop="togglePopover"
      >
        <font-awesome-icon
          :icon="['fas', 'info-circle']"
          aria-hidden="true"
        />
      </button>
    </template>

    <template #title>
      <div
        class="jm-popover-head-row"
        :data-testid="`field-info-popover-${dotPath}`"
      >
        <div class="min-w-0">
          <div class="jm-popover-title">
            {{ help.title }}
          </div>
          <div class="jm-popover-path jm-mono">
            {{ help.path }}
          </div>
        </div>
        <button
          type="button"
          class="jm-popover-close"
          :aria-label="`Close help for ${help.title}`"
          :data-testid="`field-info-close-${dotPath}`"
          @click.stop="closePopover(true)"
        >
          <font-awesome-icon
            :icon="['fas', 'times']"
            aria-hidden="true"
          />
        </button>
      </div>
    </template>

    <div class="jm-popover-content">
      <p class="jm-popover-summary mb-2">
        {{ help.summary }}
      </p>

      <div
        v-if="help.spoAdvice"
        class="jm-popover-callout jm-popover-callout-cyan mb-2"
      >
        <div class="jm-popover-callout-label">
          SPO Guidance
        </div>
        <div>{{ help.spoAdvice }}</div>
      </div>

      <div
        v-if="help.couplingNote"
        class="jm-popover-callout jm-popover-callout-amber mb-2"
      >
        <div class="jm-popover-callout-label">
          Coupling / Constraint
        </div>
        <div>{{ help.couplingNote }}</div>
      </div>

      <div
        v-if="help.caution"
        class="jm-popover-callout jm-popover-callout-rose mb-2"
      >
        <div class="jm-popover-callout-label">
          Caution
        </div>
        <div>{{ help.caution }}</div>
      </div>

      <dl class="jm-popover-meta mb-0">
        <div>
          <dt>Node Default</dt>
          <dd class="jm-mono">
            {{ help.defaultLabel }}
          </dd>
        </div>
        <div>
          <dt>Type / Range</dt>
          <dd>
            {{ help.constraintLabel }}<span v-if="help.unit"> • {{ help.unit }}</span>
          </dd>
        </div>
        <div>
          <dt>Source</dt>
          <dd>{{ help.sourceLabel }}</dd>
        </div>
      </dl>
    </div>
  </BPopover>
</template>

<script lang="ts">
export const ACTIVE_INFO_POPOVER_KEY = Symbol('activeInfoPopoverId')
</script>

<script setup lang="ts">
import { computed, inject, nextTick, onBeforeUnmount, ref, useId, watch, type Ref } from 'vue'
import { BPopover } from 'bootstrap-vue-next'
import { resolveFieldHelp } from '@/utils/configFieldDocs'
import type { SchemaFieldDescriptor } from '@/utils/configSchemaParser'

interface Props {
  dotPath: string
  descriptor?: SchemaFieldDescriptor | null
  fallbackLabel?: string
}

const props = defineProps<Props>()

const instanceId = useId()
const popoverId = computed(() => `jm-field-info-${instanceId}`)
const triggerRef = ref<HTMLButtonElement | null>(null)

const sharedActiveId = inject<Ref<string | null> | null>(ACTIVE_INFO_POPOVER_KEY, null)
const localOpen = ref(false)

const isOpen = computed(() => {
  if (sharedActiveId) {
    return sharedActiveId.value === popoverId.value
  }
  return localOpen.value
})

const help = computed(() =>
  resolveFieldHelp(props.dotPath, props.descriptor ?? null, props.fallbackLabel)
)

const fieldKey = computed(() => props.descriptor?.key ?? props.dotPath.split('.').pop() ?? props.dotPath)

function setOpen(next: boolean) {
  if (sharedActiveId) {
    sharedActiveId.value = next ? popoverId.value : (sharedActiveId.value === popoverId.value ? null : sharedActiveId.value)
  } else {
    localOpen.value = next
  }
}

function togglePopover() {
  setOpen(!isOpen.value)
}

function closePopover(returnFocus: boolean) {
  setOpen(false)
  if (returnFocus) {
    void nextTick(() => {
      triggerRef.value?.focus()
    })
  }
}

function handleModelUpdate(next: boolean) {
  if (!next) {
    closePopover(false)
  } else {
    setOpen(true)
  }
}

function handleDocumentKeydown(event: KeyboardEvent) {
  if (event.key !== 'Escape' || !isOpen.value) return
  event.preventDefault()
  event.stopPropagation()
  event.stopImmediatePropagation()
  closePopover(true)
}

function handleDocumentPointerDown(event: PointerEvent) {
  if (!isOpen.value) return
  const target = event.target as Node | null
  if (!target) return
  if (triggerRef.value?.contains(target)) return
  const popoverEl = document.getElementById(popoverId.value)
  if (popoverEl?.contains(target)) return
  closePopover(false)
}

function attachGlobalListeners() {
  document.addEventListener('keydown', handleDocumentKeydown, true)
  document.addEventListener('pointerdown', handleDocumentPointerDown, true)
}

function detachGlobalListeners() {
  document.removeEventListener('keydown', handleDocumentKeydown, true)
  document.removeEventListener('pointerdown', handleDocumentPointerDown, true)
}

watch(isOpen, open => {
  if (open) {
    attachGlobalListeners()
  } else {
    detachGlobalListeners()
  }
})

onBeforeUnmount(() => {
  detachGlobalListeners()
  if (sharedActiveId && sharedActiveId.value === popoverId.value) {
    sharedActiveId.value = null
  }
})
</script>

<style scoped>
.jm-info-trigger {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-inline-size: 24px;
  min-block-size: 24px;
  padding: 0;
  border: 1px solid transparent;
  border-radius: 999px;
  background: transparent;
  color: #64748b;
  font-size: 0.85rem;
  line-height: 1;
  cursor: pointer;
  flex-shrink: 0;
  transition: color 0.15s ease, background-color 0.15s ease, border-color 0.15s ease;
}

.jm-info-trigger:hover {
  color: #38bdf8;
  background: rgba(56, 189, 248, 0.12);
  border-color: rgba(56, 189, 248, 0.3);
}

.jm-info-trigger[aria-expanded='true'] {
  color: #38bdf8;
  background: rgba(56, 189, 248, 0.18);
  border-color: rgba(56, 189, 248, 0.45);
}

.jm-info-trigger:focus-visible {
  outline: 2px solid #38bdf8;
  outline-offset: 2px;
  color: #38bdf8;
}

@media (pointer: coarse) {
  .jm-info-trigger {
    min-inline-size: 36px;
    min-block-size: 36px;
  }
}
</style>

<style>
.jm-field-popover.popover {
  --bs-popover-max-width: 380px;
  --bs-popover-bg: #0f172a;
  --bs-popover-border-color: rgba(56, 189, 248, 0.4);
  --bs-popover-header-bg: #1e293b;
  --bs-popover-header-color: #f8fafc;
  --bs-popover-body-color: #cbd5e1;
  z-index: 1090;
  box-shadow: 0 14px 32px rgba(2, 6, 23, 0.72);
  border-radius: 0.65rem;
}

.jm-field-popover .jm-field-popover-header {
  padding: 0.6rem 0.75rem;
  border-bottom: 1px solid rgba(148, 163, 184, 0.2);
}

.jm-field-popover .jm-field-popover-body {
  padding: 0.7rem 0.8rem;
  font-size: 0.81rem;
  line-height: 1.45;
}

.jm-popover-head-row {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 0.5rem;
}

.jm-popover-title {
  font-weight: 600;
  font-size: 0.86rem;
  color: #f8fafc;
}

.jm-popover-path {
  font-size: 0.7rem;
  color: #38bdf8;
  word-break: break-all;
}

.jm-popover-close {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-inline-size: 24px;
  min-block-size: 24px;
  border: 1px solid transparent;
  border-radius: 0.35rem;
  background: transparent;
  color: #94a3b8;
  cursor: pointer;
  flex-shrink: 0;
}

.jm-popover-close:hover {
  color: #f8fafc;
  background: rgba(148, 163, 184, 0.16);
}

.jm-popover-close:focus-visible {
  outline: 2px solid #38bdf8;
  outline-offset: 2px;
}

.jm-popover-summary {
  color: #e2e8f0;
}

.jm-popover-callout {
  padding: 0.45rem 0.6rem;
  border-radius: 0.45rem;
  font-size: 0.78rem;
}

.jm-popover-callout-label {
  font-weight: 700;
  font-size: 0.7rem;
  text-transform: uppercase;
  letter-spacing: 0.04em;
  margin-bottom: 0.15rem;
}

.jm-popover-callout-cyan {
  background: rgba(14, 165, 233, 0.12);
  border: 1px solid rgba(56, 189, 248, 0.32);
  color: #bae6fd;
}

.jm-popover-callout-amber {
  background: rgba(245, 158, 11, 0.12);
  border: 1px solid rgba(251, 191, 36, 0.35);
  color: #fde68a;
}

.jm-popover-callout-rose {
  background: rgba(244, 63, 94, 0.12);
  border: 1px solid rgba(251, 113, 133, 0.35);
  color: #fecdd3;
}

.jm-popover-meta {
  display: grid;
  grid-template-columns: 1fr;
  gap: 0.3rem;
  padding-top: 0.5rem;
  border-top: 1px solid rgba(148, 163, 184, 0.2);
  font-size: 0.75rem;
}

.jm-popover-meta > div {
  display: flex;
  justify-content: space-between;
  gap: 0.75rem;
}

.jm-popover-meta dt {
  color: #94a3b8;
  font-weight: 500;
  margin: 0;
}

.jm-popover-meta dd {
  color: #e2e8f0;
  margin: 0;
  text-align: end;
}
</style>
