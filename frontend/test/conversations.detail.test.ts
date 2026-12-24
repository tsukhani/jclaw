import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, registerEndpoint, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import ConversationDetail from '~/pages/conversations/[id].vue'
import { visualEnabled } from '~/utils/visual/spec'
import { regionMarks, stubScrollBoxes, type BoxSize } from './scroll-box'
import { until } from './until'

/**
 * The conversation detail page: the aggregated usage header, the mid-conversation
 * model-switch divider, and the Markdown export.
 *
 * <p>The stats are asserted with arithmetic that is checkable by hand rather than by
 * re-deriving them from the fixture — a test that recomputes the sum the same way the
 * component does would pass against any consistent bug. The cache-savings figure is the
 * one that matters: it re-prices every input token at the uncached rate, so an error
 * there misreports what caching is worth, and nothing on screen would look wrong.
 */

const route = vi.hoisted(() => ({ hash: '' }))

mockNuxtImport('useRoute', () => () => ({
  params: { id: '7' }, query: {}, path: '/conversations/7', fullPath: `/conversations/7${route.hash}`,
  hash: route.hash, name: 'conversations-id', meta: {}, matched: [],
}))

const CONVO = {
  id: 7,
  agentId: 1,
  preview: 'Quarterly report draft',
  channelType: 'telegram',
  agentName: 'main-agent',
  peerId: '12345',
  messageCount: 2,
  createdAt: '2026-08-01T10:00:00Z',
  updatedAt: '2026-08-01T10:05:00Z',
}

/**
 * 100k prompt of which 40k was a cache read, 1k completion over 20s.
 *
 *   uncached input  60,000 / 1M × $1.00 = $0.060
 *   cache read      40,000 / 1M × $0.10 = $0.004
 *   output           1,000 / 1M × $2.00 = $0.002   → total $0.066
 *   without caching 100,000 / 1M × $1.00 + $0.002  → $0.102
 *   saved $0.036, i.e. 35%.  Speed: 1,000 tok / 20s = 50.0 tok/s.
 */
const PRICED_USAGE = {
  prompt: 100_000,
  completion: 1_000,
  cached: 40_000,
  cacheCreation: 0,
  durationMs: 20_000,
  promptPrice: 1.0,
  completionPrice: 2.0,
  cachedReadPrice: 0.1,
  modelId: 'kimi-k2.5',
  modelProvider: 'ollama-cloud',
}

function msg(over: Record<string, unknown> = {}) {
  return {
    id: 1,
    role: 'assistant',
    content: 'Here is the draft.',
    createdAt: '2026-08-01T10:05:00Z',
    usage: null,
    ...over,
  }
}

function setupApi(opts: {
  convo?: unknown
  messages?: unknown[]
  missing?: boolean
  compactions?: unknown[]
  sideAnswers?: unknown[]
  sideAnswersUnreadable?: boolean
} = {}) {
  registerEndpoint('/api/conversations/7', () => {
    if (opts.missing) throw new Error('no such conversation')
    return opts.convo ?? CONVO
  })
  registerEndpoint('/api/conversations/7/messages', () => opts.messages ?? [])
  registerEndpoint('/api/conversations/7/compactions', () => opts.compactions ?? [])
  registerEndpoint('/api/conversations/7/btw/usage', () => {
    if (opts.sideAnswersUnreadable) throw new Error('unreadable')
    return opts.sideAnswers ?? []
  })
}

/** The header's usage cells as label → value. */
function stats(c: { findAll: (s: string) => Array<{ find: (s: string) => { text: () => string } }> }): Record<string, string> {
  return Object.fromEntries(c.findAll('dl > div').map(cell => [cell.find('dt').text(), cell.find('dd').text().replace(/\s+/g, ' ')]))
}

function compaction(id: number, over: Record<string, unknown> = {}) {
  return {
    id, rows: 2, summaryTokens: 50, model: 'ollama-cloud/gpt-oss:120b', summary: `### Goals\nSUMMARY ${id}`,
    compactedAt: '2026-08-01T10:10:00Z', coversFrom: '2026-08-01T10:00:00Z', coversTo: '2026-08-01T10:01:00Z',
    mergedIntoId: null, status: 'live', ...over,
  }
}

/** The page's rows in order: a message's role, or "summary N" for a marker. */
function transcriptOrder(c: { findAll: (s: string) => Array<{ attributes: (n: string) => string | undefined, text: () => string }> }) {
  return c.findAll('[data-testid="summary-marker"], span.text-xs.font-mono.text-fg-muted:first-child')
    .map(el => el.attributes('data-testid') === 'summary-marker'
      ? el.text().match(/Summary \d+/)![0]
      : el.text())
}

async function mountPage(opts: { attachTo?: HTMLElement } = {}) {
  const c = await mountSuspended(ConversationDetail, opts)
  await flushPromises()
  return c
}

