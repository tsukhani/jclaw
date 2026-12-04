import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { setResponseStatus } from 'h3'
import { clearNuxtData } from '#app'
import { useConfirm } from '~/composables/useConfirm'
import Memory from '~/pages/memories.vue'

// JCLAW-40: cross-agent memory admin page — filter bar, agent column, inline
// importance edit, delete.

function mem(overrides: Record<string, unknown> = {}) {
  return {
    id: '10',
    agentName: 'main',
    text: 'The user prefers dark mode',
    category: 'preference',
    importance: 0.7,
    createdAt: '2026-06-29T00:00:00Z',
    supersededAt: null,
    supersededById: null,
    provenance: provenance(),
    ...overrides,
  }
}

function provenance(overrides: Record<string, unknown> = {}) {
  return {
    sourceConversationId: 5,
    sourceMessageId: 42,
    actor: 'extractor/m1',
    authorType: 'HUMAN_TURN',
    derived: false,
    derivations: [],
    corroborationCount: 0,
    verifications: [],
    trustTier: 'UNVERIFIED',
    graphTier: 'TENTATIVE',
    ...overrides,
  }
}

// Importance is unique per fixture row, so the ordered importance-input values
// are a precise fingerprint of the rendered row order — handy for sort assertions.
function importances(c: { findAll: (s: string) => { element: Element }[] }): number[] {
  return c.findAll('[data-testid="importance-input"]').map(i => Number((i.element as HTMLInputElement).value))
}

interface MemRow {
  id: string
  agentName: string
  text: string
  category: string | null
  importance: number
  createdAt: string | null
  supersededAt: string | null
  supersededById: string | null
}

let memoriesResponse: unknown[] = []
let putBody: Record<string, unknown> | null = null
let bulkDeleteBody: Record<string, unknown> | null = null
let capturedQueries: Record<string, unknown>[] = []

// Sorting + pagination are now server-side, so the GET mock mirrors the
// backend: it sorts `memoriesResponse` by the sort/dir params, slices to the
// limit/offset page, and reports the full count via X-Total-Count — the same
// contract the real endpoint honors. PUT on the row is registered per-test
// (the 2-arg shorthand only matches GET). The bulk DELETE endpoint captures
// its body for the selection/filter assertions.
registerEndpoint('/api/memories', {
  method: 'GET',
  handler: async (event) => {
    const { getQuery } = await import('h3')
    const query = getQuery(event)
    capturedQueries.push({ ...query })
    const rows = [...memoriesResponse] as MemRow[]
    const sort = typeof query.sort === 'string' ? query.sort : ''
    const dir = query.dir === 'desc' ? -1 : 1
    if (sort) {
      rows.sort((a, b) => {
        let cmp: number
        if (sort === 'importance') cmp = a.importance - b.importance
        else if (sort === 'agent') cmp = a.agentName.localeCompare(b.agentName)
        else if (sort === 'category') cmp = (a.category ?? '').localeCompare(b.category ?? '')
        else if (sort === 'created') cmp = String(a.createdAt).localeCompare(String(b.createdAt))
        else cmp = a.text.localeCompare(b.text)
        return cmp !== 0 ? cmp * dir : a.id.localeCompare(b.id)
      })
    }
    const limit = Number(query.limit ?? 20)
    const offset = Number(query.offset ?? 0)
    event.node.res.setHeader('x-total-count', String(rows.length))
    return rows.slice(offset, offset + limit)
  },
})
registerEndpoint('/api/memories', {
  method: 'DELETE',
  handler: async (event) => {
    const { readBody } = await import('h3')
    bulkDeleteBody = await readBody(event) as Record<string, unknown>
    return { deleted: 1 }
  },
})

beforeEach(() => {
  // useFetch caches by URL across mounts; clear so each test re-fetches.
  clearNuxtData()
  memoriesResponse = []
  putBody = null
  bulkDeleteBody = null
  capturedQueries = []
})

