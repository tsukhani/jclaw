<script setup lang="ts">
// A running row's expansion (M1-57): the latest steps of a coding run, or the latest lines of a subagent's
// transcript, read through the same feeds its monitor and its transcript panel use. The full run opens as the child
// conversation, which holds every step and message.
import { computed, nextTick, ref, watch } from 'vue'
import { codingStepKind, useCodingRunSteps } from '~/composables/useCodingRunSteps'
import { useScrollRegion } from '~/composables/useScrollRegion'
import { useSubagentTranscript } from '~/composables/useSubagentTranscript'
import type { BackgroundRow } from '~/composables/useChatBackgroundWork'
import { shouldDisplayMessage } from '~/utils/display-message-filter'
import type { SubagentRunStatus } from '~/utils/subagent-status'
import { toolCallArgument } from '~/utils/tool-calls'

const props = defineProps<{ row: BackgroundRow, id: string }>()

interface Line { label: string, text: string }

const firstLine = (text: string | null | undefined) => (text ?? '').trim().split('\n', 1)[0] ?? ''

function codingFeed(runId: number) {
  const { steps, loaded, loadError } = useCodingRunSteps(runId)
  return {
    lines: computed<Line[]>(() => steps.value.map(step => ({
      label: step.tool || codingStepKind(step.kind).label,
      text: firstLine(step.text ?? step.diff),
    }))),
    note: computed(() => {
      if (!loaded.value) return 'Loading steps…'
      if (loadError.value && !steps.value.length) return 'Couldn\'t load the steps.'
      return steps.value.length ? '' : 'No steps yet.'
    }),
  }
}

function transcriptFeed(childConversationId: number) {
  const { messages, loaded, failed } = useSubagentTranscript(childConversationId, () => props.row.recordedStatus as SubagentRunStatus)
  const lines = computed<Line[]>(() => messages.value
    .filter(m => !m.messageKind && shouldDisplayMessage(m, false))
    .flatMap((m) => {
      if (m.role === 'user') return [{ label: 'Task', text: firstLine(m.content) }]
      const calls = (m.toolCalls ?? []).map(tc => ({ label: tc.name, text: toolCallArgument(tc) ?? '' }))
      return m.content ? [...calls, { label: 'Reply', text: firstLine(m.content) }] : calls
    }))
  return {
    lines,
    note: computed(() => {
      if (!loaded.value) return failed.value ? 'Couldn\'t load the transcript.' : 'Loading the transcript…'
      return lines.value.length ? '' : 'No lines yet.'
    }),
  }
}

const coding = props.row.kind === 'CODING'
const childId = props.row.childConversationId
const feed = !coding && childId != null ? transcriptFeed(childId) : codingFeed(props.row.id)
const label = `${coding ? 'Latest steps' : 'Latest transcript lines'} of ${props.row.name}`

const box = ref<HTMLElement | null>(null)
useScrollRegion(box, label, 'xy')
// The newest line stays in view, unless the operator scrolled up to read an earlier one.
watch(() => feed.lines.value.length, () => {
  const el = box.value
  if (!el) return
  const atBottom = el.scrollHeight - el.scrollTop - el.clientHeight <= 8
  if (atBottom) nextTick(() => el.scrollTo?.({ top: el.scrollHeight }))
}, { flush: 'pre' })
</script>

<template>
  <div
    :id="id"
    data-testid="chat-background-detail"
    class="mt-1.5 ml-6 rounded-md border border-neutral-200 dark:border-neutral-700 bg-(--rail-bg)"
  >
    <div
      ref="box"
      class="max-h-28 overflow-y-auto rounded-t-md focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong"
    >
      <ol
        v-if="feed.lines.value.length"
        :aria-label="label"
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
      <p
        v-else
        data-testid="chat-background-detail-note"
        class="px-2 py-1.5 text-xs text-fg-muted"
      >
        {{ feed.note.value }}
      </p>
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
               focus-visible:outline-2 focus-visible:outline-offset-1 focus-visible:outline-current"
      >
        Open full run
      </NuxtLink>
    </div>
  </div>
</template>
