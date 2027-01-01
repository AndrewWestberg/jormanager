<template>
  <div class="jm-diff-viewer">
    <div class="jm-diff-header">
      <div class="d-flex align-items-center gap-2 flex-wrap">
        <span class="jm-diff-title">Unified Diff</span>
        <span class="jm-pill jm-pill-emerald jm-mono">+{{ stats.added }}</span>
        <span class="jm-pill jm-pill-rose jm-mono">-{{ stats.removed }}</span>
        <span
          v-if="stats.added === 0 && stats.removed === 0"
          class="small jm-text-muted"
        >
          No changes from current on-disk config.json
        </span>
      </div>
      <BFormCheckbox
        v-model="onlyChanges"
        switch
        size="sm"
      >
        Changes only
      </BFormCheckbox>
    </div>

    <div
      class="jm-diff-body jm-mono"
      data-testid="node-config-diff-body"
    >
      <div
        v-if="visibleRows.length === 0"
        class="jm-diff-empty"
      >
        Configuration matches the current file on disk.
      </div>
      <div
        v-for="(row, idx) in visibleRows"
        :key="idx"
        :class="['jm-diff-line', `jm-diff-${row.kind}`]"
      >
        <span class="jm-diff-ln">{{ row.oldLine ?? '' }}</span>
        <span class="jm-diff-ln">{{ row.newLine ?? '' }}</span>
        <span class="jm-diff-sign">{{ row.sign }}</span>
        <span class="jm-diff-code">{{ row.text }}</span>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, ref } from 'vue'
import { BFormCheckbox } from 'bootstrap-vue-next'

interface Props {
  original: string
  modified: string
}

interface DiffRow {
  kind: 'same' | 'add' | 'remove' | 'ellipsis'
  sign: string
  text: string
  oldLine: number | null
  newLine: number | null
}

const props = defineProps<Props>()
const onlyChanges = ref(true)

function computeLineDiff(oldText: string, newText: string): DiffRow[] {
  const a = oldText.replace(/\r\n/g, '\n').split('\n')
  const b = newText.replace(/\r\n/g, '\n').split('\n')
  const n = a.length
  const m = b.length

  // Guard huge inputs with simple fallback
  if (n * m > 400_000) {
    const fallback: DiffRow[] = []
    a.forEach((line, i) => fallback.push({ kind: 'remove', sign: '-', text: line, oldLine: i + 1, newLine: null }))
    b.forEach((line, j) => fallback.push({ kind: 'add', sign: '+', text: line, oldLine: null, newLine: j + 1 }))
    return fallback
  }

  const dp: Int32Array[] = Array.from({ length: n + 1 }, () => new Int32Array(m + 1))
  for (let i = n - 1; i >= 0; i--) {
    for (let j = m - 1; j >= 0; j--) {
      if (a[i] === b[j]) {
        dp[i][j] = dp[i + 1][j + 1] + 1
      } else {
        dp[i][j] = dp[i + 1][j] >= dp[i][j + 1] ? dp[i + 1][j] : dp[i][j + 1]
      }
    }
  }

  const rows: DiffRow[] = []
  let i = 0
  let j = 0
  while (i < n && j < m) {
    if (a[i] === b[j]) {
      rows.push({ kind: 'same', sign: ' ', text: a[i], oldLine: i + 1, newLine: j + 1 })
      i++
      j++
    } else if (dp[i + 1][j] >= dp[i][j + 1]) {
      rows.push({ kind: 'remove', sign: '-', text: a[i], oldLine: i + 1, newLine: null })
      i++
    } else {
      rows.push({ kind: 'add', sign: '+', text: b[j], oldLine: null, newLine: j + 1 })
      j++
    }
  }
  while (i < n) {
    rows.push({ kind: 'remove', sign: '-', text: a[i], oldLine: i + 1, newLine: null })
    i++
  }
  while (j < m) {
    rows.push({ kind: 'add', sign: '+', text: b[j], oldLine: null, newLine: j + 1 })
    j++
  }
  return rows
}

const allRows = computed(() => computeLineDiff(props.original, props.modified))

const stats = computed(() => {
  let added = 0
  let removed = 0
  for (const row of allRows.value) {
    if (row.kind === 'add') added++
    else if (row.kind === 'remove') removed++
  }
  return { added, removed }
})

const visibleRows = computed<DiffRow[]>(() => {
  const rows = allRows.value
  if (!onlyChanges.value) return rows
  const contextRadius = 2
  const keep = new Array<boolean>(rows.length).fill(false)
  for (let i = 0; i < rows.length; i++) {
    if (rows[i].kind !== 'same') {
      const start = Math.max(0, i - contextRadius)
      const end = Math.min(rows.length - 1, i + contextRadius)
      for (let k = start; k <= end; k++) keep[k] = true
    }
  }
  const filtered: DiffRow[] = []
  let skipping = false
  for (let i = 0; i < rows.length; i++) {
    if (keep[i]) {
      filtered.push(rows[i])
      skipping = false
    } else if (!skipping && filtered.length > 0) {
      filtered.push({ kind: 'ellipsis', sign: '…', text: 'unchanged lines hidden', oldLine: null, newLine: null })
      skipping = true
    }
  }
  if (filtered.length > 0 && filtered[filtered.length - 1].kind === 'ellipsis') {
    filtered.pop()
  }
  return filtered
})
</script>

<style scoped>
.jm-diff-viewer {
  border: 1px solid rgba(148, 163, 184, 0.2);
  border-radius: 0.6rem;
  overflow: hidden;
  background: rgba(15, 23, 42, 0.85);
}

.jm-diff-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  padding: 0.6rem 0.85rem;
  background: rgba(30, 41, 59, 0.8);
  border-bottom: 1px solid rgba(148, 163, 184, 0.16);
}

.jm-diff-title {
  font-size: 0.8rem;
  font-weight: 600;
  text-transform: uppercase;
  letter-spacing: 0.05em;
  color: #cbd5e1;
}

.jm-diff-body {
  max-height: 360px;
  overflow: auto;
  font-size: 0.78rem;
  line-height: 1.45;
}

.jm-diff-empty {
  padding: 1.25rem;
  text-align: center;
  color: #94a3b8;
}

.jm-diff-line {
  display: grid;
  grid-template-columns: 3rem 3rem 1.25rem 1fr;
  padding: 0 0.6rem;
  white-space: pre;
}

.jm-diff-ln {
  color: #64748b;
  text-align: right;
  padding-right: 0.5rem;
  user-select: none;
}

.jm-diff-sign {
  text-align: center;
  user-select: none;
  font-weight: 700;
}

.jm-diff-code {
  overflow-x: visible;
}

.jm-diff-add {
  background: rgba(16, 185, 129, 0.14);
  color: #a7f3d0;
}

.jm-diff-remove {
  background: rgba(244, 63, 94, 0.16);
  color: #fecdd3;
}

.jm-diff-ellipsis {
  background: rgba(51, 65, 85, 0.4);
  color: #94a3b8;
  font-style: italic;
}
</style>
