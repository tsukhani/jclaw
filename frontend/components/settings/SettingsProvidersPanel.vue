<script setup lang="ts">
// LLM Providers settings panel (JCLAW-680 Stage 3).
// Moved verbatim from pages/settings.vue: the provider list (Remote/Local
// groups), per-provider enable/billing rows, the nightly price-refresh
// toggle, and the model-management + model-discovery panels. Reads the shared
// config store + /api/providers billing projection through the injected context;
// derives agent routing counts from its own (Nuxt-deduped) /api/agents fetch.
import {
  ArrowPathIcon,
  CheckIcon,
  ChevronUpIcon,
  Cog6ToothIcon,
  LockClosedIcon,
  MagnifyingGlassIcon,
  PencilIcon,
  PlusIcon,
  TrashIcon,
  XMarkIcon,
} from '@heroicons/vue/24/outline'
import { configuredDisplayName, isBuiltInProvider, isDeclaredToolIncapable, isLocalProvider, isOllamaProvider, providerChoiceLabel as choiceFor, providerLabel as labelFor } from '~/composables/useProviders'
import { isSensitiveKey } from '~/utils/secrets'
import type { Agent, ApiErrorDetails, ConfigEntry, DiscoveredModel, DiscoverModelsResponse, ProviderInfo, ProviderModelDef, ProviderModelReference } from '~/types/api'
import OllamaCloudQuota from './OllamaCloudQuota.vue'
import OllamaCloudUsage from './OllamaCloudUsage.vue'
import SettingsConfigField from './SettingsConfigField.vue'
import SettingsProviderAddForm from './SettingsProviderAddForm.vue'

const { configData, saving, refresh, getProviderModels, editingKey, editValue, editError, startEdit, updateEntry, providersData, refreshProviders } = useSettingsConfig()

// JCLAW-113: agent routing counts come from the panel's own deduped /api/agents
// fetch (Nuxt keys by URL, so this shares the page's request rather than doubling it).
const { data: agentsList } = await useFetch<Agent[]>('/api/agents')

// A provider that was never called has no breaker yet, so its card shows none.
const { byName: breakersByName, refresh: refreshBreakers } = useBreakers()
function providerBreaker(name: string) {
  return breakersByName.value.get(`llm:${name}`)
}

const providerInfoMap = computed(() => {
  const map = new Map<string, ProviderInfo>()
  for (const p of providersData.value ?? []) map.set(p.name, p)
  return map
})
function supportedModalitiesFor(name: string): ('PER_TOKEN' | 'SUBSCRIPTION')[] {
  return providerInfoMap.value.get(name)?.supportedModalities ?? []
}
function paymentModalityFor(name: string): 'PER_TOKEN' | 'SUBSCRIPTION' {
  return providerInfoMap.value.get(name)?.paymentModality ?? 'PER_TOKEN'
}
function subscriptionMonthlyFor(name: string): number {
  return providerInfoMap.value.get(name)?.subscriptionMonthlyUsd ?? 0
}

// JF-1353: the day the subscription began, from which Chat Cost counts every window's fee (or from the reset, if later).
function startedAtKey(name: string): string {
  return `provider.${name}.subscriptionStartedAt`
}
function subscriptionStartedAtFor(name: string): string | null {
  return providerInfoMap.value.get(name)?.subscriptionStartedAt || null
}
function localIsoDate(d: Date): string {
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
}
// The server refuses an earlier day, so the picker offers none.
const START_DATE_FLOOR = '2020-01-01'
// A ref read when the editor opens and when the providers load, since a page left open past midnight would otherwise
// cap the picker at yesterday and count the days from it.
const todayIso = ref(localIsoDate(new Date()))
watch(providersData, () => {
  todayIso.value = localIsoDate(new Date())
})
function daysAgo(iso: string): string {
  const days = Math.round((Date.parse(`${todayIso.value}T00:00:00`) - Date.parse(`${iso}T00:00:00`)) / 86_400_000)
  if (days === 0) return 'today'
  return days === 1 ? '1 day ago' : `${days.toLocaleString()} days ago`
}
function openStartedAtEditor(name: string) {
  todayIso.value = localIsoDate(new Date())
  editingKey.value = startedAtKey(name)
  editValue.value = subscriptionStartedAtFor(name) ?? ''
  editError.value = null
}
// A date input reads "" while its date is cleared or only partly typed, and saving that would erase the stored day, so
// Save refuses it here and Remove is the one way to clear the setting.
function saveStartedAt(name: string) {
  const value = editValue.value.trim()
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value) || Number.isNaN(Date.parse(`${value}T00:00:00Z`))) {
    editError.value = {
      code: null,
      message: 'Enter the whole date the subscription began, as YYYY-MM-DD. To clear the start date, use Remove.',
      template: null,
      status: null,
    }
    return
  }
  void updateEntry(startedAtKey(name))
}
const startedAtRemoval = useSaveAttempt()
async function removeStartedAt(name: string) {
  saving.value = true
  const removed = await startedAtRemoval.attempt(() =>
    $fetch(`/api/config/${encodeURIComponent(startedAtKey(name))}`, { method: 'DELETE' }))
  if (removed) {
    editingKey.value = null
    void refresh()
    void refreshProviders()
  }
  else {
    editError.value = startedAtRemoval.saveError.value
  }
  saving.value = false
}

// JCLAW-28 follow-up: opt-in nightly pricing refresh. Off by default — flipping
// on causes the LiteLlmPriceRefreshJob to update operator-configured models'
// prices each night, keeping any the operator entered (JF-1267). The Refresh now
// button below runs the same code path synchronously for immediate feedback.
const priceRefreshEnabled = computed(() =>
  configData.value?.entries?.find(e => e.key === 'pricing.refresh.enabled')?.value === 'true',
)
const pricingSave = useSaveAttempt()
const pricingError = pricingSave.saveError

async function togglePriceRefresh() {
  saving.value = true
  const next = priceRefreshEnabled.value ? 'false' : 'true'
  if (await pricingSave.attempt(async () => {
    await $fetch('/api/config', { method: 'POST', body: { key: 'pricing.refresh.enabled', value: next } })
  })) refresh()
  saving.value = false
}

// The backend accepts only a provider the registry lists, which is what /api/providers returns.
const primaryProviderOptions = computed(() => [
  { value: '', label: 'Not pinned (first in alphabetical order)' },
  ...(providersData.value ?? []).map(p => ({ value: p.name, label: choiceFor(p.name, displayNameOf(p.name)) })),
])

const priceRefreshStatus = ref<string | null>(null)
const { mutate: mutatePriceRefresh, error: priceRefreshError } = useApiMutation()
async function manuallyRefreshPrices() {
  if (!priceRefreshEnabled.value) {
    priceRefreshStatus.value = 'Enable the toggle above first.'
    return
  }
  saving.value = true
  priceRefreshStatus.value = 'Refreshing…'
  const result = await mutatePriceRefresh<{
    skipped: boolean
    providersScanned: number
    modelsUpdated: number
    warnings: string[]
    removed?: string[]
    ollamaModels?: number
    ollamaWarnings?: string[]
  }>('/api/providers/refresh-prices', { method: 'POST' })
  if (result === null) {
    priceRefreshStatus.value = `Refresh failed: ${priceRefreshError.value ?? 'unknown error'}`
  }
  else if (result.skipped) {
    priceRefreshStatus.value = 'Skipped — toggle is off.'
  }
  else {
    const removed = result.removed ?? []
    const removal = removed.length > 0 ? ` Removed ${removed.length} model(s) no longer listed: ${removed.join(', ')}.` : ''
    const ollamaWarnings = result.ollamaWarnings ?? []
    const ollama = (result.ollamaModels ?? 0) > 0 ? ` Ollama Cloud: read the prices of ${result.ollamaModels} model(s).` : ''
    const ollamaWarned = ollamaWarnings.length > 0
      ? ` Ollama Cloud: ${ollamaWarnings.length} warning(s): ${ollamaWarnings.join('; ')}.`
      : ''
    priceRefreshStatus.value = (result.warnings.length > 0
      ? `Updated ${result.modelsUpdated} model(s) across ${result.providersScanned} provider(s) with ${result.warnings.length} warning(s): ${result.warnings.join('; ')}.${removal}`
      : `Updated ${result.modelsUpdated} model(s) across ${result.providersScanned} provider(s).${removal}`) + ollama + ollamaWarned
  }
  if (result !== null) refresh()
  saving.value = false
}

// Ollama keep_alive, keyed per provider. Only surfaced for ollama-local: it controls
// how long the model holds GPU memory on the operator's own box, which is meaningless
// for the hosted ollama-cloud (residency there is server-side and the field is inert).
const KEEP_ALIVE_PROVIDERS = new Set(['ollama-local'])

function keepAliveKey(name: string): string {
  return `provider.${name}.keepAlive`
}

// Fallback mirrors the backend default (OllamaProvider.applyCacheDirectives), so an
// unset key renders the value that would actually be sent rather than a blank.
function keepAliveFor(name: string): string {
  const entries = configData.value?.entries ?? []
  return entries.find(e => e.key === keepAliveKey(name))?.value ?? '5m'
}

// JCLAW-1158: per-provider native /api/chat toggle, offered wherever the backend routes the
// provider to OllamaProvider. An absent key reads as off, matching ConfigService.getBoolean's
// default on the read side.
function isOllama(name: string): boolean {
  return isOllamaProvider(name, configData.value)
}

function nativeApiKey(name: string): string {
  return `provider.${name}.useNativeApi`
}

function usesNativeApi(name: string): boolean {
  const entries = configData.value?.entries ?? []
  return (entries.find(e => e.key === nativeApiKey(name))?.value ?? '').toLowerCase() === 'true'
}

async function toggleNativeApi(name: string) {
  await writeProviderConfig(name, nativeApiKey(name), usesNativeApi(name) ? 'false' : 'true')
}

// JCLAW-1449: Ollama Cloud's request history, once it has a key (the backend registers it only then).
function showsCloudUsage(name: string): boolean {
  return name === 'ollama-cloud' && (providersData.value ?? []).some(p => p.name === name)
}

// JCLAW-110: per-provider enabled flag. A provider is considered enabled
// unless `provider.NAME.enabled=false` is explicitly set (case-insensitive).
// Missing key ⇒ enabled, matching the backend TelegramModelSelector filter
// so the /model keyboard on Telegram and the web chat dropdown agree.
function isProviderEnabled(name: string): boolean {
  const entries = configData.value?.entries ?? []
  const entry = entries.find(e => e.key === `provider.${name}.enabled`)
  if (!entry) return true
  return (entry.value ?? '').toLowerCase() !== 'false'
}

// A failed write on one provider's card, shown in that card rather than at the top of a long panel.
const providerError = ref<{ provider: string, error: ApiErrorDetails } | null>(null)
const providerSave = useSaveAttempt()

async function writeProviderConfig(provider: string, key: string, value: string): Promise<boolean> {
  providerError.value = null
  const saved = await providerSave.attempt(async () => {
    await $fetch('/api/config', { method: 'POST', body: { key, value } })
  })
  if (saved) refresh()
  else if (providerSave.saveError.value) providerError.value = { provider, error: providerSave.saveError.value }
  return saved
}

async function toggleProviderEnabled(name: string) {
  const newVal = isProviderEnabled(name) ? 'false' : 'true'
  await writeProviderConfig(name, `provider.${name}.enabled`, newVal)
}

const addingProvider = ref(false)
const addProviderButton = useTemplateRef<HTMLButtonElement>('addProviderButton')

function closeAddProvider() {
  addingProvider.value = false
  addProviderButton.value?.focus()
}

async function showCreatedProvider(name: string) {
  await Promise.all([refresh(), refreshProviders()])
  addingProvider.value = false
  await nextTick()
  const card = document.getElementById(providerCardId(name))
  card?.focus({ preventScroll: true })
  card?.scrollIntoView({ block: 'center' })
}

