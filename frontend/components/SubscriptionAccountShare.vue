<script setup lang="ts">
// This instance against the whole account (JF-1428): the share of the provider's own count that this instance's turns
// make up, over the span that count covers. Amber is this instance and gray the rest of the account wherever they show.
// The section is drawn, not told (operator, 2026-12-24): one bar with the fee marked on it, and every explanation in a tip.
import { InformationCircleIcon } from '@heroicons/vue/16/solid'
import ShareBar from '~/components/ShareBar.vue'
import TextTip from '~/components/TextTip.vue'
import { formatDateTime } from '~/utils/schedule'
import {
  FIGURE_TRIGGER, formatAccountShare, formatDays, formatTokensCompact, modelSplits, money, ratio,
  type AccountSplit, type SubscriptionByModel,
} from '~/utils/subscription-value'

const props = defineProps<{
  split: AccountSplit
  byModel: SubscriptionByModel | null
  monthlyUsd: number
  /** "Ollama Cloud". */
  displayName: string
  /** Who counts the account and publishes the rates: "Ollama". */
  publisher: string
  swatchClass: string
  /** The zone Settings shows times in. */
  zone: string
  /** When the provider's reading was taken: the end of the span. */
  asOf: string
}>()

const TIP = 'w-80 max-w-[calc(100vw-16px)]'
const INFO_TRIGGER = 'inline-flex items-center justify-center min-h-6 min-w-6 -my-1'

const from = computed(() => formatDateTime(props.split.from, props.zone))
const days = computed(() =>
  Math.max(0, (Date.parse(props.split.to ?? props.asOf) - Date.parse(props.split.from)) / 86_400_000))
const length = computed(() => (days.value < 1
  ? `${formatDays(days.value * 24)} hours`
  : `${formatDays(days.value)} days`))
const spanLine = computed(() => {
  let what = 'This billing period'
  if (props.split.fromHistory) what = `From ${props.publisher}'s history`
  else if (props.split.sinceCharging) what = 'Since charging began'
  return `${what} · ${from.value} · ${length.value}`
})
const floor = computed(() => props.split.floor)
const atLeast = computed(() => (floor.value ? '≥ ' : ''))
const plural = (n: number, one: string, many: string) => `${n.toLocaleString('en-US')} ${n === 1 ? one : many}`
const unpricedSearchesLine = computed(() => {
  const n = props.split.unpricedSearches
  const searches = n === 1 ? 'web search has' : `${n.toLocaleString('en-US')} web searches have`
  return `This instance's ${searches} no price yet: ${props.publisher}'s history shows no charged search to price `
    + `${n === 1 ? 'it' : 'them'} by, so its spend and its share are at least these.`
})
const counts = computed(() => [
  plural(props.split.turns, 'turn', 'turns'),
  plural(props.split.calls, 'call', 'calls'),
  plural(props.split.searches, 'search', 'searches'),
].join(' · '))
const shareText = computed(() => (props.split.share === null ? '—' : formatAccountShare(props.split.share, floor.value)))
const restShare = computed(() => (props.split.share === null ? null : 1 - props.split.share))
const barLabel = computed(() => (props.split.share === null
  ? 'No share yet'
  : `This instance ${formatAccountShare(props.split.share, floor.value)}, ${money(props.split.instance)}; rest of the account `
    + `${formatAccountShare(restShare.value ?? 0)}, ${money(props.split.rest)}`))

const fee = computed(() => (props.split.feeSoFar !== null && props.split.feeSoFar > 0 ? props.split.feeSoFar : null))
// The track spans the larger of the account's spend and the fee, so a fee the account has not reached lies past the bar.
const scale = computed(() => Math.max(props.split.account, fee.value ?? 0))
const barWidth = computed(() => (scale.value > 0 ? (props.split.account / scale.value) * 100 : 100))
const feeAt = computed(() => (fee.value === null || scale.value <= 0 ? null : (fee.value / scale.value) * 100))
// The fee's label centers on its tick, and sits beside it near either end so it stays over the track.
const feeLabelStyle = computed(() => {
  const at = feeAt.value ?? 0
  let shift = '-50%'
  if (at < 12) shift = '0'
  else if (at > 88) shift = '-100%'
  return { left: `${at}%`, transform: `translateX(${shift})` }
})