describe('memories admin page (JCLAW-40)', () => {
  it('shows the empty state when there are no memories', async () => {
    const c = await mountSuspended(Memory)
    await flushPromises()
    expect(c.find('[data-testid="memory-empty"]').exists()).toBe(true)
  })

  it('renders memories across agents with agent, category, importance, and created date', async () => {
    memoriesResponse = [
      mem(),
      mem({ id: '11', agentName: 'support', text: 'Operator is the sole admin', category: 'core', importance: 0.9 }),
    ]
    const c = await mountSuspended(Memory)
    await flushPromises()
    const text = c.text()
    expect(text).toContain('dark mode')
    expect(text).toContain('main') // agent column
    expect(text).toContain('support') // second agent
    expect(text).toContain('preference')
    expect(text).toContain('core')
    expect(text).toContain('2026') // created date column
    expect(c.findAll('[data-testid="memory-row"]')).toHaveLength(2)
  })

  it('PUTs the clamped importance when the input changes', async () => {
    memoriesResponse = [mem()]
    registerEndpoint('/api/memories/10', {
      method: 'PUT',
      handler: async (event) => {
        const { readBody } = await import('h3')
        putBody = await readBody(event) as Record<string, unknown>
        return { id: '10', agentName: 'main', text: 'The user prefers dark mode', category: 'preference', importance: putBody.importance, createdAt: null }
      },
    })
    const c = await mountSuspended(Memory)
    await flushPromises()
    const input = c.find('[data-testid="importance-input"]')
    await input.setValue('0.95')
    await input.trigger('change')
    await vi.waitFor(() => expect(putBody).not.toBeNull())
    expect(putBody).toEqual({ importance: 0.95 })
  })

  it('marks superseded rows with a badge rather than dimming them, active rows without (JCLAW-557)', async () => {
    memoriesResponse = [
      mem(),
      mem({
        id: '11',
        text: 'The user lives in Berlin',
        supersededAt: '2026-07-03T00:00:00Z',
        supersededById: '12',
      }),
    ]
    const c = await mountSuspended(Memory)
    await flushPromises()

    const rows = c.findAll('[data-testid="memory-row"]')
    expect(rows).toHaveLength(2)
    expect(rows[0]!.find('[data-testid="superseded-badge"]').exists()).toBe(false)
    expect(rows[1]!.classes()).not.toContain('opacity-50')
    const badge = rows[1]!.find('[data-testid="superseded-badge"]')
    expect(badge.exists()).toBe(true)
    expect(badge.text()).toBe('superseded')
    expect(badge.attributes('title')).toContain('by memory #12')
  })

  it('deletes the selected memories after the operator confirms (no per-row trash)', async () => {
    memoriesResponse = [mem(), mem({ id: '11', text: 'Second memory' })]
    const c = await mountSuspended(Memory)
    await flushPromises()
    expect(c.findAll('[data-testid="memory-row"]')).toHaveLength(2)
    // The per-row trash icon is gone — deletion is selection-driven.
    expect(c.find('[data-testid="delete-memory"]').exists()).toBe(false)

    // Delete is disabled until a row is selected.
    expect(c.find('[data-testid="delete-selected"]').attributes('disabled')).toBeDefined()
    await c.findAll('[data-testid="select-memory"]')[1]!.setValue(true)
    expect(c.find('[data-testid="delete-selected"]').attributes('disabled')).toBeUndefined()
    expect(c.find('[data-testid="delete-selected"]').text()).toContain('Delete 1')

    memoriesResponse = [mem()]
    await c.find('[data-testid="delete-selected"]').trigger('click')
    await flushPromises()
    useConfirm()._resolve(true)
    await vi.waitFor(() => expect(bulkDeleteBody).not.toBeNull())
    expect(bulkDeleteBody).toEqual({ ids: [11] })
    await flushPromises()
    expect(c.findAll('[data-testid="memory-row"]')).toHaveLength(1)
  })

  it('select-all drives the header checkbox and the Delete count', async () => {
    memoriesResponse = [mem(), mem({ id: '11' }), mem({ id: '12' })]
    const c = await mountSuspended(Memory)
    await flushPromises()
    await c.find('[data-testid="select-all"]').setValue(true)
    expect(c.find('[data-testid="delete-selected"]').text()).toContain('Delete 3')
  })

  it('Delete all sends the active filter set and requires the typed confirm', async () => {
    memoriesResponse = [mem()]
    const c = await mountSuspended(Memory)
    await flushPromises()

    memoriesResponse = []
    await c.find('[data-testid="delete-all"]').trigger('click')
    await flushPromises()
    useConfirm()._resolve(true)
    await vi.waitFor(() => expect(bulkDeleteBody).not.toBeNull())
    expect(bulkDeleteBody).toEqual({ filter: {} })
    await flushPromises()
    expect(c.find('[data-testid="memory-empty"]').exists()).toBe(true)
  })

  // The scary case: an operator filters to one agent and presses the button
  // labelled "Delete all matching". The request must carry that filter — an
  // empty filter object here would delete every memory in the store.
  it('Delete all matching sends the active filter rather than an empty one', async () => {
    memoriesResponse = [mem()]
    const c = await mountSuspended(Memory)
    await flushPromises()

    c.findComponent({ name: 'FilterBar' }).vm.$emit('update:filters', [
      { key: 'agent', value: '__loadtest__' },
    ])
    await flushPromises()

    memoriesResponse = []
    await c.find('[data-testid="delete-all"]').trigger('click')
    await flushPromises()
    useConfirm()._resolve(true)
    await vi.waitFor(() => expect(bulkDeleteBody).not.toBeNull())
    expect(bulkDeleteBody).toEqual({ filter: { agent: '__loadtest__' } })
  })
})

