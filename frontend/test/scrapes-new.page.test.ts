import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mountSuspended, mockNuxtImport, registerEndpoint } from '@nuxt/test-utils/runtime'
import { readBody, setResponseStatus, type H3Event } from 'h3'
import type { VueWrapper } from '@vue/test-utils'
import NewScrape from '~/pages/scrapes/new.vue'
import type { ScrapeJobState } from '~/types/api'
import { until } from './until'

/**
 * JCLAW-1273: the New scrape form — what it starts from, the agent ceilings it shows but does not
 * enforce, and a refusal shown beside the field it is about.
 */

const { navigateToMock } = vi.hoisted(() => ({ navigateToMock: vi.fn().mockResolvedValue(undefined) }))
mockNuxtImport('navigateTo', () => navigateToMock)

function config(entries: Record<string, string>) {
  registerEndpoint('/api/config', () => ({ entries: Object.entries(entries).map(([key, value]) => ({ key, value, updatedAt: '2026-09-22T10:00:00Z' })) }))
}

beforeEach(() => {
  clearNuxtData()
  navigateToMock.mockClear()
  registerEndpoint('/api/agents', () => [
    { id: 1, name: 'main', isMain: true, enabled: true },
    { id: 2, name: 'researcher', isMain: false, enabled: true },
  ])
})

