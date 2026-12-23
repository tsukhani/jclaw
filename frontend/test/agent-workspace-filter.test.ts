import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import { getQuery, setResponseStatus } from 'h3'
import { isDeepStrictEqual } from 'node:util'
import AgentWorkspaceManager from '~/components/agents/AgentWorkspaceManager.vue'
import type { WorkspaceEntry, WorkspaceListing, WorkspaceMatches } from '~/types/api'
import { formatSize } from '~/utils/format'
import { isTextFile, workspaceEntryStyle } from '~/utils/workspace-files'
import { until } from './until'

/**
 * The filter bar asks the server for the entries whose names match anywhere in the workspace
 * (JF-658) and shows each under its folders, opened; every row is coloured by kind: folders,
 * text files, binaries.
 */
function file(path: string, size = 10, isProtected = false): WorkspaceEntry {
  return { path, name: path.split('/').pop()!, kind: 'file', size, modified: 1_763_380_800_000, protected: isProtected, children: null }
}

function dir(path: string, children: WorkspaceEntry[]): WorkspaceEntry {
  return { path, name: path.split('/').pop()!, kind: 'dir', size: children.reduce((n, c) => n + (c.size ?? 0), 0), modified: 1_763_380_800_000, protected: false, children }
}

const LISTING: WorkspaceListing = {
  total: 60,
  entries: [
    dir('docs', [file('docs/guide.md'), file('docs/diagram.png'), dir('docs/deep', [file('docs/deep/guide-notes.txt')])]),
    file('archive.zip'),
    file('notes.md'),
    file('SOUL.md', 10, true),
  ],
}

async function settle() {
  for (let i = 0; i < 3; i++) await flushPromises()
}

// The query trails the input by a debounce; type, then let it elapse.
async function typeFilter(component: VueWrapper, text: string) {
  await component.find('[data-testid="workspace-filter"]').setValue(text)
  vi.advanceTimersByTime(400)
}

function found(entries: WorkspaceEntry[], matches: number, shown = matches): WorkspaceMatches {
  return { total: 60, entries, matches, shown }
}

// The server's answers, in its order: folders first, each group A to Z, folder sizes whole.
const GUIDE = found([{ ...dir('docs', [dir('docs/deep', [file('docs/deep/guide-notes.txt')]), file('docs/guide.md')]), size: 30 }], 2)
const SEARCHES: Record<string, WorkspaceMatches> = {
  'guide': GUIDE,
  'gui': GUIDE,
  'zip': found([file('archive.zip')], 1),
  'nothing-here': found([], 0),
}

function deferred<T>() {
  let settleWith: (value: T) => void = () => {}
  const promise = new Promise<T>((resolve) => {
    settleWith = resolve
  })
  return { promise, resolve: (value: T) => settleWith(value) }
}

function rowPaths(component: VueWrapper) {
  return component.findAll('[data-testid^="ws-row-"]').map(r => r.attributes('data-testid')!.replace('ws-row-', ''))
}

function shows(component: VueWrapper, paths: string[]) {
  return isDeepStrictEqual(rowPaths(component), paths)
}

function emptyText(component: VueWrapper) {
  const empty = component.find('[data-testid="workspace-empty"]')
  return empty.exists() ? empty.text() : null
}

const TREE = ['docs', 'archive.zip', 'notes.md', 'SOUL.md']
const GUIDE_ROWS = ['docs', 'docs/deep', 'docs/deep/guide-notes.txt', 'docs/guide.md']

describe('workspace entry style', () => {
  it('reads text files by extension or well-known name, case-insensitively', () => {
    for (const n of ['notes.md', 'data.JSON', 'run.sh', '.gitignore', 'Makefile', 'README', 'app.vue']) {
      expect(isTextFile(n), n).toBe(true)
    }
    for (const n of ['photo.png', 'archive.zip', 'clip.mp4', 'noext', '.DS_Store']) {
      expect(isTextFile(n), n).toBe(false)
    }
    expect(workspaceEntryStyle('dir', 'anything.md')).toBe('dir')
    expect(workspaceEntryStyle('file', 'a.md')).toBe('text')
    expect(workspaceEntryStyle('file', 'a.bin')).toBe('binary')
  })
})

