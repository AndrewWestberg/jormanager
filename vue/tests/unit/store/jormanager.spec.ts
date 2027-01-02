import { afterEach, describe, it, expect, beforeEach, vi } from 'vitest'
import { setActivePinia, createPinia } from 'pinia'
import SockJS from 'sockjs-client'
import Stomp from 'webstomp-client'
import { computeReconnectDelayMs, useJorManagerStore } from '@/stores/jormanager'
import type { Block, Host, Node } from '@/types'

vi.mock('sockjs-client', () => ({ default: vi.fn() }))

function makeHost(overrides: Partial<Host> & Pick<Host, 'hostname'>): Host {
  return {
    type: 'local',
    sshUser: 'cardano',
    sshPort: 22,
    sshPemPath: '',
    cardanoCliPath: '/usr/local/bin/cardano-cli',
    cardanoNodePath: '/usr/local/bin/cardano-node',
    nodeHomePath: '/opt/cardano',
    ...overrides
  }
}

describe('store/jormanager - getters', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  describe('hex2ascii', () => {
    it('converts valid hex to ASCII string', () => {
      const store = useJorManagerStore()
      expect(store.hex2ascii('48656c6c6f')).toBe('Hello')
    })

    it('converts lowercase hex correctly', () => {
      const store = useJorManagerStore()
      expect(store.hex2ascii('776f726c64')).toBe('world')
    })

    it('returns original hex for non-printable characters (< 32)', () => {
      const store = useJorManagerStore()
      expect(store.hex2ascii('001f1e')).toBe('001f1e')
    })

    it('returns original hex for characters > 126', () => {
      const store = useJorManagerStore()
      expect(store.hex2ascii('ff80')).toBe('ff80')
    })

    it('handles empty string', () => {
      const store = useJorManagerStore()
      expect(store.hex2ascii('')).toBe('')
    })

    it('converts numeric string in hex', () => {
      const store = useJorManagerStore()
      expect(store.hex2ascii('313233')).toBe('123')
    })
  })

  describe('blocksCount', () => {
    it('returns the count of blocks', () => {
      const store = useJorManagerStore()
      const blocks: Block[] = [{ slot: 1, epoch: 1 }, { slot: 2, epoch: 1 }, { slot: 3, epoch: 1 }]
      store.blocks = blocks
      expect(store.blocksCount).toBe(3)
    })

    it('returns 0 for empty blocks array', () => {
      const store = useJorManagerStore()
      store.blocks = []
      expect(store.blocksCount).toBe(0)
    })
  })

  describe('hostsCount', () => {
    it('returns the count of hosts', () => {
      const store = useJorManagerStore()
      store.hosts = [makeHost({ id: 1, hostname: 'a' }), makeHost({ id: 2, hostname: 'b' })]
      expect(store.hostsCount).toBe(2)
    })

    it('returns 0 for empty hosts array', () => {
      const store = useJorManagerStore()
      store.hosts = []
      expect(store.hostsCount).toBe(0)
    })
  })

  describe('hostSelectOptions', () => {
    it('maps hosts to select options format', () => {
      const store = useJorManagerStore()
      store.hosts = [
        makeHost({ id: 1, hostname: 'host-a' }),
        makeHost({ id: 2, hostname: 'host-b' })
      ]
      const result = store.hostSelectOptions
      expect(result).toEqual([
        { value: 1, text: 'host-a' },
        { value: 2, text: 'host-b' }
      ])
    })

    it('sorts hosts alphabetically by hostname', () => {
      const store = useJorManagerStore()
      store.hosts = [
        makeHost({ id: 2, hostname: 'zebra' }),
        makeHost({ id: 1, hostname: 'alpha' }),
        makeHost({ id: 3, hostname: 'beta' })
      ]
      const result = store.hostSelectOptions
      expect(result.map(h => h.text)).toEqual(['alpha', 'beta', 'zebra'])
    })

    it('returns empty array when no hosts', () => {
      const store = useJorManagerStore()
      store.hosts = []
      expect(store.hostSelectOptions).toEqual([])
    })
  })

  describe('epochSelectOptions', () => {
    it('maps unique epochs from blocks to options', () => {
      const store = useJorManagerStore()
      const blocks: Block[] = [
        { epoch: 500, slot: 1 },
        { epoch: 500, slot: 2 },
        { epoch: 499, slot: 3 }
      ]
      store.blocks = blocks
      const result = store.epochSelectOptions
      expect(result.map(e => e.value)).toEqual([500, 499])
    })

    it('orders epochs numerically in descending order across multi-digit values', () => {
      const store = useJorManagerStore()
      const blocks: Block[] = [
        { epoch: 9, slot: 1 },
        { epoch: 100, slot: 2 },
        { epoch: 300, slot: 3 },
        { epoch: 20, slot: 4 },
        { epoch: 100, slot: 5 }
      ]
      store.blocks = blocks
      const result = store.epochSelectOptions
      expect(result).toEqual([
        { value: 300, text: '300' },
        { value: 100, text: '100' },
        { value: 20, text: '20' },
        { value: 9, text: '9' }
      ])
    })
  })

  describe('setBlocks and addBlock', () => {
    it('setBlocks sorts blocks by slot descending without mutating the input array', () => {
      const store = useJorManagerStore()
      const input: Block[] = [
        { epoch: 500, slot: 100, status: 'completed' },
        { epoch: 500, slot: 300, status: 'pending' },
        { epoch: 500, slot: 200, status: 'forged' }
      ]
      const snapshot = [...input]
      store.setBlocks(input)

      expect(input).toEqual(snapshot)
      expect(store.blocks).not.toBe(input)
      expect(store.blocks.map(b => b.slot)).toEqual([300, 200, 100])
    })

    it('addBlock replaces an existing block with the same slot and maintains descending slot order without mutating prior state', () => {
      const store = useJorManagerStore()
      store.setBlocks([
        { epoch: 500, slot: 100, status: 'completed', hash: 'hash-100' },
        { epoch: 500, slot: 200, status: 'pending', hash: '' },
        { epoch: 500, slot: 300, status: 'pending', hash: '' }
      ])
      const previousBlocks = store.blocks
      const previousOrder = previousBlocks.map(b => ({ slot: b.slot, status: b.status }))

      // Replace slot 200 (pending -> forged) and insert a new slot 250
      store.addBlock({ epoch: 500, slot: 200, status: 'forged', hash: 'hash-200' })
      expect(previousBlocks.map(b => ({ slot: b.slot, status: b.status }))).toEqual(previousOrder)
      expect(store.blocks.map(b => ({ slot: b.slot, status: b.status, hash: b.hash }))).toEqual([
        { slot: 300, status: 'pending', hash: '' },
        { slot: 200, status: 'forged', hash: 'hash-200' },
        { slot: 100, status: 'completed', hash: 'hash-100' }
      ])

      store.addBlock({ epoch: 500, slot: 250, status: 'pending', hash: '' })
      expect(store.blocks.map(b => b.slot)).toEqual([300, 250, 200, 100])
    })
  })

  describe('non-mutating sortByKey behavior across store getters and actions', () => {
    it('returns sorted copies without mutating reactive store arrays in place and preserves ASCII < / > order', () => {
      const store = useJorManagerStore()
      store.files = [
        { value: 1, text: 'z.staking.skey' },
        { value: 2, text: 'B.staking.skey' },
        { value: 3, text: 'a.staking.skey' },
        { value: 4, text: 'shelley-genesis.json' },
        { value: 5, text: 'alonzo-genesis.json' }
      ]
      const originalFileOrder = store.files.map(f => f.text)

      // ASCII code-point order: 'B' (66) < 'a' (97) < 'z' (122), unlike localeCompare
      expect(store.stakingSKeys.map(f => f.text)).toEqual([
        'B.staking.skey',
        'a.staking.skey',
        'z.staking.skey'
      ])
      expect(store.genesisFiles.map(f => f.text)).toEqual([
        'alonzo-genesis.json',
        'shelley-genesis.json'
      ])
      expect(store.files.map(f => f.text)).toEqual(originalFileOrder)
    })

    it('orders null and undefined keys after defined values in ascending sorts while preserving stability', () => {
      const store = useJorManagerStore()
      store.hosts = [
        makeHost({ id: 1, hostname: undefined as unknown as string }),
        makeHost({ id: 2, hostname: null as unknown as string }),
        makeHost({ id: 3, hostname: 'relay-b' }),
        makeHost({ id: 4, hostname: 'relay-a' }),
        makeHost({ id: 5, hostname: null as unknown as string }),
        makeHost({ id: 6, hostname: undefined as unknown as string })
      ]
      expect(store.hostSelectOptions.map(opt => opt.value)).toEqual([4, 3, 2, 5, 1, 6])
      expect(store.hosts.map(h => h.id)).toEqual([1, 2, 3, 4, 5, 6])
    })

    it('sorts epochSelectOptions numerically descending across 3-digit and 4-digit epochs and tracks liveEpoch', () => {
      const store = useJorManagerStore()
      expect(store.liveEpoch).toBeNull()

      store.setBlocks([
        { epoch: 999, slot: 100, status: 'completed', hash: 'h1' },
        { epoch: 1450, slot: 300, status: 'completed', hash: 'h3' },
        { epoch: 1000, slot: 200, status: 'completed', hash: 'h2' },
        { epoch: 512, slot: 50, status: 'completed', hash: 'h0' }
      ])
      expect(store.epochSelectOptions.map(opt => opt.value)).toEqual([1450, 1000, 999, 512])

      // Genuine epoch 0 reported by NodeMonitor sets epochNodeName and makes liveEpoch === 0
      store.saveNodeStats([
        {
          nodeName: 'MUSASHI_RELAY',
          timestamp: 1000,
          blockHeight: 10,
          peers: 2,
          incomingPeers: 1,
          remainingKESPeriods: null,
          epoch: 0,
          slotInEpoch: 42,
          epochLength: 86400,
          txsProcessed: 0,
          color: '#fff',
          isDefault: true
        }
      ])
      expect(store.liveEpoch).toBe(0)
    })
  })

  describe('coreNodeSelectOptions', () => {
    it('filters out relay nodes', () => {
      const store = useJorManagerStore()
      const nodes: Node[] = [
        { id: 1, name: 'core1', type: 'block-producer', color: '#000' },
        { id: 2, name: 'relay1', type: 'relay', color: '#000' },
        { id: 3, name: 'core2', type: 'bp', color: '#000' }
      ]
      store.nodes = nodes
      const result = store.coreNodeSelectOptions
      expect(result.map(n => n.value)).toEqual(['core1', 'core2'])
    })

    it('sorts nodes alphabetically by name', () => {
      const store = useJorManagerStore()
      const nodes: Node[] = [
        { id: 1, name: 'z-core', type: 'bp', color: '#000' },
        { id: 2, name: 'a-core', type: 'bp', color: '#000' }
      ]
      store.nodes = nodes
      const result = store.coreNodeSelectOptions
      expect(result.map(n => n.value)).toEqual(['a-core', 'z-core'])
    })
  })

  describe('displayNodes', () => {
    it('joins node with host data', () => {
      const store = useJorManagerStore()
      const nodes: Node[] = [
        { id: 1, name: 'node1', hostId: 10, type: 'relay', color: '#ff0000', poolId: 'pool123', isDefault: true, kesExpireTimeSec: 1000 }
      ]
      store.nodes = nodes
      store.hosts = [
        makeHost({ id: 10, hostname: 'server1.example.com' })
      ]
      const result = store.displayNodes
      expect(result).toEqual([{
        id: 1,
        name: 'node1',
        host: 'server1.example.com',
        type: 'relay',
        color: '#ff0000',
        poolId: 'pool123',
        isDefault: true,
        kesExpireTimeSec: 1000
      }])
    })

    it('returns empty host when host not found', () => {
      const store = useJorManagerStore()
      const nodes: Node[] = [{ id: 1, name: 'orphan', hostId: 999, color: '#000' }]
      store.nodes = nodes
      store.hosts = []
      const result = store.displayNodes
      expect(result[0].host).toBe('')
    })
  })

  describe('walletItemById', () => {
    it('finds wallet item by id', () => {
      const store = useJorManagerStore()
      store.walletItems = [
        { id: 1, name: 'wallet1', paymentAddress: '', paymentAddrLovelace: '0', stakingAddrLovelace: '0', nativeAssetMap: {} },
        { id: 2, name: 'wallet2', paymentAddress: '', paymentAddrLovelace: '0', stakingAddrLovelace: '0', nativeAssetMap: {} }
      ]
      expect(store.walletItemById(2).name).toBe('wallet2')
    })

  })


  describe('saveNodeStats', () => {
    it('ignores null chart samples and preserves existing epoch values', () => {
      const store = useJorManagerStore()
      store.epoch = 38855
      store.slot = 1234

      store.saveNodeStats([
        {
          nodeName: 'GPOOL',
          timestamp: 1000,
          blockHeight: null,
          peers: null,
          incomingPeers: null,
          remainingKESPeriods: null,
          epoch: null,
          slotInEpoch: null,
          epochLength: 432000,
          txsProcessed: null,
          color: '#fff',
          isDefault: true
        }
      ])

      expect(store.epoch).toBe(38855)
      expect(store.slot).toBe(1234)
      expect(store.blockHeightSeries).toEqual([])
      expect(store.peersSeries).toEqual([])
      expect(store.incomingPeersSeries).toEqual([])
      expect(store.txsProcessedSeries).toEqual([])
    })

    it('uses the default node for epoch and slot tracking', () => {
      const store = useJorManagerStore()

      store.saveNodeStats([
        {
          nodeName: 'relay-a',
          timestamp: 1000,
          blockHeight: 1,
          peers: 2,
          incomingPeers: 3,
          remainingKESPeriods: 10,
          epoch: 400,
          slotInEpoch: 50,
          epochLength: 432000,
          txsProcessed: 5,
          color: '#111',
          isDefault: false
        },
        {
          nodeName: 'GPOOL',
          timestamp: 1001,
          blockHeight: 2,
          peers: 4,
          incomingPeers: 5,
          remainingKESPeriods: 11,
          epoch: 401,
          slotInEpoch: 60,
          epochLength: 432000,
          txsProcessed: 6,
          color: '#222',
          isDefault: true
        }
      ])

      expect(store.epoch).toBe(401)
      expect(store.slot).toBe(60)
    })

    it('recognizes the live websocket default field', () => {
      const store = useJorManagerStore()

      store.saveNodeStats([
        {
          nodeName: 'GPOOL',
          timestamp: 1001,
          blockHeight: 2,
          peers: 4,
          incomingPeers: 5,
          remainingKESPeriods: 11,
          epoch: 401,
          slotInEpoch: 60,
          epochLength: 432000,
          txsProcessed: 6,
          color: '#222',
          default: true
        }
      ])

      expect(store.epoch).toBe(401)
      expect(store.slot).toBe(60)
    })

    it('uses the first non-null epoch when no default node has reported yet', () => {
      const store = useJorManagerStore()

      store.saveNodeStats([
        {
          nodeName: 'core-a',
          timestamp: 1000,
          blockHeight: 3,
          peers: 1,
          incomingPeers: 2,
          remainingKESPeriods: 12,
          epoch: 402,
          slotInEpoch: 70,
          epochLength: 432000,
          txsProcessed: 7,
          color: '#333',
          isDefault: false
        }
      ])

      expect(store.epoch).toBe(402)
      expect(store.slot).toBe(70)
    })

    it('replaces series array entries when appending chart points', () => {
      const store = useJorManagerStore()

      store.saveNodeStats([
        {
          nodeName: 'GPOOL',
          timestamp: 1000,
          blockHeight: 10,
          peers: 2,
          incomingPeers: 1,
          remainingKESPeriods: 11,
          epoch: 401,
          slotInEpoch: 60,
          epochLength: 432000,
          txsProcessed: 6,
          color: '#222',
          default: true
        }
      ])

      const previousBlockSeriesEntry = store.blockHeightSeries[0]
      const previousPeerSeriesEntry = store.peersSeries[0]
      const previousIncomingSeriesEntry = store.incomingPeersSeries[0]
      const previousTxSeriesEntry = store.txsProcessedSeries[0]

      store.saveNodeStats([
        {
          nodeName: 'GPOOL',
          timestamp: 2000,
          blockHeight: 11,
          peers: 3,
          incomingPeers: 2,
          remainingKESPeriods: 11,
          epoch: 401,
          slotInEpoch: 61,
          epochLength: 432000,
          txsProcessed: 7,
          color: '#222',
          default: true
        }
      ])

      expect(store.blockHeightSeries[0]).not.toBe(previousBlockSeriesEntry)
      expect(store.peersSeries[0]).not.toBe(previousPeerSeriesEntry)
      expect(store.incomingPeersSeries[0]).not.toBe(previousIncomingSeriesEntry)
      expect(store.txsProcessedSeries[0]).not.toBe(previousTxSeriesEntry)
      expect(store.blockHeightSeries[0].data).toEqual([[1000, 10], [2000, 11]])
    })

    it('appends null gaps for existing series on disconnect and updates epochStale', () => {
      const store = useJorManagerStore()

      store.saveNodeStats([
        {
          nodeName: 'alpha-core',
          timestamp: 1000,
          blockHeight: 100,
          peers: 8,
          incomingPeers: 4,
          remainingKESPeriods: 20,
          epoch: 490,
          slotInEpoch: 500,
          epochLength: 432000,
          txsProcessed: 12,
          color: '#06b6d4',
          isDefault: true
        }
      ])
      expect(store.epochStale).toBe(false)

      store.saveNodeStats([
        {
          nodeName: 'alpha-core',
          timestamp: 2000,
          blockHeight: null,
          peers: null,
          incomingPeers: null,
          remainingKESPeriods: null,
          epoch: null,
          slotInEpoch: null,
          epochLength: 432000,
          txsProcessed: null,
          color: '#06b6d4',
          isDefault: true
        }
      ])

      expect(store.epochStale).toBe(true)
      expect(store.blockHeightSeries[0].data).toEqual([[1000, 100], [2000, null]])
      expect(store.peersSeries[0].data).toEqual([[1000, 8], [2000, null]])
      expect(store.incomingPeersSeries[0].data).toEqual([[1000, 4], [2000, null]])
      expect(store.txsProcessedSeries[0].data).toEqual([[1000, 12], [2000, null]])
    })

    it('retains zero-period KES for core nodes, skips relay KES, and aligns sorted KES categories', () => {
      const store = useJorManagerStore()
      store.nodes = [
        { id: 1, name: 'alpha-core', type: 'core', color: '#06b6d4' },
        { id: 2, name: 'beta-core', type: 'core', color: '#a855f7' },
        { id: 3, name: 'gamma-relay', type: 'relay', color: '#10b981' }
      ]

      store.saveNodeStats([
        {
          nodeName: 'beta-core',
          timestamp: 1000,
          blockHeight: 100,
          peers: 8,
          incomingPeers: 5,
          remainingKESPeriods: 62,
          epoch: 490,
          slotInEpoch: 500,
          epochLength: 432000,
          txsProcessed: 10,
          color: '#a855f7',
          isDefault: false
        },
        {
          nodeName: 'gamma-relay',
          timestamp: 1000,
          blockHeight: 100,
          peers: 4,
          incomingPeers: 2,
          remainingKESPeriods: null,
          epoch: 490,
          slotInEpoch: 500,
          epochLength: 432000,
          txsProcessed: 0,
          color: '#10b981',
          isDefault: false
        },
        {
          nodeName: 'alpha-core',
          timestamp: 1000,
          blockHeight: 100,
          peers: 6,
          incomingPeers: 3,
          remainingKESPeriods: 0,
          epoch: 490,
          slotInEpoch: 500,
          epochLength: 432000,
          txsProcessed: 0,
          color: '#06b6d4',
          isDefault: true
        }
      ])

      expect(store.remainingKESSeriesCategories).toEqual(['alpha-core', 'beta-core'])
      expect(store.remainingKESSeriesCategoryLabels).toEqual(['alpha-core (0d)', 'beta-core (93d)'])
      expect(store.remainingKESSeries[0].data).toEqual([0, 5])
      expect(store.remainingKESSeries[1].data).toEqual([0, 15])
      expect(store.remainingKESSeries[2].data).toEqual([0, 73])
      expect(store.txsProcessedSeries.map(s => s.name)).toEqual(['alpha-core', 'beta-core', 'gamma-relay'])
      expect(store.nodeColorMap).toEqual({
        'alpha-core': '#06b6d4',
        'beta-core': '#a855f7',
        'gamma-relay': '#10b981'
      })
    })

    it('clears kesPendingRestart only when live remainingKESPeriods aligns with kesExpireTimeSec', () => {
      const store = useJorManagerStore()
      const nowSec = 1700000000
      store.nodes = [
        {
          id: 2,
          name: 'beta-core',
          type: 'core',
          color: '#a855f7',
          kesExpireTimeSec: nowSec + 62 * 129600,
          kesPendingRestart: true
        }
      ]

      store.saveNodeStats([
        {
          nodeName: 'beta-core',
          timestamp: nowSec * 1000,
          blockHeight: 100,
          peers: 8,
          incomingPeers: 5,
          remainingKESPeriods: 2,
          epoch: 490,
          slotInEpoch: 500,
          epochLength: 432000,
          txsProcessed: 10,
          color: '#a855f7',
          isDefault: true
        }
      ])
      expect(store.nodes[0].kesPendingRestart).toBe(true)

      store.saveNodeStats([
        {
          nodeName: 'beta-core',
          timestamp: (nowSec + 10) * 1000,
          blockHeight: 101,
          peers: 8,
          incomingPeers: 5,
          remainingKESPeriods: 62,
          epoch: 490,
          slotInEpoch: 510,
          epochLength: 432000,
          txsProcessed: 11,
          color: '#a855f7',
          isDefault: true
        }
      ])
      expect(store.nodes[0].kesPendingRestart).toBe(false)
    })
  })

  describe('wallet fee planner metadata', () => {
    it('stores selectionMode, inputCount, outputCount, and estimatedTxSize from fee response', () => {
      const store = useJorManagerStore()

      store.connected = true
      store.requestFeesUUID = 'test-uuid-defrag'
      store.handleMessage({ type: 'calculatefee', data: {
        txFee: '342100',
        tokenFees: ['0'],
        tokenKeepFee: '1450000',
        tokenLocked: '0',
        selectionMode: 'DEFRAGMENT',
        inputCount: 84,
        outputCount: 4,
        estimatedTxSize: 4920,
        uuid: 'test-uuid-defrag'
      } })

      expect(store.txFee).toBe('342100')
      expect(store.tokenKeepFee).toBe('1450000')
      expect(store.planSelectionMode).toBe('DEFRAGMENT')
      expect(store.planInputCount).toBe(84)
      expect(store.planOutputCount).toBe(4)
      expect(store.planEstimatedTxSize).toBe(4920)
      expect(store.responseFeesUUID).toBe('test-uuid-defrag')

      store.invalidateSendAdaFees()
      expect(store.planSelectionMode).toBe('STANDARD')
      expect(store.planInputCount).toBe(0)
      expect(store.planOutputCount).toBe(0)
      expect(store.planEstimatedTxSize).toBe(0)

      expect(store.requestFeesUUID).toBe('')
      expect(store.responseFeesUUID).toBe('')
    })
  })
})

