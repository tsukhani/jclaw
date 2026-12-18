import { describe, it, expect, beforeEach, afterEach, onTestFinished, vi } from 'vitest'
import { mountSuspended, registerEndpoint, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { defineComponent, h, nextTick } from 'vue'
import { clearNuxtData } from '#app'
import type { H3Event } from 'h3'
import Subagents from '~/pages/subagents.vue'
import ConfirmDialog from '~/components/ConfirmDialog.vue'
import PeekPanel from '~/components/PeekPanel.vue'
import { until } from './until'

/**
 * pages/subagents.vue flow coverage for the JCLAW-690-adjacent layout parity
 * with the conversations page. The sibling subagents.page.test.ts pins row /
 * kill / view-transcript rendering; this spec drives the two flows that page
 * gained to match /conversations:
 *
 *   - Delete all: filter payload mirrors the list's params (parentAgent name
 *     → id, status), human-readable filter echo in the dialog, type-'delete'
 *     gate, DELETE /api/subagent-runs with the filter body.
 *   - Quick preview: fetches the child conversation transcript and renders it
 *     (roles + '(tool call)' placeholder) in the PeekPanel; update:open closes.
 */

const routeQuery = { value: {} as Record<string, string> }
// A whole route, not just its query: <NuxtLink> iterates the current route's `matched`.
mockNuxtImport('useRoute', () => () => ({
  query: routeQuery.value, path: '/subagents', params: {}, fullPath: '/subagents', hash: '', name: 'subagents', meta: {}, matched: [],
}))

/** Mount with a sibling ConfirmDialog so confirm() flows render (the dialog
 *  reads useConfirm()'s module-singleton state; in prod it lives at app root). */
const Harness = defineComponent({
  setup() {
    return () => h('div', [h(Subagents), h(ConfirmDialog)])
  },
})

function run(over: Record<string, unknown> = {}) {
  return {
    id: 11,
    parentAgentId: 1,
    parentAgentName: 'main',
    childAgentId: 2,
    childAgentName: 'main-sub-abc',
    parentConversationId: 5,
    childConversationId: 6,
    mode: 'session',
    status: 'COMPLETED',
    startedAt: '2026-05-14T09:00:00Z',
    endedAt: '2026-05-14T09:00:30Z',
    outcome: 'Task done.',
    outcomeTruncated: false,
    ...over,
  }
}

let listRows: unknown[] = []
let totalCount = 0
let capturedQueries: Record<string, unknown>[] = []
let deleteBody: Record<string, unknown> | null = null
let rowsFor: ((query: Record<string, unknown>) => unknown[]) | null = null
let listGate: { when: (query: Record<string, unknown>) => boolean, promise: Promise<void> } | null = null
// GET /api/subagent-runs/{id}: the run whole, as the peek reads it.
let readRun: (id: number, event: H3Event) => unknown = id => run({ id })
let runReads: number[] = []

/** Holds every list response whose query matches until the returned release is called. */
function gateList(when: (query: Record<string, unknown>) => boolean): () => void {
  let release!: () => void
  listGate = { when, promise: new Promise<void>((resolve) => {
    release = resolve
  }) }
  return release
}

registerEndpoint('/api/agents', () => [
  { id: 1, name: 'main', enabled: true, isMain: true, modelProvider: 'openrouter', modelId: 'gpt-4.1' },
  { id: 2, name: 'helper', enabled: true, isMain: false, modelProvider: 'openrouter', modelId: 'gpt-4.1' },
])
registerEndpoint('/api/subagent-runs', {
  method: 'GET',
  handler: async (event) => {
    const { getQuery } = await import('h3')
    const query = { ...getQuery(event) }
    capturedQueries.push(query)
    if (listGate?.when(query)) await listGate.promise
    event.node.res.setHeader('x-total-count', String(totalCount))
    return rowsFor ? rowsFor(query) : listRows
  },
})
registerEndpoint('/api/subagent-runs', {
  method: 'DELETE',
  handler: async (event) => {
    const { readBody } = await import('h3')
    deleteBody = await readBody(event) as Record<string, unknown>
    return { deleted: totalCount }
  },
})
for (const id of [11, 12]) {
  registerEndpoint(`/api/subagent-runs/${id}`, {
    method: 'GET',
    handler: async (event) => {
      runReads.push(id)
      return await readRun(id, event)
    },
  })
}
registerEndpoint('/api/conversations/6/messages', () => [
  { id: 1, role: 'user', content: 'delegate this', createdAt: '2026-05-14T09:00:00Z' },
  { id: 2, role: 'assistant', content: 'on it', createdAt: '2026-05-14T09:00:10Z' },
  { id: 3, role: 'tool', content: '', createdAt: '2026-05-14T09:00:20Z' },
])

beforeEach(() => {
  clearNuxtData()
  localStorage.clear() // FilterBar saved views persist per storage key
  routeQuery.value = {}
  listRows = [run(), run({ id: 12, childAgentName: 'main-sub-def', childConversationId: 7 })]
  totalCount = 2
  capturedQueries = []
  deleteBody = null
  rowsFor = null
  listGate = null
  readRun = id => run({ id })
  runReads = []
})

afterEach(() => {
  document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
  document.body.querySelectorAll('[data-slot="sheet-content"]').forEach(el => el.remove())
})

async function commitFilter(component: Awaited<ReturnType<typeof mountSuspended>>, query: string) {
  const input = component.find('input[aria-label="Filter query"]')
  await input.setValue(query)
  await input.trigger('keydown', { key: 'Enter' })
  await flushPromises()
}

describe('Subagents — delete all with filter scope', () => {
  it('echoes the active filters in the dialog and DELETEs with the filter payload', async () => {
    const component = await mountSuspended(Harness)
    await flushPromises()

    await commitFilter(component, 'parentAgent:main status:COMPLETED')

    const deleteAllBtn = component.findAll('button').find(b => b.text().startsWith('Delete all'))!
    expect(deleteAllBtn.text()).toBe('Delete all matching')
    await deleteAllBtn.trigger('click')
    await flushPromises()

    const dialog = document.body.querySelector('[role="dialog"]')
    expect(dialog).toBeTruthy()
    // Human-readable echo of the active filters before the gate word.
    expect(dialog!.textContent).toContain('parentAgent:main')
    expect(dialog!.textContent).toContain('status:COMPLETED')

    // requireText gate: confirm stays locked until 'delete' is typed.
    const gateInput = document.body.querySelector<HTMLInputElement>('[role="dialog"] input[type="text"]')
    expect(gateInput).toBeTruthy()
    gateInput!.value = 'delete'
    gateInput!.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()

    const confirmBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === 'Delete 2')
    expect(confirmBtn).toBeTruthy()
    confirmBtn!.click()
    await vi.waitFor(() => expect(deleteBody).not.toBeNull())

    // The server-side filter mirrors the UI filters, with the parent-agent
    // name resolved to its id.
    expect(deleteBody!.filter).toEqual({ parentAgentId: 1, status: 'COMPLETED' })
  })

  it('unfiltered delete all sends an empty filter object', async () => {
    const component = await mountSuspended(Harness)
    await flushPromises()

    const deleteAllBtn = component.findAll('button').find(b => b.text().startsWith('Delete all'))!
    // No active filters → label drops the "matching" qualifier.
    expect(deleteAllBtn.text()).toBe('Delete all')
    await deleteAllBtn.trigger('click')
    await flushPromises()

    const gateInput = document.body.querySelector<HTMLInputElement>('[role="dialog"] input[type="text"]')
    gateInput!.value = 'delete'
    gateInput!.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()

    const confirmBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === 'Delete 2')
    confirmBtn!.click()
    await vi.waitFor(() => expect(deleteBody).not.toBeNull())

    expect(deleteBody!.filter).toEqual({})
  })

  it('keeps sending parentConversationId while the conversation filter is active (JCLAW-1208)', async () => {
    const component = await mountSuspended(Harness)
    await flushPromises()

    await component.find('button[aria-label="Show only runs from conversation #5"]').trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ parentConversationId: '5' }))

    const deleteAllBtn = component.findAll('button').find(b => b.text().startsWith('Delete all'))!
    expect(deleteAllBtn.text()).toBe('Delete all matching')
    await deleteAllBtn.trigger('click')
    await flushPromises()

    expect(document.body.querySelector('[role="dialog"]')!.textContent).toContain('conversation:#5')
    const gateInput = document.body.querySelector<HTMLInputElement>('[role="dialog"] input[type="text"]')
    gateInput!.value = 'delete'
    gateInput!.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()

    const confirmBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === 'Delete 2')
    confirmBtn!.click()
    await vi.waitFor(() => expect(deleteBody).not.toBeNull())

    expect(deleteBody!.filter).toEqual({ parentConversationId: 5 })
  })
})

