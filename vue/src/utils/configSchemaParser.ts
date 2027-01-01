import JSONBIG from 'json-bigint'

interface JsonBigIntRuntime {
  parse(text: string): unknown
  stringify(value: unknown, replacer?: unknown, space?: string | number): string
}

const exactBigIntJson = (JSONBIG as unknown as (opts: { useNativeBigInt: boolean }) => JsonBigIntRuntime)({
  useNativeBigInt: true
})

export const FORBIDDEN_PATH_SEGMENTS = new Set(['__proto__', 'constructor', 'prototype'])

export const UINT64_MAX = 18446744073709551615n
export const UINT32_MAX = 4294967295n
export const INT64_MIN = -9223372036854775808n
export const INT64_MAX = 9223372036854775807n

// IEEE-754 float64 rounding of 2^64 - 1 (1.8446744073709552e+19 === 18446744073709551616)
const IEEE_UINT64_OVERFLOW = 18446744073709552000n

export const MEMPOOL_TIMEOUT_KEYS = [
  'MempoolTimeoutSoft',
  'MempoolTimeoutHard',
  'MempoolTimeoutCapacity'
] as const

export const GRPC_CONNECTION_KEYS = [
  'EnableGrpc',
  'GrpcSocketPath',
  'GrpcListenAddress',
  'GrpcListenPort',
  'GrpcTlsCertificateFile',
  'GrpcTlsPrivateKeyFile',
  'GrpcTlsChainCertificateFiles'
] as const

export const NETWORK_MANAGED_SECTIONS = new Set(['Protocol', 'Testing'])

export const SECTION_ORDER = [
  'Consensus',
  'Network',
  'Storage',
  'HermodTracing',
  'Mempool',
  'LocalConnections',
  'Leios',
  'Peras',
  'Protocol',
  'Testing'
]

export type SchemaFieldKind =
  | 'boolean'
  | 'integer'
  | 'number'
  | 'string'
  | 'path'
  | 'enum'
  | 'string-array'
  | 'object'
  | 'composite'

export type CompositeWidgetId =
  | 'ledgerdb-snapshots'
  | 'ledgerdb-backend'
  | 'storage-database-path'
  | 'tx-submission-logic'
  | 'accepted-connections-limit'
  | 'mempool-timeouts'
  | 'local-connections-grpc'
  | 'hermod-tracing'

export interface SchemaFieldDescriptor {
  path: string[]
  dotPath: string
  pointerPath: string
  section: string
  key: string
  title: string
  kind: SchemaFieldKind
  compositeWidget?: CompositeWidgetId
  description: string
  defaultValue?: unknown
  hasDefault: boolean
  enumValues?: string[]
  constValue?: unknown
  minimum?: bigint | number | null
  maximum?: bigint | number | null
  exclusiveMinimum?: bigint | number | null
  exclusiveMaximum?: bigint | number | null
  format?: string
  required: boolean
  children: SchemaFieldDescriptor[]
}

export interface SchemaSectionDescriptor {
  key: string
  title: string
  description: string
  networkManaged: boolean
  fields: SchemaFieldDescriptor[]
}

export interface ParsedConfigSchema {
  schemaId: string | null
  title: string | null
  description: string | null
  fromLiveSchema: boolean
  sections: SchemaSectionDescriptor[]
  fieldsByDotPath: Record<string, SchemaFieldDescriptor>
  allLeafFields: SchemaFieldDescriptor[]
}

export function parseConfigJson(raw: string): unknown {
  return exactBigIntJson.parse(raw)
}

export function stringifyConfigJson(value: unknown, space?: number): string {
  return exactBigIntJson.stringify(value, null, space)
}

export function cloneConfigValue<T>(value: T): T {
  return parseConfigJson(stringifyConfigJson(value)) as T
}

export function isNumericValue(value: unknown): value is number | bigint {
  return typeof value === 'number' || typeof value === 'bigint'
}

