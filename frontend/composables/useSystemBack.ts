import { onMounted, type Ref } from 'vue'

/** The `system.back` event JClaw publishes once it is back after a restart, upgrade or database hand-off (JF-351). */
export interface SystemBack {
  /** The hand-off's event, which a dismissal remembers. */
  id: string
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

/** Kept across reloads: the server serves the notice for 10 minutes, and a closed one must not come back in them. */
export const SYSTEM_BACK_DISMISSED_KEY = 'jclaw-system-back-dismissed'

function dismissedId(): string | null {
  try {
    return localStorage.getItem(SYSTEM_BACK_DISMISSED_KEY)
  }
  catch {
    // Private-mode localStorage throws on access: nothing was kept.
    return null
  }
}

/**
 * The last "JClaw is back" notice, shared by every caller, until the operator closes it. The event stream replays
 * nothing, and a tab is usually still reconnecting when the notice goes out, so it is also read from
 * `GET /api/system/back` when a caller mounts and on each reconnect.
 */
export function useSystemBack(): { notice: Ref<SystemBack | null>, dismiss: () => void } {
  const notice = useState<SystemBack | null>('system:back', () => null)
  const authenticated = useState<boolean>('auth:authenticated')
  const { onEvent, onOpen } = useEventBus()

  function show(back: SystemBack) {
    if (back.id !== dismissedId()) notice.value = back
  }

  async function load() {
    if (!authenticated.value) return
    try {
      const status = await $fetch<{ systemBack: SystemBack | null }>('/api/system/back')
      // Past its 10 minutes the server serves none, which leaves a banner still open to the operator to close.
      if (status.systemBack) show(status.systemBack)
    }
    catch { /* the next event or reconnect corrects it */ }
  }

  onEvent('system.back', (data) => {
    show(data as SystemBack)
  })
  onOpen(() => {
    void load()
  })
  onMounted(() => {
    void load()
  })
  return {
    notice,
    dismiss: () => {
      const closed = notice.value
      notice.value = null
      if (!closed) return
      try {
        localStorage.setItem(SYSTEM_BACK_DISMISSED_KEY, closed.id)
      }
      catch { /* private mode: it stays closed until this tab reloads */ }
    },
  }
}
