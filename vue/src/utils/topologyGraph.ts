import ELK, {
  type ElkExtendedEdge,
  type ElkNode,
  type ElkPoint
} from 'elkjs/lib/elk.bundled.js'
import {
  isValidIpv4,
  isValidIpv6,
  normalizePeerAddress
} from '@/utils/topology'
import type {
  NodeTopologySnapshot,
  TopologyDocument
} from '@/types'

const LOOPBACK_ADDRESSES = new Set(['127.0.0.1', 'localhost', '::1', '0:0:0:0:0:0:0:1'])
const WILDCARD_BIND_ADDRESSES = new Set(['0.0.0.0', '::', '0:0:0:0:0:0:0:0'])

export type ManagedMatchVia = 'loopback' | 'hostname' | 'public' | 'lan'
export type EdgeRelation = 'bp-relay' | 'relay-mesh' | 'external'
export type EdgeKind = 'active' | 'dirty' | 'external'

export interface ManagedTargetMatch {
  target: NodeTopologySnapshot
  via: ManagedMatchVia
}

export interface TopologyManagedNodeData {
  kind: 'managed'
  nodeId: number
  snapshot: NodeTopologySnapshot
  tier: 0 | 1
  hostBadge: string
  hostAccentIndex: number
  hasUnsavedDraft: boolean
}

export interface TopologyExternalNodeData {
  kind: 'external'
  key: string
  tier: 2
  categoryLabel: string
  primaryAddress: string
  endpoints: string[]
  valency: number | null
  sourceNodeIds: number[]
}

export interface TopologyGraphNode {
  id: string
  type: 'managed' | 'external'
  tier: 0 | 1 | 2
  width: number
  height: number
  data: TopologyManagedNodeData | TopologyExternalNodeData
}

export interface TopologyMergedEdge {
  id: string
  source: string
  target: string
  relation: EdgeRelation
  kind: EdgeKind
  bidirectional: boolean
  via?: ManagedMatchVia
  label: string
  detail: string
  sourceNodeId: number
  targetNodeId: number | null
}

export interface TopologyGraphModel {
  nodes: TopologyGraphNode[]
  edges: TopologyMergedEdge[]
  externalCardCount: number
  relayMeshEdgeCount: number
}

export interface TopologyGraphOptions {
  showRelayMesh?: boolean
  showExternal?: boolean
}

export interface TopologyLayoutResult {
  positions: Record<string, { x: number; y: number }>
  edgeRoutes: Record<string, ElkPoint[]>
}

export function isLoopbackAddress(raw: string): boolean {
  const normalized = normalizePeerAddress(raw).toLowerCase()
  return LOOPBACK_ADDRESSES.has(normalized)
}

export function isWildcardBind(raw: string): boolean {
  const normalized = normalizePeerAddress(raw).toLowerCase()
  return WILDCARD_BIND_ADDRESSES.has(normalized)
}

function isIpAddress(value: string): boolean {
  return isValidIpv4(value) || isValidIpv6(value)
}

export function hostColorIndex(hostname: string): number {
  const key = hostname.trim().toLowerCase()
  let hash = 0
  for (let i = 0; i < key.length; i += 1) {
    hash = (hash * 31 + key.charCodeAt(i)) >>> 0
  }
  return hash % 6
}

/**
 * Resolves a peer address:port referenced in sourceSnap's topology.json to a
 * managed JorManager node, handling same-host loopback (127.0.0.1/localhost/::1),
 * exact host/listen/publicAlias matches, and unique short-hostname <-> LAN suffixes.
 */
