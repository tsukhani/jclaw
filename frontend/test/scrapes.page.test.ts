import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import { getQuery, readBody, setResponseStatus, type H3Event } from 'h3'
import Scrapes from '~/pages/scrapes/index.vue'
import type { ScrapeJob, ScrapeJobState } from '~/types/api'
import { until } from './until'

/** JCLAW-1273: the Scrapes list — its rows, the actions each state allows, and when it polls. */

function job(id: number, state: ScrapeJobState, extra: Partial<ScrapeJob> = {}): ScrapeJob {
  return {
    id, agentId: 1, agentName: 'main', conversationId: null, url: `https://site${id}.test/docs`, state,
    pagesRead: 12, pagesFetched: 10, pagesDiscovered: 40, stopReason: null, errorMessage: null, summary: null,
    folder: `scrapes/${id}`, combinedFile: null,
    options: { url: `https://site${id}.test/docs`, maxPages: 30, maxDepth: 2, maxMinutes: 60, sameHostOnly: true,
      respectRobots: true, seedFromSitemap: true, language: 'en', format: 'markdown', metadata: false },
    runtimeSeconds: 75, interruptions: 0, egress: null, createdAt: '2026-09-22T10:00:00Z', askedAt: '2026-09-22T10:00:00Z', startedAt: null,
    completedAt: null, runNumber: 1, versionCount: 0, latest: null, index: null,
    ...extra,
  }
}

async function settle() {
  for (let i = 0; i < 4; i++) await flushPromises()
}

function textOf(page: VueWrapper, selector: string) {
  const found = page.find(selector)
  return found.exists() ? found.text() : ''
}

function hasRow(page: VueWrapper, id: number) {
  return page.find(`[data-testid="scrape-row-${id}"]`).exists()
}

function listing(...jobs: ScrapeJob[]) {
  return (event: H3Event) => {
    event.node.res.setHeader('X-Total-Count', String(jobs.length))
    return jobs
  }
}

beforeEach(() => {
  registerEndpoint('/api/agents', () => [{ id: 1, name: 'main', isMain: true, enabled: true }])
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
})

afterEach(() => {
  vi.useRealTimers()
  const { _state, _resolve } = useConfirm()
  if (_state.open) _resolve(false)
})

