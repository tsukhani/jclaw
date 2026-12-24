/**
 * Usage cost computation, shared between the chat UI and its unit tests.
 *
 * The model provider returns tokens in three billing categories:
 *   - uncached input:  full base price
 *   - cache reads:     ~0.1× base (Anthropic) / ~0.5× base (OpenAI)
 *   - cache writes:    ~1.25× base (Anthropic 5-min ephemeral) / 0 (OpenAI)
 *
 * The `prompt` field in MessageUsage is the *total* input count across all three
 * categories; `cached` (reads) and `cacheCreation` (writes) are disjoint subsets of it,
 * so `uncachedInput = prompt - cached - cacheCreation`.
 *
 * When the per-model config doesn't carry explicit cache prices, we fall back to sensible
 * defaults derived from `promptPrice`. The defaults err on the conservative side (0.1× for
 * reads, 1.25× for writes) so a missing config never over-reports or under-reports by
 * more than 15% for either major provider.
 */

export interface MessageUsage {
  /**
   * JF-1439: a model call no turn records (compaction, topics, memory capture and the like), sent by the cost endpoint
   * under agent 0 and channel `outside-turn`. Its tokens and cost count; it is never a turn.
   */
  outsideTurn?: boolean
  prompt: number
  /**
   * JCLAW-1201: prompt tokens of the turn's final model call, whoever answered it, the context actually occupied.
   * `prompt` is the sum across every call the turn's own model answered; a fallback's calls are in `failover`.
   */
  lastPrompt?: number
  /** The final call's completion, thinking and cache reads, beside `lastPrompt`; the unprefixed fields sum every call. */
  lastCompletion?: number
  lastReasoning?: number
  lastCached?: number
  /**
   * JF-151: the first call of the turn's own model, its prompt and cache reads: the only call that can reuse what the
   * previous turn cached. Absent on turns saved before it.
   */
  firstPrompt?: number
  firstCached?: number
  /**
   * Model calls the turn's own model answered; `prompt` and `completion` add up all of them, and a fallback's calls
   * count in `failover`. 0 when the fallback answered every call. Absent on turns saved before it.
   */
  calls?: number
  /** Ms the final call spent writing, from its first thinking or visible chunk to its end; absent when it streamed neither. */
  lastWriteMs?: number
  /** The `lastPrompt + lastCompletion` size at which this turn's model gets its older messages summarized. */
  compactAt?: number
  completion: number
  total: number
  reasoning: number
  cached: number
  cacheCreation?: number
  durationMs: number
  /** Wall-clock ms spent in the reasoning phase (reasoning → first content). Omitted when no reasoning was streamed. */
  reasoningDurationMs?: number
  promptPrice?: number
  completionPrice?: number
  cachedReadPrice?: number
  cacheWritePrice?: number
  /** What the provider billed for the turn, in USD; absent when it reported no cost. */
  costUsd?: number
  /** JCLAW-107: the modelProvider this turn ran on, override-aware. */
  modelProvider?: string
  /** JCLAW-107: the modelId this turn ran on, override-aware. */
  modelId?: string
  /** JCLAW-107: the model's contextWindow at the time this turn ran (tokens). */
  contextWindow?: number
  /** JF-1275: the window Settings listed, when `contextWindow` is a smaller one the model's server reported. */
  listedWindow?: number
  /** Source of primary token counts: provider usage block, or jtokkit fallback. */
  usageSource?: 'provider' | 'jtokkit'
  /** True when primary token counts came from local tokenizer measurement. */
  estimated?: boolean
  /** Local tokenizer measurement kept for provider-vs-client diagnostics. */
  jtokkitPrompt?: number
  jtokkitCompletion?: number
  jtokkitReasoning?: number
  jtokkitTotal?: number
  jtokkitEncoding?: string
  jtokkitModelMatched?: boolean
  jtokkitPromptDelta?: number
  jtokkitCompletionDelta?: number
  jtokkitTotalDelta?: number
  /**
   * JCLAW-1147: numeric telemetry the provider reports that the OpenAI usage schema
   * has no slot for, keyed by the provider's own dotted JSON path (e.g.
   * `cost_details.upstream_inference_cost`). Absent for providers that report none.
   */
  providerMetrics?: Record<string, number>
  /** JF-1269: the OpenRouter hosts whose prices reproduce this turn's upstream costs, as "Name (tag)". */
  servedBy?: string[]
  /** JF-1269: the matched host's prices per million tokens, which the estimate uses over the listed ones. */
  hostPrices?: HostPrices
  /**
   * JF-1298: a turn whose calls OpenRouter served through several providers, each provider's part priced at the host
   * its costs matched; the estimate is their sum. Such a turn records no `servedBy` or `hostPrices`.
   */
  hostGroups?: HostGroup[]
  /** JCLAW-1222: why the model router picked this turn's model. Absent for a turn not on the router. */
  route?: MessageRoute
  /**
   * JF-1251: the calls a fallback answered after this turn's model failed them, kept out of the counts above, which
   * are the turn's own model's. Absent when nothing failed over, and on turns saved before it.
   */
  failover?: FailoverPart
}

/**
 * The calls a fallback answered in a turn, counted, billed and matched to hosts as the turn's own are, with its
 * model's list prices when known.
 */
export interface FailoverPart {
  provider: string
  model: string
  calls: number
  prompt: number
  cached: number
  cacheCreation: number
  completion: number
  total?: number
  reasoning?: number
  usageSource: 'provider' | 'jtokkit'
  estimated?: boolean
  costUsd?: number
  promptPrice?: number
  completionPrice?: number
  cachedReadPrice?: number
  cacheWritePrice?: number
  providerMetrics?: Record<string, number>
  servedBy?: string[]
  hostPrices?: HostPrices
  hostGroups?: HostGroup[]
}

export interface HostPrices {
  promptPrice: number
  completionPrice: number
  cachedReadPrice?: number
  cacheWritePrice?: number
}

/** The tokens one provider served in a split turn, and its matched hosts as "Name (tag)". */
export interface HostGroup {
  provider: string
  servedBy: string[]
  prompt: number
  cached: number
  cacheCreation: number
  completion: number
  hostPrices: HostPrices
}

