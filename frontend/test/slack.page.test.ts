import { afterEach, describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import { setResponseStatus } from 'h3'
import { nextTick } from 'vue'
import Slack from '~/pages/channels/slack.vue'

// JCLAW-441: per-agent Slack bindings. The Events API Request URL is base +
// /api/webhooks/slack/{id} — operator-pasted (not auto-registered like Telegram).
// The base pre-fills from the Tailscale Funnel (or a public origin), else blank.

const AGENT = { id: 1, name: 'main', enabled: true, isMain: true, modelProvider: 'openrouter', modelId: 'gpt-4.1' }

function binding(overrides: Record<string, unknown> = {}) {
  return {
    id: 7,
    agentId: 1,
    agentName: 'main',
    ownerUserId: null,
    transport: 'HTTP',
    webhookBaseUrl: null,
    effectiveRequestUrl: null,
    hasSigningSecret: true,
    hasAppToken: false,
    botUserId: null,
    teamId: null,
    enabled: true,
    replyToMode: null,
    createdAt: null,
    updatedAt: null,
    offline: null,
    ...overrides,
  }
}

let bindingsResponse: unknown[] = []
let bindingsReads = 0
// Answers a read of the bindings with a 503, as while JClaw restarts.
let bindingsDown = false
let tailscaleResponse: Record<string, unknown> = {}
let wireguardResponse: Record<string, unknown> = {}
// The next probe response the test endpoint returns (Slack auth.test shape), and how many probes reached it.
let probeResponse: Record<string, unknown> = {}
let probeCalls = 0

registerEndpoint('/api/agents', () => [AGENT])
registerEndpoint('/api/channels/slack/bindings', (event) => {
  bindingsReads++
  if (!bindingsDown) return bindingsResponse
  setResponseStatus(event, 503)
  return { type: 'error', code: 'unavailable', message: 'restarting' }
})
registerEndpoint('/api/tailscale', () => tailscaleResponse)
registerEndpoint('/api/wireguard', () => wireguardResponse)
registerEndpoint('/api/channels/slack/bindings/7/test', {
  method: 'POST',
  handler: () => {
    probeCalls++
    return probeResponse
  },
})

beforeEach(() => {
  // useFetch caches by URL across mounts; clear so each test re-fetches.
  clearNuxtData()
  bindingsResponse = []
  bindingsReads = 0
  bindingsDown = false
  tailscaleResponse = { enabled: true, available: true, publicUrl: 'https://jclaw.tnet.ts.net', error: null }
  wireguardResponse = { enabled: false, publicBaseUrl: null, state: 'off', reason: null, checkedAt: null, since: null }
  probeResponse = {}
  probeCalls = 0
})

describe('slack bindings page — Request URL + setup (JCLAW-441)', () => {
  it('shows the Events API Request URL with a copy button on a saved binding card', async () => {
    bindingsResponse = [binding({
      id: 7,
      webhookBaseUrl: 'https://jclaw.tnet.ts.net',
      effectiveRequestUrl: 'https://jclaw.tnet.ts.net/api/webhooks/slack/7',
      teamId: 'T123',
      botUserId: 'UBOT',
    })]
    const c = await mountSuspended(Slack)
    expect(c.text()).toContain('https://jclaw.tnet.ts.net/api/webhooks/slack/7')
    const copyBtn = c.findAll('button')
      .find(b => (b.attributes('aria-label') ?? '').startsWith('Copy request URL'))
    expect(copyBtn).toBeDefined()
    // JCLAW-350: the interactivity URL (Events URL + /interactive) also appears,
    // with its own copy button, for wiring Slack's Interactivity & Shortcuts.
    expect(c.text()).toContain('https://jclaw.tnet.ts.net/api/webhooks/slack/7/interactive')
    const interactiveCopy = c.findAll('button')
      .find(b => (b.attributes('aria-label') ?? '').startsWith('Copy interactivity URL'))
    expect(interactiveCopy).toBeDefined()
  })

  it('pre-fills the public base and builds the full Request URL when editing (funnel live)', async () => {
    bindingsResponse = [binding({ id: 7, webhookBaseUrl: null })]
    const c = await mountSuspended(Slack)
    // The form takes its base from the funnel's status when it opens, so that read has to have answered first.
    await flushPromises()
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    // Base pre-filled from the funnel; full URL built with the binding id.
    const base = c.find('#binding-webhook-base').element as HTMLInputElement
    expect(base.value).toBe('https://jclaw.tnet.ts.net')
    expect(c.text()).toContain('https://jclaw.tnet.ts.net/api/webhooks/slack/7')
  })

  it('prompts for a public URL when the funnel is off and the origin is not public', async () => {
    tailscaleResponse = { enabled: false, available: false, publicUrl: null, error: null }
    bindingsResponse = [binding({ id: 7, webhookBaseUrl: null })]
    const c = await mountSuspended(Slack)
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    const base = c.find('#binding-webhook-base').element as HTMLInputElement
    expect(base.value).toBe('') // jsdom origin is http://localhost → not public
    expect(c.text()).toContain('Enter your public HTTPS URL — or turn on Tailscale Funnel or WireGuard on the Channels page')
  })

  // JF-800: the base comes from whichever Public access card is on.
  it('pre-fills the WireGuard address when the WireGuard card is on', async () => {
    tailscaleResponse = { enabled: false, available: true, publicUrl: 'https://jclaw.tnet.ts.net', error: null }
    wireguardResponse = { enabled: true, publicBaseUrl: 'https://jclaw.example.com', state: 'answering', reason: null, checkedAt: null, since: null }
    bindingsResponse = [binding({ id: 7, webhookBaseUrl: null })]
    const c = await mountSuspended(Slack)
    await flushPromises()
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    const base = c.find('#binding-webhook-base').element as HTMLInputElement
    expect(base.value).toBe('https://jclaw.example.com')
    expect(c.text()).toContain('https://jclaw.example.com/api/webhooks/slack/7')
  })

  it('pre-fills nothing from a WireGuard address whose card is off', async () => {
    tailscaleResponse = { enabled: false, available: false, publicUrl: null, error: null }
    wireguardResponse = { enabled: false, publicBaseUrl: 'https://jclaw.example.com', state: 'off', reason: null, checkedAt: null, since: null }
    bindingsResponse = [binding({ id: 7, webhookBaseUrl: null })]
    const c = await mountSuspended(Slack)
    await flushPromises()
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    expect((c.find('#binding-webhook-base').element as HTMLInputElement).value).toBe('')
  })

  it('renders the Slack setup guidance (scopes + events) and secret fields on create', async () => {
    const c = await mountSuspended(Slack)
    const newBtn = c.findAll('button').find(b => b.text() === '+ New binding')
    expect(newBtn).toBeTruthy()
    await newBtn!.trigger('click')
    await nextTick()
    const text = c.text()
    expect(text).toContain('chat:write')
    expect(text).toContain('assistant:write')
    expect(text).toContain('files:read')
    expect(text).toContain('files:write')
    expect(text).toContain('message.im')
    expect(text).toContain('message.channels')
    // Both required secret fields are present on create.
    expect(c.find('#binding-bot-token').exists()).toBe(true)
    expect(c.find('#binding-signing-secret').exists()).toBe(true)
    // JCLAW-350: the optional approver-user-id field + the Interactivity setup step.
    expect(c.find('#binding-owner-user-id').exists()).toBe(true)
    expect(text).toContain('Interactivity')
    // JCLAW-349: the lifecycle-command note (! prefix, since Slack blocks / in threads).
    expect(text).toContain('!reset')
  })

  it('lists every bot token scope JClaw uses, users:read for the Queue\'s sender names among them (JF-1246)', async () => {
    const c = await mountSuspended(Slack)
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    const scopes = c.find('[data-testid="setup-scopes"]')
    expect(scopes.findAll('code').map(code => code.text())).toEqual([
      'chat:write', 'assistant:write', 'files:read', 'files:write', 'im:write', 'channels:read', 'groups:read',
      'users:read', 'channels:history', 'groups:history', 'im:history', 'mpim:history',
    ])
    expect(scopes.find('[aria-label="Copy users:read"]').exists()).toBe(true)
  })

  it('shows the owner user id on the card when set', async () => {
    bindingsResponse = [binding({ id: 7, ownerUserId: 'UOWNER123', botUserId: 'UBOT' })]
    const c = await mountSuspended(Slack)
    expect(c.text()).toContain('Owner')
    expect(c.text()).toContain('UOWNER123')
  })

  it('requires an owner for a main-agent binding and blocks save until set', async () => {
    // AGENT (id 1) is the main agent; its binding has no owner.
    bindingsResponse = [binding({ id: 7, ownerUserId: null })]
    const c = await mountSuspended(Slack)
    await flushPromises() // funnel status is lazy now — let it resolve before interacting
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    // The warning shows and Save is disabled while the owner is blank.
    expect(c.text()).toContain('full filesystem and shell access')
    const saveBtn = c.findAll('button').find(b => b.text() === 'Save')
    expect(saveBtn!.attributes('disabled')).toBeDefined()
    // Entering an owner clears the block.
    await c.find('#binding-owner-user-id').setValue('UOWNER123')
    await nextTick()
    expect(saveBtn!.attributes('disabled')).toBeUndefined()
  })

  it('switches to Socket Mode: app token replaces the signing secret + public URL (JCLAW-351)', async () => {
    const c = await mountSuspended(Slack)
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    // HTTP default: signing secret + public URL present, no app token.
    expect(c.find('#binding-signing-secret').exists()).toBe(true)
    expect(c.find('#binding-webhook-base').exists()).toBe(true)
    expect(c.find('#binding-app-token').exists()).toBe(false)
    // Switch to Socket Mode.
    await c.find('#binding-transport').setValue('SOCKET')
    await nextTick()
    expect(c.find('#binding-app-token').exists()).toBe(true)
    expect(c.find('#binding-signing-secret').exists()).toBe(false)
    expect(c.find('#binding-webhook-base').exists()).toBe(false)
  })

  it('shows the transport on the card (JCLAW-351)', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'SOCKET' })]
    const c = await mountSuspended(Slack)
    expect(c.text()).toContain('Socket Mode')
  })
})

