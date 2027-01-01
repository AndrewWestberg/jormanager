import { afterEach, describe, expect, it } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createBootstrap } from 'bootstrap-vue-next'
import SchemaSettingsEditor from '@/components/SchemaSettingsEditor.vue'
import { cloneConfigValue } from '@/utils/configSchemaParser'

const wrappers: VueWrapper[] = []

afterEach(() => {
  while (wrappers.length) {
    wrappers.pop()!.unmount()
  }
  document.body.innerHTML = ''
})

const FULL_TEST_SCHEMA = JSON.stringify({
  $id: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
  title: 'Cardano Node Configuration',
  type: 'object',
  properties: {
    Configuration: {
      type: 'object',
      properties: {
        Consensus: {
          type: 'object',
          properties: {
            ConsensusMode: { type: 'string', enum: ['PraosMode', 'GenesisMode'], default: 'PraosMode', description: 'Consensus mode' },
            PreparedForging: { type: 'boolean', default: true, description: 'Prepare forging early' }
          }
        },
        Network: {
          type: 'object',
          properties: {
            PeerSharing: { type: 'boolean', description: 'Share peers' },
            MaxConcurrencyDeadline: { type: 'integer', default: 1, minimum: 0, maximum: 1000 },
            ChainSyncIdleTimeout: { type: 'number', default: 3373, description: 'Idle timeout before disconnect' },
            TxSubmissionLogic: {
              default: 'V1',
              description: 'Inbound tx submission logic',
              anyOf: [
                { type: 'string', const: 'V1' },
                {
                  type: 'object',
                  required: ['V2'],
                  properties: {
                    V2: {
                      type: 'object',
                      properties: {
                        MaxTxIdsToRequest: { type: 'integer', default: 10, minimum: 1, maximum: 65535 },
                        MaxUnacknowledgedTxIds: { type: 'integer', default: 10, minimum: 1, maximum: 65535 }
                      }
                    }
                  }
                }
              ]
            }
          }
        },
        Storage: {
          type: 'object',
          properties: {
            DatabasePath: {
              anyOf: [
                { type: 'string', format: 'path' },
                {
                  type: 'object',
                  required: ['ImmutablePath', 'VolatilePath'],
                  properties: {
                    ImmutablePath: { type: 'string', format: 'path' },
                    VolatilePath: { type: 'string', format: 'path' }
                  }
                }
              ]
            },
            LedgerDB: {
              type: 'object',
              properties: {
                Backend: {
                  default: 'V2InMemory',
                  anyOf: [
                    { type: 'string', const: 'V2InMemory' },
                    {
                      type: 'object',
                      required: ['LSM'],
                      properties: {
                        LSM: {
                          type: 'object',
                          properties: {
                            DatabasePath: { type: 'string', format: 'path' },
                            ExportPath: { type: 'string', format: 'path' }
                          }
                        }
                      }
                    }
                  ]
                },
                Snapshots: {
                  anyOf: [
                    { type: 'string', const: 'Mithril' },
                    {
                      type: 'object',
                      properties: {
                        Interval: { type: 'integer', minimum: 1 },
                        NumOfDiskSnapshots: { type: 'integer', minimum: 0 }
                      }
                    }
                  ]
                }
              }
            }
          }
        },
        Mempool: {
          type: 'object',
          properties: {
            CapacityBytesOverride: { type: 'integer', minimum: 0 },
            MempoolTimeoutSoft: { type: 'number' },
            MempoolTimeoutHard: { type: 'number' },
            MempoolTimeoutCapacity: { type: 'number' }
          }
        },
        LocalConnections: {
          type: 'object',
          properties: {
            SocketPath: { type: 'string', format: 'path' },
            EnableGrpc: { type: 'boolean', default: false },
            GrpcSocketPath: { type: 'string', format: 'path' },
            GrpcListenAddress: { type: 'string', default: '127.0.0.1' },
            GrpcListenPort: { type: 'integer', minimum: 0, maximum: 65535 },
            GrpcTlsCertificateFile: { type: 'string', format: 'path' },
            GrpcTlsPrivateKeyFile: { type: 'string', format: 'path' },
            GrpcTlsChainCertificateFiles: { type: 'array', items: { type: 'string', format: 'path' } }
          }
        },
        Protocol: {
          type: 'object',
          required: ['ByronGenesisFile'],
          properties: {
            ByronGenesisFile: { type: 'string', format: 'path', description: 'Byron genesis file' },
            StartAsNonProducingNode: { type: 'boolean', default: false, description: 'Standby mode' }
          }
        },
        Testing: {
          type: 'object',
          properties: {
            ExperimentalHardForksEnabled: { type: 'boolean', default: false, description: 'Enable experimental hard forks' }
          }
        }
      }
    }
  }
})

