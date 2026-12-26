<script setup lang="ts">
import { CheckIcon, ClipboardDocumentIcon } from '@heroicons/vue/24/outline'
import type { BotOffline, SlackBindingSummary, TelegramBindingSummary, WhatsAppBindingSummary } from '~/types/api'
import { compactTime } from '~/utils/compact-time'
import type { WireGuardStatus } from '~/composables/useWireGuardStatus'

const [
  { data: telegramBindings, refresh: refreshBindings },
  { data: slackBindings, refresh: refreshSlackBindings },
  { data: whatsappBindings, refresh: refreshWhatsappBindings },
] = await Promise.all([
  useFetch<TelegramBindingSummary[]>('/api/channels/telegram/bindings'),
  useFetch<SlackBindingSummary[]>('/api/channels/slack/bindings'),
  useFetch<WhatsAppBindingSummary[]>('/api/channels/whatsapp/bindings'),
])
useOfflineBotRefresh('/api/channels/telegram/bindings', telegramBindings)
useOfflineBotRefresh('/api/channels/slack/bindings', slackBindings)

// Funnel status loads lazily (it shells out to `tailscale status`, ~400ms) so it
// never gates the page render; shared across the channel pages via the composable.
const { data: tailscale, refresh: refreshTailscale, status: tailscaleStatus } = useTailscaleStatus()

const { mutate, errorDetails: funnelError } = useApiMutation()

const { data: wireguard, refresh: refreshWireGuard, status: wireguardStatus } = useWireGuardStatus()
const { mutate: mutateWireGuard, errorDetails: wireguardError } = useApiMutation()

// JCLAW-84: app-level Tailscale Funnel toggle. Exposes this whole instance (one
// port serves every channel webhook), so it's one switch, not per-channel.
const tailscaleToggling = ref(false)
// Enabling requires Tailscale to be installed AND connected (available); the
// disable direction stays clickable so a broken Tailscale can't trap the
// toggle in the on state.
const funnelEnableBlocked = computed(() =>
  !tailscale.value?.enabled && !tailscale.value?.available)
const tailscaleMissing = computed(() => tailscale.value?.installed === false)
// With no Tailscale there is nothing to switch on; a switch left on keeps its button so it can be turned off.
const funnelSwitchHidden = computed(() => tailscaleMissing.value && !tailscale.value?.enabled)
const funnelBadge = computed(() => {
  if (tailscaleStatus.value === 'pending') return 'checking…'
  if (tailscale.value?.enabled) return tailscale.value.available ? 'active' : 'enabled (unavailable)'
  return tailscaleMissing.value ? 'not installed' : 'off'
})
async function toggleTailscale() {
  tailscaleToggling.value = true
  const next = !(tailscale.value?.enabled ?? false)
  const result = await mutate('/api/tailscale', { method: 'POST', body: { enabled: next } })
  tailscaleToggling.value = false
  if (result !== null) {
    refreshTailscale()
    // Turning Funnel on turns WireGuard off.
    if (next) refreshWireGuard()
  }
}

// JF-800: the other public address. A proxy on a WireGuard peer forwards /api/webhooks/ to this
// instance; the card holds its base URL and shows whether a request sent there comes back.
const wireguardUrl = ref('')
watch(() => wireguard.value?.publicBaseUrl, (url) => {
  if (url && !wireguardUrl.value) wireguardUrl.value = url
}, { immediate: true })
const wireguardWorking = ref(false)
async function postWireGuard(enabled: boolean) {
  wireguardWorking.value = true
  const url = wireguardUrl.value.trim()
  const result = await mutateWireGuard<WireGuardStatus>('/api/wireguard', {
    method: 'POST',
    body: url ? { enabled, publicBaseUrl: url } : { enabled },
  })
  wireguardWorking.value = false
  if (result !== null) {
    wireguard.value = result
    // Turning WireGuard on turns Funnel off.
    if (enabled) refreshTailscale()
  }
}
const wireguardBadge = computed(() => {
  if (!wireguard.value && wireguardStatus.value === 'pending') return 'checking…'
  switch (wireguard.value?.state) {
    case 'answering': return 'answering'
    case 'not_answering': return 'not answering'
    case 'unchecked': return 'not checked yet'
    default: return 'off'
  }
})
const wireguardSince = computed(() => {
  const since = wireguard.value?.since
  return since ? compactTime(since, Date.now()) : ''
})

