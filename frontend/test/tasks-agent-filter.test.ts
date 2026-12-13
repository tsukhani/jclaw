import { describe, it, expect, beforeEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { getQuery } from 'h3'
import { clearNuxtData } from '#app'
import Tasks from '~/pages/tasks.vue'

const listQueries: Array<Record<string, unknown>> = []

function registerTaskMounts() {
  registerEndpoint('/api/tasks', (event) => {
    listQueries.push(getQuery(event))
    return []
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

async function filterBy(query: string) {
  const page = await mountSuspended(Tasks)
  await flushPromises()
  const input = page.find('input[placeholder^="Filter..."]')
  await input.setValue(query)
  await input.trigger('keydown', { key: 'Enter' })
  await flushPromises()
  return listQueries.at(-1)
}

describe('Tasks page — the agent: filter', () => {
  beforeEach(() => {
    clearNuxtData()
    localStorage.clear()
    listQueries.length = 0
    registerTaskMounts()
  })

  it('lists only the named agent\'s tasks by sending its id', async () => {
    expect(await filterBy('agent:scraper'))
      .toEqual({ agentId: '9', excludePayloadType: 'reminder', limit: '50' })
  })

  it('matches the agent\'s name whatever its case', async () => {
    expect(await filterBy('agent:MAIN'))
      .toEqual({ agentId: '7', excludePayloadType: 'reminder', limit: '50' })
  })
})
