import { afterEach, describe, it, expect, beforeEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { createFetchError } from 'ofetch'
import { clearNuxtData } from '#app'
import { setResponseStatus } from 'h3'
import { nextTick } from 'vue'
import type { H3Event } from 'h3'
import Telegram from '~/pages/channels/telegram.vue'

// JCLAW-339: the webhook URL is base + the fixed /api/webhooks/telegram/{id} path.
// Only the public base is editable; the secret is auto-generated and, since JCLAW-784,
// rides in Telegram's X-Telegram-Bot-Api-Secret-Token header rather than the path
// (JCLAW-1175 pins that the preview never shows it). The base pre-fills from the
// Tailscale Funnel (or a public origin), else blank.

const AGENT = { id: 1, name: 'main', enabled: true, modelProvider: 'openrouter', modelId: 'gpt-4.1' }

// A binding save that gets no response at all, as when JClaw is down, once `gate` resolves; `sent` keeps the body it carried.
// `probe` makes every card's Test get no response, rejecting at once rather than waiting on `gate`; `probes` keeps the URLs it was sent to.
const unreachable = vi.hoisted(() => ({ save: false, sent: [] as unknown[], gate: Promise.resolve(), probe: false, probes: [] as string[] }))
mockNuxtImport('$fetch', () => (url: string, opts?: { method?: string, body?: unknown }) => {
  if (unreachable.save && url === '/api/channels/telegram/bindings' && opts?.method === 'POST') {
    unreachable.sent.push(opts.body)
    return unreachable.gate.then(() => Promise.reject(createFetchError({ request: url, options: opts, error: new TypeError('fetch failed') } as never)))
  }
  if (unreachable.probe && /^\/api\/channels\/telegram\/bindings\/\d+\/test$/.test(url) && opts?.method === 'POST') {
    unreachable.probes.push(url)
    return Promise.reject(createFetchError({ request: url, options: opts, error: new TypeError('fetch failed') } as never))
  }
  return (globalThis.$fetch as unknown as (u: string, o?: { method?: string }) => Promise<unknown>)(url, opts)
})

function binding(overrides: Record<string, unknown> = {}) {
  return {
    id: 7,
    agentId: 1,
    agentName: 'main',
    telegramUserId: '878224171',
    transport: 'WEBHOOK',
    webhookBaseUrl: null,
    hasWebhookSecret: false,
    effectiveWebhookUrl: null,
    enabled: false,
    replyToMode: null,
    errorReplyPolicy: null,
    notifierCooldownMs: null,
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
// JCLAW-362: the next probe response the test endpoint returns, and how many probes reached it.
let probeResponse: Record<string, unknown> = {}
let probeCalls = 0
// JCLAW-378: capture the PUT body of a binding save (endpoint registered at module
// scope — a registerEndpoint inside an it() block doesn't intercept reliably).
let capturedPutBody: unknown = null
// Channel defaults (Config DB rows) and the bodies POSTed when one changes.
let configEntries: { key: string, value: string }[] = []
let postedConfig: { key?: string, value?: string }[] = []

registerEndpoint('/api/agents', () => [AGENT])
registerEndpoint('/api/channels/telegram/bindings', (event) => {
  bindingsReads++
  if (!bindingsDown) return bindingsResponse
  setResponseStatus(event, 503)
  return { type: 'error', code: 'unavailable', message: 'restarting' }
})
registerEndpoint('/api/tailscale', () => tailscaleResponse)
registerEndpoint('/api/wireguard', () => wireguardResponse)
registerEndpoint('/api/channels/telegram/bindings/7/test', {
  method: 'POST',
  handler: () => {
    probeCalls++
    return probeResponse
  },
})
registerEndpoint('/api/channels/telegram/bindings/7', {
  method: 'PUT',
  handler: async (event) => {
    const { readBody } = await import('h3')
    capturedPutBody = await readBody(event)
    return binding({ id: 7, transport: 'POLLING' })
  },
})
registerEndpoint('/api/providers', () => [])
registerEndpoint('/api/config', { method: 'GET', handler: () => ({ entries: configEntries }) })
registerEndpoint('/api/config', {
  method: 'POST',
  handler: async (event) => {
    const { readBody } = await import('h3')
    postedConfig.push(await readBody(event))
    return { ok: true }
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
  capturedPutBody = null
  configEntries = []
  postedConfig = []
})

describe('telegram bindings page — webhook base URL + auto-secret (JCLAW-339)', () => {
  it('shows the full webhook URL (funnel base + path) for a binding that already has a secret', async () => {
    bindingsResponse = [binding({
      id: 7,
      webhookBaseUrl: 'https://jclaw.tnet.ts.net',
      hasWebhookSecret: true,
      effectiveWebhookUrl: 'https://jclaw.tnet.ts.net/api/webhooks/telegram/7',
    })]
    const c = await mountSuspended(Telegram)
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    // Editable base is the host only.
    const base = c.find('#binding-webhook-base').element as HTMLInputElement
    expect(base.value).toBe('https://jclaw.tnet.ts.net')
    // The full URL (with the fixed path) is shown.
    expect(c.text()).toContain('https://jclaw.tnet.ts.net/api/webhooks/telegram/7')
    // The secret field is gone.
    expect(c.find('#binding-webhook-secret').exists()).toBe(false)
  })

  it('auto-generates a secret and builds the full URL when a secretless binding is edited (funnel live)', async () => {
    bindingsResponse = [binding({ id: 9, webhookBaseUrl: null, hasWebhookSecret: false, effectiveWebhookUrl: null })]
    const c = await mountSuspended(Telegram)
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    // Base pre-filled from the funnel; the full URL is base + the fixed path, and the
    // generated secret is not in it (it is sent as a header, not a path segment).
    const base = c.find('#binding-webhook-base').element as HTMLInputElement
    expect(base.value).toBe('https://jclaw.tnet.ts.net')
    expect(c.text()).toContain('https://jclaw.tnet.ts.net/api/webhooks/telegram/9')
    expect(c.text()).not.toMatch(/\/api\/webhooks\/telegram\/9\/[A-Za-z0-9_-]+/)
  })

  it('prompts for a public URL when the funnel is off and the origin is not public', async () => {
    tailscaleResponse = { enabled: false, available: false, publicUrl: null, error: null }
    bindingsResponse = [binding({ id: 7, webhookBaseUrl: null, hasWebhookSecret: false, effectiveWebhookUrl: null })]
    const c = await mountSuspended(Telegram)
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
    bindingsResponse = [binding({ id: 9, webhookBaseUrl: null, hasWebhookSecret: false, effectiveWebhookUrl: null })]
    const c = await mountSuspended(Telegram)
    await flushPromises()
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    const base = c.find('#binding-webhook-base').element as HTMLInputElement
    expect(base.value).toBe('https://jclaw.example.com')
    expect(c.text()).toContain('https://jclaw.example.com/api/webhooks/telegram/9')
  })

  it('pre-fills nothing from a WireGuard address whose card is off', async () => {
    tailscaleResponse = { enabled: false, available: false, publicUrl: null, error: null }
    wireguardResponse = { enabled: false, publicBaseUrl: 'https://jclaw.example.com', state: 'off', reason: null, checkedAt: null, since: null }
    bindingsResponse = [binding({ id: 9, webhookBaseUrl: null, hasWebhookSecret: false, effectiveWebhookUrl: null })]
    const c = await mountSuspended(Telegram)
    await flushPromises()
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    expect((c.find('#binding-webhook-base').element as HTMLInputElement).value).toBe('')
  })
})

describe('telegram bindings page — per-binding settings (JCLAW-378)', () => {
  it('renders the three override controls in the editor', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    const c = await mountSuspended(Telegram)
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    expect(c.find('#binding-reply-mode').exists()).toBe(true)
    expect(c.find('#binding-error-policy').exists()).toBe(true)
    expect(c.find('#binding-notifier-cooldown').exists()).toBe(true)
  })

  it('pre-fills the override controls from the binding being edited', async () => {
    bindingsResponse = [binding({
      id: 7,
      transport: 'POLLING',
      replyToMode: 'all',
      errorReplyPolicy: 'silent',
      notifierCooldownMs: 12345,
    })]
    const c = await mountSuspended(Telegram)
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    expect((c.find('#binding-reply-mode').element as HTMLSelectElement).value).toBe('all')
    expect((c.find('#binding-error-policy').element as HTMLSelectElement).value).toBe('silent')
    expect((c.find('#binding-notifier-cooldown').element as HTMLInputElement).value).toBe('12345')
  })

  it('submits the chosen overrides (and null for blanks) in the PUT body', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    const c = await mountSuspended(Telegram)
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    await c.find('#binding-reply-mode').setValue('first')
    await c.find('#binding-notifier-cooldown').setValue('9000')
    // errorReplyPolicy left at '' (Default) → should submit as null.
    const saveBtn = c.findAll('button').find(b => b.text() === 'Save')
    expect(saveBtn).toBeTruthy()
    await saveBtn!.trigger('click')
    // The save PUT's $fetch resolves on a later (macro)task under load, which
    // flushPromises alone doesn't await — poll until the handler records the body.
    for (let i = 0; i < 50 && capturedPutBody === null; i++) {
      await flushPromises()
      await new Promise(resolve => setTimeout(resolve, 5))
    }
    expect(capturedPutBody).not.toBeNull()
    expect(capturedPutBody).toMatchObject({
      replyToMode: 'first',
      notifierCooldownMs: 9000,
      errorReplyPolicy: null,
    })
  })
})

describe('telegram bindings page — health probe (JCLAW-362)', () => {
  it('renders an ok probe result with the bot username after clicking Test', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    probeResponse = {
      ok: true,
      transport: 'POLLING',
      botUsername: 'jclaw_test_bot',
      botId: 4242,
      webhookUrl: null,
      webhookPendingUpdates: null,
      webhookLastError: null,
      error: null,
    }
    const c = await mountSuspended(Telegram)
    // No result before the probe runs.
    expect(c.find('[data-testid="probe-result-7"]').exists()).toBe(false)
    await c.find('[title^="Test binding"]').trigger('click')
    await flushPromises()
    await nextTick()
    expect(probeCalls).toBe(1)
    expect(c.find('[data-testid="probe-result-7"]').text()).toBe('OK — connected as @jclaw_test_bot')
  })

  it('renders the error reason when the probe reports not-ok', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    probeResponse = {
      ok: false,
      transport: 'POLLING',
      botUsername: null,
      botId: null,
      webhookUrl: null,
      webhookPendingUpdates: null,
      webhookLastError: null,
      error: 'getMe failed: [401] Unauthorized',
    }
    const c = await mountSuspended(Telegram)
    await c.find('[title^="Test binding"]').trigger('click')
    await flushPromises()
    await nextTick()
    expect(probeCalls).toBe(1)
    expect(c.find('[data-testid="probe-result-7"]').text()).toBe('getMe failed: [401] Unauthorized')
  })

  it('surfaces webhook pending-updates and last error for a webhook binding', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'WEBHOOK' })]
    probeResponse = {
      ok: true,
      transport: 'WEBHOOK',
      botUsername: 'jclaw_test_bot',
      botId: 4242,
      webhookUrl: 'https://jclaw.tnet.ts.net/api/webhooks/telegram/7/abc',
      webhookPendingUpdates: 3,
      webhookLastError: 'Wrong response from the webhook',
      error: null,
    }
    const c = await mountSuspended(Telegram)
    await c.find('[title^="Test binding"]').trigger('click')
    await flushPromises()
    await nextTick()
    const result = c.find('[data-testid="probe-result-7"]')
    expect(result.text()).toContain('Webhook pending updates:')
    expect(result.text()).toContain('3')
    expect(result.text()).toContain('Wrong response from the webhook')
  })
})

