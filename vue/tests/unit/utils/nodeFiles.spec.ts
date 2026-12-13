import { describe, expect, it } from 'vitest'
import { matchingNetworkFiles, type FileChoice } from '@/utils/nodeFiles'

describe('nodeFiles utilities', () => {
  const fullNetworkFiles: FileChoice[] = [
    { value: 10, text: 'mainnet-byron-genesis.json' },
    { value: 11, text: 'mainnet-shelley-genesis.json' },
    { value: 12, text: 'mainnet-alonzo-genesis.json' },
    { value: 13, text: 'mainnet-conway-genesis.json' },
    { value: 14, text: 'mainnet-dijkstra-genesis.json' },
    { value: 15, text: 'mainnet-config.json' },
    { value: 16, text: 'mainnet-topology.json' },
    { value: 17, text: 'mainnet-peer-snapshot.json' },
    { value: 20, text: 'preprod-byron-genesis.json' },
    { value: 21, text: 'preprod-shelley-genesis.json' },
    { value: 25, text: 'preprod-config.json' }
  ]

  it('resolves all companion network files matching the Byron genesis prefix', () => {
    expect(matchingNetworkFiles(10, fullNetworkFiles)).toEqual({
      genesisShelley: 11,
      genesisAlonzo: 12,
      genesisConway: 13,
      genesisDijkstra: 14,
      config: 15,
      topology: 16,
      peerSnapshot: 17
    })
  })

  it('isolates matches by prefix and explicitly nulls unmatched optional or companion slots', () => {
    expect(matchingNetworkFiles(20, fullNetworkFiles)).toEqual({
      genesisShelley: 21,
      genesisAlonzo: null,
      genesisConway: null,
      genesisDijkstra: null,
      config: 25,
      topology: null,
      peerSnapshot: null
    })
  })

  it('supports unprefixed byron-genesis.json without matching prefixed files from other networks', () => {
    const unprefixedFiles: FileChoice[] = [
      { value: 1, text: 'byron-genesis.json' },
      { value: 2, text: 'shelley-genesis.json' },
      { value: 3, text: 'alonzo-genesis.json' },
      { value: 4, text: 'conway-genesis.json' },
      { value: 5, text: 'config.json' },
      { value: 6, text: 'topology.json' },
      { value: 99, text: 'mainnet-peer-snapshot.json' }
    ]

    expect(matchingNetworkFiles(1, unprefixedFiles)).toEqual({
      genesisShelley: 2,
      genesisAlonzo: 3,
      genesisConway: 4,
      genesisDijkstra: null,
      config: 5,
      topology: 6,
      peerSnapshot: null
    })
  })

  it('matches Byron and companion filenames case-insensitively including nested directory prefixes', () => {
    const mixedCaseFiles: FileChoice[] = [
      { value: 101, text: 'Networks/Sancho-BYRON-GENESIS.JSON' },
      { value: 102, text: 'networks/sancho-Shelley-Genesis.json' },
      { value: 103, text: 'NETWORKS/SANCHO-ALONZO-GENESIS.JSON' },
      { value: 104, text: 'Networks/Sancho-Conway-Genesis.JSON' },
      { value: 105, text: 'networks/sancho-dijkstra-genesis.json' },
      { value: 106, text: 'Networks/Sancho-Config.json' },
      { value: 107, text: 'networks/sancho-TOPOLOGY.json' },
      { value: 108, text: 'Networks/Sancho-Peer-Snapshot.JSON' }
    ]

    expect(matchingNetworkFiles(101, mixedCaseFiles)).toEqual({
      genesisShelley: 102,
      genesisAlonzo: 103,
      genesisConway: 104,
      genesisDijkstra: 105,
      config: 106,
      topology: 107,
      peerSnapshot: 108
    })
  })

  it('returns the first matching FileChoice when duplicate companion filenames exist', () => {
    const duplicateFiles: FileChoice[] = [
      { value: 1, text: 'preview-byron-genesis.json' },
      { value: 2, text: 'preview-config.json' },
      { value: 3, text: 'PREVIEW-CONFIG.JSON' }
    ]

    expect(matchingNetworkFiles(1, duplicateFiles)).toEqual({
      genesisShelley: null,
      genesisAlonzo: null,
      genesisConway: null,
      genesisDijkstra: null,
      config: 2,
      topology: null,
      peerSnapshot: null
    })
  })

  it('returns null for null, unknown, empty, or non-Byron file selections', () => {
    const miscFiles: FileChoice[] = [
      { value: 1, text: 'mainnet-shelley-genesis.json' },
      { value: 2, text: 'mainnet-byron-genesis.json.bak' },
      { value: 3, text: '' }
    ]

    expect(matchingNetworkFiles(null, fullNetworkFiles)).toBeNull()
    expect(matchingNetworkFiles(999, fullNetworkFiles)).toBeNull()
    expect(matchingNetworkFiles(10, [])).toBeNull()
    expect(matchingNetworkFiles(1, miscFiles)).toBeNull()
    expect(matchingNetworkFiles(2, miscFiles)).toBeNull()
    expect(matchingNetworkFiles(3, miscFiles)).toBeNull()
  })
})
