// The Chat page's side-panel frame (JF-676): each panel reports what it has, and the frame decides where its slot
// shows. Panels never place themselves and never move focus, so no panel's update pulls the operator away.
import { computed, getCurrentScope, inject, nextTick, onScopeDispose, provide, reactive, ref, watch, type ComputedRef, type InjectionKey, type Ref } from 'vue'
import { RAIL_SECTIONS } from '~/components/chat/shell/rail-sections'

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
  /** The badge as the toggle's name says it: one kind alone ("2 waiting"), or the sum first ("5 items (2 waiting, 3 running)"). */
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
/**
 * Reports this soon after the first count as one load: the panels fetch apart, and the faster one must not go first.
 * A slot the rail could still displace waits this long at most for the rail's word (`reported`).
 */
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

/**
 * What a panel inside the chat page uses. The frame forgets every report when another conversation opens (`reset`), so
 * a panel reports again for each one: watch the conversation id along with the content, so an unchanged value is
 * reported again. During a chat's load the frame holds the outline out of view until the rail has content or every
 * rail section it waits for (`expectReport`) has reported, so a rail section that reads its content says nothing before
 * its read for the open conversation has answered, and nothing for a read that failed: a report of none then would
 * dock the outline where content still on its way would have put the rail.
 */
export interface ChatShellApi {
  /** The chat page's own width W, from the frame's ResizeObserver. */
  width: Readonly<Ref<number>>
  outline: ComputedRef<ChatShellSlotView>
  rail: ComputedRef<ChatShellSlotView>
  /** A panel reports content; a slot is available while any of its sources is. */
  setAvailable: (slot: ChatShellSlot, available: boolean, source?: string) => void
  /** The toggle shows with nothing to dock yet: the rail on a web conversation, so its empty Queue stays reachable. */
  setReachable: (slot: ChatShellSlot, reachable: boolean, source?: string) => void
  /**
   * `source` reports for every conversation once its read has answered: until each expected source has reported, a
   * report of none from the slot's others does not end the slot's hold on the slots behind it. Kept across `reset`.
   */
  expectReport: (slot: ChatShellSlot, source: string) => void
  /** One rail section's share of the badge: `count` items, said as `label` ("2 waiting"). */
  setBadge: (source: string, count: number, label: string) => void
  /** `opener` is the element id focus returns to when an overlay this opens closes. */
  toggle: (slot: ChatShellSlot, opener?: string) => void
  close: (slot: ChatShellSlot) => void
  /**
   * The slot's closed overlay still on the page, sliding out over the transcript: settles once it has left. Null when
   * none is.
   */
  overlayLeaving: (slot: ChatShellSlot) => Promise<void> | null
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
  /** The outline would dock but for the rail's word (`expectReport`): its place stays empty, so docking moves nothing. */
  outlineReserved: ComputedRef<boolean>
  tooShort: ComputedRef<boolean>
  /** Closes the open overlay where focus already went elsewhere, so focus is left where it is. */
  dismissOverlay: () => void
  /**
   * Another conversation opened: every report is forgotten and the panels report again as on a first load, and what
   * the operator opened here closes.
   */
  reset: () => void
}

export const CHAT_SHELL: InjectionKey<ChatShellFrame> = Symbol('chat-shell')

// The load order: the rail first, since it holds live work the operator may act on, and the outline behind its toggle.
const SLOTS: readonly ChatShellSlot[] = ['rail', 'outline']

export const toggleId = (slot: ChatShellSlot) => `chat-${slot}-toggle`
export const overlayTitleId = (slot: ChatShellSlot) => `chat-${slot}-title-overlay`
const overlayPanelId = (slot: ChatShellSlot) => `chat-${slot}-panel-overlay`
const dockedPanelId = (slot: ChatShellSlot) => `chat-${slot}-panel`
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

type FocusTarget = string | (() => HTMLElement | null | undefined) | null

function targetElement(target: FocusTarget): HTMLElement | null | undefined {
  if (typeof target === 'function') return target()
  return target ? document.getElementById(target) : null
}

