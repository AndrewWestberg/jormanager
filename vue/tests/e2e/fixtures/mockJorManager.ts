import { test as base, expect, type Page, type WebSocketRoute } from '@playwright/test'
import type {
  Block,
  FileOption,
  Host,
  Node,
  NodeStatEvent,
  NodeTopologySnapshot,
  WalletItem
} from '../../../src/types'

export const VALID_SPENDING_PASSWORD = 'correct-horse-battery-staple'

export interface RecordedStompSend {
  destination: string
  headers: Record<string, string>
  rawBody: string
  parsedBody: unknown
}

export interface ParsedStompFrame {
  command: string
  headers: Record<string, string>
  body: string
}

export interface MockJorManagerOptions {
  hosts?: Host[]
  nodes?: Node[]
  blocks?: Block[]
  files?: FileOption[]
  walletItems?: WalletItem[]
  nodeStats?: NodeStatEvent[]
  topologySnapshots?: NodeTopologySnapshot[]
  spendingPassword?: string
  appVersion?: string
  mp?: boolean
  localUser?: string
}

export interface MockJorManagerController {
  readonly sentFrames: RecordedStompSend[]
  readonly pageErrors: Error[]
  pushTopicMessage: (payload: {
    type: string
    data?: unknown
    exception?: { message: string; requestId?: string; target?: string; code?: string }
  }) => void
  waitForSend: (
    destination: string,
    predicate?: (frame: RecordedStompSend) => boolean
  ) => Promise<RecordedStompSend>
  closeActiveWebSocket: () => void
  setState: (patch: Partial<Pick<MockJorManagerOptions, 'topologySnapshots' | 'hosts' | 'nodes'>>) => void
}

function parseSockJsClientPayload(data: string | Buffer): ParsedStompFrame[] {
  const text = typeof data === 'string' ? data : data.toString('utf8')
  let unpacked: unknown
  try {
    unpacked = JSON.parse(text)
  } catch {
    unpacked = [text]
  }
  const rawFrames = Array.isArray(unpacked)
    ? unpacked.filter((item): item is string => typeof item === 'string')
    : []

  return rawFrames.map((raw) => {
    const withoutNull = raw.replace(/\0+$/, '')
    const separatorIdx = withoutNull.indexOf('\n\n')
    const headerBlock = separatorIdx >= 0 ? withoutNull.slice(0, separatorIdx) : withoutNull
    const body = separatorIdx >= 0 ? withoutNull.slice(separatorIdx + 2) : ''
    const lines = headerBlock.split('\n')
    const command = (lines[0] ?? '').trim()
    const headers: Record<string, string> = {}
    for (let i = 1; i < lines.length; i += 1) {
      const line = lines[i] ?? ''
      const colonIdx = line.indexOf(':')
      if (colonIdx > 0) {
        const key = line.slice(0, colonIdx)
        const val = line.slice(colonIdx + 1)
        headers[key] = val
      }
    }
    return { command, headers, body }
  })
}