describe('Subagents — parentAgent: filter', () => {
  const shownRows = (component: Awaited<ReturnType<typeof mountSuspended>>) =>
    component.findAll('tbody tr').map((r: DOMWrapper<Element>) => r.text())

  it('lists no runs, and asks the server for none, when no agent has the name', async () => {
    const component = await mountSuspended(Harness)
    await flushPromises()
    const queriesBefore = capturedQueries.length

    await commitFilter(component, 'parentAgent:ghost')

    expect(capturedQueries).toHaveLength(queriesBefore)
    expect(shownRows(component)).toEqual([])
    expect(component.findAll('div').some(d => d.text() === 'No subagent runs matching filters')).toBe(true)
    expect(component.findAll('span').some(s => s.text().startsWith('Showing'))).toBe(false)
  })

  it('offers no Delete all while no agent has the name', async () => {
    const component = await mountSuspended(Harness)
    await flushPromises()

    await commitFilter(component, 'parentAgent:ghost')

    expect(component.findAll('button').filter(b => b.text().startsWith('Delete all'))).toEqual([])
    expect(deleteBody).toBeNull()
  })

  it.each([['HELPER', '2'], ['42', '42']])('sends parentAgentId for parentAgent:%s', async (value, id) => {
    const component = await mountSuspended(Harness)
    await flushPromises()

    await commitFilter(component, `parentAgent:${value}`)

    await vi.waitFor(() => expect(capturedQueries.at(-1)!.parentAgentId).toBe(id))
  })

  it('lists every run again once the name no agent has is cleared', async () => {
    const component = await mountSuspended(Harness)
    await flushPromises()
    const unfiltered = shownRows(component)
    await commitFilter(component, 'parentAgent:ghost')

    await component.find('input[aria-label="Filter query"]').trigger('keydown', { key: 'Backspace' })
    await flushPromises()

    await vi.waitFor(() => expect(shownRows(component)).toEqual(unfiltered))
    expect(capturedQueries.at(-1)!.parentAgentId).toBeUndefined()
  })
})

