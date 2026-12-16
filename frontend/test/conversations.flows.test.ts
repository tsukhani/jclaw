import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import type { MockInstance } from 'vitest'
import { mountSuspended, registerEndpoint, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, nextTick } from 'vue'
import { clearNuxtData } from '#app'
import Conversations from '~/pages/conversations/index.vue'
import ConfirmDialog from '~/components/ConfirmDialog.vue'
import PeekPanel from '~/components/PeekPanel.vue'

/**
 * pages/conversations/index.vue flow coverage. The sibling
 * conversations.page.test.ts pins row/icon navigation and structural
 * rendering; this spec drives the still-uncovered flows:
 *
 *   - FilterBar commit → load() query params (q / name / channel / peer,
 *     agent-name → agentId resolution, an unknown agent listing nothing).
 *   - Pagination: Next/Prev drive offset + page label off x-total-count.
 *   - Selection: header select-all/deselect-all, row checkbox toggle, and
 *     the checkbox's click-stopPropagation (no row navigation).
 *   - Bulk delete: ConfirmDialog cancel skips the DELETE; confirm sends
 *     the selected ids and reloads.
 *   - Delete all: filter payload + human-readable filter echo in the
 *     dialog, type-'delete' gate, DELETE with the filter body.
 *   - Quick preview: fetches messages, renders roles + '(tool call)'
 *     placeholder in the PeekPanel; update:open closes it.
 *   - CSV export via the FilterBar export button (RFC-4180 quote doubling).
 */

const { navigateToMock } = vi.hoisted(() => ({
  navigateToMock: vi.fn().mockResolvedValue(undefined),
}))

mockNuxtImport('navigateTo', () => navigateToMock)

/** Mount with a sibling ConfirmDialog so confirm() flows render (the dialog
 *  reads useConfirm()'s module-singleton state; in prod it lives at app root). */
const Harness = defineComponent({
  setup() {
    return () => h('div', [h(Conversations), h(ConfirmDialog)])
  },
})

function convo(over: Record<string, unknown> = {}) {
  return {
    id: 101,
    agentId: 1,
    agentName: 'main',
    channelType: 'web',
    peerId: 'admin',
    messageCount: 2,
    preview: 'Hi there',
    parentConversationId: null,
    createdAt: '2026-06-29T10:00:00Z',
    updatedAt: '2026-06-29T10:05:00Z',
    ...over,
  }
}

let listRows: unknown[] = []
let pinnedRows: unknown[] = []
let totalCount = 0
let capturedQueries: Record<string, unknown>[] = []
let deleteBody: Record<string, unknown> | null = null

/**
 * The page fetches the paginated list (pinned=false), the pinned section
 * (pinned=true) and the running section (active=true) from the same path, so
 * the capture array interleaves all three. Only the first carries the
 * pagination and sort the assertions read.
 */
function lastListQuery(): Record<string, unknown> {
  return capturedQueries.filter(q => q.pinned !== 'true' && q.active !== 'true').at(-1)!
}

registerEndpoint('/api/agents', () => [
  { id: 1, name: 'main', enabled: true, isMain: true, modelProvider: 'openrouter', modelId: 'gpt-4.1' },
  { id: 2, name: 'helper', enabled: true, isMain: false, modelProvider: 'openrouter', modelId: 'gpt-4.1' },
])
registerEndpoint('/api/conversations', {
  method: 'GET',
  handler: async (event) => {
    const { getQuery } = await import('h3')
    const query = { ...getQuery(event) }
    capturedQueries.push(query)
    if (query.active === 'true') return []
    if (query.pinned === 'true') return pinnedRows
    event.node.res.setHeader('x-total-count', String(totalCount))
    return listRows
  },
})
registerEndpoint('/api/conversations', {
  method: 'DELETE',
  handler: async (event) => {
    const { readBody } = await import('h3')
    deleteBody = await readBody(event) as Record<string, unknown>
    return { status: 'ok' }
  },
})
registerEndpoint('/api/conversations/101/messages', () => [
  { id: 1, role: 'user', content: 'hello from user', createdAt: '2026-06-29T10:00:00Z' },
  { id: 2, role: 'assistant', content: 'assistant says hi', createdAt: '2026-06-29T10:01:00Z' },
  { id: 3, role: 'tool', content: '', createdAt: '2026-06-29T10:02:00Z' },
  { id: 4, role: 'user', messageKind: 'steer_ask', metadata: { text: 'Which runner does it use?' },
    content: 'The operator asked this while you were working. Answer it, then carry on with the task you were doing from '
      + 'where you left off, without restarting, changing or dropping it.\n\nQuestion: Which runner does it use?',
    createdAt: '2026-06-29T10:03:00Z' },
  { id: 5, role: 'user', messageKind: 'side_answer',
    metadata: { sideId: 9306, title: 'Find the hook', text: 'The deploy hook reloads nginx.' },
    content: 'From side conversation “Find the hook”:\n\nThe deploy hook reloads nginx.', createdAt: '2026-06-29T10:04:00Z' },
])

