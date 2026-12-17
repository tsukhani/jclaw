import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { nextTick } from 'vue'
import { getQuery, readBody, setResponseStatus, type H3Event } from 'h3'
import Conversations from '~/pages/conversations/index.vue'

/**
 * Pin the action-icon and row-click contract on the Conversations list:
 *
 *   - Clicking a row navigates to /chat?conversation=:id (open in chat).
 *   - Clicking the eye icon navigates to /conversations/:id (read-only detail).
 *   - The two paths don't fire together — the icon's @click stops propagation
 *     so the row-level handler doesn't also see the event.
 *
 * Vitest can't paint pixels (the icon's eye-vs-chat-bubble appearance is a
 * visual concern), but the DOM tree, click handlers, and resulting navigation
 * targets are all observable. We use mockNuxtImport — Nuxt's officially
 * supported macro for intercepting auto-imported composables — to replace
 * navigateTo with a vi.fn so each click site becomes an assertion point
 * instead of a real router push. Plain vi.stubGlobal doesn't work here:
 * Nuxt resolves `navigateTo` calls through its build-time auto-import
 * pipeline, not via globalThis lookup.
 */

const { navigateToMock } = vi.hoisted(() => ({
  navigateToMock: vi.fn().mockResolvedValue(undefined),
}))

/**
 * The page asks /api/conversations three times — pinned=false for the paginated
 * list, pinned=true and active=true for the sections above it. registerEndpoint
 * matches on path alone, so a handler that ignores the query serves every one and
 * every row renders more than once.
 */
function listHandler(rows: unknown[], pinned: unknown[] = [], running: unknown[] = []) {
  return (event: H3Event) => {
    const query = getQuery(event)
    if (query.active === 'true') return running
    return query.pinned === 'true' ? pinned : rows
  }
}

function conversationRow(overrides: Record<string, unknown> = {}) {
  return {
    id: 101,
    agentId: 1,
    agentName: 'main',
    channelType: 'web',
    peerId: 'admin',
    messageCount: 2,
    preview: 'Hi',
    starred: false,
    pinned: false,
    createdAt: '2026-04-29T10:45:22Z',
    updatedAt: '2026-04-29T10:45:59Z',
    ...overrides,
  }
}

/** Each body row's cell under the named header, in row order. */
function column(root: Element, header: string): string[] {
  const index = [...root.querySelectorAll('thead th')].findIndex(th => th.textContent?.trim() === header)
  expect(index, header).toBeGreaterThanOrEqual(0)
  return [...root.querySelectorAll('tbody tr')].map(tr => tr.querySelectorAll('td')[index]!.textContent?.trim() ?? '')
}

mockNuxtImport('navigateTo', () => navigateToMock)

beforeEach(() => {
  navigateToMock.mockClear()
})

function setupTwoConversations() {
  registerEndpoint('/api/conversations', listHandler([
    {
      id: 101,
      agentId: 1,
      agentName: 'main',
      channelType: 'web',
      peerId: 'admin',
      messageCount: 2,
      preview: 'Hi',
      createdAt: '2026-04-29T10:45:22Z',
      updatedAt: '2026-04-29T10:45:59Z',
    },
    {
      id: 102,
      agentId: 1,
      agentName: 'main',
      channelType: 'web',
      peerId: 'admin',
      messageCount: 4,
      preview: 'Hi',
      createdAt: '2026-04-29T10:45:00Z',
      updatedAt: '2026-04-29T10:45:22Z',
    },
  ]))
}

describe('Conversations page — list load failure', () => {
  it('reports a failed list load above the table instead of rendering an empty page', async () => {
    // The backend's error envelope (JCLAW-1131) is the raw body, not h3's wrapped one.
    registerEndpoint('/api/conversations', (event: H3Event) => {
      setResponseStatus(event, 500)
      return { code: 'db_down', message: 'The database is unavailable', template: null }
    })
    const component = await mountSuspended(Conversations)
    await flushPromises()

    expect(component.text()).toContain('Could not load conversations')
    expect(component.text()).toContain('The database is unavailable')
  })
})

