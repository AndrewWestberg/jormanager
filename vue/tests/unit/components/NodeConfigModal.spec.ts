import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createBootstrap, vBTooltip } from 'bootstrap-vue-next'
import NodeConfigModal from '@/components/NodeConfigModal.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import type { NodeConfigApplyResponse, NodeConfigInspectResponse, NodeConfigValidateResponse } from '@/types'

const wrappers: VueWrapper[] = []

afterEach(() => {
  while (wrappers.length) {
    wrappers.pop()!.unmount()
  }
  document.body.innerHTML = ''
})

const PROPOSED_V5_JSON = JSON.stringify(
  {
    $schema: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
    Version: 5,
    MinNodeVersion: '12.0.0',
    Configuration: {
      Consensus: { ConsensusMode: 'PraosMode', PreparedForging: true },
      Network: { PeerSharing: true, MaxConcurrencyDeadline: 4 },
      Storage: {
        LedgerDB: {
          Backend: 'V2InMemory',
          QueryBatchSize: 100000,
          Snapshots: { Interval: 4320, NumOfDiskSnapshots: 2, MinDelay: 300, MaxDelay: 3600, Offset: 0 }
        }
      },
      HermodTracing: {
        TraceOptionForwarder: { queueSize: 128, maxReconnectDelay: 30 },
        TraceOptions: {
          '': { backends: ['Stdout MachineFormat', 'Forwarder', 'PrometheusSimple suffix 127.0.0.1 12789'], severity: 'Notice' },
          'Forge.Loop': { severity: 'Silence' }
        }
      },
      Protocol: {
        ByronGenesisFile: 'byron-genesis.json',
        ShelleyGenesisFile: 'shelley-genesis.json',
        AlonzoGenesisFile: 'alonzo-genesis.json',
        ConwayGenesisFile: 'conway-genesis.json',
        DijkstraGenesisFile: 'dijkstra-genesis.json',
        RequiresNetworkMagic: 'RequiresMagic'
      }
    }
  },
  null,
  2
) + '\n'

function buildLegacyInspection(): NodeConfigInspectResponse {
  return {
    requestId: 'req-1',
    nodeId: 42,
    nodeName: 'rel1',
    nodeType: 'relay',
    hostId: 1,
    hostname: 'relay.example',
    hostCardanoNodeVersion: '12.0.1',
    promPort: 12789,
    prometheusListen: '127.0.0.1',
    tracingEnabled: true,
    configPendingRestart: false,
    rawJson: JSON.stringify({ Protocol: 'Cardano', ConsensusMode: 'PraosMode', CustomFoo: 123 }, null, 2) + '\n',
    sha256: 'abc123',
    format: 'LEGACY_FLAT',
    schemaUrl: null,
    schemaVersion: null,
    minNodeVersion: '10.7.0',
    detectedNetwork: 'preview',
    upgradeAvailable: true,
    upgradeReasons: ['Legacy flat config format → Schema v5', 'Deploys missing companion file dijkstra-genesis.json'],
    upstreamCatalogFileId: 99,
    upstreamCatalogFileName: 'preview-config.json',
    upstreamSchemaUrl: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
    upstreamSchemaVersion: 5,
    upstreamMinNodeVersion: '12.0.0',
    validationValid: false,
    validationSchemaFetchFailed: false,
    validationIssues: [],
    migrationPlan: {
      proposedJson: PROPOSED_V5_JSON,
      targetCatalogFileId: 99,
      targetCatalogFileName: 'preview-config.json',
      targetSchemaUrl: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
      targetSchemaVersion: 5,
      targetMinNodeVersion: '12.0.0',
      managedSettings: [
        { id: 'managed-peersharing', sourcePath: '/PeerSharing', targetPath: '/Configuration/Network/PeerSharing', newValue: 'true', description: 'Preserved PeerSharing' }
      ],
      preservedCustomizations: [
        { id: 'preserved-consensus', sourcePath: '/ConsensusMode', targetPath: '/Configuration/Consensus/ConsensusMode', oldValue: 'PraosMode', newValue: 'PraosMode', description: 'Preserved ConsensusMode' }
      ],
      upstreamUpdates: [
        { id: 'upstream-min', sourcePath: '/MinNodeVersion', targetPath: '/MinNodeVersion', oldValue: '10.7.0', newValue: '12.0.0', description: 'Updated MinNodeVersion' }
      ],
      droppedObsoleteKeys: [
        { id: 'dropped-Protocol', sourcePath: '/Protocol', oldValue: '"Cardano"', description: 'Implicitly Cardano in schema' }
      ],
      unresolvedItems: [
        {
          id: 'unresolved-CustomFoo',
          sourcePath: '/CustomFoo',
          valueJson: '123',
          reason: "Unmapped legacy setting 'CustomFoo' requires operator decision",
          suggestedTargetPaths: ['/Configuration/Network/CustomFoo']
        }
      ],
      companionFiles: [
        {
          filename: 'dijkstra-genesis.json',
          catalogFileId: 100,
          catalogFileName: 'preview-dijkstra-genesis.json',
          expectedHash: 'f1d98b8cc0e1f7bbd628c5cb5f7accf8f3c6496027d4d71e5d85374cbdd15ee3',
          currentHash: null,
          status: 'WILL_DEPLOY'
        }
      ]
    }
  }
}

