<script setup lang="ts">
// M1-09..M1-20, M1-25..M1-28, M1-33, M1-67..M1-69, M1-77: the Activity rail's Queue section on a web conversation, its
// Always interrupt, its Queued subpanel with the answered requests, its Interrupted subpanel, and the place the Side
// subpanel (JF-233, ChatQueueSideList) fills. Every item action sits in the item's second line,
// always rendered, so touch and keyboard users reach what hover shows.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import {
  ArrowPathIcon,
  ChevronDownIcon,
  PaperAirplaneIcon,
  PaperClipIcon,
  PauseIcon,
  PlayIcon,
  QueueListIcon,
  TrashIcon,
  XMarkIcon,
} from '@heroicons/vue/24/outline'
import { TooltipProvider } from 'reka-ui'
import { CheckCircleIcon, PauseCircleIcon, StopCircleIcon } from '@heroicons/vue/16/solid'
import InfoTip from '~/components/InfoTip.vue'
import ChatRailSection from '~/components/chat/shell/ChatRailSection.vue'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import ChatQueueIconButton from '~/components/chat/queue/ChatQueueIconButton.vue'
import ChatQueueMoveMenu from '~/components/chat/queue/ChatQueueMoveMenu.vue'
import ChatQueueNote from '~/components/chat/queue/ChatQueueNote.vue'
import ChatQueueDropLine from '~/components/chat/queue/ChatQueueDropLine.vue'
import ChatQueueSteerMenu from '~/components/chat/queue/ChatQueueSteerMenu.vue'
import type { AnsweredRequestView, InterruptedRequestView, RunningRequestView } from '~/composables/useChatQueue'
import {
  displayWords,
  firstWords,
  includedSubject,
  requestWords,
  runPlaces,
  startedByLine,
  steerDisabledReason,
  steerNote,
  subjectOf,
  type MoveWhere,
  type QueueLineItem,
  type QueueVerb,
  type UseChatQueueActions,
} from '~/composables/useChatQueueActions'
import { useFocusThroughMoves } from '~/composables/useFocusThroughMoves'
import type { QuotedReplyParts } from '~/utils/quoted-reply'
import { formatElapsed } from '~/composables/useChatBackgroundWork'
import { compactTime } from '~/utils/compact-time'
import { itemRow, metaLine, metaTrigger, subBtn, subHead } from '~/utils/queue-classes'
import { fullTime } from '~/utils/outline-time'

const props = withDefaults(defineProps<{
  /** The page's, over the line GET /api/conversations/{id}/queue last listed. */
  actions: UseChatQueueActions
  running: RunningRequestView | null
  limit: number
  /** The zone Settings shows times in; null, the browser's. */
  timezone?: string | null
  /**
   * Bumped each time a request joins the line or a side conversation this tab did not start appears, for the
   * section's unseen dot.
   */
  arrivals?: number
  /** Newest first, as the server lists them. */
  answered?: AnsweredRequestView[]
  interrupted?: InterruptedRequestView[]
  /** The composer's Interrupts chip was pressed: expand the section and put focus on Always interrupt. */
  revealInterrupt?: boolean
  /**
   * Bumped on each outcome of a /side this tab sent, a refusal included: the section expands, so its Side subpanel
   * shows it; focus stays put.
   */
  revealSide?: number | null
}>(), { arrivals: 0, timezone: null, answered: () => [], interrupted: () => [], revealInterrupt: false, revealSide: null })
const emit = defineEmits<{ revealed: [] }>()

const { items, notes, bulkNote, sending, alwaysInterrupt, interruptedNotes, interruptedNote, interruptedSending } = props.actions
const actions = props.actions
/** Each request with the words it is shown, named and announced by. */
const rows = computed(() => items.value.map(item => ({ item, ...requestWords(item.text, item), subject: subjectOf(item) })))
const runningSaid = computed(() => (props.running?.text != null ? requestWords(props.running.text) : null))
/** A request sent with only a file goes by the file's name; one with only a quote shows just the quote. */
const runningWords = computed(() => {
  const said = runningSaid.value
  if (!said || !props.running) return ''
  return said.quote ? said.words : displayWords(props.running)
})
/** The quote's own lines run together: the line truncates, and the transcript shows the quote whole. */
const quoteLine = (quote: QuotedReplyParts) => `${quote.label}: ${quote.quoted.replace(/\s+/g, ' ').trim()}`

// Only the running request's elapsed time changes by the second; a sent time changes with the day, so its clock ticks
// by the minute and its words are worked out once per tick, never on the second's redraw.
const now = ref(Date.now())
let secondTicker: ReturnType<typeof setInterval> | undefined
watch(() => props.running != null, (on) => {
  clearInterval(secondTicker)
  secondTicker = undefined
  if (!on) return
  now.value = Date.now()
  secondTicker = setInterval(() => {
    now.value = Date.now()
  }, 1000)
}, { immediate: true })
const today = ref(Date.now())
const minuteTicker = setInterval(() => {
  today.value = Date.now()
}, 60_000)
onBeforeUnmount(() => {
  clearInterval(secondTicker)
  clearInterval(minuteTicker)
})
const sentTimes = computed(() => new Map(items.value.map(item => [item.id, item.queuedAt
  ? { short: compactTime(item.queuedAt, today.value, props.timezone), full: `Sent ${fullTime(item.queuedAt, props.timezone)}` }
  : null])))

