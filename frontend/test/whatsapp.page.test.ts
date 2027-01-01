import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mockNuxtImport, mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { createFetchError } from 'ofetch'
import { clearNuxtData, refreshNuxtData } from '#app'
import { nextTick } from 'vue'
import type { H3Event } from 'h3'
import QRCode from 'qrcode'
import WhatsApp from '~/pages/channels/whatsapp.vue'
import { until } from './until'

// JCLAW-444: per-agent WhatsApp bindings with a per-binding transport choice —
// CLOUD_API (official Cloud API, credential fields) or WHATSAPP_WEB (unofficial
// QR-paired Cobalt, ban-warned, no credentials here).
// JCLAW-445: Cloud-API verification UX (verified name/number, template fields,
// 422-on-save error). JCLAW-448: WhatsApp-Web QR pairing UI.

// jsdom has no real canvas; stub the qrcode render so toDataURL
// returns a deterministic data URL without touching a canvas.
vi.mock('qrcode', () => ({
  default: { toDataURL: vi.fn(async () => 'data:image/png;base64,STUBQR') },
}))

// A binding save that gets no response at all, as when JClaw is down, once `gate` resolves; `sent` keeps the body it carried.
// With `qr` set, a QR poll sent then gets no response either, once the `qrGate` of that moment resolves; `qrPolls` counts them.
const unreachable = vi.hoisted(() => ({ save: false, sent: [] as unknown[], gate: Promise.resolve(), qr: false, qrPolls: 0, qrGate: Promise.resolve() }))
// The QR polls whose $fetch has settled, its retry included: the wait for a poll whose answer changes nothing on screen.
// Kept per test, as a poll still out when its test ends settles during the next.
const qrFetches = vi.hoisted(() => ({ ofThisTest: { settled: 0 } }))
// Every request the page sends, as `METHOD url`, in order.
const sentRequests = vi.hoisted(() => ({ all: [] as string[] }))
mockNuxtImport('$fetch', () => (url: string, opts?: { method?: string, body?: unknown }) => {
  sentRequests.all.push(`${opts?.method ?? 'GET'} ${url}`)
  const reply = stubbedFetch(url, opts)
  if (url.endsWith('/qr')) {
    const counted = qrFetches.ofThisTest
    const settle = () => {
      counted.settled++
    }
    reply.then(settle, settle)
  }
  return reply
})

function stubbedFetch(url: string, opts?: { method?: string, body?: unknown }): Promise<unknown> {
  if (unreachable.qr && url.endsWith('/qr')) {
    unreachable.qrPolls++
    return unreachable.qrGate.then(() => Promise.reject(createFetchError({ request: url, options: opts, error: new TypeError('fetch failed') } as never)))
  }
  if (unreachable.save && url === '/api/channels/whatsapp/bindings' && opts?.method === 'POST') {
    unreachable.sent.push(opts.body)
    return unreachable.gate.then(() => Promise.reject(createFetchError({ request: url, options: opts, error: new TypeError('fetch failed') } as never)))
  }
  return (globalThis.$fetch as unknown as (u: string, o?: { method?: string }) => Promise<unknown>)(url, opts)
}

const AGENT = { id: 1, name: 'shop', enabled: true, isMain: false, modelProvider: 'openrouter', modelId: 'gpt-4.1' }
const MAIN = { id: 2, name: 'main', enabled: true, isMain: true, modelProvider: 'openrouter', modelId: 'gpt-5' }

function binding(overrides: Record<string, unknown> = {}) {
  return {
    id: 7,
    agentId: 1,
    agentName: 'shop',
    transport: 'CLOUD_API',
    phoneNumberId: 'phone-123',
    hasAccessToken: true,
    hasAppSecret: true,
    hasVerifyToken: true,
    verifiedName: null,
    displayPhoneNumber: null,
    templateName: null,
    templateLanguage: null,
    newMessageInterrupts: false,
    enabled: true,
    createdAt: null,
    updatedAt: null,
    lastDeliveryFailureAt: null,
    lastDeliveryFailureCode: null,
    lastDeliveryFailureTitle: null,
    ...overrides,
  }
}

let bindingsResponse: unknown[] = []
let qrResponse: Record<string, unknown> = { bindingId: 7, transport: 'WHATSAPP_WEB', paired: false, qr: 'pair-string-abc' }
// Counts QR poll hits so the "stops once paired" test can prove the interval
// was torn down (no further polls after paired=true).
let qrPollCount = 0
// A status set here answers the QR poll with an error page instead of qrResponse; a poll sent while `qrHeld` is set
// answers once it resolves. Each poll takes both as they were when it arrived.
let qrFailure: number | null = null
let qrHeld: Promise<void> | null = null
let tailscaleResponse: Record<string, unknown> = {}
let wireguardResponse: Record<string, unknown> = {}

registerEndpoint('/api/agents', () => [AGENT, MAIN])
registerEndpoint('/api/tailscale', () => tailscaleResponse)
registerEndpoint('/api/wireguard', () => wireguardResponse)
registerEndpoint('/api/channels/whatsapp/bindings', () => bindingsResponse)
// JCLAW-448: the QR-pairing poll endpoint. Path id varies; match the suffix.
registerEndpoint('/api/channels/whatsapp/bindings/7/qr', async (event) => {
  qrPollCount++
  const failure = qrFailure
  const answer = qrResponse
  if (qrHeld) await qrHeld
  if (failure === null) return answer
  const { setResponseStatus } = await import('h3')
  setResponseStatus(event, failure)
  return '<html><body>Error</body></html>'
})

// A status set here answers the pair request with an error envelope; a request sent while `pairHeld` is set answers
// once it resolves.
let pairFailure: number | null = null
let pairHeld: Promise<void> | null = null
registerEndpoint('/api/channels/whatsapp/bindings/7/pair', {
  method: 'POST',
  handler: async (event: H3Event) => {
    const failure = pairFailure
    if (pairHeld) await pairHeld
    if (failure === null) return { started: false }
    const { setResponseStatus } = await import('h3')
    setResponseStatus(event, failure)
    return { code: 'internal_error', message: 'The pairing could not start.' }
  },
})

beforeEach(() => {
  // useFetch caches by URL across mounts; clear so each test re-fetches.
  clearNuxtData()
  sentRequests.all = []
  pairFailure = null
  pairHeld = null
  bindingsResponse = []
  qrResponse = { bindingId: 7, transport: 'WHATSAPP_WEB', paired: false, qr: 'pair-string-abc' }
  qrPollCount = 0
  qrFailure = null
  qrHeld = null
  unreachable.qr = false
  unreachable.qrPolls = 0
  unreachable.qrGate = Promise.resolve()
  qrFetches.ofThisTest = { settled: 0 }
  tailscaleResponse = { enabled: false, available: false, publicUrl: null, error: null }
  wireguardResponse = { enabled: false, publicBaseUrl: null, state: 'off', reason: null, checkedAt: null, since: null }
})

// JF-800: Meta's callback URL is the address of whichever Public access card is on.
describe('whatsapp bindings page — the Cloud API callback URL', () => {
  async function openNewCloudBinding() {
    const c = await mountSuspended(WhatsApp)
    await flushPromises()
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    return c
  }

  it('shows the Funnel address with the webhook path while Funnel is on', async () => {
    tailscaleResponse = { enabled: true, available: true, publicUrl: 'https://jclaw.tnet.ts.net', error: null }
    const c = await openNewCloudBinding()
    expect(c.text()).toContain('Callback URL — paste this into your Meta app\'s webhook settings')
    expect(c.find('[data-testid="whatsapp-callback-url"]').text()).toBe('https://jclaw.tnet.ts.net/api/webhooks/whatsapp')
  })

  it('shows the WireGuard address with the webhook path while WireGuard is on', async () => {
    wireguardResponse = { enabled: true, publicBaseUrl: 'https://jclaw.example.com', state: 'answering', reason: null, checkedAt: null, since: null }
    const c = await openNewCloudBinding()
    expect(c.find('[data-testid="whatsapp-callback-url"]').text()).toBe('https://jclaw.example.com/api/webhooks/whatsapp')
  })

  it('says how to get one while neither card is on', async () => {
    wireguardResponse = { enabled: false, publicBaseUrl: 'https://jclaw.example.com', state: 'off', reason: null, checkedAt: null, since: null }
    const c = await openNewCloudBinding()
    expect(c.text()).not.toContain('Callback URL —')
    expect(c.text()).toContain('Meta needs a public HTTPS address for JClaw\'s webhook. Turn on Tailscale Funnel or WireGuard on the Channels page, and the Callback URL appears here.')
  })
})

