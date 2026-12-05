<script setup lang="ts">
/**
 * JCLAW-663: live monitor for an external coding-harness ("acp" runtime)
 * subagent run. Renders the harness's step stream (assistant text, thoughts,
 * tool calls, and file diffs) as it arrives, plus a Kill control that routes
 * through the shared subagent kill endpoint.
 *
 * Two data sources feed the same step list:
 *  - catch-up: on mount, GET /api/subagent-runs/{runId}/steps replays every
 *    step recorded so far (so a mid-run page load still shows history);
 *  - live: `codingrun.step` / `codingrun.done` SSE events append the tail.
 * Both are deduplicated by the per-run monotonic `seq`, so the catch-up ↔
 * live race (an event landing during the await) can't double-render a step.
 */
import { z } from 'zod'
import { CommandLineIcon, DocumentIcon, PhotoIcon, StopIcon, WrenchIcon } from '@heroicons/vue/24/outline'
import type { ApiErrorDetails, MessageAttachment } from '~/types/api'
import { codingStepKind as kindMeta, useCodingRunSteps, type CodingStep, type CodingStepKind } from '~/composables/useCodingRunSteps'
import { formatSize } from '~/utils/format'

const props = defineProps<{
  /** SubagentRun id of the coding run to monitor. */
  runId: number
  /** A taller step area, for a panel where the log is the content and not docked above a composer. */
  expanded?: boolean
  /** The run's recorded status, where the parent holds it: a monitor opened on a finished run hears no codingrun.done. */
  recordedStatus?: string
  /** Header row only, with the newest step on it: the chat sets it while a question waits in the dock beside it. */
  collapsed?: boolean
}>()

const emit = defineEmits<{
  /** Focus was in the step stream when it collapsed, and the row has no Kill to take it: the parent places it. */
  focusLost: []
}>()

const RecordedRunSchema = z.object({ outcome: z.string().nullish() }).loose()

// Kinds that mark the run terminal — recognised both from a replayed final
// step (so a reload after completion shows the right status) and the live
// codingrun.done event.
const TERMINAL_KINDS: Record<string, string> = {
  done: 'completed',
  completed: 'completed',
  failed: 'failed',
  timeout: 'timeout',
  killed: 'killed',
}

const status = ref<string>('running')
const outcome = ref<string | null>(null)
const outcomeError = ref<ApiErrorDetails | null>(null)
const scrollEl = ref<HTMLElement | null>(null)
const killEl = ref<HTMLButtonElement | null>(null)

const isRunning = computed(() => status.value === 'running')

function normalizeStatus(raw?: string | null): string | null {
  if (!raw) return null
  const s = raw.toLowerCase()
  return TERMINAL_KINDS[s] ?? s
}

/** Why a run that did not complete ended. A list row's outcome is only an excerpt, so it comes from the run's own read. */
async function loadRecordedOutcome(): Promise<void> {
  try {
    const run = await fetchParsed(`/api/subagent-runs/${props.runId}`, RecordedRunSchema)
    // A replayed terminal step or a live codingrun.done that landed first is the newer word.
    if (outcome.value === null && run.outcome) outcome.value = run.outcome
  }
  catch (e: unknown) {
    outcomeError.value = apiErrorDetails(e)
  }
}

watch(() => props.recordedStatus, (recorded) => {
  const next = normalizeStatus(recorded)
  if (!next) return
  status.value = next
  if (next !== 'running' && next !== 'completed') void loadRecordedOutcome()
}, { immediate: true })

function markTerminal(step: CodingStep): void {
  const terminal = TERMINAL_KINDS[step.kind.toLowerCase()]
  if (!terminal) return
  status.value = terminal
  if (step.text) outcome.value = step.text
}

const { steps, loadError } = useCodingRunSteps(props.runId, {
  step: markTerminal,
  done: (done) => {
    status.value = normalizeStatus(done.status) ?? 'completed'
    if (done.outcome != null) outcome.value = done.outcome
  },
})

// The step stream and its diffs unmount when the row collapses; focus in them would fall to <body>. Kill asks before it
// kills anything, so a stray Enter there costs a dialog.
watch(() => props.collapsed, (now) => {
  const active = typeof document === 'undefined' ? null : document.activeElement
  if (!now || !scrollEl.value || !active || !scrollEl.value.contains(active)) return
  nextTick(() => {
    if (killEl.value) killEl.value.focus()
    else emit('focusLost')
  })
}, { flush: 'pre' })

// Keep the newest step in view, mirroring the chat message scroller, and again when the stream unfolds.
watch([() => steps.value.length, () => props.collapsed], () => {
  nextTick(() => {
    if (scrollEl.value) scrollEl.value.scrollTop = scrollEl.value.scrollHeight
  })
})

