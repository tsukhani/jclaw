import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import ScrapeJobDetail from '~/pages/scrapes/[id].vue'
import type { ScrapeSearchHit } from '~/types/api'
import { endRun, indexed, INDEXING, scrapeVersion, serveScrape, type ScrapeServer } from './scrape-fixtures'
import { until } from './until'

/** JF-1830: the index of a scrape's latest version on its page — switching it on and off, and searching it. */

const ON = ['POST /api/scrape-jobs/7/index', null]
const OFF = ['DELETE /api/scrape-jobs/7/index', null]

async function open(route = '/scrapes/7') {
  const view = await mountSuspended(ScrapeJobDetail, { route, attachTo: document.body })
  await until(() => view.find('[data-testid="scrape-pages"]').exists())
  return view
}

const words = (view: VueWrapper, selector: string) => view.find(selector).text().replace(/\s+/g, ' ')
const state = (view: VueWrapper) => words(view, '[data-testid="scrape-search-state"]')
const results = (view: VueWrapper) => view.find('[data-testid="scrape-search-results"]').exists()
  ? words(view, '[data-testid="scrape-search-results"] > p')
  : null
const hits = (view: VueWrapper) => view.findAll('[data-testid^="scrape-hit-"]').map(hit => hit.text().replace(/\s+/g, ' '))
const box = (view: VueWrapper) => view.find('#scrape-search-box')
const said = (view: VueWrapper) => view.find('[data-testid="scrape-announcement"]').text()
const button = (view: VueWrapper, text: string) => view.findAll('button').find(b => b.text() === text)!

async function settle() {
  for (let i = 0; i < 6; i++) await flushPromises()
}

async function search(view: VueWrapper, text: string) {
  await box(view).setValue(text)
  await view.find('form[role="search"]').trigger('submit')
}

/** The page of `version` that the list of pages has first. */
function hit(version: number, snippet: string): ScrapeSearchHit {
  return { pageId: version * 100 + 1, pageIndex: 1, url: `https://docs.example.test/of-v${version}`, snippet }
}

let server: ScrapeServer

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
  // What the sign-in check reads before it lets a route open.
  registerEndpoint('/api/config', () => ({ entries: [] }))
  registerEndpoint('/api/search/index', () => ({ phase: 'IDLE', scopes: [], startedAt: null, finishedAt: null, tookSeconds: null,
    secondsLeft: null, error: null, memoryError: null }))
  server = serveScrape([scrapeVersion(3), scrapeVersion(2), scrapeVersion(1)])
  for (const version of [1, 2, 3, 4]) {
    registerEndpoint(`/api/scrape-jobs/7/pages/${version}01/content`, () => ({ id: version * 100 + 1,
      url: `https://docs.example.test/of-v${version}`, format: 'text', content: `The text of version ${version}.` }))
  }
})

afterEach(() => {
  vi.useRealTimers()
})