describe('Subagents — server-side sort', () => {
  it('sends sort/dir params on a header click and flips direction on the second', async () => {
    const component = await mountSuspended(Subagents)
    await flushPromises()

    // "Started" is a sortable header; its default direction is desc.
    const startedBtn = component.findAll('button').find(b => b.text().startsWith('Started'))!
    expect(startedBtn).toBeTruthy()
    await startedBtn.trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ sort: 'started', dir: 'desc' }))

    // Same column flips to asc.
    await startedBtn.trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ sort: 'started', dir: 'asc' }))

    // A different column resets to its own default (parent → asc).
    const parentBtn = component.findAll('button').find(b => b.text().startsWith('Parent'))!
    await parentBtn.trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ sort: 'parent', dir: 'asc' }))
  })
})

describe('Subagents — quick preview peek panel', () => {
  it('opens the panel with run meta, the child transcript, and the (tool call) placeholder', async () => {
    const component = await mountSuspended(Subagents)
    await flushPromises()

    // First row's quick-preview button (child conversation #6).
    await component.findAll('button[title="Quick preview"]')[0]!.trigger('click')
    // The outcome arrives on the run's own read, beside the transcript's.
    await vi.waitFor(() => expect(document.body.querySelector('[data-testid="subagent-run-outcome"]')).not.toBeNull())
    const sheetText = () => document.body.querySelector('[data-slot="sheet-content"]')?.textContent ?? ''
    await until(() => sheetText().includes('Task done.') && sheetText().includes('(tool call)'))

    const panelText = sheetText()
    // Run meta strip.
    expect(panelText).toContain('main-sub-abc')
    expect(panelText).toContain('session')
    expect(panelText).toContain('COMPLETED')
    // Outcome block + child transcript messages.
    expect(panelText).toContain('Task done.')
    expect(panelText).toContain('delegate this')
    expect(panelText).toContain('on it')
    // Empty tool-message content falls back to the placeholder.
    expect(panelText).toContain('(tool call)')

    // Closing via the panel's update:open contract flips the open state off.
    const panel = component.findComponent(PeekPanel)
    expect(panel.props('open')).toBe(true)
    panel.vm.$emit('update:open', false)
    await nextTick()
    expect(panel.props('open')).toBe(false)
  })
})

