<script setup lang="ts">
// A running row's expansion (M1-57): the latest steps of a coding run, or the latest lines of a subagent's
// transcript, read through the steps feed its monitor uses (useCodingRunSteps), or through useSubagentTranscript. The
// full run opens as the child conversation, which holds every step and message.
import { computed, nextTick, ref, watch } from 'vue'
import { codingStepKind, useCodingRunSteps, type CodingStep } from '~/composables/useCodingRunSteps'
import { useScrollRegion } from '~/composables/useScrollRegion'
import { useSubagentTranscript } from '~/composables/useSubagentTranscript'
import type { BackgroundRow } from '~/composables/useChatBackgroundWork'
import { shouldDisplayMessage } from '~/utils/display-message-filter'
import type { SubagentRunStatus } from '~/utils/subagent-status'
import { toolCallArgument } from '~/utils/tool-calls'
import type { ToolCall } from '~/types/api'

const props = defineProps<{ row: BackgroundRow, id: string }>()

interface Line { label: string, text: string }

// A long coding run has thousands of steps; the box is 112 px tall, and Open full run has every one.
const LATEST_LINES = 50

const firstLine = (text: string | null | undefined) => (text ?? '').trim().split('\n', 1)[0] ?? ''

// An HTTP-shaped call reads as its request line, "GET /api/logs?…", as M1-57 shows jclaw_api's.
function callText(tc: ToolCall): string {
  try {
    const args = JSON.parse(tc.arguments ?? '') as Record<string, unknown>
    if (typeof args.method === 'string' && typeof args.path === 'string') return `${args.method} ${args.path}`.slice(0, 80)
  }
  catch {
    // Not JSON: previewed as any other call's arguments.
  }
  return toolCallArgument(tc) ?? ''
}

// A persisted tool step is its call's title and status, "Read bin/hooks/reload-nginx.sh (completed)" (AcpEventMapper,
// AcpToolCallTracker), with no tool name: the title's leading word takes the label column, as M1-57's "Read" and
// "Edit" do. A word past 12 characters would squeeze the line it labels, so that title keeps the kind's word.
const TOOL_STATUS = / \((pending|in_progress|completed|failed)\)$/
const LEADING_WORD = /^([A-Za-z][\w-]{0,11}) +(\S.*)$/

function stepLine(step: CodingStep): Line {
  const text = firstLine(step.text ?? step.diff)
  if (step.kind.toLowerCase() !== 'tool_call') return { label: step.tool || codingStepKind(step.kind).label, text }
  const status = TOOL_STATUS.exec(text)?.[1]
  const title = status ? text.slice(0, -` (${status})`.length) : text
  // Most calls complete, so only a call that has not says how it stands.
  const tail = status && status !== 'completed' ? ` (${status.replace('_', ' ')})` : ''
  if (step.tool) return { label: step.tool, text: title + tail }
  const lead = LEADING_WORD.exec(title)
  return lead ? { label: lead[1]!, text: lead[2]! + tail } : { label: codingStepKind(step.kind).label, text: title + tail }
}

function codingFeed(runId: number) {
  const { steps, loaded, loadError } = useCodingRunSteps(runId)
  return {
    lines: computed<Line[]>(() => steps.value.slice(-LATEST_LINES).map(stepLine)),
    note: computed(() => {
      if (!loaded.value) return 'Loading steps…'
      if (loadError.value && !steps.value.length) return 'Couldn\'t load the steps.'
      return steps.value.length ? '' : 'No steps yet.'
    }),
    retry: computed<(() => Promise<void>) | null>(() => null),
  }
}

// The task it was given is the row's own name, so the box holds what the subagent did since (M1-57).
function transcriptFeed(childConversationId: number) {
  const { messages, loaded, failed, retry } = useSubagentTranscript(childConversationId, () => props.row.recordedStatus as SubagentRunStatus)
  const lines = computed<Line[]>(() => messages.value
    .filter(m => !m.messageKind && m.role === 'assistant' && shouldDisplayMessage(m, false))
    .flatMap((m) => {
      const calls = (m.toolCalls ?? []).map(tc => ({ label: tc.name, text: callText(tc) }))
      return m.content ? [...calls, { label: 'Reply', text: firstLine(m.content) }] : calls
    })
    .slice(-LATEST_LINES))
  return {
    lines,
    note: computed(() => {
      if (!loaded.value) return failed.value ? 'Couldn\'t load the transcript.' : 'Loading the transcript…'
      return lines.value.length ? '' : 'No lines yet.'
    }),
    // The transcript reads again on its own while the run is live; Retry is the operator's way not to wait for it.
    retry: computed(() => (!loaded.value && failed.value ? retry : null)),
  }
}

