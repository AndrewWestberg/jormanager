import {
  formatDefaultValue,
  formatSchemaConstraint,
  type SchemaFieldDescriptor
} from '@/utils/configSchemaParser'

export interface CuratedFieldDoc {
  label?: string
  summary: string
  spoAdvice?: string
  caution?: string
  couplingNote?: string
  tier?: 'common' | 'standard' | 'advanced' | 'network-managed'
  unit?: string
}

export interface FieldHelpContent {
  title: string
  path: string
  summary: string
  spoAdvice?: string
  caution?: string
  couplingNote?: string
  unit?: string
  defaultLabel: string
  constraintLabel: string
  sourceLabel: 'Curated + $schema' | 'Curated SPO Guide' | 'Live $schema'
}

export const COMMON_SPO_PATHS = new Set<string>([
  'Consensus.ConsensusMode',
  'Consensus.PreparedForging',
  'Network.PeerSharing',
  'Network.MaxConcurrencyDeadline',
  'Network.MaxConcurrencyBulkSync',
  'Storage.LedgerDB.Snapshots',
  'Storage.LedgerDB.Backend',
  'HermodTracing',
  'Protocol.StartAsNonProducingNode'
])

export const SECTION_DOCS: Record<string, CuratedFieldDoc> = {
  Consensus: {
    label: 'Consensus & Block Production',
    summary: 'Controls how the node validates chains from genesis and prepares leadership blocks.',
    spoAdvice: 'GenesisMode protects syncing relays against long-range attacks; PreparedForging speeds up block forging on block producers.'
  },
  Network: {
    label: 'P2P Networking & Peer Targets',
    summary: 'Controls peer discovery, peer sharing, concurrent block fetching, inbound connection limits, and target peer counts for deadline and sync modes.',
    spoAdvice: 'Keep PeerSharing OFF on block-producing cores and ON for public relays. Blank peer targets automatically use cardano-node built-in defaults.'
  },
  Storage: {
    label: 'Storage & LedgerDB',
    summary: 'Controls where the blockchain database lives, which LedgerDB backend is used (in-memory vs on-disk LSM), and how often ledger snapshots are written.',
    spoAdvice: 'JorManager defaults to 4,320-slot intervals with 2 snapshots on disk for predictable restarts without excessive disk I/O.'
  },
  HermodTracing: {
    label: 'Logging, Metrics & Trace Forwarder',
    summary: 'Configures the trace-dispatcher (Hermod) logging backends, Prometheus metrics export, trace-forwarder queues, and per-namespace log severity.',
    spoAdvice: 'JorManager manages the Prometheus backend and forwarder automatically when creating or upgrading nodes; use namespace overrides to quiet noisy logs or debug specific subsystems.'
  },
  Mempool: {
    label: 'Mempool Capacity & Timeouts',
    summary: 'Controls maximum mempool byte capacity and optional soft/hard/capacity transaction submission timeouts.',
    spoAdvice: 'Leave omitted unless you have a specific mempool tuning requirement—cardano-node defaults follow protocol parameters.'
  },
  LocalConnections: {
    label: 'Local IPC & gRPC Connections',
    summary: 'Configures the local Ouroboros node socket and optional local or networked gRPC server (Unix socket, HTTP/2 TCP, or TLS).',
    spoAdvice: 'Keep gRPC bound to a Unix socket or 127.0.0.1 unless you explicitly secure external access with TLS.'
  },
  Leios: {
    label: 'Leios Protocol Options',
    summary: 'Configures Ouroboros Leios announcement age limits on networks where Leios is active.',
    spoAdvice: 'Leave omitted on standard networks to inherit consensus defaults (300s send / 600s receive).'
  },
  Peras: {
    label: 'Peras Fast-Finality Options',
    summary: 'Controls whether the Ouroboros Peras protocol extension is enabled on supported networks.',
    spoAdvice: 'Keep disabled unless operating on a network explicitly running Peras.'
  },
  Protocol: {
    label: 'Protocol & Genesis Identity',
    summary: 'Defines the network genesis files, their Blake2b-256 verification hashes, checkpoints, network magic requirement, and the standby non-producing safety switch.',
    caution: 'Genesis files, hashes, and RequiresNetworkMagic define your chain identity. Keep this section locked unless you are intentionally performing a network/genesis change.'
  },
  Testing: {
    label: 'Hard-Fork Testing Overrides',
    summary: 'Testnet-only switches that force era transitions at specific epochs or protocol versions.',
    caution: 'Never alter hard-fork epoch numbers on mainnet or public testnets—these are managed by upstream network configs.'
  }
}

