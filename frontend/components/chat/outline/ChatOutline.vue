<script setup lang="ts">
// M1-40 to M1-52 (JF-232): the conversation's outline. An APG tree, flat with aria-level, one tab stop: ↑/↓, Home and
// End move, → on Latest enters its prompts, ← on a prompt goes back to Latest, Enter or Space jumps. Every prompt sits
// under Latest until topic headings come (JF-691). A prompt's preview is a reka tooltip on hover and keyboard focus, and
// its full text and time are also its accessible description.
import { computed, inject, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { ArrowDownIcon, ArrowUpIcon, PaperClipIcon } from '@heroicons/vue/24/outline'
import { TooltipContent, TooltipPortal, TooltipRoot, TooltipTrigger } from 'reka-ui'
import ChatOutlineLatestNode from '~/components/chat/outline/ChatOutlineLatestNode.vue'
import { CHAT_SHELL, OVERLAY_ONLY_BELOW } from '~/composables/useChatShell'
import type { ConversationOutline, OutlinePrompt } from '~/types/api'
import { LATEST_LABEL, attachmentsLabel, promptLine, queuedUntil, sentAt } from '~/utils/outline-prompt'
import { dayClock, dayRange, fullTime, isoWithOffset, promptTime, sameDay } from '~/utils/outline-time'

const props = withDefaults(defineProps<{
  mode?: 'docked' | 'overlay'
  outline: ConversationOutline | null
  /** Shown before its first load answered: M1-48's skeleton. */
  loading?: boolean
  /** The prompt in view, from the transcript's scroll-spy. */
  currentId?: number | null
  /** A reply streams: M1-49's mark on Latest. */
  running?: boolean
}>(), { mode: 'docked', loading: false, currentId: null, running: false })
const emit = defineEmits<{ jump: [prompt: OutlinePrompt], heading: [], start: [], end: [] }>()
const shell = inject(CHAT_SHELL, null)
const root = ref<HTMLElement | null>(null)
const scroller = ref<HTMLElement | null>(null)

const zone = computed(() => props.outline?.timezone ?? 'UTC')
const prompts = computed(() => props.outline?.prompts ?? [])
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
const groupStart = computed(() => {
  const first = prompts.value[0]
  return first ? sentAt(first) : ''
})
const latestDay = computed(() => {
  const list = prompts.value
  const first = list[0]
  const last = list.at(-1)
  return first && last ? dayRange(sentAt(first), sentAt(last), zone.value, now.value) : ''
})
const totalRows = computed(() => props.outline?.rows ?? 0)
const hasCurrent = computed(() => props.currentId != null)

interface Row { key: string, prompt?: OutlinePrompt, pos: number, size: number }
const rows = computed<Row[]>(() => [
  { key: 'latest', pos: 1, size: 1 },
  ...prompts.value.map((prompt, i) => ({ key: `p-${prompt.id}`, prompt, pos: i + 1, size: prompts.value.length })),
])
const idFor = (key: string) => `chat-ol-${props.mode}-${key}`
const describedBy = (prompt: OutlinePrompt) => `chat-ol-pd-${props.mode}-${prompt.id}`
const isCurrent = (prompt?: OutlinePrompt) => prompt != null && prompt.id === props.currentId

function previewText(prompt: OutlinePrompt): string {
  const files = prompt.attachments.length
    ? `${attachmentsLabel(prompt.attachments.length)}: ${prompt.attachments.join(', ')}`
    : ''
  return [prompt.text, files].filter(Boolean).join('\n\n')
}
// A part that ends a sentence already takes no period of its own, which would read "the renewal.. Fri".
function sentences(parts: string[]): string {
  return parts.filter(Boolean).reduce((out, part) => (out ? `${out}${/[.!?…:]$/.test(out) ? ' ' : '. '}${part}` : part), '')
}
function description(prompt: OutlinePrompt): string {
  const words = prompt.text && prompt.text !== prompt.line ? prompt.text : ''
  const files = prompt.attachments.length ? prompt.attachments.join(', ') : ''
  return sentences([words, files, fullTime(sentAt(prompt), zone.value), queuedUntil(prompt, zone.value)])
}

const active = ref('latest')
const tabKey = computed(() => rows.value.some(r => r.key === active.value) ? active.value : 'latest')
const focused = ref<string | null>(null)

// The preview that shows: the hovered row's, else the focused row's, as the mockup's hovered ?? focused, so a focused
// row's preview comes back once the pointer leaves another row. reka opens one on hover, keeps it while the pointer
// crosses onto it, and closes it on a press, on Escape and on any scroll around its row. Focus lands on the li, outside
// reka's trigger, so focus opens one here, and only blur, Escape or a press close it: arrowing down the list scrolls
// the column.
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
  active.value = props.currentId == null ? 'latest' : `p-${props.currentId}`
  void nextTick(() => keepInView(tabKey.value))
}
watch(() => props.currentId, (id) => {
  if (!focused.value) followView()
  // Latest stays in sight at the top, so the column can follow a jump made from it without hiding the focus.
  else if (focused.value === 'latest' && id != null) void nextTick(() => keepInView(`p-${id}`))
}, { immediate: true })