describe('Subagents — quick preview reads the run whole (JF-140)', () => {
  const outcomeBlock = () => document.body.querySelector('[data-slot="sheet-content"] [data-testid="subagent-run-outcome"]')

  it('shows the whole outcome from the run\'s own read, not the list row\'s excerpt', async () => {
    const whole = `Built the parser. ${'Every fixture passes. '.repeat(20)}Done.`
    listRows = [run({ outcome: `${whole.slice(0, 20)}…`, outcomeTruncated: true })]
    readRun = id => run({ id, outcome: whole })
    const component = await mountSuspended(Subagents)
    await flushPromises()

    await component.findAll('button[title="Quick preview"]')[0]!.trigger('click')
    await vi.waitFor(() => expect(outcomeBlock()).not.toBeNull())

    expect(outcomeBlock()!.textContent!.trim()).toBe(whole)
    expect(runReads).toEqual([11])
  })

  it('says why when the run\'s own read fails, and shows no outcome', async () => {
    readRun = async (_id, event) => {
      const { setResponseStatus } = await import('h3')
      setResponseStatus(event, 404)
      return { type: 'error', code: 'not_found', message: 'Run 11 not found.' }
    }
    const component = await mountSuspended(Subagents)
    await flushPromises()

    await component.findAll('button[title="Quick preview"]')[0]!.trigger('click')
    await vi.waitFor(() => expect(document.body.querySelector('[data-slot="sheet-content"] [data-testid="api-error"]')).not.toBeNull())

    expect(document.body.querySelector('[data-slot="sheet-content"] [data-testid="api-error"]')!.textContent!.trim()).toBe('Run 11 not found.')
    expect(outcomeBlock()).toBeNull()
  })

  it('keeps the run opened last when the read of one opened earlier lands after it', async () => {
    let releaseFirst!: () => void
    const firstHeld = new Promise<void>((resolve) => {
      releaseFirst = resolve
    })
    let firstAnswered = false
    onTestFinished(registerEndpoint('/api/conversations/7/messages', () => []))
    readRun = async (id) => {
      if (id === 11) {
        await firstHeld
        firstAnswered = true
      }
      return run({ id, outcome: `outcome of run ${id}` })
    }
    const component = await mountSuspended(Subagents)
    await flushPromises()

    const previews = component.findAll('button[title="Quick preview"]')
    await previews[0]!.trigger('click')
    await previews[1]!.trigger('click')
    await vi.waitFor(() => expect(outcomeBlock()?.textContent?.trim()).toBe('outcome of run 12'))
    releaseFirst()
    await vi.waitFor(() => expect(firstAnswered).toBe(true))
    await flushPromises()

    expect(outcomeBlock()!.textContent!.trim()).toBe('outcome of run 12')
  })
})