describe('AgentWorkspaceManager filter and colours', () => {
  let queries: string[] = []

  beforeEach(() => {
    clearNuxtData()
    queries = []
    registerEndpoint('/api/agents/31/workspace-tree', (event) => {
      const q = getQuery(event).q
      if (typeof q !== 'string') return LISTING
      queries.push(q)
      return SEARCHES[q]
    })
    // Only the debounce is faked: flushPromises schedules itself on setTimeout too, so fake
    // timers must not swallow it — hence the explicit advance in typeFilter.
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
  })

  afterEach(() => {
    vi.useRealTimers()
  })

  it('colours folders, text files and binaries differently, with a distinct icon per kind', async () => {
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 31 } })
    await until(() => component.find('[data-testid="ws-row-docs"] [data-kind="dir"]').exists())

    const folder = component.find('[data-testid="ws-row-docs"] [data-kind="dir"]')
    const text = component.find('[data-testid="ws-row-notes.md"] [data-kind="text"]')
    const binary = component.find('[data-testid="ws-row-archive.zip"] [data-kind="binary"]')
    expect(folder.classes().some(c => c.startsWith('text-sky-'))).toBe(true)
    expect(text.classes().some(c => c.startsWith('text-emerald-'))).toBe(true)
    expect(binary.classes().some(c => c.startsWith('text-amber-'))).toBe(true)
    // Protected files are still coloured by kind; the badge carries the protection.
    expect(component.find('[data-testid="ws-row-SOUL.md"] [data-kind="text"]').exists()).toBe(true)
    component.unmount()
  })

  it('shows the server\'s matches under their folders, opened, and the tree again once cleared', async () => {
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 31 } })
    await until(() => shows(component, TREE))
    expect(rowPaths(component)).toEqual(TREE)

    await typeFilter(component, 'guide')
    await until(() => shows(component, GUIDE_ROWS))
    expect(rowPaths(component)).toEqual(GUIDE_ROWS)
    expect(component.find('[data-testid="ws-row-docs"] button').attributes('aria-expanded')).toBe('true')
    expect(component.find('[data-testid="ws-size-docs"]').text()).toBe(formatSize(30))

    await typeFilter(component, ' ZIP ')
    await until(() => shows(component, ['archive.zip']))
    expect(rowPaths(component)).toEqual(['archive.zip'])

    await typeFilter(component, 'nothing-here')
    await until(() => emptyText(component) === 'Nothing matches the filter.')
    expect(rowPaths(component)).toEqual([])
    expect(component.find('[data-testid="workspace-empty"]').text()).toBe('Nothing matches the filter.')
    expect(queries).toEqual(['guide', 'zip', 'nothing-here'])

    await component.find('[data-testid="workspace-filter-clear"]').trigger('click')
    await until(() => shows(component, TREE))
    expect(rowPaths(component)).toEqual(TREE)
    expect(queries).toHaveLength(3)
    component.unmount()
  })

  it('asks the server once for a burst of keystrokes', async () => {
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 31 } })
    await until(() => shows(component, TREE))
    const input = component.find('[data-testid="workspace-filter"]')
    await input.setValue('g')
    await input.setValue('gu')
    await input.setValue('gui')
    vi.advanceTimersByTime(250)
    await settle()
    expect(queries).toEqual([])
    expect(rowPaths(component)).toEqual(TREE)

    vi.advanceTimersByTime(100)
    await until(() => shows(component, GUIDE_ROWS))
    expect(queries).toEqual(['gui'])
    expect(rowPaths(component)).toEqual(GUIDE_ROWS)
    component.unmount()
  })

  it('says it is searching until the matches arrive', async () => {
    const reply = deferred<WorkspaceMatches>()
    registerEndpoint('/api/agents/33/workspace-tree', event => typeof getQuery(event).q === 'string' ? reply.promise : LISTING)
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 33 } })
    await until(() => shows(component, TREE))

    await typeFilter(component, 'guide')
    await until(() => emptyText(component) === 'Searching…')
    expect(rowPaths(component)).toEqual([])
    expect(component.find('[data-testid="workspace-empty"]').text()).toBe('Searching…')

    reply.resolve(GUIDE)
    await until(() => shows(component, GUIDE_ROWS))
    expect(rowPaths(component)).toEqual(GUIDE_ROWS)
    component.unmount()
  })

  it('never lets a slower earlier search replace a later one\'s matches', async () => {
    const slow = deferred<WorkspaceMatches>()
    registerEndpoint('/api/agents/34/workspace-tree', (event) => {
      const q = getQuery(event).q
      if (q === 'guide') return slow.promise
      return typeof q === 'string' ? SEARCHES[q] : LISTING
    })
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 34 } })
    await until(() => shows(component, TREE))

    await typeFilter(component, 'guide')
    await until(() => emptyText(component) === 'Searching…')
    await typeFilter(component, 'zip')
    await until(() => shows(component, ['archive.zip']))
    expect(rowPaths(component)).toEqual(['archive.zip'])

    slow.resolve(GUIDE)
    await settle()
    expect(rowPaths(component)).toEqual(['archive.zip'])
    component.unmount()
  })

  it('shows why a search failed, and the tree again once the filter is cleared', async () => {
    registerEndpoint('/api/agents/35/workspace-tree', (event) => {
      if (typeof getQuery(event).q !== 'string') return LISTING
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error', message: 'Could not read the workspace: denied' }
    })
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 35 } })
    await until(() => shows(component, TREE))

    await typeFilter(component, 'guide')
    await until(() => component.find('[data-testid="api-error"]').exists())
    expect(component.find('[data-testid="api-error"]').text()).toContain('Could not read the workspace: denied')
    expect(component.find('[data-testid="workspace-empty"]').exists()).toBe(false)

    await component.find('[data-testid="workspace-filter-clear"]').trigger('click')
    await until(() => !component.find('[data-testid="api-error"]').exists() && shows(component, TREE))
    expect(component.find('[data-testid="api-error"]').exists()).toBe(false)
    expect(rowPaths(component)).toEqual(TREE)
    component.unmount()
  })

  it('says how many matches the server left out', async () => {
    const two = found([file('a.log'), file('b.log')], 1500, 2)
    registerEndpoint('/api/agents/36/workspace-tree', event => typeof getQuery(event).q === 'string' ? two : LISTING)
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 36 } })
    await until(() => shows(component, TREE))

    await typeFilter(component, 'log')
    await until(() => shows(component, ['a.log', 'b.log']))

    expect(rowPaths(component)).toEqual(['a.log', 'b.log'])
    expect(component.find('[data-testid="workspace-row-cap"]').text())
      .toBe('Showing the first 2 of 1,500 matches. Narrow the filter to see the rest.')
    component.unmount()
  })

  it('caps the rendered rows of a huge folder and says how many are hidden', async () => {
    const many: WorkspaceListing = {
      total: 1500,
      entries: Array.from({ length: 1500 }, (_, i) => file(`bulk-${String(i).padStart(4, '0')}.log`, 1)),
    }
    const narrowed = found(many.entries.filter(entry => entry.name.includes('bulk-09')), 100)
    registerEndpoint('/api/agents/32/workspace-tree', event => typeof getQuery(event).q === 'string' ? narrowed : many)
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 32 } })
    await until(() => rowPaths(component).length === 1000)
    expect(rowPaths(component)).toHaveLength(1000)
    expect(component.find('[data-testid="workspace-row-cap"]').text())
      .toBe('Showing the first 1,000 of 1,500 rows. Collapse folders or use the filter to see the rest.')
    // The rows scroll inside a bounded viewport; the cap notice sits below it, always visible.
    const scroll = component.find('[data-testid="workspace-scroll"]')
    expect(scroll.classes()).toContain('overflow-y-auto')
    expect(scroll.findAll('[data-testid^="ws-row-"]')).toHaveLength(1000)
    expect(scroll.find('[data-testid="workspace-row-cap"]').exists()).toBe(false)

    await typeFilter(component, 'bulk-09')
    await until(() => rowPaths(component).length === 100)
    expect(rowPaths(component)).toHaveLength(100)
    expect(component.find('[data-testid="workspace-row-cap"]').exists()).toBe(false)
    component.unmount()
  })
})
