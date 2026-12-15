<script setup lang="ts">
// The rail's By the way section (JF-213): the /btw thread, its own section rather than a Queue subpanel, since a side
// answer never runs in the line and the thread exists while nothing is queued. Dismiss clears it on the server, so
// every tab loses it too.
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ArrowTopRightOnSquareIcon, ChatBubbleLeftEllipsisIcon, CheckIcon, ClipboardIcon, ExclamationCircleIcon, ExclamationTriangleIcon, XMarkIcon } from '@heroicons/vue/24/outline'
import ChatBtwAnswer from '~/components/chat/panels/ChatBtwAnswer.vue'
import ChatBtwContinueButton from '~/components/chat/panels/ChatBtwContinueButton.vue'
import ChatRailSection from '~/components/chat/shell/ChatRailSection.vue'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import type { BtwEntry } from '~/composables/useChatBtw'
import { compactTime } from '~/utils/compact-time'

const props = defineProps<{
  entries: BtwEntry[]
  /** How many exchanges the thread keeps; null until the thread is read. */
  limit: number | null
  agentId: number | null
  /** The entry to bring into view, expanding the section: one the operator asked here. */
  revealKey: string | null
  arrivals: number
  /** Why no side conversation starts from the open conversation; null when one can. */
  continueRefusal: string | null
  /** The agent is a service agent, whose thread can be read and dismissed but takes no new question (JF-1168). */
  readOnly?: boolean
}>()
const emit = defineEmits<{ dismiss: [], retry: [key: string], continue: [key: string], revealed: [] }>()

const section = ref<InstanceType<typeof ChatRailSection> | null>(null)
const list = ref<HTMLElement | null>(null)

async function reveal(key: string | null) {
  if (!key) return
  section.value?.expand()
  await nextTick()
  list.value?.querySelector(`[data-entry-key="${key}"]`)?.scrollIntoView({ block: 'nearest' })
  emit('revealed')
}
// Also on mount, so an answer that arrived while the rail was out of view shows once the operator opens it.
onMounted(() => void reveal(props.revealKey))
watch(() => props.revealKey, reveal, { flush: 'post' })

const copied = ref<string | null>(null)
let copiedTimer: ReturnType<typeof setTimeout> | undefined
onBeforeUnmount(() => clearTimeout(copiedTimer))
async function copy(entry: BtwEntry) {
  try {
    await navigator.clipboard.writeText(entry.answer ?? '')
  }
  catch (e) {
    console.error('Failed to copy the side answer:', e)
    return
  }
  copied.value = entry.key
  clearTimeout(copiedTimer)
  copiedTimer = setTimeout(() => {
    copied.value = null
  }, 1200)
}

const entryEl = (key: string) => list.value?.querySelector<HTMLElement>(`[data-entry-key="${key}"]`) ?? null

// Retry leaves with the error it sits in, so its entry holds focus while the question is asked again, then hands it to
// Retry if it fails again, or to the answer's entry (WCAG 2.4.3).
let retried: { key: string, question: string } | null = null
function retry(entry: BtwEntry) {
  retried = { key: entry.key, question: entry.question }
  entryEl(entry.key)?.focus()
  emit('retry', entry.key)
}
watch(() => props.entries, (entries) => {
  if (!retried) return
  const { key, question } = retried
  const entry = entries.find(e => e.key === key)
  if (entry?.state === 'pending') return
  retried = null
  const held = entryEl(key)
  if (entry?.state === 'error') {
    if (held && document.activeElement === held) held.querySelector<HTMLElement>('[data-testid="chat-btw-retry"]')?.focus()
    return
  }
  // Focus left with the entry, unless the operator had moved it on meanwhile.
  if (document.activeElement && document.activeElement !== document.body) return
  const answered = entries.findLast(e => e.state === 'answered' && e.question === question)
  if (answered) entryEl(answered.key)?.focus()
}, { flush: 'post' })

