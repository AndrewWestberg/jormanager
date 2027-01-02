// Type definitions for JorManager store

export type ConnectionState = 'connecting' | 'connected' | 'reconnecting' | 'offline'

export interface Host {
  id?: number
  type: 'local' | 'remote'
  hostname: string
  sshUser: string
  sshPort: number
  sshPemPath: string
  cardanoCliPath: string
  cardanoNodePath: string
  nodeHomePath: string
  sshFingerprint?: string | null
  sshMismatchFingerprint?: string | null
  reachable?: boolean | null
  osRelease?: string | null
  systemdActive?: boolean | null
  systemdVersion?: string | null
  passwordlessSudo?: boolean | null
  cardanoNodeVersion?: string | null
  cardanoCliVersion?: string | null
  nodeHomeExists?: boolean | null
  sshLatencyMs?: number | null
  lastCheckedAt?: number | null
  preflightError?: string | null
}

export interface HostDefaultsData {
  localUser: string
}

export interface HostPreflightResult {
  requestId: string
  hostId?: number | null
  checkedCount: number
  skippedCount: number
  message: string
}

export interface HostDeleteResult {
  requestId: string
  hostId: number
  message: string
}

export interface HostKeyMismatchAlert {
  hostId?: number | null
  hostname: string
  sshPort: number
  expectedFingerprint: string
  receivedFingerprint: string
  message: string
}

export interface HostFingerprintResult {
  requestId: string
  hostId: number
  action: 'reset' | 'accept' | 'update'
  sshFingerprint: string | null
  message: string
}

export interface NodeRelay {
  addr: string
  port: number
}

export interface Node {
  id: number
  name: string
  host?: Host
  hostId?: number | null
  parentId?: number | null
  status?: string
  color: string
  type?: string
  poolId?: string | null
  isDefault?: boolean
  isDeleted?: boolean
  kesExpireTimeSec?: number | null
  kesPendingRestart?: boolean
  topologyPendingReload?: boolean
  leiosPendingRestart?: boolean
  configPendingRestart?: boolean
  leiosKeyStatus?: string | null
  scheduledRetirementEpoch?: number | null
  processorThreads?: number
  listen?: string
  port?: number
  tracingHost?: string | null
  tracingPort?: number | null
  genesisByronFileId?: number | null
  genesisShelleyFileId?: number | null
  genesisAlonzoFileId?: number | null
  genesisConwayFileId?: number | null
  genesisDijkstraFileId?: number | null
  configFileId?: number | null
  topologyFileId?: number | null
  peerSnapshotFileId?: number | null
  publicAddress?: string | null
  publicPort?: number | null
  registrationFeesAccountId?: number | null
  ownerStakingAccountId?: number | null
  rewardsStakingAccountId?: number | null
  poolPledge?: number | string | null
  poolCost?: number | string | null
  poolMargin?: number | string | null
  relays?: NodeRelay[]
  [key: string]: unknown
}

export interface DisplayNode {
  id: number
  color: string
  name: string
  poolId?: string | null
  type?: string
  host: string
  isDefault?: boolean
  kesExpireTimeSec?: number | null
  kesPendingRestart?: boolean
  leiosPendingRestart?: boolean
  configPendingRestart?: boolean
  leiosKeyStatus?: string | null
  scheduledRetirementEpoch?: number | null
}

export interface BlockLeiosMetadata {
  announcedEbHash?: string | null
  announcedEbSize?: number | null
  announcedEbStatus?: 'pending' | 'certified' | 'uncertified' | string | null
  announcedEbTxCount?: number | null
  announcedEbTxBytes?: number | null
  certifiedByBlockHash?: string | null
  certifiedAtSlot?: number | null
  certifiedEbHash?: string | null
  certifiedEbTxCount?: number | null
  certifiedEbTxBytes?: number | null
  certifiedEbProducerPoolId?: string | null
  directTxCount?: number
  endorsedTxCount?: number
}

export interface LeiosActivityScopeSummary {
  announcedEbs: number
  certifiedEbs: number
  uncertifiedEbs: number
  pendingEbs: number
  certRbs: number
  endorsedTxs: number
  directTxs: number
  endorsedBytes: number
}

