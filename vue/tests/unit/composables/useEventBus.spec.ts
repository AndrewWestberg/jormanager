import { afterEach, describe, expect, it, vi } from 'vitest'
import { emitter, useEventBus } from '@/composables/useEventBus'
import type { Host, WalletItem } from '@/types'

afterEach(() => {
  emitter.all.clear()
  vi.restoreAllMocks()
})

const sampleWalletItem: WalletItem = {
  id: 7,
  name: 'pool_owner',
  type: 'stake',
  paymentAddr: 'addr_test1qzpoolowner',
  paymentAddress: 'addr_test1qzpoolowner',
  hasPaymentKeys: true,
  paymentAddrLovelace: '50000000',
  stakingAddr: 'stake_test1uzpoolowner',
  stakingAddrRegistered: true,
  stakingAddrLovelace: '2500000',
  nativeAssetMap: {}
}

describe('useEventBus composable', () => {
  it('returns the shared singleton emitter across calls', () => {
    const firstBus = useEventBus()
    const secondBus = useEventBus()

    expect(firstBus).toBe(emitter)
    expect(secondBus).toBe(firstBus)
  })

  it('emits and delivers typed payloads for send-ada and host events', () => {
    const bus = useEventBus()
    const sendAdaListener = vi.fn()
    const editHostListener = vi.fn()

    bus.on('show-send-ada-modal', sendAdaListener)
    bus.on('edit-host', editHostListener)

    const sendPayload = {
      walletItem: sampleWalletItem,
      walletItems: [sampleWalletItem],
      isClaim: false,
      isMultiClaim: false,
      isDefragment: true
    }
    bus.emit('show-send-ada-modal', sendPayload)

    expect(sendAdaListener).toHaveBeenCalledTimes(1)
    expect(sendAdaListener).toHaveBeenCalledWith(sendPayload)
    expect(editHostListener).not.toHaveBeenCalled()

    const hostPayload: Host = {
      id: 4,
      type: 'remote',
      hostname: 'relay.pool.io',
      sshUser: 'cardano',
      sshPort: 2222,
      sshPemPath: '/home/cardano/.ssh/id_ed25519',
      cardanoCliPath: '/usr/local/bin/cardano-cli',
      cardanoNodePath: '/usr/local/bin/cardano-node',
      nodeHomePath: '/opt/cardano'
    }
    bus.emit('edit-host', hostPayload)

    expect(editHostListener).toHaveBeenCalledTimes(1)
    expect(editHostListener).toHaveBeenCalledWith(hostPayload)
  })

  it('delivers void modal and wizard lifecycle events without cross-channel leakage', () => {
    const bus = useEventBus()
    const receivedOrder: string[] = []

    const voidEvents = [
      'add-host',
      'hide-send-ada-modal',
      'show-add-node-wizard',
      'hide-add-node-wizard',
      'show-add-wallet-wizard',
      'hide-add-wallet-wizard'
    ] as const

    for (const eventName of voidEvents) {
      bus.on(eventName, () => {
        receivedOrder.push(eventName)
      })
    }

    bus.emit('add-host')
    bus.emit('show-add-node-wizard')
    bus.emit('hide-add-node-wizard')
    bus.emit('show-add-wallet-wizard')
    bus.emit('hide-add-wallet-wizard')
    bus.emit('hide-send-ada-modal')

    expect(receivedOrder).toEqual([
      'add-host',
      'show-add-node-wizard',
      'hide-add-node-wizard',
      'show-add-wallet-wizard',
      'hide-add-wallet-wizard',
      'hide-send-ada-modal'
    ])
  })

  it('invokes multiple subscribers in registration order and supports selective and channel-wide unsubscription', () => {
    const bus = useEventBus()
    const callOrder: string[] = []

    const firstListener = vi.fn(() => {
      callOrder.push('first')
    })
    const secondListener = vi.fn(() => {
      callOrder.push('second')
    })
    const wildcardListener = vi.fn()

    bus.on('edit-host', firstListener)
    bus.on('edit-host', secondListener)
    bus.on('*', wildcardListener)

    bus.emit('edit-host', { id: 1 })
    expect(callOrder).toEqual(['first', 'second'])
    expect(wildcardListener).toHaveBeenCalledWith('edit-host', { id: 1 })

    // Unsubscribe only firstListener; secondListener remains active
    bus.off('edit-host', firstListener)
    bus.emit('edit-host', { id: 2 })
    expect(firstListener).toHaveBeenCalledTimes(1)
    expect(secondListener).toHaveBeenCalledTimes(2)
    expect(secondListener).toHaveBeenLastCalledWith({ id: 2 })

    // Channel-wide unsubscribe removes all remaining handlers for edit-host
    bus.off('edit-host')
    bus.emit('edit-host', { id: 3 })
    expect(secondListener).toHaveBeenCalledTimes(2)
  })
})
