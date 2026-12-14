import { describe, it, expect } from 'vitest'
import {
  buildPoolRelayPayload,
  computeJsonDiff,
  isValidDnsHostname,
  isValidIpv4,
  isValidIpv6,
  isValidPeerAddress,
  normalizePeerAddress,
  parseTopologyDocument,
  serializeTopologyDocument,
  validateTopologyDocument
} from '@/utils/topology'

describe('topology utilities', () => {
  it('validates IPv4, IPv6, and DNS peer addresses', () => {
    expect(isValidIpv4('192.168.1.10')).toBe(true)
    expect(isValidIpv4('999.1.1.1')).toBe(false)

    expect(isValidIpv6('2001:db8::1')).toBe(true)
    expect(isValidIpv6('[2001:db8::1]')).toBe(true)
    expect(isValidIpv6('::1')).toBe(true)
    expect(isValidIpv6('2001:db8:::1')).toBe(false)

    expect(isValidDnsHostname('relay-eu-1.stakepool.io')).toBe(true)
    expect(isValidDnsHostname('bad host')).toBe(false)
    expect(isValidDnsHostname('12345')).toBe(false)

    expect(isValidPeerAddress('10.0.1.10')).toBe(true)
    expect(isValidPeerAddress('[2001:db8::42]')).toBe(true)
    expect(isValidPeerAddress('backbone.cardano.iog.io')).toBe(true)
    expect(isValidPeerAddress('')).toBe(false)
    expect(normalizePeerAddress('[2001:db8::42]')).toBe('2001:db8::42')
  })

  it('builds pool relay payloads for IPv4, IPv6, DNS single-host, and port=0 DNS SRV', () => {
    const result = buildPoolRelayPayload([
      { addr: '203.0.113.10', port: 3001 },
      { addr: '[2001:db8::5]', port: 3002 },
      { addr: 'relay1.example.org', port: 3003 },
      { addr: '_cardano._tcp.example.org', port: 0 }
    ])

    // Underscore SRV labels fail strict DNS label pattern; standard DNS SRV domain succeeds
    expect(result.error).toBeDefined()

    const validResult = buildPoolRelayPayload([
      { addr: '203.0.113.10', port: 3001 },
      { addr: '[2001:db8::5]', port: 3002 },
      { addr: 'relay1.example.org', port: 3003 },
      { addr: 'relays.example.org', port: 0 }
    ])

    expect(validResult.error).toBeUndefined()
    expect(validResult.payload).toEqual([
      { 'single host address': { port: 3001, IPv4: '203.0.113.10', IPv6: null } },
      { 'single host address': { port: 3002, IPv4: null, IPv6: '2001:db8::5' } },
      { 'single host name': { port: 3003, dnsName: 'relay1.example.org' } },
      { 'multi host name': { dnsName: 'relays.example.org' } }
    ])
  })

  it('rejects port=0 for IPv4 and IPv6 relays', () => {
    expect(buildPoolRelayPayload([{ addr: '203.0.113.10', port: 0 }]).error).toContain('IPv4')
    expect(buildPoolRelayPayload([{ addr: '2001:db8::5', port: 0 }]).error).toContain('IPv6')
  })

  it('parses, validates, and serializes topology.json while preserving peerSnapshotFile', () => {
    const raw = JSON.stringify({
      bootstrapPeers: null,
      localRoots: [
        {
          accessPoints: [{ address: '10.0.1.21', port: 3001 }],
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
    })

    const doc = parseTopologyDocument(raw)
    expect(doc.useLedgerAfterSlot).toBe(-1)
    expect(doc.localRoots).toHaveLength(1)
    expect(doc.peerSnapshotFile).toBe('/opt/cardano/cnode/peer-snapshot.json')
    expect(validateTopologyDocument(doc)).toEqual([])

    const serialized = serializeTopologyDocument(doc, '/opt/cardano/cnode/peer-snapshot.json')
    const reparsed = JSON.parse(serialized)
    expect(reparsed.peerSnapshotFile).toBe('/opt/cardano/cnode/peer-snapshot.json')
    expect(reparsed.localRoots[0].trustable).toBe(true)
  })

  it('reports validation errors for invalid ports, addresses, and negative valency', () => {
    const errors = validateTopologyDocument({
      bootstrapPeers: [{ address: 'bad host', port: 70000 }],
      localRoots: [
        {
          accessPoints: [{ address: '10.0.1.21', port: 0 }],
          advertise: false,
          valency: -1
        }
      ],
      publicRoots: [],
      useLedgerAfterSlot: -2
    })

    expect(errors.length).toBeGreaterThanOrEqual(4)
  })

  it('computes unified line diff between remote and draft topology JSON', () => {
    const before = JSON.stringify({ useLedgerAfterSlot: -1, localRoots: [] })
    const after = `${JSON.stringify({ useLedgerAfterSlot: 128908821, localRoots: [] }, null, 2)}\n`
    const diff = computeJsonDiff(before, after)

    expect(diff.some((l) => l.type === 'removed' && l.text.includes('-1'))).toBe(true)
    expect(diff.some((l) => l.type === 'added' && l.text.includes('128908821'))).toBe(true)
  })
})