describe('memories admin page — sortable columns', () => {
  // Three rows whose server order, importance order, and agent order are all
  // distinct, so each sort produces a recognisably different arrangement.
  function threeRows() {
    memoriesResponse = [
      mem({ id: '1', agentName: 'zeta', importance: 0.5 }),
      mem({ id: '2', agentName: 'alpha', importance: 0.7 }),
      mem({ id: '3', agentName: 'main', importance: 0.9 }),
    ]
  }

  it('preserves the server order until a header is clicked', async () => {
    threeRows()
    const c = await mountSuspended(Memory)
    await flushPromises()
    expect(importances(c)).toEqual([0.5, 0.7, 0.9])
  })

  it('sorts by importance descending on first click, ascending on the second', async () => {
    threeRows()
    const c = await mountSuspended(Memory)
    await flushPromises()

    // Sorting is server-side now: a header click refetches with sort/dir params.
    // The $fetch-through-Nitro refetch needs vi.waitFor (one flushPromises round
    // isn't enough to drain it), so wait on the re-rendered order.
    await c.find('[data-testid="sort-importance"]').trigger('click')
    await vi.waitFor(() => expect(importances(c)).toEqual([0.9, 0.7, 0.5])) // numeric default = desc
    expect(capturedQueries.at(-1)).toMatchObject({ sort: 'importance', dir: 'desc' })

    await c.find('[data-testid="sort-importance"]').trigger('click')
    await vi.waitFor(() => expect(importances(c)).toEqual([0.5, 0.7, 0.9])) // same column flips direction
    expect(capturedQueries.at(-1)).toMatchObject({ sort: 'importance', dir: 'asc' })
  })

  it('sorts by agent ascending, and switching columns resets to that column default', async () => {
    threeRows()
    const c = await mountSuspended(Memory)
    await flushPromises()

    await c.find('[data-testid="sort-agent"]').trigger('click')
    await vi.waitFor(() => expect(importances(c)).toEqual([0.7, 0.9, 0.5])) // agent asc: alpha, main, zeta

    // Switching to importance uses ITS default (desc), not the carried-over asc.
    await c.find('[data-testid="sort-importance"]').trigger('click')
    await vi.waitFor(() => expect(importances(c)).toEqual([0.9, 0.7, 0.5]))
  })

  it('marks the active column with aria-sort reflecting the direction', async () => {
    memoriesResponse = [mem()]
    const c = await mountSuspended(Memory)
    await flushPromises()

    // aria-sort lives on the <th> (columnheader) that owns the sort state; the
    // button inside is only the actuator. Read the header via the button's testid.
    const createdBtn = c.find('[data-testid="sort-created"]')
    const createdSort = () => createdBtn.element.closest('th')?.getAttribute('aria-sort')
    expect(createdSort()).toBe('none')
    await createdBtn.trigger('click')
    await flushPromises()
    expect(createdSort()).toBe('descending') // created default = desc
    await createdBtn.trigger('click')
    await flushPromises()
    expect(createdSort()).toBe('ascending')
    // A different column then reads 'none' on the created header.
    await c.find('[data-testid="sort-agent"]').trigger('click')
    await flushPromises()
    expect(createdSort()).toBe('none')
  })
})

