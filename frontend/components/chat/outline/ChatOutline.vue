<script setup lang="ts">
// M1-40 to M1-52 (JF-232, JF-691): the conversation's outline. An APG tree, flat with aria-level, one tab stop: ↑/↓,
// Home and End move, → opens a folded group or enters its prompts, ← folds an open group or goes from a prompt to its
// group, Enter or Space jumps. The topics a summary model named come first, each with its prompts, then Latest with
// every prompt not yet summarized. A prompt's preview is a reka tooltip on hover and keyboard focus, and its full text
// and time are also its accessible description.
import { computed, inject, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { ArrowDownIcon, ArrowUpIcon, ChevronDownIcon, InformationCircleIcon, PaperClipIcon } from '@heroicons/vue/24/outline'
import { TooltipContent, TooltipPortal, TooltipRoot, TooltipTrigger } from 'reka-ui'
import ChatOutlineLatestNode from '~/components/chat/outline/ChatOutlineLatestNode.vue'
import { CHAT_SHELL, OVERLAY_ONLY_BELOW } from '~/composables/useChatShell'
import type { ConversationOutline, OutlinePrompt } from '~/types/api'
import { LATEST_KEY, currentGroupKey, hasRows, outlineGroups, unavailableReason, type OutlineGroup } from '~/utils/outline-groups'
import { attachmentsLabel, promptLine, queuedUntil, sentAt } from '~/utils/outline-prompt'
import { dayClock, dayRange, fullTime, isoWithOffset, promptTime, sameDay } from '~/utils/outline-time'

const props = withDefaults(defineProps<{
  mode?: 'docked' | 'overlay'
  outline: ConversationOutline | null
  /** Shown before its first load answered: M1-48's skeleton. */
  loading?: boolean
  /** The prompt in view, from the transcript's scroll-spy. */
  currentId?: number | null
  /** The key of the group the row in view sits in. */
  currentGroup?: string | null
  /** The keys of the groups folded (D42). */
  folded?: readonly string[]
  /** A reply streams: M1-49's mark on Latest. */
  running?: boolean
}>(), { mode: 'docked', loading: false, currentId: null, currentGroup: null, folded: () => [], running: false })
const emit = defineEmits<{
  jump: [prompt: OutlinePrompt]
  heading: [key: string]
  fold: [key: string, folded: boolean]
  start: []
  end: []
}>()
const shell = inject(CHAT_SHELL, null)
const root = ref<HTMLElement | null>(null)
const scroller = ref<HTMLElement | null>(null)

const zone = computed(() => props.outline?.timezone ?? 'UTC')
const prompts = computed(() => props.outline?.prompts ?? [])
const groups = computed(() => outlineGroups(props.outline, props.running))
const hasTopics = computed(() => (props.outline?.topics.length ?? 0) > 0)
// "Today" moves on at the zone's midnight though no new outline arrives, as in a tab left open overnight; it changes only
// with the day, so the minute's check redraws nothing.
const now = shallowRef(new Date())
let dayCheck: ReturnType<typeof setInterval> | undefined
onMounted(() => {
  dayCheck = setInterval(() => {
    const at = new Date()
    if (!sameDay(at.toISOString(), now.value.toISOString(), zone.value)) now.value = at
  }, 60_000)
})
onBeforeUnmount(() => clearInterval(dayCheck))
const groupStart = (group: OutlineGroup) => {
  const first = group.prompts[0]
  return first ? sentAt(first) : ''
}
const dayOf = (group: OutlineGroup) => {
  const first = group.prompts[0]
  const last = group.prompts.at(-1)
  return first && last ? dayRange(sentAt(first), sentAt(last), zone.value, now.value) : ''
}
const unavailable = computed(() => props.outline?.unavailable ?? null)
const reason = computed(() => (unavailable.value ? unavailableReason(unavailable.value) : ''))
const whyId = computed(() => `chat-ol-why-${props.mode}`)
/** M1-47's unavailable state: Latest's tooltip says why no headings come. */
const hasTip = (group: OutlineGroup) => !group.topic && reason.value !== ''
/** Latest sticks to the column's top while it is the only group, the newest prompt last below it (JF-232). */
const sticks = (group: OutlineGroup) => !group.topic && !hasTopics.value
const closed = computed(() => new Set(props.folded))
const isOpen = (key: string) => !closed.value.has(key)
const canFold = (group: OutlineGroup) => group.prompts.length > 0

interface Row { key: string, group: OutlineGroup, prompt?: OutlinePrompt, parent: string | null, pos: number, size: number }
const rows = computed<Row[]>(() => {
  const out: Row[] = []
  const list = groups.value
  list.forEach((group, i) => {
    out.push({ key: group.key, group, parent: null, pos: i + 1, size: list.length })
    if (!isOpen(group.key)) return
    group.prompts.forEach((prompt, j) => out.push({ key: `p-${prompt.id}`, group, prompt, parent: group.key, pos: j + 1, size: group.prompts.length }))
  })
  return out
})
const idFor = (key: string) => `chat-ol-${props.mode}-${key}`
const describedBy = (prompt: OutlinePrompt) => `chat-ol-pd-${props.mode}-${prompt.id}`
const currentKey = computed(() => currentGroupKey(groups.value, props.currentGroup, props.currentId))
const isCurrentGroup = (group: OutlineGroup) => currentKey.value === group.key
const isCurrent = (r: Row) => r.prompt != null && r.prompt.id === props.currentId && isCurrentGroup(r.group)

function previewText(prompt: OutlinePrompt): string {
  const files = prompt.attachments.length
    ? `${attachmentsLabel(prompt.attachments.length)}: ${prompt.attachments.join(', ')}`
    : ''
  return [prompt.text, files].filter(Boolean).join('\n\n')
}
// A part that ends a sentence already takes no period of its own, which would read "the renewal.. Fri".
function sentences(parts: string[]): string {
  return parts.filter(Boolean).reduce((out, part) => {
    if (!out) return part
    return `${out}${/[.!?…:]$/.test(out) ? ' ' : '. '}${part}`
  }, '')
}
function description(prompt: OutlinePrompt): string {
  const words = prompt.text && prompt.text !== prompt.line ? prompt.text : ''
  const files = prompt.attachments.length ? prompt.attachments.join(', ') : ''
  return sentences([words, files, fullTime(sentAt(prompt), zone.value), queuedUntil(prompt, zone.value)])
}

const active = ref<string>(LATEST_KEY)
const tabKey = computed(() => {
  const list = rows.value
  if (list.some(r => r.key === active.value)) return active.value
  // A prompt in a folded group hands the tab stop to its group's row.
  const holder = groups.value.find(g => g.prompts.some(p => `p-${p.id}` === active.value))
  return holder?.key ?? list[0]?.key ?? LATEST_KEY
})
const focused = ref<string | null>(null)

// The preview that shows: the hovered row's, else the focused row's, as the mockup's hovered ?? focused, so a focused
// row's preview comes back once the pointer leaves another row. reka opens one on hover, keeps it while the pointer
// crosses onto it, and closes it on a press, on Escape and on any scroll around its row. Focus lands on the li, outside
// reka's trigger, so focus opens one here, and only blur, Escape or a press close it: arrowing down the list scrolls
// the column. As reka's ignoreNonKeyboardFocus does, only a focus the browser marks :focus-visible opens one: Chromium
// gives a clicked row its focus back when the window regains focus.
const hovered = ref<string | null>(null)
const focusTip = ref<string | null>(null)
const tipKey = computed(() => hovered.value ?? focusTip.value)
function onTipOpen(key: string, open: boolean) {
  if (open) hovered.value = key
  else if (hovered.value === key) hovered.value = null
}
function hideTip() {
  hovered.value = null
  focusTip.value = null
}
// A press focuses its row too, and a tap or a click jumps: neither opens the preview (F19). A tap focuses its row only
// after its pointerup, so a press lasts until its click, or until a cancelled touch or a key ends it.
let pressing = false
const PRESS_ENDS = ['click', 'pointercancel', 'keydown']
function onPress() {
  pressing = true
  const end = () => {
    pressing = false
    for (const type of PRESS_ENDS) window.removeEventListener(type, end, true)
  }
  for (const type of PRESS_ENDS) window.addEventListener(type, end, true)
  hideTip()
}

// The tab stop follows the prompt in view while the reader is elsewhere, so Tab lands where they are reading, and the
// outline's own column scrolls to keep that line in sight. Focus leaving the tree catches it up with a jump made from it.
function followView() {
  active.value = props.currentId == null ? (rows.value[0]?.key ?? LATEST_KEY) : `p-${props.currentId}`
  void nextTick(() => keepInView(tabKey.value))
}
watch(() => props.currentId, (id) => {
  if (!focused.value) followView()
  // A sticky Latest stays in sight at the top, so the column can follow a jump made from it without hiding the focus.
  else if (focused.value === LATEST_KEY && !hasTopics.value && id != null) void nextTick(() => keepInView(`p-${id}`))
}, { immediate: true })

// Latest's marks each add a line above its prompts, which would push the newest one under the column's bottom edge.
watch([() => props.running, () => props.outline?.summarizing ?? false, unavailable], () => {
  if (!focused.value) followView()
}, { flush: 'post' })

function keepInView(key: string) {
  const box = scroller.value
  const item = document.getElementById(idFor(key))
  if (!box || !item) return
  const outer = box.getBoundingClientRect()
  // A sticky Latest covers the column's top, so a prompt is in sight only below it.
  const head = key !== LATEST_KEY && !hasTopics.value ? document.getElementById(idFor(LATEST_KEY)) : null
  const ceiling = head?.getBoundingClientRect().bottom ?? outer.top
  const rect = item.getBoundingClientRect()
  const bottom = rect.bottom
  let top = rect.top
  // A prompt brings its group's heading into sight with it where both fit, so the column never cuts that heading. The
  // heading goes flush to the top: the margin a prompt keeps would show a sliver of the row above it.
  const parent = hasTopics.value ? rows.value.find(r => r.key === key)?.parent : null
  const heading = parent ? document.getElementById(idFor(parent))?.getBoundingClientRect().top : undefined
  const along = heading != null && heading < top && bottom - heading + 4 <= outer.bottom - ceiling
  if (along) top = heading
  if (top < ceiling) box.scrollTop -= ceiling - top + (along ? 0 : 4)
  else if (bottom > outer.bottom) box.scrollTop += bottom - outer.bottom + 4
}

// F17. A drawer on a phone leaves no room beside it: below the row. Docked, the outline runs the page's full height
// beside the composer, so a row below the overlay host's bottom edge previews above itself, inside the outline's own
// width: to its right the preview would sit on the composer, since limitShift keeps it level with the row. Every other
// row previews to its right, inside the host.
interface Placement { side: 'top' | 'right' | 'bottom', boundary: HTMLElement | undefined, maxWidth?: string }
const placement = ref<Placement>({ side: 'right', boundary: undefined })
function place() {
  const host = shell?.host.value ?? undefined
  if (shell && shell.width.value < OVERLAY_ONLY_BELOW) {
    placement.value = { side: 'bottom', boundary: host }
    return
  }
  const row = tipKey.value ? document.getElementById(idFor(tipKey.value))?.firstElementChild : null
  const hostBottom = host?.getBoundingClientRect().bottom ?? innerHeight
  if (props.mode === 'docked' && row && root.value && row.getBoundingClientRect().bottom > hostBottom - 8) {
    placement.value = { side: 'top', boundary: root.value, maxWidth: `${root.value.clientWidth - 16}px` }
    return
  }
  placement.value = { side: 'right', boundary: host }
}
watch(tipKey, place, { immediate: true, flush: 'post' })

function focusKey(key: string) {
  active.value = key
  void nextTick(() => document.getElementById(idFor(key))?.focus())
}
function onFocus(key: string, e: FocusEvent) {
  focused.value = key
  active.value = key
  if (pressing || !(e.target as HTMLElement).matches(':focus-visible')) return
  const row = rows.value.find(r => r.key === key)
  if (!row || (!row.prompt && !hasTip(row.group))) return
  // Focus moved after a hover, so the reader follows the focus, not the pointer resting elsewhere.
  hovered.value = null
  focusTip.value = key
}
// Vue moves a row whose place changed by taking it out of the document, which drops its focus: a summary ending puts a
// new topic ahead of a focused Latest. The focus goes back to that row, else to the group it was in, else the last one.
let moved: string | null = null
let movedGroup: string | null = null
watch(rows, (_, before) => {
  const key = focused.value
  const held = key != null && document.activeElement === document.getElementById(idFor(key))
  moved = held ? key : null
  movedGroup = held ? (before?.find(r => r.key === key)?.group.key ?? null) : null
}, { flush: 'pre' })
watch(rows, (list) => {
  const key = moved
  moved = null
  if (!key || (document.activeElement && document.activeElement !== document.body)) return
  const to = [key, movedGroup, groups.value.at(-1)?.key].find(k => k != null && list.some(r => r.key === k))
  if (to) focusKey(to)
}, { flush: 'post' })

function onBlur(key: string) {
  focused.value = null
  if (focusTip.value === key) focusTip.value = null
  // A press on another row focuses it next, and a row Vue moves gets its focus back. Following the view in between
  // scrolled the pressed row from under the pointer, so its release landed on another row and the press did nothing.
  if (pressing || moved === key) return
  followView()
}

function activate(row: Row) {
  active.value = row.key
  if (row.prompt) emit('jump', row.prompt)
  else emit('heading', row.key)
}

function onKey(e: KeyboardEvent) {
  // Alt+← is the browser's Back, and no key here takes a modifier.
  if (e.altKey || e.ctrlKey || e.metaKey || e.shiftKey) return
  const list = rows.value
  const i = list.findIndex(r => r.key === tabKey.value)
  const cur = list[i]
  if (!cur) return
  const focusAt = (j: number) => {
    const r = list[j]
    if (r) focusKey(r.key)
  }
  switch (e.key) {
    case 'ArrowDown':
      focusAt(i + 1)
      break
    case 'ArrowUp':
      focusAt(i - 1)
      break
    case 'Home':
      focusAt(0)
      break
    case 'End':
      focusAt(list.length - 1)
      break
    case 'ArrowRight':
      if (cur.prompt || !canFold(cur.group)) break
      if (isOpen(cur.key)) focusAt(i + 1)
      else emit('fold', cur.key, false)
      break
    case 'ArrowLeft':
      if (cur.parent) focusKey(cur.parent)
      else if (canFold(cur.group) && isOpen(cur.key)) emit('fold', cur.key, true)
      break
    case 'Enter':
    case ' ':
      activate(cur)
      break
    case 'Escape':
      // Only while a preview shows: otherwise Escape is the overlay's, which closes it.
      if (tipKey.value) {
        hideTip()
        e.stopPropagation()
      }
      return
    default:
      return
  }
  e.preventDefault()
}

// The row ring sits on the row, not the treeitem, so a prompt's ring and a heading's are drawn alike.
const itemClass = 'group/ti outline-none [&:focus-visible>div]:outline-2 [&:focus-visible>div]:-outline-offset-2 [&:focus-visible>div]:outline-fg-strong'
const rowBase = 'relative flex items-start rounded-md pr-1.5 cursor-pointer'
const edgeLink = 'shrink-0 mx-2 flex items-center h-7 pl-6 pr-2 rounded-md text-xs font-medium text-fg-muted hover:text-fg-strong hover:bg-muted focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong'
</script>

<template>
  <div
    ref="root"
    data-testid="chat-outline"
    class="flex flex-col min-h-0 h-full [--ol-bg:var(--surface)] data-[mode=overlay]:[--ol-bg:var(--surface-elevated)]"
    :data-mode="mode"
  >
    <!-- M1-41: pinned above the tree, its arrow on the spine's axis. -->
    <a
      href="#chat-transcript"
      data-testid="chat-outline-beginning"
      :class="[edgeLink, 'mt-2']"
      @click.prevent="emit('start')"
    >
      <ArrowUpIcon
        class="w-4 h-3.5"
        aria-hidden="true"
      />
      <span class="ml-1">Beginning</span>
    </a>

    <div
      ref="scroller"
      class="relative flex-1 min-h-0 overflow-y-auto overscroll-contain px-2 py-1"
      @scroll.passive="tipKey && place()"
    >
      <!-- M1-48: a still skeleton, no shimmer. -->
      <div
        v-if="loading"
        data-testid="chat-outline-loading"
        aria-busy="true"
        class="relative"
      >
        <p class="sr-only">
          Loading the outline…
        </p>
        <span
          aria-hidden="true"
          class="absolute left-8 top-3.5 bottom-3.5 w-px -translate-x-1/2 bg-neutral-200 dark:bg-neutral-700/60"
        />
        <div
          v-for="n in 3"
          :key="n"
          aria-hidden="true"
        >
          <div class="flex items-center h-7 pl-6">
            <span class="w-4 flex justify-center"><span class="w-2.5 h-2.5 rounded-full bg-neutral-200 dark:bg-neutral-700" /></span>
            <span
              class="ml-1 h-3 rounded bg-neutral-200 dark:bg-neutral-700"
              :style="{ width: ['62%', '48%', '70%'][n - 1] }"
            />
            <span class="ml-auto mr-1.5 h-2.5 w-8 rounded bg-neutral-200 dark:bg-neutral-700/70" />
          </div>
          <div
            v-for="m in 2"
            :key="m"
            class="flex items-center h-6 pl-11"
          >
            <span
              class="h-2.5 rounded bg-neutral-100 dark:bg-neutral-700/60"
              :style="{ width: m === 1 ? '58%' : '44%' }"
            />
            <span class="ml-auto mr-1.5 h-2.5 w-10 rounded bg-neutral-100 dark:bg-neutral-700/50" />
          </div>
        </div>
      </div>

      <!-- A flat tree: every treeitem holds only its own row and levels come from aria-level, so each item's name is its
           visible text (WCAG 2.5.3), never its children's. -->
      <!-- reka closes a hovered tooltip whose pointer is over another row's trigger, which the tooltip or the way to it
           covers, so the pointer could not reach it (WCAG 1.4.13): while one is hovered, the other rows' triggers take no
           pointer, and the row under it still takes a click. -->
      <!-- eslint-disable-next-line vuejs-accessibility/interactive-supports-focus -- APG roving tabindex: the items take focus, not the tree -->
      <ul
        v-else
        role="tree"
        aria-label="Topics and prompts"
        class="relative [&[data-hover-tip]_[data-grace-area-trigger][data-state=closed]]:pointer-events-none"
        :data-hover-tip="hovered != null ? '' : undefined"
        @keydown="onKey"
      >
        <!-- M1-42: decorative; the tree roles and the indent carry the structure. -->
        <span
          aria-hidden="true"
          class="absolute left-8 top-3.5 bottom-3 w-px -translate-x-1/2 bg-neutral-300 dark:bg-neutral-700"
        />
        <template
          v-for="r in rows"
          :key="r.key"
        >
          <!-- M1-44 a topic, M1-47 Latest. An open group is an expanded parent; one with no prompt left has nothing to
               fold, so no chevron, and the spacer keeps its node on the spine. Latest alone sticks to the column's top,
               which follows the newest prompt, so M1-49's running mark and the tint stay in sight; its shadow fills the
               column's 4 px top padding above it. -->
          <!-- Selected is the prompt in view, which a group holds but never is. -->
          <!-- eslint-disable-next-line vuejs-accessibility/click-events-have-key-events, vuejs-accessibility/interactive-supports-focus -- the tree's keydown handles every item's keys; :tabindex roves -->
          <li
            v-if="!r.prompt"
            :id="idFor(r.key)"
            :data-testid="r.group.topic ? 'chat-outline-topic' : 'chat-outline-latest'"
            :data-topic-id="r.group.topic?.id"
            role="treeitem"
            aria-level="1"
            :aria-posinset="r.pos"
            :aria-setsize="r.size"
            :aria-expanded="canFold(r.group) ? String(isOpen(r.key)) : undefined"
            aria-selected="false"
            :aria-current="isCurrentGroup(r.group) ? 'location' : undefined"
            :aria-describedby="hasTip(r.group) ? whyId : undefined"
            :tabindex="tabKey === r.key ? 0 : -1"
            :class="[itemClass, sticks(r.group) ? 'sticky top-0 z-[1] bg-(--ol-bg) shadow-[0_-4px_0_var(--ol-bg)]' : '']"
            @focus="onFocus(r.key, $event)"
            @blur="onBlur(r.key)"
            @pointerdown="onPress"
            @click="activate(r)"
          >
            <TooltipRoot
              :open="hasTip(r.group) && tipKey === r.key"
              :delay-duration="100"
              @update:open="(open: boolean) => hasTip(r.group) && onTipOpen(r.key, open)"
            >
              <TooltipTrigger as-child>
                <div :class="[rowBase, 'min-h-7 py-1', isCurrentGroup(r.group) ? 'bg-emerald-500/10 dark:bg-emerald-500/[0.08]' : 'hover:bg-muted']">
                  <!-- M1-46: a 24 px pointer target, not a control of its own; the keyboard folds with ← and →. -->
                  <span
                    v-if="canFold(r.group)"
                    data-testid="chat-outline-chevron"
                    aria-hidden="true"
                    class="w-6 h-6 -my-0.5 shrink-0 inline-flex items-center justify-center rounded text-fg-muted hover:text-fg-strong"
                    @click.stop="emit('fold', r.key, isOpen(r.key))"
                  >
                    <ChevronDownIcon
                      class="w-3 h-3 transition-transform motion-reduce:transition-none"
                      :class="isOpen(r.key) ? '' : '-rotate-90'"
                    />
                  </span>
                  <span
                    v-else
                    aria-hidden="true"
                    class="w-6 shrink-0"
                  />
                  <!-- M1-43 -->
                  <span
                    aria-hidden="true"
                    class="w-4 h-5 shrink-0 flex items-center justify-center"
                  >
                    <span
                      v-if="r.group.topic"
                      data-testid="chat-outline-topic-node"
                      class="w-2.5 h-2.5 rounded-full border-2"
                      :class="isCurrentGroup(r.group)
                        ? 'bg-emerald-600 border-emerald-600 dark:bg-emerald-500 dark:border-emerald-500 ring-[3px] ring-emerald-600/25 dark:ring-emerald-500/30'
                        : 'bg-(--ol-bg) border-neutral-400 dark:border-neutral-500'"
                    />
                    <ChatOutlineLatestNode
                      v-else
                      :current="isCurrentGroup(r.group)"
                    />
                  </span>
                  <span class="ml-1 flex-1 min-w-0">
                    <!-- Wrapped to every line it needs: a two-line clamp hid a heading's last words under WCAG 1.4.12's
                         text spacing, and nothing else shows them. A topic's is a block, so its own 20 px leading
                         spaces its lines, not the row's 24 px; Latest's one word stays inline on that 24 px line, as
                         M1-47's does. M1-49's running dot ends it, still under reduced motion, where the words carry
                         it. -->
                    <span
                      data-testid="chat-outline-heading"
                      class="text-[13px] leading-5 font-medium break-words"
                      :class="[r.group.topic ? 'block' : '', isCurrentGroup(r.group) ? 'text-emerald-700 dark:text-emerald-400' : 'text-fg-strong']"
                    >{{ r.group.heading }}<span
                      v-if="!r.group.topic && running"
                      aria-hidden="true"
                      class="ml-1.5 inline-block align-middle w-1.5 h-1.5 -mt-0.5 rounded-full bg-info motion-safe:animate-pulse"
                    /></span>
                    <!-- On the tinted row the meta line steps up to fg-primary: fg-muted measured 4.27:1 on the dark tint. -->
                    <span
                      :data-testid="r.group.topic ? 'chat-outline-topic-meta' : 'chat-outline-latest-meta'"
                      class="block text-xs leading-4 tabular-nums"
                      :class="isCurrentGroup(r.group) ? 'text-fg-primary' : 'text-fg-muted'"
                    ><template v-if="hasTip(r.group)"><InformationCircleIcon
                      aria-hidden="true"
                      class="inline-block w-3.5 h-3.5 -mt-0.5 mr-0.5"
                    />No headings · </template><span
                      v-if="dayOf(r.group)"
                      class="whitespace-nowrap"
                    >{{ dayOf(r.group) }} · </span><span
                      v-if="hasRows(r.group)"
                      class="whitespace-nowrap"
                    ><span class="sr-only">rows </span>{{ r.group.from }}<span aria-hidden="true">–</span><span class="sr-only"> to </span>{{ r.group.to }}</span></span>
                    <!-- M1-50 -->
                    <span
                      v-if="!r.group.topic && outline?.summarizing"
                      data-testid="chat-outline-summarizing"
                      class="block text-xs italic"
                      :class="isCurrentGroup(r.group) ? 'text-fg-primary' : 'text-fg-muted'"
                    >Summarizing…</span>
                    <span
                      v-if="!r.group.topic && running"
                      class="block text-xs"
                      :class="isCurrentGroup(r.group) ? 'text-fg-primary' : 'text-fg-muted'"
                    >Reply in progress</span>
                  </span>
                </div>
              </TooltipTrigger>
              <TooltipPortal>
                <TooltipContent
                  data-testid="chat-outline-why"
                  :side="placement.side"
                  :collision-boundary="placement.boundary"
                  align="start"
                  :side-offset="6"
                  :collision-padding="8"
                  :style="{ maxWidth: placement.maxWidth }"
                  class="z-50 w-64 rounded-md px-3 py-2 bg-muted border border-input text-xs leading-5 text-fg-primary shadow-xl"
                >
                  {{ reason }}
                </TooltipContent>
              </TooltipPortal>
            </TooltipRoot>
            <!-- A sticky Latest's fill hides the tree's spine, which M1-42 runs on down from its node under the tint. -->
            <span
              v-if="sticks(r.group) && isOpen(r.key) && r.group.prompts.length"
              aria-hidden="true"
              class="absolute left-8 top-3.5 bottom-0 w-px -translate-x-1/2 bg-neutral-300 dark:bg-neutral-700"
            />
          </li>

          <!-- M1-45 -->
          <!-- eslint-disable-next-line vuejs-accessibility/click-events-have-key-events, vuejs-accessibility/interactive-supports-focus -- the tree's keydown handles every item's keys; :tabindex roves -->
          <li
            v-else
            :id="idFor(r.key)"
            data-testid="chat-outline-prompt"
            :data-prompt-id="r.prompt.id"
            role="treeitem"
            aria-level="2"
            :aria-posinset="r.pos"
            :aria-setsize="r.size"
            :aria-selected="isCurrent(r)"
            :aria-current="isCurrent(r) ? 'location' : undefined"
            :aria-describedby="describedBy(r.prompt)"
            :tabindex="tabKey === r.key ? 0 : -1"
            :class="itemClass"
            @focus="onFocus(r.key, $event)"
            @blur="onBlur(r.key)"
            @pointerdown="onPress"
            @click="activate(r)"
          >
            <TooltipRoot
              :open="tipKey === r.key"
              :delay-duration="100"
              @update:open="(open: boolean) => onTipOpen(r.key, open)"
            >
              <TooltipTrigger as-child>
                <div :class="[rowBase, 'h-6 items-center hover:bg-muted pointer-coarse:h-auto pointer-coarse:min-h-8 pointer-coarse:py-1 pointer-coarse:items-start']">
                  <span class="w-6 shrink-0" />
                  <span
                    aria-hidden="true"
                    class="relative w-4 h-6 shrink-0"
                  >
                    <span
                      class="absolute left-2 top-1/2 -translate-y-1/2 w-2"
                      :class="isCurrent(r) ? 'h-0.5 bg-emerald-600 dark:bg-emerald-500 rounded-full' : 'h-px bg-neutral-300 dark:bg-neutral-700'"
                    />
                  </span>
                  <!-- On a coarse pointer a tap jumps and opens no preview: the line wraps to two lines and the time
                       carries its day, which the meta line otherwise states once (F19). -->
                  <span
                    data-testid="chat-outline-prompt-line"
                    class="ml-1 flex-1 min-w-0 truncate text-xs pointer-coarse:whitespace-normal pointer-coarse:line-clamp-2 pointer-coarse:leading-4"
                    :class="isCurrent(r) ? 'text-fg-strong font-medium' : 'text-fg-muted'"
                  ><PaperClipIcon
                    v-if="!r.prompt.line"
                    aria-hidden="true"
                    class="inline w-3 h-3 -mt-0.5 mr-0.5"
                  />{{ promptLine(r.prompt) }}</span>
                  <time
                    data-testid="chat-outline-prompt-time"
                    :datetime="isoWithOffset(sentAt(r.prompt))"
                    class="ml-2 shrink-0 text-xs tabular-nums pointer-coarse:leading-4"
                    :class="isCurrent(r) ? 'text-fg-primary' : 'text-fg-muted'"
                  ><span class="pointer-coarse:hidden">{{ promptTime(sentAt(r.prompt), groupStart(r.group), zone, now) }}</span><span class="hidden pointer-coarse:inline">{{ dayClock(sentAt(r.prompt), zone, now) }}</span></time>
                </div>
              </TooltipTrigger>
              <TooltipPortal>
                <TooltipContent
                  data-testid="chat-outline-preview"
                  :side="placement.side"
                  :collision-boundary="placement.boundary"
                  align="start"
                  :side-offset="6"
                  :collision-padding="8"
                  :style="{ maxWidth: placement.maxWidth }"
                  :data-side-rule="placement.side"
                  class="z-50 w-72 rounded-md px-3 py-2 bg-muted border border-input shadow-xl"
                >
                  <p class="text-xs leading-5 text-fg-strong line-clamp-6 whitespace-pre-wrap break-words">
                    {{ previewText(r.prompt) }}
                  </p>
                  <p class="mt-1 text-xs tabular-nums text-fg-muted">
                    {{ fullTime(sentAt(r.prompt), zone) }} · row {{ r.prompt.row }}
                  </p>
                  <p
                    v-if="queuedUntil(r.prompt, zone)"
                    class="text-xs tabular-nums text-fg-muted"
                  >
                    {{ queuedUntil(r.prompt, zone) }}
                  </p>
                </TooltipContent>
              </TooltipPortal>
            </TooltipRoot>
          </li>
        </template>
      </ul>
      <div hidden>
        <span
          v-for="prompt in prompts"
          :id="describedBy(prompt)"
          :key="prompt.id"
        >{{ description(prompt) }}</span>
        <span
          v-if="reason"
          :id="whyId"
        >{{ reason }}</span>
      </div>
    </div>

    <!-- M1-51 -->
    <a
      href="#chat-transcript"
      data-testid="chat-outline-end"
      :class="[edgeLink, 'mb-2']"
      @click.prevent="emit('end')"
    >
      <ArrowDownIcon
        class="w-4 h-3.5"
        aria-hidden="true"
      />
      <span class="ml-1">End</span>
    </a>
  </div>
</template>
