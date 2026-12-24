<script setup lang="ts">
/**
 * Fleet-level cost dashboard section (JCLAW-28). Renders above the Chat
 * Performance section on the home dashboard. Aggregates persisted token
 * usage and cost across all conversations matching the operator's filter
 * combination of agent + channel + time window.
 *
 * <p>Its reset (JF-1204) deletes nothing, unlike Chat Performance's and Chat Compression's: the usage records are the
 * replies' own, which compaction and routing read too, so the server only moves the point it counts from, and the
 * panel says when that is. The time window (7d/30d/all-time) spans whatever history exists after it.
 *
 * <p>Single fetch per window change; agent + channel filter changes are
 * client-side over the loaded rows. Keeps filter switches instant and
 * the network surface small.
 */
import {
  ArrowDownTrayIcon, ChartBarIcon, ChevronDownIcon, ChevronUpIcon,
  InformationCircleIcon, TableCellsIcon, TrashIcon,
} from '@heroicons/vue/24/outline'
import type { Agent, RouterStatus } from '~/types/api'
import BilledCostChip from '~/components/BilledCostChip.vue'
import CostAmount from '~/components/CostAmount.vue'
import ScopeChip from '~/components/ScopeChip.vue'
import ShareBar from '~/components/ShareBar.vue'
import SubscriptionValueCard from '~/components/SubscriptionValueCard.vue'
import TextTip from '~/components/TextTip.vue'
import { formatDateTime } from '~/utils/schedule'
import {
  channelLabel,
  computeFleetCost,
  formatBilledSplit,
  formatCostUsd,
  formatStatCurrency,
  listChannelsInRows,
  OUTSIDE_TURN_AGENT_ID,
  OUTSIDE_TURN_LABEL,
  splitFailoverRows,
  usagePricing,
  type FleetCostBreakdown,
  type FleetCostFilter,
  type FleetCostPerModel,
  type FleetCostRow,
  type MessageUsage,
} from '~/utils/usage-cost'
import {
  accountSplit,
  FIGURE_TRIGGER,
  formatAccountShare,
  formatDay,
  formatRatePerMillion,
  formatTokensCompact,
  hasPublishedRates,
  planLine,
  providerReading,
  subscriptionPlan,
  VERDICT_LOOK,
  verdictKind,
  verdictRatio,
  verdictWindows,
  WINDOW_ORDER,
  type SubscriptionValue,
  type SubscriptionWindowKey,
} from '~/utils/subscription-value'

// A provider chip's filter. Its ::after stretches its click area and focus ring over the chip's `relative` box, and
// the chip's figures stack above it as tip triggers of their own, since a button cannot hold another.
const STRETCHED_FILTER = 'block text-left focus:outline-none after:absolute after:inset-0 focus-visible:after:ring-2 '
  + 'focus-visible:after:ring-ring'

interface CostResponse {
  since: string
  /** When the operator last reset the panel (JF-1204); the server counts no usage before it. */
  resetAt?: string | null
  rows: FleetCostRow[]
  /** Each subscription's fee and money's worth per window, fleet-wide (JF-1353). */
  subscriptions?: SubscriptionValue[]
}

const props = defineProps<{
  agents: Agent[] | null | undefined
}>()

type WindowKey = '7d' | '30d' | 'all'
type CostView = 'table' | 'chart'

const WINDOW_LABELS: Record<WindowKey, string> = {
  '7d': 'Last 7 days',
  '30d': 'Last 30 days',
  'all': 'All time',
}

// Short labels for the segmented window selector (mirrors Chat Compression's 7d/30d/All control).
const WINDOWS: { key: WindowKey, label: string }[] = [
  { key: '7d', label: '7d' },
  { key: '30d', label: '30d' },
  { key: 'all', label: 'All' },
]

const STORAGE_KEY = 'jclaw:chat-cost:settings'

const selectedWindow = ref<WindowKey>('30d')
const selectedAgentId = ref<number | null>(null)
const selectedChannel = ref<string | null>(null)
const view = ref<CostView>('table')

// Cost-column tooltip state. Teleport-to-body so the popover escapes
// the table wrapper's overflow-x-auto clip (which implicitly clips Y
// too, masking an in-flow absolute-positioned tooltip — see the
// JCLAW-292-era cost-table polish for the original repro). Coords are
// expressed as right/bottom offsets from the viewport edges so the
// tooltip lands above the icon, right-aligned, without needing to
// know its own height up front.
const costTooltipVisible = ref(false)
const costTooltipBottom = ref(0)
const costTooltipRight = ref(0)
function showCostTooltip(event: MouseEvent | FocusEvent) {
  const el = event.currentTarget as HTMLElement | null
  if (!el) return
  const r = el.getBoundingClientRect()
  costTooltipBottom.value = globalThis.innerHeight - r.top + 4
  costTooltipRight.value = globalThis.innerWidth - r.right
  keepCostTooltip()
  costTooltipVisible.value = true
  globalThis.addEventListener('keydown', hideCostTooltipOnEscape)
}
let costTooltipHideTimer: ReturnType<typeof setTimeout> | null = null
// The delay lets the pointer cross the 4px gap onto the tooltip, which stays open while hovered (WCAG 1.4.13).
function scheduleHideCostTooltip() {
  keepCostTooltip()
  costTooltipHideTimer = setTimeout(hideCostTooltip, 150)
}
function keepCostTooltip() {
  if (costTooltipHideTimer) clearTimeout(costTooltipHideTimer)
  costTooltipHideTimer = null
}
function hideCostTooltip() {
  keepCostTooltip()
  costTooltipVisible.value = false
  globalThis.removeEventListener('keydown', hideCostTooltipOnEscape)
}
function hideCostTooltipOnEscape(e: KeyboardEvent) {
  if (e.key === 'Escape') hideCostTooltip()
}
onBeforeUnmount(hideCostTooltip)
// Provider-chip filter for the Subscription subsection. When set, the
// subscription per-model table + tfoot Total + Combined Total all narrow
// to that provider's models and prorated bill. Click the same chip again
// to clear. Persisted alongside the other filter dropdowns.
const selectedSubscriptionProvider = ref<string | null>(null)
// The subscription whose money's-worth card is open under the tiles (JF-1400): one at a time, and none until the
// operator opens one. Persisted with the filters.
const openSubscription = ref<string | null>(null)

// Per-token chip filter — same toggle semantics as the subscription chip,
// scoping the per-token table / chart / totals to one provider. Persisted
// alongside the rest.
const selectedPerTokenProvider = ref<string | null>(null)

// Persist filter choices across page reloads — same convention as Chat
// Performance's channel selector. Failure-tolerant for SSR / privacy-mode.
onMounted(() => {
  try {
    const raw = localStorage.getItem(STORAGE_KEY)
    if (!raw) return
    const parsed = JSON.parse(raw) as Partial<{
      window: WindowKey
      agentId: number | null
      channel: string | null
      view: CostView
      subscriptionProvider: string | null
      openSubscription: string | null
      perTokenProvider: string | null
    }>
    if (parsed.window && (parsed.window in WINDOW_LABELS)) selectedWindow.value = parsed.window
    if (parsed.agentId !== undefined) selectedAgentId.value = parsed.agentId
    if (parsed.channel !== undefined) selectedChannel.value = parsed.channel
    if (parsed.view === 'chart' || parsed.view === 'table') view.value = parsed.view
    if (parsed.subscriptionProvider !== undefined) selectedSubscriptionProvider.value = parsed.subscriptionProvider
    if (parsed.openSubscription !== undefined) openSubscription.value = parsed.openSubscription
    if (parsed.perTokenProvider !== undefined) selectedPerTokenProvider.value = parsed.perTokenProvider
  }
  catch { /* ignore */ }
})

function persistSettings() {
  try {
    localStorage.setItem(STORAGE_KEY, JSON.stringify({
      window: selectedWindow.value,
      agentId: selectedAgentId.value,
      channel: selectedChannel.value,
      view: view.value,
      subscriptionProvider: selectedSubscriptionProvider.value,
      openSubscription: openSubscription.value,
      perTokenProvider: selectedPerTokenProvider.value,
    }))
  }
  catch { /* ignore */ }
}

watch(
  [selectedWindow, selectedAgentId, selectedChannel, view, selectedSubscriptionProvider, openSubscription,
    selectedPerTokenProvider],
  persistSettings,
)

// Compute the ISO `since` param for the current window. "all" sends a
// far-past date so the server returns everything; cleaner than special-
// casing a missing param on both sides.
const sinceParam = computed(() => {
  if (selectedWindow.value === 'all') {
    return new Date(0).toISOString()
  }
  const days = selectedWindow.value === '7d' ? 7 : 30
  const ms = Date.now() - days * 24 * 60 * 60 * 1000
  return new Date(ms).toISOString()
})

// `subscriptions` asks for the money's-worth figures, which Chat Compression's read of the same rows leaves out.
const { data: costData, refresh, pending, status: costStatus } = useFetch<CostResponse>('/api/metrics/cost', {
  query: { since: sinceParam, subscriptions: 'true' },
  default: () => ({ since: '', rows: [] }),
  watch: [sinceParam],
})

// Track whether the first fetch has resolved so we can suppress the
// "Loading cost data…" skeleton on subsequent refreshes. useFetch keeps
// the prior `data` populated during a refresh, but `pending` still flips
// true → false each tick — naively binding the skeleton to `pending`
// causes the panel to flash on every parent poll.
const hasLoadedOnce = ref(false)
watch(pending, (p) => {
  if (!p) hasLoadedOnce.value = true
})

// JCLAW-289 update: the parent dashboard (pages/index.vue) owns the single
// 5 s tick and drives our refresh() via a template ref, so this component
// no longer keeps its own setInterval. Centralising the timer aligns all
// three panels' refreshes on the same tick and eliminates the per-panel
// pending flicker that staggered timers caused. defineExpose at the
// bottom keeps refresh() callable from outside.

// A turn that failed over is a row per part, so the fallback's bill is counted under its provider (JF-1251).
const rows = computed<FleetCostRow[]>(() => splitFailoverRows(costData.value?.rows ?? []))

const resetAt = computed(() => costData.value?.resetAt ?? null)
// The subscription table's turns: the selected window's, cut at the reset as every row is; "all" asks from 1970.
const subscriptionTableSpan = computed(() => {
  const since = costData.value?.since
  const reset = resetAt.value
  if (reset && since === reset) return `Turns since the ${formatDay(reset)} reset`
  if (!since || Date.parse(since) <= 0) return 'Every recorded turn'
  return `Turns since ${formatDay(since)}`
})
const resetting = ref(false)
const { saveError: resetError, attempt } = useSaveAttempt()

async function resetCost() {
  if (resetting.value) return
  resetting.value = true
  if (await attempt(() => $fetch('/api/metrics/cost', { method: 'DELETE' }))) await refresh()
  resetting.value = false
}

// JCLAW-280: provider modality + monthly subscription price. Drives the
// per-token vs subscription partition of the Chat Cost dashboard. Defaults
// (empty maps) are safe: every row is treated as PER_TOKEN and the
// subscription subsection collapses to nothing until /api/providers loads.
interface ProviderInfo {
  name: string
  paymentModality: 'PER_TOKEN' | 'SUBSCRIPTION'
  subscriptionMonthlyUsd: number
  supportedModalities: ('PER_TOKEN' | 'SUBSCRIPTION')[]
}
const { data: providersInfo, status: providersStatus } = useFetch<ProviderInfo[]>('/api/providers', {
  default: () => [],
})

// Saved filters are restored before either fetch lands, while every list they are checked
// against is still empty, so the resets below wait for both or each reload would clear them.
// A failed fetch counts as finished: the view then renders from the defaults.
const dataSettled = computed(() => [costStatus.value, providersStatus.value]
  .every(s => s === 'success' || s === 'error'))

