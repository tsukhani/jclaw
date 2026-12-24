<script setup lang="ts">
// This instance against the whole account (JF-1428): the share of the provider's own count that this instance's turns
// make up, over the span that count covers. Amber is this instance and gray the rest of the account wherever they show.
import ShareBar from '~/components/ShareBar.vue'
import { formatDateTime } from '~/utils/schedule'
import {
  formatAccountShare, formatDays, formatTokensCompact, modelSplits, money, ratio,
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
const plural = (n: number, one: string, many: string) => `${n.toLocaleString('en-US')} ${n === 1 ? one : many}`
const unpricedSearchesLine = computed(() => {
  const n = props.split.unpricedSearches
  const searches = n === 1 ? 'web search has' : `${n.toLocaleString('en-US')} web searches have`
  return `This instance's ${searches} no price yet: ${props.publisher}'s history shows no charged search to price `
    + `${n === 1 ? 'it' : 'them'} by, so its spend and its share are at least these.`
})
// A turn's own calls are in its record; the others are compaction, topics, the Chrome bridge's finder and the like.
const counted = computed(() => {
  const search = `${props.publisher} web search`
  return `${plural(props.split.turns, 'turn', 'turns')}, `
    + `${plural(props.split.calls, 'other model call', 'other model calls')} and `
    + plural(props.split.searches, search, `${search}es`)
})
const shareText = computed(() => (props.split.share === null ? '—' : formatAccountShare(props.split.share, floor.value)))
const restShare = computed(() => (props.split.share === null ? null : 1 - props.split.share))
const barLabel = computed(() => (props.split.share === null
  ? 'No share yet'
  : `This instance ${formatAccountShare(props.split.share, floor.value)}, ${money(props.split.instance)}; rest of the account `
    + `${formatAccountShare(restShare.value ?? 0)}, ${money(props.split.rest)}`))

const rows = computed(() => (props.byModel ? modelSplits(props.byModel) : []))
// The rows start before the share where a day bucket holds a renewal, and after it where the provider's days carry no
// dollars, as its day of first charges does.
const rowsFrom = computed(() => {
  const b = props.byModel
  if (!b || b.from === props.split.from) return null
  const at = formatDateTime(b.from, props.zone)
  return Date.parse(b.from) < Date.parse(props.split.from)
    ? `; from ${at}, where ${props.publisher}'s history starts the day`
    : `; from ${at}, as ${props.publisher}'s history by model has no dollar figures before then`
})
const anyUnpriced = computed(() => rows.value.some(r => r.instance === null))
const anyUncharged = computed(() => rows.value.some(r => r.account === null))
</script>

<template>
  <section
    :aria-label="`This instance and the whole ${displayName} account`"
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

    <div class="mt-2 flex flex-wrap items-baseline gap-x-3 gap-y-1">
      <span
        class="font-mono text-4xl font-semibold leading-none"
        :class="split.share === null ? 'text-fg-muted' : 'text-fg-strong'"
        data-testid="account-share-figure"
      >{{ shareText }}</span>
      <span
        class="text-sm text-fg-primary"
        data-testid="account-share-caption"
      >{{ split.share === null
        ? 'no share yet'
        : `of this ${displayName} account's spend came from this JClaw instance` }}</span>
    </div>
    <ShareBar
      class="mt-2.5"
      :share="split.share"
      :swatch-class="swatchClass"
      :label="barLabel"
      height-class="h-3.5"
    />

    <p
      v-if="split.fromHistory"
      class="mt-2 text-xs text-fg-primary"
      data-testid="account-share-used-up"
    >
      The plan's {{ money(split.allowance) }} of included credit for this period is used up, so Credits used stops there
      and no longer counts the account's spend.<template v-if="split.share !== null">
        Both sides come from {{ publisher }}'s history by model instead, from {{ from }}.
      </template><template v-else>
        {{ publisher }}'s history by model is not read yet, so there is no share to show.
      </template>
    </p>
    <p
      v-if="split.share === null && !split.fromHistory"
      class="mt-2 text-xs text-fg-primary"
      data-testid="account-share-none"
    >
      {{ publisher }} counts no spend for the account since {{ from }}, so there is no share to show.
    </p>
    <template v-if="split.share !== null">
      <div class="mt-2.5 overflow-x-auto border border-border bg-surface-elevated">
        <table
          class="w-full min-w-[34rem] text-xs"
          data-testid="account-share-ledger"
        >
          <thead class="text-fg-muted bg-muted/20">
            <tr>
              <th
                scope="col"
                class="text-left px-3 py-2 font-medium"
              >
                Scope
              </th>
              <th
                scope="col"
                class="text-left px-3 py-2 font-medium"
              >
                Counted by
              </th>
              <th
                scope="col"
                class="text-right px-3 py-2 font-medium"
              >
                Spend
              </th>
              <th
                scope="col"
                class="text-right px-3 py-2 font-medium"
              >
                Share
              </th>
              <th
                v-if="split.feeSoFar !== null"
                scope="col"
                class="text-right px-3 py-2 font-medium"
              >
                Against the fee
              </th>
            </tr>
          </thead>
          <tbody>
            <tr
              class="border-t border-border"
              data-testid="account-share-instance"
            >
              <th
                scope="row"
                class="text-left px-3 py-1.5 font-medium text-fg-strong"
              >
                <span class="inline-flex items-center gap-2"><span
                  class="size-2.5 shrink-0"
                  :class="swatchClass"
                  aria-hidden="true"
                />This instance</span>
              </th>
              <td class="px-3 py-1.5 text-fg-muted">
                JClaw, from its own turns, calls and searches at {{ publisher }}'s rates
              </td>
              <td class="px-3 py-1.5 text-right font-mono text-fg-strong">
                {{ floor ? '≥ ' : '' }}{{ money(split.instance) }}
              </td>
              <td class="px-3 py-1.5 text-right font-mono text-fg-strong">
                {{ shareText }}
              </td>
              <td
                v-if="split.feeSoFar !== null"
                class="px-3 py-1.5 text-right font-mono"
              >
                {{ floor ? '≥ ' : '' }}{{ ratio(split.instance, split.feeSoFar) }}
              </td>
            </tr>
            <tr
              class="border-t border-border"
              data-testid="account-share-rest"
            >
              <th
                scope="row"
                class="text-left px-3 py-1.5 font-medium text-fg-primary"
              >
                <span class="inline-flex items-center gap-2"><span
                  class="size-2.5 shrink-0 bg-neutral-500"
                  aria-hidden="true"
                />Rest of the account</span>
              </th>
              <td class="px-3 py-1.5 text-fg-muted">
                The difference: other keys, and any use this instance did not price
              </td>
              <td class="px-3 py-1.5 text-right font-mono">
                {{ money(split.rest) }}
              </td>
              <td class="px-3 py-1.5 text-right font-mono">
                {{ formatAccountShare(restShare ?? 0) }}
              </td>
              <td
                v-if="split.feeSoFar !== null"
                class="px-3 py-1.5 text-right font-mono text-fg-muted"
              >
                —
              </td>
            </tr>
          </tbody>
          <tfoot>
            <tr
              class="border-t border-border"
              data-testid="account-share-account"
            >
              <th
                scope="row"
                class="text-left px-3 py-1.5 font-semibold text-fg-strong"
              >
                Whole account
              </th>
              <td class="px-3 py-1.5 text-fg-muted">
                {{ split.fromHistory ? `${publisher}'s history by model, every key` : `${publisher}, its own count for every key` }}
              </td>
              <td class="px-3 py-1.5 text-right font-mono font-semibold text-fg-strong">
                {{ money(split.account) }}
              </td>
              <td class="px-3 py-1.5 text-right font-mono">
                100%
              </td>
              <td
                v-if="split.feeSoFar !== null"
                class="px-3 py-1.5 text-right font-mono"
              >
                {{ ratio(split.account, split.feeSoFar) }}
              </td>
            </tr>
          </tfoot>
        </table>
      </div>
      <p
        v-if="!split.fromHistory"
        class="mt-1.5 text-xs text-fg-muted"
        data-testid="account-share-counted"
      >
        This instance's figure counts {{ counted }}. A model call outside a turn is one a summary, a conversation's topics,
        the Chrome bridge's finder or memory capture makes.<template v-if="split.outOfTurnFrom">
          JClaw began recording those calls and searches on {{ formatDateTime(split.outOfTurnFrom, zone) }}, so none before
          then is counted.
        </template>
      </p>
      <p
        v-if="split.feeSoFar !== null"
        class="mt-1 text-xs text-fg-muted"
        data-testid="account-share-fee-note"
      >
        Against the fee: each spend ÷ {{ money(split.feeSoFar) }}, what the {{ money(monthlyUsd) }} monthly fee comes to
        over the span.
      </p>
      <p
        v-if="split.ahead"
        class="mt-1 text-xs text-fg-primary"
        data-testid="account-share-ahead"
      >
        This instance's estimate is {{ money(split.instance - split.account) }} above {{ publisher }}'s count, so the share
        shows 100% and the rest of the account $0.00 until the two agree.
      </p>
      <p
        v-if="split.unpricedTokens > 0"
        class="mt-1 text-xs text-fg-primary"
        data-testid="account-share-floor"
      >
        {{ formatTokensCompact(split.unpricedTokens) }} of this instance's tokens have no published price, so its spend and
        its share are at least these.
      </p>
      <p
        v-if="split.unpricedSearches > 0"
        class="mt-1 text-xs text-fg-primary"
        data-testid="account-share-unpriced-searches"
      >
        {{ unpricedSearchesLine }}
      </p>

      <div class="mt-4 flex flex-wrap items-baseline gap-x-3 gap-y-0.5">
        <h4 class="text-xs font-medium text-fg-muted uppercase tracking-wide">
          By model
        </h4>
        <span class="text-xs text-fg-muted">How much of each model's spend is this instance, the most spent first{{ rowsFrom ?? '' }}</span>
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
                This instance's share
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
                {{ r.instance === null ? '—' : `${r.unpricedTokens > 0 ? '≥ ' : ''}${money(r.instance)}` }}
              </td>
              <td class="px-3 py-1.5 text-right font-mono text-fg-strong">
                {{ r.account === null ? '—' : money(r.account) }}
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <p
        v-if="byModel && (anyUnpriced || anyUncharged)"
        class="mt-1.5 text-xs text-fg-muted"
        data-testid="account-share-dashes"
      >
        <template v-if="anyUnpriced">
          A dash for this instance: JClaw has no price for it, as {{ publisher }}'s rates do not list it.
        </template>
        <template v-if="anyUncharged">
          A dash for the whole account: {{ publisher }}'s history names no charge for it.
        </template>
      </p>
    </template>
  </section>
</template>
