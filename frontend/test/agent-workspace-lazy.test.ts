import { describe, it, expect, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { getQuery, setResponseStatus, type H3Event } from 'h3'
import { isDeepStrictEqual } from 'node:util'
import AgentWorkspaceManager from '~/components/agents/AgentWorkspaceManager.vue'
import type { WorkspaceEntry, WorkspaceListing, WorkspaceMatches } from '~/types/api'
import { formatSize } from '~/utils/format'
import { until } from './until'

/**
 * JF-658 — the tree loads one folder at a time: the root first, then each folder as it is opened,
 * and a poll re-reads the root with every open folder in one request. A folder whose entries are
 * not loaded carries `children: null`. The root's rows (`rows: true`) and its count go as two reads
 * (agent-workspace-counts.test.ts), and a poll sends the rows read.
 */
const REFRESH_MS = 10_000
const COUNT_MS = 60_000

function file(path: string, size = 1024): WorkspaceEntry {
  return { path, name: path.split('/').pop()!, kind: 'file', size, modified: 1_763_380_800_000, protected: false, children: null }
}

function folder(path: string, size: number, children: WorkspaceEntry[] | null = null): WorkspaceEntry {
  return { path, name: path.split('/').pop()!, kind: 'dir', size, modified: 1_763_380_800_000, protected: false, children }
}

const ROOT: WorkspaceListing = { total: 4096, entries: [folder('docs', 3072), file('notes.md')] }
const DOCS: WorkspaceListing = { total: 3072, entries: [folder('docs/deep', 1024), file('docs/guide.md', 2048)] }
const DEEP: WorkspaceListing = { total: 1024, entries: [file('docs/deep/plan.md')] }
const BY_PATH: Record<string, WorkspaceListing> = { '': ROOT, 'docs': DOCS, 'docs/deep': DEEP }

interface Asked { path: string, open: string[], q?: string, rows?: true }

const ROOT_READS: Asked[] = [{ path: '', open: [], rows: true }, { path: '', open: [] }]

/** Answers each read of the tree, recording what it asked for. */
function serve(agentId: number, answer: (asked: Asked, event: H3Event) => unknown = asked => BY_PATH[asked.path]) {
  const requests: Asked[] = []
  registerEndpoint(`/api/agents/${agentId}/workspace-tree`, (event) => {
    const query = getQuery(event)
    const asked: Asked = {
      path: typeof query.path === 'string' ? query.path : '',
      open: ([] as unknown[]).concat(query.open ?? []).map(String),
      ...(typeof query.q === 'string' ? { q: query.q } : {}),
      ...(query.sizes === 'false' ? { rows: true as const } : {}),
    }
    requests.push(asked)
    return answer(asked, event)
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

const CLOSED = ['docs', 'notes.md']
const DOCS_OPEN = ['docs', 'docs/deep', 'docs/guide.md', 'notes.md']
const DEEP_OPEN = ['docs', 'docs/deep', 'docs/deep/plan.md', 'docs/guide.md', 'notes.md']

async function mount(agentId: number) {
  const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId } })
  await until(() => shows(component, CLOSED))
  return component
}

function rowPaths(component: VueWrapper) {
  return component.findAll('[data-testid^="ws-row-"]').map(r => r.attributes('data-testid')!.replace('ws-row-', ''))
}

function shows(component: VueWrapper, paths: string[]) {
  return isDeepStrictEqual(rowPaths(component), paths)
}

function folderButton(component: VueWrapper, path: string) {
  return component.find(`[data-testid="ws-row-${path}"] button[aria-expanded]`)
}

async function toggle(component: VueWrapper, path: string) {
  await folderButton(component, path).trigger('click')
}

afterEach(() => {
  vi.useRealTimers()
  const { _state, _resolve } = useConfirm()
  if (_state.open) _resolve(false)
})

describe('AgentWorkspaceManager — one folder at a time', () => {
  it('loads a folder\'s entries when it is opened, and shows it loading meanwhile', async () => {
    const docs = deferred<WorkspaceListing>()
    const requests = serve(70, asked => asked.path === 'docs' ? docs.promise : BY_PATH[asked.path])
    const component = await mount(70)
    expect(requests).toEqual(ROOT_READS)
    expect(rowPaths(component)).toEqual(CLOSED)

    await toggle(component, 'docs')
    await until(() => isDeepStrictEqual(requests.at(-1), { path: 'docs', open: [] }))
    expect(requests.at(-1)).toEqual({ path: 'docs', open: [] })
    expect(folderButton(component, 'docs').attributes('aria-busy')).toBe('true')
    expect(component.find('[data-testid="ws-pending-docs"]').exists()).toBe(true)
    expect(rowPaths(component)).toEqual(CLOSED)

    docs.resolve(DOCS)
    await until(() => shows(component, DOCS_OPEN))
    expect(rowPaths(component)).toEqual(DOCS_OPEN)
    expect(folderButton(component, 'docs').attributes('aria-busy')).toBeUndefined()
    expect(component.find('[data-testid="ws-pending-docs"]').exists()).toBe(false)
  })

  it('reopens a folder it has already loaded without asking again', async () => {
    const requests = serve(71)
    const component = await mount(71)
    await toggle(component, 'docs')
    await until(() => shows(component, DOCS_OPEN))
    await toggle(component, 'docs')
    await until(() => shows(component, CLOSED))
    expect(rowPaths(component)).toEqual(CLOSED)

    await toggle(component, 'docs')
    await settle()

    expect(rowPaths(component)).toEqual(DOCS_OPEN)
    expect(requests).toEqual([...ROOT_READS, { path: 'docs', open: [] }])
  })

  it('closes a folder it could not read and says why, and tries again when it is reopened', async () => {
    const requests = serve(72, (asked, event) => {
      if (asked.path !== 'docs') return ROOT
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error', message: 'Could not read the workspace: denied' }
    })
    const component = await mount(72)

    await toggle(component, 'docs')
    await until(() => component.find('[data-testid="api-error"]').exists())

    expect(folderButton(component, 'docs').attributes('aria-expanded')).toBe('false')
    expect(component.find('[data-testid="api-error"]').text()).toContain('Could not read the workspace: denied')
    expect(rowPaths(component)).toEqual(CLOSED)

    // ofetch retries a GET that got a 500 once, so the count of reads per open is its, not ours.
    const readsSoFar = requests.length
    await toggle(component, 'docs')
    await until(() => requests.length > readsSoFar)
    expect(requests.length).toBeGreaterThan(readsSoFar)
    expect(requests.at(-1)).toEqual({ path: 'docs', open: [] })
  })

  it('re-reads the root with every open folder in one request on each poll', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    const refreshed: WorkspaceListing = {
      total: 5120,
      entries: [
        folder('docs', 4096, [
          folder('docs/deep', 2048, [file('docs/deep/new.md'), file('docs/deep/plan.md')]),
          file('docs/guide.md', 2048),
        ]),
        file('notes.md'),
      ],
    }
    const requests = serve(73, asked => asked.path === '' && asked.open.length ? refreshed : BY_PATH[asked.path])
    const component = await mount(73)
    await toggle(component, 'docs')
    await until(() => shows(component, DOCS_OPEN))
    await toggle(component, 'docs/deep')
    await until(() => shows(component, DEEP_OPEN))

    vi.advanceTimersByTime(REFRESH_MS)
    const polled = ['docs', 'docs/deep', 'docs/deep/new.md', 'docs/deep/plan.md', 'docs/guide.md', 'notes.md']
    await until(() => shows(component, polled))

    expect(requests.at(-1)).toEqual({ path: '', open: ['docs', 'docs/deep'], rows: true })
    expect(rowPaths(component)).toEqual(polled)
    expect(component.find('[data-testid="workspace-total"]').text()).toBe(`Total ${formatSize(5120)}`)
  })

  it('asks for no folder inside a closed one, and brings it back open when its folder reopens', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    const docsWithDeep: WorkspaceListing = { total: 3072, entries: [folder('docs/deep', 1024, DEEP.entries), file('docs/guide.md', 2048)] }
    // Only its total differs from the first read, so a wait can see the poll's answer land.
    const polled: WorkspaceListing = { ...ROOT, total: 5120 }
    let rootReads = 0
    const requests = serve(74, (asked) => {
      if (asked.path === '' && !asked.rows) return ROOT
      if (asked.path === '') return ++rootReads === 1 ? ROOT : polled
      return asked.path === 'docs' && asked.open.includes('docs/deep') ? docsWithDeep : BY_PATH[asked.path]
    })
    const component = await mount(74)
    await toggle(component, 'docs')
    await until(() => shows(component, DOCS_OPEN))
    await toggle(component, 'docs/deep')
    await until(() => shows(component, DEEP_OPEN))
    await toggle(component, 'docs')
    await until(() => shows(component, CLOSED))

    vi.advanceTimersByTime(REFRESH_MS)
    await until(() => component.find('[data-testid="workspace-total"]').text() === `Total ${formatSize(5120)}`)
    expect(requests.at(-1)).toEqual({ path: '', open: [], rows: true })

    await toggle(component, 'docs')
    await until(() => shows(component, DEEP_OPEN))
    expect(requests.at(-1)).toEqual({ path: 'docs', open: ['docs/deep'] })
    expect(rowPaths(component)).toEqual(DEEP_OPEN)
  })

  it('keeps an open folder\'s rows when a poll sent before it opened comes back without them', async () => {
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    const poll = deferred<WorkspaceListing>()
    let reads = 0
    const requests = serve(75, (asked) => {
      if (asked.path !== '' || !asked.rows) return BY_PATH[asked.path]
      reads += 1
      return reads === 1 ? ROOT : poll.promise
    })
    const component = await mount(75)

    vi.advanceTimersByTime(REFRESH_MS)
    await until(() => requests.length >= 3)
    expect(requests.at(-1)).toEqual({ path: '', open: [], rows: true })
    await toggle(component, 'docs')
    await until(() => shows(component, DOCS_OPEN))
    expect(rowPaths(component)).toEqual(DOCS_OPEN)

    poll.resolve(ROOT)
    await settle()

    expect(rowPaths(component)).toEqual(DOCS_OPEN)
    expect(requests).toEqual([...ROOT_READS, { path: '', open: [], rows: true }, { path: 'docs', open: [] }])
  })

  it('re-runs the search, not the tree, once a minute while a filter is typed', async () => {
    // performance.now() times the search's minute; until() keeps the real Date for its own deadline.
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'performance'] })
    const matches: WorkspaceMatches = { total: 4096, entries: [file('notes.md')], matches: 1, shown: 1 }
    const requests = serve(76, asked => asked.q ? matches : BY_PATH[asked.path])
    const component = await mount(76)
    await component.find('[data-testid="workspace-filter"]').setValue('notes')
    await until(() => isDeepStrictEqual(rowPaths(component), ['notes.md']))
    const searched = [...ROOT_READS, { path: '', open: [], q: 'notes' }]
    expect(requests).toEqual(searched)

    for (let tick = 1; tick < COUNT_MS / REFRESH_MS; tick++) vi.advanceTimersByTime(REFRESH_MS)
    await settle()
    expect(requests).toEqual(searched)

    vi.advanceTimersByTime(REFRESH_MS)
    await until(() => requests.length > searched.length)

    expect(requests).toEqual([...searched, { path: '', open: [], q: 'notes' }])
  })

  it('keeps a tick made in a search inside a folder the tree has not loaded, and deletes it from the sizes above it', async () => {
    const guide: WorkspaceMatches = { total: 4096, entries: [folder('docs', 3072, [file('docs/guide.md', 2048)])], matches: 1, shown: 1 }
    const reread = deferred<WorkspaceListing>()
    const reads = { rows: 0, counted: 0 }
    serve(77, (asked) => {
      if (asked.q) return guide
      const kind = asked.rows ? 'rows' : 'counted'
      reads[kind] += 1
      // The mount's and the reload's reads answer at once; the re-read after the delete is slow.
      return reads[kind] <= 2 ? ROOT : reread.promise
    })
    const deleted = vi.fn(() => ({ status: 'ok', path: 'docs/guide.md' }))
    registerEndpoint('/api/agents/77/workspace-tree/docs/guide.md', { method: 'DELETE', handler: deleted })
    const component = await mount(77)
    await component.find('[data-testid="workspace-select"]').trigger('click')
    await component.find('[data-testid="workspace-filter"]').setValue('guide')
    await vi.waitFor(() => expect(rowPaths(component)).toEqual(['docs', 'docs/guide.md']))
    await component.find<HTMLInputElement>('[data-testid="ws-select-docs/guide.md"]').setValue(true)
    await component.find('[data-testid="workspace-filter-clear"]').trigger('click')
    const summary = () => component.find('[data-testid="workspace-selection-summary"]').text()
    await until(() => shows(component, CLOSED) && summary() === '1 selected, 1 hidden from the list below')
    expect(summary()).toBe('1 selected, 1 hidden from the list below')

    await (component.vm as unknown as { reload: () => Promise<void> }).reload()
    await settle()
    expect(summary()).toBe('1 selected, 1 hidden from the list below')

    await component.find('[data-testid="workspace-delete-selected"]').trigger('click')
    await vi.waitFor(() => expect(useConfirm()._state.open).toBe(true))
    useConfirm()._resolve(true)
    await until(() => deleted.mock.calls.length > 0 && component.find('[data-testid="ws-size-docs"]').text() === formatSize(1024))

    expect(deleted).toHaveBeenCalledOnce()
    expect(component.find('[data-testid="ws-size-docs"]').text()).toBe(formatSize(1024))
    expect(component.find('[data-testid="workspace-total"]').text()).toBe(`Total ${formatSize(2048)}`)
    reread.resolve({ total: 2048, entries: [folder('docs', 1024), file('notes.md')] })
    await settle()
    expect(component.find('[data-testid="workspace-total"]').text()).toBe(`Total ${formatSize(2048)}`)
  })
})
