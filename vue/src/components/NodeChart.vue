<template>
  <section
    class="jm-card jm-chart-card"
    :aria-label="chartAriaLabel"
  >
    <div class="jm-card-header jm-chart-header">
      <div class="jm-chart-title-wrap">
        <h2 class="jm-chart-title">
          {{ title }}
        </h2>
        <span
          v-if="unit"
          class="jm-chart-unit"
        >
          {{ unit }}
        </span>
      </div>
      <div
        v-if="latestValues.length"
        class="jm-chart-legend"
      >
        <span
          v-for="item in latestValues"
          :key="item.name"
          class="jm-legend-entry"
          :class="{ 'jm-pill jm-pill-rose': item.stale }"
        >
          <span
            class="jm-dot"
            :style="{ backgroundColor: item.color }"
            aria-hidden="true"
          />
          <span class="jm-legend-name">{{ item.name }}</span>
          <strong
            v-if="item.value !== null"
            class="jm-mono jm-legend-val"
          >{{ item.value.toLocaleString() }}</strong>
          <span
            v-else
            class="jm-legend-stale-label"
          >Stale</span>
        </span>
      </div>
    </div>
    <div class="jm-chart-body">
      <apexchart
        v-if="series.length > 0"
        type="area"
        height="260"
        :options="chartOptions"
        :series="series"
      />
      <div
        v-else
        class="jm-chart-empty"
      >
        <font-awesome-icon
          :icon="['fas', 'chart-line']"
          class="mb-2 opacity-50"
          aria-hidden="true"
        />
        <span>Awaiting telemetry</span>
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { getActivePinia } from 'pinia'
import moment from 'moment-timezone'
import { useJorManagerStore } from '@/stores/jormanager'

interface Props {
  title: string
  series: Array<{ name: string; data: [number, number | null][] }>
  colors?: string[] | Record<string, string>
  colorMap?: Record<string, string>
  min?: number
  curve?: 'smooth' | 'straight' | 'stepline'
  unit?: string
}

const props = withDefaults(defineProps<Props>(), {
  colors: () => [],
  colorMap: undefined,
  min: undefined,
  curve: 'smooth',
  unit: ''
})

function readCssToken(name: string, fallback: string): string {
  if (typeof window === 'undefined' || typeof document === 'undefined') return fallback
  const value = getComputedStyle(document.documentElement).getPropertyValue(name).trim()
  return value || fallback
}

const fallbackPalette = computed(() => [
  readCssToken('--jm-cyan', '#38bdf8'),
  readCssToken('--jm-indigo', '#818cf8'),
  readCssToken('--jm-emerald', '#10b981'),
  readCssToken('--jm-amber', '#f59e0b'),
  readCssToken('--jm-rose', '#f43f5e')
])

const storeColorMap = computed<Record<string, string>>(() => {
  if (!getActivePinia()) return {}
  return useJorManagerStore().nodeColorMap
})

const resolvedColors = computed(() =>
  props.series.map((s, idx) => {
    if (props.colorMap?.[s.name]) {
      return props.colorMap[s.name]
    }
    if (props.colors && !Array.isArray(props.colors) && props.colors[s.name]) {
      return props.colors[s.name]
    }
    if (storeColorMap.value[s.name]) {
      return storeColorMap.value[s.name]
    }
    if (Array.isArray(props.colors) && props.colors[idx]) {
      return props.colors[idx]
    }
    return fallbackPalette.value[idx % fallbackPalette.value.length]
  })
)

const latestValues = computed(() =>
  props.series
    .map((s, idx) => {
      const point = s.data[s.data.length - 1]
      if (!point) return null
      return {
        name: s.name,
        value: point[1],
        stale: point[1] === null,
        color: resolvedColors.value[idx]
      }
    })
    .filter((entry): entry is { name: string; value: number | null; stale: boolean; color: string } => entry !== null)
)

const chartAriaLabel = computed(() => {
  if (latestValues.value.length === 0) {
    return `${props.title} chart, awaiting telemetry`
  }
  const summary = latestValues.value
    .map((entry) => `${entry.name}: ${entry.value !== null ? entry.value.toLocaleString() : 'stale'}`)
    .join(', ')
  return `${props.title}${props.unit ? ` (${props.unit})` : ''} — ${summary}`
})

/**
 * Compute discrete markers for isolated single data points (points whose
 * immediate neighbors are absent or null) so a lone reading before an outage
 * is always rendered visibly on the plot area.
 */
