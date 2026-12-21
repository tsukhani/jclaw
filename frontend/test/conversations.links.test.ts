import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import { getQuery, setResponseStatus, type H3Event } from 'h3'
import Conversations from '~/pages/conversations/index.vue'
import ConversationDetail from '~/pages/conversations/[id].vue'

/**
 * Conversation links (JF-1032), driven as the operator uses them: linking and unlinking from the details page, the
 * implicit side link drawn without a remove control, and the Conversations page's List / Linked groups toggle, which
 * lives in the URL and shows the groups above a paged Not linked list, both narrowed by the page's filters.
 */

function convo(id: number, preview: string, over: Record<string, unknown> = {}) {
  return {
    id,
    agentId: 1,
    agentName: 'main',
    channelType: 'web',
    peerId: 'admin',
    messageCount: 2,
    preview,
    parentConversationId: null,
    createdAt: '2026-12-01T10:00:00Z',
    updatedAt: '2026-12-01T10:05:00Z',
    ...over,
  }
}

function link(id: number, name: string, implicit = false) {
  return { id, name, agentName: 'main', channel: 'web', lastActivity: '2026-12-01T10:05:00Z', implicit }
}

type Reply = (event: H3Event) => unknown

let detail: Record<string, unknown> = {}
let listQueries: Record<string, unknown>[] = []
let groupQueries: Record<string, unknown>[] = []
let notLinked: unknown[] = []
let groups: unknown[] = []
let searchResults: unknown[] = []
let linkCalls: string[] = []
let linkReply: Reply = () => ({ links: [] })
let groupsReply: Reply = () => groups

registerEndpoint('/api/agents', () => [
  { id: 1, name: 'main', enabled: true, isMain: true, modelProvider: 'openrouter', modelId: 'gpt-4.1' },
])
registerEndpoint('/api/config', () => ({ entries: [] }))
registerEndpoint('/api/conversations', {
  method: 'GET',
  handler: (event: H3Event) => {
    const query = { ...getQuery(event) }
    // The details page's picker searches by name; the list pages through the rest.
    if (query.name && !query.offset) return searchResults
    listQueries.push(query)
    if (query.pinned === 'true' || query.active === 'true') return []
    const rows = query.linked === 'false' ? notLinked : [...notLinked, ...groups.flatMap(g => (g as { conversations: unknown[] }).conversations)]
    event.node.res.setHeader('x-total-count', String(rows.length))
    return rows
  },
})
registerEndpoint('/api/conversations/groups', (event: H3Event) => {
  groupQueries.push({ ...getQuery(event) })
  return groupsReply(event)
})
registerEndpoint('/api/conversations/7', () => detail)
registerEndpoint('/api/conversations/7/messages', () => [])
registerEndpoint('/api/conversations/7/compactions', () => [])
registerEndpoint('/api/conversations/7/btw/usage', () => [])
for (const other of [9, 12]) {
  for (const method of ['PUT', 'DELETE'] as const) {
    registerEndpoint(`/api/conversations/7/links/${other}`, {
      method,
      handler: (event: H3Event) => {
        linkCalls.push(`${method} ${other}`)
        return linkReply(event)
      },
    })
  }
}

beforeEach(() => {
  clearNuxtData()
  localStorage.clear()
  detail = convo(7, 'Launch plan', { links: [link(9, 'Launch retro')] })
  listQueries = []
  groupQueries = []
  notLinked = [convo(30, 'Lone chat')]
  groups = [
    { label: 'Launch plan', size: 2, lastActivity: '2026-12-01T10:05:00Z',
      conversations: [convo(7, 'Launch plan'), convo(9, 'Launch retro')] },
    { label: 'Invoices', size: 3, lastActivity: '2026-11-30T10:05:00Z',
      conversations: [convo(20, 'Invoices'), convo(21, 'Invoice follow-up'), convo(22, 'Refund')] },
  ]
  searchResults = []
  linkCalls = []
  linkReply = () => ({ links: [] })
  groupsReply = () => groups
})

afterEach(() => {
  document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
})

type Mounted = Awaited<ReturnType<typeof mountSuspended>>

function linkedNames(c: Mounted): string[] {
  return c.findAll('[data-testid="conversation-link"] a').map((a: DOMWrapper<Element>) => a.text())
}

async function mountDetail(): Promise<Mounted> {
  const c = await mountSuspended(ConversationDetail, { route: '/conversations/7' })
  await flushPromises()
  return c
}

async function mountList(route = '/conversations'): Promise<Mounted> {
  const c = await mountSuspended(Conversations, { route })
  await flushPromises()
  return c
}

