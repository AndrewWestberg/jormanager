<template>
  <div
    class="topology-node-card"
    :class="cardClasses"
    :data-testid="`topology-node-card-${data.nodeId}`"
    role="button"
    tabindex="0"
    :aria-label="`${data.snapshot.nodeName}, ${roleLabel} on ${data.hostBadge}`"
    @click.stop="data.onSelect(data.snapshot)"
    @keydown.enter.prevent="data.onSelect(data.snapshot)"
    @keydown.space.prevent="data.onSelect(data.snapshot)"
  >
    <Handle
      id="left-target"
      type="target"
      :position="Position.Left"
      class="topology-handle"
    />
    <Handle
      id="right-source"
      type="source"
      :position="Position.Right"
      class="topology-handle"
    />
    <Handle
      id="left-source"
      type="source"
      :position="Position.Left"
      class="topology-handle topology-handle--hidden"
    />
    <Handle
      id="right-target"
      type="target"
      :position="Position.Right"
      class="topology-handle topology-handle--hidden"
    />

    <div class="topology-card-top">
      <div class="topology-card-tags">
        <span
          class="topology-role-tag"
          :class="isCore ? 'topology-role-tag--core' : 'topology-role-tag--relay'"
        >
          {{ roleLabel }}
        </span>
        <span
          class="topology-host-badge jm-mono"
          :class="`topology-host-badge--${data.hostAccentIndex}`"
          :title="`Host: ${data.hostBadge}`"
        >
          <font-awesome-icon
            :icon="['fas', 'server']"
            class="topology-host-icon"
            aria-hidden="true"
          />
          {{ data.hostBadge }}
        </span>
      </div>
      <span
        v-if="statusException"
        class="jm-pill flex-shrink-0"
        :class="statusBadgeClass"
      >
        {{ statusBadgeText }}
      </span>
    </div>

    <div class="topology-node-name">
      <span
        class="topology-color-dot"
        :style="{ backgroundColor: data.snapshot.color || (isCore ? 'var(--jm-cyan)' : 'var(--jm-indigo)') }"
        aria-hidden="true"
      />
      <span class="text-truncate">{{ data.snapshot.nodeName }}</span>
    </div>

    <div class="topology-node-endpoint jm-mono text-truncate">
      {{ data.snapshot.hostname }}:{{ data.snapshot.port }}
    </div>

    <div
      v-if="data.snapshot.publicAddress"
      class="topology-node-public-alias jm-mono text-truncate"
      :title="`Public alias: ${data.snapshot.publicAddress}:${data.snapshot.publicPort ?? data.snapshot.port}`"
    >
      ↳ {{ data.snapshot.publicAddress }}:{{ data.snapshot.publicPort ?? data.snapshot.port }}
    </div>

    <div class="topology-node-meta">
      <span class="topology-meta-plain">
        PeerSharing {{ peerSharingLabel }}
      </span>
      <span
        v-if="data.snapshot.dbHashMismatch"
        class="jm-pill jm-pill-amber"
      >
        DB Drift
      </span>
      <span
        v-if="data.snapshot.relayDrift.length > 0"
        class="jm-pill jm-pill-amber"
      >
        Relay Drift ({{ data.snapshot.relayDrift.length }})
      </span>
    </div>

    <div
      v-if="data.snapshot.childPools.length === 1"
      class="topology-child-pools-single"
    >
      <span class="small jm-text-indigo">
        Stake Pool: <span class="jm-mono">{{ data.snapshot.childPools[0].name }}</span>
      </span>
    </div>

    <div
      v-else-if="data.snapshot.childPools.length > 1"
      class="topology-child-pools"
    >
      <div class="topology-child-pools-label">
        Stake Pools ({{ data.snapshot.childPools.length }})
      </div>
      <div class="topology-child-pool-chips">
        <span
          v-for="pool in data.snapshot.childPools"
          :key="pool.id"
          class="topology-pool-chip jm-mono"
        >
          {{ pool.name }}
        </span>
      </div>
    </div>

    <div class="topology-card-footer">
      <button
        type="button"
        class="topology-quick-link-btn nodrag"
        @click.stop="data.onStartLink(data.nodeId)"
      >
        <font-awesome-icon
          :icon="['fas', 'link']"
          class="me-1"
          aria-hidden="true"
        />
        Link peer
      </button>
      <span
        v-if="data.hasUnsavedDraft"
        class="topology-unsaved-tag"
      >
        Unsaved edits
      </span>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { Handle, Position } from '@vue-flow/core'