export const CURATED_FIELD_DOCS: Record<string, CuratedFieldDoc> = {
  // Consensus
  'Consensus.ConsensusMode': {
    label: 'Consensus Mode',
    summary: 'Selects between Ouroboros Praos and Ouroboros Genesis chain selection rules while catching up from an older chain state.',
    spoAdvice: 'GenesisMode lets relays sync safely from scratch without trusting checkpoints; PraosMode is traditional and requires trusting peers during initial sync. Both behave identically once near the chain tip.',
    tier: 'common'
  },
  'Consensus.PreparedForging': {
    label: 'Prepared Forging',
    summary: 'Pre-computes the block header and mempool payload roughly one slot before a scheduled leadership slot so the block can be diffused with minimal latency.',
    spoAdvice: 'Recommended ON (default) for block-producing cores. If an upstream block arrives right before your slot, cardano-node discards the prepared draft and re-forges on top of the new tip—so it does not create forks.',
    tier: 'common'
  },
  'Consensus.LowLevelGenesisOptions': {
    label: 'Low-Level Genesis Options',
    summary: 'Fine-grained tuning knobs for Ouroboros Genesis (Limit on Eagerness, Limit on Patience, Genesis Density Disconnection, and ChainSync Jumping).',
    caution: 'Only applies in GenesisMode. Incorrect values can cause premature peer disconnects or slow sync.',
    tier: 'advanced'
  },
  'Consensus.LowLevelGenesisOptions.EnableLoEAndGDD': {
    label: 'Enable LoE & GDD',
    summary: 'Enables the Limit on Eagerness and Genesis Density Disconnection defenses against adversarial alternative chains during sync.',
    tier: 'advanced'
  },
  'Consensus.LowLevelGenesisOptions.EnableLoP': {
    label: 'Enable Limit on Patience',
    summary: 'Disconnects peers that fail to deliver headers fast enough during Genesis sync using a token bucket.',
    tier: 'advanced'
  },
  'Consensus.LowLevelGenesisOptions.EnableCSJ': {
    label: 'Enable ChainSync Jumping',
    summary: 'Reduces CPU and bandwidth during Genesis sync by jumping across long header stretches from a single dynamo peer instead of downloading every header from all peers.',
    tier: 'advanced'
  },
  'Consensus.LowLevelGenesisOptions.CSJJumpSize': {
    label: 'CSJ Jump Size',
    summary: 'Number of slots per ChainSync jump when ChainSync Jumping is enabled.',
    unit: 'slots',
    tier: 'advanced'
  },
  'Consensus.LowLevelGenesisOptions.BlockFetchGracePeriod': {
    label: 'BlockFetch Grace Period',
    summary: 'Seconds to wait for BlockFetch to deliver blocks before Genesis considers a peer stalled.',
    unit: 'seconds',
    tier: 'advanced'
  },
  'Consensus.LowLevelGenesisOptions.GDDRateLimit': {
    label: 'GDD Rate Limit',
    summary: 'Minimum interval in seconds between Genesis Density Disconnection evaluations.',
    unit: 'seconds',
    tier: 'advanced'
  },

  // Network
  'Network.PeerSharing': {
    label: 'Peer Sharing',
    summary: 'Allows this node to share known peer addresses with other P2P peers and advertise itself in peer-sharing responses.',
    spoAdvice: 'Enable ON for public relays so the P2P network can discover your relay. Keep OFF on block-producing core nodes so your core IP is never gossiped.',
    caution: 'Enabling PeerSharing on a core node can expose its network address to untrusted peers.',
    tier: 'common'
  },
  'Network.MaxConcurrencyDeadline': {
    label: 'Max Concurrency (Deadline)',
    summary: 'Maximum number of peers the node will fetch blocks from in parallel when close to the chain tip (deadline mode).',
    spoAdvice: 'Higher values (e.g., 2–4) reduce tip-propagation latency when fetching competing blocks across multiple relays; 1 is the upstream conservative default.',
    tier: 'common'
  },
  'Network.MaxConcurrencyBulkSync': {
    label: 'Max Concurrency (Bulk Sync)',
    summary: 'Maximum number of peers used concurrently for downloading historical blocks during catch-up sync.',
    spoAdvice: 'Values of 1–2 balance sync speed and CPU/RAM usage. Very high values increase memory pressure during initial sync.',
    tier: 'common'
  },
  'Network.DiffusionMode': {
    label: 'Diffusion Mode',
    summary: 'Determines whether the node only initiates outbound connections (InitiatorOnly) or also accepts inbound peer connections (InitiatorAndResponder).',
    spoAdvice: 'Use InitiatorAndResponder (default) for public relays and normal cores. InitiatorOnly is useful for private nodes behind NAT that should never accept inbound connections.',
    tier: 'standard'
  },
  'Network.TxSubmissionLogic': {
    label: 'Tx-Submission Logic',
    summary: 'Selects between the classic V1 inbound transaction submission protocol and the newer V2 logic with configurable request and unacknowledged windows.',
    spoAdvice: 'V1 is the node default. Select V2 only if you want to tune MaxTxIdsToRequest and MaxUnacknowledgedTxIds for high-throughput mempool traffic.',
    tier: 'standard'
  },
  'Network.TxSubmissionLogic.V2.MaxTxIdsToRequest': {
    label: 'Max TxIds to Request',
    summary: 'Maximum number of transaction IDs the node requests from a peer in a single V2 tx-submission batch.',
    unit: 'txids',
    tier: 'standard'
  },
  'Network.TxSubmissionLogic.V2.MaxUnacknowledgedTxIds': {
    label: 'Max Unacknowledged TxIds',
    summary: 'Sliding window cap on how many announced transaction IDs a single peer may keep unacknowledged at once under V2.',
    unit: 'txids',
    tier: 'standard'
  },
  'Network.AcceptedConnectionsLimit': {
    label: 'Accepted Connections Limit',
    summary: 'Protects the node from inbound connection floods by slowing down new connections above SoftLimit and rejecting them above HardLimit.',
    spoAdvice: 'Node defaults (HardLimit 512, SoftLimit 384, Delay 5s) work well for most relays; lower on constrained hosts.',
    tier: 'standard'
  },
  'Network.AcceptedConnectionsLimit.HardLimit': {
    label: 'Hard Connection Limit',
    summary: 'Absolute maximum number of simultaneous inbound connections accepted before new connections are refused.',
    unit: 'connections',
    tier: 'standard'
  },
  'Network.AcceptedConnectionsLimit.SoftLimit': {
    label: 'Soft Connection Limit',
    summary: 'Threshold of simultaneous inbound connections at which the node begins applying Delay to throttle new incoming peers.',
    unit: 'connections',
    tier: 'standard'
  },
  'Network.AcceptedConnectionsLimit.Delay': {
    label: 'Rate-Limit Delay',
    summary: 'Seconds to pause before accepting another inbound connection once SoftLimit is reached.',
    unit: 'seconds',
    tier: 'standard'
  },
  'Network.ResponderCoreAffinityPolicy': {
    label: 'Responder Core Affinity',
    summary: 'Controls whether inbound responder threads are pinned to specific CPU cores.',
    spoAdvice: 'Default NoResponderCoreAffinity lets the OS scheduler balance load automatically.',
    tier: 'advanced'
  },
  'Network.MinBigLedgerPeersForTrustedState': {
    label: 'Min Big Ledger Peers (Trusted State)',
    summary: 'Minimum number of active big-stake ledger peers required in GenesisMode before the node considers itself safely caught up.',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.ChainSyncIdleTimeout': {
    label: 'ChainSync Idle Timeout',
    summary: 'Seconds a ChainSync peer may remain idle without sending a new header before the node disconnects it.',
    unit: 'seconds',
    tier: 'advanced'
  },
  'Network.ProtocolIdleTimeout': {
    label: 'Protocol Idle Timeout',
    summary: 'Seconds an idle mini-protocol connection is kept open before being gracefully closed.',
    unit: 'seconds',
    tier: 'advanced'
  },
  'Network.TimeWaitTimeout': {
    label: 'TCP Time-Wait Timeout',
    summary: 'Seconds to hold a closed outbound connection slot in TIME_WAIT before reusing it.',
    unit: 'seconds',
    tier: 'advanced'
  },
  'Network.TxSubmissionInitDelay': {
    label: 'Tx-Submission Init Delay',
    summary: 'Seconds to wait before starting outbound tx-submission on a newly established connection.',
    unit: 'seconds',
    tier: 'advanced'
  },
  'Network.EgressPollInterval': {
    label: 'Egress Poll Interval',
    summary: 'Optional pacing interval in microseconds between outbound multiplexer writes (0 disables artificial pacing).',
    unit: 'microseconds',
    tier: 'advanced'
  },
  'Network.ExperimentalProtocolsEnabled': {
    label: 'Experimental Protocols',
    summary: 'Enables unreleased experimental P2P mini-protocol versions.',
    caution: 'Keep OFF on production mainnet and public testnets unless explicitly instructed for protocol testing.',
    tier: 'advanced'
  },
  'Network.DeadlineTargetNumberOfRootPeers': {
    label: 'Deadline Target: Root Peers',
    summary: 'Target number of root peers (local + public roots from topology.json) maintained when synced near the tip.',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.DeadlineTargetNumberOfKnownPeers': {
    label: 'Deadline Target: Known Peers',
    summary: 'Total target pool of known (cold + warm + hot) peers tracked when near the chain tip.',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.DeadlineTargetNumberOfEstablishedPeers': {
    label: 'Deadline Target: Established Peers',
    summary: 'Target number of warm + hot peers with open TCP connections when near the chain tip.',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.DeadlineTargetNumberOfActivePeers': {
    label: 'Deadline Target: Active Peers',
    summary: 'Target number of hot peers actively exchanging headers, blocks, and transactions when near the tip.',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.DeadlineTargetNumberOfKnownBigLedgerPeers': {
    label: 'Deadline Target: Known Big Ledger Peers',
    summary: 'Target number of high-stake ledger peers known to the node when near the tip.',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.DeadlineTargetNumberOfEstablishedBigLedgerPeers': {
    label: 'Deadline Target: Established Big Ledger Peers',
    summary: 'Target number of high-stake ledger peers with warm/hot connections when near the tip.',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.DeadlineTargetNumberOfActiveBigLedgerPeers': {
    label: 'Deadline Target: Active Big Ledger Peers',
    summary: 'Target number of high-stake ledger peers actively exchanging chain data when near the tip.',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.SyncTargetNumberOfRootPeers': {
    label: 'Sync Target: Root Peers',
    summary: 'Target number of root peers maintained while catching up in bulk-sync mode.',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.SyncTargetNumberOfKnownPeers': {
    label: 'Sync Target: Known Peers',
    summary: 'Total target number of known peers maintained while catching up in bulk-sync mode.',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.SyncTargetNumberOfEstablishedPeers': {
    label: 'Sync Target: Established Peers',
    summary: 'Target number of warm + hot peers while catching up in bulk-sync mode.',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.SyncTargetNumberOfActivePeers': {
    label: 'Sync Target: Active Peers',
    summary: 'Target number of active peers used to pull historical blocks while catching up.',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.SyncTargetNumberOfKnownBigLedgerPeers': {
    label: 'Sync Target: Known Big Ledger Peers',
    summary: 'Target number of known big-stake ledger peers during bulk sync (important in GenesisMode).',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.SyncTargetNumberOfEstablishedBigLedgerPeers': {
    label: 'Sync Target: Established Big Ledger Peers',
    summary: 'Target number of established big-stake ledger peers during bulk sync.',
    unit: 'peers',
    tier: 'standard'
  },
  'Network.SyncTargetNumberOfActiveBigLedgerPeers': {
    label: 'Sync Target: Active Big Ledger Peers',
    summary: 'Target number of active big-stake ledger peers during bulk sync.',
    unit: 'peers',
    tier: 'standard'
  },

  // Storage
  'Storage.DatabasePath': {
    label: 'Database Path',
    summary: 'Directory where cardano-node stores the chain database—either a single path or SplitDB with separate Immutable and Volatile paths (e.g., HDD + NVMe).',
    spoAdvice: 'Usually passed via the CLI `--database-path` flag by JorManager; leave unset unless you want SplitDB or an explicit config-level override.',
    tier: 'standard'
  },
  'Storage.DatabasePath.ImmutablePath': {
    label: 'Immutable DB Path',
    summary: 'Directory storing finalized immutable blocks (cold, append-mostly storage).',
    couplingNote: 'Required together with VolatilePath when using SplitDB.',
    tier: 'standard'
  },
  'Storage.DatabasePath.VolatilePath': {
    label: 'Volatile DB Path',
    summary: 'Directory storing recent unfinalized blocks and ledger state (fast SSD/NVMe recommended).',
    couplingNote: 'Required together with ImmutablePath when using SplitDB.',
    tier: 'standard'
  },
  'Storage.LedgerDB.Snapshots': {
    label: 'LedgerDB Snapshots',
    summary: 'Controls how often cardano-node writes ledger state snapshots to disk for fast restarts, or switches to Mithril snapshot cadence.',
    spoAdvice: 'JorManager recommends Interval = 4320 slots and NumOfDiskSnapshots = 2 for reliable ~1–2 minute restarts.',
    tier: 'common'
  },
  'Storage.LedgerDB.Snapshots.Interval': {
    label: 'Snapshot Interval',
    summary: 'Minimum number of slots elapsed before taking the next ledger snapshot on disk.',
    spoAdvice: '4320 slots (~72 minutes on mainnet/preprod/preview) is the JorManager default.',
    unit: 'slots',
    tier: 'common'
  },
  'Storage.LedgerDB.Snapshots.NumOfDiskSnapshots': {
    label: 'Snapshots Kept on Disk',
    summary: 'How many recent ledger snapshots to retain on disk for rollback safety and crash recovery.',
    spoAdvice: '2 snapshots provide a fallback copy if the newest snapshot is interrupted during a crash.',
    unit: 'snapshots',
    tier: 'common'
  },
  'Storage.LedgerDB.Snapshots.MinDelay': {
    label: 'Min Snapshot Delay',
    summary: 'Lower bound of randomized delay (in seconds) between snapshots to avoid synchronized disk spikes across nodes.',
    unit: 'seconds',
    tier: 'common'
  },
  'Storage.LedgerDB.Snapshots.MaxDelay': {
    label: 'Max Snapshot Delay',
    summary: 'Upper bound of randomized delay (in seconds) before forcing a ledger snapshot.',
    unit: 'seconds',
    tier: 'common'
  },
  'Storage.LedgerDB.Snapshots.Offset': {
    label: 'Snapshot Slot Offset',
    summary: 'Anchor slot offset used to phase-align periodic snapshots.',
    unit: 'slots',
    tier: 'common'
  },
  'Storage.LedgerDB.Snapshots.RateLimit': {
    label: 'Snapshot Rate Limit',
    summary: 'Minimum seconds that must pass between two consecutive disk snapshots.',
    unit: 'seconds',
    tier: 'common'
  },
  'Storage.LedgerDB.Backend': {
    label: 'LedgerDB Backend',
    summary: 'Chooses whether UTxO ledger tables live in RAM (V2InMemory) or on fast NVMe disk via LSM-trees (LSM) to drastically lower RAM usage.',
    spoAdvice: 'V2InMemory is the default and fastest when RAM is plentiful (24–32 GB+); LSM reduces memory footprint significantly on NVMe-backed hosts.',
    tier: 'common'
  },
  'Storage.LedgerDB.Backend.LSM.DatabasePath': {
    label: 'LSM Database Path',
    summary: 'Custom directory for the LSM-tree ledger tables (relative to volatile DB directory, or absolute; defaults to "lsm").',
    tier: 'common'
  },
  'Storage.LedgerDB.Backend.LSM.ExportPath': {
    label: 'LSM Snapshot Export Path',
    summary: 'Directory where LSM exports snapshots. Must reside on the same filesystem/volume as the LSM database so hard-linking succeeds.',
    caution: 'ExportPath must be on the same filesystem volume as the LSM database, or snapshot exports will fail.',
    tier: 'common'
  },
  'Storage.LedgerDB.QueryBatchSize': {
    label: 'Ledger Query Batch Size',
    summary: 'Number of UTxO entries read per chunk during large ledger state queries (e.g., stake snapshots or ledger dumps).',
    unit: 'entries',
    tier: 'standard'
  },

  // HermodTracing
  HermodTracing: {
    label: 'Hermod Tracing & Logging',
    summary: 'Inline trace-dispatcher configuration (or external tracing config file path) controlling log verbosity, Prometheus metrics, resource polling, and cardano-tracer forwarding.',
    spoAdvice: 'JorManager uses a quiet Notice profile by default while preserving PrometheusSimple metrics and trace forwarding.',
    tier: 'common'
  },
  'HermodTracing.TraceOptionForwarder.queueSize': {
    label: 'Forwarder Queue Size',
    summary: 'Maximum number of trace messages buffered in memory for cardano-tracer before dropping oldest messages.',
    spoAdvice: 'Upstream default is 128. Increasing it slightly absorbs short tracer hiccups without consuming much RAM.',
    unit: 'messages',
    tier: 'common'
  },
  'HermodTracing.TraceOptionForwarder.maxReconnectDelay': {
    label: 'Forwarder Max Reconnect Delay',
    summary: 'Maximum backoff interval in seconds when retrying a disconnected cardano-tracer socket.',
    unit: 'seconds',
    tier: 'common'
  },
  'HermodTracing.TraceOptionMetricsPrefix': {
    label: 'Metrics Prefix',
    summary: 'String prefix prepended to exported Prometheus metric names (e.g., "cardano.node.metrics.").',
    tier: 'common'
  },
  'HermodTracing.TraceOptionResourceFrequency': {
    label: 'Resource Polling Frequency',
    summary: 'How often (in milliseconds) the node collects CPU, memory, and GC resource metrics. Set to 0 to disable.',
    unit: 'ms',
    tier: 'common'
  },
  'HermodTracing.TraceOptions.root.severity': {
    label: 'Root Log Severity',
    summary: 'Baseline minimum severity logged across all namespaces unless overridden below.',
    spoAdvice: 'Notice keeps logs clean and readable in production; use Info or Debug temporarily when troubleshooting.',
    tier: 'common'
  },
  'HermodTracing.TraceOptions.root.detail': {
    label: 'Root Trace Detail',
    summary: 'Controls how much structured payload is serialized in each log message (DMinimal → DMaximum).',
    tier: 'common'
  },
  'HermodTracing.TraceOptions.root.maxFrequency': {
    label: 'Root Max Frequency',
    summary: 'Optional rate limiter capping repeated trace messages per second (0 disables rate limiting).',
    unit: 'msg/s',
    tier: 'common'
  },

  // Mempool
  'Mempool.CapacityBytesOverride': {
    label: 'Mempool Capacity Override',
    summary: 'Overrides the default mempool size (normally 2× max block body size) with an explicit byte limit.',
    unit: 'bytes',
    tier: 'standard'
  },
  'Mempool.Timeouts': {
    label: 'Coupled Mempool Timeouts',
    summary: 'Sets the soft, hard, and capacity timeouts (in seconds) that govern how long transaction submission waits when the mempool is busy.',
    couplingNote: 'The v5 schema requires all three timeout values (Soft, Hard, Capacity) to be set together—or all three omitted.',
    tier: 'standard'
  },
  'Mempool.MempoolTimeoutSoft': {
    label: 'Mempool Soft Timeout',
    summary: 'Soft timeout in seconds for adding transactions to the mempool before switching to stricter handling.',
    couplingNote: 'Must be configured together with MempoolTimeoutHard and MempoolTimeoutCapacity.',
    unit: 'seconds',
    tier: 'standard'
  },
  'Mempool.MempoolTimeoutHard': {
    label: 'Mempool Hard Timeout',
    summary: 'Hard timeout in seconds after which a stalled mempool transaction addition is aborted.',
    couplingNote: 'Must be configured together with MempoolTimeoutSoft and MempoolTimeoutCapacity.',
    unit: 'seconds',
    tier: 'standard'
  },
  'Mempool.MempoolTimeoutCapacity': {
    label: 'Mempool Capacity Timeout',
    summary: 'Timeout in seconds waiting for space in a full mempool before rejecting or delaying new submissions.',
    couplingNote: 'Must be configured together with MempoolTimeoutSoft and MempoolTimeoutHard.',
    unit: 'seconds',
    tier: 'standard'
  },

  // LocalConnections
  'LocalConnections.SocketPath': {
    label: 'Node IPC Socket Path',
    summary: 'Path to the local Ouroboros node-to-client Unix domain socket (normally supplied on the CLI by JorManager).',
    tier: 'standard'
  },
  'LocalConnections.gRPC': {
    label: 'gRPC Server Endpoint',
    summary: 'Configures the cardano-node v12 gRPC server over either a Unix domain socket, plaintext TCP (HTTP/2), or TLS-encrypted TCP.',
    couplingNote: 'GrpcSocketPath is mutually exclusive with GrpcListenPort, GrpcListenAddress, and TLS certificate fields.',
    tier: 'standard'
  },
  'LocalConnections.EnableGrpc': {
    label: 'Enable gRPC',
    summary: 'Turns on the built-in gRPC server in cardano-node.',
    tier: 'standard'
  },
  'LocalConnections.GrpcSocketPath': {
    label: 'gRPC Unix Socket Path',
    summary: 'Filesystem path for a local Unix domain socket serving gRPC (replaces legacy RpcSocketPath).',
    couplingNote: 'Cannot be combined with GrpcListenPort, GrpcListenAddress, or TLS certificate files.',
    tier: 'standard'
  },
  'LocalConnections.GrpcListenAddress': {
    label: 'gRPC Listen Address',
    summary: 'IP address the TCP gRPC server binds to (defaults to 127.0.0.1 for local-only access).',
    couplingNote: 'Requires GrpcListenPort and cannot be used with GrpcSocketPath.',
    tier: 'standard'
  },
  'LocalConnections.GrpcListenPort': {
    label: 'gRPC Listen Port',
    summary: 'TCP port (0–65535) for the gRPC HTTP/2 server.',
    couplingNote: 'Cannot be combined with GrpcSocketPath.',
    tier: 'standard'
  },
  'LocalConnections.GrpcTlsCertificateFile': {
    label: 'gRPC TLS Certificate File',
    summary: 'Path to the PEM-encoded server certificate used for gRPC over TLS.',
    couplingNote: 'Must be paired with GrpcTlsPrivateKeyFile and GrpcListenPort.',
    tier: 'standard'
  },
  'LocalConnections.GrpcTlsPrivateKeyFile': {
    label: 'gRPC TLS Private Key File',
    summary: 'Path to the PEM-encoded private key matching GrpcTlsCertificateFile.',
    couplingNote: 'Must be paired with GrpcTlsCertificateFile and GrpcListenPort.',
    tier: 'standard'
  },
  'LocalConnections.GrpcTlsChainCertificateFiles': {
    label: 'gRPC TLS Chain Certificates',
    summary: 'Optional list of intermediate CA certificate PEM files sent alongside the server certificate.',
    couplingNote: 'Requires GrpcTlsCertificateFile and GrpcTlsPrivateKeyFile.',
    tier: 'standard'
  },

  // Leios & Peras
  'Leios.AnnouncementAgeLimits': {
    label: 'Leios Announcement Age Limits',
    summary: 'Maximum age (in seconds) of Leios announcements the node will relay (Send) or accept from peers (Receive).',
    couplingNote: 'Both Receive and Send must be specified together, and Receive must exceed Send.',
    tier: 'advanced'
  },
  'Leios.AnnouncementAgeLimits.Receive': {
    label: 'Receive Age Limit',
    summary: 'Disconnects an upstream peer that relays a Leios announcement older than this many seconds (must be greater than Send).',
    unit: 'seconds',
    tier: 'advanced'
  },
  'Leios.AnnouncementAgeLimits.Send': {
    label: 'Send Age Limit',
    summary: 'Stops relaying or offering Leios announcements older than this many seconds.',
    unit: 'seconds',
    tier: 'advanced'
  },
  'Peras.PerasEnabled': {
    label: 'Enable Peras',
    summary: 'Enables the Ouroboros Peras fast-settlement voting extension when supported by the network.',
    caution: 'Keep OFF unless the network explicitly activates Peras.',
    tier: 'advanced'
  },

  // Protocol
  'Protocol.StartAsNonProducingNode': {
    label: 'Start as Non-Producing Node',
    summary: 'Starts a block-producing core node in safe standby mode—connected and synced, but refusing to mint blocks even if KES/VRF keys are loaded.',
    spoAdvice: 'Invaluable safety switch during failover testing, maintenance, or running a hot-standby backup block producer so two cores never double-sign a slot.',
    tier: 'common'
  },
  'Protocol.RequiresNetworkMagic': {
    label: 'Requires Network Magic',
    summary: 'Indicates whether peers must exchange a testnet magic number during handshake (RequiresNoMagic for mainnet, RequiresMagic for preprod/preview).',
    caution: 'Network-managed setting. Changing this mismatches your network genesis and prevents peering.',
    tier: 'network-managed'
  },
  'Protocol.CheckpointsFile': {
    label: 'Checkpoints File',
    summary: 'Relative filename of the network checkpoints JSON used to anchor chain validation.',
    tier: 'network-managed'
  },
  'Protocol.CheckpointsFileHash': {
    label: 'Checkpoints File Hash',
    summary: 'Blake2b-256 hex digest verifying the integrity of CheckpointsFile.',
    tier: 'network-managed'
  },

  // Testing
  'Testing.ExperimentalHardForksEnabled': {
    label: 'Experimental Hard Forks',
    summary: 'Allows the node to enter experimental era transitions configured via Test*HardForkAtEpoch/Version.',
    caution: 'Network-managed setting. Leave as provided by upstream network config.',
    tier: 'network-managed'
  }
}

