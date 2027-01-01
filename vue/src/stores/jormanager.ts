import { defineStore } from 'pinia'
import SockJS from 'sockjs-client'
import Stomp, { type Client as StompClient, type Message, type Subscription } from 'webstomp-client'
import { generateUUID, lovelaceToAda } from '@/utils/filters'
import JSONBIG from 'json-bigint'
import type {
  ConnectionState,
  Host,
  HostDefaultsData,
  HostDeleteResult,
  HostKeyMismatchAlert,
  HostFingerprintResult,
  HostPreflightResult,
  Node,
  DisplayNode,
  Block,
  FileOption,
  WalletItem,
  SeriesDataPoint,
  KESSeries,
  NodeStatEvent,
  Toast,
  AppVersionData,
  ChainReadState,
  NodeIndexStatus,
  LedgerReplayCoverage,
  TransactionResult,
  SelectionMode,
  TxFeeData,
  NodeTopologySnapshot,
  TopologySnapshotResponse,
  TopologySaveResult,
  TopologyApplyResult,
  TopologyUpdatePublicAliasResult,
  NodeConfigInspectResponse,
  NodeConfigValidateResponse,
  NodeConfigApplyResponse,
  LeiosActivitySnapshot,
  LeiosNodeLiveTelemetry,
  NodeLeiosStats
} from '@/types'

const exactJson = JSONBIG({ storeAsString: true })

const BACKOFF_BASE_MS = 1000
const BACKOFF_MAX_MS = 30000
const BACKOFF_JITTER_RATIO = 0.2

const READ_QUERY_ENDPOINTS = new Set([
  '/jormanager/version',
  '/jormanager/hosts',
  '/jormanager/host/defaults',
  '/jormanager/nodes',
  '/jormanager/blocks',
  '/jormanager/file_options',
  '/jormanager/wallet',
  '/jormanager/wallet/query',
  '/jormanager/getmetadata',
  '/jormanager/chainstatus',
  '/jormanager/node/chainstatus',
  '/jormanager/leios/status',
  '/jormanager/leios/activity',
  '/jormanager/calculatefee',
  '/jormanager/topology',
  '/jormanager/node/config/inspect',
  '/jormanager/node/config/validate'
])

interface RawSocketLike {
  readyState?: number
  onopen?: ((...args: unknown[]) => void) | null
  onmessage?: ((...args: unknown[]) => void) | null
  onclose?: ((...args: unknown[]) => void) | null
  onerror?: ((...args: unknown[]) => void) | null
  close?: () => void
}

interface InternalStompClient extends StompClient {
  ws?: RawSocketLike
  subscriptions?: Record<string, unknown>
  _cleanUp?: () => void
}

interface ConnectionRuntime {
  retryTimer: number | null
  subscription: Subscription | null
  activeClient: StompClient | null
  activeSocket: RawSocketLike | null
}

const connectionRuntimes = new WeakMap<object, ConnectionRuntime>()

function getConnectionRuntime(store: object): ConnectionRuntime {
  let runtime = connectionRuntimes.get(store)
  if (!runtime) {
    runtime = {
      retryTimer: null,
      subscription: null,
      activeClient: null,
      activeSocket: null
    }
    connectionRuntimes.set(store, runtime)
  }
  return runtime
}

function clearRuntimeTimer(runtime: ConnectionRuntime) {
  if (runtime.retryTimer !== null) {
    clearTimeout(runtime.retryTimer)
    runtime.retryTimer = null
  }
}

function detachStompClient(
  client: StompClient | null,
  socket: RawSocketLike | null,
  subscription: Subscription | null
) {
  if (subscription && client?.connected) {
    try {
      subscription.unsubscribe()
    } catch {
      // Ignore unsubscribe failures on closing transport
    }
  }
  const internalClient = client as InternalStompClient | null
  const ws = internalClient?.ws ?? socket
  if (ws) {
    ws.onopen = null
    ws.onmessage = null
    ws.onclose = null
    ws.onerror = null
  }
  if (internalClient) {
    internalClient.subscriptions = {}
    if (internalClient.connected && ws?.readyState === 1) {
      try {
        internalClient.disconnect()
        return
      } catch {
        // Fall through to cleanup and raw socket close
      }
    }
    internalClient._cleanUp?.()
  }
  if (ws && typeof ws.close === 'function' && ws.readyState !== 3) {
    try {
      ws.close()
    } catch {
      // Ignore errors closing an already-terminated socket
    }
  }
}

export function computeReconnectDelayMs(retryAttempt: number, randomValue = Math.random()): number {
  const exponent = Math.max(0, retryAttempt - 1)
  const cappedExponential = Math.min(BACKOFF_MAX_MS, BACKOFF_BASE_MS * Math.pow(2, exponent))
  const jitterOffset = cappedExponential * BACKOFF_JITTER_RATIO * (randomValue * 2 - 1)
  return Math.max(BACKOFF_BASE_MS, Math.min(BACKOFF_MAX_MS, Math.round(cappedExponential + jitterOffset)))
}

const pendingRequests = new Map<string, {
  type: string
  nodeId?: unknown
  hostId?: unknown
  action?: unknown
  keyId?: unknown
  networkKey?: string | null
  target?: Record<string, unknown>
  resolve: (data: unknown) => void
  reject: (error: Error) => void
  timer: number
}>()

interface LegacyPendingRequest {
  resolve: (data: string) => void
  reject: (error: Error) => void
  timer: number
  deletingId?: number | null
}

const pendingLegacyRequests = new WeakMap<object, Map<string, LegacyPendingRequest>>()

function getLegacyMap(key: object): Map<string, LegacyPendingRequest> {
  let mapRef = pendingLegacyRequests.get(key)
  if (!mapRef) {
    mapRef = new Map()
    pendingLegacyRequests.set(key, mapRef)
  }
  return mapRef
}

function toSafeActionPromise<T>(inner: Promise<T>): Promise<T> {
  inner.catch(() => {})
  return {
    [Symbol.toStringTag]: 'Promise',
    then: inner.then.bind(inner),
    catch: inner.catch.bind(inner),
    finally: inner.finally.bind(inner)
  }
}

function settledRejection<T>(error: Error): Promise<T> {
  return toSafeActionPromise(Promise.reject<T>(error))
}

type LeiosStatusValue = {
  requestId: string
  target: { nodeId: number; hostId: number; networkKey?: string | null }
  era?: string | null
  readState: { status: string; reasonCode: string; affectedData: string[]; [key: string]: unknown }
  [key: string]: unknown
}

function isChainReadStateHealthy(state: ChainReadState | null | undefined): boolean {
  if (!state) return true
  return state.status === 'complete' || (state.status === 'syncing' && state.walletReady === true)
}

function staleLeios(value: LeiosStatusValue): LeiosStatusValue {
  return {
    ...value,
    era: value.era ?? null,
    readState: {
      ...value.readState,
      status: 'stale',
      reasonCode: 'CHAIN_INDEX_CHANGED',
      affectedData: [...new Set([...(value.readState?.affectedData ?? []), 'registration', 'eligibility', 'selection'])]
    }
  }
}

interface SelectOption {
  value: string | number
  text: string
}

type SortablePrimitive = string | number | bigint | boolean

function compareAscending(
  aVal: SortablePrimitive | null | undefined,
  bVal: SortablePrimitive | null | undefined
): number {
  if (aVal === bVal) return 0
  if (Number.isNaN(aVal)) return Number.isNaN(bVal) ? 0 : 1
  if (Number.isNaN(bVal)) return -1
  if (aVal === undefined) return 1
  if (bVal === undefined) return -1
  if (aVal === null) return 1
  if (bVal === null) return -1
  if (aVal < bVal) return -1
  if (aVal > bVal) return 1
  return 0
}

function sortByKey<T, K extends keyof T>(
  items: readonly (T & Record<K, SortablePrimitive | null | undefined>)[],
  key: K,
  order: 'asc' | 'desc' = 'asc'
): T[] {
  return [...items].sort((a, b) => {
    const cmp = compareAscending(a[key], b[key])
    return cmp === 0 ? 0 : order === 'desc' ? -cmp : cmp
  })
}

interface JorManagerState {
  // Connection state
  connected: boolean
  connectionState: ConnectionState
  retryAttempt: number
  nextRetryAt: number | null
  lastLiveSyncAt: number | null
  stompClient: StompClient | null

  // App info
  appVersion: string
  mp: boolean
  minUTxOValue: number
  localUser: string

  // Toast notifications
  toastError: Toast | null
  toastWarn: Toast | null
  toastInfo: Toast | null
  toastSuccess: Toast | null

  // Data
  hosts: Host[]
  hostsLoading: boolean
  lastHostKeyMismatch: HostKeyMismatchAlert | null
  nodes: Node[]
  nodesLoading: boolean
  topologySnapshots: NodeTopologySnapshot[]
  blocks: Block[]
  blocksLoading: boolean
  files: FileOption[]
  walletItems: WalletItem[]
  walletLoading: boolean
  walletSubmitting: boolean
  stakingSubmitting: boolean
  walletCliQueryingIds: number[]
  walletCliFetchedIds: number[]
  walletCliBatchActive: boolean
  walletCliBatchCompleted: number
  walletCliBatchTotal: number
  walletCliBatchCurrentName: string | null
  walletCliBatchCancelRequested: boolean
  leiosStatus: unknown | null
  leiosStatusError: string | null
  leiosStatusRequest: { requestId: string; nodeId: number; hostId: number; networkKey: string | null; invalidated?: boolean } | null
  leiosResponses: Record<string, { data?: unknown; exception?: { message: string; requestId?: string } }>
  leiosActivity: LeiosActivitySnapshot | null
  leiosActivityLoading: boolean
  leiosEpochActivity: LeiosActivitySnapshot | null
  leiosEpochActivityLoading: boolean
  leiosEpochActivityError: string | null
  leiosEpochActivityRequestId: string | null
  leiosLiveTelemetryByNode: Record<number, LeiosNodeLiveTelemetry>
  leiosNodeMetrics: Record<string, NodeLeiosStats>
  walletNetworkKey: string | null
  chainReadState: ChainReadState | null
  chainStatusRequestId: string | null
  nodeIndexStatus: Record<number, NodeIndexStatus>
  nodeIndexRequests: Record<number, string>
  networkInvalidations: Record<string, number>
  networkReadStates: Record<string, ChainReadState>
  txFee: string
  tokenFees: string[]
  tokenKeepFee: string
  tokenLocked: string
  planSelectionMode: SelectionMode
  planInputCount: number
  planOutputCount: number
  planEstimatedTxSize: number
  requestFeesUUID: string
  responseFeesUUID: string


