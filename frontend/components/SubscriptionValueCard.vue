<script setup lang="ts">
// A subscription with published per-model rates, on Chat Cost (M6-01, JF-1353): whether its fee is worth it in each
// window, and what each model's turns would have cost pay-as-you-go. A group, not a button, since
// its figures are tip triggers and a button cannot hold another (M6 D2). Fleet-wide: the agent and
// channel filters narrow the tables below it, never these figures (D9).
import { InformationCircleIcon } from '@heroicons/vue/16/solid'
import TextTip from '~/components/TextTip.vue'
import SubscriptionPeriodVerdict from '~/components/SubscriptionPeriodVerdict.vue'
import SubscriptionVerdict from '~/components/SubscriptionVerdict.vue'
import type { RouterStatus } from '~/types/api'
import {
  billingPeriod, bound, FIGURE_TRIGGER, formatDay, formatPublishedRate, formatRatePerMillion, formatSpan,
  formatTokensCompact, money, paygRatePerMillion, paysForItselfAt, percent, periodEstimate, verdictWindows, WINDOW_ORDER,
  windowPeriod, windowTitle, type MeasureFrom, type SubscriptionModel, type SubscriptionValue, type SubscriptionWindowKey,
} from '~/utils/subscription-value'

const props = defineProps<{
  sub: SubscriptionValue
  displayName: string
  /** Who publishes the rates: "Ollama" for Ollama Cloud. */
  publisher: string
  selectedWindow: SubscriptionWindowKey
  swatchClass: string
  agentFiltered: boolean
  channelFiltered: boolean
  /** Two subscriptions have usage, so the tables below can be narrowed to this one. */
  filterable: boolean
  pressed: boolean
}>()
const emit = defineEmits<{ toggle: [], measureFromSaved: [] }>()

const TIP = 'w-80 max-w-[calc(100vw-16px)]'

// Lazy, so the status call, which reads ollama.com when its reading is stale, never holds the panel; re-read with each
// cost refresh (every 60 s on the Dashboard), which hands this card a new `sub`, so the credits stay as current as it.
const { data: status, refresh: refreshStatus } = useLazyFetch<RouterStatus>('/api/router/status')
watch(() => props.sub, () => {
  void refreshStatus()
})

const reading = computed(() => {
  const entry = status.value?.providers?.find(p => p.provider === props.sub.provider)
  return entry?.fetchedAt ? entry : null
})
// An allowance is a credit plan; session or weekly windows the older plan, which is not billed at these rates.
const plan = computed<'credit' | 'session' | null>(() => {
  const r = reading.value
  if (!r) return null
  if (r.credit?.allowanceUsd != null) return 'credit'
  return Object.keys(r.windows ?? {}).some(w => w === 'session' || w === 'weekly') ? 'session' : null
})
const planLabel = computed(() => {
  if (plan.value === 'credit') return 'Credit plan · '
  if (plan.value === 'session') return 'Session and weekly plan · '
  return ''
})
const credits = computed(() => {
  const c = reading.value?.credit
  if (plan.value !== 'credit' || c?.allowanceUsd == null || c.includedUsd == null) return null
  return {
    used: Math.max(0, c.allowanceUsd - c.includedUsd),
    allowance: c.allowanceUsd,
    from: c.periodFrom,
    until: c.periodUntil,
  }
})

// Spec decision (c): with no monthly fee there is nothing to weigh the value against.
const hasFee = computed(() => props.sub.monthlyUsd > 0)
// The choice moves the verdicts and JClaw's estimate: the window figures below and Chat Cost's tables keep the windows
// cut at the reset.
const verdicts = computed(() => {
  const windows = verdictWindows(props.sub)
  return WINDOW_ORDER.map(key => windows.find(w => w.key === key)).filter(w => w !== undefined)
})
const win = computed(() =>
  props.sub.windows.find(w => w.key === props.selectedWindow) ?? props.sub.windows[props.sub.windows.length - 1]!)
