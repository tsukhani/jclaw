<script setup lang="ts">
import {
  ExclamationTriangleIcon,
  PencilIcon,
  QrCodeIcon,
  TrashIcon,
} from '@heroicons/vue/24/outline'
// Privacy: the QR is rendered locally with the qrcode lib. The raw pairing
// string is NEVER sent to any third-party/external QR service or URL.
import QRCode from 'qrcode'
import { FocusScope } from 'reka-ui'
import type { Agent, ApiErrorDetails, WhatsAppBindingSummary, WhatsAppSubscriptionState, WhatsAppUsageState } from '~/types/api'

const [{ data: bindings, refresh }, { data: agents }] = await Promise.all([
  useFetch<WhatsAppBindingSummary[]>('/api/channels/whatsapp/bindings'),
  useFetch<Agent[]>('/api/agents'),
])

const enabledAgents = computed(() => (agents.value ?? []).filter(a => a.enabled))

/**
 * Agents still selectable for a new or edited binding. Agent memory is scoped
 * per agent, so any agent already bound to another WhatsApp binding is hidden to
 * prevent accidentally sharing memories across two WhatsApp numbers. When editing
 * an existing binding, that binding's current agent stays selectable.
 */
const availableAgents = computed(() => {
  const taken = new Set<number>()
  for (const b of bindings.value ?? []) {
    if (b.agentId == null) continue
    if (editing.value && b.id === editing.value.id) continue
    taken.add(b.agentId)
  }
  return enabledAgents.value.filter(a => !taken.has(a.id))
})

const { mutate, loading: saving, errorDetails: saveError } = useApiMutation()
// The card switch and delete: kept apart from the form's mutation so its error is not shown twice.
const { mutate: mutateBinding, errorDetails: bindingError } = useApiMutation()
const { mutate: mutatePairing, errorDetails: pairingError } = useApiMutation()
const { confirm } = useConfirm()

const creating = ref(false)
const editing = ref<WhatsAppBindingSummary | null>(null)

interface BindingForm {
  // CLOUD_API (official Cloud API) or WHATSAPP_WEB (unofficial QR-paired Cobalt).
  transport: string
  // Cloud-API credentials. phoneNumberId is an identifier (always editable);
  // the rest are secrets — required on create, blank-to-keep on edit.
  phoneNumberId: string
  accessToken: string
  appSecret: string
  verifyToken: string
  // JCLAW-445: pre-approved template (name + BCP-47 language) used for replies
  // sent outside WhatsApp's 24-hour window. Cloud-API only, optional.
  templateName: string
  templateLanguage: string
  // JCLAW-425: Cloud-API proactive-send recipient (E.164). The agent's outbound
  // destination when a send has no explicit target / live conversation peer.
  // Cloud-API only, optional (WhatsApp-Web uses its owner number, else its paired number).
  defaultTarget: string
  // JCLAW-1408: WhatsApp-Web DM owner (E.164). WhatsApp-Web only, optional.
  ownerNumber: string
  // JF-1823: whether a new message stops the reply to its sender's last one. Both transports.
  newMessageInterrupts: boolean
  agentId: number | null
  agentQuery: string
}

const emptyForm = (): BindingForm => ({
  transport: 'CLOUD_API',
  phoneNumberId: '',
  accessToken: '',
  appSecret: '',
  verifyToken: '',
  templateName: '',
  templateLanguage: '',
  defaultTarget: '',
  ownerNumber: '',
  newMessageInterrupts: false,
  agentId: null,
  agentQuery: '',
})

const form = ref<BindingForm>(emptyForm())
const agentDropdownOpen = ref(false)
// The form's own copy of a refused save, so closing the form clears it while the mutation keeps its last error.
const formError = ref<{ details: ApiErrorDetails, headline?: string } | null>(null)
// Each open, close and save calls begin(), so a save's token stays current only while the form it was sent from is the one
// open. The next form's Save still waits on the shared `saving` flag, so two binding writes never overlap (JF-1213).
const formStates = useLatestRequest()
// The binding whose save is in flight: its card's Edit would fill a form from the row the save is replacing.
const savingBindingId = ref<number | null>(null)
// A save that settled after its form was closed or replaced, reported here since that form is gone.
const lateSaveNotice = ref('')

const filteredAgents = computed(() => {
  const q = form.value.agentQuery.toLowerCase().trim()
  if (!q) return availableAgents.value
  return availableAgents.value.filter(a => a.name.toLowerCase().includes(q))
})

const isCloud = computed(() => form.value.transport === 'CLOUD_API')

// JF-1070: the Main Agent answers only its owner, and a Cloud API binding has no owner number to check,
// so the API refuses that pair and the form never offers it.
const selectedAgentIsMain = computed(() =>
  (agents.value ?? []).find(a => a.id === form.value.agentId)?.isMain ?? false)

watch(selectedAgentIsMain, (isMain) => {
  if (isMain) form.value.transport = 'WHATSAPP_WEB'
})

/** A Cloud API binding of the Main Agent, saved before JF-1070, which the inbound policy now serves no one. */
function mainOnCloudApi(b: WhatsAppBindingSummary): boolean {
  return b.transport !== 'WHATSAPP_WEB'
    && ((agents.value ?? []).find(a => a.id === b.agentId)?.isMain ?? false)
}

// The Cloud API's callback path is fixed; its host is the Channels page's Funnel or WireGuard address, else the
// page's own public HTTPS origin.
const { defaultPublicBase } = usePublicBaseUrl()
const callbackUrl = computed(() =>
  defaultPublicBase.value ? `${defaultPublicBase.value.replace(/\/$/, '')}/api/webhooks/whatsapp` : '')

// WhatsApp-Web carries no credentials here (it's QR-paired later). The Cloud API needs an outbound sender and its token.
// The id field is pre-filled on edit, so a blank one is refused rather than read as "keep the stored id". The token's
// blank field keeps the stored one, and with none stored the server accepts an edit that is no switch unchecked.
const needsPhoneNumberId = computed(() => isCloud.value && form.value.phoneNumberId.trim() === '')
const needsAccessToken = computed(() =>
  isCloud.value && form.value.accessToken.trim() === '' && !editing.value?.hasAccessToken)

