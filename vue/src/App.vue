<template>
  <div
    id="app"
    class="jm-app-shell"
  >
    <a
      href="#main-content"
      class="jm-skip-link"
    >
      Skip to main content
    </a>
    <Header />
    <ConnectionStatusBanner v-if="!connected" />
    <main
      id="main-content"
      class="jm-main"
      tabindex="-1"
    >
      <router-view v-slot="{ Component }">
        <Transition
          name="jm-fade"
          mode="out-in"
        >
          <component :is="Component" />
        </Transition>
      </router-view>
    </main>
    <SpendingPasswordConfirmModal />

    <!-- Adaptive Dark Glass Toast Stack -->
    <div class="toast-container position-fixed top-0 end-0 p-3 jm-toast-stack">
      <BToast
        v-for="toast in toasts"
        :key="toast.id"
        v-model="toast.visible"
        :is-status="toast.variant !== 'danger'"
        :class="['mb-2', 'jm-toast', `jm-toast-${toast.variant}`]"
        @hidden="removeToast(toast.id)"
      >
        <template #title>
          <span class="jm-toast-title-wrap">
            <font-awesome-icon
              :icon="toastIcon(toast.variant)"
              :class="`jm-toast-icon-${toast.variant}`"
              aria-hidden="true"
            />
            <span>{{ toast.title }}</span>
          </span>
        </template>
        {{ toast.message }}
      </BToast>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, watch, onMounted, onUnmounted } from 'vue'
import { storeToRefs } from 'pinia'
import { BToast } from 'bootstrap-vue-next'
import { useJorManagerStore } from '@/stores/jormanager'
import Header from '@/components/Header.vue'
import ConnectionStatusBanner from '@/components/ConnectionStatusBanner.vue'
import SpendingPasswordConfirmModal from '@/components/SpendingPasswordConfirmModal.vue'

interface ToastItem {
  id: number
  title: string
  message: string
  variant: 'success' | 'danger' | 'warning' | 'info'
  visible: boolean
}

const store = useJorManagerStore()
const { connected, toastError, toastWarn, toastInfo, toastSuccess } = storeToRefs(store)

const toasts = ref<ToastItem[]>([])

function toastIcon(variant: ToastItem['variant']): [string, string] {
  switch (variant) {
    case 'success':
      return ['fas', 'check-circle']
    case 'danger':
      return ['fas', 'times-circle']
    case 'warning':
      return ['fas', 'exclamation-triangle']
    default:
      return ['fas', 'info-circle']
  }
}

const TOAST_DURATION_MS: Record<Exclude<ToastItem['variant'], 'danger'>, number> = {
  success: 4000,
  info: 4500,
  warning: 7000
}

function addToast(data: { title: string; message: string } | null, variant: ToastItem['variant']) {
  if (!data) return
  const id = Date.now() + Math.random()
  const toast: ToastItem = {
    id,
    title: data.title,
    message: data.message,
    variant,
    visible: true
  }
  toasts.value.push(toast)

  // Auto-dismiss routine feedback per severity; errors stay sticky for manual dismiss
  if (variant !== 'danger') {
    setTimeout(() => {
      const t = toasts.value.find(item => item.id === id)
      if (t) t.visible = false
    }, TOAST_DURATION_MS[variant])
  }
}

function removeToast(id: number) {
  const index = toasts.value.findIndex(t => t.id === id)
  if (index !== -1) {
    toasts.value.splice(index, 1)
  }
}

// Watch for toast notifications
watch(toastError, (val) => addToast(val, 'danger'))
watch(toastWarn, (val) => addToast(val, 'warning'))
watch(toastInfo, (val) => addToast(val, 'info'))
watch(toastSuccess, (val) => addToast(val, 'success'))

onMounted(() => {
  store.connectToServer()
})

onUnmounted(() => {
  store.disconnectFromServer()
})
</script>

<style>
.jm-app-shell {
  min-height: 100vh;
}

/* Dark Glass Toasts */
.jm-toast-stack {
  z-index: 1100;
  margin-block-start: 3.75rem;
}

.jm-toast {
  background: rgba(15, 22, 36, 0.96) !important;
  color: var(--jm-text-primary) !important;
  border: 1px solid var(--jm-border-strong) !important;
  border-radius: var(--jm-radius-md) !important;
  box-shadow: 0 14px 36px rgba(0, 0, 0, 0.58) !important;
  backdrop-filter: blur(12px);
  overflow: hidden;
}

.jm-toast .toast-header {
  background: rgba(21, 30, 48, 0.85) !important;
  color: var(--jm-text-primary) !important;
  border-bottom: 1px solid var(--jm-border-subtle) !important;
  font-weight: 600;
}

.jm-toast .toast-body {
  color: var(--jm-text-slate) !important;
  font-size: 0.85rem;
}

.jm-toast-title-wrap {
  display: inline-flex;
  align-items: center;
  gap: 0.5rem;
}

.jm-toast-success { border-left: 4px solid var(--jm-emerald) !important; }
.jm-toast-danger { border-left: 4px solid var(--jm-rose) !important; }
.jm-toast-warning { border-left: 4px solid var(--jm-amber) !important; }
.jm-toast-info { border-left: 4px solid var(--jm-cyan) !important; }

.jm-toast-icon-success { color: var(--jm-emerald); }
.jm-toast-icon-danger { color: var(--jm-rose); }
.jm-toast-icon-warning { color: var(--jm-amber); }
.jm-toast-icon-info { color: var(--jm-cyan); }
</style>
