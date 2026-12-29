<template>
  <div class="jm-conn-banner-shell">
    <div
      class="jm-conn-banner"
      role="status"
      aria-live="polite"
    >
      <div class="jm-conn-banner-info">
        <span
          class="jm-conn-banner-icon"
          aria-hidden="true"
        >
          <font-awesome-icon
            :icon="['fas', effectiveState === 'connecting' ? 'rotate' : 'exclamation-triangle']"
            :class="{ 'jm-conn-spin': effectiveState === 'connecting' }"
          />
        </span>
        <div class="jm-conn-banner-copy">
          <template v-if="effectiveState === 'connecting'">
            <span class="jm-conn-banner-headline">Connecting to server…</span>
            <span class="jm-conn-banner-detail">Waiting for live node telemetry.</span>
          </template>
          <template v-else-if="effectiveState === 'reconnecting'">
            <span class="jm-conn-banner-headline">Reconnecting…</span>
            <span class="jm-conn-banner-detail">
              Attempting to restore live connection (attempt {{ displayAttempt }}).
            </span>
            <span
              v-if="lastLiveSyncLabel"
              class="jm-conn-banner-meta jm-mono"
            >
              Last live update {{ lastLiveSyncLabel }}.
            </span>
          </template>
          <template v-else>
            <span class="jm-conn-banner-headline">Connection lost.</span>
            <span class="jm-conn-banner-detail">
              Retrying in
              <strong class="jm-conn-banner-countdown jm-mono">{{ retryCountdownLabel }}</strong>
              (attempt {{ displayAttempt }}).
            </span>
            <span
              v-if="lastLiveSyncLabel"
              class="jm-conn-banner-meta jm-mono"
            >
              Last live update {{ lastLiveSyncLabel }}.
            </span>
          </template>
        </div>
      </div>

      <button
        type="button"
        class="jm-reconnect-btn"
        @click="handleReconnectNow"
      >
        <font-awesome-icon
          :icon="['fas', 'rotate']"
          :class="{ 'jm-conn-spin': isConnecting }"
          aria-hidden="true"
        />
        <span>Reconnect now</span>
      </button>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, onUnmounted, ref, watch } from 'vue'
import { storeToRefs } from 'pinia'
import { useJorManagerStore } from '@/stores/jormanager'

const store = useJorManagerStore()
const { connectionState, retryAttempt, nextRetryAt, lastLiveSyncAt } = storeToRefs(store)

const now = ref(Date.now())
let ticker: number | null = null

const effectiveState = computed(() => {
  if (connectionState.value === 'connected') {
    return 'offline'
  }
  return connectionState.value
})

const isConnecting = computed(
  () => effectiveState.value === 'connecting' || effectiveState.value === 'reconnecting'
)

const displayAttempt = computed(() => Math.max(1, retryAttempt.value))

const retrySecondsRemaining = computed(() => {
  if (nextRetryAt.value === null) return 0
  return Math.max(0, Math.ceil((nextRetryAt.value - now.value) / 1000))
})

const retryCountdownLabel = computed(() => {
  if (nextRetryAt.value === null) return 'shortly'
  return retrySecondsRemaining.value > 0 ? `${retrySecondsRemaining.value}s` : 'now'
})

const lastLiveSyncLabel = computed(() => {
  if (lastLiveSyncAt.value === null) return ''
  const elapsedSeconds = Math.max(0, Math.floor((now.value - lastLiveSyncAt.value) / 1000))
  if (elapsedSeconds < 60) return `${elapsedSeconds}s ago`
  const elapsedMinutes = Math.floor(elapsedSeconds / 60)
  if (elapsedMinutes < 60) return `${elapsedMinutes}m ${elapsedSeconds % 60}s ago`
  const elapsedHours = Math.floor(elapsedMinutes / 60)
  return `${elapsedHours}h ${elapsedMinutes % 60}m ago`
})

watch(
  () => [connectionState.value, retryAttempt.value, nextRetryAt.value, lastLiveSyncAt.value],
  () => {
    now.value = Date.now()
  }
)

function handleReconnectNow() {
  now.value = Date.now()
  store.reconnectNow()
}

onMounted(() => {
  now.value = Date.now()
  ticker = window.setInterval(() => {
    now.value = Date.now()
  }, 1000)
})

onUnmounted(() => {
  if (ticker !== null) {
    clearInterval(ticker)
    ticker = null
  }
})
</script>

<style scoped>
.jm-conn-banner-shell {
  max-width: 1420px;
  margin-inline: auto;
  padding: 1rem 1.5rem 0;
}

.jm-conn-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 0.85rem;
  padding: 0.58rem 0.85rem;
  border-radius: var(--jm-radius-md);
  background: linear-gradient(90deg, rgba(69, 26, 3, 0.34), rgba(15, 22, 36, 0.88));
  border: 1px solid rgba(245, 158, 11, 0.34);
  box-shadow: 0 4px 18px rgba(0, 0, 0, 0.24);
  backdrop-filter: blur(10px);
  -webkit-backdrop-filter: blur(10px);
}

.jm-conn-banner-info {
  display: flex;
  align-items: center;
  gap: 0.65rem;
  min-width: 0;
}

.jm-conn-banner-icon {
  width: 28px;
  height: 28px;
  border-radius: var(--jm-radius-sm);
  background: var(--jm-amber-soft);
  border: 1px solid var(--jm-border-amber);
  color: var(--jm-amber);
  display: grid;
  place-items: center;
  flex-shrink: 0;
  font-size: 0.82rem;
}

.jm-conn-banner-copy {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 0.2rem 0.45rem;
  min-width: 0;
  font-size: 0.82rem;
  line-height: 1.35;
}

.jm-conn-banner-headline {
  font-weight: 600;
  color: var(--jm-amber-text);
}

.jm-conn-banner-detail {
  color: var(--jm-text-secondary);
}

.jm-conn-banner-countdown {
  color: var(--jm-amber-text);
  font-weight: 700;
}

.jm-conn-banner-meta {
  font-size: 0.74rem;
  color: var(--jm-text-muted);
}

.jm-reconnect-btn {
  appearance: none;
  display: inline-flex;
  align-items: center;
  gap: 0.42rem;
  padding: 0.375rem 0.75rem;
  border-radius: var(--jm-radius-sm);
  border: 1px solid var(--jm-cyan);
  background: var(--jm-cyan);
  color: var(--jm-cyan-ink);
  font-family: var(--jm-font-sans);
  font-size: 0.8rem;
  font-weight: 600;
  white-space: nowrap;
  flex-shrink: 0;
  cursor: pointer;
  transition: background-color 0.15s ease, border-color 0.15s ease;
}

.jm-reconnect-btn:hover {
  background: var(--jm-cyan-hover);
  border-color: var(--jm-cyan-hover);
}

.jm-conn-spin {
  animation: jm-conn-rotate 1.1s linear infinite;
}

@keyframes jm-conn-rotate {
  to {
    transform: rotate(360deg);
  }
}

@media (max-width: 720px) {
  .jm-conn-banner-shell {
    padding: 0.85rem 1rem 0;
  }

  .jm-conn-banner {
    flex-wrap: wrap;
  }

  .jm-conn-banner-meta {
    display: none;
  }
}
</style>