describe('Scrapes page', () => {
  it('marks a job that went through a proxy, naming it on hover, and no other (JCLAW-1333)', async () => {
    registerEndpoint('/api/scrape-jobs', listing(
      job(1, 'SUCCEEDED', { egress: ['http://74.81.81.81:823'] }),
      job(2, 'SUCCEEDED', { egress: ['direct'] }),
      job(3, 'SUCCEEDED', { egress: null })))

    const page = await mountSuspended(Scrapes)
    await until(() => textOf(page, '[data-testid="scrape-proxy-1"]') === 'proxy')

    const badge = page.find('[data-testid="scrape-proxy-1"]')
    expect(badge.text()).toBe('proxy')
    expect(badge.attributes('title')).toBe('Went through DataImpulse, 74.81.81.81:823')
    expect(page.find('[data-testid="scrape-proxy-2"]').exists()).toBe(false)
    expect(page.find('[data-testid="scrape-proxy-3"]').exists()).toBe(false)
  })

  it('names the DataImpulse plan a job went through (JCLAW-1335)', async () => {
    registerEndpoint('/api/scrape-jobs', listing(job(1, 'SUCCEEDED', { egress: ['http://gw.dataimpulse.com:823#mobile'] })))

    const page = await mountSuspended(Scrapes)
    await until(() => page.find('[data-testid="scrape-proxy-1"]').exists())

    expect(page.find('[data-testid="scrape-proxy-1"]').attributes('title'))
      .toBe('Went through DataImpulse Mobile plan, gw.dataimpulse.com:823')
  })

  it('lists each job with its site, agent, state in words and its progress', async () => {
    registerEndpoint('/api/scrape-jobs', listing(job(1, 'RUNNING'), job(2, 'INTERRUPTED')))

    const page = await mountSuspended(Scrapes)
    await until(() => textOf(page, '[data-testid="scrape-row-1"]').includes('site1.test/docs'))

    const row = page.find('[data-testid="scrape-row-1"]')
    expect(row.text()).toContain('site1.test/docs')
    expect(row.text()).toContain('main')
    expect(row.text()).toContain('Running')
    expect(row.text()).toContain('1 min 15 s')
    const bar = row.find('[role="progressbar"]')
    expect(bar.attributes('aria-valuenow')).toBe('12')
    expect(bar.attributes('aria-valuemax')).toBe('30')
    expect(bar.attributes('aria-valuetext')).toBe('12 of 30 pages')
    expect(page.find('[data-testid="scrape-row-2"]').text()).toContain('Interrupted')
    page.unmount()
  })

  it('offers the actions each state allows and no others', async () => {
    registerEndpoint('/api/scrape-jobs', listing(job(1, 'RUNNING'), job(2, 'PAUSED'), job(3, 'SUCCEEDED'), job(4, 'PENDING'),
      job(5, 'FAILED'), job(6, 'CANCELLED'), job(7, 'INTERRUPTED')))

    const page = await mountSuspended(Scrapes)
    await until(() => hasRow(page, 1) && hasRow(page, 7))

    const buttons = (id: number) => page.find(`[data-testid="scrape-row-${id}"]`).findAll('button').map(b => b.text())
    expect(buttons(1)).toEqual(['Pause', 'Stop'])
    expect(buttons(2)).toEqual(['Resume', 'Stop', 'Delete'])
    expect(buttons(3)).toEqual(['Run again', 'Delete'])
    expect(buttons(4)).toEqual(['Pause', 'Stop'])
    expect(buttons(5)).toEqual(['Run again', 'Delete'])
    expect(buttons(6)).toEqual(['Run again', 'Delete'])
    expect(buttons(7)).toEqual(['Resume', 'Stop', 'Delete'])
    page.unmount()
  })

  it('runs an ended scrape again with the options it had, and moves focus to what can be done with it now (JF-1829)', async () => {
    const sent: unknown[] = []
    let listed = job(3, 'SUCCEEDED')
    registerEndpoint('/api/scrape-jobs', (event: H3Event) => listing(listed)(event))
    registerEndpoint('/api/scrape-jobs/3/run', { method: 'POST', handler: async (event: H3Event) => {
      sent.push(await readBody(event) ?? null)
      listed = job(3, 'PENDING', { runNumber: 2, versionCount: 1 })
      return listed
    } })

    const page = await mountSuspended(Scrapes, { attachTo: document.body })
    await until(() => hasRow(page, 3))
    const again = page.find('button[aria-label="Run again the scrape of site3.test/docs"]')
    ;(again.element as HTMLElement).focus()
    await again.trigger('click')
    await until(() => textOf(page, '[data-testid="scrape-row-3"]').includes('Waiting'))
    await settle()

    expect(sent).toEqual([null])
    expect(document.activeElement?.getAttribute('aria-label')).toBe('Pause the scrape of site3.test/docs')
  })

  it('reads the list again after a refusal for the state a scrape is in now, and keeps the refusal shown (JF-1829)', async () => {
    let listed = job(3, 'SUCCEEDED')
    registerEndpoint('/api/scrape-jobs', (event: H3Event) => listing(listed)(event))
    registerEndpoint('/api/scrape-jobs/3/run', { method: 'POST', handler: (event: H3Event) => {
      listed = job(3, 'RUNNING', { runNumber: 2, versionCount: 1 })
      setResponseStatus(event, 409)
      return { type: 'error', code: 'conflict', message: 'Scrape job 3 has not ended (RUNNING).', template: null }
    } })

    const page = await mountSuspended(Scrapes)
    await until(() => hasRow(page, 3))
    await page.find('button[aria-label="Run again the scrape of site3.test/docs"]').trigger('click')
    await until(() => textOf(page, '[data-testid="scrape-row-3"]').includes('Running'))

    expect(page.find('[data-testid="api-error"]').text()).toBe('Scrape job 3 has not ended (RUNNING).')
  })

  it('sends one request for a button pressed twice', async () => {
    let calls = 0
    let answer = () => {}
    registerEndpoint('/api/scrape-jobs', listing(job(3, 'SUCCEEDED')))
    registerEndpoint('/api/scrape-jobs/3/run', { method: 'POST', handler: async () => {
      calls += 1
      await new Promise<void>((resolve) => {
        answer = resolve
      })
      return job(3, 'PENDING')
    } })

    const page = await mountSuspended(Scrapes)
    await until(() => hasRow(page, 3))
    const again = page.find('button[aria-label="Run again the scrape of site3.test/docs"]')
    await again.trigger('click')
    await until(() => again.attributes('aria-disabled') === 'true' && calls === 1)
    await again.trigger('click')
    answer()
    await until(() => again.attributes('aria-disabled') === undefined)

    expect(calls).toBe(1)
  })

  it('counts a scrape\'s versions once it has two, and dates it by its last run (JF-1829)', async () => {
    registerEndpoint('/api/scrape-jobs', listing(job(1, 'SUCCEEDED', { versionCount: 1 }),
      job(2, 'SUCCEEDED', { versionCount: 2, askedAt: '2027-01-02T10:00:00Z' })))

    const page = await mountSuspended(Scrapes)
    await until(() => hasRow(page, 2))

    expect(page.find('[data-testid="scrape-versions-1"]').exists()).toBe(false)
    expect(page.find('[data-testid="scrape-versions-2"]').text()).toBe('2 versions')
    expect(page.find('[data-testid="scrape-row-2"]').findAll('td')[5]!.text()).toBe(new Date('2027-01-02T10:00:00Z').toLocaleString())
  })

  it('polls while a job is running, stops once none is, and stops when the page goes', async () => {
    let calls = 0
    registerEndpoint('/api/scrape-jobs', (event: H3Event) => {
      calls += 1
      event.node.res.setHeader('X-Total-Count', '1')
      return [job(1, calls < 3 ? 'RUNNING' : 'SUCCEEDED')]
    })

    const page = await mountSuspended(Scrapes)
    await until(() => hasRow(page, 1))
    expect(calls).toBe(1)

    vi.advanceTimersByTime(3000)
    await until(() => calls >= 2)
    expect(calls).toBe(2)
    vi.advanceTimersByTime(3000)
    await until(() => textOf(page, '[data-testid="scrape-row-1"]').includes('Finished'))
    expect(calls).toBe(3)
    expect(page.find('[data-testid="scrape-row-1"]').text()).toContain('Finished')

    vi.advanceTimersByTime(9000)
    await settle()
    expect(calls).toBe(3)
    page.unmount()
  })

  it('stops polling when the operator leaves the page', async () => {
    let calls = 0
    registerEndpoint('/api/scrape-jobs', (event: H3Event) => {
      calls += 1
      event.node.res.setHeader('X-Total-Count', '1')
      return [job(1, 'RUNNING')]
    })

    const page = await mountSuspended(Scrapes)
    await until(() => hasRow(page, 1))
    page.unmount()
    vi.advanceTimersByTime(9000)
    await settle()
    expect(calls).toBe(1)
  })

  it('pauses a job and refreshes the list', async () => {
    let paused = false
    registerEndpoint('/api/scrape-jobs', listing(job(1, 'RUNNING')))
    registerEndpoint('/api/scrape-jobs/1/pause', { method: 'POST', handler: () => {
      paused = true
      return job(1, 'PAUSED')
    } })

    const page = await mountSuspended(Scrapes)
    await until(() => hasRow(page, 1))
    await page.find('[data-testid="scrape-row-1"]').findAll('button')[0]!.trigger('click')
    await until(() => paused)

    expect(paused).toBe(true)
    page.unmount()
  })

  it('asks before deleting, and shows why a refused action failed', async () => {
    registerEndpoint('/api/scrape-jobs', listing(job(3, 'SUCCEEDED')))
    registerEndpoint('/api/scrape-jobs/3', { method: 'DELETE', handler: (event: H3Event) => {
      setResponseStatus(event, 409)
      return { code: 'conflict', message: 'Scrape job 3 is still running; pause or stop it before deleting it.', template: null }
    } })

    const page = await mountSuspended(Scrapes)
    await until(() => hasRow(page, 3))
    await page.find('button[aria-label="Delete the scrape of site3.test/docs"]').trigger('click')
    const { _state, _resolve } = useConfirm()
    await until(() => _state.open)

    expect(_state.open).toBe(true)
    expect(_state.message).toBe('Delete the scrape of site3.test/docs, its pages and files? This cannot be undone.')
    _resolve(true)
    await until(() => page.text().includes('pause or stop it before deleting it'))

    expect(page.text()).toContain('pause or stop it before deleting it')
    page.unmount()
  })

  it('filters by agent and state', async () => {
    const queries: Array<Record<string, unknown>> = []
    registerEndpoint('/api/scrape-jobs', (event: H3Event) => {
      queries.push(getQuery(event))
      event.node.res.setHeader('X-Total-Count', '0')
      return []
    })

    const page = await mountSuspended(Scrapes)
    await until(() => page.find('[data-testid="scrapes-empty"]').exists())
    await page.find('#scrapes-state-filter').setValue('PAUSED')
    await until(() => queries.at(-1)?.state === 'PAUSED')
    await page.find('#scrapes-agent-filter').setValue('1')
    await until(() => queries.at(-1)?.state === 'PAUSED' && queries.at(-1)?.agentId === '1'
      && textOf(page, '[data-testid="scrapes-empty"]').includes('No scrapes match these filters'))

    expect(queries.at(-1)).toMatchObject({ state: 'PAUSED', agentId: '1' })
    expect(page.find('[data-testid="scrapes-empty"]').text()).toContain('No scrapes match these filters')
    page.unmount()
  })

  it('says how to start a scrape when there is none', async () => {
    registerEndpoint('/api/scrape-jobs', listing())

    const page = await mountSuspended(Scrapes)
    await until(() => textOf(page, '[data-testid="scrapes-empty"]').includes('ask an agent to scrape a site in the background'))

    expect(page.find('[data-testid="scrapes-empty"]').text()).toContain('ask an agent to scrape a site in the background')
    page.unmount()
  })
})
