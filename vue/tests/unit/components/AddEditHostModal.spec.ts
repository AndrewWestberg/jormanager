import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { defineComponent, h, isProxy, reactive } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises, mount } from '@vue/test-utils'
import AddEditHostModal from '@/components/AddEditHostModal.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'
import { emitter } from '@/composables/useEventBus'
import type { Host } from '@/types'

const BModalStub = defineComponent({
  name: 'BModal',
  props: {
    modelValue: { type: Boolean, default: false },
    title: { type: String, default: '' },
    okTitle: { type: String, default: 'OK' }
  },
  emits: ['update:modelValue', 'ok'],
  setup(props, { slots, emit }) {
    const onOk = () => {
      const event = new Event('ok', { cancelable: true })
      emit('ok', event)
    }
    return () =>
      props.modelValue
        ? h('div', { 'data-testid': 'bmodal-stub' }, [
            h('h5', { 'data-testid': 'modal-title' }, props.title),
            slots.default?.(),
            h('button', { type: 'button', 'data-testid': 'modal-ok-btn', onClick: onOk }, props.okTitle)
          ])
        : null
  }
})

const sampleRemoteHost: Host = {
  id: 11,
  type: 'remote',
  hostname: 'relay-eu.stakepool.io',
  sshUser: 'cardano',
  sshPort: 2222,
  sshPemPath: '/home/cardano/.ssh/id_ed25519',
  cardanoCliPath: '/usr/local/bin/cardano-cli',
  cardanoNodePath: '/usr/local/bin/cardano-node',
  nodeHomePath: '/opt/cardano',
  sshFingerprint: 'SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU',
  sshMismatchFingerprint: null
}

const wrappers: Array<{ unmount: () => void }> = []

beforeEach(() => {
  setActivePinia(createPinia())
})

afterEach(() => {
  wrappers.splice(0).forEach(w => w.unmount())
  emitter.all.clear()
  vi.useRealTimers()
  vi.restoreAllMocks()
})

function mountHostModal(hosts: Host[] = [], localUser = '') {
  const pinia = createPinia()
  setActivePinia(pinia)
  const store = useJorManagerStore()
  const modalStore = useSpendingPasswordModalStore()
  store.connected = true
  store.hosts = hosts
  store.localUser = localUser
  vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

  const wrapper = mount(AddEditHostModal, {
    global: {
      plugins: [pinia],
      stubs: {
        'font-awesome-icon': true,
        BModal: BModalStub
      }
    }
  })
  wrappers.push(wrapper)
  return { wrapper, store, modalStore }
}

