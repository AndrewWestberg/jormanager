import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import App from '@/App.vue'
import { useJorManagerStore } from '@/stores/jormanager'

describe('App.vue shell & toast auto-dismiss durations', () => {
  beforeEach(() => {
    vi.useFakeTimers()
    setActivePinia(createPinia())
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  function mountApp() {
    const store = useJorManagerStore()
    vi.spyOn(store, 'connectToServer').mockImplementation(() => undefined)
    vi.spyOn(store, 'disconnectFromServer').mockImplementation(() => undefined)

    const wrapper = mount(App, {
      global: {
        stubs: {
          Header: { template: '<header />' },
          ConnectionStatusBanner: { template: '<div />' },
          SpendingPasswordConfirmModal: { template: '<div />' },
          'router-view': { template: '<div />' },
          'font-awesome-icon': { template: '<i />' },
          BToast: {
            props: ['modelValue', 'isStatus'],
            template:
              '<div v-if="modelValue" class="b-toast-stub" :data-status="String(isStatus)"><slot name="title" /><slot /></div>'
          }
        }
      }
    })
    return { store, wrapper }
  }

  it('renders a skip link targeting #main-content with tabindex=-1', () => {
    const { wrapper } = mountApp()
    const skipLink = wrapper.find('a.jm-skip-link')
    expect(skipLink.exists()).toBe(true)
    expect(skipLink.attributes('href')).toBe('#main-content')

    const main = wrapper.find('main#main-content')
    expect(main.exists()).toBe(true)
    expect(main.attributes('tabindex')).toBe('-1')
  })

  it('auto-dismisses success (4000ms), info (4500ms), and warning (7000ms) toasts while keeping danger sticky', async () => {
    const { store, wrapper } = mountApp()

    store.toastSuccess = { title: 'Saved', message: 'Success toast' }
    store.toastInfo = { title: 'Info', message: 'Info toast' }
    store.toastWarn = { title: 'Warning', message: 'Warning toast' }
    store.toastError = { title: 'Error', message: 'Sticky error toast' }
    await flushPromises()

    expect(wrapper.findAll('.b-toast-stub')).toHaveLength(4)

    // At 3999ms all 4 remain visible
    vi.advanceTimersByTime(3999)
    await flushPromises()
    expect(wrapper.findAll('.b-toast-stub')).toHaveLength(4)

    // At 4000ms success dismisses
    vi.advanceTimersByTime(1)
    await flushPromises()
    expect(wrapper.find('.jm-toast-success').exists()).toBe(false)
    expect(wrapper.find('.jm-toast-info').exists()).toBe(true)
    expect(wrapper.find('.jm-toast-warning').exists()).toBe(true)
    expect(wrapper.find('.jm-toast-danger').exists()).toBe(true)

    // At 4500ms info dismisses
    vi.advanceTimersByTime(500)
    await flushPromises()
    expect(wrapper.find('.jm-toast-info').exists()).toBe(false)
    expect(wrapper.find('.jm-toast-warning').exists()).toBe(true)

    // At 7000ms warning dismisses
    vi.advanceTimersByTime(2500)
    await flushPromises()
    expect(wrapper.find('.jm-toast-warning').exists()).toBe(false)
    expect(wrapper.find('.jm-toast-danger').exists()).toBe(true)

    // Even after 60s, danger toast remains sticky
    vi.advanceTimersByTime(60_000)
    await flushPromises()
    expect(wrapper.find('.jm-toast-danger').exists()).toBe(true)
  })
})