export function createDefaultMockFixtures(nowMs = Date.now()) {
  const nowSec = Math.floor(nowMs / 1000)
  const kes51DaysSec = nowSec + 51 * 86400
  const kes60DaysSec = nowSec + 60 * 86400

  const hosts: Host[] = [
    {
      id: 1,
      type: 'local',
      hostname: 'core-local',
      sshUser: 'cardano',
      sshPort: 22,
      sshPemPath: '',
      cardanoCliPath: '/usr/local/bin/cardano-cli',
      cardanoNodePath: '/usr/local/bin/cardano-node',
      nodeHomePath: '/opt/cardano/cnode',
      reachable: true,
      osRelease: 'Ubuntu 24.04.2 LTS',
      systemdActive: true,
      systemdVersion: '255',
      passwordlessSudo: true,
      cardanoNodeVersion: '10.6.1',
      cardanoCliVersion: '10.8.0.0',
      nodeHomeExists: true,
      sshLatencyMs: 2,
      lastCheckedAt: nowMs - 8_000,
      preflightError: null
    },
    {
      id: 2,
      type: 'remote',
      hostname: 'relay-eu-1.stakepool.io',
      sshUser: 'ubuntu',
      sshPort: 2222,
      sshPemPath: '/home/cardano/.ssh/id_ed25519',
      cardanoCliPath: '/home/ubuntu/.local/bin/cardano-cli',
      cardanoNodePath: '/home/ubuntu/.local/bin/cardano-node',
      nodeHomePath: '/home/ubuntu/cardano',
      sshFingerprint: 'SHA256:nThbg6kXUpJWGl7E1IGOCspRomTxdCARLviKw6E5SY8',
      sshMismatchFingerprint: null,
      reachable: true,
      osRelease: 'Debian GNU/Linux 12',
      systemdActive: true,
      systemdVersion: '252',
      passwordlessSudo: true,
      cardanoNodeVersion: '10.6.1',
      cardanoCliVersion: '10.8.0.0',
      nodeHomeExists: true,
      sshLatencyMs: 28,
      lastCheckedAt: nowMs - 15_000,
      preflightError: null
    },
    {
      id: 3,
      type: 'remote',
      hostname: 'relay-ap-1.stakepool.io',
      sshUser: 'ubuntu',
      sshPort: 22,
      sshPemPath: '/home/cardano/.ssh/id_ed25519',
      cardanoCliPath: '/home/ubuntu/.local/bin/cardano-cli',
      cardanoNodePath: '/home/ubuntu/.local/bin/cardano-node',
      nodeHomePath: '/home/ubuntu/cardano',
      sshFingerprint: 'SHA256:oldTrustedKeyFingerprint1111111111111111111',
      sshMismatchFingerprint: 'SHA256:newUntrustedKeyFingerprint99999999999999999',
      reachable: false,
      osRelease: null,
      systemdActive: null,
      systemdVersion: null,
      passwordlessSudo: null,
      cardanoNodeVersion: null,
      cardanoCliVersion: null,
      nodeHomeExists: null,
      sshLatencyMs: null,
      lastCheckedAt: nowMs - 45_000,
      preflightError: 'SSH host key mismatch'
    }
  ]

  const nodes: Node[] = [
    {
      id: 101,
      name: 'tickr-core-1',
      hostId: 1,
      color: '#38bdf8',
      type: 'core',
      poolId: '00112233445566778899aabbccddeeff00112233445566778899aabb',
      isDefault: true,
      isDeleted: false,
      kesExpireTimeSec: kes51DaysSec,
      kesPendingRestart: false,
      registrationFeesAccountId: 1,
      ownerStakingAccountId: 2,
      rewardsStakingAccountId: 2,
      poolPledge: 250_000_000_000,
      poolCost: 340_000_000,
      poolMargin: 0.025,
      relays: [{ addr: 'relay-eu-1.stakepool.io', port: 3001 }]
    },
    {
      id: 102,
      name: 'tickr-pool-2',
      hostId: 1,
      parentId: 101,
      color: '#10b981',
      type: 'pool',
      poolId: 'ffeeddccbbaa99887766554433221100ffeeddccbbaa998877665544',
      isDefault: false,
      isDeleted: false,
      kesExpireTimeSec: kes60DaysSec,
      kesPendingRestart: false,
      registrationFeesAccountId: 1,
      ownerStakingAccountId: 2,
      rewardsStakingAccountId: 2,
      poolPledge: 100_000_000_000,
      poolCost: 340_000_000,
      poolMargin: 0.015,
      relays: [{ addr: 'relay-eu-1.stakepool.io', port: 3001 }]
    },
    {
      id: 103,
      name: 'tickr-relay-1',
      hostId: 2,
      color: '#f59e0b',
      type: 'relay',
      poolId: null,
      isDefault: false,
      isDeleted: false,
      kesExpireTimeSec: -1,
      kesPendingRestart: false
    }
  ]

  const nodeStats: NodeStatEvent[] = [
    {
      nodeName: 'tickr-core-1',
      timestamp: nowMs,
      blockHeight: 11_420_855,
      peers: 8,
      incomingPeers: 4,
      remainingKESPeriods: 34,
      epoch: 524,
      slotInEpoch: 216_000,
      epochLength: 432_000,
      txsProcessed: 184_210,
      color: '#38bdf8',
      isDefault: true
    },
    {
      nodeName: 'tickr-relay-1',
      timestamp: nowMs,
      blockHeight: 11_420_855,
      peers: 16,
      incomingPeers: 14,
      remainingKESPeriods: null,
      epoch: 524,
      slotInEpoch: 216_000,
      epochLength: 432_000,
      txsProcessed: 295_440,
      color: '#f59e0b',
      isDefault: false
    }
  ]

  const blocks: Block[] = [
    {
      id: 1,
      at: '2026-12-02 14:12:00 UTC',
      pool: 'tickr-core-1',
      host: 'core-local',
      slot: 141_210_100,
      epoch: 524,
      slotInEpoch: 198_100,
      hash: '89abcdef0123456789abcdef0123456789abcdef0123456789abcdef01234567',
      status: 'completed'
    },
    {
      id: 2,
      at: '2026-12-02 14:35:00 UTC',
      pool: 'tickr-core-1',
      host: 'core-local',
      slot: 141_220_500,
      epoch: 524,
      slotInEpoch: 208_500,
      hash: 'fedcba9876543210fedcba9876543210fedcba9876543210fedcba9876543210',
      status: 'forged'
    },
    {
      id: 3,
      at: '2026-12-02 16:10:00 UTC',
      pool: 'tickr-pool-2',
      host: 'core-local',
      slot: 141_250_900,
      epoch: 524,
      slotInEpoch: 238_900,
      hash: '',
      status: 'pending'
    }
  ]

  const files: FileOption[] = [
    { value: 1, text: 'mainnet-byron-genesis.json' },
    { value: 2, text: 'mainnet-shelley-genesis.json' },
    { value: 3, text: 'mainnet-alonzo-genesis.json' },
    { value: 4, text: 'mainnet-conway-genesis.json' },
    { value: 5, text: 'mainnet-config.json' },
    { value: 6, text: 'mainnet-topology.json' }
  ]

  const walletItems: WalletItem[] = [
    {
      id: 1,
      name: 'pool_fees',
      type: 'payment',
      paymentAddr:
        'addr1vx9k2m7q0w3e4r5t6y7u8i9o0p2a3s4d5f6g7h8j9k0l2z3x4c5v6',
      hasPaymentKeys: true,
      paymentAddrUtxoCount: 4,
      paymentAddrLovelace: '125500000',
      stakingAddr: null,
      stakingAddrRegistered: null,
      stakingAddrLovelace: '0',
      nativeAssetMap: {
        'a0028f350aaabe0545fdcb56b039bfb08e4bb4d8c4d7c3c7d481c235.484f534b59':
          '1000000'
      }
    },
    {
      id: 2,
      name: 'tickr_owner',
      type: 'stake',
      paymentAddr:
        'addr1qx8n5p3l9k7j6h5g4f3d2s0a9p8o7i6u5y4t3r2e0w9q8m7n6v5c4x3z2y8w7v6u5t4r3e2w0q9p8o7i6u5y4t3r2e0w9q8m7n6',
      hasPaymentKeys: true,
      paymentAddrUtxoCount: 1,
      paymentAddrLovelace: '250000000000',
      stakingAddr:
        'stake1ux9k2m7q0w3e4r5t6y7u8i9o0p2a3s4d5f6g7h8j9k0l2z3x4c5v6',
      stakingAddrRegistered: true,
      stakingAddrLovelace: '42750000',
      nativeAssetMap: {}
    }
  ]

  const topologySnapshots: NodeTopologySnapshot[] = [
    {
      nodeId: 101,
      nodeName: 'tickr-core-1',
      nodeType: 'core',
      hostId: 1,
      hostname: 'core-local',
      listen: '0.0.0.0',
      port: 3001,
      color: '#38bdf8',
      source: 'remote',
      error: null,
      remoteTopologyJson: JSON.stringify(
        {
          bootstrapPeers: null,
          localRoots: [
            {
              accessPoints: [{ address: 'relay-eu-1.stakepool.io', port: 3001 }],
              advertise: false,
              valency: 1,
              warmValency: 1,
              hotValency: 1,
              trustable: true
            }
          ],
          publicRoots: [],
          useLedgerAfterSlot: -1,
          peerSnapshotFile: '/opt/cardano/cnode/peer-snapshot.json'
        },
        null,
        2
      ),
      dbTopologyJson: null,
      configPeerSharing: false,
      peerSnapshotPresent: true,
      peerSnapshotFile: '/opt/cardano/cnode/peer-snapshot.json',
      dbHashMismatch: false,
      dirty: false,
      childPools: [
        {
          id: 102,
          name: 'tickr-pool-2',
          poolId: 'ffeeddccbbaa99887766554433221100ffeeddccbbaa998877665544',
          relays: [{ addr: 'relay-eu-1.stakepool.io', port: 3001 }]
        }
      ],
      relayDrift: []
    },
    {
      nodeId: 103,
      nodeName: 'tickr-relay-1',
      nodeType: 'relay',
      hostId: 2,
      hostname: 'relay-eu-1.stakepool.io',
      listen: '0.0.0.0',
      port: 3001,
      color: '#f59e0b',
      source: 'remote',
      error: null,
      remoteTopologyJson: JSON.stringify(
        {
          bootstrapPeers: null,
          localRoots: [
            {
              accessPoints: [{ address: 'core-local', port: 3001 }],
              advertise: false,
              valency: 1
            }
          ],
          publicRoots: [
            {
              accessPoints: [{ address: 'backbone.cardano.iog.io', port: 3001 }],
              advertise: false,
              valency: 2
            }
          ],
          useLedgerAfterSlot: 128908821,
          peerSnapshotFile: '/home/ubuntu/cardano/peer-snapshot.json'
        },
        null,
        2
      ),
      dbTopologyJson: null,
      configPeerSharing: true,
      peerSnapshotPresent: true,
      peerSnapshotFile: '/home/ubuntu/cardano/peer-snapshot.json',
      dbHashMismatch: false,
      dirty: false,
      childPools: [],
      relayDrift: []
    }
  ]

  return {
    hosts,
    nodes,
    nodeStats,
    blocks,
    files,
    walletItems,
    topologySnapshots
  }
}