export function resolveManagedTarget(
  sourceSnap: NodeTopologySnapshot,
  rawAddress: string,
  port: number,
  snapshots: NodeTopologySnapshot[]
): ManagedTargetMatch | null {
  const normalized = normalizePeerAddress(rawAddress).toLowerCase()
  if (!normalized) return null

  const candidates = snapshots.filter((snap) => snap.nodeId !== sourceSnap.nodeId)

  if (isLoopbackAddress(normalized)) {
    const match = candidates.find(
      (candidate) => candidate.hostId === sourceSnap.hostId && candidate.port === port
    )
    return match ? { target: match, via: 'loopback' } : null
  }

  for (const candidate of candidates) {
    const hostLower = candidate.hostname.trim().toLowerCase()
    const listenLower = normalizePeerAddress(candidate.listen).toLowerCase()
    const publicAddr = candidate.publicAddress
      ? normalizePeerAddress(candidate.publicAddress).toLowerCase()
      : null
    const publicPort = candidate.publicPort ?? candidate.port

    if (hostLower === normalized && candidate.port === port) {
      return { target: candidate, via: 'hostname' }
    }
    if (
      !isWildcardBind(listenLower) &&
      !isLoopbackAddress(listenLower) &&
      listenLower === normalized &&
      candidate.port === port
    ) {
      return { target: candidate, via: 'hostname' }
    }
    if (publicAddr && publicAddr === normalized && publicPort === port) {
      return { target: candidate, via: 'public' }
    }
  }

  // Unique DNS short-hostname <-> LAN/FQDN prefix match (e.g. handy <-> handy.lan)
  if (!isIpAddress(normalized)) {
    const matchingHostIds = new Set<number>()
    for (const candidate of candidates) {
      const hostLower = candidate.hostname.trim().toLowerCase()
      if (!hostLower || isIpAddress(hostLower) || isLoopbackAddress(hostLower)) continue
      if (normalized.startsWith(`${hostLower}.`) || hostLower.startsWith(`${normalized}.`)) {
        matchingHostIds.add(candidate.hostId)
      }
    }
    if (matchingHostIds.size === 1) {
      const [matchedHostId] = Array.from(matchingHostIds)
      const match = candidates.find(
        (candidate) => candidate.hostId === matchedHostId && candidate.port === port
      )
      if (match) {
        return { target: match, via: 'lan' }
      }
    }
  }

  return null
}

/**
 * Suggests the best peer address when linking two managed nodes:
 * uses 127.0.0.1 for co-located nodes on the same host, otherwise target hostname.
 */
export function recommendedLinkAddress(
  sourceSnap: NodeTopologySnapshot,
  targetSnap: NodeTopologySnapshot
): string {
  if (sourceSnap.hostId === targetSnap.hostId) {
    return '127.0.0.1'
  }
  return normalizePeerAddress(targetSnap.hostname)
}

function estimateManagedNodeHeight(snap: NodeTopologySnapshot): number {
  let height = 148
  if (snap.publicAddress) height += 20
  if (snap.dbHashMismatch || snap.relayDrift.length > 0) height += 26
  if (snap.childPools.length === 1) {
    height += 24
  } else if (snap.childPools.length > 1) {
    const rows = Math.ceil(snap.childPools.length / 3)
    height += 24 + rows * 24
  }
  return height
}

function estimateExternalNodeHeight(endpoints: string[]): number {
  const extraVisible = Math.min(3, Math.max(0, endpoints.length - 1))
  const overflowRow = endpoints.length > 4 ? 18 : 0
  return 82 + extraVisible * 18 + overflowRow
}

interface DirectedLinkInfo {
  from: NodeTopologySnapshot
  to: NodeTopologySnapshot
  ports: number[]
  valencies: number[]
  via: ManagedMatchVia
  dirty: boolean
}

function formatViaSuffix(via?: ManagedMatchVia): string {
  if (via === 'loopback') return ' · local'
  if (via === 'lan') return ' · LAN'
  return ''
}

function deduplicateEndpoints(
  points: Array<{ address: string; port: number }>
): { display: string[]; canonicalKey: string } {
  const seen = new Map<string, string>()
  for (const pt of points) {
    const normalizedDisplay = normalizePeerAddress(pt.address)
    if (!normalizedDisplay) continue
    const key = `${normalizedDisplay.toLowerCase()}:${pt.port}`
    if (!seen.has(key)) {
      seen.set(key, `${normalizedDisplay}:${pt.port}`)
    }
  }
  const canonicalKeys = Array.from(seen.keys()).sort()
  return {
    display: Array.from(seen.values()),
    canonicalKey: canonicalKeys.join('|')
  }
}

