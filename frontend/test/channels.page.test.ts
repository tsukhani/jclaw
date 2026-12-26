import { describe, it, expect, beforeEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import { setResponseStatus } from 'h3'
import Channels from '~/pages/channels/index.vue'

// Mutable so individual tests can vary the Tailscale Funnel status + bindings.
let tailscaleResponse: Record<string, unknown> = { enabled: false, available: false, installed: true, publicUrl: null, error: null }
let telegramBindingsResponse: unknown[] = []
let telegramReads = 0
// Answers a read of the Telegram bindings with a 503, as while JClaw restarts.
let telegramDown = false
let slackBindingsResponse: unknown[] = []
let whatsappBindingsResponse: unknown[] = []
const WIREGUARD_OFF = { enabled: false, publicBaseUrl: null, installed: true, state: 'off', reason: null, checkedAt: null, since: null }
let wireguardResponse: Record<string, unknown> = WIREGUARD_OFF
// What the server holds after a POST /api/wireguard, and the bodies posted.
let wireguardAfterPost: Record<string, unknown> = WIREGUARD_OFF
let tailscaleAfterPost: Record<string, unknown> | null = null
let wireguardPosts: unknown[] = []
let tailscaleGets = 0
let wireguardGets = 0

registerEndpoint('/api/channels/telegram/bindings', (event) => {
  telegramReads++
  if (!telegramDown) return telegramBindingsResponse
  setResponseStatus(event, 503)
  return { type: 'error', code: 'unavailable', message: 'restarting' }
})
registerEndpoint('/api/channels/slack/bindings', () => slackBindingsResponse)
registerEndpoint('/api/channels/whatsapp/bindings', () => whatsappBindingsResponse)
registerEndpoint('/api/tailscale', () => {
  tailscaleGets++
  return tailscaleResponse
})
registerEndpoint('/api/wireguard', () => {
  wireguardGets++
  return wireguardResponse
})
registerEndpoint('/api/wireguard', {
  method: 'POST',
  handler: async (event) => {
    const { readBody } = await import('h3')
    wireguardPosts.push(await readBody(event))
    wireguardResponse = wireguardAfterPost
    if (tailscaleAfterPost) tailscaleResponse = tailscaleAfterPost
    return wireguardResponse
  },
})

const writeTextMock = vi.fn(async (_text: string) => {})

beforeEach(() => {
  // useFetch caches by URL across mounts; clear it so each test re-fetches the
  // (possibly different) responses below.
  clearNuxtData()
  tailscaleResponse = { enabled: false, available: false, installed: true, publicUrl: null, error: null }
  telegramBindingsResponse = []
  telegramReads = 0
  telegramDown = false
  slackBindingsResponse = []
  whatsappBindingsResponse = []
  wireguardResponse = WIREGUARD_OFF
  wireguardAfterPost = WIREGUARD_OFF
  tailscaleAfterPost = null
  wireguardPosts = []
  tailscaleGets = 0
  wireguardGets = 0
  writeTextMock.mockReset()
  writeTextMock.mockImplementation(async () => {})
  // jsdom ships no navigator.clipboard — install a capture stub.
  Object.defineProperty(navigator, 'clipboard', {
    value: { writeText: writeTextMock },
    configurable: true,
  })
})

describe('channels page — binding-link cards (JCLAW-441/444) + Tailscale Funnel (JCLAW-84)', () => {
  it('shows Slack, Telegram and WhatsApp as per-binding link cards, not inline config', async () => {
    // JCLAW-441/444: Slack and WhatsApp joined Telegram on the per-agent binding
    // model, so each card links to its detail page with an active-count badge —
    // the old app-global inline config (Slack bot token, WhatsApp Cloud-API
    // fields) is gone from this page.
    slackBindingsResponse = [{ id: 1, enabled: true }]
    whatsappBindingsResponse = [{ id: 2, enabled: true }]
    const component = await mountSuspended(Channels)
    const text = component.text()
    expect(text).toContain('Slack')
    expect(text).toContain('Telegram')
    expect(text).toContain('WhatsApp')
    expect(text).toContain('Manage bindings →')
    // Enabled bindings are reflected as active-count badges.
    expect(text).toContain('1 active')
    // The retired app-global Slack config no longer renders on this page.
    expect(text).not.toContain('xoxb-')
    expect(text).not.toContain('chat:write')
    // Each card links to its per-binding detail page.
    const slackLink = component.findAll('a').find(a => a.attributes('href') === '/channels/slack')
    expect(slackLink).toBeDefined()
    const whatsappLink = component.findAll('a').find(a => a.attributes('href') === '/channels/whatsapp')
    expect(whatsappLink).toBeDefined()
  })

  it('counts a bot JClaw could not connect as offline, not as active (JF-1547)', async () => {
    const offline = { since: '2026-12-27T03:00:00Z', reason: 'connection reset by peer', retrying: true }
    telegramBindingsResponse = [{ id: 1, enabled: true, offline }, { id: 2, enabled: true, offline: null }]
    slackBindingsResponse = [{ id: 3, enabled: true, offline }]
    whatsappBindingsResponse = [{ id: 4, enabled: false }]
    const component = await mountSuspended(Channels)
    const badge = (channel: string) => component.find(`a[href="/channels/${channel}"] span.font-mono`)
    expect(badge('telegram').text()).toBe('1 active, 1 offline')
    expect(badge('telegram').classes()).toContain('text-red-700')
    expect(badge('slack').text()).toBe('1 offline')
    expect(badge('whatsapp').text()).toBe('not configured')
    component.unmount()
  })

  it('counts an offline bot as active again once it is back, through a read that fails (JF-1547)', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    const offline = { since: '2026-12-27T03:00:00Z', reason: 'connection reset by peer', retrying: true }
    telegramBindingsResponse = [{ id: 1, enabled: true, offline }]
    slackBindingsResponse = [{ id: 3, enabled: true, offline }]
    const c = await mountSuspended(Channels)
    try {
      const badge = (channel: string) => c.find(`a[href="/channels/${channel}"] span.font-mono`).text()
      const intervals = vi.getTimerCount()

      telegramDown = true
      slackBindingsResponse = [{ id: 3, enabled: true, offline: null }]
      vi.advanceTimersByTime(15_000)
      await vi.waitFor(() => expect(badge('slack')).toBe('1 active'))
      await vi.waitFor(() => expect(telegramReads).toBe(2))
      await new Promise(resolve => setTimeout(resolve, 50))
      expect(badge('telegram')).toBe('1 offline')
      expect(vi.getTimerCount()).toBe(intervals - 1)

      telegramDown = false
      telegramBindingsResponse = [{ id: 1, enabled: true, offline: null }]
      vi.advanceTimersByTime(15_000)
      await vi.waitFor(() => expect(badge('telegram')).toBe('1 active'))
      expect(vi.getTimerCount()).toBe(intervals - 2)
    }
    finally {
      c.unmount()
      vi.useRealTimers()
    }
  })

  it('shows the app-level Tailscale Funnel toggle', async () => {
    const component = await mountSuspended(Channels)
    const text = component.text()
    expect(text).toContain('Tailscale Funnel')
    expect(text).toContain('Enable Funnel')
  })

  it('disables Enable Funnel while Tailscale is unavailable', async () => {
    tailscaleResponse = { enabled: false, available: false, publicUrl: null, error: 'Tailscale is installed but not connected (state: Stopped)' }
    const component = await mountSuspended(Channels)
    await flushPromises() // funnel status is lazy now — let it resolve before asserting
    const button = component.findAll('button').find(b => b.text() === 'Enable Funnel')
    expect(button?.attributes('disabled')).toBeDefined()
    // The resume hint only applies when the operator has the funnel switched on.
    expect(component.text()).not.toContain('will resume automatically')
  })

  it('enables Enable Funnel when Tailscale is installed and connected', async () => {
    tailscaleResponse = { enabled: false, available: true, publicUrl: null, error: null }
    const component = await mountSuspended(Channels)
    await flushPromises() // funnel status is lazy now — let it resolve before asserting
    const button = component.findAll('button').find(b => b.text() === 'Enable Funnel')
    expect(button?.attributes('disabled')).toBeUndefined()
  })

  it('keeps Disable Funnel clickable even when Tailscale becomes unavailable', async () => {
    tailscaleResponse = { enabled: true, available: false, publicUrl: null, error: 'tailscale CLI not available or tailscaled not running' }
    const component = await mountSuspended(Channels)
    await flushPromises() // funnel status is lazy now — let it resolve before asserting
    const button = component.findAll('button').find(b => b.text() === 'Disable Funnel')
    expect(button?.attributes('disabled')).toBeUndefined()
    // enabled (unavailable) is a self-healing state, not a stuck one — say so.
    expect(component.text()).toContain('The funnel will resume automatically when Tailscale reconnects.')
  })
})

