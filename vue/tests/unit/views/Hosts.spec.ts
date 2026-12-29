import { afterEach, describe, expect, it, vi } from 'vitest'
import { isProxy, reactive } from 'vue'
import { createPinia, setActivePinia } from 'pinia'
import { createBootstrap, vBTooltip } from 'bootstrap-vue-next'
import { flushPromises, mount } from '@vue/test-utils'
import Hosts from '@/views/Hosts.vue'
import AddEditHostModal from '@/components/AddEditHostModal.vue'
import LeiosKeyPanel from '@/components/LeiosKeyPanel.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'
import { emitter } from '@/composables/useEventBus'
import type { Host, Node } from '@/types'

const wrappers: { unmount: () => void }[] = []
afterEach(() => {
  wrappers.splice(0).forEach(w => w.unmount())
  document.body.innerHTML = ''
  vi.restoreAllMocks()
})

const pinnedHost: Host = {
  id: 1,
  type: 'remote',
  hostname: 'relay1.stakepool.io',
  sshUser: 'cardano',
  sshPort: 22,
  sshPemPath: '/home/cardano/.ssh/id_ed25519',
  cardanoCliPath: '/usr/local/bin/cardano-cli',
  cardanoNodePath: '/usr/local/bin/cardano-node',
  nodeHomePath: '/opt/cardano',
  sshFingerprint: 'SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU',
  sshMismatchFingerprint: null,
  reachable: true,
  osRelease: 'Ubuntu 24.04.1 LTS',
  systemdActive: true,
  systemdVersion: 'systemd 255',
  passwordlessSudo: true,
  cardanoNodeVersion: 'cardano-node 10.1.4',
  cardanoCliVersion: 'cardano-cli 10.1.1.0',
  nodeHomeExists: true,
  sshLatencyMs: 24,
  lastCheckedAt: Date.now() - 12_000,
  preflightError: null
}

const mismatchedHost: Host = {
  ...pinnedHost,
  id: 2,
  hostname: 'bp1.stakepool.io',
  sshFingerprint: 'SHA256:47DEQpj8HBSa+/TImW+5JCeuQeRkm5NMpJWZG3hSuFU',
  sshMismatchFingerprint: 'SHA256:uNiVztksCsDhcc0u9e8BujQXVUpKZIDTMczCvj3tD2s'
}

const localHostWithSudoPassword: Host = {
  id: 3,
  type: 'local',
  hostname: 'localhost',
  sshUser: 'jormanager',
  sshPort: 22,
  sshPemPath: '',
  cardanoCliPath: '/usr/local/bin/cardano-cli',
  cardanoNodePath: '/usr/local/bin/cardano-node',
  nodeHomePath: '/opt/cardano',
  reachable: true,
  osRelease: 'Debian GNU/Linux 12',
  systemdActive: true,
  systemdVersion: 'systemd 252',
  passwordlessSudo: false,
  cardanoNodeVersion: 'cardano-node 10.1.4',
  cardanoCliVersion: 'cardano-cli 10.1.1.0',
  nodeHomeExists: true,
  sshLatencyMs: 2,
  lastCheckedAt: Date.now() - 8_000,
  preflightError: null
}

const degradedRemoteHost: Host = {
  ...pinnedHost,
  id: 4,
  hostname: 'relay2.stakepool.io',
  nodeHomeExists: false,
  preflightError: "Node home directory '/opt/cardano' does not exist."
}

function mountHostsView(hosts: Host[], nodes: Node[] = []) {
  setActivePinia(createPinia())
  const store = useJorManagerStore()
  const modalStore = useSpendingPasswordModalStore()
  store.connected = true
  store.hosts = hosts
  store.nodes = nodes
  vi.spyOn(store, 'sendMessage').mockImplementation(() => {})
  const wrapper = mount(Hosts, {
    global: {
      stubs: {
        'font-awesome-icon': true,
        AddEditHostModal: true
      },
      directives: {
        'b-tooltip': {}
      }
    }
  })
  wrappers.push(wrapper)
  return { store, modalStore, wrapper }
}