function providerCardId(name: string): string {
  return `provider-card-${name}`
}

// JCLAW-113: count how many agents have this provider as their default.
// Surfaced on disabled cards so operators see at a glance that the toggle
// hides from selector but doesn't detach bound agents — they continue to
// route LLM calls to the disabled provider until re-assigned. Conversation
// overrides aren't counted here (settings.vue doesn't fetch conversations);
// the inline hint covers that broader case in prose.
function agentsRoutingToProvider(name: string): number {
  return (agentsList.value ?? []).filter(a => a.modelProvider === name).length
}

// --- Model management ---
// Each change goes through the per-model routes and the list is re-read after it (JF-721): posting the list this
// page loaded would put back whatever another writer changed since.
const expandedModelsProvider = ref<string | null>(null)
// By id, not position: the re-read list can hold a model another writer put ahead of this one.
const editingModelId = ref<string | null>(null)
// contextWindow/maxTokens default to 0 ("unknown — please set"). Seeding a
// plausible-but-wrong number here used to mask provider-discovery gaps —
// e.g. Ollama Cloud's /v1/models returns no context field, so the frontend
// previously silently wrote 131072 (kimi-k2.5 is actually 256K), which
// then broke /usage and compaction-budget math. Show 0 honestly instead
// and let the user enter the real value from the provider's docs.
const modelForm = ref({ id: '', name: '', contextWindow: 0, maxTokens: 0, supportsThinking: false, alwaysThinks: false, thinkingLevels: '', supportsVision: false, supportsAudio: false, supportsVideo: false, supportsTools: true, promptPrice: -1, completionPrice: -1, cachedReadPrice: -1, cacheWritePrice: -1 })
const addingModel = ref(false)

// Rankings cache for configured models (providerName -> { modelId -> rank })
const configuredModelRanks = ref<Map<string, Map<string, number>>>(new Map())

function toggleModelsPanel(providerName: string) {
  if (expandedModelsProvider.value === providerName) {
    expandedModelsProvider.value = null
  }
  else {
    expandedModelsProvider.value = providerName
    fetchRanksForProvider(providerName)
  }
  editingModelId.value = null
  addingModel.value = false
}

/**
 * Indexes discovered models by id and extracts the leaderboard-rank map
 * for {@link configuredModelRanks}. Done in one pass so we don't walk the
 * list twice.
 */
function indexDiscoveredModels(discovered: DiscoveredModel[]): {
  rankMap: Map<string, number>
  discoveredMap: Map<string, DiscoveredModel>
} {
  const rankMap = new Map<string, number>()
  const discoveredMap = new Map<string, DiscoveredModel>()
  for (const m of discovered) {
    if (m.leaderboardRank) rankMap.set(m.id, m.leaderboardRank)
    discoveredMap.set(m.id, m)
  }
  return { rankMap, discoveredMap }
}

const PRICE_FIELDS = ['promptPrice', 'completionPrice', 'cachedReadPrice', 'cacheWritePrice'] as const

/**
 * The prices {@code discovered} has that {@code model} lacks, as the PUT body that fills them. A model price
 * is missing when null/undefined; a discovered one counts when ≥ 0 (-1 / undefined are the unset sentinels).
 */
function missingPrices(model: ProviderModelDef, discovered: DiscoveredModel): Record<string, number> {
  const out: Record<string, number> = {}
  for (const field of PRICE_FIELDS) {
    const price = discovered[field] ?? -1
    if (model[field] == null && price >= 0) out[field] = price
  }
  return out
}

/** Read from the provider's list, so the nightly price refresh keeps them current (JF-1267); typed ones it keeps. */
const DISCOVERED_PRICES = { priceSource: 'discovered' } as const

const PRICE_LABELS: Record<typeof PRICE_FIELDS[number], string> = {
  promptPrice: 'input',
  completionPrice: 'output',
  cachedReadPrice: 'cache read',
  cacheWritePrice: 'cache write',
}

/** The prices of the model being edited that the operator entered, as "the input price as you entered it", or null. */
function enteredPrices(providerName: string): string | null {
  const entered = getProviderModels(providerName).find(m => m.id === editingModelId.value)?.operatorPrices ?? []
  const labels = PRICE_FIELDS.filter(f => entered.includes(f)).map(f => PRICE_LABELS[f])
  if (labels.length === 0) return null
  if (labels.length === 1) return `the ${labels[0]} price as you entered it`
  return `the ${labels.slice(0, -1).join(', ')} and ${labels.at(-1)} prices as you entered them`
}

/** The reasoning-effort levels the provider itself reported for the model (llama-server's /props, JF-746). */
function reportedLevels(discovered: DiscoveredModel): string[] {
  return discovered.thinkingDetectedFromProvider && discovered.supportsThinking ? discovered.thinkingLevels ?? [] : []
}

/**
 * Whether a discovered model is added as one that thinks: as its provider reported, else only when its id marks it as
 * always thinking (o-series, QwQ, R1). Those id patterns are tight; the ones behind a plain thinking guess are not.
 */
function addedAsThinking(discovered: DiscoveredModel): boolean {
  return (discovered.thinkingDetectedFromProvider ? discovered.supportsThinking : discovered.alwaysThinks) ?? false
}

/**
 * Fills prices only. A saved model's levels change only when the operator sets them: blank levels offer low, medium
 * and high, and an agent or chat saved at a level a written list lacks is then sent with no reasoning (JF-941).
 */
async function backfillConfiguredModels(providerName: string, discoveredMap: Map<string, DiscoveredModel>) {
  if (![...discoveredMap.values()].some(m => PRICE_FIELDS.some(f => (m[f] ?? -1) >= 0))) return
  // Judged against the stored list, not the one this page loaded: a model deleted or priced since stays so.
  await refresh()
  let wrote = false
  let saved = true
  for (const model of getProviderModels(providerName)) {
    const discovered = discoveredMap.get(model.id)
    const fill = discovered ? missingPrices(model, discovered) : {}
    if (Object.keys(fill).length === 0) continue
    wrote = true
    saved = await providerSave.attempt(async () => {
      await $fetch(modelUrl(providerName, model.id), { method: 'PUT', body: { ...fill, ...DISCOVERED_PRICES } })
    })
    if (!saved) break
  }
  if (wrote) await settleModelWrite(providerName, saved)
}

const { mutate: mutateRankDiscovery } = useApiMutation()
async function fetchRanksForProvider(providerName: string) {
  if (configuredModelRanks.value.has(providerName)) return
  const res = await mutateRankDiscovery<DiscoverModelsResponse>(`/api/providers/${providerName}/discover-models`, { method: 'POST' })
  // Best-effort — no ranks if discovery fails
  if (res === null) return
  const { rankMap, discoveredMap } = indexDiscoveredModels(res.models || [])
  configuredModelRanks.value = new Map(configuredModelRanks.value).set(providerName, rankMap)
  await backfillConfiguredModels(providerName, discoveredMap)
}

function getModelRank(providerName: string, modelId: string): number | null {
  return configuredModelRanks.value.get(providerName)?.get(modelId) ?? null
}

// A delete refused while the model or provider is in use: what still uses it, shown under the refusal on the
// provider's card.
const modelRefusal = ref<{ provider: string, references: ProviderModelReference[] } | null>(null)

function clearModelError() {
  providerError.value = null
  modelRefusal.value = null
}

/** The model routes' path, or one model's: the id goes in segment by segment, its slashes kept as the route takes them. */
function modelUrl(provider: string, modelId?: string): string {
  const base = `/api/providers/${encodeURIComponent(provider)}/models`
  return modelId === undefined ? base : `${base}/${modelId.split('/').map(encodeURIComponent).join('/')}`
}

/** Re-reads the store after a model write, refused or not, so the list shown is the stored one, and keeps a refusal's reason on the card. */
async function settleModelWrite(provider: string, saved: boolean): Promise<boolean> {
  await refresh()
  if (!saved && providerSave.saveError.value) providerError.value = { provider, error: providerSave.saveError.value }
  return saved
}

// The labels the agent form shows for the fields a refused delete names.
const REFERENCE_FIELD_LABELS: Record<string, string> = {
  modelId: 'Model',
  fallbackModelId: 'Fallback Model',
  compactionModel: 'Compaction model',
  memoryAutocaptureModel: 'Memory autocapture model',
}

function describeReference(r: ProviderModelReference): string {
  if (r.kind === 'setting') return `Setting ${r.id}`
  const named = `"${r.name ?? r.id}"`
  if (r.kind === 'task') return `Task ${named}`
  return `Agent ${named}: ${REFERENCE_FIELD_LABELS[r.field ?? ''] ?? r.field}`
}

// The form as it stood when the edit opened, so a save sends only what the operator changed and leaves every
// other field as the stored model now has it.
let editBaseline: Record<string, unknown> = {}

function startEditModel(providerName: string, modelId: string) {
  const m = getProviderModels(providerName).find(model => model.id === modelId)
  if (!m) return
  modelForm.value = {
    id: m.id || '',
    name: m.name || '',
    // Preserve 0 ("unknown") honestly — don't fabricate a fallback. See
    // modelForm initializer above for context.
    contextWindow: m.contextWindow ?? 0,
    maxTokens: m.maxTokens ?? 0,
    supportsThinking: m.supportsThinking || false,
    alwaysThinks: m.alwaysThinks || false,
    thinkingLevels: (m.thinkingLevels ?? []).join(', '),
    supportsVision: m.supportsVision || false,
    supportsTools: m.supportsTools !== false,
    supportsAudio: m.supportsAudio || false,
    supportsVideo: m.supportsVideo || false,
    promptPrice: m.promptPrice ?? -1,
    completionPrice: m.completionPrice ?? -1,
    cachedReadPrice: m.cachedReadPrice ?? -1,
    cacheWritePrice: m.cacheWritePrice ?? -1,
  }
  editBaseline = modelFormToBody()
  editingModelId.value = modelId
  addingModel.value = false
  clearModelError()
}

function cancelEditModel() {
  editingModelId.value = null
  clearModelError()
}

function startAddModel() {
  modelForm.value = { id: '', name: '', contextWindow: 0, maxTokens: 0, supportsThinking: false, alwaysThinks: false, thinkingLevels: '', supportsVision: false, supportsAudio: false, supportsVideo: false, supportsTools: true, promptPrice: -1, completionPrice: -1, cachedReadPrice: -1, cacheWritePrice: -1 }
  addingModel.value = true
  editingModelId.value = null
  clearModelError()
}

/**
 * Split the comma-separated ladder field into the stored string array.
 *
 * Ladders are per-model and not uniform — GLM-5.3 takes low/high/max with no
 * medium rung — and an unlisted level is answered 200 and billed at the vendor
 * default rather than rejected, so a typo is silent. Order matters: the first
 * rung is what an always-thinking model falls back to when no level is chosen.
 */
function parseThinkingLevels(raw: string): string[] {
  return raw.split(',').map(v => v.trim()).filter(Boolean)
}

/**
 * The form as the model routes take it, every field present. A price the form holds at -1 ("unset") goes as
 * null, which the route removes. With thinking off, the always-thinks flag and the ladder go as false and empty:
 * the route refuses either set on a model that does not think.
 */
function modelFormToBody(): Record<string, unknown> {
  const f = modelForm.value
  const price = (v: number) => (v >= 0 ? v : null)
  return {
    name: f.name,
    contextWindow: f.contextWindow,
    maxTokens: f.maxTokens,
    supportsThinking: f.supportsThinking,
    alwaysThinks: f.supportsThinking && f.alwaysThinks,
    thinkingLevels: f.supportsThinking ? parseThinkingLevels(f.thinkingLevels) : [],
    supportsVision: f.supportsVision,
    supportsAudio: f.supportsAudio,
    supportsVideo: f.supportsVideo,
    // The route stores only a false: unset reads as supported, see isDeclaredToolIncapable.
    supportsTools: f.supportsTools,
    promptPrice: price(f.promptPrice),
    completionPrice: price(f.completionPrice),
    cachedReadPrice: price(f.cachedReadPrice),
    cacheWritePrice: price(f.cacheWritePrice),
  }
}

