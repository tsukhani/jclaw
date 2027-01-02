import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { setResponseStatus, type H3Event } from 'h3'
import ChatScrapeJobCard from '~/components/chat/ChatScrapeJobCard.vue'
import ChatScrapeJobNotice from '~/components/chat/ChatScrapeJobNotice.vue'
import type { ScrapeJob, ScrapeJobState } from '~/types/api'
import { endRun, scrapeVersion, serveScrape } from './scrape-fixtures'
import { until } from './until'

/**
 * JCLAW-1273: the chat's card for a background scrape — it follows the job while it runs and reads the
 * job again after a reload. Its completion message reaches the chat on the conversation stream's cue (JF-208).
 */

function job(id: number, state: ScrapeJobState, pagesRead: number): ScrapeJob {
  return {
    id, agentId: 1, agentName: 'main', conversationId: 5, url: 'https://docs.example.test/guide', state,
    pagesRead, pagesFetched: pagesRead, pagesDiscovered: 40, stopReason: null, errorMessage: null, summary: null,
    folder: `scrapes/${id}`, combinedFile: null,
    options: { url: 'https://docs.example.test/guide', maxPages: 120, maxDepth: 2, maxMinutes: 60, sameHostOnly: true,
      respectRobots: true, seedFromSitemap: true, language: 'en', format: 'markdown', metadata: false },
    runtimeSeconds: 20, interruptions: 0, egress: null, createdAt: '2026-09-22T10:00:00Z', askedAt: '2026-09-22T10:00:00Z', startedAt: null,
    completedAt: null, runNumber: 1, versionCount: 0, latest: null, index: null,
  }
}

async function settle() {
  for (let i = 0; i < 4; i++) await flushPromises()
}

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
})

afterEach(() => {
  vi.useRealTimers()
})