describe('channels page — a failed Funnel toggle (JCLAW-1221)', () => {
  it('says why instead of doing nothing', async () => {
    tailscaleResponse = { enabled: false, available: true, publicUrl: null, error: null }
    const off = registerEndpoint('/api/tailscale', {
      method: 'POST',
      handler: async (event) => {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, 502)
        return '<html><body>Bad Gateway</body></html>'
      },
    })
    try {
      const component = await mountSuspended(Channels)
      await flushPromises()
      await component.findAll('button').find(b => b.text() === 'Enable Funnel')!.trigger('click')
      await vi.waitFor(() => expect(component.find('[data-testid="api-error"]').exists()).toBe(true))
      expect(component.find('[data-testid="api-error"]').text()).toContain('/api/tailscale')
    }
    finally {
      off()
    }
  })
})

describe('channels page — the Funnel public URL', () => {
  const url = 'https://macbook-pro.tailnet.ts.net'

  it('links to the public URL in a new tab', async () => {
    tailscaleResponse = { enabled: true, available: true, publicUrl: url, error: null }
    const component = await mountSuspended(Channels)
    await flushPromises()
    const link = component.findAll('a').find(a => a.text() === url)!
    expect(link.attributes('href')).toBe(url)
    expect(link.attributes('target')).toBe('_blank')
    expect(link.attributes('rel')).toBe('noopener noreferrer')
  })

  it('copies the public URL and shows Copied', async () => {
    tailscaleResponse = { enabled: true, available: true, publicUrl: url, error: null }
    const component = await mountSuspended(Channels)
    await flushPromises()
    const copy = component.findAll('button').find(b => b.attributes('aria-label') === 'Copy public URL')!
    await copy.trigger('click')
    await flushPromises()
    expect(writeTextMock).toHaveBeenCalledWith(url)
    expect(copy.attributes('aria-label')).toBe('Copied')
  })

  it('a denied clipboard leaves the button as it was', async () => {
    writeTextMock.mockRejectedValueOnce(new Error('denied'))
    tailscaleResponse = { enabled: true, available: true, publicUrl: url, error: null }
    const component = await mountSuspended(Channels)
    await flushPromises()
    const copy = component.findAll('button').find(b => b.attributes('aria-label') === 'Copy public URL')!
    await copy.trigger('click')
    await flushPromises()
    expect(copy.attributes('aria-label')).toBe('Copy public URL')
  })

  it('shows neither link nor copy button without a public URL', async () => {
    tailscaleResponse = { enabled: false, available: true, publicUrl: null, error: null }
    const component = await mountSuspended(Channels)
    await flushPromises()
    expect(component.text()).not.toContain('Public URL')
    expect(component.findAll('button').find(b => b.attributes('aria-label') === 'Copy public URL')).toBeUndefined()
  })
})