export async function installMockJorManager(
  page: Page,
  options: MockJorManagerOptions = {}
): Promise<MockJorManagerController> {
  const defaults = createDefaultMockFixtures()
  const state = {
    hosts: structuredClone(options.hosts ?? defaults.hosts),
    nodes: structuredClone(options.nodes ?? defaults.nodes),
    blocks: structuredClone(options.blocks ?? defaults.blocks),
    files: structuredClone(options.files ?? defaults.files),
    walletItems: structuredClone(options.walletItems ?? defaults.walletItems),
    nodeStats: structuredClone(options.nodeStats ?? defaults.nodeStats),
    topologySnapshots: structuredClone(options.topologySnapshots ?? defaults.topologySnapshots),
    spendingPassword: options.spendingPassword ?? VALID_SPENDING_PASSWORD,
    appVersion: options.appVersion ?? '11.4.0',
    mp: options.mp ?? true,
    localUser: options.localUser ?? 'cardano',
    nextHostId: 10,
    nextWalletId: 10
  }

  const pageErrors: Error[] = []
  page.on('pageerror', (err) => {
    pageErrors.push(err)
  })

  const sentFrames: RecordedStompSend[] = []
  const sendListeners = new Set<(frame: RecordedStompSend) => void>()

  let activeWs: WebSocketRoute | null = null
  let activeSubscriptionId = 'sub-0'
  let messageSeq = 0

  const pushTopicMessage: MockJorManagerController['pushTopicMessage'] = (payload) => {
    if (!activeWs) return
    const serialized = JSON.stringify(payload)
    const stompMessage =
      `MESSAGE\n` +
      `destination:/topic/messages\n` +
      `subscription:${activeSubscriptionId}\n` +
      `message-id:msg-${++messageSeq}\n` +
      `content-type:application/json\n\n` +
      `${serialized}\0`
    activeWs.send(`a${JSON.stringify([stompMessage])}`)
  }

  await page.route('**/jormanager-websocket/info**', async (route) => {
    await route.fulfill({
      status: 200,
      contentType: 'application/json',
      headers: {
        'Access-Control-Allow-Origin': '*',
        'Access-Control-Allow-Credentials': 'true'
      },
      body: JSON.stringify({
        websocket: true,
        origins: ['*:*'],
        cookie_needed: false,
        entropy: 987654321
      })
    })
  })

  await page.route('**/jormanager_backup.tar.age**', async (route) => {
    const request = route.request()
    if (request.method() !== 'POST') {
      await route.fulfill({ status: 405, body: 'Method Not Allowed' })
      return
    }
    let bodyPassword = ''
    try {
      const parsed = JSON.parse(request.postData() || '{}') as { spendingPassword?: unknown }
      if (typeof parsed.spendingPassword === 'string') {
        bodyPassword = parsed.spendingPassword
      }
    } catch {
      bodyPassword = ''
    }

    if (bodyPassword === '__simulate_500__') {
      await route.fulfill({
        status: 500,
        contentType: 'application/json',
        body: JSON.stringify({
          code: 'BACKUP_FAILED',
          message: 'Failed to generate key backup archive.'
        })
      })
      return
    }

    if (bodyPassword !== state.spendingPassword) {
      await route.fulfill({
        status: 401,
        contentType: 'application/json',
        body: JSON.stringify({
          code: 'INVALID_PASSWORD',
          message: 'Invalid spending password!'
        })
      })
      return
    }

    await route.fulfill({
      status: 200,
      contentType: 'application/octet-stream',
      headers: {
        'Content-Disposition': 'attachment; filename="jormanager_backup.tar.age"',
        'Cache-Control': 'no-store'
      },
      body: 'age-encryption.org/v1\n-> scrypt LZquhzcNWDEc0VnXnKDz2g 18\n+kMrmaPKuEJcWzqjJ8E8He9P0LFVmXHhJNgGg0JeMEA\n--- lcwFFkHKnYRs6+4RnWYu/+JjpwFKojnhN2XrVHYwDSI\nmock-encrypted-tar-payload'
    })
  })

  await page.routeWebSocket('**/jormanager-websocket/**/websocket', (ws) => {
    activeWs = ws

    ws.onMessage((rawMessage) => {
      const frames = parseSockJsClientPayload(rawMessage)
      for (const frame of frames) {
        if (frame.command === 'CONNECT' || frame.command === 'STOMP') {
          const connectedFrame = 'CONNECTED\nversion:1.2\nheart-beat:0,0\n\n\0'
          ws.send(`a${JSON.stringify([connectedFrame])}`)
          continue
        }

        if (frame.command === 'SUBSCRIBE') {
          if (frame.headers.id) {
            activeSubscriptionId = frame.headers.id
          }
          continue
        }

        if (frame.command === 'DISCONNECT') {
          const receipt = frame.headers.receipt
          if (receipt) {
            ws.send(`a${JSON.stringify([`RECEIPT\nreceipt-id:${receipt}\n\n\0`])}`)
          }
          continue
        }

        if (frame.command === 'SEND') {
          const destination = frame.headers.destination ?? ''
          let parsedBody: unknown = undefined
          if (frame.body.length > 0) {
            try {
              parsedBody = JSON.parse(frame.body)
            } catch {
              parsedBody = frame.body
            }
          }
          const recorded: RecordedStompSend = {
            destination,
            headers: frame.headers,
            rawBody: frame.body,
            parsedBody
          }
          sentFrames.push(recorded)
          for (const listener of sendListeners) {
            listener(recorded)
          }

          handleStompSend(destination, parsedBody, pushTopicMessage, state)
        }
      }
    })

    // Send SockJS open frame after registering onMessage handler
    ws.send('o')
  })

  return {
    sentFrames,
    pageErrors,
    pushTopicMessage,
    waitForSend(destination, predicate) {
      const existing = sentFrames.find(
        (f) => f.destination === destination && (!predicate || predicate(f))
      )
      if (existing) {
        return Promise.resolve(existing)
      }
      return new Promise<RecordedStompSend>((resolve) => {
        const listener = (frame: RecordedStompSend) => {
          if (frame.destination === destination && (!predicate || predicate(frame))) {
            sendListeners.delete(listener)
            resolve(frame)
          }
        }
        sendListeners.add(listener)
      })
    },
    closeActiveWebSocket() {
      if (activeWs) {
        activeWs.close()
        activeWs = null
      }
    },
    setState(patch) {
      if (patch.topologySnapshots) {
        state.topologySnapshots = structuredClone(patch.topologySnapshots)
      }
      if (patch.hosts) {
        state.hosts = structuredClone(patch.hosts)
      }
      if (patch.nodes) {
        state.nodes = structuredClone(patch.nodes)
      }
    }
  }
}