import type { TopologyManagedNodeData } from '@/utils/topologyGraph'
import type { NodeTopologySnapshot } from '@/types'

export interface TopologyNodeCardViewData extends TopologyManagedNodeData {
  selected: boolean
  dimmed: boolean
  isLinkSource: boolean
  onSelect: (snap: NodeTopologySnapshot) => void
  onStartLink: (nodeId: number) => void
}

const props = defineProps<{
  id: string
  data: TopologyNodeCardViewData
}>()

const isCore = computed(() => props.data.snapshot.nodeType === 'core')
const roleLabel = computed(() => (isCore.value ? 'Block Producer' : 'Relay'))

const peerSharingLabel = computed(() => {
  const val = props.data.snapshot.configPeerSharing
  if (val === true) return 'ON'
  if (val === false) return 'OFF'
  return 'Unknown'
})

const statusException = computed(() => {
  const snap = props.data.snapshot
  return (
    snap.source === 'unreachable' ||
    snap.dirty ||
    props.data.hasUnsavedDraft ||
    snap.source === 'missing_remote' ||
    snap.dbHashMismatch ||
    snap.relayDrift.length > 0
  )
})

const statusBadgeText = computed(() => {
  const snap = props.data.snapshot
  if (snap.source === 'unreachable') return 'Offline'
  if (snap.dirty) return 'Pending Reload'
  if (props.data.hasUnsavedDraft) return 'Draft'
  if (snap.source === 'missing_remote') return 'Missing'
  if (snap.dbHashMismatch || snap.relayDrift.length > 0) return 'Drift'
  return 'Synced'
})

const statusBadgeClass = computed(() => {
  const snap = props.data.snapshot
  if (snap.source === 'unreachable') return 'jm-pill-rose'
  if (
    snap.dirty ||
    props.data.hasUnsavedDraft ||
    snap.source === 'missing_remote' ||
    snap.dbHashMismatch ||
    snap.relayDrift.length > 0
  ) {
    return 'jm-pill-amber'
  }
  return 'jm-pill-emerald'
})

const cardClasses = computed(() => ({
  'topology-node-card--core': isCore.value,
  'topology-node-card--relay': !isCore.value,
  'topology-node-card--selected': props.data.selected,
  'topology-node-card--dirty': props.data.snapshot.dirty || props.data.hasUnsavedDraft,
  'topology-node-card--unreachable': props.data.snapshot.source === 'unreachable',
  'topology-node-card--link-source': props.data.isLinkSource,
  'topology-node-card--dimmed': props.data.dimmed
}))
</script>

<style scoped>
.topology-node-card {
  width: 264px;
  border-radius: var(--jm-radius-md);
  background: rgba(15, 22, 36, 0.96);
  border: 1px solid var(--jm-border-subtle);
  padding: 0.75rem 0.9rem;
  cursor: pointer;
  transition: border-color 0.15s ease, box-shadow 0.15s ease, opacity 0.18s ease;
  box-shadow: 0 4px 14px rgba(0, 0, 0, 0.28);
}

.topology-node-card:hover {
  border-color: var(--jm-border-accent);
}

.topology-node-card:focus-visible {
  outline: 2px solid var(--jm-cyan);
  outline-offset: 2px;
}

.topology-node-card--selected {
  border-color: var(--jm-cyan);
  box-shadow: 0 0 0 1px var(--jm-border-accent), var(--jm-shadow-card);
}

.topology-node-card--dirty {
  border-color: var(--jm-border-amber);
}

.topology-node-card--dirty.topology-node-card--selected {
  border-color: var(--jm-amber);
  box-shadow: 0 0 0 1px var(--jm-border-amber), var(--jm-shadow-card);
}

.topology-node-card--unreachable {
  border-color: var(--jm-border-rose);
}

.topology-node-card--link-source {
  box-shadow: 0 0 0 2px var(--jm-cyan);
}

.topology-node-card--dimmed {
  opacity: 0.56;
}

.topology-handle {
  width: 8px;
  height: 8px;
  background: var(--jm-bg-elevated);
  border: 1.5px solid var(--jm-border-accent);
}