describe('wallet responses', () => {
  it('keeps exact balances without chain-readiness state and preserves them on errors', () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    const item = { id: 101, name: 'Payment', paymentAddress: 'addr', paymentAddrLovelace: '9007199254740993', stakingAddrLovelace: '0', nativeAssetMap: { asset: '18446744073709551615' } }
    store.handleMessage({ type: 'wallet', data: [item] })
    expect(store.walletItems).toEqual([item])
    store.handleMessage({ type: 'wallet', exception: { message: 'Database failed' } })
    expect(store.walletItems).toEqual([item])
    expect(store.toastError?.message).toBe('Database failed')
  })
})

describe('direct transaction requests', () => {
  const id = '12345678-1234-4234-8234-123456789abc'
  const result = {
    requestId: id, txId: 'tx', networkKey: 'network', era: 'Conway',
    fee: '170000', deposit: '0', refund: '0', state: 'submitted'
  }

  function setup() {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.stompClient = { connected: true } as typeof store.stompClient
    store.walletNetworkKey = 'network'
    const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})
    return { store, send }
  }

  it('sends direct wallet transactions and reports errors without locking', () => {
    const { store, send } = setup()
    store.connected = true
    const request = { fromId: 1, txFee: '170000', spendingPassword: 'secret' }
    store.submitTransaction(request)
    store.submitTransaction(request)
    expect(send).toHaveBeenCalledTimes(1)
    expect(send).toHaveBeenCalledWith('/jormanager/submittransaction', request)
    store.handleMessage({ type: 'submittransaction', exception: { message: 'Rejected' } })
    expect(store.toastError?.message).toBe('Rejected')
    store.submitTransaction(request)
    expect(send).toHaveBeenCalledTimes(2)
  })

  it('refreshes the wallet after direct defragmentation so pending balances can be shown', () => {
    const { store, send } = setup()
    store.connected = true
    store.submitTransaction({ fromId: 1, txFee: '170000', selectionMode: 'DEFRAGMENT' })
    store.handleMessage({ type: 'submittransaction', data: 'Submitted' })
    expect(store.walletSubmitting).toBe(false)
    expect(send).toHaveBeenLastCalledWith('/jormanager/wallet')
  })

  it('sends governance directly and preserves a public failure code', async () => {
    const { store, send } = setup()
    const request = { govActionId: 'action', votes: [], feesAccountId: 1 }
    const pending = store.submitGovernance(id, request, 'secret')
    expect(send).toHaveBeenCalledWith('/jormanager/governancesubmit', { requestId: id, request, spendingPassword: 'secret' })
    store.handleMessage({ type: 'governancesubmit', exception: { requestId: id, message: 'Fee changed', code: 'FEE_CHANGED' } })
    await expect(pending).rejects.toMatchObject({ message: 'Fee changed', code: 'FEE_CHANGED' })
  })

  it('rejects invalid identifiers and mismatched targets without dispatching twice', async () => {
    const { store, send } = setup()
    await expect(store.socketRequest('/test', 'test', { requestId: 'bad' })).rejects.toThrow('Invalid request ID')
    expect(send).not.toHaveBeenCalled()
    const pending = store.socketRequest('/jormanager/pool/retirement/submit', 'pool_retirement_submit', { requestId: id, nodeId: 5 })
    store.handleMessage({ type: 'pool_retirement_submit', data: { ...result, nodeId: 6 } })
    await expect(pending).rejects.toThrow('target')
  })


  it('does not dispatch while disconnected', () => {
    const { store, send } = setup()
    store.connected = false
    store.submitTransaction({})
    expect(send).not.toHaveBeenCalled()
  })

  it('does not expose retired pool STOMP actions that lack backend handlers', () => {
    const { store } = setup()
    expect('updatePoolConfig' in store).toBe(false)
    expect('updateMetadata' in store).toBe(false)
    expect('sendEditRelays' in store).toBe(false)
    expect('sendRetirePool' in store).toBe(false)
  })
})