const modalityByProvider = computed(() => {
  const m = new Map<string, 'PER_TOKEN' | 'SUBSCRIPTION'>()
  for (const p of providersInfo.value ?? []) m.set(p.name, p.paymentModality)
  return m
})

/**
 * Resolve a row's billing provider — the one that actually served the
 * turn, not the conversation's owning provider. Sources from
 * usageJson.modelProvider (snapshotted at emission time per JCLAW-107)
 * because that's what reflects per-turn billing reality when an agent
 * swaps providers mid-conversation. Falls back to the conversation-level
 * r.modelProvider only when the snapshot is missing (very old rows from
 * before JCLAW-107 captured the field).
 */
function rowBillingProvider(r: FleetCostRow): string | undefined {
  try {
    const u = JSON.parse(r.usageJson) as MessageUsage
    if (u.modelProvider) return u.modelProvider
  }
  catch { /* fall through to conversation-level */ }
  return r.modelProvider
}

function isFreeRow(r: FleetCostRow): boolean {
  try {
    return usagePricing(JSON.parse(r.usageJson) as MessageUsage) === 'free'
  }
  catch {
    return false
  }
}

// Partition raw rows by modality. Rows whose provider doesn't match a
// known SUBSCRIPTION provider fall into the per-token bucket — that covers
// rows from registry-removed providers and any pre-JCLAW-280 rows where
// the modality wasn't yet a concept. A non-subscription turn priced at 0
// goes to the Free section instead (JF-1225).
const perTokenRows = computed<FleetCostRow[]>(() =>
  rows.value.filter(r => modalityByProvider.value.get(rowBillingProvider(r) ?? '') !== 'SUBSCRIPTION' && !isFreeRow(r)),
)
const freeRows = computed<FleetCostRow[]>(() =>
  rows.value.filter(r => modalityByProvider.value.get(rowBillingProvider(r) ?? '') !== 'SUBSCRIPTION' && isFreeRow(r)),
)
const subscriptionRows = computed<FleetCostRow[]>(() =>
  rows.value.filter(r => modalityByProvider.value.get(rowBillingProvider(r) ?? '') === 'SUBSCRIPTION'),
)

// Configured subscription providers. Drives the fee accrual — the
// operator is paying the monthly regardless of in-window activity, so a
// quiet week still shows the fee. Distinct from
// `subscriptionRows`-derived stats, which reflect only activity that
// actually happened.
const configuredSubscriptionProviders = computed(() => {
  const out: ProviderInfo[] = []
  for (const p of providersInfo.value ?? []) {
    if (p.paymentModality === 'SUBSCRIPTION') out.push(p)
  }
  return out
})

// Display names for the configured-provider tooltip. Mirrors the
// PROVIDER_LABELS map (small enough that duplicating is
// cheaper than threading a shared util through). Unknown providers fall
// back to their raw registry name.
const PROVIDER_DISPLAY_NAMES: Record<string, string> = {
  'ollama-cloud': 'Ollama Cloud',
  'openrouter': 'OpenRouter',
  'together': 'TogetherAI',
  'ollama-local': 'Ollama Local',
  'lm-studio': 'LM Studio',
}
// Who publishes a subscription's per-model rates, as the money's-worth card names them.
const RATE_PUBLISHERS: Record<string, string> = {
  'ollama-cloud': 'Ollama',
}

// The server sends each subscription's fee per window (JF-1353): monthly × days ÷ 30, counted from the later of the
// window's own start, the provider's start date and the Chat Cost reset (with no start date, All from its first turn),
// so the fee shown here and the fee its verdicts weigh are one figure.
const subscriptionValueByProvider = computed(() =>
  new Map((costData.value?.subscriptions ?? []).map(s => [s.provider, s])))

// The plan a tile names and the credits its card weighs. Lazy, so the status call, which reads ollama.com when its
// reading is stale, never holds the panel; read only while a subscription has published rates, and again with each
// cost refresh, so the credits stay as current as the figures.
const { data: routerStatus, execute: readRouterStatus } = useLazyFetch<RouterStatus>('/api/router/status', {
  immediate: false,
})
watch(() => ((costData.value?.subscriptions ?? []).some(s => hasPublishedRates(s)) ? costData.value : null), (data) => {
  if (data) void readRouterStatus()
}, { immediate: true })

function serverFee(name: string): number | undefined {
  return subscriptionValueByProvider.value.get(name)?.windows.find(w => w.key === selectedWindow.value)?.fee
}
// JCLAW-280: per-provider subscription breakdown rows. Each row appears
// in the Subscription tfoot just above the Total row, with the window's
// fee in the Cost cell: the server's (serverFee), or windowDays' pro-rating
// for a provider the response does not carry yet. The Total fee is the
// literal sum of these rows, so the operator can see exactly which
// providers are contributing how much.
const subscriptionProviderBreakdown = computed(() =>
  configuredSubscriptionProviders.value.map(p => ({
    name: p.name,
    displayName: PROVIDER_DISPLAY_NAMES[p.name] ?? p.name,
    proRatedFee: serverFee(p.name) ?? (Number(p.subscriptionMonthlyUsd) || 0) * (windowDays.value / 30),
  })),
)

// Channel options: only channel kinds that have data in the loaded window.
// Operator filtering by a channel that has no data would be confusing;
// surfacing only-with-data matches Chat Performance's behavior.
const availableChannels = computed(() => listChannelsInRows(rows.value))

// Reset filters that no longer make sense as the data set changes.
watchEffect(() => {
  if (dataSettled.value && selectedChannel.value !== null
    && !availableChannels.value.includes(selectedChannel.value)) {
    selectedChannel.value = null
  }
})
// Clear the subscription-chip filter if the operator removes that
// provider from configuration (e.g., toggles modality on Settings).
// Mirror the channel reset above so the chip can't get stuck pointing
// at a provider that no longer renders.
watchEffect(() => {
  if (dataSettled.value && selectedSubscriptionProvider.value !== null
    && !configuredSubscriptionProviders.value.some(p => p.name === selectedSubscriptionProvider.value)) {
    selectedSubscriptionProvider.value = null
  }
})
watchEffect(() => {
  if (dataSettled.value && openSubscription.value !== null
    && !configuredSubscriptionProviders.value.some(p => p.name === openSubscription.value)) {
    openSubscription.value = null
  }
})

const filter = computed<FleetCostFilter>(() => ({
  agentId: selectedAgentId.value,
  channelType: selectedChannel.value,
}))
// An agent or channel filter shows that slice's share of each subscription fee, not the bill.
const isSliced = computed(() => selectedAgentId.value !== null || selectedChannel.value !== null)

const breakdown = computed<FleetCostBreakdown>(() =>
  computeFleetCost(rows.value, filter.value),
)

// Subscription rows narrowed by the chip filter. When no chip is
// selected this just re-exports subscriptionRows. The unfiltered version
// (subscriptionRows) is still needed for has-usage checks on the chips
// themselves — otherwise selecting one chip would make every other chip
// look like "no usage" and become un-clickable, trapping the operator
// in the current selection.
const filteredSubscriptionRows = computed<FleetCostRow[]>(() => {
  const sel = selectedSubscriptionProvider.value
  if (sel === null) return subscriptionRows.value
  return subscriptionRows.value.filter(r => rowBillingProvider(r) === sel)
})

// JCLAW-280: per-modality breakdowns. The original `breakdown` stays as the
// whole-fleet aggregate (still used by the agent/channel filter availability
// logic and as the source of `hasData`); the partitioned breakdowns drive
// the rendered subsections.
// Per-token rows narrowed by the chip filter. When no chip is selected
// this re-exports perTokenRows. Mirrors filteredSubscriptionRows.
const filteredPerTokenRows = computed<FleetCostRow[]>(() => {
  const sel = selectedPerTokenProvider.value
  if (sel === null) return perTokenRows.value
  return perTokenRows.value.filter(r => rowBillingProvider(r) === sel)
})
const perTokenBreakdown = computed<FleetCostBreakdown>(() =>
  computeFleetCost(filteredPerTokenRows.value, filter.value),
)
// Unfiltered per-token breakdown — drives the provider cards, which must
// list every provider regardless of the active chip. Mirrors
// unfilteredSubscriptionBreakdown.
const unfilteredPerTokenBreakdown = computed<FleetCostBreakdown>(() =>
  computeFleetCost(perTokenRows.value, filter.value),
)

function perModelCostTitle(m: FleetCostPerModel): string | undefined {
  const lines = [
    formatBilledSplit(m.split),
    m.unpricedTurns > 0 ? `${m.unpricedTurns} of ${m.parts} turns or fallback calls ran with no recorded price, so their cost is unknown` : null,
  ].filter(Boolean)
  return lines.length ? lines.join('\n') : undefined
}

const freeBreakdown = computed<FleetCostBreakdown>(() =>
  computeFleetCost(freeRows.value, filter.value),
)
// A free model can have rows and no turn: a fallback's part of a turn counted under its own model (JF-1251).
const hasFreeData = computed(() => freeBreakdown.value.perModel.length > 0)

// Busiest first: with every cost at $0.00, turns are what tells the models apart.
const freePerModel = computed<FleetCostPerModel[]>(() =>
  [...freeBreakdown.value.perModel].sort((a, b) =>
    b.turnCount - a.turnCount || modelLabel(a).localeCompare(modelLabel(b))),
)

const UNKNOWN_PROVIDER = '(unknown)'
const freeProviderCards = computed(() => {
  const byProvider = new Map<string, { turns: number, tokens: number }>()
  for (const m of freeBreakdown.value.perModel) {
    const name = m.modelProvider ?? UNKNOWN_PROVIDER
    const entry = byProvider.get(name) ?? { turns: 0, tokens: 0 }
    entry.turns += m.turnCount
    entry.tokens += m.prompt + m.completion + m.reasoning
    byProvider.set(name, entry)
  }
  return [...byProvider.entries()]
    .map(([name, v]) => ({ name, displayName: PROVIDER_DISPLAY_NAMES[name] ?? name, ...v }))
    .sort((a, b) => b.turns - a.turns || a.name.localeCompare(b.name))
})

const freeChartRows = computed(() =>
  freePerModel.value.map(m => ({
    label: modelLabel(m),
    tokens: m.prompt + m.completion + m.reasoning,
    turnCount: m.turnCount,
  })).sort((a, b) => b.tokens - a.tokens),
)
const freeChartMaxTokens = computed(() =>
  Math.max(1, ...freeChartRows.value.map(r => r.tokens)),
)

// Per-token provider rollup cards — total spend and average $/1M per
// provider, the per-token analogue of a subscription card's effective
// rate. avg $/1M = total cost ÷ (prompt + completion + reasoning) × 1M —
// the same cached-excluded token key the rate math uses elsewhere (cached
// ⊂ prompt). Built off the unfiltered breakdown so every provider shows
// regardless of the active chip; only providers with paid activity get a
// card. Sorted by
// spend descending so the priciest provider leads.
const perTokenProviderBreakdown = computed(() => {
  const byProvider = new Map<string, { cost: number, tokens: number }>()
  for (const m of unfilteredPerTokenBreakdown.value.perModel) {
    const provider = m.modelProvider
    if (!provider) continue
    const entry = byProvider.get(provider) ?? { cost: 0, tokens: 0 }
    entry.cost += m.total
    entry.tokens += m.prompt + m.completion + m.reasoning
    byProvider.set(provider, entry)
  }
  return [...byProvider.entries()]
    .filter(([, v]) => v.cost > 0)
    .map(([name, v]) => ({
      name,
      displayName: PROVIDER_DISPLAY_NAMES[name] ?? name,
      totalCost: v.cost,
      avgPerMillion: v.tokens > 0 ? (v.cost / v.tokens) * 1_000_000 : null,
    }))
    .sort((a, b) => b.totalCost - a.totalCost)
})

// As with the subscription chips, filtering to the only provider would change nothing.
const perTokenFilterable = computed(() => perTokenProviderBreakdown.value.length > 1)