/**
 * JCLAW-1222: the model router's choice for one turn. `provider`/`model` name the model that
 * answered, which is the fallback when `failover` is set.
 */
export interface MessageRoute {
  class: string
  provider: string
  model: string
  reason: string
  downshifted?: boolean
  sticky?: boolean
  failover?: boolean
  /** The reasoning effort the routed model ran at; absent when it did not reason. */
  thinkingMode?: string
  /** How long the prompt classifier took; absent when the keyword rules decided alone. */
  classifierMs?: number
}

export interface UsageCostBreakdown {
  uncachedInputTokens: number
  cacheReadTokens: number
  cacheWriteTokens: number
  uncachedInputCost: number
  cacheReadCost: number
  cacheWriteCost: number
  outputCost: number
  total: number
  effectivePromptPrice: number
  effectiveCachedReadPrice: number
  effectiveCacheWritePrice: number
  effectiveCompletionPrice: number
}

/**
 * Compute the billable cost of a single turn: at the matched host's prices when the turn records `hostPrices`, as the
 * sum of its parts at their hosts' prices when it records `hostGroups`, and at the listed prices otherwise. Returns null
 * when none of the prices that apply charges anything — the caller should suppress the cost label in that case.
 */
export function computeUsageCostBreakdown(usage: MessageUsage): UsageCostBreakdown | null {
  const groups = usage.hostGroups ?? []
  if (groups.length > 0) {
    if (!groups.some(g => g.hostPrices.promptPrice || g.hostPrices.completionPrice)) return null
    return sumOfParts(groups)
  }
  const prices = usage.hostPrices ?? usage
  if (!prices.promptPrice && !prices.completionPrice) return null
  return breakdownAt(usage, prices)
}

interface TokenCounts {
  prompt: number
  cached: number
  cacheCreation?: number
  completion: number
}

function breakdownAt(tokens: TokenCounts, prices: Partial<HostPrices>): UsageCostBreakdown {
  const prompt = tokens.prompt || 0
  const cacheReadTokens = tokens.cached || 0
  const cacheWriteTokens = tokens.cacheCreation || 0
  const uncachedInputTokens = Math.max(0, prompt - cacheReadTokens - cacheWriteTokens)

  const effectivePromptPrice = prices.promptPrice || 0
  // Fallback 0.1× for cache reads matches Anthropic (OpenAI models are 0.5×, but their
  // routes almost always carry discovered prices, so the fallback rarely fires).
  const effectiveCachedReadPrice
    = prices.cachedReadPrice ?? effectivePromptPrice * 0.1
  // Fallback 1.25× for cache writes matches Anthropic 5-min TTL. Irrelevant on OpenAI
  // models, whose cacheCreation is always 0.
  const effectiveCacheWritePrice
    = prices.cacheWritePrice ?? effectivePromptPrice * 1.25
  const effectiveCompletionPrice = prices.completionPrice || 0

  const uncachedInputCost = (uncachedInputTokens / 1_000_000) * effectivePromptPrice
  const cacheReadCost = (cacheReadTokens / 1_000_000) * effectiveCachedReadPrice
  const cacheWriteCost = (cacheWriteTokens / 1_000_000) * effectiveCacheWritePrice
  const outputCost = (tokens.completion / 1_000_000) * effectiveCompletionPrice
  const total = uncachedInputCost + cacheReadCost + cacheWriteCost + outputCost

  return {
    uncachedInputTokens,
    cacheReadTokens,
    cacheWriteTokens,
    uncachedInputCost,
    cacheReadCost,
    cacheWriteCost,
    outputCost,
    total,
    effectivePromptPrice,
    effectiveCachedReadPrice,
    effectiveCacheWritePrice,
    effectiveCompletionPrice,
  }
}

/** A split turn's parts added up, each price the parts' prices weighted by the tokens it applies to. */
function sumOfParts(groups: HostGroup[]): UsageCostBreakdown {
  const parts = groups.map(g => ({ completion: g.completion, ...breakdownAt(g, g.hostPrices) }))
  type Part = typeof parts[number]
  const sum = (field: (p: Part) => number) => parts.reduce((total, p) => total + field(p), 0)
  const average = (price: (p: Part) => number, weight: (p: Part) => number) => {
    const weights = sum(weight)
    return weights > 0 ? sum(p => price(p) * weight(p)) / weights : sum(price) / parts.length
  }
  return {
    uncachedInputTokens: sum(p => p.uncachedInputTokens),
    cacheReadTokens: sum(p => p.cacheReadTokens),
    cacheWriteTokens: sum(p => p.cacheWriteTokens),
    uncachedInputCost: sum(p => p.uncachedInputCost),
    cacheReadCost: sum(p => p.cacheReadCost),
    cacheWriteCost: sum(p => p.cacheWriteCost),
    outputCost: sum(p => p.outputCost),
    total: sum(p => p.total),
    // Weighted by every input token, so the conversation page's re-pricing of the whole prompt at it stays exact.
    effectivePromptPrice: average(p => p.effectivePromptPrice, p => p.uncachedInputTokens + p.cacheReadTokens + p.cacheWriteTokens),
    effectiveCachedReadPrice: average(p => p.effectiveCachedReadPrice, p => p.cacheReadTokens),
    effectiveCacheWritePrice: average(p => p.effectiveCacheWritePrice, p => p.cacheWriteTokens),
    effectiveCompletionPrice: average(p => p.effectiveCompletionPrice, p => p.completion),
  }
}

/**
 * The host that served a turn and what its price came to against OpenRouter's listed one (JF-1269), as
 * "Served by Together (together), 6.9× the listed price"; null when the turn records no host. A split turn names each
 * provider's host, as "Served by Cohere (cohere/fp8) and Relace (relace), 1.2× the listed price" (JF-1298).
 */