describe('chat scrape job card', () => {
  it('follows a running job until it ends, then stops polling', async () => {
    let calls = 0
    registerEndpoint('/api/scrape-jobs/31', () => {
      calls += 1
      return calls === 1 ? job(31, 'RUNNING', 5) : job(31, 'SUCCEEDED', 40)
    })

    const card = await mountSuspended(ChatScrapeJobCard, {
      props: { jobRef: { id: 31, url: 'https://docs.example.test/guide', folder: 'scrapes/31' } },
    })
    await until(() => card.element.querySelector('[role="progressbar"]')?.getAttribute('aria-valuetext') === '5 of 40 pages')
    expect(card.text()).toContain('Scraping docs.example.test/guide')
    expect(card.find('[role="progressbar"]').attributes('aria-valuetext')).toBe('5 of 40 pages')
    expect(card.find('a').attributes('href')).toBe('/scrapes/31')

    vi.advanceTimersByTime(3000)
    await until(() => card.text().includes('Scraped docs.example.test/guide'))
    expect(card.text()).toContain('Scraped docs.example.test/guide')
    expect(card.text()).toContain('Finished')

    vi.advanceTimersByTime(9000)
    await settle()
    expect(calls).toBe(2)
    card.unmount()
  })

  it('shows where a finished job ended after a reload, and polls it no further', async () => {
    let calls = 0
    registerEndpoint('/api/scrape-jobs/32', () => {
      calls += 1
      return job(32, 'SUCCEEDED', 40)
    })

    const card = await mountSuspended(ChatScrapeJobCard, {
      props: { jobRef: { id: 32, url: 'https://docs.example.test/guide', folder: 'scrapes/32' } },
    })
    await until(() => card.text().includes('Finished'))

    expect(card.text()).toContain('Finished')
    vi.advanceTimersByTime(9000)
    await settle()
    expect(calls).toBe(1)
    card.unmount()
  })

  it('says so when the job was deleted', async () => {
    registerEndpoint('/api/scrape-jobs/33', (event: H3Event) => {
      setResponseStatus(event, 404)
      return ''
    })

    const card = await mountSuspended(ChatScrapeJobCard, {
      props: { jobRef: { id: 33, url: 'https://docs.example.test/guide', folder: 'scrapes/33' } },
    })
    await until(() => card.text().includes('This scrape was deleted.'))

    expect(card.text()).toContain('This scrape was deleted.')
    expect(card.find('a').exists()).toBe(false)
    card.unmount()
  })

  describe('once the scrape has run again (JF-1829)', () => {
    const card = (id: number, folder: string) => mountSuspended(ChatScrapeJobCard, {
      props: { jobRef: { id, url: 'https://docs.example.test/', folder } },
    })

    it('still shows the run its call started, and opens that run\'s version', async () => {
      serveScrape([scrapeVersion(2), scrapeVersion(1, { state: 'CANCELLED' })], undefined, 41)
      const earlier = await card(41, 'scrapes/7/v1')
      await until(() => earlier.find('a').attributes('href') !== '/scrapes/41')

      expect(earlier.text()).toBe('Scraped docs.example.test10 / 90Stopped Open scrape of docs.example.test')
      expect(earlier.find('a').attributes('href')).toBe('/scrapes/41?version=1')
    })

    it('opens the scrape, with no version named, for the run that is the latest', async () => {
      serveScrape([scrapeVersion(2), scrapeVersion(1)], undefined, 42)
      const last = await card(42, 'scrapes/7/v2')
      await until(() => last.text().includes('Finished'))

      expect(last.text()).toBe('Scraped docs.example.test, version 220 / 90Finished Open scrape of docs.example.test')
      expect(last.find('a').attributes('href')).toBe('/scrapes/42')
    })

    it('follows a run again until it ends, and opens the scrape meanwhile', async () => {
      const server = serveScrape([scrapeVersion(1)], { ...scrapeVersion(2), state: 'RUNNING' }, 43)
      const running = await card(43, 'scrapes/7/v2')
      await until(() => running.text().includes('Running'))
      expect(running.text()).toBe('Scraping docs.example.test, version 220 / 90Running Open scrape of docs.example.test')
      expect(running.find('a').attributes('href')).toBe('/scrapes/43')

      endRun(server, 'FAILED', { pagesRead: 21, pagesFetched: 3 })
      vi.advanceTimersByTime(3000)
      await until(() => running.text().includes('Failed'))
      expect(running.text()).toBe('Scraped docs.example.test, version 221 / 90Failed Open scrape of docs.example.test')
      expect(running.find('a').attributes('href')).toBe('/scrapes/43?version=2')
    })

    it('says so when its run left no version or its version was deleted', async () => {
      serveScrape([scrapeVersion(2)], undefined, 44)
      const gone = await card(44, 'scrapes/7/v1')
      await until(() => gone.text().includes('left no version'))

      expect(gone.text()).toBe('Scraped docs.example.testThe scrape has run again since. This run left no version, or its version was deleted. Open scrape of docs.example.test')
      expect(gone.find('a').attributes('href')).toBe('/scrapes/44')
    })

    it('says that its version was deleted when its run is still the scrape\'s last', async () => {
      serveScrape([scrapeVersion(1)], scrapeVersion(2), 47)
      const gone = await card(47, 'scrapes/7/v2')
      await until(() => gone.text().includes('deleted'))

      expect(gone.text()).toBe('Scraped docs.example.testThe version this run left was deleted. Open scrape of docs.example.test')
      expect(gone.find('a').attributes('href')).toBe('/scrapes/47')
    })

    it('shows a last run that read no page as it ended', async () => {
      serveScrape([scrapeVersion(1)], { ...scrapeVersion(2), state: 'FAILED', pagesRead: 1, pagesFetched: 0, pagesDiscovered: 1 }, 48)
      const failed = await card(48, 'scrapes/7/v2')
      await until(() => failed.text().includes('Failed'))

      expect(failed.text()).toBe('Scraped docs.example.test, version 21 / 1Failed Open scrape of docs.example.test')
      expect(failed.find('a').attributes('href')).toBe('/scrapes/48?version=2')
    })

    it('opens the scrape that an upgrade put its own into, at its version', async () => {
      serveScrape([scrapeVersion(3), scrapeVersion(1, { folder: 'scrapes/45', formerId: 45 })], undefined, 45).id = 46
      serveScrape([scrapeVersion(3), scrapeVersion(1, { folder: 'scrapes/45', formerId: 45 })], undefined, 46)
      const merged = await card(45, 'scrapes/45')
      await until(() => merged.find('a').attributes('href') !== '/scrapes/45')

      expect(merged.find('a').attributes('href')).toBe('/scrapes/46?version=1')
      expect(merged.text()).toBe('Scraped docs.example.test10 / 90Finished Open scrape of docs.example.test')
    })
  })

  it('renders the completion message as a notice with a link, not as the operator\'s message', async () => {
    const notice = await mountSuspended(ChatScrapeJobNotice, {
      props: { msg: {
        role: 'user', content: 'Background scrape job 31 finished: …', createdAt: '2026-09-22T10:05:00Z',
        messageKind: 'scrape_job_complete',
        metadata: { jobId: 31, state: 'SUCCEEDED', url: 'https://docs.example.test/guide', pagesRead: 40, pagesFetched: 38 },
      } },
    })

    expect(notice.text()).toContain('Background scrape finished: docs.example.test/guide')
    expect(notice.text()).toContain('38 of 40 pages read')
    expect(notice.find('a').attributes('href')).toBe('/scrapes/31')
    notice.unmount()
  })

  it('opens the version the completion message is about, for a run that has one (JF-1829)', async () => {
    const notice = await mountSuspended(ChatScrapeJobNotice, {
      props: { msg: {
        role: 'user', content: 'Background scrape job 31 finished: …', createdAt: '2027-01-02T10:05:00Z',
        messageKind: 'scrape_job_complete',
        metadata: { jobId: 31, state: 'FAILED', url: 'https://docs.example.test/guide', pagesRead: 4, pagesFetched: 3, version: 2 },
      } },
    })

    expect(notice.find('a').attributes('href')).toBe('/scrapes/31?version=2')
  })
})