describe('Subagents — quick preview wrapping', () => {
  // A long URL or a minified tool result otherwise runs past the bubble and the whole panel scrolls sideways.
  it('wraps unbroken text inside the outcome block and every message bubble', async () => {
    const component = await mountSuspended(Subagents)
    await flushPromises()
    await component.findAll('button[title="Quick preview"]')[0]!.trigger('click')
    await until(() => document.body.querySelectorAll('[data-slot="sheet-content"] .whitespace-pre-wrap').length > 1)

    const bubbles = [...document.body.querySelectorAll('[data-slot="sheet-content"] .whitespace-pre-wrap')]
    // The outcome block plus at least one transcript message.
    expect(bubbles.length).toBeGreaterThan(1)
    for (const b of bubbles) expect([...b.classList]).toContain('break-words')
  })
})

describe('Subagents — pagination', () => {
  it('Next/Prev move the offset and the page label follows x-total-count', async () => {
    totalCount = 42 // 3 pages at pageSize 20
    const component = await mountSuspended(Subagents)
    await flushPromises()

    // rangeEnd is page-arithmetic (min(page × 20, total)), independent of how
    // many rows the stub actually returned.
    expect(component.text()).toContain('Showing 1–20 of 42')
    expect(component.text()).toContain('Page 1 of 3')
    expect(component.findAll('button').find(b => b.text() === 'Prev')!.attributes('disabled')).toBeDefined()

    await component.findAll('button').find(b => b.text() === 'Next')!.trigger('click')
    // page → offset lives in the `url` computed; the watch turns the change
    // into a refetch, so wait for the captured offset rather than asserting
    // synchronously.
    await vi.waitFor(() => expect(capturedQueries.at(-1)!.offset).toBe('20'))
    expect(component.text()).toContain('Page 2 of 3')

    // Both pager buttons are disabled while the refetch is in flight; wait for
    // Prev to re-arm before clicking (a trigger on a disabled button no-ops).
    const prevBtn = component.findAll('button').find(b => b.text() === 'Prev')!
    await vi.waitFor(() => expect(prevBtn.attributes('disabled')).toBeUndefined())
    await prevBtn.trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)!.offset).toBe('0'))
    expect(component.text()).toContain('Page 1 of 3')
  })

  it('committing a filter resets to page 1', async () => {
    totalCount = 42
    const component = await mountSuspended(Subagents)
    await flushPromises()

    await component.findAll('button').find(b => b.text() === 'Next')!.trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)!.offset).toBe('20'))

    const input = component.find('input[aria-label="Filter query"]')
    await input.setValue('status:COMPLETED')
    await input.trigger('keydown', { key: 'Enter' })
    await vi.waitFor(() => expect(capturedQueries.at(-1)!.offset).toBe('0'))
    expect(capturedQueries.at(-1)!.status).toBe('COMPLETED')
    expect(component.text()).toContain('Page 1 of 3')
  })
})

function groupHeaders(component: Awaited<ReturnType<typeof mountSuspended>>) {
  return component.findAll('th[scope="rowgroup"]').map((th: { text: () => string }) => th.text())
}

