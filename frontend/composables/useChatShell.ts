// The Chat page's side-panel frame (JF-676): each panel reports what it has, and the frame decides where its slot
// shows. Panels never place themselves and never move focus, so no panel's update pulls the operator away.
import { computed, getCurrentScope, inject, nextTick, onScopeDispose, provide, reactive, ref, watch, type ComputedRef, type InjectionKey, type Ref } from 'vue'

export type ChatShellSlot = 'outline' | 'rail'
/** `slim` is the outline's 48 px column, shown only beside a rail that docked first. */
export type ChatShellSlotMode = 'docked' | 'slim' | 'overlay' | 'hidden'

export interface ChatShellSlotView {
  /** Its header toggle is shown. */
  reachable: boolean
  mode: ChatShellSlotMode
  /** Docked (full or slim), or an overlay that is open. */
  shown: boolean
  /** The rail's count while it is out of view; always 0 for the outline. */
  badge: number
  badgeLabel: string
  /** The outline's newcomer mark: it arrived after the conversation loaded, has no place, and was not opened since. */
  dot: boolean
  /** Hidden, and opening it would need an overlay the window has no room for. */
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
/** Reports this soon after the first count as one load: the panels fetch apart, and the faster one must not go first. */
export const ARRIVAL_SETTLE_MS = 1000

export const NO_ROOM_REASON = 'the window is too short to open it here. Make it taller, or close the keyboard.'
export const SLOT_STORAGE_KEY: Record<ChatShellSlot, string> = { outline: 'jclaw-chat-outline', rail: 'jclaw-chat-rail' }
/** The four slot boxes a popup can open from: a docked slot runs beside the composer, so a popup stays in its own. */
export const SLOT_BOX_SELECTOR = '#chat-outline-panel-overlay, #chat-rail-panel-overlay, #chat-outline-panel, #chat-rail-panel'

export type ChatShellPlacement = Record<ChatShellSlot, 'docked' | 'slim' | 'none'>

/**
 * Walks the arrival order and places each slot while the conversation keeps {@link CONVERSATION_MIN}: the slot that
 * was there first keeps its dock, and the outline takes its slim form only beside a rail already docked, never to
 * admit a newcomer.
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
  /** The toggle shows with nothing to dock yet: the rail on a web conversation, so its empty Queue stays reachable. */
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
  /** The host and the docked cards together are under OVERLAY_HOST_MIN: no overlay can open. */
  tooShort: Readonly<Ref<boolean>>
}

/** What the frame component and the chat page write and read on top of the panels' API. */
export interface ChatShellFrame extends ChatShellApi {
  width: Ref<number>
  hostHeight: Ref<number>
  cardsHeight: Ref<number>
  /** No conversation is open: the host takes no height, and every panel belongs to a conversation, so none shows. */
  empty: Ref<boolean>
  host: Ref<HTMLElement | null>
  overlayEl: Ref<HTMLElement | null>
  overlayOpen: Readonly<Ref<ChatShellSlot | null>>
  placement: ComputedRef<ChatShellPlacement>
  tooShort: ComputedRef<boolean>
  /** Closes the open overlay where focus already went elsewhere, so focus is left where it is. */
  dismissOverlay: () => void
  /** Another conversation opened: its panels arrive as on a first load, and what the operator opened here closes. */
  reset: () => void
}

export const CHAT_SHELL: InjectionKey<ChatShellFrame> = Symbol('chat-shell')

// The load order: the rail first, since it holds live work the operator may act on, and the outline behind its toggle.
const SLOTS: readonly ChatShellSlot[] = ['rail', 'outline']

export const toggleId = (slot: ChatShellSlot) => `chat-${slot}-toggle`
export const overlayTitleId = (slot: ChatShellSlot) => `chat-${slot}-title-overlay`
const overlayPanelId = (slot: ChatShellSlot) => `chat-${slot}-panel-overlay`
const dockedTitleId = (slot: ChatShellSlot) => `chat-${slot}-title`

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