beforeEach(() => {
  clearNuxtData()
  localStorage.clear() // FilterBar saved views persist per storage key
  navigateToMock.mockClear()
  listRows = [convo(), convo({ id: 102, preview: 'Second one', peerId: 'bob' })]
  pinnedRows = []
  totalCount = 2
  capturedQueries = []
  deleteBody = null
})

afterEach(() => {
  // ConfirmDialog + PeekPanel teleport to <body>; drop leftovers so the
  // next test's body-wide queries don't match stale nodes.
  document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
  document.body.querySelectorAll('[data-slot="sheet-content"]').forEach(el => el.remove())
})

async function commitFilter(component: Awaited<ReturnType<typeof mountSuspended>>, query: string) {
  const input = component.find('input[aria-label="Filter query"]')
  await input.setValue(query)
  await input.trigger('keydown', { key: 'Enter' })
  await flushPromises()
}

describe('Conversations — filter commit drives load() params', () => {
  it('maps q/name/channel/peer filters and resolves the agent name to agentId', async () => {
    const component = await mountSuspended(Conversations)
    await flushPromises()
    const initialLoads = capturedQueries.length
    expect(initialLoads).toBeGreaterThanOrEqual(1)

    await commitFilter(component, 'q:morning channel:web agent:main peer:bob')
    expect(capturedQueries.length).toBeGreaterThan(initialLoads)

    const q = lastListQuery()
    expect(q.q).toBe('morning')
    expect(q.channel).toBe('web')
    expect(q.agentId).toBe('1') // 'main' resolved case-insensitively to id 1
    expect(q.peer).toBe('bob')
    expect(q.offset).toBe('0') // filter change resets to page 1
    expect(q.limit).toBe('20')
  })

  it('lists nothing, pinned rows included, and asks the server for none when no agent has the name', async () => {
    pinnedRows = [convo({ id: 103, preview: 'Pinned one', pinned: true })]
    const component = await mountSuspended(Conversations)
    await flushPromises()
    expect(component.find('[data-testid="pinned-conversations"]').exists()).toBe(true)
    const loadsBefore = capturedQueries.length

    await commitFilter(component, 'agent:ghost')

    expect(capturedQueries).toHaveLength(loadsBefore)
    expect(component.findAll('tbody tr').map(r => r.text())).toEqual(['No matching conversations'])
    expect(component.find('[data-testid="pinned-conversations"]').exists()).toBe(false)
  })

  it('offers no Delete all while no agent has the name', async () => {
    const component = await mountSuspended(Harness)
    await flushPromises()
    expect(component.findAll('button').map(b => b.text())).toContain('Delete all')

    await commitFilter(component, 'agent:ghost')

    expect(component.findAll('button').filter(b => b.text().startsWith('Delete all'))).toEqual([])
    expect(deleteBody).toBeNull()
  })
})

describe('Conversations — pagination', () => {
  it('Next/Prev move the offset and the page label follows x-total-count', async () => {
    totalCount = 42 // 3 pages at pageSize 20
    const component = await mountSuspended(Conversations)
    await flushPromises()

    // rangeEnd is page-arithmetic (min(page × 20, total)), independent of
    // how many rows the stub actually returned.
    expect(component.text()).toContain('Showing 1–20 of 42')
    expect(component.text()).toContain('Page 1 of 3')

    await component.findAll('button').find(b => b.text() === 'Next')!.trigger('click')
    await vi.waitFor(() => expect(lastListQuery().offset).toBe('20'))
    expect(component.text()).toContain('Page 2 of 3')

    // The async list stub resolves a beat after the offset capture, and both
    // pager buttons are disabled while load() is in flight — wait for Prev to
    // re-arm before clicking it (a trigger on a disabled button is a no-op).
    const prevBtn = component.findAll('button').find(b => b.text() === 'Prev')!
    await vi.waitFor(() => expect(prevBtn.attributes('disabled')).toBeUndefined())
    await prevBtn.trigger('click')
    await vi.waitFor(() => expect(lastListQuery().offset).toBe('0'))
    expect(component.text()).toContain('Page 1 of 3')
  })
})