export function buildTopologyGraphModel(
  snapshots: NodeTopologySnapshot[],
  drafts: Record<number, TopologyDocument>,
  dirtyDraftIds: Set<number>,
  options: TopologyGraphOptions = {}
): TopologyGraphModel {
  const showRelayMesh = options.showRelayMesh ?? true
  const showExternal = options.showExternal ?? true

  const orderedSnapshots = [
    ...snapshots.filter((s) => s.nodeType === 'core'),
    ...snapshots
      .filter((s) => s.nodeType === 'relay')
      .sort((a, b) => {
        if (a.hostId !== b.hostId) return a.hostId - b.hostId
        return a.nodeName.localeCompare(b.nodeName)
      })
  ]

  const nodes: TopologyGraphNode[] = orderedSnapshots.map((snap) => {
    const tier: 0 | 1 = snap.nodeType === 'core' ? 0 : 1
    return {
      id: `node-${snap.nodeId}`,
      type: 'managed',
      tier,
      width: 264,
      height: estimateManagedNodeHeight(snap),
      data: {
        kind: 'managed',
        nodeId: snap.nodeId,
        snapshot: snap,
        tier,
        hostBadge: snap.hostname,
        hostAccentIndex: hostColorIndex(snap.hostname),
        hasUnsavedDraft: dirtyDraftIds.has(snap.nodeId)
      }
    }
  })

  // Collect managed-to-managed links and deduplicated external peer groups
  const managedPairs = new Map<
    string,
    {
      low: NodeTopologySnapshot
      high: NodeTopologySnapshot
      lowToHigh?: DirectedLinkInfo
      highToLow?: DirectedLinkInfo
    }
  >()

  const externalCards = new Map<string, TopologyExternalNodeData>()
  const externalEdges = new Map<string, TopologyMergedEdge>()

  const recordManagedLink = (
    from: NodeTopologySnapshot,
    to: NodeTopologySnapshot,
    port: number,
    valency: number,
    via: ManagedMatchVia,
    dirty: boolean
  ) => {
    if (from.nodeId === to.nodeId) return
    const fromTier = from.nodeType === 'core' ? 0 : 1
    const toTier = to.nodeType === 'core' ? 0 : 1
    const fromIsLow =
      fromTier < toTier || (fromTier === toTier && from.nodeId < to.nodeId)
    const low = fromIsLow ? from : to
    const high = fromIsLow ? to : from
    const pairKey = `${low.nodeId}--${high.nodeId}`

    let entry = managedPairs.get(pairKey)
    if (!entry) {
      entry = { low, high }
      managedPairs.set(pairKey, entry)
    }

    const slot = fromIsLow ? 'lowToHigh' : 'highToLow'
    const existingDir = entry[slot]
    if (!existingDir) {
      entry[slot] = {
        from,
        to,
        ports: [port],
        valencies: [valency],
        via,
        dirty
      }
    } else {
      if (!existingDir.ports.includes(port)) existingDir.ports.push(port)
      if (!existingDir.valencies.includes(valency)) existingDir.valencies.push(valency)
      existingDir.dirty = existingDir.dirty || dirty
    }
  }

  const recordExternalCard = (
    key: string,
    categoryLabel: string,
    endpoints: string[],
    valency: number | null,
    sourceNodeId: number
  ) => {
    const existing = externalCards.get(key)
    if (existing) {
      if (!existing.sourceNodeIds.includes(sourceNodeId)) {
        existing.sourceNodeIds.push(sourceNodeId)
      }
    } else {
      externalCards.set(key, {
        kind: 'external',
        key,
        tier: 2,
        categoryLabel,
        primaryAddress: endpoints[0],
        endpoints,
        valency,
        sourceNodeIds: [sourceNodeId]
      })
    }
  }

  for (const snap of orderedSnapshots) {
    const doc = drafts[snap.nodeId]
    if (!doc) continue
    const sourceDirty = snap.dirty || dirtyDraftIds.has(snap.nodeId)

    for (const group of doc.localRoots) {
      const externalPoints: Array<{ address: string; port: number }> = []

      for (const ap of group.accessPoints) {
        if (!ap.address.trim()) continue
        const resolved = resolveManagedTarget(snap, ap.address, ap.port, orderedSnapshots)
        if (resolved) {
          const targetDirty =
            resolved.target.dirty || dirtyDraftIds.has(resolved.target.nodeId)
          recordManagedLink(
            snap,
            resolved.target,
            ap.port,
            group.valency,
            resolved.via,
            sourceDirty || targetDirty
          )
        } else {
          externalPoints.push({ address: ap.address, port: ap.port })
        }
      }

      if (externalPoints.length > 0) {
        const { display, canonicalKey } = deduplicateEndpoints(externalPoints)
        if (display.length > 0) {
          const extKey = `ext-local-${canonicalKey}`
          recordExternalCard(extKey, 'LOCAL EXTERNAL ROOT', display, group.valency, snap.nodeId)
          const edgeId = `ext-${snap.nodeId}-${extKey}`
          if (!externalEdges.has(edgeId)) {
            externalEdges.set(edgeId, {
              id: edgeId,
              source: `node-${snap.nodeId}`,
              target: extKey,
              relation: 'external',
              kind: 'external',
              bidirectional: false,
              label: `:${externalPoints[0].port} (V${group.valency})`,
              detail: `${snap.nodeName} → ${display.join(', ')}`,
              sourceNodeId: snap.nodeId,
              targetNodeId: null
            })
          }
        }
      }
    }

    for (const group of doc.publicRoots) {
      const externalPoints: Array<{ address: string; port: number }> = []
      for (const ap of group.accessPoints) {
        if (!ap.address.trim()) continue
        const resolved = resolveManagedTarget(snap, ap.address, ap.port, orderedSnapshots)
        if (resolved) {
          const targetDirty =
            resolved.target.dirty || dirtyDraftIds.has(resolved.target.nodeId)
          recordManagedLink(
            snap,
            resolved.target,
            ap.port,
            group.valency ?? 1,
            resolved.via,
            sourceDirty || targetDirty
          )
        } else {
          externalPoints.push({ address: ap.address, port: ap.port })
        }
      }
      if (externalPoints.length > 0) {
        const { display, canonicalKey } = deduplicateEndpoints(externalPoints)
        if (display.length > 0) {
          const extKey = `ext-public-${canonicalKey}`
          recordExternalCard(
            extKey,
            'PUBLIC ROOTS',
            display,
            group.valency ?? null,
            snap.nodeId
          )
          const edgeId = `pub-${snap.nodeId}-${extKey}`
          if (!externalEdges.has(edgeId)) {
            const firstPort = externalPoints[0].port
            externalEdges.set(edgeId, {
              id: edgeId,
              source: `node-${snap.nodeId}`,
              target: extKey,
              relation: 'external',
              kind: 'external',
              bidirectional: false,
              label:
                group.valency != null ? `:${firstPort} (V${group.valency})` : `:${firstPort} (Public)`,
              detail: `${snap.nodeName} → ${display.join(', ')}`,
              sourceNodeId: snap.nodeId,
              targetNodeId: null
            })
          }
        }
      }
    }

    if (Array.isArray(doc.bootstrapPeers) && doc.bootstrapPeers.length > 0) {
      const validPoints = doc.bootstrapPeers
        .filter((ap) => ap.address.trim())
        .map((ap) => ({ address: ap.address, port: ap.port }))
      const { display, canonicalKey } = deduplicateEndpoints(validPoints)
      if (display.length > 0) {
        const extKey = `ext-bootstrap-${canonicalKey}`
        recordExternalCard(extKey, 'BOOTSTRAP PEERS', display, null, snap.nodeId)
        const edgeId = `boot-${snap.nodeId}-${extKey}`
        if (!externalEdges.has(edgeId)) {
          externalEdges.set(edgeId, {
            id: edgeId,
            source: `node-${snap.nodeId}`,
            target: extKey,
            relation: 'external',
            kind: 'external',
            bidirectional: false,
            label: `:${validPoints[0].port} (Bootstrap)`,
            detail: `${snap.nodeName} → Bootstrap Peers (${display.length})`,
            sourceNodeId: snap.nodeId,
            targetNodeId: null
          })
        }
      }
    }
  }

  const edges: TopologyMergedEdge[] = []
  let relayMeshEdgeCount = 0

  for (const pair of managedPairs.values()) {
    const relation: EdgeRelation =
      pair.low.nodeType === 'core' || pair.high.nodeType === 'core'
        ? 'bp-relay'
        : 'relay-mesh'

    if (relation === 'relay-mesh') {
      relayMeshEdgeCount += 1
      if (!showRelayMesh) continue
    }

    const fwd = pair.lowToHigh
    const rev = pair.highToLow

    if (fwd && rev) {
      const kind: EdgeKind = fwd.dirty || rev.dirty ? 'dirty' : 'active'
      const via = fwd.via === 'loopback' || rev.via === 'loopback' ? 'loopback' : fwd.via
      const p1 = fwd.ports[0]
      const p2 = rev.ports[0]
      const portSummary = p1 === p2 ? `:${p1}` : `:${p1} / :${p2}`
      edges.push({
        id: `managed-${pair.low.nodeId}-${pair.high.nodeId}`,
        source: `node-${pair.low.nodeId}`,
        target: `node-${pair.high.nodeId}`,
        relation,
        kind,
        bidirectional: true,
        via,
        label: `↔ ${portSummary}${formatViaSuffix(via)}`,
        detail: `${pair.low.nodeName} (:${p2}) ↔ ${pair.high.nodeName} (:${p1})`,
        sourceNodeId: pair.low.nodeId,
        targetNodeId: pair.high.nodeId
      })
    } else {
      const single = (fwd ?? rev)!
      const kind: EdgeKind = single.dirty ? 'dirty' : 'active'
      const port = single.ports[0]
      const valency = single.valencies[0]
      edges.push({
        id: `managed-${single.from.nodeId}-${single.to.nodeId}`,
        source: `node-${single.from.nodeId}`,
        target: `node-${single.to.nodeId}`,
        relation,
        kind,
        bidirectional: false,
        via: single.via,
        label: `→ :${port} (V${valency})${formatViaSuffix(single.via)}`,
        detail: `${single.from.nodeName} → ${single.to.nodeName}:${port} (one-way)`,
        sourceNodeId: single.from.nodeId,
        targetNodeId: single.to.nodeId
      })
    }
  }

  const externalCardCount = externalCards.size
  if (showExternal) {
    for (const card of externalCards.values()) {
      nodes.push({
        id: card.key,
        type: 'external',
        tier: 2,
        width: 254,
        height: estimateExternalNodeHeight(card.endpoints),
        data: card
      })
    }
    for (const extEdge of externalEdges.values()) {
      edges.push(extEdge)
    }
  }

  return {
    nodes,
    edges,
    externalCardCount,
    relayMeshEdgeCount
  }
}