describe('the switch', () => {
  it('says what an index is for, and indexes the latest version when asked', async () => {
    const view = await open()
    expect(state(view)).toBe('Not indexed. Index version 3, the latest version, to search its pages here. '
      + 'Agent main can then search them too, and no other agent can.')
    expect(box(view).exists()).toBe(false)

    const on = button(view, 'Index for search')
    on.element.focus()
    await on.trigger('click')
    await until(() => state(view) === 'Indexing version 3, the latest version…')
    expect(server.writes).toEqual([ON])
    expect(document.activeElement).toBe(button(view, 'Remove index').element)
    await until(() => said(view) === 'Indexing version 3.')
    expect(box(view).exists()).toBe(false)

    vi.advanceTimersByTime(1000)
    await settle()
    expect(state(view)).toBe('Indexing version 3, the latest version…')

    server.index = indexed(3, 27)
    vi.advanceTimersByTime(1000)
    await until(() => state(view) === 'Version 3, the latest version, is indexed: 27 pages.')
    expect(box(view).exists()).toBe(true)
    await until(() => said(view) === 'Version 3 is indexed. You can search 27 pages.')

    // No poll once it is indexed.
    server.index = null
    vi.advanceTimersByTime(9000)
    await settle()
    expect(state(view)).toBe('Version 3, the latest version, is indexed: 27 pages.')
  })

  it('counts the pages left out', async () => {
    server.index = indexed(3, 1, 1)
    const one = await open()
    expect(state(one)).toBe('Version 3, the latest version, is indexed: 1 page. '
      + '1 page is left out: the files are gone from the workspace or cannot be read.')
    one.unmount()

    server.index = indexed(3, 0, 2)
    expect(state(await open())).toBe('Version 3, the latest version, is indexed: 0 pages. '
      + '2 pages are left out: the files are gone from the workspace or cannot be read.')
  })

  it('removes the index with its box and results, and offers it again', async () => {
    server.index = indexed(3, 27)
    server.found = { walrus: { hits: [hit(3, 'The walrus.')] } }
    const view = await open()
    await search(view, 'walrus')
    await until(() => hits(view).length === 1)

    const off = button(view, 'Remove index')
    off.element.focus()
    await off.trigger('click')
    await until(() => !box(view).exists())

    expect(server.writes).toEqual([OFF])
    expect(state(view)).toContain('Not indexed.')
    expect(hits(view)).toEqual([])
    expect(document.activeElement).toBe(button(view, 'Index for search').element)
    await until(() => said(view) === 'This scrape is not indexed any more.')
  })

  it('is not put back by a read that was on its way when it was pressed', async () => {
    server.index = INDEXING
    const view = await open()
    let answer = () => {}
    server.readHeld = new Promise<void>((resolve) => {
      answer = resolve
    })
    vi.advanceTimersByTime(1000)
    await settle()

    await button(view, 'Remove index').trigger('click')
    await until(() => state(view).startsWith('Not indexed.'))
    answer()
    await settle()

    expect(state(view)).toContain('Not indexed.')
  })

  it('says why a version could not be indexed, and tries again', async () => {
    server.index = { ...INDEXING, state: 'FAILED', error: 'No space left on device' }
    const view = await open()
    expect(state(view)).toBe('Version 3 could not be indexed: No space left on device')
    expect(box(view).exists()).toBe(false)

    await button(view, 'Try again').trigger('click')
    await until(() => state(view) === 'Indexing version 3, the latest version…')
    expect(server.writes).toEqual([ON])
  })

  it('shows a refusal, and the scrape as it is by then', async () => {
    const view = await open()
    server.refusal = { status: 409, code: 'conflict', message: 'Scrape job 7 has no version yet, so there are no pages to index.' }
    server.index = indexed(3, 27)
    await button(view, 'Index for search').trigger('click')

    await until(() => view.find('[data-testid="api-error"]').exists())
    expect(words(view, '[data-testid="api-error"]')).toContain('Scrape job 7 has no version yet, so there are no pages to index.')
    await until(() => state(view) === 'Version 3, the latest version, is indexed: 27 pages.')
  })

  it('is not offered before a run has left a version', async () => {
    server.versions = []
    server.run = { ...scrapeVersion(1), state: 'RUNNING', pagesFetched: 2 }
    const view = await open()
    expect(view.find('[data-testid="scrape-search"]').exists()).toBe(false)
  })
})

