import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import type { DOMWrapper, VueWrapper } from '@vue/test-utils'
import { createFetchError } from 'ofetch'
import { clearNuxtData } from '#app'
import { defineComponent, h, nextTick } from 'vue'
import type { H3Event } from 'h3'
import Slack from '~/pages/channels/slack.vue'
import ConfirmDialog from '~/components/ConfirmDialog.vue'

/**
 * pages/channels/slack.vue flow coverage. slack.page.test.ts pins the
 * structural rendering (setup guidance, Request URL display, owner
 * requirement, transport switch); slack-scope-warning.test.ts pins the
 * JCLAW-458 banner. This spec drives the remaining CRUD + interaction flows:
 *
 *   - Create: field-by-field canSave gating (agent → botToken →
 *     signingSecret → owner) and the exact POST body.
 *   - Socket-mode create: appToken replaces signingSecret; webhookBaseUrl
 *     sent blank; POST body shape.
 *   - A refused save shows the server's reason, or the request and status when
 *     the answer carries no envelope, and keeps the form open (JF-1190).
 *   - Card enable/disable switch PUTs { enabled }.
 *   - Delete: ConfirmDialog cancel skips, confirm fires DELETE.
 *   - Agent autocomplete: query filtering, selection via mousedown,
 *     stale-id invalidation on edit + "pick from dropdown" warning.
 *   - copyText: clipboard write + Copied state handoff between buttons,
 *     and the denied-clipboard no-op.
 *   - Form URL preview branches: amber prompt with no base, "generated
 *     when you save" with a base but no id, full URLs when editing.
 */

// A binding save that gets no response at all, as when JClaw is down, once `gate` resolves; `sent` keeps the body it carried.
// `probe` makes every card's Test get no response, rejecting at once rather than waiting on `gate`; `probes` keeps the URLs it was sent to.
const unreachable = vi.hoisted(() => ({ save: false, sent: [] as unknown[], gate: Promise.resolve(), probe: false, probes: [] as string[] }))
mockNuxtImport('$fetch', () => (url: string, opts?: { method?: string, body?: unknown }) => {
  if (unreachable.save && url === '/api/channels/slack/bindings' && opts?.method === 'POST') {
    unreachable.sent.push(opts.body)
    return unreachable.gate.then(() => Promise.reject(createFetchError({ request: url, options: opts, error: new TypeError('fetch failed') } as never)))
  }
  if (unreachable.probe && /^\/api\/channels\/slack\/bindings\/\d+\/test$/.test(url) && opts?.method === 'POST') {
    unreachable.probes.push(url)
    return Promise.reject(createFetchError({ request: url, options: opts, error: new TypeError('fetch failed') } as never))
  }
  return (globalThis.$fetch as unknown as (u: string, o?: { method?: string }) => Promise<unknown>)(url, opts)
})

