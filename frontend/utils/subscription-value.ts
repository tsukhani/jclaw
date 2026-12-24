/**
 * A subscription's money's worth (JF-1353): what its turns would cost at the provider's published per-model rates,
 * against the fee each window accrues, as `GET /api/metrics/cost` sends it in `subscriptions`. The server prices each
 * turn at the rate for when it ran and accrues each window's fee; the panel formats and compares them, and works
 * out only the billing period's fee so far itself ({@link billingPeriod}).
 */
import { CheckCircleIcon, QuestionMarkCircleIcon, XCircleIcon } from '@heroicons/vue/16/solid'
import type { RouterProviderUsage, RouterStatus } from '~/types/api'

export type SubscriptionWindowKey = '7d' | '30d' | 'all'

/** Per 1M tokens; null where the published table gives none ("-" on ollama.com/pricing). */
export interface SubscriptionRates {
  input: number | null
  cachedInput: number | null
  output: number | null
}

export interface SubscriptionModel {
  modelId: string
  turns: number
  tokens: number
  uncachedInput: number
  cached: number
  output: number
  /** Null when none of its tokens could be priced. */
  value: number | null
  unpricedTokens: number
  inputCost: number
  cachedCost: number
  outputCost: number
  /** Peak rates; null when the provider publishes no price for the model. */
  rates: SubscriptionRates | null
  offPeakRates: SubscriptionRates | null
  /** Tokens of its turns priced at the off-peak rates. */
  offPeakTokens: number
}

export interface SubscriptionWindow {
  key: SubscriptionWindowKey
  from: string
  to: string
  /** Fractional days from `from` to `to`. */
  days: number
  /** monthly × days ÷ 30: the fee the panel accrues for this window; 0 when no monthly fee is set. */
  fee: number
  /**
   * What decided `from`. 7d and 30d: their own length, the start date or the reset. All also: the provider's first turn
   * with no start date set, or, with no turn of it either, the earliest recorded turn of any provider (`earliest-turn`).
   */
  startKind: 'window' | 'start-date' | 'first-turn' | 'earliest-turn' | 'reset' | 'none'
  /** A failed-over turn counts once, under its first part's provider, so tokens and value can come with no turn. */
  turns: number
  /** Prompt and output tokens, fleet-wide. */
  tokens: number
  cached: number
  /** Null when the provider has no published rate table. */
  value: number | null
  unpricedTokens: number
  unpricedModels: string[]
  models: SubscriptionModel[]
}

export interface SubscriptionModelShare {
  model: string
  /** This instance's turns at the published rates; null for what the rates do not list, such as `web_search`. */
  value: number | null
  unpricedTokens: number
  /** What the provider charged the whole account; null when its history names no charge for it. */
  accountUsd: number | null
}

/** The provider's history by model beside this instance's turns, both from `from` to `to`, when it was read. */
export interface SubscriptionByModel {
  from: string
  to: string
  /** The most the account spent on first. */
  models: SubscriptionModelShare[]
}

/**
 * Where the server's read of the provider's history stands: `pending` while none is at hand and one is under way, so the
 * searches it prices and the rows by model it gives are still coming; `unavailable` while none is coming.
 */
export type HistoryState = 'present' | 'pending' | 'unavailable' | 'no-source'

/**
 * This instance's turns, and the calls and searches no turn records (JF-1437), since the credit period began, or since the
 * provider began charging in dollars if later (JF-1428). Neither the reset nor the measure-from choice moves it: the
 * provider's count knows of neither.
 */
export interface SubscriptionAccountShare {
  from: string
  /** The turns and calls at the published rates, and the searches at the account's average charge for one. */
  value: number
  unpricedTokens: number
  turns: number
  /** Plain chat calls no turn records: compaction, topics, the Chrome bridge's finder, memory capture. */
  calls: number
  searches: number
  /** Searches left out of `value` while no charged search gives a price. */
  unpricedSearches: number
  /** When this instance began recording calls and searches, set only while that is after `from`. */
  outOfTurnFrom: string | null
  /** Null while no history read is at hand, or while it shows no dollar charge over the span. */
  byModel: SubscriptionByModel | null
  history: HistoryState
}

