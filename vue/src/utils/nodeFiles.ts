export interface FileChoice {
  value: number
  text: string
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
