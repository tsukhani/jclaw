import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, mockNuxtImport, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { clearNuxtData } from '#app'
import { getQuery, readBody, setResponseStatus, type H3Event } from 'h3'
import Conversations from '~/pages/conversations/index.vue'
import ConversationDetail from '~/pages/conversations/[id].vue'
import ConfirmDialog from '~/components/ConfirmDialog.vue'

/**
 * Conversation tags on the Conversations list and the details page (JF-1031), driven as the operator uses them:
 * chips under the name, the editor's adds and removes and the server's refusal, suggestions for a typed prefix,
 * and the `tag` filter in the list, the delete-all scope and a saved view.
 */

const { navigateToMock } = vi.hoisted(() => ({ navigateToMock: vi.fn().mockResolvedValue(undefined) }))
mockNuxtImport('navigateTo', () => navigateToMock)
mockNuxtImport('useRoute', () => () => ({
  params: { id: '101' }, query: {}, path: '/conversations/101', fullPath: '/conversations/101',
  hash: '', name: 'conversations-id', meta: {}, matched: [],
}))

const Harness = defineComponent({
  setup: () => () => h('div', [h(Conversations), h(ConfirmDialog)]),
})

function convo(over: Record<string, unknown> = {}) {
  return {
    id: 101,
    agentId: 1,
    agentName: 'main',
    channelType: 'web',
    peerId: 'admin',
    messageCount: 2,
    preview: 'Launch plan',
    parentConversationId: null,
    createdAt: '2026-12-01T10:00:00Z',
    updatedAt: '2026-12-01T10:05:00Z',
    ...over,
  }
}

type Reply = (body: { tags: string[] }, event: H3Event) => unknown

let listRows: unknown[] = []
let detail: Record<string, unknown> = convo()
let tagsInUse: unknown[] = []
let capturedQueries: Record<string, unknown>[] = []
/** The server's own copy of conversation 101's tags, which an agent can change behind the page's back. */
let serverTags: string[] = []
let tagRequests: { method: string, tags: string[] }[] = []
let refusal: Reply | null = null
let deleteBody: Record<string, unknown> | null = null

registerEndpoint('/api/agents', () => [
  { id: 1, name: 'main', enabled: true, isMain: true, modelProvider: 'openrouter', modelId: 'gpt-4.1' },
])
registerEndpoint('/api/conversations', {
  method: 'GET',
  handler: (event: H3Event) => {
    const query = { ...getQuery(event) }
    capturedQueries.push(query)
    if (query.pinned === 'true' || query.active === 'true') return []
    event.node.res.setHeader('x-total-count', String(listRows.length))
    return listRows
  },
})
registerEndpoint('/api/conversations', {
  method: 'DELETE',
  handler: async (event: H3Event) => {
    deleteBody = await readBody(event) as Record<string, unknown>
    return { deleted: 1 }
  },
})
registerEndpoint('/api/conversations/tags', () => tagsInUse)
for (const method of ['PUT', 'POST', 'DELETE'] as const) {
  registerEndpoint('/api/conversations/101/tags', {
    method,
    handler: async (event: H3Event) => {
      const body = await readBody(event) as { tags: string[] }
      tagRequests.push({ method, tags: body.tags })
      if (refusal) return refusal(body, event)
      if (method === 'PUT') serverTags = [...body.tags]
      else if (method === 'POST') serverTags = [...new Set([...serverTags, ...body.tags])]
      else serverTags = serverTags.filter(t => !body.tags.includes(t))
      return { tags: [...serverTags].sort() }
    },
  })
}
registerEndpoint('/api/conversations/101', () => detail)
registerEndpoint('/api/conversations/101/messages', () => [])
registerEndpoint('/api/conversations/101/compactions', () => [])
registerEndpoint('/api/conversations/101/btw/usage', () => [])
registerEndpoint('/api/config', () => ({ entries: [] }))

/** The server's 400: its message names the rule broken. */
function refuse(message: string): Reply {
  return (_body, event) => {
    setResponseStatus(event, 400)
    return { code: 'invalid_request', message, template: null }
  }
}

beforeEach(() => {
  clearNuxtData()
  localStorage.clear()
  navigateToMock.mockClear()
  listRows = [convo({ tags: ['launch'] })]
  detail = convo({ tags: ['launch'] })
  tagsInUse = []
  capturedQueries = []
  serverTags = ['launch']
  tagRequests = []
  refusal = null
  deleteBody = null
})

afterEach(() => {
  document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
})

type Mounted = Awaited<ReturnType<typeof mountSuspended>>