function missingFieldAttrs(missing: boolean) {
  return missing ? { 'aria-describedby': 'missing-credentials-hint', 'aria-invalid': 'true' } : {}
}

const missingCredentialsHint = computed(() => {
  if (needsPhoneNumberId.value && needsAccessToken.value) return 'Enter a phoneNumberId and an accessToken to save.'
  if (needsPhoneNumberId.value) return 'Enter a phoneNumberId to save.'
  if (needsAccessToken.value) return 'Enter an accessToken to save.'
  return ''
})

const canSave = computed(() => {
  if (!form.value.agentId) return false
  if (selectedAgentIsMain.value && isCloud.value) return false
  return !needsPhoneNumberId.value && !needsAccessToken.value
})

function openCreate() {
  formStates.begin()
  form.value = emptyForm()
  formError.value = null
  creating.value = true
  editing.value = null
}

function openEdit(binding: WhatsAppBindingSummary) {
  formStates.begin()
  form.value = {
    transport: binding.transport ?? 'CLOUD_API',
    phoneNumberId: binding.phoneNumberId ?? '',
    accessToken: '',
    appSecret: '',
    verifyToken: '',
    templateName: binding.templateName ?? '',
    templateLanguage: binding.templateLanguage ?? '',
    defaultTarget: binding.defaultTarget ?? '',
    ownerNumber: binding.ownerNumber ?? '',
    newMessageInterrupts: binding.newMessageInterrupts,
    agentId: binding.agentId,
    agentQuery: binding.agentName ?? '',
  }
  formError.value = null
  editing.value = binding
  creating.value = false
}

function closeModal() {
  formStates.begin()
  creating.value = false
  editing.value = null
  formError.value = null
}

function selectAgent(a: Agent) {
  form.value.agentId = a.id
  form.value.agentQuery = a.name
  agentDropdownOpen.value = false
}

function onAgentQueryInput() {
  agentDropdownOpen.value = true
  // Invalidate the selected id when the user edits past the match so a stale id
  // doesn't survive a typo. User must pick again from the dropdown.
  form.value.agentId = null
}

/** Copy a form field onto the request body only when it's non-blank (trimmed). */
function putTrimmed(body: Record<string, unknown>, key: string, raw: string) {
  const value = raw.trim()
  if (value) body[key] = value
}

/** An optional Cloud API setting. A blank field sends "", which the server stores as null, only to clear a stored
 *  value, so the body of an edit that leaves these alone keeps its shape. */
function putOptional(body: Record<string, unknown>, key: 'templateName' | 'templateLanguage' | 'defaultTarget', raw: string) {
  putTrimmed(body, key, raw)
  if (!(key in body) && editing.value?.[key]) body[key] = ''
}

function bindingBody(): Record<string, unknown> {
  const body: Record<string, unknown> = {
    agentId: form.value.agentId,
    transport: form.value.transport,
  }
  // New bindings default to enabled=true; existing state is preserved on edit
  // (the card toggle is the only control for it).
  if (!editing.value) body.enabled = true
  if (form.value.newMessageInterrupts !== (editing.value?.newMessageInterrupts ?? false)) {
    body.newMessageInterrupts = form.value.newMessageInterrupts
  }
  // Cloud-API secrets are blank-to-keep. WhatsApp-Web sends only its owner number, null to clear it.
  if (!isCloud.value) body.ownerNumber = form.value.ownerNumber.trim() || null
  if (isCloud.value) {
    putTrimmed(body, 'phoneNumberId', form.value.phoneNumberId)
    putTrimmed(body, 'accessToken', form.value.accessToken)
    putTrimmed(body, 'appSecret', form.value.appSecret)
    putTrimmed(body, 'verifyToken', form.value.verifyToken)
    putOptional(body, 'templateName', form.value.templateName)
    putOptional(body, 'templateLanguage', form.value.templateLanguage)
    putOptional(body, 'defaultTarget', form.value.defaultTarget)
  }
  return body
}

async function save() {
  if (!canSave.value) return
  formError.value = null
  const url = editing.value
    ? `/api/channels/whatsapp/bindings/${editing.value.id}`
    : '/api/channels/whatsapp/bindings'
  const method = editing.value ? 'PUT' : 'POST'
  const body = bindingBody()
  // As its card names it; a new binding has no card yet, so the agent picked in its form.
  const name = editing.value ? (editing.value.agentName ?? '(no agent)') : form.value.agentQuery
  const sentFrom = formStates.begin()
  savingBindingId.value = editing.value?.id ?? null
  await mutate(url, { method, body })
  savingBindingId.value = null
  const refused = saveError.value
  if (formStates.isCurrent(sentFrom)) {
    if (refused) {
      // JCLAW-445: a Cloud-API save runs a Graph verify probe server-side and refuses with 422 when the number isn't
      // a registered WhatsApp Business number; Meta's reason is the server's message, shown under this headline. With
      // no envelope (code null) the message is the transport's own, which the alert drops under a headline.
      formError.value = {
        details: refused,
        headline: refused.status === 422 && refused.code !== null
          ? 'Couldn\'t verify this Cloud API number — check the phone number id and access token (it must be a registered WhatsApp Business number).'
          : undefined,
      }
      return
    }
    closeModal()
  }
  else if (refused) {
    lateSaveNotice.value = lateBindingSaveNotice(name, refused)
    if (!saveOutcomeUnknown(refused)) return
  }
  refresh()
}

async function toggleEnabled(binding: WhatsAppBindingSummary) {
  const next = !binding.enabled
  const result = await mutateBinding(`/api/channels/whatsapp/bindings/${binding.id}`, {
    method: 'PUT',
    body: { enabled: next },
  })
  if (result !== null) refresh()
}

async function remove(binding: WhatsAppBindingSummary) {
  const ok = await confirm({
    title: 'Delete binding?',
    message: `Delete the WhatsApp binding for ${binding.agentName ?? '?'}? It stops sending and receiving immediately.`,
    confirmText: 'Delete',
  })
  if (!ok) return
  const result = await mutateBinding(`/api/channels/whatsapp/bindings/${binding.id}`, { method: 'DELETE' })
  if (result !== null) refresh()
}

