// The Chat page's side-panel frame (mockup M1, _bmad-output/ux/M1/shell.md): each panel reports what it has, and the
// frame decides where its slot shows. Panels never place themselves and never move focus.
import { computed, inject, nextTick, provide, reactive, ref, watch, type ComputedRef, type InjectionKey, type Ref } from 'vue'

export type ChatShellSlot = 'outline' | 'rail'
/** `slim` is the outline's 48 px column, shown only beside a rail that docked first (shell.md §4, F1). */
export type ChatShellSlotMode = 'docked' | 'slim' | 'overlay' | 'hidden'

export interface ChatShellSlotView {
  /** Its header toggle is shown. */
  reachable: boolean
  mode: ChatShellSlotMode
  /** Docked (full or slim), or an overlay that is open. */
  shown: boolean
  /** The rail's count while it is out of view (VA10); always 0 for the outline. */
  badge: number
  badgeLabel: string
  /** The outline's newcomer mark: it wants a place, has none, and has not been opened since it arrived. */
  dot: boolean
  /** Hidden, and opening it would need an overlay the window has no room for (shell.md §5, F18). */
  noRoom: boolean
}

export const OUTLINE_W = 256
export const OUTLINE_SLIM_W = 48
export const RAIL_W = 320
export const RAIL_W_NARROW = 288
export const RAIL_NARROW_BELOW = 1120
export const CONVERSATION_MIN = 480
export const OVERLAY_ONLY_BELOW = 736
/** An overlay's 49 px header and about six outline rows. */
export const OVERLAY_HOST_MIN = 200

export const SLOT_STORAGE_KEY: Record<ChatShellSlot, string> = { outline: 'jclaw-chat-outline', rail: 'jclaw-chat-rail' }
/** The four slot boxes a popup can open from (shell.md §9, F17). */
export const SLOT_BOX_SELECTOR = '#chat-outline-panel-overlay, #chat-rail-panel-overlay, #chat-outline-panel, #chat-rail-panel'

export type ChatShellPlacement = Record<ChatShellSlot, 'docked' | 'slim' | 'none'>

/**
 * Walks the arrival order and places each slot while the conversation keeps {@link CONVERSATION_MIN}: the slot that
 * was there first keeps its dock, and the outline takes its slim form only beside a rail already docked, never to
 * admit a newcomer (shell.md §4).
 */
export function placeSlots(width: number, order: readonly ChatShellSlot[], wants: (slot: ChatShellSlot) => boolean): ChatShellPlacement {
  const out: ChatShellPlacement = { outline: 'none', rail: 'none' }
  if (width < OVERLAY_ONLY_BELOW) return out
  const railWidth = width >= RAIL_NARROW_BELOW ? RAIL_W : RAIL_W_NARROW
  let room = width - CONVERSATION_MIN
  for (const slot of order) {
    if (!wants(slot)) continue
    const need = slot === 'outline' ? OUTLINE_W : railWidth
    if (need <= room) {
      out[slot] = 'docked'
      room -= need
    }
    else if (slot === 'outline' && out.rail === 'docked' && OUTLINE_SLIM_W <= room) {
      out[slot] = 'slim'
      room -= OUTLINE_SLIM_W
    }
  }
  return out
}

export interface ChatShellApi {
  /** The chat page's own width W, from the frame's ResizeObserver. */
  width: Readonly<Ref<number>>
  outline: ComputedRef<ChatShellSlotView>
  rail: ComputedRef<ChatShellSlotView>
  /** A panel reports content; a slot is available while any of its sources is. */
  setAvailable: (slot: ChatShellSlot, available: boolean, source?: string) => void
  /** The toggle shows with nothing to dock yet (the rail on a web conversation, D10). */
  setReachable: (slot: ChatShellSlot, reachable: boolean, source?: string) => void
  /** One rail section's share of the badge: `count` items, said as `label` ("2 waiting"). */
  setBadge: (source: string, count: number, label: string) => void
  /** `opener` is the element id focus returns to when an overlay this opens closes. */
  toggle: (slot: ChatShellSlot, opener?: string) => void
  close: (slot: ChatShellSlot) => void
  /** Opens the full outline as an overlay from the slim column (Expand, or → on a mark). */
  expandSlim: (opener: string) => void
  /** The open overlay: menus and tooltips inside it collide with its edges. */
  boundary: Readonly<Ref<HTMLElement | null>>
  /** The overlay host, the transcript region overlays cover. */
  host: Readonly<Ref<HTMLElement | null>>
  /** The box a popup opened from `el` must stay inside: the slot `el` sits in, docked or overlay, else the host. */
  boundaryFor: (el: Element | null | undefined) => HTMLElement | null
  /** The host is under OVERLAY_HOST_MIN and an open overlay runs on over the docked cards. */
  sheet: Readonly<Ref<boolean>>
}