/** Each chip's tag: plain text while editing, a filter button on a list row otherwise. */
function chips(scope: Pick<Mounted, 'findAll'>): string[] {
  return scope.findAll('[data-testid="tag-chip"] > :first-child').map((chip: DOMWrapper<Element>) => chip.text())
}

function tagInput(c: Mounted) {
  return c.find('input[aria-label="Add a tag"]')
}

async function type(c: Mounted, text: string, key: string) {
  await tagInput(c).setValue(text)
  await tagInput(c).trigger('keydown', { key })
}

/** A mocked request answers a few macrotasks after it is sent, so an assertion that nothing was sent waits them out. */
async function settle() {
  for (let i = 0; i < 5; i++) {
    await new Promise(resolve => setTimeout(resolve, 0))
    await flushPromises()
  }
}

async function mountListEditing(): Promise<Mounted> {
  const c = await mountSuspended(Conversations)
  await flushPromises()
  await c.find('[data-testid="tags-button"]').trigger('click')
  await flushPromises()
  return c
}

async function commitFilter(c: Mounted, query: string) {
  const input = c.find('input[aria-label="Filter query"]')
  await input.setValue(query)
  await input.trigger('keydown', { key: 'Enter' })
  await flushPromises()
}

function listQueries(): Record<string, unknown>[] {
  return capturedQueries.filter(q => q.pinned !== 'true' && q.active !== 'true')
}

describe('Conversations list — tag chips', () => {
  it('shows each row\'s tags as chips under its name, with no editor until asked, and none on an untagged row', async () => {
    listRows = [convo({ tags: ['launch', 'q3'] }), convo({ id: 102, preview: 'Other', tags: [] })]
    const c = await mountSuspended(Conversations)
    await flushPromises()

    const rows = c.findAll('tbody tr')
    expect(chips(rows[0]!)).toEqual(['launch', 'q3'])
    expect(chips(rows[1]!)).toEqual([])
    expect(c.find('button[aria-label^="Remove tag"]').exists()).toBe(false)
    expect(tagInput(c).exists()).toBe(false)
  })

  it('opens the row\'s editor from its Tags button without opening the conversation, and closes it on a second press', async () => {
    const c = await mountListEditing()

    expect(tagInput(c).exists()).toBe(true)
    expect(c.find('[data-testid="tags-button"]').attributes('aria-pressed')).toBe('true')
    await tagInput(c).trigger('click')
    expect(navigateToMock).not.toHaveBeenCalled()

    await c.find('[data-testid="tags-button"]').trigger('click')
    expect(tagInput(c).exists()).toBe(false)
  })
})

describe('Conversations list — editing a row\'s tags', () => {
  it('adds a typed tag on Enter, sending only that tag, and shows the tags the server stored', async () => {
    const c = await mountListEditing()

    await type(c, 'Beta', 'Enter')

    await vi.waitFor(() => expect(chips(c)).toEqual(['beta', 'launch']))
    expect(tagRequests).toEqual([{ method: 'POST', tags: ['beta'] }])
    expect((tagInput(c).element as HTMLInputElement).value).toBe('')
  })

  it('adds on a comma as on Enter, and a pasted list of several as one add', async () => {
    const c = await mountListEditing()

    await type(c, 'beta', ',')
    await vi.waitFor(() => expect(chips(c)).toEqual(['beta', 'launch']))
    await type(c, ' Q3   Launch, retro ,', 'Enter')

    await vi.waitFor(() => expect(chips(c)).toEqual(['beta', 'launch', 'q3 launch', 'retro']))
    expect(tagRequests).toEqual([{ method: 'POST', tags: ['beta'] }, { method: 'POST', tags: ['q3 launch', 'retro'] }])
  })

  it('sends nothing for a tag the row already carries, in any case or spacing, and clears the input', async () => {
    const c = await mountListEditing()

    await type(c, '  LAUNCH ', 'Enter')
    await settle()

    expect(tagRequests).toEqual([])
    expect((tagInput(c).element as HTMLInputElement).value).toBe('')
  })

  it('removes a tag with its ×', async () => {
    listRows = [convo({ tags: ['launch', 'q3'] })]
    serverTags = ['launch', 'q3']
    const c = await mountListEditing()

    await c.find('button[aria-label="Remove tag launch"]').trigger('click')

    await vi.waitFor(() => expect(chips(c)).toEqual(['q3']))
    expect(tagRequests).toEqual([{ method: 'DELETE', tags: ['launch'] }])
  })

  it('keeps a tag an agent added after the page loaded when the operator adds one', async () => {
    serverTags = ['agent-note', 'launch']
    const c = await mountListEditing()

    await type(c, 'beta', 'Enter')

    await vi.waitFor(() => expect(chips(c)).toEqual(['agent-note', 'beta', 'launch']))
    expect([...serverTags].sort()).toEqual(['agent-note', 'beta', 'launch'])
  })

  it('keeps a tag an agent added after the page loaded when the operator removes one', async () => {
    listRows = [convo({ tags: ['launch', 'q3'] })]
    serverTags = ['agent-note', 'launch', 'q3']
    const c = await mountListEditing()

    await c.find('button[aria-label="Remove tag q3"]').trigger('click')

    await vi.waitFor(() => expect(chips(c)).toEqual(['agent-note', 'launch']))
    expect([...serverTags].sort()).toEqual(['agent-note', 'launch'])
  })

  it('shows the server\'s reason for a refused tag, and keeps the chips and the typed text', async () => {
    refusal = refuse('A tag is at most 40 characters: "a very long tag" has 41.')
    const c = await mountListEditing()

    await type(c, 'a very long tag', 'Enter')

    await vi.waitFor(() => expect(c.find('[role="alert"]').exists()).toBe(true))
    expect(c.find('[role="alert"]').text()).toBe('A tag is at most 40 characters: "a very long tag" has 41.')
    expect(chips(c)).toEqual(['launch'])
    expect((tagInput(c).element as HTMLInputElement).value).toBe('a very long tag')
  })

  it('clears a typed tag on Escape, and closes the editor on a second Escape', async () => {
    const c = await mountListEditing()

    await type(c, 'half typed', 'Escape')
    await flushPromises()
    expect((tagInput(c).element as HTMLInputElement).value).toBe('')
    expect(tagInput(c).exists()).toBe(true)

    await tagInput(c).trigger('keydown', { key: 'Escape' })
    await settle()
    expect(tagInput(c).exists()).toBe(false)
    expect(tagRequests).toEqual([])
  })
})

