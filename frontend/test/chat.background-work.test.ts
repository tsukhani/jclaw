import { describe, it, expect, vi, beforeEach, afterEach, afterAll } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount, flushPromises, type VueWrapper } from '@vue/test-utils'
import Chat from '~/pages/chat.vue'
import ChatShell from '~/components/chat/shell/ChatShell.vue'
import type { ChatShellFrame } from '~/composables/useChatShell'
import { resetBackgroundWorkMemory } from '~/composables/useChatBackgroundWork'
import { RAIL_SECTIONS_STORAGE_KEY } from '~/components/chat/shell/rail-sections'
import { serveConversation } from './conversation-endpoint'
import { fakeConversationStreams } from './conversation-stream'

/**
 * The Background section on the chat page (JF-207, M1-53, M1-66): work that starts or ends while the rail is out of
 * view, when the section is not mounted to count it, lights its folded header's unseen dot once the rail shows again.
 */

const bus = vi.hoisted(() => ({
  handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }>,
}))
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => {
    const on = (type: string, handler: (data: unknown, type: string) => void) => {
      bus.handlers.push({ type, handler })
    }
    return { on, off: () => {}, onEvent: on, onOpen: () => {} }
  },
}))
function emitBus(type: string, data: unknown) {
  for (const entry of bus.handlers) {
    if (entry.type === type) entry.handler(data, type)
  }
}

enableAutoUnmount(afterEach)
afterAll(() => {
  for (const level of ['error', 'warn', 'log'] as const) vi.spyOn(console, level).mockImplementation(() => {})
})

const CONVO = 611
const RESEARCH = { kind: 'SUBAGENT', id: 41, name: 'research', agentName: 'main-sub-41', status: 'RUNNING',
  recordedStatus: 'RUNNING', startedAt: '2026-12-05T07:39:12Z', endedAt: null, elapsedMs: 48_000, outcome: null,
  stopping: false, childConversationId: 603, childAgentId: 91, taskId: null }
const CRAWL = { ...RESEARCH, kind: 'SCRAPE', id: 7, name: 'https://held.test/', agentName: 'main',
  elapsedMs: 2_000, childConversationId: null, childAgentId: null }
const DIGEST = { ...RESEARCH, kind: 'TASK', id: 12, name: 'Nightly digest', agentName: 'main',
  elapsedMs: 1_000, childConversationId: null, childAgentId: null, taskId: 5 }
let listing: { running: object[], ended: object[] }

beforeEach(() => {
  fakeConversationStreams()
  bus.handlers.length = 0
  localStorage.clear()
  resetBackgroundWorkMemory()
  listing = { running: [RESEARCH, CRAWL], ended: [] }
  registerEndpoint('/api/agents', () => [
    { id: 1, name: 'main', modelProvider: 'ollama-cloud', modelId: 'kimi-k2.5',
      enabled: true, isMain: true, thinkingMode: null, providerConfigured: true },
  ])
  registerEndpoint('/api/config', () => ({
    entries: [
      { key: 'provider.ollama-cloud.baseUrl', value: 'https://ollama.com/v1' },
      { key: 'provider.ollama-cloud.models', value: '[{"id":"kimi-k2.5","name":"Kimi K2.5","supportsThinking":false}]' },
    ],
  }))
  registerEndpoint('/api/conversations', () => [])
  registerEndpoint('/api/subagent-runs', () => [])
  registerEndpoint('/api/mcp-servers/elicitations', () => [])
  serveConversation(CONVO, [{ id: 900, role: 'user', content: 'research the outage', createdAt: '2026-12-05T07:39:00Z' }])
  registerEndpoint(`/api/conversations/${CONVO}/background-work`, () => ({ asOf: '2026-12-05T07:40:00Z', ...listing }))
})

afterEach(() => {
  vi.unstubAllGlobals()
})

async function openWide(sections: Record<string, string> = {}) {
  localStorage.setItem(RAIL_SECTIONS_STORAGE_KEY, JSON.stringify(sections))
  const component = await mountSuspended(Chat, { attachTo: document.body })
  await flushPromises()
  // jsdom lays nothing out: the frame is given the size a 1440 px window measures, where the rail docks.
  const shell = (component.findComponent(ChatShell).vm as unknown as { shell: ChatShellFrame }).shell
  shell.width.value = 1200
  shell.hostHeight.value = 600
  await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(CONVO)
  await flushPromises()
  await vi.waitFor(() => expect(section(component).exists()).toBe(true), { timeout: 3000 })
  return component
}

const section = (component: VueWrapper) => component.find('[data-testid="chat-rail-section-background"]')
const count = (component: VueWrapper) => component.get('[data-testid="chat-rail-section-background-count"]').text()
const dot = (component: VueWrapper) => component.find('[data-testid="chat-rail-section-background-unseen"]').exists()
const toggleName = (component: VueWrapper) => component.get('[data-testid="chat-rail-section-background-toggle"]').text()

async function closeRail(component: VueWrapper) {
  await component.get('#chat-rail-toggle').trigger('click')
  await flushPromises()
  expect(component.find('aside#chat-rail-panel').exists()).toBe(false)
}