const elkInstance = new ELK()

function buildFallbackLayout(nodes: TopologyGraphNode[]): TopologyLayoutResult {
  const positions: Record<string, { x: number; y: number }> = {}
  const tiers: Record<number, TopologyGraphNode[]> = { 0: [], 1: [], 2: [] }
  for (const node of nodes) {
    tiers[node.tier].push(node)
  }
  const colX = [24, 410, 796]
  for (const tier of [0, 1, 2]) {
    let y = 24
    for (const node of tiers[tier]) {
      positions[node.id] = { x: colX[tier], y }
      y += node.height + 28
    }
  }
  return { positions, edgeRoutes: {} }
}

interface MeshSpan {
  edge: TopologyMergedEdge
  topY: number
  bottomY: number
  startY: number
  endY: number
  rightA: number
  rightB: number
}

function routeRelayMeshEdges(
  nodesById: Map<string, TopologyGraphNode>,
  positions: Record<string, { x: number; y: number }>,
  meshEdges: TopologyMergedEdge[]
): Record<string, ElkPoint[]> {
  if (meshEdges.length === 0) return {}

  // Distribute vertical anchor offsets per node so multiple mesh edges don't overlap on the same pixel
  const incidentByNode = new Map<string, string[]>()
  for (const edge of meshEdges) {
    const listA = incidentByNode.get(edge.source) ?? []
    listA.push(edge.id)
    incidentByNode.set(edge.source, listA)
    const listB = incidentByNode.get(edge.target) ?? []
    listB.push(edge.id)
    incidentByNode.set(edge.target, listB)
  }

  const getPortY = (nodeId: string, edgeId: string): number => {
    const node = nodesById.get(nodeId)
    const pos = positions[nodeId]
    if (!node || !pos) return 0
    const list = incidentByNode.get(nodeId) ?? [edgeId]
    const idx = Math.max(0, list.indexOf(edgeId))
    const count = list.length
    if (count === 1) return pos.y + node.height * 0.52
    const minY = pos.y + Math.min(32, node.height * 0.25)
    const maxY = pos.y + Math.max(node.height - 28, node.height * 0.78)
    return minY + ((maxY - minY) * idx) / (count - 1)
  }

  const spans: MeshSpan[] = []
  let maxRelayRight = 0
  for (const edge of meshEdges) {
    const nodeA = nodesById.get(edge.source)
    const nodeB = nodesById.get(edge.target)
    const posA = positions[edge.source]
    const posB = positions[edge.target]
    if (!nodeA || !nodeB || !posA || !posB) continue
    const rightA = posA.x + nodeA.width
    const rightB = posB.x + nodeB.width
    maxRelayRight = Math.max(maxRelayRight, rightA, rightB)
    const startY = Math.round(getPortY(edge.source, edge.id))
    const endY = Math.round(getPortY(edge.target, edge.id))
    spans.push({
      edge,
      topY: Math.min(startY, endY),
      bottomY: Math.max(startY, endY),
      startY,
      endY,
      rightA,
      rightB
    })
  }

  // Shortest spans get innermost lanes; non-overlapping spans share lanes
  spans.sort((a, b) => a.bottomY - a.topY - (b.bottomY - b.topY) || a.topY - b.topY)
  const laneIntervals: Array<Array<{ top: number; bottom: number }>> = []
  const routes: Record<string, ElkPoint[]> = {}

  for (const span of spans) {
    let assignedLane = -1
    for (let lane = 0; lane < laneIntervals.length; lane += 1) {
      const overlaps = laneIntervals[lane].some(
        (iv) => !(span.bottomY + 10 < iv.top || span.topY - 10 > iv.bottom)
      )
      if (!overlaps) {
        assignedLane = lane
        break
      }
    }
    if (assignedLane === -1) {
      assignedLane = laneIntervals.length
      laneIntervals.push([])
    }
    laneIntervals[assignedLane].push({ top: span.topY, bottom: span.bottomY })

    const channelX = Math.round(maxRelayRight + 22 + assignedLane * 14)
    routes[span.edge.id] = [
      { x: span.rightA, y: span.startY },
      { x: channelX, y: span.startY },
      { x: channelX, y: span.endY },
      { x: span.rightB, y: span.endY }
    ]
  }

  return routes
}