function buildBaseDraft(): Record<string, unknown> {
  return {
    $schema: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
    Version: 5,
    Configuration: {
      Consensus: { ConsensusMode: 'PraosMode' },
      Network: { PeerSharing: true },
      Storage: { LedgerDB: { Snapshots: { Interval: 4320, NumOfDiskSnapshots: 2 } } },
      Protocol: { ByronGenesisFile: 'byron-genesis.json' }
    }
  }
}

function mountEditor(initialDraft = buildBaseDraft()) {
  const draftState = cloneConfigValue(initialDraft)
  const original = cloneConfigValue(initialDraft)
  const fieldErrors: Record<string, string | null> = {}

  const wrapper = mount(SchemaSettingsEditor, {
    props: {
      draftObject: draftState,
      originalObject: original,
      schemaJson: FULL_TEST_SCHEMA,
      nodeType: 'relay',
      schemaVersion: 5,
      validationIssues: [],
      fieldErrors,
      onMutate: (mutator: (cfg: Record<string, unknown>) => void) => {
        const next = cloneConfigValue(wrapper.props('draftObject') as Record<string, unknown>)
        mutator(next.Configuration as Record<string, unknown>)
        void wrapper.setProps({ draftObject: next })
      },
      'onUpdate:fieldErrors': (nextErrors: Record<string, string | null>) => {
        void wrapper.setProps({ fieldErrors: nextErrors })
      }
    },
    attachTo: document.body,
    global: {
      plugins: [createBootstrap()],
      stubs: {
        'font-awesome-icon': true,
        Teleport: true
      }
    }
  })
  wrappers.push(wrapper)
  return wrapper
}