describe('Conversations — selection + bulk delete', () => {
  it('select-all arms the Delete button with the count; deselect-all disarms it', async () => {
    const component = await mountSuspended(Conversations)
    await flushPromises()

    const headerCheckbox = component.find('thead input[type="checkbox"]')
    expect(headerCheckbox.exists()).toBe(true)

    await headerCheckbox.setValue(true)
    await nextTick()
    const deleteBtn = component.findAll('button').find(b => b.text().startsWith('Delete') && !b.text().includes('all'))!
    expect(deleteBtn.text()).toBe('Delete 2')
    expect(deleteBtn.attributes('disabled')).toBeUndefined()

    await headerCheckbox.setValue(false)
    await nextTick()
    expect(deleteBtn.text()).toBe('Delete')
    expect(deleteBtn.attributes('disabled')).toBeDefined()
  })

  it('row checkbox click does not trigger row navigation (stopPropagation)', async () => {
    const component = await mountSuspended(Conversations)
    await flushPromises()

    // The checkbox intercepts click so the row-level navigate-to-chat
    // handler must not fire. (Selection side-effects of the click are
    // covered separately below — jsdom's activation behavior on a
    // dispatched click also fires change.)
    await component.find('tbody tr input[type="checkbox"]').trigger('click')
    expect(navigateToMock).not.toHaveBeenCalled()
  })

  it('row checkbox change toggles the id in and out of the selection', async () => {
    const component = await mountSuspended(Conversations)
    await flushPromises()

    const rowCheckbox = component.find('tbody tr input[type="checkbox"]')
    await rowCheckbox.setValue(true)
    await nextTick()
    const deleteBtn = component.findAll('button').find(b => b.text().startsWith('Delete') && !b.text().includes('all'))!
    expect(deleteBtn.text()).toBe('Delete 1')

    // Toggling again removes the id from the selection.
    await rowCheckbox.setValue(false)
    await nextTick()
    expect(deleteBtn.text()).toBe('Delete')
  })

  it('cancel on the confirm dialog skips the DELETE', async () => {
    const component = await mountSuspended(Harness)
    await flushPromises()

    await component.find('thead input[type="checkbox"]').setValue(true)
    await nextTick()
    await component.findAll('button').find(b => b.text() === 'Delete 2')!.trigger('click')
    await flushPromises()

    const cancelBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === 'Cancel')
    expect(cancelBtn).toBeTruthy()
    cancelBtn!.click()
    await flushPromises()
    await flushPromises()

    expect(deleteBody).toBeNull()
  })

  it('confirm sends DELETE with the selected ids and reloads the list', async () => {
    const component = await mountSuspended(Harness)
    await flushPromises()
    const loadsBefore = capturedQueries.length

    await component.find('thead input[type="checkbox"]').setValue(true)
    await nextTick()
    await component.findAll('button').find(b => b.text() === 'Delete 2')!.trigger('click')
    await flushPromises()

    const dialog = document.body.querySelector('[role="dialog"]')
    expect(dialog?.textContent).toContain('Delete 2 conversations')
    const confirmBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === 'Delete')
    expect(confirmBtn).toBeTruthy()
    confirmBtn!.click()
    await vi.waitFor(() => expect(deleteBody).not.toBeNull())
    await flushPromises()

    expect([...(deleteBody!.ids as number[])].sort((a, b) => a - b)).toEqual([101, 102])
    expect(capturedQueries.length).toBeGreaterThan(loadsBefore) // reloaded
  })
})

