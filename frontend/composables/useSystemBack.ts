import type { Ref } from 'vue'

/** The `system.back` event JClaw publishes once it is back after a restart, upgrade or database hand-off (JF-351). */
export interface SystemBack {
  kind: 'restart' | 'upgrade' | 'restore' | 'repair' | 'compact'
  requestedBy: string
  conversationId?: number
  detail?: string
  occurredAt: string
  downAt: string
  backAt: string
  outcome: 'succeeded' | 'failed' | 'unrecorded' | 'pending'
  result: string
  notice: string
}

/**
 * The last "JClaw is back" notice this tab received, shared by every caller, until the operator closes it. The event
 * stream replays nothing, so a tab that connects after the notice went out never shows it.
 */
export function useSystemBack(): { notice: Ref<SystemBack | null>, dismiss: () => void } {
  const notice = useState<SystemBack | null>('system:back', () => null)
  const { onEvent } = useEventBus()
  onEvent('system.back', (data) => {
    notice.value = data as SystemBack
  })
  return {
    notice,
    dismiss: () => {
      notice.value = null
    },
  }
}