// Clear the per-token chip if its provider drops out of the window (e.g.,
// the operator changes the agent/channel filter so that provider no longer
// has paid activity), or it is the only one left. Mirrors the
// subscription-chip reset. Placed after perTokenProviderBreakdown so its
// immediate run doesn't hit the TDZ.
watchEffect(() => {
  if (dataSettled.value && selectedPerTokenProvider.value !== null
    && (!perTokenFilterable.value
      || !perTokenProviderBreakdown.value.some(p => p.name === selectedPerTokenProvider.value))) {
    selectedPerTokenProvider.value = null
  }
})
const subscriptionBreakdown = computed<FleetCostBreakdown>(() =>
  computeFleetCost(filteredSubscriptionRows.value, filter.value),
)
// Unfiltered subscription breakdown — drives the chip-disabled state.
// A chip is clickable only if its provider had at least one row (a turn, or a
// fallback's part of one) in the window under the active agent/channel filters; the chip's "has usage"
// check has to consult this, not the chip-filtered version above.
const unfilteredSubscriptionBreakdown = computed<FleetCostBreakdown>(() =>
  computeFleetCost(subscriptionRows.value, filter.value),
)
const subscriptionProvidersWithUsage = computed<Set<string>>(() => {
  const set = new Set<string>()
  for (const m of unfilteredSubscriptionBreakdown.value.perModel) {
    if (m.parts > 0 && m.modelProvider) set.add(m.modelProvider)
  }
  return set
})

// With one provider in use, its chip would show the same rows and only drop the unused
// subscriptions' fees from the totals, so the chips filter only when two have usage.
const subscriptionFilterable = computed(() => subscriptionProvidersWithUsage.value.size > 1)
watchEffect(() => {
  if (!subscriptionFilterable.value) selectedSubscriptionProvider.value = null
})

const DAY_MS = 24 * 60 * 60 * 1000

// Window length in days, the fallback pro-rating for a configured subscription the cost response
// carries no fee for (a provider added since the last fetch); the server's fee, counted from the
// start date, replaces it otherwise. All falls back to the full row set's earliest timestamp.
//
// After a reset (JF-1204) the fee, like the usage, counts only from the reset point, so a window
// reaching back past it is cut there and All starts there. costData is read here rather than
// through resetAt so that each refetch recomputes the days since the reset.
const windowDays = computed(() => {
  const resetMs = Date.parse(costData.value?.resetAt ?? '')
  const sinceReset = Number.isFinite(resetMs) ? Math.max(0, Date.now() - resetMs) / DAY_MS : Infinity
  if (selectedWindow.value === '7d') return Math.min(7, sinceReset)
  if (selectedWindow.value === '30d') return Math.min(30, sinceReset)
  if (sinceReset !== Infinity) return sinceReset
  const allRows = rows.value
  if (allRows.length === 0) return 30
  let earliest = Date.now()
  for (const r of allRows) {
    const t = Date.parse(r.timestamp)
    if (!Number.isNaN(t) && t < earliest) earliest = t
  }
  const spanMs = Math.max(0, Date.now() - earliest)
  return Math.max(1, spanMs / DAY_MS)
})

// Subscription accrual = the sum of every configured subscription's
// window fee (subscriptionProviderBreakdown), which counts from the start
// date or the reset, not from the window's usage: the fee is paid whether
// the provider was used this week or not. When a chip filter is
// active, this narrows to the selected provider's bill only, so the
// Subscription tfoot Total and the Combined Total flow naturally to
// that provider's number (e.g., $100 for Ollama Cloud rather than
// $120 for the full configured stack). Under an agent or channel filter
// it is that slice's share instead, which its allocations already are.
const subscriptionFee = computed(() => {
  if (isSliced.value) return subscriptionPerModelAllocated.value.reduce((t, m) => t + m.allocatedCost, 0)
  const sel = selectedSubscriptionProvider.value
  return subscriptionProviderBreakdown.value
    .filter(p => sel === null || p.name === sel)
    .reduce((t, p) => t + p.proRatedFee, 0)
})

/**
 * Toggle the subscription chip filter — click a chip to scope the
 * subscription table to that provider; click the same chip again to
 * clear back to the all-providers view. Routed through a helper so the
 * disabled-chip case (non-selected + no-usage) can short-circuit
 * without trying to set state.
 */
// A tile with no usage this window is muted; one with a card keeps its toggle at full strength and mutes only the
// filter it cannot use.
function subscriptionTileClass(name: string, hasCard: boolean): string {
  if (selectedSubscriptionProvider.value === name) return `${providerBorderColor(name)} bg-muted/40`
  if (!subscriptionProvidersWithUsage.value.has(name)) return hasCard ? 'border-border bg-muted/10' : 'border-border bg-muted/10 opacity-50'
  return subscriptionFilterable.value ? 'border-border bg-muted/20 hover:bg-muted/30' : 'border-border bg-muted/20'
}

function onSubscriptionChipClick(name: string) {
  if (selectedSubscriptionProvider.value === name) {
    selectedSubscriptionProvider.value = null
    return
  }
  if (!subscriptionProvidersWithUsage.value.has(name)) return
  selectedSubscriptionProvider.value = name
}

/**
 * Toggle the per-token chip filter. No no-usage guard like the
 * subscription chip needs — every per-token card represents a provider
 * with paid activity this window; the chips are disabled only when there
 * is one (see perTokenFilterable).
 */
function onPerTokenChipClick(name: string) {
  selectedPerTokenProvider.value = selectedPerTokenProvider.value === name ? null : name
}

// Subscription subsection visibility — render whenever the operator has
// at least one subscription provider configured, so the standing fee
// accrual is always surfaced even on weeks with no subscription-modality
// activity. Per-token visibility is governed by the pre-existing
// `hasPerTokenRows` (defined below) which also gates the per-model table —
// keeping a single source of truth means the strip and the table can't
// disagree about whether to render.
const hasSubscriptionSection = computed(() => configuredSubscriptionProviders.value.length > 0)

// Combined total = per-token actuals + pro-rated subscription accrual.
const combinedTotal = computed(() => perTokenBreakdown.value.total + subscriptionFee.value)

// JCLAW-280: combined activity stats — sum the per-token, subscription and free breakdowns so the
// footer can mirror the per-subsection strip layout with grand totals across all three.
const combinedTurns = computed(() => perTokenBreakdown.value.turnCount + subscriptionBreakdown.value.turnCount + freeBreakdown.value.turnCount)
const combinedPrompt = computed(() => perTokenBreakdown.value.prompt + subscriptionBreakdown.value.prompt + freeBreakdown.value.prompt)
const combinedCompletion = computed(() => perTokenBreakdown.value.completion + subscriptionBreakdown.value.completion + freeBreakdown.value.completion)
const combinedReasoning = computed(() => perTokenBreakdown.value.reasoning + subscriptionBreakdown.value.reasoning + freeBreakdown.value.reasoning)
const combinedCached = computed(() => perTokenBreakdown.value.cached + subscriptionBreakdown.value.cached + freeBreakdown.value.cached)

// Any row in view, not any turn: the calls no turn records count no turn and still cost (JF-1439).
const hasData = computed(() => breakdown.value.perModel.length > 0)

// Resolve agent display names — operator sees "main" not "agent #7" in the
// per-agent table. Falls back to the id when the agent has been deleted
// since the rows were emitted.
const agentNameById = computed(() => {
  const map = new Map<number, string>()
  for (const a of props.agents ?? []) map.set(a.id, a.name)
  return map
})

function agentLabel(id: number): string {
  if (id === OUTSIDE_TURN_AGENT_ID) return OUTSIDE_TURN_LABEL
  return agentNameById.value.get(id) ?? `agent #${id}`
}

// ── Per-model table sort state ────────────────────────────────────────────
// Operator clicks a column header to sort. Numeric columns default to
// descending (biggest spend first feels more useful at a glance); the
// Model column defaults to ascending (alphabetical reads naturally).
// Click the same column again to flip direction; click a different column
// to switch and reset to that column's natural default direction.
type SortColumn = 'model' | 'turnCount' | 'total' | 'prompt' | 'completion' | 'reasoning' | 'cached'
type SortDir = 'asc' | 'desc'

const sortBy = ref<SortColumn>('total')
const sortDir = ref<SortDir>('desc')

function defaultDirFor(col: SortColumn): SortDir {
  return col === 'model' ? 'asc' : 'desc'
}

function toggleSort(col: SortColumn) {
  if (sortBy.value === col) {
    sortDir.value = sortDir.value === 'asc' ? 'desc' : 'asc'
  }
  else {
    sortBy.value = col
    sortDir.value = defaultDirFor(col)
  }
}

function modelLabel(m: FleetCostPerModel): string {
  return m.modelProvider ? `${m.modelProvider}/${m.modelId}` : m.modelId
}

// The per-token table's models: those that cost something, and those whose
// cost is unknown because a turn ran with no recorded price, shown as "—".
// Free turns have their own section (JF-1225). Subscription-provider rows
// are excluded by sourcing from perTokenBreakdown rather than the whole
// breakdown: their per-row "cost" is bundled into the monthly fee and
// double-counting it here would inflate the totals.
const perTokenTableModels = computed<FleetCostPerModel[]>(() =>
  perTokenBreakdown.value.perModel.filter(m => m.total > 0 || m.unpricedTurns > 0),
)

const hasPerTokenRows = computed(() => perTokenTableModels.value.length > 0)

const sortedPerModel = computed<FleetCostPerModel[]>(() => {
  const rows = [...perTokenTableModels.value]
  const dir = sortDir.value === 'asc' ? 1 : -1
  rows.sort((a, b) => {
    let cmp = 0
    if (sortBy.value === 'model') {
      cmp = modelLabel(a).localeCompare(modelLabel(b))
    }
    else if (sortBy.value === 'turnCount') {
      cmp = a.turnCount - b.turnCount
    }
    else {
      // total / prompt / completion / reasoning / cached are all numeric
      // members of FleetCostPerModel with the same name as the column.
      cmp = (a[sortBy.value] as number) - (b[sortBy.value] as number)
    }
    if (cmp !== 0) return cmp * dir
    // Tie-breaker: alphabetical by model so the order is deterministic
    // when (e.g.) two unpriced models both show —.
    return modelLabel(a).localeCompare(modelLabel(b))
  })
  return rows
})

// JCLAW-280: subscription per-model breakdown. Distinct from `perTokenTableModels`
// because subscription rows have no per-row cost attribution (their cost
// is the flat monthly fee surfaced in the strip above), so the table
// drops the Cost column and shows only activity stats. Filters out
// entries with no rows — they shouldn't exist in `subscriptionBreakdown.perModel`
// by construction but the filter guards against future edge cases. A model
// that only answered a fallback's calls has rows but no turn (JF-1251).
// Fixed sort: turn count descending, model name tie-break. The per-token
// table's interactive sort is overkill here — subscription is a small set
// (usually 1–2 models per provider) and the operator's question is
// "what's running against my subscription," not "which is most expensive."
const subscriptionPerModel = computed<FleetCostPerModel[]>(() => {
  const items = subscriptionBreakdown.value.perModel
    .filter(m => m.parts > 0)
  items.sort((a, b) => {
    if (a.turnCount !== b.turnCount) return b.turnCount - a.turnCount
    return modelLabel(a).localeCompare(modelLabel(b))
  })
  return items
})