// JF-800: the second Public access card. One of Funnel and WireGuard at a time.
describe('channels page — the WireGuard card', () => {
  const url = 'https://jclaw.example.com'
  const card = (c: VueWrapper) => c.find('[data-testid="wireguard-card"]')
  const button = (c: VueWrapper, text: string) => card(c).findAll('button').find(b => b.text() === text)

  it('is off with Enable WireGuard waiting for a URL', async () => {
    const c = await mountSuspended(Channels)
    await flushPromises()
    expect(card(c).find('h2').text()).toBe('Public access — WireGuard')
    expect(card(c).find('[data-testid="wireguard-badge"]').text()).toBe('off')
    expect(button(c, 'Enable WireGuard')!.attributes('disabled')).toBeDefined()
    await card(c).find('#wireguard-public-url').setValue(url)
    expect(button(c, 'Enable WireGuard')!.attributes('disabled')).toBeUndefined()
  })

  it('turns WireGuard on with the URL entered and shows that the address answers', async () => {
    wireguardAfterPost = { enabled: true, publicBaseUrl: url, state: 'answering', reason: null, checkedAt: '2026-12-07T10:00:00Z', since: '2026-12-07T10:00:00Z' }
    const c = await mountSuspended(Channels)
    await flushPromises()
    await card(c).find('#wireguard-public-url').setValue(url)
    await button(c, 'Enable WireGuard')!.trigger('click')
    await flushPromises()

    await vi.waitFor(() => expect(card(c).find('[data-testid="wireguard-badge"]').text()).toBe('answering'))
    expect(wireguardPosts).toEqual([{ enabled: true, publicBaseUrl: url }])
    const link = card(c).findAll('a').find(a => a.text() === url)!
    expect(link.attributes('href')).toBe(url)
    expect(link.attributes('target')).toBe('_blank')
    expect(card(c).text()).toContain('reaches this JClaw, answering since')
    expect(button(c, 'Disable WireGuard')).toBeDefined()
  })

  it('shows why the address does not answer', async () => {
    wireguardResponse = { enabled: true, publicBaseUrl: url, state: 'not_answering', reason: 'The address did not answer: Connection refused', checkedAt: '2026-12-07T10:00:00Z', since: '2026-12-07T10:00:00Z' }
    const c = await mountSuspended(Channels)
    await flushPromises()

    expect(card(c).find('[data-testid="wireguard-badge"]').text()).toBe('not answering')
    expect(card(c).text()).toContain('The address did not answer: Connection refused')
    expect(card(c).text()).toContain('JClaw checks again every minute.')
    expect(card(c).findAll('a').find(a => a.text() === url)).toBeUndefined()
  })

  it('shows the address answering again at the next minute\'s read', async () => {
    const minuteTicks: (() => void)[] = []
    const realSetInterval = globalThis.setInterval
    const spy = vi.spyOn(globalThis, 'setInterval').mockImplementation(((fn: () => void, ms?: number) => {
      if (ms === 60_000) {
        minuteTicks.push(fn)
        return 0 as unknown as ReturnType<typeof setInterval>
      }
      return realSetInterval(fn, ms)
    }) as typeof setInterval)
    try {
      wireguardResponse = { enabled: true, publicBaseUrl: url, state: 'not_answering', reason: 'The address answered HTTP 404. Check that the proxy forwards /api/webhooks/ to this JClaw.', checkedAt: '2026-12-07T10:00:00Z', since: '2026-12-07T10:00:00Z' }
      const c = await mountSuspended(Channels)
      await flushPromises()
      expect(card(c).find('[data-testid="wireguard-badge"]').text()).toBe('not answering')
      expect(minuteTicks.length).toBeGreaterThan(0)

      wireguardResponse = { enabled: true, publicBaseUrl: url, state: 'answering', reason: null, checkedAt: '2026-12-07T10:01:00Z', since: '2026-12-07T10:01:00Z' }
      minuteTicks.at(-1)!()

      await vi.waitFor(() => expect(card(c).find('[data-testid="wireguard-badge"]').text()).toBe('answering'))
      expect(card(c).text()).not.toContain('HTTP 404')
    }
    finally {
      spy.mockRestore()
    }
  })

  it('polls only while WireGuard is on', async () => {
    const spy = vi.spyOn(globalThis, 'setInterval')
    try {
      const c = await mountSuspended(Channels)
      await flushPromises()
      expect(spy.mock.calls.filter(call => call[1] === 60_000)).toHaveLength(0)
      expect(card(c).exists()).toBe(true)
    }
    finally {
      spy.mockRestore()
    }
  })

  it('turning WireGuard on re-reads the Funnel card, which the server switched off', async () => {
    tailscaleResponse = { enabled: true, available: true, publicUrl: 'https://macbook-pro.tailnet.ts.net', error: null }
    wireguardResponse = { ...WIREGUARD_OFF, publicBaseUrl: url }
    wireguardAfterPost = { enabled: true, publicBaseUrl: url, state: 'answering', reason: null, checkedAt: '2026-12-07T10:00:00Z', since: '2026-12-07T10:00:00Z' }
    tailscaleAfterPost = { enabled: false, available: true, publicUrl: 'https://macbook-pro.tailnet.ts.net', error: null }
    const c = await mountSuspended(Channels)
    await flushPromises()
    expect(card(c).text()).toContain('Tailscale Funnel is on. Enabling WireGuard turns Funnel off.')
    const tailscaleReadsBefore = tailscaleGets

    await button(c, 'Enable WireGuard')!.trigger('click')
    await flushPromises()

    expect(wireguardPosts).toEqual([{ enabled: true, publicBaseUrl: url }])
    await vi.waitFor(() => expect(c.findAll('button').find(b => b.text() === 'Enable Funnel')).toBeDefined())
    expect(tailscaleGets).toBe(tailscaleReadsBefore + 1)
    expect(card(c).text()).not.toContain('Tailscale Funnel is on.')
  })

  it('turning Funnel on re-reads the WireGuard card, which the server switched off', async () => {
    tailscaleResponse = { enabled: false, available: true, publicUrl: null, error: null }
    wireguardResponse = { enabled: true, publicBaseUrl: url, state: 'answering', reason: null, checkedAt: '2026-12-07T10:00:00Z', since: '2026-12-07T10:00:00Z' }
    const on = registerEndpoint('/api/tailscale', {
      method: 'POST',
      handler: () => {
        tailscaleResponse = { enabled: true, available: true, publicUrl: 'https://macbook-pro.tailnet.ts.net', error: null }
        wireguardResponse = { ...WIREGUARD_OFF, publicBaseUrl: url }
        return tailscaleResponse
      },
    })
    try {
      const c = await mountSuspended(Channels)
      await flushPromises()
      expect(c.text()).toContain('WireGuard is on. Enabling Funnel turns WireGuard off.')
      const wireguardReadsBefore = wireguardGets

      await c.findAll('button').find(b => b.text() === 'Enable Funnel')!.trigger('click')
      await flushPromises()

      await vi.waitFor(() => expect(card(c).find('[data-testid="wireguard-badge"]').text()).toBe('off'))
      expect(wireguardGets).toBe(wireguardReadsBefore + 1)
      expect(button(c, 'Enable WireGuard')).toBeDefined()
    }
    finally {
      on()
    }
  })

  it('turning WireGuard off posts no URL when the field is empty', async () => {
    wireguardResponse = { enabled: true, publicBaseUrl: url, state: 'answering', reason: null, checkedAt: '2026-12-07T10:00:00Z', since: '2026-12-07T10:00:00Z' }
    wireguardAfterPost = { ...WIREGUARD_OFF, publicBaseUrl: url }
    const c = await mountSuspended(Channels)
    await flushPromises()
    await card(c).find('#wireguard-public-url').setValue('')

    await button(c, 'Disable WireGuard')!.trigger('click')
    await flushPromises()

    await vi.waitFor(() => expect(card(c).find('[data-testid="wireguard-badge"]').text()).toBe('off'))
    expect(wireguardPosts).toEqual([{ enabled: false }])
  })

  it('says why a refused switch did nothing', async () => {
    const refused = registerEndpoint('/api/wireguard', {
      method: 'POST',
      handler: async (event) => {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, 400)
        return { type: 'error', code: 'invalid_request', message: 'The WireGuard public base URL (wireguard.publicBaseUrl) must be an https address with no path, query or fragment, such as https://jclaw.example.com.' }
      },
    })
    try {
      const c = await mountSuspended(Channels)
      await flushPromises()
      await card(c).find('#wireguard-public-url').setValue('http://jclaw.example.com')
      await button(c, 'Enable WireGuard')!.trigger('click')
      await vi.waitFor(() => expect(card(c).find('[data-testid="api-error"]').exists()).toBe(true))

      expect(card(c).find('[data-testid="api-error"]').text()).toContain('must be an https address with no path, query or fragment')
      expect(card(c).find('[data-testid="wireguard-badge"]').text()).toBe('off')
    }
    finally {
      refused()
    }
  })
})