describe('Conversations list — suggestions from tags in use', () => {
  beforeEach(() => {
    tagsInUse = [
      { tag: 'launch', count: 4 }, { tag: 'legal', count: 3 }, { tag: 'beta', count: 2 }, { tag: 'lunch', count: 1 },
    ]
  })

  it('suggests the tags in use that start with what was typed, most used first, leaving out the row\'s own', async () => {
    const c = await mountListEditing()
    expect(c.find('[aria-label="Suggested tags"]').exists()).toBe(false)

    await tagInput(c).setValue('L')
    await vi.waitFor(() =>
      expect(c.findAll('[aria-label="Suggested tags"] button').map((b: DOMWrapper<Element>) => b.text())).toEqual(['legal', 'lunch']))

    await tagInput(c).setValue('le')
    expect(c.findAll('[aria-label="Suggested tags"] button').map((b: DOMWrapper<Element>) => b.text())).toEqual(['legal'])
  })

  it('adds a suggestion when it is clicked', async () => {
    const c = await mountListEditing()
    await tagInput(c).setValue('le')
    await vi.waitFor(() => expect(c.find('button[aria-label="Add tag legal"]').exists()).toBe(true))

    await c.find('button[aria-label="Add tag legal"]').trigger('click')

    await vi.waitFor(() => expect(chips(c)).toEqual(['launch', 'legal']))
    expect(tagRequests).toEqual([{ method: 'POST', tags: ['legal'] }])
  })
})