// Per-provider total tokens across the whole window, INDEPENDENT of the
// agent/channel/chip filters — the denominator for both the allocation
// below and the effective rate. The flat fee buys every turn the provider
// served, so a filtered slice is charged its share of that throughput;
// dividing by the slice's own tokens would charge one agent the whole fee.
// Sums prompt + completion + reasoning. cached is deliberately NOT added:
// `prompt` is the *total* input count and cache-read tokens are a subset
// of it (cached ⊂ prompt — see the MessageUsage contract in
// utils/usage-cost.ts, where uncachedInput = prompt − cached −
// cacheCreation); adding it would double-count cache reads and understate
// the effective $/1M. A provider with zero usage this window has no
// entry; the lookup in `subscriptionPerModelAllocated` defaults to 0 and
// short-circuits the division to avoid NaN.
const subscriptionFleetTokensByProvider = computed(() => {
  const totals = new Map<string, number>()
  const fleet = computeFleetCost(subscriptionRows.value, { agentId: null, channelType: null })
  for (const m of fleet.perModel) {
    if (!m.modelProvider) continue
    const tokens = m.prompt + m.completion + m.reasoning
    totals.set(m.modelProvider, (totals.get(m.modelProvider) ?? 0) + tokens)
  }
  return totals
})

// Per-model rows with an `allocatedCost` field — provider's pro-rated
// monthly fee × (this model's tokens / this provider's tokens across all
// agents and channels this window). Subscription bills are flat-rate at the provider level, so any
// per-model attribution is a proxy; we expose it as "allocated cost" with
// a footnote on the section so operators understand it's a derived
// share-of-tokens figure, not actual per-call billing. Picking the
// allocation key (total tokens) is the most defensible default because it
// tracks "work the model did for the operator", which is what the flat
// fee buys.
const subscriptionPerModelAllocated = computed<(FleetCostPerModel & { allocatedCost: number })[]>(() => {
  const feeByProvider = new Map(subscriptionProviderBreakdown.value.map(p => [p.name, p.proRatedFee]))
  return subscriptionPerModel.value.map((m) => {
    const provider = m.modelProvider ?? ''
    const providerTokens = subscriptionFleetTokensByProvider.value.get(provider) ?? 0
    const providerFee = feeByProvider.get(provider) ?? 0
    // Same key as subscriptionFleetTokensByProvider — cached omitted because
    // it's already counted within prompt.
    const modelTokens = m.prompt + m.completion + m.reasoning
    const allocatedCost = providerTokens > 0
      ? providerFee * (modelTokens / providerTokens)
      : 0
    return { ...m, allocatedCost }
  })
})

// Providers with a configured subscription bill but zero usage this
// window. Their fee is real money the operator is paying, so each gets a
// row in the table and the Total is the whole bill, not just the share
// allocated to models that ran.
const unallocatedSubscriptions = computed(() => {
  // When a chip filter is active, every other provider's bill is hidden
  // by design, not unallocated — listing them would misrepresent the
  // view. They re-appear once the filter is cleared.
  if (selectedSubscriptionProvider.value !== null) return []
  // An unused fee is no agent's or channel's cost, and a provider only
  // other agents used would be mislabelled "no usage".
  if (isSliced.value) return []
  const usedProviders = new Set(
    subscriptionPerModel.value.map(m => m.modelProvider).filter(Boolean),
  )
  return subscriptionProviderBreakdown.value
    .filter(p => !usedProviders.has(p.name))
    .filter(p => p.proRatedFee > 0)
})

// The subscription table shows whenever it has a row: a used model, or, unfiltered, a billed subscription.
const hasSubscriptionRows = computed(() =>
  subscriptionPerModelAllocated.value.length > 0 || unallocatedSubscriptions.value.length > 0)

// Every section that can follow the subscription strip (Per-token, Free, the subscription table) is one the Combined
// Total counts, so the view toggle, the strip's bottom line and the Combined Total all show on this one condition.
const hasCombinedTotal = computed(() => hasPerTokenRows.value || hasSubscriptionRows.value || hasFreeData.value)

// ── Subscription effective rate & break-even (scope C) ─────────────────────
// Re-express each subscription as a per-token rate so it can be compared
// against per-token providers, and surface the monthly volume at which the
// flat fee starts beating per-token pricing.

// Effective $/1M per subscription provider = pro-rated window fee ÷ tokens
// served this window × 1M. Null when the provider had no usage this window
// (can't divide) — the card then shows the bare fee. Both numerator and
// denominator span the same window, so the rate is stable across the 7d /
// 30d / all-time toggle.
const subscriptionEffectiveByProvider = computed(() => {
  const feeByProvider = new Map(subscriptionProviderBreakdown.value.map(p => [p.name, p.proRatedFee]))
  const out = new Map<string, number>()
  for (const [name, tokens] of subscriptionFleetTokensByProvider.value) {
    const fee = feeByProvider.get(name) ?? 0
    if (tokens > 0 && fee > 0) out.set(name, (fee / tokens) * 1_000_000)
  }
  return out
})

// The operator's realized per-token rate this window — total per-token
// spend ÷ total per-token tokens, as $/1M. This is the break-even
// reference: "what I actually pay per token elsewhere." Fleet-wide (no
// agent/channel filter) to match the effective-rate denominator. Null when
// there's no paid per-token activity to derive a rate from, in which case
// the break-even line is omitted rather than compared against nothing.
const fleetPerTokenRatePerMillion = computed<number | null>(() => {
  const fleet = computeFleetCost(perTokenRows.value, { agentId: null, channelType: null })
  // prompt + completion + reasoning — cached ⊂ prompt, so adding it would
  // double-count cache reads. This bites here (per-token traffic is often
  // cache-heavy): the double-count understated the rate and overstated the
  // break-even volume.
  const tokens = fleet.prompt + fleet.completion + fleet.reasoning
  if (tokens <= 0 || fleet.total <= 0) return null
  return (fleet.total / tokens) * 1_000_000
})

// Monthly token volume at which each subscription's flat fee equals what
// the same tokens would cost at the operator's per-token rate — push more
// than this through the subscription and it's the cheaper option. Uses the
// un-prorated monthly fee so the figure is a stable "per month" capacity
// regardless of the selected window. Null when there's no reference rate.
const subscriptionBreakEvenByProvider = computed(() => {
  const out = new Map<string, number>()
  const rate = fleetPerTokenRatePerMillion.value
  if (rate === null || rate <= 0) return out
  for (const p of configuredSubscriptionProviders.value) {
    const monthly = Number(p.subscriptionMonthlyUsd) || 0
    if (monthly > 0) out.set(p.name, (monthly / rate) * 1_000_000)
  }
  return out
})

const TILE_WINDOW: Record<SubscriptionWindowKey, string> = { '7d': '7d', '30d': '30d', 'all': 'All' }

// A tile's verdicts are its card's, every window at once whatever window is selected, as JF-1353 shows them (operator,
// 2026-12-23), so a week not worth it shows while the card is closed; the net is left to the card.
function tileVerdicts(sub: SubscriptionValue) {
  if (sub.monthlyUsd <= 0) return []
  const windows = verdictWindows(sub)
  return WINDOW_ORDER.flatMap((key) => {
    const w = windows.find(v => v.key === key)
    return w ? [{ key, window: TILE_WINDOW[key], look: VERDICT_LOOK[verdictKind(w)], ratio: verdictRatio(w) }] : []
  })
}

// View model for the subscription tiles — each provider's pro-rated
// fee plus the two derived figures. Bundled into one list so the template
// iterates a single source instead of cross-referencing three maps by name
// inside the v-for. A provider with published rates has a money's-worth
// card (JF-1353) its tile opens, whose figures replace the tile's two.
const subscriptionCards = computed(() =>
  subscriptionProviderBreakdown.value.map((p) => {
    const sub = subscriptionValueByProvider.value.get(p.name)
    const value = hasPublishedRates(sub) ? sub : null
    const effectivePerMillion = subscriptionEffectiveByProvider.value.get(p.name) ?? null
    const breakEven = subscriptionBreakEvenByProvider.value.get(p.name) ?? null
    return {
      ...p,
      value,
      plan: value ? planLine(subscriptionPlan(providerReading(routerStatus.value, p.name)), value.monthlyUsd) : null,
      verdicts: value ? tileVerdicts(value) : [],
      split: value ? accountSplit(value, providerReading(routerStatus.value, p.name)) : null,
      publisher: RATE_PUBLISHERS[p.name] ?? p.displayName,
      effectivePerMillion,
      // Only surface break-even alongside an effective rate — a break-even
      // volume next to a fee with zero usage this window reads as noise.
      breakEvenTokensPerMonth: effectivePerMillion !== null ? breakEven : null,
      fleetTokens: subscriptionFleetTokensByProvider.value.get(p.name) ?? 0,
    }
  }),
)

const openCard = computed(() => {
  const tile = subscriptionCards.value.find(p => p.name === openSubscription.value)
  return tile?.value ? { ...tile, value: tile.value } : null
})

function toggleSubscriptionCard(name: string) {
  openSubscription.value = openSubscription.value === name ? null : name
}

// Chart geometry. Horizontal bars: one per agent (or per model in chart
// view). Width is proportional to cost share. Inline SVG, no library.
// Paid models only — the chart visualizes cost contribution, so a model
// with no cost, or none known, would draw an empty bar.
const chartRows = computed(() => {
  // Scoped to per-token activity for the same reason perTokenTableModels is —
  // subscription costs aren't attributable to individual models or agents.
  const paidModels = perTokenBreakdown.value.perModel.filter(m => m.total > 0)
  const paidAgents = perTokenBreakdown.value.perAgent.filter(a => a.total > 0)
  // Pick the dimension with more entries — usually agent for fleet view,
  // model when filtered to one agent.
  const useModel = paidModels.length >= paidAgents.length
  return useModel
    ? paidModels.map(m => ({
        label: m.modelProvider ? `${m.modelProvider}/${m.modelId}` : m.modelId,
        cost: m.total,
        turnCount: m.turnCount,
      }))
    : paidAgents.map(a => ({
        label: agentLabel(a.agentId),
        cost: a.total,
        turnCount: a.turnCount,
      }))
})

const chartMaxCost = computed(() => {
  const max = chartRows.value.reduce((m, r) => Math.max(m, r.cost), 0)
  // Floor a tiny minimum so a fully-free fleet still renders proportional
  // bars based on turn counts (not actually wired here, but prevents NaN).
  return max === 0 ? 1 : max
})

// Subscription chart counterpart of chartRows. Always per-model — flat
// monthly bills don't decompose meaningfully by agent (the same agent
// might use multiple subscription providers), so a per-model view is the
// only attribution that holds up. Honors the chip filter via
// subscriptionPerModelAllocated, so clicking Ollama Cloud collapses the
// chart to that provider's models with their share of $100. Keeps
// modelProvider on each row so the swatch helper can color-key the bar.
// A subscription with no usage gets a bar for its fee, as it gets a table row.
const subscriptionChartRows = computed(() => [
  ...subscriptionPerModelAllocated.value
    .filter(m => m.parts > 0)
    .map(m => ({
      label: m.modelProvider ? `${m.modelProvider}/${m.modelId}` : m.modelId,
      cost: m.allocatedCost,
      turnCount: m.turnCount,
      modelProvider: m.modelProvider,
    })),
  ...unallocatedSubscriptions.value.map(p => ({
    label: `${p.name} · no usage`,
    cost: p.proRatedFee,
    turnCount: 0,
    modelProvider: p.name,
  })),
])

const subscriptionChartMaxCost = computed(() => {
  const max = subscriptionChartRows.value.reduce((m, r) => Math.max(m, r.cost), 0)
  return max === 0 ? 1 : max
})

// Palette for per-provider color identity. Each slot pairs a bg utility
// (for the swatch fill) with the matching border utility (for the
// selected-chip outline) so the two stay coupled — adding/reordering a
// slot can't accidentally desync swatch and border colors. Listed as
// literal class strings so Tailwind's JIT can find every possible
// value; concatenating from a color stem (e.g., `bg-${color}-500`)
// would silently render as transparent. Kept off-emerald (and
// off-lime/teal) so the colors can never be mistaken for the emerald
// cost fill on the bar — "emerald = cost" stays a global convention.
const PROVIDER_PALETTE = [
  { swatch: 'bg-sky-500', border: 'border-sky-500' },
  { swatch: 'bg-amber-500', border: 'border-amber-500' },
  { swatch: 'bg-fuchsia-500', border: 'border-fuchsia-500' },
  { swatch: 'bg-rose-500', border: 'border-rose-500' },
  { swatch: 'bg-indigo-500', border: 'border-indigo-500' },
  { swatch: 'bg-orange-500', border: 'border-orange-500' },
] as const

