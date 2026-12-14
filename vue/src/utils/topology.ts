import type {
  NodeRelay,
  TopologyAccessPoint,
  TopologyDocument,
  TopologyLocalRoot,
  TopologyPublicRoot
} from '@/types'

const IPV4_PATTERN =
  /^((25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)\.){3}(25[0-5]|2[0-4]\d|1\d\d|[1-9]?\d)$/

const DNS_LABEL_PATTERN = /^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$/

export function isValidIpv4(raw: string): boolean {
  return IPV4_PATTERN.test(raw.trim())
}

export function isValidIpv6(raw: string): boolean {
  const value = raw.trim().replace(/^\[(.+)\]$/, '$1')
  if (!value.includes(':') || !/^[0-9a-fA-F:.]+$/.test(value)) return false
  const doubleColonParts = value.split('::')
  if (doubleColonParts.length > 2) return false

  const validateSegment = (seg: string): boolean => /^[0-9a-fA-F]{1,4}$/.test(seg)
  const expandSide = (side: string): string[] | null => {
    if (!side) return []
    const parts = side.split(':')
    const result: string[] = []
    for (let i = 0; i < parts.length; i += 1) {
      const part = parts[i]
      if (part.includes('.')) {
        if (i !== parts.length - 1 || !isValidIpv4(part)) return null
        result.push('0', '0')
      } else if (validateSegment(part)) {
        result.push(part)
      } else {
        return null
      }
    }
    return result
  }

  if (doubleColonParts.length === 1) {
    const groups = expandSide(doubleColonParts[0])
    return groups !== null && groups.length === 8
  }
  const left = expandSide(doubleColonParts[0])
  const right = expandSide(doubleColonParts[1])
  if (left === null || right === null) return false
  return left.length + right.length < 8
}

export function isValidDnsHostname(raw: string): boolean {
  const value = raw.trim()
  if (!value || value.length > 253 || /\s/.test(value)) return false
  if (value.startsWith('.') || value.endsWith('.')) return false
  const labels = value.split('.')
  if (labels.some((label) => !DNS_LABEL_PATTERN.test(label))) return false
  if (labels.every((label) => /^\d+$/.test(label))) return false
  return true
}

export function isValidPeerAddress(raw: string): boolean {
  const value = raw.trim()
  if (!value || /\s/.test(value)) return false
  return isValidIpv4(value) || isValidIpv6(value) || isValidDnsHostname(value)
}

export function normalizePeerAddress(raw: string): string {
  const trimmed = raw.trim()
  if (trimmed.startsWith('[') && trimmed.endsWith(']')) {
    const inner = trimmed.slice(1, -1)
    if (isValidIpv6(inner)) return inner
  }
  return trimmed
}

export function buildPoolRelayPayload(relays: NodeRelay[]): {
  payload?: Record<string, unknown>[]
  error?: string
} {
  const result: Record<string, unknown>[] = []
  for (const relay of relays) {
    const rawAddress = relay.addr.trim()
    const port = Number(relay.port)
    if (!rawAddress) {
      return { error: 'Each relay needs an IPv4, IPv6, or DNS address.' }
    }
    if (!Number.isInteger(port) || port < 0 || port > 65535) {
      return { error: 'Each relay needs a valid port (1-65535, or 0 for DNS SRV).' }
    }
    if (isValidIpv4(rawAddress)) {
      if (port < 1) {
        return { error: 'IPv4 relays require a port between 1 and 65535.' }
      }
      result.push({ 'single host address': { port, IPv4: rawAddress, IPv6: null } })
    } else if (isValidIpv6(rawAddress)) {
      if (port < 1) {
        return { error: 'IPv6 relays require a port between 1 and 65535.' }
      }
      const normalizedIpv6 = normalizePeerAddress(rawAddress)
      result.push({ 'single host address': { port, IPv4: null, IPv6: normalizedIpv6 } })
    } else if (isValidDnsHostname(rawAddress)) {
      if (port === 0) {
        result.push({ 'multi host name': { dnsName: rawAddress } })
      } else {
        result.push({ 'single host name': { port, dnsName: rawAddress } })
      }
    } else {
      return { error: 'Use a valid IPv4, IPv6, or DNS name for each relay.' }
    }
  }
  return { payload: result }
}

export function createEmptyTopologyDocument(peerSnapshotFile?: string | null): TopologyDocument {
  const doc: TopologyDocument = {
    bootstrapPeers: null,
    localRoots: [],
    publicRoots: [],
    useLedgerAfterSlot: -1
  }
  if (peerSnapshotFile) {
    doc.peerSnapshotFile = peerSnapshotFile
  }
  return doc
}