export function servedByLine(usage: MessageUsage): string | null {
  const named = servingHosts(usage)
  if (named === null) return null
  const atHost = computeUsageCostBreakdown(usage)?.total
  const listed = computeUsageCostBreakdown({ ...usage, hostPrices: undefined, hostGroups: undefined })?.total
  if (atHost == null || listed == null || listed <= 0) return `Served by ${named}`
  const ratio = atHost / listed
  const comparison = Math.abs(ratio - 1) < 0.05 ? 'at the listed price' : `${ratio.toFixed(1)}× the listed price`
  return `Served by ${named}, ${comparison}`
}

function servingHosts(usage: MessageUsage): string | null {
  const groups = usage.hostGroups ?? []
  if (groups.length > 0) return listNames(groups.map(g => namedHosts(g.servedBy)))
  const hosts = usage.servedBy ?? []
  return hosts.length > 0 && usage.hostPrices ? namedHosts(hosts) : null
}

function namedHosts(hosts: string[]): string {
  if (hosts.length <= 1) return hosts[0] ?? ''
  if (hosts.length <= 3) return `${hosts.slice(0, -1).join(', ')} or ${hosts.at(-1)}`
  return `${hosts.slice(0, 2).join(', ')} or ${hosts.length - 2} other hosts at the same price`
}

/**
 * How a turn was priced when it ran (JF-1225). The backend records a price only when it has one, so a turn with neither
 * field ran on a model the registry could not price. A configured model with no price entered records 0, as a locally
 * hosted one does, and reads as free.
 */
export type UsagePricing = 'priced' | 'free' | 'unpriced'

export function usagePricing(usage: MessageUsage): UsagePricing {
  const prices = [usage.promptPrice, usage.completionPrice].filter((p): p is number => typeof p === 'number')
  if (prices.length === 0) return 'unpriced'
  return prices.some(p => p > 0) ? 'priced' : 'free'
}

/** Compact cost label, e.g. "$0.0049" or "< $0.0001", from {@link turnCost}. Returns null when the cost is unknown. */
export function formatUsageCost(usage: MessageUsage): string | null {
  const { amount } = turnCost(usage)
  if (amount === null) return null
  if (amount < 0.0001) return '< $0.0001'
  return '$' + amount.toFixed(4)
}

// 30 days of live turns to 2026-12-18: 27 of 61 with a bill and a list price matched to 8 decimals; the rest differed by ≥17.9% and ≥$0.00048.
export const BILLED_DIFF_MIN_PERCENT = 1
export const BILLED_DIFF_MIN_USD = 0.0001

/** One turn's cost: the provider's bill when the turn recorded one, else list price × tokens. */
export interface TurnCost {
  /** The cost shown; null when neither is known. */
  amount: number | null
  billed: number | null
  /** Price × tokens, at the matched hosts' prices when the turn records them, else list price; null with no price. */
  estimate: number | null
}

export function turnCost(usage: MessageUsage): TurnCost {
  const estimate = computeUsageCostBreakdown(usage)?.total ?? null
  // A model priced at 0 reads $0.00 whatever it reports, as the Free section counts it (JF-1225).
  const billed = usagePricing(usage) !== 'free' && usage.costUsd !== undefined && usage.costUsd > 0 ? usage.costUsd : null
  return { amount: billed ?? estimate, billed, estimate }
}

const FAILOVER_PRICING = [
  'costUsd', 'promptPrice', 'completionPrice', 'cachedReadPrice', 'cacheWritePrice', 'providerMetrics', 'servedBy',
  'hostPrices', 'hostGroups',
] as const

/**
 * A turn's failover part as a turn of its own on the fallback's model, so it is priced and billed there (JF-1251); null
 * when nothing failed over.
 */
export function failoverUsage(usage: MessageUsage): MessageUsage | null {
  const f = usage.failover
  if (!f) return null
  const part: MessageUsage = {
    modelProvider: f.provider,
    modelId: f.model,
    calls: f.calls,
    prompt: f.prompt,
    cached: f.cached,
    cacheCreation: f.cacheCreation,
    completion: f.completion,
    total: f.total ?? f.prompt + f.completion,
    reasoning: f.reasoning ?? 0,
    durationMs: 0,
    usageSource: f.usageSource,
  }
  for (const key of FAILOVER_PRICING) {
    if (f[key] !== undefined) Object.assign(part, { [key]: f[key] })
  }
  if (f.usageSource === 'jtokkit') part.estimated = true
  return part
}

/**
 * A turn as the parts each model billed: its own model's, unless the fallback answered every call, then the
 * fallback's. A turn that did not fail over is its one part. The first part carries the turn: a turn counts once,
 * wherever its parts are counted.
 */
export function usageParts(usage: MessageUsage): MessageUsage[] {
  const fallback = failoverUsage(usage)
  if (!fallback) return [usage]
  const own: MessageUsage = { ...usage }
  delete own.failover
  return own.calls === 0 ? [fallback] : [own, fallback]
}

/** What a turn read and wrote over all its parts, its own model's and a fallback's (JF-1251). */
export interface TurnTokens {
  prompt: number
  completion: number
  cached: number
  reasoning: number
}

export function turnTokens(usage: MessageUsage): TurnTokens {
  const sum: TurnTokens = { prompt: 0, completion: 0, cached: 0, reasoning: 0 }
  for (const part of usageParts(usage)) {
    sum.prompt += part.prompt || 0
    sum.completion += part.completion || 0
    sum.cached += part.cached || 0
    sum.reasoning += part.reasoning || 0
  }
  return sum
}

/** How a set of turns' cost divides between bills and estimates, and the bills that can be checked against an estimate. */
export interface BilledSplit {
  billed: number
  billedTurns: number
  /** List price × tokens of the turns that recorded no bill. */
  estimated: number
  estimatedTurns: number
  /** The billed turns with an estimate: their bills, and their estimates. */
  comparedBilled: number
  comparedEstimate: number
  comparedTurns: number
  /** The providers that billed, in the order first seen. */
  billedBy: string[]
}

export function emptyBilledSplit(): BilledSplit {
  return {
    billed: 0, billedTurns: 0, estimated: 0, estimatedTurns: 0,
    comparedBilled: 0, comparedEstimate: 0, comparedTurns: 0, billedBy: [],
  }
}