const waitingCount = computed(() => items.value.length)
const pausedCount = computed(() => items.value.filter(i => i.paused).length)
const allPaused = computed(() => waitingCount.value > 0 && pausedCount.value === waitingCount.value)
const atLimit = computed(() => waitingCount.value >= props.limit)
/** Each request's place among those that will run, a waiting subagent result counted (0 for a paused one). */
const places = computed(() => runPlaces(items.value))
const firstUnpaused = computed(() => items.value.find(i => !i.paused) ?? null)
/** Next to run once the running request is answered: a request, or a result the agent waits for, which is unlisted. */
const nextUp = computed(() => {
  const first = firstUnpaused.value
  if (!first) return null
  return places.value[items.value.indexOf(first)] === 1 ? displayWords(first) : 'a result the agent was waiting for'
})
// A turn with no text runs a result the agent was waiting for: nothing the operator typed, so it is never quoted.
const runningSummary = computed(() => (props.running?.text != null
  ? `Answering “${displayWords(props.running)}”`
  : 'Answering a result the agent was waiting for'))
// A paused request counts as waiting, as the limit counts it (F9).
const sectionCount = computed(() => {
  if (!waitingCount.value) return ''
  if (allPaused.value) return `${waitingCount.value} paused`
  return pausedCount.value ? `${waitingCount.value} waiting · ${pausedCount.value} paused` : `${waitingCount.value} waiting`
})
// In the 288 px rail the paused part goes first, so the title never truncates (F26); each paused item still says it.
const sectionCountShort = computed(() => (allPaused.value || !pausedCount.value ? undefined : `${waitingCount.value} waiting`))
const runOrder = (item: QueueLineItem) => places.value[items.value.indexOf(item)] ?? 0
const busyReason = (item: QueueLineItem) => (sending.value.has(item.id) ? 'it’s being sent now' : undefined)
/** A write's own note first; else what the server says about the request's Steer (D17). */
const itemNote = (item: QueueLineItem) => notes.value[item.id] ?? steerNote(item)
/** The control a Retry hands focus to once it leaves with its note: the one whose write it repeats. */
const itemAction = (verb: QueueVerb) => {
  if (verb === 'resume') return 'pause'
  return verb === 'move' ? 'handle' : verb
}
const bulkAction = (verb: QueueVerb) => {
  if (verb === 'clear') return 'clear-all'
  return verb === 'remove-answered' || verb === 'always-interrupt' ? verb : 'pause-all'
}
// Remove answered's note stands under its button while the answered requests it concerns are listed (M1-27).
const answeredNote = computed(() => (bulkNote.value?.verb === 'remove-answered' && props.answered.length ? bulkNote.value : null))
const bulkLabel = (verb: QueueVerb) => {
  if (verb === 'clear') return 'Clear all'
  if (verb === 'remove-answered') return 'Remove answered'
  if (verb === 'always-interrupt') return 'Always interrupt'
  return verb === 'resume' ? 'Resume all' : 'Pause all'
}

// ── Always interrupt, Answered and Interrupted (JF-689) ──
const section = ref<InstanceType<typeof ChatRailSection> | null>(null)
const interruptBox = ref<HTMLInputElement | null>(null)
async function reveal(on: boolean) {
  if (!on) return
  section.value?.expand()
  await nextTick()
  interruptBox.value?.scrollIntoView({ block: 'nearest' })
  interruptBox.value?.focus()
  emit('revealed')
}
onMounted(() => void reveal(props.revealInterrupt))
watch(() => props.revealInterrupt, reveal, { flush: 'post' })
function expandForSide(id: number | null) {
  if (id != null) section.value?.expand()
}
onMounted(() => expandForSide(props.revealSide))
watch(() => props.revealSide, expandForSide, { flush: 'post' })

const forWords = (text: string) => includedSubject(text, {}, 5) ?? firstWords(requestWords(text).words || text, 5)
const answeredTimes = computed(() => new Map(props.answered.map(a => [a.id, compactTime(a.answeredAt, today.value, props.timezone)])))
const interruptedRows = computed(() => props.interrupted.map(entry => ({
  entry,
  words: displayWords(entry),
  subject: subjectOf(entry),
  reason: entry.interruptedFor != null
    ? `Interrupted for “${forWords(entry.interruptedFor)}”`
    : 'Stopped',
  at: compactTime(entry.interruptedAt, today.value, props.timezone),
})))
const interruptedOpen = ref(true)
const entryBusy = (entry: InterruptedRequestView) => (interruptedSending.value.has(entry.id) ? 'it’s being sent now' : undefined)

const queuedOpen = ref(true)

// ── Moving ──
const listEl = ref<HTMLElement | null>(null)
const handleOf = (id: number) =>
  listEl.value?.querySelector<HTMLElement>(`[data-item-id="${id}"] [data-testid="queue-item-handle"]`) ?? null
const { moving } = useFocusThroughMoves({
  rows: items, list: () => listEl.value, handleOf, dragging: () => drag.value?.active === true,
})
function moveItem(item: QueueLineItem, where: MoveWhere | number, keep: HTMLElement | null = null) {
  void actions.move(item, where).finally(moving(item.id, keep))
}
function onItemKey(e: KeyboardEvent) {
  if (!e.altKey || (e.key !== 'ArrowUp' && e.key !== 'ArrowDown')) return
  const id = Number((e.target as HTMLElement | null)?.closest<HTMLElement>('[data-item-id]')?.dataset.itemId)
  const item = items.value.find(i => i.id === id)
  if (!item) return
  // Caught on the way down, so the handle's menu trigger never sees it: reka opens a menu on ArrowDown whatever the
  // modifiers.
  e.preventDefault()
  e.stopPropagation()
  if (busyReason(item)) return
  moveItem(item, e.key === 'ArrowUp' ? 'up' : 'down', e.target as HTMLElement)
}
// Listened for on the list rather than bound on each item, which would make every item an interactive element.
watch(listEl, (el, was) => {
  was?.removeEventListener('keydown', onItemKey, true)
  el?.addEventListener('keydown', onItemKey, true)
})