// The card reports an address that stops answering, or answers again, without a reload.
let wireguardPoll: ReturnType<typeof setInterval> | null = null
function stopWireGuardPoll() {
  if (wireguardPoll) clearInterval(wireguardPoll)
  wireguardPoll = null
}
watch(() => wireguard.value?.enabled, (on) => {
  stopWireGuardPoll()
  if (on) wireguardPoll = setInterval(() => refreshWireGuard(), 60_000)
}, { immediate: true })
onDeactivated(stopWireGuardPoll)
onBeforeUnmount(stopWireGuardPoll)

const publicUrlCopied = ref(false)
let publicUrlCopiedTimer: ReturnType<typeof setTimeout> | null = null
async function copyPublicUrl() {
  const url = tailscale.value?.publicUrl
  if (!url) return
  try {
    await navigator.clipboard.writeText(url)
    publicUrlCopied.value = true
    if (publicUrlCopiedTimer) clearTimeout(publicUrlCopiedTimer)
    publicUrlCopiedTimer = setTimeout(() => {
      publicUrlCopied.value = false
    }, 1500)
  }
  catch {
    // Clipboard unavailable (insecure context or denied) — no-op.
  }
}

// JCLAW-444: WhatsApp has per-agent bindings too, but reports no bot as offline.
function bindingBadge(bindings: { enabled: boolean, offline?: BotOffline | null }[] | null | undefined) {
  const enabled = (bindings ?? []).filter(b => b.enabled)
  if (!enabled.length) return { text: 'not configured', color: 'text-fg-muted' }
  const offline = enabled.filter(b => b.offline).length
  const active = enabled.length - offline
  if (!offline) return { text: `${active} active`, color: 'text-green-700 dark:text-green-400' }
  return {
    text: active ? `${active} active, ${offline} offline` : `${offline} offline`,
    color: 'text-red-700 dark:text-red-400',
  }
}
const telegramBadge = computed(() => bindingBadge(telegramBindings.value))
const slackBadge = computed(() => bindingBadge(slackBindings.value))
const whatsappBadge = computed(() => bindingBadge(whatsappBindings.value))

// Re-pull the bindings summaries when the user returns from a detail page so the
// per-channel badges reflect any add/remove they did there.
onActivated(() => {
  refreshBindings()
  refreshSlackBindings()
  refreshWhatsappBindings()
  refreshWireGuard()
})
</script>