/** What the frame component writes and reads on top of the panels' API. */
export interface ChatShellFrame extends ChatShellApi {
  width: Ref<number>
  hostHeight: Ref<number>
  cardsHeight: Ref<number>
  host: Ref<HTMLElement | null>
  overlayEl: Ref<HTMLElement | null>
  overlayOpen: Readonly<Ref<ChatShellSlot | null>>
  placement: ComputedRef<ChatShellPlacement>
  /** The host and the docked cards together are under OVERLAY_HOST_MIN: no overlay can open. */
  tooShort: ComputedRef<boolean>
  /** Closes the open overlay where focus already went elsewhere, so focus is left where it is. */
  dismissOverlay: () => void
}

export const CHAT_SHELL: InjectionKey<ChatShellFrame> = Symbol('chat-shell')

const SLOTS: readonly ChatShellSlot[] = ['rail', 'outline']

export const toggleId = (slot: ChatShellSlot) => `chat-${slot}-toggle`
export const overlayTitleId = (slot: ChatShellSlot) => `chat-${slot}-title-overlay`

// Private-mode localStorage throws on access.
function readClosed(slot: ChatShellSlot): boolean {
  try {
    return localStorage.getItem(SLOT_STORAGE_KEY[slot]) === 'closed'
  }
  catch {
    return false
  }
}
function writeClosed(slot: ChatShellSlot, closed: boolean) {
  try {
    localStorage.setItem(SLOT_STORAGE_KEY[slot], closed ? 'closed' : 'open')
  }
  catch {
    // Nothing to keep: the close holds for this page only.
  }
}

function focusId(id: string) {
  document.getElementById(id)?.focus()
}

