import { beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import Tasks from '~/pages/tasks.vue'

const bus = vi.hoisted(() => ({ handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }> }))
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => {
    const on = (type: string, handler: (data: unknown, type: string) => void) => {
      bus.handlers.push({ type, handler })
    }
    return { on, off: () => {}, onEvent: on, onOpen: () => {} }
  },
}))
function emitBus(type: string) {
  for (const entry of bus.handlers) if (entry.type === type) entry.handler({}, type)
}

const task = (id: number, name: string) => ({
  id, name, type: 'CRON', status: 'ACTIVE', paused: false, description: 'do the thing', agentName: 'main',
  nextRunAt: null, retryCount: 0, maxRetries: 3, runningRunId: null, delivery: null,
})
let tasks: ReturnType<typeof task>[]
registerEndpoint('/api/tasks', () => tasks)
registerEndpoint('/api/tasks/stats', () => ({
  runsToday: 0, successRate: null, avgDurationMs: null, pendingCount: 0, runningCount: 0, failedCount: 0,
}))
registerEndpoint('/api/task-runs/recent', () => [])

describe('Tasks page, live refresh', () => {
  beforeEach(() => {
    clearNuxtData()
    bus.handlers.length = 0
    tasks = [task(1, 'daily-brief')]
  })

  it('shows a task that came with a single event', async () => {
    const page = await mountSuspended(Tasks)
    await flushPromises()
    tasks = [...tasks, task(2, 'hourly-tracker')]

    emitBus('task.started')

    await vi.waitFor(() => expect(page.text()).toContain('hourly-tracker'), 2000)
  })

  it('goes on updating while tasks keep starting and ending', async () => {
    const page = await mountSuspended(Tasks)
    await flushPromises()
    tasks = [...tasks, task(2, 'hourly-tracker')]

    const events = setInterval(() => emitBus('task.completed'), 100)
    try {
      await vi.waitFor(() => expect(page.text()).toContain('hourly-tracker'), 3500)
    }
    finally {
      clearInterval(events)
    }
  })
})