const { mutate, loading: killing, errorDetails: killError } = useApiMutation()
const { confirm } = useConfirm()

async function killRun(): Promise<void> {
  const ok = await confirm({
    title: 'Kill coding run',
    message: `Stop coding run #${props.runId}? The external harness will be force-terminated.`,
    confirmText: 'Kill run',
    variant: 'danger',
  })
  if (!ok) return
  const res = await mutate<{ killed: boolean, status: string | null, message: string }>(
    `/api/subagent-runs/${props.runId}/kill`,
    { method: 'POST', body: { reason: 'Killed by operator from the coding-run monitor' } },
  )
  const next = normalizeStatus(res?.status)
  if (next) status.value = next
}

// ----- presentation helpers -----

const statusMeta = computed<CodingStepKind>(() => {
  switch (status.value) {
    case 'running': return { label: 'Running', badge: 'bg-blue-50 text-blue-700 dark:bg-blue-900/30 dark:text-blue-300' }
    case 'completed': return { label: 'Completed', badge: 'bg-emerald-50 text-emerald-700 dark:bg-emerald-900/30 dark:text-emerald-300' }
    case 'failed': return { label: 'Failed', badge: 'bg-red-50 text-red-700 dark:bg-red-900/30 dark:text-red-300' }
    case 'timeout': return { label: 'Timed out', badge: 'bg-amber-50 text-amber-700 dark:bg-amber-900/30 dark:text-amber-300' }
    case 'killed': return { label: 'Killed', badge: 'bg-red-50 text-red-700 dark:bg-red-900/30 dark:text-red-300' }
    default: return { label: status.value, badge: 'bg-neutral-100 text-neutral-600 dark:bg-neutral-800 dark:text-neutral-300' }
  }
})

/** The file a unified diff changes, from its +++ line, or its --- line when the file was deleted. */
function diffFile(diff: string): string | null {
  const plus = /^\+\+\+ (?:b\/)?(.+)$/m.exec(diff)?.[1]?.trim()
  if (plus && plus !== '/dev/null') return plus
  return /^--- (?:a\/)?(.+)$/m.exec(diff)?.[1]?.trim() ?? null
}

const latestStep = computed(() => {
  const step = steps.value.at(-1)
  if (!step) return null
  const body = step.diff ? diffFile(step.diff) : step.text
  return [kindMeta(step.kind).label, step.tool, body].filter(Boolean).join(' · ')
})

/** Split a unified diff into lines for per-line +/- coloring in the template. */
function diffLines(diff: string): string[] {
  return diff.replace(/\n$/, '').split('\n')
}

function diffLineClass(line: string): string {
  if (line.startsWith('+') && !line.startsWith('+++')) return 'text-emerald-700 dark:text-emerald-400'
  if (line.startsWith('-') && !line.startsWith('---')) return 'text-red-700 dark:text-red-400'
  if (line.startsWith('@@')) return 'text-cyan-700 dark:text-cyan-400'
  return 'text-fg-muted'
}

/** Pick the chip glyph for a harness artifact from its attachment kind. */
function attachmentIcon(kind: MessageAttachment['kind']): typeof DocumentIcon {
  return kind === 'IMAGE' ? PhotoIcon : DocumentIcon
}
</script>