describe('slack bindings page — the Slack app\'s Socket Mode switch matches the transport (JF-855)', () => {
  const EVENTS_HINT = 'Slack sends each event to this binding\'s Request URLs, so this needs the signing secret '
    + 'and a public HTTPS URL. Turn Socket Mode off in the Slack app (Settings → Socket Mode): while it is on, '
    + 'Slack sends events only over Socket Mode and none reach these URLs.'
  const SOCKET_HINT = 'JClaw connects out to Slack over a WebSocket with the app-level token, so this needs no '
    + 'public Request URL or signing secret — good for a laptop / dev box. Turn Socket Mode on in the Slack app '
    + '(Settings → Socket Mode): while it is off, Slack sends events to the Request URLs and none reach JClaw.'
  const NOTICE_HEADING = 'Changing the transport here changes nothing in the Slack app. Change it there to match:'
  const NOTICE = '[data-testid="transport-switch-notice"]'

  async function openNew() {
    const c = await mountSuspended(Slack)
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    return c
  }

  async function openEditOf(transport: string) {
    bindingsResponse = [binding({ id: 7, transport, webhookBaseUrl: 'https://jclaw.tnet.ts.net' })]
    const c = await mountSuspended(Slack)
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    return c
  }

  async function chooseTransport(c: Awaited<ReturnType<typeof openNew>>, transport: string) {
    await c.find('#binding-transport').setValue(transport)
    await nextTick()
  }

  it('the transport note names the Socket Mode setting each transport needs in the Slack app', async () => {
    const c = await openNew()
    expect(c.find('[data-testid="transport-hint"]').text()).toBe(EVENTS_HINT)
    await chooseTransport(c, 'SOCKET')
    expect(c.find('[data-testid="transport-hint"]').text()).toBe(SOCKET_HINT)
    await chooseTransport(c, 'HTTP')
    expect(c.find('[data-testid="transport-hint"]').text()).toBe(EVENTS_HINT)
  })

  it('the new-binding setup steps say to leave Socket Mode off for the Events API', async () => {
    const c = await openNew()
    const step = c.findAll('li').find(li => li.text().startsWith('Event Subscriptions: turn On'))
    expect(step!.text()).toBe('Event Subscriptions: turn On, paste that Request URL, subscribe to every bot event '
      + 'below, and Save Changes. Leave Settings → Socket Mode off: while it is on, Slack sends nothing to the '
      + 'Request URL. App Home: enable the Messages tab and allow message sending. Agents & AI Apps: enable the '
      + 'Assistant feature for the native "is typing…" indicator + streaming replies.')
  })

  it('a new binding shows no switch notice whichever transport is chosen', async () => {
    const c = await openNew()
    expect(c.find(NOTICE).exists()).toBe(false)
    await chooseTransport(c, 'SOCKET')
    expect(c.find(NOTICE).exists()).toBe(false)
  })

  it('a saved binding shows no switch notice while its transport is unchanged', async () => {
    const http = await openEditOf('HTTP')
    expect(http.find(NOTICE).exists()).toBe(false)
    const socket = await openEditOf('SOCKET')
    expect(socket.find(NOTICE).exists()).toBe(false)
  })

  it('switching a saved Events API binding to Socket Mode lists what to change in the Slack app', async () => {
    const c = await openEditOf('HTTP')
    await chooseTransport(c, 'SOCKET')
    const notice = c.find(NOTICE)
    expect(notice.find('p').text()).toBe(NOTICE_HEADING)
    expect(notice.findAll('li').map(li => li.text())).toEqual([
      'Settings → Socket Mode: turn Enable Socket Mode on.',
      'Basic Information → App-Level Tokens: appToken above needs the connections:write scope.',
    ])
  })

  it('switching a saved Socket Mode binding to the Events API lists what to change in the Slack app', async () => {
    const c = await openEditOf('SOCKET')
    await chooseTransport(c, 'HTTP')
    const notice = c.find(NOTICE)
    expect(notice.find('p').text()).toBe(NOTICE_HEADING)
    expect(notice.findAll('li').map(li => li.text())).toEqual([
      'Settings → Socket Mode: turn Enable Socket Mode off.',
      'Event Subscriptions and Interactivity & Shortcuts: paste the Request URLs shown below.',
      'Basic Information → App Credentials: the Signing Secret there must match signingSecret above.',
    ])
    expect(c.text()).toContain('https://jclaw.tnet.ts.net/api/webhooks/slack/7/interactive')
  })

  it('switching back to the saved transport removes the notice', async () => {
    const c = await openEditOf('SOCKET')
    await chooseTransport(c, 'HTTP')
    expect(c.find(NOTICE).exists()).toBe(true)
    await chooseTransport(c, 'SOCKET')
    expect(c.find(NOTICE).exists()).toBe(false)
  })

  it('a saved binding with no stored transport counts as the Events API', async () => {
    const c = await openEditOf(null as unknown as string)
    expect(c.find(NOTICE).exists()).toBe(false)
    await chooseTransport(c, 'SOCKET')
    expect(c.find(NOTICE).findAll('li')[0]!.text()).toBe('Settings → Socket Mode: turn Enable Socket Mode on.')
  })
})

