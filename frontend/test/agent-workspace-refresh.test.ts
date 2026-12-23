import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import { createError, getQuery } from 'h3'
import AgentWorkspaceManager from '~/components/agents/AgentWorkspaceManager.vue'
import type { WorkspaceListing } from '~/types/api'
import { until } from './until'

/**
 * The workspace tree refreshes on its own.
 *
 * Four guarantees: a file a running agent writes reaches the screen within the interval,
 * a tab nobody is looking at costs nothing, a slow older reply never repaints the tree, and
 * no refresh moves a row while the pointer or keyboard focus is in the list.
 */
const REFRESH_MS = 10_000

function listingOf(...names: string[]): WorkspaceListing {
  return {
    total: names.length * 1024,
    entries: names.map(name => ({
      path: name,
      name,
      kind: 'file' as const,
      size: 1024,
      modified: 1_763_380_800_000,
      protected: false,
      children: null,
    })),
  }
}

function deferred() {
  let settle: (value: WorkspaceListing) => void = () => {}
  const promise = new Promise<WorkspaceListing>((resolve) => {
    settle = resolve
  })
  return { promise, resolve: (value: WorkspaceListing) => settle(value) }
}

/**
 * Answers the tree's rows reads, numbered from 1 and counted, and every count with `counted`: the
 * 10-second tick sends a rows read, and counts wait a minute (agent-workspace-counts.test.ts).
 */
function serveRows(agentId: number, rows: (n: number) => unknown, counted: WorkspaceListing = listingOf('notes.md')) {
  const reads = { rows: 0 }
  registerEndpoint(`/api/agents/${agentId}/workspace-tree`, (event) => {
    if (getQuery(event).sizes !== 'false') return counted
    reads.rows += 1
    return rows(reads.rows)
  })
  return reads
}

// A poll's round trip needs a macrotask turn of its own beyond the one that dispatched it.
async function settle() {
  for (let i = 0; i < 4; i++) await flushPromises()
}

function hasRow(component: VueWrapper, name: string) {
  return component.find(`[data-testid="ws-row-${name}"]`).exists()
}

function totalText(component: VueWrapper) {
  const total = component.find('[data-testid="workspace-total"]')
  return total.exists() ? total.text() : null
}

function defineVisibility(state: 'visible' | 'hidden') {
  Object.defineProperty(document, 'visibilityState', { configurable: true, get: () => state })
}

function setVisibility(state: 'visible' | 'hidden') {
  defineVisibility(state)
  document.dispatchEvent(new Event('visibilitychange'))
}