/** `provider.<name>.subscriptionMeasureFrom`: where the verdicts start. */
export type MeasureFrom = 'reset' | 'start-date'

export interface SubscriptionValue {
  provider: string
  monthlyUsd: number
  /** `provider.<name>.subscriptionStartedAt`, YYYY-MM-DD. */
  startedAt: string | null
  firstTurnAt: string | null
  ratesFetchedAt: string | null
  /** 7d, 30d and all, in that order, cut at the reset: the fees Chat Cost's tables bill. */
  windows: SubscriptionWindow[]
  /** The operator's choice, as stored. */
  measureFrom: MeasureFrom
  /** 7d, 30d and all measured from the start date, ignoring the reset; null unless measured from a start date that is set. */
  verdictWindows: SubscriptionWindow[] | null
  /** Null without a credit reading or published rates. */
  accountShare: SubscriptionAccountShare | null
}

export const WINDOW_ORDER: SubscriptionWindowKey[] = ['7d', '30d', 'all']

export const WINDOW_LABEL: Record<SubscriptionWindowKey, string> = {
  '7d': 'Last 7 days',
  '30d': 'Last 30 days',
  'all': 'All time',
}

/** True when the provider has a published rate table, which is what gives it the money's-worth card. */
export function hasPublishedRates(sub: SubscriptionValue | undefined): sub is SubscriptionValue {
  return !!sub && sub.windows.some(w => w.value !== null)
}

export type VerdictKind = 'worth' | 'not-worth' | 'cant-tell'

/**
 * Each verdict's state, said in words and by its icon, the tint only repeating it (WCAG 1.4.1); built as
 * SUBAGENT_STATUS_BADGE builds a status, a shade darker for the text.
 */