export interface LeiosVoteSummary {
  votesCast: number
  distinctEbsVoted: number
  votesSkipped: number
  skipReasons?: Record<string, number>
  lastVoteAt?: string | null
  lastVoteSlot?: number | null
}

export interface LeiosEntryVoteSummary {
  votesCast: number
  seats: number[]
  votesSkipped: number
  skipReasons: string[]
  nodeNames: string[]
}

export interface LeiosPoolReadinessSummary {
  totalPools: number
  blsActivePools: number
  committeeSelectedPools: number
  committeeCheckedPools: number
  tracingConfiguredProducers: number
  totalProducers: number
  pendingRestartProducers: number
}

export interface LeiosActivitySummary {
  epoch: number | null
  myPools: LeiosActivityScopeSummary
  network: LeiosActivityScopeSummary
  myVotes?: LeiosVoteSummary | null
}

export interface LeiosActivityEntry {
  slot: number
  epoch: number
  slotInEpoch: number
  at: string
  height: number
  blockHash: string
  poolId: string
  poolName: string | null
  isMine: boolean
  leios: BlockLeiosMetadata
  myVotes?: LeiosEntryVoteSummary | null
}

export interface LeiosActivitySnapshot {
  requestId?: string | null
  requestedEpoch?: number | null
  networkKey?: string | null
  era?: string | null
  currentEpoch?: number | null
  readiness?: LeiosPoolReadinessSummary | null
  availableEpochs?: number[]
  summary: LeiosActivitySummary
  recent: LeiosActivityEntry[]
}

export interface NodeLeiosStats {
  dbVolatileEbs?: number | null
  dbImmutableEbs?: number | null
  dbCopiedEbs?: number | null
  dbEvictedEbs?: number | null
  dbWalBytes?: number | null
  dbWritesAbandoned?: number | null
  fetchBodyGoodBytes?: number | null
  fetchBodyExtraBytes?: number | null
  fetchBodyInvalidBytes?: number | null
  fetchBodyEvictedBytes?: number | null
  fetchTxsGoodBytes?: number | null
  fetchTxsExtraBytes?: number | null
  fetchTxsInvalidBytes?: number | null
  fetchTxsEvictedBytes?: number | null
  ebsForged?: number | null
  certRbsForged?: number | null
  votesCast?: number | null
  votesSkipped?: number | null
  quorumCertified?: number | null
  quorumMissed?: number | null
  aggregationFailures?: number | null
  dbWarnings?: number | null
  lastVoteAt?: string | null
}

export interface LeiosLiveEventView {
  type: string
  namespace: string
  timestamp: string
  slot?: number | null
  ebHash?: string | null
  rbHash?: string | null
  detail?: string | null
}

export interface LeiosNodeLiveTelemetry {
  nodeId: number
  nodeName?: string | null
  ebsForged: number
  certRbsForged: number
  votesCast: number
  votesSkipped: number
  votesSkippedByReason: Record<string, number>
  quorumCertified: number
  quorumMissed: number
  aggregationFailures: number
  dbWarnings: number
  lastEbForgedAt?: string | null
  lastEbForgedSlot?: number | null
  lastEbForgedHash?: string | null
  lastVoteAt?: string | null
  lastVoteSlot?: number | null
  lastNotVotedAt?: string | null
  lastNotVotedReason?: string | null
  lastWarningAt?: string | null
  lastWarningDetail?: string | null
  recentEvents: LeiosLiveEventView[]
  scopedToProducer?: boolean
}

export interface Block {
  id?: number | null
  at?: string
  pool?: string
  host?: string
  slot: number
  epoch: number
  slotInEpoch?: number
  hash?: string
  blockHash?: string
  status?: string
  leios?: BlockLeiosMetadata | null
  [key: string]: unknown
}

export interface FileOption {
  value: number
  text: string
  minNodeVersion?: string | null
  [key: string]: unknown
}

export type SelectionMode = 'STANDARD' | 'DEFRAGMENT'

