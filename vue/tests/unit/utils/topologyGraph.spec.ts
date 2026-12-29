import { describe, it, expect } from 'vitest'
import { parseTopologyDocument } from '@/utils/topology'
import {
  buildRoundedOrthogonalPath,
  buildTopologyGraphModel,
  computeRouteLabelPoint,
  isLoopbackAddress,
  isWildcardBind,
  layoutTopologyWithElk,
  recommendedLinkAddress,
  resolveManagedTarget
} from '@/utils/topologyGraph'
import type { NodeTopologySnapshot, TopologyDocument } from '@/types'

function makeSnapshot(overrides: Partial<NodeTopologySnapshot>): NodeTopologySnapshot {
  return {
    nodeId: 1,
    nodeName: 'node-1',
    nodeType: 'relay',
    hostId: 1,
    hostname: 'handy',
    listen: '0.0.0.0',
    port: 5000,
    publicAddress: null,
    publicPort: null,
    color: '#38bdf8',
    source: 'remote',
    error: null,
    remoteTopologyJson: null,
    dbTopologyJson: null,
    configPeerSharing: true,
    peerSnapshotPresent: true,
    peerSnapshotFile: 'peer-snapshot.json',
    dbHashMismatch: false,
    dirty: false,
    childPools: [],
    relayDrift: [],
    ...overrides
  }
}