describe('Conversations — delete all with filter scope', () => {
  it('echoes the active filters in the dialog and DELETEs with the filter payload', async () => {
    const component = await mountSuspended(Harness)
    await flushPromises()

    await commitFilter(component, 'channel:web agent:main peer:bob name:hi')

    const deleteAllBtn = component.findAll('button').find(b => b.text().startsWith('Delete all'))!
    expect(deleteAllBtn.text()).toBe('Delete all matching')
    await deleteAllBtn.trigger('click')
    await flushPromises()

    const dialog = document.body.querySelector('[role="dialog"]')
    expect(dialog).toBeTruthy()
    // Human-readable echo of every active filter, so the operator sees the
    // scope before typing the gate word.
    expect(dialog!.textContent).toContain('channel:web')
    expect(dialog!.textContent).toContain('agent:main')
    expect(dialog!.textContent).toContain('peer:bob')
    expect(dialog!.textContent).toContain('name:hi')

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

    // The server-side filter mirrors the UI filters, with the agent name
    // resolved to its id.
    expect(deleteBody!.filter).toEqual({ channel: 'web', agentId: 1, peer: 'bob', name: 'hi' })
  })

  it('carries the q keyword into the delete payload', async () => {
    // The dialog quotes the q-narrowed total. A payload without q would delete
    // every row the other filters match instead of the keyword-matched subset.
    const component = await mountSuspended(Harness)
    await flushPromises()

    await commitFilter(component, 'q:invoice channel:web')
    await component.findAll('button').find(b => b.text().startsWith('Delete all'))!.trigger('click')
    await flushPromises()

    const gateInput = document.body.querySelector<HTMLInputElement>('[role="dialog"] input[type="text"]')
    gateInput!.value = 'delete'
    gateInput!.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()
    Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === 'Delete 2')!.click()
    await vi.waitFor(() => expect(deleteBody).not.toBeNull())

    expect(deleteBody!.filter).toEqual({ q: 'invoice', channel: 'web' })
  })
})

describe('Conversations — starred filter scope', () => {
  it('narrows every list and carries into the delete-all payload', async () => {
    const component = await mountSuspended(Harness)
    await flushPromises()
    capturedQueries = []

    await commitFilter(component, 'starred:true')

    // A starred filter that reached only the paginated list would leave
    // unstarred conversations pinned or running above it, contradicting the chip.
    const starred = capturedQueries.filter(q => q.starred === 'true')
    expect(starred.map(q => `${q.pinned}/${q.active}`).sort()).toEqual(['false/false', 'true/false', 'undefined/true'])

    // Delete-all quotes the filtered count, so its payload has to carry the
    // same narrowing or it deletes far more than the dialog said it would.
    await component.findAll('button').find(b => b.text().startsWith('Delete all'))!.trigger('click')
    await flushPromises()
    const gateInput = document.body.querySelector<HTMLInputElement>('[role="dialog"] input[type="text"]')
    gateInput!.value = 'delete'
    gateInput!.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()
    Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === 'Delete 2')!.click()
    await vi.waitFor(() => expect(deleteBody).not.toBeNull())

    expect(deleteBody!.filter).toEqual({ starred: true })
  })

  it('reads starred:false as the unstarred set rather than as truthy', async () => {
    const component = await mountSuspended(Conversations)
    await flushPromises()
    capturedQueries = []

    await commitFilter(component, 'starred:false')

    expect(lastListQuery().starred).toBe('false')
  })
})

