import { afterEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises, mount, shallowMount } from '@vue/test-utils'
import LeiosKeyPanel from '@/components/LeiosKeyPanel.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'

const wrappers: { unmount: () => void }[] = []
afterEach(() => { wrappers.splice(0).forEach(item => item.unmount()); vi.restoreAllMocks() })

type Panel = { registrationAction: 'register' | 'rotate' | 'cancel'; registrationPayer: number; registrationKeyId: number; requestRegistration: () => Promise<void> }
function setup() {
  setActivePinia(createPinia())
  const store = useJorManagerStore()
  const modalStore = useSpendingPasswordModalStore()
  store.connected = true
  // The fixture only supplies fields the panel reads.
  store.nodes = [{ id: 1, name: 'pool', type: 'core', hostId: 2, poolId: 'pool1' }] as unknown as typeof store.nodes
  store.networkReadStates = { test: { networkKey: 'test', walletReady: true } } as unknown as typeof store.networkReadStates
  store.leiosStatus = { target: { nodeId: 1, hostId: 2, networkKey: 'test' }, era: 'dijkstra', readState: { status: 'complete' }, keys: [{ keyId: 9, publicKeyHex: 'key', proofValidated: true }] }
  vi.spyOn(store, 'requestLeiosStatus').mockImplementation(() => {})
  const wrapper = shallowMount(LeiosKeyPanel, { props: { nodeId: 1 } })
  wrappers.push(wrapper)
  return { store, modalStore, state: wrapper.vm as unknown as Panel }
}

describe('direct key registration', () => {
  it('authorizes rotation once and retains the request id after a lost response', async () => {
    const { store, modalStore, state } = setup()
    const socket = vi.spyOn(store, 'socketRequest').mockRejectedValue(new Error('connection lost'))
    state.registrationAction = 'rotate'
    state.registrationPayer = 3
    state.registrationKeyId = 9
    void state.requestRegistration()
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Rotate Leios Voting Key')
    expect(modalStore.targetLabel).toContain('pool')

    const pendingFirst = modalStore.submitPassword('secret')
    void modalStore.submitPassword('secret')
    await pendingFirst
    await flushPromises()
    expect(socket).toHaveBeenCalledTimes(1)
    expect(socket.mock.calls[0][0]).toBe('/jormanager/leios/registration/submit')
    const firstRequestId = socket.mock.calls[0][2].requestId as string
    expect(socket.mock.calls[0][2]).toMatchObject({ nodeId: 1, action: 'rotate', keyId: 9, spendingPassword: 'secret' })
    expect(modalStore.errorKind).toBe('uncertain')

    await modalStore.submitPassword('secret')
    await flushPromises()
    expect(socket.mock.calls[1][2].requestId).toBe(firstRequestId)

    modalStore.cancel()
    state.registrationAction = 'cancel'
    void state.requestRegistration()
    await modalStore.submitPassword('secret')
    await flushPromises()
    expect(socket.mock.calls[2][2]).toMatchObject({ action: 'cancel', keyId: null })
    expect(socket.mock.calls[2][2].requestId).not.toBe(firstRequestId)
  })

  it('dispatches registration without wallet coverage readiness', async () => {
    const { store, modalStore, state } = setup()
    const socket = vi.spyOn(store, 'socketRequest').mockRejectedValue(new Error('Rejected'))
    state.registrationAction = 'cancel'
    state.registrationPayer = 3
    void state.requestRegistration()
    store.networkInvalidations.test = 1
    await modalStore.submitPassword('secret')
    await flushPromises()
    expect(socket).toHaveBeenCalledWith('/jormanager/leios/registration/submit', 'leios_registration_submitted', expect.objectContaining({ nodeId: 1, action: 'cancel', spendingPassword: 'secret' }))
  })
})

