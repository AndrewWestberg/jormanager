<template>
  <div
    class="jm-field-row"
    :class="{
      'jm-field-row-modified': modified,
      'jm-field-row-locked': locked
    }"
    :data-testid="`field-row-${field.dotPath}`"
  >
    <div class="jm-field-header">
      <div class="jm-field-title-wrap">
        <label
          v-if="field.kind !== 'enum' || (field.enumValues && field.enumValues.length > 5)"
          :for="inputId"
          class="jm-field-label"
        >
          {{ displayLabel }}
          <span
            v-if="field.required"
            class="text-danger ms-1"
            aria-hidden="true"
          >*</span>
        </label>
        <span
          v-else
          :id="`${inputId}-legend`"
          class="jm-field-label"
        >
          {{ displayLabel }}
          <span
            v-if="field.required"
            class="text-danger ms-1"
            aria-hidden="true"
          >*</span>
        </span>
        <span class="jm-field-key jm-mono">{{ field.key }}</span>
        <ConfigFieldInfoPopover
          :dot-path="field.dotPath"
          :descriptor="field"
        />
      </div>

      <div class="jm-field-badges">
        <span
          v-if="modified"
          class="jm-pill jm-pill-amber jm-pill-xs"
        >
          Modified
        </span>
        <span
          v-else-if="present"
          class="jm-pill jm-pill-cyan jm-pill-xs"
        >
          In config
        </span>
        <span
          v-else
          class="jm-pill jm-pill-neutral jm-pill-xs"
        >
          Node default
        </span>

        <button
          v-if="present && !field.required && !locked"
          type="button"
          class="jm-reset-btn"
          :aria-label="`Reset ${displayLabel} (${field.key}) to node default`"
          :data-testid="`field-reset-btn-${field.dotPath}`"
          @click="$emit('reset')"
        >
          Reset
        </button>
      </div>
    </div>

    <div class="jm-field-control">
      <!-- Boolean switch: direct 1-click toggle (no intermediate override button) -->
      <template v-if="field.kind === 'boolean'">
        <div class="d-flex align-items-center justify-content-between flex-wrap gap-2">
          <BFormCheckbox
            :id="inputId"
            :model-value="booleanDisplayValue"
            :disabled="locked"
            switch
            :aria-describedby="combinedError ? errorId : undefined"
            :data-testid="legacyTestId"
            @update:model-value="val => $emit('updateBoolean', Boolean(val))"
          >
            <span class="small">
              {{ booleanDisplayValue ? 'Enabled' : 'Disabled' }}
              <span
                v-if="!present && field.hasDefault"
                class="jm-text-muted ms-1"
              >
                (node default: {{ String(field.defaultValue) }})
              </span>
            </span>
          </BFormCheckbox>
        </div>
      </template>

      <!-- Enum (2-5 options): visible radio buttons -->
      <template v-else-if="field.kind === 'enum' && field.enumValues && field.enumValues.length <= 5">
        <fieldset class="jm-inline-fieldset">
          <legend class="visually-hidden">
            {{ displayLabel }}
          </legend>
          <BFormRadioGroup
            :model-value="enumDisplayValue"
            :disabled="locked"
            :data-testid="legacyTestId"
            @update:model-value="val => $emit('updateEnum', String(val))"
          >
            <BFormRadio
              v-for="opt in field.enumValues"
              :key="opt"
              :value="opt"
              class="me-3"
            >
              <span class="small jm-mono">{{ opt }}</span>
            </BFormRadio>
          </BFormRadioGroup>
        </fieldset>
      </template>

      <!-- Enum (6+ options): native select -->
      <template v-else-if="field.kind === 'enum' && field.enumValues">
        <BFormSelect
          :id="inputId"
          size="sm"
          :disabled="locked"
          :model-value="enumDisplayValue"
          :options="field.enumValues"
          :aria-invalid="combinedError ? 'true' : undefined"
          :aria-describedby="combinedError ? errorId : undefined"
          :data-testid="legacyTestId"
          @update:model-value="val => $emit('updateEnum', String(val))"
        />
      </template>

      <!-- Integer / Number / Path / String inputs -->
      <template v-else>
        <BFormInput
          :id="inputId"
          type="text"
          size="sm"
          :class="{ 'jm-mono': field.kind === 'integer' || field.kind === 'number' || field.kind === 'path' }"
          :inputmode="inputMode"
          :disabled="locked"
          :required="field.required"
          :model-value="textDisplayValue"
          :placeholder="placeholderText"
          :state="combinedError ? false : null"
          :aria-invalid="combinedError ? 'true' : undefined"
          :aria-describedby="combinedError ? errorId : undefined"
          :data-testid="legacyTestId"
          autocorrect="off"
          autocapitalize="none"
          spellcheck="false"
          @update:model-value="val => $emit('updateText', String(val ?? ''))"
        />
      </template>
    </div>

    <div
      v-if="combinedError"
      :id="errorId"
      class="jm-field-error small text-danger mt-1"
      role="alert"
    >
      {{ combinedError }}
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, useId } from 'vue'
import { BFormCheckbox, BFormInput, BFormRadio, BFormRadioGroup, BFormSelect } from 'bootstrap-vue-next'
import ConfigFieldInfoPopover from '@/components/ConfigFieldInfoPopover.vue'
import { CURATED_FIELD_DOCS } from '@/utils/configFieldDocs'
import { formatDefaultValue, isNumericValue, type SchemaFieldDescriptor } from '@/utils/configSchemaParser'

