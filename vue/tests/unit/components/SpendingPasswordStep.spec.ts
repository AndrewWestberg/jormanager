import { describe, it, expect, beforeEach } from 'vitest'
import { mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import SpendingPasswordStep from '@/components/SpendingPasswordStep.vue'
import { useJorManagerStore } from '@/stores/jormanager'

const globalMountConfig = {
  stubs: {
    'font-awesome-icon': { template: '<i class="fa-stub" />' }
  },
  directives: {
    'b-tooltip': {}
  }
}

describe('SpendingPasswordStep.vue', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
  })

  it('uses cyan primary CTA for non-destructive operations and exact verb+object action label', async () => {
    const store = useJorManagerStore()
    store.connected = true

    const wrapper = mount(SpendingPasswordStep, {
      props: {
        actionLabel: 'Save topology',
        targetLabel: 'tickr-core-1',
        summaryLabel: 'Changes',
        summaryValue: 'Write updated topology.json',
        summaryTone: 'cyan'
      },
      global: globalMountConfig
    })

    const confirmBtn = wrapper.find('#modal-confirm')
    expect(confirmBtn.classes()).toContain('btn-primary')
    expect(confirmBtn.classes()).not.toContain('btn-danger')
    expect(confirmBtn.text()).toContain('Save topology')
    expect(wrapper.find('[data-testid="spending-password-action"]').text()).toBe('Save topology')
    expect(wrapper.find('[data-testid="spending-password-target"]').text()).toBe('tickr-core-1')
    expect(wrapper.find('[data-testid="spending-password-detail"]').text()).toBe('Write updated topology.json')

    const input = wrapper.find('#spending-password-input')
    await input.setValue('my-secret-pass')
    await confirmBtn.trigger('click')

    expect(wrapper.emitted('submit')).toEqual([['my-secret-pass']])
    // Password is cleared from component memory immediately upon dispatch
    expect((input.element as HTMLInputElement).value).toBe('')
  })

  it('uses rose danger CTA only when summaryTone is rose (destructive actions)', () => {
    const store = useJorManagerStore()
    store.connected = true

    const wrapper = mount(SpendingPasswordStep, {
      props: {
        actionLabel: 'Retire pool',
        targetLabel: 'tickr-core-1',
        summaryLabel: 'Impact',
        summaryValue: 'Submit on-chain retirement certificate',
        summaryTone: 'rose'
      },
      global: globalMountConfig
    })

    const confirmBtn = wrapper.find('#modal-confirm')
    expect(confirmBtn.classes()).toContain('btn-danger')
    expect(confirmBtn.classes()).not.toContain('btn-primary')
    expect(wrapper.find('.jm-sp-shell--danger').exists()).toBe(true)
  })

  it('submits on Enter, emits clear-validation-error on input, and disables confirm when disconnected', async () => {
    const store = useJorManagerStore()
    store.connected = true

    const wrapper = mount(SpendingPasswordStep, {
      props: {
        actionLabel: 'Send ADA',
        targetLabel: 'pool_fees',
        summaryValue: '10 ADA + 0.17 ADA fee',
        summaryTone: 'emerald',
        errorMessage: 'Enter your spending password to continue.',
        errorKind: 'validation'
      },
      global: globalMountConfig
    })

    expect(wrapper.find('[data-testid="spending-password-error"]').text()).toContain(
      'Enter your spending password to continue.'
    )

    const input = wrapper.find('#spending-password-input')
    await input.setValue('typed-pass')
    expect(wrapper.emitted('clear-validation-error')).toBeTruthy()

    await input.trigger('keydown', { key: 'Enter' })
    expect(wrapper.emitted('submit')).toEqual([['typed-pass']])

    store.connected = false
    await wrapper.vm.$nextTick()
    expect(wrapper.find('#modal-confirm').attributes('disabled')).toBeDefined()
    expect(wrapper.text()).toContain('Connection lost')
  })

  it('emits cancel and clears the password when Back is clicked', async () => {
    const store = useJorManagerStore()
    store.connected = true

    const wrapper = mount(SpendingPasswordStep, {
      props: {
        actionLabel: 'Cast vote',
        targetLabel: 'tickr-core-1',
        summaryValue: 'Vote YES on gov_action1…',
        cancelLabel: 'Back'
      },
      global: globalMountConfig
    })

    const input = wrapper.find('#spending-password-input')
    await input.setValue('temp-pass')
    await wrapper.find('#modal-cancel').trigger('click')

    expect(wrapper.emitted('cancel')).toHaveLength(1)
    expect((input.element as HTMLInputElement).value).toBe('')
  })
})