.topology-handle--hidden {
  opacity: 0;
  pointer-events: none;
}

.topology-card-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 0.4rem;
  margin-bottom: 0.35rem;
}

.topology-card-tags {
  display: flex;
  align-items: center;
  gap: 0.4rem;
  min-width: 0;
  flex-wrap: wrap;
}

.topology-role-tag {
  font-size: 0.65rem;
  font-weight: 700;
  letter-spacing: 0.06em;
  text-transform: uppercase;
}

.topology-role-tag--core {
  color: var(--jm-emerald-text);
}

.topology-role-tag--relay {
  color: var(--jm-text-secondary);
}

.topology-host-badge {
  display: inline-flex;
  align-items: center;
  gap: 0.25rem;
  max-width: 112px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 0.66rem;
  line-height: 1.25;
  padding: 0.1rem 0.4rem;
  border-radius: var(--jm-radius-pill);
  border: 1px solid rgba(148, 163, 184, 0.25);
  background: rgba(148, 163, 184, 0.1);
  color: var(--jm-text-slate);
}

.topology-host-icon {
  font-size: 0.58rem;
  opacity: 0.85;
  flex-shrink: 0;
}

.topology-host-badge--0 {
  border-color: rgba(56, 189, 248, 0.35);
  background: rgba(56, 189, 248, 0.12);
  color: #7dd3fc;
}

.topology-host-badge--1 {
  border-color: rgba(129, 140, 248, 0.35);
  background: rgba(129, 140, 248, 0.12);
  color: #a5b4fc;
}

.topology-host-badge--2 {
  border-color: rgba(52, 211, 153, 0.35);
  background: rgba(52, 211, 153, 0.12);
  color: #6ee7b7;
}

.topology-host-badge--3 {
  border-color: rgba(251, 191, 36, 0.35);
  background: rgba(251, 191, 36, 0.12);
  color: #fcd34d;
}

.topology-host-badge--4 {
  border-color: rgba(192, 132, 252, 0.35);
  background: rgba(192, 132, 252, 0.12);
  color: #d8b4fe;
}

.topology-host-badge--5 {
  border-color: rgba(45, 212, 191, 0.35);
  background: rgba(45, 212, 191, 0.12);
  color: #5eead4;
}

.topology-node-name {
  display: flex;
  align-items: center;
  gap: 0.45rem;
  font-size: 0.96rem;
  font-weight: 700;
  color: var(--jm-text-primary);
}

.topology-color-dot {
  width: 9px;
  height: 9px;
  border-radius: 999px;
  flex-shrink: 0;
}

.topology-node-endpoint {
  font-size: 0.76rem;
  color: var(--jm-text-secondary);
  margin-top: 0.1rem;
}

.topology-node-public-alias {
  font-size: 0.71rem;
  color: var(--jm-cyan-text);
  opacity: 0.88;
  margin-top: 0.1rem;
}

.topology-node-meta {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 0.35rem;
  margin-top: 0.45rem;
}

.topology-meta-plain {
  font-size: 0.73rem;
  color: var(--jm-text-secondary);
}

.topology-child-pools-single {
  margin-top: 0.4rem;
}

.topology-child-pools {
  margin-top: 0.45rem;
}

.topology-child-pools-label {
  font-size: 0.68rem;
  text-transform: uppercase;
  letter-spacing: 0.05em;
  color: var(--jm-indigo-text);
  margin-bottom: 0.25rem;
}

.topology-child-pool-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 0.28rem;
}

.topology-pool-chip {
  font-size: 0.68rem;
  padding: 0.08rem 0.42rem;
  border-radius: var(--jm-radius-pill);
  background: var(--jm-indigo-soft);
  border: 1px solid var(--jm-border-indigo);
  color: var(--jm-indigo-text);
}

.topology-card-footer {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-top: 0.55rem;
  padding-top: 0.45rem;
  border-top: 1px solid var(--jm-border-subtle);
}

.topology-quick-link-btn {
  border: none;
  background: transparent;
  color: var(--jm-cyan-text);
  font-size: 0.74rem;
  font-weight: 600;
  padding: 0;
  cursor: pointer;
}

.topology-quick-link-btn:hover {
  color: var(--jm-cyan);
}

.topology-unsaved-tag {
  font-size: 0.7rem;
  color: var(--jm-amber-text);
}
</style>