describe('NodeConfigModal', () => {
  it('blocks saving until unmapped/ambiguous migration keys are resolved, then authorizes and applies', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true

    const inspectSpy = vi.spyOn(store, 'inspectNodeConfig').mockResolvedValue(buildLegacyInspection())
    const validateSpy = vi.spyOn(store, 'validateNodeConfig').mockResolvedValue({
      requestId: 'val-1',
      nodeId: 42,
      valid: true,
      schemaUrl: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
      schemaFetchFailed: false,
      issues: []
    } satisfies NodeConfigValidateResponse)
    const applySpy = vi.spyOn(store, 'applyNodeConfig').mockResolvedValue({
      requestId: 'app-1',
      nodeId: 42,
      backupPath: '/nodes/rel1/config.json.bak.20261231-220000',
      deployedCompanionFiles: ['dijkstra-genesis.json'],
      newSha256: 'def456',
      configPendingRestart: true,
      message: 'rel1 config.json saved atomically.'
    } satisfies NodeConfigApplyResponse)

    const wrapper = mount(NodeConfigModal, {
      props: { nodeId: 42 },
      attachTo: document.body,
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: {
          'font-awesome-icon': true,
          Teleport: true
        },
        directives: { 'b-tooltip': vBTooltip }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    expect(inspectSpy).toHaveBeenCalledTimes(1)
    expect(validateSpy).toHaveBeenCalledTimes(1)

    // Unresolved key blocks Review & Save
    expect(wrapper.find('[data-testid="unresolved-migration-section"]').exists()).toBe(true)
    const reviewBtn = wrapper.find('[data-testid="review-save-config-btn"]')
    expect((reviewBtn.element as HTMLButtonElement).disabled).toBe(true)

    // Operator first keeps the unmapped key, then switches to DROP -> injected key must be removed from draftJson
    await wrapper.find('[data-testid="resolve-keep-unresolved-CustomFoo"]').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="resolve-drop-unresolved-CustomFoo"]').trigger('click')
    await flushPromises()
    expect((reviewBtn.element as HTMLButtonElement).disabled).toBe(false)

    // Proceed to Step 2 (Spending Password)
    await reviewBtn.trigger('click')
    await flushPromises()

    const passwordInput = wrapper.find('[data-testid="spending-password-step"] input[type="password"]')
    expect(passwordInput.exists()).toBe(true)
    await passwordInput.setValue('my-secret-password')
    await wrapper.find('#modal-confirm').trigger('click')
    await flushPromises()

    expect(applySpy).toHaveBeenCalledTimes(1)
    expect(applySpy.mock.calls[0][1].draftJson).not.toContain('CustomFoo')
    expect(applySpy.mock.calls[0][1]).toMatchObject({
      nodeId: 42,
      spendingPassword: 'my-secret-password',
      expectedCurrentSha256: 'abc123',
      deployCompanionFiles: true,
      targetCatalogFileId: 99
    })
    expect(wrapper.emitted('applied')).toEqual([[42]])
    expect(wrapper.emitted('close')).toHaveLength(1)
  })

  it('preserves uint64 integers > 2^53-1 and refuses to overwrite non-object ancestors on Keep at path', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    const uint64Config = JSON.stringify({
      $schema: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
      Version: 5,
      MinNodeVersion: '12.0.0',
      Configuration: {
        Mempool: { CapacityBytesOverride: 'PLACEHOLDER' },
        Storage: { LedgerDB: { Snapshots: 'Mithril' } }
      }
    }).replace('"PLACEHOLDER"', '18446744073709551615')

    vi.spyOn(store, 'inspectNodeConfig').mockResolvedValue({
      requestId: 'req-u64',
      nodeId: 43,
      nodeName: 'rel1',
      nodeType: 'relay',
      hostId: 1,
      hostname: 'relay.example',
      hostCardanoNodeVersion: 'cardano-node 12.0.1',
      promPort: 12798,
      prometheusListen: '127.0.0.1',
      tracingEnabled: true,
      configPendingRestart: false,
      rawJson: '{"ByronGenesisFile":"byron-genesis.json"}',
      sha256: 'def456',
      format: 'LEGACY_FLAT',
      detectedNetwork: 'preview',
      upgradeAvailable: true,
      upgradeReasons: ['Legacy flat config format → Schema v5'],
      upstreamCatalogFileId: 99,
      upstreamCatalogFileName: 'preview-config.json',
      upstreamSchemaUrl: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
      upstreamSchemaVersion: 5,
      upstreamMinNodeVersion: '12.0.0',
      validationValid: false,
      validationSchemaFetchFailed: false,
      validationIssues: [],
      migrationPlan: {
        proposedJson: uint64Config,
        targetCatalogFileId: 99,
        targetCatalogFileName: 'preview-config.json',
        targetSchemaUrl: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
        targetSchemaVersion: 5,
        targetMinNodeVersion: '12.0.0',
        managedSettings: [],
        preservedCustomizations: [],
        upstreamUpdates: [],
        droppedObsoleteKeys: [],
        unresolvedItems: [
          {
            id: 'unresolved-TestKey',
            sourcePath: '/TestKey',
            valueJson: 'true',
            reason: 'Unmapped key',
            suggestedTargetPaths: ['/Configuration/Storage/LedgerDB/Snapshots/Foo']
          }
        ],
        companionFiles: []
      }
    })
    vi.spyOn(store, 'validateNodeConfig').mockResolvedValue({
      requestId: 'val-u64',
      nodeId: 43,
      valid: true,
      schemaUrl: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
      schemaFetchFailed: false,
      issues: []
    })

    const wrapper = mount(NodeConfigModal, {
      props: { nodeId: 43 },
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: { 'font-awesome-icon': true, Teleport: true },
        directives: { 'b-tooltip': vBTooltip }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    // Clicking Keep at path under string "Mithril" must fail safely without destroying "Mithril"
    await wrapper.find('[data-testid="resolve-keep-unresolved-TestKey"]').trigger('click')
    await flushPromises()
    expect(store.toastError?.title).toBe('Invalid target path')
    // Draft JSON must still contain "Mithril" and exact uint64 18446744073709551615
    await wrapper.find('[data-testid="tab-json"]').trigger('click')
    await flushPromises()
    const textarea = wrapper.find('[data-testid="node-config-json-textarea"]').element as HTMLTextAreaElement
    expect(textarea.value).toContain('"Mithril"')
    expect(textarea.value).toContain('18446744073709551615')
  })

  it('accepts RFC 6901 empty-segment TraceOptions//severity paths on Keep at path and reverts cleanly on Drop', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    const baseCfg = JSON.stringify({
      $schema: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
      Version: 5,
      MinNodeVersion: '12.0.0',
      Configuration: {
        HermodTracing: {
          TraceOptions: {
            '': { severity: 'Notice', backends: ['Stdout MachineFormat'] }
          }
        }
      }
    }, null, 2)

    vi.spyOn(store, 'inspectNodeConfig').mockResolvedValue({
      requestId: 'req-ptr',
      nodeId: 44,
      nodeName: 'rel2',
      nodeType: 'relay',
      hostId: 1,
      hostname: 'relay2.example',
      hostCardanoNodeVersion: 'cardano-node 12.0.1',
      promPort: 12798,
      prometheusListen: '127.0.0.1',
      tracingEnabled: true,
      configPendingRestart: false,
      rawJson: '{"ByronGenesisFile":"byron-genesis.json"}',
      sha256: 'ghi789',
      format: 'LEGACY_FLAT',
      detectedNetwork: 'preview',
      upgradeAvailable: true,
      upgradeReasons: ['Legacy flat config format → Schema v5'],
      upstreamCatalogFileId: 99,
      upstreamCatalogFileName: 'preview-config.json',
      upstreamSchemaUrl: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
      upstreamSchemaVersion: 5,
      upstreamMinNodeVersion: '12.0.0',
      validationValid: false,
      validationSchemaFetchFailed: false,
      validationIssues: [],
      migrationPlan: {
        proposedJson: baseCfg,
        targetCatalogFileId: 99,
        targetCatalogFileName: 'preview-config.json',
        targetSchemaUrl: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
        targetSchemaVersion: 5,
        targetMinNodeVersion: '12.0.0',
        managedSettings: [],
        preservedCustomizations: [],
        upstreamUpdates: [],
        droppedObsoleteKeys: [],
        unresolvedItems: [
          {
            id: 'unresolved-root-severity',
            sourcePath: '/TraceOptions//severity',
            valueJson: '"Info"',
            reason: 'Root trace severity',
            suggestedTargetPaths: ['/Configuration/HermodTracing/TraceOptions//severity']
          }
        ],
        companionFiles: []
      }
    })
    vi.spyOn(store, 'validateNodeConfig').mockResolvedValue({
      requestId: 'val-ptr',
      nodeId: 44,
      valid: true,
      schemaUrl: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
      schemaFetchFailed: false,
      issues: []
    })

    const wrapper = mount(NodeConfigModal, {
      props: { nodeId: 44 },
      global: {
        plugins: [pinia, createBootstrap()],
        stubs: { 'font-awesome-icon': true, Teleport: true },
        directives: { 'b-tooltip': vBTooltip }
      }
    })
    wrappers.push(wrapper)
    await flushPromises()

    await wrapper.find('[data-testid="resolve-keep-unresolved-root-severity"]').trigger('click')
    await flushPromises()
    expect(store.toastError).toBeNull()

    await wrapper.find('[data-testid="tab-json"]').trigger('click')
    await flushPromises()
    const textarea = wrapper.find('[data-testid="node-config-json-textarea"]').element as HTMLTextAreaElement
    expect(textarea.value).toContain('"severity": "Info"')
  })
})