export function createChatShell(): ChatShellFrame {
  const width = ref(0)
  const hostHeight = ref(0)
  const cardsHeight = ref(0)
  const host = ref<HTMLElement | null>(null)
  const overlayEl = ref<HTMLElement | null>(null)

  const availableBy = reactive(new Map<string, boolean>())
  const reachableBy = reactive(new Map<string, boolean>())
  const badges = reactive(new Map<string, { count: number, label: string }>())

  const userClosed = reactive<Record<ChatShellSlot, boolean>>({ outline: readClosed('outline'), rail: readClosed('rail') })
  /** The operator opened it from its toggle with nothing in it (D10). */
  const userOpened = reactive<Record<ChatShellSlot, boolean>>({ outline: false, rail: false })
  const seen = reactive<Record<ChatShellSlot, boolean>>({ outline: false, rail: false })
  const arrival = ref<ChatShellSlot[]>([])
  const overlayOpen = ref<ChatShellSlot | null>(null)
  let opener: string | null = null

  const anyFor = (map: Map<string, boolean>, slot: ChatShellSlot) => {
    for (const [key, on] of map) if (on && key.startsWith(`${slot}:`)) return true
    return false
  }
  const available = (slot: ChatShellSlot) => anyFor(availableBy, slot)
  const reachable = (slot: ChatShellSlot) => available(slot) || anyFor(reachableBy, slot) || userOpened[slot]
  const wants = (slot: ChatShellSlot) => !userClosed[slot] && (available(slot) || userOpened[slot])

  // A slot joins the order when it starts wanting a place and leaves it when it stops; on first load with both
  // wanting, the rail goes first (live, actionable work) and the outline waits behind its toggle.
  watch(() => SLOTS.map(wants), () => {
    const next = arrival.value.filter(wants)
    for (const slot of SLOTS) {
      if (wants(slot) && !next.includes(slot)) {
        next.push(slot)
        seen[slot] = false
      }
    }
    arrival.value = next
  }, { immediate: true, flush: 'sync' })

  const placement = computed(() => placeSlots(width.value, arrival.value, wants))
  const tooShort = computed(() => hostHeight.value + cardsHeight.value < OVERLAY_HOST_MIN)
  const sheet = computed(() => hostHeight.value < OVERLAY_HOST_MIN && !tooShort.value)

  // A hidden slot whose toggle would open it as an overlay (a press moves it last in the order) while no overlay fits.
  const noRoom = (slot: ChatShellSlot) => tooShort.value
    && placeSlots(width.value, [...arrival.value.filter(s => s !== slot), slot], s => s === slot || wants(s))[slot] === 'none'

  const railBadge = computed(() => {
    let count = 0
    const parts: string[] = []
    for (const b of badges.values()) {
      if (b.count <= 0) continue
      count += b.count
      parts.push(b.label)
    }
    return { count, label: parts.join(', ') }
  })

  function view(slot: ChatShellSlot): ChatShellSlotView {
    if (!reachable(slot)) return { reachable: false, mode: 'hidden', shown: false, badge: 0, badgeLabel: '', dot: false, noRoom: false }
    const p = placement.value[slot]
    const mode: ChatShellSlotMode = p === 'docked' ? 'docked' : p === 'slim' ? 'slim' : 'overlay'
    const shown = p !== 'none' || overlayOpen.value === slot
    const badge = slot === 'rail' && !shown ? railBadge.value.count : 0
    return {
      reachable: true,
      mode,
      shown,
      badge,
      badgeLabel: badge ? railBadge.value.label : '',
      dot: slot === 'outline' && !shown && wants(slot) && !seen[slot],
      noRoom: !shown && noRoom(slot),
    }
  }
  const outline = computed(() => view('outline'))
  const rail = computed(() => view('rail'))

  watch([() => outline.value.shown, () => rail.value.shown], ([o, r]) => {
    if (o) seen.outline = true
    if (r) seen.rail = true
  }, { flush: 'sync' })

  // An open overlay closes when its slot docks after all, loses its place, or the window leaves it no room.
  watch([placement, tooShort, () => overlayOpen.value && reachable(overlayOpen.value)], () => {
    const open = overlayOpen.value
    if (!open) return
    if (placement.value[open] === 'docked' || tooShort.value || !reachable(open)) overlayOpen.value = null
  })

  function setClosed(slot: ChatShellSlot, closed: boolean) {
    userClosed[slot] = closed
    if (closed) userOpened[slot] = false
    writeClosed(slot, closed)
  }

  function openOverlay(slot: ChatShellSlot, from: string) {
    // One overlay at a time: opening one closes the other without moving focus to it.
    overlayOpen.value = slot
    opener = from
    nextTick(() => focusId(overlayTitleId(slot)))
  }

  function close(slot: ChatShellSlot) {
    if (overlayOpen.value === slot) {
      overlayOpen.value = null
      const back = opener ?? toggleId(slot)
      opener = null
      nextTick(() => focusId(back))
      return
    }
    setClosed(slot, true)
    nextTick(() => focusId(toggleId(slot)))
  }

  function toggle(slot: ChatShellSlot, from?: string) {
    if (overlayOpen.value === slot) {
      close(slot)
      return
    }
    const v = view(slot)
    // A docked slot is a disclosure: focus stays on the toggle that hid it.
    if (v.reachable && (v.mode === 'docked' || v.mode === 'slim')) {
      setClosed(slot, true)
      return
    }
    if (v.noRoom) return
    // Reopening makes the slot want a place again, and the order watcher puts it last: it never evicts a docked slot.
    setClosed(slot, false)
    userOpened[slot] = true
    if (placement.value[slot] === 'none') openOverlay(slot, from ?? toggleId(slot))
  }

  function dismissOverlay() {
    overlayOpen.value = null
    opener = null
  }

  const boundary = computed(() => (overlayOpen.value ? overlayEl.value : null))
  const boundaryFor = (el: Element | null | undefined) => el?.closest<HTMLElement>(SLOT_BOX_SELECTOR) ?? host.value

  const keyed = (slot: ChatShellSlot, source: string | undefined) => `${slot}:${source ?? slot}`

  return {
    width,
    hostHeight,
    cardsHeight,
    host,
    overlayEl,
    overlayOpen,
    placement,
    tooShort,
    outline,
    rail,
    sheet,
    boundary,
    boundaryFor,
    setAvailable: (slot, on, source) => availableBy.set(keyed(slot, source), on),
    setReachable: (slot, on, source) => reachableBy.set(keyed(slot, source), on),
    setBadge: (source, count, label) => badges.set(source, { count, label }),
    toggle,
    close,
    expandSlim: (from: string) => openOverlay('outline', from),
    dismissOverlay,
  }
}

/** Creates the frame's state for this component and its descendants; the chat page calls it so its own composables can report. */
export function provideChatShell(shell: ChatShellFrame = createChatShell()): ChatShellFrame {
  provide(CHAT_SHELL, shell)
  return shell
}

/** The frame's API, for a panel inside the chat page. */
export function useChatShell(): ChatShellApi {
  const shell = inject(CHAT_SHELL, null)
  if (!shell) throw new Error('useChatShell() needs a ChatShell above it')
  return shell
}