export function parseTopologyDocument(
  rawJson: string | null | undefined,
  fallbackPeerSnapshotFile?: string | null
): TopologyDocument {
  if (!rawJson || !rawJson.trim()) {
    return createEmptyTopologyDocument(fallbackPeerSnapshotFile)
  }
  try {
    const parsed = JSON.parse(rawJson) as Record<string, unknown>
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
      return createEmptyTopologyDocument(fallbackPeerSnapshotFile)
    }

    const parseAccessPoints = (raw: unknown): TopologyAccessPoint[] => {
      if (!Array.isArray(raw)) return []
      return raw
        .filter((ap): ap is Record<string, unknown> => Boolean(ap) && typeof ap === 'object')
        .map((ap) => ({
          address: typeof ap.address === 'string' ? ap.address : '',
          port: typeof ap.port === 'number' ? ap.port : Number(ap.port) || 3001
        }))
    }

    const localRoots: TopologyLocalRoot[] = Array.isArray(parsed.localRoots)
      ? parsed.localRoots
          .filter((g): g is Record<string, unknown> => Boolean(g) && typeof g === 'object')
          .map((g) => ({
            accessPoints: parseAccessPoints(g.accessPoints),
            advertise: Boolean(g.advertise),
            valency: typeof g.valency === 'number' ? g.valency : 1,
            warmValency: typeof g.warmValency === 'number' ? g.warmValency : null,
            hotValency: typeof g.hotValency === 'number' ? g.hotValency : null,
            trustable: typeof g.trustable === 'boolean' ? g.trustable : false,
            diffusionMode:
              g.diffusionMode === 'InitiatorOnly' || g.diffusionMode === 'InitiatorAndResponder'
                ? g.diffusionMode
                : undefined
          }))
      : []

    const publicRoots: TopologyPublicRoot[] = Array.isArray(parsed.publicRoots)
      ? parsed.publicRoots
          .filter((g): g is Record<string, unknown> => Boolean(g) && typeof g === 'object')
          .map((g) => ({
            accessPoints: parseAccessPoints(g.accessPoints),
            advertise: Boolean(g.advertise),
            valency: typeof g.valency === 'number' ? g.valency : null
          }))
      : []

    const bootstrapPeers: TopologyAccessPoint[] | null = Array.isArray(parsed.bootstrapPeers)
      ? parseAccessPoints(parsed.bootstrapPeers)
      : null

    const useLedgerAfterSlot =
      typeof parsed.useLedgerAfterSlot === 'number' && Number.isInteger(parsed.useLedgerAfterSlot)
        ? parsed.useLedgerAfterSlot
        : null

    const peerSnapshotFile =
      typeof parsed.peerSnapshotFile === 'string' && parsed.peerSnapshotFile.trim()
        ? parsed.peerSnapshotFile.trim()
        : fallbackPeerSnapshotFile ?? null

    const doc: TopologyDocument = {
      bootstrapPeers,
      localRoots,
      publicRoots,
      useLedgerAfterSlot
    }
    if (peerSnapshotFile) {
      doc.peerSnapshotFile = peerSnapshotFile
    }
    return doc
  } catch {
    return createEmptyTopologyDocument(fallbackPeerSnapshotFile)
  }
}

export function serializeTopologyDocument(
  doc: TopologyDocument,
  preservedPeerSnapshotFile?: string | null
): string {
  const output: Record<string, unknown> = {
    bootstrapPeers: doc.bootstrapPeers
      ? doc.bootstrapPeers.map((ap) => ({
          address: normalizePeerAddress(ap.address),
          port: Number(ap.port)
        }))
      : null,
    localRoots: doc.localRoots.map((group) => {
      const entry: Record<string, unknown> = {
        accessPoints: group.accessPoints.map((ap) => ({
          address: normalizePeerAddress(ap.address),
          port: Number(ap.port)
        })),
        advertise: Boolean(group.advertise),
        valency: Number(group.valency)
      }
      if (group.warmValency !== null && group.warmValency !== undefined && String(group.warmValency) !== '') {
        entry.warmValency = Number(group.warmValency)
      }
      if (group.hotValency !== null && group.hotValency !== undefined && String(group.hotValency) !== '') {
        entry.hotValency = Number(group.hotValency)
      }
      if (group.trustable) {
        entry.trustable = true
      }
      if (group.diffusionMode) {
        entry.diffusionMode = group.diffusionMode
      }
      return entry
    }),
    publicRoots: doc.publicRoots.map((group) => {
      const entry: Record<string, unknown> = {
        accessPoints: group.accessPoints.map((ap) => ({
          address: normalizePeerAddress(ap.address),
          port: Number(ap.port)
        })),
        advertise: Boolean(group.advertise)
      }
      if (group.valency !== null && group.valency !== undefined && String(group.valency) !== '') {
        entry.valency = Number(group.valency)
      }
      return entry
    })
  }
  if (doc.useLedgerAfterSlot !== null && doc.useLedgerAfterSlot !== undefined && String(doc.useLedgerAfterSlot) !== '') {
    output.useLedgerAfterSlot = Number(doc.useLedgerAfterSlot)
  }
  const snapshotRef = preservedPeerSnapshotFile ?? doc.peerSnapshotFile ?? null
  if (snapshotRef) {
    output.peerSnapshotFile = snapshotRef
  }
  return `${JSON.stringify(output, null, 2)}\n`
}