function rowNames(scope: Pick<Mounted, 'findAll'>): string[] {
  return scope.findAll('tbody tr').map((row: DOMWrapper<Element>) => row.find('span.text-fg-primary.truncate').text())
}

describe('Conversation details — links', () => {
  it('lists the conversation\'s links, each opening its own details page', async () => {
    const c = await mountDetail()

    expect(linkedNames(c)).toEqual(['Launch retro'])
    expect(c.find('[data-testid="conversation-link"] a').attributes('href')).toBe('/conversations/9')
  })

  it('searches by name, offers the matches other than itself and the ones already linked, and links the one picked',
    async () => {
      searchResults = [convo(7, 'Launch plan'), convo(9, 'Launch retro'), convo(12, 'Launch budget')]
      linkReply = () => ({ links: [link(12, 'Launch budget'), link(9, 'Launch retro')] })
      const c = await mountDetail()

      await c.find('input[aria-label="Find a conversation to link"]').setValue('launch')
      await vi.waitFor(() => expect(c.findAll('[aria-label="Conversations to link"] button')
        .map((b: DOMWrapper<Element>) => b.attributes('aria-label'))).toEqual(['Link Launch budget']))

      await c.find('button[aria-label="Link Launch budget"]').trigger('click')

      await vi.waitFor(() => expect(linkedNames(c)).toEqual(['Launch budget', 'Launch retro']))
      expect(linkCalls).toEqual(['PUT 12'])
      expect((c.find('input[aria-label="Find a conversation to link"]').element as HTMLInputElement).value).toBe('')
      expect(c.find('[aria-label="Conversations to link"]').exists()).toBe(false)
    })

  it('unlinks with the ×, showing the links the server answered', async () => {
    const c = await mountDetail()

    await c.find('button[aria-label="Unlink Launch retro"]').trigger('click')

    await vi.waitFor(() => expect(linkedNames(c)).toEqual([]))
    expect(linkCalls).toEqual(['DELETE 9'])
    expect(c.text()).toContain('None yet.')
  })

  it('marks a side link and draws it without a remove control', async () => {
    detail = convo(7, 'Launch plan', { links: [link(9, 'Launch retro'), link(12, 'Quick question', true)] })
    const c = await mountDetail()

    const rows = c.findAll('[data-testid="conversation-link"]')
    expect(rows.map((r: DOMWrapper<Element>) => r.find('[data-testid="implicit-link"]').exists())).toEqual([false, true])
    expect(rows.map((r: DOMWrapper<Element>) => r.find('button').exists())).toEqual([true, false])
  })

  it('shows the server\'s reason when a link is refused, and keeps the links shown', async () => {
    searchResults = [convo(12, 'Launch budget')]
    linkReply = (event) => {
      setResponseStatus(event, 400)
      return { code: 'invalid_request', message: 'Only the conversations the Conversations page lists link, not a subagent\'s.', template: null }
    }
    const c = await mountDetail()
    await c.find('input[aria-label="Find a conversation to link"]').setValue('budget')
    await vi.waitFor(() => expect(c.find('button[aria-label="Link Launch budget"]').exists()).toBe(true))

    await c.find('button[aria-label="Link Launch budget"]').trigger('click')

    await vi.waitFor(() => expect(c.find('[role="alert"]').exists()).toBe(true))
    expect(c.find('[role="alert"]').text()).toBe('Only the conversations the Conversations page lists link, not a subagent\'s.')
    expect(linkedNames(c)).toEqual(['Launch retro'])
  })

  it('offers no links on a subagent\'s conversation, which takes none', async () => {
    detail = convo(7, 'Child run', { parentConversationId: 3, links: [] })
    const c = await mountDetail()

    expect(c.find('[aria-labelledby="linked-conversations-heading"]').exists()).toBe(false)
  })
})

describe('Conversations — the List / Linked groups toggle', () => {
  it('writes ?view=groups when Linked groups is picked, and drops it again for List', async () => {
    const c = await mountList()
    const router = useRouter()
    expect(c.find('[aria-label="List view"]').attributes('aria-selected')).toBe('true')

    await c.find('[aria-label="Linked groups view"]').trigger('click')
    await vi.waitFor(() => expect(router.currentRoute.value.query.view).toBe('groups'))
    expect(c.find('[aria-label="Linked groups view"]').attributes('aria-selected')).toBe('true')
    await vi.waitFor(() => expect(c.findAll('[data-testid="conversation-group"]')).toHaveLength(2))

    await c.find('[aria-label="List view"]').trigger('click')
    await vi.waitFor(() => expect(router.currentRoute.value.query.view).toBeUndefined())
    await vi.waitFor(() => expect(c.findAll('[data-testid="conversation-group"]')).toHaveLength(0))
  })

  it('opens on the groups when the URL says ?view=groups', async () => {
    const c = await mountList('/conversations?view=groups')

    expect(c.find('[aria-label="Linked groups view"]').attributes('aria-selected')).toBe('true')
    expect(c.findAll('[data-testid="group-label"]').map((l: DOMWrapper<Element>) => l.text())).toEqual(['Launch plan', 'Invoices'])
  })

  it('asks for no groups in the list view', async () => {
    await mountList()

    expect(groupQueries).toEqual([])
    expect(listQueries.map(q => `${q.pinned}/${q.active}`).sort()).toEqual(['false/false', 'true/false', 'undefined/true'])
  })
})