  // Chart data
  nodeColors: string[]
  nodeColorMap: Record<string, string>
  nodeRemainingKESPeriods: Record<string, number>
  peersSeries: SeriesDataPoint[]
  blockHeightSeries: SeriesDataPoint[]
  incomingPeersSeries: SeriesDataPoint[]
  remainingKESSeriesCategories: string[]
  remainingKESSeriesCategoryLabels: string[]
  remainingKESSeries: KESSeries[]
  txsProcessedSeries: SeriesDataPoint[]

  // Epoch/slot tracking
  epoch: number
  slot: number
  epochLength: number
  epochStale: boolean
  epochNodeName: string | null

  // Editor state
  editorMetadata: unknown
}

export const useJorManagerStore = defineStore('jormanager', {
  state: (): JorManagerState => ({
    // Connection state
    connected: false,
    connectionState: 'connecting',
    retryAttempt: 0,
    nextRetryAt: null,
    lastLiveSyncAt: null,
    stompClient: null,

    // App info
    appVersion: '---',
    mp: false,
    minUTxOValue: 1000000,
    localUser: '',

    // Toast notifications
    toastError: null,
    toastWarn: null,
    toastInfo: null,
    toastSuccess: null,

    // Data
    hosts: [],
    hostsLoading: false,
    lastHostKeyMismatch: null,
    nodes: [],
    nodesLoading: false,
    topologySnapshots: [],
    blocks: [],
    blocksLoading: false,
    files: [],
    walletItems: [],
    walletLoading: false,
    walletSubmitting: false,
    stakingSubmitting: false,
    walletCliQueryingIds: [],
    walletCliFetchedIds: [],
    walletCliBatchActive: false,
    walletCliBatchCompleted: 0,
    walletCliBatchTotal: 0,
    walletCliBatchCurrentName: null,
    walletCliBatchCancelRequested: false,
    leiosStatus: null,
    leiosStatusError: null,
    leiosStatusRequest: null,
    leiosResponses: {},
    leiosActivity: null,
    leiosActivityLoading: false,
    leiosEpochActivity: null,
    leiosEpochActivityLoading: false,
    leiosEpochActivityError: null,
    leiosEpochActivityRequestId: null,
    leiosLiveTelemetryByNode: {},
    leiosNodeMetrics: {},
    walletNetworkKey: null,
    chainReadState: null,
    chainStatusRequestId: null,
    nodeIndexStatus: {},
    nodeIndexRequests: {},
    networkInvalidations: {},
    networkReadStates: {},
    txFee: '0',
    tokenFees: [],
    tokenKeepFee: '0',
    tokenLocked: '0',
    planSelectionMode: 'STANDARD',
    planInputCount: 0,
    planOutputCount: 0,
    planEstimatedTxSize: 0,
    requestFeesUUID: '',
    responseFeesUUID: '',


    // Chart data
    nodeColors: [],
    nodeColorMap: {},
    nodeRemainingKESPeriods: {},
    peersSeries: [],
    blockHeightSeries: [],
    incomingPeersSeries: [],
    remainingKESSeriesCategories: [],
    remainingKESSeriesCategoryLabels: [],
    remainingKESSeries: [
      { name: 'Low', data: [] },
      { name: 'Ok', data: [] },
      { name: 'All Good', data: [] }
    ],
    txsProcessedSeries: [],

    // Epoch/slot tracking
    epoch: 0,
    slot: 0,
    epochLength: 432000,
    epochStale: false,
    epochNodeName: null,

    // Editor state
    editorMetadata: null
  }),

  getters: {
    isDebug: (): boolean => {
      return import.meta.env.DEV
    },

    websocketUrl(): string {
      return '/jormanager-websocket'
    },

    backupDownloadUrl(): string {
      return '/jormanager_backup.tar.age'
    },

    blocksCount: (state): number => state.blocks.length,
    hostsCount: (state): number => state.hosts.length,
    liveEpoch: (state): number | null => (state.epochNodeName != null || state.epoch > 0 ? state.epoch : null),
    mismatchedHosts: (state): Host[] =>
      state.hosts.filter((host) => host.type === 'remote' && Boolean(host.sshMismatchFingerprint)),

    hostSelectOptions: (state): SelectOption[] => {
      return sortByKey(
        state.hosts.map((host) => ({
          value: host.id!,
          text: host.hostname
        })),
        'text'
      )
    },

    epochSelectOptions: (state): SelectOption[] => {
      const seenEpochs = new Set<number>()
      const options: SelectOption[] = []
      for (const block of state.blocks) {
        if (!seenEpochs.has(block.epoch)) {
          seenEpochs.add(block.epoch)
          options.push({
            value: block.epoch,
            text: String(block.epoch)
          })
        }
      }
      return sortByKey(options, 'value', 'desc')
    },

    coreNodeSelectOptions: (state): SelectOption[] => {
      return sortByKey(
        state.nodes
          .filter((node) => node.type !== 'relay')
          .map((node) => ({
            value: node.name,
            text: node.name
          })),
        'text'
      )
    },

    stakingSKeys: (state): FileOption[] => {
      return sortByKey(
        state.files.filter((file) => /.*\.staking\.skey/i.test(file.text)),
        'text'
      )
    },

    stakingVKeys: (state): FileOption[] => {
      return sortByKey(
        state.files.filter((file) => /.*\.staking\.vkey/i.test(file.text)),
        'text'
      )
    },

    paymentSKeys: (state): FileOption[] => {
      return sortByKey(
        state.files.filter((file) => /^[a-z0-9]*\.skey|.*\.payment\.skey/i.test(file.text)),
        'text'
      )
    },

    paymentVKeys: (state): FileOption[] => {
      return sortByKey(
        state.files.filter((file) => /^[a-z0-9]*\.vkey|.*\.payment\.vkey/i.test(file.text)),
        'text'
      )
    },

    genesisFiles: (state): FileOption[] => {
      return sortByKey(
        state.files.filter((file) => /.*genesis\.json/i.test(file.text)),
        'text'
      )
    },

    displayNodes: (state): DisplayNode[] => {
      return state.nodes.map((node) => {
        const host = state.hosts.find((h) => node.hostId === h.id)
        const displayNode: DisplayNode = {
          id: node.id,
          color: node.color,
          name: node.name,
          poolId: node.poolId,
          type: node.type,
          host: host ? host.hostname : '',
          isDefault: node.isDefault,
          kesExpireTimeSec: node.kesExpireTimeSec
        }
        if (node.kesPendingRestart !== undefined) {
          displayNode.kesPendingRestart = node.kesPendingRestart
        }
        if (node.leiosPendingRestart !== undefined) {
          displayNode.leiosPendingRestart = node.leiosPendingRestart
        }
        if (node.configPendingRestart !== undefined) {
          displayNode.configPendingRestart = node.configPendingRestart
        }
        if (node.leiosKeyStatus !== undefined) {
          displayNode.leiosKeyStatus = node.leiosKeyStatus
        }
        if (node.scheduledRetirementEpoch !== undefined) {
          displayNode.scheduledRetirementEpoch = node.scheduledRetirementEpoch
        }
        return displayNode
      })
    }
  },

  actions: {
    // Helper getters that need to be functions
    currencySelectOptions(walletItem: WalletItem): SelectOption[] {
      const options: SelectOption[] = [{ value: 'ada', text: '₳ - Ada' }]
      if (!walletItem.nativeAssetMap) return options

      const assetKeys = Object.keys(walletItem.nativeAssetMap)
      if (assetKeys.length === 0) return options

      return options.concat(
        sortByKey(
          assetKeys.map((assetKey) => ({
            value: assetKey,
            text: this.hex2ascii(assetKey.substring(assetKey.indexOf('.') + 1))
          })),
          'text'
        )
      )
    },

    paymentSelectOptions(): SelectOption[] {
      return sortByKey(this.walletItems.map(item => ({ value: item.id, text: `${item.name} - ${lovelaceToAda(item.paymentAddrLovelace)}` })), 'text')
    },

    registrationFeesSelectOptions(): SelectOption[] {
      return this.feeAccountOptions(3000000n)
    },

    reregistrationFeesSelectOptions(): SelectOption[] {
      return this.feeAccountOptions(1000000n)
    },

    stakingFeesSelectOptions(): SelectOption[] {
      return this.feeAccountOptions(3000000n)
    },

    feeAccountOptions(minimum: bigint): SelectOption[] {
      return sortByKey(this.walletItems.filter(item =>
        item.type !== 'address' && item.hasPaymentKeys &&
        typeof item.paymentAddrLovelace === 'string' &&
        /^\d+$/.test(item.paymentAddrLovelace) && BigInt(item.paymentAddrLovelace) > minimum
      ).map(item => ({ value: item.id, text: `${item.name} - ${lovelaceToAda(item.paymentAddrLovelace)}` })), 'text')
    },

    stakingSelectOptions(): SelectOption[] {
      return sortByKey(this.walletItems.filter(item => item.type === 'stake' || item.type === 'pledge')
        .map(item => ({ value: item.id, text: `${item.name} - ${lovelaceToAda(item.paymentAddrLovelace)}` })), 'text')
    },

    rewardsSelectOptions(): SelectOption[] {
      return sortByKey(this.walletItems.filter(item => item.type === 'stake')
        .map(item => ({ value: item.id, text: `${item.name} - ${lovelaceToAda(item.paymentAddrLovelace)}` })), 'text')
    },

    walletItemById(walletId: number): WalletItem {
      return this.walletItems.find((walletItem) => walletItem.id === walletId) ||
        { id: 0, name: '', paymentAddress: '', paymentAddrLovelace: '0', stakingAddrLovelace: '0', nativeAssetMap: {} }
    },

    hex2ascii(hexx: string): string {
      const hex = hexx.toString()
      let str = ''
      for (let i = 0; i < hex.length; i += 2) {
        const intVal = parseInt(hex.substr(i, 2), 16)
        if (intVal < 32 || intVal > 126) {
          return hexx
        }
        str += String.fromCharCode(intVal)
      }
      return str
    },

    // WebSocket connection actions
    connectToServer() {
      const runtime = getConnectionRuntime(this)
      clearRuntimeTimer(runtime)
      detachStompClient(runtime.activeClient ?? this.stompClient, runtime.activeSocket, runtime.subscription)
      runtime.subscription = null
      runtime.activeClient = null
      runtime.activeSocket = null

      this.nextRetryAt = null
      this.connected = false
      this.connectionState = this.retryAttempt > 0 || this.lastLiveSyncAt !== null ? 'reconnecting' : 'connecting'

      const rawSocket = new SockJS(this.websocketUrl) as unknown as RawSocketLike
      const stompClient = Stomp.over(rawSocket, { debug: false })
      runtime.activeSocket = rawSocket
      runtime.activeClient = stompClient
      this.stompClient = stompClient

      let disconnectHandled = false
      const handleDisconnect = (error: unknown) => {
        if (disconnectHandled || runtime.activeClient !== stompClient) return
        disconnectHandled = true

        clearRuntimeTimer(runtime)
        detachStompClient(stompClient, rawSocket, runtime.subscription)
        runtime.subscription = null
        runtime.activeClient = null
        runtime.activeSocket = null
        this.stompClient = null
        this.connected = false
        this.connectionState = 'offline'
        this.hostsLoading = false
        this.nodesLoading = false
        this.blocksLoading = false
        this.walletLoading = false

        if (this.walletSubmitting || this.stakingSubmitting) {
          this.walletSubmitting = false
          this.stakingSubmitting = false
          this.toastError = { title: 'Communication Error', message: 'Disconnected before receiving the transaction result.' }
        }
        for (const pending of pendingRequests.values()) {
          clearTimeout(pending.timer)
          pending.reject(new Error('Disconnected; the operation outcome may be uncertain'))
        }
        pendingRequests.clear()
        const legacyMap = getLegacyMap(this.$state)
        for (const pending of legacyMap.values()) {
          clearTimeout(pending.timer)
          pending.reject(new Error('Disconnected; the operation outcome may be uncertain'))
        }
        legacyMap.clear()
        this.invalidateAllNetworkObservations()
        this.nodeIndexStatus = {}
        this.nodeIndexRequests = {}
        this.leiosActivity = null
        this.leiosActivityLoading = false
        this.leiosEpochActivity = null
        this.leiosEpochActivityLoading = false
        this.leiosEpochActivityError = null
        this.leiosEpochActivityRequestId = null
        this.leiosLiveTelemetryByNode = {}
        this.leiosNodeMetrics = {}

        this.retryAttempt += 1
        const delayMs = computeReconnectDelayMs(this.retryAttempt)
        this.nextRetryAt = Date.now() + delayMs
        runtime.retryTimer = window.setTimeout(() => {
          runtime.retryTimer = null
          this.nextRetryAt = null
          this.connectToServer()
        }, delayMs)

        console.error('WebSocket connection interrupted:', error)
      }

      stompClient.connect(
        {},
        () => {
          if (runtime.activeClient !== stompClient) return
          this.subscribeToMessages()
        },
        handleDisconnect
      )
    },

    reconnectNow() {
      if (this.connected && this.stompClient?.connected) return
      const runtime = getConnectionRuntime(this)
      clearRuntimeTimer(runtime)
      this.nextRetryAt = null
      if (this.retryAttempt === 0 && (this.connectionState === 'offline' || this.lastLiveSyncAt !== null)) {
        this.retryAttempt = 1
      }
      this.connectToServer()
    },

    disconnectFromServer() {
      const runtime = getConnectionRuntime(this)
      clearRuntimeTimer(runtime)
      detachStompClient(runtime.activeClient ?? this.stompClient, runtime.activeSocket, runtime.subscription)
      runtime.subscription = null
      runtime.activeClient = null
      runtime.activeSocket = null
      this.stompClient = null
      this.connected = false
      this.connectionState = 'offline'
      this.nextRetryAt = null
      this.leiosActivity = null
      this.leiosActivityLoading = false
      this.leiosEpochActivity = null
      this.leiosEpochActivityLoading = false
      this.leiosEpochActivityError = null
      this.leiosEpochActivityRequestId = null
      this.leiosLiveTelemetryByNode = {}
      this.leiosNodeMetrics = {}
    },

    subscribeToMessages() {
      if (!this.stompClient) return

      const runtime = getConnectionRuntime(this)
      clearRuntimeTimer(runtime)
      if (runtime.subscription) {
        try {
          runtime.subscription.unsubscribe()
        } catch {
          // Ignore stale subscription cleanup failure
        }
        runtime.subscription = null
      }

      runtime.subscription = this.stompClient.subscribe('/topic/messages', (tick: Message) => {
        const message = exactJson.parse(tick.body) as { type: string; data?: unknown; exception?: { message: string; requestId?: string; target?: string; code?: string } }
        this.handleMessage(message)
      }) ?? null
      this.invalidateAllNetworkObservations()
      this.connected = true
      this.connectionState = 'connected'
      this.retryAttempt = 0
      this.nextRetryAt = null
      this.lastLiveSyncAt = Date.now()
      this.nodeIndexStatus = {}
      this.nodeIndexRequests = {}
      this.requestAppVersion()
      this.requestHosts()
      this.requestHostDefaults()
      this.requestNodes()
      this.requestBlocks()
      this.requestLeiosActivity()
      this.requestFileOptions()
      this.fetchWalletItems()
    },

    handleMessage(message: { type: string; data?: unknown; exception?: { message: string; requestId?: string; target?: string; code?: string } }) {
      this.lastLiveSyncAt = Date.now()
      switch (message.type) {
        case 'governancesubmit':
        case 'pool_retirement_submit':
        case 'createnode':
        case 'host_fingerprint_updated':
        case 'host_preflight':
        case 'host_deleted':
        case 'topology_snapshot':
        case 'topology_saved':
        case 'topology_applied':
        case 'topology_public_alias_updated':
        case 'node_config_inspect':
        case 'node_config_validate':
        case 'node_config_apply':
        case 'leios_key_prepared':
        case 'leios_key_imported':
        case 'leios_key_installation':
        case 'leios_registration_submitted':
        case 'wallet_query': {
          if (message.type === 'wallet_query') {
            const queryResult = message.data as { requestId: string; items?: WalletItem[] } | undefined
            if (queryResult && Array.isArray(queryResult.items)) {
              const normalized = queryResult.items.map(item => ({
                ...item,
                paymentAddrLovelace: item.paymentAddrLovelace == null ? null : String(item.paymentAddrLovelace),
                stakingAddrLovelace: item.stakingAddrLovelace == null ? null : String(item.stakingAddrLovelace),
                nativeAssetMap: item.nativeAssetMap == null
                  ? null
                  : Object.fromEntries(Object.entries(item.nativeAssetMap).map(([key, value]) => [key, String(value)]))
              }))
              const updatedById = new Map(normalized.map(item => [item.id, item]))
              this.walletItems = this.walletItems.map(item => updatedById.get(item.id) ?? item)
              const fetchedSet = new Set(this.walletCliFetchedIds)
              normalized.forEach(item => {
                if (item.paymentAddrLovelace !== null) fetchedSet.add(item.id)
              })
              this.walletCliFetchedIds = Array.from(fetchedSet)
            }
          }
          if (message.type.startsWith('leios_registration_') || message.type.startsWith('leios_key_')) {
            this.leiosResponses = { ...this.leiosResponses, [message.type]: { data: message.data, exception: message.exception } }
          }
          if (message.type === 'createnode') {
            const acknowledgement = message.data
            if (acknowledgement && typeof acknowledgement === 'object' && 'message' in acknowledgement && typeof acknowledgement.message === 'string') {
              this.toastSuccess = { title: 'Node Created', message: acknowledgement.message }
            } else if (message.exception) this.toastError = { title: 'Node Save Error', message: message.exception.message }
          }
          if (message.type === 'host_fingerprint_updated') {
            const result = message.data as HostFingerprintResult | undefined
            if (result?.message) {
              this.toastSuccess = { title: 'SSH Host Key Updated', message: result.message }
            } else if (message.exception) {
              this.toastError = { title: 'SSH Host Key Error', message: message.exception.message }
            }
          }
          if (message.type === 'host_preflight') {
            const result = message.data as HostPreflightResult | undefined
            if (result?.message) {
              if (result.message.toLowerCase().includes('unreachable')) {
                this.toastWarn = { title: 'Host Preflight', message: result.message }
              } else {
                this.toastSuccess = { title: 'Host Preflight', message: result.message }
              }
            } else if (message.exception) {
              this.toastError = { title: 'Host Preflight Error', message: message.exception.message }
            }
          }
          if (message.type === 'host_deleted') {
            const result = message.data as HostDeleteResult | undefined
            if (result?.message) {
              this.toastSuccess = { title: 'Host Deleted', message: result.message }
            } else if (message.exception) {
              this.toastError = { title: 'Delete Host Error', message: message.exception.message }
            }
          }
          if (message.type === 'node_config_apply') {
            const result = message.data as NodeConfigApplyResponse | undefined
            if (result?.message) {
              this.toastSuccess = { title: 'Config Saved', message: result.message }
            } else if (message.exception && message.exception.code !== 'UNAUTHORIZED') {
              this.toastError = { title: 'Config Save Error', message: message.exception.message }
            }
          }
          if (message.type === 'topology_snapshot') {
            const result = message.data as TopologySnapshotResponse | undefined
            if (result && Array.isArray(result.nodes)) {
              if (result.nodes.length === 1 && this.topologySnapshots.length > 1) {
                const updated = result.nodes[0]
                const idx = this.topologySnapshots.findIndex((item) => item.nodeId === updated.nodeId)
                if (idx >= 0) {
                  const next = [...this.topologySnapshots]
                  next[idx] = updated
                  this.topologySnapshots = next
                } else {
                  this.topologySnapshots = [...this.topologySnapshots, updated]
                }
              } else {
                this.topologySnapshots = result.nodes
              }
            }
          }
          if (message.type === 'topology_saved') {
            const result = message.data as TopologySaveResult | undefined
            if (result?.message) {
              this.toastSuccess = { title: 'Topology Saved', message: result.message }
              this.topologySnapshots = this.topologySnapshots.map((snap) =>
                snap.nodeId === result.nodeId
                  ? {
                      ...snap,
                      source: 'remote',
                      error: null,
                      remoteTopologyJson: result.topologyJson,
                      dbTopologyJson: result.topologyJson,
                      dbHashMismatch: false,
                      dirty: result.dirty
                    }
                  : snap
              )
            } else if (message.exception) {
              this.toastError = { title: 'Topology Save Error', message: message.exception.message }
            }
          }
          if (message.type === 'topology_applied') {
            const result = message.data as TopologyApplyResult | undefined
            if (result?.message) {
              const failedCount = result.results.filter((item) => !item.reloaded).length
              if (failedCount > 0) {
                this.toastWarn = { title: 'Topology Reload', message: result.message }
              } else {
                this.toastSuccess = { title: 'Topology Reloaded', message: result.message }
              }
              const reloadedIds = new Set(result.results.filter((item) => item.reloaded).map((item) => item.nodeId))
              if (reloadedIds.size > 0) {
                this.topologySnapshots = this.topologySnapshots.map((snap) =>
                  reloadedIds.has(snap.nodeId) ? { ...snap, dirty: false } : snap
                )
              }
            } else if (message.exception) {
              this.toastError = { title: 'Topology Reload Error', message: message.exception.message }
            }
          }
          if (message.type === 'topology_public_alias_updated') {
            const result = message.data as TopologyUpdatePublicAliasResult | undefined
            if (result?.message) {
              this.toastSuccess = { title: 'Public Alias Updated', message: result.message }
              this.topologySnapshots = this.topologySnapshots.map((snap) =>
                snap.nodeId === result.nodeId
                  ? {
                      ...snap,
                      publicAddress: result.publicAddress ?? null,
                      publicPort: result.publicPort ?? null
                    }
                  : snap
              )
            } else if (message.exception) {
              this.toastError = { title: 'Public Alias Error', message: message.exception.message }
            }
          }
          const data = message.data as { requestId: string; nodeId?: unknown; hostId?: unknown; action?: unknown; keyId?: unknown; networkKey?: string; target?: Record<string, unknown> } | undefined
          const requestId = data?.requestId || message.exception?.requestId
          const pending = requestId ? pendingRequests.get(requestId) : undefined
          if (!pending || pending.type !== message.type) break
          clearTimeout(pending.timer)
          pendingRequests.delete(requestId!)
          if (data) {
            if ((pending.nodeId !== undefined && data.nodeId !== pending.nodeId) ||
                (pending.hostId !== undefined && data.hostId !== pending.hostId) ||
                (pending.action !== undefined && data.action !== pending.action) ||
                (pending.keyId !== undefined && data.keyId !== pending.keyId) ||
                (pending.networkKey && data.networkKey !== pending.networkKey) ||
                (pending.target && Object.entries(pending.target).some(([key, value]) => value != null && data.target?.[key] !== value))) {
              pending.reject(new Error('Response target did not match the request'))
            } else pending.resolve(data)
          } else {
            const error = new Error(message.exception?.message || 'Operation failed') as Error & { code?: string }
            error.code = message.exception?.code
            pending.reject(error)
          }
          break
        }
        case 'calculatefee': {
          const data = message.data as TxFeeData | undefined
          if (data && this.connected && this.requestFeesUUID && data.uuid === this.requestFeesUUID && Array.isArray(data.tokenFees) &&
              [data.txFee, data.tokenKeepFee, data.tokenLocked, ...data.tokenFees].every(value => typeof value === 'string' && /^\d+$/.test(value))) {
            this.txFee = data.txFee
            this.tokenFees = data.tokenFees
            this.tokenKeepFee = data.tokenKeepFee
            this.tokenLocked = data.tokenLocked
            this.planSelectionMode = data.selectionMode ?? 'STANDARD'
            this.planInputCount = data.inputCount ?? 0
            this.planOutputCount = data.outputCount ?? 0
            this.planEstimatedTxSize = data.estimatedTxSize ?? 0
            this.responseFeesUUID = data.uuid
          } else if (!data) {
            if (!message.exception?.requestId || message.exception.requestId === this.requestFeesUUID) {
              this.requestFeesUUID = ''
            }
            this.toastError = { title: 'Fee Calculation Error', message: message.exception?.message || 'Could not calculate fee' }
          }
          break
        }
        case 'version':
          if (message.data) {
            this.setAppVersion(message.data as AppVersionData)
          }
          break
        case 'blocks':
          this.blocksLoading = false
          if (Array.isArray(message.data)) {
            this.setBlocks(message.data as Block[])
          }
          break
        case 'block':
          if (message.data) {
            this.addBlock(message.data as Block)
          }
          break
        case 'hosts':
          this.hostsLoading = false
          if (Array.isArray(message.data)) {
            this.hosts = message.data as Host[]
          }
          break
        case 'host_defaults': {
          const defaults = message.data as HostDefaultsData | undefined
          if (typeof defaults?.localUser === 'string' && defaults.localUser.trim()) {
            this.localUser = defaults.localUser.trim()
          }
          break
        }
        case 'host_key_mismatch': {
          const alert = message.data as HostKeyMismatchAlert | undefined
          if (alert) {
            this.lastHostKeyMismatch = alert
            this.toastError = {
              title: 'SSH Host Key Mismatch!',
              message: alert.message
            }
          }
          break
        }
        case 'nodes':
          this.nodesLoading = false
          if (Array.isArray(message.data)) {
            const nextNodes = message.data as Node[]
            const leios = this.leiosStatus as LeiosStatusValue | null
            const targetId = this.leiosStatusRequest?.nodeId ?? leios?.target?.nodeId
            if (targetId != null) {
              const before = this.nodes.find(node => node.id === targetId)
              const after = nextNodes.find(node => node.id === targetId)
              const [oldIdentity, newIdentity] = [before, after].map(node => node ? JSON.stringify([
                node.id, node.hostId, node.genesisByronFileId, node.genesisShelleyFileId,
                node.genesisAlonzoFileId, node.genesisConwayFileId, node.genesisDijkstraFileId,
                node.configFileId, node.topologyFileId, node.peerSnapshotFileId
              ]) : null)
              if (oldIdentity !== newIdentity) {
                const oldNetwork = this.leiosStatusRequest?.networkKey ?? leios?.target?.networkKey
                if (oldNetwork) this.invalidateNetworkObservations(oldNetwork)
                this.leiosStatus = null
                this.leiosStatusRequest = null
                this.leiosStatusError = 'Node configuration changed; refresh Leios status for the new target.'
              }
            }
            this.nodes = nextNodes
            const nextColorMap = { ...this.nodeColorMap }
            for (const node of nextNodes) {
              if (node.name && node.color) {
                nextColorMap[node.name] = node.color
              }
            }
            this.nodeColorMap = nextColorMap
            if (this.blockHeightSeries.length > 0) {
              this.nodeColors = this.blockHeightSeries.map((s, idx) => nextColorMap[s.name] || this.nodeColors[idx] || '')
            }
            this.nodeIndexStatus = {}
            this.nodeIndexRequests = {}
          }
          break
        case 'node_chainstatus': {
          const data = message.data as { requestId: string; nodeId: number; readState: ChainReadState; replay: LedgerReplayCoverage } | undefined
          const requestId = data?.requestId || message.exception?.requestId
          const nodeId = data?.nodeId ?? (message.exception?.target?.startsWith('node:') ? Number(message.exception.target.slice(5)) : NaN)
          if (!Number.isSafeInteger(nodeId) || !requestId || this.nodeIndexRequests[nodeId] !== requestId) break
          delete this.nodeIndexRequests[nodeId]
          if (data?.readState && data.replay && this.nodes.some(node => node.id === nodeId) &&
              data.readState.networkKey === data.replay.networkKey) {
            this.applyChainReadState(data.readState)
            const state = this.networkReadStates[data.readState.networkKey]
            if (!state) break
            this.nodeIndexStatus[nodeId] = { readState: state, replay: data.replay, error: null }
          } else {
            this.nodeIndexStatus[nodeId] = { readState: null, replay: null, error: message.exception?.message || 'Node network index status unavailable' }
          }
          break
        }
        case 'addhost':
          if (message.data) {
            this.toastSuccess = { title: 'Host Saved', message: message.data as string }
          } else {
            this.toastError = { title: 'Host Save Error', message: message.exception!.message }
          }
          break
        case 'file_options':
          if (Array.isArray(message.data)) {
            this.files = message.data as FileOption[]
          }
          break
        case 'leios_status': {
          const data = message.data as LeiosStatusValue | undefined
          const pending = this.leiosStatusRequest
          const requestId = data?.requestId ?? message.exception?.requestId
          if (!pending || !requestId || pending.requestId !== requestId) break
          this.leiosStatusRequest = null
          if (data && data.target?.nodeId === pending.nodeId && data.target.hostId === pending.hostId &&
              (!pending.networkKey || data.target.networkKey === pending.networkKey) && data.readState) {
            const current = data.target.networkKey ? this.networkReadStates[data.target.networkKey] : null
            const shouldMarkStale = pending.invalidated === true || !isChainReadStateHealthy(current)
            this.leiosStatus = shouldMarkStale ? staleLeios(data) : data
            const statusData = data as { producerNodeId?: number | null; liveTelemetry?: LeiosNodeLiveTelemetry | null }
            const producerId = statusData.producerNodeId ?? data.target.nodeId
            const liveTelemetry = statusData.liveTelemetry
            if (liveTelemetry && typeof liveTelemetry.nodeId === 'number') {
              this.leiosLiveTelemetryByNode = {
                ...this.leiosLiveTelemetryByNode,
                [liveTelemetry.nodeId]: liveTelemetry
              }
            } else if (typeof producerId === 'number' && producerId in this.leiosLiveTelemetryByNode) {
              const next = { ...this.leiosLiveTelemetryByNode }
              delete next[producerId]
              this.leiosLiveTelemetryByNode = next
            }
            if (data.era?.toLowerCase() === 'dijkstra' && this.leiosActivity?.era?.toLowerCase() !== 'dijkstra') {
              this.requestLeiosActivity(true)
            }
            this.leiosStatusError = null
          } else {
            const previous = this.leiosStatus as LeiosStatusValue | null
            if (previous?.target?.nodeId === pending.nodeId && previous.readState) this.leiosStatus = staleLeios(previous)
            this.leiosStatusError = message.exception?.message || 'Leios status unavailable'
          }
          break
        }
        case 'leios_activity': {
          const snapshot =
            message.data && typeof message.data === 'object'
              ? (message.data as LeiosActivitySnapshot)
              : null
          if (snapshot?.requestedEpoch != null) {
            if (snapshot.requestId && snapshot.requestId === this.leiosEpochActivityRequestId) {
              this.leiosEpochActivityLoading = false
              this.leiosEpochActivityError = null
              this.leiosEpochActivity = snapshot
            }
          } else if (message.exception?.requestId && message.exception.requestId === this.leiosEpochActivityRequestId) {
            this.leiosEpochActivity = null
            this.leiosEpochActivityLoading = false
            this.leiosEpochActivityError = message.exception.message || 'Unable to load endorsed blocks for the selected epoch.'
          } else {
            this.leiosActivityLoading = false
            if (snapshot) {
              this.leiosActivity = snapshot
            }
          }
          break
        }
        case 'leios_live_telemetry': {
          const telemetry = message.data as LeiosNodeLiveTelemetry | undefined
          if (telemetry && typeof telemetry.nodeId === 'number') {
            this.leiosLiveTelemetryByNode = {
              ...this.leiosLiveTelemetryByNode,
              [telemetry.nodeId]: telemetry
            }
          }
          break
        }
        case 'nodestats':
          if (Array.isArray(message.data)) {
            this.saveNodeStats(message.data as NodeStatEvent[])
          }
          break
        case 'wallet': {
          this.walletLoading = false
          if (!Array.isArray(message.data)) {
            this.toastError = { title: 'Wallet unavailable', message: message.exception?.message || 'Could not load wallet' }
            break
          }
          const incoming = (message.data as WalletItem[]).map(item => ({
            ...item,
            paymentAddrLovelace: item.paymentAddrLovelace == null ? null : String(item.paymentAddrLovelace),
            stakingAddrLovelace: item.stakingAddrLovelace == null ? null : String(item.stakingAddrLovelace),
            nativeAssetMap: item.nativeAssetMap == null ? null : Object.fromEntries(Object.entries(item.nativeAssetMap).map(([key, value]) => [key, String(value)]))
          }))
          const hasRealBalances = incoming.some(item => item.paymentAddrLovelace !== null)
          if (hasRealBalances) {
            this.walletCliFetchedIds = []
            this.walletCliBatchCancelRequested = true
            this.walletItems = incoming
          } else if (this.walletCliFetchedIds.length > 0) {
            const existingById = new Map(this.walletItems.map(item => [item.id, item]))
            const fetchedSet = new Set(this.walletCliFetchedIds)
            this.walletItems = incoming.map(item => {
              const existing = existingById.get(item.id)
              if (existing && fetchedSet.has(item.id) && existing.paymentAddrLovelace !== null) {
                return {
                  ...existing,
                  name: item.name,
                  type: item.type,
                  paymentAddr: item.paymentAddr,
                  hasPaymentKeys: item.hasPaymentKeys,
                  stakingAddr: item.stakingAddr
                }
              }
              return item
            })
          } else {
            this.walletItems = incoming
          }
          break
        }
        case 'submittransaction':
        case 'updatestakingaddress': {
          const isSend = message.type === 'submittransaction'
          if (isSend) this.walletSubmitting = false
          else this.stakingSubmitting = false
          if (message.data) {
            const reply = String(message.data)
            this.toastSuccess = { title: isSend ? 'Ada Sent' : 'Update Staking Address', message: reply }
            this.fetchWalletItems()
            this.settleLegacyRequest(message.type, { data: reply })
          } else {
            const errMessage = message.exception?.message || 'Operation failed'
            this.toastError = { title: isSend ? 'Submit Transaction Error' : 'Update Staking Address Error', message: errMessage }
            this.settleLegacyRequest(message.type, { error: errMessage, code: message.exception?.code })
          }
          break
        }
        case 'chainstatus': {
          const data = message.data as (ChainReadState & { requestId?: string; defaultNetwork?: boolean }) | undefined
          if (data?.defaultNetwork === true && data.networkKey) {
            this.walletNetworkKey = data.networkKey
          }
          const accepted = !!data && (!data.requestId ||
            (data.requestId === this.chainStatusRequestId && data.networkKey === this.walletNetworkKey))
          if (data && accepted && data.networkKey) {
            this.applyChainReadState(data)
          } else if (!data && message.exception?.requestId && message.exception.requestId === this.chainStatusRequestId && message.exception.target === this.walletNetworkKey) {
            const network = this.walletNetworkKey
            if (network) {
              const previous = this.networkReadStates[network]
              if (previous) {
                this.networkReadStates[network] = { ...previous, walletReady: false }
              }
              this.invalidateNetworkObservations(network)
            }
            this.chainReadState = null
          }
          break
        }
        case 'createwalletentry': {
          if (message.data) {
            const reply = String(message.data)
            this.toastSuccess = { title: 'Success', message: reply }
            this.fetchWalletItems()
            this.settleLegacyRequest('createwalletentry', { data: reply })
          } else {
            const errMessage = message.exception?.message || 'Operation failed'
            this.toastError = { title: 'Save Wallet Error', message: errMessage }
            this.settleLegacyRequest('createwalletentry', { error: errMessage, code: message.exception?.code })
          }
          break
        }
        case 'deletewalletentry': {
          const pendingDelete = getLegacyMap(this.$state).get('deletewalletentry')
          if (message.data) {
            if (pendingDelete?.deletingId != null) {
              this.walletItems = this.walletItems.filter(item => item.id !== pendingDelete.deletingId)
            }
            const reply = String(message.data)
            this.toastSuccess = { title: 'Success', message: reply }
            this.fetchWalletItems()
            this.settleLegacyRequest('deletewalletentry', { data: reply })
          } else {
            const errMessage = message.exception?.message || 'Operation failed'
            this.toastError = { title: 'Delete Wallet Error', message: errMessage }
            this.settleLegacyRequest('deletewalletentry', { error: errMessage, code: message.exception?.code })
          }
          break
        }
        case 'restartnode':
          if (message.data) {
            this.toastSuccess = { title: 'Node Restarting', message: message.data as string }
          } else {
            this.toastError = { title: 'Restart Node Error', message: message.exception!.message }
          }
          break
        case 'rotatekes': {
          if (message.data) {
            const reply = String(message.data)
            this.toastSuccess = { title: 'KES Key Rotated', message: reply }
            this.settleLegacyRequest('rotatekes', { data: reply })
          } else {
            const errMessage = message.exception?.message || 'Operation failed'
            this.toastError = { title: 'Rotate KES Error', message: errMessage }
            this.settleLegacyRequest('rotatekes', { error: errMessage, code: message.exception?.code })
          }
          break
        }
        case 'updatenodecolor':
          if (message.data) {
            this.toastSuccess = { title: 'Node Color Updated', message: message.data as string }
          } else {
            this.toastError = { title: 'Update Color Error', message: message.exception!.message }
          }
          break
        case 'leaderlogs': {
          if (message.data) {
            const reply = String(message.data)
            this.toastSuccess = { title: 'Block Schedule', message: reply }
            this.settleLegacyRequest('leaderlogs', { data: reply })
          } else {
            const errMessage = message.exception?.message || 'Operation failed'
            this.toastError = { title: 'Block Schedule Error', message: errMessage }
            this.settleLegacyRequest('leaderlogs', { error: errMessage, code: message.exception?.code })
          }
          break
        }
        case 'getmetadata':
          if (message.data) {
            this.editorMetadata = message.data
          } else {
            this.toastError = { title: 'Metadata Fetch Error', message: message.exception!.message }
          }
          break
      }
    },

    // State mutation actions
    setAppVersion(data: AppVersionData) {
      this.appVersion = data.version
      this.mp = data.mp
      this.minUTxOValue = data.minUTxOValue
      if (typeof data.localUser === 'string' && data.localUser.trim()) {
        this.localUser = data.localUser.trim()
      }
    },

    setBlocks(blocks: Block[]) {
      this.blocks = sortByKey(blocks, 'slot', 'desc')
    },

    addBlock(block: Block) {
      const existing = this.blocks.find((candidate) => candidate.slot === block.slot)
      const incoming: Block =
        block.leios == null && existing?.leios != null && Boolean(block.hash) && existing.hash === block.hash
          ? { ...block, leios: existing.leios }
          : block
      const seenSlots = new Set<number>()
      const merged: Block[] = []
      for (const candidate of [incoming, ...this.blocks]) {
        if (!seenSlots.has(candidate.slot)) {
          seenSlots.add(candidate.slot)
          merged.push(candidate)
        }
      }
      this.blocks = sortByKey(merged, 'slot', 'desc')
    },

    saveNodeStats(nodeStatEvents: NodeStatEvent[]) {
      const appendSeriesSample = (
        seriesList: SeriesDataPoint[],
        nodeName: string,
        timestamp: number,
        value: number | null
      ): SeriesDataPoint[] => {
        const index = seriesList.findIndex((s) => s.name === nodeName)
        if (index > -1) {
          const point: [number, number | null] = [timestamp, value]
          const nextData: [number, number | null][] = [...seriesList[index].data, point].slice(-60)
          const updated = [...seriesList]
          updated[index] = {
            ...updated[index],
            data: nextData
          }
          return updated
        }
        if (value != null) {
          return sortByKey(
            [
              ...seriesList,
              {
                name: nodeName,
                data: [[timestamp, value] as [number, number | null]]
              }
            ],
            'name'
          )
        }
        return seriesList
      }

      for (const nodeStats of nodeStatEvents) {
        const isDefaultNode = nodeStats.isDefault === true || nodeStats.default === true
        const matchedNode = this.nodes.find((node) => node.name === nodeStats.nodeName)
        const isRelayNode = matchedNode?.type === 'relay'

        if (nodeStats.nodeName && nodeStats.color) {
          this.nodeColorMap = {
            ...this.nodeColorMap,
            [nodeStats.nodeName]: nodeStats.color
          }
        }

        // Block height series
        const nextBlockHeightSeries = appendSeriesSample(
          this.blockHeightSeries,
          nodeStats.nodeName,
          nodeStats.timestamp,
          nodeStats.blockHeight
        )
        if (nextBlockHeightSeries !== this.blockHeightSeries) {
          this.blockHeightSeries = nextBlockHeightSeries
          this.nodeColors = this.blockHeightSeries.map(s => this.nodeColorMap[s.name] || nodeStats.color)
        }

        // Peers series
        this.peersSeries = appendSeriesSample(
          this.peersSeries,
          nodeStats.nodeName,
          nodeStats.timestamp,
          nodeStats.peers
        )

        // KES remaining
        if (!isRelayNode && nodeStats.remainingKESPeriods != null && nodeStats.remainingKESPeriods >= 0) {
          const daysRemaining = nodeStats.remainingKESPeriods * 1.5
          let low = 0, ok = 0, good = 0
          if (daysRemaining <= 5) {
            low = daysRemaining
          } else if (daysRemaining <= 20) {
            low = 5
            ok = daysRemaining - 5
          } else {
            low = 5
            ok = 15
            good = daysRemaining - ok - low
          }

          this.nodeRemainingKESPeriods = {
            ...this.nodeRemainingKESPeriods,
            [nodeStats.nodeName]: nodeStats.remainingKESPeriods
          }

          const label = `${nodeStats.nodeName} (${daysRemaining}d)`
          let index2 = this.remainingKESSeriesCategories.indexOf(nodeStats.nodeName)
          if (index2 < 0) {
            const nextCategories = [...this.remainingKESSeriesCategories, nodeStats.nodeName].sort()
            index2 = nextCategories.indexOf(nodeStats.nodeName)
            const nextLabels = [...this.remainingKESSeriesCategoryLabels]
            nextLabels.splice(index2, 0, label)
            const nextLow = [...this.remainingKESSeries[0].data]
            const nextOk = [...this.remainingKESSeries[1].data]
            const nextGood = [...this.remainingKESSeries[2].data]
            nextLow.splice(index2, 0, low)
            nextOk.splice(index2, 0, ok)
            nextGood.splice(index2, 0, good)
            this.remainingKESSeriesCategories = nextCategories
            this.remainingKESSeriesCategoryLabels = nextLabels
            this.remainingKESSeries = [
              { ...this.remainingKESSeries[0], data: nextLow },
              { ...this.remainingKESSeries[1], data: nextOk },
              { ...this.remainingKESSeries[2], data: nextGood }
            ]
          } else {
            const nextLabels = [...this.remainingKESSeriesCategoryLabels]
            nextLabels[index2] = label
            const nextLow = [...this.remainingKESSeries[0].data]
            const nextOk = [...this.remainingKESSeries[1].data]
            const nextGood = [...this.remainingKESSeries[2].data]
            nextLow[index2] = low
            nextOk[index2] = ok
            nextGood[index2] = good
            this.remainingKESSeriesCategoryLabels = nextLabels
            this.remainingKESSeries = [
              { ...this.remainingKESSeries[0], data: nextLow },
              { ...this.remainingKESSeries[1], data: nextOk },
              { ...this.remainingKESSeries[2], data: nextGood }
            ]
          }

          if (matchedNode) {
            const childPools = this.nodes.filter(n => !n.isDeleted && n.parentId === matchedNode.id)
            const hasPending = matchedNode.kesPendingRestart === true || childPools.some(p => p.kesPendingRestart === true)
            if (hasPending) {
              const expiries = [matchedNode, ...childPools]
                .map(n => n.kesExpireTimeSec)
                .filter((v): v is number => typeof v === 'number' && v > 0)
              if (expiries.length > 0) {
                const effectiveExpireSec = Math.min(...expiries)
                const nowSec = nodeStats.timestamp / 1000
                const expectedPeriods = Math.max(0, effectiveExpireSec - nowSec) / 129600
                if (expectedPeriods - nodeStats.remainingKESPeriods <= 1.5) {
                  const clearedIds = new Set<number>([matchedNode.id, ...childPools.map(p => p.id)])
                  this.nodes = this.nodes.map(n =>
                    clearedIds.has(n.id) && n.kesPendingRestart ? { ...n, kesPendingRestart: false } : n
                  )
                }
              }
            }
          }
        }

        // Epoch/slot tracking
        const shouldUseForEpoch =
          isDefaultNode ||
          this.epoch === 0 ||
          (this.epochNodeName === nodeStats.nodeName && !this.nodes.some(n => !n.isDeleted && n.isDefault))
        if (shouldUseForEpoch) {
          if (nodeStats.epoch != null || nodeStats.slotInEpoch != null) {
            this.epochNodeName = nodeStats.nodeName
            this.epochStale = false
            if (nodeStats.epoch != null && nodeStats.epoch !== this.epoch) {
              const previousEpoch = this.epoch
              this.epoch = nodeStats.epoch
              this.slot = 0
              if (previousEpoch > 0 && this.leiosActivity && this.leiosActivity.era?.toLowerCase() !== 'dijkstra') {
                this.requestLeiosActivity(true)
              }
            }
            if (nodeStats.slotInEpoch != null && nodeStats.slotInEpoch !== this.slot) {
              this.slot = nodeStats.slotInEpoch
            }
            if (nodeStats.epochLength !== this.epochLength) {
              this.epochLength = nodeStats.epochLength
            }
          } else if (this.epoch > 0) {
            this.epochStale = true
          }
        }

        // Incoming peers series
        this.incomingPeersSeries = appendSeriesSample(
          this.incomingPeersSeries,
          nodeStats.nodeName,
          nodeStats.timestamp,
          nodeStats.incomingPeers
        )

        // Txs processed series
        const normalizedTxs =
          nodeStats.txsProcessed != null && nodeStats.txsProcessed >= 0
            ? nodeStats.txsProcessed
            : nodeStats.txsProcessed == null
              ? null
              : undefined
        if (normalizedTxs !== undefined) {
          this.txsProcessedSeries = appendSeriesSample(
            this.txsProcessedSeries,
            nodeStats.nodeName,
            nodeStats.timestamp,
            normalizedTxs
          )
        }

        // Leios live metrics (Dijkstra nodes only)
        if (nodeStats.leios != null) {
          this.leiosNodeMetrics = {
            ...this.leiosNodeMetrics,
            [nodeStats.nodeName]: nodeStats.leios
          }
        }
      }
    },


    // WebSocket send actions
    sendMessage(endpoint: string, data?: unknown) {
      if (this.stompClient && this.stompClient.connected) {
        if (data !== undefined) {
          this.stompClient.send(endpoint, typeof data === 'string' ? data : JSON.stringify(data))
        } else {
          this.stompClient.send(endpoint)
        }
      } else if (!READ_QUERY_ENDPOINTS.has(endpoint)) {
        this.toastError = {
          title: 'Connection Offline',
          message: 'Cannot complete this action while disconnected from the server. Wait for reconnection and try again.'
        }
      }
    },
    requestNodeIndexStatus(nodeId: number) {
      if (!this.connected || !Number.isSafeInteger(nodeId)) return
      const requestId = generateUUID()
      this.nodeIndexRequests[nodeId] = requestId
      this.nodeIndexStatus[nodeId] = { readState: null, replay: null, error: null }
      this.sendMessage('/jormanager/node/chainstatus', { requestId, nodeId })
    },

    canApplyChainReadState(state: ChainReadState): boolean {
      if (!state?.networkKey || typeof state.generation !== 'string' || !/^\d+$/.test(state.generation)) return false
      const previous = this.networkReadStates[state.networkKey]
      if (previous && BigInt(state.generation) < BigInt(previous.generation)) return false
      return true
    },
    applyChainReadState(incoming: ChainReadState): boolean {
      if (incoming?.networkKey && (typeof incoming.generation !== 'string' || !/^\d+$/.test(incoming.generation))) {
        const previous = this.networkReadStates[incoming.networkKey]
        if (previous) {
          this.networkReadStates[incoming.networkKey] = { ...previous, walletReady: false }
          this.invalidateNetworkObservations(incoming.networkKey)
          if (incoming.networkKey === this.walletNetworkKey) this.chainReadState = null
        }
        return false
      }
      if (!this.canApplyChainReadState(incoming)) return false
      const state = { ...incoming, walletReady: incoming.walletReady === true }
      const network = state.networkKey
      const previous = this.networkReadStates[network]
      const generationChanged = !!previous && BigInt(state.generation) > BigInt(previous.generation)
      if (generationChanged || (previous?.walletReady === true && !state.walletReady)) {
        this.invalidateNetworkObservations(network)
      }
      this.networkReadStates[network] = state
      if (network === this.walletNetworkKey) this.chainReadState = state
      Object.values(this.nodeIndexStatus).forEach(status => {
        if (status.readState?.networkKey === network) status.readState = state
      })
      if (!isChainReadStateHealthy(state)) {
        const leios = this.leiosStatus as LeiosStatusValue | null
        if (leios?.target?.networkKey === network && leios.readState) this.leiosStatus = staleLeios(leios)
      }
      return true
    },

    invalidateNetworkObservations(networkKey: string) {
      this.networkInvalidations[networkKey] = (this.networkInvalidations[networkKey] ?? 0) + 1
      if (this.walletNetworkKey === networkKey) {
        this.chainStatusRequestId = null
      }
      const leios = this.leiosStatus as LeiosStatusValue | null
      if (leios?.target?.networkKey === networkKey && leios.readState) this.leiosStatus = staleLeios(leios)
      const pending = this.leiosStatusRequest
      if (pending && (!pending.networkKey || pending.networkKey === networkKey)) {
        this.leiosStatusRequest = { ...pending, invalidated: true }
      }
    },
    invalidateAllNetworkObservations() {
      const networks = new Set(Object.keys(this.networkReadStates))
      if (this.walletNetworkKey) networks.add(this.walletNetworkKey)
      const leios = this.leiosStatus as LeiosStatusValue | null
      if (leios?.target?.networkKey) networks.add(leios.target.networkKey)
      networks.forEach(network => this.invalidateNetworkObservations(network))
      this.networkReadStates = Object.fromEntries(
        Object.entries(this.networkReadStates).map(([network, state]) => [network, { ...state, walletReady: false }])
      )
      this.chainReadState = null
      this.chainStatusRequestId = null
      this.leiosStatusRequest = null
    },


    requestLeiosStatus(target: { nodeId: number; hostId: number; poolId?: string; networkKey?: string }) {
      if (!this.connected) return
      const requestId = generateUUID()
      const old = this.leiosStatus as LeiosStatusValue | null
      const networkKey = target.networkKey ?? this.nodeIndexStatus[target.nodeId]?.readState?.networkKey ?? null
      this.leiosStatusRequest = { requestId, nodeId: target.nodeId, hostId: target.hostId, networkKey, invalidated: false }
      if (old?.target?.nodeId === target.nodeId && old.readState) this.leiosStatus = staleLeios(old)
      this.leiosStatusError = null
      this.sendMessage('/jormanager/leios/status', { requestId, target })
    },


    requestChainStatus(networkKey: string) {
      this.chainStatusRequestId = generateUUID()
      this.sendMessage('/jormanager/chainstatus', { requestId: this.chainStatusRequestId, networkKey })
    },

    socketRequest<T>(
      destination: string,
      responseType: string,
      payload: Record<string, unknown>,
      timeoutMs = 60000
    ): Promise<T> {
      if (!this.stompClient?.connected) return Promise.reject(new Error('Not connected to the server'))
      const requestId = payload.requestId === undefined ? generateUUID() : payload.requestId
      if (typeof requestId !== 'string' || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(requestId)) {
        return Promise.reject(new Error('Invalid request ID'))
      }
      if (pendingRequests.has(requestId)) return Promise.reject(new Error('Request is already in flight'))
      return new Promise((resolve, reject) => {
        const timer = window.setTimeout(() => {
          pendingRequests.delete(requestId)
          reject(new Error('No response received; the operation outcome may be uncertain'))
        }, timeoutMs)
        const networkKey = responseType === 'governancesubmit' ? this.walletNetworkKey : null
        const target = payload.target && typeof payload.target === 'object'
          ? Object.fromEntries(Object.entries(payload.target).filter(([key]) => ['nodeId', 'hostId', 'networkKey', 'poolId'].includes(key)))
          : undefined
        pendingRequests.set(requestId, { type: responseType, nodeId: payload.nodeId, hostId: payload.hostId, action: payload.action,
          keyId: responseType === 'leios_registration_submitted' || responseType === 'leios_key_installation' ? payload.keyId : undefined,
          networkKey, target, resolve: value => resolve(value as T), reject, timer })
        try {
          this.sendMessage(destination, { ...payload, requestId })
        } catch (error) {
          clearTimeout(timer)
          pendingRequests.delete(requestId)
          reject(error instanceof Error ? error : new Error(String(error)))
        }
      })
    },

    settleLegacyRequest(type: string, outcome: { data?: string; error?: string; code?: string }) {
      const legacyMap = getLegacyMap(this.$state)
      const pending = legacyMap.get(type)
      if (!pending) return
      clearTimeout(pending.timer)
      legacyMap.delete(type)
      if (outcome.data !== undefined) {
        pending.resolve(outcome.data)
      } else {
        const error = new Error(outcome.error || 'Operation failed') as Error & { code?: string }
        error.code = outcome.code
        pending.reject(error)
      }
    },

    legacyStompRequest(
      endpoint: string,
      responseType: string,
      payload?: unknown,
      options?: { deletingId?: number | null; onCleanup?: () => void }
    ): Promise<string> {
      if (!this.connected && !this.stompClient?.connected) {
        options?.onCleanup?.()
        return settledRejection(new Error('Not connected to the server'))
      }
      const legacyMap = getLegacyMap(this.$state)
      if (legacyMap.has(responseType)) {
        return settledRejection(new Error('Request is already in flight'))
      }
      const promise = new Promise<string>((resolve, reject) => {
        const timer = window.setTimeout(() => {
          legacyMap.delete(responseType)
          options?.onCleanup?.()
          reject(new Error('No response received; the operation outcome may be uncertain'))
        }, 60000)
        legacyMap.set(responseType, {
          resolve,
          reject,
          timer,
          deletingId: options?.deletingId ?? null
        })
        try {
          const previousToast = this.toastError
          this.sendMessage(endpoint, payload)
          if (
            this.toastError !== previousToast &&
            this.toastError?.title === 'Connection Offline'
          ) {
            clearTimeout(timer)
            legacyMap.delete(responseType)
            options?.onCleanup?.()
            reject(new Error('Not connected to the server'))
          }
        } catch (error) {
          clearTimeout(timer)
          legacyMap.delete(responseType)
          options?.onCleanup?.()
          reject(error instanceof Error ? error : new Error(String(error)))
        }
      })
      return toSafeActionPromise(promise)
    },

    submitTransaction(request: unknown): Promise<string> {
      if (!this.connected) return settledRejection(new Error('Not connected to the server'))
      if (this.walletSubmitting) return settledRejection(new Error('Request is already in flight'))
      this.walletSubmitting = true
      return this.legacyStompRequest('/jormanager/submittransaction', 'submittransaction', request, {
        onCleanup: () => { this.walletSubmitting = false }
      })
    },

    updateStakingAddress(request: unknown): Promise<string> {
      if (!this.connected) return settledRejection(new Error('Not connected to the server'))
      if (this.stakingSubmitting) return settledRejection(new Error('Request is already in flight'))
      this.stakingSubmitting = true
      return this.legacyStompRequest('/jormanager/updatestakingaddress', 'updatestakingaddress', request, {
        onCleanup: () => { this.stakingSubmitting = false }
      })
    },

    submitGovernance(requestId: string, request: unknown, spendingPassword: string): Promise<TransactionResult> {
      return this.socketRequest<TransactionResult>('/jormanager/governancesubmit', 'governancesubmit', { requestId, request, spendingPassword })
    },

    calculateSendAdaFees(request: { uuid: string; [key: string]: unknown }) {
      if (!this.connected) return
      this.requestFeesUUID = request.uuid
      this.sendMessage('/jormanager/calculatefee', request)
    },

    invalidateSendAdaFees() {
      this.requestFeesUUID = ''
      this.responseFeesUUID = ''
      this.planSelectionMode = 'STANDARD'
      this.planInputCount = 0
      this.planOutputCount = 0
      this.planEstimatedTxSize = 0
    },

    requestAppVersion() {
      this.sendMessage('/jormanager/version')
    },

    requestHosts() {
      if (this.stompClient?.connected && this.hosts.length === 0) {
        this.hostsLoading = true
      }
      this.sendMessage('/jormanager/hosts')
    },

    requestHostDefaults() {
      this.sendMessage('/jormanager/host/defaults')
    },

    requestNodes() {
      if (this.stompClient?.connected && this.nodes.length === 0) {
        this.nodesLoading = true
      }
      this.sendMessage('/jormanager/nodes')
    },

    addHost(host: Host) {
      this.sendMessage('/jormanager/addhost', host)
    },

    runHostPreflight(requestId: string, hostId?: number | null): Promise<HostPreflightResult> {
      const payload: Record<string, unknown> = { requestId }
      if (hostId != null) {
        payload.hostId = hostId
      }
      return this.socketRequest<HostPreflightResult>(
        '/jormanager/host/preflight',
        'host_preflight',
        payload
      )
    },

    deleteHost(requestId: string, hostId: number, spendingPassword: string): Promise<HostDeleteResult> {
      return this.socketRequest<HostDeleteResult>(
        '/jormanager/host/delete',
        'host_deleted',
        { requestId, hostId, spendingPassword }
      )
    },

    updateHostFingerprint(
      requestId: string,
      payload: {
        hostId: number
        action: 'reset' | 'accept' | 'update'
        fingerprint?: string | null
        spendingPassword: string
      }
    ): Promise<HostFingerprintResult> {
      return this.socketRequest<HostFingerprintResult>(
        '/jormanager/host/fingerprint',
        'host_fingerprint_updated',
        { requestId, ...payload }
      )
    },

    requestFileOptions() {
      this.sendMessage('/jormanager/file_options')
    },


    createNode(formNode: unknown) {
      this.sendMessage('/jormanager/createnode', formNode)
    },

    createWalletEntry(formWallet: unknown): Promise<string> {
      return this.legacyStompRequest('/jormanager/createwalletentry', 'createwalletentry', formWallet)
    },

    requestBlocks() {
      if (this.stompClient?.connected && this.blocks.length === 0) {
        this.blocksLoading = true
      }
      this.sendMessage('/jormanager/blocks')
    },

    requestLeiosActivity(force = false) {
      if (!force) {
        if (this.leiosActivityLoading) return
        const knownEra = this.leiosActivity?.era
        if (knownEra && knownEra.toLowerCase() !== 'dijkstra') return
      }
      if (this.stompClient?.connected && !this.leiosActivity) {
        this.leiosActivityLoading = true
      }
      this.sendMessage('/jormanager/leios/activity', { requestId: generateUUID() })
    },

    requestLeiosEpochActivity(epoch: number | null) {
      if (epoch == null) {
        this.leiosEpochActivity = null
        this.leiosEpochActivityLoading = false
        this.leiosEpochActivityError = null
        this.leiosEpochActivityRequestId = null
        return
      }
      const requestId = generateUUID()
      this.leiosEpochActivity = null
      this.leiosEpochActivityError = null
      this.leiosEpochActivityRequestId = requestId
      if (this.stompClient?.connected) {
        this.leiosEpochActivityLoading = true
      }
      this.sendMessage('/jormanager/leios/activity', { requestId, epoch })
    },

    requestLeaderLogs(formLeaderLogs: unknown): Promise<string> {
      return this.legacyStompRequest('/jormanager/leaderlogs', 'leaderlogs', formLeaderLogs)
    },

    requestMetadata(nodeId: number) {
      this.sendMessage('/jormanager/getmetadata', String(nodeId))
    },

    deleteWalletItem(deleteRequest: unknown): Promise<string> {
      const deletingId =
        typeof deleteRequest === 'object' &&
        deleteRequest !== null &&
        'id' in deleteRequest &&
        typeof (deleteRequest as { id?: unknown }).id === 'number'
          ? (deleteRequest as { id: number }).id
          : null
      return this.legacyStompRequest('/jormanager/deletewalletentry', 'deletewalletentry', deleteRequest, {
        deletingId
      })
    },

    fetchWalletItems() {
      if (this.stompClient?.connected && this.walletItems.length === 0) {
        this.walletLoading = true
      }
      this.sendMessage('/jormanager/wallet')
    },

    async queryWalletEntryViaCli(
      walletId: number,
      options: { silentError?: boolean } = {}
    ): Promise<WalletItem | null> {
      if (!this.connected || this.walletCliQueryingIds.includes(walletId)) return null
      this.walletCliQueryingIds = [...this.walletCliQueryingIds, walletId]
      try {
        const response = await this.socketRequest<{ requestId: string; items: WalletItem[] }>(
          '/jormanager/wallet/query',
          'wallet_query',
          { walletIds: [walletId] },
          95000
        )
        return response.items?.[0] ?? null
      } catch (err) {
        const message = err instanceof Error ? err.message : 'Unable to query wallet balance from node.'
        if (!options.silentError) {
          this.toastError = { title: 'CLI Balance Query Error', message }
        }
        throw err
      } finally {
        this.walletCliQueryingIds = this.walletCliQueryingIds.filter(id => id !== walletId)
      }
    },

    stopWalletCliBatch() {
      this.walletCliBatchCancelRequested = true
    },

    async queryAllWalletsViaCli() {
      if (!this.connected || this.walletCliBatchActive) return
      const pendingIds = this.walletItems
        .filter(item => item.paymentAddrLovelace === null)
        .map(item => item.id)
      if (pendingIds.length === 0) return

      this.walletCliBatchActive = true
      this.walletCliBatchCancelRequested = false
      this.walletCliBatchCompleted = 0
      this.walletCliBatchTotal = pendingIds.length
      this.walletCliBatchCurrentName = null
      let failedCount = 0

      try {
        for (const walletId of pendingIds) {
          if (this.walletCliBatchCancelRequested || !this.connected || this.chainReadState?.walletReady) {
            break
          }
          const current = this.walletItems.find(item => item.id === walletId)
          if (!current || current.paymentAddrLovelace !== null) {
            this.walletCliBatchCompleted += 1
            continue
          }
          this.walletCliBatchCurrentName = current.name
          try {
            await this.queryWalletEntryViaCli(walletId, { silentError: true })
          } catch {
            failedCount += 1
          }
          this.walletCliBatchCompleted += 1
        }
        if (failedCount > 0 && !this.walletCliBatchCancelRequested) {
          this.toastWarn = {
            title: 'CLI Balance Query',
            message: `${failedCount} wallet${failedCount === 1 ? '' : 's'} failed to query via node CLI.`
          }
        }
      } finally {
        this.walletCliBatchActive = false
        this.walletCliBatchCurrentName = null
        this.walletCliBatchCancelRequested = false
      }
    },


    restartNodeByName(nodeName: string) {
      const node = this.nodes.find((n) => n.name === nodeName)
      if (node) {
        this.sendMessage('/jormanager/restartnode', String(node.id))
      }
    },

    rotateKesByName(rotateRequest: { name: string; spendingPassword: string }): Promise<string> {
      const node = this.nodes.find((n) => n.name === rotateRequest.name)
      if (!node) {
        return settledRejection(new Error(`Node not found: ${rotateRequest.name}`))
      }
      return this.legacyStompRequest('/jormanager/rotatekes', 'rotatekes', {
        id: node.id,
        spendingPassword: rotateRequest.spendingPassword
      })
    },

    downloadBackup(spendingPassword: string): Promise<string> {
      const filename = 'jormanager_backup.tar.age'
      const promise = (async (): Promise<string> => {
        let response: Response
        try {
          response = await fetch(this.backupDownloadUrl, {
            method: 'POST',
            headers: {
              'Content-Type': 'application/json',
              Accept: 'application/octet-stream, application/json'
            },
            body: JSON.stringify({ spendingPassword })
          })
        } catch (err) {
          const message = err instanceof Error && err.message.trim()
            ? err.message
            : 'Network error while requesting key backup.'
          this.toastError = { title: 'Download Backup Error', message }
          throw err instanceof Error ? err : new Error(message)
        }

        if (!response.ok) {
          let errorMessage = ''
          let errorCode: string | undefined
          const contentType = response.headers.get('content-type') || ''
          try {
            if (contentType.includes('application/json')) {
              const payload = (await response.json()) as { message?: unknown; code?: unknown }
              if (typeof payload?.message === 'string' && payload.message.trim()) {
                errorMessage = payload.message.trim()
              }
              if (typeof payload?.code === 'string' && payload.code.trim()) {
                errorCode = payload.code.trim()
              }
            } else {
              const text = (await response.text()).trim()
              if (text && !text.startsWith('<')) {
                errorMessage = text
              }
            }
          } catch {
            // Fall back to HTTP status message below
          }

          const isUnauthorized = response.status === 401 || response.status === 403
          if (!errorMessage) {
            errorMessage = isUnauthorized
              ? 'Invalid spending password!'
              : `Failed to download key backup (HTTP ${response.status}).`
          }
          const error = new Error(errorMessage) as Error & { code?: string; status?: number }
          error.code = errorCode || (isUnauthorized ? 'UNAUTHORIZED' : 'SERVER_ERROR')
          error.status = response.status
          this.toastError = { title: 'Download Backup Error', message: errorMessage }
          throw error
        }

        const blob = await response.blob()
        if (blob.size === 0) {
          const emptyMessage = 'Received empty key backup archive from server.'
          this.toastError = { title: 'Download Backup Error', message: emptyMessage }
          const emptyError = new Error(emptyMessage) as Error & { code?: string }
          emptyError.code = 'SERVER_ERROR'
          throw emptyError
        }

        const objectUrl = URL.createObjectURL(blob)
        try {
          const anchor = document.createElement('a')
          anchor.href = objectUrl
          anchor.download = filename
          anchor.rel = 'noopener'
          anchor.style.display = 'none'
          document.body.appendChild(anchor)
          anchor.click()
          document.body.removeChild(anchor)
        } finally {
          window.setTimeout(() => {
            URL.revokeObjectURL(objectUrl)
          }, 0)
        }

        return filename
      })()
      return toSafeActionPromise(promise)
    },

    updateNodeColor(updateColorForm: unknown) {
      this.sendMessage('/jormanager/updatenodecolor', updateColorForm)
    },

    fetchTopology(requestId: string, nodeId?: number | null): Promise<TopologySnapshotResponse> {
      const payload: Record<string, unknown> = { requestId }
      if (nodeId != null) {
        payload.nodeId = nodeId
      }
      return this.socketRequest<TopologySnapshotResponse>(
        '/jormanager/topology',
        'topology_snapshot',
        payload
      )
    },

    saveNodeTopology(
      requestId: string,
      payload: { nodeId: number; topologyJson: string; spendingPassword: string }
    ): Promise<TopologySaveResult> {
      return this.socketRequest<TopologySaveResult>(
        '/jormanager/topology/save',
        'topology_saved',
        { requestId, ...payload }
      )
    },

    applyTopologyChanges(
      requestId: string,
      payload: { nodeIds?: number[]; spendingPassword: string }
    ): Promise<TopologyApplyResult> {
      return this.socketRequest<TopologyApplyResult>(
        '/jormanager/topology/apply',
        'topology_applied',
        { requestId, ...payload }
      )
    },

    updateNodePublicAlias(
      requestId: string,
      payload: { nodeId: number; publicAddress: string | null; publicPort?: number | null }
    ): Promise<TopologyUpdatePublicAliasResult> {
      return this.socketRequest<TopologyUpdatePublicAliasResult>(
        '/jormanager/topology/public-alias',
        'topology_public_alias_updated',
        { requestId, ...payload }
      )
    },

    inspectNodeConfig(
      requestId: string,
      nodeId: number,
      refreshCatalog = false
    ): Promise<NodeConfigInspectResponse> {
      return this.socketRequest<NodeConfigInspectResponse>(
        '/jormanager/node/config/inspect',
        'node_config_inspect',
        { requestId, nodeId, refreshCatalog }
      )
    },

    validateNodeConfig(
      requestId: string,
      nodeId: number,
      draftJson: string,
      forceRefreshSchema = false
    ): Promise<NodeConfigValidateResponse> {
      return this.socketRequest<NodeConfigValidateResponse>(
        '/jormanager/node/config/validate',
        'node_config_validate',
        { requestId, nodeId, draftJson, forceRefreshSchema }
      )
    },

    applyNodeConfig(
      requestId: string,
      payload: {
        nodeId: number
        spendingPassword: string
        expectedCurrentSha256: string
        draftJson: string
        deployCompanionFiles?: boolean
        targetCatalogFileId?: number | null
      }
    ): Promise<NodeConfigApplyResponse> {
      return this.socketRequest<NodeConfigApplyResponse>(
        '/jormanager/node/config/apply',
        'node_config_apply',
        { requestId, ...payload }
      )
    }
  }
})