// ── Keeping focus (WCAG 2.4.3) ──
// The line re-renders from the server's answer, so the control focus was on can leave with its item, its note or its
// Retry, and focus would fall to the page. It goes to the nearest control that still means the same thing instead: the
// same action on the same item, that item's handle, its neighbor's handle, then the Queued toggle.
// An interrupted request's controls go to the next request's Queue again, then the previous one's, then the Interrupted
// toggle.
interface Focused { el: HTMLElement, id: number | null, entry: number | null, action: string | null }
let focused: Focused | null = null
let sectionEl: HTMLElement | null = null
let shownIds = items.value.map(i => i.id)
let shownEntries = props.interrupted.map(e => e.id)
function onFocusIn(e: FocusEvent) {
  const el = e.target as HTMLElement
  sectionEl = e.currentTarget as HTMLElement
  // A side's controls are the Side list's to keep: named by no item here, a handle among them that a drag took away
  // would send focus to the first Queued request's handle, and the rail would scroll there under the pointer.
  if (el.closest('[data-side-id]')) {
    focused = null
    return
  }
  const row = el.closest<HTMLElement>('[data-item-id]')
  const entry = el.closest<HTMLElement>('[data-entry-id]')
  focused = {
    el,
    id: row ? Number(row.dataset.itemId) : null,
    entry: entry ? Number(entry.dataset.entryId) : null,
    action: el.dataset.then ?? el.dataset.action ?? null,
  }
}
function onFocusOut(e: FocusEvent) {
  const el = e.target as HTMLElement
  // Focus the operator took elsewhere is theirs to place; only a control that left the page is followed.
  queueMicrotask(() => {
    if (focused?.el === el && el.isConnected) focused = null
  })
}
// An item's Move and Steer menus are portalled out of the section, so focus in one is focus on the control that opened
// it: a reread that takes the control away takes the menu with it, and focus would fall to the page.
function menuTrigger(e: FocusEvent) {
  const menu = (e.target as HTMLElement | null)?.closest?.<HTMLElement>('[data-menu-for]')
  return menu ? listEl.value?.querySelector<HTMLElement>(`[data-anchor="${menu.dataset.menuFor}"]`) ?? null : null
}
function onMenuFocusIn(e: FocusEvent) {
  const trigger = menuTrigger(e)
  if (!trigger) return
  const row = trigger.closest<HTMLElement>('[data-item-id]')
  sectionEl ??= (section.value?.$el as HTMLElement | undefined) ?? null
  focused = {
    el: e.target as HTMLElement,
    id: row ? Number(row.dataset.itemId) : null,
    entry: null,
    action: trigger.dataset.action ?? null,
  }
}
function onMenuFocusOut(e: FocusEvent) {
  if (menuTrigger(e)) onFocusOut(e)
}
onMounted(() => {
  document.addEventListener('focusin', onMenuFocusIn)
  document.addEventListener('focusout', onMenuFocusOut)
})
onBeforeUnmount(() => {
  document.removeEventListener('focusin', onMenuFocusIn)
  document.removeEventListener('focusout', onMenuFocusOut)
})
function control(scope: ParentNode | null | undefined, action: string) {
  return scope?.querySelector<HTMLElement>(`[data-action="${action}"]`) ?? null
}
/** The first of `order`'s ids after `id` still in `left`, else the nearest before it. */
function nearestLeft(order: number[], id: number, left: Set<number>) {
  const at = order.indexOf(id)
  return order.slice(at + 1).find(n => left.has(n)) ?? order.slice(0, Math.max(at, 0)).reverse().find(n => left.has(n))
}
function entryTarget(entry: number, action: string | null, entriesBefore: number[]) {
  const entryRow = (id: number) => sectionEl?.querySelector<HTMLElement>(`[data-entry-id="${id}"]`)
  const own = action ? control(entryRow(entry), action) : null
  if (own) return own
  const near = nearestLeft(entriesBefore, entry, new Set(shownEntries))
  return near != null ? control(entryRow(near), 'requeue') : control(sectionEl, 'interrupted')
}
function rowTarget(id: number, action: string | null, before: number[]) {
  const row = (rowId: number) => listEl.value?.querySelector<HTMLElement>(`[data-item-id="${rowId}"]`)
  const own = (action ? control(row(id), action) : null) ?? control(row(id), 'handle')
  if (own) return own
  const near = nearestLeft(before, id, new Set(shownIds))
  return near != null ? control(row(near), 'handle') : null
}
function refocusNear(was: Focused, before: number[], entriesBefore: number[]) {
  let target: HTMLElement | null = null
  if (was.entry != null) {
    target = entryTarget(was.entry, was.action, entriesBefore)
  }
  else if (was.id != null) {
    target = rowTarget(was.id, was.action, before)
  }
  else if (was.action) {
    target = control(sectionEl, was.action)
  }
  ;(target ?? control(sectionEl, 'queued'))?.focus()
}
function keepFocus() {
  // A drag takes its row's controls away until it ends, so a reread meanwhile would focus another request's handle and
  // scroll the rail to it under the pointer. shownIds waits too: a request that left mid-drag still has its neighbors.
  if (drag.value?.active) return
  const was = focused
  const before = shownIds
  const entriesBefore = shownEntries
  shownIds = items.value.map(i => i.id)
  shownEntries = props.interrupted.map(e => e.id)
  if (!was || was.el.isConnected) return
  if (document.activeElement && document.activeElement !== document.body) return
  refocusNear(was, before, entriesBefore)
}
// The running reply is a source of its own: when it ends, Steer goes from every item though the line is unchanged.
watch([items, notes, bulkNote, () => props.interrupted, () => props.answered, interruptedNotes, interruptedNote,
  () => props.running], keepFocus, { flush: 'post' })