describe('Hosts.vue SSH fingerprint verification & mismatch alerts', () => {
  it('displays verified SSH fingerprint status without showing mismatch banner or normal-state pills when all hosts match', () => {
    const { wrapper } = mountHostsView([pinnedHost])
    expect(wrapper.find('[data-testid="host-key-mismatch-banner"]').exists()).toBe(false)
    expect(wrapper.text()).toContain('Verified')
    expect(wrapper.text()).toContain('SHA256:47DEQpj8HBSa')
    expect(wrapper.findAll('tbody .jm-pill')).toHaveLength(0)
  })

  it('displays prominent security warning with stored and received fingerprints and dispatches authorized accept & reset', async () => {
    const { store, modalStore, wrapper } = mountHostsView([pinnedHost, mismatchedHost])
    const banner = wrapper.find('[data-testid="host-key-mismatch-banner"]')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toContain('SSH Host Key Mismatch — Connections Blocked')
    expect(banner.text()).toContain('bp1.stakepool.io:22')
    expect(banner.text()).toContain(mismatchedHost.sshFingerprint!)
    expect(banner.text()).toContain(mismatchedHost.sshMismatchFingerprint!)

    const updateSpy = vi
      .spyOn(store, 'updateHostFingerprint')
      .mockRejectedValueOnce(Object.assign(new Error('Invalid spending password!'), { code: 'UNAUTHORIZED' }))
      .mockResolvedValue({
        requestId: '00000000-0000-4000-8000-000000000001',
        hostId: 2,
        action: 'accept',
        sshFingerprint: mismatchedHost.sshMismatchFingerprint!,
        message: 'Updated trusted SSH host key fingerprint'
      })

    await wrapper.find('[data-testid="accept-mismatch-btn"]').trigger('click')
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Accept SSH host key')
    expect(modalStore.targetLabel).toBe('bp1.stakepool.io:22')
    expect(modalStore.summaryValue).toBe(mismatchedHost.sshMismatchFingerprint)

    // Wrong password keeps modal open with inline error
    const firstAttempt = await modalStore.submitPassword('wrong-password')
    expect(firstAttempt).toBe(false)
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.errorKind).toBe('password')
    expect(modalStore.errorMessage).toContain('Invalid spending password!')

    // Retry with valid password succeeds
    const secondAttempt = await modalStore.submitPassword('operator-spending-password')
    expect(secondAttempt).toBe(true)
    await flushPromises()

    expect(updateSpy).toHaveBeenLastCalledWith(
      expect.any(String),
      {
        hostId: 2,
        action: 'accept',
        fingerprint: mismatchedHost.sshMismatchFingerprint,
        spendingPassword: 'operator-spending-password'
      }
    )

    // Also verify Reset Fingerprint prompt & confirmation
    await wrapper.find('[data-testid="reset-mismatch-btn"]').trigger('click')
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.actionLabel).toBe('Reset SSH host key')
    expect(modalStore.targetLabel).toBe('bp1.stakepool.io:22')
    expect(modalStore.summaryValue).toContain('SHA256:')
    await modalStore.submitPassword('operator-spending-password')
    await flushPromises()
    expect(updateSpy).toHaveBeenLastCalledWith(
      expect.any(String),
      {
        hostId: 2,
        action: 'reset',
        spendingPassword: 'operator-spending-password'
      }
    )
  })
})