describe('telegram bindings page — channel defaults', () => {
  it('shows every Telegram behaviour setting, with the default for one never set', async () => {
    configEntries = [{ key: 'telegram.replyTo.mode', value: 'all' }]
    const c = await mountSuspended(Telegram)
    await flushPromises()

    const panel = c.find('[data-testid="telegram-channel-defaults"]')
    expect(panel.findAll('[data-testid^="config-field-telegram."]')).toHaveLength(17)
    const replyMode = panel.find('[data-testid="config-field-telegram.replyTo.mode"] select').element as HTMLSelectElement
    expect(replyMode.value).toBe('all')
    const keyboard = panel.find('[data-testid="config-field-telegram.keyboardScope"] select').element as HTMLSelectElement
    expect(keyboard.value).toBe('all')
  })

  it('turns pinning on with one click, since it is the one action that starts off', async () => {
    const c = await mountSuspended(Telegram)
    await flushPromises()

    const pin = c.find('[data-testid="config-field-telegram.actions.pin"] button[aria-pressed]')
    expect(pin.attributes('aria-pressed')).toBe('false')
    await pin.trigger('click')
    await flushPromises()

    expect(postedConfig).toEqual([{ key: 'telegram.actions.pin', value: 'true' }])
  })
})

describe('Telegram page — a failed binding switch (JCLAW-1221)', () => {
  it('says why the binding did not change', async () => {
    bindingsResponse = [binding({ id: 9, enabled: false })]
    const off = registerEndpoint('/api/channels/telegram/bindings/9', {
      method: 'PUT',
      handler: async (event) => {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, 502)
        return '<html><body>Bad Gateway</body></html>'
      },
    })
    try {
      const c = await mountSuspended(Telegram)
      await flushPromises()
      await c.find('button[aria-label="Enable binding"]').trigger('click')
      await vi.waitFor(() => expect(c.find('[data-testid="api-error"]').exists()).toBe(true))
      expect(c.find('[data-testid="api-error"]').text()).toContain('/api/channels/telegram/bindings/9')
    }
    finally {
      off()
    }
  })
})