describe('Conversations page — row + icon navigation', () => {
  it('row click navigates to /chat?conversation=:id', async () => {
    setupTwoConversations()
    const component = await mountSuspended(Conversations)
    await flushPromises()

    // The DataTable renders rows as <tr>. The first body row corresponds
    // to the first conversation in the fixture (id=101). Clicking
    // anywhere on the row body — except a stop-propagating action button
    // — fires @row-click, which after this change goes to /chat rather
    // than to the conversation detail page.
    const rows = component.findAll('tbody tr')
    expect(rows.length).toBeGreaterThanOrEqual(2)
    await rows[0]!.trigger('click')

    expect(navigateToMock).toHaveBeenCalledTimes(1)
    expect(navigateToMock).toHaveBeenCalledWith('/chat?conversation=101')
  })

  it('eye icon click navigates to /conversations/:id and stops row propagation', async () => {
    setupTwoConversations()
    const component = await mountSuspended(Conversations)
    await flushPromises()

    // Title attribute is the discrimination axis — both the eye and the
    // panel-split "Quick preview" buttons are <button> with an SVG
    // child, but only this one carries title="View details".
    const detailBtn = component.find('button[title="View details"]')
    expect(detailBtn.exists()).toBe(true)
    await detailBtn.trigger('click')

    // Exactly one navigateTo call — the icon's onClick stops propagation
    // so the row-click handler doesn't also fire and try to send us to
    // /chat. If stopPropagation regresses, this assertion catches it
    // (we'd see two calls, with the row-click one going to /chat).
    expect(navigateToMock).toHaveBeenCalledTimes(1)
    expect(navigateToMock).toHaveBeenCalledWith('/conversations/101')
  })

  it('row and icon together produce two distinct navigations across separate clicks', async () => {
    setupTwoConversations()
    const component = await mountSuspended(Conversations)
    await flushPromises()

    // Sequential clicks on different affordances should accumulate two
    // distinct navigateTo calls. Order independent. Sanity-checks that
    // the mock isn't sticky across renders and that the row-click for
    // row #2 (id=102) carries the right id.
    const rows = component.findAll('tbody tr')
    await rows[1]!.trigger('click')
    expect(navigateToMock).toHaveBeenLastCalledWith('/chat?conversation=102')

    const detailBtns = component.findAll('button[title="View details"]')
    expect(detailBtns.length).toBeGreaterThanOrEqual(2)
    await detailBtns[1]!.trigger('click')
    expect(navigateToMock).toHaveBeenLastCalledWith('/conversations/102')

    expect(navigateToMock).toHaveBeenCalledTimes(2)
  })
})

describe('Conversations page — list/pagination/filter init', () => {
  it('shows the first-run landing, not an empty table, when there are no conversations and no filters', async () => {
    registerEndpoint('/api/conversations', listHandler([]))
    const component = await mountSuspended(Conversations)
    await flushPromises()

    expect(component.get('section h2').text()).toBe('No conversations yet')
    expect(component.find('input[aria-label="Filter query"]').exists()).toBe(false)
    expect(component.find('[data-testid="conversation-list"]').exists()).toBe(false)
  })

  it('shows each row\'s own channel in the Channel column', async () => {
    registerEndpoint('/api/conversations', listHandler([
      {
        id: 301, agentId: 1, agentName: 'main', channelType: 'web', peerId: 'web-user',
        messageCount: 3, preview: 'web msg',
        createdAt: '2026-05-02T10:00:00Z', updatedAt: '2026-05-02T10:00:00Z',
      },
      {
        id: 302, agentId: 1, agentName: 'main', channelType: 'telegram', peerId: '@tg-user',
        messageCount: 5, preview: 'telegram msg',
        createdAt: '2026-05-02T10:01:00Z', updatedAt: '2026-05-02T10:01:00Z',
      },
      {
        id: 303, agentId: 1, agentName: 'main', channelType: 'slack', peerId: 'U123',
        messageCount: 2, preview: 'slack msg',
        createdAt: '2026-05-02T10:02:00Z', updatedAt: '2026-05-02T10:02:00Z',
      },
    ]))
    const component = await mountSuspended(Conversations)
    await flushPromises()
    expect(column(component.get('[data-testid="conversation-list"]').element, 'Channel')).toEqual(['web', 'telegram', 'slack'])
  })

  it('serializes preview text into the row markup', async () => {
    // The DataTable maps each conversation's preview into a cell. With
    // distinct previews we should see both verbatim in the DOM — this
    // pins the rowFormatter contract.
    registerEndpoint('/api/conversations', listHandler([
      {
        id: 401, agentId: 1, agentName: 'main', channelType: 'web', peerId: 'admin',
        messageCount: 1, preview: 'first-preview-marker',
        createdAt: '2026-05-04T10:00:00Z', updatedAt: '2026-05-04T10:00:00Z',
      },
      {
        id: 402, agentId: 1, agentName: 'main', channelType: 'web', peerId: 'admin',
        messageCount: 1, preview: 'second-preview-marker',
        createdAt: '2026-05-04T10:01:00Z', updatedAt: '2026-05-04T10:01:00Z',
      },
    ]))
    const component = await mountSuspended(Conversations)
    await flushPromises()
    const html = component.html()
    expect(html).toContain('first-preview-marker')
    expect(html).toContain('second-preview-marker')
  })
})