/** The Cost cell's amount tip, opened by focus as the keyboard opens it; the page must be attached to the document. */
async function costTip(c: Awaited<ReturnType<typeof mountPage>>): Promise<string | null> {
  const cell = c.findAll('dl > div').find(d => d.find('dt').text() === 'Cost')!
  expect(cell.attributes('title')).toBeUndefined()
  const amount = cell.find('[data-testid="cost-breakdown-trigger"]').element as HTMLButtonElement
  amount.focus()
  amount.dispatchEvent(new FocusEvent('focus'))
  await until(() => document.body.querySelector('[role="tooltip"]') !== null)
  return document.body.querySelector('[role="tooltip"]')!.textContent
}

describe('Conversation detail page', () => {
  beforeEach(() => {
    clearNuxtData()
    route.hash = ''
  })

  // Restored here, not at a test's end: one red export test would leave URL stubbed and fail every later test with
  // "URL is not a constructor".
  afterEach(() => {
    vi.unstubAllGlobals()
    vi.restoreAllMocks()
  })

  it('shows an empty state when the conversation cannot be loaded', async () => {
    setupApi({ missing: true })
    const c = await mountPage()
    expect(c.find('h1').text()).toBe('Conversation not found.')
  })

  it('renders the conversation identity', async () => {
    setupApi()
    const c = await mountPage()
    expect(c.get('h1').text()).toBe('Quarterly report draft')
    // stats() folds the narrow no-break space some locales put before AM/PM into a plain one.
    const shown = (iso: string) => new Date(iso).toLocaleString().replace(/\s+/g, ' ')
    expect(stats(c)).toMatchObject({
      Channel: 'telegram', Agent: 'main-agent', Peer: '12345',
      Created: shown(CONVO.createdAt), Updated: shown(CONVO.updatedAt),
    })
  })

  it('shows the stored count of every saved row under Messages, not the number of rows it loaded (JF-1075)',
    async () => {
      setupApi({ convo: { ...CONVO, messageCount: 386 }, messages: [msg(), msg({ id: 2, content: 'Revised.' })] })
      const c = await mountPage()
      expect(stats(c).Messages).toBe('386')
    })

  it('renders an assistant reply as chat does, math included, and keeps user input raw', async () => {
    setupApi({ messages: [
      msg({ id: 1, role: 'user', content: '**not bold** and $x_1$' }),
      msg({ id: 2, role: 'assistant', content: '**Proof.** Let $p_1, p_2$ be primes.' }),
    ] })
    const c = await mountPage()
    const rendered = c.findAll('[data-testid="message-body-rendered"]')
    expect(rendered).toHaveLength(1)
    expect(rendered[0]!.html()).toContain('<strong>Proof.</strong>')
    expect(rendered[0]!.find('.katex').exists()).toBe(true)
    expect(c.text()).toContain('**not bold** and $x_1$')
  })

  it('draws no visual while /api/config turns visual.enabled off', async () => {
    registerEndpoint('/api/config', () => ({ entries: [{ key: 'visual.enabled', value: 'false' }] }))
    const fence = '```visual\n' + JSON.stringify({ kind: 'chart', title: 'T', series: [{ name: 'A', points: [[1, 2], [2, 3]] }] }) + '\n```\n'
    setupApi({ messages: [msg({ id: 2, role: 'assistant', content: fence })] })
    try {
      const c = await mountPage()
      const rendered = c.find('[data-testid="message-body-rendered"]')
      expect(rendered.find('figure.visual-view').exists()).toBe(false)
      expect(rendered.find('code.language-visual').exists()).toBe(true)
    }
    finally {
      visualEnabled.value = true
      registerEndpoint('/api/config', () => ({ entries: [] }))
    }
  })

  it('titles a conversation with no preview "Conversation"', async () => {
    setupApi({ convo: { ...CONVO, preview: '' } })
    const c = await mountPage()
    expect(c.get('h1').text()).toBe('Conversation')
  })

  it('shows a dash under Peer for a conversation with no peer', async () => {
    setupApi({ convo: { ...CONVO, peerId: null } })
    const c = await mountPage()
    expect(stats(c).Peer).toBe('—')
  })

  // ─────── aggregated usage ─────────────────────────────────────────────────

  it('totals tokens, speed, cost and cache savings across the turns', async () => {
    setupApi({
      messages: [
        // A user turn carries no usage and must not perturb any total.
        msg({ id: 1, role: 'user', content: 'Draft the report', usage: null }),
        msg({ id: 2, usage: PRICED_USAGE }),
      ],
    })
    const c = await mountPage()
    const text = c.text()

    expect(text).toContain('100,000')
    expect(text).toContain('40,000')
    expect(text).toContain('1,000')
    expect(text).toContain('50.0')
    expect(text).toContain('$0.0660')
    // The saving is what caching bought: $0.102 unpriced-by-cache minus the $0.066 paid.
    expect(text).toContain('$0.0360')
    expect(text).toContain('(35%)')
  })

  it('explains the saving on keyboard focus and on a tap, with no mouse-only title (JF-1446)', async () => {
    setupApi({ messages: [msg({ id: 2, usage: PRICED_USAGE })] })
    const c = await mountPage({ attachTo: document.body })
    try {
      const cell = c.findAll('dl > div').find(d => d.find('dt').text() === 'Saved')!
      expect(cell.attributes('title')).toBeUndefined()
      expect(cell.findAll('[title]')).toHaveLength(0)
      const tooltip = () => document.body.querySelector('[role="tooltip"]')?.textContent
      const trigger = cell.find('[data-testid="savings-tip-trigger"]').element as HTMLButtonElement
      expect(trigger.textContent!.replace(/\s+/g, ' ').trim()).toBe('$0.0360 (35%)')
      const explanation = 'Estimated savings vs. paying full input rate for every token (35% off)'

      trigger.focus()
      trigger.dispatchEvent(new FocusEvent('focus'))
      await until(() => tooltip() !== undefined)
      expect(tooltip()).toBe(explanation)
      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await until(() => tooltip() === undefined)

      trigger.blur()
      trigger.dispatchEvent(new PointerEvent('click', { bubbles: true, pointerType: 'touch' }))
      await until(() => tooltip() !== undefined)
      expect(tooltip()).toBe(explanation)
    }
    finally {
      c.unmount()
    }
  })

  it('explains the cached and side-answer counts on keyboard focus, with no mouse-only title (JF-1446)', async () => {
    setupApi({ messages: [msg({ id: 2, usage: PRICED_USAGE })], sideAnswers: [{ id: 3, usage: SIDE_USAGE }] })
    const c = await mountPage({ attachTo: document.body })
    try {
      const tooltip = () => document.body.querySelector('[role="tooltip"]')?.textContent
      const tips: Array<[string, string, string]> = [
        ['Cached', 'cached-tip-trigger', '40,000 of 110,000 input tokens served from prompt cache'],
        ['Side answers', 'side-answers-tip-trigger', 'Side questions asked with /btw. Their tokens and cost are in these totals.'],
      ]
      for (const [label, testid, explanation] of tips) {
        const cell = c.findAll('dl > div').find(d => d.find('dt').text() === label)!
        expect(cell.attributes('title')).toBeUndefined()
        expect(cell.findAll('[title]')).toHaveLength(0)
        const trigger = cell.find(`[data-testid="${testid}"]`).element as HTMLButtonElement
        trigger.focus()
        trigger.dispatchEvent(new FocusEvent('focus'))
        await until(() => tooltip() !== undefined)
        expect(tooltip()).toBe(explanation)
        document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
        await until(() => tooltip() === undefined)
      }
    }
    finally {
      c.unmount()
    }
  })

  it('sums usage over multiple priced turns', async () => {
    setupApi({ messages: [msg({ id: 1, usage: PRICED_USAGE }), msg({ id: 2, usage: PRICED_USAGE })] })
    const c = await mountPage()
    expect(c.text()).toContain('200,000')
    expect(c.text()).toContain('$0.1320')
  })

  /**
   * A side answer the agent's fallback gave, on the fallback's own prices, 5s for 500 tokens:
   *
   *   input   10,000 / 1M × $3.00 = $0.030
   *   output     500 / 1M × $6.00 = $0.003   → $0.033, uncached, so it saves nothing
   *
   * Beside PRICED_USAGE: input 110,000, output 1,500, cost $0.099, speed 1,500 tok / 25s = 60.0 tok/s; without
   * caching $0.102 + $0.033 = $0.135, so the same $0.036 saved is 27% of it.
   */
  const SIDE_USAGE = {
    prompt: 10_000, completion: 500, cached: 0, cacheCreation: 0, durationMs: 5_000,
    promptPrice: 3.0, completionPrice: 6.0, modelId: 'other-model', modelProvider: 'fallback',
  }

  it('counts the side answers in the token totals, speed, cost and savings, and says how many', async () => {
    setupApi({
      messages: [msg({ id: 1, role: 'user', content: 'Draft the report', usage: null }), msg({ id: 2, usage: PRICED_USAGE })],
      sideAnswers: [{ id: 3, usage: SIDE_USAGE }],
    })
    const c = await mountPage()

    expect(stats(c)).toMatchObject({
      'Input tokens': '110,000', 'Cached': '40,000', 'Output tokens': '1,500', 'Avg speed': '60.0 tok/s',
      'Cost': '$0.0990', 'Saved': '$0.0360 (27%)', 'Side answers': '1',
    })
  })

  it('counts the replies alone, with no side-answer cell, in a conversation with no side answer', async () => {
    setupApi({ messages: [msg({ id: 2, usage: PRICED_USAGE })] })
    const c = await mountPage()

    expect(stats(c)).toMatchObject({ 'Input tokens': '100,000', 'Cost': '$0.0660' })
    expect(stats(c)['Side answers']).toBeUndefined()
  })

  it('shows the totals for side answers alone when no reply has usage', async () => {
    setupApi({ messages: [msg({ id: 2, usage: null })], sideAnswers: [{ id: 3, usage: SIDE_USAGE }, { id: 4, usage: SIDE_USAGE }] })
    const c = await mountPage()

    expect(stats(c)).toMatchObject({ 'Input tokens': '20,000', 'Output tokens': '1,000', 'Cost': '$0.0660', 'Side answers': '2' })
  })

  it('still shows the transcript and the replies\' totals when the side answers cannot be read', async () => {
    setupApi({ messages: [msg({ id: 2, usage: PRICED_USAGE })], sideAnswersUnreadable: true })
    const c = await mountPage()

    expect(c.text()).toContain('Here is the draft.')
    expect(stats(c)).toMatchObject({ 'Input tokens': '100,000', 'Cost': '$0.0660' })
    expect(stats(c)['Side answers']).toBeUndefined()
  })

  it('totals a turn\'s bill where it recorded one, splits bills from estimates, and compares them with their estimate (JF-1229)',
    async () => {
      // PRICED_USAGE's list price × tokens is $0.066; a bill of $0.0792 is 20% over it. The saving stays list price's.
      setupApi({ messages: [msg({ id: 1, usage: { ...PRICED_USAGE, costUsd: 0.0792 } }), msg({ id: 2, usage: PRICED_USAGE })] })
      const c = await mountPage({ attachTo: document.body })
      try {
        expect(stats(c)).toMatchObject({ Cost: '$0.1452▲ 20%', Saved: '$0.0720 (35%)' })
        const cell = c.findAll('dl > div').find(d => d.find('dt').text() === 'Cost')!
        const chip = cell.find('[data-testid="billed-diff-chip"]')
        expect(chip.attributes('aria-label')).toBe('Billed 20% above the estimate')
        expect(await costTip(c)).toBe('$0.0792 billed · $0.0660 estimated')
      }
      finally {
        c.unmount()
      }
    })

  it('counts a free reply\'s failover part, its tokens and the fallback\'s bill, beside the reply\'s own (JF-1251)', async () => {
    // The fallback read 1M tokens at $0.0123/M, so its bill matches its list price and no chip shows.
    setupApi({
      messages: [msg({
        id: 1,
        usage: {
          prompt: 500, completion: 100, cached: 0, cacheCreation: 0, durationMs: 1_000, calls: 1,
          promptPrice: 0, completionPrice: 0, modelProvider: 'llama-cpp', modelId: 'qwen4-35b-a3b',
          failover: { provider: 'openrouter', model: 'moonshotai/kimi-k3', calls: 1, prompt: 1_000_000, cached: 300,
            cacheCreation: 0, completion: 50, usageSource: 'provider', costUsd: 0.0123, promptPrice: 0.0123,
            completionPrice: 0 },
        },
      })],
    })
    const c = await mountPage({ attachTo: document.body })
    try {
      // The speed is both parts' 150 output tokens over the reply's whole second.
      expect(stats(c)).toMatchObject({
        'Input tokens': '1,000,500', 'Cached': '300', 'Output tokens': '150', 'Avg speed': '150.0 tok/s', 'Cost': '$0.0123',
      })
      expect(await costTip(c)).toBe('$0.0123 billed')
    }
    finally {
      c.unmount()
    }
  })

  it('omits cost entirely when the provider reported no pricing', async () => {
    setupApi({
      messages: [msg({
        id: 1,
        usage: { prompt: 500, completion: 100, cached: 0, cacheCreation: 0, durationMs: 1_000, modelId: 'local' },
      })],
    })
    const c = await mountPage()
    // A self-hosted model has no price, and showing "$0.0000" would assert it is free
    // rather than unknown.
    expect(c.text()).not.toContain('$')
    expect(c.text()).toContain('500')
  })

  it('reports no speed when no turn recorded a duration', async () => {
    setupApi({
      messages: [msg({
        id: 1,
        usage: { ...PRICED_USAGE, durationMs: 0 },
      })],
    })
    const c = await mountPage()
    expect(c.text()).not.toContain('tok/s')
  })

  it('leaves an untimed turn, and a timed one with no output, out of the average speed', async () => {
    setupApi({ messages: [
      msg({ id: 1, usage: PRICED_USAGE }),
      msg({ id: 2, usage: { ...PRICED_USAGE, durationMs: 0 } }),
      msg({ id: 3, usage: { ...PRICED_USAGE, completion: 0 } }),
    ] })
    const c = await mountPage()
    expect(stats(c)['Avg speed']).toBe('50.0 tok/s')
  })

  // ─────── model-switch divider ─────────────────────────────────────────────

  it('marks the turn where the model changed mid-conversation', async () => {
    setupApi({
      messages: [
        msg({ id: 1, usage: { ...PRICED_USAGE, modelId: 'kimi-k2.5' } }),
        msg({ id: 2, role: 'user', content: 'and again?', usage: null }),
        msg({ id: 3, usage: { ...PRICED_USAGE, modelId: 'qwen3.5' } }),
      ],
    })
    const c = await mountPage()
    expect(c.text()).toContain('Switched to Ollama Cloud/qwen3.5')
  })

  it('does not mark the first assistant turn as a switch', async () => {
    setupApi({ messages: [msg({ id: 1, usage: PRICED_USAGE })] })
    const c = await mountPage()
    expect(c.text()).not.toContain('Switched to')
  })

  it('does not mark a repeat of the same model as a switch', async () => {
    setupApi({
      messages: [msg({ id: 1, usage: PRICED_USAGE }), msg({ id: 2, usage: PRICED_USAGE })],
    })
    const c = await mountPage()
    expect(c.text()).not.toContain('Switched to')
  })

  it('treats the same model id from a different provider as a switch', async () => {
    setupApi({
      messages: [
        msg({ id: 1, usage: { ...PRICED_USAGE, modelProvider: 'ollama-local' } }),
        msg({ id: 2, usage: { ...PRICED_USAGE, modelProvider: 'ollama-cloud' } }),
      ],
    })
    // Same weights, different host: the cost and latency change, so it is a real switch.
    const c = await mountPage()
    expect(c.text()).toContain('Switched to Ollama Cloud/kimi-k2.5')
  })

  it('draws no switch divider between routed turns, which change model by design, but does when a turn leaves the router',
    async () => {
      const routed = (model: string) => ({
        ...PRICED_USAGE, modelId: model, route: { class: 'chat', provider: 'ollama-cloud', model, reason: 'short prompt' },
      })
      setupApi({ messages: [
        msg({ id: 1, usage: routed('a') }),
        msg({ id: 2, usage: routed('b') }),
        msg({ id: 3, usage: { ...PRICED_USAGE, modelId: 'c', modelProvider: 'openrouter' } }),
      ] })
      const c = await mountPage()

      expect(c.findAll('span[title^="Auto router"]').map(s => s.text().replace(/\s+/g, ' ')))
        .toEqual(['· Ollama Cloud/a (auto: Chat)', '· Ollama Cloud/b (auto: Chat)'])
      expect(c.findAll('span.whitespace-nowrap').map(s => s.text()).filter(t => t.startsWith('Switched to')))
        .toEqual(['Switched to OpenRouter/c'])
    })

  // ─────── summaries ────────────────────────────────────────────────────────

  const FOUR_MESSAGES = [
    msg({ id: 1, role: 'user', content: 'Plan day one', createdAt: '2026-08-01T10:00:00Z' }),
    msg({ id: 2, role: 'assistant', content: 'Day one.', createdAt: '2026-08-01T10:01:00Z' }),
    msg({ id: 3, role: 'user', content: 'Plan day two', createdAt: '2026-08-01T10:02:00Z' }),
    msg({ id: 4, role: 'assistant', content: 'Day two.', createdAt: '2026-08-01T10:03:00Z' }),
  ]

  it('marks every stored summary after the last message it covers, merged ones included', async () => {
    setupApi({
      messages: FOUR_MESSAGES,
      compactions: [
        compaction(11, { status: 'merged', mergedIntoId: 13 }),
        compaction(12, { coversFrom: '2026-08-01T10:02:00Z', coversTo: '2026-08-01T10:03:00Z', status: 'merged', mergedIntoId: 13 }),
        compaction(13, { rows: 4, coversTo: '2026-08-01T10:03:00Z' }),
      ],
    })
    const c = await mountPage()

    expect(transcriptOrder(c)).toEqual(['user', 'assistant', 'Summary 1', 'user', 'assistant', 'Summary 2', 'Summary 3'])
    const markers = c.findAll('[data-testid="summary-marker"]')
    expect(markers.map(m => m.get('[data-testid="summary-marker-headline"]').text())).toEqual([
      'Summary 1 · 2 earlier messages summarized',
      'Summary 2 · 2 earlier messages summarized',
      'Summary 3 · 4 earlier messages summarized',
    ])
    expect(markers.map(m => m.get('[data-testid="summary-marker-status"]').text()))
      .toEqual(['Merged into summary 3', 'Merged into summary 3', 'In use'])
  })

  it('opens a marker to the summary the agent was given, who wrote it, and what it merged', async () => {
    setupApi({
      messages: FOUR_MESSAGES,
      compactions: [compaction(11, { status: 'merged', mergedIntoId: 12 }), compaction(12, { rows: 4, coversTo: '2026-08-01T10:03:00Z' })],
    })
    const c = await mountPage()
    const merge = c.findAll('[data-testid="summary-marker"]')[1]!
    expect(merge.find('[data-testid="summary-marker-body"]').exists()).toBe(false)

    await merge.get('button').trigger('click')

    expect(merge.get('button').attributes('aria-expanded')).toBe('true')
    expect(merge.get('[data-testid="summary-marker-meaning"]').text())
      .toBe('The agent reads this summary in place of the messages it covers.')
    expect(merge.get('[data-testid="summary-marker-body"]').text()).toContain('ollama-cloud/gpt-oss:120b')
    expect(merge.get('[data-testid="summary-marker-body"]').text()).toContain('Summary 1')
    expect(merge.get('[data-testid="summary-marker-text"]').html()).toContain('SUMMARY 12')
    expect(merge.get('[data-testid="summary-marker-text"]').find('h3').text()).toBe('Goals')
  })

  describe('opened at a summary, as a Chat divider links to it', () => {
    const THREE = [
      compaction(11, { status: 'merged', mergedIntoId: 13 }),
      compaction(12, { coversFrom: '2026-08-01T10:02:00Z', coversTo: '2026-08-01T10:03:00Z', status: 'merged', mergedIntoId: 13 }),
      compaction(13, { rows: 4, coversTo: '2026-08-01T10:03:00Z' }),
    ]

    async function mountAt(hash: string) {
      route.hash = hash
      setupApi({ messages: FOUR_MESSAGES, compactions: THREE })
      const scrolled: Element[] = []
      const scrolledWith: unknown[] = []
      const scroll = vi.spyOn(Element.prototype, 'scrollIntoView').mockImplementation(function (this: Element, options?: unknown) {
        scrolled.push(this)
        scrolledWith.push(options)
      })
      const c = await mountSuspended(ConversationDetail, { attachTo: document.body })
      await flushPromises()
      scroll.mockRestore()
      const expanded = c.findAll('[data-testid="summary-marker"]').map(m => m.get('button').attributes('aria-expanded'))
      return { c, scrolled, scrolledWith, expanded }
    }

    it('scrolls that marker\'s top into view, opens it and moves focus to it, leaving the others closed', async () => {
      const { c, scrolled, scrolledWith, expanded } = await mountAt('#summary-2')
      try {
        expect(expanded).toEqual(['false', 'true', 'false'])
        expect(scrolled.map(el => el.id)).toEqual(['summary-2'])
        // Centred, a summary taller than the window opened with its heading above the top edge.
        expect(scrolledWith).toEqual([{ block: 'start' }])
        expect(document.activeElement).toBe(c.findAll('[data-testid="summary-marker"]')[1]!.get('button').element)
        expect(c.findAll('[data-testid="summary-marker"]')[1]!.get('[data-testid="summary-marker-text"]').html())
          .toContain('SUMMARY 12')
      }
      finally {
        c.unmount()
      }
    })

    it('opens nothing and scrolls nowhere for a summary the page does not have, or another hash', async () => {
      for (const hash of ['#summary-4', '#summary-x', '#details', '']) {
        const { c, scrolled, expanded } = await mountAt(hash)
        try {
          expect(expanded, hash).toEqual(['false', 'false', 'false'])
          expect(scrolled, hash).toEqual([])
        }
        finally {
          c.unmount()
        }
      }
    })
  })

  it('shows the transcript with no markers when its summaries cannot be read', async () => {
    setupApi({ messages: FOUR_MESSAGES })
    registerEndpoint('/api/conversations/7/compactions', () => {
      throw new Error('summaries unavailable')
    })
    const c = await mountPage()

    expect(c.findAll('[data-testid="summary-marker"]')).toHaveLength(0)
    expect(c.text()).toContain('Day two.')
  })

  it('exports each summary as a quoted block where it falls in the conversation', async () => {
    setupApi({ messages: FOUR_MESSAGES, compactions: [compaction(11)] })
    const c = await mountPage()
    let captured: Blob | null = null
    vi.stubGlobal('URL', {
      ...URL,
      createObjectURL: vi.fn((b: Blob) => {
        captured = b
        return 'blob:mock'
      }),
      revokeObjectURL: vi.fn(),
    })
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    await c.findAll('button').find(b => b.attributes('title') === 'Export conversation as Markdown')!.trigger('click')
    await flushPromises()

    const markdown = await captured!.text()
    const marker = markdown.indexOf('> **Summary 1 · 2 earlier messages summarized** · In use')
    expect(marker).toBeGreaterThan(markdown.indexOf('Day one.'))
    expect(marker).toBeLessThan(markdown.indexOf('Plan day two'))
    expect(markdown).toContain('> ### Goals\n> SUMMARY 11')
  })

  // ─────── export ───────────────────────────────────────────────────────────

  it('exports the conversation as Markdown with its metadata and turns', async () => {
    setupApi({
      messages: [
        msg({ id: 1, role: 'user', content: 'Draft the report' }),
        msg({ id: 2, role: 'assistant', content: 'Here is the draft.' }),
      ],
    })
    const c = await mountPage()

    let captured: Blob | null = null
    const createUrl = vi.fn((b: Blob) => {
      captured = b
      return 'blob:mock'
    })
    const revokeUrl = vi.fn()
    vi.stubGlobal('URL', { ...URL, createObjectURL: createUrl, revokeObjectURL: revokeUrl })
    let downloaded: string | null = null
    let href: string | null = null
    const clickSpy = vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(function (this: HTMLAnchorElement) {
      downloaded = this.download
      href = this.href
    })

    await c.findAll('button').find(b => b.attributes('title') === 'Export conversation as Markdown')!
      .trigger('click')
    await flushPromises()

    expect(createUrl).toHaveBeenCalledOnce()
    expect(downloaded).toBe('conversation-7.md')
    expect(href).toBe('blob:mock')
    expect(revokeUrl).toHaveBeenCalledWith('blob:mock')
    const markdown = await captured!.text()
    expect(markdown.slice(0, markdown.indexOf('---\n'))).toBe([
      '# Quarterly report draft',
      '',
      '- **Channel:** telegram',
      '- **Agent:** main-agent',
      '- **Peer:** 12345',
      `- **Created:** ${new Date(CONVO.createdAt).toLocaleString()}`,
      `- **Updated:** ${new Date(CONVO.updatedAt).toLocaleString()}`,
      '',
      '',
    ].join('\n'))
    const turns = markdown.split('---\n')[1]!.split(/^## /m).slice(1).map(t => t.replace(/ — .*\n\n/, '|').trim())
    expect(turns).toEqual(['user|Draft the report', 'assistant|Here is the draft.'])
    expect(clickSpy).toHaveBeenCalledOnce()
  })

  it('exports a conversation with no preview or peer under "Conversation", with a dash on its Peer line', async () => {
    setupApi({ convo: { ...CONVO, peerId: null, preview: '' } })
    const c = await mountPage()

    let captured: Blob | null = null
    const createUrl = vi.fn((b: Blob) => {
      captured = b
      return 'blob:mock'
    })
    vi.stubGlobal('URL', { ...URL, createObjectURL: createUrl, revokeObjectURL: vi.fn() })
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    await c.findAll('button').find(b => b.attributes('title') === 'Export conversation as Markdown')!
      .trigger('click')
    await flushPromises()

    expect(createUrl).toHaveBeenCalledOnce()
    const markdown = await captured!.text()
    expect(markdown.slice(0, markdown.indexOf('---\n'))).toBe([
      '# Conversation',
      '',
      '- **Channel:** telegram',
      '- **Agent:** main-agent',
      '- **Peer:** —',
      `- **Created:** ${new Date(CONVO.createdAt).toLocaleString()}`,
      `- **Updated:** ${new Date(CONVO.updatedAt).toLocaleString()}`,
      '',
      '',
    ].join('\n'))
  })

  it('shows a request steered into a reply in the operator\'s words under its form, as the chat does, and exports it so',
    async () => {
      setupApi({ messages: [
        msg({ id: 1, role: 'user', content: 'Check the three configs.' }),
        msg({ id: 2, role: 'user', messageKind: 'steer_ask', metadata: { text: 'Which runner does it use?' },
          content: 'The operator asked this while you were working. Answer it, then carry on with the task you were doing '
            + 'from where you left off, without restarting, changing or dropping it.\n\nQuestion: Which runner does it use?' }),
        msg({ id: 3, role: 'user', messageKind: 'steer_redirect', metadata: { text: 'Only staging.' },
          content: 'Only staging.' }),
        msg({ id: 4, role: 'assistant', content: 'Staging is fine.' }),
      ] })
      const c = await mountPage()

      expect(c.findAll('[data-testid="message-steered"]').map(s => s.text()))
        .toEqual(['Asked during the reply', 'Redirected the reply'])
      expect(c.findAll('[data-testid="message-body-raw"]').map(b => b.text()))
        .toEqual(['Check the three configs.', 'Which runner does it use?', 'Only staging.'])

      let captured: Blob | null = null
      vi.stubGlobal('URL', {
        ...URL,
        createObjectURL: vi.fn((b: Blob) => {
          captured = b
          return 'blob:mock'
        }),
        revokeObjectURL: vi.fn(),
      })
      vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
      await c.findAll('button').find(b => b.attributes('title') === 'Export conversation as Markdown')!
        .trigger('click')
      await flushPromises()

      const turns = (await captured!.text()).split('---\n')[1]!.split(/^## /m).slice(1)
        .map(t => t.replace(/ — .*\n\n/, '|').trim())
      expect(turns).toEqual(['user|Check the three configs.', 'user (Asked during the reply)|Which runner does it use?',
        'user (Redirected the reply)|Only staging.', 'assistant|Staging is fine.'])
    })

  it('shows a side\'s included answer under its side\'s label, queued or steered in, and exports it so (JF-692)',
    async () => {
      const meta = { sideId: 9306, title: 'Find the hook', text: 'The deploy hook reloads nginx.' }
      const framed = 'From side conversation “Find the hook”:\n\nThe deploy hook reloads nginx.'
      setupApi({ messages: [
        msg({ id: 1, role: 'user', content: 'Check the three configs.' }),
        msg({ id: 2, role: 'user', messageKind: 'steer_redirect', metadata: meta, content: framed }),
        msg({ id: 3, role: 'assistant', content: 'Staging is fine.' }),
        msg({ id: 4, role: 'user', messageKind: 'side_answer', metadata: meta, content: framed }),
      ] })
      const c = await mountPage()

      expect(c.findAll('[data-testid="message-steered"]').map(s => s.text())).toEqual(['Redirected the reply'])
      expect(c.findAll('[data-testid="message-included"]').map(s => s.text()))
        .toEqual(['Included from side conversation “Find the hook”', 'Included from side conversation “Find the hook”'])
      expect(c.findAll('[data-testid="message-body-raw"]').map(b => b.text()))
        .toEqual(['Check the three configs.', 'The deploy hook reloads nginx.', 'The deploy hook reloads nginx.'])

      let captured: Blob | null = null
      vi.stubGlobal('URL', {
        ...URL,
        createObjectURL: vi.fn((b: Blob) => {
          captured = b
          return 'blob:mock'
        }),
        revokeObjectURL: vi.fn(),
      })
      vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})
      await c.findAll('button').find(b => b.attributes('title') === 'Export conversation as Markdown')!
        .trigger('click')
      await flushPromises()

      const turns = (await captured!.text()).split('---\n')[1]!.split(/^## /m).slice(1)
        .map(t => t.replace(/ — .*\n\n/, '|').trim())
      expect(turns).toEqual(['user|Check the three configs.',
        'user (Redirected the reply · Included from side conversation “Find the hook”)|The deploy hook reloads nginx.',
        'assistant|Staging is fine.',
        'user (Included from side conversation “Find the hook”)|The deploy hook reloads nginx.'])
    })

  it('labels a tool call in the export rather than exporting an empty turn', async () => {
    setupApi({ messages: [msg({ id: 1, role: 'assistant', content: '' })] })
    const c = await mountPage()

    let captured: Blob | null = null
    vi.stubGlobal('URL', {
      ...URL,
      createObjectURL: vi.fn((b: Blob) => {
        captured = b
        return 'blob:mock'
      }),
      revokeObjectURL: vi.fn(),
    })
    vi.spyOn(HTMLAnchorElement.prototype, 'click').mockImplementation(() => {})

    await c.findAll('button').find(b => b.attributes('title') === 'Export conversation as Markdown')!
      .trigger('click')
    await flushPromises()

    expect(await captured!.text()).toContain('(tool call)')
  })
})

describe('Conversation detail reply wider than its box (JF-694)', () => {
  const LABEL = 'Reply content, scrolls sideways'
  const TABLE = '| Step | Owner | Started | Finished | Outcome | Ticket |\n|---|---|---|---|---|---|\n| Pull the log | ops-oncall | 09:02 | 09:14 | rotated | JF-1 |'
  // At 390 px a reply box is 340 px wide and a six-column table in it 416 px (JF-694's measurement); a reply that
  // holds no table fits.
  let wide: Partial<BoxSize>
  let stub: ReturnType<typeof stubScrollBoxes>

  beforeEach(() => {
    clearNuxtData()
    route.hash = ''
    wide = { scrollWidth: 416, clientWidth: 340 }
    stub = stubScrollBoxes((el) => {
      if (el.dataset.testid !== 'message-body-rendered') return undefined
      return el.querySelector('table') ? wide : { scrollWidth: 340, clientWidth: 340 }
    })
  })

  afterEach(() => stub.restore())

  const replies = (c: { findAll: (s: string) => Array<{ element: Element }> }) =>
    c.findAll('[data-testid="message-body-rendered"]').map(r => regionMarks(r.element))

  it('makes a reply wider than its box a named region the keyboard can reach, and leaves one that fits alone', async () => {
    setupApi({ messages: [
      msg({ id: 1, role: 'user', content: 'Show me the run' }),
      msg({ id: 2, role: 'assistant', content: `Here is the run:\n\n${TABLE}` }),
      msg({ id: 3, role: 'assistant', content: 'Anything else?' }),
    ] })
    const c = await mountPage()
    expect(replies(c)).toEqual([['0', 'region', LABEL], [null, null, null]])
  })

  it('adds no tab stop to a reply that overruns its box by a rounding pixel, and one for two pixels', async () => {
    setupApi({ messages: [msg({ id: 2, role: 'assistant', content: TABLE })] })
    for (const [scroll, marks] of [[341, [null, null, null]], [342, ['0', 'region', LABEL]]] as const) {
      wide.scrollWidth = scroll
      clearNuxtData()
      const c = await mountPage()
      expect(replies(c), `${scroll} of 340 px`).toEqual([marks])
      c.unmount()
    }
  })

  it('adds the region when the window narrows past a reply and takes it away when it widens again', async () => {
    wide = { scrollWidth: 416, clientWidth: 626 }
    setupApi({ messages: [msg({ id: 2, role: 'assistant', content: TABLE })] })
    const c = await mountPage()
    expect(replies(c)).toEqual([[null, null, null]])

    wide.clientWidth = 340
    stub.resize.fire()
    expect(replies(c)).toEqual([['0', 'region', LABEL]])

    wide.clientWidth = 626
    stub.resize.fire()
    expect(replies(c)).toEqual([[null, null, null]])
  })
})
