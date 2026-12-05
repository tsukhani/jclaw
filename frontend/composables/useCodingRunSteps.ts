import { onMounted, ref, type Ref } from 'vue'
import { z } from 'zod'
import { MessageAttachmentSchema } from '~/types/schemas'

/**
 * One step of a coding run's harness transcript (JCLAW-662). `seq` is a per-run monotonic order key, the dedup and
 * sort axis; `kind` drives the badge, `text` is the readable body, `tool` names the tool of a tool_call or tool_result
 * step and `diff` carries a unified diff for a file edit. `attachments` is a dormant contract (JCLAW-666): coding
 * artifacts live in the harness's session directory, and nothing emits them on a step yet. `.loose()` lets the wire
 * carry extras (runId, conversationId, timestamp).
 */
export const CodingStepSchema = z.object({
  seq: z.number(),
  kind: z.string(),
  text: z.string().nullish(),
  tool: z.string().nullish(),
  diff: z.string().nullish(),
  attachments: z.array(MessageAttachmentSchema).nullish(),
}).loose()
export type CodingStep = z.infer<typeof CodingStepSchema>
const CodingStepsSchema = z.array(CodingStepSchema)

export interface CodingStepKind { label: string, badge: string }

const NEUTRAL = 'bg-neutral-100 text-neutral-600 dark:bg-neutral-800 dark:text-neutral-300'
const STEP_KINDS: Record<string, CodingStepKind> = {
  text: { label: 'Message', badge: NEUTRAL },
  message: { label: 'Message', badge: NEUTRAL },
  assistant: { label: 'Message', badge: NEUTRAL },
  // A harness reply block (SubagentAcpRunner coalesces the streamed tokens into one).
  token: { label: 'Message', badge: NEUTRAL },
  step: { label: 'Step', badge: NEUTRAL },
  result: { label: 'Result', badge: 'bg-emerald-50 text-emerald-700 dark:bg-emerald-900/30 dark:text-emerald-300' },
  thought: { label: 'Thinking', badge: 'bg-indigo-50 text-indigo-600 dark:bg-indigo-900/30 dark:text-indigo-300' },
  thinking: { label: 'Thinking', badge: 'bg-indigo-50 text-indigo-600 dark:bg-indigo-900/30 dark:text-indigo-300' },
  reasoning: { label: 'Thinking', badge: 'bg-indigo-50 text-indigo-600 dark:bg-indigo-900/30 dark:text-indigo-300' },
  tool_call: { label: 'Tool', badge: 'bg-blue-50 text-blue-700 dark:bg-blue-900/30 dark:text-blue-300' },
  tool_result: { label: 'Result', badge: 'bg-emerald-50 text-emerald-700 dark:bg-emerald-900/30 dark:text-emerald-300' },
  diff: { label: 'Diff', badge: 'bg-violet-50 text-violet-700 dark:bg-violet-900/30 dark:text-violet-300' },
  error: { label: 'Error', badge: 'bg-red-50 text-red-700 dark:bg-red-900/30 dark:text-red-300' },
}

/** A step kind's word and badge colours; a kind the harness adds later reads as itself. */
export function codingStepKind(kind: string): CodingStepKind {
  return STEP_KINDS[kind.toLowerCase()] ?? { label: kind, badge: NEUTRAL }
}

export interface CodingRunDoneEvent {
  runId?: number
  status?: string
  outcome?: string | null
}

export interface UseCodingRunSteps {
  /** In seq order, each seq once. */
  steps: Ref<CodingStep[]>
  /** The catch-up read failed; live steps still arrive. */
  loadError: Ref<string | null>
  /** The catch-up read answered, steps or none. */
  loaded: Ref<boolean>
}

/**
 * A coding run's steps from two sources: on mount, `GET /api/subagent-runs/{runId}/steps` replays every step recorded
 * so far, so a page opened mid-run still shows its history, and `codingrun.step` events append the tail. The bus is
 * subscribed before the replay, so no live step is lost in the gap, and the seq dedup reconciles an event that lands
 * during the replay.
 */
export function useCodingRunSteps(runId: number, on: {
  /** Each step as it joins the list, replayed ones included. */
  step?: (step: CodingStep) => void
  done?: (event: CodingRunDoneEvent) => void
} = {}): UseCodingRunSteps {
  const steps = ref<CodingStep[]>([])
  const seen = new Set<number>()
  const loadError = ref<string | null>(null)
  const loaded = ref(false)

  function ingest(step: CodingStep): void {
    if (seen.has(step.seq)) return
    seen.add(step.seq)
    const arr = steps.value
    let i = arr.length
    while (i > 0 && arr[i - 1]!.seq > step.seq) i--
    arr.splice(i, 0, step)
    steps.value = [...arr]
    on.step?.(step)
  }

  const { onEvent } = useEventBus()
  // One wildcard subscription takes both codingrun.step and codingrun.done; the type arrives as the second argument.
  onEvent('codingrun.*', (data, type) => {
    if ((data as { runId?: number } | null)?.runId !== runId) return
    if (type === 'codingrun.done') {
      on.done?.(data as CodingRunDoneEvent)
      return
    }
    const parsed = CodingStepSchema.safeParse(data)
    if (parsed.success) ingest(parsed.data)
  })

  onMounted(async () => {
    try {
      const replay = await fetchParsed(`/api/subagent-runs/${runId}/steps`, CodingStepsSchema)
      for (const step of replay) ingest(step)
    }
    catch (e: unknown) {
      loadError.value = e instanceof Error ? e.message : 'Failed to load coding-run history.'
    }
    finally {
      loaded.value = true
    }
  })

  return { steps, loadError, loaded }
}