const AGENTS = [
  { id: 1, name: 'main', enabled: true, isMain: true, modelProvider: 'openrouter', modelId: 'gpt-4.1' },
  { id: 2, name: 'helper', enabled: true, isMain: false, modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5' },
]

function binding(overrides: Record<string, unknown> = {}) {
  return {
    id: 7,
    agentId: 1,
    agentName: 'main',
    ownerUserId: 'U-OWNER',
    transport: 'HTTP',
    webhookBaseUrl: 'https://jclaw.tnet.ts.net',
    effectiveRequestUrl: null,
    hasSigningSecret: true,
    hasAppToken: false,
    botUserId: null,
    teamId: null,
    enabled: true,
    replyToMode: null,
    createdAt: null,
    updatedAt: null,
    ...overrides,
  }
}

const Harness = defineComponent({
  setup() {
    return () => h('div', [h(Slack), h(ConfirmDialog)])
  },
})

let bindingsResponse: unknown[] = []
let tailscaleResponse: Record<string, unknown> = {}
let postBody: Record<string, unknown> | null = null
let putBody: Record<string, unknown> | null = null
let deleted = false

registerEndpoint('/api/agents', () => AGENTS)
registerEndpoint('/api/channels/slack/bindings', () => bindingsResponse)
registerEndpoint('/api/tailscale', () => tailscaleResponse)
registerEndpoint('/api/wireguard', () => ({ enabled: false, publicBaseUrl: null, state: 'off', reason: null, checkedAt: null, since: null }))
registerEndpoint('/api/channels/slack/bindings', {
  method: 'POST',
  handler: async (event) => {
    const { readBody } = await import('h3')
    postBody = await readBody(event) as Record<string, unknown>
    return binding({ id: 9, ...postBody })
  },
})
registerEndpoint('/api/channels/slack/bindings/7', {
  method: 'PUT',
  handler: async (event) => {
    const { readBody } = await import('h3')
    putBody = await readBody(event) as Record<string, unknown>
    return binding(putBody)
  },
})
registerEndpoint('/api/channels/slack/bindings/7', {
  method: 'DELETE',
  handler: () => {
    deleted = true
    return { status: 'ok' }
  },
})

const writeTextMock = vi.fn(async (_text: string) => {})

beforeEach(() => {
  clearNuxtData()
  bindingsResponse = []
  tailscaleResponse = { enabled: true, available: true, publicUrl: 'https://jclaw.tnet.ts.net', error: null }
  postBody = null
  putBody = null
  deleted = false
  writeTextMock.mockClear()
  writeTextMock.mockImplementation(async () => {})
  // jsdom ships no navigator.clipboard — install a capture stub.
  Object.defineProperty(navigator, 'clipboard', {
    value: { writeText: writeTextMock },
    configurable: true,
  })
})

afterEach(() => {
  document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
})

/** Open the create form and pick an agent from the autocomplete dropdown. */
async function openCreateAndPickAgent(c: Awaited<ReturnType<typeof mountSuspended>>, query: string, optionText: string) {
  await c.findAll('button').find((b: DOMWrapper<Element>) => b.text() === '+ New binding')!.trigger('click')
  await nextTick()
  const agentInput = c.find('#binding-agent')
  await agentInput.setValue(query)
  await agentInput.trigger('input')
  await nextTick()
  const option = c.findAll('ul button').find((b: DOMWrapper<Element>) => b.text().includes(optionText))!
  expect(option).toBeDefined()
  await option.trigger('mousedown')
  await nextTick()
}

describe('slack bindings — create flow (canSave gating + POST body)', () => {
  it('unlocks Save field by field and POSTs the trimmed HTTP-transport payload', async () => {
    const c = await mountSuspended(Slack)
    await flushPromises()

    await c.findAll('button').find((b: DOMWrapper<Element>) => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    const saveBtn = c.findAll('button').find(b => b.text() === 'Save')!

    // No agent yet → locked.
    expect(saveBtn.attributes('disabled')).toBeDefined()

    // Autocomplete narrows on the query: 'ma' matches only 'main'.
    const agentInput = c.find('#binding-agent')
    await agentInput.setValue('ma')
    await agentInput.trigger('input')
    await nextTick()
    const options = c.findAll('ul button')
    expect(options).toHaveLength(1)
    expect(options[0]!.text()).toContain('main')
    await options[0]!.trigger('mousedown')
    await nextTick()
    expect((agentInput.element as HTMLInputElement).value).toBe('main')

    // Agent picked, but botToken is required on create.
    expect(saveBtn.attributes('disabled')).toBeDefined()
    await c.find('#binding-bot-token').setValue('xoxb-1')
    await nextTick()

    // HTTP transport also needs the signing secret.
    expect(saveBtn.attributes('disabled')).toBeDefined()
    await c.find('#binding-signing-secret').setValue('shh')
    await nextTick()

    // main agent → owner-locked until an owner id is set.
    expect(saveBtn.attributes('disabled')).toBeDefined()
    await c.find('#binding-owner-user-id').setValue('U1')
    await nextTick()
    expect(saveBtn.attributes('disabled')).toBeUndefined()

    await saveBtn.trigger('click')
    // The POST stub is async (dynamic h3 import) — wait for the capture
    // rather than assuming one flushPromises spans the whole mutate chain.
    await vi.waitFor(() => expect(postBody).not.toBeNull())

    expect(postBody).toEqual({
      agentId: 1,
      transport: 'HTTP',
      webhookBaseUrl: 'https://jclaw.tnet.ts.net', // pre-filled from the funnel
      ownerUserId: 'U1',
      enabled: true,
      botToken: 'xoxb-1',
      signingSecret: 'shh',
    })
    // Form closed after a successful save — closeModal() runs only after the
    // async mutate resolves, so wait for the form field to drop out of the
    // DOM. (The "+ New binding" header button always contains the phrase,
    // so assert on a form field.)
    await vi.waitFor(() => expect(c.find('#binding-bot-token').exists()).toBe(false))
  })

  it('Socket Mode requires the app token instead and sends a blank webhook base', async () => {
    const c = await mountSuspended(Slack)
    await flushPromises()

    // helper is not the main agent → no owner requirement in play.
    await openCreateAndPickAgent(c, 'help', 'helper')
    await c.find('#binding-transport').setValue('SOCKET')
    await nextTick()
    await c.find('#binding-bot-token').setValue('xoxb-2')
    await nextTick()

    // botToken alone is not enough on Socket Mode — the app token gates.
    const saveBtn = c.findAll('button').find(b => b.text() === 'Save')!
    expect(saveBtn.attributes('disabled')).toBeDefined()
    await c.find('#binding-app-token').setValue('xapp-1')
    await nextTick()
    expect(saveBtn.attributes('disabled')).toBeUndefined()

    await saveBtn.trigger('click')
    await flushPromises()

    expect(postBody).toEqual({
      agentId: 2,
      transport: 'SOCKET',
      webhookBaseUrl: '', // Socket Mode ignores the public base
      ownerUserId: null, // blank owner clears to null
      enabled: true,
      botToken: 'xoxb-2',
      appToken: 'xapp-1',
    })
  })
})

describe('slack bindings — card actions', () => {
  it('the card switch PUTs the flipped enabled flag', async () => {
    bindingsResponse = [binding({ enabled: true })]
    const c = await mountSuspended(Slack)
    await flushPromises()

    await c.find('button[role="switch"]').trigger('click')
    await vi.waitFor(() => expect(putBody).not.toBeNull())

    expect(putBody).toEqual({ enabled: false })
  })

  it('cancel on the delete dialog skips the DELETE', async () => {
    bindingsResponse = [binding()]
    const c = await mountSuspended(Harness)
    await flushPromises()

    await c.find('[aria-label="Delete binding"]').trigger('click')
    await flushPromises()

    const dialog = document.body.querySelector('[role="dialog"]')
    expect(dialog?.textContent).toContain('Delete the Slack binding for main')
    const cancelBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === 'Cancel')
    expect(cancelBtn).toBeTruthy()
    cancelBtn!.click()
    await flushPromises()
    await flushPromises()

    expect(deleted).toBe(false)
  })

  it('confirm on the delete dialog fires DELETE for the binding', async () => {
    bindingsResponse = [binding()]
    const c = await mountSuspended(Harness)
    await flushPromises()

    await c.find('[aria-label="Delete binding"]').trigger('click')
    await flushPromises()

    const confirmBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === 'Delete')
    expect(confirmBtn).toBeTruthy()
    confirmBtn!.click()
    await vi.waitFor(() => expect(deleted).toBe(true))
  })
})