/**
 * Map a provider name to a palette slot.
 * Indexed by alphabetical position among the providers below
 * rather than by name-hash — the user-facing guarantee is that any two
 * distinct providers shown get different colors, up to the palette's six
 * (a hash can't guarantee that: real-world strings like "ollama-cloud" and
 * "openrouter" can collide on small palettes); a seventh repeats the first's.
 * The set follows the window's activity and any agent or channel filter, so
 * a provider's color can change between views; within a view it has one.
 */
const providerPaletteByName = computed<Map<string, typeof PROVIDER_PALETTE[number]>>(() => {
  const map = new Map<string, typeof PROVIDER_PALETTE[number]>()
  // One slot per name, so a provider in several sections keeps one color. A free row with no provider stays
  // neutral, as the per-token cards skip one.
  const names = new Set<string>()
  for (const p of configuredSubscriptionProviders.value) names.add(p.name)
  for (const c of perTokenProviderBreakdown.value) names.add(c.name)
  for (const f of freeProviderCards.value) if (f.name !== UNKNOWN_PROVIDER) names.add(f.name)
  const sorted = [...names].sort((a, b) => a.localeCompare(b))
  sorted.forEach((name, i) => {
    map.set(name, PROVIDER_PALETTE[i % PROVIDER_PALETTE.length]!)
  })
  return map
})

// The table's scope chip wears its provider's color while one subscription shows, and a neutral one beside several.
const subscriptionTableSwatch = computed(() => {
  const only = subscriptionCards.value.length === 1 ? subscriptionCards.value[0] : undefined
  return only ? providerSwatchColor(only.name) : 'bg-fg-muted'
})

function providerSwatchColor(provider: string | undefined): string {
  if (!provider) return 'bg-fg-muted'
  return providerPaletteByName.value.get(provider)?.swatch ?? 'bg-fg-muted'
}

function providerBorderColor(provider: string | undefined): string {
  if (!provider) return 'border-border'
  return providerPaletteByName.value.get(provider)?.border ?? 'border-border'
}