// ── Dragging (M1-26) ──
/**
 * `escaped`: Escape put it back, and the pointer is still down; its release moves nothing. `atEnd`: the pointer put the
 * drop line at the line's end, though `before` names a request that joined there since.
 */
interface Drag { id: number, startY: number, active: boolean, before: number | null, height: number, escaped?: boolean, atEnd?: boolean }
const drag = ref<Drag | null>(null)
const DRAG_START_PX = 4

function onDragStart(e: PointerEvent, item: QueueLineItem) {
  if (e.button !== 0 || busyReason(item)) return
  const row = (e.currentTarget as HTMLElement | null)?.closest<HTMLElement>('[data-item-id]')
  drag.value = { id: item.id, startY: e.clientY, active: false, before: null, height: row?.offsetHeight ?? 68 }
  // Captured: an open tip's box stops the moves over it from bubbling (ChatShellTip), which would freeze the drop line.
  window.addEventListener('pointermove', onDragMove, true)
  window.addEventListener('pointerup', onDragEnd)
  window.addEventListener('pointercancel', onDragCancel)
  window.addEventListener('keydown', onDragKey, true)
}
function dropBefore(y: number, draggedId: number): number | null {
  const rows = listEl.value?.querySelectorAll<HTMLElement>('[data-item-id]') ?? []
  for (const row of rows) {
    const id = Number(row.dataset.itemId)
    if (id === draggedId) continue
    const box = row.getBoundingClientRect()
    if (y < box.top + box.height / 2) return id
  }
  return null
}
function onDragMove(e: PointerEvent) {
  const d = drag.value
  if (!d || d.escaped) return
  if (!d.active && Math.abs(e.clientY - d.startY) < DRAG_START_PX) return
  // A finger's press moves no focus, so it can still be on a side's control: if that leaves mid-drag, the Side list
  // hands focus to the side's handle, and the rail scrolls to it under the finger.
  if (!d.active && document.activeElement?.closest('[data-side-id]')) handleOf(d.id)?.focus({ preventScroll: true })
  d.active = true
  d.before = dropBefore(e.clientY, d.id)
  d.atEnd = d.before == null
}
// A drop line at the line's end stays where it shows when a request joins there. Carried behind the new one, it would
// leave the pointer held still, and the last request released in place would move behind that one.
watch(items, (now, was) => {
  const d = drag.value
  if (!d?.active || !d.atEnd || now.some(i => i.id === d.before)) return
  const known = new Set(was.map(i => i.id))
  d.before = now[now.findLastIndex(i => known.has(i.id)) + 1]?.id ?? null
})
function stopListening() {
  window.removeEventListener('pointermove', onDragMove, true)
  window.removeEventListener('pointerup', onDragEnd)
  window.removeEventListener('pointercancel', onDragCancel)
  window.removeEventListener('keydown', onDragKey, true)
}
function onDragEnd() {
  stopListening()
  const d = drag.value
  drag.value = null
  if (!d || (!d.active && !d.escaped)) return
  // The drag ends in a click on the handle, which would open its Move menu.
  const list = listEl.value
  list?.addEventListener('click', swallowClick, true)
  setTimeout(() => list?.removeEventListener('click', swallowClick, true), 0)
  if (!d.active) return
  const item = items.value.find(i => i.id === d.id)
  const rest = items.value.filter(i => i.id !== d.id)
  const at = d.before == null ? rest.length : rest.findIndex(i => i.id === d.before)
  if (item && at >= 0 && at !== items.value.indexOf(item)) moveItem(item, at)
  else void nextTick(keepFocus)
}
function onDragCancel() {
  stopListening()
  drag.value = null
  void nextTick(keepFocus)
}
// Escape puts the item back, and is spent on that: where focus stayed inside the rail's drawer, it would close it too.
function onDragKey(e: KeyboardEvent) {
  const d = drag.value
  if (e.key !== 'Escape' || !d?.active) return
  e.preventDefault()
  e.stopPropagation()
  drag.value = { ...d, active: false, before: null, escaped: true }
  void nextTick(keepFocus)
}
onBeforeUnmount(() => {
  stopListening()
  listEl.value?.removeEventListener('keydown', onItemKey, true)
})
function swallowClick(e: MouseEvent) {
  e.preventDefault()
  e.stopPropagation()
}
const dragging = computed(() => (drag.value?.active ? drag.value : null))
/** M1-14 highlighted: the Move or Steer menu covers part of its item, so the ring says which one it acts on. */
const menuFor = ref<number | null>(null)
const draggedItem = computed(() => (dragging.value ? items.value.find(i => i.id === dragging.value?.id) ?? null : null))
// Where the dragged request would run if dropped here: its place among those that will run in the new order (VA11).
const draggedRank = computed(() => {
  const d = dragging.value
  const dragged = draggedItem.value
  if (!d || !dragged) return 0
  const rest = items.value.filter(i => i.id !== d.id)
  const at = d.before == null ? rest.length : rest.findIndex(i => i.id === d.before)
  const next = [...rest.slice(0, at), dragged, ...rest.slice(at)]
  return runPlaces(next)[next.indexOf(dragged)] ?? 0
})
</script>