describe('direct key actions', () => {
  function mounted() {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = true
    store.nodes = [{ id: 1, name: 'pool', type: 'core', hostId: 2, poolId: 'pool1' }] as unknown as typeof store.nodes
    store.leiosStatus = { target: { nodeId: 1, hostId: 2, networkKey: 'test' }, era: 'dijkstra',
      readState: { status: 'complete' }, keys: [{ keyId: 9, publicKeyHex: 'key', proofValidated: true }] }
    vi.spyOn(store, 'requestLeiosStatus').mockImplementation(() => {})
    const wrapper = mount(LeiosKeyPanel, { props: { nodeId: 1 }, global: {
      stubs: { BButton: { template: '<button :disabled="$attrs.disabled"><slot /></button>' } }
    } })
    wrappers.push(wrapper)
    return { store, modalStore, wrapper }
  }

  it('shows factual empty history without workflow guidance', async () => {
    const { store, wrapper } = mounted()
    store.leiosStatus = { target: { nodeId: 1, hostId: 2, networkKey: 'test' }, era: 'dijkstra',
      readState: { status: 'unavailable' }, keys: [] }
    await flushPromises()
    expect(wrapper.text()).toContain('No public keys returned.')
    expect(wrapper.text()).not.toContain('Review key installation')
    expect(wrapper.findAll('input[type="checkbox"]')).toHaveLength(0)
  })

  it('prepares with one prompt and displays the acknowledged key', async () => {
    const { store, modalStore, wrapper } = mounted()
    const socket = vi.spyOn(store, 'socketRequest').mockImplementation(async (_destination, _type, payload) => ({
      requestId: payload.requestId, target: payload.target, key: { keyId: 10 }
    }) as never)
    await wrapper.findAll('button').find(button => button.text() === 'Prepare key')!.trigger('click')
    await flushPromises()
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Prepare Leios Key')
    await modalStore.submitPassword('secret')
    await flushPromises()
    expect(socket).toHaveBeenCalledTimes(1)
    expect(socket.mock.calls[0][0]).toBe('/jormanager/leios/key/prepare')
    expect(socket.mock.calls[0][2]).toMatchObject({ intent: 'prepare', spendingPassword: 'secret' })
    expect(wrapper.text()).toContain('Key 10 prepared.')
  })

  it('preserves signing key across failed password or modal cancel and wipes it only on server success or unmount', async () => {
    const { store, modalStore, wrapper } = mounted()
    const socket = vi
      .spyOn(store, 'socketRequest')
      .mockRejectedValueOnce(new Error('Authorization required'))
      .mockImplementationOnce(async (_dest, _type, payload) => ({
        requestId: payload.requestId,
        target: payload.target,
        key: { keyId: 12 }
      }) as never)

    await wrapper.get('#leios-signing-key').setValue('private envelope')
    await wrapper.findAll('button').find(button => button.text() === 'Import key')!.trigger('click')
    await flushPromises()

    expect(modalStore.summaryValue).not.toContain('private envelope')

    // Wrong password rejects: signingKey remains intact so user can retry immediately
    const failed = await modalStore.submitPassword('wrong-secret')
    await flushPromises()
    expect(failed).toBe(false)
    expect(socket).toHaveBeenCalledTimes(1)
    const firstReqId = socket.mock.calls[0][2].requestId as string
    expect(socket.mock.calls[0][2]).toMatchObject({ intent: 'import', signingKey: 'private envelope', spendingPassword: 'wrong-secret' })
    expect((wrapper.get('#leios-signing-key').element as HTMLTextAreaElement).value).toBe('private envelope')

    // Cancelling the modal also preserves signingKey until success or unmount
    modalStore.cancel()
    expect((wrapper.get('#leios-signing-key').element as HTMLTextAreaElement).value).toBe('private envelope')

    // Re-open without editing keeps same requestId; succeeding wipes signingKey
    await wrapper.findAll('button').find(button => button.text() === 'Import key')!.trigger('click')
    await flushPromises()
    const succeeded = await modalStore.submitPassword('correct-secret')
    await flushPromises()
    expect(succeeded).toBe(true)
    expect(socket).toHaveBeenCalledTimes(2)
    expect(socket.mock.calls[1][2].requestId).toBe(firstReqId)
    expect((wrapper.get('#leios-signing-key').element as HTMLTextAreaElement).value).toBe('')

    // Editing form generates a fresh requestId
    await wrapper.get('#leios-signing-key').setValue('second envelope')
    socket.mockImplementationOnce(async (_dest, _type, payload) => ({
      requestId: payload.requestId,
      target: payload.target,
      key: { keyId: 13 }
    }) as never)
    await wrapper.findAll('button').find(button => button.text() === 'Import key')!.trigger('click')
    await flushPromises()
    await modalStore.submitPassword('correct-secret')
    await flushPromises()
    expect(socket.mock.calls[2][2].requestId).not.toBe(firstReqId)
  })

  it('installs directly, rejects an outdated target before dispatch, and wipes sudoPassword only after install succeeds', async () => {
    const { store, modalStore, wrapper } = mounted()
    const socket = vi
      .spyOn(store, 'socketRequest')
      .mockRejectedValueOnce(new Error('Authorization required'))
      .mockImplementationOnce(async (_dest, _type, payload) => ({
        requestId: payload.requestId,
        target: payload.target,
        keyId: 9,
        state: 'installed',
        installedFingerprint: 'fp-installed',
        loadedFingerprint: 'fp-loaded',
        reason: 'ok'
      }) as never)

    const sudo = wrapper.get('input[type="password"]')
    await sudo.setValue('sudo')
    await wrapper.findAll('button').find(button => button.text() === 'Install key')!.trigger('click')
    await flushPromises()
    store.networkInvalidations.test = 1
    await modalStore.submitPassword('secret')
    await flushPromises()
    expect(socket).not.toHaveBeenCalled()
    expect((sudo.element as HTMLInputElement).value).toBe('sudo')

    modalStore.cancel()
    await wrapper.findAll('button').find(button => button.text() === 'Install key')!.trigger('click')
    await flushPromises()
    // Wrong spending password keeps sudoPassword intact
    await modalStore.submitPassword('bad-secret')
    await flushPromises()
    expect(socket).toHaveBeenCalledTimes(1)
    expect((sudo.element as HTMLInputElement).value).toBe('sudo')
    const secondReqId = socket.mock.calls[0][2].requestId as string

    // Retry with valid password succeeds and wipes sudoPassword
    await modalStore.submitPassword('secret')
    await flushPromises()
    expect(socket).toHaveBeenCalledTimes(2)
    expect(socket.mock.calls[1][0]).toBe('/jormanager/leios/key/install')
    expect(socket.mock.calls[1][2]).toEqual({
      requestId: secondReqId,
      target: { nodeId: 1, hostId: 2, poolId: 'pool1', networkKey: 'test' },
      keyId: 9,
      sudoPassword: 'sudo',
      spendingPassword: 'secret'
    })
    expect((sudo.element as HTMLInputElement).value).toBe('')
    expect(wrapper.text()).not.toContain('Review key installation')
  })

  it('shows calm Conway inactive state, hides key management and rotate option, and formats structured objects cleanly', async () => {
    const { store, wrapper } = mounted()
    store.leiosStatus = {
      target: { nodeId: 1, hostId: 2, networkKey: 'mainnet' },
      era: 'conway',
      readState: {
        status: 'unavailable',
        asOf: '2026-11-20T00:00:00Z',
        observedPoint: { slot: '123456', hash: 'abcdef0123456789abcdef0123456789' },
        lastCompletePoint: { slot: '123455', hash: '11223344556677889900aabbccddeeff' },
        reasonCode: 'LEIOS_UNAVAILABLE',
        affectedData: ['leios_keys', 'pool_observations']
      },
      keys: [
        {
          keyId: 9,
          publicKeyHex: 'aabb',
          proofValidated: true,
          registration: { current: true, effectiveEpoch: '510' },
          eligibility: { eligible: true, markEpoch: '511' },
          installation: { state: 'installed', stale: false, installedFingerprint: 'fp1234567890abcdef' }
        }
      ]
    }
    await flushPromises()
    const text = wrapper.text()
    expect(text).toContain('Leios voting keys require the Dijkstra era')
    expect(text).toContain('inactive (conway)')
    expect(text).toContain('LEIOS_INACTIVE_IN_ERA')
    expect(text).toContain('slot 123456 (abcdef012345…)')
    expect(text).toContain('none (inactive in conway)')
    expect(text).not.toContain('leios_keys, pool_observations')
    expect(text).toContain('current')
    expect(text).toContain('eligible: yes, mark: 511')
    expect(text).toContain('installed • installed: fp1234567890…')
    expect(text).not.toContain('[object Object]')
    expect(wrapper.findAll('button').find(b => b.text() === 'Prepare key')).toBeUndefined()
    expect(wrapper.findAll('button').find(b => b.text() === 'Import key')).toBeUndefined()
    expect(wrapper.findAll('button').find(b => b.text() === 'Install key')).toBeUndefined()
    const actionValues = wrapper.findAll('select option').map(o => (o.element as HTMLOptionElement).value)
    expect(actionValues).not.toContain('rotate')
    expect(actionValues).toContain('cancel')
  })

  it('hides Dijkstra-only key preparation and sudo panels while status is loading or era is null', async () => {
    const { store, wrapper } = mounted()
    store.leiosStatus = null
    await flushPromises()
    expect(wrapper.find('#leios-signing-key').exists()).toBe(false)
    expect(wrapper.find('input[type="password"]').exists()).toBe(false)
    expect(wrapper.findAll('button').find(b => b.text() === 'Prepare key')).toBeUndefined()

    store.leiosStatus = {
      target: { nodeId: 1, hostId: 2, networkKey: 'mainnet' },
      era: null,
      readState: { status: 'unavailable' },
      keys: []
    }
    await flushPromises()
    expect(wrapper.find('#leios-signing-key').exists()).toBe(false)
    expect(wrapper.find('input[type="password"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('Current chain era is unavailable from the observer node')
  })
})
