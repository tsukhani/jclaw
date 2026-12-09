import { describe, it, expect, vi, beforeEach, afterEach, afterAll } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount, flushPromises, type VueWrapper } from '@vue/test-utils'
import Chat from '~/pages/chat.vue'
import { serveConversation } from './conversation-endpoint'
import { fakeConversationStreams, streamOn } from './conversation-stream'

/**
 * A request steered into the running reply (JF-205) as every tab watching that reply sees it: it leaves the line, and
 * the turn's `{"steered":n}` frame has the page read its saved row, which shows above the reply still streaming, under
 * its form's label and in the operator's own words (M1-62), never the framing the model was sent.
 */
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => ({ on: () => {}, off: () => {}, onEvent: () => {}, onOpen: () => {} }),
}))

enableAutoUnmount(afterEach)
afterAll(() => {
  for (const level of ['error', 'warn', 'log'] as const) vi.spyOn(console, level).mockImplementation(() => {})
})

const TASK = 'Check the three configs, then summarise them.'
const WORDS = 'Only the staging config, skip production.'
const FRAMED = 'The operator asked this while you were working. Answer it, then carry on with the task you were doing '
  + 'from where you left off, without restarting, changing or dropping it.\n\nQuestion: ' + WORDS

interface Row { id: number, role: string, content: string, createdAt: string, messageKind?: string, metadata?: object }

let pending: Array<Record<string, unknown>>

beforeEach(() => {
  fakeConversationStreams()
  clearNuxtData()
  pending = [{ id: 61, text: WORDS, attachmentNames: [], position: 1, paused: false, queuedAt: '2026-12-09T07:39:05Z',
    steer: 'ask', steerRefusal: null }]
  registerEndpoint('/api/agents', () => [
    { id: 1, name: 'main', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
      enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
  ])
  registerEndpoint('/api/config', () => ({ entries: [] }))
  registerEndpoint('/api/conversations', () => [])
  registerEndpoint('/api/subagent-runs', () => [])
  registerEndpoint('/api/mcp-servers/elicitations', () => [])
  registerEndpoint('/api/conversations/5/queue', () => ({
    busy: true, queueSize: pending.length, stoppable: true, stopDropsQueue: false, pending, clears: 0, limit: 20,
    channel: 'web', running: { turn: 9, text: TASK, attachmentNames: [], startedAt: '2026-12-09T07:38:48Z' },
  }))
})

afterEach(() => {
  vi.restoreAllMocks()
  vi.unstubAllGlobals()
})

async function openConversation(rows: Row[]) {
  serveConversation(5, rows)
  const page = await mountSuspended(Chat)
  await flushPromises()
  await (page.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(5)
  await flushPromises()
  return page
}

const transcript = (page: VueWrapper) => page.find('[data-testid="chat-messages"]').exists()
  ? page.find('[data-testid="chat-messages"]').text()
  : page.text()

describe('Chat page — a request steered into the running reply', () => {
  it('shows the steered row above the reply still streaming, labeled, in the operator\'s words', async () => {
    const rows: Row[] = [{ id: 1, role: 'user', content: TASK, createdAt: '2026-12-09T07:38:48Z' }]
    const page = await openConversation(rows)
    const stream = streamOn(5)
    stream.open()
    stream.send({ type: 'init', conversationId: 5 })
    stream.send({ type: 'token', content: 'Reading the configs.' })
    await vi.waitFor(() => expect(transcript(page)).toContain('Reading the configs.'))

    rows.push({ id: 4, role: 'user', content: FRAMED, createdAt: '2026-12-09T07:39:20Z', messageKind: 'steer_ask',
      metadata: { text: WORDS } })
    pending = []
    stream.send({ type: 'status', content: '{"steered":1}' })

    await vi.waitFor(() => expect(page.find('[data-testid="steered-label"]').exists()).toBe(true))
    expect(page.find('[data-testid="steered-label"]').text()).toBe('Asked during the reply')
    expect(page.find('[data-testid="steered-text"]').text()).toBe(WORDS)
    expect(transcript(page)).not.toContain('The operator asked this while you were working')

    stream.send({ type: 'token', content: ' Staging is fine.' })
    await vi.waitFor(() => expect(transcript(page)).toContain('Staging is fine.'))
    const text = transcript(page)
    expect(text.indexOf(TASK)).toBeLessThan(text.indexOf('Asked during the reply'))
    expect(text.indexOf('Asked during the reply')).toBeLessThan(text.indexOf('Staging is fine.'))
  })

  it('shows a Redirect under its own label', async () => {
    const page = await openConversation([
      { id: 1, role: 'user', content: TASK, createdAt: '2026-12-09T07:38:48Z' },
      { id: 4, role: 'user', content: WORDS, createdAt: '2026-12-09T07:39:20Z', messageKind: 'steer_redirect',
        metadata: { text: WORDS } },
      { id: 5, role: 'assistant', content: 'Staging only, then.', createdAt: '2026-12-09T07:39:30Z' },
    ])

    await vi.waitFor(() => expect(page.find('[data-testid="steered-label"]').exists()).toBe(true))
    expect(page.find('[data-testid="steered-label"]').text()).toBe('Redirected the reply')
    expect(page.find('[data-testid="steered-text"]').text()).toBe(WORDS)
  })
})