const allWindow = computed(() => props.sub.windows.find(w => w.key === 'all') ?? null)
// The reading Credits used shows, so the two never disagree.
const billing = computed(() => billingPeriod(props.sub, reading.value))
const zone = computed(() => status.value?.timezone ?? Intl.DateTimeFormat().resolvedOptions().timeZone)
// Credits used and the billing-period row weigh one estimate of JClaw's own turns, measured as the verdicts are.
const estimate = computed(() => periodEstimate(props.sub))
// Measured from the start date, the figures and tables below still bill the windows the reset cuts.
function tablesFrom(key: SubscriptionWindowKey): string | null {
  if (props.sub.measureFrom !== 'start-date' || !props.sub.verdictWindows) return null
  const cut = props.sub.windows.find(w => w.key === key)
  return cut?.startKind === 'reset' ? cut.from : null
}

const MEASURE_FROM_CHOICES: { value: MeasureFrom, label: string }[] = [
  { value: 'start-date', label: 'Your start date' },
  { value: 'reset', label: 'The last reset' },
]
// With no start date, the server measures from the reset whatever the choice, so there is nothing to choose.
const canChooseMeasureFrom = computed(() => hasFee.value && !!props.sub.startedAt)
// The choice just made, shown until the first figures read after it is saved, which then say what is in force.
const choosing = ref<MeasureFrom | null>(null)
const measureFrom = computed<MeasureFrom>(() => choosing.value ?? props.sub.measureFrom)
let clearOnNextSub = false
watch(() => props.sub, () => {
  if (!clearOnNextSub) return
  clearOnNextSub = false
  choosing.value = null
})
const { mutate, loading: measureSaving, error: measureError } = useApiMutation()

async function chooseMeasureFrom(choice: MeasureFrom) {
  if (choice === measureFrom.value || measureSaving.value) return
  choosing.value = choice
  const saved = await mutate('/api/config', {
    method: 'POST',
    body: { key: `provider.${props.sub.provider}.subscriptionMeasureFrom`, value: choice },
  })
  if (saved === null) {
    choosing.value = null
    return
  }
  clearOnNextSub = true
  emit('measureFromSaved')
}

const period = computed(() => windowPeriod(win.value))
const heading = computed(() => windowTitle(win.value, props.sub.startedAt))

const value = computed(() => win.value.value ?? 0)
const effective = computed(() =>
  hasFee.value && win.value.tokens > 0 && win.value.fee > 0 ? win.value.fee / win.value.tokens * 1_000_000 : null)
const payg = computed(() => paygRatePerMillion(win.value))
const paysOff = computed(() => paysForItselfAt(props.sub.monthlyUsd, payg.value))
const monthlyPace = computed(() => (win.value.days > 0 ? win.value.tokens * 30 / win.value.days : null))
// The rest of Ollama's count is use outside JClaw or unpriced turns only while JClaw's own value is below it.
const creditsShortfall = computed(() => {
  const c = credits.value
  const jclaw = estimate.value
  return c !== null && jclaw !== null && jclaw.value < c.used
})

const byModel = computed<SubscriptionModel[]>(() => [...win.value.models].sort((a, b) =>
  (b.value ?? -1) - (a.value ?? -1) || b.tokens - a.tokens || a.modelId.localeCompare(b.modelId)))

function modelRate(m: SubscriptionModel): number | null {
  return paygRatePerMillion(m)
}
function modelPaysOff(m: SubscriptionModel): number | null {
  return paysForItselfAt(props.sub.monthlyUsd, modelRate(m))
}
function unpricedTip(m: SubscriptionModel): string {
  const left = `so its ${formatTokensCompact(m.tokens)} tokens are left out of the value`
  return m.rates === null
    ? `No published price for ${m.modelId}, ${left}: ${props.publisher}'s rate table lists no such model.`
    : `${props.publisher}'s rate table gives no price for the kinds of tokens ${m.modelId} used, ${left}.`
}
function offPeakLine(m: SubscriptionModel): string | null {
  const r = m.offPeakRates
  if (m.offPeakTokens <= 0 || !r) return null
  return `${percent(m.offPeakTokens, m.tokens)} of these tokens ran off-peak, at ${props.publisher}'s off-peak rates `
    + `(${formatPublishedRate(r.input)}, ${formatPublishedRate(r.cachedInput)} and ${formatPublishedRate(r.output)} per 1M; `
    + 'outside 12:00–18:00 UTC on weekdays, and all weekend).'
}

