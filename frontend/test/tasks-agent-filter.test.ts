import { describe, it, expect, beforeEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { getQuery } from 'h3'
import { clearNuxtData } from '#app'
import Tasks from '~/pages/tasks.vue'

const listQueries: Array<Record<string, unknown>> = []

function task(id: number, name: string, agentId: number, agentName: string) {
  return {
    id, name, agentId, agentName,
    type: 'SCHEDULED', status: 'PENDING', paused: false, description: 'do the thing',
    nextRunAt: null, retryCount: 0, maxRetries: 3, runningRunId: null, delivery: null,
  }
}

const TASKS = [task(1, 'morning-digest', 7, 'Main'), task(2, 'nightly-scrape', 9, 'scraper')]

function registerTaskMounts() {
  // Filters by agentId as GET /api/tasks does, so a dropped filter lists every agent's tasks.
  registerEndpoint('/api/tasks', (event) => {
    const query = getQuery(event)
    listQueries.push(query)
    return query.agentId ? TASKS.filter(t => String(t.agentId) === query.agentId) : TASKS
  })
  registerEndpoint('/api/tasks/stats', () => ({
    runsToday: 0, successRate: null, avgDurationMs: null,
    pendingCount: 0, runningCount: 0, failedCount: 0,
  }))
  registerEndpoint('/api/task-runs/recent', () => [])
  registerEndpoint('/api/agents', () => [
    { id: 7, name: 'Main' },
    { id: 9, name: 'scraper' },
  ])
}

async function mountFilteredBy(query: string) {
  const page = await mountSuspended(Tasks)
  await flushPromises()
  const input = page.find('input[placeholder^="Filter..."]')
  await input.setValue(query)
  await input.trigger('keydown', { key: 'Enter' })
  await flushPromises()
  return page
}

function shownTaskNames(page: Awaited<ReturnType<typeof mountSuspended>>) {
  return TASKS.map(t => t.name).filter(name => page.text().includes(name))
}

describe('Tasks page — the agent: filter', () => {
  beforeEach(() => {
    clearNuxtData()
    localStorage.clear()
    listQueries.length = 0
    registerTaskMounts()
  })

  it('lists only the named agent\'s tasks by sending its id', async () => {
    const page = await mountFilteredBy('agent:scraper')

    expect(listQueries.at(-1)).toEqual({ agentId: '9', excludePayloadType: 'reminder', limit: '50' })
    expect(shownTaskNames(page)).toEqual(['nightly-scrape'])
  })

  it('matches the agent\'s name whatever its case', async () => {
    await mountFilteredBy('agent:MAIN')

    expect(listQueries.at(-1)).toEqual({ agentId: '7', excludePayloadType: 'reminder', limit: '50' })
  })

  it('lists no tasks when no agent has the name', async () => {
    const page = await mountFilteredBy('agent:nobody')

    expect(shownTaskNames(page)).toEqual([])
    expect(page.findAll('h2').map(h => h.text())).toContain('No tasks match your filters')
  })

  it('lists every task again once the unknown name is cleared', async () => {
    const page = await mountFilteredBy('agent:nobody')

    await page.find('input[aria-label="Filter query"]').trigger('keydown', { key: 'Backspace' })
    await flushPromises()

    expect(shownTaskNames(page)).toEqual(['morning-digest', 'nightly-scrape'])
  })
})
