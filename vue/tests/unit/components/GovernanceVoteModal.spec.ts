import { afterEach, describe, expect, it, vi } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createBootstrap } from 'bootstrap-vue-next'
import GovernanceVoteModal from '@/components/GovernanceVoteModal.vue'
import { useJorManagerStore } from '@/stores/jormanager'
import { useSpendingPasswordModalStore } from '@/stores/spendingPasswordModal'
import type { Host } from '@/types'

afterEach(() => { document.body.innerHTML = ''; vi.restoreAllMocks() })

describe('governance submission', () => {
  it('uses inline spending-password step without nesting modals and retains the request ID after an uncertain outcome', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    const modalStore = useSpendingPasswordModalStore()
    store.connected = true
    store.nodes = [{ id: 1, name: 'Pool', type: 'core', poolId: 'pool1', color: '#000', status: 'Running',
      host: { type: 'local', hostname: 'localhost', sshUser: 'cardano', sshPort: 22, sshPemPath: '', cardanoCliPath: '/bin/cardano-cli', cardanoNodePath: '/bin/cardano-node', nodeHomePath: '/node' } }]
    store.walletItems = [{ id: 2, name: 'Fees', type: 'payment', hasPaymentKeys: true, paymentAddress: 'addr_fees', paymentAddrLovelace: '10000000', stakingAddrLovelace: '0', nativeAssetMap: {} }]
    const submit = vi.spyOn(store, 'submitGovernance').mockResolvedValue({ requestId: 'id', txId: 'tx', networkKey: 'network', era: 'conway', fee: '1', deposit: '0', refund: '0', state: 'submission_uncertain' })
    const wrapper = mount(GovernanceVoteModal, { props: { modelValue: true }, attachTo: document.body, global: { plugins: [pinia, createBootstrap()], directives: { 'b-tooltip': {} }, stubs: { FontAwesomeIcon: true } } })
    await flushPromises()
    const modal = document.querySelector('.modal') as HTMLElement
    const fee = modal.querySelector('select') as HTMLSelectElement
    fee.value = '2'
    fee.dispatchEvent(new Event('change', { bubbles: true }))
    const action = modal.querySelector('input[placeholder="gov_action1..."]') as HTMLInputElement
    action.value = `gov_action1${'a'.repeat(50)}`
    action.dispatchEvent(new Event('input', { bubbles: true }))
    const rationale = modal.querySelector('textarea') as HTMLTextAreaElement
    rationale.value = 'Because'
    rationale.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()
    const button = Array.from(modal.querySelectorAll('button')).find(btn => btn.textContent?.includes('Cast vote'))!
    button.click()
    await flushPromises()

    expect(modalStore.isVisible).toBe(false)
    expect(modal.querySelector('[data-testid="spending-password-step"]')).not.toBeNull()
    expect(modal.querySelector('[data-testid="spending-password-action"]')?.textContent?.trim()).toBe('Cast vote')
    expect(modal.querySelector('[data-testid="spending-password-target"]')?.textContent).toContain('gov_action1')
    expect(modal.querySelector('[data-testid="spending-password-detail"]')?.textContent).toContain('Fees - ₳10.000000')
    expect(submit).not.toHaveBeenCalled()

    const submitInline = async (password: string) => {
      const pwInput = modal.querySelector<HTMLInputElement>('#spending-password-input')!
      pwInput.value = password
      pwInput.dispatchEvent(new Event('input', { bubbles: true }))
      modal.querySelector<HTMLButtonElement>('#modal-confirm')!.click()
      await flushPromises()
    }

    await submitInline('secret')
    expect(modal.querySelector('[data-testid="spending-password-error"]')?.getAttribute('data-error-kind')).toBe('uncertain')
    const firstRequestId = submit.mock.calls[0][0]
    expect(submit).toHaveBeenCalledWith(firstRequestId, expect.objectContaining({ rationale: 'Because', feesAccountId: 2 }), 'secret')
    expect(modal.textContent).toContain('submission_uncertain')

    // Retrying reuses the same requestId
    await submitInline('secret')
    expect(submit.mock.calls[1][0]).toBe(firstRequestId)
    wrapper.unmount()
  })

  it('excludes deleted and relay nodes from voting pool checkboxes while including core and pool nodes', async () => {
    const pinia = createPinia()
    setActivePinia(pinia)
    const store = useJorManagerStore()
    store.connected = true
    const host: Host = { type: 'local', hostname: 'localhost', sshUser: 'cardano', sshPort: 22, sshPemPath: '', cardanoCliPath: '/bin/cardano-cli', cardanoNodePath: '/bin/cardano-node', nodeHomePath: '/node' }
    store.nodes = [
      { id: 1, name: 'ActivePool', type: 'core', poolId: 'pool1', color: '#000', status: 'Running', host },
      { id: 2, name: 'ChildPool', type: 'pool', poolId: 'pool2', color: '#111', status: 'Running', host },
      { id: 3, name: 'DeletedPool', type: 'core', poolId: 'pool3', color: '#222', status: 'Stopped', isDeleted: true, host },
      { id: 4, name: 'RelayNode', type: 'relay', poolId: '', color: '#333', status: 'Running', host }
    ]
    const wrapper = mount(GovernanceVoteModal, { props: { modelValue: true }, attachTo: document.body, global: { plugins: [pinia, createBootstrap()], directives: { 'b-tooltip': {} }, stubs: { FontAwesomeIcon: true } } })
    await flushPromises()
    const modal = document.querySelector('.modal') as HTMLElement
    expect(modal.textContent).toContain('ActivePool')
    expect(modal.textContent).toContain('ChildPool')
    expect(modal.textContent).not.toContain('DeletedPool')
    expect(modal.textContent).not.toContain('RelayNode')
    wrapper.unmount()
  })
})
