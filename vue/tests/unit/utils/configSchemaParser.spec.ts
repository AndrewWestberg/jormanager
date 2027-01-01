import { describe, expect, it } from 'vitest'
import {
  UINT64_MAX,
  deleteAtPathAndPrune,
  getAtPath,
  isModifiedFromOriginal,
  parseConfigJson,
  parseConfigSchema,
  setAtPath,
  stringifyConfigJson,
  validatePrimitiveValue
} from '@/utils/configSchemaParser'
import { cleanSchemaDescription, resolveFieldHelp } from '@/utils/configFieldDocs'

const SAMPLE_V5_SCHEMA = JSON.stringify({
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
            ConsensusMode: {
              type: 'string',
              enum: ['PraosMode', 'GenesisMode'],
              default: 'PraosMode',
              description: 'Consensus mode'
            },
            PreparedForging: {
              type: 'boolean',
              default: true,
              description: 'Prepare forging one slot ahead'
            }
          }
        },
        Network: {
          type: 'object',
          properties: {
            PeerSharing: { type: 'boolean', description: 'Enable P2P peer sharing' },
            MaxConcurrencyDeadline: {
              type: 'integer',
              default: 1,
              minimum: 0,
              maximum: 'UINT64_PLACEHOLDER'
            },
            ChainSyncIdleTimeout: {
              type: 'number',
              default: 3373,
              description: 'Seconds before idle ChainSync peer is dropped'
            },
            TxSubmissionLogic: {
              default: 'V1',
              description: 'Which tx-submission inbound logic to run',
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
            },
            FutureFlag: {
              type: 'boolean',
              default: false,
              description: 'A future v6 flag for testing automatic fallback docs\nFutureFlagType'
            }
          }
        },
        Storage: {
          type: 'object',
          properties: {
            LedgerDB: {
              type: 'object',
              properties: {
                Snapshots: {
                  anyOf: [
                    { type: 'string', const: 'Mithril' },
                    {
                      type: 'object',
                      properties: {
                        Interval: { type: 'integer', minimum: 1, maximum: 'UINT64_PLACEHOLDER' },
                        NumOfDiskSnapshots: { type: 'integer', minimum: 0, maximum: 'UINT64_PLACEHOLDER' }
                      }
                    }
                  ]
                }
              }
            }
          }
        },
        Protocol: {
          type: 'object',
          required: ['ByronGenesisFile'],
          properties: {
            ByronGenesisFile: { type: 'string', format: 'path' },
            StartAsNonProducingNode: { type: 'boolean', default: false }
          }
        }
      }
    }
  }
}).replace(/"UINT64_PLACEHOLDER"/g, '1.8446744073709551615E+19')