describe('slack bindings — agent autocomplete edge cases', () => {
  it('editing past the match invalidates the selected id and warns after blur', async () => {
    const c = await mountSuspended(Slack)
    await flushPromises()

    await openCreateAndPickAgent(c, 'help', 'helper')
    const agentInput = c.find('#binding-agent')

    // Typo past the match: id invalidated, dropdown has nothing to offer.
    await agentInput.setValue('helperX')
    await agentInput.trigger('input')
    await nextTick()
    expect(c.find('ul').exists()).toBe(false) // no matching agents

    await agentInput.trigger('blur')
    await nextTick()
    expect(c.text()).toContain('Select an agent from the dropdown before saving.')

    // Save is locked again — the stale id did not survive the typo.
    const saveBtn = c.findAll('button').find(b => b.text() === 'Save')!
    expect(saveBtn.attributes('disabled')).toBeDefined()
  })
})

describe('slack bindings — clipboard copy', () => {
  it('copies the Request URL, shows Copied, and hands the state to the next copy', async () => {
    bindingsResponse = [binding({ effectiveRequestUrl: 'https://jclaw.tnet.ts.net/api/webhooks/slack/7' })]
    const c = await mountSuspended(Slack)
    await flushPromises()

    const requestCopy = c.findAll('button')
      .find(b => b.attributes('aria-label') === 'Copy request URL')!
    expect(requestCopy).toBeDefined()
    await requestCopy.trigger('click')
    await flushPromises()

    expect(writeTextMock).toHaveBeenCalledWith('https://jclaw.tnet.ts.net/api/webhooks/slack/7')
    expect(requestCopy.attributes('aria-label')).toBe('Copied')

    // Copying the interactivity URL moves the Copied state over.
    const interactiveCopy = c.findAll('button')
      .find(b => b.attributes('aria-label') === 'Copy interactivity URL')!
    await interactiveCopy.trigger('click')
    await flushPromises()

    expect(writeTextMock).toHaveBeenCalledWith('https://jclaw.tnet.ts.net/api/webhooks/slack/7/interactive')
    expect(interactiveCopy.attributes('aria-label')).toBe('Copied')
    expect(requestCopy.attributes('aria-label')).toBe('Copy request URL')
  })

  it('a denied clipboard is a silent no-op — no Copied state, no crash', async () => {
    writeTextMock.mockRejectedValueOnce(new Error('denied'))
    bindingsResponse = [binding({ effectiveRequestUrl: 'https://jclaw.tnet.ts.net/api/webhooks/slack/7' })]
    const c = await mountSuspended(Slack)
    await flushPromises()

    const requestCopy = c.findAll('button')
      .find(b => b.attributes('aria-label') === 'Copy request URL')!
    await requestCopy.trigger('click')
    await flushPromises()

    expect(requestCopy.attributes('aria-label')).toBe('Copy request URL')
  })
})

