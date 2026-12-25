<script setup lang="ts">
// M1-21..M1-23, M1-29, M1-72: the Queue section's Side subpanel (JF-233, JF-692), each side conversation of the open
// one, newest first until the operator orders them, with its state, a link that opens it in a new tab, and Include for
// its answer. Sides run at once: the handle orders only the list (D19).
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { TooltipProvider } from 'reka-ui'
import { ArrowTopRightOnSquareIcon, ChevronDownIcon, ExclamationTriangleIcon } from '@heroicons/vue/24/outline'
import ChatQueueDropLine from '~/components/chat/queue/ChatQueueDropLine.vue'
import ChatQueueMoveMenu from '~/components/chat/queue/ChatQueueMoveMenu.vue'
import ChatQueueNote from '~/components/chat/queue/ChatQueueNote.vue'
import ChatQueueSideInclude from '~/components/chat/queue/ChatQueueSideInclude.vue'
import ChatQueueSideMark from '~/components/chat/queue/ChatQueueSideMark.vue'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import type { SideConversation, SideNote } from '~/composables/useChatSides'
import { firstWords, target, type MoveWhere } from '~/composables/useChatQueueActions'
import { formatElapsed } from '~/composables/useChatBackgroundWork'
import { useFocusThroughMoves } from '~/composables/useFocusThroughMoves'
import { compactTime } from '~/utils/compact-time'
import { fullTime, isoWithOffset } from '~/utils/outline-time'
import { itemRow, metaLine, metaTrigger, subBtn, subHead } from '~/utils/queue-classes'

const props = withDefaults(defineProps<{
  sides: SideConversation[]
  /** Why the last `/side` this tab sent started nothing. */
  note?: string | null
  /** The side this tab just started, which the subpanel opens to and brings into view. */
  revealId?: number | null
  timezone?: string | null
  /** M1-27's line under each side whose last Include or move was not taken. */
  notes?: Record<number, SideNote>
  /** Why no side here can be included or moved, and no new one started: a service agent's (JF-1168). */
  readOnlyReason?: string | null
}>(), { note: null, revealId: null, timezone: null, notes: () => ({}), readOnlyReason: null })
const emit = defineEmits<{
  revealed: []
  include: [side: SideConversation]
  move: [side: SideConversation, where: MoveWhere | number]
}>()

const open = ref(true)
const list = ref<HTMLElement | null>(null)