export function isPlainObject(value: unknown): value is Record<string, unknown> {
  return Boolean(value && typeof value === 'object' && !Array.isArray(value))
}

/**
 * Expands exact scientific-notation integer literals (such as `1.8446744073709551615e19`
 * or Jackson's `1.8446744073709551615E+19`) inside schema numeric bound keywords so
 * json-bigint parses them into exact BigInts instead of lossy IEEE-754 floats.
 */
function expandExactScientificInteger(literal: string): string {
  const match = /^(-?)(\d+)(?:\.(\d+))?[eE]([+-]?\d+)$/.exec(literal)
  if (!match) return literal
  const [, sign, intPart, fracPart = '', expStr] = match
  const exp = Number.parseInt(expStr, 10)
  if (!Number.isSafeInteger(exp) || exp < 0 || exp > 40) return literal
  const digits = intPart + fracPart
  const shift = exp - fracPart.length
  if (shift < 0) return literal
  return `${sign}${digits}${'0'.repeat(shift)}`
}

function normalizeSchemaNumericLiterals(rawSchemaJson: string): string {
  return rawSchemaJson.replace(
    /"(minimum|maximum|exclusiveMinimum|exclusiveMaximum)"\s*:\s*(-?\d+(?:\.\d+)?[eE][+-]?\d+)/g,
    (_full, key: string, numLiteral: string) => `"${key}": ${expandExactScientificInteger(numLiteral)}`
  )
}

const MAX_REF_DEPTH = 32

function resolveSchemaRef(
  node: Record<string, unknown>,
  root: Record<string, unknown>
): Record<string, unknown> {
  let current = node
  const visited = new Set<string>()
  while (typeof current.$ref === 'string') {
    const ref = current.$ref
    if (!ref.startsWith('#/') || visited.has(ref) || visited.size >= MAX_REF_DEPTH) {
      break
    }
    visited.add(ref)
    const segments = ref
      .slice(2)
      .split('/')
      .map(seg => seg.replace(/~1/g, '/').replace(/~0/g, '~'))
    let target: unknown = root
    for (const seg of segments) {
      if (!isPlainObject(target) || FORBIDDEN_PATH_SEGMENTS.has(seg) || !Object.prototype.hasOwnProperty.call(target, seg)) {
        return current
      }
      target = target[seg]
    }
    if (!isPlainObject(target)) break
    // Merge sibling annotations (description/title/default) with target definition
    current = {
      ...target,
      ...(typeof current.description === 'string' ? { description: current.description } : {}),
      ...(typeof current.title === 'string' ? { title: current.title } : {}),
      ...(Object.prototype.hasOwnProperty.call(current, 'default') ? { default: current.default } : {})
    }
  }
  return current
}