async function changeWhileClosed(component: VueWrapper, next: typeof listing, badge: string) {
  listing = next
  emitBus('conversation.background_work', { conversationId: CONVO })
  await vi.waitFor(() => expect(component.get('[data-testid="chat-rail-badge"]').text()).toBe(badge))
}

async function reopenRail(component: VueWrapper) {
  await component.get('#chat-rail-toggle').trigger('click')
  await flushPromises()
  expect(component.find('aside#chat-rail-panel').exists()).toBe(true)
}

describe('Chat page — Background work that arrives while the rail is closed', () => {
  it('lights the folded section\'s unseen dot for work that started while the rail was closed', async () => {
    const component = await openWide({ background: 'closed' })
    await closeRail(component)

    await changeWhileClosed(component, { running: [RESEARCH, CRAWL, DIGEST], ended: [] }, '3')
    await reopenRail(component)

    expect(count(component)).toBe('3 running')
    expect(dot(component)).toBe(true)
    expect(toggleName(component)).toContain(', new since you last looked')
  })

  it('lights it for work that ended while the rail was closed', async () => {
    const component = await openWide({ background: 'closed' })
    await closeRail(component)

    const failed = { ...CRAWL, status: 'FAILED', recordedStatus: 'FAILED', endedAt: '2026-12-05T07:40:49Z',
      elapsedMs: 97_000, outcome: 'Blocked by a captcha after 3 pages' }
    await changeWhileClosed(component, { running: [RESEARCH], ended: [failed] }, '1')
    await reopenRail(component)

    expect(count(component)).toBe('1 running · 1 just ended1 running · 1 ended')
    expect(dot(component)).toBe(true)
  })

  it('lights nothing when the rail closes and opens again with no change', async () => {
    const component = await openWide({ background: 'closed' })
    await closeRail(component)
    await reopenRail(component)

    expect(dot(component)).toBe(false)
    expect(toggleName(component)).not.toContain('new since you last looked')
  })

  it('lights nothing on an open section, whose rows show what arrived', async () => {
    const component = await openWide()
    await closeRail(component)

    await changeWhileClosed(component, { running: [RESEARCH, CRAWL, DIGEST], ended: [] }, '3')
    await reopenRail(component)

    expect(dot(component)).toBe(false)
  })

  it('lights it once: folding the section after the rail shows again starts it unlit', async () => {
    const component = await openWide({ background: 'closed' })
    await closeRail(component)
    await changeWhileClosed(component, { running: [RESEARCH, CRAWL, DIGEST], ended: [] }, '3')
    await reopenRail(component)
    expect(dot(component)).toBe(true)

    await component.get('[data-testid="chat-rail-section-background-toggle"]').trigger('click')
    await component.get('[data-testid="chat-rail-section-background-toggle"]').trigger('click')
    await closeRail(component)
    await reopenRail(component)

    expect(dot(component)).toBe(false)
  })
})

describe('Chat page — the closed rail\'s toggle counts the Background work', () => {
  async function openNarrow() {
    const component = await mountSuspended(Chat, { attachTo: document.body })
    await flushPromises()
    // A 700 px window has no room to dock the rail, so its toggle carries the badge.
    const shell = (component.findComponent(ChatShell).vm as unknown as { shell: ChatShellFrame }).shell
    shell.width.value = 700
    shell.hostHeight.value = 600
    await (component.vm as unknown as { loadConversation: (id: number) => Promise<void> }).loadConversation(CONVO)
    await flushPromises()
    await vi.waitFor(() => expect(component.find('[data-testid="chat-rail-badge"]').exists()).toBe(true), { timeout: 3000 })
    return component
  }
  const badge = (component: VueWrapper) => component.get('[data-testid="chat-rail-badge"]').text()
  const toggle = (component: VueWrapper) => component.get('#chat-rail-toggle').attributes('aria-label')

  it('names work that is all running as running', async () => {
    const component = await openNarrow()

    expect(badge(component)).toBe('2')
    expect(toggle(component)).toBe('Show activity: 2 running')
  })

  it('names work that waits or is paused as such, its sum first', async () => {
    listing = { running: [RESEARCH, { ...CRAWL, status: 'WAITING', recordedStatus: 'PENDING' },
      { ...CRAWL, id: 8, status: 'PAUSED', recordedStatus: 'PAUSED' }], ended: [] }
    const component = await openNarrow()

    expect(badge(component)).toBe('3')
    expect(toggle(component)).toBe('Show activity: 3 in the background (1 running, 1 waiting, 1 paused)')
  })

  it('renames it when a running scrape pauses, though the count holds', async () => {
    const component = await openNarrow()

    listing = { running: [RESEARCH, { ...CRAWL, status: 'PAUSED', recordedStatus: 'PAUSED' }], ended: [] }
    emitBus('conversation.background_work', { conversationId: CONVO })

    await vi.waitFor(() => expect(toggle(component)).toBe('Show activity: 2 in the background (1 running, 1 paused)'))
    expect(badge(component)).toBe('2')
  })
})