describe('channels page — Tailscale or WireGuard not installed on this computer (JF-857)', () => {
  const url = 'https://jclaw.example.com'
  const NOT_INSTALLED = 'Tailscale is not installed on this computer.'
  const funnel = (c: VueWrapper) => c.find('[data-tour="tailscale-funnel"]')
  const wg = (c: VueWrapper) => c.find('[data-testid="wireguard-card"]')
  const mounted = async () => {
    const c = await mountSuspended(Channels)
    await flushPromises()
    return c
  }

  it('the Funnel card says Tailscale is not installed, links the download, and offers no switch', async () => {
    tailscaleResponse = { enabled: false, available: false, installed: false, publicUrl: null, error: NOT_INSTALLED }
    wireguardResponse = { enabled: true, publicBaseUrl: url, installed: true, state: 'answering', reason: null, checkedAt: '2026-12-08T10:00:00Z', since: '2026-12-08T10:00:00Z' }
    const c = await mounted()

    expect(funnel(c).find('[data-testid="funnel-badge"]').text()).toBe('not installed')
    expect(funnel(c).find('[data-testid="tailscale-not-installed"]').text()).toBe(
      'Tailscale is not installed on this computer. To use Funnel, install it from tailscale.com/download, sign in, then reload this page.')
    const link = funnel(c).find('[data-testid="tailscale-not-installed"] a')
    expect(link.attributes('href')).toBe('https://tailscale.com/download')
    expect(link.attributes('target')).toBe('_blank')
    expect(funnel(c).text().split(NOT_INSTALLED)).toHaveLength(2)
    expect(funnel(c).findAll('button')).toHaveLength(0)
    expect(funnel(c).text()).not.toContain('WireGuard is on. Enabling Funnel turns WireGuard off.')
  })

  it('a Funnel switch left on keeps Disable Funnel when Tailscale is gone', async () => {
    tailscaleResponse = { enabled: true, available: false, installed: false, publicUrl: null, error: NOT_INSTALLED }
    const c = await mounted()

    expect(funnel(c).find('[data-testid="funnel-badge"]').text()).toBe('enabled (unavailable)')
    expect(funnel(c).find('[data-testid="tailscale-not-installed"]').exists()).toBe(true)
    const disable = funnel(c).findAll('button').find(b => b.text() === 'Disable Funnel')
    expect(disable?.attributes('disabled')).toBeUndefined()
    expect(funnel(c).text()).not.toContain('will resume automatically')
  })

  it('installed but not connected, the Funnel card keeps its message and its disabled switch', async () => {
    tailscaleResponse = { enabled: false, available: false, installed: true, publicUrl: null, error: 'Tailscale is installed but not connected (state: Stopped)' }
    const c = await mounted()

    expect(funnel(c).find('[data-testid="funnel-badge"]').text()).toBe('off')
    expect(funnel(c).find('[data-testid="tailscale-not-installed"]').exists()).toBe(false)
    expect(funnel(c).text()).toContain('Tailscale is installed but not connected (state: Stopped)')
    const enable = funnel(c).findAll('button').find(b => b.text() === 'Enable Funnel')
    expect(enable?.attributes('disabled')).toBeDefined()
  })

  it('the WireGuard card warns that WireGuard was not found but keeps its address field and switch', async () => {
    wireguardResponse = { ...WIREGUARD_OFF, installed: false }
    const c = await mounted()

    expect(wg(c).find('[data-testid="wireguard-not-installed"]').text()).toBe(
      'WireGuard was not found on this computer. That is fine when the tunnel ends on your router or on another computer that forwards to this one. Otherwise, install it from wireguard.com/install.')
    expect(wg(c).find('[data-testid="wireguard-not-installed"] a').attributes('href')).toBe('https://www.wireguard.com/install/')
    expect(wg(c).find('[data-testid="wireguard-badge"]').text()).toBe('off')
    await wg(c).find('#wireguard-public-url').setValue(url)
    const enable = wg(c).findAll('button').find(b => b.text() === 'Enable WireGuard')
    expect(enable?.attributes('disabled')).toBeUndefined()
  })

  it('the WireGuard warning stays while the address does not answer', async () => {
    wireguardResponse = { enabled: true, publicBaseUrl: url, installed: false, state: 'not_answering', reason: 'The address did not answer: Connection refused', checkedAt: '2026-12-08T10:00:00Z', since: '2026-12-08T10:00:00Z' }
    const c = await mounted()

    expect(wg(c).find('[data-testid="wireguard-not-installed"]').exists()).toBe(true)
  })

  it('the WireGuard warning goes once the address answers, since the tunnel then works wherever it ends', async () => {
    wireguardResponse = { enabled: true, publicBaseUrl: url, installed: false, state: 'answering', reason: null, checkedAt: '2026-12-08T10:00:00Z', since: '2026-12-08T10:00:00Z' }
    const c = await mounted()

    expect(wg(c).find('[data-testid="wireguard-badge"]').text()).toBe('answering')
    expect(wg(c).find('[data-testid="wireguard-not-installed"]').exists()).toBe(false)
  })

  it('neither card warns when both programs are installed', async () => {
    tailscaleResponse = { enabled: false, available: true, installed: true, publicUrl: null, error: null }
    const c = await mounted()

    expect(funnel(c).find('[data-testid="tailscale-not-installed"]').exists()).toBe(false)
    expect(wg(c).find('[data-testid="wireguard-not-installed"]').exists()).toBe(false)
    expect(funnel(c).find('[data-testid="funnel-badge"]').text()).toBe('off')
    expect(funnel(c).findAll('button').find(b => b.text() === 'Enable Funnel')?.attributes('disabled')).toBeUndefined()
  })
})