// Continue leaves with the button it is, once the side starts: the link that takes its place takes the focus it had. An
// exchange a reread drops meanwhile, as one pushed past the thread's limit, hands it to the one now in its place. Retry
// leaves with the reason it sits beside, so its Continue holds the focus while the side starts, then hands it back to
// Retry if it fails again (2.4.3).
let continued: { key: string, index: number, retried: boolean } | null = null
// A refused exchange keeps the focus until a later read, maybe long after, drops it (F23) or shows it continued in
// another tab; that read hands the focus on as one coming mid-start would.
let refused: string | null = null
const continueEl = (key: string) => entryEl(key)?.querySelector<HTMLElement>('[data-testid="chat-btw-continue"]') ?? null
const sideLinkEl = (key: string) => entryEl(key)?.querySelector<HTMLElement>('[data-testid="chat-btw-side-link"]') ?? null
const focusLost = () => !document.activeElement || document.activeElement === document.body
function focusNeighbor(entries: BtwEntry[], index: number) {
  const neighbor = entries[Math.min(index, entries.length - 1)]
  if (neighbor) entryEl(neighbor.key)?.focus()
}
function continueAsSide(entry: BtwEntry, retried = false) {
  refused = null
  continued = { key: entry.key, index: props.entries.findIndex(e => e.key === entry.key), retried }
  if (retried) continueEl(entry.key)?.focus()
  emit('continue', entry.key)
}
watch(() => props.entries, (entries) => {
  if (!continued) return
  const { key, index, retried } = continued
  const entry = entries.find(e => e.key === key)
  if (entry?.continuing) return
  continued = null
  if (entry?.continueFailure) refused = key
  const held = entryEl(key)
  // In the 390 px overlay the line lands below the rail's fold, where the operator would see no outcome at all.
  if (entry?.continueFailure) held?.querySelector('[data-testid="chat-btw-continue-failure"]')?.scrollIntoView({ block: 'nearest' })
  if (retried && entry?.continueFailure?.retry && document.activeElement === continueEl(key)) {
    held?.querySelector<HTMLElement>('[data-testid="chat-btw-continue-retry"]')?.focus()
    return
  }
  if (!focusLost()) return
  if (!entry) {
    focusNeighbor(entries, index)
    return
  }
  if (entry.sideId != null) sideLinkEl(key)?.focus()
}, { flush: 'post' })
// Before render, while the refused exchange is still in the DOM to ask whether it holds the focus.
watch(() => props.entries, (entries, previous) => {
  const key = refused
  if (key == null) return
  const entry = entries.find(e => e.key === key)
  if (entry && entry.sideId == null) return
  refused = null
  if (!entryEl(key)?.contains(document.activeElement)) return
  const index = previous.findIndex(e => e.key === key)
  void nextTick(() => {
    if (!focusLost()) return
    if (entry) sideLinkEl(key)?.focus()
    else focusNeighbor(entries, index)
  })
}, { flush: 'pre' })
// A read that finds the whole thread gone, while an exchange is being continued or after it was refused, takes this
// section away with the exchange, so the focus goes to the rail's title, as the shell sends it from a slot whose
// content went; a rail that goes too leaves it to the shell.
onBeforeUnmount(() => {
  const key = refused ?? continued?.key
  if (key == null || !entryEl(key)?.contains(document.activeElement)) return
  const title = list.value?.closest('aside[aria-labelledby]')?.getAttribute('aria-labelledby')
  if (!title) return
  void nextTick(() => {
    if (focusLost()) document.getElementById(title)?.focus()
  })
})

const now = () => Date.now()
</script>