describe('the binding form says why a save was refused (JF-1190)', () => {
  const LIST = '/api/channels/telegram/bindings'
  // Shaped as ApiErrorTemplates writes each code's envelope.
  const TOKEN_CONFLICT = {
    type: 'error',
    code: 'bot_token_conflict',
    message: 'A binding with this bot token already exists',
    template: {
      whatBroke: 'That bot token is already bound to another agent.',
      whatToCheck: 'A token drives exactly one binding; check which agent already holds it.',
      howToRetry: 'Release the existing binding, or use a different bot token.',
    },
  }
  const TOKEN_CONFLICT_LINES = [
    'A binding with this bot token already exists',
    'What broke — That bot token is already bound to another agent.',
    'What to check — A token drives exactly one binding; check which agent already holds it.',
    'How to retry — Release the existing binding, or use a different bot token.',
  ]
  const INVALID_REQUEST_TEMPLATE = {
    whatBroke: 'The request was not in a form the server could accept.',
    whatToCheck: 'The message above names the field or value that was refused.',
    howToRetry: 'Correct that value and submit again.',
  }
  const invalidRequestLines = (message: string) => [
    message,
    'What broke — The request was not in a form the server could accept.',
    'What to check — The message above names the field or value that was refused.',
    'How to retry — Correct that value and submit again.',
  ]
  const AGENT_BOUND = {
    type: 'error',
    code: 'agent_already_bound',
    message: 'Agent \'main\' is already bound to another Telegram binding',
    template: {
      whatBroke: 'That agent already backs another binding on this channel.',
      whatToCheck: 'An agent backs one binding per channel, so two bots or numbers never share its memory. Check which binding uses it.',
      howToRetry: 'Pick another agent, or first move that binding to another agent or delete it.',
    },
  }
  const AGENT_BOUND_LINES = [
    'Agent \'main\' is already bound to another Telegram binding',
    'What broke — That agent already backs another binding on this channel.',
    'What to check — An agent backs one binding per channel, so two bots or numbers never share its memory. Check which binding uses it.',
    'How to retry — Pick another agent, or first move that binding to another agent or delete it.',
  ]
  const CREATE_BODY = {
    agentId: 1,
    telegramUserId: '878224171',
    transport: 'POLLING',
    replyToMode: null,
    errorReplyPolicy: null,
    notifierCooldownMs: null,
    enabled: true,
    botToken: '123456:ABC-DEF',
    webhookBaseUrl: null,
    webhookSecret: null,
  }
  const EDIT_BODY = {
    agentId: 1,
    telegramUserId: '878224171',
    transport: 'POLLING',
    replyToMode: null,
    errorReplyPolicy: null,
    notifierCooldownMs: null,
    webhookBaseUrl: null,
    webhookSecret: null,
  }
  const PROBE_BAD_GATEWAY = '[POST] "/api/channels/telegram/bindings/7/test": 502'
  // Shaped as AuthCheck writes it for a request whose session is gone.
  const AUTH_REQUIRED = {
    type: 'error',
    code: 'authentication_required',
    message: 'Authentication required',
    template: {
      whatBroke: 'You are not signed in.',
      whatToCheck: 'Nothing to check — the session is absent or expired.',
      howToRetry: 'Sign in and try again.',
    },
  }
  const PROBE_OK = {
    ok: true,
    transport: 'POLLING',
    botUsername: 'jclaw_test_bot',
    botId: 4242,
    webhookUrl: null,
    webhookPendingUpdates: null,
    webhookLastError: null,
    error: null,
  }

  function stub(url: string, method: 'POST' | 'PUT', reply: (event: H3Event) => unknown) {
    const sent: unknown[] = []
    const off = registerEndpoint(url, {
      method,
      handler: async (event) => {
        const { readBody } = await import('h3')
        sent.push(await readBody(event))
        return reply(event)
      },
    })
    return { sent, off }
  }

  function refusing(status: number, body: unknown) {
    return async (event: H3Event) => {
      const { setResponseStatus } = await import('h3')
      setResponseStatus(event, status)
      return body
    }
  }

  function held() {
    let release: () => void = () => {}
    const gate = new Promise<void>((resolve) => {
      release = resolve
    })
    return { gate, release }
  }

  const alerts = (c: VueWrapper) => c.findAll('[data-testid="api-error"]')
  const alertLines = (c: VueWrapper) => alerts(c)[0]!.findAll('p').map(p => p.text())
  const formTitle = (c: VueWrapper) => c.findAll('h2').map(h => h.text()).find(t => t.endsWith(' binding'))
  const saveButton = (c: VueWrapper) => c.findAll('button').find(b => b.text() === 'Save' || b.text() === 'Saving…')!
  const testButton = (c: VueWrapper) => c.find('[title^="Test binding"]')
  const probeCard = (c: VueWrapper) => c.find('[data-testid="probe-result-7"]')

  async function openCreate(c: VueWrapper) {
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    await c.find('#binding-bot-token').setValue('123456:ABC-DEF')
    await c.find('#binding-agent').setValue('main')
    await c.find('#binding-agent').trigger('input')
    await nextTick()
    await c.findAll('button').find(b => b.text().includes('gpt-4.1'))!.trigger('mousedown')
    await nextTick()
    await c.find('#binding-user-id').setValue('878224171')
  }

  async function openEdit(c: VueWrapper) {
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
  }

  async function mountPage() {
    const c = await mountSuspended(Telegram)
    await flushPromises()
    return c
  }

  it('shows the token conflict when a new binding is refused, and keeps the form open', async () => {
    // Another agent's binding, so the list GET has a card to serve beside the POST stub.
    bindingsResponse = [binding({ id: 9, agentId: 2, agentName: 'helper', transport: 'POLLING' })]
    const { sent, off } = stub(LIST, 'POST', refusing(409, TOKEN_CONFLICT))
    try {
      const c = await mountPage()
      expect(c.findAll('[aria-label="Edit binding"]')).toHaveLength(1)
      await openCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(sent).toEqual([CREATE_BODY])
      expect(alertLines(c)).toEqual(TOKEN_CONFLICT_LINES)
      expect(formTitle(c)).toBe('New binding')
    }
    finally {
      off()
    }
  })

  it('shows the token conflict when an edit to another bot token is refused', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    const { sent, off } = stub(`${LIST}/7`, 'PUT', refusing(409, TOKEN_CONFLICT))
    try {
      const c = await mountPage()
      await openEdit(c)
      await c.find('[aria-label="Edit botToken"]').trigger('click')
      await c.find('#binding-bot-token').setValue('654321:XYZ')
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(sent).toEqual([{ ...EDIT_BODY, botToken: '654321:XYZ' }])
      expect(alertLines(c)).toEqual(TOKEN_CONFLICT_LINES)
      expect(formTitle(c)).toBe('Edit binding')
    }
    finally {
      off()
    }
  })

  it('shows why a cooldown of zero was refused', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    const message = 'notifierCooldownMs must be a positive number of milliseconds'
    const { sent, off } = stub(`${LIST}/7`, 'PUT', refusing(400, {
      type: 'error', code: 'invalid_request', message, template: INVALID_REQUEST_TEMPLATE,
    }))
    try {
      const c = await mountPage()
      await openEdit(c)
      await c.find('#binding-notifier-cooldown').setValue('0')
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(sent).toEqual([{ ...EDIT_BODY, notifierCooldownMs: 0 }])
      expect(alertLines(c)).toEqual(invalidRequestLines(message))
      expect(formTitle(c)).toBe('Edit binding')
    }
    finally {
      off()
    }
  })

  it('shows the agent conflict with the fallback template when the agent was bound meanwhile', async () => {
    const { sent, off } = stub(LIST, 'POST', refusing(409, AGENT_BOUND))
    try {
      const c = await mountPage()
      await openCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(sent).toEqual([CREATE_BODY])
      expect(alertLines(c)).toEqual(AGENT_BOUND_LINES)
      expect(formTitle(c)).toBe('New binding')
    }
    finally {
      off()
    }
  })

  it('shows why an edit was refused when its agent was disabled meanwhile', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    const message = 'agentId must reference an enabled agent'
    const { sent, off } = stub(`${LIST}/7`, 'PUT', refusing(400, {
      type: 'error', code: 'invalid_request', message, template: INVALID_REQUEST_TEMPLATE,
    }))
    try {
      const c = await mountPage()
      await openEdit(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(sent).toEqual([EDIT_BODY])
      expect(alertLines(c)).toEqual(invalidRequestLines(message))
      expect(formTitle(c)).toBe('Edit binding')
    }
    finally {
      off()
    }
  })

  it('shows the request and status when an edited binding was deleted elsewhere', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    const { sent, off } = stub(`${LIST}/7`, 'PUT', refusing(404, '<html><body>Not found</body></html>'))
    try {
      const c = await mountPage()
      await openEdit(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(sent).toEqual([EDIT_BODY])
      expect(alertLines(c)).toEqual(['[PUT] "/api/channels/telegram/bindings/7": 404'])
      expect(formTitle(c)).toBe('Edit binding')
    }
    finally {
      off()
    }
  })

  it('shows the request and status when the answer is a 500 page', async () => {
    const { sent, off } = stub(LIST, 'POST', refusing(500, '<html><body>Internal Server Error</body></html>'))
    try {
      const c = await mountPage()
      await openCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(sent).toEqual([CREATE_BODY])
      expect(alertLines(c)).toEqual(['[POST] "/api/channels/telegram/bindings": 500'])
      expect(formTitle(c)).toBe('New binding')
    }
    finally {
      off()
    }
  })

  it('shows the request and that nothing answered when the save gets no response', async () => {
    unreachable.save = true
    unreachable.sent = []
    try {
      const c = await mountPage()
      await openCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(unreachable.sent).toEqual([CREATE_BODY])
      expect(alertLines(c)).toEqual(['[POST] "/api/channels/telegram/bindings": <no response> fetch failed'])
      expect(formTitle(c)).toBe('New binding')
    }
    finally {
      unreachable.save = false
    }
  })

  it('drops the refusal once the form is cancelled and opened again', async () => {
    const { off } = stub(LIST, 'POST', refusing(409, TOKEN_CONFLICT))
    try {
      const c = await mountPage()
      await openCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      await c.findAll('button').find(b => b.text() === 'Cancel')!.trigger('click')
      await nextTick()
      await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
      await nextTick()
      expect(formTitle(c)).toBe('New binding')
      expect(alerts(c)).toHaveLength(0)
    }
    finally {
      off()
    }
  })

  it('drops the refusal when a card\'s Edit opens the form', async () => {
    bindingsResponse = [binding({ id: 9, agentId: 2, agentName: 'helper', transport: 'POLLING' })]
    const { off } = stub(LIST, 'POST', refusing(409, TOKEN_CONFLICT))
    try {
      const c = await mountPage()
      await openCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alertLines(c)).toEqual(TOKEN_CONFLICT_LINES))
      await openEdit(c)
      expect(formTitle(c)).toBe('Edit binding')
      expect(alerts(c)).toHaveLength(0)
    }
    finally {
      off()
    }
  })

  it('drops an edit\'s refusal when + New binding opens the form', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    const { off } = stub(`${LIST}/7`, 'PUT', refusing(409, TOKEN_CONFLICT))
    try {
      const c = await mountPage()
      await openEdit(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alertLines(c)).toEqual(TOKEN_CONFLICT_LINES))
      await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
      await nextTick()
      expect(formTitle(c)).toBe('New binding')
      expect(alerts(c)).toHaveLength(0)
    }
    finally {
      off()
    }
  })

  it('closes the form on a successful save though a probe failed while it waited', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    const save = held()
    const { sent, off } = stub(`${LIST}/7`, 'PUT', async () => {
      await save.gate
      return binding({ id: 7, transport: 'POLLING' })
    })
    const probe = stub(`${LIST}/7/test`, 'POST', refusing(502, '<html><body>Bad Gateway</body></html>'))
    let mounted: VueWrapper | undefined
    try {
      const c = await mountPage()
      mounted = c
      await openEdit(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
      await testButton(c).trigger('click')
      await vi.waitFor(() => expect(probeCard(c).text()).toBe(PROBE_BAD_GATEWAY))
      expect(probe.sent).toHaveLength(1)
      expect(alerts(c)).toHaveLength(0)
      expect(saveButton(c).text()).toBe('Saving…')
      expect(saveButton(c).attributes('disabled')).toBeDefined()
      save.release()
      await vi.waitFor(() => expect(formTitle(c)).toBeUndefined())
      expect(alerts(c)).toHaveLength(0)
      expect(probeCard(c).text()).toBe(PROBE_BAD_GATEWAY)
    }
    finally {
      save.release()
      off()
      probe.off()
      mounted?.unmount()
    }
  })

  it('shows the server\'s message, and none of its template, when the probe is refused', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    const { sent, off } = stub(`${LIST}/7/test`, 'POST', refusing(401, AUTH_REQUIRED))
    try {
      const c = await mountPage()
      await testButton(c).trigger('click')
      await vi.waitFor(() => expect(probeCard(c).exists()).toBe(true))
      expect(sent).toHaveLength(1)
      expect(probeCard(c).text()).toBe('Authentication required')
      expect(alerts(c)).toHaveLength(0)
    }
    finally {
      off()
    }
  })

  it('shows the request and that nothing answered when the probe gets no response', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    unreachable.probe = true
    unreachable.probes = []
    try {
      const c = await mountPage()
      await testButton(c).trigger('click')
      await vi.waitFor(() => expect(probeCard(c).exists()).toBe(true))
      expect(unreachable.probes).toEqual([`${LIST}/7/test`])
      expect(probeCard(c).text()).toBe('[POST] "/api/channels/telegram/bindings/7/test": <no response> fetch failed')
    }
    finally {
      unreachable.probe = false
    }
  })

  it('shows each card its own reason when two cards\' probes fail at once', async () => {
    bindingsResponse = [
      binding({ id: 7, transport: 'POLLING' }),
      binding({ id: 8, agentId: 2, agentName: 'helper', telegramUserId: '111222333', transport: 'POLLING' }),
    ]
    unreachable.probe = true
    unreachable.probes = []
    try {
      const c = await mountPage()
      const [first, second] = c.findAll('[title^="Test binding"]')
      await Promise.all([first!.trigger('click'), second!.trigger('click')])
      await vi.waitFor(() => expect(c.findAll('[data-testid^="probe-result-"]')).toHaveLength(2))
      expect(unreachable.probes).toEqual([`${LIST}/7/test`, `${LIST}/8/test`])
      expect(c.find('[data-testid="probe-result-7"]').text()).toBe('[POST] "/api/channels/telegram/bindings/7/test": <no response> fetch failed')
      expect(c.find('[data-testid="probe-result-8"]').text()).toBe('[POST] "/api/channels/telegram/bindings/8/test": <no response> fetch failed')
    }
    finally {
      unreachable.probe = false
    }
  })

  it('shows the request and status when the probed binding was deleted elsewhere', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    const { sent, off } = stub(`${LIST}/7/test`, 'POST', refusing(404, '<html><body>Not found</body></html>'))
    try {
      const c = await mountPage()
      await testButton(c).trigger('click')
      await vi.waitFor(() => expect(probeCard(c).exists()).toBe(true))
      expect(sent).toHaveLength(1)
      expect(probeCard(c).text()).toBe('[POST] "/api/channels/telegram/bindings/7/test": 404')
    }
    finally {
      off()
    }
  })

  it('says the probe failed when its refusal carries an empty message', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    const { sent, off } = stub(`${LIST}/7/test`, 'POST', refusing(401, { ...AUTH_REQUIRED, message: '' }))
    try {
      const c = await mountPage()
      await testButton(c).trigger('click')
      await vi.waitFor(() => expect(probeCard(c).exists()).toBe(true))
      expect(sent).toHaveLength(1)
      expect(probeCard(c).text()).toBe('Probe failed.')
    }
    finally {
      off()
    }
  })

  it('replaces a refused probe\'s reason with the next probe\'s OK', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    const replies = [refusing(401, AUTH_REQUIRED), () => PROBE_OK]
    const { sent, off } = stub(`${LIST}/7/test`, 'POST', event => replies[sent.length - 1]!(event))
    try {
      const c = await mountPage()
      await testButton(c).trigger('click')
      await vi.waitFor(() => expect(probeCard(c).text()).toBe('Authentication required'))
      await vi.waitFor(() => expect(testButton(c).text()).toBe('Test'))
      await testButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(2))
      await vi.waitFor(() => expect(testButton(c).text()).toBe('Test'))
      expect(probeCard(c).text()).toBe('OK — connected as @jclaw_test_bot')
    }
    finally {
      off()
    }
  })

  it('clears a refusal when the next save starts, replaces it with that save\'s refusal, and closes once a save succeeds', async () => {
    const second = held()
    const created = binding({ id: 31, transport: 'POLLING', enabled: true })
    const replies = [
      refusing(409, TOKEN_CONFLICT),
      async (event: H3Event) => {
        await second.gate
        return refusing(409, AGENT_BOUND)(event)
      },
      () => {
        bindingsResponse = [created]
        return created
      },
    ]
    const { sent, off } = stub(LIST, 'POST', event => replies[sent.length - 1]!(event))
    try {
      const c = await mountPage()
      await openCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alertLines(c)).toEqual(TOKEN_CONFLICT_LINES))
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(2))
      expect(alerts(c)).toHaveLength(0)
      second.release()
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(alertLines(c)).toEqual(AGENT_BOUND_LINES)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(formTitle(c)).toBeUndefined())
      expect(sent).toEqual([CREATE_BODY, CREATE_BODY, CREATE_BODY])
      expect(alerts(c)).toHaveLength(0)
      expect(c.findAll('[aria-label="Edit binding"]')).toHaveLength(1)
    }
    finally {
      second.release()
      off()
    }
  })

  it('leaves the form\'s Save button as it was while a probe runs', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING' })]
    const probe = held()
    const offProbe = registerEndpoint(`${LIST}/7/test`, {
      method: 'POST',
      handler: async () => {
        await probe.gate
        return { ...probeResponse, ok: true, transport: 'POLLING', botUsername: 'jclaw_test_bot' }
      },
    })
    const c = await mountPage()
    try {
      await openEdit(c)
      await c.find('[title^="Test binding"]').trigger('click')
      await vi.waitFor(() => expect(c.find('[title^="Test binding"]').text()).toBe('Testing…'))
      expect(saveButton(c).text()).toBe('Save')
      expect(saveButton(c).attributes('disabled')).toBeUndefined()
    }
    finally {
      probe.release()
      offProbe()
      c.unmount()
    }
  })

  it('closes the form, lists the new binding and shows no alert once the save succeeds', async () => {
    const created = binding({ id: 31, transport: 'POLLING', enabled: true })
    const { sent, off } = stub(LIST, 'POST', () => {
      bindingsResponse = [created]
      return created
    })
    try {
      const c = await mountPage()
      await openCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(c.findAll('[aria-label="Edit binding"]')).toHaveLength(1))
      expect(sent).toEqual([CREATE_BODY])
      expect(formTitle(c)).toBeUndefined()
      expect(alerts(c)).toHaveLength(0)
    }
    finally {
      off()
    }
  })

  describe('a save still in flight when its form is cancelled or replaced (JF-1213)', () => {
    const MAIN = binding({ id: 7, transport: 'POLLING' })
    const HELPER = binding({ id: 9, agentId: 2, agentName: 'helper', transport: 'POLLING' })
    const HELD_BODY = { ...EDIT_BODY, notifierCooldownMs: 5000 }
    const HELPER_USER = '111222333'
    const REFUSED_NOTICE = 'The main binding was not saved: A binding with this bot token already exists'
    const UNKNOWN_NOTICE = 'The main binding may not have saved, because the server did not confirm it. Check the list below.'
    const inputValue = (c: VueWrapper, selector: string) => (c.find(selector).element as HTMLInputElement).value
    const notice = (c: VueWrapper) => c.find('[data-testid="late-save-notice"] span.flex-1')
    const editButtons = (c: VueWrapper) => c.findAll('[aria-label="Edit binding"]')
    const newBindingButton = (c: VueWrapper) => c.findAll('button').find(b => b.text() === '+ New binding')!
    const cancel = (c: VueWrapper) => c.findAll('button').find(b => b.text() === 'Cancel')!.trigger('click')
    const settled = (c: VueWrapper) => vi.waitFor(() => expect(c.findAll('button').some(b => b.text() === 'Saving…')).toBe(false))

    function countListGets() {
      const gets = { count: 0 }
      const off = registerEndpoint(LIST, {
        method: 'GET',
        handler: () => {
          gets.count++
          return bindingsResponse
        },
      })
      return { gets, off }
    }

    type Outcome = 'refused' | 'unknown' | 'saved'

    /** The main binding's edit: its PUT waits for `release`, and `replied` resolves as its answer goes out. */
    function heldMainSave(outcome: Outcome) {
      const save = held()
      let markReplied: () => void = () => {}
      const replied = new Promise<void>((resolve) => {
        markReplied = resolve
      })
      const { sent, off } = stub(`${LIST}/7`, 'PUT', async (event) => {
        await save.gate
        try {
          if (outcome === 'refused') return await refusing(409, TOKEN_CONFLICT)(event)
          if (outcome === 'unknown') return await refusing(500, '<html><body>Internal Server Error</body></html>')(event)
          return { ...MAIN, notifierCooldownMs: 5000 }
        }
        finally {
          markReplied()
        }
      })
      return { sent, off, release: save.release, replied }
    }

    /** Lets the held save answer and waits until the page has taken that answer in. */
    async function settle(c: VueWrapper, save: ReturnType<typeof heldMainSave>) {
      save.release()
      await save.replied
      await settled(c)
      await flushPromises()
    }

    async function sendMainEdit(c: VueWrapper, sent: unknown[]) {
      await editButtons(c)[0]!.trigger('click')
      await nextTick()
      await c.find('#binding-notifier-cooldown').setValue('5000')
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
    }

    async function sendMainEditThenCancel(c: VueWrapper, sent: unknown[]) {
      await sendMainEdit(c, sent)
      await cancel(c)
      await nextTick()
    }

    async function editHelperAndTypeUser(c: VueWrapper) {
      await editButtons(c)[1]!.trigger('click')
      await nextTick()
      await c.find('#binding-user-id').setValue(HELPER_USER)
    }

    it.each([
      { label: 'a refused save', outcome: 'refused', expectedNotice: REFUSED_NOTICE, listGets: 1 },
      { label: 'a save answered with a 500', outcome: 'unknown', expectedNotice: UNKNOWN_NOTICE, listGets: 2 },
      { label: 'a successful save', outcome: 'saved', expectedNotice: null, listGets: 2 },
    ] as const)('reports $label on the page once another card\'s Edit replaced its form, and leaves that form as typed', async ({ outcome, expectedNotice, listGets }) => {
      bindingsResponse = [MAIN, HELPER]
      const { gets, off: offGets } = countListGets()
      const main = heldMainSave(outcome)
      const { sent: helperSent, off: offHelper } = stub(`${LIST}/9`, 'PUT', () => HELPER)
      const c = await mountPage()
      try {
        await sendMainEditThenCancel(c, main.sent)
        await editHelperAndTypeUser(c)
        await settle(c, main)
        await vi.waitFor(() => expect(gets.count).toBe(listGets))
        expect(alerts(c)).toHaveLength(0)
        expect(formTitle(c)).toBe('Edit binding')
        expect(inputValue(c, '#binding-agent')).toBe('helper')
        expect(inputValue(c, '#binding-user-id')).toBe(HELPER_USER)
        if (expectedNotice === null) expect(notice(c).exists()).toBe(false)
        else expect(notice(c).text()).toBe(expectedNotice)
        expect(main.sent).toEqual([HELD_BODY])
        expect(helperSent).toEqual([])
      }
      finally {
        main.release()
        main.off()
        offHelper()
        offGets()
        c.unmount()
      }
    })

    it('reports a new binding\'s save that got no answer, once another card\'s Edit replaced its form, as maybe not saved', async () => {
      bindingsResponse = [HELPER]
      const { gets, off: offGets } = countListGets()
      const answer = held()
      unreachable.save = true
      unreachable.sent = []
      unreachable.gate = answer.gate
      const c = await mountPage()
      try {
        await openCreate(c)
        await saveButton(c).trigger('click')
        await vi.waitFor(() => expect(unreachable.sent).toHaveLength(1))
        await cancel(c)
        await nextTick()
        await editButtons(c)[0]!.trigger('click')
        await nextTick()
        await c.find('#binding-user-id').setValue(HELPER_USER)
        answer.release()
        await vi.waitFor(() => expect(gets.count).toBe(2))
        await settled(c)
        expect(notice(c).text()).toBe('The main binding may not have saved, because the server did not confirm it. Check the list below.')
        expect(alerts(c)).toHaveLength(0)
        expect(formTitle(c)).toBe('Edit binding')
        expect(inputValue(c, '#binding-user-id')).toBe(HELPER_USER)
        expect(unreachable.sent).toEqual([CREATE_BODY])
      }
      finally {
        answer.release()
        unreachable.save = false
        unreachable.gate = Promise.resolve()
        offGets()
        c.unmount()
      }
    })

    it.each([
      { label: 'refused', outcome: 'refused', expectedNotice: REFUSED_NOTICE, listGets: 1 },
      { label: 'successful', outcome: 'saved', expectedNotice: null, listGets: 2 },
    ] as const)('leaves the form + New binding opened after a cancelled $label save clean', async ({ outcome, expectedNotice, listGets }) => {
      bindingsResponse = [MAIN, HELPER]
      const { gets, off: offGets } = countListGets()
      const main = heldMainSave(outcome)
      const c = await mountPage()
      try {
        await sendMainEditThenCancel(c, main.sent)
        expect(formTitle(c)).toBeUndefined()
        await newBindingButton(c).trigger('click')
        await nextTick()
        await settle(c, main)
        await vi.waitFor(() => expect(gets.count).toBe(listGets))
        expect(formTitle(c)).toBe('New binding')
        expect(alerts(c)).toHaveLength(0)
        expect(inputValue(c, '#binding-agent')).toBe('')
        expect(inputValue(c, '#binding-user-id')).toBe('')
        expect(inputValue(c, '#binding-notifier-cooldown')).toBe('')
        if (expectedNotice === null) expect(notice(c).exists()).toBe(false)
        else expect(notice(c).text()).toBe(expectedNotice)
        expect(main.sent).toEqual([HELD_BODY])
      }
      finally {
        main.release()
        main.off()
        offGets()
        c.unmount()
      }
    })

    it.each([
      ['another card\'s Edit', 'refused', 'Edit binding', HELPER_USER],
      ['another card\'s Edit', 'saved', 'Edit binding', HELPER_USER],
      ['+ New binding', 'refused', 'New binding', '444555666'],
      ['+ New binding', 'saved', 'New binding', '444555666'],
    ] as const)('leaves the form %s opened without Cancel as typed when the save it replaced was %s', async (via, outcome, title, typed) => {
      bindingsResponse = [MAIN, HELPER]
      const main = heldMainSave(outcome)
      const c = await mountPage()
      try {
        await sendMainEdit(c, main.sent)
        await (via === '+ New binding' ? newBindingButton(c) : editButtons(c)[1]!).trigger('click')
        await nextTick()
        await c.find('#binding-user-id').setValue(typed)
        await settle(c, main)
        expect(alerts(c)).toHaveLength(0)
        expect(formTitle(c)).toBe(title)
        expect(inputValue(c, '#binding-user-id')).toBe(typed)
      }
      finally {
        main.release()
        main.off()
        c.unmount()
      }
    })

    it('keeps the next form\'s Save at Saving… until the save it replaced settles, then saves that form\'s own values', async () => {
      bindingsResponse = [MAIN, HELPER]
      const { gets, off: offGets } = countListGets()
      const main = heldMainSave('saved')
      const { sent: helperSent, off: offHelper } = stub(`${LIST}/9`, 'PUT', () => HELPER)
      const c = await mountPage()
      try {
        await sendMainEditThenCancel(c, main.sent)
        await editHelperAndTypeUser(c)
        expect(saveButton(c).text()).toBe('Saving…')
        expect(saveButton(c).attributes('disabled')).toBeDefined()
        await saveButton(c).trigger('click')
        await flushPromises()
        expect(helperSent).toEqual([])
        expect(alerts(c)).toHaveLength(0)
        expect(gets.count).toBe(1)
        await settle(c, main)
        await vi.waitFor(() => expect(gets.count).toBe(2))
        expect(saveButton(c).text()).toBe('Save')
        expect(saveButton(c).attributes('disabled')).toBeUndefined()
        expect(alerts(c)).toHaveLength(0)
        await saveButton(c).trigger('click')
        await vi.waitFor(() => expect(formTitle(c)).toBeUndefined())
        await vi.waitFor(() => expect(gets.count).toBe(3))
        expect(helperSent).toEqual([{ ...EDIT_BODY, agentId: 2, telegramUserId: HELPER_USER }])
        expect(main.sent).toEqual([HELD_BODY])
        expect(alerts(c)).toHaveLength(0)
      }
      finally {
        main.release()
        main.off()
        offHelper()
        offGets()
        c.unmount()
      }
    })

    it.each(['refused', 'saved'] as const)('disables only the Edit of the binding whose save is in flight, until that save was %s', async (outcome) => {
      bindingsResponse = [MAIN, HELPER]
      const main = heldMainSave(outcome)
      const c = await mountPage()
      try {
        await sendMainEditThenCancel(c, main.sent)
        expect(editButtons(c).map(b => b.attributes('disabled'))).toEqual(['', undefined])
        expect(newBindingButton(c).attributes('disabled')).toBeUndefined()
        main.release()
        await main.replied
        await vi.waitFor(() => expect(editButtons(c).map(b => b.attributes('disabled'))).toEqual([undefined, undefined]))
      }
      finally {
        main.release()
        main.off()
        c.unmount()
      }
    })
  })
})