export interface WalletItem {
  id: number
  name: string
  type?: string
  paymentAddr?: string
  paymentAddress?: string
  hasPaymentKeys?: boolean
  paymentAddrUtxoCount?: number | null
  paymentAddrLovelace: string | null
  stakingAddr?: string | null
  stakingAddress?: string
  stakingAddrRegistered?: boolean | null
  stakingAddrLovelace: string | null
  nativeAssetMap: Record<string, string> | null
  [key: string]: unknown
}


export interface ChainPoint { slot: string; hash: string }
export interface ChainReadState {
  networkKey: string
  status: string
  walletReady: boolean
  generation: string
  reason: string | null
  observedTip: ChainPoint | null
  lastCompletePoint: ChainPoint | null
  syncedBlockHeight?: number | null
  observedTipHeight?: number | null
}

export interface LedgerReplayCoverage {
  networkKey: string
  readState: ChainReadState
  genesisVerifiedAndSeeded: boolean
  retainedAdoptedInclusions: string
  unassignedLegacyOutputs: string
  replayAnchor: string
  recovery: string
}

export interface NodeIndexStatus {
  readState: ChainReadState | null
  replay: LedgerReplayCoverage | null
  error: string | null
}

export interface TransactionResult {
  requestId: string
  txId: string
  networkKey: string
  era: string
  fee: string
  deposit: string
  refund: string
  state: string
}

export interface PoolRetirementResult extends TransactionResult {
  nodeId: number
}

export interface PoolRegistrationResult extends PoolRetirementResult {
  action: string
  keyId: number | null
}

export interface SeriesDataPoint {
  name: string
  data: [number, number | null][]
}

export interface KESSeries {
  name: string
  data: number[]
}

export interface NodeStatEvent {
  nodeName: string
  timestamp: number
  blockHeight: number | null
  peers: number | null
  incomingPeers: number | null
  remainingKESPeriods: number | null
  epoch: number | null
  slotInEpoch: number | null
  epochLength: number
  txsProcessed: number | null
  color: string
  default?: boolean
  isDefault?: boolean
  leios?: NodeLeiosStats | null
}

export interface Toast {
  title: string
  message: string
  variant?: 'success' | 'warning' | 'danger' | 'info'
}

export interface AppVersionData {
  version: string
  mp: boolean
  minUTxOValue: number
  localUser?: string
}

export interface TxFeeData {
  txFee: string
  tokenFees: string[]
  tokenKeepFee: string
  tokenLocked: string
  uuid: string
  selectionMode?: SelectionMode
  inputCount?: number
  outputCount?: number
  estimatedTxSize?: number
}

export interface TopologyAccessPoint {
  address: string
  port: number
}

export interface TopologyLocalRoot {
  accessPoints: TopologyAccessPoint[]
  advertise: boolean
  valency: number
  warmValency?: number | null
  hotValency?: number | null
  trustable?: boolean
  diffusionMode?: 'InitiatorOnly' | 'InitiatorAndResponder'
}

export interface TopologyPublicRoot {
  accessPoints: TopologyAccessPoint[]
  advertise: boolean
  valency?: number | null
}

export interface TopologyDocument {
  bootstrapPeers: TopologyAccessPoint[] | null
  localRoots: TopologyLocalRoot[]
  publicRoots: TopologyPublicRoot[]
  useLedgerAfterSlot: number | null
  peerSnapshotFile?: string | null
  [key: string]: unknown
}

export interface TopologyChildPoolSummary {
  id: number
  name: string
  poolId?: string | null
  relays: NodeRelay[]
}

export interface TopologyRelayDrift {
  poolName: string
  poolNames?: string[]
  addr: string
  port: number
  suggestedNodeId?: number | null
  suggestedNodeName?: string | null
}

export interface NodeTopologySnapshot {
  nodeId: number
  nodeName: string
  nodeType: string
  hostId: number
  hostname: string
  listen: string
  port: number
  publicAddress?: string | null
  publicPort?: number | null
  color: string
  source: 'remote' | 'unreachable' | 'missing_remote'
  error?: string | null
  remoteTopologyJson?: string | null
  dbTopologyJson?: string | null
  configPeerSharing?: boolean | null
  peerSnapshotPresent?: boolean | null
  peerSnapshotFile?: string | null
  dbHashMismatch: boolean
  dirty: boolean
  childPools: TopologyChildPoolSummary[]
  relayDrift: TopologyRelayDrift[]
}