async function saveEditedModel(providerName: string) {
  const modelId = editingModelId.value
  if (modelId === null) return
  const body = modelFormToBody()
  const changes = Object.fromEntries(Object.entries(body)
    .filter(([field, value]) => JSON.stringify(value) !== JSON.stringify(editBaseline[field])))
  if (Object.keys(changes).length === 0) {
    cancelEditModel()
    return
  }
  clearModelError()
  const saved = await providerSave.attempt(async () => {
    await $fetch(modelUrl(providerName, modelId), { method: 'PUT', body: changes })
  })
  if (await settleModelWrite(providerName, saved)) editingModelId.value = null
}

async function saveNewModel(providerName: string) {
  const id = modelForm.value.id.trim()
  if (!id) return
  clearModelError()
  const saved = await providerSave.attempt(async () => {
    await $fetch(modelUrl(providerName), { method: 'POST', body: { id, ...modelFormToBody() } })
  })
  if (await settleModelWrite(providerName, saved)) addingModel.value = false
}

async function deleteModel(providerName: string, modelId: string) {
  if (await deleteUnlessUsed(providerName, modelUrl(providerName, modelId))) editingModelId.value = null
}

const { confirm } = useConfirm()

async function deleteProvider(name: string) {
  const ok = await confirm({
    title: `Delete ${providerLabel(name)}?`,
    message: 'This removes the provider with its API key and models, and cannot be undone. A chat that picked one of '
      + 'its models goes back to its agent\'s model.',
    confirmText: 'Delete',
    variant: 'danger',
  })
  if (!ok || !await deleteUnlessUsed(name, `/api/providers/${encodeURIComponent(name)}`)) return
  await refreshProviders()
  addProviderButton.value?.focus()
}

async function deleteUnlessUsed(providerName: string, url: string): Promise<boolean> {
  clearModelError()
  let references: ProviderModelReference[] = []
  const saved = await providerSave.attempt(async () => {
    await $fetch(url, {
      method: 'DELETE',
      // ApiErrorDetails has no place for the 409's list of what is still in use.
      onResponseError({ response }) {
        references = (response._data as { references?: ProviderModelReference[] } | undefined)?.references ?? []
      },
    })
  })
  if (references.length > 0) modelRefusal.value = { provider: providerName, references }
  return settleModelWrite(providerName, saved)
}

// --- Model discovery ---
const discoveryProvider = ref<string | null>(null)
const discoveryLoading = ref(false)
const discoveryError = ref<ApiErrorDetails | null>(null)
const { mutate: mutateDiscovery, errorDetails: discoveryMutationError } = useApiMutation()
const discoveredModels = ref<DiscoveredModel[]>([])
const discoverySearch = ref('')
const discoverySelected = ref<Set<string>>(new Set())
const discoveryFilterThinking = ref('all') // 'all' | 'yes' | 'no'
const discoveryFilterVision = ref('all') // 'all' | 'yes' | 'no'
const discoveryFilterAudio = ref('all') // 'all' | 'yes' | 'no'
const discoveryFilterVideo = ref('all') // 'all' | 'yes' | 'no'
const discoveryFilterTools = ref('all') // 'all' | 'yes' | 'no'
const discoveryFilterCost = ref('all') // 'all' | 'free' | 'paid'
const discoveryFilterPopular = ref('all') // 'all' | 'ranked' | 'top10' | 'top25'

const filteredDiscoveredModels = computed(() => {
  let list = discoveredModels.value

  // Text search
  const q = discoverySearch.value.toLowerCase().trim()
  if (q) {
    list = list.filter(m =>
      m.id.toLowerCase().includes(q) || (m.name || '').toLowerCase().includes(q),
    )
  }

  // Thinking filter
  if (discoveryFilterThinking.value === 'yes') {
    list = list.filter(m => m.supportsThinking)
  }
  else if (discoveryFilterThinking.value === 'no') {
    list = list.filter(m => !m.supportsThinking)
  }

  // Vision filter
  if (discoveryFilterVision.value === 'yes') {
    list = list.filter(m => m.supportsVision)
  }
  else if (discoveryFilterVision.value === 'no') {
    list = list.filter(m => !m.supportsVision)
  }

  // Audio filter
  if (discoveryFilterAudio.value === 'yes') {
    list = list.filter(m => m.supportsAudio)
  }
  else if (discoveryFilterAudio.value === 'no') {
    list = list.filter(m => !m.supportsAudio)
  }

  // Video filter
  if (discoveryFilterVideo.value === 'yes') {
    list = list.filter(m => m.supportsVideo)
  }
  else if (discoveryFilterVideo.value === 'no') {
    list = list.filter(m => !m.supportsVideo)
  }

  // Tools filter. Unknown counts as supported, matching how the model is
  // actually driven — "no" surfaces only models the provider declared incapable.
  if (discoveryFilterTools.value === 'yes') {
    list = list.filter(m => m.supportsTools !== false)
  }
  else if (discoveryFilterTools.value === 'no') {
    list = list.filter(m => m.supportsTools === false)
  }

  // Cost filter
  if (discoveryFilterCost.value === 'free') {
    list = list.filter(m => m.isFree)
  }
  else if (discoveryFilterCost.value === 'paid') {
    list = list.filter(m => !m.isFree)
  }

  // Popularity filter
  if (discoveryFilterPopular.value === 'ranked') {
    list = list.filter(m => m.leaderboardRank)
  }
  else if (discoveryFilterPopular.value === 'top10') {
    list = list.filter(m => m.leaderboardRank != null && m.leaderboardRank <= 10)
  }
  else if (discoveryFilterPopular.value === 'top25') {
    list = list.filter(m => m.leaderboardRank != null && m.leaderboardRank <= 25)
  }

  return list
})

// Capability filters are only shown when at least one discovered model has the
// capability — no point offering a "Video: Yes/No" filter for a provider with no
// video models (mirrors the Cost/Popular gating below).
const discoveryHasVision = computed(() => discoveredModels.value.some(m => m.supportsVision))
const discoveryHasAudio = computed(() => discoveredModels.value.some(m => m.supportsAudio))
const discoveryHasVideo = computed(() => discoveredModels.value.some(m => m.supportsVideo))
// Shown only when the provider actually declared some model tool-incapable —
// on a provider that reports no capabilities the filter would have nothing to
// separate, since everything reads as supported.
const discoveryHasToolIncapable = computed(() => discoveredModels.value.some(isDeclaredToolIncapable))

// Whether the provider offers free models — gates the Cost filter, since the
// free/paid split is only meaningful when some model is actually free.
const discoveryHasFreeModels = computed(() =>
  discoveredModels.value.some(m => m.isFree),
)

// Whether leaderboard ranking data is available
const discoveryHasRankings = computed(() =>
  discoveredModels.value.some(m => m.leaderboardRank),
)

async function startDiscovery(providerName: string) {
  discoveryProvider.value = providerName
  discoveryLoading.value = true
  discoveryError.value = null
  discoveredModels.value = []
  discoverySearch.value = ''
  discoverySelected.value = new Set()
  discoveryFilterThinking.value = 'all'
  discoveryFilterVision.value = 'all'
  discoveryFilterAudio.value = 'all'
  discoveryFilterVideo.value = 'all'
  discoveryFilterTools.value = 'all'
  discoveryFilterCost.value = 'all'
  discoveryFilterPopular.value = 'all'
  expandedModelsProvider.value = null

  const res = await mutateDiscovery<DiscoverModelsResponse>(`/api/providers/${providerName}/discover-models`, { method: 'POST' })
  // The operator can start discovery on another provider before this one answers.
  if (discoveryProvider.value !== providerName) return
  if (res === null) {
    // No fallback: the render names the provider itself, and suppresses a message with no code.
    discoveryError.value = discoveryMutationError.value
  }
  else {
    // Filter out models already configured
    const existing = new Set(getProviderModels(providerName).map(m => m.id))
    discoveredModels.value = (res.models || []).filter(m => !existing.has(m.id))
  }
  discoveryLoading.value = false
}

function discoveryRetryable(error: ApiErrorDetails): boolean {
  return !error.code || !!error.template?.howToRetry
}

function toggleDiscoverySelect(modelId: string) {
  const s = new Set(discoverySelected.value)
  if (s.has(modelId)) s.delete(modelId)
  else s.add(modelId)
  discoverySelected.value = s
}

function selectAllDiscovered() {
  if (discoverySelected.value.size === filteredDiscoveredModels.value.length) {
    discoverySelected.value = new Set()
  }
  else {
    discoverySelected.value = new Set(filteredDiscoveredModels.value.map(m => m.id))
  }
}

async function addDiscoveredModels() {
  const providerName = discoveryProvider.value
  if (!providerName || discoverySelected.value.size === 0) return
  const toAdd: ProviderModelDef[] = discoveredModels.value
    .filter(m => discoverySelected.value.has(m.id))
    .map(m => ({ m, levels: reportedLevels(m), thinks: addedAsThinking(m) }))
    .map(({ m, levels, thinks }) => ({
      id: m.id,
      name: m.name,
      contextWindow: m.contextWindow,
      maxTokens: m.maxTokens,
      supportsThinking: thinks,
      // The route refuses alwaysThinks on a model that does not think, and a refusal stops the add.
      ...(thinks && m.alwaysThinks ? { alwaysThinks: true } : {}),
      ...(levels.length ? { thinkingLevels: levels } : {}),
      supportsVision: m.visionDetectedFromProvider ? m.supportsVision : false,
      supportsAudio: m.audioDetectedFromProvider ? m.supportsAudio : false,
      supportsVideo: m.videoDetectedFromProvider ? m.supportsVideo : false,
      // Only written when the provider authoritatively said no. Absent means
      // unknown, which the backend reads as supported — writing `false` by
      // default the way the capabilities above do would disarm every agent on
      // a provider that reports no capability list (JCLAW-1074).
      ...(isDeclaredToolIncapable(m) ? { supportsTools: false } : {}),
      ...((m.promptPrice ?? -1) >= 0 ? { promptPrice: m.promptPrice } : {}),
      ...((m.completionPrice ?? -1) >= 0 ? { completionPrice: m.completionPrice } : {}),
      ...((m.cachedReadPrice ?? -1) >= 0 ? { cachedReadPrice: m.cachedReadPrice } : {}),
      ...((m.cacheWritePrice ?? -1) >= 0 ? { cacheWritePrice: m.cacheWritePrice } : {}),
      ...(PRICE_FIELDS.some(f => (m[f] ?? -1) >= 0) ? DISCOVERED_PRICES : {}),
    }))
  clearModelError()
  let saved = true
  for (const body of toAdd) {
    saved = await providerSave.attempt(async () => {
      await $fetch(modelUrl(providerName), { method: 'POST', body })
    })
    if (!saved) break
  }
  if (await settleModelWrite(providerName, saved)) {
    discoveryProvider.value = null
    return
  }
  if (discoveryProvider.value !== providerName) return
  // What landed, and what another writer added meanwhile, leave the catalog, so a retry adds only the rest.
  const listed = new Set(getProviderModels(providerName).map(m => m.id))
  discoveredModels.value = discoveredModels.value.filter(m => !listed.has(m.id))
  discoverySelected.value = new Set([...discoverySelected.value].filter(id => !listed.has(id)))
}

function closeDiscovery() {
  discoveryProvider.value = null
}