/**
 * Strips trailing Haskell data-type / constructor lines emitted by upstream cardano-config
 * JSON schemas (e.g., `"Low-level Genesis tuning (GenesisMode only)\nGenesisConfigFlags"`).
 */
export function cleanSchemaDescription(raw: string): string {
  const trimmed = raw.trim()
  if (!trimmed) return ''
  const lines = trimmed
    .split(/\r?\n/)
    .map(l => l.trim())
    .filter(Boolean)
  if (lines.length > 1) {
    const last = lines[lines.length - 1]
    // Single PascalCase identifier on final line is an upstream Haskell type annotation
    if (/^[A-Z][A-Za-z0-9_]+$/.test(last)) {
      lines.pop()
    }
  }
  return lines.join(' ')
}

export function resolveFieldHelp(
  dotPath: string,
  descriptor?: SchemaFieldDescriptor | null,
  fallbackLabel?: string
): FieldHelpContent {
  const curated = CURATED_FIELD_DOCS[dotPath] ?? SECTION_DOCS[dotPath]
  const schemaSummary = descriptor?.description ? cleanSchemaDescription(descriptor.description) : ''

  const title =
    curated?.label ??
    descriptor?.title ??
    fallbackLabel ??
    dotPath.split('.').pop() ??
    dotPath

  const summary =
    curated?.summary ??
    (schemaSummary || 'Configured by cardano-node via this config.json key.')

  const defaultLabel = descriptor ? formatDefaultValue(descriptor) : 'Node built-in default'
  const constraintLabel = descriptor ? formatSchemaConstraint(descriptor) : 'See $schema'
  const sourceLabel: FieldHelpContent['sourceLabel'] = curated
    ? (descriptor ? 'Curated + $schema' : 'Curated SPO Guide')
    : 'Live $schema'

  return {
    title,
    path: dotPath.startsWith('Configuration.') ? dotPath : `Configuration.${dotPath}`,
    summary,
    spoAdvice: curated?.spoAdvice,
    caution: curated?.caution,
    couplingNote: curated?.couplingNote,
    unit: curated?.unit,
    defaultLabel,
    constraintLabel,
    sourceLabel
  }
}
