<template>
  <g
    class="topology-edge-group"
    @mouseenter="hovered = true"
    @mouseleave="hovered = false"
  >
    <!-- Wide transparent hit path for easy hovering -->
    <path
      :d="edgePath"
      fill="none"
      stroke="transparent"
      stroke-width="14"
      class="vue-flow__edge-interaction"
    />

    <!-- Visible routed edge -->
    <path
      :id="id"
      :d="edgePath"
      fill="none"
      :stroke="strokeColor"
      :stroke-width="strokeWidth"
      :stroke-dasharray="isExternal ? '6 4' : undefined"
      :stroke-opacity="strokeOpacity"
      :marker-start="markerStart"
      :marker-end="markerEnd"
      class="topology-edge-path"
    />
  </g>

  <EdgeLabelRenderer v-if="showLabel">
    <div
      class="topology-edge-label jm-mono nodrag nopan"
      :class="`topology-edge-label--${data.kind}`"
      :style="labelStyle"
      :title="data.detail"
    >
      {{ data.label }}
    </div>
  </EdgeLabelRenderer>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import {
  EdgeLabelRenderer,
  getSmoothStepPath,
  type Position
} from '@vue-flow/core'
import type { ElkPoint } from 'elkjs/lib/elk.bundled.js'
import {
  buildRoundedOrthogonalPath,
  computeRouteLabelPoint,
  type EdgeKind,
  type EdgeRelation
} from '@/utils/topologyGraph'

export interface TopologyEdgeViewData {
  relation: EdgeRelation
  kind: EdgeKind
  bidirectional: boolean
  label: string
  detail: string
  elkPoints?: ElkPoint[]
  useElkRoute: boolean
  focused: boolean
  dimmed: boolean
}

const props = defineProps<{
  id: string
  sourceX: number
  sourceY: number
  targetX: number
  targetY: number
  sourcePosition: Position
  targetPosition: Position
  markerStart?: string
  markerEnd?: string
  data: TopologyEdgeViewData
}>()

const hovered = ref(false)

const isExternal = computed(() => props.data.kind === 'external')

const strokeColor = computed(() => {
  if (props.data.kind === 'dirty') return 'var(--jm-amber)'
  if (props.data.kind === 'external') return 'var(--jm-indigo)'
  return 'var(--jm-cyan)'
})

const isHighlighted = computed(() => hovered.value || props.data.focused)

const strokeWidth = computed(() => {
  if (hovered.value) return 2.6
  if (props.data.focused) return 2.15
  if (props.data.dimmed) return 1.25
  return 1.75
})

const strokeOpacity = computed(() => {
  if (hovered.value) return 1
  if (props.data.focused) return 0.92
  if (props.data.dimmed) return 0.14
  return 0.68
})

const showLabel = computed(() => hovered.value || props.data.focused)

const routeGeometry = computed(() => {
  if (props.data.useElkRoute && props.data.elkPoints && props.data.elkPoints.length >= 2) {
    const path = buildRoundedOrthogonalPath(props.data.elkPoints, 8)
    const pt = computeRouteLabelPoint(props.data.elkPoints)
    return { path, labelX: pt.x, labelY: pt.y }
  }
  const [path, labelX, labelY] = getSmoothStepPath({
    sourceX: props.sourceX,
    sourceY: props.sourceY,
    sourcePosition: props.sourcePosition,
    targetX: props.targetX,
    targetY: props.targetY,
    targetPosition: props.targetPosition,
    borderRadius: 10
  })
  return { path, labelX, labelY }
})

const edgePath = computed(() => routeGeometry.value.path)

const labelStyle = computed(() => ({
  position: 'absolute' as const,
  transform: `translate(-50%, -50%) translate(${routeGeometry.value.labelX}px, ${routeGeometry.value.labelY}px)`,
  pointerEvents: 'all' as const,
  zIndex: isHighlighted.value ? 10 : 4
}))
</script>

<style scoped>
.topology-edge-path {
  transition: stroke-opacity 0.18s ease, stroke-width 0.18s ease;
}

.topology-edge-label {
  padding: 0.12rem 0.5rem;
  border-radius: 999px;
  background: rgba(11, 17, 30, 0.94);
  border: 1px solid var(--jm-cyan);
  color: var(--jm-text-primary);
  font-size: 0.66rem;
  line-height: 1.35;
  white-space: nowrap;
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.35);
}

.topology-edge-label--dirty {
  border-color: var(--jm-amber);
  color: var(--jm-amber-text);
}

.topology-edge-label--external {
  border-color: var(--jm-indigo);
  color: var(--jm-indigo-text);
}
</style>