describe('fee estimates', () => {
  it('accepts only matching exact fee responses', () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.connected = true
    const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})
    store.calculateSendAdaFees({ uuid: 'first' })
    store.calculateSendAdaFees({ uuid: 'second' })
    const data = { uuid: 'first', txFee: '9007199254740999', tokenKeepFee: '0', tokenLocked: '0', tokenFees: ['123'] }
    store.handleMessage({ type: 'calculatefee', data })
    expect(store.responseFeesUUID).toBe('')
    store.handleMessage({ type: 'calculatefee', data: { ...data, uuid: 'second', txFee: 175000 } })
    expect(store.responseFeesUUID).toBe('')
    store.handleMessage({ type: 'calculatefee', data: { ...data, uuid: 'second' } })
    expect(store.txFee).toBe('9007199254740999')
    expect(store.responseFeesUUID).toBe('second')
    expect(store.planSelectionMode).toBe('STANDARD')
    expect(store.planInputCount).toBe(0)
    expect(send).toHaveBeenCalledTimes(2)
    store.invalidateSendAdaFees()
    store.handleMessage({ type: 'calculatefee', data: { ...data, uuid: 'second' } })
    expect(store.responseFeesUUID).toBe('')
  })
})

describe('SSH host key fingerprint TOFU & mismatch store actions', () => {
  it('tracks mismatched remote hosts, surfaces security alert toasts, and resolves updateHostFingerprint', async () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.stompClient = { connected: true } as typeof store.stompClient
    const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    store.handleMessage({
      type: 'hosts',
      data: [
        { id: 1, type: 'local', hostname: 'localhost', sshFingerprint: null, sshMismatchFingerprint: null },
        { id: 2, type: 'remote', hostname: 'relay1', sshFingerprint: 'SHA256:AAA', sshMismatchFingerprint: null },
        { id: 3, type: 'remote', hostname: 'bp1', sshFingerprint: 'SHA256:AAA', sshMismatchFingerprint: 'SHA256:BBB' }
      ]
    })
    expect(store.mismatchedHosts.map(h => h.id)).toEqual([3])

    store.handleMessage({
      type: 'host_key_mismatch',
      data: {
        hostId: 3,
        hostname: 'bp1',
        sshPort: 22,
        expectedFingerprint: 'SHA256:AAA',
        receivedFingerprint: 'SHA256:BBB',
        message: 'SSH host key mismatch for bp1:22!'
      }
    })
    expect(store.lastHostKeyMismatch?.receivedFingerprint).toBe('SHA256:BBB')
    expect(store.toastError).toEqual({
      title: 'SSH Host Key Mismatch!',
      message: 'SSH host key mismatch for bp1:22!'
    })

    const reqId = '12345678-1234-4234-8234-123456789abc'
    const pending = store.updateHostFingerprint(reqId, {
      hostId: 3,
      action: 'accept',
      fingerprint: 'SHA256:BBB',
      spendingPassword: 'secret'
    })
    expect(send).toHaveBeenCalledWith('/jormanager/host/fingerprint', {
      requestId: reqId,
      hostId: 3,
      action: 'accept',
      fingerprint: 'SHA256:BBB',
      spendingPassword: 'secret'
    })

    store.handleMessage({
      type: 'host_fingerprint_updated',
      data: {
        requestId: reqId,
        hostId: 3,
        action: 'accept',
        sshFingerprint: 'SHA256:BBB',
        message: 'Updated trusted SSH host key fingerprint for bp1.'
      }
    })

    await expect(pending).resolves.toMatchObject({
      hostId: 3,
      action: 'accept',
      sshFingerprint: 'SHA256:BBB'
    })
    expect(store.toastSuccess?.title).toBe('SSH Host Key Updated')
  })
})