// ── JCLAW-1410: Meta app subscription to the number's business account ────
// Read per enabled Cloud API binding without awaiting, so the page never waits on Meta.
// JClaw writes to Meta only on the Subscribe click.
const subscriptions = ref<Record<number, WhatsAppSubscriptionState>>({})
const subscribeErrors = ref<Record<number, string>>({})
const subscribingId = ref<number | null>(null)
const { mutate: mutateSubscription, errorDetails: subscriptionError } = useApiMutation()

function subscriptionUrl(id: number) {
  return `/api/channels/whatsapp/bindings/${id}/subscription`
}

// A newer read, a forget or a Subscribe supersedes a read still in flight for the same binding.
const subscriptionReads = new Map<number, ReturnType<typeof useLatestRequest>>()
function beginSubscriptionRead(id: number): () => boolean {
  const reads = subscriptionReads.get(id) ?? useLatestRequest()
  subscriptionReads.set(id, reads)
  const token = reads.begin()
  return () => reads.isCurrent(token)
}

function forgetSubscription(id: number) {
  beginSubscriptionRead(id)
  const { [id]: _state, ...states } = subscriptions.value
  const { [id]: _error, ...errors } = subscribeErrors.value
  subscriptions.value = states
  subscribeErrors.value = errors
}

watch(bindings, (list) => {
  const listed = new Set((list ?? []).map(b => b.id))
  for (const id of subscriptionReads.keys()) {
    if (!listed.has(id)) forgetSubscription(id)
  }
  for (const b of list ?? []) {
    if (!b.enabled || b.transport === 'WHATSAPP_WEB') {
      forgetSubscription(b.id)
      continue
    }
    const isCurrent = beginSubscriptionRead(b.id)
    $fetch<WhatsAppSubscriptionState>(subscriptionUrl(b.id))
      .then((state) => { if (isCurrent()) subscriptions.value[b.id] = state })
      .catch(() => { if (isCurrent()) forgetSubscription(b.id) })
  }
}, { immediate: true })

async function subscribe(binding: WhatsAppBindingSummary) {
  subscribingId.value = binding.id
  subscribeErrors.value[binding.id] = ''
  const result = await mutateSubscription<WhatsAppSubscriptionState>(subscriptionUrl(binding.id), { method: 'POST' })
  subscribingId.value = null
  if (result === null) {
    subscribeErrors.value[binding.id] = subscriptionError.value?.message ?? 'Subscribe failed.'
    return
  }
  beginSubscriptionRead(binding.id)
  subscriptions.value[binding.id] = result
}

// ── JCLAW-1412: this month's replies against Meta's free allowance ────
// Meta's own figure, read per enabled Cloud API binding without awaiting.
const USAGE_WARNING_SHARE = 0.8
const usages = ref<Record<number, WhatsAppUsageState>>({})
const usageReads = new Map<number, ReturnType<typeof useLatestRequest>>()

function forgetUsage(id: number) {
  usageReads.get(id)?.begin()
  const { [id]: _usage, ...rest } = usages.value
  usages.value = rest
}

watch(bindings, (list) => {
  const listed = new Set((list ?? []).map(b => b.id))
  for (const id of usageReads.keys()) {
    if (!listed.has(id)) forgetUsage(id)
  }
  for (const b of list ?? []) {
    if (!b.enabled || b.transport === 'WHATSAPP_WEB') {
      forgetUsage(b.id)
      continue
    }
    const reads = usageReads.get(b.id) ?? useLatestRequest()
    usageReads.set(b.id, reads)
    const token = reads.begin()
    $fetch<WhatsAppUsageState>(`/api/channels/whatsapp/bindings/${b.id}/usage`)
      .then((usage) => { if (reads.isCurrent(token)) usages.value[b.id] = usage })
      .catch(() => { if (reads.isCurrent(token)) forgetUsage(b.id) })
  }
}, { immediate: true })

// Keyed by binding so the template needs no assertion on the lookup: CodeQL reads template
// expressions as plain JavaScript, where `!` is a parse error that drops the expression.
function usageLabel(id: number): string {
  const u = usages.value[id]
  if (!u) return ''
  const replies = (u.replies ?? 0).toLocaleString('en-US')
  if ((u.replies ?? 0) > u.allowance) {
    return `${replies} replies this month, ${(u.billed ?? 0).toLocaleString('en-US')} billed`
  }
  return `${replies} of ${u.allowance.toLocaleString('en-US')} free replies this month`
}

function usageWarning(id: number): boolean {
  const u = usages.value[id]
  return !!u && (u.replies ?? 0) >= u.allowance * USAGE_WARNING_SHARE
}

function usagePercent(id: number): number {
  const u = usages.value[id]
  return u ? Math.min(100, ((u.replies ?? 0) / u.allowance) * 100) : 0
}

// ── JCLAW-1411: a reply Meta refused or failed to deliver, shown for 24h ────
const DELIVERY_FAILURE_WINDOW_MS = 24 * 60 * 60 * 1000

function ago(ms: number): string {
  const minutes = Math.floor(ms / 60_000)
  if (minutes < 1) return 'just now'
  if (minutes < 60) return `${minutes}m ago`
  return `${Math.floor(minutes / 60)}h ago`
}

function deliveryFailure(b: WhatsAppBindingSummary): string | null {
  const at = b.lastDeliveryFailureAt ? Date.parse(b.lastDeliveryFailureAt) : Number.NaN
  if (!Number.isFinite(at)) return null
  const age = Math.max(0, Date.now() - at)
  if (age >= DELIVERY_FAILURE_WINDOW_MS) return null
  let text = `A reply failed to reach a customer ${ago(age)}`
  const code = b.lastDeliveryFailureCode
  const title = b.lastDeliveryFailureTitle
  if (code != null && title) text += ` — Meta error ${code}: ${title}`
  else if (code != null) text += ` — Meta error ${code}`
  else if (title) text += ` — ${title}`
  return text
}

function transportLabel(t: string | null): string {
  return t === 'WHATSAPP_WEB' ? 'WhatsApp-Web' : 'Cloud API'
}

