import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount, flushPromises, type VueWrapper } from '@vue/test-utils'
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

const asRow = (item: BackgroundItem): BackgroundRow => ({ ...item, address: null, key: `${item.kind}#${item.id}` })

async function mountDetail(item: BackgroundItem) {
  const row = asRow(item)
  const wrapper = await mountSuspended(ChatBackgroundDetail, { props: { row, id: `chat-background-detail-${row.kind}-${row.id}` }, attachTo: document.body })
  return wrapper
}

const lines = (w: VueWrapper) => w.findAll('ol > li').map(li => li.findAll('span').map(s => s.text()))
const note = (w: VueWrapper) => w.find('[data-testid="chat-background-detail-note"]')

// The transcript cache lives for the page, so each test reads its own child conversation.
describe('ChatBackgroundDetail — a subagent run\'s transcript', () => {
  it('shows each tool call with its argument and the first line of each reply, never the task it was given, and opens the full run', async () => {
    serveConversation(9101, [
      { id: 1, role: 'user', content: 'Find the outage window\nand say why', createdAt: '2026-12-05T07:39:12Z' },
      { id: 2, role: 'assistant', content: 'Two windows match.\nDetails follow.', createdAt: '2026-12-05T07:39:30Z',
        toolCalls: [
          { id: 'c1', name: 'web_search', icon: 'search', arguments: '{"query":"outage 2026-12-04"}' },
          { id: 'c2', name: 'jclaw_api', icon: 'wrench', arguments: '{"method":"GET","path":"/api/logs?channel=telegram"}' },
        ] },
      { id: 3, role: 'system', content: 'announce', messageKind: 'subagent_announce', createdAt: '2026-12-05T07:39:40Z' },
    ])
    const w = await mountDetail({ ...research, childConversationId: 9101 })

    await vi.waitFor(() => expect(lines(w)).toEqual([
      ['web_search', 'outage 2026-12-04'],
      ['jclaw_api', 'GET /api/logs?channel=telegram'],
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

  it('reads the transcript again on Retry once its read failed, and drops Retry once it loads', async () => {
    let fail = true
    registerEndpoint('/api/conversations/9104/messages', (event) => {
      if (fail) {
        setResponseStatus(event, 500)
        return { type: 'error', code: 'internal', message: 'boom' }
      }
      return [{ id: 1, role: 'assistant', content: 'Found it.', createdAt: '2026-12-05T07:39:30Z' }]
    })
    const w = await mountDetail({ ...research, childConversationId: 9104 })
    await vi.waitFor(() => expect(note(w).text()).toBe('Couldn\'t load the transcript.'))
    const retry = w.find('[data-testid="chat-background-detail-retry"]')
    expect(retry.attributes('aria-label')).toBe('Retry loading the transcript of research')

    fail = false
    ;(retry.element as HTMLButtonElement).focus()
    await retry.trigger('click')

    await vi.waitFor(() => expect(lines(w)).toEqual([['Reply', 'Found it.']]))
    expect(w.find('[data-testid="chat-background-detail-retry"]').exists()).toBe(false)
    // The Retry that held focus is gone, so focus moves on to the box's next control rather than the page.
    expect(document.activeElement).toBe(w.find('[data-testid="chat-background-open-run"]').element)
  })

  it('keeps its lines and offers no Retry when a read the bus asked for fails, and reads again on the next', async () => {
    const rows = [{ id: 1, role: 'assistant', content: 'Searching.', createdAt: '2026-12-05T07:39:30Z' }]
    let fail = false
    let failures = 0
    registerEndpoint('/api/conversations/9106/messages', async (event) => {
      if (fail) {
        failures++
        setResponseStatus(event, 500)
        return { type: 'error', code: 'internal', message: 'boom' }
      }
      const { getQuery } = await import('h3')
      const after = Number(getQuery(event).after ?? -1)
      return rows.filter(r => r.id > after)
    })
    const w = await mountDetail({ ...research, childConversationId: 9106 })
    await vi.waitFor(() => expect(lines(w)).toEqual([['Reply', 'Searching.']]))
    const rowsSaved = () => {
      for (const { type, handler } of bus.handlers) {
        if (type === 'subagentrun.rows') handler({ runId: 41, childConversationId: 9106 }, type)
      }
    }

    fail = true
    rows.push({ id: 2, role: 'assistant', content: 'Found it.', createdAt: '2026-12-05T07:39:40Z' })
    rowsSaved()
    // $fetch tries a GET that answers 500 once more before it throws.
    await vi.waitFor(() => expect(failures).toBe(2))
    await flushPromises()
    expect(lines(w)).toEqual([['Reply', 'Searching.']])
    expect(w.find('[data-testid="chat-background-detail-retry"]').exists()).toBe(false)
    expect(note(w).exists()).toBe(false)

    fail = false
    rowsSaved()
    await vi.waitFor(() => expect(lines(w)).toEqual([['Reply', 'Searching.'], ['Reply', 'Found it.']]))
    expect(w.find('[data-testid="chat-background-detail-retry"]').exists()).toBe(false)
  })

  it('shows only the latest 50 lines of a longer transcript', async () => {
    serveConversation(9105, Array.from({ length: 51 }, (_, i) => (
      { id: i + 1, role: 'assistant', content: `Reply ${i + 1}`, createdAt: '2026-12-05T07:39:30Z' })))
    const w = await mountDetail({ ...research, childConversationId: 9105 })

    await vi.waitFor(() => expect(lines(w)).toHaveLength(50))
    expect(lines(w)[0]).toEqual(['Reply', 'Reply 2'])
    expect(lines(w)[49]).toEqual(['Reply', 'Reply 51'])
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

  it('puts a tool step\'s leading word in the label column and keeps only an unfinished call\'s status, as M1-57 shows', async () => {
    registerEndpoint('/api/subagent-runs/418/steps', () => [
      { seq: 1, kind: 'tool_call', text: 'Read bin/hooks/reload-nginx.sh (completed)' },
      { seq: 2, kind: 'tool_call', text: 'Bash bats test/hooks/reload-nginx.bats (in_progress)' },
      { seq: 3, kind: 'tool_call', text: 'Write probe.txt: /work/probe.txt (failed)' },
      { seq: 4, kind: 'tool_call', text: 'cat notes (draft).md (pending)' },
      { seq: 5, kind: 'tool_call', text: 'ls (completed)' },
      { seq: 6, kind: 'tool_call', text: '`grep -c webhook access.log` (completed)' },
      { seq: 7, kind: 'tool_call', text: 'Investigated the hook (completed)' },
      { seq: 8, kind: 'tool_call', text: 'Investigating the hook (completed)' },
      { seq: 9, kind: 'step', text: 'Opened folder /Users/admin/coding/jclaw-ops (completed)' },
    ])
    const w = await mountDetail(hook)

    await vi.waitFor(() => expect(lines(w)).toEqual([
      ['Read', 'bin/hooks/reload-nginx.sh'],
      ['Bash', 'bats test/hooks/reload-nginx.bats (in progress)'],
      ['Write', 'probe.txt: /work/probe.txt (failed)'],
      ['cat', 'notes (draft).md (pending)'],
      ['Tool', 'ls'],
      ['Tool', '`grep -c webhook access.log`'],
      // A leading word of up to 12 characters takes the column; a longer one would squeeze the text it labels.
      ['Investigated', 'the hook'],
      ['Tool', 'Investigating the hook'],
      ['Step', 'Opened folder /Users/admin/coding/jclaw-ops (completed)'],
    ]))
  })

  // jsdom lays nothing out: every element measures as the review's browser measured the box with 14 steps.
  it('names a box that overflows once, as a region, and leaves the list inside it unnamed', async () => {
    const saved = (['scrollHeight', 'clientHeight'] as const).map(key => [key, Object.getOwnPropertyDescriptor(HTMLElement.prototype, key)] as const)
    Object.defineProperty(HTMLElement.prototype, 'scrollHeight', { configurable: true, get: () => 288 })
    Object.defineProperty(HTMLElement.prototype, 'clientHeight', { configurable: true, get: () => 112 })
    try {
      registerEndpoint('/api/subagent-runs/418/steps', () => Array.from({ length: 14 }, (_, i) => (
        { seq: i + 1, kind: 'token', text: `Step ${i + 1}` })))
      const w = await mountDetail(hook)
      await vi.waitFor(() => expect(lines(w)).toHaveLength(14))

      const box = w.find('ol').element.parentElement!
      expect([box.getAttribute('role'), box.getAttribute('aria-label'), box.getAttribute('tabindex')])
        .toEqual(['region', 'Latest steps of Fix the cert-renewal hook', '0'])
      expect(w.find('ol').attributes('aria-label')).toBeUndefined()
    }
    finally {
      for (const [key, before] of saved) {
        if (before) Object.defineProperty(HTMLElement.prototype, key, before)
        else Reflect.deleteProperty(HTMLElement.prototype, key)
      }
    }
  })

  it('shows every step up to 50, and from the 51st only the latest 50', async () => {
    registerEndpoint('/api/subagent-runs/418/steps', () => Array.from({ length: 50 }, (_, i) => (
      { seq: i + 1, kind: 'token', text: `Step ${i + 1}` })))
    const w = await mountDetail(hook)
    await vi.waitFor(() => expect(lines(w)).toHaveLength(50))
    expect(lines(w)[0]).toEqual(['Message', 'Step 1'])

    for (const { type, handler } of bus.handlers) {
      if (type === 'codingrun.*') handler({ runId: 418, seq: 51, kind: 'token', text: 'Step 51' }, 'codingrun.step')
    }
    await vi.waitFor(() => expect(lines(w)[49]).toEqual(['Message', 'Step 51']))

    expect(lines(w)).toHaveLength(50)
    expect(lines(w)[0]).toEqual(['Message', 'Step 2'])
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