/**
 * Star, pin and rename are row actions with three observable halves: the
 * request the click sends, the section a row lands in, and what the page does
 * when the server refuses. Each case pins one of those.
 */
describe('Conversations page — star, pin and rename', () => {
  it('renders pinned rows in their own section and out of the paginated list', async () => {
    registerEndpoint('/api/conversations', listHandler(
      [conversationRow({ id: 102, preview: 'ordinary-row' })],
      [conversationRow({ id: 101, preview: 'pinned-row', pinned: true })],
    ))
    const component = await mountSuspended(Conversations)
    await flushPromises()

    const html = component.html()
    expect(html).toContain('Pinned')
    expect(html).toContain('1 of 10')
    // Two tables, one row each — a pinned row must never also appear below.
    expect(component.findAll('tbody tr')).toHaveLength(2)
    expect(html.match(/pinned-row/g)?.length).toBe(2) // cell text + its title attribute
  })

  it('star toggle PUTs for an unstarred row and DELETEs for a starred one', async () => {
    const methods: string[] = []
    registerEndpoint('/api/conversations', listHandler([
      conversationRow({ id: 101, starred: false }),
      conversationRow({ id: 102, starred: true }),
    ]))
    for (const id of [101, 102]) {
      registerEndpoint(`/api/conversations/${id}/star`, {
        method: 'PUT',
        handler: () => {
          methods.push(`PUT:${id}`)
          return { status: 'starred' }
        },
      })
      registerEndpoint(`/api/conversations/${id}/star`, {
        method: 'DELETE',
        handler: () => {
          methods.push(`DELETE:${id}`)
          return { status: 'unstarred' }
        },
      })
    }

    const component = await mountSuspended(Conversations)
    await flushPromises()

    const stars = component.findAll('[data-testid="star-toggle"]')
    expect(stars).toHaveLength(2)
    // aria-pressed carries the current state, so a screen reader announces the
    // toggle rather than an unlabelled button.
    expect(stars[0]!.attributes('aria-pressed')).toBe('false')
    expect(stars[1]!.attributes('aria-pressed')).toBe('true')

    await stars[0]!.trigger('click')
    await flushPromises()
    await stars[1]!.trigger('click')
    await flushPromises()

    expect(methods).toEqual(['PUT:101', 'DELETE:102'])
    // The star sits inside the row, so its handler has to stop propagation or
    // starring would also navigate to /chat.
    expect(navigateToMock).not.toHaveBeenCalled()
  })

  it('surfaces the pin cap 409 message instead of failing silently', async () => {
    registerEndpoint('/api/conversations', listHandler([conversationRow({ id: 101 })]))
    registerEndpoint('/api/conversations/101/pin', {
      method: 'PUT',
      handler: (event) => {
        event.node.res.statusCode = 409
        return { error: 'conflict', message: 'At most 10 conversations can be pinned. Unpin one first.' }
      },
    })

    const component = await mountSuspended(Conversations)
    await flushPromises()

    await component.find('[data-testid="pin-toggle"]').trigger('click')
    await flushPromises()

    expect(component.html()).toContain('At most 10 conversations can be pinned')
  })

  it('pin PUTs for an unpinned row and DELETEs for a pinned one, and the row changes section', async () => {
    const methods: string[] = []
    const pinned = new Set([102])
    const all = [conversationRow({ id: 101, preview: 'Invoices' }), conversationRow({ id: 102, preview: 'Roadmap' })]
    registerEndpoint('/api/conversations', (event: H3Event) => {
      const query = getQuery(event)
      if (query.active === 'true') return []
      const wantPinned = query.pinned === 'true'
      return all.filter(c => pinned.has(c.id) === wantPinned).map(c => ({ ...c, pinned: pinned.has(c.id) }))
    })
    for (const id of [101, 102]) {
      registerEndpoint(`/api/conversations/${id}/pin`, {
        method: 'PUT',
        handler: () => {
          methods.push(`PUT:${id}`)
          pinned.add(id)
          return { status: 'pinned' }
        },
      })
      registerEndpoint(`/api/conversations/${id}/pin`, {
        method: 'DELETE',
        handler: () => {
          methods.push(`DELETE:${id}`)
          pinned.delete(id)
          return { status: 'unpinned' }
        },
      })
    }

    const component = await mountSuspended(Conversations)
    await flushPromises()
    const titles = (testid: string) => component.findAll(`[data-testid="${testid}"] [data-testid="conversation-title"]`)
      .map(t => t.text())
    const pinToggle = (testid: string, title: string) => component.findAll(`[data-testid="${testid}"] tbody tr`)
      .find(tr => tr.find('[data-testid="conversation-title"]').text() === title)!
      .get('[data-testid="pin-toggle"]')
    expect(titles('pinned-conversations')).toEqual(['Roadmap'])
    expect(titles('conversation-list')).toEqual(['Invoices'])

    await pinToggle('conversation-list', 'Invoices').trigger('click')
    await vi.waitFor(() => expect(titles('pinned-conversations')).toEqual(['Invoices', 'Roadmap']))
    const pinnedNow = pinToggle('pinned-conversations', 'Invoices')
    expect([pinnedNow.attributes('aria-pressed'), pinnedNow.attributes('aria-label')]).toEqual(['true', 'Unpin this conversation'])

    await pinToggle('pinned-conversations', 'Roadmap').trigger('click')
    await vi.waitFor(() => expect(methods).toHaveLength(2))
    await flushPromises()

    expect(methods).toEqual(['PUT:101', 'DELETE:102'])
    await vi.waitFor(() => expect(titles('conversation-list')).toEqual(['Roadmap']))
    expect(titles('pinned-conversations')).toEqual(['Invoices'])
    const unpinnedNow = pinToggle('conversation-list', 'Roadmap')
    expect([unpinnedNow.attributes('aria-pressed'), unpinnedNow.attributes('aria-label')]).toEqual(['false', 'Pin this conversation'])
    expect(navigateToMock).not.toHaveBeenCalled()
  })

  it('rename commits the trimmed name on Enter', async () => {
    let sent: unknown = null
    registerEndpoint('/api/conversations', listHandler([conversationRow({ id: 101, preview: 'Hi' })]))
    registerEndpoint('/api/conversations/101/name', {
      method: 'PUT',
      handler: async (event) => {
        sent = await readBody(event)
        return { name: 'Invoice thread' }
      },
    })

    const component = await mountSuspended(Conversations)
    await flushPromises()

    await component.find('[data-testid="rename-button"]').trigger('click')
    await flushPromises()

    const input = component.find('[data-testid="rename-input"]')
    expect(input.exists()).toBe(true)
    const field = input.element as HTMLInputElement
    expect(field.value).toBe('Hi')
    // maxlength mirrors the column cap, so the input can't compose a name the
    // server would reject.
    expect(input.attributes('maxlength')).toBe('100')

    field.value = '  Invoice thread  '
    await input.trigger('keydown', { key: 'Enter' })
    await flushPromises()

    expect(sent).toEqual({ name: 'Invoice thread' })
  })

  it('says when a rename is refused and keeps the old name', async () => {
    registerEndpoint('/api/conversations', listHandler([conversationRow({ id: 101, preview: 'Hi' })]))
    registerEndpoint('/api/conversations/101/name', {
      method: 'PUT',
      handler: (event) => {
        setResponseStatus(event, 400)
        return { code: 'invalid_name', message: 'The name is not valid', template: null }
      },
    })

    const component = await mountSuspended(Conversations)
    await flushPromises()

    await component.find('[data-testid="rename-button"]').trigger('click')
    await flushPromises()
    const input = component.find('[data-testid="rename-input"]')
    const field = input.element as HTMLInputElement
    field.value = 'Invoice thread'
    await input.trigger('keydown', { key: 'Enter' })
    await flushPromises()

    expect(component.get('[role="status"] > span').text()).toBe('Could not rename that conversation.')
    expect(component.get('[data-testid="conversation-title"]').text()).toBe('Hi')
  })

  it('Escape leaves the rename without sending a request', async () => {
    let calls = 0
    registerEndpoint('/api/conversations', listHandler([conversationRow({ id: 101, preview: 'Hi' })]))
    registerEndpoint('/api/conversations/101/name', {
      method: 'PUT',
      handler: () => {
        calls += 1
        return { name: 'x' }
      },
    })

    const component = await mountSuspended(Conversations)
    await flushPromises()

    await component.find('[data-testid="rename-button"]').trigger('click')
    await flushPromises()
    const input = component.find('[data-testid="rename-input"]')
    const field = input.element as HTMLInputElement
    field.value = 'discarded'
    await input.trigger('keydown', { key: 'Escape' })
    // Escape unmounts the input, and removing a focused element fires blur —
    // the commit guard is what keeps that from sending the discarded draft.
    await input.trigger('blur')
    await flushPromises()

    expect(calls).toBe(0)
    expect(component.find('[data-testid="rename-input"]').exists()).toBe(false)
  })
})