describe('AddEditHostModal.vue', () => {
  it('opens in create mode via add-host event, requests host defaults when localUser is empty, and shows Auto-Pin TOFU pill', async () => {
    const { wrapper, store } = mountHostModal([], '')
    const defaultsSpy = vi.spyOn(store, 'requestHostDefaults')

    expect(wrapper.find('[data-testid="bmodal-stub"]').exists()).toBe(false)

    emitter.emit('add-host')
    await flushPromises()

    expect(defaultsSpy).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-testid="modal-title"]').text()).toBe('Add Host')
    expect(wrapper.text()).toContain('Auto-Pin on First Connect')
    expect(wrapper.find('[data-testid="saved-ssh-fingerprint-input"]').exists()).toBe(false)
    expect((wrapper.get('#ssh-port-input').element as HTMLInputElement).value).toBe('22')
    expect(wrapper.find('#ssh-key-input').exists()).toBe(true)
  })

  it('opens in edit mode via edit-host and clones reactive Host proxies without mutating Pinia store state', async () => {
    const { wrapper, store } = mountHostModal([{ ...sampleRemoteHost }], 'cardano')
    const defaultsSpy = vi.spyOn(store, 'requestHostDefaults')
    const addHostSpy = vi.spyOn(store, 'addHost')

    const storeHostProxy = store.hosts[0]
    expect(isProxy(storeHostProxy)).toBe(true)

    emitter.emit('edit-host', storeHostProxy)
    await flushPromises()

    // localUser was already populated, so requestHostDefaults is skipped
    expect(defaultsSpy).not.toHaveBeenCalled()
    expect(wrapper.get('[data-testid="modal-title"]').text()).toBe('Host Details & Edit')
    expect(wrapper.text()).toContain('Database-Pinned')

    await wrapper.get('#hostname-input').setValue('mutated-host.stakepool.io')
    await wrapper.get('#ssh-user-input').setValue('ubuntu')
    await wrapper.get('#ssh-port-input').setValue('2022')
    await flushPromises()

    // Underlying store state remains untouched until submitted
    expect(store.hosts[0].hostname).toBe('relay-eu.stakepool.io')
    expect(store.hosts[0].sshUser).toBe('cardano')
    expect(store.hosts[0].sshPort).toBe(2222)
    expect(addHostSpy).not.toHaveBeenCalled()

    // Also clones standalone Vue reactive() objects with null fingerprint (Pending TOFU)
    const pendingHost = reactive<Host>({
      ...sampleRemoteHost,
      id: 12,
      hostname: 'unpinned.stakepool.io',
      sshFingerprint: null,
      sshMismatchFingerprint: null
    })
    emitter.emit('edit-host', pendingHost)
    await flushPromises()

    expect(wrapper.text()).toContain('Pending TOFU')
    await wrapper.get('#hostname-input').setValue('changed.stakepool.io')
    expect(pendingHost.hostname).toBe('unpinned.stakepool.io')
  })

  it('validates local vs remote SSH fields, trims inputs, handles HTML5 checkValidity, and closes on Host Saved toast', async () => {
    const { wrapper, store } = mountHostModal([], '')
    const addHostSpy = vi.spyOn(store, 'addHost')
    const requestHostsSpy = vi.spyOn(store, 'requestHosts')

    emitter.emit('add-host')
    await flushPromises()

    // Stub native HTMLFormElement checkValidity / reportValidity to verify failed native check blocks submission
    const formEl = wrapper.get('form').element as HTMLFormElement
    const checkValiditySpy = vi.spyOn(formEl, 'checkValidity').mockReturnValueOnce(false)
    const reportValiditySpy = vi.spyOn(formEl, 'reportValidity').mockImplementation(() => false)

    await wrapper.get('[data-testid="modal-ok-btn"]').trigger('click')
    expect(checkValiditySpy).toHaveBeenCalledTimes(1)
    expect(reportValiditySpy).toHaveBeenCalledTimes(1)
    expect(addHostSpy).not.toHaveBeenCalled()

    // Allow checkValidity to pass so custom blank hostname/user toastError guards are exercised
    checkValiditySpy.mockReturnValue(true)
    await wrapper.get('#hostname-input').setValue('   ')
    await wrapper.get('#ssh-user-input').setValue('   ')
    await wrapper.get('[data-testid="modal-ok-btn"]').trigger('click')
    expect(store.toastError).toEqual({
      title: 'Host Validation Error',
      message: 'Hostname and SSH user are required.'
    })
    expect(addHostSpy).not.toHaveBeenCalled()

    // Switch to Local mode -> hides SSH Port, SSH Key, and TOFU panel; auto-fills localhost & reactive localUser
    await wrapper.get('input[type="radio"][value="local"]').setValue(true)
    await flushPromises()

    expect(wrapper.find('#ssh-port-input').exists()).toBe(false)
    expect(wrapper.find('#ssh-key-input').exists()).toBe(false)
    expect(wrapper.find('[data-testid="modal-ssh-trust-panel"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('Runtime User')
    expect((wrapper.get('#hostname-input').element as HTMLInputElement).value).toBe('localhost')

    // Local validation error message when runtime user is still blank
    store.toastError = null
    await wrapper.get('[data-testid="modal-ok-btn"]').trigger('click')
    expect(store.toastError).toEqual({
      title: 'Host Validation Error',
      message: 'Hostname and local runtime user are required.'
    })

    // Arriving store.localUser auto-populates sshUser while modal is visible
    store.localUser = '  cardano-svc  '
    await flushPromises()
    expect((wrapper.get('#ssh-user-input').element as HTMLInputElement).value).toBe('cardano-svc')

    await wrapper.get('#cardano-cli-input').setValue('  /usr/local/bin/cardano-cli  ')
    await wrapper.get('#cardano-node-input').setValue('  /usr/local/bin/cardano-node  ')
    await wrapper.get('#node-home-path-input').setValue('  /opt/cardano  ')
    await wrapper.get('[data-testid="modal-ok-btn"]').trigger('click')

    expect(addHostSpy).toHaveBeenCalledWith(
      expect.objectContaining({
        type: 'local',
        hostname: 'localhost',
        sshUser: 'cardano-svc',
        sshPort: 22,
        sshPemPath: '',
        cardanoCliPath: '/usr/local/bin/cardano-cli',
        cardanoNodePath: '/usr/local/bin/cardano-node',
        nodeHomePath: '/opt/cardano'
      })
    )

    // Receiving Host Saved toast closes modal, resets form, and refreshes hosts
    store.toastSuccess = { title: 'Host Saved', message: 'Saved localhost' }
    await flushPromises()
    expect(wrapper.find('[data-testid="bmodal-stub"]').exists()).toBe(false)
    expect(requestHostsSpy).toHaveBeenCalled()
  })

  it('submits trimmed remote host configuration with normalized numeric sshPort', async () => {
    const { wrapper, store } = mountHostModal([], 'cardano')
    const addHostSpy = vi.spyOn(store, 'addHost')

    emitter.emit('add-host')
    await flushPromises()

    const formEl = wrapper.get('form').element as HTMLFormElement
    vi.spyOn(formEl, 'checkValidity').mockReturnValue(true)

    await wrapper.get('#hostname-input').setValue('  bp1.pool.io  ')
    await wrapper.get('#ssh-user-input').setValue('  ec2-user  ')
    await wrapper.get('#ssh-port-input').setValue('2200')
    await wrapper.get('#ssh-key-input').setValue('  /home/ec2-user/.ssh/id_ed25519  ')
    await wrapper.get('#cardano-cli-input').setValue(' /opt/bin/cardano-cli ')
    await wrapper.get('#cardano-node-input').setValue(' /opt/bin/cardano-node ')
    await wrapper.get('#node-home-path-input').setValue(' /opt/nodes ')

    await wrapper.get('form').trigger('submit')

    expect(addHostSpy).toHaveBeenCalledWith(
      expect.objectContaining({
        type: 'remote',
        hostname: 'bp1.pool.io',
        sshUser: 'ec2-user',
        sshPort: 2200,
        sshPemPath: '/home/ec2-user/.ssh/id_ed25519',
        cardanoCliPath: '/opt/bin/cardano-cli',
        cardanoNodePath: '/opt/bin/cardano-node',
        nodeHomePath: '/opt/nodes'
      })
    )
  })

  it('authorizes accept, reset, and manual update SSH fingerprint actions via spending-password modal and copies fingerprint', async () => {
    vi.useFakeTimers()
    const writeText = vi.fn().mockResolvedValue(undefined)
    Object.defineProperty(navigator, 'clipboard', {
      value: { writeText },
      configurable: true
    })

    const mismatchedHost: Host = {
      ...sampleRemoteHost,
      id: 21,
      sshFingerprint: 'SHA256:oldPinnedFingerprintValue0000000000000000000',
      sshMismatchFingerprint: 'SHA256:newPresentedFingerprintValue1111111111111111'
    }

    const { wrapper, store, modalStore } = mountHostModal([mismatchedHost], 'cardano')
    const requestHostsSpy = vi.spyOn(store, 'requestHosts')
    const updateFpSpy = vi
      .spyOn(store, 'updateHostFingerprint')
      .mockRejectedValueOnce(new Error('Invalid spending password'))
      .mockResolvedValueOnce({
        requestId: '00000000-0000-4000-8000-000000000010',
        hostId: 21,
        action: 'accept',
        sshFingerprint: mismatchedHost.sshMismatchFingerprint!,
        message: 'Accepted key'
      })
      .mockResolvedValueOnce({
        requestId: '00000000-0000-4000-8000-000000000011',
        hostId: 21,
        action: 'update',
        sshFingerprint: 'SHA256:manualVerifiedKey222222222222222222222222222',
        message: 'Pinned manual key'
      })
      .mockResolvedValueOnce({
        requestId: '00000000-0000-4000-8000-000000000012',
        hostId: 21,
        action: 'reset',
        sshFingerprint: null,
        message: 'Reset key'
      })

    emitter.emit('edit-host', mismatchedHost)
    await flushPromises()

    expect(wrapper.text()).toContain('Key Mismatch — Blocked')
    expect(wrapper.find('[data-testid="modal-mismatch-warning"]').exists()).toBe(true)

    // Copy saved fingerprint button
    await wrapper.get('button[aria-label="Copy saved SSH fingerprint"]').trigger('click')
    await flushPromises()
    expect(writeText).toHaveBeenCalledWith(mismatchedHost.sshFingerprint)
    vi.advanceTimersByTime(1900)
    await flushPromises()

    // 1. Accept mismatched key (with initial wrong password retry)
    await wrapper.get('[data-testid="modal-accept-key-btn"]').trigger('click')
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.action).toBe('modal-host-fingerprint-action')
    expect(modalStore.actionLabel).toBe('Accept SSH Host Key')
    expect(modalStore.targetLabel).toBe('relay-eu.stakepool.io:2222')
    expect(modalStore.summaryTone).toBe('amber')
    expect(modalStore.summaryValue).toBe(mismatchedHost.sshMismatchFingerprint)

    await expect(modalStore.submitPassword('wrong-pass')).resolves.toBe(false)
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.errorKind).toBe('password')

    // Sync live store host when accept succeeds
    store.hosts[0] = {
      ...mismatchedHost,
      sshFingerprint: mismatchedHost.sshMismatchFingerprint,
      sshMismatchFingerprint: null
    }
    await expect(modalStore.submitPassword('valid-pass')).resolves.toBe(true)
    await flushPromises()
    expect(updateFpSpy).toHaveBeenNthCalledWith(2, expect.any(String), {
      hostId: 21,
      action: 'accept',
      fingerprint: mismatchedHost.sshMismatchFingerprint,
      spendingPassword: 'valid-pass'
    })
    expect(requestHostsSpy).toHaveBeenCalled()

    // 2. Manual fingerprint update (disabled when blank, trims input, hides manual field on success)
    await wrapper.get('[data-testid="toggle-manual-fingerprint-btn"]').trigger('click')
    const saveManualBtn = wrapper.get('[data-testid="save-manual-fingerprint-btn"]')
    expect((saveManualBtn.element as HTMLButtonElement).disabled).toBe(true)

    await wrapper.get('#manual-fingerprint-input').setValue('  SHA256:manualVerifiedKey222222222222222222222222222  ')
    expect((saveManualBtn.element as HTMLButtonElement).disabled).toBe(false)
    await saveManualBtn.trigger('click')

    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Pin SSH Host Key')
    expect(modalStore.summaryValue).toBe('SHA256:manualVerifiedKey222222222222222222222222222')

    await expect(modalStore.submitPassword('valid-pass')).resolves.toBe(true)
    await flushPromises()
    expect(updateFpSpy).toHaveBeenNthCalledWith(3, expect.any(String), {
      hostId: 21,
      action: 'update',
      fingerprint: 'SHA256:manualVerifiedKey222222222222222222222222222',
      spendingPassword: 'valid-pass'
    })
    expect(wrapper.find('#manual-fingerprint-input').exists()).toBe(false)

    // 3. Reset pinned fingerprint
    await wrapper.get('[data-testid="modal-reset-pinned-btn"]').trigger('click')
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Reset SSH Host Key')
    expect(modalStore.summaryValue).toContain('re-pin via TOFU on next connect')

    await expect(modalStore.submitPassword('valid-pass')).resolves.toBe(true)
    await flushPromises()
    expect(updateFpSpy).toHaveBeenNthCalledWith(4, expect.any(String), {
      hostId: 21,
      action: 'reset',
      fingerprint: undefined,
      spendingPassword: 'valid-pass'
    })

    // Unmount cancels any pending fingerprint confirmation and unsubscribes emitter listeners
    const cancelSpy = vi.spyOn(modalStore, 'cancelIfAction')
    wrapper.unmount()
    expect(cancelSpy).toHaveBeenCalledWith('modal-host-fingerprint-action')
  })
})