describe('memories admin page — pagination', () => {
  function makeRows(n: number) {
    return Array.from({ length: n }, (_, i) => mem({ id: String(i + 1), importance: i / 100 }))
  }

  it('pages the list, moving the offset and following X-Total-Count', async () => {
    memoriesResponse = makeRows(25) // 2 pages at pageSize 20
    const c = await mountSuspended(Memory)
    await flushPromises()

    expect(c.text()).toContain('Showing 1–20 of 25')
    expect(c.text()).toContain('Page 1 of 2')
    expect(c.findAll('[data-testid="memory-row"]')).toHaveLength(20)
    expect(capturedQueries.at(-1)).toMatchObject({ limit: '20', offset: '0' })

    const next = c.findAll('button').find(b => b.text() === 'Next')!
    await next.trigger('click')
    await vi.waitFor(() => expect(c.findAll('[data-testid="memory-row"]')).toHaveLength(5))
    expect(capturedQueries.at(-1)!.offset).toBe('20')
    expect(c.text()).toContain('Showing 21–25 of 25')
    expect(c.text()).toContain('Page 2 of 2')

    const prev = c.findAll('button').find(b => b.text() === 'Prev')!
    await prev.trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)!.offset).toBe('0'))
    expect(c.text()).toContain('Page 1 of 2')
  })

  it('has no pager when everything fits on one page', async () => {
    memoriesResponse = makeRows(3)
    const c = await mountSuspended(Memory)
    await flushPromises()
    // total (3) ≤ pageSize, so there's a single page — the Prev/Next controls
    // still render (total > 0) but both are disabled.
    expect(c.text()).toContain('Showing 1–3 of 3')
    expect(c.text()).toContain('Page 1 of 1')
    expect(c.findAll('button').find(b => b.text() === 'Next')!.attributes('disabled')).toBeDefined()
    expect(c.findAll('button').find(b => b.text() === 'Prev')!.attributes('disabled')).toBeDefined()
  })
})

describe('memories admin page — importance input shows the saved value (JCLAW-1221)', () => {
  let unregister: Array<() => void> = []

  afterEach(() => {
    unregister.forEach(off => off())
    unregister = []
  })

  function stubPut(handler: Parameters<typeof registerEndpoint>[1]) {
    unregister.push(registerEndpoint('/api/memories/10', handler))
  }

  async function typeImportance(raw: string) {
    const c = await mountSuspended(Memory)
    await flushPromises()
    const input = c.find('[data-testid="importance-input"]')
    await input.setValue(raw)
    return { c, input: input.element as HTMLInputElement }
  }

  it('puts the saved value back and names the request when the save fails', async () => {
    memoriesResponse = [mem()]
    stubPut({
      method: 'PUT',
      handler: (event) => {
        setResponseStatus(event, 502)
        return '<html><body>Bad Gateway</body></html>'
      },
    })
    const { c, input } = await typeImportance('0.95')
    await vi.waitFor(() => expect(c.find('[data-testid="api-error"]').exists()).toBe(true))

    expect(c.find('[data-testid="api-error"]').text()).toContain('/api/memories/10')
    expect(input.value).toBe('0.7')
  })

  it('shows the clamped value when clamping leaves the importance unchanged', async () => {
    memoriesResponse = [mem({ importance: 1 })]
    stubPut({
      method: 'PUT',
      handler: async (event) => {
        const { readBody } = await import('h3')
        putBody = await readBody(event) as Record<string, unknown>
        return { ...mem(), importance: putBody.importance }
      },
    })
    const { input } = await typeImportance('1.5')
    await vi.waitFor(() => expect(putBody).not.toBeNull())
    await flushPromises()

    expect(putBody).toEqual({ importance: 1 })
    expect(input.value).toBe('1')
  })

  it('puts the saved value back when the entry is cleared, without saving', async () => {
    memoriesResponse = [mem()]
    stubPut({
      method: 'PUT',
      handler: () => {
        putBody = {}
        return mem()
      },
    })
    const { input } = await typeImportance('')
    await flushPromises()

    expect(putBody).toBeNull()
    expect(input.value).toBe('0.7')
  })
})

