import { afterEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises, shallowMount } from '@vue/test-utils'
import Blocks from '@/views/Blocks.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'

const wrappers: { unmount: () => void }[] = []
afterEach(() => {
  wrappers.splice(0).forEach(w => w.unmount())
  vi.restoreAllMocks()
})

type BlocksState = {
  showLeaderLogs: boolean
  formLeaderLogs: { requestType: string }
  handleLeaderLogs: () => Promise<void>
}

describe('Blocks.vue leader logs authorization', () => {
  it('shows pool and epoch context in spending password modal and closes leader logs modal only after success', async () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = true
    store.epoch = 512
    store.nodes = [
      { id: 1, name: 'TICKR', type: 'core', hostId: 1, poolId: 'pool1tickr' },
      { id: 2, name: 'RELAY1', type: 'relay', hostId: 1, poolId: '' }
    ] as unknown as typeof store.nodes
    const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = shallowMount(Blocks, {
      global: {
        stubs: ['font-awesome-icon'],
        directives: { 'b-tooltip': {} }
      }
    })
    wrappers.push(wrapper)
    const state = wrapper.vm as unknown as BlocksState

    state.showLeaderLogs = true
    state.formLeaderLogs.requestType = 'futureEpoch'
    void state.handleLeaderLogs()

    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Calculate Leader Logs')
    expect(modalStore.targetLabel).toBe('TICKR')
    expect(modalStore.summaryLabel).toBe('Epoch Scope')
    expect(modalStore.summaryValue).toContain('Future epoch (513) VRF slot schedule (1 pool)')

    // Wrong password keeps both modals open for inline retry
    const failed = modalStore.submitPassword('bad-pass')
    store.handleMessage({ type: 'leaderlogs', exception: { message: 'Invalid spending password!' } })
    await expect(failed).resolves.toBe(false)
    await flushPromises()
    expect(state.showLeaderLogs).toBe(true)
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.errorKind).toBe('password')

    // Valid retry closes both modals
    const succeeded = modalStore.submitPassword('good-pass')
    expect(send).toHaveBeenLastCalledWith('/jormanager/leaderlogs', {
      requestType: 'futureEpoch',
      spendingPassword: 'good-pass'
    })
    store.handleMessage({ type: 'leaderlogs', data: 'Calculating leader logs...' })
    await expect(succeeded).resolves.toBe(true)
    await flushPromises()
    expect(state.showLeaderLogs).toBe(false)
    expect(modalStore.isVisible).toBe(false)
  })
})