describe('Conway compatibility & defensive websocket handling', () => {
  it('preserves era when marking leiosStatus stale on network invalidation', () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.leiosStatus = {
      requestId: 'req-1',
      target: { nodeId: 1, hostId: 2, networkKey: 'mainnet' },
      era: 'conway',
      readState: { status: 'complete', reasonCode: '', affectedData: [] },
      keys: []
    }
    store.invalidateNetworkObservations('mainnet')
    const status = store.leiosStatus as { era?: string | null; readState?: { status?: string } } | null
    expect(status?.era).toBe('conway')
    expect(status?.readState?.status).toBe('stale')
  })

  it('retains and marks stale an in-flight leios_status response instead of dropping it after network invalidation', () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.connected = true
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    store.requestLeiosStatus({ nodeId: 1, hostId: 2, networkKey: 'preview' })
    const requestId = store.leiosStatusRequest?.requestId
    expect(requestId).toBeTruthy()

    store.invalidateNetworkObservations('preview')
    expect(store.leiosStatusRequest?.invalidated).toBe(true)

    store.handleMessage({
      type: 'leios_status',
      data: {
        requestId,
        target: { nodeId: 1, hostId: 2, networkKey: 'preview' },
        era: 'dijkstra',
        readState: { status: 'complete', reasonCode: 'POOL_OBSERVATION_CURRENT', affectedData: [] },
        keys: [{ keyId: 2, publicKeyHex: 'aabb', proofValidated: true }]
      }
    })

    expect(store.leiosStatusRequest).toBeNull()
    const status = store.leiosStatus as { era?: string | null; readState?: { status?: string }; keys?: unknown[] } | null
    expect(status?.era).toBe('dijkstra')
    expect(status?.keys).toHaveLength(1)
    expect(status?.readState?.status).toBe('stale')
  })

  it('does not mark leiosStatus stale on healthy tip-following syncing updates when walletReady stays true', () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.connected = true
    vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    store.applyChainReadState({
      networkKey: 'preview',
      status: 'complete',
      reason: null,
      observedTip: { slot: '100', hash: 'aa' },
      lastCompletePoint: { slot: '100', hash: 'aa' },
      walletReady: true,
      generation: '10'
    })

    store.requestLeiosStatus({ nodeId: 1, hostId: 2, networkKey: 'preview' })
    const requestId = store.leiosStatusRequest?.requestId

    // Transient per-block syncing while caught up (walletReady=true, same generation)
    store.applyChainReadState({
      networkKey: 'preview',
      status: 'syncing',
      reason: null,
      observedTip: { slot: '101', hash: 'bb' },
      lastCompletePoint: { slot: '100', hash: 'aa' },
      walletReady: true,
      generation: '10'
    })

    store.handleMessage({
      type: 'leios_status',
      data: {
        requestId,
        target: { nodeId: 1, hostId: 2, networkKey: 'preview' },
        era: 'dijkstra',
        readState: { status: 'incomplete', reasonCode: 'POOL_OBSERVATION_PARTIAL', affectedData: ['loadedKey'] },
        keys: [{ keyId: 1, publicKeyHex: 'aabb', proofValidated: true }]
      }
    })

    let status = store.leiosStatus as { readState?: { status?: string; reasonCode?: string } } | null
    expect(status?.readState?.status).toBe('incomplete')
    expect(status?.readState?.reasonCode).toBe('POOL_OBSERVATION_PARTIAL')

    // Subsequent per-block syncing broadcast should also leave leiosStatus un-staled
    store.applyChainReadState({
      networkKey: 'preview',
      status: 'syncing',
      reason: null,
      observedTip: { slot: '102', hash: 'cc' },
      lastCompletePoint: { slot: '101', hash: 'bb' },
      walletReady: true,
      generation: '10'
    })
    status = store.leiosStatus as { readState?: { status?: string; reasonCode?: string } } | null
    expect(status?.readState?.status).toBe('incomplete')
    expect(status?.readState?.reasonCode).toBe('POOL_OBSERVATION_PARTIAL')

    // Unready syncing or rollback/generation bump must still mark leiosStatus stale
    store.applyChainReadState({
      networkKey: 'preview',
      status: 'syncing',
      reason: 'Rolled back; awaiting adopted continuation',
      observedTip: { slot: '102', hash: 'cc' },
      lastCompletePoint: { slot: '100', hash: 'aa' },
      walletReady: false,
      generation: '11'
    })
    status = store.leiosStatus as { readState?: { status?: string; reasonCode?: string } } | null
    expect(status?.readState?.status).toBe('stale')
    expect(status?.readState?.reasonCode).toBe('CHAIN_INDEX_CHANGED')
  })

  it('ignores malformed or error frames without corrupting existing store collections', () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.appVersion = '11.4.0'
    store.hosts = [makeHost({ id: 1, hostname: 'keep-me' })]
    store.blocks = [{ epoch: 500, slot: 1 }]
    store.files = [{ value: 1, text: 'genesis.json' }]

    store.handleMessage({ type: 'version', exception: { message: 'err' } })
    store.handleMessage({ type: 'hosts', exception: { message: 'err' } })
    store.handleMessage({ type: 'blocks', exception: { message: 'err' } })
    store.handleMessage({ type: 'file_options', exception: { message: 'err' } })
    store.handleMessage({ type: 'nodestats', exception: { message: 'err' } })

    expect(store.appVersion).toBe('11.4.0')
    expect(store.hosts).toHaveLength(1)
    expect(store.blocks).toHaveLength(1)
    expect(store.files).toHaveLength(1)
  })

  it('does not fan out /jormanager/node/chainstatus requests when nodes list arrives', () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.connected = true
    store.stompClient = { connected: true } as typeof store.stompClient
    const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    store.handleMessage({
      type: 'nodes',
      data: [
        { id: 1, name: 'relay1', type: 'relay', color: '#000' },
        { id: 2, name: 'core1', type: 'core', color: '#111' }
      ]
    })

    expect(store.nodes).toHaveLength(2)
    expect(send).not.toHaveBeenCalledWith('/jormanager/node/chainstatus', expect.anything())
  })

  it('populates localUser from host_defaults and version messages and resolves runHostPreflight & deleteHost requests', async () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.connected = true
    store.stompClient = { connected: true } as typeof store.stompClient
    const send = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    store.handleMessage({
      type: 'host_defaults',
      data: { localUser: 'jormanager' }
    })
    expect(store.localUser).toBe('jormanager')

    store.handleMessage({
      type: 'version',
      data: { version: '11.5.0', mp: true, minUTxOValue: 1000000, localUser: 'cardano-svc' }
    })
    expect(store.localUser).toBe('cardano-svc')

    const preflightReqId = '00000000-0000-4000-8000-000000000010'
    const preflightPromise = store.runHostPreflight(preflightReqId, 7)
    expect(send).toHaveBeenCalledWith('/jormanager/host/preflight', {
      requestId: preflightReqId,
      hostId: 7
    })
    store.handleMessage({
      type: 'host_preflight',
      data: {
        requestId: preflightReqId,
        hostId: 7,
        checkedCount: 1,
        skippedCount: 0,
        message: 'Preflight completed for relay1.stakepool.io.'
      }
    })
    await expect(preflightPromise).resolves.toMatchObject({
      requestId: preflightReqId,
      hostId: 7,
      checkedCount: 1
    })
    expect(store.toastSuccess?.title).toBe('Host Preflight')

    const deleteReqId = '00000000-0000-4000-8000-000000000011'
    const deletePromise = store.deleteHost(deleteReqId, 7, 'spending-secret')
    expect(send).toHaveBeenCalledWith('/jormanager/host/delete', {
      requestId: deleteReqId,
      hostId: 7,
      spendingPassword: 'spending-secret'
    })
    store.handleMessage({
      type: 'host_deleted',
      data: {
        requestId: deleteReqId,
        hostId: 7,
        message: 'Deleted host relay1.stakepool.io.'
      }
    })
    await expect(deletePromise).resolves.toMatchObject({
      requestId: deleteReqId,
      hostId: 7
    })
    expect(store.toastSuccess?.title).toBe('Host Deleted')
  })
})