describe('memories admin page — a failed delete (JCLAW-1221)', () => {
  it('says why the selected memories were not deleted', async () => {
    memoriesResponse = [mem(), mem({ id: '11', text: 'Second memory' })]
    const off = registerEndpoint('/api/memories', {
      method: 'DELETE',
      handler: async (event) => {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, 502)
        return '<html><body>Bad Gateway</body></html>'
      },
    })
    try {
      const c = await mountSuspended(Memory)
      await flushPromises()
      await c.findAll('[data-testid="select-memory"]')[1]!.setValue(true)
      await c.find('[data-testid="delete-selected"]').trigger('click')
      await flushPromises()
      useConfirm()._resolve(true)
      await vi.waitFor(() => expect(c.find('[data-testid="api-error"]').exists()).toBe(true))
      expect(c.find('[data-testid="api-error"]').text()).toContain('/api/memories')
    }
    finally {
      off()
    }
  })
})

describe('memories admin page — provenance (JCLAW-1318)', () => {
  let unregister: Array<() => void> = []

  afterEach(() => {
    unregister.forEach(off => off())
    unregister = []
  })

  it('shows the trust tier, graph tier and corroboration count, with the source in the title', async () => {
    memoriesResponse = [mem({
      provenance: provenance({
        corroborationCount: 3,
        graphTier: 'FIRM',
        derived: true,
        authorType: 'CONSOLIDATION_DERIVED',
        derivations: [{ inputMemoryId: null, inputConversationId: 7, inputMessageId: 70 }],
      }),
    })]
    const c = await mountSuspended(Memory)
    await flushPromises()

    expect(c.find('[data-testid="trust-badge"]').text()).toBe('Unverified')
    expect(c.find('[data-testid="graph-badge"]').text()).toBe('Firm')
    const badge = c.find('[data-testid="corroboration-badge"]')
    expect(badge.find('[aria-hidden="true"]').text()).toBe('×3')
    // A role-less span's aria-label is not announced (axe aria-prohibited-attr), so the name must be text.
    const spoken = badge.element.cloneNode(true) as HTMLElement
    spoken.querySelectorAll('[aria-hidden="true"]').forEach(n => n.remove())
    expect(spoken.textContent?.trim()).toBe('Corroborated 3 times')
    expect(badge.attributes('aria-label')).toBeUndefined()
    const title = c.find('[data-testid="provenance-cell"]').attributes('title')
    expect(title).toContain('Actor: extractor/m1')
    expect(title).toContain('Author type: CONSOLIDATION_DERIVED')
    expect(title).toContain('Source conversation: 5')
    expect(title).toContain('Source message: 42')
    expect(title).toContain('Derived from deleted memory (conversation 7, message 70)')
  })

  it('shows a guest-authored row as GUEST_TURN in the title (JCLAW-1353)', async () => {
    memoriesResponse = [mem({ provenance: provenance({ authorType: 'GUEST_TURN' }) })]
    const c = await mountSuspended(Memory)
    await flushPromises()

    expect(c.find('[data-testid="provenance-cell"]').attributes('title')).toContain('Author type: GUEST_TURN')
    expect(c.find('[data-testid="graph-badge"]').text()).toBe('Tentative')
  })

  it('Confirm POSTs the verify route and the refreshed row reads Human-reviewed', async () => {
    memoriesResponse = [mem()]
    let posted = false
    unregister.push(registerEndpoint('/api/memories/10/verify', {
      method: 'POST',
      handler: () => {
        posted = true
        const confirmed = mem({ provenance: provenance({ trustTier: 'HUMAN_REVIEWED', graphTier: 'FIRM' }) })
        memoriesResponse = [confirmed]
        return confirmed
      },
    }))
    const c = await mountSuspended(Memory)
    await flushPromises()

    expect(c.find('[data-testid="confirm-memory"]').attributes('aria-label'))
      .toBe('Confirm memory: The user prefers dark mode')
    await c.find('[data-testid="confirm-memory"]').trigger('click')
    await vi.waitFor(() => expect(c.find('[data-testid="trust-badge"]').text()).toBe('Human-reviewed'))
    expect(posted).toBe(true)
    expect(c.find('[data-testid="graph-badge"]').text()).toBe('Firm')
    expect(c.find('[data-testid="confirm-memory"]').exists()).toBe(false)
  })
})