describe('Conversations list — the tag filter', () => {
  it('narrows every list by the tag, shows it as a chip, and carries it into the delete-all payload', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()
    capturedQueries = []

    await commitFilter(c, 'tag:"Q3  Launch"')

    expect(capturedQueries.filter(q => q.tag === 'q3 launch').map(q => `${q.pinned}/${q.active}`).sort())
      .toEqual(['false/false', 'true/false', 'undefined/true'])
    expect(c.find('[aria-label="Filter: tag is Q3  Launch"]').exists()).toBe(true)

    await c.findAll('button').find(b => b.text().startsWith('Delete all'))!.trigger('click')
    await flushPromises()
    const gate = document.body.querySelector<HTMLInputElement>('[role="dialog"] input[type="text"]')!
    gate.value = 'delete'
    gate.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()
    Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === 'Delete 1')!.click()
    await vi.waitFor(() => expect(deleteBody).not.toBeNull())

    expect(deleteBody!.filter).toEqual({ tag: ['q3 launch'] })
  })

  it('sends no tag without the chip', async () => {
    await mountSuspended(Conversations)
    await flushPromises()

    expect(listQueries().at(-1)!.tag).toBeUndefined()
  })

  it('refetches when an edit takes the filtered tag off a row, which has then left the list', async () => {
    const c = await mountSuspended(Conversations)
    await flushPromises()
    await commitFilter(c, 'tag:Launch')
    await c.find('[data-testid="tags-button"]').trigger('click')
    await flushPromises()
    capturedQueries = []

    await c.find('button[aria-label="Remove tag launch"]').trigger('click')

    await vi.waitFor(() => expect(listQueries().map(q => q.tag)).toEqual(['launch']))
    expect(tagRequests).toEqual([{ method: 'DELETE', tags: ['launch'] }])
    expect(tagInput(c).exists()).toBe(false)
  })

  it('refetches nothing when an edit keeps the filtered tag', async () => {
    const c = await mountSuspended(Conversations)
    await flushPromises()
    await commitFilter(c, 'tag:launch')
    await c.find('[data-testid="tags-button"]').trigger('click')
    await flushPromises()
    capturedQueries = []

    await type(c, 'beta', 'Enter')

    await vi.waitFor(() => expect(chips(c)).toEqual(['beta', 'launch']))
    await settle()
    expect(tagRequests).toEqual([{ method: 'POST', tags: ['beta'] }])
    expect(capturedQueries).toEqual([])
  })

  it('keeps the tag in a saved view, which brings the filter back', async () => {
    const c = await mountSuspended(Conversations)
    await flushPromises()
    await commitFilter(c, 'tag:launch')

    await c.find('[title="Saved views"]').trigger('click')
    await c.findAll('button').find(b => b.text() === 'Save current view...')!.trigger('click')
    const name = c.find('input[aria-label="Saved view name"]')
    await name.setValue('Launch work')
    await name.trigger('keydown', { key: 'Enter' })
    await c.find('[title="Clear all filters"]').trigger('click')
    await flushPromises()
    expect(listQueries().at(-1)!.tag).toBeUndefined()

    // Saving leaves the views list open, and Clear leaves it so.
    await c.findAll('[role="button"]').find(v => v.text().includes('Launch work'))!.trigger('click')
    await flushPromises()

    expect(listQueries().at(-1)!.tag).toBe('launch')
    expect(c.find('[aria-label="Filter: tag is launch"]').exists()).toBe(true)
  })
})