describe('Hosts.vue master-detail diagnostics, preflight actions & guarded deletion', () => {
  it('renders master-detail diagnostics for selected row, filters by health tabs, and triggers on-demand preflights', async () => {
    const { store, wrapper } = mountHostsView([pinnedHost, localHostWithSudoPassword, mismatchedHost, degradedRemoteHost])
    const preflightSpy = vi.spyOn(store, 'runHostPreflight').mockResolvedValue({
      requestId: '00000000-0000-4000-8000-000000000099',
      hostId: null,
      checkedCount: 3,
      skippedCount: 1,
      message: 'Completed preflight on 3 host(s).'
    })

    // Sorted ascending: bp1.stakepool.io (mismatched) is selected initially
    const diag = wrapper.find('[data-testid="host-diagnostics-panel"]')
    expect(diag.exists()).toBe(true)
    expect(diag.text()).toContain('bp1.stakepool.io:22')
    expect((wrapper.find('[data-testid="rerun-preflight-btn"]').element as HTMLButtonElement).disabled).toBe(true)

    // Select healthy remote host row
    await wrapper.find('[data-testid="host-row-1"]').trigger('click')
    expect(diag.text()).toContain('cardano@relay1.stakepool.io:22')
    expect(diag.text()).toContain('Ubuntu 24.04.1 LTS')
    expect(diag.text()).toContain('Active (systemd 255)')
    expect(wrapper.find('[data-testid="diagnostics-sudo-value"]').text()).toBe('Ready')
    expect(diag.text()).toContain('cardano-node 10.1.4')
    expect(diag.text()).toContain('cardano-cli 10.1.1.0')
    expect(diag.text()).toContain('5 / 5 passed')

    // Re-run single host preflight
    await wrapper.find('[data-testid="rerun-preflight-btn"]').trigger('click')
    expect(preflightSpy).toHaveBeenCalledWith(expect.any(String), 1)

    // Run all preflights
    await wrapper.find('[data-testid="run-all-preflights-btn"]').trigger('click')
    expect(preflightSpy).toHaveBeenCalledWith(expect.any(String), null)

    // Filter to Healthy (pinnedHost + localHostWithSudoPassword) — requiring a sudo password does NOT degrade host health
    await wrapper.find('[data-testid="filter-tab-healthy"]').trigger('click')
    expect(wrapper.findAll('tbody tr')).toHaveLength(2)
    expect(wrapper.find('[data-testid="host-row-3"]').text()).toContain('Healthy')
    await wrapper.find('[data-testid="host-row-3"]').trigger('click')
    expect(diag.text()).toContain('5 / 5 passed')
    expect(wrapper.find('[data-testid="diagnostics-sudo-value"]').text()).toBe('Password required')

    // Filter to Attention (mismatchedHost + degradedRemoteHost)
    await wrapper.find('[data-testid="filter-tab-attention"]').trigger('click')
    const attentionRows = wrapper.findAll('tbody tr')
    expect(attentionRows).toHaveLength(2)
    expect(wrapper.find('[data-testid="host-row-1"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="host-row-3"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="host-row-4"]').text()).toContain('Degraded')
  })

  it('disables Delete Host when nodes reference the host and requires spending password when unused', async () => {
    const activeNode: Node = {
      id: 101,
      name: 'relay-1',
      hostId: 1,
      color: '#38bdf8',
      type: 'relay'
    }
    const { store, wrapper } = mountHostsView([pinnedHost, localHostWithSudoPassword], [activeNode])

    // Select host 1 (has activeNode) -> Delete Host is disabled
    await wrapper.find('[data-testid="host-row-1"]').trigger('click')
    const deleteBtnLocked = wrapper.find('[data-testid="delete-host-btn"]')
    expect((deleteBtnLocked.element as HTMLButtonElement).disabled).toBe(true)
    expect(wrapper.find('[data-testid="diagnostics-delete-footer"]').text()).toContain('Deletion locked: 1 node assigned.')

    // Select host 3 (0 nodes) -> Delete Host is enabled and prompts for spending password
    await wrapper.find('[data-testid="host-row-3"]').trigger('click')
    const deleteBtnReady = wrapper.find('[data-testid="delete-host-btn"]')
    expect((deleteBtnReady.element as HTMLButtonElement).disabled).toBe(false)

    const modalStore = useSpendingPasswordModalStore()
    const deleteSpy = vi.spyOn(store, 'deleteHost').mockResolvedValue({
      requestId: '00000000-0000-4000-8000-000000000077',
      hostId: 3,
      message: 'Deleted host localhost.'
    })

    await deleteBtnReady.trigger('click')
    await flushPromises()
    expect(modalStore.isVisible).toBe(true)
    expect(modalStore.action).toBe('hosts-view-delete-host')
    expect(modalStore.actionLabel).toBe('Delete host')
    expect(modalStore.targetLabel).toBe('localhost')

    await expect(modalStore.submitPassword('spending-password-123')).resolves.toBe(true)
    await flushPromises()

    expect(deleteSpy).toHaveBeenCalledWith(expect.any(String), 3, 'spending-password-123')
  })
})