describe('New scrape form', () => {
  it('starts from current Settings, and from the defaults for anything unset', async () => {
    config({ 'web_scrape.job.max-pages': '300', 'web_scrape.language': 'ja', 'web_scrape.respect-robots': 'false' })

    const form = await mountSuspended(NewScrape)
    await until(() => form.find('#scrape-maxPages').exists() && (form.find('#scrape-maxPages').element as HTMLInputElement).value === '300')

    expect((form.find('#scrape-maxPages').element as HTMLInputElement).value).toBe('300')
    expect((form.find('#scrape-maxDepth').element as HTMLInputElement).value).toBe('2')
    expect((form.find('#scrape-maxMinutes').element as HTMLInputElement).value).toBe('60')
    expect((form.find('#scrape-language').element as HTMLInputElement).value).toBe('ja')
    expect((form.find('#scrape-robots').element as HTMLInputElement).checked).toBe(false)
    expect((form.find('#scrape-sitemap').element as HTMLInputElement).checked).toBe(true)
    expect((form.find('#scrape-agent').element as HTMLSelectElement).value).toBe('1')
    expect(form.text()).toContain('An agent may ask for up to 300 pages; you may go higher.')
    form.unmount()
  })

  it('has no field for the proxy or concurrency, and sends values above the agent ceilings', async () => {
    config({})
    let sent: Record<string, unknown> | null = null
    registerEndpoint('/api/scrape-jobs', { method: 'POST', handler: async (event: H3Event) => {
      sent = await readBody(event)
      return { id: 42 }
    } })
    let settingsWritten = false
    registerEndpoint('/api/config', { method: 'POST', handler: () => {
      settingsWritten = true
      return {}
    } })

    const form = await mountSuspended(NewScrape)
    await until(() => form.find('#scrape-url').exists())
    expect(form.text().toLowerCase()).not.toContain('proxy url')
    expect(form.find('input[id*="concurrency"]').exists()).toBe(false)

    await form.find('#scrape-url').setValue('https://docs.example.test/')
    await form.find('#scrape-maxPages').setValue(2000)
    await form.find('#scrape-agent').setValue('2')
    await form.find('form').trigger('submit')
    await until(() => navigateToMock.mock.calls.length > 0)

    expect(sent).toMatchObject({ url: 'https://docs.example.test/', maxPages: 2000, agentId: 2, format: 'markdown' })
    expect(Object.keys(sent ?? {}).some(key => /proxy|concurrency/i.test(key))).toBe(false)
    expect(navigateToMock).toHaveBeenCalledWith('/scrapes/42')
    expect(settingsWritten).toBe(false)
    form.unmount()
  })

  it('shows a refusal beside the field it is about and opens nothing', async () => {
    config({})
    registerEndpoint('/api/scrape-jobs', { method: 'POST', handler: (event: H3Event) => {
      setResponseStatus(event, 400)
      return { code: 'invalid_request', message: 'extract field \'price\': Did not find balanced marker at \'[\'', template: null, field: 'extract' }
    } })

    const form = await mountSuspended(NewScrape)
    await until(() => form.find('#scrape-url').exists())
    await form.find('#scrape-url').setValue('https://shop.example.test/')
    await form.findAll('button').find(b => b.text() === 'Add field')!.trigger('click')
    const [name, selector] = form.findAll('input[aria-label$="field 1"]')
    await name!.setValue('price')
    await selector!.setValue('div[[')
    await form.find('form').trigger('submit')
    await until(() => form.find('[data-testid="scrape-extract-error"]').exists())

    expect(form.find('[data-testid="scrape-extract-error"]').text()).toContain('extract field \'price\'')
    expect(selector!.attributes('aria-invalid')).toBe('true')
    expect(navigateToMock).not.toHaveBeenCalled()
    form.unmount()
  })

  describe('for an address that has a scrape already (JF-1829)', () => {
    /** What the form sent, as [path, body], and the state the scrape is in when it is asked for. */
    let sent: Array<[string, Record<string, unknown>]>
    let state: ScrapeJobState

    beforeEach(() => {
      config({})
      sent = []
      registerEndpoint('/api/scrape-jobs', { method: 'POST', handler: async (event: H3Event) => {
        sent.push(['/api/scrape-jobs', await readBody(event)])
        setResponseStatus(event, 409)
        return { code: 'scrape_exists', message: 'This agent already has a scrape of that address: scrape job 7.', template: null,
          scrape: { id: 7, url: 'https://docs.example.test/guide', agentName: 'main', state } }
      } })
      registerEndpoint('/api/scrape-jobs/7/run', { method: 'POST', handler: async (event: H3Event) => {
        sent.push(['/api/scrape-jobs/7/run', await readBody(event)])
        return { id: 7 }
      } })
    })

    const notice = (form: VueWrapper) => form.find('[data-testid="scrape-exists"]')
    const words = (form: VueWrapper) => notice(form).text().replace(/\s+/g, ' ')

    async function start() {
      const form = await mountSuspended(NewScrape)
      await until(() => form.find('#scrape-url').exists())
      await form.find('#scrape-url').setValue('http://www.docs.example.test/guide/')
      await form.find('#scrape-maxPages').setValue(40)
      await form.find('form').trigger('submit')
      await until(() => notice(form).exists())
      return form
    }

    it.each([['SUCCEEDED', 'Finished'], ['FAILED', 'Failed'], ['CANCELLED', 'Stopped']] as const)(
      'one that is %s is named, and runs again with the options in the form', async (ended, label) => {
        state = ended
        const form = await start()
        expect(words(form)).toBe(`main already has a scrape of docs.example.test/guide ${label}An address has one scrape. Run it again to read `
          + 'every page afresh as a new version; what it read before stays. Run again with these options Open the scrape')
        expect(notice(form).find('a').attributes('href')).toBe('/scrapes/7')
        expect(form.find('[data-testid="api-error"]').exists()).toBe(false)
        expect(navigateToMock).not.toHaveBeenCalled()

        await notice(form).find('button').trigger('click')
        await until(() => navigateToMock.mock.calls.length > 0)

        const options = { url: 'http://www.docs.example.test/guide/', maxPages: 40, maxDepth: 2, maxMinutes: 60, sameHostOnly: true,
          respectRobots: true, seedFromSitemap: true, language: 'en', format: 'markdown', metadata: false }
        expect(sent).toEqual([['/api/scrape-jobs', { agentId: 1, ...options }], ['/api/scrape-jobs/7/run', options]])
        expect(navigateToMock.mock.calls).toEqual([['/scrapes/7']])
      })

    it.each([['PENDING', 'Waiting'], ['RUNNING', 'Running'], ['PAUSED', 'Paused'], ['INTERRUPTED', 'Interrupted']] as const)(
      'one that is %s can only be opened', async (going, label) => {
        state = going
        const form = await start()

        expect(words(form)).toBe(`main already has a scrape of docs.example.test/guide ${label}An address has one scrape, and this one has not `
          + 'ended. Open it to follow, resume or stop it. Open the scrape')
        expect(notice(form).find('button').exists()).toBe(false)
        expect(sent).toHaveLength(1)
      })

    it('says what state it is in now when something else ran it again first', async () => {
      state = 'SUCCEEDED'
      const form = await start()
      registerEndpoint('/api/scrape-jobs/7/run', { method: 'POST', handler: (event: H3Event) => {
        state = 'RUNNING'
        setResponseStatus(event, 409)
        return { code: 'conflict', message: 'Scrape job 7 has not ended (RUNNING).', template: null }
      } })

      await notice(form).find('button').trigger('click')
      await until(() => words(form).includes('Running'))

      expect(notice(form).find('button').exists()).toBe(false)
      expect(navigateToMock).not.toHaveBeenCalled()
    })

    it('shows an option the run refuses beside its field, and keeps the offer', async () => {
      state = 'SUCCEEDED'
      const form = await start()
      registerEndpoint('/api/scrape-jobs/7/run', { method: 'POST', handler: (event: H3Event) => {
        setResponseStatus(event, 400)
        return { code: 'invalid_request', message: 'maxPages must be at least 1', template: null, field: 'maxPages' }
      } })

      await notice(form).find('button').trigger('click')
      await until(() => form.find('#scrape-maxPages').attributes('aria-invalid') === 'true')

      expect(form.find('#scrape-maxPages-hint').text()).toBe('maxPages must be at least 1')
      expect(notice(form).exists()).toBe(true)
      expect(navigateToMock).not.toHaveBeenCalled()
    })

    it.each([['#scrape-url', 'https://other.example.test/'], ['#scrape-agent', '2']])('is not spoken of once %s changes', async (field, value) => {
      state = 'SUCCEEDED'
      const form = await start()

      await form.find(field).setValue(value)

      expect(notice(form).exists()).toBe(false)
    })
  })

  it('cannot be submitted without a URL', async () => {
    config({})

    const form = await mountSuspended(NewScrape)
    const start = () => form.findAll('button').find(b => b.text() === 'Start scrape')
    await until(() => start()?.attributes('disabled') !== undefined)

    expect(form.findAll('button').find(b => b.text() === 'Start scrape')!.attributes('disabled')).toBeDefined()
    form.unmount()
  })
})