export function addToBilledSplit(split: BilledSplit, usage: MessageUsage, cost: TurnCost = turnCost(usage)): void {
  if (cost.billed === null) {
    if (cost.estimate !== null) {
      split.estimated += cost.estimate
      split.estimatedTurns++
    }
    return
  }
  split.billed += cost.billed
  split.billedTurns++
  const provider = usage.modelProvider ?? 'the provider'
  if (!split.billedBy.includes(provider)) split.billedBy.push(provider)
  if (cost.estimate !== null) {
    split.comparedBilled += cost.billed
    split.comparedEstimate += cost.estimate
    split.comparedTurns++
  }
}

export function billedSplitOf(usages: MessageUsage[]): BilledSplit {
  const split = emptyBilledSplit()
  for (const u of usages) addToBilledSplit(split, u)
  return split
}

export function mergeBilledSplits(a: BilledSplit, b: BilledSplit): BilledSplit {
  return {
    billed: a.billed + b.billed,
    billedTurns: a.billedTurns + b.billedTurns,
    estimated: a.estimated + b.estimated,
    estimatedTurns: a.estimatedTurns + b.estimatedTurns,
    comparedBilled: a.comparedBilled + b.comparedBilled,
    comparedEstimate: a.comparedEstimate + b.comparedEstimate,
    comparedTurns: a.comparedTurns + b.comparedTurns,
    billedBy: [...a.billedBy, ...b.billedBy.filter(p => !a.billedBy.includes(p))],
  }
}

/** "$0.1680 billed · $0.1000 estimated"; null when no turn recorded a bill. */
export function formatBilledSplit(split: BilledSplit): string | null {
  if (split.billedTurns === 0) return null
  const parts = [`${formatCostUsd(split.billed)} billed`]
  if (split.estimatedTurns > 0) parts.push(`${formatCostUsd(split.estimated)} estimated`)
  return parts.join(' · ')
}

/**
 * How the bills differ from the same turns' estimates, when by at least both limits; 'unlisted' when no billed turn has
 * an estimate to compare with. Null when nothing is billed or the difference is within the limits.
 */
export type BilledDiff
  = | { kind: 'higher' | 'lower', billed: number, estimate: number, usd: number, percent: number }
    | { kind: 'unlisted', billed: number }

// Rounded to a billionth so a sum that lands on a limit, as 0.101 − 0.1 does, counts as reaching it.
const atLeast = (value: number, limit: number) => Math.round(Math.abs(value) * 1e9) >= Math.round(limit * 1e9)

export function billedDiff(split: BilledSplit): BilledDiff | null {
  if (split.comparedTurns > 0) {
    const usd = split.comparedBilled - split.comparedEstimate
    const percent = split.comparedEstimate > 0 ? (usd / split.comparedEstimate) * 100 : Math.sign(usd) * Infinity
    if (!atLeast(usd, BILLED_DIFF_MIN_USD) || !atLeast(percent, BILLED_DIFF_MIN_PERCENT)) return null
    return { kind: usd > 0 ? 'higher' : 'lower', billed: split.comparedBilled, estimate: split.comparedEstimate, usd, percent }
  }
  return split.billedTurns > 0 ? { kind: 'unlisted', billed: split.billed } : null
}

/**
 * The chip's text, its accessible name, and its tone: amber for a bill above its estimate, muted otherwise. A single
 * turn's chip names list price, since a host-priced turn's bill matches its estimate and shows none; an `aggregate`
 * total's estimate can mix in host-priced turns.
 */
export interface BilledDiffChip {
  text: string
  label: string
  tone: 'warn' | 'muted'
}

export function billedDiffChip(diff: BilledDiff, aggregate = false): BilledDiffChip {
  if (diff.kind === 'unlisted') return { text: 'billed', label: 'Billed cost, with no list price to compare', tone: 'muted' }
  const whole = Math.round(Math.abs(diff.percent))
  const higher = diff.kind === 'higher'
  const capped = whole > 999
  return {
    text: `${higher ? '▲' : '▼'} ${capped ? '>999' : whole}%`,
    label: `Billed ${capped ? 'over 999' : whole}% ${higher ? 'above' : 'below'} ${aggregate ? 'the estimate' : 'list price'}`,
    tone: higher ? 'warn' : 'muted',
  }
}

function listNames(names: string[]): string {
  if (names.length <= 1) return names[0] ?? 'the provider'
  return `${names.slice(0, -1).join(', ')} and ${names.at(-1)}`
}

const turnsLabel = (n: number) => `${n} turn${n === 1 ? '' : 's'}`

/**
 * The chip's tooltip, one line each; `aggregate` for a total over many turns. It leaves out the total's split, which
 * the amount beside the chip shows in its own tip, so focus stepping from one to the other does not hear it twice.
 * `labelOf` names each billing provider as the web UI shows it (JF-1471).
 */
export function billedDiffTip(split: BilledSplit, diff: BilledDiff, aggregate: boolean,
  labelOf: (provider: string) => string): string[] {
  const lines: string[] = []
  const by = `Billed by ${listNames(split.billedBy.map(labelOf))}`
  if (diff.kind === 'unlisted') {
    lines.push(
      aggregate ? `${by} for ${turnsLabel(split.billedTurns)}: ${formatCostUsd(diff.billed)}` : `${by}: ${formatCostUsd(diff.billed)}`,
      aggregate ? 'Their models have no list price to compare against.' : 'This model has no list price to compare against.',
    )
    return lines
  }
  const n = split.comparedTurns
  lines.push(aggregate ? `${by} for ${turnsLabel(n)}: ${formatCostUsd(diff.billed)}` : `${by}: ${formatCostUsd(diff.billed)}`)
  const same = n === 1 ? 'that turn' : 'the same turns'
  lines.push(aggregate ? `Estimate for ${same}: ${formatCostUsd(diff.estimate)}` : `List price × tokens: ${formatCostUsd(diff.estimate)}`)
  const sign = diff.usd > 0 ? '+' : '−'
  const percent = Number.isFinite(diff.percent)
    ? ` (${sign}${Math.abs(diff.percent).toLocaleString('en-US', { maximumFractionDigits: 1 })}%)`
    : ''
  lines.push(`Difference: ${sign}${formatCostUsd(Math.abs(diff.usd))}${percent}`)
  const left = split.billedTurns - n
  if (aggregate && left > 0) {
    lines.push(left === 1 ? '1 billed turn has no list price and is left out.' : `${left} billed turns have no list price and are left out.`)
  }
  return lines
}