<template>
  <div>
    <h1 class="text-lg font-semibold text-fg-strong mb-6">
      Channels
    </h1>

    <div
      class="grid grid-cols-1 md:grid-cols-3 gap-4 mb-6"
      data-tour="channel-list"
    >
      <NuxtLink
        to="/channels/telegram"
        class="bg-surface-elevated border border-border p-4 block hover:border-ring transition-colors"
      >
        <div class="flex items-center justify-between mb-3">
          <h2 class="text-sm font-medium text-fg-strong">
            Telegram
          </h2>
          <span
            :class="telegramBadge.color"
            class="text-xs font-mono"
          >{{ telegramBadge.text }}</span>
        </div>
        <span class="text-xs text-fg-muted">
          Manage bindings →
        </span>
      </NuxtLink>

      <NuxtLink
        to="/channels/slack"
        class="bg-surface-elevated border border-border p-4 block hover:border-ring transition-colors"
      >
        <div class="flex items-center justify-between mb-3">
          <h2 class="text-sm font-medium text-fg-strong">
            Slack
          </h2>
          <span
            :class="slackBadge.color"
            class="text-xs font-mono"
          >{{ slackBadge.text }}</span>
        </div>
        <span class="text-xs text-fg-muted">
          Manage bindings →
        </span>
      </NuxtLink>

      <NuxtLink
        to="/channels/whatsapp"
        class="bg-surface-elevated border border-border p-4 block hover:border-ring transition-colors"
      >
        <div class="flex items-center justify-between mb-3">
          <h2 class="text-sm font-medium text-fg-strong">
            WhatsApp
          </h2>
          <span
            :class="whatsappBadge.color"
            class="text-xs font-mono"
          >{{ whatsappBadge.text }}</span>
        </div>
        <span class="text-xs text-fg-muted">
          Manage bindings →
        </span>
      </NuxtLink>
    </div>

    <div
      class="bg-surface-elevated border border-border p-4 mb-6"
      data-tour="tailscale-funnel"
    >
      <div class="flex items-center justify-between mb-2">
        <h2 class="text-sm font-medium text-fg-strong">
          Public access — Tailscale Funnel
        </h2>
        <span
          :class="tailscale?.enabled && tailscale?.available ? 'text-green-700 dark:text-green-400' : 'text-fg-muted'"
          class="text-xs font-mono"
          data-testid="funnel-badge"
        >{{ funnelBadge }}</span>
      </div>
      <ApiErrorAlert
        :error="funnelError"
        class="mb-3"
      />
      <p class="text-xs text-fg-muted mb-3">
        Exposes this JClaw instance to the public internet over HTTPS via Tailscale
        Funnel, so webhook channels (e.g. the Slack Events API) get a reachable
        Request URL with no manual tunnel. One switch covers every channel — Funnel
        publishes the whole port.
      </p>
      <div
        v-if="tailscale?.publicUrl"
        class="flex items-start gap-2 text-xs text-fg-muted mb-3"
      >
        <span class="shrink-0">Public URL:</span>
        <a
          :href="tailscale.publicUrl"
          target="_blank"
          rel="noopener noreferrer"
          class="font-mono break-all text-fg-strong underline hover:text-emerald-700 dark:hover:text-emerald-400"
        >{{ tailscale.publicUrl }}</a>
        <button
          type="button"
          class="shrink-0 text-fg-muted transition-colors hover:text-emerald-700 dark:hover:text-emerald-400"
          :aria-label="publicUrlCopied ? 'Copied' : 'Copy public URL'"
          @click="copyPublicUrl"
        >
          <CheckIcon
            v-if="publicUrlCopied"
            class="h-4 w-4 text-emerald-700 dark:text-emerald-400"
          />
          <ClipboardDocumentIcon
            v-else
            class="h-4 w-4"
          />
        </button>
      </div>
      <p
        v-if="tailscaleMissing"
        class="text-xs text-amber-700 dark:text-amber-400 mb-3"
        data-testid="tailscale-not-installed"
      >
        Tailscale is not installed on this computer. To use Funnel, install it from
        <a
          href="https://tailscale.com/download"
          target="_blank"
          rel="noopener noreferrer"
          class="underline hover:text-emerald-700 dark:hover:text-emerald-400"
        >tailscale.com/download</a>, sign in, then reload this page.
      </p>
      <p
        v-else-if="tailscale?.error"
        class="text-xs text-amber-700 dark:text-amber-400 mb-3"
      >
        {{ tailscale?.error }}
        <span
          v-if="tailscale?.enabled"
          class="block text-fg-muted mt-1"
        >The funnel will resume automatically when Tailscale reconnects.</span>
      </p>
      <p
        v-if="!funnelSwitchHidden && !tailscale?.enabled && wireguard?.enabled"
        class="text-xs text-fg-muted mb-3"
      >
        WireGuard is on. Enabling Funnel turns WireGuard off.
      </p>
      <button
        v-if="!funnelSwitchHidden"
        :disabled="tailscaleToggling || funnelEnableBlocked"
        class="px-4 py-1.5 text-sm font-medium border disabled:opacity-40 disabled:cursor-not-allowed transition-colors"
        :class="tailscale?.enabled
          ? 'border-input text-fg-strong hover:border-ring hover:bg-muted'
          : 'border-emerald-600 bg-emerald-700 text-white hover:bg-emerald-800'"
        @click="toggleTailscale"
      >
        {{ tailscaleToggling ? 'Working...' : (tailscale?.enabled ? 'Disable Funnel' : 'Enable Funnel') }}
      </button>
    </div>

    <div
      class="bg-surface-elevated border border-border p-4 mb-6"
      data-testid="wireguard-card"
    >
      <div class="flex items-center justify-between mb-2">
        <h2 class="text-sm font-medium text-fg-strong">
          Public access — WireGuard
        </h2>
        <span
          :class="wireguard?.state === 'answering' ? 'text-green-700 dark:text-green-400'
            : (wireguard?.state === 'not_answering' ? 'text-amber-700 dark:text-amber-400' : 'text-fg-muted')"
          class="text-xs font-mono"
          data-testid="wireguard-badge"
        >{{ wireguardBadge }}</span>
      </div>
      <ApiErrorAlert
        :error="wireguardError"
        class="mb-3"
      />
      <p class="text-xs text-fg-muted mb-3">
        Gives this JClaw instance a public HTTPS address through a reverse proxy on a
        WireGuard peer that has a public name. The proxy forwards
        <code class="font-mono px-1 bg-muted text-fg-strong">/api/webhooks/</code> over the
        tunnel to this instance, so webhook channels get a reachable URL. Keep the tunnel
        running in WireGuard: JClaw only restarts it when its server's address changes.
      </p>
      <p
        v-if="wireguard?.installed === false && wireguard.state !== 'answering'"
        class="text-xs text-amber-700 dark:text-amber-400 mb-3"
        data-testid="wireguard-not-installed"
      >
        WireGuard was not found on this computer. That is fine when the tunnel ends on your
        router or on another computer that forwards to this one. Otherwise, install it from
        <a
          href="https://www.wireguard.com/install/"
          target="_blank"
          rel="noopener noreferrer"
          class="underline hover:text-emerald-700 dark:hover:text-emerald-400"
        >wireguard.com/install</a>.
      </p>
      <label
        for="wireguard-public-url"
        class="block mb-3"
      >
        <span class="block text-xs text-fg-muted mb-1">Public base URL</span>
        <input
          id="wireguard-public-url"
          v-model="wireguardUrl"
          type="url"
          placeholder="https://jclaw.example.com"
          class="w-full px-3 py-2 bg-muted border border-input text-sm text-fg-strong
                 focus:outline-hidden focus:border-ring transition-colors"
        >
      </label>
      <p
        v-if="wireguard?.state === 'answering'"
        class="text-xs text-fg-muted mb-3"
      >
        <a
          :href="wireguard.publicBaseUrl ?? undefined"
          target="_blank"
          rel="noopener noreferrer"
          class="font-mono break-all text-fg-strong underline hover:text-emerald-700 dark:hover:text-emerald-400"
        >{{ wireguard.publicBaseUrl }}</a>
        reaches this JClaw{{ wireguardSince ? `, answering since ${wireguardSince}` : '' }}.
      </p>
      <p
        v-else-if="wireguard?.state === 'not_answering'"
        class="text-xs text-amber-700 dark:text-amber-400 mb-3"
      >
        {{ wireguard.reason }}
        <span class="block text-fg-muted mt-1">{{ wireguardSince ? `Not answering since ${wireguardSince}. ` : '' }}JClaw checks again every minute.</span>
      </p>
      <p
        v-if="!wireguard?.enabled && tailscale?.enabled"
        class="text-xs text-fg-muted mb-3"
      >
        Tailscale Funnel is on. Enabling WireGuard turns Funnel off.
      </p>
      <div class="flex gap-2">
        <button
          :disabled="wireguardWorking || (!wireguard?.enabled && !wireguardUrl.trim())"
          class="px-4 py-1.5 text-sm font-medium border disabled:opacity-40 disabled:cursor-not-allowed transition-colors"
          :class="wireguard?.enabled
            ? 'border-input text-fg-strong hover:border-ring hover:bg-muted'
            : 'border-emerald-600 bg-emerald-700 text-white hover:bg-emerald-800'"
          @click="postWireGuard(!(wireguard?.enabled ?? false))"
        >
          {{ wireguardWorking ? 'Working...' : (wireguard?.enabled ? 'Disable WireGuard' : 'Enable WireGuard') }}
        </button>
        <button
          v-if="wireguard?.enabled"
          :disabled="wireguardWorking || !wireguardUrl.trim()"
          class="px-4 py-1.5 text-sm font-medium border border-input text-fg-strong hover:border-ring hover:bg-muted
                 disabled:opacity-40 disabled:cursor-not-allowed transition-colors"
          @click="postWireGuard(true)"
        >
          Save and check
        </button>
      </div>
    </div>
  </div>
</template>