describe('AddEditHostModal.vue host detail, sshUser requirement & ITN JCLI retirement', () => {
  it('shows saved SSH fingerprint in host detail view and supports mismatch warning resolution', async () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = true
    store.hosts = [pinnedHost, mismatchedHost]
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})
    const updateSpy = vi.spyOn(store, 'updateHostFingerprint').mockResolvedValue({
      requestId: '00000000-0000-4000-8000-000000000002',
      hostId: 2,
      action: 'accept',
      sshFingerprint: mismatchedHost.sshMismatchFingerprint!,
      message: 'Updated trusted SSH host key fingerprint'
    })

    const wrapper = mount(AddEditHostModal, {
      global: {
        directives: { 'b-tooltip': {} },
        stubs: {
          'font-awesome-icon': true,
          BModal: {
            props: ['modelValue', 'title'],
            template: '<div v-if="modelValue" data-testid="bmodal-stub"><h5>{{ title }}</h5><slot /></div>'
          }
        }
      }
    })
    wrappers.push(wrapper)

    // Open pinned host details
    emitter.emit('edit-host', pinnedHost)
    await flushPromises()

    expect(wrapper.find('#jcli-input').exists()).toBe(false)
    const fpInput = wrapper.find('[data-testid="saved-ssh-fingerprint-input"]')
    expect(fpInput.exists()).toBe(true)
    expect((fpInput.element as HTMLInputElement).value).toBe(pinnedHost.sshFingerprint)
    expect(wrapper.find('[data-testid="modal-mismatch-warning"]').exists()).toBe(false)

    // Open mismatched host details
    emitter.emit('edit-host', mismatchedHost)
    await flushPromises()

    const modalWarning = wrapper.find('[data-testid="modal-mismatch-warning"]')
    expect(modalWarning.exists()).toBe(true)
    expect(modalWarning.text()).toContain(mismatchedHost.sshFingerprint!)
    expect(modalWarning.text()).toContain(mismatchedHost.sshMismatchFingerprint!)

    await wrapper.find('[data-testid="modal-accept-key-btn"]').trigger('click')
    await flushPromises()
    expect(modalStore.isVisible).toBe(false)
    expect(wrapper.get('[data-testid="spending-password-action"]').text()).toBe('Accept SSH host key')
    expect(wrapper.get('[data-testid="spending-password-target"]').text()).toBe('bp1.stakepool.io:22')
    expect(wrapper.get('[data-testid="spending-password-detail"]').text()).toBe(mismatchedHost.sshMismatchFingerprint)

    await wrapper.get('#spending-password-input').setValue('modal-pass')
    await wrapper.get('#modal-confirm').trigger('click')
    await flushPromises()
    expect(updateSpy).toHaveBeenCalledWith(
      expect.any(String),
      {
        hostId: 2,
        action: 'accept',
        fingerprint: mismatchedHost.sshMismatchFingerprint,
        spendingPassword: 'modal-pass'
      }
    )
  })

  it('pre-fills runtime sshUser from store.localUser on local hosts and requires non-blank sshUser', async () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.connected = true
    store.localUser = 'jormanager-user'
    const addSpy = vi.spyOn(store, 'addHost').mockImplementation(() => {})
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = mount(AddEditHostModal, {
      global: {
        stubs: {
          'font-awesome-icon': true,
          BModal: {
            props: ['modelValue', 'title'],
            template: '<div v-if="modelValue" data-testid="bmodal-stub"><h5>{{ title }}</h5><slot /></div>'
          }
        }
      }
    })
    wrappers.push(wrapper)

    // Edit a local host with blank sshUser -> auto-prefills store.localUser
    emitter.emit('edit-host', {
      id: 9,
      type: 'local',
      hostname: '',
      sshUser: '',
      sshPort: 22,
      sshPemPath: '',
      cardanoCliPath: '/usr/local/bin/cardano-cli',
      cardanoNodePath: '/usr/local/bin/cardano-node',
      nodeHomePath: '/opt/cardano'
    } satisfies Host)
    await flushPromises()

    const userInput = wrapper.find('#ssh-user-input')
    expect(userInput.attributes('required')).toBeDefined()
    expect((userInput.element as HTMLInputElement).value).toBe('jormanager-user')
    expect((wrapper.find('#hostname-input').element as HTMLInputElement).value).toBe('localhost')

    await wrapper.find('form').trigger('submit')
    expect(addSpy).toHaveBeenCalledWith(expect.objectContaining({
      type: 'local',
      hostname: 'localhost',
      sshUser: 'jormanager-user'
    }))
  })

  it('edits the clicked row item rather than raw unsorted index when hosts are sorted', async () => {
    // Store order: zebra (index 0), alpha (index 1). Table sorts ascending by hostname so alpha renders first!
    const zebraHost: Host = { ...pinnedHost, id: 10, hostname: 'zebra.stakepool.io' }
    const alphaHost: Host = { ...pinnedHost, id: 20, hostname: 'alpha.stakepool.io' }
    const { wrapper } = mountHostsView([zebraHost, alphaHost])

    const emitted: Host[] = []
    const onEdit = (h: unknown) => emitted.push(h as Host)
    emitter.on('edit-host', onEdit)
    try {
      const rows = wrapper.findAll('tbody tr')
      const alphaRow = rows.find(r => r.text().includes('alpha.stakepool.io'))
      expect(alphaRow).toBeDefined()
      const alphaButton = alphaRow!.find('button[aria-label="Edit host alpha.stakepool.io"]')
      expect(alphaButton.exists()).toBe(true)
      await alphaButton.trigger('click')
      expect(emitted).toHaveLength(1)
      expect(emitted[0].id).toBe(20)
      expect(emitted[0].hostname).toBe('alpha.stakepool.io')
    } finally {
      emitter.off('edit-host', onEdit)
    }
  })

  it('clones a Vue reactive Host proxy in clickEditHost without throwing DataCloneError or mutating store state', async () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.connected = true
    store.hosts = [{ ...pinnedHost }]
    const addHostSpy = vi.spyOn(store, 'addHost').mockImplementation(() => {})
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const reactiveStoreHost = store.hosts[0]
    expect(isProxy(reactiveStoreHost)).toBe(true)
    expect(() => structuredClone(reactiveStoreHost)).toThrow()

    const wrapper = mount(AddEditHostModal, {
      global: {
        stubs: {
          'font-awesome-icon': true,
          BModal: {
            props: ['modelValue', 'title'],
            template: '<div v-if="modelValue" data-testid="bmodal-stub"><h5>{{ title }}</h5><slot /></div>'
          }
        }
      }
    })
    wrappers.push(wrapper)

    // Emit the reactive Pinia Host proxy (and also verify standalone reactive() proxy)
    expect(() => emitter.emit('edit-host', reactiveStoreHost)).not.toThrow()
    await flushPromises()

    const hostnameInput = wrapper.find('#hostname-input')
    expect((hostnameInput.element as HTMLInputElement).value).toBe('relay1.stakepool.io')
    await hostnameInput.setValue('edited-relay.stakepool.io')
    await flushPromises()

    // Editing modal form must not mutate the reactive Host in store
    expect(store.hosts[0].hostname).toBe('relay1.stakepool.io')

    // Also verify a standalone Vue reactive() Host proxy
    const standaloneProxy = reactive({ ...mismatchedHost })
    expect(isProxy(standaloneProxy)).toBe(true)
    expect(() => emitter.emit('edit-host', standaloneProxy)).not.toThrow()
    await flushPromises()
    expect((wrapper.find('#hostname-input').element as HTMLInputElement).value).toBe('bp1.stakepool.io')
    await wrapper.find('#hostname-input').setValue('mutated-bp.stakepool.io')
    expect(standaloneProxy.hostname).toBe('bp1.stakepool.io')
    expect(addHostSpy).not.toHaveBeenCalled()
  })
})