function focusFirst(targets: readonly FocusTarget[]) {
  for (const target of targets) {
    const el = targetElement(target)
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

  /** `slot:source` keys that report once they have read; see `expectReport`. */
  const expected = new Set<string>()
  /** `slot:source` keys that reported since the load began, content or none. */
  const heard = reactive(new Set<string>())
  /**
   * Slots whose word is in since the load began: content from any source, or a report, content or none, from each
   * expected source, or from any source where none is expected. Content counts for good, so a slot behind docks the
   * same whether it reported before or after a section took its content back inside the window.
   */
  const reported = reactive(new Set<ChatShellSlot>())

  const userClosed = reactive<Record<ChatShellSlot, boolean>>({ outline: readClosed('outline'), rail: readClosed('rail') })
  // The operator opened the rail from its toggle: it keeps a place until they close it, on the Queue's empty state once
  // its content goes (D10, M1C's C5), while a rail that opened by itself for its content keeps one only while it has
  // some, so an emptied queue never docks it later.
  const railOpenedByOperator = ref(false)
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
    && (available(slot) || (slot === 'rail' && railOpenedByOperator.value && reachable(slot)))

  // While the load settles, slots not yet in view follow SLOTS whichever report came first, behind any already in
  // view; afterwards a newcomer goes last. Either way no report evicts a slot the operator may be reading.
  const settling = ref(true)
  let settleTimer: ReturnType<typeof setTimeout> | undefined
  /**
   * Out of view until a slot ahead of it in SLOTS has reported (`reported`) or the load settles, since that slot's
   * arrival would change its place: at 784 an outline that answered first would otherwise dock, then yield to the rail.
   */
  const held = reactive(new Set<ChatShellSlot>())
  function endSettle() {
    settling.value = false
    held.clear()
    clearTimeout(settleTimer)
    settleTimer = undefined
  }

  const placement = computed(() => placeSlots(width.value, arrival.value.filter(s => !held.has(s)), wants))
  const outlineReserved = computed(() => !empty.value && held.has('outline')
    && placeSlots(width.value, arrival.value, wants).outline === 'docked')

  /** Whether a slot ahead of `slot` in SLOTS that has not reported yet would move it from `now`'s place by arriving. */
  function placeMayChange(slot: ChatShellSlot, next: readonly ChatShellSlot[], now: ChatShellPlacement): boolean {
    const pending = SLOTS.slice(0, SLOTS.indexOf(slot)).filter(s => !reported.has(s) && !userClosed[s] && !next.includes(s))
    return pending.length > 0 && placeSlots(width.value, [...pending, ...next], s => pending.includes(s) || wants(s))[slot] !== now[slot]
  }
  function settlingOrder(before: readonly ChatShellSlot[]): ChatShellSlot[] {
    const kept = before.filter(s => wants(s) && placement.value[s] !== 'none')
    const next = [...kept, ...SLOTS.filter(s => wants(s) && !kept.includes(s))]
    held.clear()
    const now = placeSlots(width.value, next, wants)
    for (const slot of next) {
      if (!kept.includes(slot) && now[slot] !== 'none' && placeMayChange(slot, next, now)) held.add(slot)
    }
    return next
  }
  function settledOrder(before: readonly ChatShellSlot[]): ChatShellSlot[] {
    const next = before.filter(wants)
    for (const slot of SLOTS) if (wants(slot) && !next.includes(slot)) next.push(slot)
    return next
  }

  function arrange() {
    const before = arrival.value
    const next = settling.value ? settlingOrder(before) : settledOrder(before)
    for (const slot of next) if (!before.includes(slot)) fresh[slot] = !settling.value
    arrival.value = next
    if (settling.value && heard.size && settleTimer === undefined) settleTimer = setTimeout(endSettle, settleMs)
  }
  // Flushed before render, so the reports of one tick land together and follow SLOTS too. A report of no content
  // counts as well: it opens the load window, so an outline that crosses its threshold later is a newcomer, and once
  // the slot's word is in, it releases a slot held for it.
  watch(() => [heard.size > 0, ...SLOTS.map(s => [wants(s), reported.has(s)])], arrange, { immediate: true })
  if (getCurrentScope()) onScopeDispose(() => clearTimeout(settleTimer))
  const tooShort = computed(() => hostHeight.value + cardsHeight.value < OVERLAY_HOST_MIN)
  const sheet = computed(() => hostHeight.value < OVERLAY_HOST_MIN && !tooShort.value)

  // A hidden slot whose toggle would open it as an overlay (a press moves it last in the order) while no overlay fits.
  const noRoom = (slot: ChatShellSlot) => tooShort.value
    && placeSlots(width.value, [...arrival.value.filter(s => s !== slot), slot], s => s === slot || wants(s))[slot] === 'none'

  // The breakdown reads in the rail's section order, not in the order the sections' fetches answered. A source named
  // `<section>.<part>` (`queue.sides`) counts a part of a section, and reads after the section's own count.
  const sectionRank = (source: string) => {
    const [section, part] = source.split('.')
    const i = (RAIL_SECTIONS as readonly string[]).indexOf(section ?? '')
    return (i < 0 ? RAIL_SECTIONS.length : i) + (part ? 0.5 : 0)
  }
  const items = (n: number) => `${n} ${n === 1 ? 'item' : 'items'}`
  // With two kinds the visible number is their sum, so the sum leads the name (WCAG 2.5.3).
  const railBadge = computed(() => {
    const shown = [...badges].filter(([, b]) => b.count > 0).sort(([a], [b]) => sectionRank(a) - sectionRank(b))
    const count = shown.reduce((n, [, b]) => n + b.count, 0)
    const parts = shown.map(([, b]) => b.label || items(b.count))
    return { count, label: parts.length > 1 ? `${items(count)} (${parts.join(', ')})` : parts[0] ?? '' }
  })

  function view(slot: ChatShellSlot): ChatShellSlotView {
    if (empty.value || !reachable(slot)) return { reachable: false, mode: 'hidden', shown: false, badge: 0, badgeLabel: '', dot: false, noRoom: false }
    const p = placement.value[slot]
    const mode: ChatShellSlotMode = p === 'none' ? 'overlay' : p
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

  /** `docked`: it closed because its slot docked, and a rail opened from its toggle keeps that place. */
  function shutOverlay(docked = false) {
    if (overlayOpen.value === 'rail' && !docked) railOpenedByOperator.value = false
    overlayOpen.value = null
    opener = null
  }

  // Where focus goes from a closed overlay: its opener, which a resize can unmount (the slim column's Expand), else its
  // toggle, which a slot that lost its content takes with it, else the message box.
  const composer = () => host.value?.parentElement?.querySelector<HTMLElement>('[data-testid="chat-dock"] ~ textarea, [data-testid="chat-dock"] ~ * textarea')
  const backFrom = (slot: ChatShellSlot, back: string | null) => [back, toggleId(slot), composer]

  // Closing an overlay the operator did not close unmounts it with focus still inside, which would drop to <body>.
  // Runs before render, while the overlay is still in the DOM to ask.
  function closeOverlayKeepingFocus() {
    const open = overlayOpen.value
    if (!open) return
    const focusInside = document.getElementById(overlayPanelId(open))?.contains(document.activeElement) ?? false
    const docked = placement.value[open] === 'docked'
    const back = opener
    shutOverlay(docked)
    if (!focusInside) return
    void nextTick(() => focusFirst(docked ? [dockedTitleId(open)] : backFrom(open, back)))
  }

  // A docked or slim slot that leaves by itself (its content went, the window narrowed or widened) would drop the focus
  // inside it to <body> (WCAG 2.4.3). Runs before render, while the slot is still in the DOM to ask.
  for (const slot of SLOTS) {
    watch(() => (slot === 'outline' ? outline : rail).value.mode, (mode, was) => {
      if (was !== 'docked' && was !== 'slim') return
      if (!document.getElementById(dockedPanelId(slot))?.contains(document.activeElement)) return
      void nextTick(() => focusFirst([mode === 'docked' ? dockedTitleId(slot) : null, toggleId(slot), composer]))
    })
  }

  // An open overlay closes when its slot docks after all, loses its place, or the window leaves it no room.
  watch([placement, tooShort, empty, () => overlayOpen.value && reachable(overlayOpen.value)], () => {
    const open = overlayOpen.value
    if (!open) return
    if (placement.value[open] === 'docked' || tooShort.value || empty.value || !reachable(open)) closeOverlayKeepingFocus()
  })

  function setClosed(slot: ChatShellSlot, closed: boolean) {
    userClosed[slot] = closed
    if (closed && slot === 'rail') railOpenedByOperator.value = false
    writeClosed(slot, closed)
  }

  function openOverlay(slot: ChatShellSlot, from: string) {
    // One overlay at a time: opening one closes the other without moving focus to it.
    if (overlayOpen.value && overlayOpen.value !== slot) shutOverlay()
    overlayOpen.value = slot
    opener = from
    void nextTick(() => focusFirst([overlayTitleId(slot)]))
  }

  function close(slot: ChatShellSlot) {
    if (overlayOpen.value === slot) {
      const back = opener
      shutOverlay()
      void nextTick(() => focusFirst(backFrom(slot, back)))
      return
    }
    setClosed(slot, true)
    void nextTick(() => focusFirst([toggleId(slot)]))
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
    if (slot === 'rail') railOpenedByOperator.value = true
    // Last in the order, so a press never evicts a slot that kept or took a dock meanwhile; the operator has acted,
    // so the load is over.
    arrival.value = [...arrival.value.filter(s => s !== slot), slot]
    endSettle()
    if (placement.value[slot] === 'none') openOverlay(slot, from ?? toggleId(slot))
  }

  function overlayLeaving(slot: ChatShellSlot): Promise<void> | null {
    if (overlayOpen.value === slot) return null
    const el = document.getElementById(overlayPanelId(slot))
    const parent = el?.parentNode
    if (!el || !parent) return null
    return new Promise((resolve) => {
      const observer = new MutationObserver(() => {
        if (el.isConnected) return
        observer.disconnect()
        resolve()
      })
      observer.observe(parent, { childList: true })
    })
  }

  function expandSlim(from: string) {
    if (!tooShort.value) openOverlay('outline', from)
  }

  function reset() {
    // Before the reports go, so the overlay still knows its opener and toggle.
    closeOverlayKeepingFocus()
    // Kept, a stale report would dock a slot for the new conversation, open its load window too early and keep the
    // old count on the rail's badge.
    availableBy.clear()
    reachableBy.clear()
    badges.clear()
    heard.clear()
    reported.clear()
    held.clear()
    railOpenedByOperator.value = false
    fresh.outline = false
    fresh.rail = false
    clearTimeout(settleTimer)
    settleTimer = undefined
    settling.value = true
    arrival.value = []
  }

  const boundary = computed(() => (overlayOpen.value ? overlayEl.value : null))
  const boundaryFor = (el: Element | null | undefined) => el?.closest<HTMLElement>(SLOT_BOX_SELECTOR) ?? host.value

  const keyed = (slot: ChatShellSlot, source: string | undefined) => `${slot}:${source ?? slot}`
  function hear(slot: ChatShellSlot, source: string | undefined, content: boolean) {
    heard.add(keyed(slot, source))
    if (content || [...expected].every(key => !key.startsWith(`${slot}:`) || heard.has(key))) reported.add(slot)
  }

  return {
    width,
    hostHeight,
    cardsHeight,
    empty,
    host,
    overlayEl,
    overlayOpen,
    placement,
    outlineReserved,
    tooShort,
    outline,
    rail,
    sheet,
    boundary,
    boundaryFor,
    setAvailable: (slot, on, source) => {
      hear(slot, source, on)
      availableBy.set(keyed(slot, source), on)
    },
    setReachable: (slot, on, source) => {
      hear(slot, source, false)
      reachableBy.set(keyed(slot, source), on)
    },
    expectReport: (slot, source) => {
      expected.add(keyed(slot, source))
    },
    setBadge: (source, count, label) => badges.set(source, { count, label }),
    toggle,
    close,
    overlayLeaving,
    expandSlim,
    dismissOverlay: () => shutOverlay(),
    reset,
  }
}

/**
 * Reports a rail section's content for the open conversation, again for each one. It says the section has none only to
 * take back content it reported there, or, given `readFor` (the conversation its last answered read was for), once a
 * read has answered for the open one; the frame then waits for this section's word.
 */
export function reportRailContent(
  shell: Pick<ChatShellApi, 'setAvailable' | 'expectReport'>,
  source: string,
  conversationId: Readonly<Ref<number | null>>,
  has: () => boolean,
  readFor?: Readonly<Ref<number | null>>,
) {
  if (readFor) shell.expectReport('rail', source)
  /** What this section last said for the open conversation; null for nothing yet. */
  let said: boolean | null = null
  watch([conversationId, has, () => readFor?.value], ([id, on, read], [idBefore]) => {
    if (id !== idBefore) said = null
    if (id == null || on === said || (!on && said === null && read !== id)) return
    shell.setAvailable('rail', on, source)
    said = on
  }, { immediate: true })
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