const coding = props.row.kind === 'CODING'
const childId = props.row.childConversationId
const feed = !coding && childId != null ? transcriptFeed(childId) : codingFeed(props.row.id)
const label = `${coding ? 'Latest steps' : 'Latest transcript lines'} of ${props.row.name}`
const root = ref<HTMLElement | null>(null)
const retrying = ref(false)
// A retry that loads the lines takes its control away, so focus that was on it moves on to Open full run.
async function onRetry(event: Event) {
  const retry = feed.retry.value
  if (!retry || retrying.value) return
  const hadFocus = document.activeElement === event.currentTarget
  retrying.value = true
  try {
    await retry()
  }
  finally {
    retrying.value = false
  }
  if (!hadFocus || feed.retry.value) return
  await nextTick()
  root.value?.querySelector<HTMLElement>('[data-testid="chat-background-open-run"]')?.focus()
}

const box = ref<HTMLElement | null>(null)
// An overflowing box is a region named with the label, and a list under the same name would be read twice.
const boxIsRegion = useScrollRegion(box, label, 'xy')
// The newest line stays in view, unless the operator scrolled up to read an earlier one. The lines, not their count,
// since a full box gains a line and loses one.
watch(feed.lines, () => {
  const el = box.value
  if (!el) return
  const atBottom = el.scrollHeight - el.scrollTop - el.clientHeight <= 8
  if (atBottom) nextTick(() => el.scrollTo?.({ top: el.scrollHeight }))
}, { flush: 'pre' })
</script>

<template>
  <div
    :id="id"
    ref="root"
    data-testid="chat-background-detail"
    class="mt-1.5 ml-6 rounded-md border border-neutral-200 dark:border-neutral-700 bg-(--rail-bg)"
  >
    <div
      ref="box"
      class="max-h-28 overflow-y-auto rounded-t-md focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong"
    >
      <ol
        v-if="feed.lines.value.length"
        :aria-label="boxIsRegion ? undefined : label"
        class="px-2 py-1.5 space-y-1"
      >
        <li
          v-for="(line, i) in feed.lines.value"
          :key="i"
          class="flex items-baseline gap-2 text-xs"
        >
          <span class="shrink-0 font-mono text-fg-muted">{{ line.label }}</span>
          <span class="min-w-0 truncate font-mono text-fg-primary">{{ line.text }}</span>
        </li>
      </ol>
      <div
        v-else
        class="flex items-baseline gap-2 px-2 py-1.5 text-xs"
      >
        <p
          data-testid="chat-background-detail-note"
          class="text-fg-muted"
        >
          {{ feed.note.value }}
        </p>
        <!-- py-1 -my-1 makes the 16 px line a 24 px target (WCAG 2.5.8) without moving the box. -->
        <button
          v-if="feed.retry.value"
          type="button"
          data-testid="chat-background-detail-retry"
          :aria-label="`Retry loading the transcript of ${row.name}`"
          :aria-disabled="retrying"
          class="inline-block py-1 -my-1 rounded-sm text-fg-muted underline underline-offset-2 hover:text-fg-strong
                 focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-fg-strong"
          @click="onRetry"
        >
          Retry
        </button>
      </div>
    </div>
    <div
      v-if="childId != null"
      class="border-t border-neutral-200 dark:border-neutral-700 px-2 py-1"
    >
      <!-- py-1 -my-1 makes the 16 px line a 24 px target (WCAG 2.5.8) without moving the box. -->
      <NuxtLink
        :to="`/chat?conversation=${childId}`"
        data-testid="chat-background-open-run"
        class="inline-block py-1 -my-1 rounded-sm text-xs font-medium text-emerald-700 dark:text-emerald-400 hover:underline underline-offset-2
               focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-fg-strong"
      >
        Open full run
      </NuxtLink>
    </div>
  </div>
</template>