describe('persistent connection state, backoff retry, URLs, and toast suppression', () => {
  afterEach(() => {
    vi.useRealTimers()
    vi.restoreAllMocks()
  })

  it('returns relative /jormanager-websocket and /jormanager_backup.tar.age URLs in all modes', () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    expect(store.websocketUrl).toBe('/jormanager-websocket')
    expect(store.backupDownloadUrl).toBe('/jormanager_backup.tar.age')
  })

  it('computes bounded exponential backoff with jitter clamped between 1s and 30s', () => {
    expect(computeReconnectDelayMs(1, 0.5)).toBe(1000)
    expect(computeReconnectDelayMs(2, 0.5)).toBe(2000)
    expect(computeReconnectDelayMs(3, 0.5)).toBe(4000)
    expect(computeReconnectDelayMs(1, 0)).toBe(1000)
    expect(computeReconnectDelayMs(2, 0)).toBe(1600)
    expect(computeReconnectDelayMs(2, 1)).toBe(2400)
    expect(computeReconnectDelayMs(10, 0.5)).toBe(30000)
    expect(computeReconnectDelayMs(10, 1)).toBe(30000)
    expect(computeReconnectDelayMs(10, 0)).toBe(24000)
  })

  it('tracks connecting/offline/reconnecting/connected states, cleans up stale socket listeners, retries with backoff, supports reconnectNow(), and refreshes all workspace datasets', () => {
    vi.useFakeTimers()
    vi.setSystemTime(new Date('2026-12-01T18:00:00Z'))
    setActivePinia(createPinia())
    const store = useJorManagerStore()

    interface MockSocket {
      readyState: number
      onopen: ((...args: unknown[]) => void) | null
      onmessage: ((...args: unknown[]) => void) | null
      onclose: ((...args: unknown[]) => void) | null
      onerror: ((...args: unknown[]) => void) | null
      close: ReturnType<typeof vi.fn>
    }

    const sockets: MockSocket[] = []
    const connectCallbacks: Array<() => void> = []
    const errorCallbacks: Array<(err: unknown) => void> = []
    const sentEndpoints: string[] = []

    vi.mocked(SockJS).mockImplementation((function () {
      const sock: MockSocket = {
        readyState: 0,
        onopen: vi.fn(),
        onmessage: vi.fn(),
        onclose: vi.fn(),
        onerror: vi.fn(),
        close: vi.fn()
      }
      sockets.push(sock)
      return sock as unknown as InstanceType<typeof SockJS>
    }) as unknown as typeof SockJS)

    vi.spyOn(Stomp, 'over').mockImplementation((ws: unknown) => {
      const sock = ws as MockSocket
      const client = {
        ws: sock,
        connected: false,
        subscriptions: {} as Record<string, unknown>,
        _cleanUp: vi.fn(),
        connect: vi.fn((_headers: unknown, onConnect: () => void, onError: (err: unknown) => void) => {
          connectCallbacks.push(() => {
            client.connected = true
            sock.readyState = 1
            onConnect()
          })
          errorCallbacks.push(onError)
        }),
        subscribe: vi.fn(() => ({ id: 'sub-1', unsubscribe: vi.fn() })),
        send: vi.fn((dest: string) => {
          sentEndpoints.push(dest)
        }),
        disconnect: vi.fn()
      }
      return client as unknown as ReturnType<typeof Stomp.over>
    })

    // 1. Initial connect attempt -> connecting
    store.connectToServer()
    expect(store.connectionState).toBe('connecting')
    expect(store.connected).toBe(false)
    expect(sockets).toHaveLength(1)

    // 2. Handshake succeeds -> connected + refreshes version, hosts, nodes, blocks, file_options, wallet
    connectCallbacks[0]()
    expect(store.connected).toBe(true)
    expect(store.connectionState).toBe('connected')
    expect(store.retryAttempt).toBe(0)
    expect(store.nextRetryAt).toBeNull()
    expect(store.lastLiveSyncAt).toBe(Date.now())
    expect(sentEndpoints).toEqual([
      '/jormanager/version',
      '/jormanager/hosts',
      '/jormanager/host/defaults',
      '/jormanager/nodes',
      '/jormanager/blocks',
      '/jormanager/leios/activity',
      '/jormanager/file_options',
      '/jormanager/wallet'
    ])

    // 3. Socket drops -> offline, cleans up listeners, schedules retry attempt 1
    vi.advanceTimersByTime(5000)
    errorCallbacks[0](new Error('tunnel closed'))
    // Duplicate close/error on same socket must not schedule a second retry
    errorCallbacks[0](new Error('duplicate close'))

    expect(store.connected).toBe(false)
    expect(store.connectionState).toBe('offline')
    expect(store.retryAttempt).toBe(1)
    expect(store.nextRetryAt).not.toBeNull()
    expect(sockets[0].onopen).toBeNull()
    expect(sockets[0].onmessage).toBeNull()
    expect(sockets[0].onclose).toBeNull()
    expect(sockets[0].onerror).toBeNull()

    // 4. Advance to scheduled retry -> reconnecting on fresh socket
    const firstDelay = store.nextRetryAt! - Date.now()
    expect(firstDelay).toBeGreaterThanOrEqual(1000)
    expect(firstDelay).toBeLessThanOrEqual(1200)
    vi.advanceTimersByTime(firstDelay)
    expect(sockets).toHaveLength(2)
    expect(store.connectionState).toBe('reconnecting')

    // 5. Second socket also fails -> offline with attempt 2 and larger backoff
    errorCallbacks[1](new Error('still down'))
    expect(store.connectionState).toBe('offline')
    expect(store.retryAttempt).toBe(2)
    const secondDelay = store.nextRetryAt! - Date.now()
    expect(secondDelay).toBeGreaterThanOrEqual(1600)
    expect(secondDelay).toBeLessThanOrEqual(2400)

    // 6. Immediate manual reconnectNow() cancels backoff timer and connects right away
    sentEndpoints.length = 0
    store.reconnectNow()
    expect(sockets).toHaveLength(3)
    expect(store.connectionState).toBe('reconnecting')
    expect(store.nextRetryAt).toBeNull()

    connectCallbacks[2]()
    expect(store.connected).toBe(true)
    expect(store.connectionState).toBe('connected')
    expect(store.retryAttempt).toBe(0)
    expect(sentEndpoints).toEqual([
      '/jormanager/version',
      '/jormanager/hosts',
      '/jormanager/host/defaults',
      '/jormanager/nodes',
      '/jormanager/blocks',
      '/jormanager/leios/activity',
      '/jormanager/file_options',
      '/jormanager/wallet'
    ])

    store.disconnectFromServer()
  })

  it('suppresses disconnected read-query toasts and uses plain operator copy for disconnected mutations', async () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.connected = false
    store.stompClient = null
    store.walletItems = [{ id: 1, name: 'Keep', paymentAddress: 'addr', paymentAddrLovelace: '100', stakingAddrLovelace: '0', nativeAssetMap: {} }]

    store.requestAppVersion()
    store.requestHosts()
    store.requestHostDefaults()
    store.requestNodes()
    store.requestBlocks()
    store.requestFileOptions()
    store.fetchWalletItems()
    store.requestMetadata(1)
    store.requestChainStatus('mainnet')
    expect(store.toastError).toBeNull()

    await expect(store.deleteWalletItem({ id: 1, spendingPassword: 'pw' })).rejects.toThrow(/not connected/i)
    expect(store.walletItems).toHaveLength(1)

    // Also reject immediately if store.connected is still true while stompClient has already dropped
    store.connected = true
    store.stompClient = { connected: false } as unknown as typeof store.stompClient
    await expect(store.submitTransaction({ fromId: 1 })).rejects.toThrow(/not connected/i)
    expect(store.walletSubmitting).toBe(false)
    store.connected = false
    store.stompClient = null

    store.sendMessage('/jormanager/addhost', { hostname: 'relay1' })
    expect(store.toastError).not.toBeNull()
    expect(store.toastError?.title).not.toMatch(/stomp|sockjs/i)
    expect(store.toastError?.message).not.toMatch(/stomp|sockjs/i)
  })

  it('downloads jormanager_backup.tar.age via POST fetch + Blob anchor without window.open and surfaces 401/500 errors', async () => {
    vi.useFakeTimers()
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    const windowOpenSpy = vi.spyOn(window, 'open').mockImplementation(() => null)
    const createObjectUrlSpy = vi.spyOn(URL, 'createObjectURL').mockReturnValue('blob:mock-tar-age')
    const revokeObjectUrlSpy = vi.spyOn(URL, 'revokeObjectURL').mockImplementation(() => {})
    const anchorClickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    const fetchMock = vi.fn()
    vi.stubGlobal('fetch', fetchMock)

    // 1. HTTP 401 rejects with INVALID_PASSWORD code
    fetchMock.mockResolvedValueOnce(
      new Response(JSON.stringify({ code: 'INVALID_PASSWORD', message: 'Invalid spending password!' }), {
        status: 401,
        headers: { 'Content-Type': 'application/json' }
      })
    )
    await expect(store.downloadBackup('wrong-pass')).rejects.toMatchObject({
      message: 'Invalid spending password!',
      code: 'INVALID_PASSWORD'
    })
    expect(windowOpenSpy).not.toHaveBeenCalled()
    expect(anchorClickSpy).not.toHaveBeenCalled()

    // 2. HTTP 500 rejects with SERVER_ERROR / BACKUP_FAILED
    fetchMock.mockResolvedValueOnce(
      new Response(JSON.stringify({ code: 'BACKUP_FAILED', message: 'Failed to generate key backup archive.' }), {
        status: 500,
        headers: { 'Content-Type': 'application/json' }
      })
    )
    await expect(store.downloadBackup('valid-pass')).rejects.toMatchObject({
      message: 'Failed to generate key backup archive.',
      code: 'BACKUP_FAILED'
    })
    expect(anchorClickSpy).not.toHaveBeenCalled()

    // 3. HTTP 200 downloads Blob as jormanager_backup.tar.age without window.open
    const agePayload = new Uint8Array(Buffer.from('age-encryption.org/v1\n-> scrypt mock\n'))
    fetchMock.mockResolvedValueOnce(
      new Response(agePayload, {
        status: 200,
        headers: { 'Content-Type': 'application/octet-stream' }
      })
    )
    await expect(store.downloadBackup('valid-pass')).resolves.toBe('jormanager_backup.tar.age')
    expect(fetchMock).toHaveBeenLastCalledWith(
      '/jormanager_backup.tar.age',
      expect.objectContaining({
        method: 'POST',
        body: JSON.stringify({ spendingPassword: 'valid-pass' })
      })
    )
    expect(windowOpenSpy).not.toHaveBeenCalled()
    expect(createObjectUrlSpy).toHaveBeenCalledTimes(1)
    expect(anchorClickSpy).toHaveBeenCalledTimes(1)
    vi.runAllTimers()
    expect(revokeObjectUrlSpy).toHaveBeenCalledWith('blob:mock-tar-age')
  })

  it('preserves manually CLI-queried wallet balances across unsynced wallet broadcasts until real balances arrive', async () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.connected = true
    store.stompClient = { connected: true } as typeof store.stompClient
    const payloads: Array<{ requestId?: string; walletIds?: number[] }> = []
    vi.spyOn(store, 'sendMessage').mockImplementation((_endpoint, payload) => {
      payloads.push(payload as { requestId?: string; walletIds?: number[] })
    })

    store.handleMessage({
      type: 'wallet',
      data: [
        { id: 1, name: 'alpha', type: 'payment', paymentAddr: 'addr1', hasPaymentKeys: true, paymentAddrUtxoCount: null, paymentAddrLovelace: null, stakingAddr: null, stakingAddrRegistered: null, stakingAddrLovelace: null, nativeAssetMap: null },
        { id: 2, name: 'beta', type: 'payment', paymentAddr: 'addr2', hasPaymentKeys: true, paymentAddrUtxoCount: null, paymentAddrLovelace: null, stakingAddr: null, stakingAddrRegistered: null, stakingAddrLovelace: null, nativeAssetMap: null }
      ]
    })

    const promise = store.queryWalletEntryViaCli(1)
    expect(payloads[0]?.walletIds).toEqual([1])
    store.handleMessage({
      type: 'wallet_query',
      data: {
        requestId: payloads[0].requestId!,
        items: [
          { id: 1, name: 'alpha', type: 'payment', paymentAddr: 'addr1', hasPaymentKeys: true, paymentAddrUtxoCount: 2, paymentAddrLovelace: '25000000', stakingAddr: null, stakingAddrRegistered: false, stakingAddrLovelace: '0', nativeAssetMap: {} }
        ]
      }
    })
    await promise
    expect(store.walletItems[0].paymentAddrLovelace).toBe('25000000')

    // Subsequent unsynced broadcast keeps alpha's manually fetched balance intact
    store.handleMessage({
      type: 'wallet',
      data: [
        { id: 1, name: 'alpha', type: 'payment', paymentAddr: 'addr1', hasPaymentKeys: true, paymentAddrUtxoCount: null, paymentAddrLovelace: null, stakingAddr: null, stakingAddrRegistered: null, stakingAddrLovelace: null, nativeAssetMap: null },
        { id: 2, name: 'beta', type: 'payment', paymentAddr: 'addr2', hasPaymentKeys: true, paymentAddrUtxoCount: null, paymentAddrLovelace: null, stakingAddr: null, stakingAddrRegistered: null, stakingAddrLovelace: null, nativeAssetMap: null }
      ]
    })
    expect(store.walletItems[0].paymentAddrLovelace).toBe('25000000')
    expect(store.walletItems[1].paymentAddrLovelace).toBeNull()

    // Full indexed wallet broadcast replaces all items cleanly
    store.handleMessage({
      type: 'wallet',
      data: [
        { id: 1, name: 'alpha', type: 'payment', paymentAddr: 'addr1', hasPaymentKeys: true, paymentAddrUtxoCount: 2, paymentAddrLovelace: '30000000', stakingAddr: null, stakingAddrRegistered: false, stakingAddrLovelace: '0', nativeAssetMap: {} },
        { id: 2, name: 'beta', type: 'payment', paymentAddr: 'addr2', hasPaymentKeys: true, paymentAddrUtxoCount: 1, paymentAddrLovelace: '10000000', stakingAddr: null, stakingAddrRegistered: false, stakingAddrLovelace: '0', nativeAssetMap: {} }
      ]
    })
    expect(store.walletItems[0].paymentAddrLovelace).toBe('30000000')
    expect(store.walletItems[1].paymentAddrLovelace).toBe('10000000')
    expect(store.walletCliFetchedIds).toEqual([])
  })

  it('tracks leios_activity, leios_live_telemetry, and nodestats leios metrics cleanly', () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()

    store.handleMessage({
      type: 'leios_activity',
      data: {
        networkKey: '164:2026:abc',
        era: 'dijkstra',
        availableEpochs: [12, 11],
        summary: {
          epoch: 12,
          myPools: { announcedEbs: 2, certifiedEbs: 1, uncertifiedEbs: 1, pendingEbs: 0, certRbs: 1, endorsedTxs: 80, directTxs: 10, endorsedBytes: 40960 },
          network: { announcedEbs: 20, certifiedEbs: 18, uncertifiedEbs: 2, pendingEbs: 0, certRbs: 18, endorsedTxs: 1500, directTxs: 120, endorsedBytes: 819200 }
        },
        recent: []
      }
    })
    expect(store.leiosActivity?.era).toBe('dijkstra')
    expect(store.leiosActivity?.summary.myPools.certifiedEbs).toBe(1)

    store.handleMessage({
      type: 'leios_live_telemetry',
      data: {
        nodeId: 7,
        nodeName: 'bp-leios',
        ebsForged: 2,
        certRbsForged: 1,
        votesCast: 14,
        votesSkipped: 3,
        votesSkippedByReason: { NotOnCommittee: 2, Superseded: 1 },
        quorumCertified: 10,
        quorumMissed: 0,
        aggregationFailures: 0,
        dbWarnings: 0,
        recentEvents: []
      }
    })
    expect(store.leiosLiveTelemetryByNode[7]?.votesCast).toBe(14)

    store.saveNodeStats([
      {
        nodeName: 'bp-leios',
        timestamp: 1000,
        blockHeight: 1234,
        peers: 6,
        incomingPeers: 4,
        remainingKESPeriods: 40,
        epoch: 12,
        slotInEpoch: 500,
        epochLength: 432000,
        txsProcessed: 25,
        color: '#38bdf8',
        leios: {
          dbVolatileEbs: 4,
          dbImmutableEbs: 210,
          dbWalBytes: 65536,
          dbWritesAbandoned: 1,
          fetchBodyGoodBytes: 131072
        }
      }
    ])
    expect(store.leiosNodeMetrics['bp-leios']?.dbImmutableEbs).toBe(210)
    expect(store.leiosNodeMetrics['bp-leios']?.fetchBodyGoodBytes).toBe(131072)

    // Disconnect clears all cached Leios telemetry and activity state
    store.disconnectFromServer()
    expect(store.leiosActivity).toBeNull()
    expect(store.leiosEpochActivity).toBeNull()
    expect(store.leiosLiveTelemetryByNode).toEqual({})
    expect(store.leiosNodeMetrics).toEqual({})
  })

  it('clears stale producer liveTelemetry when leios_status returns null, isolates epoch activity by requestId, deduplicates Conway requests, and preserves block leios metadata', () => {
    setActivePinia(createPinia())
    const store = useJorManagerStore()
    store.connected = true
    const sendSpy = vi.spyOn(store, 'sendMessage').mockImplementation(() => {})

    // Seed stale live telemetry for producer 7, then receive leios_status with liveTelemetry: null
    store.leiosLiveTelemetryByNode = {
      7: {
        nodeId: 7,
        nodeName: 'bp-1',
        ebsForged: 1,
        certRbsForged: 1,
        votesCast: 5,
        votesSkipped: 0,
        votesSkippedByReason: {},
        quorumCertified: 1,
        quorumMissed: 0,
        aggregationFailures: 0,
        dbWarnings: 0,
        recentEvents: []
      }
    }
    store.leiosStatusRequest = { requestId: 'req-clear', nodeId: 8, hostId: 1, networkKey: 'net', invalidated: false }
    store.handleMessage({
      type: 'leios_status',
      data: {
        requestId: 'req-clear',
        target: { nodeId: 8, hostId: 1, networkKey: 'net' },
        producerNodeId: 7,
        era: 'dijkstra',
        keys: [],
        readState: { status: 'complete', reasonCode: 'OK', affectedData: [] },
        liveTelemetry: null
      }
    })
    expect(store.leiosLiveTelemetryByNode[7]).toBeUndefined()

    // Option 9B: Epoch-filtered leios_activity updates only matching requestId and never overwrites global leiosActivity
    store.handleMessage({
      type: 'leios_activity',
      data: {
        networkKey: 'net',
        era: 'dijkstra',
        availableEpochs: [12, 11],
        summary: {
          epoch: 12,
          myPools: { announcedEbs: 2, certifiedEbs: 2, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 2, endorsedTxs: 100, directTxs: 5, endorsedBytes: 1000 },
          network: { announcedEbs: 10, certifiedEbs: 10, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 10, endorsedTxs: 500, directTxs: 20, endorsedBytes: 5000 }
        },
        recent: []
      }
    })
    store.requestLeiosEpochActivity(11)
    const sentReqId = store.leiosEpochActivityRequestId
    expect(sentReqId).toBeTruthy()
    expect(sendSpy).toHaveBeenCalledWith('/jormanager/leios/activity', { requestId: sentReqId, epoch: 11 })

    // Response from another tab (wrong requestId) is ignored completely
    store.handleMessage({
      type: 'leios_activity',
      data: {
        requestId: 'other-tab-req',
        requestedEpoch: 9,
        networkKey: 'net',
        era: 'dijkstra',
        summary: {
          epoch: 9,
          myPools: { announcedEbs: 0, certifiedEbs: 0, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 0, endorsedTxs: 0, directTxs: 0, endorsedBytes: 0 },
          network: { announcedEbs: 1, certifiedEbs: 1, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 1, endorsedTxs: 1, directTxs: 0, endorsedBytes: 100 }
        },
        recent: []
      }
    })
    expect(store.leiosEpochActivity).toBeNull()
    expect(store.leiosActivity?.summary.epoch).toBe(12)

    // Matching requestId populates leiosEpochActivity while global leiosActivity stays on epoch 12
    store.handleMessage({
      type: 'leios_activity',
      data: {
        requestId: sentReqId,
        requestedEpoch: 11,
        networkKey: 'net',
        era: 'dijkstra',
        summary: {
          epoch: 11,
          myPools: { announcedEbs: 1, certifiedEbs: 1, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 1, endorsedTxs: 50, directTxs: 2, endorsedBytes: 500 },
          network: { announcedEbs: 5, certifiedEbs: 4, uncertifiedEbs: 1, pendingEbs: 0, certRbs: 4, endorsedTxs: 200, directTxs: 10, endorsedBytes: 2000 }
        },
        recent: []
      }
    })
    expect(store.leiosEpochActivity?.summary.epoch).toBe(11)
    expect(store.leiosActivity?.summary.epoch).toBe(12)

    // Starting a new epoch request clears previous epoch snapshot immediately; error surfaces leiosEpochActivityError
    store.requestLeiosEpochActivity(10)
    expect(store.leiosEpochActivity).toBeNull()
    expect(store.leiosEpochActivityError).toBeNull()
    const errReqId = store.leiosEpochActivityRequestId
    store.handleMessage({
      type: 'leios_activity',
      exception: { requestId: errReqId!, message: 'Leios activity unavailable' }
    })
    expect(store.leiosEpochActivity).toBeNull()
    expect(store.leiosEpochActivityLoading).toBe(false)
    expect(store.leiosEpochActivityError).toBe('Leios activity unavailable')

    // Non-Dijkstra era deduplicates repeated requestLeiosActivity() calls,
    // but a live Dijkstra leios_status or epoch rollover triggers a forced refresh
    sendSpy.mockClear()
    store.leiosActivity = {
      networkKey: 'net',
      era: 'conway',
      summary: {
        epoch: 12,
        myPools: { announcedEbs: 0, certifiedEbs: 0, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 0, endorsedTxs: 0, directTxs: 0, endorsedBytes: 0 },
        network: { announcedEbs: 0, certifiedEbs: 0, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 0, endorsedTxs: 0, directTxs: 0, endorsedBytes: 0 }
      },
      recent: []
    }
    store.requestLeiosActivity()
    expect(sendSpy).not.toHaveBeenCalled()

    store.epoch = 12
    store.saveNodeStats([
      {
        nodeName: 'bp-1',
        isDefault: true,
        timestamp: 2000,
        blockHeight: 1500,
        peers: 4,
        incomingPeers: 2,
        remainingKESPeriods: 40,
        epoch: 13,
        slotInEpoch: 1,
        epochLength: 432000,
        txsProcessed: 1,
        color: '#38bdf8'
      }
    ])
    expect(sendSpy).toHaveBeenCalledWith('/jormanager/leios/activity', expect.objectContaining({ requestId: expect.any(String) }))

    // addBlock preserves existing leios metadata ONLY when hash matches at the same slot
    store.setBlocks([
      {
        slot: 1000,
        epoch: 12,
        status: 'completed',
        hash: 'abcd',
        leios: { announcedEbHash: 'eb1', announcedEbStatus: 'certified', announcedEbTxCount: 12 }
      }
    ])
    store.addBlock({ slot: 1000, epoch: 12, status: 'forged', hash: 'abcd' })
    expect(store.blocks[0].status).toBe('forged')
    expect(store.blocks[0].leios?.announcedEbHash).toBe('eb1')
    expect(store.blocks[0].leios?.announcedEbStatus).toBe('certified')

    // Different block hash at the same slot (reorg / orphan replacement) must NOT inherit old leios metadata
    store.addBlock({ slot: 1000, epoch: 12, status: 'forged', hash: 'ef99' })
    expect(store.blocks[0].hash).toBe('ef99')
    expect(store.blocks[0].leios).toBeUndefined()

    // Dijkstra epoch rollover also triggers a forced /jormanager/leios/activity refresh
    sendSpy.mockClear()
    store.leiosActivity = {
      networkKey: '2:2022:preview',
      era: 'dijkstra',
      currentEpoch: 1529,
      availableEpochs: [1529],
      summary: {
        epoch: 1529,
        myPools: { announcedEbs: 0, certifiedEbs: 0, uncertifiedEbs: 0, pendingEbs: 0, certRbs: 0, endorsedTxs: 0, directTxs: 0, endorsedBytes: 0 },
        network: { announcedEbs: 9, certifiedEbs: 5, uncertifiedEbs: 4, pendingEbs: 0, certRbs: 5, endorsedTxs: 1294, directTxs: 0, endorsedBytes: 1226833 },
        myVotes: { votesCast: 18, distinctEbsVoted: 9, votesSkipped: 0 }
      },
      recent: []
    }
    store.epoch = 1529
    store.saveNodeStats([
      {
        nodeName: 'bp-1',
        isDefault: true,
        timestamp: 3000,
        blockHeight: 1600,
        peers: 4,
        incomingPeers: 2,
        remainingKESPeriods: 40,
        epoch: 1530,
        slotInEpoch: 1,
        epochLength: 86400,
        txsProcessed: 1,
        color: '#38bdf8'
      }
    ])
    expect(sendSpy).toHaveBeenCalledWith('/jormanager/leios/activity', expect.objectContaining({ requestId: expect.any(String) }))
  })
})