describe('whatsapp bindings page — transport choice + cards (JCLAW-444)', () => {
  it('shows the Cloud API transport + phone number id on a saved binding card', async () => {
    bindingsResponse = [binding()]
    const c = await mountSuspended(WhatsApp)
    const text = c.text()
    expect(text).toContain('Cloud API')
    expect(text).toContain('phone-123')
  })

  it('shows the WhatsApp-Web transport + not-yet-paired on a web binding card', async () => {
    bindingsResponse = [binding({ transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    const c = await mountSuspended(WhatsApp)
    const text = c.text()
    expect(text).toContain('WhatsApp-Web')
    expect(text).toContain('not yet paired')
  })

  it('renders the Cloud API credential fields + setup guidance on create', async () => {
    const c = await mountSuspended(WhatsApp)
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    // Cloud API is the default transport: all four credential fields present.
    expect(c.find('#binding-phone-number-id').exists()).toBe(true)
    expect(c.find('#binding-access-token').exists()).toBe(true)
    expect(c.find('#binding-app-secret').exists()).toBe(true)
    expect(c.find('#binding-verify-token').exists()).toBe(true)
    expect(c.text()).toContain('Phone number ID')
  })

  it('switching to WhatsApp-Web hides the Cloud fields and shows the ban-risk warning', async () => {
    const c = await mountSuspended(WhatsApp)
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    expect(c.find('#binding-phone-number-id').exists()).toBe(true)
    // Switch transport to the unofficial WhatsApp-Web stack.
    await c.find('#binding-transport').setValue('WHATSAPP_WEB')
    await nextTick()
    // Cloud-API credential fields are gone…
    expect(c.find('#binding-phone-number-id').exists()).toBe(false)
    expect(c.find('#binding-access-token').exists()).toBe(false)
    // …and the prominent ban-risk warning is shown before save.
    const text = c.text()
    expect(text).toContain('unofficial client')
    expect(text).toContain('banned')
    expect(text).toContain('dedicated secondary number')
  })

  it('blocks save on a Cloud API binding until phoneNumberId + accessToken are set', async () => {
    const c = await mountSuspended(WhatsApp)
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    // Pick the only available agent from the searchable dropdown.
    await c.find('#binding-agent').setValue('shop')
    await c.find('#binding-agent').trigger('input')
    await nextTick()
    await c.findAll('button').find(b => b.text().includes('gpt-4.1'))!.trigger('mousedown')
    await nextTick()
    const saveBtn = c.findAll('button').find(b => b.text() === 'Save')
    // Agent picked but no credentials yet → Save disabled.
    expect(saveBtn!.attributes('disabled')).toBeDefined()
    await c.find('#binding-phone-number-id').setValue('phone-xyz')
    await c.find('#binding-access-token').setValue('tok')
    await nextTick()
    expect(saveBtn!.attributes('disabled')).toBeUndefined()
  })

  it('allows save on a WhatsApp-Web binding with only an agent (no credentials)', async () => {
    const c = await mountSuspended(WhatsApp)
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    await c.find('#binding-transport').setValue('WHATSAPP_WEB')
    await nextTick()
    // Pick the only available agent from the searchable dropdown.
    await c.find('#binding-agent').setValue('shop')
    await c.find('#binding-agent').trigger('input')
    await nextTick()
    await c.findAll('button').find(b => b.text().includes('gpt-4.1'))!.trigger('mousedown')
    await nextTick()
    const saveBtn = c.findAll('button').find(b => b.text() === 'Save')
    // WhatsApp-Web carries no credentials here (paired later) → agent is enough.
    expect(saveBtn!.attributes('disabled')).toBeUndefined()
  })

  it('shows saved secrets as dots when editing, and opens an empty input to change one', async () => {
    bindingsResponse = [binding({ id: 7, hasAppSecret: false })]
    const c = await mountSuspended(WhatsApp)
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    // phoneNumberId (an identifier) is pre-filled; a saved secret is never shown back.
    const phone = c.find('#binding-phone-number-id').element as HTMLInputElement
    expect(phone.value).toBe('phone-123')
    expect(c.find('#binding-access-token').exists()).toBe(false)
    expect(c.html()).toContain('••••••••')
    // One that was never saved is an input straight away.
    expect(c.find('#binding-app-secret').exists()).toBe(true)

    await c.find('[aria-label="Edit accessToken"]').trigger('click')
    const token = c.find('#binding-access-token').element as HTMLInputElement
    expect(token.type).toBe('password')
    expect(token.value).toBe('')
  })
})

describe('whatsapp Cloud-API verification UX (JCLAW-445)', () => {
  it('shows the verified business name + display number on a Cloud-API card', async () => {
    bindingsResponse = [binding({ verifiedName: 'Acme Bot', displayPhoneNumber: '+1 555-0100' })]
    const c = await mountSuspended(WhatsApp)
    const text = c.text()
    expect(text).toContain('Verified')
    expect(text).toContain('Acme Bot')
    expect(text).toContain('+1 555-0100')
  })

  it('omits the verified row when verifiedName is null', async () => {
    bindingsResponse = [binding({ verifiedName: null })]
    const c = await mountSuspended(WhatsApp)
    expect(c.text()).not.toContain('Verified')
  })

  it('exposes templateName + templateLanguage fields when transport is Cloud-API', async () => {
    const c = await mountSuspended(WhatsApp)
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    expect(c.find('#binding-template-name').exists()).toBe(true)
    expect(c.find('#binding-template-language').exists()).toBe(true)
    expect(c.text()).toContain('24-hour')
  })

  it('hides the template fields on WhatsApp-Web', async () => {
    const c = await mountSuspended(WhatsApp)
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    await c.find('#binding-transport').setValue('WHATSAPP_WEB')
    await nextTick()
    expect(c.find('#binding-template-name').exists()).toBe(false)
  })

  it('pre-fills template fields when editing a Cloud-API binding', async () => {
    bindingsResponse = [binding({ templateName: 'assistant_reply', templateLanguage: 'en_US' })]
    const c = await mountSuspended(WhatsApp)
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
    expect((c.find('#binding-template-name').element as HTMLInputElement).value).toBe('assistant_reply')
    expect((c.find('#binding-template-language').element as HTMLInputElement).value).toBe('en_US')
  })
})

describe('whatsapp WhatsApp-Web QR pairing (JCLAW-448)', () => {
  it('exposes a Pair control on a WhatsApp-Web card', async () => {
    bindingsResponse = [binding({ transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    const c = await mountSuspended(WhatsApp)
    expect(c.find('[aria-label="Pair binding"]').exists()).toBe(true)
  })

  it('does not show a Pair control on a Cloud-API card', async () => {
    bindingsResponse = [binding({ transport: 'CLOUD_API' })]
    const c = await mountSuspended(WhatsApp)
    expect(c.find('[aria-label="Pair binding"]').exists()).toBe(false)
  })

  it('opens the pairing panel and renders the polled QR string as a local image', async () => {
    bindingsResponse = [binding({ transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    const c = await mountSuspended(WhatsApp)
    await c.find('[aria-label="Pair binding"]').trigger('click')
    // Wait on the end state, not a fixed delay: the immediate poll's $fetch and
    // the async QR render settle over several microtasks, so vi.waitFor retries
    // until the rendered image reflects the polled QR string.
    await vi.waitFor(() => {
      expect(c.find('[role="dialog"]').exists()).toBe(true)
      const img = c.find('img[alt="WhatsApp-Web pairing QR code"]')
      expect(img.exists()).toBe(true)
      expect(img.attributes('src')).toBe('data:image/png;base64,STUBQR')
    })
    // An unpaired panel never clears its poll interval on its own. Unmount so
    // onBeforeUnmount → stopPoll tears down the real 2s interval; otherwise it
    // keeps polling into a torn-down component across later tests.
    c.unmount()
  })

  it('moves focus into the pairing panel when it opens, and back to Pair when it closes', async () => {
    bindingsResponse = [binding({ transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    const c = await mountSuspended(WhatsApp, { attachTo: document.body })
    const pair = c.find<HTMLButtonElement>('[aria-label="Pair binding"]')
    pair.element.focus()
    await pair.trigger('click')
    await vi.waitFor(() => expect(document.activeElement?.closest('[role="dialog"]')).not.toBeNull())

    const cancel = [...document.querySelectorAll<HTMLButtonElement>('[role="dialog"] button')].find(b => b.textContent?.trim() === 'Cancel')!
    cancel.click()
    await vi.waitFor(() => expect(document.querySelector('[role="dialog"]')).toBeNull())
    // FocusScope hands focus back on a timer once the panel has unmounted.
    await vi.waitFor(() => expect(document.activeElement).toBe(pair.element))
    c.unmount()
  })

  it('closes the pairing panel on Escape and gives focus back to Pair', async () => {
    bindingsResponse = [binding({ transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    const c = await mountSuspended(WhatsApp, { attachTo: document.body })
    const pair = c.find<HTMLButtonElement>('[aria-label="Pair binding"]')
    pair.element.focus()
    await pair.trigger('click')
    await vi.waitFor(() => expect(document.activeElement?.closest('[role="dialog"]')).not.toBeNull())

    document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))
    await vi.waitFor(() => expect(document.querySelector('[role="dialog"]')).toBeNull())
    await vi.waitFor(() => expect(document.activeElement).toBe(pair.element))
    c.unmount()
  })

  it('shows a Connected state and stops once paired=true', async () => {
    bindingsResponse = [binding({ transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    qrResponse = { bindingId: 7, transport: 'WHATSAPP_WEB', paired: true, qr: null }
    const c = await mountSuspended(WhatsApp)
    // Fake only the poll interval so we can prove polling stops; setTimeout and
    // microtasks stay real, so the immediate first poll's $fetch chain still
    // settles (and vi.waitFor — which needs a real interval — isn't usable here).
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    try {
      await c.find('[aria-label="Pair binding"]').trigger('click')
      // The immediate first poll is a plain promise, not gated by the interval.
      await until(() => c.text().includes('Connected'))
      expect(c.text()).toContain('Connected')
      // No QR image while paired.
      expect(c.find('img[alt="WhatsApp-Web pairing QR code"]').exists()).toBe(false)
      // Headline behavior: paired=true clears the 2s interval. Advancing three
      // more ticks (then draining any fetch they'd trigger) must not re-poll.
      await vi.advanceTimersByTimeAsync(6000)
      await flushPromises()
      expect(qrPollCount).toBe(1)
    }
    finally {
      vi.useRealTimers()
      c.unmount()
    }
  })

  it('closes the pairing panel on Cancel', async () => {
    bindingsResponse = [binding({ transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    const c = await mountSuspended(WhatsApp)
    await c.find('[aria-label="Pair binding"]').trigger('click')
    await vi.waitFor(() => expect(c.find('[role="dialog"]').exists()).toBe(true))
    await c.findAll('button').find(b => b.text() === 'Cancel' || b.text() === 'Close')!.trigger('click')
    await nextTick()
    expect(c.find('[role="dialog"]').exists()).toBe(false)
    c.unmount()
  })
})

describe('the pairing panel when WhatsApp sends no code (JF-1265)', () => {
  const NO_CODE = 'WhatsApp sent no pairing code. Close this panel and pair again in a few minutes; '
    + 'WhatsApp may be limiting new connections.'

  async function openPanel() {
    bindingsResponse = [binding({ transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    const c = await mountSuspended(WhatsApp)
    await c.find('[aria-label="Pair binding"]').trigger('click')
    return c
  }

  it('shows the problem in place of the waiting line', async () => {
    qrResponse = { bindingId: 7, transport: 'WHATSAPP_WEB', paired: false, qr: null, problem: NO_CODE }
    const c = await openPanel()
    await vi.waitFor(() => expect(c.find('[data-testid="pair-problem"]').text()).toBe(NO_CODE))
    expect(c.find('[data-testid="pair-problem"]').attributes('role')).toBe('status')
    expect(c.find('[role="dialog"]').text()).not.toContain('Waiting for a pairing code…')
    c.unmount()
  })

  it('asks for a new attempt before it starts polling', async () => {
    bindingsResponse = [binding({ transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    const c = await mountSuspended(WhatsApp)
    sentRequests.all = []
    await c.find('[aria-label="Pair binding"]').trigger('click')
    await until(() => qrFetches.ofThisTest.settled >= 1)
    expect(sentRequests.all.slice(0, 2)).toEqual([
      'POST /api/channels/whatsapp/bindings/7/pair',
      'GET /api/channels/whatsapp/bindings/7/qr',
    ])
    expect(sentRequests.all.filter(r => r.startsWith('POST '))).toHaveLength(1)
    c.unmount()
  })

  it('shows the waiting line while no code has come and nothing went wrong', async () => {
    qrResponse = { bindingId: 7, transport: 'WHATSAPP_WEB', paired: false, qr: null, problem: null }
    const c = await openPanel()
    await until(() => qrFetches.ofThisTest.settled >= 1)
    await flushPromises()
    expect(c.find('[role="dialog"]').text()).toContain('Waiting for a pairing code…')
    expect(c.find('[data-testid="pair-problem"]').text()).toBe('')
    c.unmount()
  })

  it('draws the 239-character pairing reference WhatsApp sends as an image', async () => {
    const reference = '2@' + 'Ab0+/'.repeat(29) + 'Ab,' + 'Cd1+/'.repeat(8) + 'Cd1,' + 'Ef2+/'.repeat(8) + 'Ef2,1'
    expect(reference).toHaveLength(239)
    qrResponse = { bindingId: 7, transport: 'WHATSAPP_WEB', paired: false, qr: reference, problem: null }
    const real = await vi.importActual<typeof import('qrcode')>('qrcode')
    // The real encoder refuses what a QR code cannot hold, as it refused Cobalt's 1,861-character terminal drawing.
    vi.mocked(QRCode.toDataURL as (text: string) => Promise<string>).mockImplementationOnce(async (text) => {
      real.create(text)
      return 'data:image/png;base64,REFERENCE'
    })
    const c = await openPanel()
    await vi.waitFor(() => expect(c.find('img[alt="WhatsApp-Web pairing QR code"]').attributes('src'))
      .toBe('data:image/png;base64,REFERENCE'))
    expect(vi.mocked(QRCode.toDataURL)).toHaveBeenLastCalledWith(reference, { margin: 1, width: 256 })
    c.unmount()
  })
})

describe('a QR poll that fails shows its request in the pairing panel (JF-1214)', () => {
  const QR = '/api/channels/whatsapp/bindings/7/qr'
  const IMG = 'img[alt="WhatsApp-Web pairing QR code"]'
  const WEB = binding({ transport: 'WHATSAPP_WEB', phoneNumberId: null })
  const panelAlerts = (c: VueWrapper) => c.findAll('[role="dialog"] [data-testid="api-error"]')
  const panelAlertLines = (c: VueWrapper) => panelAlerts(c).map(a => a.findAll('p').map(p => p.text()))
  const image = (c: VueWrapper) => c.find(IMG)
  const pairButtons = (c: VueWrapper) => c.findAll('[aria-label="Pair binding"]')
  // Requests, not polls: ofetch retries a GET once on a 500.
  const requests = () => qrPollCount + unreachable.qrPolls

  function held() {
    let release: () => void = () => {}
    const gate = new Promise<void>((resolve) => {
      release = resolve
    })
    return { gate, release }
  }

  const mounted: VueWrapper[] = []
  async function mount() {
    const c = await mountSuspended(WhatsApp)
    mounted.push(c)
    await flushPromises()
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    return c
  }

  async function tick() {
    await vi.advanceTimersByTimeAsync(2000)
  }

  afterEach(() => {
    vi.useRealTimers()
    mounted.splice(0).forEach(c => c.unmount())
  })

  it.each([
    { label: 'gets no response', failure: 'unreachable', line: `[GET] "${QR}": <no response> fetch failed`, perPoll: 1 },
    { label: 'is answered with a 500 page', failure: 500, line: `[GET] "${QR}": 500`, perPoll: 2 },
  ] as const)('shows one line when the poll $label, keeps polling, and drops it once a poll succeeds', async ({ failure, line, perPoll }) => {
    bindingsResponse = [WEB]
    const c = await mount()
    if (failure === 'unreachable') unreachable.qr = true
    else qrFailure = failure
    await pairButtons(c)[0]!.trigger('click')
    await until(() => panelAlerts(c).length > 0)
    expect(panelAlertLines(c)).toEqual([[line]])
    expect(c.findAll('[data-testid="api-error"]')).toHaveLength(1)
    expect(image(c).exists()).toBe(false)
    expect(requests()).toBe(perPoll)

    await tick()
    await until(() => qrFetches.ofThisTest.settled === 2)
    await flushPromises()
    expect(requests()).toBe(2 * perPoll)
    expect(panelAlertLines(c)).toEqual([[line]])

    unreachable.qr = false
    qrFailure = null
    await tick()
    await until(() => image(c).exists())
    expect(requests()).toBe(2 * perPoll + 1)
    expect(panelAlerts(c)).toHaveLength(0)
    expect(image(c).attributes('src')).toBe('data:image/png;base64,STUBQR')
  })

  it('stops polling on a 404, says the binding no longer exists, and refreshes the list', async () => {
    bindingsResponse = [WEB]
    const c = await mount()
    bindingsResponse = []
    qrFailure = 404
    await pairButtons(c)[0]!.trigger('click')
    await until(() => c.find('[data-testid="pair-error"]').exists() && pairButtons(c).length === 0)
    expect(c.find('[data-testid="pair-error"]').text()).toBe('This binding no longer exists.')
    expect(panelAlerts(c)).toHaveLength(0)
    expect(pairButtons(c)).toHaveLength(0)
    expect(requests()).toBe(1)

    await tick()
    await tick()
    await flushPromises()
    expect(requests()).toBe(1)
  })

  it('keeps the last QR above the alert when a poll fails, and drops the alert when the same string comes back', async () => {
    bindingsResponse = [WEB]
    const c = await mount()
    await pairButtons(c)[0]!.trigger('click')
    await until(() => image(c).exists())

    qrFailure = 500
    await tick()
    await until(() => panelAlerts(c).length > 0)
    expect(panelAlertLines(c)).toEqual([[`[GET] "${QR}": 500`]])
    expect(image(c).attributes('src')).toBe('data:image/png;base64,STUBQR')
    expect(image(c).element.compareDocumentPosition(panelAlerts(c)[0]!.element) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()

    qrFailure = null
    await tick()
    await until(() => panelAlerts(c).length === 0)
    expect(panelAlerts(c)).toHaveLength(0)
    expect(image(c).attributes('src')).toBe('data:image/png;base64,STUBQR')
  })

  it('drops the alert when the panel is closed, and shows none on reopening before the new poll answers', async () => {
    bindingsResponse = [WEB]
    const c = await mount()
    qrFailure = 500
    await pairButtons(c)[0]!.trigger('click')
    await until(() => panelAlerts(c).length > 0)
    await c.findAll('[role="dialog"] button').find(b => b.text() === 'Cancel')!.trigger('click')
    await nextTick()
    expect(c.find('[role="dialog"]').exists()).toBe(false)

    qrFailure = null
    const answer = held()
    qrHeld = answer.gate
    await pairButtons(c)[0]!.trigger('click')
    await until(() => requests() === 3)
    expect(c.find('[role="dialog"]').exists()).toBe(true)
    expect(panelAlerts(c)).toHaveLength(0)
    expect(c.find('[role="dialog"]').text()).toContain('Waiting for a pairing code…')

    answer.release()
    await until(() => image(c).exists())
    expect(panelAlerts(c)).toHaveLength(0)
  })

  it('drops the alert on a switch to another binding, and ignores the late failure of the first one\'s poll', async () => {
    bindingsResponse = [WEB, binding({ id: 8, agentId: 2, agentName: 'main', transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    const offOther = registerEndpoint('/api/channels/whatsapp/bindings/8/qr', () => ({ bindingId: 8, transport: 'WHATSAPP_WEB', paired: false, qr: 'pair-string-8' }))
    const offOtherPair = registerEndpoint('/api/channels/whatsapp/bindings/8/pair', { method: 'POST', handler: () => ({ started: false }) })
    try {
      const c = await mount()
      unreachable.qr = true
      await pairButtons(c)[0]!.trigger('click')
      await until(() => panelAlerts(c).length > 0)

      const late = held()
      unreachable.qrGate = late.gate
      await tick()
      expect(requests()).toBe(2)
      unreachable.qr = false
      unreachable.qrGate = Promise.resolve()
      await pairButtons(c)[1]!.trigger('click')
      await nextTick()
      expect(c.find('[role="dialog"] h2').text()).toBe('Pair main')
      expect(panelAlerts(c)).toHaveLength(0)
      await until(() => image(c).exists())

      late.release()
      await until(() => qrFetches.ofThisTest.settled === 3)
      expect(panelAlerts(c)).toHaveLength(0)
      expect(image(c).exists()).toBe(true)
    }
    finally {
      offOther()
      offOtherPair()
    }
  })

  it('sends no second request while a poll is held past the next tick, shows its QR when it answers, then polls again', async () => {
    bindingsResponse = [WEB]
    const c = await mount()
    const slow = held()
    qrHeld = slow.gate
    await pairButtons(c)[0]!.trigger('click')
    await until(() => requests() === 1)
    await tick()
    await tick()
    await flushPromises()
    expect(requests()).toBe(1)

    qrHeld = null
    slow.release()
    await until(() => image(c).exists())
    expect(image(c).attributes('src')).toBe('data:image/png;base64,STUBQR')
    expect(panelAlerts(c)).toHaveLength(0)

    await tick()
    await until(() => requests() === 2)
    expect(requests()).toBe(2)
  })
})

describe('WhatsApp page — a failed binding switch (JCLAW-1221)', () => {
  it('says why the binding did not change', async () => {
    bindingsResponse = [binding({ id: 9, enabled: false })]
    const off = registerEndpoint('/api/channels/whatsapp/bindings/9', {
      method: 'PUT',
      handler: async (event) => {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, 502)
        return '<html><body>Bad Gateway</body></html>'
      },
    })
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await c.find('button[aria-label="Enable binding"]').trigger('click')
      await vi.waitFor(() => expect(c.find('[data-testid="api-error"]').exists()).toBe(true))
      expect(c.find('[data-testid="api-error"]').text()).toContain('/api/channels/whatsapp/bindings/9')
    }
    finally {
      off()
    }
  })
})

describe('WhatsApp-Web owner number (JCLAW-1408)', () => {
  it('shows the owner field on WhatsApp-Web only', async () => {
    const c = await mountSuspended(WhatsApp)
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    expect(c.find('#binding-owner-number').exists()).toBe(false)
    await c.find('#binding-transport').setValue('WHATSAPP_WEB')
    await nextTick()
    expect(c.find('#binding-owner-number').exists()).toBe(true)
    expect(c.text()).toContain('Main Agent binding')
  })

  it('pre-fills the owner number on edit and sends it on save', async () => {
    bindingsResponse = [binding({ id: 11, transport: 'WHATSAPP_WEB', phoneNumberId: null, ownerNumber: '+15551234567' })]
    let sent: Record<string, unknown> | null = null
    const off = registerEndpoint('/api/channels/whatsapp/bindings/11', {
      method: 'PUT',
      handler: async (event) => {
        const { readBody } = await import('h3')
        sent = await readBody(event)
        return binding({ id: 11, transport: 'WHATSAPP_WEB', ownerNumber: sent!.ownerNumber })
      },
    })
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await c.find('[aria-label="Edit binding"]').trigger('click')
      await nextTick()
      const owner = c.find('#binding-owner-number')
      expect((owner.element as HTMLInputElement).value).toBe('+15551234567')
      await owner.setValue(' +15559990000 ')
      await c.findAll('button').find(b => b.text() === 'Save')!.trigger('click')
      await vi.waitFor(() => expect(sent).not.toBeNull())
      expect(sent!.ownerNumber).toBe('+15559990000')
    }
    finally {
      off()
    }
  })

  it('sends null to clear the owner number', async () => {
    bindingsResponse = [binding({ id: 12, transport: 'WHATSAPP_WEB', phoneNumberId: null, ownerNumber: '+15551234567' })]
    let sent: Record<string, unknown> | null = null
    const off = registerEndpoint('/api/channels/whatsapp/bindings/12', {
      method: 'PUT',
      handler: async (event) => {
        const { readBody } = await import('h3')
        sent = await readBody(event)
        return binding({ id: 12, transport: 'WHATSAPP_WEB', ownerNumber: null })
      },
    })
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await c.find('[aria-label="Edit binding"]').trigger('click')
      await nextTick()
      await c.find('#binding-owner-number').setValue('')
      await c.findAll('button').find(b => b.text() === 'Save')!.trigger('click')
      await vi.waitFor(() => expect(sent).not.toBeNull())
      expect(sent).toHaveProperty('ownerNumber', null)
    }
    finally {
      off()
    }
  })
})

describe('whether new messages interrupt (JF-1823)', () => {
  const setting = '#binding-new-message-interrupts'

  /** Opens the one card's form, changes it with `change`, saves, and gives the PUT's body. */
  async function saveEdit(shown: Record<string, unknown>, change: (c: VueWrapper) => Promise<unknown>) {
    bindingsResponse = [shown]
    let sent: Record<string, unknown> | null = null
    const off = registerEndpoint(`/api/channels/whatsapp/bindings/${shown.id}`, {
      method: 'PUT',
      handler: async (event) => {
        const { readBody } = await import('h3')
        sent = await readBody(event)
        return shown
      },
    })
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await c.find('[aria-label="Edit binding"]').trigger('click')
      await nextTick()
      await change(c)
      await c.findAll('button').find(b => b.text() === 'Save')!.trigger('click')
      await vi.waitFor(() => expect(sent).not.toBeNull())
      return sent!
    }
    finally {
      off()
    }
  }

  it('says on each card what a new message does', async () => {
    bindingsResponse = [binding({ id: 21 }), binding({ id: 22, transport: 'WHATSAPP_WEB', newMessageInterrupts: true })]
    const c = await mountSuspended(WhatsApp)
    await flushPromises()
    expect(c.findAll('[data-testid="new-messages"]').map(d => d.text())).toEqual(['Wait for the reply', 'Interrupt the reply'])
  })

  it('is off on a new binding of either transport', async () => {
    const c = await mountSuspended(WhatsApp)
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    expect((c.find(setting).element as HTMLInputElement).checked).toBe(false)
    await c.find('#binding-transport').setValue('WHATSAPP_WEB')
    await nextTick()
    expect((c.find(setting).element as HTMLInputElement).checked).toBe(false)
  })

  it('is sent once turned on', async () => {
    const sent = await saveEdit(binding({ id: 23 }), c => c.find(setting).setValue(true))
    expect(sent.newMessageInterrupts).toBe(true)
  })

  it('opens turned on where it is on, and is sent once turned off', async () => {
    const sent = await saveEdit(binding({ id: 24, newMessageInterrupts: true }), async (c) => {
      expect((c.find(setting).element as HTMLInputElement).checked).toBe(true)
      await c.find(setting).setValue(false)
    })
    expect(sent.newMessageInterrupts).toBe(false)
  })

  it('is left out of an edit that does not change it', async () => {
    const sent = await saveEdit(binding({ id: 25, newMessageInterrupts: true }), c => c.find('#binding-template-name').setValue('late_reply'))
    expect(sent).not.toHaveProperty('newMessageInterrupts')
    expect(sent.templateName).toBe('late_reply')
  })
})

describe('Meta app subscription (JCLAW-1410)', () => {
  const URL = '/api/channels/whatsapp/bindings/7/subscription'
  let state: Record<string, unknown> = {}
  let getCount = 0
  let getHeld: Promise<void> | null = null
  let getServed = 0
  let postHandler: (event: H3Event) => unknown = () => ({})

  function sub(overrides: Record<string, unknown>) {
    return { bindingId: 7, wabaId: null, appId: null, reason: null, ...overrides }
  }

  registerEndpoint(URL, {
    method: 'GET',
    handler: async () => {
      getCount++
      const answer = state
      if (getHeld) await getHeld
      getServed++
      return answer
    },
  })
  registerEndpoint(URL, {
    method: 'POST',
    handler: event => postHandler(event),
  })

  beforeEach(() => {
    state = sub({ state: 'NOT_SUBSCRIBED', wabaId: '222', appId: '444' })
    getCount = 0
    getHeld = null
    getServed = 0
    postHandler = () => sub({ state: 'SUBSCRIBED', wabaId: '222', appId: '444' })
  })

  // Unmounted so a page left over from this block cannot fire GETs into another test's count.
  const mounted: Awaited<ReturnType<typeof mountSuspended>>[] = []
  async function mount() {
    const c = await mountSuspended(WhatsApp)
    mounted.push(c)
    return c
  }
  afterEach(() => {
    mounted.splice(0).forEach(c => c.unmount())
  })

  function subscribeButton(c: Awaited<ReturnType<typeof mount>>) {
    return c.find('[data-testid="subscription-warning"] button')
  }

  it('warns and offers Subscribe when the app is not subscribed', async () => {
    bindingsResponse = [binding()]
    const c = await mount()
    await vi.waitFor(() => expect(c.find('[data-testid="subscription-warning"]').exists()).toBe(true))
    const warning = c.find('[data-testid="subscription-warning"]').text()
    expect(warning).toContain('Meta will not deliver')
    expect(warning).toContain('222')
    const button = subscribeButton(c)
    expect(button.text()).toBe('Subscribe')
    expect(button.attributes('disabled')).toBeUndefined()
  })

  it('shows one muted line with the reason when the check is unknown', async () => {
    state = sub({ state: 'UNKNOWN', reason: '(#200) Permissions error' })
    bindingsResponse = [binding()]
    const c = await mount()
    await vi.waitFor(() => expect(c.find('[data-testid="subscription-unknown"]').exists()).toBe(true))
    expect(c.find('[data-testid="subscription-unknown"]').text()).toContain('(#200) Permissions error')
    expect(c.find('[data-testid="subscription-warning"]').exists()).toBe(false)
  })

  it('shows nothing when the app is subscribed', async () => {
    state = sub({ state: 'SUBSCRIBED', wabaId: '222', appId: '444' })
    bindingsResponse = [binding()]
    const c = await mount()
    await vi.waitFor(() => expect(getCount).toBeGreaterThan(0))
    await flushPromises()
    expect(c.find('[data-testid="subscription-warning"]').exists()).toBe(false)
    expect(c.find('[data-testid="subscription-unknown"]').exists()).toBe(false)
  })

  it('never asks about a WhatsApp-Web binding', async () => {
    bindingsResponse = [binding({ transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    const c = await mount()
    await flushPromises()
    expect(getCount).toBe(0)
    expect(c.find('[data-testid="subscription-warning"]').exists()).toBe(false)
  })

  it('never asks about a disabled binding', async () => {
    bindingsResponse = [binding({ enabled: false })]
    const c = await mount()
    await flushPromises()
    expect(getCount).toBe(0)
    expect(c.find('[data-testid="subscription-warning"]').exists()).toBe(false)
  })

  it('drops the warning when a refresh shows the binding disabled', async () => {
    bindingsResponse = [binding()]
    const c = await mount()
    await vi.waitFor(() => expect(c.find('[data-testid="subscription-warning"]').exists()).toBe(true))
    bindingsResponse = [binding({ enabled: false })]
    await refreshNuxtData()
    await vi.waitFor(() => expect(c.find('[data-testid="subscription-warning"]').exists()).toBe(false))
  })

  it('ignores a read that lands after a refresh showed the binding disabled', async () => {
    let release: () => void = () => {}
    getHeld = new Promise<void>((resolve) => {
      release = resolve
    })
    bindingsResponse = [binding()]
    const c = await mount()
    await vi.waitFor(() => expect(getCount).toBeGreaterThan(0))
    bindingsResponse = [binding({ enabled: false })]
    await refreshNuxtData()
    await flushPromises()
    release()
    await vi.waitFor(() => expect(getServed).toBeGreaterThan(0))
    await new Promise(resolve => setTimeout(resolve, 50))
    await flushPromises()
    expect(c.find('[data-testid="subscription-warning"]').exists()).toBe(false)
  })

  it('clears the warning after a successful Subscribe', async () => {
    bindingsResponse = [binding()]
    const c = await mount()
    await vi.waitFor(() => expect(c.find('[data-testid="subscription-warning"]').exists()).toBe(true))
    await subscribeButton(c).trigger('click')
    await vi.waitFor(() => expect(c.find('[data-testid="subscription-warning"]').exists()).toBe(false))
  })

  it('shows Meta\'s message and keeps the button after a refused Subscribe', async () => {
    postHandler = async (event) => {
      const { setResponseStatus } = await import('h3')
      setResponseStatus(event, 422)
      return { type: 'error', code: 'cloud_api_subscribe_failed', message: 'Meta refused the subscription: (#200) Permissions error' }
    }
    bindingsResponse = [binding()]
    const c = await mount()
    await vi.waitFor(() => expect(c.find('[data-testid="subscription-warning"]').exists()).toBe(true))
    await subscribeButton(c).trigger('click')
    await vi.waitFor(() => expect(c.find('[data-testid="subscription-error"]').exists()).toBe(true))
    expect(c.find('[data-testid="subscription-error"]').text()).toContain('Meta refused the subscription: (#200) Permissions error')
    expect(subscribeButton(c).exists()).toBe(true)
  })

  it('disables the button while the Subscribe request is in flight', async () => {
    let release: () => void = () => {}
    const held = new Promise<void>((resolve) => {
      release = resolve
    })
    postHandler = async () => {
      await held
      return sub({ state: 'SUBSCRIBED', wabaId: '222', appId: '444' })
    }
    bindingsResponse = [binding()]
    const c = await mount()
    await vi.waitFor(() => expect(c.find('[data-testid="subscription-warning"]').exists()).toBe(true))
    await subscribeButton(c).trigger('click')
    await nextTick()
    expect(subscribeButton(c).attributes('disabled')).toBeDefined()
    release()
    await vi.waitFor(() => expect(c.find('[data-testid="subscription-warning"]').exists()).toBe(false))
  })
})

describe('whatsapp bindings page — delivery failure warning (JCLAW-1411)', () => {
  const MINUTE = 60_000
  const failedAgo = (ms: number) => new Date(Date.now() - ms).toISOString()
  const warning = '[data-testid="delivery-failure-warning"]'

  it('shows the age and Meta\'s code and title for a failure an hour old', async () => {
    bindingsResponse = [binding({
      lastDeliveryFailureAt: failedAgo(60 * MINUTE),
      lastDeliveryFailureCode: 131049,
      lastDeliveryFailureTitle: 'This message was not delivered to maintain healthy ecosystem engagement.',
    })]
    const c = await mountSuspended(WhatsApp)
    const text = c.find(warning).text()
    expect(text).toContain('A reply failed to reach a customer 1h ago')
    expect(text).toContain('Meta error 131049')
    expect(text).toContain('This message was not delivered to maintain healthy ecosystem engagement.')
  })

  it('still shows at 23h59m', async () => {
    bindingsResponse = [binding({ lastDeliveryFailureAt: failedAgo(24 * 60 * MINUTE - MINUTE), lastDeliveryFailureCode: 131042 })]
    const c = await mountSuspended(WhatsApp)
    expect(c.find(warning).exists()).toBe(true)
    expect(c.find(warning).text()).toContain('23h ago')
    expect(c.find(warning).text()).toContain('Meta error 131042')
  })

  it('shows a title alone when Meta gave no code', async () => {
    bindingsResponse = [binding({ lastDeliveryFailureAt: failedAgo(60 * MINUTE), lastDeliveryFailureTitle: 'Payment issue' })]
    const c = await mountSuspended(WhatsApp)
    const text = c.find(warning).text()
    expect(text).toContain('— Payment issue')
    expect(text).not.toContain('Meta error')
  })

  it('ends at the age when Meta gave neither code nor title', async () => {
    bindingsResponse = [binding({ lastDeliveryFailureAt: failedAgo(2 * MINUTE) })]
    const c = await mountSuspended(WhatsApp)
    expect(c.find(warning).text()).toMatch(/customer 2m ago$/)
  })

  it('counts a recent failure in minutes', async () => {
    bindingsResponse = [binding({ lastDeliveryFailureAt: failedAgo(5 * MINUTE), lastDeliveryFailureCode: 131042 })]
    const c = await mountSuspended(WhatsApp)
    expect(c.find(warning).text()).toContain('5m ago')
  })

  it('is gone at 24h01m', async () => {
    bindingsResponse = [binding({ lastDeliveryFailureAt: failedAgo(24 * 60 * MINUTE + MINUTE), lastDeliveryFailureCode: 131042 })]
    const c = await mountSuspended(WhatsApp)
    expect(c.find(warning).exists()).toBe(false)
  })

  it('is absent when the binding has no recorded failure', async () => {
    bindingsResponse = [binding()]
    const c = await mountSuspended(WhatsApp)
    expect(c.find(warning).exists()).toBe(false)
  })
})

describe('this month\'s replies against Meta\'s free allowance (JCLAW-1412)', () => {
  let usage: Record<string, unknown> = {}
  let usageGets = 0

  function counted(replies: number, billed = 0) {
    return { bindingId: 7, state: 'COUNTED', year: 2026, month: 10, replies, billed, allowance: 1000, reason: null }
  }

  registerEndpoint('/api/channels/whatsapp/bindings/7/usage', () => {
    usageGets++
    return usage
  })
  registerEndpoint('/api/channels/whatsapp/bindings/8/usage', () => {
    usageGets++
    return usage
  })

  beforeEach(() => {
    usage = counted(412)
    usageGets = 0
  })

  const mounted: Awaited<ReturnType<typeof mountSuspended>>[] = []
  async function mount() {
    const c = await mountSuspended(WhatsApp)
    mounted.push(c)
    return c
  }
  afterEach(() => {
    mounted.splice(0).forEach(c => c.unmount())
  })

  async function bar() {
    bindingsResponse = [binding()]
    const c = await mount()
    await vi.waitFor(() => expect(c.find('[data-testid="usage"]').exists()).toBe(true))
    return {
      text: c.find('[data-testid="usage"]').text(),
      progress: c.find('[data-testid="usage"] [role="progressbar"]'),
      fill: c.find('[data-testid="usage-fill"]'),
    }
  }

  it('shows the count under the allowance as a progress bar', async () => {
    const { text, progress, fill } = await bar()
    expect(text).toBe('412 of 1,000 free replies this month')
    expect(progress.attributes('aria-valuenow')).toBe('412')
    expect(progress.attributes('aria-valuemin')).toBe('0')
    expect(progress.attributes('aria-valuemax')).toBe('1000')
    expect(progress.attributes('aria-valuetext')).toBe('412 of 1,000 free replies this month')
    expect(Number.parseFloat(fill.attributes('style')!.replace('width:', ''))).toBeCloseTo(41.2)
    expect(fill.classes()).toContain('bg-emerald-600')
    expect(fill.classes()).not.toContain('bg-amber-500')
  })

  it('stays in the normal tone at 799', async () => {
    usage = counted(799)
    const { fill } = await bar()
    expect(fill.classes()).toContain('bg-emerald-600')
  })

  it('takes the warning tone from 80 percent', async () => {
    usage = counted(800)
    const { text, fill } = await bar()
    expect(text).toBe('800 of 1,000 free replies this month')
    expect(fill.classes()).toContain('bg-amber-500')
  })

  it('is full in the warning tone at exactly the allowance', async () => {
    usage = counted(1000)
    const { text, fill } = await bar()
    expect(text).toBe('1,000 of 1,000 free replies this month')
    expect(fill.attributes('style')).toContain('width: 100%')
    expect(fill.classes()).toContain('bg-amber-500')
  })

  it('past the allowance is full and names Meta\'s billed count', async () => {
    // billed comes from Meta's REGULAR count, so it need not equal replies minus the allowance.
    usage = counted(1240, 237)
    const { text, progress, fill } = await bar()
    expect(text).toBe('1,240 replies this month, 237 billed')
    expect(progress.attributes('aria-valuenow')).toBe('1000')
    expect(fill.attributes('style')).toContain('width: 100%')
    expect(fill.classes()).toContain('bg-amber-500')
  })

  it('shows one muted line with the reason when the count is unknown', async () => {
    usage = { ...counted(0), state: 'UNKNOWN', replies: null, billed: null, reason: 'Invalid parameter' }
    bindingsResponse = [binding()]
    const c = await mount()
    await vi.waitFor(() => expect(c.find('[data-testid="usage-unknown"]').exists()).toBe(true))
    const line = c.find('[data-testid="usage-unknown"]')
    expect(line.text()).toContain('Invalid parameter')
    expect(line.classes()).toContain('text-fg-muted')
    expect(c.find('[data-testid="usage"]').exists()).toBe(false)
  })

  it('shows nothing when the count is not applicable', async () => {
    usage = { ...counted(0), state: 'NOT_APPLICABLE', replies: null, billed: null }
    bindingsResponse = [binding()]
    const c = await mount()
    await vi.waitFor(() => expect(usageGets).toBeGreaterThan(0))
    await flushPromises()
    expect(c.find('[data-testid="usage"]').exists()).toBe(false)
    expect(c.find('[data-testid="usage-unknown"]').exists()).toBe(false)
  })

  it('never asks about a WhatsApp-Web or a disabled binding', async () => {
    bindingsResponse = [binding({ transport: 'WHATSAPP_WEB', phoneNumberId: null }), binding({ id: 8, enabled: false })]
    const c = await mount()
    await flushPromises()
    expect(usageGets).toBe(0)
    expect(c.find('[data-testid="usage"]').exists()).toBe(false)
  })
})

describe('WhatsApp page — the Main Agent uses only WhatsApp-Web (JF-1070)', () => {
  async function pickAgent(c: VueWrapper, name: string, model: string) {
    await c.find('#binding-agent').setValue(name)
    await c.find('#binding-agent').trigger('input')
    await nextTick()
    await c.findAll('button').find(b => b.text().includes(model))!.trigger('mousedown')
    await nextTick()
  }

  it('switches a new binding to WhatsApp-Web and disables Cloud API once the Main Agent is picked', async () => {
    const c = await mountSuspended(WhatsApp)
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    const transport = c.find('#binding-transport').element as HTMLSelectElement
    expect(transport.value).toBe('CLOUD_API')

    await pickAgent(c, 'main', 'gpt-5')

    expect(transport.value).toBe('WHATSAPP_WEB')
    expect(c.find('option[value="CLOUD_API"]').attributes('disabled')).toBeDefined()
    expect(c.find('[data-testid="main-agent-transport-note"]').text()).toBe(
      'The Main Agent can use only WhatsApp-Web, where it answers only your own number. It ignores every group it is added to.')
    expect(c.findAll('button').find(b => b.text() === 'Save')!.attributes('disabled')).toBeUndefined()
  })

  it('warns on a Cloud API binding the Main Agent already had, and on no other card', async () => {
    bindingsResponse = [
      binding({ id: 7, agentId: 2, agentName: 'main' }),
      binding({ id: 8, agentId: 1, agentName: 'shop', phoneNumberId: 'phone-456' }),
      binding({ id: 9, agentId: 2, agentName: 'main', transport: 'WHATSAPP_WEB', phoneNumberId: null }),
    ]
    const c = await mountSuspended(WhatsApp)
    await flushPromises()

    const warnings = c.findAll('[data-testid="main-cloud-api-warning"]')
    expect(warnings.map(w => w.text().replace(/\s+/g, ' '))).toEqual([
      'The Main Agent answers no one through the Cloud API, because it cannot tell your messages from '
      + 'anyone else\'s. Switch this binding to WhatsApp-Web, or give it to another agent.',
    ])
  })

  it('leaves Cloud API on offer for another agent', async () => {
    const c = await mountSuspended(WhatsApp)
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()

    await pickAgent(c, 'shop', 'gpt-4.1')

    expect((c.find('#binding-transport').element as HTMLSelectElement).value).toBe('CLOUD_API')
    expect(c.find('option[value="CLOUD_API"]').attributes('disabled')).toBeUndefined()
    expect(c.find('[data-testid="main-agent-transport-note"]').exists()).toBe(false)
  })
})

describe('the binding form says why a save was refused (JF-1163)', () => {
  const LIST = '/api/channels/whatsapp/bindings'
  const UNVERIFIED = 'Couldn\'t verify this Cloud API number — check the phone number id and access token (it must be a registered WhatsApp Business number).'
  // Shaped as ApiErrorTemplates writes each code's envelope.
  const VERIFY_FAILED = {
    type: 'error',
    code: 'cloud_api_verification_failed',
    message: 'WhatsApp Cloud-API verification failed: (#100) Invalid parameter',
    template: {
      whatBroke: 'The channel provider rejected the credentials.',
      whatToCheck: 'Check the phone number id and access token against the provider\'s console.',
      howToRetry: 'Correct the credentials and save again to re-verify.',
    },
  }
  const VERIFY_FAILED_LINES = [
    UNVERIFIED,
    'WhatsApp Cloud-API verification failed: (#100) Invalid parameter',
    'What broke — The channel provider rejected the credentials.',
    'What to check — Check the phone number id and access token against the provider\'s console.',
    'How to retry — Correct the credentials and save again to re-verify.',
  ]
  const PHONE_CONFLICT = {
    type: 'error',
    code: 'phone_number_conflict',
    message: 'A binding with this phone number id already exists',
    template: {
      whatBroke: 'That phone number is already bound to another agent.',
      whatToCheck: 'A number drives exactly one binding; check which agent already holds it.',
      howToRetry: 'Release the existing binding, or use a different number.',
    },
  }
  const PHONE_CONFLICT_LINES = [
    'A binding with this phone number id already exists',
    'What broke — That phone number is already bound to another agent.',
    'What to check — A number drives exactly one binding; check which agent already holds it.',
    'How to retry — Release the existing binding, or use a different number.',
  ]

  function stub(url: string, method: 'POST' | 'PUT', reply: (event: H3Event) => unknown) {
    const sent: Record<string, unknown>[] = []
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

  const alerts = (c: VueWrapper) => c.findAll('[data-testid="api-error"]')
  const alertLines = (c: VueWrapper) => alerts(c)[0]!.findAll('p').map(p => p.text())
  const formTitle = (c: VueWrapper) => c.findAll('h2').map(h => h.text()).find(t => t.endsWith(' binding'))
  const saveButton = (c: VueWrapper) => c.findAll('button').find(b => b.text() === 'Save' || b.text() === 'Saving…')!
  const hint = (c: VueWrapper) => c.find('[data-testid="missing-credentials-hint"]')
  const hintText = (c: VueWrapper) => (hint(c).exists() ? hint(c).text() || null : null)
  const NEEDS_BOTH = 'Enter a phoneNumberId and an accessToken to save.'
  const NEEDS_ID = 'Enter a phoneNumberId to save.'
  const NEEDS_TOKEN = 'Enter an accessToken to save.'

  async function openCreate(c: VueWrapper) {
    await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
    await nextTick()
    await c.find('#binding-agent').setValue('shop')
    await c.find('#binding-agent').trigger('input')
    await nextTick()
    await c.findAll('button').find(b => b.text().includes('gpt-4.1'))!.trigger('mousedown')
    await nextTick()
  }

  async function openCloudCreate(c: VueWrapper) {
    await openCreate(c)
    await c.find('#binding-phone-number-id').setValue('phone-xyz')
    await c.find('#binding-access-token').setValue('tok')
  }

  async function openEdit(c: VueWrapper) {
    await c.find('[aria-label="Edit binding"]').trigger('click')
    await nextTick()
  }

  it('cannot save a new Cloud API binding with only one of its two credentials', async () => {
    const c = await mountSuspended(WhatsApp)
    await flushPromises()
    await openCreate(c)
    await c.find('#binding-phone-number-id').setValue('phone-xyz')
    expect(saveButton(c).attributes('disabled')).toBeDefined()
    await c.find('#binding-phone-number-id').setValue('')
    await c.find('#binding-access-token').setValue('tok')
    expect(saveButton(c).attributes('disabled')).toBeDefined()
  })

  it('shows Meta\'s reason under the verify headline when a new Cloud API binding is refused, and keeps the form open', async () => {
    bindingsResponse = [binding({ id: 9, agentId: 2, agentName: 'main', transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    const { sent, off } = stub(LIST, 'POST', refusing(422, VERIFY_FAILED))
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      // The module-level handler still serves the GET list beside the POST stub.
      expect(c.findAll('[aria-label="Edit binding"]')).toHaveLength(1)
      await openCloudCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(alertLines(c)).toEqual(VERIFY_FAILED_LINES)
      expect(formTitle(c)).toBe('New binding')
    }
    finally {
      off()
    }
  })

  it('shows the same when an edit changing the phone number id is refused', async () => {
    bindingsResponse = [binding({ id: 21, enabled: false })]
    const { sent, off } = stub(`${LIST}/21`, 'PUT', refusing(422, VERIFY_FAILED))
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await openEdit(c)
      await c.find('#binding-phone-number-id').setValue('phone-999')
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
      expect(sent[0]!.phoneNumberId).toBe('phone-999')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(alertLines(c)).toEqual(VERIFY_FAILED_LINES)
      expect(formTitle(c)).toBe('Edit binding')
    }
    finally {
      off()
    }
  })

  it('drops the refusal once the form is cancelled and opened again', async () => {
    const { sent, off } = stub(LIST, 'POST', refusing(422, VERIFY_FAILED))
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await openCloudCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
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
    bindingsResponse = [binding({ id: 9, agentId: 2, agentName: 'main', transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    const { sent, off } = stub(LIST, 'POST', refusing(422, VERIFY_FAILED))
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await openCloudCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
      await vi.waitFor(() => expect(alertLines(c)).toEqual(VERIFY_FAILED_LINES))
      await openEdit(c)
      expect(formTitle(c)).toBe('Edit binding')
      expect(alerts(c)).toHaveLength(0)
    }
    finally {
      off()
    }
  })

  it('shows the server\'s message alone for a refusal that is not a verify failure', async () => {
    const { sent, off } = stub(LIST, 'POST', refusing(409, PHONE_CONFLICT))
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await openCloudCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(alertLines(c)).toEqual(PHONE_CONFLICT_LINES)
      expect(formTitle(c)).toBe('New binding')
    }
    finally {
      off()
    }
  })

  it('says why the agent picked was refused when it already backs another binding', async () => {
    const { sent, off } = stub(LIST, 'POST', refusing(409, {
      type: 'error',
      code: 'agent_already_bound',
      message: 'Agent \'shop\' is already bound to another WhatsApp binding',
      template: {
        whatBroke: 'That agent already backs another binding on this channel.',
        whatToCheck: 'An agent backs one binding per channel, so two bots or numbers never share its memory. Check which binding uses it.',
        howToRetry: 'Pick another agent, or first move that binding to another agent or delete it.',
      },
    }))
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await openCloudCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(alertLines(c)).toEqual([
        'Agent \'shop\' is already bound to another WhatsApp binding',
        'What broke — That agent already backs another binding on this channel.',
        'What to check — An agent backs one binding per channel, so two bots or numbers never share its memory. Check which binding uses it.',
        'How to retry — Pick another agent, or first move that binding to another agent or delete it.',
      ])
      expect(formTitle(c)).toBe('New binding')
    }
    finally {
      off()
    }
  })

  it('replaces a verify refusal with the next save\'s refusal', async () => {
    const replies = [refusing(422, VERIFY_FAILED), refusing(409, PHONE_CONFLICT)]
    const { sent, off } = stub(LIST, 'POST', event => replies[sent.length - 1]!(event))
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await openCloudCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alertLines(c)).toEqual(VERIFY_FAILED_LINES))
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(2))
      await vi.waitFor(() => expect(alertLines(c)).toEqual(PHONE_CONFLICT_LINES))
      expect(alerts(c)).toHaveLength(1)
    }
    finally {
      off()
    }
  })

  it('shows the server\'s message when a WhatsApp-Web owner number is refused', async () => {
    bindingsResponse = [binding({ id: 22, transport: 'WHATSAPP_WEB', phoneNumberId: null, enabled: false })]
    const { sent, off } = stub(`${LIST}/22`, 'PUT', refusing(400, {
      type: 'error',
      code: 'invalid_request',
      message: 'ownerNumber must be an E.164 phone number, e.g. +15551234567',
      template: {
        whatBroke: 'The request was not in a form the server could accept.',
        whatToCheck: 'The message above names the field or value that was refused.',
        howToRetry: 'Correct that value and submit again.',
      },
    }))
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await openEdit(c)
      await c.find('#binding-owner-number').setValue('12345')
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(alertLines(c)).toEqual([
        'ownerNumber must be an E.164 phone number, e.g. +15551234567',
        'What broke — The request was not in a form the server could accept.',
        'What to check — The message above names the field or value that was refused.',
        'How to retry — Correct that value and submit again.',
      ])
    }
    finally {
      off()
    }
  })

  it('shows the request and status when the answer carries no error envelope', async () => {
    const { sent, off } = stub(LIST, 'POST', refusing(500, '<html><body>Internal Server Error</body></html>'))
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await openCloudCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(alertLines(c)).toEqual(['[POST] "/api/channels/whatsapp/bindings": 500'])
    }
    finally {
      off()
    }
  })

  it('shows the request and status, not the verify headline, for a 422 with no error envelope', async () => {
    const { sent, off } = stub(LIST, 'POST', refusing(422, '<html><body>Unprocessable</body></html>'))
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await openCloudCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(alertLines(c)).toEqual(['[POST] "/api/channels/whatsapp/bindings": 422'])
    }
    finally {
      off()
    }
  })

  it('shows the request and that nothing answered when the save gets no response', async () => {
    unreachable.save = true
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await openCloudCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(alerts(c)).toHaveLength(1))
      expect(alertLines(c)).toEqual(['[POST] "/api/channels/whatsapp/bindings": <no response> fetch failed'])
      expect(formTitle(c)).toBe('New binding')
    }
    finally {
      unreachable.save = false
    }
  })

  it('closes the form on a successful save though a QR poll failed while it waited', async () => {
    bindingsResponse = [binding({ id: 40, agentId: 2, agentName: 'main', transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    let release: () => void = () => {}
    const held = new Promise<void>((resolve) => {
      release = resolve
    })
    const created = binding({ id: 41, enabled: false, phoneNumberId: 'phone-xyz' })
    const { sent, off } = stub(LIST, 'POST', async () => {
      await held
      bindingsResponse = [...bindingsResponse, created]
      return created
    })
    const offQr = registerEndpoint(`${LIST}/40/qr`, { method: 'GET', handler: refusing(502, '<html><body>Bad Gateway</body></html>') })
    const c = await mountSuspended(WhatsApp)
    try {
      await flushPromises()
      await openCloudCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
      await c.find('[aria-label="Pair binding"]').trigger('click')
      const panelAlert = () => c.findAll('[role="dialog"] [data-testid="api-error"]')
      await vi.waitFor(() => expect(panelAlert()).toHaveLength(1))
      expect(panelAlert()[0]!.findAll('p').map(p => p.text())).toEqual([`[GET] "${LIST}/40/qr": 502`])
      release()
      await vi.waitFor(() => expect(c.findAll('[aria-label="Edit binding"]')).toHaveLength(2))
      expect(formTitle(c)).toBeUndefined()
      expect(alerts(c)).toHaveLength(1)
      expect(panelAlert()).toHaveLength(1)
    }
    finally {
      release()
      off()
      offQr()
      c.unmount()
    }
  })

  it('closes the form and lists the new binding once the save succeeds', async () => {
    const created = binding({ id: 31, enabled: false, phoneNumberId: 'phone-xyz' })
    const { sent, off } = stub(LIST, 'POST', () => {
      bindingsResponse = [created]
      return created
    })
    try {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await openCloudCreate(c)
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(c.findAll('[aria-label="Edit binding"]')).toHaveLength(1))
      expect(sent).toEqual([{ agentId: 1, transport: 'CLOUD_API', enabled: true, phoneNumberId: 'phone-xyz', accessToken: 'tok' }])
      expect(formTitle(c)).toBeUndefined()
      expect(alerts(c)).toHaveLength(0)
    }
    finally {
      off()
    }
  })

  describe('an edit switching a WhatsApp-Web binding to the Cloud API', () => {
    async function switchToCloud(c: VueWrapper) {
      await openEdit(c)
      await c.find('#binding-transport').setValue('CLOUD_API')
      await nextTick()
    }

    it('cannot be saved until a phone number id and an access token are given, when none is stored, and names each one missing', async () => {
      bindingsResponse = [binding({ id: 23, transport: 'WHATSAPP_WEB', phoneNumberId: null, hasAccessToken: false, hasAppSecret: false, hasVerifyToken: false, enabled: false })]
      const { sent, off } = stub(`${LIST}/23`, 'PUT', () => binding({ id: 23, enabled: false }))
      try {
        const c = await mountSuspended(WhatsApp)
        await flushPromises()
        await switchToCloud(c)
        expect(saveButton(c).attributes('disabled')).toBeDefined()
        expect(hintText(c)).toBe(NEEDS_BOTH)
        await c.find('#binding-phone-number-id').setValue('phone-xyz')
        expect(saveButton(c).attributes('disabled')).toBeDefined()
        expect(hintText(c)).toBe(NEEDS_TOKEN)
        await saveButton(c).trigger('click')
        await flushPromises()
        expect(sent).toEqual([])
        await c.find('#binding-access-token').setValue('tok')
        expect(saveButton(c).attributes('disabled')).toBeUndefined()
        expect(hintText(c)).toBeNull()
      }
      finally {
        off()
      }
    })

    it('cannot be saved on a stored access token alone until a phone number id is typed', async () => {
      bindingsResponse = [binding({ id: 24, transport: 'WHATSAPP_WEB', phoneNumberId: null, hasAccessToken: true, enabled: false })]
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await switchToCloud(c)
      expect(saveButton(c).attributes('disabled')).toBeDefined()
      expect(hintText(c)).toBe(NEEDS_ID)
      await c.find('#binding-phone-number-id').setValue('phone-xyz')
      expect(saveButton(c).attributes('disabled')).toBeUndefined()
      expect(hintText(c)).toBeNull()
    })

    it('saves on the stored credentials without sending the access token', async () => {
      bindingsResponse = [binding({ id: 25, transport: 'WHATSAPP_WEB', phoneNumberId: 'phone-123', hasAccessToken: true, enabled: false })]
      const { sent, off } = stub(`${LIST}/25`, 'PUT', () => binding({ id: 25, enabled: false }))
      try {
        const c = await mountSuspended(WhatsApp)
        await flushPromises()
        await switchToCloud(c)
        expect(saveButton(c).attributes('disabled')).toBeUndefined()
        await saveButton(c).trigger('click')
        await vi.waitFor(() => expect(sent).toHaveLength(1))
        expect(sent[0]).toEqual({ agentId: 1, transport: 'CLOUD_API', phoneNumberId: 'phone-123' })
        await vi.waitFor(() => expect(formTitle(c)).toBeUndefined())
      }
      finally {
        off()
      }
    })

    it('cannot be saved with its phone number id field cleared, though one is stored', async () => {
      bindingsResponse = [binding({ id: 27, transport: 'WHATSAPP_WEB', phoneNumberId: 'phone-123', hasAccessToken: true, enabled: false })]
      const { sent, off } = stub(`${LIST}/27`, 'PUT', () => binding({ id: 27, enabled: false }))
      try {
        const c = await mountSuspended(WhatsApp)
        await flushPromises()
        await switchToCloud(c)
        await c.find('#binding-phone-number-id').setValue('')
        expect(saveButton(c).attributes('disabled')).toBeDefined()
        expect(hintText(c)).toBe(NEEDS_ID)
        await saveButton(c).trigger('click')
        await flushPromises()
        expect(sent).toEqual([])
      }
      finally {
        off()
      }
    })

    it('cannot save an edit that is no switch while no phone number id or access token is stored or typed, and names both', async () => {
      bindingsResponse = [binding({ id: 26, phoneNumberId: null, hasAccessToken: false, enabled: false })]
      const { sent, off } = stub(`${LIST}/26`, 'PUT', () => binding({ id: 26, enabled: false }))
      try {
        const c = await mountSuspended(WhatsApp)
        await flushPromises()
        await openEdit(c)
        expect(saveButton(c).attributes('disabled')).toBeDefined()
        expect(hintText(c)).toBe(NEEDS_BOTH)
        await saveButton(c).trigger('click')
        await flushPromises()
        expect(sent).toEqual([])
        await c.find('#binding-phone-number-id').setValue('phone-xyz')
        expect(saveButton(c).attributes('disabled')).toBeDefined()
        expect(hintText(c)).toBe(NEEDS_TOKEN)
        await c.find('#binding-access-token').setValue('tok')
        expect(saveButton(c).attributes('disabled')).toBeUndefined()
        expect(hintText(c)).toBeNull()
      }
      finally {
        off()
      }
    })
  })

  describe('Save names the Cloud API credential it still needs (JF-1214)', () => {
    it.each([
      { label: 'neither credential', id: '', token: '', expected: NEEDS_BOTH },
      { label: 'the access token alone', id: '', token: 'tok', expected: NEEDS_ID },
      { label: 'the phone number id alone', id: 'phone-xyz', token: '', expected: NEEDS_TOKEN },
      { label: 'a blank phone number id', id: '   ', token: 'tok', expected: NEEDS_ID },
    ])('keeps Save disabled on a new binding with $label typed, says what is missing, and sends nothing', async ({ id, token, expected }) => {
      const { sent, off } = stub(LIST, 'POST', () => binding({ id: 71, enabled: false }))
      try {
        const c = await mountSuspended(WhatsApp)
        await flushPromises()
        await openCreate(c)
        await c.find('#binding-phone-number-id').setValue(id)
        await c.find('#binding-access-token').setValue(token)
        expect(saveButton(c).attributes('disabled')).toBeDefined()
        expect(hintText(c)).toBe(expected)
        await saveButton(c).trigger('click')
        await flushPromises()
        expect(sent).toEqual([])
      }
      finally {
        off()
      }
    })

    it('names the missing credentials before an agent is picked, and drops the hint once both are typed', async () => {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
      await nextTick()
      expect(hintText(c)).toBe(NEEDS_BOTH)
      await c.find('#binding-phone-number-id').setValue('phone-xyz')
      await c.find('#binding-access-token').setValue('tok')
      expect(saveButton(c).attributes('disabled')).toBeDefined()
      expect(hintText(c)).toBeNull()
    })

    it('shows no hint on a WhatsApp-Web binding whose Save waits only for an agent', async () => {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await c.findAll('button').find(b => b.text() === '+ New binding')!.trigger('click')
      await nextTick()
      await c.find('#binding-transport').setValue('WHATSAPP_WEB')
      expect(saveButton(c).attributes('disabled')).toBeDefined()
      expect(hintText(c)).toBeNull()
    })

    it('cannot save a Cloud API edit with no access token stored until one is typed, then sends it', async () => {
      bindingsResponse = [binding({ id: 29, hasAccessToken: false, enabled: false })]
      const { sent, off } = stub(`${LIST}/29`, 'PUT', () => binding({ id: 29, enabled: false }))
      try {
        const c = await mountSuspended(WhatsApp)
        await flushPromises()
        await openEdit(c)
        expect(saveButton(c).attributes('disabled')).toBeDefined()
        expect(hintText(c)).toBe(NEEDS_TOKEN)
        await saveButton(c).trigger('click')
        await flushPromises()
        expect(sent).toEqual([])
        await c.find('#binding-access-token').setValue('tok')
        expect(hintText(c)).toBeNull()
        await saveButton(c).trigger('click')
        await vi.waitFor(() => expect(sent).toHaveLength(1))
        expect(sent).toEqual([{ agentId: 1, transport: 'CLOUD_API', phoneNumberId: 'phone-123', accessToken: 'tok' }])
      }
      finally {
        off()
      }
    })

    it('points each missing credential\'s input at the hint, a status region, and drops that once it is typed', async () => {
      const ID_INPUT = '#binding-phone-number-id'
      const TOKEN_INPUT = '#binding-access-token'
      const describedBy = (c: VueWrapper, selector: string) => {
        const ids = c.find(selector).attributes('aria-describedby')
        return ids === undefined ? undefined : ids.split(' ').map(id => c.find(`#${id}`).text()).join(' ')
      }
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      await openCreate(c)
      expect(hint(c).attributes('role')).toBe('status')
      expect(describedBy(c, ID_INPUT)).toBe(NEEDS_BOTH)
      expect(describedBy(c, TOKEN_INPUT)).toBe(NEEDS_BOTH)
      expect(c.find(ID_INPUT).attributes('aria-invalid')).toBe('true')
      expect(c.find(TOKEN_INPUT).attributes('aria-invalid')).toBe('true')

      await c.find(ID_INPUT).setValue('phone-xyz')
      expect(describedBy(c, ID_INPUT)).toBeUndefined()
      expect(c.find(ID_INPUT).attributes('aria-invalid')).toBeUndefined()
      expect(describedBy(c, TOKEN_INPUT)).toBe(NEEDS_TOKEN)
      expect(c.find(TOKEN_INPUT).attributes('aria-invalid')).toBe('true')

      await c.find(TOKEN_INPUT).setValue('tok')
      expect(describedBy(c, ID_INPUT)).toBeUndefined()
      expect(c.find(ID_INPUT).attributes('aria-invalid')).toBeUndefined()
      expect(describedBy(c, TOKEN_INPUT)).toBeUndefined()
      expect(c.find(TOKEN_INPUT).attributes('aria-invalid')).toBeUndefined()
      expect(saveButton(c).attributes('aria-describedby')).toBeUndefined()
    })

    it('cannot save a Cloud API edit whose phone number id field is cleared, and sends nothing', async () => {
      bindingsResponse = [binding({ id: 28, enabled: false })]
      const { sent, off } = stub(`${LIST}/28`, 'PUT', () => binding({ id: 28, enabled: false }))
      try {
        const c = await mountSuspended(WhatsApp)
        await flushPromises()
        await openEdit(c)
        expect(saveButton(c).attributes('disabled')).toBeUndefined()
        expect(hintText(c)).toBeNull()
        await c.find('#binding-phone-number-id').setValue('')
        expect(saveButton(c).attributes('disabled')).toBeDefined()
        expect(hintText(c)).toBe(NEEDS_ID)
        await saveButton(c).trigger('click')
        await flushPromises()
        expect(sent).toEqual([])
      }
      finally {
        off()
      }
    })
  })

  describe('an optional Cloud API setting cleared on edit (JF-1214)', () => {
    const STORED = { templateName: 'assistant_reply', templateLanguage: 'en_US', defaultTarget: '+15551234567' }

    it.each([
      ['templateName', '#binding-template-name', ''],
      ['templateLanguage', '#binding-template-language', ''],
      ['defaultTarget', '#binding-default-target', '  '],
    ])('sends "" for a stored %s whose field is cleared, and the others as stored', async (key, field, cleared) => {
      bindingsResponse = [binding({ id: 61, ...STORED, enabled: false })]
      const { sent, off } = stub(`${LIST}/61`, 'PUT', () => binding({ id: 61, enabled: false }))
      try {
        const c = await mountSuspended(WhatsApp)
        await flushPromises()
        await openEdit(c)
        await c.find(field).setValue(cleared)
        await saveButton(c).trigger('click')
        await vi.waitFor(() => expect(sent).toHaveLength(1))
        expect(sent).toEqual([{ agentId: 1, transport: 'CLOUD_API', phoneNumberId: 'phone-123', ...STORED, [key]: '' }])
      }
      finally {
        off()
      }
    })

    it('leaves a setting that was never stored out of the PUT', async () => {
      bindingsResponse = [binding({ id: 62, enabled: false })]
      const { sent, off } = stub(`${LIST}/62`, 'PUT', () => binding({ id: 62, enabled: false }))
      try {
        const c = await mountSuspended(WhatsApp)
        await flushPromises()
        await openEdit(c)
        await saveButton(c).trigger('click')
        await vi.waitFor(() => expect(sent).toHaveLength(1))
        expect(sent).toEqual([{ agentId: 1, transport: 'CLOUD_API', phoneNumberId: 'phone-123' }])
      }
      finally {
        off()
      }
    })
  })

  describe('a save still in flight when its form is cancelled or replaced (JF-1213)', () => {
    const SHOP = binding({ id: 51, enabled: false })
    const OWN = binding({ id: 52, agentId: 2, agentName: 'main', transport: 'WHATSAPP_WEB', phoneNumberId: null, enabled: false })
    const HELD_BODY = { agentId: 1, transport: 'CLOUD_API', phoneNumberId: 'phone-123', templateName: 'order_update' }
    const OWNER = '+15550001111'
    const REFUSED_NOTICE = 'The shop binding was not saved: WhatsApp Cloud-API verification failed: (#100) Invalid parameter'
    const UNKNOWN_NOTICE = 'The shop binding may not have saved, because the server did not confirm it. Check the list below.'
    const inputValue = (c: VueWrapper, selector: string) => (c.find(selector).element as HTMLInputElement).value
    const notice = (c: VueWrapper) => c.find('[data-testid="late-save-notice"] span.flex-1')
    const editButtons = (c: VueWrapper) => c.findAll('[aria-label="Edit binding"]')
    const newBindingButton = (c: VueWrapper) => c.findAll('button').find(b => b.text() === '+ New binding')!
    const cancel = (c: VueWrapper) => c.findAll('button').find(b => b.text() === 'Cancel')!.trigger('click')
    const settled = (c: VueWrapper) => vi.waitFor(() => expect(c.findAll('button').some(b => b.text() === 'Saving…')).toBe(false))

    async function mountPage() {
      const c = await mountSuspended(WhatsApp)
      await flushPromises()
      return c
    }

    function held() {
      let release: () => void = () => {}
      const gate = new Promise<void>((resolve) => {
        release = resolve
      })
      return { gate, release }
    }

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

    /** The shop binding's edit: its PUT waits for `release`, and `replied` resolves as its answer goes out. */
    function heldShopSave(outcome: Outcome) {
      const save = held()
      let markReplied: () => void = () => {}
      const replied = new Promise<void>((resolve) => {
        markReplied = resolve
      })
      const { sent, off } = stub(`${LIST}/51`, 'PUT', async (event) => {
        await save.gate
        try {
          if (outcome === 'refused') return await refusing(422, VERIFY_FAILED)(event)
          if (outcome === 'unknown') return await refusing(500, '<html><body>Internal Server Error</body></html>')(event)
          return { ...SHOP, templateName: 'order_update' }
        }
        finally {
          markReplied()
        }
      })
      return { sent, off, release: save.release, replied }
    }

    /** Lets the held save answer and waits until the page has taken that answer in. */
    async function settle(c: VueWrapper, save: ReturnType<typeof heldShopSave>) {
      save.release()
      await save.replied
      await settled(c)
      await flushPromises()
    }

    async function sendShopEdit(c: VueWrapper, sent: unknown[]) {
      await editButtons(c)[0]!.trigger('click')
      await nextTick()
      await c.find('#binding-template-name').setValue('order_update')
      await saveButton(c).trigger('click')
      await vi.waitFor(() => expect(sent).toHaveLength(1))
    }

    async function sendShopEditThenCancel(c: VueWrapper, sent: unknown[]) {
      await sendShopEdit(c, sent)
      await cancel(c)
      await nextTick()
    }

    async function editOwnAndTypeOwner(c: VueWrapper) {
      await editButtons(c)[1]!.trigger('click')
      await nextTick()
      await c.find('#binding-owner-number').setValue(OWNER)
    }

    it.each([
      { label: 'a refused save', outcome: 'refused', expectedNotice: REFUSED_NOTICE, listGets: 1 },
      { label: 'a save answered with a 500', outcome: 'unknown', expectedNotice: UNKNOWN_NOTICE, listGets: 2 },
      { label: 'a successful save', outcome: 'saved', expectedNotice: null, listGets: 2 },
    ] as const)('reports $label on the page once another card\'s Edit replaced its form, and leaves that form as typed', async ({ outcome, expectedNotice, listGets }) => {
      bindingsResponse = [SHOP, OWN]
      const { gets, off: offGets } = countListGets()
      const shop = heldShopSave(outcome)
      const { sent: ownSent, off: offOwn } = stub(`${LIST}/52`, 'PUT', () => OWN)
      const c = await mountPage()
      try {
        await sendShopEditThenCancel(c, shop.sent)
        await editOwnAndTypeOwner(c)
        await settle(c, shop)
        await vi.waitFor(() => expect(gets.count).toBe(listGets))
        expect(alerts(c)).toHaveLength(0)
        expect(formTitle(c)).toBe('Edit binding')
        expect(inputValue(c, '#binding-agent')).toBe('main')
        expect(inputValue(c, '#binding-owner-number')).toBe(OWNER)
        if (expectedNotice === null) expect(notice(c).exists()).toBe(false)
        else expect(notice(c).text()).toBe(expectedNotice)
        expect(shop.sent).toEqual([HELD_BODY])
        expect(ownSent).toEqual([])
      }
      finally {
        shop.release()
        shop.off()
        offOwn()
        offGets()
        c.unmount()
      }
    })

    it('reports a new binding\'s save that got no answer, once another card\'s Edit replaced its form, as maybe not saved', async () => {
      bindingsResponse = [OWN]
      const { gets, off: offGets } = countListGets()
      const answer = held()
      unreachable.save = true
      unreachable.sent = []
      unreachable.gate = answer.gate
      const c = await mountPage()
      try {
        await openCloudCreate(c)
        await saveButton(c).trigger('click')
        await vi.waitFor(() => expect(unreachable.sent).toHaveLength(1))
        await cancel(c)
        await nextTick()
        await editButtons(c)[0]!.trigger('click')
        await nextTick()
        await c.find('#binding-owner-number').setValue(OWNER)
        answer.release()
        await vi.waitFor(() => expect(gets.count).toBe(2))
        await settled(c)
        expect(notice(c).text()).toBe(UNKNOWN_NOTICE)
        expect(alerts(c)).toHaveLength(0)
        expect(formTitle(c)).toBe('Edit binding')
        expect(inputValue(c, '#binding-owner-number')).toBe(OWNER)
        expect(unreachable.sent).toEqual([{ agentId: 1, transport: 'CLOUD_API', enabled: true, phoneNumberId: 'phone-xyz', accessToken: 'tok' }])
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
      bindingsResponse = [SHOP, OWN]
      const { gets, off: offGets } = countListGets()
      const shop = heldShopSave(outcome)
      const c = await mountPage()
      try {
        await sendShopEditThenCancel(c, shop.sent)
        expect(formTitle(c)).toBeUndefined()
        await newBindingButton(c).trigger('click')
        await nextTick()
        await settle(c, shop)
        await vi.waitFor(() => expect(gets.count).toBe(listGets))
        expect(formTitle(c)).toBe('New binding')
        expect(alerts(c)).toHaveLength(0)
        expect(inputValue(c, '#binding-agent')).toBe('')
        expect(inputValue(c, '#binding-phone-number-id')).toBe('')
        expect(inputValue(c, '#binding-template-name')).toBe('')
        if (expectedNotice === null) expect(notice(c).exists()).toBe(false)
        else expect(notice(c).text()).toBe(expectedNotice)
        expect(shop.sent).toEqual([HELD_BODY])
      }
      finally {
        shop.release()
        shop.off()
        offGets()
        c.unmount()
      }
    })

    it.each([
      ['another card\'s Edit', 'refused', 'Edit binding', '#binding-owner-number', OWNER],
      ['another card\'s Edit', 'saved', 'Edit binding', '#binding-owner-number', OWNER],
      ['+ New binding', 'refused', 'New binding', '#binding-phone-number-id', 'phone-new'],
      ['+ New binding', 'saved', 'New binding', '#binding-phone-number-id', 'phone-new'],
    ] as const)('leaves the form %s opened without Cancel as typed when the save it replaced was %s', async (via, outcome, title, field, typed) => {
      bindingsResponse = [SHOP, OWN]
      const shop = heldShopSave(outcome)
      const c = await mountPage()
      try {
        await sendShopEdit(c, shop.sent)
        await (via === '+ New binding' ? newBindingButton(c) : editButtons(c)[1]!).trigger('click')
        await nextTick()
        await c.find(field).setValue(typed)
        await settle(c, shop)
        expect(alerts(c)).toHaveLength(0)
        expect(formTitle(c)).toBe(title)
        expect(inputValue(c, field)).toBe(typed)
      }
      finally {
        shop.release()
        shop.off()
        c.unmount()
      }
    })

    it('keeps the next form\'s Save at Saving… until the save it replaced settles, then saves that form\'s own values', async () => {
      bindingsResponse = [SHOP, OWN]
      const { gets, off: offGets } = countListGets()
      const shop = heldShopSave('saved')
      const { sent: ownSent, off: offOwn } = stub(`${LIST}/52`, 'PUT', () => OWN)
      const c = await mountPage()
      try {
        await sendShopEditThenCancel(c, shop.sent)
        await editOwnAndTypeOwner(c)
        expect(saveButton(c).text()).toBe('Saving…')
        expect(saveButton(c).attributes('disabled')).toBeDefined()
        await saveButton(c).trigger('click')
        await flushPromises()
        expect(ownSent).toEqual([])
        expect(alerts(c)).toHaveLength(0)
        expect(gets.count).toBe(1)
        await settle(c, shop)
        await vi.waitFor(() => expect(gets.count).toBe(2))
        expect(saveButton(c).text()).toBe('Save')
        expect(saveButton(c).attributes('disabled')).toBeUndefined()
        expect(alerts(c)).toHaveLength(0)
        await saveButton(c).trigger('click')
        await vi.waitFor(() => expect(formTitle(c)).toBeUndefined())
        await vi.waitFor(() => expect(gets.count).toBe(3))
        expect(ownSent).toEqual([{ agentId: 2, transport: 'WHATSAPP_WEB', ownerNumber: OWNER }])
        expect(shop.sent).toEqual([HELD_BODY])
        expect(alerts(c)).toHaveLength(0)
      }
      finally {
        shop.release()
        shop.off()
        offOwn()
        offGets()
        c.unmount()
      }
    })

    it.each(['refused', 'saved'] as const)('disables only the Edit of the binding whose save is in flight, until that save was %s', async (outcome) => {
      bindingsResponse = [SHOP, OWN]
      const shop = heldShopSave(outcome)
      const c = await mountPage()
      try {
        await sendShopEditThenCancel(c, shop.sent)
        expect(editButtons(c).map(b => b.attributes('disabled'))).toEqual(['', undefined])
        expect(newBindingButton(c).attributes('disabled')).toBeUndefined()
        shop.release()
        await shop.replied
        await vi.waitFor(() => expect(editButtons(c).map(b => b.attributes('disabled'))).toEqual([undefined, undefined]))
      }
      finally {
        shop.release()
        shop.off()
        c.unmount()
      }
    })
  })
})

describe('the pair request the pairing panel sends as it opens (JF-1265)', () => {
  const QR_GET = 'GET /api/channels/whatsapp/bindings/7/qr'
  const NO_CODE = 'WhatsApp sent no pairing code. Close this panel and pair again in a few minutes; '
    + 'WhatsApp may be limiting new connections.'
  const IMG = 'img[alt="WhatsApp-Web pairing QR code"]'
  const qrGets = () => sentRequests.all.filter(r => r === QR_GET).length
  const pairPosts = () => sentRequests.all.filter(r => r.startsWith('POST ') && r.endsWith('/pair')).length
  const pairButton = (c: VueWrapper) => c.find('[aria-label="Pair binding"]')
  const cancel = (c: VueWrapper) => c.findAll('[role="dialog"] button').find(b => b.text() === 'Cancel')!

  function held() {
    let release: () => void = () => {}
    const gate = new Promise<void>((resolve) => {
      release = resolve
    })
    return { gate, release }
  }

  const mounted: VueWrapper[] = []
  async function mount() {
    bindingsResponse = [binding({ transport: 'WHATSAPP_WEB', phoneNumberId: null })]
    const c = await mountSuspended(WhatsApp)
    mounted.push(c)
    await flushPromises()
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    sentRequests.all = []
    return c
  }

  afterEach(() => {
    vi.useRealTimers()
    mounted.splice(0).forEach(c => c.unmount())
  })

  it('starts no poll for a panel closed while its pair request is out', async () => {
    const c = await mount()
    const answer = held()
    pairHeld = answer.gate
    await pairButton(c).trigger('click')
    await until(() => pairPosts() === 1)
    await cancel(c).trigger('click')

    answer.release()
    await until(() => qrFetches.ofThisTest.settled === 0 && sentRequests.all.length === 1)
    await flushPromises()
    await vi.advanceTimersByTimeAsync(4000)
    await flushPromises()
    expect(qrGets()).toBe(0)
    expect(vi.getTimerCount()).toBe(0)
  })

  it('runs one interval for a panel closed and reopened while the first pair request is out', async () => {
    const c = await mount()
    const answer = held()
    pairHeld = answer.gate
    await pairButton(c).trigger('click')
    await until(() => pairPosts() === 1)
    await cancel(c).trigger('click')
    await pairButton(c).trigger('click')
    await until(() => pairPosts() === 2)

    answer.release()
    await until(() => qrFetches.ofThisTest.settled === 1)
    await flushPromises()
    expect(qrGets()).toBe(1)
    expect(vi.getTimerCount()).toBe(1)
    await vi.advanceTimersByTimeAsync(2000)
    await until(() => qrFetches.ofThisTest.settled === 2)
    await flushPromises()
    expect(qrGets()).toBe(2)
  })

  it('starts no poll when the page goes while the pair request is out', async () => {
    const c = await mount()
    const answer = held()
    pairHeld = answer.gate
    await pairButton(c).trigger('click')
    await until(() => pairPosts() === 1)
    mounted.splice(0).forEach(m => m.unmount())

    answer.release()
    await flushPromises()
    await vi.advanceTimersByTimeAsync(4000)
    await flushPromises()
    expect(qrGets()).toBe(0)
  })

  it('shows a refused pair request, and keeps it shown after the poll that follows', async () => {
    const c = await mount()
    pairFailure = 500
    await pairButton(c).trigger('click')
    await until(() => qrFetches.ofThisTest.settled === 1)
    await flushPromises()
    const alerts = c.findAll('[role="dialog"] [data-testid="api-error"]')
    expect(alerts.map(a => a.findAll('p').map(p => p.text()))).toEqual([['The pairing could not start.']])
    expect(c.find(IMG).exists()).toBe(true)
  })

  it('drops an earlier code and shows the problem once a poll answers with no code and a problem', async () => {
    const c = await mount()
    await pairButton(c).trigger('click')
    await until(() => c.find(IMG).exists())

    qrResponse = { bindingId: 7, transport: 'WHATSAPP_WEB', paired: false, qr: null, problem: NO_CODE }
    await vi.advanceTimersByTimeAsync(2000)
    await until(() => !c.find(IMG).exists())
    expect(c.find('[data-testid="pair-problem"]').text()).toBe(NO_CODE)
    expect(c.find('[role="dialog"]').text()).not.toContain('Waiting for a pairing code…')
  })
})