export const VERDICT_LOOK = {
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

/** The windows the verdicts weigh: measured from the start date when the operator chose it and one is set. */
export function verdictWindows(sub: SubscriptionValue): SubscriptionWindow[] {
  return sub.measureFrom === 'start-date' && sub.verdictWindows ? sub.verdictWindows : sub.windows
}

/** A verdict's ratio, "1.40×", a floor while some of the window's tokens have no price. */
export function verdictRatio(w: SubscriptionWindow): string {
  return `${bound(w)}${ratio(w.value ?? 0, w.fee)}`
}

/** A verdict's ratio and net, "1.40× · +$39.73", each a floor while some of the window's tokens have no price. */
export function verdictFigures(w: SubscriptionWindow): string {
  return `${verdictRatio(w)} · ${bound(w)}${signedMoney((w.value ?? 0) - w.fee)}`
}

export type SubscriptionPlan = 'credit' | 'session'

/** The provider's last usage reading, or null before one was read. */
export function providerReading(status: RouterStatus | null | undefined, provider: string): RouterProviderUsage | null {
  const entry = status?.providers?.find(p => p.provider === provider)
  return entry?.fetchedAt ? entry : null
}

/** An allowance is a credit plan; session or weekly windows the older plan, which is not billed at these rates. */
export function subscriptionPlan(reading: RouterProviderUsage | null): SubscriptionPlan | null {
  if (!reading) return null
  if (reading.credit?.allowanceUsd != null) return 'credit'
  return Object.keys(reading.windows ?? {}).some(w => w === 'session' || w === 'weekly') ? 'session' : null
}

/** "Credit plan · $100.00/mo"; the fee alone while the plan is not known. */
export function planLine(plan: SubscriptionPlan | null, monthlyUsd: number): string {
  let label = ''
  if (plan === 'credit') label = 'Credit plan · '
  else if (plan === 'session') label = 'Session and weekly plan · '
  const fee = monthlyUsd > 0 ? `${money(monthlyUsd)}/mo` : 'no monthly fee set'
  return label + fee
}

const DAY_MS = 86_400_000

/** The router's last reading of a provider: its credit, when it was read and when charging in dollars began. */
type CreditReading = Pick<RouterProviderUsage, 'credit' | 'fetchedAt'> & Partial<Pick<RouterProviderUsage, 'creditChargedFrom'>>

export interface BillingPeriod {
  from: string
  until: string | null
  /** The provider's count of the included credit spent: the allowance less what is left. */
  spent: number
  allowance: number
  /** monthly × `chargedDays` ÷ 30 when charging began late, else monthly × `elapsedDays` ÷ 30. */
  feeSoFar: number
  /** Fractional days since `from`, never more than the period's length. */
  elapsedDays: number
  /** Null when the reading gives no end. */
  periodDays: number | null
  kind: Exclude<VerdictKind, 'cant-tell'>
  /** When the provider began charging the account in dollars, set only when later than `from`. */
  chargedFrom?: string
  /** Fractional days the fee counts since `chargedFrom`, never past the period's end; set with it. */
  chargedDays?: number
}

/**
 * A credit plan's billing period up to the provider's reading: its own count of the credit spent against the fee for the
 * days elapsed by then, counted from when it began charging the account in dollars when that is later than the period's
 * start. The count is the provider's, not an estimate, and account-wide, so there is no Can't tell. Null unless the
 * reading is a credit plan with an allowance above 0, what is left of it and a period start, and a fee is set.
 */
export function billingPeriod(sub: SubscriptionValue, reading: CreditReading | null): BillingPeriod | null {
  const c = reading?.credit
  const asOf = reading?.fetchedAt
  if (!c || !asOf || c.allowanceUsd === null || c.allowanceUsd <= 0 || c.includedUsd === null || !c.periodFrom
    || sub.monthlyUsd <= 0) return null
  const from = Date.parse(c.periodFrom)
  const periodDays = c.periodUntil ? (Date.parse(c.periodUntil) - from) / DAY_MS : null
  const elapsed = Math.max(0, (Date.parse(asOf) - from) / DAY_MS)
  const elapsedDays = periodDays === null ? elapsed : Math.min(elapsed, periodDays)
  const chargedFrom = reading.creditChargedFrom ?? null
  const unchargedDays = chargedFrom ? (Date.parse(chargedFrom) - from) / DAY_MS : Number.NaN
  const late = unchargedDays > 0
  const feeDays = late ? Math.max(0, elapsedDays - unchargedDays) : elapsedDays
  const spent = Math.max(0, c.allowanceUsd - c.includedUsd)
  const feeSoFar = sub.monthlyUsd * feeDays / 30
  return {
    from: c.periodFrom,
    until: c.periodUntil,
    spent,
    allowance: c.allowanceUsd,
    feeSoFar,
    elapsedDays,
    periodDays,
    kind: spent >= feeSoFar ? 'worth' : 'not-worth',
    ...(late && chargedFrom ? { chargedFrom, chargedDays: feeDays } : {}),
  }
}

/** This instance against the whole account over one span: the provider's count of the account, and the fee for it. */
export interface AccountSplit {
  from: string
  /** This instance at the published rates; a floor while `floor` says so. */
  instance: number
  unpricedTokens: number
  unpricedSearches: number
  /**
   * The provider's history is still being read, so `instance`, `share` and the rows by model are not final: neither a
   * figure nor a floor, until a poll a moment later finds it (JF-1460).
   */
  pending: boolean
  /** Some tokens or searches have no price, so `instance` and `share` are at least what they say; never while pending. */
  floor: boolean
  turns: number
  calls: number
  searches: number
  /** When this instance began recording its calls and searches, while that is after `from`. */
  outOfTurnFrom: string | null
  /** The provider's count for the whole account: the billing period's credit spent, or its history's while `fromHistory`. */
  account: number
  /** The included credit for the period. */
  allowance: number
  /**
   * The included credit is used up, so the credit spent stops at the allowance while the account spends on (JF-1438):
   * both sides then come from the provider's history by model, over its span.
   */
  fromHistory: boolean
  /** Where the span ends while `fromHistory`: when the history was read. Null otherwise, when it ends at the reading. */
  to: string | null
  /** The account less this instance, never below 0. */
  rest: number
  /** This instance's part of the account, in [0, 1]; null while the provider counts no spend. */
  share: number | null
  /** This instance's estimate is above the provider's count. */
  ahead: boolean
  /** The fee over the span, as the billing period counts it; null with no monthly fee set. */
  feeSoFar: number | null
  /** The span starts when the provider began charging the account in dollars, later than the period's start. */
  sinceCharging: boolean
}

/** Included credit at or below this is used up; what Ollama answers then is not yet seen (JF-1438). */
const USED_UP_USD = 0.005

/**
 * This instance's share of the provider's count for the whole account, both over the span that count covers. Null
 * without a share or a credit reading; a count of nothing gives a split with no share, never 0%. Once the included credit
 * is used up, that count stops at the allowance, so both sides come from the rows by model instead, or there is no share
 * while no history read is at hand.
 */
export function accountSplit(sub: SubscriptionValue, reading: CreditReading | null): AccountSplit | null {
  const s = sub.accountShare
  const c = reading?.credit
  if (!s || !c?.periodFrom || c.allowanceUsd === null || c.includedUsd === null) return null
  if (c.includedUsd <= USED_UP_USD) return fromHistory(sub, s, c.allowanceUsd)
  const account = Math.max(0, c.allowanceUsd - c.includedUsd)
  const chargedFrom = reading?.creditChargedFrom ?? null
  const pending = s.history === 'pending'
  return {
    allowance: c.allowanceUsd,
    fromHistory: false,
    to: null,
    from: s.from,
    instance: s.value,
    unpricedTokens: s.unpricedTokens,
    unpricedSearches: s.unpricedSearches,
    pending,
    floor: !pending && (s.unpricedTokens > 0 || s.unpricedSearches > 0),
    turns: s.turns,
    calls: s.calls,
    searches: s.searches,
    outOfTurnFrom: s.outOfTurnFrom,
    account,
    rest: Math.max(0, account - s.value),
    share: account > 0 ? Math.min(1, s.value / account) : null,
    ahead: account > 0 && s.value > account,
    feeSoFar: billingPeriod(sub, reading)?.feeSoFar ?? null,
    sinceCharging: !!chargedFrom && Date.parse(chargedFrom) > Date.parse(c.periodFrom),
  }
}

function fromHistory(sub: SubscriptionValue, s: SubscriptionAccountShare, allowance: number): AccountSplit {
  const b = s.byModel
  const values = (b?.models ?? []).map(m => m.value).filter((v): v is number => v !== null)
  const charged = (b?.models ?? []).map(m => m.accountUsd).filter((v): v is number => v !== null)
  const instance = values.reduce((a, v) => a + v, 0)
  const account = charged.reduce((a, v) => a + v, 0)
  const unpricedTokens = (b?.models ?? []).reduce((a, m) => a + m.unpricedTokens, 0)
  const searchesUnpriced = (b?.models ?? []).some(m => m.model === WEB_SEARCH && m.value === null)
  const unpricedSearches = searchesUnpriced ? Math.max(1, s.unpricedSearches) : 0
  const days = b ? Math.max(0, (Date.parse(b.to) - Date.parse(b.from)) / DAY_MS) : 0
  const pending = s.history === 'pending'
  return {
    from: b?.from ?? s.from,
    instance,
    unpricedTokens,
    unpricedSearches,
    pending,
    floor: !pending && (unpricedTokens > 0 || unpricedSearches > 0),
    turns: s.turns,
    calls: s.calls,
    searches: s.searches,
    outOfTurnFrom: b && s.outOfTurnFrom && Date.parse(s.outOfTurnFrom) > Date.parse(b.from) ? s.outOfTurnFrom : null,
    account,
    allowance,
    fromHistory: true,
    to: b?.to ?? null,
    rest: Math.max(0, account - instance),
    share: b && account > 0 ? Math.min(1, instance / account) : null,
    ahead: account > 0 && instance > account,
    feeSoFar: b && sub.monthlyUsd > 0 ? sub.monthlyUsd * days / 30 : null,
    sinceCharging: false,
  }
}

/** The model Ollama bills a web search under, as its history and this instance's own records name it. */
export const WEB_SEARCH = 'web_search'

export interface ModelSplit {
  model: string
  instance: number | null
  account: number | null
  /** In [0, 1]; null while either side has no figure or the account spent nothing on it. */
  share: number | null
  ahead: boolean
  unpricedTokens: number
}

export function modelSplits(byModel: SubscriptionByModel): ModelSplit[] {
  return byModel.models.map(({ model, value, accountUsd, unpricedTokens }) => {
    const both = value !== null && accountUsd !== null
    return {
      model,
      instance: value,
      account: accountUsd,
      share: both && accountUsd > 0 ? Math.min(1, value / accountUsd) : null,
      ahead: both && value > accountUsd,
      unpricedTokens,
    }
  })
}

/** A share in whole percent, rounded as {@link formatAccountShare} shows it, so a threshold agrees with the figure shown. */
export function accountSharePercent(share: number): number {
  return Math.round(share * 100)
}

/** A share as a percentage: "41%", "<1%" for a sliver above 0 that would round to none, "≥ 41%" for a floor. */
export function formatAccountShare(share: number, floor = false): string {
  const shown = share > 0 && share < 0.005 ? '<1%' : `${accountSharePercent(share)}%`
  return `${floor ? '≥ ' : ''}${shown}`
}

/**
 * A window with no usage is not worth it, even with no days to accrue a fee in (All before any turn). Otherwise priced
 * value at or above the fee is worth it even with tokens unpriced, since those can only add to it. Only for a fee above
 * 0: with none set there is nothing to weigh, and the card shows no verdict (spec decision c).
 */
export function verdictKind(w: SubscriptionWindow): VerdictKind {
  if (w.tokens === 0) return 'not-worth'
  if ((w.value ?? 0) >= w.fee) return 'worth'
  return w.unpricedTokens > 0 ? 'cant-tell' : 'not-worth'
}

/**
 * A window's name, saying where it starts when something cut it: "Last 30 days", "Last 30 days · since Dec 12",
 * "All · since Mar 17", "All · since first turn".
 */
export function windowTitle(w: SubscriptionWindow, startedAt: string | null): string {
  if (w.key !== 'all') {
    return w.startKind === 'start-date' || w.startKind === 'reset'
      ? `${WINDOW_LABEL[w.key]} · since ${formatDay(w.from, false)}`
      : WINDOW_LABEL[w.key]
  }
  if (w.startKind === 'start-date' && startedAt) return `All · since ${formatDay(startedAt, false)}`
  if (w.startKind === 'first-turn') return 'All · since first turn'
  if (w.startKind === 'earliest-turn' || w.startKind === 'reset') return `All · since ${formatDay(w.from, false)}`
  return WINDOW_LABEL.all
}

/** A window as a sentence names it: "the last 30 days", "the 10 days since Dec 12, 2026". */
export function windowPeriod(w: SubscriptionWindow): string {
  if (w.startKind === 'none') return 'all time'
  if (w.key !== 'all' && w.startKind === 'window') return WINDOW_LABEL[w.key].replace('Last', 'the last')
  return `the ${formatDays(w.days)} days since ${formatDay(w.from)}`
}

/** "≥ " on every figure a window with unpriced tokens makes a floor of. */
export function bound(w: { unpricedTokens: number }): string {
  return w.unpricedTokens > 0 ? '≥ ' : ''
}

/** Two decimals always, so a verdict's figures line up: "$139.73", "$100.00". */
export function money(amount: number): string {
  return `$${amount.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`
}

export function signedMoney(amount: number): string {
  return `${amount < 0 ? '−' : '+'}${money(Math.abs(amount))}`
}

export function ratio(value: number, fee: number): string {
  return fee > 0 ? `${(value / fee).toFixed(2)}×` : '—'
}

export function percent(part: number, whole: number): string {
  return whole > 0 ? `${Math.round(part / whole * 100)}%` : '—'
}

/**
 * Two decimals in the single-to-double-digit range where per-token rates usually land, whole dollars above $100, three
 * decimals below $1 so a cheap rate does not collapse to "$0.00".
 */
export function formatRatePerMillion(rate: number): string {
  if (rate >= 100) return `$${rate.toFixed(0)}`
  if (rate >= 1) return `$${rate.toFixed(2)}`
  return `$${rate.toFixed(3)}`
}

/** A published rate as ollama.com prints it: up to four decimals, "$0.006", "$1.20". */
export function formatPublishedRate(rate: number | null): string {
  if (rate === null) return '—'
  return `$${rate.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 4 })}`
}

/** Token volumes span orders of magnitude, so a fixed unit would be unreadable: 8_900_000 → "8.9M". */
export function formatTokensCompact(tokens: number): string {
  if (tokens >= 1_000_000_000) return `${(tokens / 1_000_000_000).toFixed(1)}B`
  if (tokens >= 1_000_000) return `${(tokens / 1_000_000).toFixed(1)}M`
  if (tokens >= 1_000) return `${(tokens / 1_000).toFixed(0)}K`
  return `${Math.round(tokens)}`
}

/** A window's length: whole days as "30", a fraction to one decimal, "280.4". */
export function formatDays(days: number): string {
  const tenths = Math.round(days * 10) / 10
  return Number.isInteger(tenths) ? String(tenths) : tenths.toFixed(1)
}

/** A YYYY-MM-DD date is the operator's own calendar day; anything else is an instant, shown in the browser's zone. */
function toDate(value: string): Date {
  return /^\d{4}-\d{2}-\d{2}$/.test(value) ? new Date(`${value}T00:00:00`) : new Date(value)
}

export function formatDay(value: string, withYear = true): string {
  return toDate(value).toLocaleDateString(undefined, withYear
    ? { month: 'short', day: 'numeric', year: 'numeric' }
    : { month: 'short', day: 'numeric' })
}

export function formatSpan(from: string, to: string): string {
  const sameYear = toDate(from).getFullYear() === toDate(to).getFullYear()
  return `${formatDay(from, !sameYear)} – ${formatDay(to)}`
}

/** What the priced tokens average at the published rates, per 1M; null when nothing was priced. */
export function paygRatePerMillion(w: { value: number | null, tokens: number, unpricedTokens: number }): number | null {
  const priced = w.tokens - w.unpricedTokens
  if (w.value === null || w.value <= 0 || priced <= 0) return null
  return w.value / priced * 1_000_000
}

/** The tokens a month at which the monthly fee buys what they would cost at `ratePerMillion`. */
export function paysForItselfAt(monthlyUsd: number, ratePerMillion: number | null): number | null {
  if (ratePerMillion === null || ratePerMillion <= 0 || monthlyUsd <= 0) return null
  return monthlyUsd / ratePerMillion * 1_000_000
}

/** The figure a tip explains carries a dotted underline, so a mouse and a touch user can tell which do (M6 D12). */
export const FIGURE_TRIGGER = 'underline decoration-dotted decoration-fg-muted underline-offset-[3px]'