function handleStompSend(
  destination: string,
  body: unknown,
  push: MockJorManagerController['pushTopicMessage'],
  state: {
    hosts: Host[]
    nodes: Node[]
    blocks: Block[]
    files: FileOption[]
    walletItems: WalletItem[]
    nodeStats: NodeStatEvent[]
    topologySnapshots: NodeTopologySnapshot[]
    spendingPassword: string
    appVersion: string
    mp: boolean
    localUser: string
    nextHostId: number
    nextWalletId: number
  }
) {
  const payload = body && typeof body === 'object' ? (body as Record<string, unknown>) : {}

  switch (destination) {
    case '/jormanager/version':
      push({
        type: 'version',
        data: {
          version: state.appVersion,
          mp: state.mp,
          minUTxOValue: 1_000_000,
          localUser: state.localUser
        }
      })
      break

    case '/jormanager/hosts':
      push({ type: 'hosts', data: state.hosts })
      break

    case '/jormanager/host/defaults':
      push({ type: 'host_defaults', data: { localUser: state.localUser } })
      break

    case '/jormanager/nodes':
      push({ type: 'nodes', data: state.nodes })
      if (state.nodeStats.length > 0) {
        push({ type: 'nodestats', data: state.nodeStats })
      }
      break

    case '/jormanager/blocks':
      push({ type: 'blocks', data: state.blocks })
      break

    case '/jormanager/file_options':
      push({ type: 'file_options', data: state.files })
      break

    case '/jormanager/wallet':
      push({ type: 'wallet', data: state.walletItems })
      break

    case '/jormanager/addhost': {
      const incoming = payload as unknown as Host
      if (incoming.id != null) {
        state.hosts = state.hosts.map((h) =>
          h.id === incoming.id ? { ...h, ...incoming } : h
        )
      } else {
        const created: Host = {
          ...incoming,
          id: state.nextHostId++,
          reachable: true,
          osRelease: 'Ubuntu 24.04.2 LTS',
          systemdActive: true,
          systemdVersion: '255',
          passwordlessSudo: true,
          cardanoNodeVersion: '10.6.1',
          cardanoCliVersion: '10.8.0.0',
          nodeHomeExists: true,
          sshLatencyMs: 19,
          lastCheckedAt: Date.now(),
          preflightError: null
        }
        state.hosts = [...state.hosts, created]
      }
      push({
        type: 'addhost',
        data: `Host ${incoming.hostname} saved.`
      })
      break
    }

    case '/jormanager/host/preflight': {
      const requestId = String(payload.requestId ?? '')
      const hostId = typeof payload.hostId === 'number' ? payload.hostId : null
      push({
        type: 'host_preflight',
        data: {
          requestId,
          hostId,
          checkedCount: hostId != null ? 1 : state.hosts.length,
          skippedCount: 0,
          message: 'Host preflight checks passed.'
        }
      })
      break
    }

    case '/jormanager/host/fingerprint': {
      const requestId = String(payload.requestId ?? '')
      const hostId = Number(payload.hostId)
      const action = String(payload.action ?? 'accept') as 'reset' | 'accept' | 'update'
      const password = String(payload.spendingPassword ?? '')
      if (password !== state.spendingPassword) {
        push({
          type: 'host_fingerprint_updated',
          exception: {
            requestId,
            code: 'INVALID_PASSWORD',
            message: 'Invalid spending password'
          }
        })
        break
      }
      const nextFp =
        action === 'reset'
          ? null
          : typeof payload.fingerprint === 'string'
            ? payload.fingerprint
            : 'SHA256:acceptedKeyFingerprint12345678901234567890123'
      state.hosts = state.hosts.map((h) =>
        h.id === hostId
          ? {
              ...h,
              sshFingerprint: nextFp,
              sshMismatchFingerprint: null,
              reachable: true,
              preflightError: null
            }
          : h
      )
      push({
        type: 'host_fingerprint_updated',
        data: {
          requestId,
          hostId,
          action,
          sshFingerprint: nextFp,
          message: 'SSH host key fingerprint updated.'
        }
      })
      break
    }

    case '/jormanager/leaderlogs': {
      const password = String(payload.spendingPassword ?? '')
      if (password !== state.spendingPassword) {
        push({
          type: 'leaderlogs',
          exception: {
            code: 'INVALID_PASSWORD',
            message: 'Invalid spending password'
          }
        })
        break
      }
      push({
        type: 'leaderlogs',
        data: `Scheduled ${String(payload.requestType ?? 'currentEpoch')} leader logs.`
      })
      break
    }

    case '/jormanager/updatenodecolor': {
      const id = Number(payload.id)
      const color = String(payload.color ?? '#10b981')
      state.nodes = state.nodes.map((n) => (n.id === id ? { ...n, color } : n))
      push({ type: 'updatenodecolor', data: `Updated node #${id} color.` })
      push({ type: 'nodes', data: state.nodes })
      break
    }

    case '/jormanager/createwalletentry': {
      const password = String(payload.spendingPassword ?? '')
      if (password !== state.spendingPassword) {
        push({
          type: 'createwalletentry',
          exception: {
            code: 'INVALID_PASSWORD',
            message: 'Invalid spending password'
          }
        })
        break
      }
      const name = String(payload.name ?? 'new_wallet')
      const entryType = String(payload.type ?? 'payment')
      const created: WalletItem = {
        id: state.nextWalletId++,
        name,
        type: entryType,
        paymentAddr:
          typeof payload.paymentAddr === 'string' && payload.paymentAddr.length > 0
            ? payload.paymentAddr
            : 'addr1v9newgeneratedwalletaddress00000000000000000000000000000',
        hasPaymentKeys: entryType !== 'address',
        paymentAddrUtxoCount: 0,
        paymentAddrLovelace: '0',
        stakingAddr: null,
        stakingAddrRegistered: null,
        stakingAddrLovelace: '0',
        nativeAssetMap: {}
      }
      state.walletItems = [...state.walletItems, created]
      push({
        type: 'createwalletentry',
        data: `Wallet entry ${name} created.`
      })
      break
    }

    case '/jormanager/calculatefee': {
      const uuid = String(payload.uuid ?? '')
      const selectionMode = payload.selectionMode === 'DEFRAGMENT' ? 'DEFRAGMENT' : 'STANDARD'
      push({
        type: 'calculatefee',
        data: {
          uuid,
          txFee: '178521',
          tokenFees: [],
          tokenKeepFee: '0',
          tokenLocked: '1344798',
          selectionMode,
          inputCount: 4,
          outputCount: selectionMode === 'DEFRAGMENT' ? 2 : 2,
          estimatedTxSize: 436
        }
      })
      break
    }

    case '/jormanager/topology': {
      const requestId = String(payload.requestId ?? '')
      const nodeId = typeof payload.nodeId === 'number' ? payload.nodeId : null
      const nodes =
        nodeId != null
          ? state.topologySnapshots.filter((s) => s.nodeId === nodeId)
          : state.topologySnapshots
      push({
        type: 'topology_snapshot',
        data: { requestId, nodes }
      })
      break
    }

    case '/jormanager/topology/save': {
      const requestId = String(payload.requestId ?? '')
      const nodeId = Number(payload.nodeId)
      const topologyJson = String(payload.topologyJson ?? '')
      const password = String(payload.spendingPassword ?? '')
      if (password !== state.spendingPassword) {
        push({
          type: 'topology_saved',
          exception: {
            requestId,
            code: 'INVALID_PASSWORD',
            message: 'Invalid spending password'
          }
        })
        break
      }
      state.topologySnapshots = state.topologySnapshots.map((snap) =>
        snap.nodeId === nodeId
          ? {
              ...snap,
              source: 'remote',
              remoteTopologyJson: topologyJson,
              dbTopologyJson: topologyJson,
              dbHashMismatch: false,
              dirty: true
            }
          : snap
      )
      state.nodes = state.nodes.map((n) =>
        n.id === nodeId ? { ...n, topologyPendingReload: true } : n
      )
      push({
        type: 'topology_saved',
        data: {
          requestId,
          nodeId,
          topologyFileId: 900 + nodeId,
          topologyJson,
          dirty: true,
          message: 'Saved topology.json and marked node Dirty for SIGHUP.'
        }
      })
      push({ type: 'nodes', data: state.nodes })
      break
    }

    case '/jormanager/topology/public-alias': {
      const requestId = String(payload.requestId ?? '')
      const nodeId = Number(payload.nodeId)
      const publicAddress =
        typeof payload.publicAddress === 'string' && payload.publicAddress.trim()
          ? payload.publicAddress.trim()
          : null
      const publicPort =
        publicAddress && typeof payload.publicPort === 'number' ? payload.publicPort : null
      const targetSnap = state.topologySnapshots.find((s) => s.nodeId === nodeId)
      const effectivePort = publicPort ?? targetSnap?.port ?? 0

      state.topologySnapshots = state.topologySnapshots.map((snap) => {
        if (snap.nodeId === nodeId) {
          return { ...snap, publicAddress, publicPort }
        }
        if (snap.nodeType === 'core' && publicAddress) {
          return {
            ...snap,
            relayDrift: snap.relayDrift.filter(
              (d) =>
                !(
                  d.addr.toLowerCase() === publicAddress.toLowerCase() &&
                  (d.port === 0 || d.port === effectivePort)
                )
            )
          }
        }
        return snap
      })

      push({
        type: 'topology_public_alias_updated',
        data: {
          requestId,
          nodeId,
          publicAddress,
          publicPort,
          message: publicAddress
            ? `Mapped ${targetSnap?.nodeName ?? nodeId} to ${publicAddress}:${effectivePort}.`
            : `Cleared public alias for ${targetSnap?.nodeName ?? nodeId}.`
        }
      })
      push({ type: 'nodes', data: state.nodes })
      break
    }

    case '/jormanager/topology/apply': {
      const requestId = String(payload.requestId ?? '')
      const password = String(payload.spendingPassword ?? '')
      if (password !== state.spendingPassword) {
        push({
          type: 'topology_applied',
          exception: {
            requestId,
            code: 'INVALID_PASSWORD',
            message: 'Invalid spending password'
          }
        })
        break
      }
      const requestedIds = Array.isArray(payload.nodeIds)
        ? payload.nodeIds.map((id) => Number(id))
        : state.topologySnapshots.filter((s) => s.dirty).map((s) => s.nodeId)
      const results = state.topologySnapshots
        .filter((s) => requestedIds.includes(s.nodeId))
        .map((s) => ({
          nodeId: s.nodeId,
          nodeName: s.nodeName,
          reloaded: true,
          pid: 42000 + s.nodeId,
          error: null
        }))
      state.topologySnapshots = state.topologySnapshots.map((snap) =>
        requestedIds.includes(snap.nodeId) ? { ...snap, dirty: false } : snap
      )
      state.nodes = state.nodes.map((n) =>
        requestedIds.includes(n.id) ? { ...n, topologyPendingReload: false } : n
      )
      push({
        type: 'topology_applied',
        data: {
          requestId,
          results,
          message: `Sent SIGHUP to ${results.length} node(s).`
        }
      })
      push({ type: 'nodes', data: state.nodes })
      break
    }

    case '/jormanager/node/config/inspect': {
      const requestId = String(payload.requestId ?? '')
      const nodeId = Number(payload.nodeId)
      const targetNode = state.nodes.find((n) => n.id === nodeId) ?? state.nodes[0]
      const host = state.hosts.find((h) => h.id === targetNode?.hostId) ?? state.hosts[0]
      const proposedV5 = JSON.stringify(
        {
          $schema: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
          Version: 5,
          MinNodeVersion: '12.0.0',
          Configuration: {
            Consensus: { ConsensusMode: 'PraosMode', PreparedForging: true },
            Network: {
              PeerSharing: targetNode?.type === 'relay',
              MaxConcurrencyDeadline: targetNode?.type === 'relay' ? 4 : 2
            },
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
                '': {
                  backends: ['Stdout MachineFormat', 'Forwarder', 'PrometheusSimple suffix 127.0.0.1 12798'],
                  severity: 'Notice'
                },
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
      const sampleV5SchemaJson = JSON.stringify({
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
                  MaxConcurrencyDeadline: { type: 'integer', default: 1, minimum: 0 },
                  MaxConcurrencyBulkSync: { type: 'integer', default: 1, minimum: 0 },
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
                              NumOfDiskSnapshots: { type: 'integer', minimum: 0 },
                              MinDelay: { type: 'integer', minimum: 0 },
                              MaxDelay: { type: 'integer', minimum: 0 },
                              Offset: { type: 'integer', minimum: 0 },
                              RateLimit: { type: 'integer', minimum: 0 }
                            }
                          }
                        ]
                      }
                    }
                  }
                }
              },
              HermodTracing: {
                anyOf: [
                  { type: 'string', format: 'path' },
                  { type: 'object', additionalProperties: {} }
                ]
              },
              Protocol: {
                type: 'object',
                required: ['ByronGenesisFile'],
                properties: {
                  ByronGenesisFile: { type: 'string', format: 'path' },
                  RequiresNetworkMagic: { type: 'string', enum: ['RequiresNoMagic', 'RequiresMagic'], default: 'RequiresNoMagic' },
                  StartAsNonProducingNode: { type: 'boolean', default: false }
                }
              }
            }
          }
        }
      })
      push({
        type: 'node_config_inspect',
        data: {
          requestId,
          nodeId,
          nodeName: targetNode?.name ?? `node-${nodeId}`,
          nodeType: targetNode?.type ?? 'relay',
          hostId: host?.id ?? 1,
          hostname: host?.hostname ?? 'localhost',
          hostCardanoNodeVersion: '12.0.1',
          promPort: 12798,
          prometheusListen: '127.0.0.1',
          tracingEnabled: true,
          configPendingRestart: Boolean(targetNode?.configPendingRestart),
          rawJson: JSON.stringify({ Protocol: 'Cardano', ConsensusMode: 'PraosMode', CustomLegacyFlag: true }, null, 2) + '\n',
          sha256: 'deadbeef',
          format: 'LEGACY_FLAT',
          schemaUrl: null,
          schemaVersion: null,
          schemaJson: null,
          minNodeVersion: '10.7.0',
          detectedNetwork: 'preview',
          upgradeAvailable: true,
          upgradeReasons: ['Legacy flat config format → Schema v5', 'Deploys missing companion file dijkstra-genesis.json'],
          upstreamCatalogFileId: 901,
          upstreamCatalogFileName: 'preview-config.json',
          upstreamSchemaUrl: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
          upstreamSchemaVersion: 5,
          upstreamMinNodeVersion: '12.0.0',
          validationValid: false,
          validationSchemaFetchFailed: false,
          validationIssues: [],
          migrationPlan: {
            proposedJson: proposedV5,
            targetCatalogFileId: 901,
            targetCatalogFileName: 'preview-config.json',
            targetSchemaUrl: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
            targetSchemaVersion: 5,
            targetMinNodeVersion: '12.0.0',
            targetSchemaJson: sampleV5SchemaJson,
            managedSettings: [
              {
                id: 'managed-peersharing',
                sourcePath: '/PeerSharing',
                targetPath: '/Configuration/Network/PeerSharing',
                newValue: String(targetNode?.type === 'relay'),
                description: 'Preserved PeerSharing'
              }
            ],
            preservedCustomizations: [
              {
                id: 'preserved-consensus',
                sourcePath: '/ConsensusMode',
                targetPath: '/Configuration/Consensus/ConsensusMode',
                oldValue: 'PraosMode',
                newValue: 'PraosMode',
                description: 'Preserved ConsensusMode'
              }
            ],
            upstreamUpdates: [
              {
                id: 'upstream-min',
                sourcePath: '/MinNodeVersion',
                targetPath: '/MinNodeVersion',
                oldValue: '10.7.0',
                newValue: '12.0.0',
                description: 'Updated MinNodeVersion'
              }
            ],
            droppedObsoleteKeys: [
              {
                id: 'dropped-Protocol',
                sourcePath: '/Protocol',
                oldValue: '"Cardano"',
                description: 'Implicitly Cardano in schema'
              }
            ],
            unresolvedItems: [
              {
                id: 'unresolved-CustomLegacyFlag',
                sourcePath: '/CustomLegacyFlag',
                valueJson: 'true',
                reason: "Unmapped legacy setting 'CustomLegacyFlag' requires operator decision",
                suggestedTargetPaths: ['/Configuration/Network/CustomLegacyFlag']
              }
            ],
            companionFiles: [
              {
                filename: 'dijkstra-genesis.json',
                catalogFileId: 902,
                catalogFileName: 'preview-dijkstra-genesis.json',
                expectedHash: 'f1d98b8cc0e1f7bbd628c5cb5f7accf8f3c6496027d4d71e5d85374cbdd15ee3',
                currentHash: null,
                status: 'WILL_DEPLOY'
              }
            ]
          }
        }
      })
      break
    }

    case '/jormanager/node/config/validate': {
      const requestId = String(payload.requestId ?? '')
      const nodeId = Number(payload.nodeId)
      push({
        type: 'node_config_validate',
        data: {
          requestId,
          nodeId,
          valid: true,
          schemaUrl: 'https://raw.githubusercontent.com/IntersectMBO/cardano-config/v5/schemas/config.schema.json',
          schemaFetchFailed: false,
          issues: []
        }
      })
      break
    }

    case '/jormanager/node/config/apply': {
      const requestId = String(payload.requestId ?? '')
      const nodeId = Number(payload.nodeId)
      const password = String(payload.spendingPassword ?? '')
      if (password !== state.spendingPassword) {
        push({
          type: 'node_config_apply',
          exception: {
            requestId,
            code: 'INVALID_PASSWORD',
            message: 'Invalid spending password!'
          }
        })
        break
      }
      state.nodes = state.nodes.map((n) =>
        n.id === nodeId ? { ...n, configPendingRestart: true } : n
      )
      push({ type: 'nodes', data: state.nodes })
      push({
        type: 'node_config_apply',
        data: {
          requestId,
          nodeId,
          backupPath: '/opt/cardano/config.json.bak.20261231-220000',
          deployedCompanionFiles: ['dijkstra-genesis.json'],
          newSha256: 'cafebabe',
          configPendingRestart: true,
          message: 'config.json saved atomically.'
        }
      })
      break
    }

    default:
      break
  }
}

export const test = base.extend<{ jormanager: MockJorManagerController }>({
  jormanager: async ({ page }, use) => {
    const controller = await installMockJorManager(page)
    await use(controller)
    expect(
      controller.pageErrors,
      `Expected zero uncaught pageerror exceptions, got: ${controller.pageErrors.map((e) => e.message).join('; ')}`
    ).toEqual([])
  }
})

export { expect }
