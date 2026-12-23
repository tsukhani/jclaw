import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import { getQuery } from 'h3'
import AgentWorkspaceManager from '~/components/agents/AgentWorkspaceManager.vue'
import type { WorkspaceEntry, WorkspaceListing } from '~/types/api'
import { formatSize } from '~/utils/format'
import { formatDateTime } from '~/utils/schedule'
import { until } from './until'

/**
 * Folder sizes and times, and the total, need a walk of the whole workspace, so the tree reads its
 * rows first (`sizes=false`) and counts apart: the rows show at once, the counts fill in when they
 * land, the rows refresh every 10 seconds and the counts once a minute.
 */
const REFRESH_MS = 10_000
const COUNT_MS = 60_000
const T = 1_763_380_800_000

function file(path: string, size = 1024): WorkspaceEntry {
  return { path, name: path.split('/').pop()!, kind: 'file', size, modified: T, protected: false, children: null }
}

function folder(path: string, size: number | null): WorkspaceEntry {
  return { path, name: path.split('/').pop()!, kind: 'dir', size, modified: size === null ? null : T, protected: false, children: null }
}

const ROWS: WorkspaceListing = { total: null, entries: [folder('docs', null), file('notes.md')] }
const COUNTED: WorkspaceListing = { total: 4096, entries: [folder('docs', 3072), file('notes.md')] }

interface Asked { counted: boolean, q?: string }

type Answer = (asked: Asked) => WorkspaceListing | Promise<WorkspaceListing>

/** Answers the rows read and the counted read apart, recording each in the order it arrived. */
function serve(agentId: number, rows: Answer, counted: Answer) {
  const requests: Asked[] = []
  registerEndpoint(`/api/agents/${agentId}/workspace-tree`, (event) => {
    const query = getQuery(event)
    const asked: Asked = { counted: query.sizes !== 'false', ...(typeof query.q === 'string' ? { q: query.q } : {}) }
    requests.push(asked)
    return asked.counted ? counted(asked) : rows(asked)
  })
  return requests
}

function deferred<T>() {
  let settleWith: (value: T) => void = () => {}
  const promise = new Promise<T>((resolve) => {
    settleWith = resolve
  })
  return { promise, resolve: (value: T) => settleWith(value) }
}

async function settle() {
  for (let i = 0; i < 4; i++) await flushPromises()
}

const hasRow = (component: VueWrapper, path: string) => component.find(`[data-testid="ws-row-${path}"]`).exists()
const sizeCell = (component: VueWrapper, path: string) => component.find(`[data-testid="ws-size-${path}"]`)
// Null until the row renders, so a wait on it does not throw before the first read lands.
const sizeText = (component: VueWrapper, path: string) => {
  const cell = sizeCell(component, path)
  return cell.exists() ? cell.text() : null
}
const modifiedCell = (component: VueWrapper, path: string) => component.find(`[data-testid="ws-modified-${path}"]`)
const totalText = (component: VueWrapper) => component.find('[data-testid="workspace-total"]').text()
const status = (component: VueWrapper) => component.find('[data-testid="workspace-status"]')

function rowPaths(component: VueWrapper) {
  return component.findAll('[data-testid^="ws-row-"]').map(r => r.attributes('data-testid')!.replace('ws-row-', ''))
}