describe('configSchemaParser & configFieldDocs', () => {
  it('parses v5 schema sections, exact uint64 bounds, composite children, and required flags', () => {
    const parsed = parseConfigSchema(SAMPLE_V5_SCHEMA)
    expect(parsed.fromLiveSchema).toBe(true)
    expect(parsed.sections.map(s => s.key)).toEqual(['Consensus', 'Network', 'Storage', 'Protocol'])

    const maxConc = parsed.fieldsByDotPath['Network.MaxConcurrencyDeadline']
    expect(maxConc).toBeDefined()
    expect(maxConc.kind).toBe('integer')
    expect(maxConc.minimum).toBe(0n)
    expect(maxConc.maximum).toBe(UINT64_MAX)

    // Exact uint64 max passes; 2^64 fails
    const okMax = validatePrimitiveValue(maxConc, '18446744073709551615')
    expect(okMax.valid).toBe(true)
    expect(okMax.parsed).toBe(18446744073709551615n)

    const overflow = validatePrimitiveValue(maxConc, '18446744073709551616')
    expect(overflow.valid).toBe(false)

    // Composite children extracted for TxSubmissionLogic.V2
    const txLogic = parsed.fieldsByDotPath['Network.TxSubmissionLogic']
    expect(txLogic.compositeWidget).toBe('tx-submission-logic')
    expect(parsed.fieldsByDotPath['Network.TxSubmissionLogic.V2.MaxTxIdsToRequest']?.maximum).toBe(65535n)

    // Required flag on Protocol.ByronGenesisFile
    expect(parsed.fieldsByDotPath['Protocol.ByronGenesisFile']?.required).toBe(true)
    expect(parsed.sections.find(s => s.key === 'Protocol')?.networkManaged).toBe(true)
  })

  it('persists exact BigInt values and prunes empty parent objects on delete without touching siblings', () => {
    const cfg: Record<string, unknown> = {
      Network: { PeerSharing: true }
    }
    setAtPath(cfg, ['Storage', 'LedgerDB', 'Snapshots', 'Interval'], 18446744073709551615n)
    const serialized = stringifyConfigJson(cfg)
    expect(serialized).toContain('18446744073709551615')

    const reparsed = parseConfigJson(serialized) as Record<string, unknown>
    expect(getAtPath(reparsed, ['Storage', 'LedgerDB', 'Snapshots', 'Interval'])).toEqual({
      present: true,
      value: 18446744073709551615n
    })

    // Deleting leaf prunes Snapshots, LedgerDB, and Storage while keeping Network intact
    expect(deleteAtPathAndPrune(reparsed, ['Storage', 'LedgerDB', 'Snapshots', 'Interval'], 0)).toBe(true)
    expect(reparsed.Storage).toBeUndefined()
    expect(reparsed.Network).toEqual({ PeerSharing: true })
  })

  it('compares modified values accurately including BigInt equality and rejects prototype pollution paths', () => {
    const orig = { Mempool: { CapacityBytesOverride: 18446744073709551615n } }
    const same = { Mempool: { CapacityBytesOverride: 18446744073709551615n } }
    const changed = { Mempool: { CapacityBytesOverride: 1000 } }

    expect(isModifiedFromOriginal(same, orig, ['Mempool', 'CapacityBytesOverride'])).toBe(false)
    expect(isModifiedFromOriginal(changed, orig, ['Mempool', 'CapacityBytesOverride'])).toBe(true)

    const target: Record<string, unknown> = {}
    expect(setAtPath(target, ['__proto__', 'polluted'], true)).toBe(false)
    expect(({} as Record<string, unknown>).polluted).toBeUndefined()
  })

  it('resolves curated SPO docs and cleans Haskell type suffixes on live-schema fallback fields', () => {
    const parsed = parseConfigSchema(SAMPLE_V5_SCHEMA)

    const curatedHelp = resolveFieldHelp('Consensus.PreparedForging', parsed.fieldsByDotPath['Consensus.PreparedForging'])
    expect(curatedHelp.sourceLabel).toBe('Curated + $schema')
    expect(curatedHelp.spoAdvice).toContain('discard')
    expect(curatedHelp.defaultLabel).toBe('true')

    const futureHelp = resolveFieldHelp('Network.FutureFlag', parsed.fieldsByDotPath['Network.FutureFlag'])
    expect(futureHelp.sourceLabel).toBe('Live $schema')
    expect(futureHelp.summary).toBe('A future v6 flag for testing automatic fallback docs')
    expect(futureHelp.summary).not.toContain('FutureFlagType')
    expect(cleanSchemaDescription('Line one\nLine two\nGenesisConfigFlags')).toBe('Line one Line two')
  })

  it('handles $ref cycle guards safely without infinite recursion', () => {
    const cyclicSchema = JSON.stringify({
      $defs: {
        LoopA: { $ref: '#/$defs/LoopB' },
        LoopB: { $ref: '#/$defs/LoopA', type: 'string', description: 'Safe cycle' }
      },
      properties: {
        Configuration: {
          type: 'object',
          properties: {
            Network: {
              type: 'object',
              properties: {
                CyclicProp: { $ref: '#/$defs/LoopA' }
              }
            }
          }
        }
      }
    })
    const parsed = parseConfigSchema(cyclicSchema)
    expect(parsed.fieldsByDotPath['Network.CyclicProp']).toBeDefined()
  })
})
