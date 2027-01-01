export interface FileChoice {
  value: number
  text: string
  minNodeVersion?: string | null
}

const COMPANION_FILE_SUFFIXES = {
  genesisShelley: 'shelley-genesis.json',
  genesisAlonzo: 'alonzo-genesis.json',
  genesisConway: 'conway-genesis.json',
  genesisDijkstra: 'dijkstra-genesis.json',
  config: 'config.json',
  topology: 'topology.json',
  peerSnapshot: 'peer-snapshot.json'
} as const

export type NetworkCompanionKey = keyof typeof COMPANION_FILE_SUFFIXES
export type NetworkFileSelection = Record<NetworkCompanionKey, number | null>

export const MIN_SUPPORTED_NEW_NODE_VERSION = '12.0.1'

export interface ParsedCardanoVersion {
  major: number
  minor: number
  patch: number
  build: number | null
  preRelease: string | null
}

const VERSION_PATTERN = /(?:^|[^0-9.])(\d+)\.(\d+)\.(\d+)(?:\.(\d+))?(?:-([A-Za-z0-9._-]+))?/

export function parseCardanoVersion(raw: string | null | undefined): ParsedCardanoVersion | null {
  if (!raw || !raw.trim()) return null
  const match = raw.trim().match(VERSION_PATTERN)
  if (!match) return null
  return {
    major: Number(match[1]),
    minor: Number(match[2]),
    patch: Number(match[3]),
    build: match[4] ? Number(match[4]) : null,
    preRelease: match[5] || null
  }
}

export function compareCardanoVersions(a: ParsedCardanoVersion, b: ParsedCardanoVersion): number {
  if (a.major !== b.major) return a.major - b.major
  if (a.minor !== b.minor) return a.minor - b.minor
  if (a.patch !== b.patch) return a.patch - b.patch
  const aBuild = a.build ?? 0
  const bBuild = b.build ?? 0
  if (aBuild !== bBuild) return aBuild - bBuild
  if (!a.preRelease && !b.preRelease) return 0
  if (!a.preRelease) return 1
  if (!b.preRelease) return -1
  return a.preRelease.localeCompare(b.preRelease, undefined, { sensitivity: 'base' })
}

export function isCardanoVersionAtLeast(
  actualRaw: string | null | undefined,
  minimumRaw: string = MIN_SUPPORTED_NEW_NODE_VERSION
): boolean {
  const actual = parseCardanoVersion(actualRaw)
  const minimum = parseCardanoVersion(minimumRaw)
  if (!actual || !minimum) return false
  return compareCardanoVersions(actual, minimum) >= 0
}

export function maxCardanoVersion(
  aRaw: string | null | undefined,
  bRaw: string | null | undefined
): string {
  const a = parseCardanoVersion(aRaw)
  const b = parseCardanoVersion(bRaw)
  if (a && b) {
    return compareCardanoVersions(a, b) >= 0 ? String(aRaw) : String(bRaw)
  }
  if (a) return String(aRaw)
  if (b) return String(bRaw)
  return MIN_SUPPORTED_NEW_NODE_VERSION
}

export function isExcludedAuxiliaryFile(name: string): boolean {
  const lower = name.toLowerCase()
  return (
    lower.includes('db-sync') ||
    lower.includes('submit-api') ||
    lower.includes('tracer-config') ||
    lower.endsWith('.bak') ||
    /\.\d+\.bak$/i.test(lower)
  )
}

export function matchingNetworkFiles(
  byronId: number | null,
  files: FileChoice[]
): NetworkFileSelection | null {
  const name = files.find(file => file.value === byronId)?.text
  const match = name?.match(/^(.*)byron-genesis\.json$/i)
  if (!match) return null
  const prefix = match[1]
  return Object.fromEntries(
    Object.entries(COMPANION_FILE_SUFFIXES).map(([key, suffix]) => {
      const target = (prefix + suffix).toLowerCase()
      const file = files.find(item => item.text.toLowerCase() === target)
      return [key, file?.value ?? null]
    })
  ) as NetworkFileSelection
}