/**
 * JF-1075: Messages is the stored count of every row a conversation saved, tool rounds included, which the API sends as
 * `messageCount`. The column and the side panel both show that number, never a count of the rows the page loaded.
 */
describe('Conversations page — Messages count', () => {
  afterEach(() => {
    // The side panel teleports to <body>.
    document.body.querySelectorAll('[data-slot="sheet-content"]').forEach(el => el.remove())
  })

  it('shows each conversation\'s stored count in the Messages column', async () => {
    registerEndpoint('/api/conversations', listHandler([
      conversationRow({ id: 101, preview: 'Tool-heavy chat', messageCount: 386 }),
      conversationRow({ id: 102, preview: 'Short chat', messageCount: 2 }),
    ]))
    const component = await mountSuspended(Conversations)
    await flushPromises()

    expect(column(component.get('[data-testid="conversation-list"]').element, 'Messages')).toEqual(['386', '2'])
  })

  it('shows the same stored count in the side panel, not the number of rows it loaded', async () => {
    registerEndpoint('/api/conversations', listHandler([
      conversationRow({ id: 101, preview: 'Tool-heavy chat', messageCount: 386 }),
    ]))
    registerEndpoint('/api/conversations/101/messages', () => [
      { id: 1, role: 'user', content: 'Move the archive rows.', createdAt: '2026-04-29T10:45:22Z' },
      { id: 2, role: 'assistant', content: 'Moved them.', createdAt: '2026-04-29T10:45:59Z' },
    ])
    const component = await mountSuspended(Conversations)
    await flushPromises()

    await component.find('button[title="Quick preview"]').trigger('click')
    await flushPromises()
    await nextTick()

    const panel = document.body.querySelector('[data-slot="sheet-content"]')!
    const count = [...panel.querySelectorAll('span')].find(s => s.textContent?.startsWith('Messages:'))
    expect(count?.textContent).toBe('Messages: 386')
  })
})