/** One provider-specific metric, formatted for display. */
export interface ProviderMetricRow {
  key: string
  label: string
  value: string
}

/**
 * Turn `usage.providerMetrics` into rendered rows (JCLAW-1147).
 *
 * Keys arrive as the provider's raw dotted path because the backend collects by shape
 * rather than by allow-list — so the label is derived here rather than mapped, and an
 * unrecognised metric still renders readably instead of being dropped. Cost-suffixed
 * keys format as currency, `_duration` keys as time (Ollama's native API reports them in
 * nanoseconds, JCLAW-1158), and everything else as a count.
 */
export function providerMetricRows(usage: MessageUsage): ProviderMetricRow[] {
  const raw = usage?.providerMetrics
  if (!raw) return []
  const entries = Object.entries(raw).filter(([, v]) => typeof v === 'number' && Number.isFinite(v))
  // Two providers' nests can share a leaf — prompt_tokens_details.audio_tokens and
  // completion_tokens_details.audio_tokens both end in `audio_tokens`, and rendering
  // both as "Audio tokens" makes one turn look like it has a duplicated row.
  const leafCounts = new Map<string, number>()
  for (const [key] of entries) {
    const leaf = metricLeaf(key)
    leafCounts.set(leaf, (leafCounts.get(leaf) ?? 0) + 1)
  }
  return entries
    .map(([key, value]) => ({
      key,
      label: providerMetricLabel(key, (leafCounts.get(metricLeaf(key)) ?? 0) > 1),
      value: formatProviderMetric(key, value),
    }))
    .sort(compareMetricRows)
}

/**
 * Counts, then durations, then costs, and within each the provider's own nest, before
 * falling back to the label.
 *
 * Sorting on the label alone wedged the three `cost_details` rows between the token
 * counts, so a modality count could end up stranded below them looking unrelated.
 * The nest is the provider's own grouping and carries real meaning — `video_tokens`
 * is an input-side count and `image_tokens` an output-side one — so honouring it
 * keeps each pair together instead of interleaving the two sides alphabetically.
 */
function compareMetricRows(a: ProviderMetricRow, b: ProviderMetricRow): number {
  const kind = metricKind(a.key) - metricKind(b.key)
  if (kind !== 0) return kind
  const nest = metricParent(a.key).localeCompare(metricParent(b.key))
  if (nest !== 0) return nest
  const named = namedMetricRank(a.key) - namedMetricRank(b.key)
  if (named !== 0) return named
  return a.label.localeCompare(b.label)
}

/**
 * Ollama's native timings, named for what the operator waits on rather than the daemon's field
 * names, and listed whole first and then in the order the phases happen.
 */
const NAMED_METRICS: ReadonlyArray<readonly [key: string, label: string]> = [
  ['total_duration', 'Model time'],
  ['load_duration', 'Loading the model'],
  ['prompt_eval_duration', 'Reading the prompt'],
  ['eval_duration', 'Writing the reply'],
]

function namedMetricRank(key: string): number {
  const i = NAMED_METRICS.findIndex(([k]) => k === key)
  return i < 0 ? NAMED_METRICS.length : i
}

function metricParent(key: string): string {
  const dot = key.lastIndexOf('.')
  return dot < 0 ? '' : key.slice(0, dot)
}

function metricKind(key: string): number {
  if (isCostMetric(key)) return 2
  if (isDurationMetric(key)) return 1
  return 0
}

function isCostMetric(key: string): boolean {
  return key.endsWith('cost')
}

function isDurationMetric(key: string): boolean {
  return metricLeaf(key).endsWith('_duration')
}

function metricLeaf(key: string): string {
  return key.slice(key.lastIndexOf('.') + 1)
}

/**
 * `cost_details.upstream_inference_cost` → `Upstream inference cost`.
 *
 * When the leaf is ambiguous the parent's first segment is prepended —
 * `prompt_tokens_details.audio_tokens` → `Prompt audio tokens` — which is enough to
 * tell the pair apart without the full dotted path. The row label's tip carries
 * that path verbatim for anyone who needs it.
 */
function providerMetricLabel(key: string, qualify: boolean): string {
  const named = NAMED_METRICS.find(([k]) => k === key)
  if (named) return named[1]
  const leaf = metricLeaf(key).replaceAll('_', ' ').trim()
  if (!leaf) return key
  const dot = key.lastIndexOf('.')
  const parent = dot < 0 ? '' : key.slice(0, dot).split('.').pop()!.split('_')[0]!
  const text = qualify && parent ? `${parent} ${leaf}` : leaf
  return text.charAt(0).toUpperCase() + text.slice(1)
}

function formatProviderMetric(key: string, value: number): string {
  if (isCostMetric(key)) {
    return value > 0 && value < 0.0001 ? '< $0.0001' : '$' + value.toFixed(4)
  }
  if (isDurationMetric(key)) return formatNanosDuration(value)
  return value.toLocaleString()
}

/** `6423727042` → `6.42 s`; `66063999` → `66 ms`; a minute or more as `1m 12s`. */
export function formatNanosDuration(nanos: number): string {
  const ms = nanos / 1e6
  if (ms < 1000) return `${Math.round(ms)} ms`
  const seconds = ms / 1000
  if (seconds < 60) return `${seconds.toFixed(seconds < 10 ? 2 : 1)} s`
  const minutes = Math.floor(seconds / 60)
  return `${minutes}m ${Math.round(seconds - minutes * 60)}s`
}