// JCLAW-229: image-generation-only providers are NOT chat LLM providers — their keys
// are set in the Image Generation section, so skip them when grouping LLM Providers.
const IMAGE_ONLY_PROVIDERS = new Set(['bfl', 'replicate'])

// JCLAW-182: split LLM Providers into Remote and Local subsections. JCLAW-1102 moved the
// classification to provider.<name>.local — one key behind the grouping here, chat's prefill
// label, and whether memory embeddings may use the provider, so the three cannot disagree.
// Read from config rather than /api/providers: a provider with no API key is not in
// ProviderRegistry and so not in that response, but it still has a card here.
function providerGroup(name: string): 'remote' | 'local' {
  return isLocalProvider(name, configData.value) ? 'local' : 'remote'
}

// Read from config, as the grouping is, so a card for a provider with no key yet shows its display name too.
function displayNameOf(name: string): string | undefined {
  return configuredDisplayName(name, configData.value)
}

function providerLabel(name: string): string {
  return labelFor(name, displayNameOf(name))
}

const groupedProviders = computed(() => {
  // Build provider -> entries directly from the config store.
  const providers = new Map<string, ConfigEntry[]>()
  for (const e of configData.value?.entries ?? []) {
    if (!e.key.startsWith('provider.')) continue
    const parts = e.key.split('.')
    const name = parts[1]!
    if (IMAGE_ONLY_PROVIDERS.has(name)) continue // set in the Image Generation section
    if (!providers.has(name)) providers.set(name, [])
    providers.get(name)!.push(e)
  }
  // Not Array<[…]>: CodeQL blanks `]]>` in Vue scripts as an XHTML CDATA end, breaking its parse.
  const remote: [string, ConfigEntry[]][] = []
  const local: [string, ConfigEntry[]][] = []
  for (const [name, entries] of providers) {
    if (providerGroup(name) === 'local') local.push([name, entries])
    else remote.push([name, entries])
  }
  return [
    { group: 'remote' as const, label: 'Remote', items: remote },
    { group: 'local' as const, label: 'Local', items: local },
  ]
})
</script>

