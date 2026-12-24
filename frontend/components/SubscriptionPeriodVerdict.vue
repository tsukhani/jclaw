<script setup lang="ts">
// A credit plan's billing-period verdict: the provider's own count of the credit spent against the fee so far. The count
// is the provider's, not an estimate, so it is never Can't tell. It is the whole account's, every key's, as its chip
// says; this instance's part of it is the card's share section (JF-1428).
import ScopeChip from '~/components/ScopeChip.vue'
import TextTip from '~/components/TextTip.vue'
import { formatDateTime } from '~/utils/schedule'
import {
  formatDay, formatDays, formatSpan, money, ratio, signedMoney, VERDICT_LOOK, type BillingPeriod,
} from '~/utils/subscription-value'

const props = defineProps<{
  period: BillingPeriod
  monthlyUsd: number
  displayName: string
  /** Who counts the credit and publishes the rates, "Ollama" for Ollama Cloud. */
  publisher: string
  /** The zone Settings shows times in, which names when charging began. */
  zone: string
  /** The provider's swatch, which the scope chip draws. */
  swatchClass: string
}>()

const look = computed(() => VERDICT_LOOK[props.period.kind])
const figures = computed(() =>
  `${ratio(props.period.spent, props.period.feeSoFar)} · ${signedMoney(props.period.spent - props.period.feeSoFar)}`)
const label = computed(() => {
  const p = props.period
  return p.periodDays === null
    ? `Billing period · ${formatDays(p.elapsedDays)} days`
    : `Billing period · ${formatDays(p.elapsedDays)} of ${formatDays(p.periodDays)} days`
})
const span = computed(() => {
  const p = props.period
  return p.until ? formatSpan(p.from, p.until) : `Since ${formatDay(p.from)}`
})
const charged = computed(() => {
  const p = props.period
  return p.chargedFrom && p.chargedDays !== undefined
    ? { at: formatDateTime(p.chargedFrom, props.zone), days: p.chargedDays }
    : null
})
</script>

<template>
  <TextTip
    testid="verdict-period"
    align="start"
    side="bottom"
    content-class="w-80 max-w-[calc(100vw-16px)]"
    :trigger-class="`block w-full border px-2.5 py-2 text-left ${look.box}`"
  >
    <span class="flex flex-wrap items-center justify-between gap-x-2 gap-y-0.5">
      <span class="inline-flex flex-wrap items-center gap-2">
        <span
          class="text-xs font-medium text-fg-primary"
          data-testid="verdict-label"
        >{{ label }}</span>
        <ScopeChip
          scope="account"
          :swatch-class="swatchClass"
        />
      </span>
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
    >{{ money(period.spent) }} spent vs {{ money(period.feeSoFar) }} {{ charged ? `fee since charging began ${charged.at}` : 'fee so far' }}</span>
    <template #content>
      <div
        class="space-y-1.5"
        data-testid="verdict-tip-period"
      >
        <p class="font-medium text-fg-strong">
          {{ label }}: {{ look.label }}
        </p>
        <dl class="grid grid-cols-[auto_1fr] gap-x-3 font-mono">
          <dt class="font-sans">
            Credit spent
          </dt>
          <dd class="text-right">
            {{ money(period.spent) }}
          </dd>
          <dt class="font-sans">
            {{ charged ? 'Fee since charging began' : 'Fee so far' }}
          </dt>
          <dd class="text-right">
            {{ money(period.feeSoFar) }}
          </dd>
          <dt class="font-sans">
            Ratio · net
          </dt>
          <dd class="text-right">
            {{ figures }}
          </dd>
        </dl>
        <p v-if="charged">
          {{ span }}, {{ formatDays(period.elapsedDays) }} days so far. {{ publisher }} began charging this account in
          dollars on {{ charged.at }}, so the fee counts from then: {{ money(monthlyUsd) }}/mo × {{ charged.days.toFixed(2) }}
          ÷ 30.
        </p>
        <p v-else>
          {{ span }}, {{ formatDays(period.elapsedDays) }} days so far; the fee so far is {{ money(monthlyUsd) }}/mo ×
          {{ formatDays(period.elapsedDays) }} ÷ 30.
        </p>
        <p>
          Credit spent is {{ publisher }}'s own count of the plan's included credit used this period,
          {{ money(period.spent) }} of {{ money(period.allowance) }}, for the whole account: every key and device, use
          outside JClaw included. It is {{ publisher }}'s own count, not an estimate, so this verdict is never Can't tell.
        </p>
      </div>
    </template>
  </TextTip>
</template>