describe('Subagents — grouping by parent conversation', () => {
  it('requests sort=conversation desc by default and groups the page', async () => {
    listRows = [run({ id: 30, parentConversationId: 9 }), run({ id: 21 }), run({ id: 20 })]
    totalCount = 3
    const component = await mountSuspended(Subagents)
    await flushPromises()

    expect(capturedQueries[0]).toMatchObject({ sort: 'conversation', dir: 'desc' })
    expect(groupHeaders(component)).toEqual(['Conversation #9', 'Conversation #5'])
  })

  it('repeats the group header when a conversation continues onto the next page', async () => {
    totalCount = 22
    listRows = [run({ id: 30, parentConversationId: 9 }), run({ id: 21 }), run({ id: 20 })]
    const component = await mountSuspended(Subagents)
    await flushPromises()
    expect(groupHeaders(component)).toEqual(['Conversation #9', 'Conversation #5'])

    listRows = [run({ id: 19 }), run({ id: 10, parentConversationId: 3 })]
    await component.findAll('button').find(b => b.text() === 'Next')!.trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)!.offset).toBe('20'))
    expect(capturedQueries.at(-1)).toMatchObject({ sort: 'conversation', dir: 'desc' })
    await vi.waitFor(() => expect(groupHeaders(component)).toEqual(['Conversation #5', 'Conversation #3']))
  })

  it('renders the flat table under another column sort and groups again on Conversation', async () => {
    listRows = [run({ id: 30, parentConversationId: 9 }), run({ id: 21 })]
    const component = await mountSuspended(Subagents)
    await flushPromises()
    expect(groupHeaders(component)).toHaveLength(2)

    await component.findAll('button').find(b => b.text().startsWith('Started'))!.trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ sort: 'started' }))
    await vi.waitFor(() => expect(groupHeaders(component)).toEqual([]))
    expect(component.text()).toContain('#30')

    await component.findAll('button').find(b => b.text().startsWith('Conversation'))!.trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ sort: 'conversation', dir: 'desc' }))
    await vi.waitFor(() => expect(groupHeaders(component)).toEqual(['Conversation #9', 'Conversation #5']))
  })

  it('groups only once the conversation-sorted rows have arrived, not over rows still in another order', async () => {
    listRows = [run({ id: 30, parentConversationId: 9 }), run({ id: 21 }), run({ id: 29, parentConversationId: 9 }), run({ id: 20 })]
    const component = await mountSuspended(Subagents)
    await flushPromises()
    await component.findAll('button').find(b => b.text().startsWith('Started'))!.trigger('click')
    await vi.waitFor(() => expect(groupHeaders(component)).toEqual([]))

    const release = gateList(query => query.sort === 'conversation')
    await component.findAll('button').find(b => b.text().startsWith('Conversation'))!.trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ sort: 'conversation' }))
    await flushPromises()
    expect(groupHeaders(component)).toEqual([])

    listRows = [run({ id: 30, parentConversationId: 9 }), run({ id: 29, parentConversationId: 9 }), run({ id: 21 }), run({ id: 20 })]
    release()
    await vi.waitFor(() => expect(groupHeaders(component)).toEqual(['Conversation #9', 'Conversation #5']))
  })
})

