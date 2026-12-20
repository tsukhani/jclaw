<script setup lang="ts">
// M1-30..M1-32: the Queue on a Telegram, Slack or WhatsApp conversation. Its waiting messages are its senders', so the
// groups carry no controls (D9, D11): only a message the operator sent from Chat can be canceled.
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { QueueListIcon, XMarkIcon } from '@heroicons/vue/24/outline'
import { TooltipProvider } from 'reka-ui'
import ChatRailSection from '~/components/chat/shell/ChatRailSection.vue'
import ChatQueueIconButton from '~/components/chat/queue/ChatQueueIconButton.vue'
import ChatQueueNote from '~/components/chat/queue/ChatQueueNote.vue'
import type { RunningRequestView } from '~/composables/useChatQueue'
import { displayWords, requestWords, subjectOf, type QueueLineItem, type UseChatQueueActions } from '~/composables/useChatQueueActions'
import { channelName, channelQueueGroups, groupSender } from '~/utils/channel-queue'
import { compactTime } from '~/utils/compact-time'

const props = withDefaults(defineProps<{
  /** The page's, over the line GET /api/conversations/{id}/queue last listed; only its Cancel is offered here. */
  actions: UseChatQueueActions
  /** The conversation's channel: telegram, slack or whatsapp. */
  channel: string
  /** The bot its messages wait on, as its binding names it; null while not known. */
  bot?: string | null
  running: RunningRequestView | null
  /** The zone Settings shows times in; null, the browser's. */
  timezone?: string | null
  /** Bumped each time a message joins the line, for the section's unseen dot. */
  arrivals?: number
}>(), { arrivals: 0, timezone: null, bot: null })

const { items, notes, bulkNote } = props.actions
const groups = computed(() => channelQueueGroups(items.value))
const lastSendersGroup = computed(() => groups.value.findLastIndex(g => g.kind === 'senders'))
const plural = (n: number) => `${n} ${n === 1 ? 'message' : 'messages'}`
/** M1-32's count, and who sent the group where its named messages share one sender. */
const countFrom = (items: readonly QueueLineItem[]) => {
  const sender = groupSender(items)
  return sender ? `${plural(items.length)} from ${sender}` : plural(items.length)
}
const attachmentCount = (n: number) => `${n} ${n === 1 ? 'attachment' : 'attachments'}`

/** A message's words, a quote it replies to on one line, and its files named once for a screen reader. */
const rows = computed(() => new Map(items.value.map((item) => {
  const { words, quote } = requestWords(item.text, item)
  return [item.id, {
    words: words || item.attachmentNames[0] || '',
    quote: quote ? `${quote.label}: ${quote.quoted.replace(/\s+/g, ' ').trim()}` : null,
    files: item.attachmentNames.length
      ? `${attachmentCount(item.attachmentNames.length)}: ${item.attachmentNames.join(', ')}`
      : null,
    subject: subjectOf(item),
  }]
})))

// A sent time changes with the day only, so it is worked out again once a minute.
const today = ref(Date.now())
const minuteTicker = setInterval(() => {
  today.value = Date.now()
}, 60_000)
onBeforeUnmount(() => clearInterval(minuteTicker))
const sentAt = (item: QueueLineItem) => (item.queuedAt ? compactTime(item.queuedAt, today.value, props.timezone) : '')

const runningSummary = computed(() => (props.running?.text != null
  ? `Answering “${displayWords(props.running)}”`
  : 'Answering a result the agent was waiting for'))
const nextUp = computed(() => (items.value[0] ? displayWords(items.value[0]) : null))

const groupBox = 'rounded-md border border-neutral-200 dark:border-neutral-700'
const headRow = 'flex items-baseline gap-1.5 px-2.5 pt-1.5 text-xs'

// ── Keeping focus (WCAG 2.4.3) ──
// A Cancel that worked takes its row, and its button, away: focus goes to the nearest Cancel left, else the section's
// toggle, rather than falling to the page.
interface Focused { el: HTMLElement, id: number | null }
let focused: Focused | null = null
let sectionEl: HTMLElement | null = null
let shownIds = items.value.map(i => i.id)
function onFocusIn(e: FocusEvent) {
  const el = e.target as HTMLElement
  sectionEl = e.currentTarget as HTMLElement
  const row = el.closest<HTMLElement>('[data-item-id]')
  focused = { el, id: row ? Number(row.dataset.itemId) : null }
}
function onFocusOut(e: FocusEvent) {
  const el = e.target as HTMLElement
  queueMicrotask(() => {
    if (focused?.el === el && el.isConnected) focused = null
  })
}
function cancelOf(id: number) {
  return sectionEl?.querySelector<HTMLElement>(`[data-item-id="${id}"] [data-action="cancel"]`) ?? null
}
watch([items, notes, bulkNote], () => {
  const was = focused
  const before = shownIds
  shownIds = items.value.map(i => i.id)
  if (!was || was.el.isConnected) return
  if (document.activeElement && document.activeElement !== document.body) return
  let target = was.id != null ? cancelOf(was.id) : null
  if (!target && was.id != null) {
    const at = before.indexOf(was.id)
    const near = [...before.slice(at + 1), ...before.slice(0, Math.max(at, 0)).reverse()]
    target = near.map(cancelOf).find(el => el != null) ?? null
  }
  ;(target ?? sectionEl?.querySelector<HTMLElement>('[data-testid="chat-rail-section-queue-toggle"]'))?.focus()
}, { flush: 'post' })
</script>