function focusFirst(targets: ReadonlyArray<string | (() => HTMLElement | null | undefined) | null>) {
  for (const target of targets) {
    const el = typeof target === 'function' ? target() : target ? document.getElementById(target) : null
    if (el) {
      el.focus()
      return
    }
  }
}

export function createChatShell({ settleMs = ARRIVAL_SETTLE_MS }: { settleMs?: number } = {}): ChatShellFrame {
  const width = ref(0)
  const hostHeight = ref(0)
  const cardsHeight = ref(0)
  const empty = ref(false)
  const host = ref<HTMLElement | null>(null)
  const overlayEl = ref<HTMLElement | null>(null)

  const availableBy = reactive(new Map<string, boolean>())
  const reachableBy = reactive(new Map<string, boolean>())
  const badges = reactive(new Map<string, { count: number, label: string }>())

  const userClosed = reactive<Record<ChatShellSlot, boolean>>({ outline: readClosed('outline'), rail: readClosed('rail') })
  // The operator opened the empty rail from its toggle: it keeps a place until they close it, while a rail opened for
  // its content keeps one only while it has some, so an emptied queue never docks it later.
  const railOpenedEmpty = ref(false)
  /** Joined the order after the load settled, and not shown since. */
  const fresh = reactive<Record<ChatShellSlot, boolean>>({ outline: false, rail: false })
  const arrival = ref<ChatShellSlot[]>([])
  const overlayOpen = ref<ChatShellSlot | null>(null)
  let opener: string | null = null

  const anyFor = (map: Map<string, boolean>, slot: ChatShellSlot) => {
    for (const [key, on] of map) if (on && key.startsWith(`${slot}:`)) return true
    return false
  }
  const available = (slot: ChatShellSlot) => anyFor(availableBy, slot)
  const reachable = (slot: ChatShellSlot) => available(slot) || anyFor(reachableBy, slot)
  const wants = (slot: ChatShellSlot) => !userClosed[slot]
    && (available(slot) || (slot === 'rail' && railOpenedEmpty.value && reachable(slot)))

  // While the load settles the order is SLOTS', whichever report came first; afterwards a newcomer goes last, so it
  // never evicts a slot the operator may be reading.
  let settling = true
  let settleTimer: ReturnType<typeof setTimeout> | undefined
  function endSettle() {
    settling = false
    clearTimeout(settleTimer)
    settleTimer = undefined
  }
  function arrange() {
    const before = arrival.value
    const next = settling ? SLOTS.filter(wants) : before.filter(wants)
    if (!settling) for (const slot of SLOTS) if (wants(slot) && !next.includes(slot)) next.push(slot)
    for (const slot of next) if (!before.includes(slot)) fresh[slot] = !settling
    arrival.value = next
    if (settling && next.length && settleTimer === undefined) settleTimer = setTimeout(endSettle, settleMs)
  }
  // Flushed before render, so the reports of one tick land together and follow SLOTS too.
  watch(() => SLOTS.map(wants), arrange, { immediate: true })
  if (getCurrentScope()) onScopeDispose(() => clearTimeout(settleTimer))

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
    if (empty.value || !reachable(slot)) return { reachable: false, mode: 'hidden', shown: false, badge: 0, badgeLabel: '', dot: false, noRoom: false }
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
      dot: slot === 'outline' && !shown && wants(slot) && fresh[slot],
      noRoom: !shown && noRoom(slot),
    }
  }
  const outline = computed(() => view('outline'))
  const rail = computed(() => view('rail'))

  watch([() => outline.value.shown, () => rail.value.shown], ([o, r]) => {
    if (o) fresh.outline = false
    if (r) fresh.rail = false
  }, { flush: 'sync' })

  /** `docked`: it closed because its slot docked, and an empty rail opened from its toggle keeps that place. */
  function shutOverlay(docked = false) {
    if (overlayOpen.value === 'rail' && !docked) railOpenedEmpty.value = false
    overlayOpen.value = null
    opener = null
  }

  // Closing an overlay the operator did not close unmounts it with focus still inside, which would drop to <body>.
  // Runs before render, while the overlay is still in the DOM to ask.
  function closeOverlayKeepingFocus() {
    const open = overlayOpen.value
    if (!open) return
    const held = document.getElementById(overlayPanelId(open))?.contains(document.activeElement) ?? false
    const docked = placement.value[open] === 'docked'
    const back = opener
    shutOverlay(docked)
    if (!held) return
    // The message box is last: a slot that lost its content takes its toggle with it.
    const composer = () => host.value?.parentElement?.querySelector<HTMLElement>('[data-testid="chat-dock"] ~ textarea, [data-testid="chat-dock"] ~ * textarea')
    nextTick(() => focusFirst(docked ? [dockedTitleId(open)] : [back, toggleId(open), composer]))
  }

  // An open overlay closes when its slot docks after all, loses its place, or the window leaves it no room.
  watch([placement, tooShort, empty, () => overlayOpen.value && reachable(overlayOpen.value)], () => {
    const open = overlayOpen.value
    if (!open) return
    if (placement.value[open] === 'docked' || tooShort.value || empty.value || !reachable(open)) closeOverlayKeepingFocus()
  })

  function setClosed(slot: ChatShellSlot, closed: boolean) {
    userClosed[slot] = closed
    if (closed && slot === 'rail') railOpenedEmpty.value = false
    writeClosed(slot, closed)
  }

  function openOverlay(slot: ChatShellSlot, from: string) {
    // One overlay at a time: opening one closes the other without moving focus to it.
    if (overlayOpen.value && overlayOpen.value !== slot) shutOverlay()
    overlayOpen.value = slot
    opener = from
    nextTick(() => focusFirst([overlayTitleId(slot)]))
  }

  function close(slot: ChatShellSlot) {
    if (overlayOpen.value === slot) {
      const back = opener ?? toggleId(slot)
      shutOverlay()
      nextTick(() => focusFirst([back]))
      return
    }
    setClosed(slot, true)
    nextTick(() => focusFirst([toggleId(slot)]))
  }

  function toggle(slot: ChatShellSlot, from?: string) {
    if (overlayOpen.value === slot) {
      close(slot)
      return
    }
    const v = view(slot)
    if (!v.reachable || v.noRoom) return
    // A docked slot is a disclosure: focus stays on the toggle that hid it.
    if (v.mode === 'docked' || v.mode === 'slim') {
      setClosed(slot, true)
      return
    }
    setClosed(slot, false)
    if (slot === 'rail' && !available(slot)) railOpenedEmpty.value = true
    // Last in the order, so a press never evicts a slot that kept or took a dock meanwhile; the operator has acted,
    // so the load is over.
    arrival.value = [...arrival.value.filter(s => s !== slot), slot]
    endSettle()
    if (placement.value[slot] === 'none') openOverlay(slot, from ?? toggleId(slot))
  }

  function expandSlim(from: string) {
    if (!tooShort.value) openOverlay('outline', from)
  }

  function reset() {
    closeOverlayKeepingFocus()
    railOpenedEmpty.value = false
    fresh.outline = false
    fresh.rail = false
    clearTimeout(settleTimer)
    settleTimer = undefined
    settling = true
    arrival.value = []
    arrange()
  }

  const boundary = computed(() => (overlayOpen.value ? overlayEl.value : null))
  const boundaryFor = (el: Element | null | undefined) => el?.closest<HTMLElement>(SLOT_BOX_SELECTOR) ?? host.value

  const keyed = (slot: ChatShellSlot, source: string | undefined) => `${slot}:${source ?? slot}`

  return {
    width,
    hostHeight,
    cardsHeight,
    empty,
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
    expandSlim,
    dismissOverlay: () => shutOverlay(),
    reset,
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