export interface TopologySnapshotResponse {
  requestId: string
  nodes: NodeTopologySnapshot[]
}

export interface TopologySaveResult {
  requestId: string
  nodeId: number
  topologyFileId: number
  topologyJson: string
  dirty: boolean
  message: string
}

export interface TopologyUpdatePublicAliasResult {
  requestId: string
  nodeId: number
  publicAddress?: string | null
  publicPort?: number | null
  message: string
}

export interface TopologyApplyNodeResult {
  nodeId: number
  nodeName: string
  reloaded: boolean
  pid?: number | null
  error?: string | null
}

export interface TopologyApplyResult {
  requestId: string
  results: TopologyApplyNodeResult[]
  message: string
}

export interface ToAccount {
  account: number
  currency: string
  type: 'amount' | 'percent'
  amount: number | null
  percent: number | null
  tokenFee?: number
  isFeePayer?: boolean
}

export interface SendAdaForm {
  isClaim: boolean
  toAccounts: ToAccount[]
  [key: string]: unknown
}

export interface SchemaValidationIssue {
  path: string
  message: string
  severity: 'error' | 'warning' | string
}

export interface NodeConfigMigrationItem {
  id: string
  sourcePath?: string | null
  targetPath?: string | null
  oldValue?: string | null
  newValue?: string | null
  description: string
}

export interface UnresolvedMigrationItem {
  id: string
  sourcePath: string
  valueJson: string
  reason: string
  suggestedTargetPaths: string[]
}

export interface CompanionFilePlan {
  filename: string
  catalogFileId?: number | null
  catalogFileName?: string | null
  expectedHash?: string | null
  currentHash?: string | null
  status: 'ALREADY_PRESENT_MATCHING' | 'WILL_DEPLOY' | 'WILL_REPLACE' | 'MISSING_IN_CATALOG' | string
}

export interface ConfigMigrationPlan {
  proposedJson: string
  targetCatalogFileId: number
  targetCatalogFileName: string
  targetSchemaUrl?: string | null
  targetSchemaVersion?: number | null
  targetMinNodeVersion?: string | null
  targetSchemaJson?: string | null
  managedSettings: NodeConfigMigrationItem[]
  preservedCustomizations: NodeConfigMigrationItem[]
  upstreamUpdates: NodeConfigMigrationItem[]
  droppedObsoleteKeys: NodeConfigMigrationItem[]
  unresolvedItems: UnresolvedMigrationItem[]
  companionFiles: CompanionFilePlan[]
}

export interface NodeConfigInspectResponse {
  requestId: string
  nodeId: number
  nodeName: string
  nodeType: string
  hostId: number
  hostname: string
  hostCardanoNodeVersion?: string | null
  promPort: number
  prometheusListen: string
  tracingEnabled: boolean
  configPendingRestart: boolean
  rawJson: string
  sha256: string
  format: 'LEGACY_FLAT' | 'SCHEMA_ENVELOPE' | string
  schemaUrl?: string | null
  schemaVersion?: number | null
  schemaJson?: string | null
  minNodeVersion?: string | null
  detectedNetwork?: string | null
  upgradeAvailable: boolean
  upgradeReasons: string[]
  upstreamCatalogFileId?: number | null
  upstreamCatalogFileName?: string | null
  upstreamSchemaUrl?: string | null
  upstreamSchemaVersion?: number | null
  upstreamMinNodeVersion?: string | null
  validationValid: boolean
  validationSchemaFetchFailed: boolean
  validationIssues: SchemaValidationIssue[]
  migrationPlan?: ConfigMigrationPlan | null
}

export interface NodeConfigValidateResponse {
  requestId: string
  nodeId: number
  valid: boolean
  schemaUrl?: string | null
  schemaJson?: string | null
  schemaFetchFailed: boolean
  issues: SchemaValidationIssue[]
}

export interface NodeConfigApplyResponse {
  requestId: string
  nodeId: number
  backupPath: string
  deployedCompanionFiles: string[]
  newSha256: string
  configPendingRestart: boolean
  message: string
}