describe('telegram bindings page — a bot JClaw could not connect (JF-1547)', () => {
  const OFFLINE = { since: '2025-03-04T10:00:00Z', reason: 'connection reset by peer', retrying: true }
  const notice = (c: VueWrapper) => c.find('[data-testid="bot-offline-7"]')
  // Past the answer of a read already counted, which real timers deliver.
  const settled = async () => {
    await new Promise(resolve => setTimeout(resolve, 50))
    await flushPromises()
  }

  afterEach(() => vi.useRealTimers())

  it('says on its card since when, why and that JClaw keeps trying, and only on that card', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING', enabled: true, offline: OFFLINE }),
      binding({ id: 8, transport: 'POLLING', enabled: true, agentName: 'helper', offline: null })]
    const c = await mountSuspended(Telegram)
    expect(notice(c).text()).toBe('Offline since 4 Mar 2025: connection reset by peer. JClaw keeps trying to connect it.')
    expect(notice(c).attributes('role')).toBe('status')
    expect(c.find('[data-testid="bot-offline-8"]').exists()).toBe(false)
    c.unmount()
  })

  it('says that a bot the channel refused is not tried again', async () => {
    bindingsResponse = [binding({ id: 7, transport: 'POLLING', enabled: true,
      offline: { ...OFFLINE, reason: 'Telegram refused it.', retrying: false } })]
    const c = await mountSuspended(Telegram)
    expect(notice(c).text()).toBe('Offline since 4 Mar 2025: Telegram refused it. '
      + 'JClaw does not try again: check the bot\'s settings.')
    c.unmount()
  })

  it('drops the notice by itself once the bot is connected, and stops asking', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    bindingsResponse = [binding({ id: 7, transport: 'POLLING', enabled: true, offline: OFFLINE })]
    const c = await mountSuspended(Telegram)
    const intervals = vi.getTimerCount()
    expect(notice(c).exists()).toBe(true)

    vi.advanceTimersByTime(14_999)
    bindingsResponse = [binding({ id: 7, transport: 'POLLING', enabled: true, offline: null })]
    await flushPromises()
    expect(notice(c).exists()).toBe(true)
    vi.advanceTimersByTime(1)

    await vi.waitFor(() => expect(notice(c).exists()).toBe(false))
    expect(vi.getTimerCount()).toBe(intervals - 1)
    c.unmount()
  })

  it('keeps its cards and the notice through a read that fails, and asks again until one succeeds', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    bindingsResponse = [binding({ id: 7, transport: 'POLLING', enabled: true, offline: OFFLINE })]
    const c = await mountSuspended(Telegram)
    const intervals = vi.getTimerCount()

    bindingsDown = true
    vi.advanceTimersByTime(15_000)
    await vi.waitFor(() => expect(bindingsReads).toBe(2))
    await settled()
    expect(notice(c).text()).toBe('Offline since 4 Mar 2025: connection reset by peer. JClaw keeps trying to connect it.')
    expect(c.text()).not.toContain('No bindings yet')
    expect(vi.getTimerCount()).toBe(intervals)

    bindingsDown = false
    bindingsResponse = [binding({ id: 7, transport: 'POLLING', enabled: true, offline: null })]
    vi.advanceTimersByTime(15_000)
    await vi.waitFor(() => expect(notice(c).exists()).toBe(false))
    expect(bindingsReads).toBe(3)
    expect(c.find('[aria-label="Edit binding"]').exists()).toBe(true)
    c.unmount()
  })

  it('stops asking when the page is left while a bot is offline', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    bindingsResponse = [binding({ id: 7, transport: 'POLLING', enabled: true, offline: OFFLINE })]
    const c = await mountSuspended(Telegram)
    const intervals = vi.getTimerCount()
    c.unmount()
    expect(vi.getTimerCount()).toBe(intervals - 1)
  })
})