describe('slack bindings page — health probe (JCLAW-441)', () => {
  it('renders an ok probe result with the bot user + team after clicking Test', async () => {
    bindingsResponse = [binding({ id: 7 })]
    probeResponse = { ok: true, botUserId: 'UBOTOK', teamId: 'T1', teamName: 'Acme', error: null }
    const c = await mountSuspended(Slack)
    // No result before the probe runs.
    expect(c.find('[data-testid="probe-result-7"]').exists()).toBe(false)
    await c.find('[title^="Test binding"]').trigger('click')
    await flushPromises()
    await nextTick()
    expect(probeCalls).toBe(1)
    expect(c.find('[data-testid="probe-result-7"]').text()).toBe('OK — connected as UBOTOK in Acme')
  })

  it('shows the scope the bot token lacks under an ok probe, and nothing when it lacks none (JF-1246)', async () => {
    const warning = 'This Slack app is missing the users:read scope, so the Queue cannot show who sent a waiting '
      + 'message. Add users:read under OAuth & Permissions → Bot Token Scopes, then reinstall the app to the '
      + 'workspace: Slack grants a new scope only when the app is reinstalled.'
    bindingsResponse = [binding({ id: 7 })]
    probeResponse = { ok: true, botUserId: 'UBOTOK', teamId: 'T1', teamName: 'Acme', error: null, scopeWarning: warning }
    const c = await mountSuspended(Slack)
    await c.find('[title^="Test binding"]').trigger('click')
    await flushPromises()
    await nextTick()
    const result = c.find('[data-testid="probe-result-7"]')
    expect(result.findAll('p').map(p => p.text())).toEqual(['OK — connected as UBOTOK in Acme', warning])
    expect(result.find('[data-testid="probe-scope-warning-7"]').text()).toBe(warning)

    probeResponse = { ok: true, botUserId: 'UBOTOK', teamId: 'T1', teamName: 'Acme', error: null, scopeWarning: null }
    await c.find('[title^="Test binding"]').trigger('click')
    await flushPromises()
    await nextTick()
    expect(probeCalls).toBe(2)
    expect(c.find('[data-testid="probe-result-7"]').findAll('p').map(p => p.text()))
      .toEqual(['OK — connected as UBOTOK in Acme'])
  })

  it('renders the error reason when the probe reports not-ok', async () => {
    bindingsResponse = [binding({ id: 7 })]
    probeResponse = { ok: false, botUserId: null, teamId: null, teamName: null, error: 'invalid_auth' }
    const c = await mountSuspended(Slack)
    await c.find('[title^="Test binding"]').trigger('click')
    await flushPromises()
    await nextTick()
    expect(probeCalls).toBe(1)
    expect(c.find('[data-testid="probe-result-7"]').text()).toBe('invalid_auth')
  })
})