export async function layoutTopologyWithElk(
  nodes: TopologyGraphNode[],
  edges: TopologyMergedEdge[]
): Promise<TopologyLayoutResult> {
  if (nodes.length === 0) {
    return { positions: {}, edgeRoutes: {} }
  }

  const nodesById = new Map(nodes.map((n) => [n.id, n]))
  const validEdges = edges.filter((e) => nodesById.has(e.source) && nodesById.has(e.target))

  // Keep Block Producers (0), Relays (1), and External Peer Groups (2) in strict
  // vertical columns by passing tier-crossing edges to ELK and routing same-column
  // relay-mesh links in dedicated orthogonal side channels.
  const tierEdges = validEdges.filter((e) => e.relation !== 'relay-mesh')
  const meshEdges = validEdges.filter((e) => e.relation === 'relay-mesh')
  const layerSpacing = meshEdges.length > 0 ? Math.min(240, 145 + Math.ceil(meshEdges.length / 2) * 14) : 135

  const elkGraph: ElkNode = {
    id: 'root',
    layoutOptions: {
      'elk.algorithm': 'layered',
      'elk.direction': 'RIGHT',
      'elk.partitioning.activate': 'true',
      'elk.edgeRouting': 'ORTHOGONAL',
      'elk.layered.spacing.nodeNodeBetweenLayers': String(layerSpacing),
      'elk.spacing.nodeNode': '20',
      'elk.spacing.edgeNode': '22',
      'elk.spacing.edgeEdge': '12',
      'elk.layered.nodePlacement.strategy': 'NETWORK_SIMPLEX',
      'elk.layered.crossingMinimization.strategy': 'LAYER_SWEEP',
      'elk.layered.considerModelOrder.strategy': 'NODES_AND_EDGES',
      'elk.padding': '[top=64,left=28,bottom=36,right=28]'
    },
    children: nodes.map((node) => ({
      id: node.id,
      width: node.width,
      height: node.height,
      layoutOptions: {
        'elk.partitioning.partition': String(node.tier)
      }
    })),
    edges: tierEdges.map<ElkExtendedEdge>((edge) => ({
      id: edge.id,
      sources: [edge.source],
      targets: [edge.target]
    }))
  }

  try {
    const laidOut = await elkInstance.layout(elkGraph)
    const positions: Record<string, { x: number; y: number }> = {}
    for (const child of laidOut.children ?? []) {
      positions[child.id] = {
        x: Math.round(child.x ?? 0),
        y: Math.round(child.y ?? 0)
      }
    }

    const edgeRoutes: Record<string, ElkPoint[]> = {}
    for (const edge of laidOut.edges ?? []) {
      const section = edge.sections?.[0]
      if (!section) continue
      const pts: ElkPoint[] = [
        section.startPoint,
        ...(section.bendPoints ?? []),
        section.endPoint
      ]
      if (pts.length >= 2) {
        edgeRoutes[edge.id] = pts
      }
    }

    const meshRoutes = routeRelayMeshEdges(nodesById, positions, meshEdges)
    Object.assign(edgeRoutes, meshRoutes)

    return { positions, edgeRoutes }
  } catch {
    return buildFallbackLayout(nodes)
  }
}