describe('SchemaSettingsEditor', () => {
  it('defaults to Common SPO, supports 1-click boolean override + Reset, and switches filters', async () => {
    const wrapper = mountEditor()
    await flushPromises()

    // Defaults to Common SPO: PreparedForging is visible, ChainSyncIdleTimeout is hidden until All/Search
    expect(wrapper.find('[data-testid="field-row-Consensus.PreparedForging"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="field-row-Network.ChainSyncIdleTimeout"]').exists()).toBe(false)

    // Omitted boolean switch PreparedForging toggles directly in 1 click without intermediate Override button
    const switchInput = wrapper.find('[data-testid="editor-prepared-forging"]')
    await switchInput.setValue(false)
    await flushPromises()
    let cfg = (wrapper.props('draftObject') as Record<string, Record<string, Record<string, unknown>>>).Configuration
    expect(cfg.Consensus.PreparedForging).toBe(false)

    // Clicking Reset removes PreparedForging back to omitted
    await wrapper.find('[data-testid="field-reset-btn-Consensus.PreparedForging"]').trigger('click')
    await flushPromises()
    cfg = (wrapper.props('draftObject') as Record<string, Record<string, Record<string, unknown>>>).Configuration
    expect(cfg.Consensus.PreparedForging).toBeUndefined()

    // Switching to All Options exposes ChainSyncIdleTimeout and collapsed Network-Managed accordion
    await wrapper.find('[data-testid="settings-filter-all"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="field-row-Network.ChainSyncIdleTimeout"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="network-managed-section"]').exists()).toBe(true)
  })

  it('opens clickable (i) info popover with plain-English help and closes on Esc without propagating', async () => {
    const wrapper = mountEditor()
    await flushPromises()

    // Search for an omitted field across all sections
    await wrapper.find('[data-testid="settings-search-input"]').setValue('ChainSyncIdleTimeout')
    await flushPromises()

    const infoBtn = wrapper.find('[data-testid="field-info-btn-Network.ChainSyncIdleTimeout"]')
    expect(infoBtn.exists()).toBe(true)
    expect(infoBtn.attributes('aria-expanded')).toBe('false')

    await infoBtn.trigger('click')
    await flushPromises()
    expect(infoBtn.attributes('aria-expanded')).toBe('true')
    expect(wrapper.find('[data-testid="field-info-popover-Network.ChainSyncIdleTimeout"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('3373')

    // Pressing Escape dismisses the popover and stops propagation so outer modal stays open
    let modalSawEscape = false
    const modalListener = (e: KeyboardEvent) => {
      if (e.key === 'Escape') modalSawEscape = true
    }
    document.addEventListener('keydown', modalListener, false)
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))
    await flushPromises()
    document.removeEventListener('keydown', modalListener, false)

    expect(modalSawEscape).toBe(false)
    expect(infoBtn.attributes('aria-expanded')).toBe('false')
  })

  it('handles composite widgets cleanly: TxSubmissionLogic V2, Mempool coupled timeouts, LocalConnections gRPC mutual exclusion', async () => {
    const wrapper = mountEditor()
    await wrapper.find('[data-testid="settings-filter-all"]').trigger('click')
    await flushPromises()

    // TxSubmissionLogic -> V2 sets V2 object with defaults
    const v2Radio = wrapper.find('[data-testid="editor-tx-submission-mode"] input[value="V2"]')
    await v2Radio.setValue(true)
    await flushPromises()
    let cfg = (wrapper.props('draftObject') as Record<string, Record<string, Record<string, unknown>>>).Configuration
    expect(cfg.Network.TxSubmissionLogic).toEqual({
      V2: { MaxTxIdsToRequest: 10, MaxUnacknowledgedTxIds: 10 }
    })

    // Mempool coupled timeouts toggle writes all 3 together and removes all 3 + prunes empty Mempool on off
    const mempoolToggle = wrapper.find('[data-testid="editor-mempool-timeouts-toggle"]')
    await mempoolToggle.setValue(true)
    await flushPromises()
    cfg = (wrapper.props('draftObject') as Record<string, Record<string, Record<string, unknown>>>).Configuration
    expect(cfg.Mempool).toEqual({
      MempoolTimeoutSoft: 1,
      MempoolTimeoutHard: 1.5,
      MempoolTimeoutCapacity: 5
    })
    await mempoolToggle.setValue(false)
    await flushPromises()
    cfg = (wrapper.props('draftObject') as Record<string, Record<string, Record<string, unknown>>>).Configuration
    expect(cfg.Mempool).toBeUndefined()

    // LocalConnections gRPC: Socket -> TCP + TLS swaps mutually exclusive keys cleanly
    const socketRadio = wrapper.find('[data-testid="editor-grpc-mode"] input[value="socket"]')
    await socketRadio.setValue(true)
    await flushPromises()
    cfg = (wrapper.props('draftObject') as Record<string, Record<string, Record<string, unknown>>>).Configuration
    expect(cfg.LocalConnections).toEqual({ EnableGrpc: true, GrpcSocketPath: 'db/rpc.sock' })

    const tlsRadio = wrapper.find('[data-testid="editor-grpc-mode"] input[value="tls"]')
    await tlsRadio.setValue(true)
    await flushPromises()
    cfg = (wrapper.props('draftObject') as Record<string, Record<string, Record<string, unknown>>>).Configuration
    expect(cfg.LocalConnections.GrpcSocketPath).toBeUndefined()
    expect(cfg.LocalConnections.GrpcListenPort).toBe(50051)
    expect(cfg.LocalConnections.GrpcTlsCertificateFile).toBe('/etc/cardano/grpc-cert.pem')
    expect(cfg.LocalConnections.GrpcTlsPrivateKeyFile).toBe('/etc/cardano/grpc-key.pem')
  })

  it('keeps Protocol & Testing locked by default while allowing (i) inspection and explicit unlock', async () => {
    const wrapper = mountEditor()
    await wrapper.find('[data-testid="settings-filter-all"]').trigger('click')
    await flushPromises()

    // Expand Network-Managed accordion
    await wrapper.find('[data-testid="network-managed-toggle"]').trigger('click')
    await flushPromises()

    const byronInput = wrapper.find('[data-testid="field-row-Protocol.ByronGenesisFile"] input')
    expect((byronInput.element as HTMLInputElement).disabled).toBe(true)

    // (i) popover still works while locked
    await wrapper.find('[data-testid="field-info-btn-Protocol.ByronGenesisFile"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-testid="field-info-popover-Protocol.ByronGenesisFile"]').exists()).toBe(true)

    // Unlocking enables editing
    await wrapper.find('[data-testid="network-managed-unlock"]').setValue(true)
    await flushPromises()
    expect((byronInput.element as HTMLInputElement).disabled).toBe(false)
  })
})