function escapePointerSegment(seg: string): string {
  return seg.replace(/~/g, '~0').replace(/\//g, '~1')
}

function toPointerPath(path: string[]): string {
  return '/Configuration/' + path.map(escapePointerSegment).join('/')
}

function parseBound(raw: unknown, isInteger: boolean): bigint | number | null {
  if (typeof raw === 'bigint') {
    if (isInteger && raw === IEEE_UINT64_OVERFLOW) return UINT64_MAX
    return raw
  }
  if (typeof raw === 'number' && Number.isFinite(raw)) {
    if (isInteger) {
      if (raw >= 1.844674407370955e19 && raw <= 1.8446744073709553e19) {
        return UINT64_MAX
      }
      if (Number.isSafeInteger(raw)) {
        return BigInt(raw)
      }
      try {
        const asBig = BigInt(Math.trunc(raw))
        return asBig === IEEE_UINT64_OVERFLOW ? UINT64_MAX : asBig
      } catch {
        return raw
      }
    }
    return raw
  }
  return null
}

function detectCompositeWidget(dotPath: string, resolved: Record<string, unknown>): CompositeWidgetId | undefined {
  switch (dotPath) {
    case 'Storage.LedgerDB.Snapshots':
      return 'ledgerdb-snapshots'
    case 'Storage.LedgerDB.Backend':
      return 'ledgerdb-backend'
    case 'Storage.DatabasePath':
      return 'storage-database-path'
    case 'Network.TxSubmissionLogic':
      return 'tx-submission-logic'
    case 'Network.AcceptedConnectionsLimit':
      return 'accepted-connections-limit'
    case 'HermodTracing':
      return 'hermod-tracing'
    default:
      if (Array.isArray(resolved.anyOf) && dotPath === 'HermodTracing') {
        return 'hermod-tracing'
      }
      return undefined
  }
}

function inferFieldKind(resolved: Record<string, unknown>, compositeWidget?: CompositeWidgetId): SchemaFieldKind {
  if (compositeWidget) return 'composite'

  const enumVals = Array.isArray(resolved.enum) ? resolved.enum : null
  if (enumVals && enumVals.length > 0 && enumVals.every(v => typeof v === 'string')) {
    return 'enum'
  }

  const rawType = Array.isArray(resolved.type)
    ? resolved.type.find(t => t !== 'null')
    : resolved.type

  if (rawType === 'boolean') return 'boolean'
  if (rawType === 'integer') return 'integer'
  if (rawType === 'number') return 'number'
  if (rawType === 'string') {
    return resolved.format === 'path' ? 'path' : 'string'
  }
  if (rawType === 'array') {
    return 'string-array'
  }
  if (rawType === 'object' || isPlainObject(resolved.properties)) {
    return 'object'
  }
  return 'string'
}

function extractCompositeChildren(
  compositeWidget: CompositeWidgetId,
  parentPath: string[],
  section: string,
  resolved: Record<string, unknown>,
  root: Record<string, unknown>
): SchemaFieldDescriptor[] {
  const anyOf = Array.isArray(resolved.anyOf) ? resolved.anyOf : []

  if (compositeWidget === 'ledgerdb-snapshots') {
    const objBranch = anyOf
      .filter(isPlainObject)
      .map(b => resolveSchemaRef(b, root))
      .find(b => isPlainObject(b.properties))
    if (!objBranch || !isPlainObject(objBranch.properties)) return []
    const req = new Set(Array.isArray(objBranch.required) ? objBranch.required.map(String) : [])
    return Object.entries(objBranch.properties)
      .filter(([, val]) => isPlainObject(val))
      .map(([k, val]) => parseFieldNode([...parentPath, k], section, val as Record<string, unknown>, root, req.has(k)))
  }

  if (compositeWidget === 'ledgerdb-backend') {
    const lsmBranch = anyOf
      .filter(isPlainObject)
      .map(b => resolveSchemaRef(b, root))
      .find(b => isPlainObject(b.properties) && isPlainObject((b.properties as Record<string, unknown>).LSM))
    if (!lsmBranch) return []
    const lsmRaw = (lsmBranch.properties as Record<string, unknown>).LSM as Record<string, unknown>
    const lsmResolved = resolveSchemaRef(lsmRaw, root)
    if (!isPlainObject(lsmResolved.properties)) return []
    const req = new Set(Array.isArray(lsmResolved.required) ? lsmResolved.required.map(String) : [])
    return Object.entries(lsmResolved.properties)
      .filter(([, val]) => isPlainObject(val))
      .map(([k, val]) => parseFieldNode([...parentPath, 'LSM', k], section, val as Record<string, unknown>, root, req.has(k)))
  }

  if (compositeWidget === 'storage-database-path') {
    const splitBranch = anyOf
      .filter(isPlainObject)
      .map(b => resolveSchemaRef(b, root))
      .find(b => isPlainObject(b.properties))
    if (!splitBranch || !isPlainObject(splitBranch.properties)) return []
    const req = new Set(Array.isArray(splitBranch.required) ? splitBranch.required.map(String) : [])
    return Object.entries(splitBranch.properties)
      .filter(([, val]) => isPlainObject(val))
      .map(([k, val]) => parseFieldNode([...parentPath, k], section, val as Record<string, unknown>, root, req.has(k)))
  }

  if (compositeWidget === 'tx-submission-logic') {
    const v2Branch = anyOf
      .filter(isPlainObject)
      .map(b => resolveSchemaRef(b, root))
      .find(b => isPlainObject(b.properties) && isPlainObject((b.properties as Record<string, unknown>).V2))
    if (!v2Branch) return []
    const v2Raw = (v2Branch.properties as Record<string, unknown>).V2 as Record<string, unknown>
    const v2Resolved = resolveSchemaRef(v2Raw, root)
    if (!isPlainObject(v2Resolved.properties)) return []
    const req = new Set(Array.isArray(v2Resolved.required) ? v2Resolved.required.map(String) : [])
    return Object.entries(v2Resolved.properties)
      .filter(([, val]) => isPlainObject(val))
      .map(([k, val]) => parseFieldNode([...parentPath, 'V2', k], section, val as Record<string, unknown>, root, req.has(k)))
  }

  if (compositeWidget === 'accepted-connections-limit' && isPlainObject(resolved.properties)) {
    const req = new Set(Array.isArray(resolved.required) ? resolved.required.map(String) : [])
    return Object.entries(resolved.properties)
      .filter(([, val]) => isPlainObject(val))
      .map(([k, val]) => parseFieldNode([...parentPath, k], section, val as Record<string, unknown>, root, req.has(k)))
  }

  return []
}

function parseFieldNode(
  path: string[],
  section: string,
  rawNode: Record<string, unknown>,
  root: Record<string, unknown>,
  required: boolean
): SchemaFieldDescriptor {
  const resolved = resolveSchemaRef(rawNode, root)
  const key = path[path.length - 1]
  const dotPath = path.join('.')
  const compositeWidget = detectCompositeWidget(dotPath, resolved)
  const kind = inferFieldKind(resolved, compositeWidget)
  const isInteger = kind === 'integer'

  let children: SchemaFieldDescriptor[] = []
  if (compositeWidget) {
    children = extractCompositeChildren(compositeWidget, path, section, resolved, root)
  } else if (kind === 'object' && isPlainObject(resolved.properties)) {
    const req = new Set(Array.isArray(resolved.required) ? resolved.required.map(String) : [])
    children = Object.entries(resolved.properties)
      .filter(([, val]) => isPlainObject(val))
      .map(([childKey, childVal]) =>
        parseFieldNode([...path, childKey], section, childVal as Record<string, unknown>, root, req.has(childKey))
      )
  }

  const enumValues =
    kind === 'enum' && Array.isArray(resolved.enum)
      ? resolved.enum.map(String)
      : undefined

  return {
    path,
    dotPath,
    pointerPath: toPointerPath(path),
    section,
    key,
    title: typeof resolved.title === 'string' && resolved.title.trim() ? resolved.title.trim() : key,
    kind,
    compositeWidget,
    description: typeof resolved.description === 'string' ? resolved.description : '',
    defaultValue: Object.prototype.hasOwnProperty.call(resolved, 'default') ? resolved.default : undefined,
    hasDefault: Object.prototype.hasOwnProperty.call(resolved, 'default'),
    enumValues,
    constValue: Object.prototype.hasOwnProperty.call(resolved, 'const') ? resolved.const : undefined,
    minimum: parseBound(resolved.minimum, isInteger),
    maximum: parseBound(resolved.maximum, isInteger),
    exclusiveMinimum: parseBound(resolved.exclusiveMinimum, isInteger),
    exclusiveMaximum: parseBound(resolved.exclusiveMaximum, isInteger),
    format: typeof resolved.format === 'string' ? resolved.format : undefined,
    required,
    children
  }
}

function indexDescriptorTree(
  fields: SchemaFieldDescriptor[],
  byDotPath: Record<string, SchemaFieldDescriptor>,
  leaves: SchemaFieldDescriptor[]
) {
  for (const field of fields) {
    byDotPath[field.dotPath] = field
    if (field.kind === 'composite') {
      if (field.children.length > 0) {
        for (const child of field.children) {
          byDotPath[child.dotPath] = child
          leaves.push(child)
        }
      } else {
        leaves.push(field)
      }
    } else if (field.kind === 'object' && field.children.length > 0) {
      indexDescriptorTree(field.children, byDotPath, leaves)
    } else {
      leaves.push(field)
    }
  }
}

/**
 * Minimal fallback schema skeleton used only when the backend did not yet supply
 * `schemaJson` (e.g., offline initial inspection or legacy mocks). Online `$schema`
 * validation on the backend remains strictly required with no offline fallback.
 */
function buildFallbackMinimalSchema(): ParsedConfigSchema {
  const minimalRaw = JSON.stringify({
    title: 'Cardano Node Configuration (Fallback)',
    type: 'object',
    properties: {
      Configuration: {
        type: 'object',
        properties: {
          Consensus: {
            type: 'object',
            properties: {
              ConsensusMode: { type: 'string', enum: ['PraosMode', 'GenesisMode'], default: 'PraosMode' },
              PreparedForging: { type: 'boolean', default: true }
            }
          },
          Network: {
            type: 'object',
            properties: {
              PeerSharing: { type: 'boolean' },
              MaxConcurrencyDeadline: { type: 'integer', default: 1, minimum: 0, maximum: 18446744073709551615n.toString() },
              MaxConcurrencyBulkSync: { type: 'integer', default: 1, minimum: 0 }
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
            properties: {
              StartAsNonProducingNode: { type: 'boolean', default: false }
            }
          }
        }
      }
    }
  })
  const parsed = parseConfigSchema(minimalRaw)
  return { ...parsed, fromLiveSchema: false }
}

export function parseConfigSchema(schemaJson: string | null | undefined): ParsedConfigSchema {
  if (!schemaJson || !schemaJson.trim()) {
    return buildFallbackMinimalSchema()
  }

  let root: unknown
  try {
    root = parseConfigJson(normalizeSchemaNumericLiterals(schemaJson))
  } catch {
    return buildFallbackMinimalSchema()
  }

  if (!isPlainObject(root)) {
    return buildFallbackMinimalSchema()
  }

  const rootProps = isPlainObject(root.properties) ? root.properties : null
  const rawConfigNode = rootProps && isPlainObject(rootProps.Configuration) ? rootProps.Configuration : null
  if (!rawConfigNode) {
    return buildFallbackMinimalSchema()
  }

  const configResolved = resolveSchemaRef(rawConfigNode, root)
  const configProps = isPlainObject(configResolved.properties) ? configResolved.properties : null
  if (!configProps) {
    return buildFallbackMinimalSchema()
  }

  const sectionKeys = Object.keys(configProps).sort((a, b) => {
    const idxA = SECTION_ORDER.indexOf(a)
    const idxB = SECTION_ORDER.indexOf(b)
    if (idxA !== -1 && idxB !== -1) return idxA - idxB
    if (idxA !== -1) return -1
    if (idxB !== -1) return 1
    return a.localeCompare(b)
  })

  const sections: SchemaSectionDescriptor[] = []
  const fieldsByDotPath: Record<string, SchemaFieldDescriptor> = {}
  const allLeafFields: SchemaFieldDescriptor[] = []

  for (const secKey of sectionKeys) {
    const rawSec = configProps[secKey]
    if (!isPlainObject(rawSec)) continue
    const secResolved = resolveSchemaRef(rawSec, root)
    const secTitle = typeof secResolved.title === 'string' && secResolved.title.trim() ? secResolved.title.trim() : secKey
    const secDesc = typeof secResolved.description === 'string' ? secResolved.description : ''

    let fields: SchemaFieldDescriptor[]
    if (secKey === 'HermodTracing') {
      fields = [parseFieldNode(['HermodTracing'], 'HermodTracing', secResolved, root, false)]
    } else if (isPlainObject(secResolved.properties)) {
      const req = new Set(Array.isArray(secResolved.required) ? secResolved.required.map(String) : [])
      fields = Object.entries(secResolved.properties)
        .filter(([, val]) => isPlainObject(val))
        .map(([propKey, propVal]) =>
          parseFieldNode([secKey, propKey], secKey, propVal as Record<string, unknown>, root, req.has(propKey))
        )
    } else {
      fields = [parseFieldNode([secKey], secKey, secResolved, root, false)]
    }

    indexDescriptorTree(fields, fieldsByDotPath, allLeafFields)

    sections.push({
      key: secKey,
      title: secTitle,
      description: secDesc,
      networkManaged: NETWORK_MANAGED_SECTIONS.has(secKey),
      fields
    })
  }

  return {
    schemaId: typeof root.$id === 'string' ? root.$id : null,
    title: typeof root.title === 'string' ? root.title : null,
    description: typeof root.description === 'string' ? root.description : null,
    fromLiveSchema: true,
    sections,
    fieldsByDotPath,
    allLeafFields
  }
}

export function getAtPath(
  cfg: Record<string, unknown> | null | undefined,
  path: string[]
): { present: boolean; value: unknown } {
  if (!cfg || path.length === 0) return { present: false, value: undefined }
  let cursor: unknown = cfg
  for (let i = 0; i < path.length; i++) {
    const seg = path[i]
    if (!isPlainObject(cursor) || FORBIDDEN_PATH_SEGMENTS.has(seg) || !Object.prototype.hasOwnProperty.call(cursor, seg)) {
      return { present: false, value: undefined }
    }
    cursor = cursor[seg]
  }
  return { present: true, value: cursor }
}

export function setAtPath(
  cfg: Record<string, unknown>,
  path: string[],
  value: unknown
): boolean {
  if (path.length === 0) return false
  for (const seg of path) {
    if (FORBIDDEN_PATH_SEGMENTS.has(seg)) return false
  }
  let cursor: Record<string, unknown> = cfg
  for (let i = 0; i < path.length - 1; i++) {
    const seg = path[i]
    const existing = cursor[seg]
    if (!isPlainObject(existing)) {
      cursor[seg] = {}
    }
    cursor = cursor[seg] as Record<string, unknown>
  }
  cursor[path[path.length - 1]] = value
  return true
}

/**
 * Deletes the key at `path` inside `cfg` and prunes any newly empty parent objects
 * up to `protectedDepth` (default 0, meaning top-level sections like `Mempool: {}`
 * are also pruned when empty).
 */
export function deleteAtPathAndPrune(
  cfg: Record<string, unknown>,
  path: string[],
  protectedDepth = 0
): boolean {
  if (path.length === 0) return false
  for (const seg of path) {
    if (FORBIDDEN_PATH_SEGMENTS.has(seg)) return false
  }
  const parents: Array<{ obj: Record<string, unknown>; key: string }> = []
  let cursor: Record<string, unknown> = cfg
  for (let i = 0; i < path.length - 1; i++) {
    const seg = path[i]
    const next = cursor[seg]
    if (!isPlainObject(next)) return false
    parents.push({ obj: cursor, key: seg })
    cursor = next
  }
  const leaf = path[path.length - 1]
  if (!Object.prototype.hasOwnProperty.call(cursor, leaf)) {
    return false
  }
  delete cursor[leaf]

  for (let i = parents.length - 1; i >= protectedDepth; i--) {
    const { obj, key } = parents[i]
    const child = obj[key]
    if (isPlainObject(child) && Object.keys(child).length === 0) {
      delete obj[key]
    } else {
      break
    }
  }
  return true
}

export function isModifiedFromOriginal(
  draftCfg: Record<string, unknown> | null | undefined,
  originalCfg: Record<string, unknown> | null | undefined,
  path: string[]
): boolean {
  if (!originalCfg) return false
  const draftState = getAtPath(draftCfg, path)
  const origState = getAtPath(originalCfg, path)
  if (draftState.present !== origState.present) return true
  if (!draftState.present) return false
  return stringifyConfigJson(draftState.value) !== stringifyConfigJson(origState.value)
}

export function validateNumericBounds(
  rawInput: string,
  opts: {
    isInteger: boolean
    min?: bigint | number | null
    max?: bigint | number | null
    exclusiveMin?: bigint | number | null
    exclusiveMax?: bigint | number | null
  }
): { valid: boolean; parsed?: number | bigint; error?: string } {
  const trimmed = rawInput.trim()
  if (!trimmed) {
    return { valid: false, error: 'Value is required' }
  }

  if (opts.isInteger) {
    if (!/^-?\d+$/.test(trimmed)) {
      return { valid: false, error: 'Must be a whole integer' }
    }
    let bigVal: bigint
    try {
      bigVal = BigInt(trimmed)
    } catch {
      return { valid: false, error: 'Invalid integer' }
    }
    if (opts.min !== null && opts.min !== undefined) {
      const minBig = typeof opts.min === 'bigint' ? opts.min : BigInt(Math.ceil(opts.min))
      if (bigVal < minBig) {
        return { valid: false, error: `Must be >= ${minBig.toString()}` }
      }
    }
    if (opts.max !== null && opts.max !== undefined) {
      const maxBig = typeof opts.max === 'bigint' ? opts.max : BigInt(Math.floor(opts.max))
      if (bigVal > maxBig) {
        return { valid: false, error: `Must be <= ${maxBig.toString()}` }
      }
    }
    if (opts.exclusiveMin !== null && opts.exclusiveMin !== undefined) {
      const exMin = typeof opts.exclusiveMin === 'bigint' ? opts.exclusiveMin : BigInt(Math.floor(opts.exclusiveMin))
      if (bigVal <= exMin) {
        return { valid: false, error: `Must be > ${exMin.toString()}` }
      }
    }
    if (opts.exclusiveMax !== null && opts.exclusiveMax !== undefined) {
      const exMax = typeof opts.exclusiveMax === 'bigint' ? opts.exclusiveMax : BigInt(Math.ceil(opts.exclusiveMax))
      if (bigVal >= exMax) {
        return { valid: false, error: `Must be < ${exMax.toString()}` }
      }
    }
    const parsed =
      bigVal >= BigInt(Number.MIN_SAFE_INTEGER) && bigVal <= BigInt(Number.MAX_SAFE_INTEGER)
        ? Number(bigVal)
        : bigVal
    return { valid: true, parsed }
  }

  // Decimal number
  if (!/^-?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$/.test(trimmed)) {
    return { valid: false, error: 'Must be a valid number' }
  }
  const num = Number(trimmed)
  if (!Number.isFinite(num)) {
    return { valid: false, error: 'Must be a finite number' }
  }
  if (opts.min !== null && opts.min !== undefined && num < Number(opts.min)) {
    return { valid: false, error: `Must be >= ${opts.min}` }
  }
  if (opts.max !== null && opts.max !== undefined && num > Number(opts.max)) {
    return { valid: false, error: `Must be <= ${opts.max}` }
  }
  if (opts.exclusiveMin !== null && opts.exclusiveMin !== undefined && num <= Number(opts.exclusiveMin)) {
    return { valid: false, error: `Must be > ${opts.exclusiveMin}` }
  }
  if (opts.exclusiveMax !== null && opts.exclusiveMax !== undefined && num >= Number(opts.exclusiveMax)) {
    return { valid: false, error: `Must be < ${opts.exclusiveMax}` }
  }
  return { valid: true, parsed: num }
}

export function validatePathString(rawInput: string): { valid: boolean; parsed?: string; error?: string } {
  if (!rawInput.trim()) {
    return { valid: false, error: 'Path cannot be blank' }
  }
  if (rawInput !== rawInput.trim()) {
    return { valid: false, error: 'Path cannot have leading or trailing whitespace' }
  }
  for (let i = 0; i < rawInput.length; i++) {
    const code = rawInput.charCodeAt(i)
    if (code < 0x20 || code === 0x7f) {
      return { valid: false, error: 'Path cannot contain control characters' }
    }
  }
  return { valid: true, parsed: rawInput }
}

export function validatePrimitiveValue(
  field: SchemaFieldDescriptor,
  rawInput: unknown
): { valid: boolean; parsed?: unknown; error?: string } {
  switch (field.kind) {
    case 'boolean':
      return { valid: true, parsed: Boolean(rawInput) }
    case 'enum': {
      const str = String(rawInput ?? '')
      if (field.enumValues && !field.enumValues.includes(str)) {
        return { valid: false, error: `Must be one of: ${field.enumValues.join(', ')}` }
      }
      return { valid: true, parsed: str }
    }
    case 'integer':
      return validateNumericBounds(String(rawInput ?? ''), {
        isInteger: true,
        min: field.minimum,
        max: field.maximum,
        exclusiveMin: field.exclusiveMinimum,
        exclusiveMax: field.exclusiveMaximum
      })
    case 'number':
      return validateNumericBounds(String(rawInput ?? ''), {
        isInteger: false,
        min: field.minimum,
        max: field.maximum,
        exclusiveMin: field.exclusiveMinimum,
        exclusiveMax: field.exclusiveMaximum
      })
    case 'path':
      return validatePathString(String(rawInput ?? ''))
    case 'string': {
      const str = String(rawInput ?? '')
      return { valid: true, parsed: str }
    }
    default:
      return { valid: true, parsed: rawInput }
  }
}

export function formatBoundLabel(bound: bigint | number): string {
  if (typeof bound === 'bigint') {
    if (bound === UINT64_MAX) return 'uint64 max'
    if (bound === UINT32_MAX) return '4,294,967,295 (uint32 max)'
    if (bound === INT64_MAX) return 'int64 max'
    if (bound === INT64_MIN) return 'int64 min'
    return bound.toLocaleString('en-US')
  }
  return Number.isInteger(bound) ? bound.toLocaleString('en-US') : String(bound)
}

export function formatSchemaConstraint(field: SchemaFieldDescriptor): string {
  switch (field.kind) {
    case 'boolean':
      return 'Boolean (true / false)'
    case 'enum':
      return field.enumValues ? `Options: ${field.enumValues.join(' | ')}` : 'Enum'
    case 'integer':
    case 'number': {
      const base = field.kind === 'integer' ? 'Integer' : 'Number'
      const parts: string[] = []
      if (field.minimum !== null && field.minimum !== undefined) {
        parts.push(`min ${formatBoundLabel(field.minimum)}`)
      } else if (field.exclusiveMinimum !== null && field.exclusiveMinimum !== undefined) {
        parts.push(`> ${formatBoundLabel(field.exclusiveMinimum)}`)
      }
      if (field.maximum !== null && field.maximum !== undefined) {
        parts.push(`max ${formatBoundLabel(field.maximum)}`)
      } else if (field.exclusiveMaximum !== null && field.exclusiveMaximum !== undefined) {
        parts.push(`< ${formatBoundLabel(field.exclusiveMaximum)}`)
      }
      return parts.length > 0 ? `${base} (${parts.join(', ')})` : base
    }
    case 'path':
      return 'Filesystem path'
    case 'string-array':
      return 'List of paths'
    case 'composite':
      return 'Structured option'
    default:
      return 'String'
  }
}

export function formatDefaultValue(field: SchemaFieldDescriptor): string {
  if (!field.hasDefault) return 'Node built-in default'
  const val = field.defaultValue
  if (typeof val === 'boolean') return val ? 'true' : 'false'
  if (typeof val === 'string') return `"${val}"`
  if (isNumericValue(val)) return String(val)
  try {
    return stringifyConfigJson(val)
  } catch {
    return String(val)
  }
}