const rows = computed(() => (props.byModel ? modelSplits(props.byModel) : []))
// The rows start before the share where a day bucket holds a renewal, and after it where the provider's days carry no
// dollars, as its day of first charges does.
const rowsFrom = computed(() => {
  const b = props.byModel
  if (!b || b.from === props.split.from) return null
  return {
    at: formatDateTime(b.from, props.zone),
    why: Date.parse(b.from) < Date.parse(props.split.from)
      ? `${props.publisher}'s history comes in days, so the rows start where its day starts.`
      : `${props.publisher}'s history by model has no dollar figures before then.`,
  }
})
</script>

<template>
  <section
    :aria-label="`This instance and the whole ${displayName} account`"
    :aria-busy="split.pending || undefined"
    data-testid="account-share"
  >
    <div class="flex flex-wrap items-baseline justify-between gap-x-3 gap-y-0.5">
      <h4 class="text-xs font-medium text-fg-muted uppercase tracking-wide">
        This instance and the whole account
      </h4>
      <span
        class="text-xs text-fg-muted"
        data-testid="account-share-span"
      >{{ spanLine }}</span>
    </div>

    <div class="mt-2 flex flex-wrap items-center gap-x-2 gap-y-1">
      <!-- A placeholder, not a figure: the share waits on the history read, and a partial one would read as final. Its "Reading…" line is a span with role="status", not <output>, which is form-associated and marks a calculation's result. -->
      <span
        v-if="split.pending"
        class="inline-block h-9 w-20 bg-muted motion-safe:animate-pulse"
        aria-hidden="true"
        data-testid="account-share-figure-pending"
      />
      <span
        v-else
        class="font-mono text-4xl font-semibold leading-none"
        :class="split.share === null ? 'text-fg-muted' : 'text-fg-strong'"
        data-testid="account-share-figure"
      >{{ shareText }}</span>
      <span
        v-if="split.pending"
        role="status"
        class="text-sm text-fg-primary"
        data-testid="account-share-pending"
      >Reading {{ publisher }}'s usage history…</span>
      <span
        v-else
        class="text-sm text-fg-primary"
        data-testid="account-share-caption"
      >{{ split.share === null ? 'no share yet' : 'of the account\'s spend' }}</span>
      <TextTip
        v-if="split.share !== null && !split.pending"
        testid="account-share-about-trigger"
        align="start"
        :content-class="TIP"
        :trigger-class="INFO_TRIGGER"
      >
        <InformationCircleIcon
          class="w-3.5 h-3.5 text-fg-muted"
          aria-hidden="true"
        /><span class="sr-only">About this share</span>
        <template #content>
          <div
            class="space-y-1"
            data-testid="account-share-about"
          >
            <p>This instance: JClaw's own turns, calls and searches, at {{ publisher }}'s rates.</p>
            <p>Rest of the account: the difference, other keys and any use this instance did not price.</p>
            <p>
              Whole account: {{ split.fromHistory ? `${publisher}'s history by model, every key.` : `${publisher}'s own count for every key.` }}
            </p>
            <p v-if="split.fromHistory">
              The plan's {{ money(split.allowance) }} of included credit for this period is used up, so Credits used
              stops there. Both sides come from {{ publisher }}'s history by model instead, from {{ from }}.
            </p>
            <p v-if="split.unpricedTokens > 0">
              {{ formatTokensCompact(split.unpricedTokens) }} of this instance's tokens have no published price, so its
              spend and its share are at least these.
            </p>
            <p v-if="split.unpricedSearches > 0">
              {{ unpricedSearchesLine }}
            </p>
            <p v-if="split.ahead">
              This instance's estimate is {{ money(split.instance - split.account) }} above {{ publisher }}'s count, so
              the share shows 100% and the rest of the account $0.00 until the two agree.
            </p>
          </div>
        </template>
      </TextTip>
    </div>

    <p
      v-if="split.share === null && split.fromHistory && !split.pending"
      class="mt-2 text-xs text-fg-primary"
      data-testid="account-share-used-up"
    >
      The plan's {{ money(split.allowance) }} of included credit for this period is used up, and {{ publisher }}'s history
      by model is not read yet, so there is no share to show.
    </p>
    <p
      v-if="split.share === null && !split.fromHistory && !split.pending"
      class="mt-2 text-xs text-fg-primary"
      data-testid="account-share-none"
    >
      {{ publisher }} counts no spend for the account since {{ from }}, so there is no share to show.
    </p>
    <ShareBar
      v-if="split.pending || split.share === null"
      class="mt-2.5"
      :class="split.pending ? 'motion-safe:animate-pulse' : ''"
      :share="null"
      :swatch-class="swatchClass"
      :label="split.pending ? undefined : barLabel"
      height-class="h-3.5"
    />

    <template v-else>
      <div
        class="mt-2.5"
        data-testid="account-share-chart"
      >
        <div
          v-if="feeAt !== null"
          class="relative h-5"
        >
          <span
            class="absolute bottom-0.5 whitespace-nowrap text-xs text-fg-primary"
            :style="feeLabelStyle"
          >
            <TextTip
              testid="account-share-fee-trigger"
              align="center"
              :content-class="TIP"
              :trigger-class="FIGURE_TRIGGER"
            >
              Fee <span class="font-mono">{{ money(fee ?? 0) }}</span>
              <template #content>
                <div data-testid="account-share-fee-tip">
                  <p>
                    What the {{ money(monthlyUsd) }} monthly fee comes to over the span. Each × below is a spend ÷ this
                    fee.
                  </p>
                </div>
              </template>
            </TextTip>
          </span>
        </div>
        <div class="relative">
          <div
            class="flex"
            data-testid="account-share-track"
          >
            <ShareBar
              :share="split.share"
              :swatch-class="swatchClass"
              :label="barLabel"
              height-class="h-3.5"
              :style="{ width: `${barWidth}%` }"
            />
            <span
              v-if="barWidth < 100"
              class="ml-0.5 flex-1 h-3.5 border border-dashed border-border"
              aria-hidden="true"
              data-testid="account-share-short-of-fee"
            />
          </div>
          <span
            v-if="feeAt !== null"
            class="absolute -top-1 -bottom-1 w-0.5 bg-fg-strong"
            :style="{ left: `calc(${feeAt}% - 1px)` }"
            aria-hidden="true"
            data-testid="account-share-fee-tick"
          />
        </div>
      </div>

      <div
        class="mt-2 flex flex-wrap items-start justify-between gap-x-4 gap-y-1.5 text-xs"
        data-testid="account-share-legend"
      >
        <div class="flex flex-wrap items-start gap-x-5 gap-y-1.5">
          <div data-testid="account-share-instance">
            <span class="flex items-center gap-1.5">
              <span
                class="size-2.5 shrink-0"
                :class="swatchClass"
                aria-hidden="true"
              />
              <span class="text-fg-primary">This instance</span>
              <span class="font-mono text-fg-strong">{{ atLeast }}{{ money(split.instance) }}</span>
              <span
                v-if="fee !== null"
                class="font-mono text-fg-muted"
              >· {{ atLeast }}{{ ratio(split.instance, fee) }}</span>
            </span>
            <span
              v-if="!split.fromHistory"
              class="mt-0.5 ml-4 flex items-center gap-0.5 text-fg-muted"
              data-testid="account-share-counted"
            >
              <span data-testid="account-share-counts">{{ counts }}</span>
              <TextTip
                testid="account-share-counted-trigger"
                align="start"
                :content-class="TIP"
                :trigger-class="INFO_TRIGGER"
              >
                <InformationCircleIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                /><span class="sr-only">About these counts</span>
                <template #content>
                  <div
                    class="space-y-1"
                    data-testid="account-share-counted-tip"
                  >
                    <p>
                      Its turns, the model calls no turn records (a summary, a conversation's topics, the Chrome bridge's
                      finder, memory capture) and its {{ publisher }} web searches.
                    </p>
                    <p v-if="split.outOfTurnFrom">
                      JClaw began recording those calls and searches on {{ formatDateTime(split.outOfTurnFrom, zone) }},
                      so none before then is counted.
                    </p>
                  </div>
                </template>
              </TextTip>
            </span>
          </div>
          <span
            class="flex items-center gap-1.5"
            data-testid="account-share-rest"
          >
            <span
              class="size-2.5 shrink-0 bg-neutral-500"
              aria-hidden="true"
            />
            <span class="text-fg-primary">Rest of the account</span>
            <span class="font-mono">{{ money(split.rest) }}</span>
          </span>
        </div>
        <span
          class="flex items-center gap-1.5"
          data-testid="account-share-account"
        >
          <span class="font-medium text-fg-strong">Whole account</span>
          <span class="font-mono font-semibold text-fg-strong">{{ money(split.account) }}</span>
          <span
            v-if="fee !== null"
            class="font-mono text-fg-muted"
          >· {{ ratio(split.account, fee) }}</span>
        </span>
      </div>

      <div class="mt-4 flex flex-wrap items-center gap-x-2 gap-y-0.5">
        <h4 class="text-xs font-medium text-fg-muted uppercase tracking-wide">
          By model
        </h4>
        <span
          v-if="rowsFrom"
          class="inline-flex items-center gap-0.5 text-xs text-fg-muted"
          data-testid="account-share-rows-from"
        >
          <span data-testid="account-share-rows-from-at">from {{ rowsFrom.at }}</span>
          <TextTip
            :text="rowsFrom.why"
            testid="account-share-rows-from-trigger"
            align="start"
            content-class="w-64"
            :trigger-class="INFO_TRIGGER"
          >
            <InformationCircleIcon
              class="w-3.5 h-3.5"
              aria-hidden="true"
            /><span class="sr-only">Why the rows start there</span>
          </TextTip>
        </span>
      </div>
      <p
        v-if="!byModel"
        class="mt-1.5 text-xs text-fg-primary"
        data-testid="account-share-no-models"
      >
        No figures by model from {{ publisher }}'s history yet.
      </p>
      <div
        v-else
        class="mt-1.5 overflow-x-auto border border-border bg-surface-elevated"
      >
        <table
          class="w-full min-w-[34rem] text-xs"
          data-testid="account-share-models"
        >
          <thead class="text-fg-muted bg-muted/20">
            <tr>
              <th
                scope="col"
                class="text-left px-3 py-2 font-medium w-[30%]"
              >
                Model
              </th>
              <th
                scope="col"
                class="text-left px-3 py-2 font-medium w-[40%]"
              >
                Share
              </th>
              <th
                scope="col"
                class="text-right px-3 py-2 font-medium"
              >
                This instance
              </th>
              <th
                scope="col"
                class="text-right px-3 py-2 font-medium"
              >
                Whole account
              </th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="r in rows"
              :key="r.model"
              class="border-t border-border"
              :data-testid="`account-share-model-${r.model}`"
            >
              <th
                scope="row"
                class="text-left px-3 py-1.5 font-mono font-normal text-fg-primary break-all"
              >
                {{ r.model }}
              </th>
              <td class="px-3 py-1.5">
                <span
                  v-if="r.share !== null"
                  class="flex items-center gap-2.5"
                >
                  <ShareBar
                    class="flex-1"
                    :share="r.share"
                    :swatch-class="swatchClass"
                    :label="`This instance ${formatAccountShare(r.share, r.unpricedTokens > 0)} of ${r.model}`"
                  />
                  <span class="w-12 text-right font-mono">{{ formatAccountShare(r.share, r.unpricedTokens > 0) }}</span>
                </span>
                <span
                  v-else
                  class="font-mono text-fg-muted"
                >—</span>
              </td>
              <td class="px-3 py-1.5 text-right font-mono">
                <TextTip
                  v-if="r.instance === null"
                  :text="`No price: ${publisher}'s rates do not list it.`"
                  :testid="`account-share-unpriced-${r.model}`"
                  content-class="w-64"
                  :trigger-class="`${FIGURE_TRIGGER} text-fg-muted`"
                >
                  —
                </TextTip>
                <template v-else>
                  {{ `${r.unpricedTokens > 0 ? '≥ ' : ''}${money(r.instance)}` }}
                </template>
              </td>
              <td class="px-3 py-1.5 text-right font-mono text-fg-strong">
                <TextTip
                  v-if="r.account === null"
                  :text="`No charge for it in ${publisher}'s history.`"
                  :testid="`account-share-uncharged-${r.model}`"
                  content-class="w-64"
                  :trigger-class="`${FIGURE_TRIGGER} text-fg-muted`"
                >
                  —
                </TextTip>
                <template v-else>
                  {{ money(r.account) }}
                </template>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </template>

    <template v-if="split.pending">
      <h4 class="mt-4 text-xs font-medium text-fg-muted uppercase tracking-wide">
        By model
      </h4>
      <div
        class="mt-1.5 space-y-2 border border-border bg-surface-elevated px-3 py-2.5"
        aria-hidden="true"
        data-testid="account-share-models-pending"
      >
        <span class="block h-3 w-full bg-muted motion-safe:animate-pulse" />
        <span class="block h-3 w-5/6 bg-muted motion-safe:animate-pulse" />
        <span class="block h-3 w-2/3 bg-muted motion-safe:animate-pulse" />
      </div>
    </template>
  </section>
</template>