describe('AgentWorkspaceManager auto-refresh', () => {
  beforeEach(() => {
    clearNuxtData()
    // Only the interval is faked: flushPromises schedules itself on setTimeout/setImmediate.
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
  })

  afterEach(() => {
    vi.useRealTimers()
    defineVisibility('visible')
  })

  it('shows a file the agent wrote, without a click or a reload', async () => {
    serveRows(21, n => (n === 1 ? listingOf('notes.md') : listingOf('notes.md', 'report.pdf')))

    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 21 } })
    await until(() => totalText(component) === 'Total 1.0 KB')
    expect(component.find('[data-testid="ws-row-report.pdf"]').exists()).toBe(false)
    expect(component.find('[data-testid="workspace-total"]').text()).toBe('Total 1.0 KB')

    vi.advanceTimersByTime(REFRESH_MS)
    await until(() => hasRow(component, 'report.pdf'))

    expect(component.find('[data-testid="ws-row-report.pdf"]').exists()).toBe(true)
    expect(component.find('[data-testid="workspace-total"]').text()).toBe('Total 2.0 KB')
    component.unmount()
  })

  it('makes no request while the tab is hidden, and catches up when it returns', async () => {
    const reads = serveRows(22, () => listingOf('notes.md'))

    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 22 } })
    await until(() => hasRow(component, 'notes.md'))
    expect(reads.rows).toBe(1)

    setVisibility('hidden')
    vi.advanceTimersByTime(REFRESH_MS * 3)
    await settle()
    expect(reads.rows).toBe(1)

    setVisibility('visible')
    await until(() => reads.rows >= 2)
    expect(reads.rows).toBe(2)

    vi.advanceTimersByTime(REFRESH_MS)
    await until(() => reads.rows >= 3)
    expect(reads.rows).toBe(3)
    component.unmount()
  })

  it('stops polling once the section is unmounted', async () => {
    const reads = serveRows(23, () => listingOf('notes.md'))

    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 23 } })
    await until(() => hasRow(component, 'notes.md'))
    expect(reads.rows).toBe(1)

    component.unmount()
    vi.advanceTimersByTime(REFRESH_MS * 3)
    await settle()
    expect(reads.rows).toBe(1)
  })

  it('discards a refresh that arrives after a newer one', async () => {
    const older = deferred()
    const newer = deferred()
    const reads = serveRows(24, n => (n === 1 ? older.promise : newer.promise))

    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 24 } })
    await until(() => reads.rows >= 1)
    vi.advanceTimersByTime(REFRESH_MS)
    await until(() => reads.rows >= 2)
    expect(reads.rows).toBe(2)

    newer.resolve(listingOf('notes.md', 'report.pdf'))
    await until(() => totalText(component) === 'Total 2.0 KB')
    expect(component.find('[data-testid="workspace-total"]').text()).toBe('Total 2.0 KB')

    older.resolve(listingOf('notes.md'))
    await settle()
    expect(component.find('[data-testid="workspace-total"]').text()).toBe('Total 2.0 KB')
    expect(component.find('[data-testid="ws-row-report.pdf"]').exists()).toBe(true)
    component.unmount()
  })

  it('keeps the last good tree when a background refresh fails', async () => {
    const reads = serveRows(26, (n) => {
      if (n > 1) throw createError({ statusCode: 500, statusMessage: 'walk failed' })
      return listingOf('notes.md')
    })

    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 26 } })
    await until(() => hasRow(component, 'notes.md'))
    expect(component.find('[data-testid="ws-row-notes.md"]').exists()).toBe(true)

    vi.advanceTimersByTime(REFRESH_MS)
    await until(() => reads.rows >= 2)
    await settle()
    // ofetch retries a GET once on a 500, so the poll costs two requests here, not one.
    expect(reads.rows).toBeGreaterThanOrEqual(2)
    expect(component.find('[data-testid="ws-row-notes.md"]').exists()).toBe(true)
    expect(component.find('[data-testid="workspace-total"]').text()).toBe('Total 1.0 KB')
    expect(component.text()).not.toContain('walk failed')
    component.unmount()
  })

  it('does not flash the loading marker on a background refresh', async () => {
    serveRows(25, () => listingOf('notes.md'))

    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 25 } })
    await until(() => hasRow(component, 'notes.md'))

    vi.advanceTimersByTime(REFRESH_MS)
    expect(component.text()).not.toContain('Loading…')
    await settle()
    expect(component.text()).not.toContain('Loading…')
    component.unmount()
  })

  it('makes no refresh while the pointer is over the list, and catches up when it leaves', async () => {
    const reads = serveRows(62, n => (n === 1 ? listingOf('notes.md') : listingOf('notes.md', 'report.pdf')))
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 62 } })
    await until(() => hasRow(component, 'notes.md'))
    const list = component.find('[data-testid="workspace-scroll"]')

    await list.trigger('pointerenter')
    vi.advanceTimersByTime(REFRESH_MS * 3)
    await settle()
    expect(reads.rows).toBe(1)
    expect(component.find('[data-testid="ws-row-report.pdf"]').exists()).toBe(false)

    await list.trigger('pointerleave')
    await until(() => hasRow(component, 'report.pdf'))
    expect(reads.rows).toBe(2)
    expect(component.find('[data-testid="ws-row-report.pdf"]').exists()).toBe(true)
    component.unmount()
  })

  it('pauses while keyboard focus is in the list, also as focus moves between its rows, and resumes when it leaves', async () => {
    const reads = serveRows(63, () => listingOf('notes.md', 'report.pdf'))
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 63 }, attachTo: document.body })
    await until(() => hasRow(component, 'report.pdf'))
    const notesLink = component.find('[data-testid="ws-download-notes.md"]').element as HTMLElement
    const reportLink = component.find('[data-testid="ws-download-report.pdf"]').element as HTMLElement

    notesLink.focus()
    reportLink.focus()
    vi.advanceTimersByTime(REFRESH_MS * 2)
    await settle()
    expect(reads.rows).toBe(1)

    reportLink.blur()
    await until(() => reads.rows >= 2)
    expect(reads.rows).toBe(2)
    component.unmount()
  })

  it('keeps refreshing once the pointer leaves, though a click left focus on a row\'s button', async () => {
    const reads = serveRows(65, () => listingOf('notes.md', 'report.pdf'))
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 65 }, attachTo: document.body })
    await until(() => hasRow(component, 'notes.md'))
    const list = component.find('[data-testid="workspace-scroll"]')
    const link = component.find('[data-testid="ws-download-notes.md"]').element as HTMLElement
    // jsdom matches :focus-visible on any focus; a browser does not on the focus a mouse click gives.
    const matches = link.matches.bind(link)
    link.matches = ((selector: string) => selector === ':focus-visible' ? false : matches(selector)) as typeof link.matches

    await list.trigger('pointerenter')
    link.focus()
    await list.trigger('pointerleave')
    await until(() => reads.rows >= 2)
    expect(reads.rows).toBe(2)

    vi.advanceTimersByTime(REFRESH_MS)
    await until(() => reads.rows >= 3)
    expect(reads.rows).toBe(3)
    component.unmount()
  })

  it('drops a refresh that was already on its way when the pointer arrived', async () => {
    const inFlight = deferred()
    const reads = serveRows(64, (n) => {
      if (n === 1) return listingOf('notes.md')
      return n === 2 ? inFlight.promise : listingOf('notes.md', 'report.pdf', 'later.txt')
    })
    const component = await mountSuspended(AgentWorkspaceManager, { props: { agentId: 64 } })
    await until(() => hasRow(component, 'notes.md'))
    vi.advanceTimersByTime(REFRESH_MS)
    await until(() => reads.rows >= 2)
    expect(reads.rows).toBe(2)

    const list = component.find('[data-testid="workspace-scroll"]')
    await list.trigger('pointerenter')
    inFlight.resolve(listingOf('notes.md', 'report.pdf'))
    await settle()
    expect(component.find('[data-testid="ws-row-report.pdf"]').exists()).toBe(false)

    await list.trigger('pointerleave')
    await until(() => hasRow(component, 'later.txt'))
    expect(reads.rows).toBe(3)
    expect(component.find('[data-testid="ws-row-later.txt"]').exists()).toBe(true)
    component.unmount()
  })
})