describe('Slack page — a failed binding switch (JCLAW-1221)', () => {
  it('says why the binding did not change', async () => {
    bindingsResponse = [binding({ id: 9, enabled: false })]
    const off = registerEndpoint('/api/channels/slack/bindings/9', {
      method: 'PUT',
      handler: async (event) => {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, 502)
        return '<html><body>Bad Gateway</body></html>'
      },
    })
    try {
      const c = await mountSuspended(Slack)
      await flushPromises()
      await c.find('button[aria-label="Enable binding"]').trigger('click')
      await vi.waitFor(() => expect(c.find('[data-testid="api-error"]').exists()).toBe(true))
      expect(c.find('[data-testid="api-error"]').text()).toContain('/api/channels/slack/bindings/9')
    }
    finally {
      off()
    }
  })
})

describe('slack bindings page — a bot JClaw could not connect (JF-1547)', () => {
  const OFFLINE = { since: '2025-03-04T10:00:00Z', reason: 'connection reset by peer', retrying: true }
  const notice = (c: VueWrapper) => c.find('[data-testid="bot-offline-7"]')
  // Past the answer of a read already counted, which real timers deliver.
  const settled = async () => {
    await new Promise(resolve => setTimeout(resolve, 50))
    await flushPromises()
  }

  afterEach(() => vi.useRealTimers())

  it('says on its card since when, why and that JClaw keeps trying, and only on that card', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'SOCKET', enabled: true, offline: OFFLINE }),
      binding({ id: 8, transport: 'SOCKET', enabled: true, agentName: 'helper', offline: null })]
    const c = await mountSuspended(Slack)
    expect(notice(c).text()).toBe('Offline since 4 Mar 2025: connection reset by peer. JClaw keeps trying to connect it.')
    expect(notice(c).attributes('role')).toBe('status')
    expect(c.find('[data-testid="bot-offline-8"]').exists()).toBe(false)
    c.unmount()
  })

  it('says that a bot the channel refused is not tried again', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'SOCKET', enabled: true,
      offline: { ...OFFLINE, reason: 'Slack refused it.', retrying: false } })]
    const c = await mountSuspended(Slack)
    expect(notice(c).text()).toBe('Offline since 4 Mar 2025: Slack refused it. '
      + 'JClaw does not try again: check the bot\'s settings.')
    c.unmount()
  })

  it('drops the notice by itself once the bot is connected, and stops asking', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    bindingsResponse = [binding({ id: 7, transport: 'SOCKET', enabled: true, offline: OFFLINE })]
    const c = await mountSuspended(Slack)
    const intervals = vi.getTimerCount()
    expect(notice(c).exists()).toBe(true)

    vi.advanceTimersByTime(14_999)
    bindingsResponse = [binding({ id: 7, transport: 'SOCKET', enabled: true, offline: null })]
    await flushPromises()
    expect(notice(c).exists()).toBe(true)
    vi.advanceTimersByTime(1)

    await vi.waitFor(() => expect(notice(c).exists()).toBe(false))
    expect(vi.getTimerCount()).toBe(intervals - 1)
    c.unmount()
  })

  it('keeps its cards and the notice through a read that fails, and asks again until one succeeds', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    bindingsResponse = [binding({ id: 7, transport: 'SOCKET', enabled: true, offline: OFFLINE })]
    const c = await mountSuspended(Slack)
    const intervals = vi.getTimerCount()

    bindingsDown = true
    vi.advanceTimersByTime(15_000)
    await vi.waitFor(() => expect(bindingsReads).toBe(2))
    await settled()
    expect(notice(c).text()).toBe('Offline since 4 Mar 2025: connection reset by peer. JClaw keeps trying to connect it.')
    expect(c.text()).not.toContain('No bindings yet')
    expect(vi.getTimerCount()).toBe(intervals)

    bindingsDown = false
    bindingsResponse = [binding({ id: 7, transport: 'SOCKET', enabled: true, offline: null })]
    vi.advanceTimersByTime(15_000)
    await vi.waitFor(() => expect(notice(c).exists()).toBe(false))
    expect(bindingsReads).toBe(3)
    expect(c.find('[aria-label="Edit binding"]').exists()).toBe(true)
    c.unmount()
  })

  it('stops asking when the page is left while a bot is offline', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    bindingsResponse = [binding({ id: 7, transport: 'SOCKET', enabled: true, offline: OFFLINE })]
    const c = await mountSuspended(Slack)
    const intervals = vi.getTimerCount()
    c.unmount()
    expect(vi.getTimerCount()).toBe(intervals - 1)
  })
})
