import { computed, ref, shallowRef, watch, type ComputedRef, type Ref } from 'vue'
import {
  computeConversationCost, formatBilledSplit, formatConversationCost, formatConversationCostTooltip, mergeBilledSplits,
  turnTokens, type BilledSplit, type MessageUsage,
} from '~/utils/usage-cost'
import type { Message } from '~/types/api'
import type { MessageUsageRow } from '~/utils/conversation-messages'

/**
 * Token-usage + cost meter for the chat header (JCLAW-690 stage 5f; behaviour
 * extracted verbatim from pages/chat.vue). Derives the ChatContextMeter's
 * numbers (latest-turn usage, cumulative tokens, running cost) and the
 * per-row "switched model" divider predicate (JCLAW-108) off displayMessages.
 * Pure read-derivation — the replies' usage is collected for the cost only when
 * streaming is idle, so a long turn doesn't re-walk the message list per token.
 * The conversation's `/btw` side answers count in its tokens and cost too (JF-729).
 */
export interface UseChatUsageMeter {
  shouldShowModelSwitchIndicator: (idx: number) => boolean
  latestAssistantUsage: ComputedRef<MessageUsage | null>
  /** What the context meter shows: the latest turn's final call, not its per-round sums. */
  contextUsage: ComputedRef<ContextUsage>
  conversationCumulativeTokens: ComputedRef<number>
  conversationCostSummary: ComputedRef<ConversationCostSummary | null>
}

export interface ConversationCostSummary {
  label: string
  tooltip: string
  /** Replies counted in the cost. */
  turnCount: number
  /** Side answers counted in the cost, beside the replies. */
  sideAnswerCount: number
  split: BilledSplit
}

export interface ContextUsage {
  prompt: number
  completion: number
  reasoning: number
  cached: number
  /** Where the turn's model summarizes, and the window it was worked out on: valid only while that model is selected. */
  compactAt: number | null
  measuredWindow: number | null
}

/**
 * A mid-turn reading: the prompt alone, since the call's completion is already inside the next call's prompt. The
 * summary point, its window and the model they were worked out on are the previous turn's, so the meter keeps its
 * scale while the reply streams.
 */
function liveContextUsage(tokens: number, prior: MessageUsage | null): MessageUsage {
  return {
    prompt: tokens, lastPrompt: tokens, completion: 0, total: tokens, reasoning: 0, cached: 0, durationMs: 0,
    compactAt: prior?.compactAt, contextWindow: prior?.contextWindow, listedWindow: prior?.listedWindow,
    modelProvider: prior?.modelProvider, modelId: prior?.modelId,
  }
}

/**
 * The window the context meter fills toward: the one Settings lists for the selected model, or the smaller one its
 * server reported, which the latest reply on that model ran on while Settings listed what it lists now (JF-1275). A
 * reply's window that Settings set, since changed there, is not read as reported. The server forgets a reported window
 * at a restart or a save of the provider's base URL or models, and this reads the latest reply, so the meter keeps the
 * reported window until the next reply records the one in force.
 */
export function meterWindow(
  usage: MessageUsage | null,
  selected: { providerName: string | null, modelId: string | null },
  listed: number | null,
): number | null {
  const measured = usage?.contextWindow
  if (!measured || usage.listedWindow == null || usage.listedWindow !== (listed ?? 0)) return listed
  if (listed && measured >= listed) return listed
  return usage.modelProvider === selected.providerName && usage.modelId === selected.modelId ? measured : listed
}

