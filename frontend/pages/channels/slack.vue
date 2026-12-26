<script setup lang="ts">
import {
  CheckIcon,
  ClipboardDocumentIcon,
  PencilIcon,
  TrashIcon,
} from '@heroicons/vue/24/outline'
import type { Agent, ApiErrorDetails, SlackBindingSummary } from '~/types/api'

// JCLAW-441: structured result of the per-binding health probe
// (POST /api/channels/slack/bindings/{id}/test) — Slack's auth.test.
interface ProbeResult {
  ok: boolean
  botUserId: string | null
  teamId: string | null
  teamName: string | null
  error: string | null
  scopeWarning?: string | null
}

const [{ data: bindings, refresh }, { data: agents }] = await Promise.all([
  useFetch<SlackBindingSummary[]>('/api/channels/slack/bindings'),
  useFetch<Agent[]>('/api/agents'),
])
useOfflineBotRefresh('/api/channels/slack/bindings', bindings)
// The Channels page's Funnel or WireGuard address, loaded lazily, only pre-fills the webhook URL.
const { defaultPublicBase } = usePublicBaseUrl()

const creating = ref(false)
const editing = ref<SlackBindingSummary | null>(null)

const { availableAgents } = useBindingAgents(agents, bindings, editing)

const { mutate, loading: saving, errorDetails: saveError } = useApiMutation()
// The card switch and delete: kept apart from the form's mutation so its error is not shown twice.
const { mutate: mutateBinding, errorDetails: bindingError } = useApiMutation()
const { confirm } = useConfirm()

interface BindingForm {
  // Secrets: required on create, blank-to-keep on edit (we never receive them).
  botToken: string
  signingSecret: string
  // JCLAW-351: inbound transport. HTTP = Events API webhook (needs signing secret +
  // public URL); SOCKET = Socket Mode WebSocket (needs the app-level token, no public URL).
  transport: string
  // JCLAW-351: app-level token (xapp-…) for Socket Mode. Write-only like the secrets.
  appToken: string
  agentId: number | null
  agentQuery: string
  // JCLAW-350: Slack user id (e.g. U012ABC) allowed to approve exec / dangerous-tool
  // requests via the interactivity endpoint. Optional — blank means no approval
  // surface (dangerous tools fall to the off-channel policy).
  ownerUserId: string
  // Editable public host (scheme + host, no path), e.g. https://host.ts.net. The
  // fixed path + binding id are appended to form the Events API Request URL.
  webhookBaseUrl: string
}

const emptyForm = (): BindingForm => ({
  botToken: '',
  signingSecret: '',
  transport: 'HTTP',
  appToken: '',
  agentId: null,
  agentQuery: '',
  ownerUserId: '',
  webhookBaseUrl: '',
})

const form = ref<BindingForm>(emptyForm())
const agentDropdownOpen = ref(false)
// The form's own copy of a refused save, so closing the form clears it while the mutation keeps its last error.
const formError = ref<ApiErrorDetails | null>(null)
// Each open, close and save calls begin(), so a save's token stays current only while the form it was sent from is the one
// open. The next form's Save still waits on the shared `saving` flag, so two binding writes never overlap (JF-1213).
const formStates = useLatestRequest()
// The binding whose save is in flight: its card's Edit would fill a form from the row the save is replacing.
const savingBindingId = ref<number | null>(null)
// A save that settled after its form was closed or replaced, reported here since that form is gone.
const lateSaveNotice = ref('')
// JCLAW-458: page-level non-blocking warning shown after a save when the bot token can't list
// channels for name-based delivery (missing channels:read/groups:read). Dismissible.
const scopeNotice = ref('')

const filteredAgents = computed(() => {
  const q = form.value.agentQuery.toLowerCase().trim()
  if (!q) return availableAgents.value
  return availableAgents.value.filter(a => a.name.toLowerCase().includes(q))
})

