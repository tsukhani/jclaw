<script setup lang="ts">
import {
  ArrowDownTrayIcon,
  ChatBubbleOvalLeftEllipsisIcon,
} from '@heroicons/vue/24/outline'
import type { ConfigResponse, Conversation, ConversationCompaction, Message } from '~/types/api'
import { fetchConversationMessages, fetchSideAnswerUsage } from '~/utils/conversation-messages'
import { BEFORE_FIRST_MESSAGE, placeSummaryMarkers, summaryMarkdown } from '~/utils/summary-markers'
import ConversationReply from '~/components/ConversationReply.vue'
import ConversationSummaryMarker from '~/components/ConversationSummaryMarker.vue'
import ConversationTags from '~/components/ConversationTags.vue'
import ConversationLinks from '~/components/ConversationLinks.vue'
import BilledCostChip from '~/components/BilledCostChip.vue'
import CostAmount from '~/components/CostAmount.vue'
import TextTip from '~/components/TextTip.vue'
import {
  addToBilledSplit, computeUsageCostBreakdown, emptyBilledSplit, formatBilledSplit, turnCost, turnTokens, usageParts,
  type MessageUsage,
} from '~/utils/usage-cost'
import { FIGURE_TRIGGER } from '~/utils/subscription-value'
import { routeClassLabel, routeDescription } from '~/utils/model-route'
import { syncVisualEnabled } from '~/utils/visual/spec'
import { requestLabels, steeredOf, wordsOf } from '~/utils/steered-message'
import { includedLabel, includedOf } from '~/utils/included-answer'

const providerLabelOf = useProviderLabels()

const route = useRoute()
const router = useRouter()
const id = Number(route.params.id)

const { data: configData } = useFetch<ConfigResponse>('/api/config')
watch(configData, syncVisualEnabled, { immediate: true })

const conversation = ref<Conversation | null>(null)
const messages = ref<Message[]>([])
const compactions = ref<ConversationCompaction[]>([])
const sideAnswerUsages = ref<MessageUsage[]>([])

try {
  // JCLAW-171: fetch the specific conversation by id. The previous
  // pattern asked the list endpoint for {@code ?id=N}, but that
  // parameter is silently ignored — the list returned the most-recent
  // conversation instead, so the metadata header pointed at the wrong
  // row even though the message body underneath was correct.
  const [convo, msgs, summaries, sideAnswers] = await Promise.all([
    $fetch<Conversation>(`/api/conversations/${id}`),
    fetchConversationMessages(id),
    // A transcript without its summaries still reads; one that fails to load leaves the markers out.
    $fetch<ConversationCompaction[]>(`/api/conversations/${id}/compactions`).catch(() => []),
    // Likewise its side answers: unread, the totals are the replies' alone and no side-answer count shows.
    fetchSideAnswerUsage(id).catch(() => []),
  ])
  conversation.value = convo ?? null
  messages.value = msgs ?? []
  compactions.value = summaries ?? []
  sideAnswerUsages.value = (sideAnswers ?? []).map(row => row.usage)
}
catch {
  // handled by empty state below
}

const summaryMarkers = computed(() => placeSummaryMarkers(messages.value, compactions.value))