<template>
  <ChatRailSection
    name="queue"
    title="Queue"
    :icon="QueueListIcon"
    :count="items.length ? `${items.length} waiting` : ''"
    :arrivals="arrivals"
    @focusin="onFocusIn"
    @focusout="onFocusOut"
  >
    <!-- M1-67 folded: what runs, and what the line answers next. -->
    <template
      v-if="running || nextUp"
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
    </template>
    <!-- A Cancel on a message that had already run: its row has left, so the header says it. -->
    <template
      v-if="bulkNote"
      #notice
    >
      <ChatQueueNote
        data-testid="queue-bulk-note"
        :note="bulkNote"
        retry-label=""
        retry-testid="queue-bulk-retry"
        then="cancel"
      />
    </template>

    <TooltipProvider :delay-duration="100">
      <!-- A running reply or Background can keep the rail docked with nothing waiting: "Waiting on" over nothing misleads. -->
      <div
        v-if="items.length"
        data-testid="queue-channel"
        class="px-3"
      >
        <!-- M1-30 -->
        <p class="pb-1.5 text-xs text-fg-muted">
          Waiting on {{ channelName(channel) }}<template v-if="bot">
            for <span class="font-medium text-fg-primary">@{{ bot }}</span>
          </template>
        </p>
        <template
          v-for="(group, gi) in groups"
          :key="group.items[0]!.id"
        >
          <!-- M1-32: one batch, the one reply the agent gives it. -->
          <section
            v-if="group.kind === 'senders'"
            data-testid="queue-channel-group"
            :aria-label="`${group.label}: ${countFrom(group.items)}`"
            :class="[groupBox, 'mb-2']"
          >
            <h4 :class="headRow">
              <!-- The space is the heading's words, read and copied; the flex gap draws it. min-w-0: a name with no
                   space wraps inside the group, not past it (WCAG 1.4.10). -->
              <span class="shrink-0 font-semibold text-fg-strong">{{ group.label }}</span>{{ ' ' }}<span class="min-w-0 break-words text-fg-muted">· {{ countFrom(group.items) }}</span>
            </h4>
            <ul class="px-2.5 pb-1.5">
              <li
                v-for="item in group.items"
                :key="item.id"
                :data-item-id="item.id"
                class="flex items-baseline gap-2 py-0.5"
              >
                <span class="min-w-0 flex-1">
                  <span
                    data-testid="queue-item-text"
                    class="block text-sm leading-5 text-fg-primary break-words"
                  >{{ rows.get(item.id)!.words }}</span>
                  <span
                    v-if="rows.get(item.id)!.quote"
                    data-testid="queue-item-quote"
                    class="mt-0.5 block border-l-2 border-input pl-1.5 text-xs leading-4 text-fg-muted truncate"
                  >{{ rows.get(item.id)!.quote }}</span>
                  <span
                    v-if="rows.get(item.id)!.files"
                    class="sr-only"
                  >{{ rows.get(item.id)!.files }}</span>
                </span>
                <time
                  :datetime="item.queuedAt"
                  class="shrink-0 text-xs tabular-nums text-fg-muted"
                >{{ sentAt(item) }}</time>
              </li>
            </ul>
          </section>

          <!-- M1-31: the operator's own, each its own turn; Cancel only (D11). -->
          <section
            v-else
            data-testid="queue-channel-own"
            :aria-labelledby="`chat-rail-queue-own-${group.items[0]!.id}`"
            :class="[groupBox, 'mb-1']"
          >
            <h4
              :id="`chat-rail-queue-own-${group.items[0]!.id}`"
              :class="headRow"
            >
              <span class="font-semibold text-fg-strong">You, from Chat</span>{{ ' ' }}<span class="text-fg-muted">· {{ group.items.length === 1 ? 'runs as its own turn' : 'each runs as its own turn' }}</span>
            </h4>
            <ul class="pb-1.5">
              <li
                v-for="item in group.items"
                :key="item.id"
                :data-item-id="item.id"
                class="px-2.5 pt-0.5"
              >
                <div class="flex items-start gap-2">
                  <span class="min-w-0 flex-1">
                    <span
                      data-testid="queue-item-text"
                      class="block text-sm leading-5 text-fg-primary break-words"
                    >{{ rows.get(item.id)!.words }}</span>
                    <span
                      v-if="rows.get(item.id)!.quote"
                      data-testid="queue-item-quote"
                      class="mt-0.5 block border-l-2 border-input pl-1.5 text-xs leading-4 text-fg-muted truncate"
                    >{{ rows.get(item.id)!.quote }}</span>
                    <span
                      v-if="rows.get(item.id)!.files"
                      class="sr-only"
                    >{{ rows.get(item.id)!.files }}</span>
                  </span>
                  <time
                    :datetime="item.queuedAt"
                    class="shrink-0 mt-0.5 text-xs tabular-nums text-fg-muted"
                  >{{ sentAt(item) }}</time>
                  <ChatQueueIconButton
                    :label="`Cancel: ${rows.get(item.id)!.subject}`"
                    tip="Cancel"
                    tone="danger"
                    :icon="XMarkIcon"
                    data-action="cancel"
                    @press="actions.cancel(item)"
                  />
                </div>
                <ChatQueueNote
                  v-if="notes[item.id]"
                  data-testid="queue-item-note"
                  class="mt-1"
                  :note="notes[item.id]!"
                  :retry-label="`Retry: ${rows.get(item.id)!.subject}`"
                  retry-testid="queue-item-retry"
                  then="cancel"
                />
              </li>
            </ul>
          </section>

          <p
            v-if="gi === lastSendersGroup"
            data-testid="queue-channel-closing"
            class="pb-2 text-xs text-fg-muted"
          >
            Each group is answered together, as one reply{{ running ? ', when the current reply ends' : '' }}.
          </p>
        </template>
      </div>
    </TooltipProvider>
  </ChatRailSection>
</template>
