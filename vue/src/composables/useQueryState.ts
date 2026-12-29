import { ref, watch, type Ref } from 'vue'
import { useRoute, useRouter, type LocationQueryValue } from 'vue-router'

export interface QueryStateOptions<T> {
  defaultValue: T
  parse?: (raw: string) => T | null
  serialize?: (value: T) => string | null
}

function firstQueryString(raw: LocationQueryValue | LocationQueryValue[] | undefined): string | null {
  if (Array.isArray(raw)) {
    return typeof raw[0] === 'string' ? raw[0] : null
  }
  return typeof raw === 'string' ? raw : null
}

/**
 * Syncs a reactive ref with a vue-router query parameter using router.replace,
 * omitting default values to keep bookmarked URLs clean. Safely degrades to a
 * plain local ref when mounted without an active router (e.g. isolated unit tests).
 */
export function useQueryState<T>(key: string, options: QueryStateOptions<T>): Ref<T> {
  let route: ReturnType<typeof useRoute> | null = null
  let router: ReturnType<typeof useRouter> | null = null
  try {
    route = useRoute()
    router = useRouter()
  } catch {
    route = null
    router = null
  }

  const parse = options.parse ?? ((raw: string) => raw as unknown as T)
  const serialize =
    options.serialize ??
    ((val: T) => {
      if (val === options.defaultValue || val === null || val === undefined || val === '') {
        return null
      }
      return String(val)
    })

  const readFromRoute = (): T => {
    if (!route?.query) return options.defaultValue
    const raw = firstQueryString(route.query[key])
    if (raw === null) return options.defaultValue
    const parsed = parse(raw)
    return parsed === null ? options.defaultValue : parsed
  }

  const state = ref<T>(readFromRoute()) as Ref<T>

  if (route && router) {
    let syncingFromRoute = false

    watch(
      () => route.query[key],
      () => {
        const next = readFromRoute()
        if (next !== state.value) {
          syncingFromRoute = true
          state.value = next
          syncingFromRoute = false
        }
      }
    )

    watch(state, (nextVal) => {
      if (syncingFromRoute) return
      const nextSerialized = serialize(nextVal)
      const currentSerialized = firstQueryString(route.query[key])
      if (nextSerialized === currentSerialized) return

      const nextQuery = { ...route.query }
      if (nextSerialized === null) {
        delete nextQuery[key]
      } else {
        nextQuery[key] = nextSerialized
      }
      void router.replace({ query: nextQuery }).catch(() => {
        // Ignore redundant navigation cancellations
      })
    })
  }

  return state
}