// Chat's summary dividers link here as #summary-<n>. The layout scrolls <main>, not the window, so the router's own
// hash scroll never reaches the marker: this page brings it into view, open.
const targetedSummary = Number(/^#summary-(\d+)$/.exec(route.hash)?.[1] ?? Number.NaN)
onMounted(() => {
  if (Number.isNaN(targetedSummary)) return
  void nextTick(() => {
    const marker = document.getElementById(`summary-${targetedSummary}`)
    // Centred, a summary taller than the window opened with its heading above the top edge.
    marker?.scrollIntoView?.({ block: 'start' })
    marker?.querySelector('button')?.focus({ preventScroll: true })
  })
})

function tokenTotals(usages: MessageUsage[]) {
  let inputTokens = 0
  let outputTokens = 0
  let cachedTokens = 0
  let totalDurationMs = 0
  let totalOutputTokens = 0
  for (const turn of usages) {
    const tokens = turnTokens(turn)
    inputTokens += tokens.prompt
    outputTokens += tokens.completion
    cachedTokens += tokens.cached
    if (turn.durationMs > 0 && tokens.completion > 0) {
      totalDurationMs += turn.durationMs
      totalOutputTokens += tokens.completion
    }
  }
  return { inputTokens, outputTokens, cachedTokens, totalDurationMs, totalOutputTokens }
}

function costTotals(usages: MessageUsage[]) {
  let totalCost = 0
  let listCost = 0
  let hypotheticalCost = 0
  let hasCost = false
  let hasListCost = false
  const costSplit = emptyBilledSplit()
  for (const usage of usages.flatMap(usageParts)) {
    const cost = turnCost(usage)
    addToBilledSplit(costSplit, usage, cost)
    if (cost.amount !== null) {
      totalCost += cost.amount
      hasCost = true
    }
    const breakdown = computeUsageCostBreakdown(usage)
    if (breakdown) {
      listCost += breakdown.total
      // Re-price every input token at the uncached rate to get the cost
      // this turn *would* have been without caching.
      hypotheticalCost
        += ((usage.prompt || 0) / 1_000_000) * breakdown.effectivePromptPrice
          + breakdown.outputCost
      hasListCost = true
    }
  }
  return { totalCost, listCost, hypotheticalCost, hasCost, hasListCost, costSplit }
}

const conversationStats = computed(() => {
  // The side answers' calls are billed as the replies' are, each on the prices of the model that answered, and a
  // fallback's calls on its own model's (JF-1251).
  const usages = [...messages.value.flatMap(msg => (msg.usage ? [msg.usage] : [])), ...sideAnswerUsages.value]
  const { inputTokens, outputTokens, cachedTokens, totalDurationMs, totalOutputTokens } = tokenTotals(usages)
  const { totalCost, listCost, hypotheticalCost, hasCost, hasListCost, costSplit } = costTotals(usages)

  const avgTokPerSec = totalDurationMs > 0
    ? (totalOutputTokens / totalDurationMs) * 1000
    : null

  // Caching's saving is a list-price figure on both sides, whatever the turns were billed.
  const savings = hasListCost ? hypotheticalCost - listCost : 0
  const savingsPct = hasListCost && hypotheticalCost > 0
    ? (savings / hypotheticalCost) * 100
    : 0

  return {
    inputTokens,
    outputTokens,
    cachedTokens,
    avgTokPerSec,
    totalCost: hasCost ? totalCost : null,
    costSplit,
    savings: hasListCost && savings > 0 ? savings : null,
    savingsPct,
    sideAnswerCount: sideAnswerUsages.value.length,
  }
})

/**
 * Latest assistant turn at or before {@code idx}, used to detect a
 * mid-conversation model change. Mirrors {@code chat.vue}'s logic so the
 * "Switched to X" divider lands at the same boundaries on the detail page.
 */
function previousAssistantUsage(idx: number) {
  for (let i = idx - 1; i >= 0; i--) {
    const m = messages.value[i]
    if (m && m.role === 'assistant' && m.usage) return m.usage
  }
  return null
}

function shouldShowModelSwitchIndicator(idx: number): boolean {
  const msg = messages.value[idx]
  if (!msg || msg.role !== 'assistant' || !msg.usage?.modelId) return false
  const prior = previousAssistantUsage(idx)
  if (!prior || !prior.modelId) return false
  // JCLAW-1222: routed turns change model by design, and each names its own route below.
  if (msg.usage.route && prior.route) return false
  return prior.modelId !== msg.usage.modelId || prior.modelProvider !== msg.usage.modelProvider
}

function formatModelLabel(msg: Message): string {
  const u = msg.usage
  if (!u) return '?'
  return u.modelProvider ? `${providerLabelOf(u.modelProvider)}/${u.modelId ?? '?'}` : (u.modelId ?? '?')
}

function exportConversation() {
  const c = conversation.value
  if (!c) return
  const header = [
    `# ${c.preview || 'Conversation'}`,
    '',
    `- **Channel:** ${c.channelType}`,
    `- **Agent:** ${c.agentName}`,
    `- **Peer:** ${c.peerId || '—'}`,
    `- **Created:** ${new Date(c.createdAt).toLocaleString()}`,
    `- **Updated:** ${new Date(c.updatedAt).toLocaleString()}`,
    '',
    '---',
    '',
  ].join('\n')

  const markersAt = (idx: number) => (summaryMarkers.value.get(idx) ?? []).map(summaryMarkdown)
  const body = [
    ...markersAt(BEFORE_FIRST_MESSAGE),
    ...messages.value.flatMap((m, idx) => {
      const ts = new Date(m.createdAt).toLocaleString()
      // A steered Ask's content is the framing the model was sent; the operator wrote only the words under it.
      const labels = requestLabels(m)
      const said = labels.length ? `${m.role} (${labels.join(' · ')})` : m.role
      return [`## ${said} — ${ts}\n\n${wordsOf(m) || '(tool call)'}\n`, ...markersAt(idx)]
    }),
  ].join('\n')

  const blob = new Blob([header + body], { type: 'text/markdown' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = `conversation-${c.id}.md`
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(url)
}
</script>

<template>
  <div>
    <button
      class="text-xs text-fg-muted hover:text-fg-strong transition-colors mb-4"
      @click="router.push('/conversations')"
    >
      &larr; Back to conversations
    </button>

    <h1
      v-if="!conversation"
      class="text-center text-fg-muted py-12"
    >
      Conversation not found.
    </h1>

    <template v-else>
      <!--
        JCLAW-176: restructured header. Three visually distinct zones stacked
        in a single bordered card so each conceptual layer reads on its own:

          1. Title zone  — preview text + secondary "{agent} · {channel}"
             context line, with the action icons pinned on the right. Sets
             itself apart from the metadata via a real bottom border.
          2. Identity zone — six-cell definition-list grid for the conversation's
             fixed metadata (channel, agent, peer, messages, created, updated).
          3. Usage zone — same grid shape for the aggregated token/cost stats,
             on a tinted surface so the "this is about cost, not identity"
             grouping lands visually without another heading.

        Each cell uses small-caps label over mono value so the 12 items read
        as discrete key/value pairs rather than an inline run-on sentence.
      -->
      <div class="bg-surface-elevated border border-border rounded-md mb-4">
        <!-- Title zone -->
        <div class="flex items-start justify-between gap-4 p-4 border-b border-border">
          <div class="min-w-0">
            <h1 class="text-lg font-semibold text-fg-strong truncate">
              {{ conversation.preview || 'Conversation' }}
            </h1>
            <p class="mt-0.5 text-xs text-fg-muted">
              <span class="font-mono text-fg-primary">{{ conversation.agentName }}</span>
              <span class="mx-1.5">·</span>
              <span>{{ conversation.channelType }}</span>
            </p>
            <!-- A subagent's conversation takes no tags: the server refuses them. -->
            <ConversationTags
              v-if="conversation.parentConversationId == null"
              class="mt-2"
              :conversation-id="id"
              :tags="conversation.tags ?? []"
              editing
              @update:tags="tags => { if (conversation) conversation.tags = tags }"
            />
          </div>
          <div class="flex items-center gap-1 shrink-0">
            <NuxtLink
              :to="`/chat?conversation=${id}`"
              class="p-1.5 text-fg-muted hover:text-fg-strong transition-colors"
              title="Open in Chat"
            >
              <ChatBubbleOvalLeftEllipsisIcon
                class="w-5 h-5"
                aria-hidden="true"
              />
            </NuxtLink>
            <button
              class="p-1.5 text-fg-muted hover:text-fg-strong transition-colors"
              title="Export conversation as Markdown"
              @click="exportConversation"
            >
              <ArrowDownTrayIcon
                class="w-5 h-5"
                aria-hidden="true"
              />
            </button>
          </div>
        </div>

        <!-- Identity zone -->
        <dl class="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-6 gap-4 p-4">
          <div>
            <dt class="text-xs font-medium uppercase tracking-wider text-fg-muted">
              Channel
            </dt>
            <dd class="mt-1 text-sm font-mono text-fg-primary truncate">
              {{ conversation.channelType }}
            </dd>
          </div>
          <div>
            <dt class="text-xs font-medium uppercase tracking-wider text-fg-muted">
              Agent
            </dt>
            <dd class="mt-1 text-sm font-mono text-fg-primary truncate">
              {{ conversation.agentName }}
            </dd>
          </div>
          <div>
            <dt class="text-xs font-medium uppercase tracking-wider text-fg-muted">
              Peer
            </dt>
            <dd class="mt-1 text-sm font-mono text-fg-primary truncate">
              {{ conversation.peerId || '—' }}
            </dd>
          </div>
          <div>
            <dt class="text-xs font-medium uppercase tracking-wider text-fg-muted">
              Messages
            </dt>
            <dd class="mt-1 text-sm font-mono text-fg-primary tabular-nums">
              {{ conversation.messageCount }}
            </dd>
          </div>
          <div>
            <dt class="text-xs font-medium uppercase tracking-wider text-fg-muted">
              Created
            </dt>
            <dd class="mt-1 text-sm font-mono text-fg-primary tabular-nums">
              {{ new Date(conversation.createdAt).toLocaleString() }}
            </dd>
          </div>
          <div>
            <dt class="text-xs font-medium uppercase tracking-wider text-fg-muted">
              Updated
            </dt>
            <dd class="mt-1 text-sm font-mono text-fg-primary tabular-nums">
              {{ new Date(conversation.updatedAt).toLocaleString() }}
            </dd>
          </div>
        </dl>

        <!-- A subagent's conversation takes no links: the server refuses them. -->
        <ConversationLinks
          v-if="conversation.parentConversationId == null"
          class="p-4 border-t border-border"
          :conversation-id="id"
          :links="conversation.links ?? []"
          @update:links="links => { if (conversation) conversation.links = links }"
        />

        <!-- Usage zone -->
        <dl
          v-if="conversationStats.inputTokens > 0"
          class="grid grid-cols-2 sm:grid-cols-3 lg:grid-cols-6 gap-4 p-4 border-t border-border bg-muted/40"
        >
          <div>
            <dt class="text-xs font-medium uppercase tracking-wider text-fg-muted">
              Input tokens
            </dt>
            <dd class="mt-1 text-sm font-mono text-fg-primary tabular-nums">
              {{ conversationStats.inputTokens.toLocaleString() }}
            </dd>
          </div>
          <div v-if="conversationStats.cachedTokens > 0">
            <dt class="text-xs font-medium uppercase tracking-wider text-fg-muted">
              Cached
            </dt>
            <dd class="mt-1 text-sm font-mono text-amber-700 dark:text-amber-400 tabular-nums">
              <TextTip
                :text="`${conversationStats.cachedTokens.toLocaleString()} of ${conversationStats.inputTokens.toLocaleString()} input tokens served from prompt cache`"
                testid="cached-tip-trigger"
                align="start"
                :trigger-class="FIGURE_TRIGGER"
              >
                {{ conversationStats.cachedTokens.toLocaleString() }}
              </TextTip>
            </dd>
          </div>
          <div>
            <dt class="text-xs font-medium uppercase tracking-wider text-fg-muted">
              Output tokens
            </dt>
            <dd class="mt-1 text-sm font-mono text-fg-primary tabular-nums">
              {{ conversationStats.outputTokens.toLocaleString() }}
            </dd>
          </div>
          <div v-if="conversationStats.avgTokPerSec">
            <dt class="text-xs font-medium uppercase tracking-wider text-fg-muted">
              Avg speed
            </dt>
            <dd class="mt-1 text-sm font-mono text-fg-primary tabular-nums">
              {{ conversationStats.avgTokPerSec.toFixed(1) }} <span class="text-fg-muted">tok/s</span>
            </dd>
          </div>
          <div v-if="conversationStats.totalCost !== null">
            <dt class="text-xs font-medium uppercase tracking-wider text-fg-muted">
              Cost
            </dt>
            <dd class="mt-1 flex flex-wrap items-baseline gap-1.5">
              <CostAmount :breakdown="formatBilledSplit(conversationStats.costSplit) ?? ''">
                <span class="text-sm font-mono text-emerald-700 dark:text-emerald-400 tabular-nums">{{ conversationStats.totalCost < 0.0001 ? '< $0.0001' : '$' + conversationStats.totalCost.toFixed(4) }}</span>
              </CostAmount>
              <BilledCostChip
                :split="conversationStats.costSplit"
                aggregate
              />
            </dd>
          </div>
          <div v-if="conversationStats.savings !== null">
            <dt class="text-xs font-medium uppercase tracking-wider text-fg-muted">
              Saved
            </dt>
            <dd class="mt-1 text-sm font-mono text-emerald-700 dark:text-emerald-400 tabular-nums">
              <TextTip
                :text="`Estimated savings vs. paying full input rate for every token (${conversationStats.savingsPct.toFixed(0)}% off)`"
                testid="savings-tip-trigger"
                align="start"
                :trigger-class="FIGURE_TRIGGER"
              >
                {{ conversationStats.savings < 0.0001 ? '< $0.0001' : '$' + conversationStats.savings.toFixed(4) }}
                <span class="text-fg-muted">({{ conversationStats.savingsPct.toFixed(0) }}%)</span>
              </TextTip>
            </dd>
          </div>
          <div v-if="conversationStats.sideAnswerCount > 0">
            <dt class="text-xs font-medium uppercase tracking-wider text-fg-muted">
              Side answers
            </dt>
            <dd class="mt-1 text-sm font-mono text-fg-primary tabular-nums">
              <TextTip
                text="Side questions asked with /btw. Their tokens and cost are in these totals."
                testid="side-answers-tip-trigger"
                align="start"
                :trigger-class="FIGURE_TRIGGER"
              >
                {{ conversationStats.sideAnswerCount.toLocaleString() }}
              </TextTip>
            </dd>
          </div>
        </dl>
      </div>

      <div class="space-y-3">
        <ConversationSummaryMarker
          v-for="marker in summaryMarkers.get(BEFORE_FIRST_MESSAGE) ?? []"
          :key="`summary-${marker.compaction.id}`"
          :marker="marker"
          :agent-id="conversation?.agentId ?? null"
          :targeted="marker.number === targetedSummary"
        />
        <template
          v-for="(msg, msgIdx) in messages"
          :key="msg.id"
        >
          <!-- JCLAW-108 parity: divider when two adjacent assistant messages
               ran on different models, mirrored from the live chat page so
               mid-conversation /model switches are visible in the historical
               transcript too. -->
          <div
            v-if="shouldShowModelSwitchIndicator(msgIdx)"
            class="flex items-center gap-3 text-xs text-fg-muted select-none"
          >
            <span class="flex-1 border-t border-border-subtle" />
            <span class="whitespace-nowrap">Switched to {{ formatModelLabel(msg) }}</span>
            <span class="flex-1 border-t border-border-subtle" />
          </div>
          <div :class="msg.role === 'user' ? 'ml-16' : msg.role === 'tool' ? 'ml-8' : ''">
            <div class="flex items-center gap-2 mb-0.5">
              <span class="text-xs font-mono text-fg-muted">{{ msg.role }}</span>
              <span
                v-if="steeredOf(msg)"
                data-testid="message-steered"
                class="text-xs text-fg-muted"
              >{{ steeredOf(msg)!.label }}</span>
              <span
                v-if="includedOf(msg)"
                data-testid="message-included"
                class="text-xs text-fg-muted"
              >{{ includedLabel(includedOf(msg)!) }}</span>
              <span class="text-xs text-fg-muted">{{ new Date(msg.createdAt).toLocaleTimeString() }}</span>
              <span
                v-if="msg.role === 'assistant' && msg.usage?.modelId"
                class="text-xs font-mono text-fg-muted"
                :title="msg.usage.route ? routeDescription(msg.usage.route, providerLabelOf) : `Generated by ${formatModelLabel(msg)}`"
              >
                · {{ formatModelLabel(msg) }}<template v-if="msg.usage.route"> (auto: {{ routeClassLabel(msg.usage.route) }}{{ msg.usage.route.failover ? ', failover' : '' }})</template>
              </span>
            </div>
            <!-- Assistant replies render as chat renders them, math included; user and tool rows stay
                 raw, as chat keeps user input out of the HTML path. -->
            <ConversationReply
              v-if="msg.role === 'assistant' && msg.content"
              :content="msg.content"
              :agent-id="conversation?.agentId ?? null"
            />
            <div
              v-else
              data-testid="message-body-raw"
              class="bg-muted border border-border px-3 py-2 text-sm text-fg-primary whitespace-pre-wrap break-words"
            >
              {{ wordsOf(msg) || '(tool call)' }}
            </div>
          </div>
          <ConversationSummaryMarker
            v-for="marker in summaryMarkers.get(msgIdx) ?? []"
            :key="`summary-${marker.compaction.id}`"
            :marker="marker"
            :agent-id="conversation?.agentId ?? null"
            :targeted="marker.number === targetedSummary"
          />
        </template>
      </div>
    </template>
  </div>
</template>
