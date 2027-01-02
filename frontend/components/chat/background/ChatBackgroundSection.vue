<script setup lang="ts">
// The Activity rail's "Running work" section (JF-207, M1-53..M1-58 and M1-73): the conversation's subagent runs, coding
// runs, scrape jobs and task runs, each with its status, elapsed time and Stop, whether the chat waits for it
// (JF-1847), and whether a coding run thinks or has gone quiet (JF-1851). An ended row moves under "Just ended" with its outcome, and leaves once it has been in view for ten
// seconds with the pointer and focus outside the section, so a failure is never pulled from under the operator nor
// gone before they saw it (D48, F5). The transcript's own cards stay the record.
import { computed, onBeforeUnmount, onMounted, ref, watch, type Component } from 'vue'
import {
  ChevronDownIcon,
  ClipboardDocumentCheckIcon,
  CommandLineIcon,
  CpuChipIcon,
  GlobeAltIcon,
  UsersIcon,
} from '@heroicons/vue/24/outline'
import { CheckCircleIcon, ClockIcon, ExclamationTriangleIcon, StopCircleIcon, StopIcon, XCircleIcon } from '@heroicons/vue/16/solid'
import ChatRailSection from '~/components/chat/shell/ChatRailSection.vue'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import ChatBackgroundDetail from '~/components/chat/background/ChatBackgroundDetail.vue'
import ChatBackgroundName from '~/components/chat/background/ChatBackgroundName.vue'
import {
  formatElapsed,
  KIND_WORD,
  openCountsUnderTitle,
  QUIET_SHOWN_MS,
  type BackgroundKind,
  type BackgroundRow,
  type BackgroundStatus,
  type ChatBackgroundWork,
} from '~/composables/useChatBackgroundWork'
import { SUBAGENT_STATUS_TEXT } from '~/utils/subagent-status'

const props = defineProps<{
  work: ChatBackgroundWork
  conversationId: number
}>()

const KIND_ICON: Record<BackgroundKind, Component> = {
  SUBAGENT: UsersIcon,
  CODING: CommandLineIcon,
  SCRAPE: GlobeAltIcon,
  TASK: ClipboardDocumentCheckIcon,
}

// The shared status palette (utils/subagent-status.ts), so an ended run reads as it does on the Subagents page.
const OUTCOME: Partial<Record<BackgroundStatus, { icon: Component, word: string, tone: string }>> = {
  COMPLETED: { icon: CheckCircleIcon, word: 'Completed', tone: SUBAGENT_STATUS_TEXT.COMPLETED },
  TIMED_OUT: { icon: ClockIcon, word: 'Timed out', tone: SUBAGENT_STATUS_TEXT.TIMEOUT },
  FAILED: { icon: XCircleIcon, word: 'Failed', tone: SUBAGENT_STATUS_TEXT.FAILED },
  STOPPED: { icon: StopCircleIcon, word: 'Stopped', tone: SUBAGENT_STATUS_TEXT.KILLED },
}

const running = computed(() => props.work.running.value)
const ended = computed(() => props.work.ended.value)

const count = computed(() => {
  const parts = openCountsUnderTitle(running.value)
  if (ended.value.length) parts.push(`${ended.value.length} just ended`)
  return parts.join(' · ')
})
// The 288 px rail keeps the title whole (F26): it names only the first way open work stands, as each row says its own
// Waiting or Paused, and says "ended".
const countShort = computed(() => {
  const parts = openCountsUnderTitle(running.value).slice(0, 1)
  if (ended.value.length) parts.push(`${ended.value.length} ended`)
  const short = parts.join(' · ')
  return short === count.value ? undefined : short
})

const statusWord = (row: BackgroundRow) => {
  if (props.work.isStopping(row)) return 'Stopping…'
  if (row.status === 'WAITING') return 'Waiting'
  if (row.status === 'PAUSED') return 'Paused'
  return row.thinking && !isQuiet(row) ? 'Thinking' : 'Running'
}
const isQuiet = (row: BackgroundRow) => (props.work.quietMs(row) ?? 0) >= QUIET_SHOWN_MS
const statusTone = (row: BackgroundRow) => {
  if (row.status === 'WAITING' && !props.work.isStopping(row)) return 'text-fg-muted'
  if (row.status === 'PAUSED' && !props.work.isStopping(row)) return 'text-warning'
  return 'text-blue-700 dark:text-blue-300'
}
const spins = (row: BackgroundRow) => row.status === 'RUNNING' || props.work.isStopping(row)

// A subagent run that wrote into this conversation itself already shows in its transcript.
const expandable = (row: BackgroundRow) => row.kind === 'CODING'
  || (row.kind === 'SUBAGENT' && row.childConversationId != null && row.childConversationId !== props.conversationId)