describe('slack bindings — form Request-URL preview branches', () => {
  it('prompts for a public URL with no base, then explains the id-on-save gap once a base is typed', async () => {
    // Funnel off + jsdom localhost origin → nothing to pre-fill.
    tailscaleResponse = { enabled: false, available: false, publicUrl: null, error: null }
    const c = await mountSuspended(Slack)
    await flushPromises()

    await c.findAll('button').find((b: DOMWrapper<Element>) => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    expect(c.text()).toContain('Enter your public HTTPS URL')

    await c.find('#binding-webhook-base').setValue('https://x.example.com')
    await nextTick()
    // A base without a binding id: the full URL only exists after save.
    expect(c.text()).not.toContain('Enter your public HTTPS URL')
    expect(c.text()).toContain('The full Request URL is generated when you save')
  })

  it('builds both request URLs from the edited base when editing, with working copy buttons', async () => {
    // effectiveRequestUrl stays null so the card section is absent — the
    // form's own preview (and its copy buttons) are the only match targets.
    bindingsResponse = [binding({ webhookBaseUrl: 'https://ex.example.com', effectiveRequestUrl: null })]
    const c = await mountSuspended(Slack)
    await flushPromises()

    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()

    expect(c.text()).toContain('https://ex.example.com/api/webhooks/slack/7')
    expect(c.text()).toContain('https://ex.example.com/api/webhooks/slack/7/interactive')

    await c.findAll('button').find(b => b.attributes('aria-label') === 'Copy interactivity URL')!
      .trigger('click')
    await flushPromises()
    expect(writeTextMock).toHaveBeenCalledWith('https://ex.example.com/api/webhooks/slack/7/interactive')
  })
})

describe('the binding form says why a save was refused (JF-1190)', () => {
  const LIST = '/api/channels/slack/bindings'
  // Shaped as ApiErrorTemplates writes each code's envelope.
  const CONFLICT_TEMPLATE = {
    whatBroke: 'The change clashes with something that already exists.',
    whatToCheck: 'Check whether the name, binding or record you are creating is already in use.',
    howToRetry: 'Choose a different name, or edit the existing record instead of creating one.',
  }
  const conflictLines = (message: string) => [
    message,
    'What broke — The change clashes with something that already exists.',
    'What to check — Check whether the name, binding or record you are creating is already in use.',
    'How to retry — Choose a different name, or edit the existing record instead of creating one.',
  ]
  const TOKEN_CONFLICT_MESSAGE = 'A binding with this bot token already exists'
  const AGENT_BOUND_TEMPLATE = {
    whatBroke: 'That agent already backs another binding on this channel.',
    whatToCheck: 'An agent backs one binding per channel, so two bots or numbers never share its memory. Check which binding uses it.',
    howToRetry: 'Pick another agent, or first move that binding to another agent or delete it.',
  }
  const agentBoundLines = (message: string) => [
    message,
    'What broke — That agent already backs another binding on this channel.',
    'What to check — An agent backs one binding per channel, so two bots or numbers never share its memory. Check which binding uses it.',
    'How to retry — Pick another agent, or first move that binding to another agent or delete it.',
  ]
  const CREATE_BODY = {
    agentId: 2,
    transport: 'HTTP',
    webhookBaseUrl: 'https://jclaw.tnet.ts.net',
    ownerUserId: null,
    enabled: true,
    botToken: 'xoxb-1',
    signingSecret: 'shh',
  }
  const EDIT_BODY = {
    agentId: 1,
    transport: 'HTTP',
    webhookBaseUrl: 'https://jclaw.tnet.ts.net',
    ownerUserId: 'U-OWNER',
  }
  const PROBE_BAD_GATEWAY = '[POST] "/api/channels/slack/bindings/7/test": 502'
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
  const WARNING = 'This bot token cannot look up channels by name (missing the channels:read / groups:read scope), '
    + 'so name-based delivery will fail. Add the scope and reinstall, or deliver by channel id.'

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

  async function openCreate(c: VueWrapper) {
    await openCreateAndPickAgent(c, 'help', 'helper')
    await c.find('#binding-bot-token').setValue('xoxb-1')
    await c.find('#binding-signing-secret').setValue('shh')
  }

  async function openEdit(c: VueWrapper) {
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
  }

  async function mountPage() {
    const c = await mountSuspended(Slack)
    await flushPromises()
    return c
  }

  it('shows the token conflict when a new binding is refused, and keeps the form open', async () => {
    bindingsResponse = [binding()]
    const { sent, off } = stub(LIST, 'POST', refusing(409, { type: 'error', code: 'conflict', message: TOKEN_CONFLICT_MESSAGE, template: CONFLICT_TEMPLATE }))
    try {
      const c = await mountPage()
      // The module-level handler still serves the GET list beside the POST stub.
      expect(c.findAll('[aria-label="Edit binding"]')).toHaveLength(1)
      await openCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(sent).toEqual([CREATE_BODY])
      expect(postBody).toBeNull()
      expect(alertLines(c)).toEqual(conflictLines(TOKEN_CONFLICT_MESSAGE))
      expect(formTitle(c)).toBe('New binding')
    }
    finally {
      off()
    }
  })

  it('shows the agent conflict when the agent was bound meanwhile', async () => {
    const message = 'Agent \'helper\' is already bound to another Slack binding'
    const { sent, off } = stub(LIST, 'POST', refusing(409, { type: 'error', code: 'agent_already_bound', message, template: AGENT_BOUND_TEMPLATE }))
    try {
      const c = await mountPage()
      await openCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(sent).toEqual([CREATE_BODY])
      expect(alertLines(c)).toEqual(agentBoundLines(message))
      expect(formTitle(c)).toBe('New binding')
    }
    finally {
      off()
    }
  })

  it('shows why an edit was refused when its agent was disabled meanwhile', async () => {
    bindingsResponse = [binding()]
    const { sent, off } = stub(`${LIST}/7`, 'PUT', refusing(400, {
      type: 'error',
      code: 'invalid_request',
      message: 'agentId must reference an enabled agent',
      template: {
        whatBroke: 'The request was not in a form the server could accept.',
        whatToCheck: 'The message above names the field or value that was refused.',
        howToRetry: 'Correct that value and submit again.',
      },
    }))
    try {
      const c = await mountPage()
      await openEdit(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(sent).toEqual([EDIT_BODY])
      expect(alertLines(c)).toEqual([
        'agentId must reference an enabled agent',
        'What broke — The request was not in a form the server could accept.',
        'What to check — The message above names the field or value that was refused.',
        'How to retry — Correct that value and submit again.',
      ])
      expect(formTitle(c)).toBe('Edit binding')
    }
    finally {
      off()
    }
  })

  it('shows the request and status, and keeps the form open, when the answer is a 500 page', async () => {
    bindingsResponse = [binding()]
    const { sent, off } = stub(`${LIST}/7`, 'PUT', refusing(500, '<html><body>Internal Server Error</body></html>'))
    try {
      const c = await mountPage()
      await openEdit(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(sent).toEqual([EDIT_BODY])
      expect(alertLines(c)).toEqual(['[PUT] "/api/channels/slack/bindings/7": 500'])
      expect(formTitle(c)).toBe('Edit binding')
    }
    finally {
      off()
    }
  })

  it('shows the request and status when an edited binding was deleted elsewhere', async () => {
    bindingsResponse = [binding()]
    const { sent, off } = stub(`${LIST}/7`, 'PUT', refusing(404, '<html><body>Not found</body></html>'))
    try {
      const c = await mountPage()
      await openEdit(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(sent).toEqual([EDIT_BODY])
      expect(alertLines(c)).toEqual(['[PUT] "/api/channels/slack/bindings/7": 404'])
      expect(formTitle(c)).toBe('Edit binding')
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
      expect(alertLines(c)).toEqual(['[POST] "/api/channels/slack/bindings": <no response> fetch failed'])
      expect(formTitle(c)).toBe('New binding')
    }
    finally {
      unreachable.save = false
    }
  })

  it('drops the refusal once the form is cancelled and opened again', async () => {
    const { off } = stub(LIST, 'POST', refusing(409, { type: 'error', code: 'conflict', message: TOKEN_CONFLICT_MESSAGE, template: CONFLICT_TEMPLATE }))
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
    bindingsResponse = [binding()]
    const { off } = stub(LIST, 'POST', refusing(409, { type: 'error', code: 'conflict', message: TOKEN_CONFLICT_MESSAGE, template: CONFLICT_TEMPLATE }))
    try {
      const c = await mountPage()
      await openCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alertLines(c)).toEqual(conflictLines(TOKEN_CONFLICT_MESSAGE)))
      await openEdit(c)
      expect(formTitle(c)).toBe('Edit binding')
      expect(alerts(c)).toHaveLength(0)
    }
    finally {
      off()
    }
  })

  it('drops an edit\'s refusal when + New binding opens the form', async () => {
    bindingsResponse = [binding()]
    const { off } = stub(`${LIST}/7`, 'PUT', refusing(409, { type: 'error', code: 'conflict', message: TOKEN_CONFLICT_MESSAGE, template: CONFLICT_TEMPLATE }))
    try {
      const c = await mountPage()
      await openEdit(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alertLines(c)).toEqual(conflictLines(TOKEN_CONFLICT_MESSAGE)))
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
    bindingsResponse = [binding()]
    const save = held()
    const { sent, off } = stub(`${LIST}/7`, 'PUT', async () => {
      await save.gate
      return binding()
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
    bindingsResponse = [binding()]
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
    bindingsResponse = [binding()]
    unreachable.probe = true
    unreachable.probes = []
    try {
      const c = await mountPage()
      await testButton(c).trigger('click')
      await vi.waitFor(() => expect(probeCard(c).exists()).toBe(true))
      expect(unreachable.probes).toEqual([`${LIST}/7/test`])
      expect(probeCard(c).text()).toBe('[POST] "/api/channels/slack/bindings/7/test": <no response> fetch failed')
    }
    finally {
      unreachable.probe = false
    }
  })

  it('shows each card its own reason when two cards\' probes fail at once', async () => {
    bindingsResponse = [binding(), binding({ id: 8, agentId: 2, agentName: 'helper', ownerUserId: null })]
    unreachable.probe = true
    unreachable.probes = []
    try {
      const c = await mountPage()
      const [first, second] = c.findAll('[title^="Test binding"]')
      await Promise.all([first!.trigger('click'), second!.trigger('click')])
      await vi.waitFor(() => expect(c.findAll('[data-testid^="probe-result-"]')).toHaveLength(2))
      expect(unreachable.probes).toEqual([`${LIST}/7/test`, `${LIST}/8/test`])
      expect(c.find('[data-testid="probe-result-7"]').text()).toBe('[POST] "/api/channels/slack/bindings/7/test": <no response> fetch failed')
      expect(c.find('[data-testid="probe-result-8"]').text()).toBe('[POST] "/api/channels/slack/bindings/8/test": <no response> fetch failed')
    }
    finally {
      unreachable.probe = false
    }
  })

  it('shows the request and status when the probed binding was deleted elsewhere', async () => {
    bindingsResponse = [binding()]
    const { sent, off } = stub(`${LIST}/7/test`, 'POST', refusing(404, '<html><body>Not found</body></html>'))
    try {
      const c = await mountPage()
      await testButton(c).trigger('click')
      await vi.waitFor(() => expect(probeCard(c).exists()).toBe(true))
      expect(sent).toHaveLength(1)
      expect(probeCard(c).text()).toBe('[POST] "/api/channels/slack/bindings/7/test": 404')
    }
    finally {
      off()
    }
  })

  it('says the probe failed when its refusal carries an empty message', async () => {
    bindingsResponse = [binding()]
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

  it('replaces a refused probe\'s reason with the next probe\'s OK, and refreshes the list only on the OK', async () => {
    bindingsResponse = [binding()]
    const replies = [refusing(401, AUTH_REQUIRED), () => ({ ok: true, botUserId: 'UBOTOK', teamId: 'T1', teamName: 'Acme', error: null })]
    const { sent, off } = stub(`${LIST}/7/test`, 'POST', event => replies[sent.length - 1]!(event))
    const { gets, off: offGets } = countListGets()
    let mounted: VueWrapper | undefined
    try {
      const c = await mountPage()
      mounted = c
      const loaded = gets.count
      await testButton(c).trigger('click')
      await vi.waitFor(() => expect(probeCard(c).text()).toBe('Authentication required'))
      await vi.waitFor(() => expect(testButton(c).text()).toBe('Test'))
      await flushPromises()
      expect(gets.count).toBe(loaded)
      await testButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(2))
      await vi.waitFor(() => expect(gets.count).toBe(loaded + 1))
      expect(probeCard(c).text()).toBe('OK — connected as UBOTOK in Acme')
    }
    finally {
      off()
      offGets()
      mounted?.unmount()
    }
  })

  it('clears a refusal when the next save starts, replaces it with that save\'s refusal, and closes once a save succeeds', async () => {
    const second = held()
    const agentConflict = 'Agent \'helper\' is already bound to another Slack binding'
    const created = binding({ id: 9, agentId: 2, agentName: 'helper', ownerUserId: null })
    const replies = [
      refusing(409, { type: 'error', code: 'conflict', message: TOKEN_CONFLICT_MESSAGE, template: CONFLICT_TEMPLATE }),
      async (event: H3Event) => {
        await second.gate
        return refusing(409, { type: 'error', code: 'agent_already_bound', message: agentConflict, template: AGENT_BOUND_TEMPLATE })(event)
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
      await vi.waitFor(() => expect(alertLines(c)).toEqual(conflictLines(TOKEN_CONFLICT_MESSAGE)))
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(2))
      expect(alerts(c)).toHaveLength(0)
      second.release()
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(alertLines(c)).toEqual(agentBoundLines(agentConflict))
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
    bindingsResponse = [binding()]
    const probe = held()
    const offProbe = registerEndpoint(`${LIST}/7/test`, {
      method: 'POST',
      handler: async () => {
        await probe.gate
        return { ok: true, botUserId: 'U-BOT', teamId: 'T1', teamName: 'Acme', error: null }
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

  it('closes the form, lists the new binding and still shows the scope warning once the save succeeds', async () => {
    bindingsResponse = [binding()]
    const created = binding({ id: 9, agentId: 2, agentName: 'helper', ownerUserId: null, deliveryScopeWarning: WARNING })
    const { sent, off } = stub(LIST, 'POST', () => {
      bindingsResponse = [binding(), created]
      return created
    })
    try {
      const c = await mountPage()
      await openCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(c.findAll('[aria-label="Edit binding"]')).toHaveLength(2))
      expect(sent).toEqual([CREATE_BODY])
      expect(formTitle(c)).toBeUndefined()
      expect(alerts(c)).toHaveLength(0)
      expect(c.find('[data-testid="scope-notice"] span.flex-1').text()).toBe(`helper: ${WARNING}`)
    }
    finally {
      off()
    }
  })

  describe('a save still in flight when its form is cancelled or replaced (JF-1213)', () => {
    const MAIN = binding()
    const HELPER = binding({ id: 9, agentId: 2, agentName: 'helper', ownerUserId: null })
    const HELD_BODY = { ...EDIT_BODY, ownerUserId: 'U-OTHER' }
    const HELPER_OWNER = 'U-HELPER'
    const REFUSED_NOTICE = `The main binding was not saved: ${TOKEN_CONFLICT_MESSAGE}`
    const UNKNOWN_NOTICE = 'The main binding may not have saved, because the server did not confirm it. Check the list below.'
    const inputValue = (c: VueWrapper, selector: string) => (c.find(selector).element as HTMLInputElement).value
    const notice = (c: VueWrapper) => c.find('[data-testid="late-save-notice"] span.flex-1')
    const scopeNotice = (c: VueWrapper) => c.find('[data-testid="scope-notice"] span.flex-1')
    const editButtons = (c: VueWrapper) => c.findAll('[aria-label="Edit binding"]')
    const newBindingButton = (c: VueWrapper) => c.findAll('button').find(b => b.text() === '+ New binding')!
    const cancel = (c: VueWrapper) => c.findAll('button').find(b => b.text() === 'Cancel')!.trigger('click')
    const settled = (c: VueWrapper) => vi.waitFor(() => expect(c.findAll('button').some(b => b.text() === 'Saving…')).toBe(false))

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
          if (outcome === 'refused') {
            return await refusing(409, { type: 'error', code: 'conflict', message: TOKEN_CONFLICT_MESSAGE, template: CONFLICT_TEMPLATE })(event)
          }
          if (outcome === 'unknown') return await refusing(500, '<html><body>Internal Server Error</body></html>')(event)
          return { ...MAIN, ownerUserId: 'U-OTHER', deliveryScopeWarning: WARNING }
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
      await c.find('#binding-owner-user-id').setValue('U-OTHER')
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
    }

    async function sendMainEditThenCancel(c: VueWrapper, sent: unknown[]) {
      await sendMainEdit(c, sent)
      await cancel(c)
      await nextTick()
    }

    async function editHelperAndTypeOwner(c: VueWrapper) {
      await editButtons(c)[1]!.trigger('click')
      await nextTick()
      await c.find('#binding-owner-user-id').setValue(HELPER_OWNER)
    }

    it.each([
      { label: 'a refused save', outcome: 'refused', expectedNotice: REFUSED_NOTICE, expectedScope: null, listGets: 1 },
      { label: 'a save answered with a 500', outcome: 'unknown', expectedNotice: UNKNOWN_NOTICE, expectedScope: null, listGets: 2 },
      { label: 'a successful save', outcome: 'saved', expectedNotice: null, expectedScope: `main: ${WARNING}`, listGets: 2 },
    ] as const)('reports $label on the page once another card\'s Edit replaced its form, and leaves that form as typed', async ({ outcome, expectedNotice, expectedScope, listGets }) => {
      bindingsResponse = [MAIN, HELPER]
      const { gets, off: offGets } = countListGets()
      const main = heldMainSave(outcome)
      const { sent: helperSent, off: offHelper } = stub(`${LIST}/9`, 'PUT', () => HELPER)
      const c = await mountPage()
      try {
        await sendMainEditThenCancel(c, main.sent)
        await editHelperAndTypeOwner(c)
        await settle(c, main)
        await vi.waitFor(() => expect(gets.count).toBe(listGets))
        expect(alerts(c)).toHaveLength(0)
        expect(formTitle(c)).toBe('Edit binding')
        expect(inputValue(c, '#binding-agent')).toBe('helper')
        expect(inputValue(c, '#binding-owner-user-id')).toBe(HELPER_OWNER)
        if (expectedNotice === null) expect(notice(c).exists()).toBe(false)
        else expect(notice(c).text()).toBe(expectedNotice)
        if (expectedScope === null) expect(scopeNotice(c).exists()).toBe(false)
        else expect(scopeNotice(c).text()).toBe(expectedScope)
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
      bindingsResponse = [MAIN]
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
        await c.find('#binding-owner-user-id').setValue('U-NEW')
        answer.release()
        await vi.waitFor(() => expect(gets.count).toBe(2))
        await settled(c)
        expect(notice(c).text()).toBe('The helper binding may not have saved, because the server did not confirm it. Check the list below.')
        expect(alerts(c)).toHaveLength(0)
        expect(formTitle(c)).toBe('Edit binding')
        expect(inputValue(c, '#binding-owner-user-id')).toBe('U-NEW')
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
        expect(inputValue(c, '#binding-owner-user-id')).toBe('')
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
      ['another card\'s Edit', 'refused', 'Edit binding', HELPER_OWNER],
      ['another card\'s Edit', 'saved', 'Edit binding', HELPER_OWNER],
      ['+ New binding', 'refused', 'New binding', 'U-NEW'],
      ['+ New binding', 'saved', 'New binding', 'U-NEW'],
    ] as const)('leaves the form %s opened without Cancel as typed when the save it replaced was %s', async (via, outcome, title, typed) => {
      bindingsResponse = [MAIN, HELPER]
      const main = heldMainSave(outcome)
      const c = await mountPage()
      try {
        await sendMainEdit(c, main.sent)
        await (via === '+ New binding' ? newBindingButton(c) : editButtons(c)[1]!).trigger('click')
        await nextTick()
        await c.find('#binding-owner-user-id').setValue(typed)
        await settle(c, main)
        expect(alerts(c)).toHaveLength(0)
        expect(formTitle(c)).toBe(title)
        expect(inputValue(c, '#binding-owner-user-id')).toBe(typed)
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
        await editHelperAndTypeOwner(c)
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
        expect(helperSent).toEqual([{ ...EDIT_BODY, agentId: 2, ownerUserId: HELPER_OWNER }])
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