/**
 * Per-model attribution of a conversation's cumulative cost and turn counts
 * (JCLAW-108). Keys are the `usage.modelId` strings captured per-turn — so
 * switching models mid-conversation produces one entry per model that ran.
 */
export interface ConversationCostPerModel {
  modelId: string
  modelProvider?: string
  turnCount: number
  total: number
}

/**
 * Whole-conversation cost summary (JCLAW-108). `total` is the straight sum of
 * each turn's cost at the price regime in effect when that turn ran — this is
 * what the user actually paid, even when the conversation spans multiple
 * models with different prices (e.g. Kimi → Flash → Sonnet).
 */
export interface ConversationCostBreakdown {
  total: number
  turnCount: number
  perModel: ConversationCostPerModel[]
  split: BilledSplit
}

/**
 * Sum per-turn costs across the conversation, honoring each turn's own
 * embedded pricing. Pricing is frozen at emission time (see
 * `UsageMetricsBuilder.buildUsageJson`), so this function does not need to re-resolve
 * ModelInfo or consult the provider registry — it just calls
 * {@link turnCost} per turn and sums the results. Turns whose cost is unknown
 * contribute zero to the totals but still count toward the per-model turn count so a
 * free-tier regime like Ollama shows "3 turns, $0.00" in the breakdown.
 *
 * Input is a list of `MessageUsage` objects — one per assistant message in
 * the conversation. Caller is responsible for filtering out non-assistant
 * messages and unparsed usage.
 */
export function computeConversationCost(usages: MessageUsage[]): ConversationCostBreakdown {
  const byModel = new Map<string, ConversationCostPerModel>()
  const split = emptyBilledSplit()
  let grandTotal = 0
  let turnCount = 0
  for (const u of usages) {
    turnCount++
    // A fallback's calls count under the fallback's model, and the turn counts once, with its first part (JF-1251).
    usageParts(u).forEach((part, i) => {
      const turns = i === 0 ? 1 : 0
      const cost = turnCost(part)
      addToBilledSplit(split, part, cost)
      const turnTotal = cost.amount ?? 0
      grandTotal += turnTotal
      const key = part.modelId ?? '(unknown)'
      const existing = byModel.get(key)
      if (existing) {
        existing.turnCount += turns
        existing.total += turnTotal
      }
      else {
        byModel.set(key, {
          modelId: key,
          modelProvider: part.modelProvider,
          turnCount: turns,
          total: turnTotal,
        })
      }
    })
  }
  return {
    total: grandTotal,
    turnCount,
    perModel: Array.from(byModel.values()),
    split,
  }
}

/**
 * Compact conversation-level cost label: "$0.0149" across all turns, or
 * "< $0.0001" for sub-tenth-cent totals. Returns null when the conversation
 * has zero turns (fresh/empty); "$0.00" when none was paid.
 */
export function formatConversationCost(breakdown: Omit<ConversationCostBreakdown, 'split'>): string | null {
  if (breakdown.turnCount === 0) return null
  if (breakdown.total === 0) return '$0.00'
  if (breakdown.total < 0.0001) return '< $0.0001'
  return '$' + breakdown.total.toFixed(4)
}

function formatPerModelCost(total: number): string {
  if (total === 0) return '$0.00'
  if (total < 0.0001) return '< $0.0001'
  return '$' + total.toFixed(4)
}

/**
 * Human-readable per-model breakdown, one line per model, in the order the
 * models first appeared, each counting its calls as `unit`. Example:
 *   ollama-cloud/kimi-k2: $0.00 / 3 turns
 *   openrouter/google-flash-preview: $0.0149 / 4 turns
 */
export function formatConversationCostTooltip(breakdown: Omit<ConversationCostBreakdown, 'split'>, unit = 'turn'): string {
  return breakdown.perModel
    .map((pm) => {
      const label = pm.modelProvider ? `${pm.modelProvider}/${pm.modelId}` : pm.modelId
      const cost = formatPerModelCost(pm.total)
      return `${label}: ${cost} / ${pm.turnCount} ${unit}${pm.turnCount === 1 ? '' : 's'}`
    })
    .join('\n')
}

// ──────────────────────────────────────────────────────────────────────────
// Fleet-level aggregation (JCLAW-28)
// ──────────────────────────────────────────────────────────────────────────

/** Per-agent aggregation row in the fleet cost summary. */
export interface FleetCostPerAgent {
  agentId: number
  turnCount: number
  total: number
  prompt: number
  completion: number
  reasoning: number
  cached: number
}

/** Per-channel aggregation row in the fleet cost summary. */
export interface FleetCostPerChannel {
  channelType: string
  turnCount: number
  total: number
  prompt: number
  completion: number
  reasoning: number
  cached: number
}

/** Per-model aggregation row in the fleet cost summary. */
export interface FleetCostPerModel {
  modelId: string
  modelProvider?: string
  turnCount: number
  /**
   * The rows counted for the model: its turns, and each fallback's part of a turn recorded under another model, which
   * adds no turn (JF-1251).
   */
  parts: number
  /** Parts that ran with no recorded price ({@link usagePricing}) and no bill; their cost is unknown, not 0. */
  unpricedTurns: number
  split: BilledSplit
  total: number
  prompt: number
  completion: number
  reasoning: number
  cached: number
}

/**
 * Whole-fleet cost summary (JCLAW-28). Built by {@link computeFleetCost} from
 * a list of raw per-turn rows returned by GET /api/metrics/cost.
 *
 * <p>{@code total} is the straight sum of each turn's cost at the price regime
 * frozen on the row when it was emitted (matches {@link ConversationCostBreakdown}'s
 * semantic). Free-tier turns contribute 0 cost but still count toward
 * {@code turnCount} and the token subtotals so the operator sees activity for
 * all-free agents.
 */
export interface FleetCostBreakdown {
  total: number
  turnCount: number
  prompt: number
  completion: number
  reasoning: number
  cached: number
  /** JF-151: summed over only the rows that record their first call, so older rows stay out of the first-call share. */
  firstPrompt: number
  firstCached: number
  perAgent: FleetCostPerAgent[]
  perChannel: FleetCostPerChannel[]
  perModel: FleetCostPerModel[]
}

