import { afterEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { flushPromises, mount } from '@vue/test-utils'
import LeiosKeyPanel from '@/components/LeiosKeyPanel.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'

const wrappers: { unmount: () => void }[] = []
afterEach(() => { wrappers.splice(0).forEach(item => item.unmount()); vi.restoreAllMocks() })

function mountPanel() {
  setActivePinia(createPinia())
  const store = useJorManagerStore()
  const modalStore = useSpendingPasswordModalStore()
  store.connected = true
  store.nodes = [{ id: 1, name: 'pool', type: 'core', hostId: 2, poolId: 'pool1' }] as unknown as typeof store.nodes
  store.networkReadStates = { test: { networkKey: 'test', walletReady: true } } as unknown as typeof store.networkReadStates
  store.leiosStatus = {
    target: { nodeId: 1, hostId: 2, networkKey: 'test' },
    era: 'dijkstra',
    readState: { status: 'complete' },
    keys: [{ keyId: 9, publicKeyHex: 'key', proofValidated: true }],
    producerNodeId: 1,
    producerNodeName: 'pool',
    usesBulkCredentials: false,
    pendingRestart: false
  }
  vi.spyOn(store, 'requestLeiosStatus').mockImplementation(() => {})
  const wrapper = mount(LeiosKeyPanel, {
    props: { nodeId: 1 },
    global: {
      directives: { 'b-tooltip': {} },
      stubs: {
        'font-awesome-icon': true,
        BButton: { template: '<button :disabled="$attrs.disabled"><slot /></button>' }
      }
    }
  })
  wrappers.push(wrapper)
  return { store, modalStore, wrapper }
}

async function submitInlinePassword(wrapper: ReturnType<typeof mount>, password: string) {
  await wrapper.get('#spending-password-input').setValue(password)
  await wrapper.get('#modal-confirm').trigger('click')
  await flushPromises()
}

type PanelVm = {
  registrationPayer: number
  registrationKeyId: number
  requestRegistration: () => void
}

describe('direct key registration', () => {
  it('auto-selects rotate when an active key exists, authorizes inline, and retains request id across lost responses', async () => {
    const { store, modalStore, wrapper } = mountPanel()
    store.leiosStatus = {
      target: { nodeId: 1, hostId: 2, networkKey: 'test' },
      era: 'dijkstra',
      readState: { status: 'complete' },
      keys: [
        { keyId: 8, publicKeyHex: 'old-active-key', proofValidated: true, registration: { current: true, future: false, effectiveEpoch: '510' }, installation: { state: 'installed' } },
        { keyId: 9, publicKeyHex: 'new-key', proofValidated: true, installation: { state: 'installed' } }
      ],
      producerNodeId: 1,
      producerNodeName: 'pool',
      usesBulkCredentials: true,
      pendingRestart: false
    }
    await flushPromises()

    const state = wrapper.vm as unknown as PanelVm
    const socket = vi.spyOn(store, 'socketRequest').mockRejectedValue(new Error('connection lost'))

    state.registrationPayer = 3
    state.registrationKeyId = 9
    await flushPromises()
    state.requestRegistration()
    await flushPromises()

    expect(modalStore.isVisible).toBe(false)
    expect(wrapper.find('[data-testid="spending-password-step"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="spending-password-action"]').text()).toBe('Rotate voting key')
    expect(wrapper.get('[data-testid="spending-password-target"]').text()).toContain('pool')

    await submitInlinePassword(wrapper, 'secret')
    expect(socket).toHaveBeenCalledTimes(1)
    expect(socket.mock.calls[0][0]).toBe('/jormanager/leios/registration/submit')
    const firstRequestId = socket.mock.calls[0][2].requestId as string
    expect(socket.mock.calls[0][2]).toMatchObject({ nodeId: 1, action: 'rotate', keyId: 9, spendingPassword: 'secret' })
    expect(wrapper.get('[data-testid="spending-password-error"]').attributes('data-error-kind')).toBe('uncertain')

    await submitInlinePassword(wrapper, 'secret')
    expect(socket.mock.calls[1][2].requestId).toBe(firstRequestId)

    // Changing selected key produces a fresh requestId
    await wrapper.get('#modal-cancel').trigger('click')
    await flushPromises()
    state.registrationKeyId = 8
    await flushPromises()
    state.requestRegistration()
    await flushPromises()
    await submitInlinePassword(wrapper, 'secret')
    expect(socket.mock.calls[2][2].requestId).not.toBe(firstRequestId)
  })

  it('auto-selects register on initial setup and warns without blocking if key is not yet installed', async () => {
    const { store, wrapper } = mountPanel()
    const state = wrapper.vm as unknown as PanelVm
    const socket = vi.spyOn(store, 'socketRequest').mockRejectedValue(new Error('Rejected'))

    expect(wrapper.find('[data-testid="leios-uninstalled-warning"]').text()).toContain('Key #9 is not installed on pool yet')
    state.registrationPayer = 3
    state.registrationKeyId = 9
    await flushPromises()
    state.requestRegistration()
    await flushPromises()
    store.networkInvalidations.test = 1
    await submitInlinePassword(wrapper, 'secret')
    expect(socket).toHaveBeenCalledWith(
      '/jormanager/leios/registration/submit',
      'leios_registration_submitted',
      expect.objectContaining({ nodeId: 1, action: 'register', keyId: 9, spendingPassword: 'secret' })
    )
  })
})

describe('direct key actions & workflow UX', () => {
  it('shows guided 4-step workflow, collapsible import form, and empty key history', async () => {
    const { store, wrapper } = mountPanel()
    store.leiosStatus = {
      target: { nodeId: 1, hostId: 2, networkKey: 'test' },
      era: 'dijkstra',
      readState: { status: 'unavailable' },
      keys: []
    }
    await flushPromises()
    expect(wrapper.text()).toContain('No public keys returned.')
    expect(wrapper.find('[data-testid="leios-lifecycle-steps"]').exists()).toBe(true)
    expect(wrapper.get('[data-testid="leios-next-step"]').text()).toContain('Step 1 — Prepare a voting key')
    expect(wrapper.find('[data-testid="leios-import-form"]').exists()).toBe(false)
    expect(wrapper.findAll('input[type="checkbox"]')).toHaveLength(0)
  })

  it('prepares with one inline prompt and displays the acknowledged key', async () => {
    const { store, modalStore, wrapper } = mountPanel()
    const socket = vi.spyOn(store, 'socketRequest').mockImplementation(async (_destination, _type, payload) => ({
      requestId: payload.requestId, target: payload.target, key: { keyId: 10 }
    }) as never)
    await wrapper.findAll('button').find(button => button.text() === 'Prepare key')!.trigger('click')
    await flushPromises()
    expect(modalStore.isVisible).toBe(false)
    expect(wrapper.get('[data-testid="spending-password-action"]').text()).toBe('Prepare Leios key')
    await submitInlinePassword(wrapper, 'secret')
    expect(socket).toHaveBeenCalledTimes(1)
    expect(socket.mock.calls[0][0]).toBe('/jormanager/leios/key/prepare')
    expect(socket.mock.calls[0][2]).toMatchObject({ intent: 'prepare', spendingPassword: 'secret' })
    expect(wrapper.text()).toContain('Key 10 prepared.')
  })

  it('preserves signing key across failed password or back action and wipes it only on server success or unmount', async () => {
    const { store, wrapper } = mountPanel()
    const socket = vi
      .spyOn(store, 'socketRequest')
      .mockRejectedValueOnce(new Error('Authorization required'))
      .mockImplementationOnce(async (_dest, _type, payload) => ({
        requestId: payload.requestId,
        target: payload.target,
        key: { keyId: 12 }
      }) as never)

    await wrapper.get('[data-testid="toggle-import-key-btn"]').trigger('click')
    await flushPromises()
    await wrapper.get('#leios-signing-key').setValue('private envelope')
    await wrapper.findAll('button').find(button => button.text() === 'Import key')!.trigger('click')
    await flushPromises()

    expect(wrapper.get('[data-testid="spending-password-detail"]').text()).not.toContain('private envelope')

    await submitInlinePassword(wrapper, 'wrong-secret')
    expect(socket).toHaveBeenCalledTimes(1)
    const firstReqId = socket.mock.calls[0][2].requestId as string
    expect(socket.mock.calls[0][2]).toMatchObject({ intent: 'import', signingKey: 'private envelope', spendingPassword: 'wrong-secret' })

    // Going back preserves signingKey until success or unmount
    await wrapper.get('#modal-cancel').trigger('click')
    await flushPromises()
    expect((wrapper.get('#leios-signing-key').element as HTMLTextAreaElement).value).toBe('private envelope')

    // Re-open without editing keeps same requestId; succeeding wipes signingKey
    await wrapper.findAll('button').find(button => button.text() === 'Import key')!.trigger('click')
    await flushPromises()
    await submitInlinePassword(wrapper, 'correct-secret')
    expect(socket).toHaveBeenCalledTimes(2)
    expect(socket.mock.calls[1][2].requestId).toBe(firstReqId)
    expect(wrapper.find('[data-testid="leios-import-form"]').exists()).toBe(false)

    // Re-open import form and edit to generate a fresh requestId
    await wrapper.get('[data-testid="toggle-import-key-btn"]').trigger('click')
    await flushPromises()
    expect((wrapper.get('#leios-signing-key').element as HTMLTextAreaElement).value).toBe('')
    await wrapper.get('#leios-signing-key').setValue('second envelope')
    socket.mockImplementationOnce(async (_dest, _type, payload) => ({
      requestId: payload.requestId,
      target: payload.target,
      key: { keyId: 13 }
    }) as never)
    await wrapper.findAll('button').find(button => button.text() === 'Import key')!.trigger('click')
    await flushPromises()
    await submitInlinePassword(wrapper, 'correct-secret')
    expect(socket.mock.calls[2][2].requestId).not.toBe(firstReqId)
  })

  it('installs directly, hides sudo input for bulk credentials, and wipes sudoPassword on non-bulk install success', async () => {
    const { store, wrapper } = mountPanel()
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

    await wrapper.get('#leios-sudo-password').setValue('sudo')
    await wrapper.findAll('button').find(button => button.text() === 'Install key')!.trigger('click')
    await flushPromises()
    store.networkInvalidations.test = 1
    await submitInlinePassword(wrapper, 'secret')
    expect(socket).not.toHaveBeenCalled()

    await wrapper.get('#modal-cancel').trigger('click')
    await flushPromises()
    expect((wrapper.get('#leios-sudo-password').element as HTMLInputElement).value).toBe('sudo')

    await wrapper.findAll('button').find(button => button.text() === 'Install key')!.trigger('click')
    await flushPromises()
    await submitInlinePassword(wrapper, 'bad-secret')
    expect(socket).toHaveBeenCalledTimes(1)
    const secondReqId = socket.mock.calls[0][2].requestId as string

    await submitInlinePassword(wrapper, 'secret')
    expect(socket).toHaveBeenCalledTimes(2)
    expect(socket.mock.calls[1][0]).toBe('/jormanager/leios/key/install')
    expect(socket.mock.calls[1][2]).toEqual({
      requestId: secondReqId,
      target: { nodeId: 1, hostId: 2, poolId: 'pool1', networkKey: 'test' },
      keyId: 9,
      sudoPassword: 'sudo',
      spendingPassword: 'secret'
    })
    expect((wrapper.get('#leios-sudo-password').element as HTMLInputElement).value).toBe('')

    // Bulk-credential mode hides sudo input completely and shows pending restart action
    store.leiosStatus = {
      ...(store.leiosStatus as Record<string, unknown>),
      usesBulkCredentials: true,
      pendingRestart: true,
      keys: [{ keyId: 9, publicKeyHex: 'key', proofValidated: true, installation: { state: 'installed' } }]
    }
    await flushPromises()
    expect(wrapper.find('[data-testid="leios-sudo-input-group"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="leios-restart-producer-btn"]').exists()).toBe(true)
    const sendSpy = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})
    await wrapper.get('[data-testid="leios-restart-producer-btn"]').trigger('click')
    expect(sendSpy).toHaveBeenCalledWith('/jormanager/restartnode', '1')
  })

  it('shows calm Conway inactive state without cancel retirement or Dijkstra registration controls, and expands observation details on click', async () => {
    const { store, wrapper } = mountPanel()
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

    expect(wrapper.text()).toContain('Leios voting keys require the Dijkstra era')
    expect(wrapper.text()).toContain('Inactive (conway)')
    expect(wrapper.find('[data-testid="leios-registration-panel"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="leios-observation-details"]').exists()).toBe(false)

    await wrapper.get('[data-testid="toggle-observation-details-btn"]').trigger('click')
    await flushPromises()
    const text = wrapper.text()
    expect(text).toContain('LEIOS_INACTIVE_IN_ERA')
    expect(text).toContain('slot 123456 (abcdef012345…)')
    expect(text).toContain('none (inactive in conway)')
    expect(text).not.toContain('leios_keys, pool_observations')
    expect(text).toContain('current')
    expect(text).toContain('eligible: yes, mark: 511')
    expect(text).toContain('installed, installed: fp1234567890…')
    expect(text).not.toContain('[object Object]')
    expect(wrapper.findAll('button').find(b => b.text() === 'Prepare key')).toBeUndefined()
    expect(wrapper.findAll('button').find(b => b.text() === 'Install key')).toBeUndefined()
  })

  it('shows loading skeleton while leiosStatusRequest is pending and hides Dijkstra panels when era is null', async () => {
    const { store, wrapper } = mountPanel()
    store.leiosStatus = null
    store.leiosStatusRequest = { requestId: 'req-1', nodeId: 1, hostId: 2, networkKey: 'test', invalidated: false }
    await flushPromises()
    expect(wrapper.find('[data-testid="leios-loading-skeleton"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="leios-registration-panel"]').exists()).toBe(false)

    store.leiosStatusRequest = null
    store.leiosStatus = {
      target: { nodeId: 1, hostId: 2, networkKey: 'mainnet' },
      era: null,
      readState: { status: 'unavailable' },
      keys: []
    }
    await flushPromises()
    expect(wrapper.find('[data-testid="leios-loading-skeleton"]').exists()).toBe(false)
    expect(wrapper.find('#leios-signing-key').exists()).toBe(false)
    expect(wrapper.find('#leios-sudo-password').exists()).toBe(false)
    expect(wrapper.text()).toContain('Current chain era is unavailable from the observer node')
  })

  it('truncates long BLS public keys in the prepared key dropdown and long network keys in the header with full titles', async () => {
    const { store, wrapper } = mountPanel()
    const fullBlsKey = '15d811e0fdfd49dbd8d1451da49cc4c1f42697eccabf737d11d032ccc0a5f7d9'.repeat(6)
    const fullNetworkKey = '2:2022-10-25T00:00:00Z:c5ccb45161676718a8c08b1362ec1ef2cee516fd123aecafacf0f3e4625a746a:RequiresMagic:-:83de1d7302569ad56cf9139a41e2e11346d4cb4a31c00142557b6ab3fa550761:363498d1024f84bb39d3fa9593ce391483cb40d479b87233f868d6e57c3a400d'
    store.leiosStatus = {
      target: { nodeId: 1, hostId: 2, networkKey: fullNetworkKey },
      era: 'dijkstra',
      readState: { status: 'complete' },
      keys: [{ keyId: 2, publicKeyHex: fullBlsKey, proofValidated: true }]
    }
    await flushPromises()

    const keyOptions = wrapper.get('[data-testid="leios-key-select"]').findAll('option')
    expect(keyOptions).toHaveLength(2)
    expect(keyOptions[1].text()).toBe(`2 — ${fullBlsKey.slice(0, 12)}…${fullBlsKey.slice(-10)}`)
    expect(keyOptions[1].attributes('title')).toBe(fullBlsKey)

    const networkSpan = wrapper.find(`[title="${fullNetworkKey}"]`)
    expect(networkSpan.exists()).toBe(true)
    expect(networkSpan.text()).toBe(`${fullNetworkKey.slice(0, 28)}…${fullNetworkKey.slice(-10)}`)
    expect(wrapper.text()).not.toContain(fullNetworkKey)
  })

  it('displays 12.0.1 live participation counters, NotVoted reasons, producer scope note, and tracing hint', async () => {
    const { store, wrapper } = mountPanel()
    store.leiosStatus = {
      target: { nodeId: 1, hostId: 2, networkKey: 'test' },
      era: 'dijkstra',
      readState: { status: 'complete' },
      keys: [{ keyId: 9, publicKeyHex: 'key', proofValidated: true }],
      producerNodeId: 1,
      producerNodeName: 'pool',
      usesBulkCredentials: true,
      pendingRestart: false,
      leiosTracingConfigured: false,
      liveTelemetry: null
    }
    await flushPromises()

    expect(wrapper.find('[data-testid="leios-live-participation"]').exists()).toBe(true)
    const hint = wrapper.get('[data-testid="leios-tracing-hint"]').text()
    expect(hint).toContain('Leios.Voting.*')
    expect(hint).toContain('Forge.Loop.ForgedEndorserBlock')
    expect(hint).not.toContain('Consensus.LeiosKernel')

    // Live telemetry broadcast updates panel and dismisses missing-tracing hint
    store.handleMessage({
      type: 'leios_live_telemetry',
      data: {
        nodeId: 1,
        nodeName: 'pool',
        ebsForged: 3,
        certRbsForged: 2,
        votesCast: 19,
        votesSkipped: 4,
        votesSkippedByReason: { NotOnCommittee: 3, Superseded: 1 },
        quorumCertified: 12,
        quorumMissed: 1,
        aggregationFailures: 0,
        dbWarnings: 0,
        lastVoteSlot: 987654,
        lastEbForgedSlot: 987600,
        lastWarningDetail: 'weight=12',
        scopedToProducer: true,
        recentEvents: []
      }
    })
    await flushPromises()

    expect(wrapper.find('[data-testid="leios-tracing-hint"]').exists()).toBe(false)
    const section = wrapper.get('[data-testid="leios-live-participation"]')
    expect(section.text()).toContain('19')
    expect(section.text()).toContain('987,654')
    expect(section.text()).toContain('NotOnCommittee: 3, Superseded: 1')
    expect(section.text()).toContain('3 / 2')
    expect(section.text()).toContain('weight=12')
    expect(wrapper.get('[data-testid="leios-producer-scope-note"]').text()).toContain('Reported by producer pool')
  })
})