// JCLAW-354: the main agent has full filesystem/shell access, so a binding to it
// must set an owner user id (it's owner-locked at runtime, and the API rejects an
// owner-less main binding). Other agents keep it optional.
const selectedAgentIsMain = computed(() =>
  (agents.value ?? []).find(a => a.id === form.value.agentId)?.isMain ?? false)

const ownerRequired = computed(() =>
  selectedAgentIsMain.value && form.value.ownerUserId.trim().length === 0)

// Slack picks HTTP or Socket Mode from a switch in the Slack app's own settings, which saving
// a binding never touches, so a saved binding switched here needs that app changed by hand.
const transportSwitchedTo = computed(() => {
  if (!editing.value) return null
  const saved = editing.value.transport ?? 'HTTP'
  return form.value.transport === saved ? null : form.value.transport
})

// JCLAW-351: Socket Mode drops the public-URL + signing-secret requirement and instead
// authenticates the WebSocket with an app-level token.
const isSocket = computed(() => form.value.transport === 'SOCKET')

const canSave = computed(() => {
  if (!form.value.agentId) return false
  if (editing.value === null) {
    // botToken is always required on create.
    if (form.value.botToken.trim().length === 0) return false
    // Transport-specific inbound credential.
    if (isSocket.value) {
      if (form.value.appToken.trim().length === 0) return false
    }
    else if (form.value.signingSecret.trim().length === 0) {
      return false
    }
  }
  // Events API needs a public host for its Request URL; Socket Mode does not.
  if (!isSocket.value && form.value.webhookBaseUrl.trim().length === 0) return false
  // The main agent must be owner-locked.
  if (ownerRequired.value) return false
  return true
})

// The full Events API Request URL preview: editable base + the FIXED contract
// path (/api/webhooks/slack/{id}). Unlike Telegram, JClaw does NOT register this
// with Slack — the operator pastes it into the app's Event Subscriptions. The id
// is assigned on save, so this is empty while creating.
const fullRequestUrl = computed(() => {
  const base = form.value.webhookBaseUrl.trim().replace(/\/$/, '')
  if (!base) return ''
  const id = editing.value?.id
  return id ? `${base}/api/webhooks/slack/${id}` : ''
})

// JCLAW-350: the Interactivity Request URL is the Events URL + /interactive. The
// operator pastes it into the Slack app's Interactivity & Shortcuts settings so
// exec-approval button taps reach the binding's interactivity endpoint.
const fullInteractiveUrl = computed(() =>
  fullRequestUrl.value ? `${fullRequestUrl.value}/interactive` : '')

// Pre-fill the base when the form opens without one. Idempotent — won't clobber
// an edited base.
function prefillBase() {
  if (!form.value.webhookBaseUrl.trim()) {
    form.value.webhookBaseUrl = defaultPublicBase.value
  }
}

function openCreate() {
  formStates.begin()
  form.value = emptyForm()
  formError.value = null
  creating.value = true
  editing.value = null
  prefillBase()
}