/** Raw row shape returned by GET /api/metrics/cost. */
export interface FleetCostRow {
  timestamp: string
  agentId: number
  channelType: string
  /** Original Message.usageJson string. Parse with JSON.parse to MessageUsage. */
  usageJson: string
  /**
   * JCLAW-280: canonical provider name for the conversation that emitted this
   * turn — projected server-side as COALESCE(modelProviderOverride, agent.modelProvider).
   * Used to partition the dashboard by payment modality (per-token vs subscription).
   * Distinct from {@link MessageUsage.modelProvider} embedded in usageJson, which
   * snapshots the agent's provider at turn time and can drift if the agent's
   * provider was swapped after the turn ran.
   */
  modelProvider?: string
  /** The turns the row counts as: 1 when absent, 0 for a fallback's part split from its turn (JF-1251). */
  turns?: number
}

/** Filter shape for {@link computeFleetCost}. Null fields = no filter on that dimension. */
export interface FleetCostFilter {
  agentId: number | null
  channelType: string | null
}

/**
 * Aggregate raw per-turn rows into total/per-agent/per-channel/per-model
 * breakdowns. Filter narrows the input set client-side; the time window is
 * already applied server-side via the {@code since} param. Each filter
 * dimension is independent — null means "all values."
 */
/**
 * Tokens + cost contribution from one turn, in the shape every fleet
 * per-dimension aggregation row uses.
 */
interface TurnContribution {
  cost: TurnCost
  turns: number
  turnTotal: number
  prompt: number
  completion: number
  reasoning: number
  cached: number
}

/** Shared aggregate counters across per-agent/per-channel/per-model rows. */
interface AggregateCounters {
  turnCount: number
  total: number
  prompt: number
  completion: number
  reasoning: number
  cached: number
}

function addContribution(row: AggregateCounters, t: TurnContribution): void {
  row.turnCount += t.turns
  row.total += t.turnTotal
  row.prompt += t.prompt
  row.completion += t.completion
  row.reasoning += t.reasoning
  row.cached += t.cached
}

function newCounters(t: TurnContribution): AggregateCounters {
  return {
    turnCount: t.turns,
    total: t.turnTotal,
    prompt: t.prompt,
    completion: t.completion,
    reasoning: t.reasoning,
    cached: t.cached,
  }
}

/**
 * Upsert into a per-dimension aggregation map: bump counters on an existing
 * row, otherwise seed a fresh one via {@code seed}. Centralises the three
 * near-identical blocks the original computeFleetCost had inline.
 */
function upsertAggregate<K, R extends AggregateCounters>(
  map: Map<K, R>,
  key: K,
  t: TurnContribution,
  seed: () => R,
): void {
  const existing = map.get(key)
  if (existing) addContribution(existing, t)
  else map.set(key, seed())
}

function turnContribution(usage: MessageUsage, turns: number): TurnContribution {
  const cost = turnCost(usage)
  return {
    cost,
    turns,
    turnTotal: cost.amount ?? 0,
    prompt: usage.prompt ?? 0,
    completion: usage.completion ?? 0,
    reasoning: usage.reasoning ?? 0,
    cached: usage.cached ?? 0,
  }
}

function parseUsage(usageJson: string): MessageUsage | null {
  try {
    return JSON.parse(usageJson) as MessageUsage
  }
  catch {
    // Malformed payload — skip rather than crash the whole aggregation.
    // The conversation-detail view does the same defensive handling.
    return null
  }
}

/**
 * Each row as a row per part ({@link usageParts}), so a fallback's bill is counted under the fallback's provider and
 * model, and the turn's own model's part stays where its modality and price put it (JF-1251).
 */
export function splitFailoverRows(rows: FleetCostRow[]): FleetCostRow[] {
  return rows.flatMap((row) => {
    const usage = parseUsage(row.usageJson)
    if (usage?.outsideTurn) return [{ ...row, turns: 0 }]
    if (!usage?.failover) return [row]
    return usageParts(usage).map((part, i) => ({ ...row, usageJson: JSON.stringify(part), turns: i === 0 ? 1 : 0 }))
  })
}

export function computeFleetCost(
  rows: FleetCostRow[],
  filter: FleetCostFilter,
): FleetCostBreakdown {
  const perAgent = new Map<number, FleetCostPerAgent>()
  const perChannel = new Map<string, FleetCostPerChannel>()
  const perModel = new Map<string, FleetCostPerModel>()
  const totals = { turnTotal: 0, prompt: 0, completion: 0, reasoning: 0, cached: 0 }
  let turnCount = 0
  let firstPrompt = 0
  let firstCached = 0

  for (const row of rows) {
    if (filter.agentId !== null && row.agentId !== filter.agentId) continue
    if (filter.channelType !== null && row.channelType !== filter.channelType) continue

    const usage = parseUsage(row.usageJson)
    if (!usage) continue

    const t = turnContribution(usage, row.turns ?? 1)
    turnCount += t.turns
    totals.turnTotal += t.turnTotal
    totals.prompt += t.prompt
    totals.completion += t.completion
    totals.reasoning += t.reasoning
    totals.cached += t.cached
    if (typeof usage.firstPrompt === 'number') {
      firstPrompt += usage.firstPrompt
      firstCached += usage.firstCached ?? 0
    }

    upsertAggregate(perAgent, row.agentId, t, () => ({ agentId: row.agentId, ...newCounters(t) }))
    upsertAggregate(perChannel, row.channelType, t, () => ({ channelType: row.channelType, ...newCounters(t) }))
    // Per-model. Use modelId as key, falling back to '(unknown)' for rows
    // that pre-date JCLAW-107's model-identity capture.
    const modelKey = usage.modelId ?? '(unknown)'
    upsertAggregate(perModel, modelKey, t, () => ({
      modelId: modelKey, modelProvider: usage.modelProvider, parts: 0, unpricedTurns: 0, split: emptyBilledSplit(),
      ...newCounters(t),
    }))
    const model = perModel.get(modelKey)!
    model.parts++
    if (usagePricing(usage) === 'unpriced' && t.cost.billed === null) model.unpricedTurns++
    addToBilledSplit(model.split, usage, t.cost)
  }

  return {
    total: totals.turnTotal,
    turnCount,
    prompt: totals.prompt,
    completion: totals.completion,
    reasoning: totals.reasoning,
    cached: totals.cached,
    firstPrompt,
    firstCached,
    // Sort all three breakdowns by cost descending so the highest-spend rows
    // surface first in the table view.
    perAgent: Array.from(perAgent.values()).sort((a, b) => b.total - a.total),
    perChannel: Array.from(perChannel.values()).sort((a, b) => b.total - a.total),
    perModel: Array.from(perModel.values()).sort((a, b) => b.total - a.total),
  }
}

