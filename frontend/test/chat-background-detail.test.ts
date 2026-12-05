import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount, type VueWrapper } from '@vue/test-utils'
import { setResponseStatus } from 'h3'
import ChatBackgroundDetail from '~/components/chat/background/ChatBackgroundDetail.vue'
import type { BackgroundItem, BackgroundRow } from '~/composables/useChatBackgroundWork'
import { hook, research } from './background-work-fixtures'
import { serveConversation } from './conversation-endpoint'

/**
 * A Background row's expansion (JF-207, M1-57): a subagent run's latest transcript lines, read from its child
 * conversation, or a coding run's latest steps, read from its replay and then from codingrun.step events.
 */

const bus = vi.hoisted(() => ({ handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }> }))
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => ({
    on: () => {},
    off: () => {},
    onEvent: (type: string, handler: (data: unknown, type: string) => void) => bus.handlers.push({ type, handler }),
    onOpen: () => {},
  }),
}))

enableAutoUnmount(afterEach)

beforeEach(() => {
  bus.handlers.length = 0
})

const asRow = (item: BackgroundItem): BackgroundRow => ({ ...item, key: `${item.kind}#${item.id}` })

async function mountDetail(item: BackgroundItem) {
  const row = asRow(item)
  const wrapper = await mountSuspended(ChatBackgroundDetail, { props: { row, id: `chat-background-detail-${row.kind}-${row.id}` } })
  return wrapper
}

const lines = (w: VueWrapper) => w.findAll('ol > li').map(li => li.findAll('span').map(s => s.text()))
const note = (w: VueWrapper) => w.find('[data-testid="chat-background-detail-note"]')

// The transcript cache lives for the page, so each test reads its own child conversation.
describe('ChatBackgroundDetail — a subagent run\'s transcript', () => {
  it('shows the task, each tool call with its argument and the first line of each reply, and opens the full run', async () => {
    serveConversation(9101, [
      { id: 1, role: 'user', content: 'Find the outage window\nand say why', createdAt: '2026-12-05T07:39:12Z' },
      { id: 2, role: 'assistant', content: 'Two windows match.\nDetails follow.', createdAt: '2026-12-05T07:39:30Z',
        toolCalls: [{ id: 'c1', name: 'web_search', icon: 'search', arguments: '{"query":"outage 2026-12-04"}' }] },
      { id: 3, role: 'system', content: 'announce', messageKind: 'subagent_announce', createdAt: '2026-12-05T07:39:40Z' },
    ])
    const w = await mountDetail({ ...research, childConversationId: 9101 })

    await vi.waitFor(() => expect(lines(w)).toEqual([
      ['Task', 'Find the outage window'],
      ['web_search', 'outage 2026-12-04'],
      ['Reply', 'Two windows match.'],
    ]))
    expect(w.find('ol').attributes('aria-label')).toBe('Latest transcript lines of research')
    expect(w.find('#chat-background-detail-SUBAGENT-41').exists()).toBe(true)
    const open = w.find('[data-testid="chat-background-open-run"]')
    expect(open.text()).toBe('Open full run')
    expect(open.attributes('href')).toBe('/chat?conversation=9101')
  })

  it('says so while the transcript has no lines yet', async () => {
    serveConversation(9102, [])
    const w = await mountDetail({ ...research, childConversationId: 9102 })

    await vi.waitFor(() => expect(note(w).text()).toBe('No lines yet.'))
  })

  it('says it couldn\'t load the transcript when the read fails', async () => {
    registerEndpoint('/api/conversations/9103/messages', (event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal', message: 'boom' }
    })
    const w = await mountDetail({ ...research, childConversationId: 9103 })

    await vi.waitFor(() => expect(note(w).text()).toBe('Couldn\'t load the transcript.'))
  })
})

describe('ChatBackgroundDetail — a coding run\'s steps', () => {
  it('shows each step\'s tool or kind with the first line of its text, then each live step as it arrives', async () => {
    registerEndpoint('/api/subagent-runs/418/steps', () => [
      { seq: 1, kind: 'tool_call', tool: 'Bash', text: 'ls -la certs\n(listing)' },
      { seq: 2, kind: 'token', text: 'The hook runs before the reload.' },
    ])
    const w = await mountDetail(hook)
    await vi.waitFor(() => expect(lines(w)).toEqual([
      ['Bash', 'ls -la certs'],
      ['Message', 'The hook runs before the reload.'],
    ]))

    for (const { type, handler } of bus.handlers) {
      if (type === 'codingrun.*') handler({ runId: 418, seq: 3, kind: 'diff', diff: '--- a/renew.sh\n+++ b/renew.sh' }, 'codingrun.step')
      if (type === 'codingrun.*') handler({ runId: 999, seq: 4, kind: 'text', text: 'another run' }, 'codingrun.step')
    }
    await vi.waitFor(() => expect(lines(w)).toHaveLength(3))

    expect(lines(w)[2]).toEqual(['Diff', '--- a/renew.sh'])
    expect(w.find('ol').attributes('aria-label')).toBe('Latest steps of Fix the cert-renewal hook')
    expect(w.find('[data-testid="chat-background-open-run"]').attributes('href')).toBe('/chat?conversation=604')
  })

  it('says so while the run has no steps yet', async () => {
    registerEndpoint('/api/subagent-runs/418/steps', () => [])
    const w = await mountDetail(hook)

    await vi.waitFor(() => expect(note(w).text()).toBe('No steps yet.'))
  })

  it('says it couldn\'t load the steps when the replay fails', async () => {
    registerEndpoint('/api/subagent-runs/418/steps', (event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal', message: 'boom' }
    })
    const w = await mountDetail(hook)

    await vi.waitFor(() => expect(note(w).text()).toBe('Couldn\'t load the steps.'))
  })
})