const expanded = ref(new Set<string>())
function toggleRow(row: BackgroundRow) {
  const next = new Set(expanded.value)
  if (!next.delete(row.key)) next.add(row.key)
  expanded.value = next
}
const detailId = (row: BackgroundRow) => `chat-background-detail-${row.key.replace('#', '-')}`
const rowWhat = (row: BackgroundRow) => (row.kind === 'CODING' ? 'steps' : 'transcript')
const toggleTip = (row: BackgroundRow) => `${expanded.value.has(row.key) ? 'Hide' : 'Show'} ${rowWhat(row)}`
const toggleLabel = (row: BackgroundRow) => `${toggleTip(row)} of ${row.name}`
// An expanded row's lines keep its Stop out of a tip's reach, and past that Stop the tip would lie on Open full run.
function stopAbove(toggle: Element) {
  const above = toggle.closest('li')?.previousElementSibling
  return above?.querySelector('[data-testid="chat-background-detail"]') ? null : above?.querySelector('[data-testid="chat-background-stop"]')
}

// ---- the ten seconds an ended row shows ----

const sectionRef = ref<InstanceType<typeof ChatRailSection> | null>(null)
const sectionEl = () => (sectionRef.value?.$el as HTMLElement | undefined) ?? null
const pointerIn = ref(false)
const focusIn = ref(false)
const held = computed(() => pointerIn.value || focusIn.value)

function onFocusOut(e: FocusEvent) {
  const next = e.relatedTarget as Node | null
  focusIn.value = !!next && !!sectionEl()?.contains(next)
}

const inView = ref(new Set<string>())
const endedEls = new Map<string, Element>()
let observer: IntersectionObserver | null = null
onMounted(() => {
  if (typeof IntersectionObserver === 'undefined') return
  observer = new IntersectionObserver((entries) => {
    const next = new Set(inView.value)
    for (const entry of entries) {
      const key = (entry.target as HTMLElement).dataset.key
      if (!key) continue
      if (entry.isIntersecting) next.add(key)
      else next.delete(key)
    }
    inView.value = next
  }, { threshold: 0.5 })
  for (const el of endedEls.values()) observer.observe(el)
})
onBeforeUnmount(() => observer?.disconnect())

function trackEnded(key: string, el: unknown) {
  const before = endedEls.get(key)
  if (el === before) return
  if (before) {
    observer?.unobserve(before)
    endedEls.delete(key)
  }
  if (!(el instanceof Element)) {
    if (inView.value.has(key)) {
      const next = new Set(inView.value)
      next.delete(key)
      inView.value = next
    }
    return
  }
  endedEls.set(key, el)
  if (observer) observer.observe(el)
  // Without an observer to ask, a row that renders counts as seen.
  else if (typeof IntersectionObserver === 'undefined') inView.value = new Set([...inView.value, key])
}

// A tick with the tab hidden, or one the browser held back while it slept, is no time anyone saw the row.
const MAX_TICK_MS = 1500
watch(() => props.work.now.value, (now, before) => {
  const delta = now - before
  if (held.value || delta <= 0 || document.hidden) return
  for (const row of ended.value) {
    if (inView.value.has(row.key)) props.work.seen(row, Math.min(delta, MAX_TICK_MS))
  }
})

// ---- Stop ----

// A row's Stop goes once pressed, and a row leaves the list once its work ends: focus that was on either goes to the
// section's disclosure rather than to <body> (WCAG 2.4.3). Read before the render, while the row is still there to
// hold it, since a browser may or may not report the focus leaving a removed element.
const rowsShape = () => [running.value.map(r => `${r.key}:${props.work.isStopping(r)}`).join(), ended.value.map(r => r.key).join()].join('|')
let hadFocus = false
// The row whose pressed Stop sent focus to the disclosure: a refused Stop comes back, and focus with it, unless the
// operator moved it meanwhile.
let stopHadFocus: string | null = null
let parkedFor: string | null = null
watch(rowsShape, () => {
  const active = document.activeElement
  hadFocus = !!sectionEl()?.contains(active)
  stopHadFocus = active?.matches('[data-testid="chat-background-stop"]')
    ? active.closest<HTMLElement>('li[data-key]')?.dataset.key ?? null
    : null
}, { flush: 'pre' })
const disclosure = () => sectionEl()?.querySelector<HTMLElement>('h3 button') ?? null
watch(rowsShape, () => {
  const active = document.activeElement
  if (hadFocus && (!active || active === document.body)) {
    disclosure()?.focus()
    parkedFor = stopHadFocus
    return
  }
  const parked = parkedFor ? running.value.find(r => r.key === parkedFor) : undefined
  if (!parked || active !== disclosure()) {
    parkedFor = null
    return
  }
  if (props.work.isStopping(parked)) return
  parkedFor = null
  stopButton(parked)?.focus()
}, { flush: 'post' })
// A coding run's confirmation (D47) holds focus while Kill run takes the row's Stop away, so it is told where to
// put focus back: the Stop when canceled, the disclosure once the kill went.
function stopButton(row: BackgroundRow) {
  return sectionEl()?.querySelector<HTMLElement>(`[data-testid="chat-background-row-${row.key}"] [data-testid="chat-background-stop"]`) ?? null
}
const stop = (row: BackgroundRow) => props.work.stop(row, () => stopButton(row) ?? disclosure())