// CSV export. Generates per-model breakdown (one row per model with cost
// and token totals) since that's the most actionable view; the operator
// can pivot externally if they need agent or channel cuts. Honors the
// active table sort so the export matches what the operator is looking
// at — useful when they're viewing "sort by reasoning tokens desc" and
// want that ordering preserved in the spreadsheet.
function exportCsv() {
  const header = [
    'modality', 'provider', 'modelId', 'turnCount', 'cost',
    'promptTokens', 'completionTokens', 'reasoningTokens', 'cachedTokens',
  ].join(',')

  const lines: string[] = []

  // Subscription per-model rows: cost cell carries the proportional
  // allocation (provider's pro-rated bill × this model's token share
  // for the provider). A spreadsheet column summing these reproduces
  // the dashboard's Total — minus any unallocated amount, which is
  // exported as its own row below.
  for (const m of subscriptionPerModelAllocated.value) {
    lines.push([
      'subscription',
      csvCell(m.modelProvider ?? ''),
      csvCell(m.modelId),
      m.turnCount.toString(),
      m.allocatedCost.toFixed(6),
      m.prompt.toString(),
      m.completion.toString(),
      m.reasoning.toString(),
      m.cached.toString(),
    ].join(','))
  }

  // Subscription bills that couldn't be allocated this window — the
  // provider was configured (and billed) but had no usage. Exported as
  // a separate row per provider so accounting math reconciles: sum of
  // allocated rows + sum of these = total bill.
  for (const p of unallocatedSubscriptions.value) {
    lines.push([
      'subscription-unallocated',
      csvCell(p.name),
      '',
      '',
      p.proRatedFee.toFixed(6),
      '', '', '', '',
    ].join(','))
  }

  // Per-token per-model rows in current sort order so the export
  // matches what the operator is looking at on screen.
  for (const m of sortedPerModel.value) {
    lines.push([
      'per-token',
      csvCell(m.modelProvider ?? ''),
      csvCell(m.modelId),
      m.turnCount.toString(),
      m.unpricedTurns === m.parts ? '' : m.total.toFixed(6),
      m.prompt.toString(),
      m.completion.toString(),
      m.reasoning.toString(),
      m.cached.toString(),
    ].join(','))
  }

  for (const m of freePerModel.value) {
    lines.push([
      'free',
      csvCell(m.modelProvider ?? ''),
      csvCell(m.modelId),
      m.turnCount.toString(),
      (0).toFixed(6),
      m.prompt.toString(),
      m.completion.toString(),
      m.reasoning.toString(),
      m.cached.toString(),
    ].join(','))
  }

  const csv = [header, ...lines].join('\n')
  const blob = new Blob([csv], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  const filterTag = [
    selectedAgentId.value === null ? 'all-agents' : `agent-${selectedAgentId.value}`,
    selectedChannel.value ?? 'all-channels',
    selectedWindow.value,
  ].join('_')
  a.download = `chat-cost_${filterTag}_${new Date().toISOString().slice(0, 10)}.csv`
  document.body.appendChild(a)
  a.click()
  a.remove()
  URL.revokeObjectURL(url)
}

/**
 * Quote a CSV cell when it contains a comma, quote, or newline. Doubles
 * embedded quotes per RFC 4180. Cheap defensive escape so an odd model id
 * never produces a malformed export.
 */
function csvCell(value: string): string {
  if (!/[",\n]/.test(value)) return value
  return '"' + value.replaceAll('"', '""') + '"'
}

// Reserve the height this panel had last visit so the tables landing don't move
// the page. 1243px is the measured natural body height on a populated install.
const { reservedHeight: bodyHeight, el: bodyEl }
  = useStableHeight('cost', 1243, hasLoadedOnce)

defineExpose({ refresh })
</script>

<template>
  <div class="bg-surface-elevated border border-border mb-8">
    <!--
      Three-column header matching the Chat Performance pattern: title +
      view toggle on the left, filter cluster centered, CSV button right.
    -->
    <!-- min-h matches the height this header takes once its data-gated view toggle
         renders, so the toggle appearing does not nudge the panel. -->
    <div class="px-4 py-3 border-b border-border grid grid-cols-[auto_1fr_auto] max-sm:flex max-sm:flex-wrap items-center gap-3 min-h-[55px]">
      <div class="flex items-center gap-3 min-w-0">
        <h2 class="text-sm font-medium text-fg-primary shrink-0">
          Chat Cost
        </h2>
        <div
          v-if="hasCombinedTotal"
          class="inline-flex items-center border border-border overflow-hidden"
          role="tablist"
          aria-label="Chat cost view"
        >
          <button
            type="button"
            role="tab"
            :aria-selected="view === 'table'"
            class="p-1.5 transition-colors"
            :class="view === 'table'
              ? 'bg-muted text-fg-strong'
              : 'text-fg-muted hover:text-fg-strong'"
            title="Table view"
            @click="view = 'table'"
          >
            <TableCellsIcon
              class="w-4 h-4"
              aria-hidden="true"
            />
          </button>
          <button
            type="button"
            role="tab"
            :aria-selected="view === 'chart'"
            class="p-1.5 transition-colors"
            :class="view === 'chart'
              ? 'bg-muted text-fg-strong'
              : 'text-fg-muted hover:text-fg-strong'"
            title="Bar chart view"
            @click="view = 'chart'"
          >
            <ChartBarIcon
              class="w-4 h-4"
              aria-hidden="true"
            />
          </button>
        </div>
      </div>

      <!-- Filters: window segmented control + agent/channel dropdowns, centered — mirrors Chat Compression. -->
      <div class="flex items-center justify-center gap-3 flex-wrap">
        <div class="inline-flex items-center border border-border overflow-hidden">
          <button
            v-for="w in WINDOWS"
            :key="w.key"
            type="button"
            class="px-2.5 py-1 text-xs"
            :class="selectedWindow === w.key ? 'bg-muted text-fg-strong ring-1 ring-inset ring-input' : 'text-fg-muted hover:text-fg-strong'"
            :aria-pressed="selectedWindow === w.key"
            @click="selectedWindow = w.key"
          >
            {{ w.label }}
          </button>
        </div>
        <select
          v-model="selectedAgentId"
          name="agent-filter"
          aria-label="Filter by agent"
          class="px-2 py-1 text-xs bg-muted border border-input text-fg-strong"
        >
          <option :value="null">
            All agents
          </option>
          <option
            v-for="a in (agents ?? [])"
            :key="a.id"
            :value="a.id"
          >
            {{ a.name }}
          </option>
        </select>
        <select
          v-model="selectedChannel"
          name="channel-filter"
          aria-label="Filter by channel"
          class="px-2 py-1 text-xs bg-muted border border-input text-fg-strong"
        >
          <option :value="null">
            All channels
          </option>
          <option
            v-for="ch in availableChannels"
            :key="ch"
            :value="ch"
          >
            {{ channelLabel(ch) }}
          </option>
        </select>
      </div>

      <div class="flex items-center gap-3 text-xs shrink-0">
        <button
          type="button"
          class="inline-flex items-center gap-1 text-fg-muted hover:text-fg-strong transition-colors p-1 disabled:opacity-40 disabled:cursor-not-allowed"
          :disabled="!hasPerTokenRows && !hasSubscriptionSection && !hasFreeData"
          title="Export per-model breakdown to CSV"
          @click="exportCsv"
        >
          <ArrowDownTrayIcon
            class="w-4 h-4"
            aria-hidden="true"
          />
          <span>CSV</span>
        </button>
        <button
          type="button"
          title="Reset chat cost"
          aria-label="Reset chat cost"
          class="p-1.5 text-fg-muted hover:text-red-600 dark:hover:text-red-400 disabled:opacity-40"
          :disabled="resetting"
          @click="resetCost"
        >
          <TrashIcon
            class="w-4 h-4"
            aria-hidden="true"
          />
        </button>
      </div>
    </div>
    <ApiErrorAlert
      :error="resetError"
      class="px-4 py-2.5"
    />
    <p
      v-if="resetAt"
      class="px-4 pt-3 text-xs text-fg-muted"
      data-testid="cost-reset-at"
    >
      Counting from {{ formatDateTime(resetAt) }}, when these figures were last reset.
    </p>

    <!-- Body reserves its last-known height: this panel grew 137px -> 1349px on
         load, shoving every panel below it down the page. See useStableHeight. -->
    <div
      ref="bodyEl"
      :style="{ minHeight: bodyHeight }"
    >
      <!-- Body: pending / empty / table / chart -->
      <div
        v-if="pending && !hasLoadedOnce"
        class="px-4 py-8 text-center text-sm text-fg-muted"
      >
        Loading cost data…
      </div>

      <div
        v-else-if="!hasData && !hasSubscriptionSection"
        class="px-4 py-8 text-center text-sm text-fg-muted"
      >
        No conversations match the current filter.
      </div>

      <template v-else>
        <!-- JCLAW-280: subscription subsection (rendered first because it
             reflects an already-committed monthly spend, while per-token is
             accruing-as-you-go — operators read the standing commitment
             before the variable line, matching how P&L statements are
             ordered). Shows turns + tokens for subscription-provider
             activity plus the pro-rated monthly fee. Subscription has no
             per-row cost attribution so this subsection never feeds the
             per-model table or chart below. -->
        <!-- The bottom line separates the strip from the sections below it, so it shows only when one
             does (hasCombinedTotal); drawn unconditionally it left a stray line under the strip. -->
        <div
          v-if="hasSubscriptionSection"
          data-testid="subscription-strip"
          class="mt-6 mb-6"
          :class="hasCombinedTotal ? 'border-b border-border' : ''"
        >
          <div class="px-4 pt-3 pb-3">
            <div class="text-xs font-medium text-fg-muted uppercase tracking-wide">
              Subscription
            </div>
            <!-- Per-provider bill breakdown for the active window. Rendered
                 as a flex-wrap grid of clickable tiles: clicking a tile
                 scopes the table below to that provider's models with the
                 tfoot Total summing to that provider's bill; clicking the
                 same tile again clears the filter. The aggregate of all
                 tiles already shows up in the table's tfoot Total row, so
                 we deliberately omit a "Total" tile — it would duplicate
                 information that the table footer already carries. Tiles
                 for providers with zero usage this window are visually
                 muted and not clickable (selecting one would render an
                 empty table), and no tile is clickable unless two
                 providers have usage (see subscriptionFilterable). A tile
                 with published rates also has a toggle that opens its
                 money's-worth card under the row (JF-1400). -->
            <div
              v-if="subscriptionCards.length > 0"
              class="mt-3 flex flex-wrap gap-2"
            >
              <div
                v-for="p in subscriptionCards"
                :key="p.name"
                :data-testid="`subscription-provider-${p.name}`"
                class="relative border min-w-[9rem] max-w-full text-left transition-colors flex items-stretch"
                :class="subscriptionTileClass(p.name, p.value !== null)"
              >
                <!-- Same per-provider swatch as the chart bar below — the
                     tile and the bar share a single color per provider so
                     the operator can match tile ↔ bar at a glance. Sits
                     on the tile's leading edge as a 6px band, stretched
                     to the tile's full height via items-stretch. -->
                <div
                  data-testid="provider-swatch"
                  class="w-1.5 shrink-0"
                  :class="providerSwatchColor(p.name)"
                />
                <div class="px-3 py-2 flex-1 min-w-0">
                  <div class="flex items-start justify-between gap-2">
                    <button
                      :data-testid="`subscription-filter-${p.name}`"
                      type="button"
                      :aria-pressed="selectedSubscriptionProvider === p.name"
                      :disabled="!subscriptionFilterable
                        || (selectedSubscriptionProvider !== p.name
                          && !subscriptionProvidersWithUsage.has(p.name))"
                      class="min-w-0"
                      :class="[STRETCHED_FILTER, selectedSubscriptionProvider !== p.name && !subscriptionProvidersWithUsage.has(p.name)
                        ? `cursor-not-allowed ${p.value ? 'opacity-50' : ''}`
                        : subscriptionFilterable ? 'cursor-pointer' : '']"
                      @click="onSubscriptionChipClick(p.name)"
                    >
                      <span class="block text-xs text-fg-muted uppercase tracking-wide">{{ p.displayName }}</span>
                      <template v-if="p.value">
                        <span
                          class="mt-0.5 block text-xs text-fg-muted"
                          :data-testid="`subscription-tile-plan-${p.name}`"
                        >{{ p.plan }}</span>
                        <span
                          v-if="p.verdicts.length > 0"
                          class="mt-1 flex flex-wrap items-center gap-x-2.5 gap-y-0.5 text-xs"
                        >
                          <span
                            class="text-fg-muted"
                            :data-testid="`subscription-tile-scope-${p.name}`"
                          >This instance</span>
                          <span
                            v-for="v in p.verdicts"
                            :key="v.key"
                            class="inline-flex items-center gap-1 font-semibold"
                            :class="v.look.text"
                            :data-testid="`subscription-tile-verdict-${p.name}-${v.key}`"
                          >
                            <component
                              :is="v.look.icon"
                              class="size-4 shrink-0"
                              aria-hidden="true"
                            />{{ v.window }}<span class="sr-only">{{ `: ${v.look.label}, ` }}</span><span class="font-mono font-normal">{{ v.ratio }}</span>
                          </span>
                        </span>
                        <span
                          v-if="p.split && p.split.share !== null"
                          class="mt-1.5 flex items-center gap-2 text-xs text-fg-primary"
                          :data-testid="`subscription-tile-share-${p.name}`"
                        >
                          <ShareBar
                            class="w-28 shrink-0"
                            :share="p.split.share"
                            :swatch-class="providerSwatchColor(p.name)"
                          />
                          <span><span class="font-mono text-fg-strong">{{ formatAccountShare(p.split.share, p.split.floor) }}</span>
                            of the account's spend {{ p.split.fromHistory ? `from ${p.publisher}'s history`
                              : p.split.sinceCharging ? 'since charging began' : 'this billing period' }}</span>
                        </span>
                      </template>
                      <span
                        v-else
                        class="mt-0.5 block font-mono text-sm text-fg-primary"
                      >{{ formatStatCurrency(p.proRatedFee) }}</span>
                    </button>
                    <!-- Opens the tile's money's-worth card under the tiles, apart from the filter the tile's body works. -->
                    <button
                      v-if="p.value"
                      type="button"
                      class="relative z-10 -mr-1.5 -mt-0.5 inline-flex size-6 shrink-0 items-center justify-center border border-border text-fg-muted transition-colors hover:bg-muted hover:text-fg-strong focus:outline-none focus-visible:ring-2 focus-visible:ring-ring"
                      :aria-expanded="openSubscription === p.name"
                      :aria-controls="`subscription-detail-${p.name}`"
                      :aria-label="`Show ${p.displayName} details`"
                      :data-testid="`subscription-details-toggle-${p.name}`"
                      @click="toggleSubscriptionCard(p.name)"
                    >
                      <ChevronDownIcon
                        class="size-4 transition-transform"
                        :class="openSubscription === p.name ? 'rotate-180' : ''"
                        aria-hidden="true"
                      />
                    </button>
                  </div>
                  <!-- Scope-C derived figures: the flat fee re-expressed as a
                     per-token rate, and the monthly volume at which the
                     subscription overtakes the operator's per-token rate.
                     Both omitted when the provider had no usage this window
                     (effective rate undefined) or there's no per-token
                     activity to compare against (break-even reference
                     undefined) — the tile falls back to the bare fee. A tile
                     with a card leaves them to the card's own figures. -->
                  <div
                    v-if="!p.value && p.effectivePerMillion !== null"
                    class="relative z-10 mt-1 font-mono text-xs text-fg-muted"
                  >
                    <TextTip
                      :text="`Effective rate — ${p.displayName}'s window fee ÷ all ${formatTokensCompact(p.fleetTokens)} tokens it served this window. Compare against a per-token provider's published $/1M.`"
                      :testid="`subscription-effective-rate-${p.name}`"
                      align="start"
                      :trigger-class="FIGURE_TRIGGER"
                    >
                      ≈ {{ formatRatePerMillion(p.effectivePerMillion) }}/1M
                    </TextTip>
                  </div>
                  <div
                    v-if="!p.value && p.breakEvenTokensPerMonth !== null"
                    class="relative z-10 text-xs text-fg-muted"
                  >
                    <TextTip
                      :text="`Break-even — at your ${formatRatePerMillion(fleetPerTokenRatePerMillion ?? 0)}/1M per-token rate, this subscription is the cheaper option above ~${formatTokensCompact(p.breakEvenTokensPerMonth)} tokens/month.`"
                      :testid="`subscription-break-even-${p.name}`"
                      align="start"
                      :trigger-class="FIGURE_TRIGGER"
                    >
                      break-even {{ formatTokensCompact(p.breakEvenTokensPerMonth) }}/mo
                    </TextTip>
                  </div>
                </div>
              </div>
            </div>
            <div
              v-if="openCard"
              :id="`subscription-detail-${openCard.name}`"
              class="mt-2"
              data-testid="subscription-detail"
            >
              <SubscriptionValueCard
                :sub="openCard.value"
                :display-name="openCard.displayName"
                :publisher="openCard.publisher"
                :selected-window="selectedWindow"
                :swatch-class="providerSwatchColor(openCard.name)"
                :agent-filtered="selectedAgentId !== null"
                :channel-filtered="selectedChannel !== null"
                :status="routerStatus ?? null"
                @measure-from-saved="refresh()"
              />
            </div>
          </div>

          <!-- Per-model breakdown for subscription activity. Each row's
               Cost is the provider's pro-rated bill × (this model's
               tokens / this provider's total tokens this window) — the
               flat fee allocated proportionally to work done. Fixed sort
               by turn count descending; interactive sort would be overkill
               on what's usually a 1-2 model set per subscription provider.
               Shown whenever a subscription is billed, used or not, so the
               Total carries the bill in a quiet window too. -->
          <div
            v-if="view === 'table' && hasSubscriptionRows"
            data-testid="subscription-table"
            class="overflow-x-auto border-t border-border"
          >
            <p
              class="flex flex-wrap items-center gap-2 px-4 pt-2.5 pb-2 text-xs text-fg-muted"
              data-testid="subscription-table-scope"
            >
              <ScopeChip
                scope="instance"
                :swatch-class="subscriptionTableSwatch"
              />
              {{ subscriptionTableSpan }}
            </p>
            <table class="w-full min-w-[42rem] text-xs table-fixed">
              <thead class="text-fg-muted bg-muted/20">
                <tr>
                  <!-- Model column gets a fixed 1/4 share so the 6 stat columns
                       auto-distribute the remaining 75% (12.5% each) under
                       table-fixed. Same width on both per-model tables means
                       their stat columns line up vertically. -->
                  <th
                    scope="col"
                    class="text-left px-4 py-2 font-medium w-1/4"
                  >
                    Model
                  </th>
                  <th
                    scope="col"
                    class="text-right px-3 py-2 font-medium"
                  >
                    Turns
                  </th>
                  <th
                    scope="col"
                    class="text-right px-3 py-2 font-medium"
                  >
                    Prompt
                  </th>
                  <th
                    scope="col"
                    class="text-right px-3 py-2 font-medium"
                  >
                    Completion
                  </th>
                  <th
                    scope="col"
                    class="text-right px-3 py-2 font-medium"
                  >
                    Reasoning
                  </th>
                  <th
                    scope="col"
                    class="text-right px-3 py-2 font-medium"
                  >
                    Cached
                  </th>
                  <!-- Cost cell carries the per-model allocation =
                       provider's pro-rated bill × (this model's tokens /
                       this provider's total tokens this window). It's a
                       derived share, not actual per-call billing — the
                       info-icon tooltip next to the column header carries
                       the methodology disclaimer. -->
                  <th
                    scope="col"
                    class="text-right px-3 py-2 font-medium"
                  >
                    <span class="inline-flex items-center justify-end gap-1">
                      <span>Fee share</span>
                      <!-- Tooltip rendered via a teleport to body below
                           so it escapes the table wrapper's overflow-x-auto
                           clip, which implicitly clips Y too in CSS.
                           The native title-attribute fallback is unreliable
                           on SVG in Chrome; the project's group plus tip
                           popover pattern works for non-clipped contexts
                           but not here. mouseenter computes coords from the
                           icon's bounding rect; mouseleave hides. -->
                      <!-- A button (not a span) so keyboard users can
                           focus + read the tooltip via Tab; the focus/blur
                           handlers mirror the mouseenter/leave pair. The
                           button-styled-as-icon trick keeps the visual the
                           same as a bare InformationCircleIcon. -->
                      <button
                        type="button"
                        class="inline-flex items-center justify-center min-h-6 min-w-6 -my-1 p-0 m-0 bg-transparent border-0 cursor-help"
                        aria-label="Fee share column information"
                        @mouseenter="showCostTooltip"
                        @mouseleave="scheduleHideCostTooltip"
                        @focus="showCostTooltip"
                        @blur="hideCostTooltip"
                      >
                        <InformationCircleIcon
                          class="w-3.5 h-3.5 text-fg-muted"
                          aria-hidden="true"
                          data-testid="cost-info-icon"
                        />
                      </button>
                    </span>
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="m in subscriptionPerModelAllocated"
                  :key="m.modelId"
                  class="border-t border-border"
                >
                  <td class="px-4 py-2 font-mono text-fg-primary">
                    <!-- Same per-provider swatch as the chart view's
                         label tag — kept here so the table and chart
                         share one visual identity per provider; the
                         operator's color memory carries over between
                         the two views. -->
                    <span class="inline-flex items-center gap-2 align-middle">
                      <span
                        class="inline-block w-2 h-2 shrink-0 rounded-sm"
                        :class="providerSwatchColor(m.modelProvider)"
                        :title="m.modelProvider ?? ''"
                      />
                      <span>
                        <span
                          v-if="m.modelProvider"
                          class="text-fg-muted"
                        >{{ m.modelProvider }}/</span>{{ m.modelId }}
                      </span>
                    </span>
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-primary">
                    {{ m.turnCount.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ m.prompt.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ m.completion.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ m.reasoning.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-yellow-700 dark:text-yellow-400">
                    {{ m.cached.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-emerald-700 dark:text-emerald-400">
                    {{ formatStatCurrency(m.allocatedCost) }}
                  </td>
                </tr>
                <tr
                  v-for="p in unallocatedSubscriptions"
                  :key="`unused-${p.name}`"
                  class="border-t border-border"
                  data-testid="subscription-no-usage-row"
                >
                  <td class="px-4 py-2 font-mono text-fg-primary">
                    <span class="inline-flex items-center gap-2 align-middle">
                      <span
                        class="inline-block w-2 h-2 shrink-0 rounded-sm"
                        :class="providerSwatchColor(p.name)"
                        :title="p.name"
                      />
                      <span>{{ p.name }} <span class="text-fg-muted">· no usage</span></span>
                    </span>
                  </td>
                  <td
                    v-for="i in 5"
                    :key="i"
                    class="px-3 py-2 text-right font-mono text-fg-muted"
                  >
                    0
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-emerald-700 dark:text-emerald-400">
                    {{ formatStatCurrency(p.proRatedFee) }}
                  </td>
                </tr>
              </tbody>
              <!-- Section total. Stat cells are the column sums of the
                   bodies above; the Cost cell is the window's bill, which
                   the model allocations and the no-usage rows sum to. -->
              <tfoot>
                <tr class="bg-muted/30 border-t border-border">
                  <td class="px-4 py-2 text-xs font-medium text-fg-muted uppercase tracking-wide">
                    Total
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-primary">
                    {{ subscriptionBreakdown.turnCount.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ subscriptionBreakdown.prompt.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ subscriptionBreakdown.completion.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ subscriptionBreakdown.reasoning.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-yellow-700 dark:text-yellow-400">
                    {{ subscriptionBreakdown.cached.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-emerald-700 dark:text-emerald-400">
                    {{ formatStatCurrency(subscriptionFee) }}
                  </td>
                </tr>
              </tfoot>
            </table>
          </div>

          <!-- Subscription chart view: horizontal bars of allocated cost,
               one bar per model that contributed usage this window and one
               per subscription that had none. Bar widths are relative to
               the largest cost in the current view (so a chip filter to
               one provider re-scales the bars to that provider's range). -->
          <!-- One grid container for all chart rows (not one grid per row)
               so the auto cost column resolves to a single width across
               rows and every bar's left edge sits at the same x. The
               minmax(0,_1fr) / minmax(0,_3fr) widths override the default
               min-width:auto behavior — without them, the 1fr label
               column would expand to fit the longest label even though
               `truncate` is set, leaving bars at inconsistent positions. -->
          <div
            v-else-if="subscriptionChartRows.length > 0"
            class="px-4 py-3 border-t border-border grid items-center gap-x-3 gap-y-1.5 text-xs grid-cols-[minmax(0,1fr)_minmax(0,3fr)_auto]"
          >
            <template
              v-for="(r, i) in subscriptionChartRows"
              :key="i"
            >
              <!-- Provider color swatch sits as a small legend-style square
                   immediately before the model name, so the bar stays a
                   pure emerald cost signal and the per-provider identity
                   lives in the label column. min-w-0 lets the truncated
                   model name shrink within the flex container without
                   pushing past its grid column. -->
              <div class="flex items-center gap-2 min-w-0">
                <div
                  class="w-2 h-2 shrink-0 rounded-sm"
                  :class="providerSwatchColor(r.modelProvider)"
                  :title="r.modelProvider ?? ''"
                />
                <span
                  class="font-mono text-fg-primary truncate"
                  :title="r.label"
                >
                  {{ r.label }}
                </span>
              </div>
              <div class="relative h-5 bg-muted/30 border border-border overflow-hidden">
                <div
                  class="h-full bg-emerald-500/30"
                  :style="{ width: ((r.cost / subscriptionChartMaxCost) * 100).toFixed(2) + '%' }"
                />
              </div>
              <div class="font-mono text-emerald-700 dark:text-emerald-400 tabular-nums shrink-0">
                {{ formatCostUsd(r.cost) }}
                <span class="text-fg-muted">· {{ r.turnCount }}t</span>
              </div>
            </template>
          </div>
        </div>

        <!-- JCLAW-280: per-token subsection. Header + (table OR chart based
             on the view toggle). Rendered only when per-token activity,
             priced or unpriced, exists in the window. Subscription and free
             turns are excluded by sourcing from perTokenBreakdown. -->
        <div
          v-if="hasPerTokenRows"
          class="border-b border-border"
        >
          <div class="px-4 pt-3 pb-2 text-xs font-medium text-fg-muted uppercase tracking-wide">
            Per-token
          </div>

          <!-- Per-provider rollup chips — total per-token spend and average
               $/1M for each provider (the per-token analogue of the
               subscription cards' effective rate). With two or more, click
               to scope the table / chart / totals below to that provider;
               click again to clear.
               Built from the unfiltered breakdown so every provider stays
               visible regardless of the active chip. Renders in both table
               and chart views, like the subscription strip. -->
          <div
            v-if="perTokenProviderBreakdown.length > 0"
            class="px-4 pb-3 flex flex-wrap gap-2"
          >
            <div
              v-for="p in perTokenProviderBreakdown"
              :key="p.name"
              :data-testid="`per-token-provider-${p.name}`"
              class="relative border min-w-[9rem] text-left transition-colors flex items-stretch"
              :class="selectedPerTokenProvider === p.name
                ? `${providerBorderColor(p.name)} bg-muted/40`
                : perTokenFilterable
                  ? 'border-border bg-muted/20 hover:bg-muted/30'
                  : 'border-border bg-muted/20'"
            >
              <div
                data-testid="provider-swatch"
                class="w-1.5 shrink-0"
                :class="providerSwatchColor(p.name)"
              />
              <div class="px-3 py-2 flex-1">
                <button
                  :data-testid="`per-token-filter-${p.name}`"
                  type="button"
                  :aria-pressed="selectedPerTokenProvider === p.name"
                  :disabled="!perTokenFilterable"
                  :class="[STRETCHED_FILTER, perTokenFilterable ? 'cursor-pointer' : '']"
                  @click="onPerTokenChipClick(p.name)"
                >
                  <span class="block text-xs text-fg-muted uppercase tracking-wide">{{ p.displayName }}</span>
                  <span class="mt-0.5 block font-mono text-sm text-fg-primary">{{ formatStatCurrency(p.totalCost) }}</span>
                </button>
                <div
                  v-if="p.avgPerMillion !== null"
                  class="relative z-10 mt-1 font-mono text-xs text-fg-muted"
                >
                  <TextTip
                    :text="`Average rate — ${p.displayName}'s total per-token spend ÷ its prompt + completion + reasoning tokens this window.`"
                    :testid="`per-token-average-rate-${p.name}`"
                    align="start"
                    :trigger-class="FIGURE_TRIGGER"
                  >
                    ≈ {{ formatRatePerMillion(p.avgPerMillion) }}/1M
                  </TextTip>
                </div>
              </div>
            </div>
          </div>

          <!--
            Per-model breakdown table. Click any header cell to sort by that
            column; click again to flip direction. Active column shows a
            chevron in its sort direction. Default: Cost descending. A model
            whose turns carried no price shows "—" for cost; free models are
            in the Free section below. tfoot Total row carries the column sums
            and the cost grand total for this modality.
          -->
          <div
            v-if="view === 'table'"
            class="overflow-x-auto border-t border-border"
          >
            <table class="w-full min-w-[60rem] text-xs table-fixed">
              <thead class="text-fg-muted bg-muted/20">
                <tr>
                  <th
                    scope="col"
                    class="text-left px-4 py-2 font-medium w-1/4"
                    :aria-sort="sortBy === 'model' ? (sortDir === 'asc' ? 'ascending' : 'descending') : 'none'"
                  >
                    <button
                      type="button"
                      class="inline-flex items-center gap-1 hover:text-fg-strong transition-colors"
                      :class="sortBy === 'model' ? 'text-fg-strong' : ''"
                      @click="toggleSort('model')"
                    >
                      Model
                      <ChevronUpIcon
                        v-if="sortBy === 'model' && sortDir === 'asc'"
                        class="w-3 h-3"
                        aria-hidden="true"
                      />
                      <ChevronDownIcon
                        v-else-if="sortBy === 'model' && sortDir === 'desc'"
                        class="w-3 h-3"
                        aria-hidden="true"
                      />
                    </button>
                  </th>
                  <th
                    v-for="col in [
                      { key: 'turnCount', label: 'Turns' },
                      { key: 'prompt', label: 'Prompt' },
                      { key: 'completion', label: 'Completion' },
                      { key: 'reasoning', label: 'Reasoning' },
                      { key: 'cached', label: 'Cached' },
                      { key: 'total', label: 'Cost' },
                    ] as { key: SortColumn, label: string }[]"
                    :key="col.key"
                    scope="col"
                    class="text-right px-3 py-2 font-medium"
                    :aria-sort="sortBy === col.key ? (sortDir === 'asc' ? 'ascending' : 'descending') : 'none'"
                  >
                    <button
                      type="button"
                      class="inline-flex items-center gap-1 hover:text-fg-strong transition-colors"
                      :class="sortBy === col.key ? 'text-fg-strong' : ''"
                      @click="toggleSort(col.key)"
                    >
                      {{ col.label }}
                      <ChevronUpIcon
                        v-if="sortBy === col.key && sortDir === 'asc'"
                        class="w-3 h-3"
                        aria-hidden="true"
                      />
                      <ChevronDownIcon
                        v-else-if="sortBy === col.key && sortDir === 'desc'"
                        class="w-3 h-3"
                        aria-hidden="true"
                      />
                    </button>
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="m in sortedPerModel"
                  :key="m.modelId"
                  class="border-t border-border"
                >
                  <td class="px-4 py-2 font-mono text-fg-primary">
                    <span
                      v-if="m.modelProvider"
                      class="text-fg-muted"
                    >{{ m.modelProvider }}/</span>{{ m.modelId }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-primary">
                    {{ m.turnCount.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ m.prompt.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ m.completion.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ m.reasoning.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-yellow-700 dark:text-yellow-400">
                    {{ m.cached.toLocaleString() }}
                  </td>
                  <td
                    class="px-3 py-2 text-right font-mono"
                    :data-testid="`per-token-cost-${m.modelId}`"
                  >
                    <span class="inline-flex items-baseline justify-end gap-1.5">
                      <CostAmount :breakdown="perModelCostTitle(m) ?? ''">
                        <span
                          v-if="m.unpricedTurns === m.parts"
                          class="text-emerald-700 dark:text-emerald-400"
                        ><span aria-hidden="true">—</span><span class="sr-only">Cost unknown</span></span>
                        <span
                          v-else
                          class="text-emerald-700 dark:text-emerald-400"
                        >{{ formatCostUsd(m.total) }}</span>
                      </CostAmount>
                      <BilledCostChip
                        :split="m.split"
                        aggregate
                      />
                    </span>
                  </td>
                </tr>
              </tbody>
              <!-- Section total. Column sums of the body; Cost cell carries
                 the per-token grand total via formatStatCurrency for the
                 same two-decimal convention used in the Combined Total
                 below. -->
              <tfoot>
                <tr class="bg-muted/30 border-t border-border">
                  <td class="px-4 py-2 text-xs font-medium text-fg-muted uppercase tracking-wide">
                    Total
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-primary">
                    {{ perTokenBreakdown.turnCount.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ perTokenBreakdown.prompt.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ perTokenBreakdown.completion.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ perTokenBreakdown.reasoning.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-yellow-700 dark:text-yellow-400">
                    {{ perTokenBreakdown.cached.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-emerald-700 dark:text-emerald-400">
                    {{ formatStatCurrency(perTokenBreakdown.total) }}
                  </td>
                </tr>
              </tfoot>
            </table>
          </div>

          <!--
            Chart view: horizontal bars sorted by cost. Picks per-model when
            the breakdown has more model entries than agent entries (typical
            fleet view); switches to per-agent when an agent filter narrows
            the scope. Inline SVG with relative widths.
          -->
          <!-- Unified grid for all rows so the auto cost column resolves
               to a single width and bars left-align across rows. Same
               pattern as the Subscription chart above. -->
          <div
            v-else
            class="px-4 py-3 border-t border-border grid items-center gap-x-3 gap-y-1.5 text-xs grid-cols-[minmax(0,1fr)_minmax(0,3fr)_auto]"
          >
            <template
              v-for="(r, i) in chartRows"
              :key="i"
            >
              <div
                class="font-mono text-fg-primary truncate"
                :title="r.label"
              >
                {{ r.label }}
              </div>
              <div class="relative h-5 bg-muted/30 border border-border overflow-hidden">
                <div
                  class="h-full bg-emerald-500/30"
                  :style="{ width: ((r.cost / chartMaxCost) * 100).toFixed(2) + '%' }"
                />
              </div>
              <div class="font-mono text-emerald-700 dark:text-emerald-400 tabular-nums shrink-0">
                {{ formatCostUsd(r.cost) }}
                <span class="text-fg-muted">· {{ r.turnCount }}t</span>
              </div>
            </template>
          </div>
        </div>

        <!-- JF-1225: turns priced at 0, such as a locally hosted model or a
             free cloud model. Reported at $0.00 so their activity is shown;
             the chart sizes bars by tokens, since every cost is zero. -->
        <div
          v-if="hasFreeData"
          class="border-b border-border"
          data-testid="chat-cost-free"
        >
          <div class="px-4 pt-3 pb-2 text-xs font-medium text-fg-muted uppercase tracking-wide">
            Free
          </div>
          <div class="px-4 pb-3 flex flex-wrap gap-2">
            <div
              v-for="p in freeProviderCards"
              :key="p.name"
              class="border border-border bg-muted/20 min-w-[9rem] text-left flex items-stretch"
              :data-testid="`free-provider-${p.name}`"
            >
              <div
                data-testid="provider-swatch"
                class="w-1.5 shrink-0"
                :class="providerSwatchColor(p.name)"
              />
              <div class="px-3 py-2 flex-1">
                <div class="text-xs text-fg-muted uppercase tracking-wide">
                  {{ p.displayName }}
                </div>
                <div class="mt-0.5 font-mono text-sm text-fg-primary">
                  {{ formatCostUsd(0) }}
                </div>
                <div class="mt-1 font-mono text-xs text-fg-muted">
                  {{ p.turns.toLocaleString() }} {{ p.turns === 1 ? 'turn' : 'turns' }} · {{ formatTokensCompact(p.tokens) }} tokens
                </div>
              </div>
            </div>
          </div>
          <section
            v-if="view === 'table'"
            data-testid="free-table"
            tabindex="0"
            aria-label="Free models"
            class="overflow-x-auto border-t border-border focus-visible:outline-2 focus-visible:-outline-offset-2
                   focus-visible:outline-ring"
          >
            <table class="w-full min-w-[42rem] text-xs table-fixed">
              <thead class="text-fg-muted bg-muted/20">
                <tr>
                  <th
                    scope="col"
                    class="text-left px-4 py-2 font-medium w-1/4"
                  >
                    Model
                  </th>
                  <th
                    v-for="label in ['Turns', 'Prompt', 'Completion', 'Reasoning', 'Cached', 'Cost']"
                    :key="label"
                    scope="col"
                    class="text-right px-3 py-2 font-medium"
                  >
                    {{ label }}
                  </th>
                </tr>
              </thead>
              <tbody>
                <tr
                  v-for="m in freePerModel"
                  :key="m.modelId"
                  class="border-t border-border"
                >
                  <td class="px-4 py-2 font-mono text-fg-primary">
                    <span
                      v-if="m.modelProvider"
                      class="text-fg-muted"
                    >{{ m.modelProvider }}/</span>{{ m.modelId }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-primary">
                    {{ m.turnCount.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ m.prompt.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ m.completion.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ m.reasoning.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-yellow-700 dark:text-yellow-400">
                    {{ m.cached.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-emerald-700 dark:text-emerald-400">
                    {{ formatCostUsd(0) }}
                  </td>
                </tr>
              </tbody>
              <tfoot>
                <tr class="bg-muted/30 border-t border-border">
                  <td class="px-4 py-2 text-xs font-medium text-fg-muted uppercase tracking-wide">
                    Total
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-primary">
                    {{ freeBreakdown.turnCount.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ freeBreakdown.prompt.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ freeBreakdown.completion.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-fg-muted">
                    {{ freeBreakdown.reasoning.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-yellow-700 dark:text-yellow-400">
                    {{ freeBreakdown.cached.toLocaleString() }}
                  </td>
                  <td class="px-3 py-2 text-right font-mono text-emerald-700 dark:text-emerald-400">
                    {{ formatCostUsd(0) }}
                  </td>
                </tr>
              </tfoot>
            </table>
          </section>
          <div
            v-else
            class="px-4 py-3 border-t border-border grid items-center gap-x-3 gap-y-1.5 text-xs grid-cols-[minmax(0,1fr)_minmax(0,3fr)_auto]"
          >
            <template
              v-for="r in freeChartRows"
              :key="r.label"
            >
              <div
                class="font-mono text-fg-primary truncate"
                :title="r.label"
              >
                {{ r.label }}
              </div>
              <div class="relative h-5 bg-muted/30 border border-border overflow-hidden">
                <div
                  class="h-full bg-sky-500/30"
                  :style="{ width: ((r.tokens / freeChartMaxTokens) * 100).toFixed(2) + '%' }"
                />
              </div>
              <div class="font-mono text-fg-muted tabular-nums shrink-0">
                {{ formatTokensCompact(r.tokens) }} tokens
                <span>· {{ r.turnCount }}t</span>
              </div>
            </template>
          </div>
        </div>

        <!-- JCLAW-280: combined total — rendered at the very bottom as a
             single table row sharing the per-model tables' column widths
             (table-fixed + w-1/4 Model column via the explicit colgroup
             below). The "Combined total" label lives in the first cell
             rather than a separate header strip above, so the grand total
             reads as one row that lines up vertically with the section
             Total rows above. Visually demarcated as a *zone* (tinted bg
             + pt-6 breathing room) rather than a bordered row — the wrapper's
             bg flood-fills the gap above the row plus the row itself, so the
             operator reads "everything below the per-token table is the
             combined-total summary" without a hard line stitched between
             the gap and the row.
             Shown whenever a section has a row to total,
             so a window with no usage still totals what is paid. -->
        <!-- Focusable so a keyboard can scroll it sideways below 42rem, where it holds nothing else to focus (WCAG 2.1.1). -->
        <section
          v-if="hasCombinedTotal"
          data-testid="combined-total"
          tabindex="0"
          aria-label="Combined total"
          class="relative overflow-x-auto pt-6 bg-muted/50 focus-visible:outline-2 focus-visible:-outline-offset-2
                 focus-visible:outline-ring"
        >
          <table class="w-full min-w-[42rem] text-xs table-fixed">
            <!-- Explicit colgroup so table-fixed has a column-width source
                 independent of any row. The sr-only thead below applies
                 position:absolute (Tailwind's sr-only is width:1px height:1px
                 position:absolute), which yanks its cells out of the table
                 box tree. Without colgroup, table-fixed loses the w-1/4
                 Model-column cue from the absent thead and distributes 7
                 equal columns ≈ 14.3% each, leaving the Model column too
                 narrow and shifting every stat column left of the per-token
                 table's columns above. Colgroup widths sit above row-based
                 inference in the table-fixed algorithm, so they apply
                 regardless of thead positioning — and they mirror the
                 implicit 25% / 12.5%×6 widths the per-modality tables
                 above get from their visible thead row. -->
            <colgroup>
              <col class="w-1/4">
              <col>
              <col>
              <col>
              <col>
              <col>
              <col>
            </colgroup>
            <!-- Visually-hidden header so screen readers can announce each
                 cell's column. The per-modality tables above already render
                 their column headers visibly, and this footer mirrors their
                 column layout — no need for a second visible header row,
                 but WCAG 2 A requires the structural markup regardless. -->
            <thead class="sr-only">
              <tr>
                <th
                  scope="col"
                  class="w-1/4"
                >
                  Row label
                </th>
                <th scope="col">
                  Turns
                </th>
                <th scope="col">
                  Prompt
                </th>
                <th scope="col">
                  Completion
                </th>
                <th scope="col">
                  Reasoning
                </th>
                <th scope="col">
                  Cached
                </th>
                <th scope="col">
                  Cost
                </th>
              </tr>
            </thead>
            <tbody>
              <tr>
                <th
                  scope="row"
                  class="px-4 py-2 text-left text-xs font-medium text-fg-muted uppercase tracking-wide w-1/4"
                >
                  Combined total
                </th>
                <td class="px-3 py-2 text-right font-mono text-fg-primary">
                  {{ combinedTurns.toLocaleString() }}
                </td>
                <td class="px-3 py-2 text-right font-mono text-fg-muted">
                  {{ combinedPrompt.toLocaleString() }}
                </td>
                <td class="px-3 py-2 text-right font-mono text-fg-muted">
                  {{ combinedCompletion.toLocaleString() }}
                </td>
                <td class="px-3 py-2 text-right font-mono text-fg-muted">
                  {{ combinedReasoning.toLocaleString() }}
                </td>
                <td class="px-3 py-2 text-right font-mono text-yellow-700 dark:text-yellow-400">
                  {{ combinedCached.toLocaleString() }}
                </td>
                <td class="px-3 py-2 text-right font-mono text-emerald-700 dark:text-emerald-400">
                  {{ formatStatCurrency(combinedTotal) }}
                </td>
              </tr>
            </tbody>
          </table>
        </section>
      </template>
    </div>

    <!-- Cost-column tooltip. Teleported to <body> so it renders outside
         the table wrapper's overflow-x-auto clipping context (which
         clips Y too — see showCostTooltip). Fixed positioning anchored
         from the icon's bounding rect; right/bottom offsets keep it
         above and right-aligned with the icon without needing the
         tooltip's intrinsic dimensions. -->
    <Teleport to="body">
      <!-- eslint-disable-next-line vuejs-accessibility/mouse-events-have-key-events, vuejs-accessibility/no-static-element-interactions -- pointer-only hover persistence; keyboard users open it by focusing the info button, and blur or Esc closes it -->
      <div
        v-if="costTooltipVisible"
        :style="{ bottom: costTooltipBottom + 'px', right: costTooltipRight + 'px' }"
        class="fixed z-50 w-64 px-2.5 py-2 bg-muted border border-input text-xs text-fg-muted leading-relaxed shadow-xl"
        role="tooltip"
        data-testid="cost-info-tooltip"
        @mouseenter="keepCostTooltip"
        @mouseleave="scheduleHideCostTooltip"
      >
        The subscription fee for the window, split across models by their tokens (prompt + completion + reasoning). It
        is not what the provider charged: a credit plan's card shows that. Filtered by agent or channel, a model's share is
        of every agent's tokens on that provider.
      </div>
    </Teleport>
  </div>
</template>