describe('the search', () => {
  beforeEach(() => {
    server.index = indexed(3, 27)
    server.found = {
      walrus: { hits: [hit(3, 'The walrus eats clams.'), { pageId: 305, pageIndex: 5, url: 'https://docs.example.test/b', snippet: 'A walrus.' }] },
      clam: { hits: [hit(3, 'The walrus eats clams.')] },
    }
  })

  it('lists the pages that match with the text around the words, and opens one', async () => {
    const view = await open()
    await search(view, ' walrus ')
    await until(() => hits(view).length === 2)

    expect(server.searches).toEqual(['walrus'])
    expect(results(view)).toBe('2 pages match “walrus”.')
    expect(hits(view)).toEqual(['https://docs.example.test/of-v3The walrus eats clams.', 'https://docs.example.test/bA walrus.'])
    await until(() => said(view) === '2 pages match “walrus”.')

    await view.find('[data-testid="scrape-hit-1"]').trigger('click')
    await until(() => view.text().includes('The text of version 3.'))
    expect(view.find('[data-testid="scrape-page-1"]').attributes('aria-pressed')).toBe('true')
    expect(document.activeElement?.getAttribute('aria-label')).toBe('Page content')
    expect(hits(view)).toHaveLength(2)

    await search(view, 'clam')
    await until(() => hits(view).length === 1)
    expect(results(view)).toBe('1 page matches “clam”.')
  })

  it('puts the top of the page it opens on screen, with the focus and with the text already there', async () => {
    const view = await open()
    const content = view.find('[aria-label="Page content"]').element as HTMLElement
    const moves: string[] = []
    const shows = () => (content.textContent?.includes('The text of version 3.') ? 'with the text' : 'without the text')
    // A plain focus() centers a section taller than the screen, and its title is then out of sight.
    vi.spyOn(content, 'focus').mockImplementation(options => void moves.push(`focus ${JSON.stringify(options)} ${shows()}`))
    content.scrollIntoView = options => void moves.push(`scroll ${JSON.stringify(options)} ${shows()}`)
    await search(view, 'walrus')
    await until(() => hits(view).length === 2)

    await view.find('[data-testid="scrape-hit-1"]').trigger('click')
    await until(() => moves.length === 2)

    expect(moves).toEqual(['focus {"preventScroll":true} with the text', 'scroll {"block":"start"} with the text'])
  })

  it('opens a page of the latest version while another one is shown', async () => {
    const view = await open('/scrapes/7?version=1')
    expect(words(view, '#scrape-run-heading')).toBe('Version 1')
    expect(words(view, 'label[for="scrape-search-box"]')).toBe('Words in the pages of version 3')
    await search(view, 'clam')
    await until(() => hits(view).length === 1)

    await view.find('[data-testid="scrape-hit-1"]').trigger('click')
    await until(() => view.text().includes('The text of version 3.') && view.find('[data-testid="scrape-page-1"]').exists())

    expect(words(view, '#scrape-run-heading')).toBe('Version 3, the latest version')
    expect(view.find('[data-testid="scrape-page-1"]').attributes('aria-pressed')).toBe('true')
  })

  it('says so when nothing matches, when more do than it lists, and when a page that matches is gone', async () => {
    server.found.tusk = { hits: [hit(3, 'tusk')], more: true }
    server.found.gone = { filesGone: 1 }
    server.found.lost = { hits: [hit(3, 'lost')], filesGone: 2 }
    const view = await open()

    await search(view, 'seal')
    await until(() => results(view) !== null && results(view) !== 'Searching…')
    expect(results(view)).toBe('No page of version 3 matches “seal”. It finds words, and words that begin with them, not meaning.')
    await until(() => said(view) === 'No page of version 3 matches “seal”.')

    await search(view, 'tusk')
    await until(() => hits(view).length === 1)
    expect(results(view)).toBe('The 1 best matches for “tusk”. More pages match.')

    await search(view, 'gone')
    await until(() => hits(view).length === 0 && results(view) !== 'Searching…')
    expect(results(view)).toContain('1 page that matches is left out: the files are gone from the workspace or cannot be read.')

    await search(view, 'lost')
    await until(() => hits(view).length === 1)
    expect(results(view)).toBe('1 page matches “lost”. '
      + '2 pages that match are left out: the files are gone from the workspace or cannot be read.')
  })

  it('asks nothing for no words, and drops the results with them', async () => {
    const view = await open()
    await search(view, '   ')
    await settle()
    expect(server.searches).toEqual([])
    expect(results(view)).toBeNull()

    await search(view, 'clam')
    await until(() => hits(view).length === 1)
    await box(view).setValue('')
    expect(results(view)).toBeNull()
  })

  it('shows the last search asked for, however late an earlier one answers', async () => {
    const view = await open()
    let answer = () => {}
    server.searchHeld = new Promise<void>((resolve) => {
      answer = resolve
    })
    await search(view, 'walrus')
    await until(() => server.searches.length === 1)
    server.searchHeld = null
    await search(view, 'clam')
    await until(() => hits(view).length === 1)

    answer()
    await settle()
    expect(results(view)).toBe('1 page matches “clam”.')
  })

  it('says when a search failed, and searches again', async () => {
    const view = await open()
    server.searchFails = true
    await search(view, 'clam')
    await until(() => view.find('[data-testid="api-error"]').exists())
    expect(words(view, '[data-testid="api-error"]')).toContain('Could not search the pages')

    server.searchFails = false
    await button(view, 'Retry').trigger('click')
    await until(() => hits(view).length === 1)
    expect(view.find('[data-testid="api-error"]').exists()).toBe(false)
  })
})

describe('a new latest version', () => {
  beforeEach(() => {
    server.index = indexed(3, 27)
    server.found = { walrus: { hits: [hit(3, 'Of version 3.')] } }
  })

  it('takes the results of the one before away, and searches again once a move put it on top', async () => {
    const view = await open()
    await search(view, 'walrus')
    await until(() => hits(view).length === 1)

    server.index = INDEXING
    server.found = { walrus: { hits: [hit(1, 'Of version 1.')] } }
    await view.find('[data-row="1"] [data-action="handle"]').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => server.versions[1]!.number === 1)
    await view.find('[data-row="1"] [data-action="handle"]').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => state(view) === 'Indexing version 1, the latest version…')
    expect(hits(view)).toEqual([])
    expect(results(view)).toBe('This search runs once version 1 is indexed.')
    expect((box(view).element as HTMLInputElement).value).toBe('walrus')

    server.index = indexed(1, 9)
    vi.advanceTimersByTime(1000)
    await until(() => hits(view).length === 1)
    expect(hits(view)).toEqual(['https://docs.example.test/of-v1Of version 1.'])
    expect(server.searches).toEqual(['walrus', 'walrus'])
  })

  it('is followed when a run finishes', async () => {
    server.run = { ...scrapeVersion(4), state: 'RUNNING' }
    const view = await open()
    await search(view, 'walrus')
    await until(() => hits(view).length === 1)

    endRun(server, 'SUCCEEDED')
    server.index = INDEXING
    vi.advanceTimersByTime(3000)
    await until(() => state(view) === 'Indexing version 4, the latest version…')
    server.index = indexed(4, 36)
    server.found = {}
    vi.advanceTimersByTime(1000)
    await until(() => results(view)?.startsWith('No page of version 4 matches “walrus”.') ?? false)
    expect(hits(view)).toEqual([])
  })
})