// Only a running side's elapsed time changes by the second; the others' times change with the day.
const now = ref(Date.now())
const hasRunning = computed(() => props.sides.some(s => s.state === 'running'))
let secondTicker: ReturnType<typeof setInterval> | undefined
watch(hasRunning, (on) => {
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

const rows = computed(() => props.sides.map(side => ({
  side,
  subject: firstWords(side.title),
  elapsed: side.state === 'running' ? formatElapsed(now.value - Date.parse(side.at)) : '',
  at: side.state === 'running' ? '' : compactTime(side.at, today.value, props.timezone),
  full: fullTime(side.at, props.timezone),
})))

// ── Moving (M1-25, M1-26) ──
const { moving } = useFocusThroughMoves({
  rows: () => props.sides, list: () => items.value, handleOf, dragging: () => drag.value?.active === true,
})
function moveSide(side: SideConversation, where: MoveWhere | number, keep: HTMLElement | null = null) {
  // Alt+arrows reach here without the handle's menu, which a reason already disables.
  if (props.readOnlyReason) return
  const order = props.sides.map(s => s.id)
  const from = order.indexOf(side.id)
  const to = target(order, from, where)
  // A move that changes nothing is never sent, so its refocus would wait for the next unrelated read and take the focus
  // from wherever it is then: the composer, mid-sentence.
  if (from < 0 || to < 0 || to >= order.length || to === from) return
  moving(side.id, keep)
  emit('move', side, where)
}
function onItemKey(e: KeyboardEvent) {
  if (!e.altKey || (e.key !== 'ArrowUp' && e.key !== 'ArrowDown')) return
  const id = Number((e.target as HTMLElement | null)?.closest<HTMLElement>('[data-side-id]')?.dataset.sideId)
  const side = props.sides.find(s => s.id === id)
  if (!side) return
  // Caught on the way down, so the handle's menu trigger never sees it: reka opens a menu on ArrowDown whatever the
  // modifiers.
  e.preventDefault()
  e.stopPropagation()
  moveSide(side, e.key === 'ArrowUp' ? 'up' : 'down', e.target as HTMLElement)
}
const items = ref<HTMLElement | null>(null)
// Listened for on the list rather than bound on each item, which would make every item an interactive element.
watch(items, (el, was) => {
  was?.removeEventListener('keydown', onItemKey, true)
  el?.addEventListener('keydown', onItemKey, true)
})

/**
 * `escaped`: Escape put it back, and the pointer is still down; its release moves nothing. `hadFocus`: focus was in its
 * row when the drag began, which takes the row's controls away, so a drag that moves nothing gives it back to the handle.
 */
interface Drag { id: number, startY: number, active: boolean, before: number | null, height: number, escaped?: boolean, hadFocus?: boolean }
const drag = ref<Drag | null>(null)
const DRAG_START_PX = 4
function onDragStart(e: PointerEvent, side: SideConversation) {
  if (e.button !== 0) return
  const row = (e.currentTarget as HTMLElement | null)?.closest<HTMLElement>('[data-side-id]')
  drag.value = { id: side.id, startY: e.clientY, active: false, before: null, height: row?.offsetHeight ?? 52 }
  // Captured: an open tip's box stops the moves over it from bubbling (ChatShellTip), which would freeze the drop line.
  window.addEventListener('pointermove', onDragMove, true)
  window.addEventListener('pointerup', onDragEnd)
  window.addEventListener('pointercancel', onDragCancel)
  window.addEventListener('keydown', onDragKey, true)
}
function dropBefore(y: number, draggedId: number): number | null {
  for (const row of items.value?.querySelectorAll<HTMLElement>('[data-side-id]') ?? []) {
    const id = Number(row.dataset.sideId)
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
  if (!d.active) {
    // A finger's press moves no focus, so it can still be on a control elsewhere in the Queue section, such as Remove
    // answered: if that leaves mid-drag, the section hands focus on, and the rail scrolls to it under the finger.
    const el = document.activeElement
    if (!items.value?.contains(el) && items.value?.closest('section')?.contains(el)) handleOf(d.id)?.focus({ preventScroll: true })
    d.hadFocus = rowOf(d.id)?.contains(document.activeElement) === true
  }
  d.active = true
  d.before = dropBefore(e.clientY, d.id)
}
function rowOf(id: number) {
  return items.value?.querySelector<HTMLElement>(`[data-side-id="${id}"]`) ?? null
}
function handleOf(id: number) {
  return rowOf(id)?.querySelector<HTMLElement>('[data-testid="queue-item-handle"]') ?? null
}
function handleBack(d: Drag) {
  if (!d.hadFocus) return
  void nextTick(() => {
    if (document.activeElement && document.activeElement !== document.body) return
    handleOf(d.id)?.focus()
  })
}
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
  const el = items.value
  el?.addEventListener('click', swallowClick, true)
  setTimeout(() => el?.removeEventListener('click', swallowClick, true), 0)
  const side = d.active ? props.sides.find(s => s.id === d.id) : undefined
  const rest = props.sides.filter(s => s.id !== d.id)
  const at = d.before == null ? rest.length : rest.findIndex(s => s.id === d.before)
  if (side && at >= 0 && at !== props.sides.indexOf(side)) moveSide(side, at, null)
  else handleBack(d)
}
function onDragCancel() {
  stopListening()
  const d = drag.value
  drag.value = null
  if (d?.active) handleBack(d)
}
// Escape puts the side back, and is spent on that: where focus stayed inside the rail's drawer, it would close it too.
function onDragKey(e: KeyboardEvent) {
  const d = drag.value
  if (e.key !== 'Escape' || !d?.active) return
  e.preventDefault()
  e.stopPropagation()
  drag.value = { ...d, active: false, before: null, escaped: true }
  handleBack(d)
}
function swallowClick(e: MouseEvent) {
  e.preventDefault()
  e.stopPropagation()
}
onBeforeUnmount(() => {
  stopListening()
  items.value?.removeEventListener('keydown', onItemKey, true)
})
const dragging = computed(() => (drag.value?.active ? drag.value : null))
const draggedSide = computed(() => {
  const side = dragging.value ? props.sides.find(s => s.id === dragging.value?.id) : null
  return side ? { text: side.title, attachmentNames: [], state: side.state } : null
})
/** M1-14 highlighted: the Move menu covers part of its item, so the ring says which one it acts on. */
const menuFor = ref<number | null>(null)

// ── Keeping focus (WCAG 2.4.3) ──
// A Retry leaves with its note, and Include with the answered state, so focus would fall to the page: it goes to the
// same side's Include, else its handle, else the nearest side's handle.
let focusedIn: { el: HTMLElement, id: number } | null = null
function onFocusIn(e: FocusEvent) {
  const el = e.target as HTMLElement
  const row = el.closest<HTMLElement>('[data-side-id]')
  focusedIn = row ? { el, id: Number(row.dataset.sideId) } : null
}
function onFocusOut(e: FocusEvent) {
  const el = e.target as HTMLElement
  // Focus that left a control still on the page is the operator's to place, or a Queued drag's to give back. A window
  // that loses focus fires this too, with the control still the active element: its focus is followed as before.
  queueMicrotask(() => {
    if (focusedIn?.el === el && el.isConnected && document.activeElement !== el) focusedIn = null
  })
}
let shownIds = props.sides.map(s => s.id)
watch([() => props.sides, () => props.notes], () => {
  const was = focusedIn
  const before = shownIds
  shownIds = props.sides.map(s => s.id)
  // A drag took the row's controls away, and its end gives focus back: a list read meanwhile would send it to another side.
  if (!was || was.el.isConnected || drag.value?.active) return
  if (document.activeElement && document.activeElement !== document.body) return
  const control = (id: number | undefined, action: string) =>
    id == null ? null : items.value?.querySelector<HTMLElement>(`[data-side-id="${id}"] [data-action="${action}"]`) ?? null
  const at = before.indexOf(was.id)
  const near = before.slice(at + 1).find(id => shownIds.includes(id))
    ?? before.slice(0, Math.max(at, 0)).reverse().find(id => shownIds.includes(id))
  ;(control(was.id, 'include') ?? control(was.id, 'handle') ?? control(near, 'handle'))?.focus()
}, { flush: 'post' })

watch(() => [props.revealId, props.sides.length] as const, async ([id]) => {
  if (id == null || !props.sides.some(s => s.id === id)) return
  open.value = true
  await nextTick()
  list.value?.querySelector(`[data-side-id="${id}"]`)?.scrollIntoView({ block: 'nearest' })
  emit('revealed')
}, { immediate: true, flush: 'post' })
</script>

<template>
  <template v-if="sides.length || note">
    <div
      data-testid="queue-side-head"
      :class="subHead"
    >
      <h4 class="flex-1 min-w-0 flex">
        <button
          type="button"
          data-testid="queue-side-toggle"
          :class="subBtn"
          :aria-expanded="open"
          aria-controls="chat-rail-side-list"
          @click="open = !open"
        >
          <ChevronDownIcon
            class="w-3 h-3 shrink-0"
            :class="open ? '' : '-rotate-90'"
            aria-hidden="true"
          />
          Side
          <span class="tabular-nums normal-case tracking-normal">{{ sides.length }}</span>
        </button>
      </h4>
    </div>
    <div
      v-if="note"
      data-testid="queue-side-note"
      class="mx-3 mb-1 flex items-start gap-1.5 text-xs text-danger"
    >
      <ExclamationTriangleIcon
        class="mt-px w-3.5 h-3.5 shrink-0"
        aria-hidden="true"
      />
      <p class="flex-1 min-w-0">
        {{ note }}
      </p>
    </div>
    <div
      v-show="open"
      id="chat-rail-side-list"
      ref="list"
    >
      <!-- A drag passes over other handles and buttons, whose tooltips would cover the drop line. -->
      <TooltipProvider
        v-if="sides.length"
        :delay-duration="100"
        :disabled="dragging != null"
      >
        <ol
          ref="items"
          aria-label="Side conversations"
          class="px-2"
          @focusin="onFocusIn"
          @focusout="onFocusOut"
        >
          <template
            v-for="({ side, subject, elapsed, at, full }, index) in rows"
            :key="side.id"
          >
            <ChatQueueDropLine
              v-if="dragging && dragging.before === side.id"
              :item="draggedSide"
            >
              <template #mark>
                <ChatQueueSideMark
                  v-if="draggedSide"
                  class="h-5 mt-0.5"
                  :state="draggedSide.state"
                />
              </template>
            </ChatQueueDropLine>
            <!-- M1-22; while dragged, the gap it left. -->
            <li
              :data-side-id="side.id"
              :data-testid="`queue-side-${side.id}`"
              :data-state="side.state"
              :class="dragging?.id === side.id
                ? 'rounded-md border border-dashed border-border'
                : [itemRow, dragging ? '' : 'hover:bg-muted/70 focus-within:bg-muted/70', menuFor === side.id ? 'bg-muted/70 ring-1 ring-border' : '']"
              :style="dragging?.id === side.id ? { height: `${dragging.height}px` } : undefined"
            >
              <template v-if="dragging?.id !== side.id">
                <ChatQueueMoveMenu
                  :subject="subject"
                  :position="index + 1"
                  :total="sides.length"
                  :still="dragging != null"
                  :disabled-reason="readOnlyReason ?? undefined"
                  @move="moveSide(side, $event)"
                  @dragstart="onDragStart($event, side)"
                  @update:open="menuFor = $event ? side.id : menuFor === side.id ? null : menuFor"
                />
                <ChatQueueSideMark
                  class="h-6"
                  :state="side.state"
                />
                <div class="ml-1 min-w-0 flex-1">
                  <!-- M1-23. A flex box, not inline: an inline link around the block clamp has empty boxes of its own, and
                       its focus ring painted around nothing. The new-tab icon follows the clamp rather than sitting in it,
                       where a title cut to two lines would cut the icon off with it. -->
                  <a
                    :href="`/chat?conversation=${side.id}`"
                    target="_blank"
                    rel="noopener"
                    data-testid="queue-side-link"
                    class="group/link flex items-end py-0.5 -my-0.5 text-sm leading-5 text-fg-primary hover:text-fg-strong hover:underline underline-offset-2 rounded-sm
                           focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-fg-strong"
                  ><span class="min-w-0 line-clamp-2 break-words">{{ side.title }}</span><ArrowTopRightOnSquareIcon
                    class="shrink-0 w-3.5 h-3.5 ml-1 mb-[3px] text-fg-muted group-hover/link:text-fg-strong"
                    aria-hidden="true"
                  /><span class="sr-only"> (opens in a new tab)</span></a>
                  <div class="mt-0.5 flex items-start gap-1">
                    <!-- The answered and included times are tab stops, as the Queue's sent time is: only the tooltip gives
                         the full time. -->
                    <span
                      v-if="side.state === 'answered' || side.state === 'included'"
                      data-testid="queue-side-state"
                      :class="metaLine"
                    >{{ side.state === 'answered' ? 'Answered' : 'Included' }} · <ChatShellTip
                      :text="`${side.state === 'answered' ? 'Answered' : 'Included'} ${full}`"
                      info
                    ><time
                      tabindex="0"
                      :datetime="isoWithOffset(side.at)"
                      :class="[metaTrigger, 'tabular-nums']"
                    >{{ at }}</time></ChatShellTip></span>
                    <!-- A failure's reason wraps to two lines rather than truncating: no tooltip holds the rest, and the
                         side conversation the link opens says the whole failure (F29). -->
                    <span
                      v-else
                      data-testid="queue-side-state"
                      class="min-w-0 text-xs"
                      :class="side.state === 'running' ? 'text-blue-700 dark:text-blue-300 truncate' : 'text-danger line-clamp-2'"
                    >
                      <template v-if="side.state === 'running'">Running · <span
                        class="tabular-nums"
                        aria-hidden="true"
                      >{{ elapsed }}</span><span class="sr-only">since {{ full }}</span></template>
                      <template v-else>Failed · {{ side.reason }}</template>
                    </span>
                    <!-- M1-29: an included answer is in the line already, and a failed side has none. -->
                    <span
                      v-if="side.state === 'running' || side.state === 'answered'"
                      class="ml-auto shrink-0"
                    >
                      <ChatQueueSideInclude
                        :subject="subject"
                        :waiting="side.state === 'running'"
                        :unavailable="readOnlyReason"
                        @press="emit('include', side)"
                      />
                    </span>
                  </div>
                  <ChatQueueNote
                    v-if="notes[side.id]"
                    data-testid="queue-side-item-note"
                    class="mt-1"
                    :note="{ tone: 'danger', text: notes[side.id]!.text, retry: readOnlyReason ? undefined : notes[side.id]!.retry }"
                    :retry-label="`Retry: ${subject}`"
                    retry-testid="queue-side-retry"
                    then="include"
                  />
                </div>
              </template>
            </li>
          </template>
          <ChatQueueDropLine
            v-if="dragging && dragging.before === null"
            :item="draggedSide"
            at-end
          >
            <template #mark>
              <ChatQueueSideMark
                v-if="draggedSide"
                class="h-5 mt-0.5"
                :state="draggedSide.state"
              />
            </template>
          </ChatQueueDropLine>
        </ol>
      </TooltipProvider>
      <!-- M1-72: the command is the only way in, so the subpanel names it. -->
      <p
        data-testid="queue-side-hint"
        class="px-3.5 pt-1.5 text-xs text-fg-muted"
      >
        <template v-if="readOnlyReason">
          A service agent takes no new side conversation, and these can be read but not changed.
        </template>
        <template v-else-if="sides.length">
          <kbd class="font-mono text-fg-primary">/side</kbd> and a prompt starts another. Each runs beside this
          conversation; the order here is only the list’s.
        </template>
        <template v-else>
          <kbd class="font-mono text-fg-primary">/side</kbd> and a prompt starts one, which runs beside this
          conversation.
        </template>
      </p>
    </div>
  </template>
</template>