describe('Conversations list — several tags, chip clicks and suggestions in the filter bar', () => {
  /** Each suggested tag in the filter bar with the count shown beside it. */
  function suggested(c: Pick<Mounted, 'findAll'>): string[][] {
    return c.findAll('[role="option"]')
      .map((o: DOMWrapper<Element>) => o.findAll('span').map((t: DOMWrapper<Element>) => t.text()))
  }

  async function confirmDeleteAll(c: Mounted) {
    await c.findAll('button').find((b: DOMWrapper<Element>) => b.text().startsWith('Delete all'))!.trigger('click')
    await flushPromises()
    const gate = document.body.querySelector<HTMLInputElement>('[role="dialog"] input[type="text"]')!
    gate.value = 'delete'
    gate.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()
    Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === 'Delete 1')!.click()
    await vi.waitFor(() => expect(deleteBody).not.toBeNull())
  }

  it('asks for the conversations carrying every tag of two tag filters, each tag once, and deletes the same set', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()
    capturedQueries = []

    await commitFilter(c, 'tag:Launch tag:"Q3  Plan" tag:LAUNCH')

    expect(capturedQueries.map(q => [`${q.pinned}/${q.active}`, q.tag]).sort()).toEqual([
      ['false/false', ['launch', 'q3 plan']],
      ['true/false', ['launch', 'q3 plan']],
      ['undefined/true', ['launch', 'q3 plan']],
    ])
    expect(c.findAll('[aria-label^="Filter: tag is"]').map(chip => chip.attributes('aria-label')))
      .toEqual(['Filter: tag is Launch', 'Filter: tag is Q3  Plan'])

    await confirmDeleteAll(c)
    expect(deleteBody!.filter).toEqual({ tag: ['launch', 'q3 plan'] })
  })

  it('filters by a row\'s tag when its chip is clicked, without opening the conversation, and a second chip narrows', async () => {
    listRows = [convo({ tags: ['launch', 'retro'] })]
    const c = await mountSuspended(Conversations)
    await flushPromises()
    capturedQueries = []

    await c.find('button[aria-label="Filter by tag launch"]').trigger('click')
    await flushPromises()
    expect(listQueries().map(q => q.tag)).toEqual(['launch'])
    expect(c.find('[aria-label="Filter: tag is launch"]').exists()).toBe(true)

    await c.find('button[aria-label="Filter by tag retro"]').trigger('click')
    await flushPromises()
    expect(listQueries().map(q => q.tag)).toEqual(['launch', ['launch', 'retro']])

    await c.find('button[aria-label="Filter by tag launch"]').trigger('click')
    await settle()
    expect(listQueries()).toHaveLength(2)
    expect(navigateToMock).not.toHaveBeenCalled()
  })

  it('shows plain chips, not filter buttons, while the row\'s tags are being edited', async () => {
    const c = await mountListEditing()

    expect(c.find('button[aria-label="Filter by tag launch"]').exists()).toBe(false)
    expect(chips(c)).toEqual(['launch'])
  })

  it('suggests the tags in use with their counts once tag: is typed, and filters by the one picked', async () => {
    tagsInUse = [{ tag: 'launch', count: 3 }, { tag: 'retro', count: 1 }]
    const c = await mountSuspended(Conversations)
    await flushPromises()
    capturedQueries = []
    const input = c.find('input[aria-label="Filter query"]')

    await input.trigger('focus')
    await input.setValue('tag:')
    expect(suggested(c)).toEqual([['launch', '3'], ['retro', '1']])

    await input.trigger('keydown', { key: 'ArrowDown' })
    await input.trigger('keydown', { key: 'ArrowDown' })
    await input.trigger('keydown', { key: 'Enter' })
    await flushPromises()

    expect(listQueries().map(q => q.tag)).toEqual(['retro'])
    await input.setValue('tag:')
    expect(suggested(c)).toEqual([['launch', '3']])
  })

  it('suggests a tag added on a row, with the counts the server gives after the edit', async () => {
    tagsInUse = [{ tag: 'launch', count: 1 }]
    const c = await mountListEditing()
    tagsInUse = [{ tag: 'beta', count: 1 }, { tag: 'launch', count: 1 }]

    await type(c, 'beta', 'Enter')
    await vi.waitFor(() => expect(chips(c)).toEqual(['beta', 'launch']))
    await settle()
    const input = c.find('input[aria-label="Filter query"]')
    await input.trigger('focus')
    await input.setValue('tag:')

    expect(suggested(c)).toEqual([['beta', '1'], ['launch', '1']])
  })

  it('refetches when an edit takes one of two filtered tags off a row, which has then left the list', async () => {
    listRows = [convo({ tags: ['launch', 'retro'] })]
    serverTags = ['launch', 'retro']
    const c = await mountSuspended(Conversations)
    await flushPromises()
    await commitFilter(c, 'tag:launch tag:retro')
    await c.find('[data-testid="tags-button"]').trigger('click')
    await flushPromises()
    capturedQueries = []

    await c.find('button[aria-label="Remove tag retro"]').trigger('click')

    await vi.waitFor(() => expect(listQueries().map(q => q.tag)).toEqual([['launch', 'retro']]))
    expect(tagRequests).toEqual([{ method: 'DELETE', tags: ['retro'] }])
  })
})

describe('Conversation details — tags', () => {
  it('shows the tags with the editor open, and adds a typed tag', async () => {
    const c = await mountSuspended(ConversationDetail)
    await flushPromises()
    expect(chips(c)).toEqual(['launch'])

    await type(c, 'Beta', 'Enter')

    await vi.waitFor(() => expect(chips(c)).toEqual(['beta', 'launch']))
    expect(tagRequests).toEqual([{ method: 'POST', tags: ['beta'] }])
  })

  it('removes a tag with its ×', async () => {
    const c = await mountSuspended(ConversationDetail)
    await flushPromises()

    await c.find('button[aria-label="Remove tag launch"]').trigger('click')

    await vi.waitFor(() => expect(chips(c)).toEqual([]))
    expect(tagRequests).toEqual([{ method: 'DELETE', tags: ['launch'] }])
  })

  it('shows the server\'s reason for a refused tag', async () => {
    refusal = refuse('A conversation holds at most 20 tags; this would give it 21.')
    const c = await mountSuspended(ConversationDetail)
    await flushPromises()

    await type(c, 'one more', 'Enter')

    await vi.waitFor(() => expect(c.find('[role="alert"]').exists()).toBe(true))
    expect(c.find('[role="alert"]').text()).toBe('A conversation holds at most 20 tags; this would give it 21.')
    expect(chips(c)).toEqual(['launch'])
  })

  it('offers no tags on a subagent\'s conversation, which takes none', async () => {
    detail = convo({ tags: [], parentConversationId: 55 })
    const c = await mountSuspended(ConversationDetail)
    await flushPromises()

    expect(c.find('[data-testid="conversation-tags"]').exists()).toBe(false)
  })
})