function keepInView(key: string) {
  const box = scroller.value
  const item = document.getElementById(idFor(key))
  if (!box || !item) return
  const outer = box.getBoundingClientRect()
  // Latest sticks to the column's top, so a prompt is in sight only below it.
  const head = key === 'latest' ? null : document.getElementById(idFor('latest'))
  const ceiling = head?.getBoundingClientRect().bottom ?? outer.top
  const { top, bottom } = item.getBoundingClientRect()
  if (top < ceiling) box.scrollTop -= ceiling - top + 4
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
function onFocus(key: string) {
  focused.value = key
  active.value = key
  if (pressing || key === 'latest') return
  // Focus moved after a hover, so the reader follows the focus, not the pointer resting elsewhere.
  hovered.value = null
  focusTip.value = key
}
function onBlur(key: string) {
  focused.value = null
  if (focusTip.value === key) focusTip.value = null
  followView()
}

function activate(row: Row) {
  active.value = row.key
  if (row.prompt) emit('jump', row.prompt)
  else emit('heading')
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
      if (!cur.prompt) focusAt(1)
      break
    case 'ArrowLeft':
      if (cur.prompt) focusKey('latest')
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

// The row ring sits on the row, not the treeitem, so a prompt's ring and Latest's are drawn alike.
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
      <!-- eslint-disable-next-line vuejs-accessibility/interactive-supports-focus -- APG roving tabindex: the items take focus, not the tree -->
      <ul
        v-else
        role="tree"
        aria-label="Topics and prompts"
        class="relative"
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
          <!-- M1-47 Latest. Its prompts follow it, so it is an expanded parent (APG gives one aria-expanded though it
               cannot fold); with nothing to fold it has no chevron, and the spacer keeps its node where a topic's sits
               beside its chevron. It sticks to the top of the column, which follows the newest prompt, so M1-49's
               running mark and the tint stay in sight; its shadow fills the column's 4 px top padding above it. -->
          <!-- eslint-disable-next-line vuejs-accessibility/click-events-have-key-events, vuejs-accessibility/interactive-supports-focus, vuejs-accessibility/role-has-required-aria-props -- the tree's keydown handles every item's keys; :tabindex roves; a navigation tree marks aria-current, not aria-selected (APG) -->
          <li
            v-if="!r.prompt"
            :id="idFor(r.key)"
            data-testid="chat-outline-latest"
            role="treeitem"
            aria-level="1"
            :aria-posinset="r.pos"
            :aria-setsize="r.size"
            :aria-expanded="prompts.length ? 'true' : undefined"
            :aria-current="hasCurrent ? 'location' : undefined"
            :tabindex="tabKey === r.key ? 0 : -1"
            :class="[itemClass, 'sticky top-0 z-[1] bg-(--ol-bg) shadow-[0_-4px_0_var(--ol-bg)]']"
            @focus="onFocus(r.key)"
            @blur="onBlur(r.key)"
            @click="activate(r)"
          >
            <!-- Its fill hides the tree's spine, which M1-42 runs on down from its node under the tint. -->
            <span
              v-if="prompts.length"
              aria-hidden="true"
              class="absolute left-8 top-3.5 bottom-0 w-px -translate-x-1/2 bg-neutral-300 dark:bg-neutral-700"
            />
            <div :class="[rowBase, 'min-h-7 py-1', hasCurrent ? 'bg-emerald-500/10 dark:bg-emerald-500/[0.08]' : 'hover:bg-muted']">
              <span
                aria-hidden="true"
                class="w-6 shrink-0"
              />
              <span
                aria-hidden="true"
                class="w-4 h-5 shrink-0 flex items-center justify-center"
              >
                <ChatOutlineLatestNode :current="hasCurrent" />
              </span>
              <span class="ml-1 flex-1 min-w-0">
                <span
                  class="text-[13px] leading-5 font-medium break-words"
                  :class="hasCurrent ? 'text-emerald-700 dark:text-emerald-400' : 'text-fg-strong'"
                >{{ LATEST_LABEL }}</span>
                <!-- M1-49: still under reduced motion, where the words carry it. -->
                <span
                  v-if="running"
                  aria-hidden="true"
                  class="ml-1.5 inline-block align-middle w-1.5 h-1.5 -mt-0.5 rounded-full bg-info motion-safe:animate-pulse"
                />
                <!-- On the tinted row the meta line steps up to fg-primary: fg-muted measured 4.27:1 on the dark tint. -->
                <span
                  data-testid="chat-outline-latest-meta"
                  class="block text-xs leading-4 tabular-nums"
                  :class="hasCurrent ? 'text-fg-primary' : 'text-fg-muted'"
                ><span
                  v-if="latestDay"
                  class="whitespace-nowrap"
                >{{ latestDay }} · </span><span
                  v-if="totalRows"
                  class="whitespace-nowrap"
                ><span class="sr-only">rows </span>1<span aria-hidden="true">–</span><span class="sr-only"> to </span>{{ totalRows }}</span></span>
                <span
                  v-if="running"
                  class="block text-xs"
                  :class="hasCurrent ? 'text-fg-primary' : 'text-fg-muted'"
                >Reply in progress</span>
              </span>
            </div>
          </li>

          <!-- M1-45 -->
          <!-- eslint-disable-next-line vuejs-accessibility/click-events-have-key-events, vuejs-accessibility/interactive-supports-focus, vuejs-accessibility/role-has-required-aria-props -- the tree's keydown handles every item's keys; :tabindex roves; a navigation tree marks aria-current, not aria-selected (APG) -->
          <li
            v-else
            :id="idFor(r.key)"
            data-testid="chat-outline-prompt"
            :data-prompt-id="r.prompt.id"
            role="treeitem"
            aria-level="2"
            :aria-posinset="r.pos"
            :aria-setsize="r.size"
            :aria-current="isCurrent(r.prompt) ? 'location' : undefined"
            :aria-describedby="describedBy(r.prompt)"
            :tabindex="tabKey === r.key ? 0 : -1"
            :class="itemClass"
            @focus="onFocus(r.key)"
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
                      :class="isCurrent(r.prompt) ? 'h-0.5 bg-emerald-600 dark:bg-emerald-500 rounded-full' : 'h-px bg-neutral-300 dark:bg-neutral-700'"
                    />
                  </span>
                  <!-- On a coarse pointer a tap jumps and opens no preview: the line wraps to two lines and the time
                       carries its day, which the meta line otherwise states once (F19). -->
                  <span
                    data-testid="chat-outline-prompt-line"
                    class="ml-1 flex-1 min-w-0 truncate text-xs pointer-coarse:whitespace-normal pointer-coarse:line-clamp-2 pointer-coarse:leading-4"
                    :class="isCurrent(r.prompt) ? 'text-fg-strong font-medium' : 'text-fg-muted'"
                  ><PaperClipIcon
                    v-if="!r.prompt.line"
                    aria-hidden="true"
                    class="inline w-3 h-3 -mt-0.5 mr-0.5"
                  />{{ promptLine(r.prompt) }}</span>
                  <time
                    data-testid="chat-outline-prompt-time"
                    :datetime="isoWithOffset(sentAt(r.prompt))"
                    class="ml-2 shrink-0 text-xs tabular-nums pointer-coarse:leading-4"
                    :class="isCurrent(r.prompt) ? 'text-fg-primary' : 'text-fg-muted'"
                  ><span class="pointer-coarse:hidden">{{ promptTime(sentAt(r.prompt), groupStart, zone, now) }}</span><span class="hidden pointer-coarse:inline">{{ dayClock(sentAt(r.prompt), zone, now) }}</span></time>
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