<template>
  <!-- Provider sections -->
  <div
    class="mb-6 space-y-4"
    data-tour="llm-providers"
  >
    <div class="flex items-center justify-between gap-3">
      <h2 class="text-sm font-medium text-fg-muted">
        LLM Providers
      </h2>
      <button
        ref="addProviderButton"
        type="button"
        class="px-3 py-1 inline-flex items-center gap-1.5 text-xs font-medium border border-input bg-muted hover:bg-surface-elevated text-fg-strong transition-colors"
        :aria-expanded="addingProvider"
        data-testid="provider-add-open"
        @click="addingProvider ? closeAddProvider() : addingProvider = true"
      >
        <PlusIcon
          class="w-3.5 h-3.5"
          aria-hidden="true"
        />
        Add provider
      </button>
    </div>
    <SettingsProviderAddForm
      v-if="addingProvider"
      @cancel="closeAddProvider"
      @created="showCreatedProvider"
    />

    <!--
        JCLAW-28 follow-up: opt-in nightly pricing refresh, its own "Pricing"
        subsection at the top of LLM Providers (above the provider groups) so it
        reads as a global pricing-data toggle for whichever providers the
        operator configures. Many provider APIs (Anthropic, Google and
        Mistral direct, etc.) don't return cost data in their /v1/models response,
        so operators see "$0.00" cost tracking until prices are filled. Toggling
        this on schedules a nightly refresh from each provider's own model list and
        LiteLLM's community pricing manifest; a price the operator entered is kept
        (JF-1267). Off by default — the toggle names the GitHub network call so the
        operator opts in deliberately.
      -->
    <h3 class="text-xs font-semibold text-fg-muted uppercase tracking-wide pt-2 first:pt-0">
      Pricing
    </h3>
    <div class="bg-surface-elevated border border-border">
      <div class="px-4 py-2.5 flex items-center gap-3 cursor-pointer">
        <button
          type="button"
          :aria-pressed="priceRefreshEnabled"
          aria-label="Auto-update model prices nightly"
          :class="priceRefreshEnabled ? 'bg-emerald-600 hover:bg-emerald-700 dark:hover:bg-emerald-600' : 'bg-muted hover:bg-muted ring-1 ring-inset ring-input dark:ring-0'"
          class="relative w-9 h-5 shrink-0 rounded-full transition-colors"
          @click="togglePriceRefresh"
        >
          <span
            :class="priceRefreshEnabled ? 'translate-x-4' : 'translate-x-0.5'"
            class="block w-4 h-4 bg-white rounded-full transition-transform"
          />
        </button>
        <span class="text-sm font-medium text-fg-strong">Auto-update model prices nightly</span>
        <span class="ml-auto text-xs text-fg-muted">
          {{ priceRefreshEnabled ? 'on' : 'off' }}
        </span>
      </div>
      <ApiErrorAlert
        :error="pricingError"
        class="px-4 py-2.5 border-t border-border"
      />
      <div class="px-4 py-2.5 border-t border-border text-xs text-fg-muted space-y-2">
        <p>
          When this is on, JClaw keeps your configured models' prices current once a night: from the provider's own model
          list where it publishes prices, and otherwise from the community-maintained
          <span class="font-mono max-sm:[overflow-wrap:anywhere]">model_prices_and_context_window.json</span>
          at
          <span class="font-mono">github.com/BerriAI/litellm</span>.
          A price you enter in a model's form is kept as you entered it. The refresh also removes a
          model its provider has not listed for three nights, unless something still uses it.
        </p>
        <div class="flex items-center gap-3">
          <button
            type="button"
            class="px-3 py-1 text-xs font-medium border border-input bg-muted hover:bg-surface-elevated text-fg-strong transition-colors disabled:opacity-40 disabled:cursor-not-allowed"
            :disabled="saving || !priceRefreshEnabled"
            @click="manuallyRefreshPrices"
          >
            Refresh now
          </button>
          <span
            v-if="priceRefreshStatus"
            class="text-xs text-fg-muted"
            data-testid="price-refresh-status"
          >{{ priceRefreshStatus }}</span>
        </div>
      </div>
    </div>

    <h3 class="text-xs font-semibold text-fg-muted uppercase tracking-wide pt-2">
      Primary Provider
    </h3>
    <div class="bg-surface-elevated border border-border">
      <SettingsConfigField
        config-key="llm.primaryProvider"
        label="primaryProvider"
        kind="select"
        fallback=""
        :options="primaryProviderOptions"
        tip="The provider memory embeddings use when none is set for them. Not pinned, it is the first configured provider in alphabetical order. Agents never fall back to it: an agent whose own provider is missing uses its fallback provider."
      />
    </div>

    <template
      v-for="group in groupedProviders"
      :key="group.group"
    >
      <div
        v-if="group.items.length > 0"
        class="pt-2 first:pt-0"
      >
        <h3 class="text-xs font-semibold text-fg-muted uppercase tracking-wide">
          {{ group.label }}
        </h3>
        <p class="text-xs text-fg-muted mt-1">
          Add an API key to enable chat — URLs and models preset.
        </p>
      </div>
      <div
        v-for="[name, entries] in group.items"
        :id="providerCardId(name)"
        :key="name"
        role="group"
        :aria-label="providerLabel(name)"
        tabindex="-1"
        class="bg-surface-elevated border border-border"
      >
        <div class="px-4 py-2.5 border-b border-border">
          <div class="flex max-sm:flex-wrap items-center gap-2">
            <span class="text-sm font-medium text-fg-strong">{{ providerLabel(name) }}</span>
            <!-- JF-1471: a display name is set by the operator or main, so the provider's own name stays in view. -->
            <span
              v-if="displayNameOf(name)"
              class="text-xs font-mono text-fg-muted"
            >{{ name }}</span>
            <span
              v-if="entries.some((e: any) => e.key.endsWith('.apiKey') && e.value)"
              class="text-xs text-green-700 dark:text-green-400 border border-green-400/30 px-1"
            >configured</span>
            <span
              v-if="!isProviderEnabled(name)"
              class="text-xs text-fg-muted border border-input px-1"
            >disabled</span>
            <!-- JCLAW-113: audit pill when any agent still has this disabled
                   provider as their default. Makes the "hide from selector, not
                   a kill switch" semantics visible without requiring the user
                   to read the hint text below. -->
            <span
              v-if="!isProviderEnabled(name) && agentsRoutingToProvider(name) > 0"
              class="text-xs text-amber-700 dark:text-amber-400 border border-amber-400/40 px-1"
              :title="`${agentsRoutingToProvider(name)} agent(s) still route LLM calls to this provider`"
            >{{ agentsRoutingToProvider(name) }} agent{{ agentsRoutingToProvider(name) === 1 ? '' : 's' }} still routing</span>
            <button
              v-if="!isBuiltInProvider(name)"
              type="button"
              class="ml-auto p-1 text-fg-muted hover:text-danger transition-colors"
              title="Delete this provider"
              :aria-label="`Delete ${providerLabel(name)}`"
              :data-testid="`provider-delete-${name}`"
              @click="deleteProvider(name)"
            >
              <TrashIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
            <!-- JCLAW-110: per-provider enable/disable toggle. Hidden from
                   the /model selector and chat dropdown when off. -->
            <button
              role="switch"
              :aria-checked="isProviderEnabled(name)"
              :aria-label="`${name} provider`"
              :title="isProviderEnabled(name)
                ? 'Hide this provider from the model selector'
                : 'Show this provider in the model selector'"
              :class="[
                isProviderEnabled(name) ? 'bg-emerald-600 hover:bg-emerald-700 dark:hover:bg-emerald-600' : 'bg-muted hover:bg-muted ring-1 ring-inset ring-input dark:ring-0',
                { 'ml-auto': isBuiltInProvider(name) },
              ]"
              class="relative w-9 h-5 shrink-0 rounded-full transition-colors"
              @click="toggleProviderEnabled(name)"
            >
              <span
                :class="isProviderEnabled(name) ? 'translate-x-4' : 'translate-x-0.5'"
                class="block w-4 h-4 bg-white rounded-full transition-transform"
              />
            </button>
          </div>
          <!-- JCLAW-113: explain "disabled" means hide-from-selector, not
                 kill-switch. Hidden when the toggle is on — the default state
                 is unambiguous and needs no explanation. -->
          <p
            v-if="!isProviderEnabled(name)"
            class="mt-1.5 text-xs text-fg-muted leading-snug"
          >
            Hidden from the model selector. Agents and conversations already using this provider will
            continue to route here until you switch them to another model.
          </p>
        </div>
        <div class="divide-y divide-border">
          <div
            v-if="providerBreaker(name)"
            class="px-4 py-2 flex max-sm:flex-wrap items-center gap-3"
            :data-testid="`provider-breaker-${name}`"
          >
            <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0">circuit breaker</span>
            <BreakerControl
              :breaker="providerBreaker(name)!"
              class="flex-1"
              @changed="refreshBreakers()"
            />
          </div>
          <!-- Non-models entries (baseUrl, apiKey) -->
          <!-- paymentModality + subscriptionMonthlyUsd render below in dedicated rows
                 (JCLAW-280) so the operator gets the right input affordance: dropdown
                 constrained to supportedModalities, and a $/mo numeric only when the
                 selected modality is SUBSCRIPTION. subscriptionMeasureFrom is chosen on
                 Chat Cost's money's-worth card. -->
          <div
            v-for="entry in entries.filter((e: any) => !e.key.endsWith('.models') && !e.key.endsWith('.paymentModality') && !e.key.endsWith('.subscriptionMonthlyUsd') && !e.key.endsWith('.subscriptionStartedAt') && !e.key.endsWith('.subscriptionMeasureFrom') && !e.key.endsWith('.keepAlive') && !e.key.endsWith('.useNativeApi'))"
            :key="entry.key"
            class="px-4 py-2 flex max-sm:flex-wrap items-center gap-3"
          >
            <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0">{{ entry.key.split('.').slice(2).join('.') }}</span>
            <SecretField
              v-if="isSensitiveKey(entry.key)"
              v-model="editValue"
              :saved="!!entry.value"
              :editing="editingKey === entry.key"
              :label="entry.key"
              removable
              :busy="saving"
              @edit="editingKey = entry.key"
              @save="updateEntry(entry.key)"
              @cancel="editingKey = null"
              @remove="editValue = ''; updateEntry(entry.key)"
            />
            <template v-else-if="editingKey === entry.key">
              <input
                v-model="editValue"
                type="text"
                :aria-label="`Edit value for ${entry.key}`"
                class="flex-1 min-w-0 px-2 py-1 bg-muted border border-input text-sm text-fg-strong focus:outline-hidden"
              >
              <button
                class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
                title="Save"
                @click="updateEntry(entry.key)"
              >
                <CheckIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
              <button
                class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                title="Cancel"
                @click="editingKey = null"
              >
                <XMarkIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
            </template>
            <template v-else>
              <span class="flex-1 text-sm text-fg-primary font-mono truncate">{{ entry.value || '(empty)' }}</span>
              <button
                class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                title="Edit"
                @click="startEdit(entry)"
              >
                <PencilIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
            </template>
          </div>
          <!-- JCLAW-280: paymentModality row — dropdown when the provider supports
                 more than one modality, locked label otherwise (OpenRouter,
                 Together = per-token only; Ollama Cloud = subscription only). Local
                 providers (lm-studio, ollama-local, vllm) have an empty supported set
                 and skip the row entirely — they're free at point of use so billing
                 modality is meaningless. -->
          <div
            v-if="supportedModalitiesFor(name).length > 0"
            class="px-4 py-2 flex max-sm:flex-wrap items-center gap-3"
          >
            <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5">
              paymentModality
              <InfoTip
                label="About paymentModality"
                content-class="w-60 font-mono"
              >
                How this provider bills you. <code class="font-mono">PER_TOKEN</code> uses model pricing to estimate cost per turn. <code class="font-mono">SUBSCRIPTION</code> ignores per-token pricing and pro-rates the monthly fee instead.
              </InfoTip>
            </span>
            <template v-if="supportedModalitiesFor(name).length > 1 && editingKey === `provider.${name}.paymentModality`">
              <select
                v-model="editValue"
                :aria-label="`Edit payment modality for ${name}`"
                class="flex-1 min-w-0 px-2 py-1 bg-muted border border-input text-sm text-fg-strong focus:outline-hidden"
              >
                <option
                  v-for="m in supportedModalitiesFor(name)"
                  :key="m"
                  :value="m"
                >
                  {{ m }}
                </option>
              </select>
              <button
                class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
                title="Save"
                @click="updateEntry(`provider.${name}.paymentModality`)"
              >
                <CheckIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
              <button
                class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                title="Cancel"
                @click="editingKey = null"
              >
                <XMarkIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
            </template>
            <template v-else>
              <span class="flex-1 text-sm text-fg-primary font-mono truncate">{{ paymentModalityFor(name) }}</span>
              <button
                v-if="supportedModalitiesFor(name).length > 1"
                class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                title="Edit"
                @click="editingKey = `provider.${name}.paymentModality`; editValue = paymentModalityFor(name)"
              >
                <PencilIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
              <InfoTip
                v-else
                label="Billing modality is fixed"
                content-class="w-56"
                trigger-class="p-1"
                align="end"
              >
                <template #icon>
                  <LockClosedIcon
                    class="w-3.5 h-3.5"
                    aria-hidden="true"
                  />
                </template>
                {{ providerLabel(name) }} only supports {{ paymentModalityFor(name) }} billing.
              </InfoTip>
            </template>
          </div>
          <!-- JCLAW-280: subscriptionMonthlyUsd — only when the selected modality is
                 SUBSCRIPTION. Pro-rated into the Chat Cost dashboard's subscription
                 subsection by (window_days / 30). -->
          <div
            v-if="paymentModalityFor(name) === 'SUBSCRIPTION' && supportedModalitiesFor(name).includes('SUBSCRIPTION')"
            class="px-4 py-2 flex max-sm:flex-wrap items-center gap-3"
          >
            <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5">
              subscriptionMonthlyUsd
              <InfoTip
                label="About subscriptionMonthlyUsd"
                content-class="w-60 font-mono"
              >
                Monthly USD you pay {{ providerLabel(name) }}. The Chat Cost dashboard pro-rates this to the selected time window (<code class="font-mono">monthly × window_days / 30</code>).
              </InfoTip>
            </span>
            <template v-if="editingKey === `provider.${name}.subscriptionMonthlyUsd`">
              <span class="text-sm text-fg-muted">$</span>
              <input
                v-model="editValue"
                type="number"
                step="0.01"
                min="0"
                :aria-label="`Edit monthly subscription price for ${name}`"
                class="flex-1 min-w-0 px-2 py-1 bg-muted border border-input text-sm text-fg-strong focus:outline-hidden"
              >
              <button
                class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
                title="Save"
                @click="updateEntry(`provider.${name}.subscriptionMonthlyUsd`)"
              >
                <CheckIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
              <button
                class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                title="Cancel"
                @click="editingKey = null"
              >
                <XMarkIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
            </template>
            <template v-else>
              <span class="flex-1 text-sm text-fg-primary font-mono truncate">${{ Number(subscriptionMonthlyFor(name)).toFixed(2) }}/mo</span>
              <button
                class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                title="Edit"
                @click="editingKey = `provider.${name}.subscriptionMonthlyUsd`; editValue = String(subscriptionMonthlyFor(name))"
              >
                <PencilIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
            </template>
          </div>
          <div
            v-if="paymentModalityFor(name) === 'SUBSCRIPTION' && supportedModalitiesFor(name).includes('SUBSCRIPTION')"
            class="px-4 py-2 flex max-sm:flex-wrap items-center gap-3"
            :data-testid="`subscription-started-at-${name}`"
          >
            <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5">
              subscriptionStartedAt
              <InfoTip
                label="About subscriptionStartedAt"
                content-class="w-64"
              >
                The day your {{ providerLabel(name) }} subscription began. Chat Cost counts every window's fee from it at
                the earliest (or from the last Chat Cost reset, if later), so All time's fee is
                <code class="font-mono">monthly × days since it / 30</code> and its money's-worth verdict weighs what you
                have paid. Left empty, All time counts from the first {{ providerLabel(name) }} turn. A date after today or
                before 2020 is refused.
              </InfoTip>
            </span>
            <template v-if="editingKey === startedAtKey(name)">
              <input
                v-model="editValue"
                type="date"
                :min="START_DATE_FLOOR"
                :max="todayIso"
                :aria-label="`Edit subscription start date for ${name}`"
                :aria-invalid="editError ? 'true' : undefined"
                :aria-describedby="editError ? `provider-edit-error-${name}` : undefined"
                class="flex-1 min-w-0 px-2 py-1 bg-muted border text-sm text-fg-strong focus:outline-hidden"
                :class="editError ? 'border-danger' : 'border-input'"
                :data-testid="`subscription-started-at-input-${name}`"
              >
              <button
                class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
                title="Save"
                aria-label="Save"
                @click="saveStartedAt(name)"
              >
                <CheckIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
              <button
                class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                title="Cancel"
                aria-label="Cancel"
                @click="editingKey = null"
              >
                <XMarkIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
              <button
                v-if="subscriptionStartedAtFor(name)"
                class="p-1 text-fg-muted hover:text-red-600 dark:hover:text-red-400 transition-colors"
                title="Remove the start date"
                aria-label="Remove subscriptionStartedAt"
                :data-testid="`subscription-started-at-remove-${name}`"
                @click="removeStartedAt(name)"
              >
                <TrashIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
            </template>
            <template v-else>
              <span
                class="flex-1 text-sm text-fg-primary font-mono truncate"
                :data-testid="`subscription-started-at-value-${name}`"
              >
                <template v-if="subscriptionStartedAtFor(name)">
                  {{ subscriptionStartedAtFor(name) }} <span class="text-fg-muted">· {{ daysAgo(subscriptionStartedAtFor(name)!) }}</span>
                </template>
                <template v-else>(not set)</template>
              </span>
              <button
                class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                title="Edit"
                aria-label="Edit subscriptionStartedAt"
                @click="openStartedAtEditor(name)"
              >
                <PencilIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
            </template>
          </div>
          <!-- keepAlive — local Ollama daemons only (see KEEP_ALIVE_PROVIDERS) -->
          <div
            v-if="KEEP_ALIVE_PROVIDERS.has(name)"
            class="px-4 py-2 flex max-sm:flex-wrap items-center gap-3"
          >
            <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5">
              keepAlive
              <InfoTip
                label="About keepAlive"
                content-class="w-56 font-mono"
              >
                How long the model stays loaded between requests. Use <code class="font-mono text-fg-primary">5m</code> for 5 minutes, <code class="font-mono text-fg-primary">-1</code> to keep forever. Longer values hold GPU memory per model.
              </InfoTip>
            </span>
            <template v-if="editingKey === keepAliveKey(name)">
              <input
                v-model="editValue"
                :aria-label="`Edit value for ${keepAliveKey(name)}`"
                class="flex-1 min-w-0 px-2 py-1 bg-muted border border-input text-sm text-fg-strong focus:outline-hidden"
              >
              <button
                class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
                title="Save"
                @click="updateEntry(keepAliveKey(name))"
              >
                <CheckIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
              <button
                class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                title="Cancel"
                @click="editingKey = null"
              >
                <XMarkIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
            </template>
            <template v-else>
              <span class="flex-1 text-sm text-fg-primary font-mono truncate">{{ keepAliveFor(name) }}</span>
              <button
                class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                title="Edit"
                @click="editingKey = keepAliveKey(name); editValue = keepAliveFor(name)"
              >
                <PencilIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
            </template>
          </div>
          <!-- useNativeApi — every Ollama provider (JCLAW-1158) -->
          <div
            v-if="isOllama(name)"
            class="px-4 py-2 flex max-sm:flex-wrap items-center gap-3"
          >
            <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0 flex items-center gap-1.5">
              useNativeApi
              <InfoTip
                label="About useNativeApi"
                content-class="w-64 font-mono"
              >
                Send chat requests to Ollama's native <code class="font-mono text-fg-primary">/api/chat</code> instead of the OpenAI-compatible endpoint. Adds the daemon's own timings (loading the model, reading the prompt, writing the reply) to each message's usage popover and to Chat Performance. A local daemon reports all of them; Ollama Cloud reports the model time only.
              </InfoTip>
            </span>
            <button
              role="switch"
              :aria-checked="usesNativeApi(name)"
              :aria-label="`${name} native API`"
              :title="usesNativeApi(name)
                ? 'Send chat requests to the OpenAI-compatible endpoint'
                : 'Send chat requests to the native /api/chat endpoint'"
              :class="usesNativeApi(name) ? 'bg-emerald-600 hover:bg-emerald-700 dark:hover:bg-emerald-600' : 'bg-muted hover:bg-muted ring-1 ring-inset ring-input dark:ring-0'"
              class="relative w-9 h-5 shrink-0 rounded-full transition-colors"
              @click="toggleNativeApi(name)"
            >
              <span
                :class="usesNativeApi(name) ? 'translate-x-4' : 'translate-x-0.5'"
                class="block w-4 h-4 bg-white rounded-full transition-transform"
              />
            </button>
            <span class="text-sm text-fg-primary font-mono">{{ usesNativeApi(name) ? 'true' : 'false' }}</span>
          </div>
          <ApiErrorAlert
            v-if="editingKey?.startsWith(`provider.${name}.`)"
            :id="`provider-edit-error-${name}`"
            :error="editError"
            class="px-4 py-2.5"
          />
          <ApiErrorAlert
            v-if="providerError?.provider === name"
            :error="providerError.error"
            class="px-4 py-2.5"
          />
          <ul
            v-if="modelRefusal?.provider === name"
            class="px-4 pb-2.5 text-xs text-danger bg-surface-elevated list-disc list-inside"
            data-testid="model-references"
          >
            <li
              v-for="r in modelRefusal.references"
              :key="`${r.kind}:${r.id}:${r.field ?? ''}`"
            >
              {{ describeReference(r) }}
            </li>
          </ul>
          <!-- Models row -->
          <div class="px-4 py-2 flex max-sm:flex-wrap items-center gap-3">
            <span class="text-xs font-mono text-fg-muted w-48 max-sm:w-full shrink-0">models</span>
            <span class="flex-1 text-sm text-fg-primary">{{ getProviderModels(name).length }} model{{ getProviderModels(name).length !== 1 ? 's' : '' }}</span>
            <button
              :disabled="discoveryLoading && discoveryProvider === name"
              class="p-1 text-fg-muted hover:text-blue-700 dark:hover:text-blue-400 disabled:animate-spin transition-colors"
              title="Discover models from provider"
              @click="startDiscovery(name)"
            >
              <ArrowPathIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              :title="expandedModelsProvider === name ? 'Close models' : 'Manage models'"
              @click="toggleModelsPanel(name)"
            >
              <ChevronUpIcon
                v-if="expandedModelsProvider === name"
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
              <Cog6ToothIcon
                v-else
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </div>
          <OllamaCloudQuota
            v-if="showsCloudUsage(name)"
            :provider="name"
          />
          <OllamaCloudUsage v-if="showsCloudUsage(name)" />
        </div>

        <!-- Expanded model management panel -->
        <div
          v-if="expandedModelsProvider === name"
          class="border-t border-input"
        >
          <div class="divide-y divide-border">
            <div
              v-for="model in getProviderModels(name)"
              :key="model.id"
              class="px-4 py-2.5"
            >
              <!-- Editing a model -->
              <template v-if="editingModelId === model.id">
                <div class="grid grid-cols-2 gap-2 mb-2">
                  <label
                    :for="`model-id-${name}`"
                    class="block"
                  >
                    <span class="block text-xs text-fg-muted mb-0.5">ID</span>
                    <input
                      :id="`model-id-${name}`"
                      v-model="modelForm.id"
                      readonly
                      title="A model's id cannot change: delete the model and add it under the new id"
                      class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                    >
                  </label>
                  <label
                    :for="`model-name-${name}`"
                    class="block"
                  >
                    <span class="block text-xs text-fg-muted mb-0.5">Display Name</span>
                    <input
                      :id="`model-name-${name}`"
                      v-model="modelForm.name"
                      class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong focus:outline-hidden"
                    >
                  </label>
                  <label
                    :for="`model-ctx-${name}`"
                    class="block"
                  >
                    <span class="block text-xs text-fg-muted mb-0.5">Context Window</span>
                    <input
                      :id="`model-ctx-${name}`"
                      v-model.number="modelForm.contextWindow"
                      type="number"
                      class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                    >
                    <span
                      v-if="!modelForm.contextWindow || modelForm.contextWindow <= 0"
                      class="block text-xs text-warning mt-0.5"
                    >Unknown — set from provider docs. Compaction and /usage depend on this.</span>
                  </label>
                  <label
                    :for="`model-maxtok-${name}`"
                    class="block"
                  >
                    <span class="block text-xs text-fg-muted mb-0.5">Max Tokens</span>
                    <input
                      :id="`model-maxtok-${name}`"
                      v-model.number="modelForm.maxTokens"
                      type="number"
                      class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                    >
                  </label>
                  <label
                    :for="`model-price-in-${name}`"
                    class="block"
                  >
                    <span class="block text-xs text-fg-muted mb-0.5">Input $/M tokens</span>
                    <input
                      :id="`model-price-in-${name}`"
                      v-model.number="modelForm.promptPrice"
                      type="number"
                      step="0.01"
                      class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                    >
                  </label>
                  <label
                    :for="`model-price-out-${name}`"
                    class="block"
                  >
                    <span class="block text-xs text-fg-muted mb-0.5">Output $/M tokens</span>
                    <input
                      :id="`model-price-out-${name}`"
                      v-model.number="modelForm.completionPrice"
                      type="number"
                      step="0.01"
                      class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                    >
                  </label>
                  <label
                    :for="`model-cache-read-${name}`"
                    class="block"
                    title="Anthropic: ~0.1× input. OpenAI: ~0.5× input. Leave -1 to auto-default."
                  >
                    <span class="block text-xs text-fg-muted mb-0.5">Cache read $/M</span>
                    <input
                      :id="`model-cache-read-${name}`"
                      v-model.number="modelForm.cachedReadPrice"
                      type="number"
                      step="0.01"
                      class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                    >
                  </label>
                  <label
                    :for="`model-cache-write-${name}`"
                    class="block"
                    title="Anthropic 5-min TTL: ~1.25× input. OpenAI: n/a. Leave -1 to auto-default."
                  >
                    <span class="block text-xs text-fg-muted mb-0.5">Cache write $/M</span>
                    <input
                      :id="`model-cache-write-${name}`"
                      v-model.number="modelForm.cacheWritePrice"
                      type="number"
                      step="0.01"
                      class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                    >
                  </label>
                </div>
                <p
                  v-if="priceRefreshEnabled"
                  data-testid="entered-prices"
                  class="text-xs text-fg-muted"
                >
                  <template v-if="enteredPrices(name)">
                    The nightly price refresh keeps {{ enteredPrices(name) }} and updates the others. Clear a price
                    to let the refresh update it.
                  </template>
                  <template v-else>
                    The nightly price refresh keeps these prices current. A price you change here is kept as you enter it.
                  </template>
                </p>
                <div class="flex items-center justify-between">
                  <div class="flex items-center gap-3 flex-wrap">
                    <label
                      :for="`model-thinking-${name}`"
                      class="flex items-center gap-1.5 text-xs text-fg-muted"
                    >
                      <input
                        :id="`model-thinking-${name}`"
                        v-model="modelForm.supportsThinking"
                        type="checkbox"
                        class="accent-white"
                      > Supports Thinking
                    </label>
                    <label
                      v-if="modelForm.supportsThinking"
                      :for="`model-always-thinks-${name}`"
                      class="flex items-center gap-1.5 text-xs text-fg-muted"
                      title="Pure reasoning models (o1, o3, DeepSeek-R1, QwQ) that always think regardless of the off toggle"
                    >
                      <input
                        :id="`model-always-thinks-${name}`"
                        v-model="modelForm.alwaysThinks"
                        type="checkbox"
                        class="accent-white"
                      > Always Thinks
                    </label>
                    <label
                      v-if="modelForm.supportsThinking"
                      :for="`model-thinking-levels-${name}`"
                      class="flex items-center gap-1.5 text-xs text-fg-muted"
                      title="Reasoning-effort rungs this model accepts, lowest first (GLM-5.3: low, high, max — no medium). Blank uses the low/medium/high default. The first rung is what an always-thinking model uses when no level is picked."
                    >
                      Levels
                      <input
                        :id="`model-thinking-levels-${name}`"
                        v-model="modelForm.thinkingLevels"
                        placeholder="low, high, max"
                        class="w-32 px-2 py-0.5 bg-muted border border-input text-xs text-fg-strong focus:outline-hidden"
                      >
                    </label>
                    <label
                      :for="`model-vision-${name}`"
                      class="flex items-center gap-1.5 text-xs text-fg-muted"
                    >
                      <input
                        :id="`model-vision-${name}`"
                        v-model="modelForm.supportsVision"
                        type="checkbox"
                        class="accent-white"
                      > Supports Vision
                    </label>
                    <label
                      :for="`model-audio-${name}`"
                      class="flex items-center gap-1.5 text-xs text-fg-muted"
                    >
                      <input
                        :id="`model-audio-${name}`"
                        v-model="modelForm.supportsAudio"
                        type="checkbox"
                        class="accent-white"
                      > Supports Audio
                    </label>
                    <label
                      :for="`model-video-${name}`"
                      class="flex items-center gap-1.5 text-xs text-fg-muted"
                    >
                      <input
                        :id="`model-video-${name}`"
                        v-model="modelForm.supportsVideo"
                        type="checkbox"
                        class="accent-white"
                      > Supports Video
                    </label>
                    <label
                      :for="`model-tools-${name}`"
                      class="flex items-center gap-1.5 text-xs text-fg-muted"
                    >
                      <input
                        :id="`model-tools-${name}`"
                        v-model="modelForm.supportsTools"
                        type="checkbox"
                        class="accent-white"
                      > Can call tools
                    </label>
                  </div>
                  <div class="flex items-center gap-1">
                    <button
                      class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 transition-colors"
                      title="Save"
                      @click="saveEditedModel(name)"
                    >
                      <CheckIcon
                        class="w-3.5 h-3.5"
                        aria-hidden="true"
                      />
                    </button>
                    <button
                      class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                      title="Cancel"
                      @click="cancelEditModel"
                    >
                      <XMarkIcon
                        class="w-3.5 h-3.5"
                        aria-hidden="true"
                      />
                    </button>
                    <button
                      class="p-1 text-fg-muted hover:text-red-700 dark:hover:text-red-400 transition-colors"
                      title="Delete model"
                      @click="deleteModel(name, model.id)"
                    >
                      <TrashIcon
                        class="w-3.5 h-3.5"
                        aria-hidden="true"
                      />
                    </button>
                  </div>
                </div>
              </template>
              <!-- Display a model -->
              <template v-else>
                <div class="flex items-center justify-between">
                  <div class="flex items-center gap-2">
                    <span
                      v-if="getModelRank(name, model.id)"
                      class="shrink-0 text-xs font-bold px-1.5 py-0.5 rounded"
                      :class="getModelRank(name, model.id)! <= 3 ? 'text-amber-700 dark:text-amber-400 bg-amber-400/10 border border-amber-400/30' : 'text-fg-muted bg-muted border border-input'"
                      :title="`#${getModelRank(name, model.id)} on provider leaderboard`"
                    >
                      #{{ getModelRank(name, model.id) }}
                    </span>
                    <div>
                      <span class="text-sm text-fg-strong font-mono">{{ model.id }}</span>
                      <span
                        v-if="model.name"
                        class="ml-2 text-xs text-fg-muted"
                      >{{ model.name }}</span>
                      <!-- Rendered from the shared component rather than repeated
                         here: this list previously carried its own copy of the
                         pill markup and silently missed the tools capability
                         when it was added (JCLAW-1075). readonly because there
                         is no thinking mode to toggle in a provider listing. -->
                      <ModelCapabilityPills
                        :model="model"
                        readonly
                        class="ml-2 inline-flex align-middle"
                      />
                    </div>
                  </div>
                  <div class="flex items-center gap-2">
                    <span
                      v-if="(model.promptPrice ?? 0) > 0"
                      class="text-xs text-amber-700 dark:text-amber-400 font-mono"
                      :title="`Input: $${model.promptPrice}/M tokens, Output: $${model.completionPrice}/M tokens`"
                    >
                      ${{ (model.promptPrice ?? 0) < 1 ? (model.promptPrice ?? 0).toFixed(2) : (model.promptPrice ?? 0).toFixed(0) }}/M
                    </span>
                    <span class="text-xs text-fg-muted font-mono">{{ ((model.contextWindow ?? 0) / 1024).toFixed(0) }}K ctx</span>
                    <span class="text-xs text-fg-muted font-mono">{{ ((model.maxTokens ?? 0) / 1024).toFixed(0) }}K out</span>
                    <button
                      class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                      title="Edit model"
                      @click="startEditModel(name, model.id)"
                    >
                      <PencilIcon
                        class="w-3.5 h-3.5"
                        aria-hidden="true"
                      />
                    </button>
                  </div>
                </div>
              </template>
            </div>
          </div>

          <!-- Add model form -->
          <div class="px-4 py-2.5 border-t border-border">
            <template v-if="addingModel">
              <div class="grid grid-cols-2 gap-2 mb-2">
                <label
                  :for="`addmodel-id-${name}`"
                  class="block"
                >
                  <span class="block text-xs text-fg-muted mb-0.5">ID</span>
                  <input
                    :id="`addmodel-id-${name}`"
                    v-model="modelForm.id"
                    placeholder="model-id"
                    class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                  >
                </label>
                <label
                  :for="`addmodel-name-${name}`"
                  class="block"
                >
                  <span class="block text-xs text-fg-muted mb-0.5">Display Name</span>
                  <input
                    :id="`addmodel-name-${name}`"
                    v-model="modelForm.name"
                    placeholder="Model Name"
                    class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong focus:outline-hidden"
                  >
                </label>
                <label
                  :for="`addmodel-ctx-${name}`"
                  class="block"
                >
                  <span class="block text-xs text-fg-muted mb-0.5">Context Window</span>
                  <input
                    :id="`addmodel-ctx-${name}`"
                    v-model.number="modelForm.contextWindow"
                    type="number"
                    class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                  >
                  <span
                    v-if="!modelForm.contextWindow || modelForm.contextWindow <= 0"
                    class="block text-xs text-warning mt-0.5"
                  >Unknown — set from provider docs. Compaction and /usage depend on this.</span>
                </label>
                <label
                  :for="`addmodel-maxtok-${name}`"
                  class="block"
                >
                  <span class="block text-xs text-fg-muted mb-0.5">Max Tokens</span>
                  <input
                    :id="`addmodel-maxtok-${name}`"
                    v-model.number="modelForm.maxTokens"
                    type="number"
                    class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                  >
                </label>
                <label
                  :for="`addmodel-price-in-${name}`"
                  class="block"
                >
                  <span class="block text-xs text-fg-muted mb-0.5">Input $/M tokens</span>
                  <input
                    :id="`addmodel-price-in-${name}`"
                    v-model.number="modelForm.promptPrice"
                    type="number"
                    step="0.01"
                    class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                  >
                </label>
                <label
                  :for="`addmodel-price-out-${name}`"
                  class="block"
                >
                  <span class="block text-xs text-fg-muted mb-0.5">Output $/M tokens</span>
                  <input
                    :id="`addmodel-price-out-${name}`"
                    v-model.number="modelForm.completionPrice"
                    type="number"
                    step="0.01"
                    class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                  >
                </label>
                <label
                  :for="`addmodel-cache-read-${name}`"
                  class="block"
                  title="Anthropic: ~0.1× input. OpenAI: ~0.5× input. Leave -1 to auto-default."
                >
                  <span class="block text-xs text-fg-muted mb-0.5">Cache read $/M</span>
                  <input
                    :id="`addmodel-cache-read-${name}`"
                    v-model.number="modelForm.cachedReadPrice"
                    type="number"
                    step="0.01"
                    class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                  >
                </label>
                <label
                  :for="`addmodel-cache-write-${name}`"
                  class="block"
                  title="Anthropic 5-min TTL: ~1.25× input. OpenAI: n/a. Leave -1 to auto-default."
                >
                  <span class="block text-xs text-fg-muted mb-0.5">Cache write $/M</span>
                  <input
                    :id="`addmodel-cache-write-${name}`"
                    v-model.number="modelForm.cacheWritePrice"
                    type="number"
                    step="0.01"
                    class="w-full px-2 py-1 bg-muted border border-input text-xs text-fg-strong font-mono focus:outline-hidden"
                  >
                </label>
              </div>
              <div class="flex items-center justify-between">
                <div class="flex items-center gap-3 flex-wrap">
                  <label
                    :for="`addmodel-thinking-${name}`"
                    class="flex items-center gap-1.5 text-xs text-fg-muted"
                  >
                    <input
                      :id="`addmodel-thinking-${name}`"
                      v-model="modelForm.supportsThinking"
                      type="checkbox"
                      class="accent-white"
                    > Supports Thinking
                  </label>
                  <label
                    v-if="modelForm.supportsThinking"
                    :for="`addmodel-always-thinks-${name}`"
                    class="flex items-center gap-1.5 text-xs text-fg-muted"
                    title="Pure reasoning models (o1, o3, DeepSeek-R1, QwQ) that always think regardless of the off toggle"
                  >
                    <input
                      :id="`addmodel-always-thinks-${name}`"
                      v-model="modelForm.alwaysThinks"
                      type="checkbox"
                      class="accent-white"
                    > Always Thinks
                  </label>
                  <label
                    v-if="modelForm.supportsThinking"
                    :for="`addmodel-thinking-levels-${name}`"
                    class="flex items-center gap-1.5 text-xs text-fg-muted"
                    title="Reasoning-effort rungs this model accepts, lowest first (GLM-5.3: low, high, max — no medium). Blank uses the low/medium/high default. The first rung is what an always-thinking model uses when no level is picked."
                  >
                    Levels
                    <input
                      :id="`addmodel-thinking-levels-${name}`"
                      v-model="modelForm.thinkingLevels"
                      placeholder="low, high, max"
                      class="w-32 px-2 py-0.5 bg-muted border border-input text-xs text-fg-strong focus:outline-hidden"
                    >
                  </label>
                  <label
                    :for="`addmodel-vision-${name}`"
                    class="flex items-center gap-1.5 text-xs text-fg-muted"
                  >
                    <input
                      :id="`addmodel-vision-${name}`"
                      v-model="modelForm.supportsVision"
                      type="checkbox"
                      class="accent-white"
                    > Supports Vision
                  </label>
                  <label
                    :for="`addmodel-audio-${name}`"
                    class="flex items-center gap-1.5 text-xs text-fg-muted"
                  >
                    <input
                      :id="`addmodel-audio-${name}`"
                      v-model="modelForm.supportsAudio"
                      type="checkbox"
                      class="accent-white"
                    > Supports Audio
                  </label>
                  <label
                    :for="`addmodel-video-${name}`"
                    class="flex items-center gap-1.5 text-xs text-fg-muted"
                  >
                    <input
                      :id="`addmodel-video-${name}`"
                      v-model="modelForm.supportsVideo"
                      type="checkbox"
                      class="accent-white"
                    > Supports Video
                  </label>
                  <label
                    :for="`addmodel-tools-${name}`"
                    class="flex items-center gap-1.5 text-xs text-fg-muted"
                  >
                    <input
                      :id="`addmodel-tools-${name}`"
                      v-model="modelForm.supportsTools"
                      type="checkbox"
                      class="accent-white"
                    > Can call tools
                  </label>
                </div>
                <div class="flex items-center gap-1">
                  <button
                    :disabled="!modelForm.id.trim()"
                    class="p-1 text-fg-muted hover:text-emerald-700 dark:hover:text-emerald-400 disabled:opacity-40 transition-colors"
                    title="Add model"
                    @click="saveNewModel(name)"
                  >
                    <CheckIcon
                      class="w-3.5 h-3.5"
                      aria-hidden="true"
                    />
                  </button>
                  <button
                    class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                    title="Cancel"
                    @click="addingModel = false"
                  >
                    <XMarkIcon
                      class="w-3.5 h-3.5"
                      aria-hidden="true"
                    />
                  </button>
                </div>
              </div>
            </template>
            <template v-else>
              <button
                class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
                title="Add model"
                @click="startAddModel"
              >
                <PlusIcon
                  class="w-3.5 h-3.5"
                  aria-hidden="true"
                />
              </button>
            </template>
          </div>

          <!-- No models -->
          <div
            v-if="!getProviderModels(name).length && !addingModel"
            class="px-4 py-4 text-xs text-fg-muted text-center"
          >
            No models configured
          </div>
        </div>

        <!-- Model discovery panel -->
        <div
          v-if="discoveryProvider === name"
          class="border-t border-blue-200 dark:border-blue-800/40 bg-blue-50 dark:bg-blue-950/20"
        >
          <div class="px-4 py-3 flex items-center justify-between border-b border-border">
            <div class="flex flex-col gap-0.5">
              <div class="flex items-center gap-2">
                <span class="text-xs font-medium text-blue-700 dark:text-blue-400">Discover Models</span>
                <span
                  v-if="!discoveryLoading && discoveredModels.length"
                  class="text-xs text-fg-muted"
                >
                  {{ discoveredModels.length }} available
                </span>
              </div>
              <!-- JCLAW-183: tell operators why a model they expected to see
                     might be missing. The backend filter drops embedding /
                     audio / image-generation models because binding a chat
                     agent to one would fail at the first chat call. -->
              <span class="text-xs text-fg-muted">
                Embedding-only and audio-only models are hidden; bind chat agents to chat-capable models.
              </span>
            </div>
            <button
              class="p-1 text-fg-muted hover:text-fg-strong transition-colors"
              title="Close"
              @click="closeDiscovery"
            >
              <XMarkIcon
                class="w-3.5 h-3.5"
                aria-hidden="true"
              />
            </button>
          </div>

          <!-- Loading -->
          <div
            v-if="discoveryLoading"
            class="px-4 py-6 text-center"
          >
            <span class="text-xs text-fg-muted animate-pulse">Fetching models from {{ name }}...</span>
          </div>

          <!-- Error -->
          <div
            v-else-if="discoveryError"
            class="px-4 py-4"
          >
            <!-- JCLAW-1137: discovery returns a model list and persists nothing, so repeating it is
                 safe. Offered only where it can help: a transport failure (no code), or a template
                 with a retry path — a refused base URL has none. -->
            <ApiErrorAlert
              :error="discoveryError"
              :headline="`Could not fetch models from ${name}.`"
              :retry="discoveryRetryable(discoveryError) ? () => startDiscovery(name) : undefined"
              :retrying="discoveryLoading"
            />
          </div>

          <!-- Results -->
          <template v-else-if="discoveredModels.length">
            <!-- Search + filters -->
            <div class="px-4 py-2 flex flex-wrap items-center gap-2 border-b border-border">
              <MagnifyingGlassIcon
                class="w-3.5 h-3.5 text-fg-muted shrink-0"
                aria-hidden="true"
              />
              <input
                v-model="discoverySearch"
                name="discovery-search"
                placeholder="Search models..."
                aria-label="Search discovered models"
                class="flex-1 min-w-0 px-2 py-1 bg-transparent text-xs text-fg-strong placeholder-fg-muted focus:outline-hidden"
              >
              <select
                v-model="discoveryFilterThinking"
                name="discovery-thinking-filter"
                aria-label="Filter by thinking support"
                class="bg-muted border border-input text-xs text-fg-muted px-1.5 py-0.5 focus:outline-hidden"
              >
                <option value="all">
                  Thinking: All
                </option>
                <option value="yes">
                  Thinking: Yes
                </option>
                <option value="no">
                  Thinking: No
                </option>
              </select>
              <select
                v-if="discoveryHasVision"
                v-model="discoveryFilterVision"
                name="discovery-vision-filter"
                aria-label="Filter by vision support"
                class="bg-muted border border-input text-xs text-fg-muted px-1.5 py-0.5 focus:outline-hidden"
              >
                <option value="all">
                  Vision: All
                </option>
                <option value="yes">
                  Vision: Yes
                </option>
                <option value="no">
                  Vision: No
                </option>
              </select>
              <select
                v-if="discoveryHasAudio"
                v-model="discoveryFilterAudio"
                name="discovery-audio-filter"
                aria-label="Filter by audio support"
                class="bg-muted border border-input text-xs text-fg-muted px-1.5 py-0.5 focus:outline-hidden"
              >
                <option value="all">
                  Audio: All
                </option>
                <option value="yes">
                  Audio: Yes
                </option>
                <option value="no">
                  Audio: No
                </option>
              </select>
              <select
                v-if="discoveryHasVideo"
                v-model="discoveryFilterVideo"
                name="discovery-video-filter"
                aria-label="Filter by video support"
                class="bg-muted border border-input text-xs text-fg-muted px-1.5 py-0.5 focus:outline-hidden"
              >
                <option value="all">
                  Video: All
                </option>
                <option value="yes">
                  Video: Yes
                </option>
                <option value="no">
                  Video: No
                </option>
              </select>
              <select
                v-if="discoveryHasToolIncapable"
                v-model="discoveryFilterTools"
                name="discovery-tools-filter"
                aria-label="Filter by tool-calling support"
                class="bg-muted border border-input text-xs text-fg-muted px-1.5 py-0.5 focus:outline-hidden"
              >
                <option value="all">
                  Tools: All
                </option>
                <option value="yes">
                  Tools: Yes
                </option>
                <option value="no">
                  Tools: No
                </option>
              </select>
              <select
                v-if="discoveryHasFreeModels"
                v-model="discoveryFilterCost"
                name="discovery-cost-filter"
                aria-label="Filter by cost"
                class="bg-muted border border-input text-xs text-fg-muted px-1.5 py-0.5 focus:outline-hidden"
              >
                <option value="all">
                  Cost: All
                </option>
                <option value="free">
                  Free
                </option>
                <option value="paid">
                  Paid
                </option>
              </select>
              <select
                v-if="discoveryHasRankings"
                v-model="discoveryFilterPopular"
                name="discovery-rank-filter"
                aria-label="Filter by leaderboard rank"
                class="bg-muted border border-input text-xs text-fg-muted px-1.5 py-0.5 focus:outline-hidden"
              >
                <option value="all">
                  Rank: All
                </option>
                <option value="top10">
                  Top 10
                </option>
                <option value="top25">
                  Top 25
                </option>
                <option value="ranked">
                  All Ranked
                </option>
              </select>
              <span class="text-xs text-fg-muted shrink-0">{{ filteredDiscoveredModels.length }}</span>
              <button
                class="text-xs text-fg-muted hover:text-fg-strong transition-colors shrink-0"
                @click="selectAllDiscovered"
              >
                {{ discoverySelected.size === filteredDiscoveredModels.length ? 'None' : 'All' }}
              </button>
            </div>

            <!-- Model list -->
            <div class="max-h-72 overflow-y-auto divide-y divide-border">
              <button
                v-for="model in filteredDiscoveredModels"
                :key="model.id"
                type="button"
                :class="discoverySelected.has(model.id) ? 'bg-blue-100/30 dark:bg-blue-900/10' : ''"
                class="w-full text-left px-4 py-1.5 flex items-center gap-3 hover:bg-muted cursor-pointer transition-colors bg-transparent border-0"
                @click="toggleDiscoverySelect(model.id)"
              >
                <span
                  class="shrink-0 w-3.5 h-3.5 border border-input flex items-center justify-center text-xs"
                  :class="discoverySelected.has(model.id) ? 'bg-blue-500 border-blue-500 text-white' : ''"
                >
                  <span v-if="discoverySelected.has(model.id)">&#10003;</span>
                </span>
                <span
                  v-if="model.leaderboardRank"
                  class="shrink-0 text-xs font-bold px-1.5 py-0.5 rounded"
                  :class="model.leaderboardRank <= 3 ? 'text-amber-800 dark:text-amber-400 bg-amber-400/10 border border-amber-400/30' : 'text-fg-muted bg-muted border border-input'"
                  :title="`#${model.leaderboardRank} on provider leaderboard`"
                >
                  #{{ model.leaderboardRank }}
                </span>
                <div class="flex-1 min-w-0">
                  <span class="text-xs text-fg-strong font-mono truncate block">{{ model.id }}</span>
                  <span
                    v-if="model.name && model.name !== model.id"
                    class="text-xs text-fg-muted"
                  >{{ model.name }}</span>
                </div>
                <div class="flex items-center gap-2 shrink-0">
                  <span
                    v-if="model.isFree"
                    class="text-xs text-green-800 dark:text-green-400 border border-green-400/30 px-1"
                  >free</span>
                  <span
                    v-else-if="(model.promptPrice ?? -1) >= 0"
                    class="text-xs text-fg-muted font-mono"
                    :title="`$${(model.promptPrice ?? 0).toFixed(2)}/M in, $${(model.completionPrice ?? 0).toFixed(2)}/M out`"
                  >
                    ${{ (model.promptPrice ?? 0) < 1 ? (model.promptPrice ?? 0).toFixed(2) : (model.promptPrice ?? 0).toFixed(0) }}/M
                  </span>
                  <span
                    v-if="model.alwaysThinks && addedAsThinking(model)"
                    class="inline-flex items-center gap-0.5 text-xs text-emerald-800 dark:text-emerald-300 border border-emerald-500/60 bg-emerald-500/15 px-1"
                    :title="model.alwaysThinksDetectedFromProvider
                      ? 'Pure reasoning model (provider-confirmed) — thinking is always on'
                      : 'Pure reasoning model (id-pattern match) — thinking is always on'"
                  >thinking<LockClosedIcon
                    class="w-2 h-2"
                    aria-hidden="true"
                  /></span>
                  <span
                    v-else-if="model.supportsThinking && model.thinkingDetectedFromProvider"
                    class="text-xs text-emerald-800 dark:text-emerald-400 border border-emerald-400/30 px-1"
                    title="Thinking support confirmed by provider"
                  >thinking</span>
                  <span
                    v-else-if="model.supportsThinking"
                    class="text-xs text-fg-muted border border-input px-1"
                    title="Thinking support guessed from model name (not confirmed by provider)"
                  >thinking?</span>
                  <span
                    v-if="model.supportsVision && model.visionDetectedFromProvider"
                    class="text-xs text-sky-700 dark:text-sky-400 border border-sky-400/30 px-1"
                    title="Vision support confirmed by provider"
                  >vision</span>
                  <span
                    v-else-if="model.supportsVision"
                    class="text-xs text-fg-muted border border-input px-1"
                    title="Vision support guessed from model name (not confirmed by provider)"
                  >vision?</span>
                  <span
                    v-if="model.supportsAudio && model.audioDetectedFromProvider"
                    class="text-xs text-amber-800 dark:text-amber-400 border border-amber-400/30 px-1"
                    title="Audio support confirmed by provider"
                  >audio</span>
                  <span
                    v-else-if="model.supportsAudio"
                    class="text-xs text-fg-muted border border-input px-1"
                    title="Audio support guessed from model name (not confirmed by provider)"
                  >audio?</span>
                  <span
                    v-if="model.supportsVideo && model.videoDetectedFromProvider"
                    class="text-xs text-purple-700 dark:text-purple-400 border border-purple-400/30 px-1"
                    title="Video support confirmed by provider"
                  >video</span>
                  <span
                    v-else-if="model.supportsVideo"
                    class="text-xs text-fg-muted border border-input px-1"
                    title="Video support guessed from model name (not confirmed by provider)"
                  >video?</span>
                  <!-- No guessed variant: unknown tool support reads as supported,
                     so only a provider-confirmed negative is ever shown. -->
                  <span
                    v-if="isDeclaredToolIncapable(model)"
                    class="text-xs text-orange-800 dark:text-orange-400 border border-orange-400/30 px-1"
                    title="This model cannot call tools — an agent's tools and skills are unavailable with it"
                  >no tools</span>
                  <span
                    v-if="model.contextWindow"
                    class="text-xs text-fg-muted font-mono"
                  >{{ (model.contextWindow / 1024).toFixed(0) }}K</span>
                </div>
              </button>
            </div>

            <!-- Add selected -->
            <div class="px-4 py-2.5 border-t border-border flex items-center justify-between">
              <span class="text-xs text-fg-muted">{{ discoverySelected.size }} selected</span>
              <button
                :disabled="discoverySelected.size === 0"
                class="px-3 py-1 bg-blue-600 text-white text-xs font-medium hover:bg-blue-700 disabled:opacity-40 transition-colors"
                @click="addDiscoveredModels"
              >
                Add Selected
              </button>
            </div>
          </template>

          <!-- Empty results -->
          <div
            v-else-if="!discoveryLoading"
            class="px-4 py-6 text-center"
          >
            <span class="text-xs text-fg-muted">All available models are already configured</span>
          </div>
        </div>
      </div>
    </template>

    <details
      class="bg-surface-elevated border border-border"
      data-testid="llm-breaker-settings"
    >
      <summary class="px-4 py-2.5 text-sm font-medium text-fg-strong cursor-pointer">
        Circuit breaker tuning
      </summary>
      <p class="px-4 pb-2.5 text-xs text-fg-muted">
        When a provider keeps failing, its breaker opens and calls to it fail at once instead of
        spending another retry loop. Saving re-tunes every provider breaker that is currently
        closed; an open or recovering breaker, including one you isolated, keeps its
        state and its old tuning until JClaw restarts. Stream budgets apply from the next stream.
      </p>
      <div class="border-t border-border divide-y divide-border">
        <SettingsConfigField
          config-key="llm.breaker.failure-rate"
          label="failure-rate"
          kind="number"
          fallback="50"
          :min="1"
          :max="100"
          tip="Percent of recent calls that must fail to open the breaker. 1 to 100."
        />
        <SettingsConfigField
          config-key="llm.breaker.window"
          label="window"
          kind="number"
          fallback="10"
          :min="1"
          :max="10000"
          tip="How many recent calls the failure and slow-call rates are computed over. 1 to 10,000, and not below min-calls."
        />
        <SettingsConfigField
          config-key="llm.breaker.min-calls"
          label="min-calls"
          kind="number"
          fallback="3"
          :min="1"
          tip="Calls needed in the window before a rate is judged at all. 1 up to the window."
        />
        <SettingsConfigField
          config-key="llm.breaker.consecutive-failures"
          label="consecutive-failures"
          kind="number"
          fallback="3"
          :min="0"
          tip="Failures in a row that open the breaker whatever the rate. 0 turns this rule off."
        />
        <SettingsConfigField
          config-key="llm.breaker.wait-seconds"
          label="wait-seconds"
          kind="number"
          fallback="60"
          :min="0"
          tip="Seconds the breaker stays open before letting probe calls through."
        />
        <SettingsConfigField
          config-key="llm.breaker.half-open-probes"
          label="half-open-probes"
          kind="number"
          fallback="3"
          :min="1"
          tip="Probe calls that must all succeed to close the breaker again. Minimum 1."
        />
        <SettingsConfigField
          config-key="llm.breaker.stall-seconds"
          label="stall-seconds"
          kind="number"
          fallback="30"
          :min="0"
          tip="A gap between stream chunks longer than this marks the call as slow, which counts toward opening the breaker. 0 turns slow-call detection off."
        />
        <SettingsConfigField
          config-key="llm.breaker.slow-rate"
          label="slow-rate"
          kind="number"
          fallback="50"
          :min="0"
          :max="100"
          tip="Percent of recent calls that must be slow to open the breaker. 0 turns slow-call detection off."
        />
        <SettingsConfigField
          config-key="llm.breaker.stall-abort-seconds"
          label="stall-abort-seconds"
          kind="number"
          fallback="300"
          :min="0"
          tip="A stream silent this long mid-answer is ended and its turn released. 0 never ends one."
        />
        <SettingsConfigField
          config-key="llm.breaker.first-chunk-seconds"
          label="first-chunk-seconds"
          kind="number"
          fallback="600"
          :min="0"
          tip="A stream that sends nothing this long after dispatch is abandoned and counted as a failure. The web chat's inactivity timeout follows it. 0 never abandons one."
        />
      </div>
    </details>
  </div>
</template>