describe('Conversations — the Linked groups view', () => {
  it('renders each group with its label, its count and its members in the list\'s columns, then Not linked', async () => {
    const c = await mountList('/conversations?view=groups')

    const sections = c.findAll('[data-testid="conversation-group"]')
    expect(sections.map((s: DOMWrapper<Element>) => s.find('[data-testid="group-size"]').text()))
      .toEqual(['2 conversations', '3 conversations'])
    expect(rowNames(sections[0]!)).toEqual(['Launch plan', 'Launch retro'])
    expect(rowNames(sections[1]!)).toEqual(['Invoices', 'Invoice follow-up', 'Refund'])
    expect(c.text()).toContain('Not linked')
    expect(rowNames(c.find('[data-testid="conversation-list"]'))).toEqual(['Lone chat'])
  })

  it('pages the Not linked rows from linked=false, pinned ones included, and asks for no pinned section', async () => {
    await mountList('/conversations?view=groups')

    // The other read is Not linked's running rows, which the page counts waiting rows in and does not draw (JF-715).
    expect(listQueries.map(q => `${q.linked}/${q.pinned}/${q.active}/${q.offset}`).sort())
      .toEqual(['false/undefined/true/undefined', 'false/undefined/undefined/0'])
  })

  it('collapses a group from its header and opens it again', async () => {
    const c = await mountList('/conversations?view=groups')
    const header = () => c.findAll('[data-testid="conversation-group"] h2 button')[0]!

    await header().trigger('click')
    expect(header().attributes('aria-expanded')).toBe('false')
    expect(rowNames(c.findAll('[data-testid="conversation-group"]')[0]!)).toEqual([])

    await header().trigger('click')
    expect(header().attributes('aria-expanded')).toBe('true')
    expect(rowNames(c.findAll('[data-testid="conversation-group"]')[0]!)).toEqual(['Launch plan', 'Launch retro'])
  })

  it('passes the page\'s filters to the groups and to Not linked alike', async () => {
    const c = await mountList('/conversations?view=groups')
    listQueries = []
    groupQueries = []

    const input = c.find('input[aria-label="Filter query"]')
    await input.setValue('tag:launch channel:web')
    await input.trigger('keydown', { key: 'Enter' })
    await flushPromises()

    expect(groupQueries.map(q => [q.tag, q.channel])).toEqual([['launch', 'web']])
    expect(listQueries.map(q => [q.tag, q.channel, q.linked, q.active]).sort())
      .toEqual([['launch', 'web', 'false', undefined], ['launch', 'web', 'false', 'true']])
  })

  it('offers no Delete all, whose count would be the Not linked rows alone', async () => {
    const c = await mountList('/conversations?view=groups')

    expect(c.findAll('button').some((b: DOMWrapper<Element>) => b.text().startsWith('Delete all'))).toBe(false)
  })

  it('keeps the page, not the first-run landing, when every conversation is linked', async () => {
    notLinked = []
    const c = await mountList('/conversations?view=groups')

    expect(c.text()).not.toContain('No conversations yet')
    expect(c.findAll('[data-testid="conversation-group"]')).toHaveLength(2)
  })

  it('shows the server\'s error when the groups cannot be loaded', async () => {
    groupsReply = (event) => {
      setResponseStatus(event, 500)
      return { code: 'internal_error', message: 'Database unavailable', template: null }
    }
    const c = await mountList('/conversations?view=groups')

    expect(c.text()).toContain('Could not load the linked groups')
    expect(c.text()).toContain('Database unavailable')
    expect(c.find('[data-testid="no-groups"]').exists()).toBe(false)
  })

  it('says when nothing is linked yet', async () => {
    groups = []
    const c = await mountList('/conversations?view=groups')

    expect(c.find('[data-testid="no-groups"]').text())
      .toBe('No conversations are linked yet. Link them from a conversation\'s details page.')
  })
})