<template>
  <section class="mx-auto w-full max-w-3xl px-4 pb-2">
    <div class="rounded-lg border border-border bg-surface-elevated overflow-hidden">
      <!-- Header: run identity, live status, and the Kill control. -->
      <div
        class="flex items-center gap-2 px-3 py-2"
        :class="{ 'border-b border-border': !collapsed }"
      >
        <CommandLineIcon
          class="w-4 h-4 text-fg-muted shrink-0"
          aria-hidden="true"
        />
        <span class="text-sm font-medium text-fg-strong">Coding run</span>
        <span class="text-xs text-fg-muted">#{{ runId }}</span>
        <span
          class="text-xs px-1.5 py-0.5 rounded-full font-medium"
          :class="statusMeta.badge"
        >{{ statusMeta.label }}</span>
        <span
          v-if="collapsed && latestStep"
          data-testid="coding-run-latest-step"
          class="min-w-0 flex-1 truncate text-xs text-fg-muted"
        >{{ latestStep }}</span>
        <button
          v-if="isRunning"
          ref="killEl"
          type="button"
          class="ml-auto shrink-0 inline-flex items-center gap-1 text-xs font-medium px-2 py-1 rounded
                 text-red-700 dark:text-red-400 hover:bg-red-50 dark:hover:bg-red-900/20
                 disabled:opacity-50 disabled:cursor-not-allowed transition-colors
                 focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring"
          data-testid="coding-run-kill"
          :disabled="killing"
          @click="killRun"
        >
          <StopIcon
            class="w-4 h-4"
            aria-hidden="true"
          />
          {{ killing ? 'Killing…' : 'Kill' }}
        </button>
      </div>
      <ApiErrorAlert :error="killError" />

      <!-- Step stream. -->
      <!-- Focusable so a keyboard can scroll the log (WCAG 2.1.1); not role=log, which would read out every step. -->
      <div
        v-if="!collapsed"
        ref="scrollEl"
        role="region"
        tabindex="0"
        :aria-label="`Coding run #${runId} steps`"
        class="overflow-y-auto px-3 py-2 space-y-2 text-sm
               focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-ring"
        :class="expanded ? 'max-h-[70vh]' : 'max-h-72'"
      >
        <p
          v-if="loadError"
          class="text-xs text-red-700 dark:text-red-400"
        >
          {{ loadError }}
        </p>
        <p
          v-else-if="steps.length === 0 && isRunning"
          class="text-xs text-fg-muted animate-pulse"
        >
          Waiting for the harness to emit its first step…
        </p>
        <p
          v-else-if="steps.length === 0"
          class="text-xs text-fg-muted"
        >
          No steps were recorded for this run.
        </p>

        <div
          v-for="step in steps"
          :key="step.seq"
          class="flex flex-col gap-1"
        >
          <div class="flex items-center gap-1.5">
            <span
              class="text-xs uppercase tracking-wide px-1.5 py-0.5 rounded font-medium"
              :class="kindMeta(step.kind).badge"
            >{{ kindMeta(step.kind).label }}</span>
            <span
              v-if="step.tool"
              class="inline-flex items-center gap-1 text-xs text-fg-muted font-mono"
            >
              <WrenchIcon
                class="w-3 h-3"
                aria-hidden="true"
              />
              {{ step.tool }}
            </span>
          </div>

          <!-- Diff steps get monospace, per-line +/- coloring. -->
          <pre
            v-if="step.diff"
            role="region"
            tabindex="0"
            :aria-label="`Diff of ${diffFile(step.diff) ?? 'a file'}`"
            class="text-xs font-mono leading-relaxed overflow-x-auto rounded
                   bg-muted px-2 py-1.5 border border-border
                   focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-ring"
          ><span
            v-for="(line, i) in diffLines(step.diff)"
            :key="i"
            class="block"
            :class="diffLineClass(line)"
          >{{ line || ' ' }}</span></pre>

          <!-- Everything else renders as pre-wrapped text. -->
          <p
            v-if="step.text"
            class="whitespace-pre-wrap break-words text-fg-primary"
            :class="{ 'text-fg-muted italic': ['thought', 'thinking', 'reasoning'].includes(step.kind.toLowerCase()) }"
          >
            {{ step.text }}
          </p>

          <!-- JCLAW-666 (redesigned): artifacts live in the workspace, not on
               steps — this optional per-step attachments contract is dormant and
               renders nothing unless a future backend ever attaches
               MessageAttachment rows to a coding step. -->
          <div
            v-if="step.attachments?.length"
            class="flex flex-wrap gap-2"
          >
            <a
              v-for="att in step.attachments"
              :key="att.uuid"
              :href="`/api/attachments/${att.uuid}`"
              target="_blank"
              rel="noopener"
              class="inline-flex items-center gap-2 max-w-[260px] bg-muted border border-border rounded-lg px-2.5 py-1 text-xs text-fg-strong hover:bg-muted/60 transition-colors"
              :title="`${att.originalFilename} · ${formatSize(att.sizeBytes)} · ${att.mimeType}`"
            >
              <component
                :is="attachmentIcon(att.kind)"
                class="w-3.5 h-3.5 shrink-0 text-fg-muted"
                aria-hidden="true"
              />
              <span class="truncate">{{ att.originalFilename }}</span>
              <span class="text-fg-muted shrink-0">{{ formatSize(att.sizeBytes) }}</span>
            </a>
          </div>
        </div>
      </div>

      <!-- Terminal outcome footer. -->
      <div
        v-if="!collapsed && !isRunning && outcome"
        class="px-3 py-2 border-t border-border text-xs text-fg-muted whitespace-pre-wrap break-words"
        data-testid="coding-run-outcome"
      >
        {{ outcome }}
      </div>
      <ApiErrorAlert
        v-else-if="!isRunning && outcomeError"
        class="px-3 py-2 border-t border-border"
        :error="outcomeError"
      />
    </div>
  </section>
</template>