// ── JCLAW-448: WhatsApp-Web QR pairing ────────────────────────────────────
// The pairing string rotates every ~20s while unpaired; we poll the binding's
// /qr endpoint, re-render the QR image locally whenever the string changes, and
// stop once the session connects (paired=true). The poll interval is cleaned up
// on close and on unmount so it can't leak.

interface QrResponse {
  bindingId: number
  transport: string
  paired: boolean
  qr: string | null
  // Set when WhatsApp sent no code, even after one reconnect.
  problem: string | null
}

const pairing = ref<WhatsAppBindingSummary | null>(null)
const pairImageUrl = ref('')
const pairConnected = ref(false)
const pairError = ref('')
const pairProblem = ref('')
const pairPollError = ref<ApiErrorDetails | null>(null)
// The panel's request for a new attempt, refused or unanswered; a poll that succeeds after it leaves it shown.
const pairStartError = ref<ApiErrorDetails | null>(null)
const pairAlert = computed(() => pairPollError.value ?? pairStartError.value)
// Only in place of the waiting line: never beside a code, a render error or Connected.
const pairProblemShown = computed(() =>
  pairConnected.value || pairError.value || pairImageUrl.value ? '' : pairProblem.value)
const lastQrString = ref('')
let pollTimer: ReturnType<typeof setInterval> | null = null
// Each poll, open and close begins a request, so only the newest poll of the panel open now may change it.
const qrPolls = useLatestRequest()
// The poll still out, whose interval ticks skip: were each overtaken by the next, a link slower than the interval
// would never show a QR.
let qrPollOut: number | null = null

function stopPoll() {
  if (pollTimer) {
    clearInterval(pollTimer)
    pollTimer = null
  }
}

async function pollQr() {
  const binding = pairing.value
  if (!binding) return
  if (qrPollOut !== null && qrPolls.isCurrent(qrPollOut)) return
  const token = qrPolls.begin()
  qrPollOut = token
  let result: QrResponse
  try {
    result = await $fetch<QrResponse>(`/api/channels/whatsapp/bindings/${binding.id}/qr`)
  }
  catch (e: unknown) {
    if (!qrPolls.isCurrent(token)) return
    qrPollOut = null
    const details = apiErrorDetails(e)
    // Only a binding that no longer exists answers 404, and no later poll brings it back.
    if (details.status === 404) {
      stopPoll()
      pairImageUrl.value = ''
      pairPollError.value = null
      pairError.value = 'This binding no longer exists.'
      refresh()
      return
    }
    pairPollError.value = details
    return
  }
  if (!qrPolls.isCurrent(token)) return
  qrPollOut = null
  pairPollError.value = null
  pairError.value = ''
  pairProblem.value = result.problem ?? ''
  if (result.paired) {
    stopPoll()
    pairConnected.value = true
    pairImageUrl.value = ''
    lastQrString.value = ''
    refresh() // pick up the now-paired state on the card
    return
  }
  if (!result.qr) {
    pairImageUrl.value = ''
    lastQrString.value = ''
  }
  // Re-render only when the rotating string actually changed.
  else if (result.qr !== lastQrString.value) {
    lastQrString.value = result.qr
    try {
      // Local render only — the raw pairing string never leaves the browser.
      pairImageUrl.value = await QRCode.toDataURL(result.qr, { margin: 1, width: 256 })
    }
    catch {
      pairError.value = 'Couldn\'t render the QR code.'
    }
  }
}

async function openPairing(binding: WhatsAppBindingSummary) {
  stopPoll()
  const opened = qrPolls.begin()
  pairing.value = binding
  pairImageUrl.value = ''
  pairConnected.value = false
  pairError.value = ''
  pairProblem.value = ''
  pairPollError.value = null
  pairStartError.value = null
  lastQrString.value = ''
  // A binding whose pairing gave up starts a new attempt; one already pairing is left alone. The poll runs either
  // way, as it reads the binding's state.
  const started = await mutatePairing(`/api/channels/whatsapp/bindings/${binding.id}/pair`, { method: 'POST' })
  if (!qrPolls.isCurrent(opened)) return
  if (started === null) pairStartError.value = pairingError.value
  pollQr() // immediate first fetch, then on an interval
  pollTimer = setInterval(pollQr, 2000)
}

function closePairing() {
  stopPoll()
  qrPolls.begin()
  pairing.value = null
  pairImageUrl.value = ''
  pairConnected.value = false
  pairError.value = ''
  pairProblem.value = ''
  pairPollError.value = null
  pairStartError.value = null
  lastQrString.value = ''
}

// Advancing the token too keeps a pair request still out from starting a poll on a page that has gone.
onBeforeUnmount(() => {
  stopPoll()
  qrPolls.begin()
})

// Escape closes the pairing panel, as it does the app's other modals.
function onPairingKeydown(e: KeyboardEvent) {
  if (pairing.value && e.key === 'Escape') closePairing()
}
onMounted(() => document.addEventListener('keydown', onPairingKeydown))
onBeforeUnmount(() => document.removeEventListener('keydown', onPairingKeydown))
</script>