export function validateTopologyDocument(doc: TopologyDocument): string[] {
  const errors: string[] = []
  if (doc.useLedgerAfterSlot !== null && doc.useLedgerAfterSlot !== undefined) {
    if (!Number.isInteger(Number(doc.useLedgerAfterSlot)) || Number(doc.useLedgerAfterSlot) < -1) {
      errors.push('useLedgerAfterSlot must be an integer >= -1.')
    }
  }
  doc.localRoots.forEach((group, idx) => {
    if (!Number.isInteger(Number(group.valency)) || Number(group.valency) < 0) {
      errors.push(`localRoots[${idx}].valency must be a non-negative integer.`)
    }
    if (group.warmValency != null && (!Number.isInteger(Number(group.warmValency)) || Number(group.warmValency) < 0)) {
      errors.push(`localRoots[${idx}].warmValency must be a non-negative integer.`)
    }
    if (group.hotValency != null && (!Number.isInteger(Number(group.hotValency)) || Number(group.hotValency) < 0)) {
      errors.push(`localRoots[${idx}].hotValency must be a non-negative integer.`)
    }
    group.accessPoints.forEach((ap, apIdx) => {
      if (!isValidPeerAddress(ap.address)) {
        errors.push(`localRoots[${idx}].accessPoints[${apIdx}].address is invalid.`)
      }
      if (!Number.isInteger(Number(ap.port)) || Number(ap.port) < 1 || Number(ap.port) > 65535) {
        errors.push(`localRoots[${idx}].accessPoints[${apIdx}].port must be between 1 and 65535.`)
      }
    })
  })
  doc.publicRoots.forEach((group, idx) => {
    if (group.valency != null && (!Number.isInteger(Number(group.valency)) || Number(group.valency) < 0)) {
      errors.push(`publicRoots[${idx}].valency must be a non-negative integer.`)
    }
    group.accessPoints.forEach((ap, apIdx) => {
      if (!isValidPeerAddress(ap.address)) {
        errors.push(`publicRoots[${idx}].accessPoints[${apIdx}].address is invalid.`)
      }
      if (!Number.isInteger(Number(ap.port)) || Number(ap.port) < 1 || Number(ap.port) > 65535) {
        errors.push(`publicRoots[${idx}].accessPoints[${apIdx}].port must be between 1 and 65535.`)
      }
    })
  })
  if (Array.isArray(doc.bootstrapPeers)) {
    doc.bootstrapPeers.forEach((ap, idx) => {
      if (!isValidPeerAddress(ap.address)) {
        errors.push(`bootstrapPeers[${idx}].address is invalid.`)
      }
      if (!Number.isInteger(Number(ap.port)) || Number(ap.port) < 1 || Number(ap.port) > 65535) {
        errors.push(`bootstrapPeers[${idx}].port must be between 1 and 65535.`)
      }
    })
  }
  return errors
}

export interface DiffLine {
  type: 'same' | 'added' | 'removed'
  text: string
}

export function computeJsonDiff(beforeJson: string | null | undefined, afterJson: string): DiffLine[] {
  let normalizedBefore = ''
  if (beforeJson && beforeJson.trim()) {
    try {
      normalizedBefore = `${JSON.stringify(JSON.parse(beforeJson), null, 2)}\n`
    } catch {
      normalizedBefore = beforeJson
    }
  }
  const beforeLines = normalizedBefore ? normalizedBefore.split('\n') : []
  const afterLines = afterJson.split('\n')
  const n = beforeLines.length
  const m = afterLines.length
  const dp: number[][] = Array.from({ length: n + 1 }, () => Array<number>(m + 1).fill(0))
  for (let i = n - 1; i >= 0; i -= 1) {
    for (let j = m - 1; j >= 0; j -= 1) {
      if (beforeLines[i] === afterLines[j]) {
        dp[i][j] = dp[i + 1][j + 1] + 1
      } else {
        dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1])
      }
    }
  }
  const lines: DiffLine[] = []
  let i = 0
  let j = 0
  while (i < n && j < m) {
    if (beforeLines[i] === afterLines[j]) {
      lines.push({ type: 'same', text: beforeLines[i] })
      i += 1
      j += 1
    } else if (dp[i + 1][j] >= dp[i][j + 1]) {
      lines.push({ type: 'removed', text: beforeLines[i] })
      i += 1
    } else {
      lines.push({ type: 'added', text: afterLines[j] })
      j += 1
    }
  }
  while (i < n) {
    lines.push({ type: 'removed', text: beforeLines[i] })
    i += 1
  }
  while (j < m) {
    lines.push({ type: 'added', text: afterLines[j] })
    j += 1
  }
  return lines
}