<template>
  <ChatRailSection
    ref="section"
    name="btw"
    title="By the way"
    :icon="ChatBubbleLeftEllipsisIcon"
    :count="String(entries.length)"
    :arrivals="arrivals"
  >
    <template #actions>
      <ChatShellTip text="Dismiss side answers (every tab)">
        <button
          type="button"
          aria-label="Dismiss side answers"
          data-testid="chat-btw-dismiss"
          class="inline-flex items-center justify-center w-6 h-6 shrink-0 rounded-md transition-colors text-fg-muted
                 hover:text-fg-strong hover:bg-muted focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong"
          @click="emit('dismiss')"
        >
          <XMarkIcon
            class="w-4 h-4"
            aria-hidden="true"
          />
        </button>
      </ChatShellTip>
    </template>
    <!-- pt-1 holds the first exchange's focus ring, which starts 4 px above it, clear of the sticky header (M1-07). -->
    <ul
      ref="list"
      aria-label="Side answers"
      class="px-3 pt-1 space-y-3"
    >
      <li
        v-for="entry in entries"
        :key="entry.key"
        :data-entry-key="entry.key"
        data-testid="chat-btw-entry"
        :data-state="entry.state"
        tabindex="-1"
        class="space-y-1.5 rounded-md focus:outline-none focus-visible:outline-solid focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong"
      >
        <div class="flex justify-end">
          <p
            data-testid="chat-btw-question"
            class="max-w-[88%] bg-muted rounded-xl px-3 py-1.5 text-sm leading-5 text-fg-strong break-words whitespace-pre-wrap"
          >
            <span class="sr-only">You asked: </span>{{ entry.question }}
          </p>
        </div>
        <p
          v-if="entry.state === 'pending'"
          data-testid="chat-btw-pending"
          class="flex items-center gap-2 text-sm text-fg-muted"
        >
          <img
            src="/clawdia-micro.webp"
            alt=""
            width="16"
            height="16"
            class="h-4 w-4 shrink-0 select-none motion-safe:animate-pulse"
          >
          <!-- The mascot pulses, not the words: at the pulse's half opacity muted text falls to about 2:1. -->
          <span>Answering…</span>
        </p>
        <!-- The failed-turn template's parts, never a provider's own message: what broke is the title, what to check
             sits under it in full, and what to do sits beside Retry, the action it describes. -->
        <div
          v-else-if="entry.state === 'error' && entry.failure"
          data-testid="chat-btw-error"
          class="text-xs space-y-1"
        >
          <p class="flex items-start gap-1.5 font-medium text-danger">
            <ExclamationCircleIcon
              class="mt-px w-3.5 h-3.5 shrink-0"
              aria-hidden="true"
            />
            <span>{{ entry.failure.whatBroke }}</span>
          </p>
          <p
            v-if="entry.failure.whatToCheck"
            class="pl-5 text-fg-muted"
          >
            {{ entry.failure.whatToCheck }}
          </p>
          <div class="pl-5 flex items-start gap-2">
            <p class="flex-1 min-w-0 text-fg-primary">
              {{ entry.failure.howToRetry }}
            </p>
            <button
              type="button"
              :aria-label="`Retry: ${entry.question}`"
              data-testid="chat-btw-retry"
              class="shrink-0 h-6 px-1.5 rounded-md text-xs font-medium text-fg-primary border border-border hover:bg-muted hover:text-fg-strong
                     focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-fg-strong"
              @click="retry(entry)"
            >
              Retry
            </button>
          </div>
        </div>
        <template v-else>
          <ChatBtwAnswer
            :content="entry.answer ?? ''"
            :agent-id="agentId"
          />
          <div class="flex flex-wrap items-center gap-1">
            <time
              :datetime="entry.askedAt"
              class="text-xs tabular-nums text-fg-muted"
            >{{ compactTime(entry.askedAt, now()) }}</time>
            <span class="ml-auto flex flex-wrap justify-end items-center gap-1">
              <ChatShellTip :text="copied === entry.key ? 'Copied' : 'Copy answer as Markdown'">
                <button
                  type="button"
                  :aria-label="copied === entry.key ? 'Copied' : 'Copy answer'"
                  data-testid="chat-btw-copy"
                  class="inline-flex items-center justify-center w-6 h-6 shrink-0 rounded-md transition-colors text-fg-muted
                         hover:text-fg-strong hover:bg-muted focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong"
                  @click="copy(entry)"
                >
                  <component
                    :is="copied === entry.key ? CheckIcon : ClipboardIcon"
                    class="w-4 h-4"
                    aria-hidden="true"
                  />
                </button>
              </ChatShellTip>
              <!-- M1-37: the exchange stays in the thread, linked to the side it was continued as (D21). -->
              <a
                v-if="entry.sideId != null"
                :href="`/chat?conversation=${entry.sideId}`"
                target="_blank"
                rel="noopener"
                data-testid="chat-btw-side-link"
                class="inline-flex items-center gap-1 min-h-6 px-1 rounded-md text-xs font-medium text-emerald-700 dark:text-emerald-400 hover:underline underline-offset-2
                       focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong"
              >Continued as a side conversation<ArrowTopRightOnSquareIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              /><span class="sr-only"> (opens in a new tab)</span></a>
              <ChatBtwContinueButton
                v-else
                :continuing="entry.continuing === true"
                :disabled-reason="continueRefusal"
                @press="continueAsSide(entry)"
              />
            </span>
          </div>
          <!-- M1-27's line, as ChatQueueNote draws it: icon, the reason, then Retry where a retry can succeed (F23).
               Retry keeps M1-39's box, not M1-27's -my-1: the line is what scrolls into view, and an overhang would leave
               Retry's edge past it. -->
          <div
            v-if="entry.continueFailure && entry.sideId == null"
            data-testid="chat-btw-continue-failure"
            class="flex items-start gap-1.5 text-xs"
          >
            <ExclamationTriangleIcon
              class="mt-px w-3.5 h-3.5 shrink-0 text-danger"
              aria-hidden="true"
            />
            <span class="flex-1 min-w-0 text-danger">{{ entry.continueFailure.reason }}</span>
            <button
              v-if="entry.continueFailure.retry"
              type="button"
              :aria-label="`Retry: ${entry.question}`"
              data-testid="chat-btw-continue-retry"
              class="shrink-0 h-6 px-1.5 rounded-md text-xs font-medium text-fg-primary border border-border hover:bg-muted hover:text-fg-strong
                     focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-fg-strong"
              @click="continueAsSide(entry, true)"
            >
              Retry
            </button>
          </div>
        </template>
      </li>
    </ul>
    <p
      v-if="limit != null"
      data-testid="chat-btw-cap"
      class="mx-3 mt-3 pt-2 border-t border-neutral-200 dark:border-neutral-700/70 text-xs text-fg-muted"
    >
      Keeps the last {{ limit }}, for a day after the last question.
      <template v-if="readOnly">
        A service agent takes no new side question.
      </template>
      <template v-else>
        Type <kbd class="font-mono text-fg-primary">/btw</kbd> and a question to ask another.
      </template>
    </p>
  </ChatRailSection>
</template>
