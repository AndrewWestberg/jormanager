import { describe, it, expect } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createRouter, createMemoryHistory } from 'vue-router'
import { useQueryState } from '@/composables/useQueryState'

describe('useQueryState', () => {
  it('syncs state with vue-router query parameters and updates when route changes', async () => {
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        {
          path: '/nodes',
          component: {
            setup() {
              const role = useQueryState('role', { defaultValue: 'all' })
              const search = useQueryState('q', { defaultValue: '' })
              return { role, search }
            },
            template: '<div data-testid="state">{{ role }}|{{ search }}</div>'
          }
        }
      ]
    })

    await router.push('/nodes?role=relay&q=eu')
    await router.isReady()

    const wrapper = mount(
      { template: '<router-view />' },
      { global: { plugins: [router] } }
    )
    await flushPromises()

    expect(wrapper.find('[data-testid="state"]').text()).toBe('relay|eu')

    await router.replace({ path: '/nodes', query: { role: 'core' } })
    await flushPromises()
    expect(wrapper.find('[data-testid="state"]').text()).toBe('core|')
  })

  it('writes non-default query values, removes key when reset to default, and supports custom parsers', async () => {
    let roleRef!: ReturnType<typeof useQueryState<string>>
    let hostIdRef!: ReturnType<typeof useQueryState<number | null>>
    const router = createRouter({
      history: createMemoryHistory(),
      routes: [
        {
          path: '/nodes',
          component: {
            setup() {
              roleRef = useQueryState('role', { defaultValue: 'all' })
              hostIdRef = useQueryState<number | null>('host', {
                defaultValue: null,
                parse: (raw) => {
                  const n = Number(raw)
                  return Number.isInteger(n) && n > 0 ? n : null
                }
              })
              return { role: roleRef, hostId: hostIdRef }
            },
            template: '<div>{{ role }}|{{ hostId }}</div>'
          }
        }
      ]
    })

    await router.push('/nodes?host=42')
    await router.isReady()

    mount({ template: '<router-view />' }, { global: { plugins: [router] } })
    await flushPromises()

    expect(roleRef.value).toBe('all')
    expect(hostIdRef.value).toBe(42)
    expect(router.currentRoute.value.query.role).toBeUndefined()

    roleRef.value = 'pool'
    await flushPromises()
    expect(router.currentRoute.value.query.role).toBe('pool')

    roleRef.value = 'all'
    await flushPromises()
    expect(router.currentRoute.value.query.role).toBeUndefined()
  })

  it('degrades safely to local ref state when mounted without vue-router', () => {
    let filterRef!: ReturnType<typeof useQueryState<string>>
    const wrapper = mount({
      setup() {
        filterRef = useQueryState('status', { defaultValue: 'all' })
        return { status: filterRef }
      },
      template: '<div>{{ status }}</div>'
    })

    expect(wrapper.text()).toBe('all')

    filterRef.value = 'missed'
    expect(filterRef.value).toBe('missed')
  })
})