/**
 * Converts an ELK orthogonal polyline into a smooth SVG path with rounded corners.
 */
export function buildRoundedOrthogonalPath(points: ElkPoint[], cornerRadius = 8): string {
  if (points.length < 2) return ''
  if (points.length === 2) {
    return `M ${points[0].x} ${points[0].y} L ${points[1].x} ${points[1].y}`
  }

  const parts: string[] = [`M ${points[0].x} ${points[0].y}`]
  for (let i = 1; i < points.length - 1; i += 1) {
    const prev = points[i - 1]
    const curr = points[i]
    const next = points[i + 1]

    const dx1 = curr.x - prev.x
    const dy1 = curr.y - prev.y
    const len1 = Math.hypot(dx1, dy1)

    const dx2 = next.x - curr.x
    const dy2 = next.y - curr.y
    const len2 = Math.hypot(dx2, dy2)

    if (len1 < 1 || len2 < 1) {
      parts.push(`L ${curr.x} ${curr.y}`)
      continue
    }

    const r = Math.min(cornerRadius, len1 / 2, len2 / 2)
    const beforeX = curr.x - (dx1 / len1) * r
    const beforeY = curr.y - (dy1 / len1) * r
    const afterX = curr.x + (dx2 / len2) * r
    const afterY = curr.y + (dy2 / len2) * r

    parts.push(`L ${beforeX} ${beforeY}`)
    parts.push(`Q ${curr.x} ${curr.y} ${afterX} ${afterY}`)
  }

  const last = points[points.length - 1]
  parts.push(`L ${last.x} ${last.y}`)
  return parts.join(' ')
}

/**
 * Returns the midpoint of the longest segment in an orthogonal route so
 * edge labels sit cleanly in open channel space rather than on corners.
 */
export function computeRouteLabelPoint(points: ElkPoint[]): { x: number; y: number } {
  if (points.length === 0) return { x: 0, y: 0 }
  if (points.length === 1) return { x: points[0].x, y: points[0].y }

  let bestLen = -1
  let bestMid = {
    x: (points[0].x + points[1].x) / 2,
    y: (points[0].y + points[1].y) / 2
  }

  for (let i = 0; i < points.length - 1; i += 1) {
    const a = points[i]
    const b = points[i + 1]
    const len = Math.hypot(b.x - a.x, b.y - a.y)
    if (len > bestLen) {
      bestLen = len
      bestMid = {
        x: (a.x + b.x) / 2,
        y: (a.y + b.y) / 2
      }
    }
  }

  return bestMid
}
