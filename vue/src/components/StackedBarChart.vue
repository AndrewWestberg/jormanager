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
        <span class="jm-chart-unit">Days</span>
      </div>
      <div class="jm-chart-legend">
        <span
          v-if="expiredCategoryIndices.size > 0"
          class="jm-pill jm-pill-rose"
        >
          <span class="jm-mono">{{ expiredCategoryIndices.size }}</span> Expired
        </span>
        <span class="jm-legend-entry">
          <span
            class="jm-dot jm-dot-rose"
            aria-hidden="true"
          />
          <span>Critical</span>
        </span>
        <span class="jm-legend-entry">
          <span
            class="jm-dot jm-dot-amber"
            aria-hidden="true"
          />
          <span>Warning</span>
        </span>
        <span class="jm-legend-entry">
          <span
            class="jm-dot jm-dot-emerald"
            aria-hidden="true"
          />
          <span>Healthy</span>
        </span>
      </div>
    </div>
    <div class="jm-chart-body">
      <apexchart
        v-if="categories.length > 0"
        type="bar"
        height="260"
        :options="chartOptions"
        :series="displaySeries"
      />
      <div
        v-else
        class="jm-chart-empty"
      >
        <font-awesome-icon
          :icon="['fas', 'key']"
          class="mb-2 opacity-50"
          aria-hidden="true"
        />
        <span>Awaiting Block Producer KES telemetry</span>
      </div>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed } from 'vue'

interface KESSeries {
  name: string
  data: number[]
}

interface Props {
  title: string
  series: KESSeries[]
  categories: string[]
  min?: number
}

const props = withDefaults(defineProps<Props>(), {
  min: undefined
})

const EXPIRED_BAR_STUB = 1.5

function readCssToken(name: string, fallback: string): string {
  if (typeof window === 'undefined' || typeof document === 'undefined') return fallback
  const value = getComputedStyle(document.documentElement).getPropertyValue(name).trim()
  return value || fallback
}

const expiredCategoryIndices = computed(() => {
  const indices = new Set<number>()
  for (let i = 0; i < props.categories.length; i++) {
    const total = props.series.reduce((sum, s) => sum + (s.data[i] ?? 0), 0)
    if (total <= 0) {
      indices.add(i)
    }
  }
  return indices
})

const chartAriaLabel = computed(() => {
  if (props.categories.length === 0) {
    return `${props.title} chart, awaiting telemetry`
  }
  const summary = props.categories
    .map((cat, idx) => {
      const total = props.series.reduce((sum, s) => sum + (s.data[idx] ?? 0), 0)
      return `${cat}: ${total <= 0 ? 'expired' : `${total.toFixed(1)} days`}`
    })
    .join(', ')
  return `${props.title} (Days) — ${summary}`
})

const displaySeries = computed<KESSeries[]>(() => {
  if (expiredCategoryIndices.value.size === 0) return props.series
  return props.series.map((s, seriesIdx) => ({
    ...s,
    data: props.categories.map((_, catIdx) => {
      if (expiredCategoryIndices.value.has(catIdx)) {
        return seriesIdx === 0 ? EXPIRED_BAR_STUB : 0
      }
      return s.data[catIdx] ?? 0
    })
  }))
})

const chartOptions = computed(() => {
  const textSecondary = readCssToken('--jm-text-secondary', '#94a3b8')
  const textSlate = readCssToken('--jm-text-slate', '#cbd5e1')
  const borderSubtle = readCssToken('--jm-border-subtle', 'rgba(148, 163, 184, 0.14)')
  const rose = readCssToken('--jm-rose', '#f43f5e')
  const amber = readCssToken('--jm-amber', '#f59e0b')
  const emerald = readCssToken('--jm-emerald', '#10b981')

  return {
    chart: {
      id: `stacked-bar-chart-${props.title.toLowerCase().replace(/[^a-z0-9]+/g, '-')}`,
      background: 'transparent',
      foreColor: textSecondary,
      fontFamily: "'JetBrains Mono', ui-monospace, monospace",
      animations: {
        enabled: false
      },
      type: 'bar' as const,
      stacked: true,
      toolbar: {
        show: false
      }
    },
    theme: {
      mode: 'dark' as const
    },
    plotOptions: {
      bar: {
        horizontal: true,
        barHeight: '52%',
        borderRadius: 4
      }
    },
    colors: [rose, amber, emerald],
    xaxis: {
      type: 'category' as const,
      categories: props.categories,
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
        formatter: (val: string | number) => {
          const num = Number(val)
          return Number.isFinite(num) ? `${Math.round(num)}d` : String(val)
        }
      }
    },
    yaxis: {
      max: 93,
      title: {
        text: undefined
      },
      labels: {
        style: {
          colors: textSlate,
          fontSize: '11px'
        }
      }
    },
    grid: {
      borderColor: borderSubtle,
      strokeDashArray: 4
    },
    legend: {
      show: false
    },
    tooltip: {
      enabled: true,
      theme: 'dark',
      y: {
        formatter: (val: number, opts?: { dataPointIndex?: number; seriesIndex?: number }) => {
          if (opts?.dataPointIndex !== undefined && expiredCategoryIndices.value.has(opts.dataPointIndex)) {
            return opts.seriesIndex === undefined || opts.seriesIndex === 0 ? 'Expired (0.0 days)' : '0.0 days'
          }
          if (opts === undefined && val <= 0) {
            return 'Expired (0.0 days)'
          }
          return `${val.toFixed(1)} days`
        }
      }
    },
    dataLabels: {
      enabled: false
    },
    fill: {
      opacity: 0.92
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
  font-size: 0.76rem;
  color: var(--jm-text-secondary);
}

.jm-dot-rose { background: var(--jm-rose); }
.jm-dot-amber { background: var(--jm-amber); }
.jm-dot-emerald { background: var(--jm-emerald); }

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