const filterNote = computed(() => {
  if (props.agentFiltered && props.channelFiltered) return 'the agent and channel filters narrow the tables below'
  if (props.agentFiltered) return 'the agent filter narrows the tables below'
  if (props.channelFiltered) return 'the channel filter narrows the tables below'
  return null
})
</script>

<template>
  <fieldset
    :aria-labelledby="`subscription-card-${sub.provider}-name`"
    class="w-full min-w-0 border border-border bg-muted/20 flex items-stretch"
    :data-testid="`subscription-card-${sub.provider}`"
  >
    <div
      data-testid="provider-swatch"
      class="w-1.5 shrink-0"
      :class="swatchClass"
      aria-hidden="true"
    />
    <div class="flex-1 min-w-0 px-3 py-2.5">
      <div class="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-0.5">
        <h3
          :id="`subscription-card-${sub.provider}-name`"
          class="text-xs text-fg-muted uppercase tracking-wide"
        >
          {{ displayName }}
        </h3>
        <span class="flex flex-wrap items-baseline gap-x-3 gap-y-0.5">
          <button
            v-if="filterable"
            type="button"
            class="px-2 py-0.5 text-xs border transition-colors focus:outline-none focus-visible:ring-2 focus-visible:ring-ring"
            :class="pressed ? 'border-fg-muted bg-muted text-fg-strong' : 'border-border text-fg-muted hover:text-fg-strong'"
            :aria-pressed="pressed"
            :data-testid="`subscription-filter-${sub.provider}`"
            @click="emit('toggle')"
          >
            Show only {{ displayName }}
          </button>
          <span
            class="text-xs text-fg-muted"
            data-testid="subscription-plan"
          >{{ planLabel }}{{ hasFee ? `${money(sub.monthlyUsd)}/mo` : 'no monthly fee set' }}</span>
        </span>
      </div>

      <div class="mt-2 flex flex-wrap items-center justify-between gap-x-3 gap-y-1">
        <h4 class="text-xs font-medium text-fg-muted uppercase tracking-wide">
          Money's worth
        </h4>
        <div
          v-if="canChooseMeasureFrom"
          role="group"
          :aria-labelledby="`measure-from-${sub.provider}`"
          class="flex items-center gap-2"
          data-testid="measure-from"
        >
          <span
            :id="`measure-from-${sub.provider}`"
            class="text-xs text-fg-muted"
          >Measure from</span>
          <span class="inline-flex items-center border border-border overflow-hidden">
            <button
              v-for="c in MEASURE_FROM_CHOICES"
              :key="c.value"
              type="button"
              class="px-2 py-0.5 text-xs transition-colors focus:outline-none focus-visible:ring-2 focus-visible:ring-ring"
              :class="measureFrom === c.value ? 'bg-muted text-fg-strong ring-1 ring-inset ring-input' : 'text-fg-muted hover:text-fg-strong'"
              :aria-pressed="measureFrom === c.value"
              :disabled="measureSaving"
              :data-testid="`measure-from-${c.value}`"
              @click="chooseMeasureFrom(c.value)"
            >
              {{ c.label }}
            </button>
          </span>
        </div>
      </div>
      <p
        v-if="measureError"
        role="alert"
        class="mt-1 text-xs text-red-700 dark:text-red-400"
        data-testid="measure-from-error"
      >
        {{ measureError }}
      </p>
      <p
        v-if="!hasFee"
        class="mt-1.5 text-xs text-fg-primary"
        data-testid="no-fee-note"
      >
        No monthly fee is set for {{ displayName }}, so there is nothing to weigh its value against.
        <NuxtLink
          to="/settings?section=providers"
          class="underline underline-offset-2 hover:text-fg-strong"
        >Set the monthly fee</NuxtLink>
        to see whether it is worth it.
      </p>
      <ul
        v-else
        class="mt-1.5 grid grid-cols-1 sm:grid-cols-3 gap-2"
        aria-label="Money's worth by window"
      >
        <li
          v-for="w in verdicts"
          :key="w.key"
        >
          <SubscriptionVerdict
            :window="w"
            :monthly-usd="sub.monthlyUsd"
            :started-at="sub.startedAt"
            :display-name="displayName"
            :publisher="publisher"
            :tables-from="tablesFrom(w.key)"
          />
        </li>
      </ul>
      <div
        v-if="hasFee && billing"
        class="mt-2"
      >
        <SubscriptionPeriodVerdict
          :period="billing"
          :monthly-usd="sub.monthlyUsd"
          :display-name="displayName"
          :publisher="publisher"
          :zone="zone"
        />
      </div>
      <p
        v-if="filterNote"
        class="mt-1.5 text-xs text-fg-primary"
        data-testid="subscription-fleet-note"
      >
        Fleet-wide: {{ filterNote }}, not this card.
      </p>
      <p
        v-if="!sub.startedAt"
        class="mt-1.5 text-xs text-fg-primary"
        data-testid="no-start-date-note"
      >
        <template v-if="allWindow?.startKind === 'first-turn'">
          All time counts from the first {{ displayName }} turn, {{ formatDay(allWindow.from) }}.
        </template>
        <template v-else-if="allWindow?.startKind === 'earliest-turn'">
          No {{ displayName }} turn yet, so All time counts from the first recorded turn of any provider,
          {{ formatDay(allWindow.from) }}.
        </template>
        <template v-else>
          No subscription start date is set.
        </template>
        <NuxtLink
          to="/settings?section=providers"
          class="underline underline-offset-2 hover:text-fg-strong"
        >Set the subscription start date</NuxtLink>
        for an exact figure.
      </p>
      <p
        class="mt-1.5 text-xs text-fg-muted"
        data-testid="subscription-plan-note"
      >
        <template v-if="plan === 'credit'">
          {{ publisher }}'s published rates, which a credit plan spends its credits at.
        </template>
        <template v-else-if="plan === 'session'">
          {{ publisher }}'s published rates. A session and weekly plan is not billed at them: they show what the same
          turns would cost pay-as-you-go.
        </template>
        <template v-else>
          {{ publisher }}'s published rates, per model.
        </template>
      </p>
      <p
        v-if="sub.ratesFetchedAt"
        class="text-xs text-fg-muted"
        data-testid="subscription-rates-read"
      >
        Rates read from {{ publisher }}'s pricing page {{ formatDay(sub.ratesFetchedAt) }}.
      </p>

      <h4
        class="mt-3 text-xs font-medium text-fg-muted uppercase tracking-wide"
        data-testid="subscription-window-heading"
      >
        {{ heading }}
      </h4>
      <dl
        class="mt-1.5 grid grid-cols-2 lg:grid-cols-4 gap-x-6 gap-y-2"
        data-testid="subscription-window-figures"
      >
        <div v-if="hasFee">
          <dt class="text-xs text-fg-muted">
            Fee
          </dt>
          <dd
            class="mt-0.5 font-mono text-sm text-fg-primary"
            data-testid="subscription-fee"
          >
            {{ money(win.fee) }}
          </dd>
        </div>
        <div>
          <dt class="text-xs text-fg-muted">
            At {{ publisher }}'s rates
          </dt>
          <dd
            class="mt-0.5 font-mono text-sm text-fg-primary"
            data-testid="subscription-value"
          >
            <TextTip
              v-if="win.tokens > 0"
              testid="subscription-value-trigger"
              align="start"
              :content-class="TIP"
              :trigger-class="FIGURE_TRIGGER"
            >
              {{ bound(win) }}{{ money(value) }}
              <template #content>
                <div
                  class="space-y-1"
                  data-testid="subscription-value-tip"
                >
                  <p>
                    What JClaw's {{ win.turns.toLocaleString('en-US') }} {{ displayName }} turns in {{ period }} would cost at
                    {{ publisher }}'s published rates: each model at its own input, cached-input and output rates, off-peak
                    rates where {{ publisher }} offers them.
                  </p>
                  <p>{{ formatTokensCompact(win.tokens) }} tokens, {{ percent(win.cached, win.tokens) }} of them cached input.</p>
                  <p v-if="win.unpricedTokens > 0">
                    {{ formatTokensCompact(win.unpricedTokens) }} tokens have no published price and are left out.
                  </p>
                </div>
              </template>
            </TextTip>
            <span v-else>{{ money(0) }}</span>
          </dd>
        </div>
        <div v-if="effective !== null">
          <dt class="text-xs text-fg-muted">
            Effective rate
          </dt>
          <dd
            class="mt-0.5 font-mono text-sm text-fg-primary"
            data-testid="effective-rate"
          >
            <TextTip
              testid="effective-rate-trigger"
              align="start"
              :content-class="TIP"
              :trigger-class="FIGURE_TRIGGER"
            >
              ≈ {{ formatRatePerMillion(effective) }}/1M
              <template #content>
                <div
                  class="space-y-1"
                  data-testid="effective-rate-tip"
                >
                  <p>
                    The fee for {{ period }}, {{ money(win.fee) }}, ÷ the {{ formatTokensCompact(win.tokens) }} tokens
                    {{ displayName }} served JClaw in them: {{ formatRatePerMillion(effective) }} per 1M.
                  </p>
                  <p v-if="payg !== null">
                    The same tokens at {{ publisher }}'s published rates average {{ formatRatePerMillion(payg) }} per 1M.
                  </p>
                </div>
              </template>
            </TextTip>
          </dd>
        </div>
        <div v-if="paysOff !== null && payg !== null">
          <dt class="text-xs text-fg-muted">
            Pays for itself at
          </dt>
          <dd
            class="mt-0.5 font-mono text-sm text-fg-primary"
            data-testid="pays-for-itself"
          >
            <TextTip
              testid="pays-for-itself-trigger"
              align="start"
              :content-class="TIP"
              :trigger-class="FIGURE_TRIGGER"
            >
              {{ formatTokensCompact(paysOff) }} tokens/mo
              <template #content>
                <div
                  class="space-y-1"
                  data-testid="pays-for-itself-tip"
                >
                  <p>
                    With the mix of models and cache share in {{ period }}, {{ publisher }}'s rates average
                    {{ formatRatePerMillion(payg) }} per 1M, so {{ money(sub.monthlyUsd) }} a month buys what
                    {{ formatTokensCompact(paysOff) }} tokens a month would cost pay-as-you-go.
                  </p>
                  <p v-if="monthlyPace !== null">
                    At its pace in {{ period }}, JClaw runs {{ formatTokensCompact(monthlyPace) }} tokens a month.
                  </p>
                </div>
              </template>
            </TextTip>
          </dd>
        </div>
      </dl>

      <p
        v-if="credits"
        class="mt-2 text-xs text-fg-primary"
        data-testid="subscription-credits"
      >
        <span class="text-fg-muted">Credits used</span>{{ ' ' }}
        <TextTip
          testid="subscription-credits-trigger"
          align="start"
          :content-class="TIP"
          :trigger-class="FIGURE_TRIGGER"
        >
          <span class="font-mono">{{ money(credits.used) }} of {{ money(credits.allowance) }}</span>
          <template #content>
            <div
              class="space-y-1"
              data-testid="subscription-credits-tip"
            >
              <p>
                {{ publisher }}'s own count of the plan's included credit used<template v-if="credits.from">
                  since {{ formatDay(credits.from) }}
                </template>, for the whole account.<template v-if="credits.until">
                  It renews {{ formatDay(credits.until) }}.
                </template>
              </p>
              <template v-if="estimate">
                <p v-if="estimate.value > 0 || estimate.unpricedTokens > 0">
                  JClaw's turns since {{ formatDay(estimate.from) }} come to
                  {{ bound(estimate) }}{{ money(estimate.value) }} at the same rates.<template v-if="creditsShortfall">
                    The rest is use of the account outside JClaw, or turns JClaw could not price.
                  </template>
                </p>
                <p v-else>
                  JClaw ran no {{ displayName }} turns since {{ formatDay(estimate.from) }}, so all of it is use
                  of the account outside JClaw.
                </p>
              </template>
            </div>
          </template>
        </TextTip>
        <span
          v-if="credits.from && credits.until"
          class="text-fg-muted"
        > · {{ formatSpan(credits.from, credits.until) }}</span>
      </p>

      <h4 class="mt-3 text-xs font-medium text-fg-muted uppercase tracking-wide">
        By model, at {{ publisher }}'s rates
      </h4>
      <p
        v-if="byModel.length === 0"
        class="mt-1.5 text-xs text-fg-primary"
        data-testid="subscription-no-models"
      >
        No {{ displayName }} turns in {{ period }}.
      </p>
      <div
        v-else
        class="relative mt-1.5 overflow-x-auto border border-border bg-surface-elevated"
      >
        <table
          class="w-full min-w-[34rem] text-xs"
          data-testid="subscription-models"
        >
          <thead class="text-fg-muted bg-muted/20">
            <tr>
              <th
                scope="col"
                class="text-left px-3 py-2 font-medium"
              >
                Model
              </th>
              <th
                scope="col"
                class="text-right px-3 py-2 font-medium"
              >
                Tokens
              </th>
              <th
                scope="col"
                class="text-right px-3 py-2 font-medium"
              >
                Cached
              </th>
              <th
                scope="col"
                class="text-right px-3 py-2 font-medium"
              >
                At {{ publisher }}'s rates
              </th>
              <th
                scope="col"
                class="text-right px-3 py-2 font-medium"
              >
                <span class="inline-flex items-center justify-end gap-1">
                  Rate /1M
                  <TextTip
                    :text="`This model's value at ${publisher}'s rates ÷ its tokens: its pay-as-you-go price per 1M with your cache share.`"
                    testid="rate-header-trigger"
                    content-class="w-64"
                    trigger-class="inline-flex items-center justify-center min-h-6 min-w-6 -my-1"
                  >
                    <InformationCircleIcon
                      class="w-3.5 h-3.5 text-fg-muted"
                      aria-hidden="true"
                    /><span class="sr-only">About Rate /1M</span>
                  </TextTip>
                </span>
              </th>
              <th
                v-if="hasFee"
                scope="col"
                class="text-right px-3 py-2 font-medium"
              >
                <span class="inline-flex items-center justify-end gap-1">
                  Pays for itself at
                  <TextTip
                    :text="`The tokens a month on this model alone at which ${money(sub.monthlyUsd)} matches its pay-as-you-go cost at ${publisher}'s rates.`"
                    testid="pays-header-trigger"
                    content-class="w-64"
                    trigger-class="inline-flex items-center justify-center min-h-6 min-w-6 -my-1"
                  >
                    <InformationCircleIcon
                      class="w-3.5 h-3.5 text-fg-muted"
                      aria-hidden="true"
                    /><span class="sr-only">About Pays for itself at</span>
                  </TextTip>
                </span>
              </th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="m in byModel"
              :key="m.modelId"
              class="border-t border-border"
              :data-testid="`subscription-model-${m.modelId}`"
            >
              <td class="px-3 py-1.5 font-mono text-fg-primary whitespace-nowrap">
                {{ m.modelId }}
              </td>
              <td class="px-3 py-1.5 text-right font-mono text-fg-muted">
                {{ formatTokensCompact(m.tokens) }}
              </td>
              <td class="px-3 py-1.5 text-right font-mono text-yellow-700 dark:text-yellow-400">
                {{ percent(m.cached, m.tokens) }}
              </td>
              <td class="px-3 py-1.5 text-right font-mono text-fg-primary">
                <TextTip
                  v-if="m.value !== null"
                  :testid="`model-value-${m.modelId}`"
                  :content-class="TIP"
                  :trigger-class="FIGURE_TRIGGER"
                >
                  {{ bound(m) }}{{ money(m.value) }}
                  <template #content>
                    <div
                      class="space-y-1"
                      :data-testid="`model-tip-${m.modelId}`"
                    >
                      <p class="font-medium text-fg-strong">
                        {{ m.modelId }}, {{ period }}
                      </p>
                      <table class="w-full font-mono">
                        <thead class="font-sans text-fg-muted">
                          <tr>
                            <th
                              scope="col"
                              class="text-left font-normal"
                            >
                              <span class="sr-only">Kind</span>
                            </th>
                            <th
                              scope="col"
                              class="text-right font-normal"
                            >
                              Tokens
                            </th>
                            <th
                              scope="col"
                              class="text-right font-normal pl-2"
                            >
                              Rate /1M
                            </th>
                            <th
                              scope="col"
                              class="text-right font-normal pl-2"
                            >
                              Cost
                            </th>
                          </tr>
                        </thead>
                        <tbody>
                          <tr>
                            <th
                              scope="row"
                              class="text-left font-sans font-normal"
                            >
                              Input
                            </th>
                            <td class="text-right">
                              {{ formatTokensCompact(m.uncachedInput) }}
                            </td>
                            <td class="text-right">
                              {{ formatPublishedRate(m.rates?.input ?? null) }}
                            </td>
                            <td class="text-right">
                              {{ money(m.inputCost) }}
                            </td>
                          </tr>
                          <tr>
                            <th
                              scope="row"
                              class="text-left font-sans font-normal"
                            >
                              Cached input
                            </th>
                            <td class="text-right">
                              {{ formatTokensCompact(m.cached) }}
                            </td>
                            <td class="text-right">
                              {{ formatPublishedRate(m.rates?.cachedInput ?? null) }}
                            </td>
                            <td class="text-right">
                              {{ money(m.cachedCost) }}
                            </td>
                          </tr>
                          <tr>
                            <th
                              scope="row"
                              class="text-left font-sans font-normal"
                            >
                              Output
                            </th>
                            <td class="text-right">
                              {{ formatTokensCompact(m.output) }}
                            </td>
                            <td class="text-right">
                              {{ formatPublishedRate(m.rates?.output ?? null) }}
                            </td>
                            <td class="text-right">
                              {{ money(m.outputCost) }}
                            </td>
                          </tr>
                        </tbody>
                      </table>
                      <p v-if="offPeakLine(m)">
                        {{ offPeakLine(m) }}
                      </p>
                      <p v-if="m.unpricedTokens > 0">
                        {{ formatTokensCompact(m.unpricedTokens) }} of its tokens have no published price and are left out.
                      </p>
                      <p v-if="modelRate(m) !== null">
                        {{ money(m.value) }} for {{ formatTokensCompact(m.tokens - m.unpricedTokens) }} tokens:
                        {{ formatRatePerMillion(modelRate(m)!) }} per 1M with a {{ percent(m.cached, m.tokens) }} cache share.
                      </p>
                    </div>
                  </template>
                </TextTip>
                <TextTip
                  v-else
                  :testid="`model-value-${m.modelId}`"
                  :text="unpricedTip(m)"
                  content-class="w-64"
                >
                  —<span class="sr-only"> no published price</span>
                </TextTip>
              </td>
              <td class="px-3 py-1.5 text-right font-mono text-fg-muted">
                {{ modelRate(m) === null ? '—' : formatRatePerMillion(modelRate(m)!) }}
              </td>
              <td
                v-if="hasFee"
                class="px-3 py-1.5 text-right font-mono text-fg-muted"
              >
                {{ modelPaysOff(m) === null ? '—' : `${formatTokensCompact(modelPaysOff(m)!)}/mo` }}
              </td>
            </tr>
          </tbody>
          <tfoot>
            <tr
              class="bg-muted/30 border-t border-border"
              data-testid="subscription-models-total"
            >
              <td class="px-3 py-1.5 text-xs font-medium text-fg-muted uppercase tracking-wide">
                Total
              </td>
              <td class="px-3 py-1.5 text-right font-mono text-fg-primary">
                {{ formatTokensCompact(win.tokens) }}
              </td>
              <td class="px-3 py-1.5 text-right font-mono text-yellow-700 dark:text-yellow-400">
                {{ percent(win.cached, win.tokens) }}
              </td>
              <td class="px-3 py-1.5 text-right font-mono text-fg-primary">
                {{ bound(win) }}{{ money(value) }}
              </td>
              <td class="px-3 py-1.5 text-right font-mono text-fg-primary">
                {{ payg === null ? '—' : formatRatePerMillion(payg) }}
              </td>
              <td
                v-if="hasFee"
                class="px-3 py-1.5 text-right font-mono text-fg-primary"
              >
                {{ paysOff === null ? '—' : `${formatTokensCompact(paysOff)}/mo` }}
              </td>
            </tr>
          </tfoot>
        </table>
      </div>
    </div>
  </fieldset>
</template>