describe('Subagents — parent conversation filter', () => {
  it('applies the filter from the Conversation column control', async () => {
    totalCount = 42
    const component = await mountSuspended(Subagents)
    await flushPromises()

    await component.findAll('button').find(b => b.text() === 'Next')!.trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)!.offset).toBe('20'))

    await component.find('button[aria-label="Show only runs from conversation #5"]').trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ parentConversationId: '5', offset: '0' }))
    expect(component.find('button[aria-label="Clear conversation filter"]').exists()).toBe(true)
    // Already filtered to #5, so the control that would apply it again is gone.
    expect(component.find('button[aria-label="Show only runs from conversation #5"]').exists()).toBe(false)
  })

  it('keeps a deep-link filter when an unrelated token is committed', async () => {
    routeQuery.value = { parentConversationId: '5' }
    const component = await mountSuspended(Subagents)
    await flushPromises()

    await commitFilter(component, 'status:COMPLETED')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ status: 'COMPLETED', parentConversationId: '5' }))
  })

  it('clearing the conversation chip also drops the bar token, so the next bar edit does not restore the filter', async () => {
    const component = await mountSuspended(Subagents)
    await flushPromises()
    await commitFilter(component, 'parentConversation:5')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ parentConversationId: '5' }))

    await component.find('button[aria-label="Clear conversation filter"]').trigger('click')
    expect(component.find('button[aria-label="Remove filter parentConversation: 5"]').exists()).toBe(false)

    await commitFilter(component, 'status:COMPLETED')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ status: 'COMPLETED' }))
    expect(capturedQueries.at(-1)).not.toHaveProperty('parentConversationId')
  })

  it('a column funnel replaces a conversation filter typed in the bar, and a later bar edit keeps the funnel\'s', async () => {
    listRows = [run(), run({ id: 12, parentConversationId: 8, childConversationId: 7 })]
    const component = await mountSuspended(Subagents)
    await flushPromises()
    await commitFilter(component, 'parentConversation:5')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ parentConversationId: '5' }))

    await component.find('button[aria-label="Show only runs from conversation #8"]').trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ parentConversationId: '8' }))

    await commitFilter(component, 'status:COMPLETED')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ status: 'COMPLETED', parentConversationId: '8' }))
  })

  it('moves focus to the clear control when the funnel that held it applies its filter', async () => {
    const component = await mountSuspended(Subagents, { attachTo: document.body })
    await flushPromises()
    const funnel = component.find('button[aria-label="Show only runs from conversation #5"]')
    const funnelEl = funnel.element as HTMLButtonElement
    funnelEl.focus()

    await funnel.trigger('click')
    await vi.waitFor(() => expect(document.activeElement?.getAttribute('aria-label')).toBe('Clear conversation filter'))
    component.unmount()
  })

  it('moves focus to the filter query input when the chip that held it clears the filter (JCLAW-1210)', async () => {
    const component = await mountSuspended(Subagents, { attachTo: document.body })
    await flushPromises()
    await component.find('button[aria-label="Show only runs from conversation #5"]').trigger('click')
    const clear = await vi.waitFor(() => {
      const el = component.find('button[aria-label="Clear conversation filter"]')
      expect(el.exists()).toBe(true)
      return el
    })
    ;(clear.element as HTMLButtonElement).focus()

    await clear.trigger('click')
    await vi.waitFor(() => expect(document.activeElement?.getAttribute('aria-label')).toBe('Filter query'))
    component.unmount()
  })

  it('ignores a list response that lands after a newer request for another view', async () => {
    totalCount = 42
    let staleServed = false
    rowsFor = (query) => {
      if (query.offset !== '20') return listRows
      staleServed = true
      return [run({ id: 40, parentConversationId: 9, childAgentName: 'stale-page-child' })]
    }
    const component = await mountSuspended(Subagents)
    await flushPromises()

    const release = gateList(query => query.offset === '20')
    await component.findAll('button').find(b => b.text() === 'Next')!.trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)!.offset).toBe('20'))
    await component.find('button[aria-label="Show only runs from conversation #5"]').trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ parentConversationId: '5', offset: '0' }))
    await flushPromises()

    release()
    await vi.waitFor(() => expect(staleServed).toBe(true))
    for (let i = 0; i < 5; i++) await flushPromises()
    await new Promise(resolve => setTimeout(resolve, 20))
    expect(component.text()).not.toContain('stale-page-child')
    expect(component.text()).toContain('main-sub-abc')
  })

  it('removing the parentConversation token from the bar clears the filter (JCLAW-1208)', async () => {
    const component = await mountSuspended(Subagents)
    await flushPromises()

    await commitFilter(component, 'parentConversation:5')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).toMatchObject({ parentConversationId: '5' }))
    expect(component.find('button[aria-label="Clear conversation filter"]').exists()).toBe(true)

    await component.find('button[aria-label="Remove filter parentConversation: 5"]').trigger('click')
    await vi.waitFor(() => expect(capturedQueries.at(-1)).not.toHaveProperty('parentConversationId'))
    expect(component.find('button[aria-label="Clear conversation filter"]').exists()).toBe(false)
  })
})

describe('Subagents — empty-state landing', () => {
  it('shows the welcome landing and hides the chrome when there are no runs and no filter', async () => {
    listRows = []
    totalCount = 0
    const component = await mountSuspended(Subagents)
    await flushPromises()

    // Welcome copy + link to chat.
    expect(component.text()).toContain('No subagent runs yet')
    expect(component.find('a[href="/chat"]').exists()).toBe(true)

    // Chrome is hidden: no filter input, no Delete buttons, no pager.
    expect(component.find('input[aria-label="Filter query"]').exists()).toBe(false)
    expect(component.findAll('button').some(b => b.text().startsWith('Delete'))).toBe(false)
    expect(component.findAll('button').some(b => b.text() === 'Prev' || b.text() === 'Next')).toBe(false)
  })

  it('keeps the filter bar + "no matches" message when a filter yields zero rows', async () => {
    // A URL-driven parentConversation filter counts as active, so this is the
    // "filtered to nothing" case — not the first-run landing.
    routeQuery.value = { parentConversationId: '5' }
    listRows = []
    totalCount = 0
    const component = await mountSuspended(Subagents)
    await flushPromises()

    expect(component.text()).not.toContain('No subagent runs yet')
    expect(component.text()).toContain('No subagent runs matching filters')
    expect(component.find('input[aria-label="Filter query"]').exists()).toBe(true)
  })
})