describe('LeiosKeyPanel.vue sudo readiness badges', () => {
  it('surfaces persisted passwordlessSudo readiness from the node target host', () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.connected = true
    store.hosts = [pinnedHost, localHostWithSudoPassword]
    store.nodes = [
      { id: 11, name: 'core-remote', hostId: 1, color: '#38bdf8', type: 'core', poolId: 'pool1abc' },
      { id: 12, name: 'core-local', hostId: 3, color: '#10b981', type: 'core', poolId: 'pool1def' }
    ]
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    store.leiosStatus = {
      target: { nodeId: 11, hostId: 1, networkKey: 'test' },
      era: 'dijkstra',
      readState: { status: 'complete' },
      keys: []
    }
    const remotePanel = mount(LeiosKeyPanel, {
      props: { nodeId: 11 },
      global: { stubs: { 'font-awesome-icon': true } }
    })
    wrappers.push(remotePanel)
    expect(remotePanel.find('[data-testid="leios-sudo-status-badge"]').text()).toBe('Passwordless sudo')

    store.leiosStatus = {
      target: { nodeId: 12, hostId: 3, networkKey: 'test' },
      era: 'dijkstra',
      readState: { status: 'complete' },
      keys: []
    }
    const localPanel = mount(LeiosKeyPanel, {
      props: { nodeId: 12 },
      global: { stubs: { 'font-awesome-icon': true } }
    })
    wrappers.push(localPanel)
    expect(localPanel.find('[data-testid="leios-sudo-status-badge"]').text()).toBe('Sudo password required')
  })

  it('shows neutral clock capability icons for unprobed upgraded v11.4.0 hosts before first preflight', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    store.hosts = [
      {
        id: 7,
        type: 'remote',
        cardanoCliPath: '/usr/local/bin/cardano-cli',
        cardanoNodePath: '/usr/local/bin/cardano-node',
        hostname: 'legacy-relay.example',
        sshUser: 'cardano',
        sshPort: 22,
        sshPemPath: '/home/user/.ssh/id_ed25519',
        nodeHomePath: '/home/cardano/nodes',
        lastCheckedAt: null,
        osRelease: null,
        cardanoNodeVersion: null,
        cardanoCliVersion: null,
        systemdActive: null,
        passwordlessSudo: null,
        nodeHomeExists: null
      }
    ]
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = mount(Hosts, {
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: {
          'font-awesome-icon': {
            props: ['icon'],
            template: '<i :data-icon="Array.isArray(icon) ? icon.join(\':\') : String(icon)" />'
          },
          AddEditHostModal: true
        }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    const capabilityIcons = wrapper.findAll('.jm-capability-list i')
    expect(capabilityIcons).toHaveLength(6)
    for (const icon of capabilityIcons) {
      expect(icon.attributes('data-icon')).toBe('fas:clock')
      expect(icon.classes()).not.toContain('jm-text-rose')
    }
  })

  it('renders Edit host tooltip text without leaked variant attributes', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    store.hosts = [pinnedHost]
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    const wrapper = mount(Hosts, {
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: {
          'font-awesome-icon': true,
          AddEditHostModal: true
        },
        directives: { 'b-tooltip': vBTooltip }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    wrapper.find('button[aria-label="Edit host relay1.stakepool.io"]').element.dispatchEvent(new Event('pointerenter'))
    await flushPromises()

    const tooltips = Array.from(document.querySelectorAll('[role="tooltip"]'))
    expect(tooltips.some(el => el.textContent?.trim() === 'Edit host')).toBe(true)
    for (const tooltip of tooltips) {
      expect(tooltip.getAttribute('variant')).toBeNull()
    }
  })
})