describe('Conversations — side conversations (JF-233)', () => {
  it('narrows every list to side conversations with side:true and carries it into the delete-all payload', async () => {
    const component = await mountSuspended(Harness)
    await flushPromises()
    capturedQueries = []

    await commitFilter(component, 'side:true')

    const sides = capturedQueries.filter(q => q.side === 'true')
    expect(sides.map(q => `${q.pinned}/${q.active}`).sort()).toEqual(['false/false', 'true/false', 'undefined/true'])

    await component.findAll('button').find(b => b.text().startsWith('Delete all'))!.trigger('click')
    await flushPromises()
    const gateInput = document.body.querySelector<HTMLInputElement>('[role="dialog"] input[type="text"]')
    gateInput!.value = 'delete'
    gateInput!.dispatchEvent(new Event('input', { bubbles: true }))
    await flushPromises()
    Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button'))
      .find(b => (b.textContent ?? '').trim() === 'Delete 2')!.click()
    await vi.waitFor(() => expect(deleteBody).not.toBeNull())

    expect(deleteBody!.filter).toEqual({ side: true })
  })

  it('reads side:false as the conversations that are no side, and sends no side constraint without the chip', async () => {
    const component = await mountSuspended(Conversations)
    await flushPromises()
    expect(lastListQuery().side).toBeUndefined()
    capturedQueries = []

    await commitFilter(component, 'side:false')

    expect(lastListQuery().side).toBe('false')
  })

  it('names the conversation each side started from, and says when that one was deleted', async () => {
    listRows = [
      convo({ id: 101, preview: 'Check the bindings', sideOf: { id: 90, title: 'Plan the migration', deleted: false } }),
      convo({ id: 102, preview: 'Price the rooms', sideOf: { id: 91, title: 'Trip to Penang', deleted: true } }),
      convo({ id: 103, preview: 'Plan the migration' }),
    ]
    totalCount = 3
    const component = await mountSuspended(Conversations)
    await flushPromises()

    const labels = component.findAll('[data-testid="side-of"]')
    expect(labels.map(l => l.text())).toEqual(['Side of “Plan the migration”', 'Side of “Trip to Penang” (deleted)'])
    // Only the title truncates, so "(deleted)" stays in view however narrow the column is.
    expect(labels.map(l => l.find('.truncate').attributes('title'))).toEqual(['Side of “Plan the migration”', 'Side of “Trip to Penang”'])
    expect(labels[1]!.find('.shrink-0').text()).toBe('(deleted)')
  })
})

describe('Conversations — server-side sort', () => {
  it('clicking a column header refetches with sort/dir params (manual sorting)', async () => {
    const component = await mountSuspended(Conversations)
    await flushPromises()

    // DataTable runs in manualSorting mode: a header click emits sort-change,
    // which load() turns into sort/dir query params. Click the Channel header.
    const channelHeader = component.findAll('th button').find(b => b.text().includes('Channel'))!
    expect(channelHeader).toBeTruthy()
    await channelHeader.trigger('click')
    await vi.waitFor(() => expect(lastListQuery().sort).toBe('channelType'))
    const firstDir = lastListQuery().dir
    expect(firstDir).toBeDefined()

    // A second click on the same column flips the direction (still server-side).
    await channelHeader.trigger('click')
    await vi.waitFor(() => expect(lastListQuery().dir).not.toBe(firstDir))
    expect(lastListQuery().sort).toBe('channelType')
    // Sort resets to page 1.
    expect(lastListQuery().offset).toBe('0')
  })
})

describe('Conversations — quick preview peek panel', () => {
  it('opens the panel with conversation meta, messages, and the (tool call) placeholder', async () => {
    const component = await mountSuspended(Conversations)
    await flushPromises()

    await component.find('button[title="Quick preview"]').trigger('click')
    await flushPromises()
    await nextTick()

    // PeekPanel teleports to <body> (Sheet). Scope to the sheet's own content:
    // the background table row still renders 'Hi there'/'web'/'main', so a
    // whole-body check would pass even with the panel's meta strip broken.
    const panelText = document.body.querySelector('[data-slot="sheet-content"]')?.textContent ?? ''
    expect(panelText).toContain('Hi there')
    expect(panelText).toContain('hello from user')
    expect(panelText).toContain('assistant says hi')
    // Empty tool-message content falls back to the placeholder.
    expect(panelText).toContain('(tool call)')
    // Meta strip shows channel/agent/peer/count.
    expect(panelText).toContain('web')
    expect(panelText).toContain('main')

    // No navigation happened — the preview button stops propagation so the
    // row-click handler (which would navigate to /chat) never fires.
    expect(navigateToMock).not.toHaveBeenCalled()

    // Closing via the panel's update:open contract flips the page's open
    // state off. (The sheet DOM may linger through reka-ui's presence
    // animation, which never completes in jsdom — the prop is the
    // reliable observable.)
    const panel = component.findComponent(PeekPanel)
    expect(panel.props('open')).toBe(true)
    panel.vm.$emit('update:open', false)
    await nextTick()
    expect(panel.props('open')).toBe(false)
  })
})

