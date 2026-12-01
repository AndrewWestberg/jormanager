import mitt from 'mitt'
import type { WalletItem } from '@/types'

// Define the events that can be emitted
type Events = {
  'edit-host': unknown
  'add-host': void
  'show-send-ada-modal': {
    walletItem?: WalletItem
    walletItems?: WalletItem[]
    isClaim: boolean
    isMultiClaim?: boolean
    isDefragment?: boolean
  }
  'hide-send-ada-modal': void
  'show-add-node-wizard': void
  'hide-add-node-wizard': void
  'show-add-wallet-wizard': void
  'hide-add-wallet-wizard': void
}

// Create the event emitter instance
export const emitter = mitt<Events>()

// Composable for using the event bus in components
export function useEventBus() {
  return emitter
}