const discreteMarkers = computed(() => {
  const surfaceColor = readCssToken('--jm-bg-surface', '#0f1624')
  const markers: Array<{
    seriesIndex: number
    dataPointIndex: number
    fillColor: string
    strokeColor: string
    size: number
  }> = []

  props.series.forEach((s, seriesIndex) => {
    const color = resolvedColors.value[seriesIndex]
    const pts = s.data
    for (let i = 0; i < pts.length; i++) {
      const val = pts[i]?.[1]
      if (val === null || val === undefined) continue
      const prevVal = i > 0 ? pts[i - 1]?.[1] : null
      const nextVal = i < pts.length - 1 ? pts[i + 1]?.[1] : null
      if ((prevVal === null || prevVal === undefined) && (nextVal === null || nextVal === undefined)) {
        markers.push({
          seriesIndex,
          dataPointIndex: i,
          fillColor: color,
          strokeColor: surfaceColor,
          size: 4
        })
      }
    }
  })

  return markers
})

const chartOptions = computed(() => {
  const textSecondary = readCssToken('--jm-text-secondary', '#94a3b8')
  const borderSubtle = readCssToken('--jm-border-subtle', 'rgba(148, 163, 184, 0.14)')

  return {
    chart: {
      id: `node-chart-${props.title.toLowerCase().replace(/[^a-z0-9]+/g, '-')}`,
      background: 'transparent',
      foreColor: textSecondary,
      fontFamily: "'JetBrains Mono', ui-monospace, monospace",
      animations: {
        enabled: false
      },
      toolbar: {
        show: false
      },
      zoom: {
        enabled: false
      }
    },
    theme: {
      mode: 'dark' as const
    },
    colors: resolvedColors.value,
    xaxis: {
      type: 'datetime' as const,
      axisBorder: {
        color: borderSubtle
      },
      axisTicks: {
        color: borderSubtle
      },
      labels: {
        style: {
          colors: textSecondary,
          fontSize: '11px'
        },
        formatter: (_value: string, timestamp: number) => {
          return moment(timestamp).format('LTS')
        }
      }
    },
    yaxis: {
      min: props.min,
      forceNiceScale: true,
      title: props.unit
        ? {
            text: props.unit,
            style: {
              color: textSecondary,
              fontSize: '11px',
              fontWeight: 500,
              fontFamily: "'Inter', system-ui, sans-serif"
            }
          }
        : undefined,
      labels: {
        style: {
          colors: textSecondary,
          fontSize: '11px'
        },
        formatter: (val: number) => (Number.isFinite(val) ? Math.round(val).toLocaleString() : '')
      }
    },
    grid: {
      borderColor: borderSubtle,
      strokeDashArray: 4,
      padding: {
        left: 8,
        right: 12
      }
    },
    legend: {
      show: false
    },
    tooltip: {
      theme: 'dark',
      x: {
        format: 'HH:mm:ss'
      }
    },
    dataLabels: {
      enabled: false
    },
    fill: {
      type: 'solid',
      opacity: 0.08
    },
    stroke: {
      curve: props.curve,
      width: 2
    },
    markers: {
      size: 0,
      discrete: discreteMarkers.value,
      hover: {
        size: 4
      }
    }
  }
})
</script>

<style scoped>
.jm-chart-card {
  display: flex;
  flex-direction: column;
}

.jm-chart-header {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.75rem;
  flex-wrap: wrap;
}

.jm-chart-title-wrap {
  display: inline-flex;
  align-items: baseline;
  gap: 0.5rem;
}

.jm-chart-title {
  margin: 0;
  font-size: 0.9rem;
  font-weight: 600;
  color: var(--jm-text-primary);
}

.jm-chart-unit {
  font-size: 0.74rem;
  color: var(--jm-text-muted);
}

.jm-chart-legend {
  display: flex;
  align-items: center;
  gap: 0.75rem;
  flex-wrap: wrap;
}

.jm-legend-entry {
  display: inline-flex;
  align-items: center;
  gap: 0.375rem;
  font-size: 0.78rem;
  color: var(--jm-text-secondary);
}

.jm-legend-name {
  color: var(--jm-text-secondary);
}

.jm-legend-val {
  color: var(--jm-text-primary);
  font-weight: 600;
}

.jm-legend-stale-label {
  font-weight: 600;
}

.jm-chart-body {
  padding: 0.75rem 0.85rem 0.5rem;
  flex: 1;
}

.jm-chart-empty {
  min-height: 240px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  font-size: 0.85rem;
  color: var(--jm-text-muted);
}
</style>