<template>
  <ChatRailSection
    ref="section"
    name="queue"
    title="Queue"
    :icon="QueueListIcon"
    :count="sectionCount"
    :count-short="sectionCountShort"
    :arrivals="arrivals"
    @focusin="onFocusIn"
    @focusout="onFocusOut"
  >
    <!-- M1-67 the folded Queue still says what runs and what is next, each on a line of its own (F25). -->
    <template
      v-if="running || nextUp || allPaused"
      #summary
    >
      <span
        v-if="running"
        class="block truncate text-blue-700 dark:text-blue-300"
      >{{ runningSummary }}</span>
      <span
        v-if="nextUp"
        class="block truncate"
      >Next: {{ nextUp }}</span>
      <span
        v-else-if="allPaused"
        class="block truncate"
      >All {{ waitingCount }} paused</span>
    </template>
    <!-- M1-09: Pause all becomes Resume all once every waiting request is paused, on the same button so focus stays. -->
    <template #actions>
      <ChatQueueIconButton
        :label="allPaused ? 'Resume all' : 'Pause all'"
        :icon="allPaused ? PlayIcon : PauseIcon"
        :data-testid="allPaused ? 'queue-resume-all' : 'queue-pause-all'"
        data-action="pause-all"
        :disabled-reason="waitingCount ? undefined : 'nothing is waiting'"
        @press="actions.setAllPaused(!allPaused)"
      />
      <ChatQueueIconButton
        label="Clear all"
        tip="Clear all waiting (asks first when two or more wait)"
        tone="danger"
        :icon="TrashIcon"
        data-testid="queue-clear-all"
        data-action="clear-all"
        :disabled-reason="waitingCount ? undefined : 'nothing is waiting'"
        @press="actions.clearAll()"
      />
    </template>
    <template
      v-if="bulkNote && !answeredNote"
      #notice
    >
      <ChatQueueNote
        data-testid="queue-bulk-note"
        :note="bulkNote"
        :retry-label="`Retry: ${bulkLabel(bulkNote.verb)}`"
        retry-testid="queue-bulk-retry"
        :then="bulkAction(bulkNote.verb)"
      />
    </template>

    <!-- M1-11 Always interrupt: this conversation only, stored on the server, so every tab agrees. -->
    <div class="flex items-center gap-1 pl-3 pr-3.5 pb-1">
      <label
        for="chat-rail-always-interrupt"
        class="flex items-center gap-2 min-h-7 pr-1 text-xs text-fg-primary cursor-pointer"
      >
        <input
          id="chat-rail-always-interrupt"
          ref="interruptBox"
          type="checkbox"
          data-testid="queue-always-interrupt"
          data-action="always-interrupt"
          :checked="alwaysInterrupt"
          class="w-4 h-4 rounded accent-emerald-700 dark:accent-emerald-500
                 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong"
          @change="actions.setAlwaysInterrupt(($event.target as HTMLInputElement).checked)"
        >
        Always interrupt
      </label>
      <InfoTip
        label="About Always interrupt"
        content-class="w-64"
        trigger-class="p-1.5 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong"
      >
        Each new message stops the reply and runs at once, as Run now does. This conversation only.
      </InfoTip>
      <!-- M1-68 the limit (D6), shown before it bites. -->
      <span
        data-testid="queue-limit"
        class="ml-auto text-xs tabular-nums whitespace-nowrap"
        :class="atLimit ? 'font-medium text-warning' : 'text-fg-muted'"
      >{{ waitingCount }} of {{ limit }} waiting<span
        v-if="atLimit"
        class="sr-only"
      >: the limit. A new message is refused until one runs or is canceled.</span></span>
    </div>

    <!-- ── Queued subpanel (M1-12) ── -->
    <div :class="subHead">
      <h4 class="flex-1 min-w-0 flex">
        <button
          type="button"
          data-testid="queue-queued-toggle"
          data-action="queued"
          :class="subBtn"
          :aria-expanded="queuedOpen"
          aria-controls="chat-rail-queued-list"
          @click="queuedOpen = !queuedOpen"
        >
          <ChevronDownIcon
            class="w-3 h-3 shrink-0"
            :class="queuedOpen ? '' : '-rotate-90'"
            aria-hidden="true"
          />
          Queued
          <span class="tabular-nums normal-case tracking-normal">{{ (running ? 1 : 0) + items.length }}</span>
        </button>
      </h4>
    </div>
    <div
      v-show="queuedOpen"
      id="chat-rail-queued-list"
      class="px-2"
    >
      <!-- M1-28 -->
      <p
        v-if="!running && !items.length && !answered.length"
        data-testid="queue-empty"
        class="mx-1 my-1 rounded-md border border-dashed border-neutral-300 dark:border-neutral-700 px-3 py-3 text-xs text-fg-muted"
      >
        Nothing waiting. Messages you send while a reply runs wait here, in order, and you can run, pause,
        reorder or cancel each one.
      </p>

      <!-- A drag passes over other handles and buttons, whose tooltips would cover the drop line. -->
      <TooltipProvider
        v-else
        :delay-duration="100"
        :disabled="dragging != null"
      >
        <ol
          ref="listEl"
          aria-label="Queued requests"
          class="space-y-0.5"
        >
          <!-- M1-13 -->
          <li
            v-if="running"
            data-testid="queue-running"
            class="relative rounded-md border-l-2 border-blue-600 dark:border-blue-400 bg-blue-50 dark:bg-blue-400/10 pl-2.5 pr-2 py-1.5"
          >
            <div class="flex items-center gap-1.5 text-xs font-medium text-blue-700 dark:text-blue-300">
              <span
                aria-hidden="true"
                class="w-3 h-3 shrink-0 rounded-full border-2 border-current border-t-transparent animate-spin motion-reduce:animate-none"
              />
              Answering now
              <span
                aria-hidden="true"
                class="ml-auto tabular-nums font-normal text-fg-primary"
              >{{ formatElapsed(now - Date.parse(running.startedAt)) }}</span>
            </div>
            <!-- fg-muted on this tint is under 4.5:1 in the dark drawer, so the description and the quote use fg-primary. -->
            <p
              v-if="!runningSaid"
              class="mt-0.5 text-sm line-clamp-2 break-words text-fg-primary"
            >
              A result the agent was waiting for
            </p>
            <template v-else>
              <p
                v-if="runningWords"
                data-testid="queue-item-text"
                class="mt-0.5 text-sm line-clamp-2 break-words text-fg-strong"
              >
                {{ runningWords }}
              </p>
              <p
                v-if="runningSaid.quote"
                data-testid="queue-item-quote"
                class="mt-0.5 border-l-2 border-input pl-1.5 text-xs leading-4 text-fg-primary truncate"
              >
                {{ quoteLine(runningSaid.quote) }}
              </p>
            </template>
            <p
              v-if="running.startedBy"
              data-testid="queue-running-started-by"
              class="mt-0.5 text-xs break-words text-fg-primary"
            >
              {{ startedByLine(running.startedBy) }}
            </p>
          </li>

          <template
            v-for="({ item, words, quote, subject }, index) in rows"
            :key="item.id"
          >
            <ChatQueueDropLine
              v-if="dragging && dragging.before === item.id"
              :item="draggedItem"
              :rank="draggedRank"
              :at-end="dragging.atEnd"
            />

            <!-- M1-14 waiting / M1-15 paused; while dragged, the gap it left. -->
            <li
              :data-item-id="item.id"
              :data-testid="`queue-item-${item.id}`"
              :class="dragging?.id === item.id
                ? 'rounded-md border border-dashed border-border'
                : [itemRow, dragging ? '' : 'hover:bg-muted/70 focus-within:bg-muted/70', menuFor === item.id ? 'bg-muted/70 ring-1 ring-border' : '']"
              :style="dragging?.id === item.id ? { height: `${dragging.height}px` } : undefined"
            >
              <template v-if="dragging?.id !== item.id">
                <ChatQueueMoveMenu
                  :subject="subject"
                  :position="index + 1"
                  :total="items.length"
                  :disabled-reason="busyReason(item)"
                  :still="dragging != null"
                  @move="moveItem(item, $event)"
                  @dragstart="onDragStart($event, item)"
                  @update:open="menuFor = $event ? item.id : menuFor === item.id ? null : menuFor"
                />
                <span
                  v-if="item.paused"
                  class="w-5 h-6 shrink-0 inline-flex items-center justify-center"
                >
                  <PauseCircleIcon
                    class="w-5 h-5 text-warning"
                    aria-hidden="true"
                  />
                  <span class="sr-only">Paused.</span>
                </span>
                <span
                  v-else
                  class="mt-0.5 w-5 h-5 shrink-0 inline-flex items-center justify-center rounded-full border border-border text-xs tabular-nums text-fg-muted"
                ><span aria-hidden="true">{{ runOrder(item) }}</span><span class="sr-only">Runs {{ runOrder(item) === 1 ? 'next' : `in position ${runOrder(item)}` }}.</span></span>

                <div class="ml-1 min-w-0 flex-1">
                  <p
                    v-if="words"
                    data-testid="queue-item-text"
                    class="text-sm leading-5 line-clamp-2 break-words"
                    :class="item.paused ? 'text-fg-muted' : 'text-fg-primary'"
                  >
                    {{ words }}
                  </p>
                  <!-- A Reply's quote, under the words it was sent with, as the transcript's bubble marks it. -->
                  <p
                    v-if="quote"
                    data-testid="queue-item-quote"
                    class="border-l-2 border-input pl-1.5 text-xs leading-4 text-fg-muted truncate"
                    :class="words ? 'mt-0.5' : 'mt-1'"
                  >
                    {{ quoteLine(quote) }}
                  </p>
                  <!-- M1-33 attachments fold to one chip, "first-name +N"; the focusable chip's tooltip lists every file. -->
                  <div
                    v-if="item.attachmentNames.length"
                    class="mt-1 flex"
                  >
                    <ChatShellTip
                      :text="item.attachmentNames.join(', ')"
                      info
                    >
                      <span
                        tabindex="0"
                        role="img"
                        data-testid="queue-item-attachments"
                        data-action="attachments"
                        :aria-label="`${item.attachmentNames.length} ${item.attachmentNames.length === 1 ? 'attachment' : 'attachments'}: ${item.attachmentNames.join(', ')}`"
                        class="inline-flex items-center gap-1 max-w-full min-h-6 px-1.5 rounded bg-muted border border-input text-xs text-fg-primary
                               focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-fg-strong"
                      >
                        <PaperClipIcon
                          class="w-3 h-3 shrink-0 text-fg-muted"
                          aria-hidden="true"
                        />
                        <span class="truncate">{{ item.attachmentNames[0] }}</span>
                        <span
                          v-if="item.attachmentNames.length > 1"
                          class="shrink-0 tabular-nums text-fg-muted"
                        >+{{ item.attachmentNames.length - 1 }}</span>
                      </span>
                    </ChatShellTip>
                  </div>
                  <div class="mt-0.5 flex items-center gap-1">
                    <!-- M1-77: Run now was pressed and the server has not answered; the words stay under reduced motion. -->
                    <span
                      v-if="sending.has(item.id)"
                      data-testid="queue-item-sending"
                      class="shrink-0 inline-flex items-center gap-1.5 whitespace-nowrap text-xs font-medium text-fg-primary"
                    >
                      <span
                        aria-hidden="true"
                        class="w-3 h-3 shrink-0 rounded-full border-2 border-current border-t-transparent animate-spin motion-reduce:animate-none"
                      />
                      Sending…
                    </span>
                    <span
                      v-else-if="sentTimes.get(item.id)"
                      :class="metaLine"
                    >
                      <!-- A paused item says so where its time was; its sent time moves to the word's tooltip (F9). Either is a
                           tab stop, as the attachment chip is, since the sent time shows nowhere else. -->
                      <ChatShellTip
                        :text="sentTimes.get(item.id)!.full"
                        info
                      >
                        <span
                          v-if="item.paused"
                          tabindex="0"
                          data-testid="queue-item-meta"
                          data-action="sent"
                          :class="[metaTrigger, 'font-medium text-warning']"
                        >Paused</span>
                        <time
                          v-else
                          tabindex="0"
                          data-testid="queue-item-meta"
                          data-action="sent"
                          :datetime="item.queuedAt"
                          :class="[metaTrigger, 'tabular-nums']"
                        >{{ sentTimes.get(item.id)!.short }}</time>
                      </ChatShellTip>
                    </span>
                    <span class="ml-auto flex items-center gap-0.5">
                      <ChatQueueIconButton
                        :label="`Run now: ${subject}`"
                        tip="Run now (stops the current reply)"
                        tone="send"
                        :icon="PaperAirplaneIcon"
                        icon-class="w-4 h-4 -rotate-45"
                        data-action="run"
                        :disabled-reason="busyReason(item)"
                        @press="actions.runNow(item)"
                      />
                      <!-- One button for both, so the one pressed keeps focus as it turns into the other. -->
                      <ChatQueueIconButton
                        :label="`${item.paused ? 'Resume' : 'Pause'}: ${subject}`"
                        :tip="item.paused ? 'Resume' : 'Pause'"
                        :icon="item.paused ? PlayIcon : PauseIcon"
                        data-action="pause"
                        :disabled-reason="busyReason(item)"
                        @press="actions.setPaused(item, !item.paused)"
                      />
                      <!-- Hidden while no reply runs, since there is nothing to join (D16). -->
                      <ChatQueueSteerMenu
                        v-if="running"
                        :subject="subject"
                        :disabled-reason="steerDisabledReason(item, sending.has(item.id))"
                        @steer="form => actions.steer(item, form)"
                        @update:open="menuFor = $event ? item.id : menuFor === item.id ? null : menuFor"
                      />
                      <ChatQueueIconButton
                        :label="`Cancel: ${subject}`"
                        tip="Cancel"
                        tone="danger"
                        :icon="XMarkIcon"
                        data-action="cancel"
                        :disabled-reason="busyReason(item)"
                        @press="actions.cancel(item)"
                      />
                    </span>
                  </div>
                  <ChatQueueNote
                    v-if="itemNote(item)"
                    data-testid="queue-item-note"
                    class="mt-1"
                    :note="itemNote(item)!"
                    :retry-label="`Retry: ${subject}`"
                    retry-testid="queue-item-retry"
                    :then="itemAction(itemNote(item)!.verb)"
                  />
                </div>
              </template>
            </li>
          </template>
          <ChatQueueDropLine
            v-if="dragging && dragging.before === null"
            :item="draggedItem"
            :rank="draggedRank"
            at-end
          />

          <!-- M1-18 answered, grouped after the line, with the action that removes them (no confirm: D8). -->
          <li
            v-if="answered.length"
            class="flex items-center gap-2 pt-1.5 pl-2 pr-1"
          >
            <span class="text-xs text-fg-muted">Answered · {{ answered.length }}</span>
            <span
              aria-hidden="true"
              class="flex-1 h-px bg-neutral-200 dark:bg-neutral-700/70"
            />
            <button
              type="button"
              data-testid="queue-remove-answered"
              data-action="remove-answered"
              class="h-6 px-1.5 rounded-md text-xs font-medium text-fg-muted hover:text-fg-strong hover:bg-muted
                     focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong"
              @click="actions.removeAnswered()"
            >
              Remove answered
            </button>
          </li>
          <li
            v-if="answeredNote"
            class="pl-2 pr-1 pt-1"
          >
            <ChatQueueNote
              data-testid="queue-bulk-note"
              :note="answeredNote"
              retry-label="Retry: Remove answered"
              retry-testid="queue-bulk-retry"
              then="remove-answered"
            />
          </li>
          <!-- M1-17 -->
          <li
            v-for="item in answered"
            :key="`answered-${item.id}`"
            data-testid="queue-answered"
            :class="itemRow"
          >
            <span class="w-6 shrink-0" />
            <span class="w-5 h-5 shrink-0 inline-flex items-center justify-center">
              <CheckCircleIcon
                class="w-4 h-4 text-fg-muted"
                aria-hidden="true"
              />
            </span>
            <div class="ml-1 min-w-0 flex-1">
              <p class="text-sm leading-5 text-fg-muted line-through line-clamp-1">
                <span class="sr-only">Answered: </span>{{ displayWords(item) }}
              </p>
              <p class="text-xs text-fg-muted">
                Answered · <time
                  :datetime="item.answeredAt"
                  class="tabular-nums"
                >{{ answeredTimes.get(item.id) }}</time>
              </p>
            </div>
          </li>
        </ol>
      </TooltipProvider>
    </div>

    <!-- ── Interrupted subpanel (M1-19) ── -->
    <div
      v-if="interrupted.length"
      :class="subHead"
    >
      <h4 class="flex-1 min-w-0 flex">
        <button
          type="button"
          data-testid="queue-interrupted-toggle"
          data-action="interrupted"
          :class="subBtn"
          :aria-expanded="interruptedOpen"
          aria-controls="chat-rail-interrupted-list"
          @click="interruptedOpen = !interruptedOpen"
        >
          <ChevronDownIcon
            class="w-3 h-3 shrink-0"
            :class="interruptedOpen ? '' : '-rotate-90'"
            aria-hidden="true"
          />
          Interrupted
          <span class="tabular-nums normal-case tracking-normal">{{ interrupted.length }}</span>
        </button>
      </h4>
      <button
        type="button"
        data-testid="queue-interrupted-clear"
        data-action="clear-interrupted"
        class="h-6 px-1.5 rounded-md text-xs font-medium text-fg-muted hover:text-fg-strong hover:bg-muted
               focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong"
        aria-label="Clear interrupted requests"
        @click="actions.clearInterrupted()"
      >
        Clear
      </button>
    </div>
    <!-- Outside the list's v-if: a Queue again or Dismiss refused because another tab took the last entry is said here
         once the subpanel has gone with it (M1-27). -->
    <ChatQueueNote
      v-if="interruptedNote"
      data-testid="queue-interrupted-note"
      class="mx-3 mb-1"
      :note="interruptedNote"
      retry-label="Retry: Clear interrupted"
      retry-testid="queue-interrupted-retry"
      then="clear-interrupted"
    />
    <template v-if="interrupted.length">
      <TooltipProvider :delay-duration="100">
        <ul
          v-show="interruptedOpen"
          id="chat-rail-interrupted-list"
          aria-label="Interrupted requests"
          class="px-2"
        >
          <!-- M1-20 -->
          <li
            v-for="{ entry, words, subject, reason, at } in interruptedRows"
            :key="entry.id"
            :data-entry-id="entry.id"
            :data-testid="`queue-interrupted-${entry.id}`"
            :class="itemRow"
          >
            <span class="w-6 shrink-0" />
            <span class="w-5 h-6 shrink-0 inline-flex items-center justify-center">
              <StopCircleIcon
                class="w-4 h-4 text-fg-muted"
                aria-hidden="true"
              />
            </span>
            <div class="ml-1 min-w-0 flex-1">
              <p
                data-testid="queue-interrupted-text"
                class="text-sm leading-5 text-fg-primary line-clamp-2 break-words"
              >
                {{ words }}
              </p>
              <p
                data-testid="queue-interrupted-reason"
                class="text-xs text-fg-muted truncate"
              >
                {{ reason }}
              </p>
              <div class="mt-0.5 flex items-center gap-1">
                <span
                  v-if="interruptedSending.has(entry.id)"
                  class="shrink-0 inline-flex items-center gap-1.5 whitespace-nowrap text-xs font-medium text-fg-primary"
                >
                  <span
                    aria-hidden="true"
                    class="w-3 h-3 shrink-0 rounded-full border-2 border-current border-t-transparent animate-spin motion-reduce:animate-none"
                  />
                  Sending…
                </span>
                <time
                  v-else
                  :datetime="entry.interruptedAt"
                  class="text-xs tabular-nums text-fg-muted"
                >{{ at }}</time>
                <span class="ml-auto flex items-center gap-0.5">
                  <ChatQueueIconButton
                    :label="`Queue again: ${subject}`"
                    tip="Queue again, at the end of the line"
                    :icon="ArrowPathIcon"
                    data-action="requeue"
                    :disabled-reason="entryBusy(entry)"
                    @press="actions.requeue(entry)"
                  />
                  <ChatQueueIconButton
                    :label="`Dismiss: ${subject}`"
                    tip="Dismiss"
                    :icon="XMarkIcon"
                    data-action="dismiss"
                    :disabled-reason="entryBusy(entry)"
                    @press="actions.dismiss(entry)"
                  />
                </span>
              </div>
              <!-- M1-69 a Queue again refused at the D6 limit, or another failure, said on the request it concerns. -->
              <ChatQueueNote
                v-if="interruptedNotes[entry.id]"
                data-testid="queue-interrupted-item-note"
                class="mt-1"
                :note="interruptedNotes[entry.id]!"
                :retry-label="`Retry: ${subject}`"
                retry-testid="queue-interrupted-item-retry"
                :then="interruptedNotes[entry.id]!.verb"
              />
            </div>
          </li>
        </ul>
      </TooltipProvider>
    </template>

    <!-- The Side subpanel (M1-21), which the page fills: its sides are the page's, read beside the line. -->
    <slot name="side" />
  </ChatRailSection>
</template>