describe('Conversations — a steered request in the quick preview', () => {
  it('shows it in the operator\'s words under its form, as the chat does, not inside the framing the model was sent',
    async () => {
      const component = await mountSuspended(Conversations)
      await flushPromises()

      await component.find('button[title="Quick preview"]').trigger('click')
      await flushPromises()
      await nextTick()

      const panel = document.body.querySelector('[data-slot="sheet-content"]')!
      expect([...panel.querySelectorAll('[data-testid="message-steered"]')].map(s => s.textContent))
        .toEqual(['Asked during the reply'])
      expect([...panel.querySelectorAll('[data-testid="message-body-raw"]')].map(b => b.textContent!.trim()))
        .toEqual(['hello from user', 'assistant says hi', '(tool call)', 'Which runner does it use?',
          'The deploy hook reloads nginx.'])
    })

  it('shows a side\'s included answer under its side\'s label, as the chat does, never as the operator\'s words (JF-692)',
    async () => {
      const component = await mountSuspended(Conversations)
      await flushPromises()

      await component.find('button[title="Quick preview"]').trigger('click')
      await flushPromises()
      await nextTick()

      const panel = document.body.querySelector('[data-slot="sheet-content"]')!
      expect([...panel.querySelectorAll('[data-testid="message-included"]')].map(s => s.textContent))
        .toEqual(['Included from side conversation “Find the hook”'])
    })
})

describe('Conversations — quick preview wrapping', () => {
  // A long URL or a minified tool result otherwise runs past the bubble and the whole panel scrolls sideways.
  it('wraps unbroken text inside every message bubble', async () => {
    const component = await mountSuspended(Conversations)
    await flushPromises()
    await component.find('button[title="Quick preview"]').trigger('click')
    await flushPromises()
    await nextTick()

    const bubbles = [...document.body.querySelectorAll('[data-slot="sheet-content"] .whitespace-pre-wrap')]
    expect(bubbles.length).toBeGreaterThan(0)
    for (const b of bubbles) expect([...b.classList]).toContain('break-words')
  })
})

describe('Conversations — CSV export', () => {
  let capturedBlob: Blob | null
  let downloadName: string
  let clickSpy: MockInstance<() => void>

  beforeEach(() => {
    capturedBlob = null
    downloadName = ''
    URL.createObjectURL = vi.fn((b: Blob) => {
      capturedBlob = b
      return 'blob:conversations-test'
    }) as typeof URL.createObjectURL
    URL.revokeObjectURL = vi.fn() as typeof URL.revokeObjectURL
    clickSpy = vi.spyOn(HTMLElement.prototype, 'click')
      .mockImplementation(function (this: HTMLElement) {
        downloadName = (this as HTMLAnchorElement).download ?? ''
      })
  })

  afterEach(() => {
    clickSpy.mockRestore()
    delete (URL as Partial<typeof URL>).createObjectURL
    delete (URL as Partial<typeof URL>).revokeObjectURL
  })

  function blobText(b: Blob): Promise<string> {
    return new Promise((resolve, reject) => {
      const r = new FileReader()
      r.onload = () => resolve(String(r.result))
      r.onerror = () => reject(r.error ?? new Error('read failed'))
      r.readAsText(b)
    })
  }

  it('exports the loaded rows with quote-doubled previews via the FilterBar export button', async () => {
    listRows = [
      convo({ id: 101, preview: 'say "hi"', peerId: 'admin', messageCount: 3 }),
      convo({ id: 102, preview: 'plain', peerId: null }),
    ]
    const component = await mountSuspended(Conversations)
    await flushPromises()

    await component.find('button[title="Export"]').trigger('click')

    expect(capturedBlob).not.toBeNull()
    const csv = await blobText(capturedBlob!)
    const lines = csv.split('\n')
    expect(lines[0]).toBe('ID,Name,Channel,Agent,Peer,Messages,Created,Updated')
    // Embedded quotes doubled per RFC 4180; whole preview wrapped in quotes.
    expect(lines[1]).toBe('101,"say ""hi""",web,main,admin,3,2026-06-29T10:00:00Z,2026-06-29T10:05:00Z')
    // Null peer serializes as an empty cell.
    expect(lines[2]).toBe('102,"plain",web,main,,2,2026-06-29T10:00:00Z,2026-06-29T10:05:00Z')
    expect(downloadName).toBe('conversations.csv')
  })
})