interface Props {
  field: SchemaFieldDescriptor
  present: boolean
  value: unknown
  rawTextOverride?: string
  modified: boolean
  locked: boolean
  localError?: string | null
  serverError?: string | null
  placeholderOverride?: string
  legacyTestId?: string
}

const props = defineProps<Props>()

defineEmits<{
  updateBoolean: [value: boolean]
  updateEnum: [value: string]
  updateText: [value: string]
  reset: []
}>()

const uid = useId()
const inputId = computed(() => `cfg-field-${uid}`)
const errorId = computed(() => `cfg-err-${uid}`)

const curated = computed(() => CURATED_FIELD_DOCS[props.field.dotPath])
const displayLabel = computed(() => curated.value?.label ?? props.field.title ?? props.field.key)

const combinedError = computed(() => props.localError || props.serverError || null)

const booleanDisplayValue = computed(() => {
  if (props.present && typeof props.value === 'boolean') return props.value
  return typeof props.field.defaultValue === 'boolean' ? props.field.defaultValue : false
})

const enumDisplayValue = computed(() => {
  if (props.present && typeof props.value === 'string') return props.value
  if (typeof props.field.defaultValue === 'string') return props.field.defaultValue
  return props.field.enumValues?.[0] ?? ''
})

const textDisplayValue = computed(() => {
  if (props.rawTextOverride !== undefined) return props.rawTextOverride
  if (!props.present) return ''
  if (isNumericValue(props.value)) return String(props.value)
  if (typeof props.value === 'string') return props.value
  return ''
})

const inputMode = computed(() => {
  if (props.field.kind === 'integer') return 'numeric'
  if (props.field.kind === 'number') return 'decimal'
  return undefined
})

const placeholderText = computed(() => {
  if (props.placeholderOverride) return props.placeholderOverride
  if (props.field.hasDefault) {
    const unit = curated.value?.unit ? ` ${curated.value.unit}` : ''
    return `default: ${formatDefaultValue(props.field)}${unit}`
  }
  return 'node default (unset)'
})
</script>

<style scoped>
.jm-field-row {
  padding: 0.6rem 0.75rem;
  border-radius: 0.5rem;
  background: rgba(15, 23, 42, 0.58);
  border: 1px solid rgba(148, 163, 184, 0.16);
  transition: border-color 0.15s ease, background-color 0.15s ease;
}

.jm-field-row-modified {
  border-color: rgba(245, 158, 11, 0.45);
  background: rgba(245, 158, 11, 0.05);
}

.jm-field-row-locked {
  opacity: 0.85;
}

.jm-field-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 0.4rem;
  margin-bottom: 0.35rem;
}

.jm-field-title-wrap {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 0.35rem;
  min-width: 0;
}

.jm-field-label {
  font-size: 0.82rem;
  font-weight: 600;
  color: #e2e8f0;
  margin: 0;
}

.jm-field-key {
  font-size: 0.72rem;
  color: #94a3b8;
}

.jm-field-badges {
  display: flex;
  align-items: center;
  gap: 0.35rem;
}

.jm-pill-xs {
  font-size: 0.66rem;
  padding: 0.1rem 0.42rem;
}

.jm-reset-btn {
  border: 1px solid rgba(148, 163, 184, 0.32);
  background: transparent;
  color: #cbd5e1;
  border-radius: 0.35rem;
  padding: 0.1rem 0.45rem;
  font-size: 0.7rem;
  font-weight: 600;
  min-block-size: 24px;
  cursor: pointer;
  transition: color 0.15s ease, border-color 0.15s ease, background-color 0.15s ease;
}

.jm-reset-btn:hover {
  color: #f8fafc;
  border-color: rgba(56, 189, 248, 0.5);
  background: rgba(56, 189, 248, 0.12);
}

.jm-reset-btn:focus-visible {
  outline: 2px solid #38bdf8;
  outline-offset: 2px;
}

.jm-inline-fieldset {
  border: 0;
  margin: 0;
  padding: 0;
}

.jm-field-error {
  font-size: 0.76rem;
}
</style>
