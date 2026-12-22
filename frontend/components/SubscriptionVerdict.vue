<script setup lang="ts">
// One window's money's-worth verdict and its tip (M6-02, M6-03). The state is said in words and by its icon, and the tint
// only repeats it (WCAG 1.4.1); built as SUBAGENT_STATUS_BADGE builds a status, a shade darker for the text.
import { CheckCircleIcon, QuestionMarkCircleIcon, XCircleIcon } from '@heroicons/vue/16/solid'
import TextTip from '~/components/TextTip.vue'
import {
  bound, formatDay, formatDays, formatSpan, formatTokensCompact, money, ratio, signedMoney, verdictKind, windowTitle,
  type SubscriptionWindow,
} from '~/utils/subscription-value'
import { formatDateTime } from '~/utils/schedule'

const props = defineProps<{
  window: SubscriptionWindow
  monthlyUsd: number
  startedAt: string | null
  displayName: string
  /** Who publishes the rates, "Ollama" for Ollama Cloud. */
  publisher: string
}>()

const LOOK = {
  'worth': {
    label: 'Worth it',
    icon: CheckCircleIcon,
    box: 'bg-emerald-100 dark:bg-emerald-400/10 border-emerald-300 dark:border-emerald-400/20',
    text: 'text-emerald-800 dark:text-emerald-300',
  },
  'not-worth': {
    label: 'Not worth it',
    icon: XCircleIcon,
    box: 'bg-red-100 dark:bg-red-400/10 border-red-300 dark:border-red-400/20',
    text: 'text-red-800 dark:text-red-300',
  },
  'cant-tell': {
    label: 'Can\'t tell',
    icon: QuestionMarkCircleIcon,
    box: 'bg-amber-100 dark:bg-amber-400/10 border-amber-300 dark:border-amber-400/20',
    text: 'text-amber-800 dark:text-amber-300',
  },
} as const

const look = computed(() => LOOK[verdictKind(props.window)])
const value = computed(() => props.window.value ?? 0)
const net = computed(() => value.value - props.window.fee)
const figures = computed(() =>
  `${bound(props.window)}${ratio(value.value, props.window.fee)} · ${bound(props.window)}${signedMoney(net.value)}`)

const windowLabel = computed(() => windowTitle(props.window, props.startedAt))

const startLine = computed(() => {
  const w = props.window
  if (w.startKind === 'start-date' && props.startedAt) return `Since your subscription began, ${formatDay(props.startedAt)}.`
  if (w.startKind === 'first-turn') {
    return `Since the first ${props.displayName} turn, ${formatDay(w.from)}: set a subscription start date for an exact figure.`
  }
  if (w.startKind === 'earliest-turn') {
    return `No ${props.displayName} turn yet, so since the first recorded turn of any provider, ${formatDay(w.from)}: `
      + 'set a subscription start date for an exact figure.'
  }
  if (w.startKind === 'reset') return `Since Chat Cost was last reset, ${formatDateTime(w.from)}.`
  return null
})
</script>

<template>
  <TextTip
    :testid="`verdict-${window.key}`"
    align="start"
    side="bottom"
    content-class="w-80 max-w-[calc(100vw-16px)]"
    :trigger-class="`block w-full h-full border px-2.5 py-2 text-left ${look.box}`"
  >
    <span class="flex flex-wrap items-center justify-between gap-x-2 gap-y-0.5">
      <span
        class="text-xs font-medium text-fg-primary"
        data-testid="verdict-label"
      >{{ windowLabel }}</span>
      <span
        class="inline-flex items-center gap-1 text-xs font-semibold"
        :class="look.text"
        data-testid="verdict-state"
      >
        <component
          :is="look.icon"
          class="size-4 shrink-0"
          aria-hidden="true"
        />{{ look.label }}
      </span>
    </span>
    <span
      class="mt-1 block font-mono text-sm text-fg-strong"
      data-testid="verdict-figures"
    >{{ figures }}</span>
    <span
      class="block font-mono text-xs text-fg-primary"
      data-testid="verdict-amounts"
    >{{ bound(window) }}{{ money(value) }} vs {{ money(window.fee) }}</span>
    <template #content>
      <div
        class="space-y-1.5"
        :data-testid="`verdict-tip-${window.key}`"
      >
        <p class="font-medium text-fg-strong">
          {{ windowLabel }}: {{ look.label }}
        </p>
        <dl class="grid grid-cols-[auto_1fr] gap-x-3 font-mono">
          <dt class="font-sans">
            At {{ publisher }}'s rates
          </dt>
          <dd class="text-right">
            {{ bound(window) }}{{ money(value) }}
          </dd>
          <dt class="font-sans">
            Fee
          </dt>
          <dd class="text-right">
            {{ money(window.fee) }}
          </dd>
          <dt class="font-sans">
            Ratio · net
          </dt>
          <dd class="text-right">
            {{ figures }}
          </dd>
        </dl>
        <p v-if="window.startKind === 'none'">
          No turn has been recorded yet, so this window has no fee to weigh yet.
        </p>
        <p v-else>
          {{ formatSpan(window.from, window.to) }}, {{ formatDays(window.days) }} days; the fee is
          {{ money(monthlyUsd) }}/mo × {{ formatDays(window.days) }} ÷ 30.
          <template v-if="startLine">
            {{ startLine }}
          </template>
        </p>
        <p v-if="window.tokens === 0 && window.startKind === 'none'">
          No {{ displayName }} turns yet.
        </p>
        <p v-else-if="window.tokens === 0">
          No {{ displayName }} turns in these {{ formatDays(window.days) }} days, so nothing offsets the fee.
        </p>
        <p v-else-if="window.unpricedTokens > 0">
          {{ formatTokensCompact(window.unpricedTokens) }} tokens on {{ window.unpricedModels.join(', ') }} have no
          published price and are left out, so the value is at least this.
        </p>
        <p v-else>
          Every token is priced: {{ window.turns.toLocaleString('en-US') }} turns, {{ formatTokensCompact(window.tokens) }} tokens.
        </p>
        <p class="text-fg-muted">
          JClaw's turns only: use of the same {{ displayName }} account outside JClaw is not in the value. Fleet-wide:
          the agent and channel filters do not change it.
        </p>
      </div>
    </template>
  </TextTip>
</template>