function openEdit(binding: SlackBindingSummary) {
  formStates.begin()
  form.value = {
    botToken: '',
    signingSecret: '',
    transport: binding.transport ?? 'HTTP',
    appToken: '',
    agentId: binding.agentId,
    agentQuery: binding.agentName ?? '',
    ownerUserId: binding.ownerUserId ?? '',
    webhookBaseUrl: binding.webhookBaseUrl ?? '',
  }
  formError.value = null
  editing.value = binding
  creating.value = false
  prefillBase()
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

function bindingBody(): Record<string, unknown> {
  const body: Record<string, unknown> = {
    agentId: form.value.agentId,
    transport: form.value.transport,
    // Events API needs the public base; Socket Mode ignores it (send blank).
    webhookBaseUrl: isSocket.value ? '' : form.value.webhookBaseUrl.trim(),
    // Always send: a blank clears the stored owner (null) so approvals can be turned off.
    ownerUserId: form.value.ownerUserId.trim() || null,
  }
  // New bindings default to enabled=true; existing enabled state is preserved on
  // edit (the card toggle is the only control for it). Only send it on create so
  // a subsequent edit doesn't re-enable a binding the operator just disabled.
  if (!editing.value) body.enabled = true
  // Secrets/tokens: send only when provided. Blank leaves the stored value untouched.
  if (form.value.botToken.trim()) body.botToken = form.value.botToken.trim()
  if (form.value.signingSecret.trim()) body.signingSecret = form.value.signingSecret.trim()
  if (form.value.appToken.trim()) body.appToken = form.value.appToken.trim()
  return body
}

async function save() {
  if (!canSave.value) return
  formError.value = null
  const url = editing.value
    ? `/api/channels/slack/bindings/${editing.value.id}`
    : '/api/channels/slack/bindings'
  const method = editing.value ? 'PUT' : 'POST'
  const body = bindingBody()
  // As its card names it; a new binding has no card yet, so the agent picked in its form.
  const name = editing.value ? (editing.value.agentName ?? '(no agent)') : form.value.agentQuery
  const sentFrom = formStates.begin()
  savingBindingId.value = editing.value?.id ?? null
  const result = await mutate<SlackBindingSummary>(url, { method, body })
  savingBindingId.value = null
  const refused = saveError.value
  if (formStates.isCurrent(sentFrom)) {
    if (refused) {
      formError.value = refused
      return
    }
    closeModal()
  }
  else if (refused) {
    lateSaveNotice.value = lateBindingSaveNotice(name, refused)
    if (!saveOutcomeUnknown(refused)) return
  }
  // JCLAW-458: the binding saved, but surface a non-blocking scope warning if the bot token
  // can't resolve channels by name (the save would otherwise look clean and fail at delivery).
  // It names the binding: a late save sets it while another binding's form may be open.
  if (!refused) scopeNotice.value = result?.deliveryScopeWarning ? `${name}: ${result.deliveryScopeWarning}` : ''
  refresh()
}

async function toggleEnabled(binding: SlackBindingSummary) {
  const next = !binding.enabled
  const result = await mutateBinding(`/api/channels/slack/bindings/${binding.id}`, {
    method: 'PUT',
    body: { enabled: next },
  })
  if (result !== null) refresh()
}

async function remove(binding: SlackBindingSummary) {
  const ok = await confirm({
    title: 'Delete binding?',
    message: `Delete the Slack binding for ${binding.agentName ?? '?'}? Its webhook stops accepting events immediately.`,
    confirmText: 'Delete',
  })
  if (!ok) return
  const result = await mutateBinding(`/api/channels/slack/bindings/${binding.id}`, { method: 'DELETE' })
  if (result !== null) refresh()
}

// JCLAW-441: per-binding health probe. Calls auth.test so a bad/revoked token
// surfaces here rather than at the next send, and refreshes the cached bot id.
// Keyed by binding id so each card shows its own state.
const probing = ref<Set<number>>(new Set())
const probeResults = ref<Record<number, ProbeResult>>({})

async function testBinding(binding: SlackBindingSummary) {
  probing.value = new Set(probing.value).add(binding.id)
  // One mutation per call: the form's error is save()'s refusal, and two cards' probes can run at once.
  const probe = useApiMutation()
  try {
    const result = await probe.mutate<ProbeResult>(
      `/api/channels/slack/bindings/${binding.id}/test`,
      { method: 'POST' },
    )
    probeResults.value = {
      ...probeResults.value,
      [binding.id]: result ?? {
        ok: false,
        botUserId: null,
        teamId: null,
        teamName: null,
        error: probe.errorDetails.value?.message || null,
      },
    }
    if (result?.ok) refresh() // pick up the freshly cached botUserId/teamId
  }
  finally {
    const next = new Set(probing.value)
    next.delete(binding.id)
    probing.value = next
  }
}

// JCLAW-441: copy a setup value (Request URL, scopes, events) to the clipboard.
// `copied` holds the most-recently-copied value for a brief check mark.
const copied = ref('')
let copiedTimer: ReturnType<typeof setTimeout> | null = null
async function copyText(text: string) {
  try {
    await navigator.clipboard.writeText(text)
    copied.value = text
    if (copiedTimer) {
      clearTimeout(copiedTimer)
    }
    copiedTimer = setTimeout(() => {
      copied.value = ''
    }, 1500)
  }
  catch {
    // Clipboard unavailable (insecure context or denied) — no-op.
  }
}

// Static Slack-app setup values the operator transcribes into the dashboard —
// exactly the scopes/events the code uses (verified against app/): chat:write
// (post/edit replies + the off-thread draft loop), assistant:write (native
// chat.startStream + the "is typing…" status), files:read (download inbound
// shared files, JCLAW-344), files:write + im:write (upload generated files,
// JCLAW-345; im:write opens a DM channel for the upload, and for a proactive send
// that falls back to the owner user id, JCLAW-1018), channels:read + groups:read
// (conversations.list, to deliver to a channel by name), users:read (users.info,
// for the sender's name the Queue shows over a waiting message, since Slack's
// message events carry none, JF-1246), and each *:history so
// the matching message.* event is delivered. No app_mention: parseEvent handles
// only `message` events, so the bot reacts to messages in the channels it's
// invited to (via message.channels), not to app_mention events.
const SETUP_SCOPES = ['chat:write', 'assistant:write', 'files:read', 'files:write', 'im:write', 'channels:read', 'groups:read', 'users:read', 'channels:history', 'groups:history', 'im:history', 'mpim:history']
const SETUP_EVENTS = ['message.channels', 'message.groups', 'message.im', 'message.mpim']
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
          Slack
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

    <!-- JCLAW-458: scope warning surfaced after a save (bot can't list channels by name). -->
    <div
      v-if="scopeNotice"
      data-testid="scope-notice"
      class="mb-4 flex items-start gap-2 px-3 py-2 bg-amber-500/10 border border-amber-600/40 text-xs text-amber-700 dark:text-amber-300"
    >
      <span aria-hidden="true">⚠</span>
      <span class="flex-1">{{ scopeNotice }}</span>
      <button
        type="button"
        aria-label="Dismiss warning"
        class="text-amber-700 dark:text-amber-300 hover:text-amber-800 dark:hover:text-amber-200 bg-transparent border-0 cursor-pointer"
        @click="scopeNotice = ''"
      >
        ×
      </button>
    </div>

    <p class="text-xs text-fg-muted mb-6 max-w-2xl">
      Each binding pairs one Slack app (bot token + signing secret) with one agent,
      so multiple Slack bots can coexist — one per agent. An agent can back only one
      binding: agent memory is per-agent, so sharing an agent across workspaces would
      leak memories between them. Each binding gets its own Events API Request URL
      (it carries the binding id), which you paste into that app's Event Subscriptions.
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
              {{ b.transport === 'SOCKET' ? 'Socket Mode' : 'Events API' }}
            </dd>
          </div>
          <div class="flex justify-between gap-4">
            <dt>Workspace</dt>
            <dd class="font-mono text-fg-strong truncate">
              {{ b.teamId ?? '—' }}
            </dd>
          </div>
          <div class="flex justify-between gap-4">
            <dt>Bot user</dt>
            <dd class="font-mono text-fg-strong truncate">
              {{ b.botUserId ?? 'not probed' }}
            </dd>
          </div>
          <div
            v-if="b.ownerUserId"
            class="flex justify-between gap-4"
          >
            <dt>Owner</dt>
            <dd class="font-mono text-fg-strong truncate">
              {{ b.ownerUserId }}
            </dd>
          </div>
        </dl>

        <!-- The Events API Request URL to paste into this app's Event
             Subscriptions. Shown only once the binding is saved (it carries the
             binding id) and a public base is set. -->
        <div
          v-if="b.effectiveRequestUrl"
          class="mb-3 text-xs text-fg-muted space-y-2"
        >
          <div>
            <span class="block mb-1">Events API Request URL:</span>
            <div class="flex items-start gap-2">
              <code class="font-mono break-all text-emerald-700 dark:text-emerald-400">{{ b.effectiveRequestUrl }}</code>
              <button
                type="button"
                class="shrink-0 text-fg-muted transition-colors hover:text-emerald-700 dark:hover:text-emerald-400"
                :aria-label="copied === b.effectiveRequestUrl ? 'Copied' : 'Copy request URL'"
                @click="copyText(b.effectiveRequestUrl)"
              >
                <CheckIcon
                  v-if="copied === b.effectiveRequestUrl"
                  class="h-4 w-4 text-emerald-700 dark:text-emerald-400"
                />
                <ClipboardDocumentIcon
                  v-else
                  class="h-4 w-4"
                />
              </button>
            </div>
          </div>
          <div>
            <span class="block mb-1">Interactivity Request URL:</span>
            <div class="flex items-start gap-2">
              <code class="font-mono break-all text-emerald-700 dark:text-emerald-400">{{ `${b.effectiveRequestUrl}/interactive` }}</code>
              <button
                type="button"
                class="shrink-0 text-fg-muted transition-colors hover:text-emerald-700 dark:hover:text-emerald-400"
                :aria-label="copied === `${b.effectiveRequestUrl}/interactive` ? 'Copied' : 'Copy interactivity URL'"
                @click="copyText(`${b.effectiveRequestUrl}/interactive`)"
              >
                <CheckIcon
                  v-if="copied === `${b.effectiveRequestUrl}/interactive`"
                  class="h-4 w-4 text-emerald-700 dark:text-emerald-400"
                />
                <ClipboardDocumentIcon
                  v-else
                  class="h-4 w-4"
                />
              </button>
            </div>
          </div>
        </div>

        <div class="flex justify-end items-center gap-1">
          <button
            type="button"
            :disabled="probing.has(b.id)"
            title="Test binding — calls Slack auth.test"
            class="px-2 py-1 mr-auto text-xs text-fg-muted hover:text-fg-strong
                   border border-border transition-colors disabled:opacity-40
                   disabled:cursor-not-allowed"
            @click="testBinding(b)"
          >
            {{ probing.has(b.id) ? 'Testing…' : 'Test' }}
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
        <BotOfflineNotice
          v-if="b.offline"
          :offline="b.offline"
          :data-testid="`bot-offline-${b.id}`"
        />
        <!-- JCLAW-441: health-probe result. ok → green summary with the bot user
             + team; not-ok → the error reason. -->
        <div
          v-if="probeResults[b.id]"
          :data-testid="`probe-result-${b.id}`"
          class="mt-3 pt-3 border-t border-border text-xs"
        >
          <p
            v-if="probeResults[b.id]?.ok"
            class="text-emerald-700 dark:text-emerald-400"
          >
            OK — connected as
            <span class="font-mono text-fg-strong">{{ probeResults[b.id]?.botUserId ?? '?' }}</span>
            <span class="text-fg-muted"> in {{ probeResults[b.id]?.teamName ?? probeResults[b.id]?.teamId ?? '?' }}</span>
          </p>
          <p
            v-else
            class="text-red-700 dark:text-red-400"
          >
            {{ probeResults[b.id]?.error ?? 'Probe failed.' }}
          </p>
          <p
            v-if="probeResults[b.id]?.scopeWarning"
            :data-testid="`probe-scope-warning-${b.id}`"
            class="mt-1 text-amber-700 dark:text-amber-300"
          >
            {{ probeResults[b.id]?.scopeWarning }}
          </p>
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

      <div
        v-if="!editing"
        class="mb-4 p-3 border border-border text-xs text-fg-muted space-y-2"
      >
        <p class="text-fg-strong font-medium">
          How to create a Slack app and get its credentials
        </p>
        <ol class="list-decimal pl-5 space-y-1">
          <li>
            Create a Slack app at
            <a
              href="https://api.slack.com/apps"
              target="_blank"
              rel="noopener noreferrer"
              class="text-fg-strong underline hover:text-emerald-700 dark:hover:text-emerald-400"
            >api.slack.com/apps</a>
            (From scratch) in your workspace.
          </li>
          <li>
            OAuth &amp; Permissions: add every Bot Token Scope below, then Install
            to Workspace. Copy the Bot User OAuth Token
            (<code class="font-mono px-1 bg-muted text-fg-strong">xoxb-…</code>) into
            <code class="font-mono px-1 bg-muted text-fg-strong">botToken</code>.
          </li>
          <li>
            Basic Information → App Credentials: copy the Signing Secret into
            <code class="font-mono px-1 bg-muted text-fg-strong">signingSecret</code>.
          </li>
          <li>
            Pick an agent, set your public URL, and Save. The binding's Request URL
            (it includes the new binding's id) then appears on its card.
          </li>
          <li>
            Event Subscriptions: turn On, paste that Request URL, subscribe to every
            bot event below, and Save Changes. Leave Settings → Socket Mode off: while it
            is on, Slack sends nothing to the Request URL. App Home: enable the Messages tab and
            allow message sending. Agents &amp; AI Apps: enable the Assistant feature
            for the native "is typing…" indicator + streaming replies.
          </li>
          <li>
            Interactivity &amp; Shortcuts (optional, for exec approvals): turn On and
            paste the Interactivity Request URL (the Events URL with
            <code class="font-mono px-1 bg-muted text-fg-strong">/interactive</code>
            appended, shown on the binding's card). Then set the approver user id below
            so dangerous-tool requests prompt you with approve/deny buttons.
          </li>
        </ol>
        <p class="text-fg-muted">
          Lifecycle commands need no setup: in any conversation with the bot, type
          <code class="font-mono px-1 bg-muted text-fg-strong">!help</code>,
          <code class="font-mono px-1 bg-muted text-fg-strong">!reset</code>,
          <code class="font-mono px-1 bg-muted text-fg-strong">!new</code>, or
          <code class="font-mono px-1 bg-muted text-fg-strong">!stop</code>. Slack
          blocks <code class="font-mono px-1 bg-muted text-fg-strong">/</code> commands
          inside threads (including the Assistant pane), so JClaw uses a
          <code class="font-mono px-1 bg-muted text-fg-strong">!</code> prefix, which
          works everywhere.
        </p>
        <div class="text-fg-strong">
          OAuth &amp; Permissions → Bot Token Scopes
          <div
            data-testid="setup-scopes"
            class="mt-1 space-y-1"
          >
            <div
              v-for="v in SETUP_SCOPES"
              :key="v"
              class="flex items-start gap-2"
            >
              <code class="font-mono break-all text-emerald-700 dark:text-emerald-400">{{ v }}</code>
              <button
                type="button"
                class="shrink-0 text-fg-muted transition-colors hover:text-emerald-700 dark:hover:text-emerald-400"
                :aria-label="copied === v ? 'Copied' : `Copy ${v}`"
                @click="copyText(v)"
              >
                <CheckIcon
                  v-if="copied === v"
                  class="h-4 w-4 text-emerald-700 dark:text-emerald-400"
                />
                <ClipboardDocumentIcon
                  v-else
                  class="h-4 w-4"
                />
              </button>
            </div>
          </div>
        </div>
        <div class="text-fg-strong">
          Event Subscriptions → Subscribe to bot events
          <div class="mt-1 space-y-1">
            <div
              v-for="v in SETUP_EVENTS"
              :key="v"
              class="flex items-start gap-2"
            >
              <code class="font-mono break-all text-emerald-700 dark:text-emerald-400">{{ v }}</code>
              <button
                type="button"
                class="shrink-0 text-fg-muted transition-colors hover:text-emerald-700 dark:hover:text-emerald-400"
                :aria-label="copied === v ? 'Copied' : `Copy ${v}`"
                @click="copyText(v)"
              >
                <CheckIcon
                  v-if="copied === v"
                  class="h-4 w-4 text-emerald-700 dark:text-emerald-400"
                />
                <ClipboardDocumentIcon
                  v-else
                  class="h-4 w-4"
                />
              </button>
            </div>
          </div>
        </div>
      </div>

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
            <option value="HTTP">Events API (public URL)</option>
            <option value="SOCKET">Socket Mode (no public URL)</option>
          </select>
          <span
            v-if="isSocket"
            data-testid="transport-hint"
            class="mt-1 block text-xs text-fg-muted"
          >
            JClaw connects out to Slack over a WebSocket with the app-level token, so this
            needs no public Request URL or signing secret — good for a laptop / dev box.
            Turn Socket Mode on in the Slack app (Settings → Socket Mode): while it is off,
            Slack sends events to the Request URLs and none reach JClaw.
          </span>
          <span
            v-else
            data-testid="transport-hint"
            class="mt-1 block text-xs text-fg-muted"
          >
            Slack sends each event to this binding's Request URLs, so this needs the signing
            secret and a public HTTPS URL. Turn Socket Mode off in the Slack app (Settings →
            Socket Mode): while it is on, Slack sends events only over Socket Mode and none
            reach these URLs.
          </span>
        </label>

        <div
          v-if="transportSwitchedTo"
          data-testid="transport-switch-notice"
          class="border border-amber-500/60 bg-amber-500/10 p-3 text-xs text-amber-700 dark:text-amber-300 space-y-1"
        >
          <p class="font-medium">
            Changing the transport here changes nothing in the Slack app. Change it there to match:
          </p>
          <ol
            v-if="transportSwitchedTo === 'HTTP'"
            class="list-decimal pl-5 space-y-1"
          >
            <li>Settings → Socket Mode: turn Enable Socket Mode off.</li>
            <li>Event Subscriptions and Interactivity &amp; Shortcuts: paste the Request URLs shown below.</li>
            <li>Basic Information → App Credentials: the Signing Secret there must match signingSecret above.</li>
          </ol>
          <ol
            v-else
            class="list-decimal pl-5 space-y-1"
          >
            <li>Settings → Socket Mode: turn Enable Socket Mode on.</li>
            <li>Basic Information → App-Level Tokens: appToken above needs the connections:write scope.</li>
          </ol>
        </div>

        <div
          class="block"
        >
          <span class="block text-xs text-fg-muted mb-1">botToken</span>
          <SecretField
            :key="editing?.id ?? 'new'"
            v-model="form.botToken"
            form
            :saved="!!editing"
            input-id="binding-bot-token"
            label="botToken"
            placeholder="xoxb-…"
            input-class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong focus:outline-hidden focus:border-ring transition-colors"
          />
        </div>

        <div
          v-if="!isSocket"
          class="block"
        >
          <span class="block text-xs text-fg-muted mb-1">signingSecret</span>
          <SecretField
            :key="editing?.id ?? 'new'"
            v-model="form.signingSecret"
            form
            :saved="!!editing?.hasSigningSecret"
            input-id="binding-signing-secret"
            label="signingSecret"
            placeholder="App Credentials → Signing Secret"
            input-class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong focus:outline-hidden focus:border-ring transition-colors"
          />
        </div>

        <div
          v-if="isSocket"
          class="block"
        >
          <span class="block text-xs text-fg-muted mb-1">appToken</span>
          <SecretField
            :key="editing?.id ?? 'new'"
            v-model="form.appToken"
            form
            :saved="!!editing?.hasAppToken"
            input-id="binding-app-token"
            label="appToken"
            placeholder="xapp-…"
            input-class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong focus:outline-hidden focus:border-ring transition-colors"
          />
          <span class="mt-1 block text-xs text-fg-muted">
            App-level token with the
            <code class="font-mono px-1 bg-muted text-fg-strong">connections:write</code>
            scope (Basic Information → App-Level Tokens). Enable Socket Mode in the app
            first; you still subscribe to bot events, but no Request URL is needed.
          </span>
        </div>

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

        <label
          for="binding-owner-user-id"
          class="block"
        >
          <span class="block text-xs text-fg-muted mb-1">
            owner user id {{ selectedAgentIsMain ? '(required for main)' : '(optional)' }}
          </span>
          <input
            id="binding-owner-user-id"
            v-model="form.ownerUserId"
            type="text"
            placeholder="U012ABCDEF"
            class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong
                   focus:outline-hidden focus:border-ring transition-colors"
          >
          <span class="mt-1 block text-xs text-fg-muted">
            Your Slack user id. Set it and the bot is private to you — only you can reach
            it (in DMs, and in channels by @mentioning it); everyone else is ignored. It's
            also the approver for exec / dangerous-tool requests. Leave it blank and the
            bot is shared — anyone can DM it, and any channel member can reach it by
            @mention. Find it in your Slack profile → ⋮ → Copy member ID.
          </span>
          <p
            v-if="ownerRequired"
            class="mt-1 text-xs text-amber-700 dark:text-amber-400"
          >
            The main agent has full filesystem and shell access. An owner is required so
            only you can reach it — others are blocked entirely.
          </p>
        </label>

        <template v-if="!isSocket">
          <label
            for="binding-webhook-base"
            class="block"
          >
            <span class="block text-xs text-fg-muted mb-1">Public URL</span>
            <input
              id="binding-webhook-base"
              v-model="form.webhookBaseUrl"
              type="url"
              placeholder="https://your-host.example.com"
              class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong
                   focus:outline-hidden focus:border-ring transition-colors"
            >
          </label>

          <div
            v-if="fullRequestUrl"
            class="text-xs text-fg-muted space-y-2"
          >
            <div class="space-y-1">
              <span class="block">Events API Request URL — paste this into the Slack app's Event Subscriptions:</span>
              <div class="flex items-start gap-2">
                <code class="font-mono break-all text-emerald-700 dark:text-emerald-400">{{ fullRequestUrl }}</code>
                <button
                  type="button"
                  class="shrink-0 text-fg-muted transition-colors hover:text-emerald-700 dark:hover:text-emerald-400"
                  :aria-label="copied === fullRequestUrl ? 'Copied' : 'Copy request URL'"
                  @click="copyText(fullRequestUrl)"
                >
                  <CheckIcon
                    v-if="copied === fullRequestUrl"
                    class="h-4 w-4 text-emerald-700 dark:text-emerald-400"
                  />
                  <ClipboardDocumentIcon
                    v-else
                    class="h-4 w-4"
                  />
                </button>
              </div>
            </div>
            <div class="space-y-1">
              <span class="block">Interactivity Request URL — paste this into Interactivity &amp; Shortcuts (needed for exec approvals):</span>
              <div class="flex items-start gap-2">
                <code class="font-mono break-all text-emerald-700 dark:text-emerald-400">{{ fullInteractiveUrl }}</code>
                <button
                  type="button"
                  class="shrink-0 text-fg-muted transition-colors hover:text-emerald-700 dark:hover:text-emerald-400"
                  :aria-label="copied === fullInteractiveUrl ? 'Copied' : 'Copy interactivity URL'"
                  @click="copyText(fullInteractiveUrl)"
                >
                  <CheckIcon
                    v-if="copied === fullInteractiveUrl"
                    class="h-4 w-4 text-emerald-700 dark:text-emerald-400"
                  />
                  <ClipboardDocumentIcon
                    v-else
                    class="h-4 w-4"
                  />
                </button>
              </div>
            </div>
          </div>
          <p
            v-else-if="!form.webhookBaseUrl.trim()"
            class="text-xs text-amber-700 dark:text-amber-400"
          >
            Enter your public HTTPS URL — or turn on Tailscale Funnel or WireGuard on the
            Channels page — so Slack can reach this binding's Request URL.
          </p>
          <p
            v-else
            class="text-xs text-fg-muted"
          >
            The full Request URL is generated when you save (it includes the new
            binding's id), then shown on the binding's card to copy into Slack.
          </p>
        </template>
      </div>

      <ApiErrorAlert
        :error="formError"
        class="mt-3"
      />

      <div class="flex gap-2 mt-4">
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
      </div>
    </div>
  </div>
</template>