const ROW_BTN = 'inline-flex items-center justify-center w-6 h-6 shrink-0 rounded-md text-fg-muted hover:text-fg-strong hover:bg-muted focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong'
// Beside the Stop above (stopAbove) the tip stands a Stop's width off its toggle, and reka closes a tip under a pointer
// crossing bare page to it, so while its tip is open the toggle reaches that far, and over its own top and corners.
const REACHES_TIP = 'relative before:absolute before:-top-2 before:bottom-0 before:right-0 before:w-16 data-[state=closed]:before:hidden'
</script>

<template>
  <ChatRailSection
    ref="sectionRef"
    name="background"
    title="Running work"
    :icon="CpuChipIcon"
    :count="count"
    :count-short="countShort"
    :arrivals="work.arrivals.value"
    :arrived-while-hidden="work.arrivedWhileHidden.value"
    @pointerenter="pointerIn = true"
    @pointerleave="pointerIn = false"
    @focusin="focusIn = true"
    @focusout="onFocusOut"
  >
    <ul
      v-if="running.length"
      aria-label="Running work"
      data-testid="chat-background-running"
      class="px-2 space-y-0.5"
    >
      <li
        v-for="row in running"
        :key="row.key"
        :data-key="row.key"
        :data-testid="`chat-background-row-${row.key}`"
        class="rounded-md px-1.5 py-1.5 hover:bg-muted/70 focus-within:bg-muted/70"
      >
        <div class="flex items-center gap-2">
          <component
            :is="KIND_ICON[row.kind]"
            class="w-4 h-4 shrink-0 text-fg-muted"
            aria-hidden="true"
          />
          <ChatBackgroundName :row="row" />
          <!-- One line beside the toggle, its foot on the toggle's: above, the tip lay on the toggle and Stop of the row
               before, and beside, a second line, which the row's name would take, reaches a Stop (JF-1296). -->
          <ChatShellTip
            v-if="expandable(row)"
            :text="toggleTip(row)"
            side="left"
            align="end"
            :pushed-onto="stopAbove"
          >
            <button
              type="button"
              data-testid="chat-background-expand"
              :aria-expanded="expanded.has(row.key)"
              :aria-controls="expanded.has(row.key) ? detailId(row) : undefined"
              :aria-label="toggleLabel(row)"
              :class="[ROW_BTN, REACHES_TIP]"
              @click="toggleRow(row)"
            >
              <ChevronDownIcon
                class="w-3.5 h-3.5 transition-transform motion-reduce:transition-none"
                :class="expanded.has(row.key) ? '' : '-rotate-90'"
                aria-hidden="true"
              />
            </button>
          </ChatShellTip>
        </div>
        <!-- Wraps: under WCAG 1.4.12's text spacing the 288 px rail had no room for Stop on this line, and cut it. -->
        <div class="mt-0.5 pl-6 flex flex-wrap items-center gap-x-1.5 gap-y-0.5 text-xs">
          <span class="text-fg-muted">{{ KIND_WORD[row.kind] }}</span>
          <span
            class="text-fg-muted"
            aria-hidden="true"
          >·</span>
          <span
            data-testid="chat-background-status"
            class="inline-flex items-center gap-1 whitespace-nowrap"
            :class="statusTone(row)"
          >
            <span
              v-if="spins(row)"
              aria-hidden="true"
              class="w-2.5 h-2.5 rounded-full border-2 border-current border-t-transparent animate-spin motion-reduce:animate-none"
            />
            {{ statusWord(row) }}
          </span>
          <span
            v-if="row.status !== 'WAITING'"
            data-testid="chat-background-elapsed"
            class="tabular-nums text-fg-muted"
            aria-hidden="true"
          >{{ formatElapsed(work.elapsedMs(row)) }}</span>
          <!-- M1-54: the same word for every kind; a coding run asks first (D47). -->
          <button
            v-if="!work.isStopping(row)"
            type="button"
            data-testid="chat-background-stop"
            :aria-label="`Stop ${row.name}`"
            class="ml-auto inline-flex items-center gap-1 h-6 px-1.5 -my-0.5 rounded-md text-xs font-medium text-red-700 dark:text-red-400
                   hover:bg-red-50 dark:hover:bg-red-400/10 focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong"
            @click="stop(row)"
          >
            <StopIcon
              class="w-3.5 h-3.5"
              aria-hidden="true"
            />
            Stop
          </button>
        </div>
        <p
          v-if="row.chatWaits"
          data-testid="chat-background-chat-waits"
          class="mt-0.5 pl-6 text-xs text-fg-primary"
        >
          Chat is waiting
        </p>
        <p
          v-if="isQuiet(row) && !work.isStopping(row)"
          data-testid="chat-background-quiet"
          class="mt-0.5 pl-6 text-xs text-fg-muted tabular-nums"
        >
          No update for {{ formatElapsed(work.quietMs(row) ?? 0) }}
        </p>
        <p
          v-if="row.status === 'PAUSED' && row.outcome"
          data-testid="chat-background-paused-reason"
          class="pl-6 text-xs text-fg-muted break-words"
        >
          {{ row.outcome }}
        </p>
        <p
          v-if="work.stopError(row)"
          data-testid="chat-background-stop-error"
          class="mt-1 pl-6 flex items-start gap-1.5 text-xs text-danger"
        >
          <ExclamationTriangleIcon
            class="mt-px w-3.5 h-3.5 shrink-0"
            aria-hidden="true"
          />
          {{ work.stopError(row) }}
        </p>
        <ChatBackgroundDetail
          v-if="expandable(row) && expanded.has(row.key)"
          :id="detailId(row)"
          :row="row"
        />
      </li>
    </ul>

    <!-- M1-73: outcome first, then the reason. -->
    <template v-if="ended.length">
      <h4
        class="mt-2 mb-0.5 px-3.5 text-xs uppercase tracking-wider font-medium text-fg-muted"
      >
        Just ended
      </h4>
      <ul
        aria-label="Work that just ended"
        data-testid="chat-background-ended"
        class="px-2 space-y-0.5"
      >
        <li
          v-for="row in ended"
          :key="row.key"
          :ref="(el: unknown) => trackEnded(row.key, el)"
          :data-key="row.key"
          :data-testid="`chat-background-row-${row.key}`"
          class="rounded-md px-1.5 py-1.5"
        >
          <div class="flex items-center gap-2">
            <component
              :is="KIND_ICON[row.kind]"
              class="w-4 h-4 shrink-0 text-fg-muted"
              aria-hidden="true"
            />
            <ChatBackgroundName
              :row="row"
              says-kind
            />
          </div>
          <p
            v-if="OUTCOME[row.status]"
            class="mt-0.5 pl-6 flex items-start gap-1 text-xs"
          >
            <component
              :is="OUTCOME[row.status]!.icon"
              class="mt-px w-3.5 h-3.5 shrink-0"
              :class="OUTCOME[row.status]!.tone"
              aria-hidden="true"
            />
            <span
              data-testid="chat-background-outcome-word"
              class="font-medium whitespace-nowrap"
              :class="OUTCOME[row.status]!.tone"
            >{{ OUTCOME[row.status]!.word }}</span>
            <span
              class="tabular-nums text-fg-muted whitespace-nowrap"
              aria-hidden="true"
            >· {{ formatElapsed(row.elapsedMs) }}</span>
          </p>
          <p
            v-if="row.outcome"
            data-testid="chat-background-outcome"
            class="pl-6 text-xs text-fg-muted break-words"
          >
            {{ row.outcome }}
          </p>
        </li>
      </ul>
    </template>

    <p
      data-testid="chat-background-view-all"
      class="px-3.5 pt-1.5 text-xs text-fg-muted"
    >
      View all:
      <NuxtLink
        :to="`/subagents?parentConversationId=${conversationId}`"
        class="inline-block py-1 -my-1 underline underline-offset-2 hover:text-fg-strong rounded-sm focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong"
      >Subagents</NuxtLink>,
      <NuxtLink
        to="/scrapes"
        class="inline-block py-1 -my-1 underline underline-offset-2 hover:text-fg-strong rounded-sm focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong"
      >Scrapes</NuxtLink>,
      <NuxtLink
        to="/tasks"
        class="inline-block py-1 -my-1 underline underline-offset-2 hover:text-fg-strong rounded-sm focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong"
      >Tasks</NuxtLink>
    </p>
  </ChatRailSection>
</template>
