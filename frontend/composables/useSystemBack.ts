import { useDocumentVisibility } from '@vueuse/core'
import { onMounted, onScopeDispose, reactive, readonly, ref, watch, type Ref } from 'vue'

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

/** How long a notice of a hand-off that succeeded stays up before it closes itself; any other outcome may need acting on. */
export const SYSTEM_BACK_FADE_MS = 8_000

/** What holds the fade: the pointer over the banner, or keyboard focus inside it. */
export type SystemBackHold = 'pointer' | 'focus'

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
 * The last "JClaw is back" notice, shared by every caller, until the operator closes it or, for a hand-off that
 * succeeded, it closes itself {@link SYSTEM_BACK_FADE_MS} after it is shown. That count runs only while the tab is
 * visible and nothing the caller reports through `hold` is on the banner. The event stream replays nothing, and a
 * tab is usually still reconnecting when the notice goes out, so it is also read from `GET /api/system/back` when a
 * caller mounts and on each reconnect.
 */
export function useSystemBack(): {
  notice: Ref<SystemBack | null>
  dismiss: () => void
  hold: (by: SystemBackHold, on: boolean) => void
  /** Whether the last notice closed itself, the one close that fades out; the close button takes it away at once. */
  fades: Readonly<Ref<boolean>>
} {
  const notice = useState<SystemBack | null>('system:back', () => null)
  const authenticated = useState<boolean>('auth:authenticated')
  const { onEvent, onOpen } = useEventBus()
  const held = reactive<Record<SystemBackHold, boolean>>({ pointer: false, focus: false })
  const visibility = useDocumentVisibility()
  const fades = ref(false)
  let countdown: ReturnType<typeof setTimeout> | undefined

  function show(back: SystemBack) {
    if (back.id === dismissedId()) return
    // A closed banner, or one still fading out, gets no pointerleave or focusout as it leaves: its hold must not pass on.
    if (!notice.value) Object.assign(held, { pointer: false, focus: false })
    notice.value = back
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

  function close(byCount: boolean) {
    const closed = notice.value
    fades.value = byCount
    notice.value = null
    if (!closed) return
    try {
      localStorage.setItem(SYSTEM_BACK_DISMISSED_KEY, closed.id)
    }
    catch { /* private mode: it stays closed until this tab reloads */ }
  }

  // Keyed on the id, so a reconnect serving the same notice again leaves its count running. A release starts the
  // full count again rather than resuming it: the operator who just looked away gets the whole time to read it.
  watch(
    () => notice.value?.outcome === 'succeeded' && !held.pointer && !held.focus && visibility.value === 'visible'
      ? notice.value.id
      : null,
    (counting) => {
      clearTimeout(countdown)
      if (counting) countdown = setTimeout(() => close(true), SYSTEM_BACK_FADE_MS)
    },
    { immediate: true },
  )
  onScopeDispose(() => clearTimeout(countdown))

  return {
    notice,
    dismiss: () => close(false),
    hold: (by, on) => {
      held[by] = on
    },
    fades: readonly(fades),
  }
}