describe('topologyGraph address resolution and ELK graph building', () => {
  it('identifies loopback and wildcard bind addresses accurately', () => {
    expect(isLoopbackAddress('127.0.0.1')).toBe(true)
    expect(isLoopbackAddress('localhost')).toBe(true)
    expect(isLoopbackAddress('::1')).toBe(true)
    expect(isLoopbackAddress('[::1]')).toBe(true)
    expect(isLoopbackAddress('192.168.1.5')).toBe(false)

    expect(isWildcardBind('0.0.0.0')).toBe(true)
    expect(isWildcardBind('::')).toBe(true)
    expect(isWildcardBind('127.0.0.1')).toBe(false)
  })

  it('resolves same-host loopback, LAN suffix, public aliases, and prevents cross-host loopback leaks', () => {
    const bcsh = makeSnapshot({ nodeId: 1, nodeName: 'bcsh', nodeType: 'core', hostId: 1, hostname: 'handy', port: 5050 })
    const relay0 = makeSnapshot({
      nodeId: 2,
      nodeName: 'relay0',
      hostId: 1,
      hostname: 'handy',
      listen: '127.0.0.1',
      port: 5000,
      publicAddress: 'relay0.bluecheesestakehouse.com',
      publicPort: null
    })
    const relayNat = makeSnapshot({
      nodeId: 3,
      nodeName: 'relay1',
      hostId: 1,
      hostname: 'handy',
      port: 5001,
      publicAddress: 'relay1.bluecheesestakehouse.com',
      publicPort: 3001
    })
    const localBrainy = makeSnapshot({
      nodeId: 4,
      nodeName: 'local',
      hostId: 2,
      hostname: 'brainy',
      port: 6000
    })

    const all = [bcsh, relay0, relayNat, localBrainy]

    // Same-host loopback resolves cleanly
    expect(resolveManagedTarget(bcsh, '127.0.0.1', 5000, all)).toEqual({
      target: relay0,
      via: 'loopback'
    })
    expect(resolveManagedTarget(bcsh, 'localhost', 5001, all)).toEqual({
      target: relayNat,
      via: 'loopback'
    })
    expect(resolveManagedTarget(bcsh, '[::1]', 5000, all)).toEqual({
      target: relay0,
      via: 'loopback'
    })

    // Cross-host loopback MUST NOT match relay0 on handy even though relay0.listen === '127.0.0.1'
    expect(resolveManagedTarget(localBrainy, '127.0.0.1', 5000, all)).toBeNull()

    // LAN suffix handy.lan matches host handy uniquely
    expect(resolveManagedTarget(localBrainy, 'handy.lan', 5000, all)).toEqual({
      target: relay0,
      via: 'lan'
    })

    // Public alias + NAT public port override matches cleanly
    expect(resolveManagedTarget(localBrainy, 'relay0.bluecheesestakehouse.com', 5000, all)).toEqual({
      target: relay0,
      via: 'public'
    })
    expect(resolveManagedTarget(localBrainy, 'relay1.bluecheesestakehouse.com', 3001, all)).toEqual({
      target: relayNat,
      via: 'public'
    })
    expect(resolveManagedTarget(localBrainy, 'relay1.bluecheesestakehouse.com', 5001, all)).toBeNull()

    // Recommended link address uses loopback for co-located nodes and hostname across hosts
    expect(recommendedLinkAddress(bcsh, relay0)).toBe('127.0.0.1')
    expect(recommendedLinkAddress(localBrainy, relay0)).toBe('handy')
  })

  it('eliminates bogus loopback/LAN external cards, deduplicates shared external groups, and merges bidirectional edges', async () => {
    const bcsh = makeSnapshot({
      nodeId: 1,
      nodeName: 'bcsh',
      nodeType: 'core',
      hostId: 1,
      hostname: 'handy',
      port: 5050,
      remoteTopologyJson: JSON.stringify({
        bootstrapPeers: null,
        localRoots: [
          {
            accessPoints: [
              { address: '127.0.0.1', port: 5000 },
              { address: '127.0.0.1', port: 5001 }
            ],
            advertise: false,
            valency: 2
          }
        ],
        publicRoots: [],
        useLedgerAfterSlot: -1
      })
    })
    const relay0 = makeSnapshot({
      nodeId: 2,
      nodeName: 'relay0',
      hostId: 1,
      hostname: 'handy',
      port: 5000,
      remoteTopologyJson: JSON.stringify({
        bootstrapPeers: [{ address: 'backbone.cardano.iog.io', port: 3001 }],
        localRoots: [
          {
            accessPoints: [
              { address: '127.0.0.1', port: 5050 },
              { address: '127.0.0.1', port: 5001 }
            ],
            advertise: false,
            valency: 2
          }
        ],
        publicRoots: [],
        useLedgerAfterSlot: 100
      })
    })
    const relay1 = makeSnapshot({
      nodeId: 3,
      nodeName: 'relay1',
      hostId: 1,
      hostname: 'handy',
      port: 5001,
      remoteTopologyJson: JSON.stringify({
        bootstrapPeers: [{ address: 'backbone.cardano.iog.io', port: 3001 }],
        localRoots: [
          {
            accessPoints: [
              { address: '127.0.0.1', port: 5050 },
              { address: '127.0.0.1', port: 5000 }
            ],
            advertise: false,
            valency: 2
          }
        ],
        publicRoots: [],
        useLedgerAfterSlot: 100
      })
    })
    const localBrainy = makeSnapshot({
      nodeId: 4,
      nodeName: 'local',
      hostId: 2,
      hostname: 'brainy',
      port: 6000,
      remoteTopologyJson: JSON.stringify({
        bootstrapPeers: [{ address: 'backbone.cardano.iog.io', port: 3001 }],
        localRoots: [
          {
            accessPoints: [{ address: 'handy.lan', port: 5000 }],
            advertise: false,
            valency: 1
          }
        ],
        publicRoots: [],
        useLedgerAfterSlot: 100
      })
    })

    const snapshots = [bcsh, relay0, relay1, localBrainy]
    const drafts: Record<number, TopologyDocument> = {}
    for (const s of snapshots) {
      drafts[s.nodeId] = parseTopologyDocument(s.remoteTopologyJson)
    }

    const model = buildTopologyGraphModel(snapshots, drafts, new Set())

    // Only 1 real external peer card (BOOTSTRAP PEERS) — zero 127.0.0.1 or handy.lan external cards!
    const externalNodes = model.nodes.filter((n) => n.type === 'external')
    expect(externalNodes).toHaveLength(1)
    expect(externalNodes[0].data.kind === 'external' && externalNodes[0].data.primaryAddress).toBe(
      'backbone.cardano.iog.io:3001'
    )

    // bcsh <-> relay0 and bcsh <-> relay1 merged into single bidirectional edges
    const bpRelayEdges = model.edges.filter((e) => e.relation === 'bp-relay')
    expect(bpRelayEdges).toHaveLength(2)
    expect(bpRelayEdges.every((e) => e.bidirectional)).toBe(true)

    // relay0 <-> relay1 (bidirectional mesh) and local -> relay0 (unidirectional LAN mesh)
    const meshEdges = model.edges.filter((e) => e.relation === 'relay-mesh')
    expect(meshEdges).toHaveLength(2)
    const r0r1 = meshEdges.find((e) => e.id === 'managed-2-3')
    expect(r0r1?.bidirectional).toBe(true)
    const localToR0 = meshEdges.find((e) => e.id === 'managed-4-2')
    expect(localToR0?.bidirectional).toBe(false)
    expect(localToR0?.via).toBe('lan')

    // Filtering relay mesh removes mesh edges cleanly
    const noMeshModel = buildTopologyGraphModel(snapshots, drafts, new Set(), { showRelayMesh: false })
    expect(noMeshModel.edges.some((e) => e.relation === 'relay-mesh')).toBe(false)
    expect(noMeshModel.relayMeshEdgeCount).toBe(2)

    // ELK layout places tiers strictly left-to-right: BP (x) < Relays (x) < External (x)
    const laidOut = await layoutTopologyWithElk(model.nodes, model.edges)
    const bpPos = laidOut.positions['node-1']
    const r0Pos = laidOut.positions['node-2']
    const extPos = laidOut.positions[externalNodes[0].id]
    expect(bpPos.x).toBeLessThan(r0Pos.x)
    expect(r0Pos.x).toBeLessThan(extPos.x)

    // Routed paths exist for edges including same-column relay mesh
    const r0r1Route = laidOut.edgeRoutes['managed-2-3']
    expect(r0r1Route?.length).toBeGreaterThanOrEqual(2)
    const svgPath = buildRoundedOrthogonalPath(r0r1Route!)
    expect(svgPath.startsWith('M ')).toBe(true)
    const labelPt = computeRouteLabelPoint(r0r1Route!)
    expect(Number.isFinite(labelPt.x)).toBe(true)
    expect(Number.isFinite(labelPt.y)).toBe(true)
  })
})
