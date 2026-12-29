<template>
  <div
    class="topology-external-card"
    :class="{
      'topology-external-card--active': data.active,
      'topology-external-card--dimmed': data.dimmed
    }"
    :data-testid="`topology-external-card-${data.key}`"
  >
    <Handle
      id="left-target"
      type="target"
      :position="Position.Left"
      class="topology-ext-handle"
    />

    <div class="topology-card-top">
      <span class="topology-role-tag topology-role-tag--external">
        {{ data.categoryLabel }}
      </span>
      <span
        v-if="data.valency !== null"
        class="topology-valency-chip jm-mono"
      >
        Valency {{ data.valency }}
      </span>
    </div>

    <div class="topology-external-title jm-mono">
      {{ data.primaryAddress }}
    </div>

    <div
      v-if="data.endpoints.length > 1"
      class="topology-external-endpoints jm-mono"
    >
      <div
        v-for="ep in data.endpoints.slice(1, 4)"
        :key="ep"
        class="text-truncate"
      >
        {{ ep }}
      </div>
      <div
        v-if="data.endpoints.length > 4"
        class="text-secondary"
      >
        +{{ data.endpoints.length - 4 }} more
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { Handle, Position } from '@vue-flow/core'
import type { TopologyExternalNodeData } from '@/utils/topologyGraph'

export interface TopologyExternalNodeViewData extends TopologyExternalNodeData {
  active: boolean
  dimmed: boolean
}

defineProps<{
  id: string
  data: TopologyExternalNodeViewData
}>()
</script>

<style scoped>
.topology-external-card {
  width: 254px;
  border-radius: var(--jm-radius-md);
  background: rgba(15, 22, 36, 0.82);
  border: 1px dashed var(--jm-border-indigo);
  padding: 0.75rem 0.9rem;
  transition: border-color 0.15s ease, background-color 0.15s ease, opacity 0.18s ease;
}

.topology-external-card--active {
  border-color: var(--jm-indigo);
  background: var(--jm-indigo-soft);
}

.topology-external-card--dimmed {
  opacity: 0.45;
}

.topology-ext-handle {
  width: 8px;
  height: 8px;
  background: var(--jm-bg-elevated);
  border: 1.5px solid var(--jm-indigo);
}

.topology-card-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 0.5rem;
  margin-bottom: 0.35rem;
}

.topology-role-tag {
  font-size: 0.65rem;
  font-weight: 700;
  letter-spacing: 0.06em;
  text-transform: uppercase;
}

.topology-role-tag--external {
  color: var(--jm-indigo-text);
}

.topology-valency-chip {
  font-size: 0.68rem;
  color: var(--jm-indigo-text);
  white-space: nowrap;
}

.topology-external-title {
  font-size: 0.8rem;
  font-weight: 600;
  color: var(--jm-text-primary);
  word-break: break-all;
}

.topology-external-endpoints {
  margin-top: 0.3rem;
  font-size: 0.7rem;
  color: var(--jm-text-secondary);
}
</style>