describe('AgentWorkspaceManager rows first, counts apart', () => {
  beforeEach(() => {
    clearNuxtData()
    // performance.now() times the counts; until() keeps the real Date for its own deadline.
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'performance'] })
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('shows the rows before the folders are counted, then fills the counts in', async () => {
    const count = deferred<WorkspaceListing>()
    const requests = serve(31, () => ROWS, () => count.promise)

    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 31 } })
    await until(() => hasRow(component, 'docs'))

    expect(rowPaths(component)).toEqual(['docs', 'notes.md'])
    expect(sizeCell(component, 'docs').text()).toBe('…')
    expect(sizeCell(component, 'docs').attributes('aria-label')).toBe('Not counted yet')
    expect(modifiedCell(component, 'docs').text()).toBe('…')
    expect(sizeCell(component, 'notes.md').text()).toBe(formatSize(1024))
    expect(totalText(component)).toBe('Total …')
    expect(status(component).text()).toBe('Counting sizes…')
    expect(requests.map(asked => asked.counted).sort()).toEqual([false, true])

    count.resolve(COUNTED)
    await until(() => sizeText(component, 'docs') === formatSize(3072))

    expect(sizeCell(component, 'docs').attributes('aria-label')).toBeUndefined()
    expect(modifiedCell(component, 'docs').text()).toBe(formatDateTime(new Date(T).toISOString()))
    expect(totalText(component)).toBe(`Total ${formatSize(4096)}`)
    expect(status(component).exists()).toBe(false)
    component.unmount()
  })

  it('shows a count that lands first whole, and the rows read after it keeps its counts', async () => {
    const rows = deferred<WorkspaceListing>()
    serve(32, () => rows.promise, () => COUNTED)

    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 32 } })
    await until(() => hasRow(component, 'docs') && sizeText(component, 'docs') === formatSize(3072))
    rows.resolve(ROWS)
    await settle()

    expect(sizeCell(component, 'docs').text()).toBe(formatSize(3072))
    expect(totalText(component)).toBe(`Total ${formatSize(4096)}`)
    component.unmount()
  })

  it('refreshes the rows every 10 seconds and counts the folders once a minute', async () => {
    const requests = serve(33, () => ROWS, () => COUNTED)
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 33 } })
    await until(() => requests.length === 2 && sizeText(component, 'docs') === formatSize(3072))

    for (let tick = 1; tick < COUNT_MS / REFRESH_MS; tick++) {
      vi.advanceTimersByTime(REFRESH_MS)
      await until(() => requests.length === 2 + tick)
    }
    expect(requests.slice(2).map(asked => asked.counted)).toEqual([false, false, false, false, false])
    expect(sizeCell(component, 'docs').text()).toBe(formatSize(3072))
    expect(totalText(component)).toBe(`Total ${formatSize(4096)}`)

    vi.advanceTimersByTime(REFRESH_MS)
    await until(() => requests.length === 9)

    expect(requests.slice(7).map(asked => asked.counted).sort()).toEqual([false, true])
    component.unmount()
  })

  it('keeps a folder\'s last count through a rows refresh, and shows a new folder as not counted', async () => {
    let rowReads = 0
    const grown: WorkspaceListing = { total: null, entries: [folder('docs', null), folder('new', null), file('notes.md')] }
    serve(34, () => (++rowReads === 1 ? ROWS : grown), () => COUNTED)
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 34 } })
    await until(() => sizeText(component, 'docs') === formatSize(3072))

    vi.advanceTimersByTime(REFRESH_MS)
    await until(() => hasRow(component, 'new'))

    expect(sizeCell(component, 'docs').text()).toBe(formatSize(3072))
    expect(sizeCell(component, 'new').text()).toBe('…')
    expect(totalText(component)).toBe(`Total ${formatSize(4096)}`)
    expect(status(component).exists()).toBe(false)
    component.unmount()
  })

  it('never shows one agent\'s counts on another agent\'s rows', async () => {
    serve(36, () => ROWS, () => COUNTED)
    const held = deferred<WorkspaceListing>()
    serve(37, () => ROWS, () => held.promise)
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 36 } })
    await until(() => sizeText(component, 'docs') === formatSize(3072))

    await component.setProps({ agentId: 37 })
    await until(() => sizeText(component, 'docs') === '…')

    expect(totalText(component)).toBe('Total …')
    held.resolve({ total: 100, entries: [folder('docs', 50), file('notes.md', 50)] })
    await until(() => sizeText(component, 'docs') === formatSize(50))
    expect(totalText(component)).toBe(`Total ${formatSize(100)}`)
    component.unmount()
  })

  it('still shows the count when the pointer leaves the list while it runs', async () => {
    const count = deferred<WorkspaceListing>()
    const requests = serve(38, () => ROWS, () => count.promise)
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 38 } })
    await until(() => hasRow(component, 'docs'))

    const list = component.find('[data-testid="workspace-scroll"]')
    await list.trigger('pointerenter')
    await list.trigger('pointerleave')
    await until(() => requests.length === 3)
    expect(requests[2]!.counted).toBe(false)
    await settle()

    count.resolve(COUNTED)
    await until(() => sizeText(component, 'docs') === formatSize(3072))
    expect(totalText(component)).toBe(`Total ${formatSize(4096)}`)
    component.unmount()
  })

  it('sorts a folder not yet counted after the counted ones, either way', async () => {
    let rowReads = 0
    const grown: WorkspaceListing = { total: null, entries: [folder('docs', null), folder('new', null), file('notes.md')] }
    serve(39, () => (++rowReads === 1 ? ROWS : grown), () => COUNTED)
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 39 } })
    await until(() => sizeText(component, 'docs') === formatSize(3072))
    vi.advanceTimersByTime(REFRESH_MS)
    await until(() => hasRow(component, 'new'))

    await component.find('[data-testid="workspace-sort-size"]').trigger('click')
    expect(rowPaths(component)).toEqual(['docs', 'new', 'notes.md'])
    await component.find('[data-testid="workspace-sort-size"]').trigger('click')
    expect(rowPaths(component)).toEqual(['docs', 'new', 'notes.md'])
    component.unmount()
  })

  it('deleting a file before anything is counted leaves the total not counted', async () => {
    const count = deferred<WorkspaceListing>()
    let gone = false
    serve(40, () => (gone ? { total: null, entries: [folder('docs', null)] } : ROWS), () => count.promise)
    registerEndpoint('/api/agents/40/workspace-tree/notes.md', {
      method: 'DELETE',
      handler: () => {
        gone = true
        return { status: 'ok' }
      },
    })
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 40 } })
    await until(() => hasRow(component, 'notes.md'))

    await component.find('[data-testid="ws-delete-notes.md"]').trigger('click')
    await component.find('[data-testid="ws-delete-confirm-notes.md"]').trigger('click')
    await until(() => !hasRow(component, 'notes.md'))

    expect(totalText(component)).toBe('Total …')
    expect(sizeCell(component, 'docs').text()).toBe('…')
    component.unmount()
  })
})