describe('Subagents — delete all that fails', () => {
  it('says why instead of doing nothing', async () => {
    const off = registerEndpoint('/api/subagent-runs', {
      method: 'DELETE',
      handler: async (event) => {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, 502)
        return '<html><body>Bad Gateway</body></html>'
      },
    })
    try {
      const component = await mountSuspended(Harness)
      await flushPromises()
      await component.findAll('button').find(b => b.text().startsWith('Delete all'))!.trigger('click')
      await flushPromises()
      const gateInput = document.body.querySelector<HTMLInputElement>('[role="dialog"] input[type="text"]')!
      gateInput.value = 'delete'
      gateInput.dispatchEvent(new Event('input', { bubbles: true }))
      await flushPromises()
      Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button')).find(b => (b.textContent ?? '').trim() === 'Delete 2')!.click()

      await vi.waitFor(() => expect(component.find('[data-testid="api-error"]').exists()).toBe(true))
      expect(component.find('[data-testid="api-error"]').text()).toContain('/api/subagent-runs')
    }
    finally {
      off()
    }
  })
})

describe('Subagents — a link that names one run (JF-339, D30)', () => {
  const panelText = () => document.body.querySelector('[data-slot="sheet-content"]')?.textContent ?? ''

  it('opens the named run\'s peek over the conversation\'s runs when the list holds it', async () => {
    routeQuery.value = { parentConversationId: '5', runId: '12' }
    const off = registerEndpoint('/api/conversations/7/messages', () => [
      { id: 9, role: 'user', content: 'rename the setting', createdAt: '2026-05-14T09:00:00Z' },
    ])
    onTestFinished(off)
    const component = await mountSuspended(Subagents)
    await vi.waitFor(() => expect(component.findComponent(PeekPanel).props('open')).toBe(true))
    await vi.waitFor(() => expect(panelText()).toContain('rename the setting'))
    expect(panelText()).toContain('main-sub-def')
    expect(panelText()).not.toContain('main-sub-abc')
    expect(runReads).toEqual([12])
    expect(component.findAll('button[title="Quick preview"]')).toHaveLength(2)
  })

  it('reads a run the list does not hold, then opens its peek', async () => {
    routeQuery.value = { parentConversationId: '5', runId: '11' }
    listRows = [run({ id: 12, childAgentName: 'main-sub-def', childConversationId: 7 })]
    const component = await mountSuspended(Subagents)
    await vi.waitFor(() => expect(component.findComponent(PeekPanel).props('open')).toBe(true))
    await vi.waitFor(() => expect(panelText()).toContain('main-sub-abc'))
    expect(runReads).toEqual([11, 11])
  })

  it('leaves the list alone when the named run is gone', async () => {
    routeQuery.value = { parentConversationId: '5', runId: '11' }
    listRows = []
    readRun = async (id, event) => {
      const { setResponseStatus } = await import('h3')
      setResponseStatus(event, 404)
      return { code: 'not_found', message: `Run ${id} not found.` }
    }
    const component = await mountSuspended(Subagents)
    await vi.waitFor(() => expect(runReads).toEqual([11]))
    await flushPromises()
    expect(component.findComponent(PeekPanel).props('open')).toBe(false)
  })

  it('opens nothing for a link with no run, or one that is not a run number', async () => {
    const queries: Array<Record<string, string>> = [{ parentConversationId: '5' }, { parentConversationId: '5', runId: 'abc' }, { runId: '-3' }]
    for (const query of queries) {
      routeQuery.value = query
      const component = await mountSuspended(Subagents)
      await flushPromises()
      expect(component.findComponent(PeekPanel).props('open'), JSON.stringify(query)).toBe(false)
      expect(runReads, JSON.stringify(query)).toEqual([])
      component.unmount()
    }
  })
})