<template>
  <div>
    <div class="flex items-center justify-between mb-4">
      <div>
        <NuxtLink
          to="/channels"
          class="text-xs text-fg-muted hover:text-fg-strong transition-colors"
        >
          ← Channels
        </NuxtLink>
        <h1 class="text-lg font-semibold text-fg-strong mt-1">
          WhatsApp
        </h1>
      </div>
      <button
        class="px-4 py-1.5 bg-emerald-700 text-white text-sm font-medium
               hover:bg-emerald-800 transition-colors"
        @click="openCreate"
      >
        + New binding
      </button>
    </div>

    <p class="text-xs text-fg-muted mb-6 max-w-2xl">
      Each binding pairs one WhatsApp number with one agent, so multiple WhatsApp
      bots can coexist — one per agent. An agent can back only one binding: agent
      memory is per-agent, so sharing an agent across numbers would leak memories
      between them. Pick the transport per binding: the official
      <span class="text-fg-strong">Cloud API</span> (compliant, zero ban risk,
      rich 1:1 messaging) or the unofficial
      <span class="text-fg-strong">WhatsApp-Web</span> (your own number and group
      chats, but a real risk of the number being banned).
    </p>

    <div
      v-if="lateSaveNotice"
      data-testid="late-save-notice"
      role="status"
      class="mb-4 flex items-start gap-2 px-3 py-2 bg-amber-500/10 border border-amber-600/40 text-xs text-amber-700 dark:text-amber-300"
    >
      <span aria-hidden="true">⚠</span>
      <span class="flex-1">{{ lateSaveNotice }}</span>
      <button
        type="button"
        aria-label="Dismiss notice"
        class="text-amber-700 dark:text-amber-300 hover:text-amber-800 dark:hover:text-amber-200 bg-transparent border-0 cursor-pointer"
        @click="lateSaveNotice = ''"
      >
        ×
      </button>
    </div>

    <ApiErrorAlert
      :error="bindingError"
      class="mb-4"
    />
    <div
      v-if="!bindings?.length"
      class="bg-surface-elevated border border-border p-6 text-sm text-fg-muted"
    >
      No bindings yet. Click
      <span class="text-fg-strong">+ New binding</span>
      to create one.
    </div>

    <div
      v-else
      class="grid grid-cols-1 md:grid-cols-2 lg:grid-cols-3 gap-4"
    >
      <div
        v-for="b in bindings"
        :key="b.id"
        class="bg-surface-elevated border border-border p-4"
      >
        <div class="flex items-center justify-between mb-3 gap-2">
          <h2 class="text-sm font-medium text-fg-strong truncate">
            {{ b.agentName ?? '(no agent)' }}
          </h2>
          <div class="flex items-center gap-2 shrink-0">
            <!-- The aria-checked attribute is dynamically bound via the Vue colon shorthand; Sonar's static analyser does not resolve those bindings, but the required ARIA property is in fact present. -->
            <button
              type="button"
              role="switch"
              :aria-checked="b.enabled"
              :aria-label="b.enabled ? 'Disable binding' : 'Enable binding'"
              :title="b.enabled ? 'Enabled — click to disable' : 'Disabled — click to enable'"
              class="relative inline-flex h-5 w-9 shrink-0 items-center rounded-full
                     transition-colors focus:outline-hidden focus:ring-1 focus:ring-ring
                     disabled:cursor-not-allowed disabled:opacity-60"
              :class="b.enabled ? 'bg-emerald-600' : 'bg-muted border border-border'"
              @click="toggleEnabled(b)"
            >
              <span
                class="inline-block h-4 w-4 transform rounded-full bg-white shadow transition-transform"
                :class="b.enabled ? 'translate-x-4' : 'translate-x-0.5'"
              />
            </button>
          </div>
        </div>
        <dl class="text-xs text-fg-muted space-y-1 mb-4">
          <div class="flex justify-between gap-4">
            <dt>Transport</dt>
            <dd class="font-mono text-fg-strong truncate">
              {{ transportLabel(b.transport) }}
            </dd>
          </div>
          <div
            v-if="b.transport !== 'WHATSAPP_WEB'"
            class="flex justify-between gap-4"
          >
            <dt>Number id</dt>
            <dd class="font-mono text-fg-strong truncate">
              {{ b.phoneNumberId ?? '—' }}
            </dd>
          </div>
          <div
            v-else
            class="flex justify-between gap-4"
          >
            <dt>Pairing</dt>
            <dd class="font-mono text-fg-strong truncate">
              not yet paired
            </dd>
          </div>
          <!-- JCLAW-445: Meta's verified business name + display number, shown
               once the Cloud-API save's verify probe has succeeded. -->
          <div
            v-if="b.transport !== 'WHATSAPP_WEB' && b.verifiedName"
            class="flex justify-between gap-4 text-emerald-700 dark:text-emerald-400"
          >
            <dt>Verified</dt>
            <dd
              class="font-mono truncate"
              :title="b.displayPhoneNumber ? `${b.verifiedName} (${b.displayPhoneNumber})` : b.verifiedName"
            >
              {{ b.verifiedName }}<template v-if="b.displayPhoneNumber">
                ({{ b.displayPhoneNumber }})
              </template>
            </dd>
          </div>
          <div class="flex justify-between gap-4">
            <dt>New messages</dt>
            <dd
              data-testid="new-messages"
              class="font-mono text-fg-strong truncate"
            >
              {{ b.newMessageInterrupts ? 'Interrupt the reply' : 'Wait for the reply' }}
            </dd>
          </div>
        </dl>

        <p
          v-if="mainOnCloudApi(b)"
          data-testid="main-cloud-api-warning"
          class="flex items-start gap-1.5 border border-amber-500/60 bg-amber-500/10 p-3 mb-4 text-xs text-amber-700 dark:text-amber-300"
        >
          <ExclamationTriangleIcon
            class="h-4 w-4 shrink-0"
            aria-hidden="true"
          />
          <span>The Main Agent answers no one through the Cloud API, because it cannot tell your messages from
            anyone else's. Switch this binding to WhatsApp-Web, or give it to another agent.</span>
        </p>

        <p
          v-if="deliveryFailure(b)"
          data-testid="delivery-failure-warning"
          class="flex items-start gap-1.5 border border-amber-500/60 bg-amber-500/10 p-3 mb-4 text-xs text-amber-700 dark:text-amber-300"
        >
          <ExclamationTriangleIcon
            class="h-4 w-4 shrink-0"
            aria-hidden="true"
          />
          <span>{{ deliveryFailure(b) }}</span>
        </p>

        <div
          v-if="subscriptions[b.id]?.state === 'NOT_SUBSCRIBED'"
          data-testid="subscription-warning"
          class="border border-amber-500/60 bg-amber-500/10 p-3 mb-4 text-xs text-amber-700 dark:text-amber-300 space-y-2"
        >
          <p class="flex items-start gap-1.5">
            <ExclamationTriangleIcon
              class="h-4 w-4 shrink-0"
              aria-hidden="true"
            />
            <span>
              Meta will not deliver this number's messages to JClaw until the app is
              subscribed to business account
              <span class="font-mono">{{ subscriptions[b.id]?.wabaId }}</span>.
            </span>
          </p>
          <p
            v-if="subscribeErrors[b.id]"
            data-testid="subscription-error"
            class="text-red-700 dark:text-red-400"
          >
            {{ subscribeErrors[b.id] }}
          </p>
          <button
            type="button"
            class="px-2 py-1 border border-amber-500/60 text-amber-800 dark:text-amber-200
                   hover:bg-amber-500/20 transition-colors disabled:cursor-not-allowed disabled:opacity-60"
            :disabled="subscribingId === b.id"
            @click="subscribe(b)"
          >
            Subscribe
          </button>
        </div>
        <p
          v-else-if="subscriptions[b.id]?.state === 'UNKNOWN'"
          data-testid="subscription-unknown"
          class="text-xs text-fg-muted mb-4"
        >
          Couldn't check the Meta app subscription: {{ subscriptions[b.id]?.reason }}
        </p>

        <div
          v-if="usages[b.id]?.state === 'COUNTED'"
          data-testid="usage"
          class="mb-4 text-xs space-y-1"
        >
          <p
            :id="`usage-label-${b.id}`"
            :class="usageWarning(b.id) ? 'text-amber-700 dark:text-amber-300' : 'text-fg-muted'"
          >
            {{ usageLabel(b.id) }}
          </p>
          <div
            role="progressbar"
            :aria-labelledby="`usage-label-${b.id}`"
            aria-valuemin="0"
            :aria-valuemax="usages[b.id]?.allowance"
            :aria-valuenow="Math.min(usages[b.id]?.replies ?? 0, usages[b.id]?.allowance ?? 0)"
            :aria-valuetext="usageLabel(b.id)"
            class="h-1.5 w-full bg-muted rounded-full overflow-hidden"
          >
            <div
              data-testid="usage-fill"
              class="h-full transition-[width]"
              :class="usageWarning(b.id) ? 'bg-amber-500' : 'bg-emerald-600 dark:bg-emerald-500'"
              :style="{ width: `${usagePercent(b.id)}%` }"
            />
          </div>
        </div>
        <p
          v-else-if="usages[b.id]?.state === 'UNKNOWN'"
          data-testid="usage-unknown"
          class="text-xs text-fg-muted mb-4"
        >
          Couldn't read this month's replies from Meta: {{ usages[b.id]?.reason }}
        </p>

        <div class="flex justify-end items-center gap-1">
          <!-- JCLAW-448: open the QR-pairing panel for an unofficial
               WhatsApp-Web binding. -->
          <button
            v-if="b.transport === 'WHATSAPP_WEB'"
            type="button"
            title="Pair this number by scanning a QR code"
            aria-label="Pair binding"
            class="px-2 py-1 mr-auto inline-flex items-center gap-1 text-xs text-fg-muted
                   hover:text-emerald-700 dark:hover:text-emerald-400 border border-border transition-colors"
            @click="openPairing(b)"
          >
            <QrCodeIcon
              class="w-3.5 h-3.5"
              aria-hidden="true"
            />
            Pair
          </button>
          <button
            type="button"
            title="Edit binding"
            aria-label="Edit binding"
            :disabled="savingBindingId === b.id"
            class="p-1 text-fg-muted hover:text-fg-strong transition-colors disabled:opacity-40"
            @click="openEdit(b)"
          >
            <PencilIcon
              class="w-3.5 h-3.5"
              aria-hidden="true"
            />
          </button>
          <button
            type="button"
            title="Delete binding"
            aria-label="Delete binding"
            class="p-1 text-fg-muted hover:text-red-700 dark:hover:text-red-400 transition-colors"
            @click="remove(b)"
          >
            <TrashIcon
              class="w-3.5 h-3.5"
              aria-hidden="true"
            />
          </button>
        </div>
      </div>
    </div>

    <div
      v-if="creating || editing"
      class="bg-surface-elevated border border-border p-6 mt-6"
    >
      <h2 class="text-sm font-medium text-fg-strong mb-4">
        {{ editing ? 'Edit binding' : 'New binding' }}
      </h2>

      <div class="space-y-3">
        <label
          for="binding-transport"
          class="block"
        >
          <span class="block text-xs text-fg-muted mb-1">transport</span>
          <select
            id="binding-transport"
            v-model="form.transport"
            class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong
                   focus:outline-hidden focus:border-ring transition-colors"
          >
            <option
              value="CLOUD_API"
              :disabled="selectedAgentIsMain"
            >
              Cloud API (official)
            </option>
            <option value="WHATSAPP_WEB">WhatsApp-Web (unofficial)</option>
          </select>
          <span
            v-if="selectedAgentIsMain"
            data-testid="main-agent-transport-note"
            class="mt-1 block text-xs text-fg-muted"
          >
            The Main Agent can use only WhatsApp-Web, where it answers only your own number. It ignores every group it is added to.
          </span>
          <span class="mt-1 block text-xs text-fg-muted">
            Cloud API is Meta's official platform: a registered business number,
            compliant, no ban risk, rich 1:1 messaging (no group chats).
            WhatsApp-Web pairs your own number for full group support, but uses an
            unofficial client that can get the number banned.
          </span>
        </label>

        <!-- WhatsApp-Web ban-risk warning (JCLAW-444). Shown before save whenever
             the unofficial transport is selected. -->
        <div
          v-if="!isCloud"
          class="border border-amber-500/60 bg-amber-500/10 p-3 text-xs text-amber-700 dark:text-amber-300 space-y-2"
        >
          <p class="flex items-center gap-1.5 font-medium text-amber-800 dark:text-amber-200">
            <ExclamationTriangleIcon
              class="h-4 w-4 shrink-0"
              aria-hidden="true"
            />
            WhatsApp-Web uses an unofficial client — ban risk
          </p>
          <ul class="list-disc pl-5 space-y-1">
            <li>
              It speaks WhatsApp's reverse-engineered web protocol, which violates
              WhatsApp's Terms of Service. Numbers get banned — documented 2–8 week
              timelines, even for low-volume, reply-only bots.
            </li>
            <li>
              Meta is actively cracking down on third-party AI chatbots on
              WhatsApp, so the risk is tightening, not easing.
            </li>
            <li>
              Use a <span class="font-medium">dedicated secondary number</span> you
              can afford to lose — never your primary line.
            </li>
            <li>
              You'll link the number by scanning a QR code in a later step.
            </li>
          </ul>
        </div>

        <template v-if="!isCloud">
          <label
            for="binding-owner-number"
            class="block"
          >
            <span class="block text-xs text-fg-muted mb-1">owner number (optional)</span>
            <input
              id="binding-owner-number"
              v-model="form.ownerNumber"
              type="text"
              placeholder="e.g. +15551234567 (E.164)"
              class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong
                     focus:outline-hidden focus:border-ring transition-colors"
            >
          </label>
          <p class="text-xs text-fg-muted">
            With an owner set, only that number gets direct-message replies. With
            none, anyone does — except on a Main Agent binding, which answers no
            direct message until one is set. Groups answer any member who
            @mentions the bot.
          </p>
        </template>

        <template v-if="isCloud">
          <div class="p-3 border border-border text-xs text-fg-muted space-y-1">
            <p class="text-fg-strong font-medium">
              Where to find Cloud API credentials
            </p>
            <p>
              In the
              <a
                href="https://developers.facebook.com/apps"
                target="_blank"
                rel="noopener noreferrer"
                class="text-fg-strong underline hover:text-emerald-700 dark:hover:text-emerald-400"
              >Meta for Developers</a>
              dashboard → your app → WhatsApp → API Setup: copy the
              <code class="font-mono px-1 bg-muted text-fg-strong">Phone number ID</code>
              and a
              <code class="font-mono px-1 bg-muted text-fg-strong">Access token</code>.
              The
              <code class="font-mono px-1 bg-muted text-fg-strong">App secret</code>
              (Settings → Basic) and your chosen
              <code class="font-mono px-1 bg-muted text-fg-strong">Verify token</code>
              are used by the inbound webhook.
            </p>
          </div>

          <div
            v-if="callbackUrl"
            class="text-xs text-fg-muted space-y-1"
          >
            <span class="block">Callback URL — paste this into your Meta app's webhook settings, with the verify token below:</span>
            <code
              class="block font-mono break-all text-emerald-700 dark:text-emerald-400"
              data-testid="whatsapp-callback-url"
            >{{ callbackUrl }}</code>
          </div>
          <p
            v-else
            class="text-xs text-fg-muted"
          >
            Meta needs a public HTTPS address for JClaw's webhook. Turn on Tailscale Funnel
            or WireGuard on the Channels page, and the Callback URL appears here.
          </p>

          <label
            for="binding-phone-number-id"
            class="block"
          >
            <span class="block text-xs text-fg-muted mb-1">phoneNumberId</span>
            <input
              id="binding-phone-number-id"
              v-model="form.phoneNumberId"
              type="text"
              placeholder="e.g. 123456789012345"
              v-bind="missingFieldAttrs(needsPhoneNumberId)"
              class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong
                     focus:outline-hidden focus:border-ring transition-colors"
            >
          </label>

          <div
            class="block"
          >
            <span class="block text-xs text-fg-muted mb-1">accessToken</span>
            <SecretField
              :key="editing?.id ?? 'new'"
              v-model="form.accessToken"
              form
              :saved="!!editing?.hasAccessToken"
              input-id="binding-access-token"
              label="accessToken"
              placeholder="Graph API access token"
              :input-attrs="missingFieldAttrs(needsAccessToken)"
              input-class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong focus:outline-hidden focus:border-ring transition-colors"
            />
          </div>

          <div
            class="block"
          >
            <span class="block text-xs text-fg-muted mb-1">appSecret</span>
            <SecretField
              :key="editing?.id ?? 'new'"
              v-model="form.appSecret"
              form
              :saved="!!editing?.hasAppSecret"
              input-id="binding-app-secret"
              label="appSecret"
              placeholder="App secret (for inbound webhook)"
              input-class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong focus:outline-hidden focus:border-ring transition-colors"
            />
          </div>

          <div
            class="block"
          >
            <span class="block text-xs text-fg-muted mb-1">verifyToken</span>
            <SecretField
              :key="editing?.id ?? 'new'"
              v-model="form.verifyToken"
              form
              :saved="!!editing?.hasVerifyToken"
              input-id="binding-verify-token"
              label="verifyToken"
              placeholder="Your chosen webhook verify token"
              input-class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong focus:outline-hidden focus:border-ring transition-colors"
            />
          </div>

          <!-- JCLAW-445: optional pre-approved template for out-of-window replies. -->
          <div class="grid grid-cols-1 sm:grid-cols-2 gap-3">
            <label
              for="binding-template-name"
              class="block"
            >
              <span class="block text-xs text-fg-muted mb-1">templateName (optional)</span>
              <input
                id="binding-template-name"
                v-model="form.templateName"
                type="text"
                placeholder="e.g. assistant_reply"
                class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong
                       focus:outline-hidden focus:border-ring transition-colors"
              >
            </label>
            <label
              for="binding-template-language"
              class="block"
            >
              <span class="block text-xs text-fg-muted mb-1">templateLanguage (optional)</span>
              <input
                id="binding-template-language"
                v-model="form.templateLanguage"
                type="text"
                placeholder="e.g. en_US"
                class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong
                       focus:outline-hidden focus:border-ring transition-colors"
              >
            </label>
          </div>
          <p class="text-xs text-fg-muted">
            Used to reply outside WhatsApp's 24-hour customer-service window: after
            24 hours of silence Meta only allows a pre-approved template message, so
            set this to keep late replies deliverable.
          </p>

          <!-- JCLAW-425: optional proactive-send recipient. A Cloud-API business
               number receives from many customers, so an agent-initiated send with
               no active chat needs an explicit destination — set the one this
               agent should reach (e.g. your own phone). -->
          <label
            for="binding-default-target"
            class="block"
          >
            <span class="block text-xs text-fg-muted mb-1">default recipient (optional)</span>
            <input
              id="binding-default-target"
              v-model="form.defaultTarget"
              type="text"
              placeholder="e.g. +15551234567 (E.164)"
              class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong
                     focus:outline-hidden focus:border-ring transition-colors"
            >
          </label>
          <p class="text-xs text-fg-muted">
            Where this agent sends a proactive message (a progress update or a
            scheduled briefing) when it isn't replying inside an existing chat. A
            business number has no single "owner", so set the recipient explicitly;
            out-of-window sends use the template above.
          </p>
        </template>

        <label
          for="binding-agent"
          class="block relative"
        >
          <span class="block text-xs text-fg-muted mb-1">agent</span>
          <input
            id="binding-agent"
            v-model="form.agentQuery"
            type="text"
            placeholder="type to search enabled agents"
            autocomplete="off"
            class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong
                   focus:outline-hidden focus:border-ring transition-colors"
            @focus="agentDropdownOpen = true"
            @blur="agentDropdownOpen = false"
            @input="onAgentQueryInput"
          >
          <ul
            v-if="agentDropdownOpen && filteredAgents.length"
            class="absolute z-10 left-0 right-0 mt-1 max-h-48 overflow-auto bg-surface-elevated
                   border border-border shadow-sm"
          >
            <li
              v-for="a in filteredAgents"
              :key="a.id"
            >
              <button
                type="button"
                class="w-full text-left px-3 py-1.5 text-sm text-fg-strong hover:bg-muted
                       cursor-pointer"
                @mousedown.prevent="selectAgent(a)"
              >
                {{ a.name }}
                <span class="text-xs text-fg-muted font-mono ml-2">{{ a.modelId }}</span>
              </button>
            </li>
          </ul>
          <p
            v-if="form.agentQuery && !form.agentId && !agentDropdownOpen"
            class="mt-1 text-xs text-amber-700 dark:text-amber-400"
          >
            Select an agent from the dropdown before saving.
          </p>
        </label>

        <div>
          <label
            for="binding-new-message-interrupts"
            class="flex items-center gap-2"
          >
            <input
              id="binding-new-message-interrupts"
              v-model="form.newMessageInterrupts"
              type="checkbox"
              aria-describedby="binding-new-message-interrupts-hint"
            >
            <span class="text-xs text-fg-muted">let new messages interrupt</span>
          </label>
          <p
            id="binding-new-message-interrupts-hint"
            class="mt-1 text-xs text-fg-muted"
          >
            A new message then stops the reply to the same person's last one, and one
            reply answers both. The stopped reply still costs what it used. When this is
            off, new messages wait.
          </p>
        </div>
      </div>

      <ApiErrorAlert
        :error="formError?.details ?? null"
        :headline="formError?.headline"
        class="mt-3"
      />

      <div class="flex items-center gap-2 mt-4">
        <button
          :disabled="saving || !canSave"
          class="px-4 py-1.5 bg-emerald-700 text-white text-sm font-medium
                 hover:bg-emerald-800 disabled:opacity-40 transition-colors"
          @click="save"
        >
          {{ saving ? 'Saving…' : 'Save' }}
        </button>
        <button
          class="px-4 py-1.5 text-sm text-fg-muted hover:text-fg-strong transition-colors"
          @click="closeModal"
        >
          Cancel
        </button>
        <!-- Always rendered: a status region announces a change to its text, not its own arrival. -->
        <p
          id="missing-credentials-hint"
          data-testid="missing-credentials-hint"
          role="status"
          class="text-xs text-amber-700 dark:text-amber-400"
        >
          {{ missingCredentialsHint }}
        </p>
      </div>
    </div>

    <!-- JCLAW-448: WhatsApp-Web QR pairing panel. Polls the binding's /qr
         endpoint and renders the rotating pairing string as a QR image locally
         (the raw string never leaves the browser). -->
    <div
      v-if="pairing"
      class="fixed inset-0 z-50 flex items-center justify-center bg-black/60 p-4"
      role="dialog"
      aria-modal="true"
      aria-label="Pair WhatsApp-Web number"
    >
      <!-- aria-modal does not stop Tab: the scope moves focus in, keeps it in, and gives it back to Pair on close. -->
      <FocusScope
        trapped
        loop
        as-child
      >
        <div class="w-full max-w-sm bg-surface-elevated border border-border p-6">
          <h2 class="text-sm font-medium text-fg-strong mb-1">
            Pair {{ pairing.agentName ?? 'binding' }}
          </h2>
          <p class="text-xs text-fg-muted mb-4">
            On the phone you want to link, open WhatsApp → Settings → Linked Devices →
            Link a Device, then scan this code. It refreshes every few seconds until
            you scan it.
          </p>

          <div class="flex flex-col items-center gap-3 min-h-[16rem] justify-center">
            <p
              v-if="pairConnected"
              class="text-sm text-emerald-700 dark:text-emerald-400 font-medium"
            >
              Connected ✓
            </p>
            <p
              v-else-if="pairError"
              data-testid="pair-error"
              class="text-xs text-red-700 dark:text-red-400 text-center"
            >
              {{ pairError }}
            </p>
            <img
              v-else-if="pairImageUrl"
              :src="pairImageUrl"
              alt="WhatsApp-Web pairing QR code"
              class="w-56 h-56 bg-white p-2"
            >
            <p
              v-else-if="!pairProblem"
              class="text-xs text-fg-muted"
            >
              Waiting for a pairing code…
            </p>
            <!-- Always rendered: a status region announces a change to its text, not its own arrival. Not <output>: that is form-associated and inline, the wrong semantics for a problem notice. -->
            <p
              data-testid="pair-problem"
              role="status"
              class="text-xs text-red-700 dark:text-red-400 text-center"
            >
              {{ pairProblemShown }}
            </p>
            <!-- Under the last QR, which may still scan. No headline: under one, the alert drops a failure's only line
                 when no error envelope came back. -->
            <ApiErrorAlert
              v-if="pairAlert"
              :error="pairAlert"
              class="text-center"
            />
          </div>

          <div class="flex justify-end mt-4">
            <button
              type="button"
              class="px-4 py-1.5 text-sm text-fg-muted hover:text-fg-strong transition-colors"
              @click="closePairing"
            >
              {{ pairConnected ? 'Close' : 'Cancel' }}
            </button>
          </div>
        </div>
      </FocusScope>
    </div>
  </div>
</template>