export function useChatUsageMeter(
  displayMessages: Ref<Message[]>,
  streaming: Ref<boolean>,
  /** Usage of the conversation's rows older than the loaded ones, oldest first. */
  earlierUsages: Ref<MessageUsageRow[]> = ref([]),
  /** Usage of every `/btw` side answer the conversation paid for. */
  sideAnswerUsages: Ref<MessageUsage[]> = ref([]),
): UseChatUsageMeter {
  /**
   * Walk displayMessages backwards from idx - 1 to find the most recent PRIOR
   * assistant message with usage — i.e. the model that ran the preceding turn.
   * Returns null when no prior assistant turn exists (the conversation is on
   * its first assistant message, or earlier rows predate JCLAW-107).
   */
  function previousAssistantUsage(idx: number): MessageUsage | null {
    for (let i = idx - 1; i >= 0; i--) {
      const prev = displayMessages.value[i]
      if (prev?.role === 'assistant' && prev.usage) return prev.usage
    }
    return earlierUsages.value.at(-1)?.usage ?? null
  }

  /**
   * True when message at idx is an assistant turn whose modelProvider/modelId
   * differs from the previous assistant turn. Drives the "Switched to X"
   * divider between mid-conversation model changes. Not between two routed
   * turns (JCLAW-1222): the router changes model by design, and each of those
   * turns already names its model in its route badge.
   */
  function shouldShowModelSwitchIndicator(idx: number): boolean {
    const msg = displayMessages.value[idx]
    if (msg?.role !== 'assistant' || !msg.usage?.modelId) return false
    const prior = previousAssistantUsage(idx)
    if (!prior?.modelId) return false
    if (msg.usage.route && prior.route) return false
    return prior.modelId !== msg.usage.modelId || prior.modelProvider !== msg.usage.modelProvider
  }

  /**
   * Latest assistant turn's usage block, or null when the conversation has none
   * yet. Drives the top-right context meter's numbers — we show the prompt/
   * completion from the most recent turn because that represents the context
   * about to be resent on the next request. A turn still streaming has no usage
   * yet, so the context its latest call ran on stands in until the usage lands.
   */
  const latestAssistantUsage = computed<MessageUsage | null>(() => {
    const msgs = displayMessages.value ?? []
    for (let i = msgs.length - 1; i >= 0; i--) {
      const m = msgs[i]
      if (m?.role !== 'assistant') continue
      if (m.usage) return m.usage
      if (m._contextTokens) return liveContextUsage(m._contextTokens, previousAssistantUsage(i))
    }
    return null
  })

  // JCLAW-1201: the unprefixed fields sum every call of a tool turn, so on an 8-round turn the
  // prompt read as 8x the context. Rows persisted before the `last` fields exist fall back to the sums.
  const contextUsage = computed<ContextUsage>(() => {
    const u = latestAssistantUsage.value
    return {
      prompt: u?.lastPrompt ?? u?.prompt ?? 0,
      completion: u?.lastCompletion ?? u?.completion ?? 0,
      reasoning: u?.lastReasoning ?? u?.reasoning ?? 0,
      cached: u?.lastCached ?? u?.cached ?? 0,
      compactAt: u?.compactAt ?? null,
      measuredWindow: u?.contextWindow ?? null,
    }
  })

  /**
   * Cumulative tokens billed across the whole conversation: sum of every
   * assistant turn's and side answer's prompt + completion. This double-counts
   * the carried context (each turn re-sends the prior history), which is the
   * right thing for "total since the beginning" — it matches what the operator
   * was actually billed for. Distinct from `latestAssistantUsage` which
   * reports the *current* context size and shrinks after a compaction.
   */
  const conversationCumulativeTokens = computed<number>(() => {
    const msgs = displayMessages.value ?? []
    let total = 0
    const add = (usage: MessageUsage) => {
      const tokens = turnTokens(usage)
      total += tokens.prompt + tokens.completion
    }
    for (const { usage } of earlierUsages.value) add(usage)
    for (const m of msgs) {
      if (m?.role === 'assistant' && m.usage) add(m.usage)
    }
    for (const usage of sideAnswerUsages.value) add(usage)
    return total
  })

  /** The replies' usage as of the last idle moment; null until there was one, so a chat opened mid-reply shows no cost. */
  const replyUsages = shallowRef<MessageUsage[] | null>(null)

  // Collect the replies' usage only when streaming is idle — usage lands at
  // end-of-turn, so any recompute mid-stream would walk every message and call
  // computeConversationCost for an unchanged value. The shallowRef migration
  // on messages already prevents per-token cascades; this watch keeps the
  // recompute off the displayMessages tracking path entirely so the meter
  // stays stable through the streaming → idle transition.
  watch(() => [displayMessages.value, streaming.value, earlierUsages.value] as const, ([msgs, isStreaming, earlier]) => {
    if (isStreaming) return
    replyUsages.value = [
      ...earlier.map(row => row.usage),
      ...(msgs ?? [])
        .filter(m => m.role === 'assistant' && m.usage)
        .map(m => m.usage as MessageUsage),
    ]
  }, { immediate: true })

  /**
   * Running cost summary for the currently open conversation. Honors each turn's
   * and side answer's own embedded pricing so mixed-model conversations (e.g.
   * Kimi → Flash, or a side answer the fallback gave) total correctly. A side
   * answer counts as soon as it lands, since it never waits on the reply that
   * may be streaming. Null when the conversation has neither.
   */
  const conversationCostSummary = computed<ConversationCostSummary | null>(() => {
    const replies = replyUsages.value
    const sideAnswers = sideAnswerUsages.value
    if (replies === null || (replies.length === 0 && sideAnswers.length === 0)) return null
    const replyCost = computeConversationCost(replies)
    const sideCost = computeConversationCost(sideAnswers)
    const label = formatConversationCost({
      total: replyCost.total + sideCost.total,
      turnCount: replyCost.turnCount + sideCost.turnCount,
      perModel: [],
    })
    if (label === null) return null
    const split = mergeBilledSplits(replyCost.split, sideCost.split)
    return {
      label,
      tooltip: [formatBilledSplit(split), formatConversationCostTooltip(replyCost), formatConversationCostTooltip(sideCost, 'side answer')]
        .filter(Boolean).join('\n'),
      turnCount: replyCost.turnCount,
      sideAnswerCount: sideCost.turnCount,
      split,
    }
  })

  return {
    shouldShowModelSwitchIndicator,
    latestAssistantUsage,
    contextUsage,
    conversationCumulativeTokens,
    conversationCostSummary,
  }
}