/** `cached` as a share of `prompt`, or null when there were no prompt tokens. */
export function cacheShare(cached: number, prompt: number): number | null {
  return prompt > 0 ? cached / prompt : null
}

/** A share as a whole percent, e.g. `0.15` → "15%"; null → "—". */
export function formatShare(share: number | null): string {
  return share === null ? '—' : `${Math.round(share * 100)}%`
}

/** Distinct channel types present in the row set, sorted alphabetically. */
/** The agent id and channel the cost endpoint sends the calls no turn records under (JF-1439). */
export const OUTSIDE_TURN_AGENT_ID = 0
export const OUTSIDE_TURN_CHANNEL = 'outside-turn'
export const OUTSIDE_TURN_LABEL = 'Outside turns'

/** A channel as the filter names it: the calls no turn records under their own label, any other as sent. */
export function channelLabel(channel: string): string {
  return channel === OUTSIDE_TURN_CHANNEL ? OUTSIDE_TURN_LABEL : channel
}

export function listChannelsInRows(rows: FleetCostRow[]): string[] {
  const set = new Set<string>()
  for (const r of rows) set.add(r.channelType)
  return Array.from(set).sort((a, b) => a.localeCompare(b))
}

/** Format dollar amount with the same convention as formatUsageCost. */
export function formatCostUsd(cost: number): string {
  if (cost === 0) return '$0.00'
  if (cost < 0.0001) return '< $0.0001'
  return '$' + cost.toFixed(4)
}

/**
 * Format a stat-strip headline amount in plain-currency style — "$120"
 * when whole, "$99.99" otherwise. Rounds to the *nearest* cent, so a
 * sub-half-cent amount reads as "$0" (e.g. $0.0001 → "$0", $0.0149 → "$0.01",
 * $0.015 → "$0.02"). Used for the Per-Token cost stat, the Subscription fee,
 * and the Combined Total — every headline figure is consistent. The per-model
 * table cells keep four-decimal precision via {@link formatCostUsd} because
 * per-row cost contribution still needs sub-cent granularity, which is why a
 * row can show "$0.0101" while its rounded headline total shows "$0.01".
 */
export function formatStatCurrency(amount: number): string {
  const cents = Math.round(amount * 100)
  if (cents === 0) return '$0'
  const dollars = cents / 100
  return dollars % 1 === 0 ? `$${dollars.toFixed(0)}` : `$${dollars.toFixed(2)}`
}

/**
 * Tooltip breakdown showing each billing category separately; a split turn's, one line per provider's part, led by its
 * hosts. A billed turn's amount is its bill, so when the bill differs from the price × tokens, a last line carries the
 * parts as shown to it, and the tip adds up to the figure it hangs off. A bill equal to the price × tokens adds none,
 * though the parts, each rounded, may then sum to a millionth either side of it: that gap is the rounding's, not a
 * difference in what the provider charged.
 */
export function formatUsageCostTooltip(usage: MessageUsage): string {
  const b = computeUsageCostBreakdown(usage)
  if (b === null) return ''
  const groups = usage.hostGroups ?? []
  const lines = groups.length === 0
    ? [{ lead: '', parts: costCategories(b, usage.completion) }]
    : groups.map(g => ({ lead: `${namedHosts(g.servedBy)}: `, parts: costCategories(breakdownAt(g, g.hostPrices), g.completion) }))
  const text = lines.map(l => l.lead + l.parts.map(p => p.text).join(' · '))
  const { billed } = turnCost(usage)
  if (billed !== null) {
    const shown = lines.reduce((sum, l) => sum + l.parts.reduce((partSum, p) => partSum + p.micros, 0), 0)
    const bill = shownMicros(billed)
    if (bill !== shown && bill !== shownMicros(b.total)) {
      const by = usage.modelProvider ?? 'the provider'
      text.push(`These come to ${fromMicros(shown)}; ${by} billed ${fromMicros(bill)}, `
        + `${fromMicros(Math.abs(bill - shown))} ${bill > shown ? 'more' : 'less'}.`)
    }
  }
  return text.join('\n')
}

// Whole millionths of a dollar as the tip prints them, so its sums hold for the figures on screen.
const shownMicros = (usd: number) => Math.round(Number(usd.toFixed(6)) * 1_000_000)
const fromMicros = (micros: number) => `$${(micros / 1_000_000).toFixed(6)}`

function costCategories(b: UsageCostBreakdown, completion: number): { text: string, micros: number }[] {
  const parts: { text: string, micros: number }[] = []
  const add = (label: string, cost: number, tokens: number, price: string) => parts.push({
    text: `${label}: $${cost.toFixed(6)} (${tokens.toLocaleString()} × $${price}/M)`,
    micros: shownMicros(cost),
  })
  if (b.uncachedInputTokens > 0) add('Input', b.uncachedInputCost, b.uncachedInputTokens, String(b.effectivePromptPrice))
  if (b.cacheReadTokens > 0) add('Cache read', b.cacheReadCost, b.cacheReadTokens, b.effectiveCachedReadPrice.toFixed(4))
  if (b.cacheWriteTokens > 0) add('Cache write', b.cacheWriteCost, b.cacheWriteTokens, b.effectiveCacheWritePrice.toFixed(4))
  if (completion > 0) add('Output', b.outputCost, completion, String(b.effectiveCompletionPrice))
  return parts
}
