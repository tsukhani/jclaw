import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type DOMWrapper, type VueWrapper } from '@vue/test-utils'
import ScrapeJobDetail from '~/pages/scrapes/[id].vue'
import { endRun, scrapeVersion, serveScrape, type ScrapeServer } from './scrape-fixtures'
import { until } from './until'

/** JF-1829: a scrape's page with its versions — which one it shows, moving and deleting one, and running it again. */

const MOVE = (number: number) => `POST /api/scrape-jobs/7/versions/${number}/move`

async function open(route = '/scrapes/7') {
  const view = await mountSuspended(ScrapeJobDetail, { route, attachTo: document.body })
  await until(() => view.find('[data-testid="scrape-pages"]').exists())
  return view
}

const order = (view: VueWrapper) => view.findAll('[data-row]').map(row => Number(row.attributes('data-row')))
const row = (view: VueWrapper, number: number) => view.find(`[data-row="${number}"]`)
const handle = (view: VueWrapper, number: number) => row(view, number).find('[data-action="handle"]')
const words = (view: VueWrapper, selector: string) => view.find(selector).text().replace(/\s+/g, ' ')
/** The version whose pages are listed, by the heading, the list's mark, its first page and the download at once. */
const shown = (view: VueWrapper) => [
  words(view, '#scrape-run-heading'),
  view.find('[aria-current="true"]').exists() ? view.find('[aria-current="true"]').text() : null,
  view.find('[data-testid="scrape-page-1"]').exists() ? view.find('[data-testid="scrape-page-1"] .truncate').text() : null,
  view.find('a[download]').exists() ? view.find('a[download]').attributes('href') : null,
]
const shows = (number: number, latest = false) => [
  `Version ${number}${latest ? ', the latest version' : ''}`,
  `Version ${number}`,
  `https://docs.example.test/of-v${number}`,
  `/api/scrape-jobs/7/download?version=${number}`,
]
const date = (day: number) => new Date(`2027-01-0${day}T10:00:00Z`).toLocaleString().replace(/\s+/g, ' ')
/** What a click on a link does: the test router's links go nowhere. */
const follow = (link: DOMWrapper<Element>) => navigateTo(link.attributes('href')!)
const said = (view: VueWrapper) => view.find('[data-testid="scrape-announcement"]').text()
const button = (view: VueWrapper, text: string) => view.findAll('button').find(b => b.text() === text)!
const menu = () => document.querySelector<HTMLElement>('[data-testid="queue-move-menu"]')
const pointer = (type: string, clientY = 0) => window.dispatchEvent(new PointerEvent(type, { clientY }))

async function settle() {
  for (let i = 0; i < 6; i++) await flushPromises()
}

/** Rows 60 px tall, the first from 100. */
function layOut(view: VueWrapper) {
  view.findAll('[data-row]').forEach((found, i) => {
    vi.spyOn(found.element, 'getBoundingClientRect').mockReturnValue(new DOMRect(0, 100 + i * 60, 400, 60))
  })
}

async function confirmWith(answer: boolean) {
  const { _state, _resolve } = useConfirm()
  await until(() => _state.open)
  const message = _state.message
  _resolve(answer)
  await settle()
  return message
}

let server: ScrapeServer

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
  // What the sign-in check reads before it lets a route open.
  registerEndpoint('/api/config', () => ({ entries: [] }))
  server = serveScrape([scrapeVersion(3), scrapeVersion(2), scrapeVersion(1)])
})

afterEach(() => {
  vi.useRealTimers()
  const { _state, _resolve } = useConfirm()
  if (_state.open) _resolve(false)
})

describe('which version the page shows', () => {
  it('opens with the latest one, and lists each with its number, state, date, counts and options', async () => {
    server = serveScrape([scrapeVersion(3), scrapeVersion(2, { state: 'CANCELLED', options: { ...scrapeVersion(2).options, maxPages: 40, format: 'json' } })])
    const view = await open()

    expect(shown(view)).toEqual(shows(3, true))
    expect(words(view, '[data-row="3"]')).toBe(`Version 3Latest versionFinished${date(3)} · 27 of 30 pages read `
      + 'Up to 500 pages, 2 links deep, 60 min, markdownDelete')
    expect(words(view, '[data-row="2"]')).toBe(`Version 2Stopped${date(2)} · 18 of 20 pages read `
      + 'Up to 40 pages, 2 links deep, 60 min, jsonDelete')
  })

  it('opens an earlier one from the list, and the latest again', async () => {
    const view = await open()

    await follow(row(view, 1).find('a'))
    await until(() => shown(view)[2] === 'https://docs.example.test/of-v1')
    expect(shown(view)).toEqual(shows(1))
    expect(useRoute().query).toEqual({ version: '1' })

    await follow(row(view, 3).find('a'))
    await until(() => shown(view)[2] === 'https://docs.example.test/of-v3')
    expect(shown(view)).toEqual(shows(3, true))
    expect(useRoute().query).toEqual({})
  })

  it('opens the one its address names, and follows the latest when that is the one named', async () => {
    const earlier = await open('/scrapes/7?version=2')
    expect(shown(earlier)).toEqual(shows(2))
    earlier.unmount()

    const latest = await open('/scrapes/7?version=3')
    await until(() => useRoute().query.version === undefined)
    expect(shown(latest)).toEqual(shows(3, true))
  })

  it('says that the one its address names is not there, and shows the latest', async () => {
    const view = await open('/scrapes/7?version=9')

    expect(words(view, '[data-testid="scrape-version-missing"]'))
      .toBe('This scrape has no version 9: it was deleted, or its run read no page. The latest one is shown.')
    expect(shown(view)).toEqual(shows(3, true))
  })

  it('does not say so while the versions could not be read, and opens it once they are', async () => {
    server.versionsFail = true
    const view = await open('/scrapes/7?version=1')

    expect(view.find('[data-testid="api-error"] p').text()).toBe('Could not load the versions')
    expect(view.find('[data-testid="scrape-version-missing"]').exists()).toBe(false)

    server.versionsFail = false
    await button(view, 'Retry').trigger('click')
    await until(() => shown(view)[2] === 'https://docs.example.test/of-v1')
    expect(shown(view)).toEqual(shows(1))
  })

  it('leaves no page of the version before beside the pages of the one it opens', async () => {
    registerEndpoint('/api/scrape-jobs/7/pages/301/content', () => (
      { id: 301, url: 'https://docs.example.test/of-v3', format: 'text', content: 'What version 3 read' }))
    const view = await open()
    const panel = () => words(view, '[aria-label="Page content"]')
    await view.find('[data-testid="scrape-page-1"]').trigger('click')
    await until(() => panel().includes('What version 3 read'))

    await follow(row(view, 1).find('a'))
    await until(() => shown(view)[2] === 'https://docs.example.test/of-v1')

    expect(panel()).toBe('Select a page to read what the scrape kept of it.')
    expect(view.find('[data-testid="scrape-page-1"]').attributes('aria-pressed')).toBe('false')
  })

  it('takes the address of a scrape that went into another to that one, at its own version', async () => {
    server = serveScrape([scrapeVersion(3), scrapeVersion(2, { formerId: 53 })], undefined, 53)
    server.id = 7
    const view = await open('/scrapes/53')

    await until(() => useRoute().path === '/scrapes/7')
    expect(useRoute().query).toEqual({ version: '2' })
    expect(words(view, '#scrape-run-heading')).toBe('Version 2')
  })

  it('says that a version\'s files are gone, and opens none of its pages', async () => {
    server = serveScrape([scrapeVersion(1, { filesMissing: true, combinedFile: null })])
    const view = await open()

    expect(words(view, '[data-testid="scrape-files-missing"]')).toBe('The files of this version are gone from the workspace. '
      + 'The list of its pages is still here, but their text cannot be shown.')
    expect(view.find('[data-testid="scrape-page-1"]').attributes('disabled')).toBeDefined()
    expect(view.find('a[download]').exists()).toBe(false)
  })
})

describe('moving a version', () => {
  it('dragged to the top is the latest, for the page and its download, and still is after a reload', async () => {
    const view = await open()
    layOut(view)

    await handle(view, 1).trigger('pointerdown', { button: 0, clientY: 250 })
    pointer('pointermove', 110)
    await flushPromises()
    expect(view.find('[data-testid="queue-drop-line"]').text()).toBe('LatestVersion 1')
    pointer('pointerup', 110)
    await until(() => shown(view)[2] === 'https://docs.example.test/of-v1')

    expect(server.writes).toEqual([[MOVE(1), { to: 0, order: [3, 2, 1] }]])
    expect(order(view)).toEqual([1, 3, 2])
    expect(shown(view)).toEqual(shows(1, true))
    await until(() => said(view) !== '')
    expect(said(view)).toBe('Version 1: Moved to position 1 of 3. Version 1 is the latest version.')
    view.unmount()

    const again = await open()
    expect(order(again)).toEqual([1, 3, 2])
    expect(shown(again)).toEqual(shows(1, true))
  })

  it('dragged past the last goes last, and the one below the top becomes the latest', async () => {
    const view = await open()
    layOut(view)

    await handle(view, 3).trigger('pointerdown', { button: 0, clientY: 130 })
    pointer('pointermove', 400)
    await flushPromises()
    expect(view.find('[data-testid="queue-drop-line"]').text()).toBe('3.Version 3')
    pointer('pointerup', 400)
    await until(() => shown(view)[2] === 'https://docs.example.test/of-v2')

    expect(server.writes).toEqual([[MOVE(3), { to: 2, order: [3, 2, 1] }]])
    expect(shown(view)).toEqual(shows(2, true))
  })

  it.each([
    ['let go where it was', () => pointer('pointerup', 255)],
    ['put back with Escape', () => {
      pointer('pointermove', 110)
      window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', cancelable: true }))
      pointer('pointerup', 110)
    }],
    ['taken away by the browser', () => {
      pointer('pointermove', 110)
      pointer('pointercancel')
      pointer('pointerup', 110)
    }],
  ])('a drag %s moves nothing', async (_, end) => {
    const view = await open()
    layOut(view)

    await handle(view, 1).trigger('pointerdown', { button: 0, clientY: 250 })
    pointer('pointermove', 256)
    end()
    await flushPromises()
    await settle()

    expect(server.writes).toEqual([])
    expect(order(view)).toEqual([3, 2, 1])
    expect(view.find('[data-testid="queue-drop-line"]').exists()).toBe(false)
  })

  it('the click a drag ends in opens no menu, and a press that moved less than 4 px stays a click', async () => {
    const view = await open()
    layOut(view)

    await handle(view, 1).trigger('pointerdown', { button: 0, clientY: 250 })
    pointer('pointermove', 254)
    pointer('pointerup', 254)
    await handle(view, 1).trigger('click', { button: 0 })
    expect(menu()).toBeNull()
    await new Promise(resolve => setTimeout(resolve, 0))

    await handle(view, 1).trigger('pointerdown', { button: 0, clientY: 250 })
    pointer('pointermove', 253)
    pointer('pointerup', 253)
    await handle(view, 1).trigger('click', { button: 0 })
    await until(() => menu() !== null)
    expect(server.writes).toEqual([])
  })

  it('goes up and down with Alt and an arrow from any control in its row, one request after the other', async () => {
    const view = await open()
    const link = row(view, 1).find('a')
    link.element.focus()

    await link.trigger('keydown', { key: 'ArrowUp', altKey: true })
    await link.trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => server.writes.length === 2)
    await settle()

    expect(server.writes).toEqual([[MOVE(1), { to: 1, order: [3, 2, 1] }], [MOVE(1), { to: 0, order: [3, 1, 2] }]])
    expect(shown(view)).toEqual(shows(1, true))
    expect(document.activeElement).toBe(row(view, 1).find('a').element)

    await link.trigger('keydown', { key: 'ArrowDown', altKey: true })
    await until(() => server.writes.length === 3)
    expect(server.writes.at(-1)).toEqual([MOVE(1), { to: 1, order: [1, 3, 2] }])
  })

  it('is not sent before the one ahead of it is answered', async () => {
    const view = await open()
    let answer = () => {}
    server.held = new Promise<void>((resolve) => {
      answer = resolve
    })
    const link = row(view, 1).find('a')

    await link.trigger('keydown', { key: 'ArrowUp', altKey: true })
    await link.trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => server.writes.length === 1)
    await settle()
    expect(server.writes).toEqual([[MOVE(1), { to: 1, order: [3, 2, 1] }]])

    answer()
    await until(() => server.writes.length === 2)
    expect(server.writes[1]).toEqual([MOVE(1), { to: 0, order: [3, 1, 2] }])
  })

  it('goes down with Alt and the arrow on its handle, which opens no menu', async () => {
    const view = await open()

    await handle(view, 3).trigger('keydown', { key: 'ArrowDown', altKey: true })
    await until(() => server.writes.length === 1)
    await settle()

    expect(order(view)).toEqual([2, 3, 1])
    expect(menu()).toBeNull()
  })

  it('sends nothing for a move past either end, or for an arrow without Alt', async () => {
    const view = await open()

    await handle(view, 3).trigger('keydown', { key: 'ArrowUp', altKey: true })
    await handle(view, 1).trigger('keydown', { key: 'ArrowDown', altKey: true })
    await row(view, 1).find('a').trigger('keydown', { key: 'ArrowUp' })
    await settle()

    expect(server.writes).toEqual([])
    expect(order(view)).toEqual([3, 2, 1])
  })

  it('goes to the top from its handle\'s menu, which gives focus back to the handle', async () => {
    const view = await open()
    handle(view, 2).element.dispatchEvent(new MouseEvent('click', { bubbles: true, button: 0 }))
    await until(() => menu() !== null)
    expect([...menu()!.querySelectorAll('[role="menuitem"]')].map(item => [item.textContent!.trim().replace(/\s+/g, ' '), item.hasAttribute('data-disabled')]))
      .toEqual([['Move to top', false], ['Move up Alt+↑', false], ['Move down Alt+↓', false], ['Move to bottom', false]])

    menu()!.querySelector<HTMLElement>('[role="menuitem"]')!.click()
    await until(() => menu() === null && order(view)[0] === 2)
    await settle()

    expect(server.writes).toEqual([[MOVE(2), { to: 0, order: [3, 2, 1] }]])
    expect(document.activeElement).toBe(handle(view, 2).element)
  })

  it('made against a list that changed since is not done, and the page shows the list as it is', async () => {
    const view = await open()
    server.versions = [scrapeVersion(2), scrapeVersion(3), scrapeVersion(1)]
    server.refusal = { status: 409, code: 'scrape_versions_changed', message: 'The versions are no longer in the order the move named.' }

    await handle(view, 1).trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => order(view)[0] === 2)

    expect(order(view)).toEqual([2, 3, 1])
    expect(view.find('[data-testid="api-error"]').text()).toBe('The versions are no longer in the order the move named.')
    await until(() => shown(view)[2] === 'https://docs.example.test/of-v2')
    expect(said(view)).toBe('')
  })

  it('that fails with the list unread puts the version back', async () => {
    const view = await open()
    server.refusal = { status: 500, code: 'internal', message: 'The database is busy.' }
    server.versionsFail = true

    await handle(view, 1).trigger('keydown', { key: 'ArrowUp', altKey: true })
    await until(() => view.findAll('[data-testid="api-error"]').length === 2)

    expect(view.findAll('[data-testid="api-error"]').map(alert => alert.find('p').text())).toEqual(['Could not load the versions', 'The database is busy.'])
    expect(order(view)).toEqual([3, 2, 1])
  })
})

describe('deleting a version', () => {
  const remove = (view: VueWrapper, number: number) => view.find(`button[aria-label="Delete version ${number}"]`).trigger('click')

  it('asks first, and deletes nothing when the answer is no', async () => {
    const view = await open()

    await remove(view, 1)
    expect(await confirmWith(false)).toBe('Delete version 1 of docs.example.test, its 10 pages and its files? This cannot be undone.')

    expect(server.writes).toEqual([])
    expect(order(view)).toEqual([3, 2, 1])
  })

  it('makes the next one the latest when it was the latest', async () => {
    const view = await open()

    await remove(view, 3)
    expect(await confirmWith(true)).toBe('Delete version 3 of docs.example.test, its 30 pages and its files? '
      + 'Version 2 becomes the latest version. This cannot be undone.')
    await until(() => shown(view)[2] === 'https://docs.example.test/of-v2')

    expect(server.writes).toEqual([['DELETE /api/scrape-jobs/7/versions/3', null]])
    expect(shown(view)).toEqual(shows(2, true))
    await until(() => said(view) !== '')
    expect(said(view)).toBe('Version 3 deleted. Version 2 is the latest version.')
  })

  it('goes back to the latest when it was the one open', async () => {
    const view = await open('/scrapes/7?version=1')

    await remove(view, 1)
    await confirmWith(true)
    await until(() => shown(view)[2] === 'https://docs.example.test/of-v3')

    await until(() => useRoute().query.version === undefined)
    expect(order(view)).toEqual([3, 2])
    expect(view.find('[data-testid="scrape-version-missing"]').exists()).toBe(false)
  })

  it('moves focus from the row that went to the one in its place', async () => {
    const view = await open()
    const gone = view.find('button[aria-label="Delete version 2"]')
    ;(gone.element as HTMLElement).focus()

    await gone.trigger('click')
    await confirmWith(true)
    await until(() => order(view).length === 2)
    await settle()

    expect(document.activeElement).toBe(row(view, 1).find('a').element)
  })

  it('shows why one could not be deleted', async () => {
    const view = await open()
    server.refusal = { status: 404, code: 'not_found', message: 'Scrape job 7 has no version 2.' }

    await remove(view, 2)
    await confirmWith(true)
    await until(() => view.find('[data-testid="api-error"]').exists())

    expect(view.find('[data-testid="api-error"]').text()).toBe('Scrape job 7 has no version 2.')
  })

  it('is not offered on the only version, which cannot be moved either', async () => {
    server = serveScrape([scrapeVersion(1)])
    const view = await open()

    expect(order(view)).toEqual([1])
    expect(view.find('button[aria-label="Delete version 1"]').exists()).toBe(false)
    expect(handle(view, 1).exists()).toBe(false)
    expect(shown(view)).toEqual(shows(1, true))
  })
})

describe('running a scrape again', () => {
  it('leaves the latest version open until the run finishes, and then shows the new one', async () => {
    const view = await open()

    await button(view, 'Run again').trigger('click')
    await until(() => view.find('[data-testid="scrape-run-beside"]').exists())
    expect(server.writes).toEqual([['POST /api/scrape-jobs/7/run', null]])
    expect(shown(view)).toEqual(shows(3, true))
    expect(words(view, '[data-testid="scrape-run-beside"]'))
      .toBe('Version 4 is on its wayWaiting0 / 90 Version 3 stays the latest version until this run finishes. Show its pages so far')
    expect(said(view)).toBe('The scrape runs again, as version 4.')

    server.run = { ...server.run, state: 'RUNNING', pagesRead: 5, pagesFetched: 5 }
    vi.advanceTimersByTime(3000)
    await until(() => words(view, '[data-testid="scrape-run-beside"]').includes('5 / 90'))
    expect(shown(view)).toEqual(shows(3, true))

    endRun(server, 'SUCCEEDED', { combinedFile: 'scrapes/7/v4/combined.md' })
    vi.advanceTimersByTime(3000)
    await until(() => shown(view)[2] === 'https://docs.example.test/of-v4')
    expect(order(view)).toEqual([4, 3, 2, 1])
    expect(shown(view)).toEqual(shows(4, true))
    expect(view.find('[data-testid="scrape-run-beside"]').exists()).toBe(false)
    await until(() => said(view).startsWith('Version 4'))
    expect(said(view)).toBe('Version 4: finished. It is the latest version.')
  })

  it.each([['FAILED', 'failed'], ['CANCELLED', 'stopped']] as const)('keeps the latest when the run ends as %s with pages read', async (state, word) => {
    const view = await open()
    await button(view, 'Run again').trigger('click')
    await until(() => view.find('[data-testid="scrape-run-beside"]').exists())

    endRun(server, state, { pagesRead: 6, pagesFetched: 4 })
    vi.advanceTimersByTime(3000)
    await until(() => order(view).length === 4)

    expect(order(view)).toEqual([3, 4, 2, 1])
    expect(shown(view)).toEqual(shows(3, true))
    expect(view.find('[data-testid="scrape-run-beside"]').exists()).toBe(false)
    await until(() => said(view).startsWith('Version 4'))
    expect(said(view)).toBe(`Version 4: ${word}. Version 3 is still the latest version.`)
  })

  it('says why a run that read no page left no version, and shows the pages it tried', async () => {
    server = serveScrape([scrapeVersion(3)], { ...scrapeVersion(4, { combinedFile: null }), state: 'FAILED', pagesRead: 1, pagesFetched: 0,
      pagesDiscovered: 1, errorMessage: 'The starting page was blocked.' })
    const view = await open()

    expect(words(view, '[data-testid="scrape-run-beside"]')).toBe('The last run left no versionFailed1 / 1The starting page was blocked. '
      + 'It read no page, so version 3 is still the latest version. Show the pages it tried')
    expect(shown(view)).toEqual(shows(3, true))

    await follow(view.find('[data-testid="scrape-run-beside"] a'))
    await until(() => shown(view)[2] === 'https://docs.example.test/of-v4')
    expect(shown(view)).toEqual(['The last run', null, 'https://docs.example.test/of-v4', null])
    expect(view.find('[data-testid="scrape-run-beside"]').exists()).toBe(false)
  })

  it('shows the pages of the run going on when asked for them, and goes on with it once it is the latest', async () => {
    server = serveScrape([scrapeVersion(3)], { ...scrapeVersion(4, { combinedFile: null }), state: 'RUNNING' })
    const view = await open()

    const link = view.find('[data-testid="scrape-run-beside"] a')
    ;(link.element as HTMLElement).focus()
    await follow(link)
    await until(() => shown(view)[2] === 'https://docs.example.test/of-v4')
    expect(shown(view)[0]).toBe('Version 4')
    expect(document.activeElement).toBe(view.find('#scrape-run-heading').element)

    endRun(server, 'SUCCEEDED')
    vi.advanceTimersByTime(3000)
    await until(() => useRoute().query.version === undefined)
    expect(words(view, '#scrape-run-heading')).toBe('Version 4, the latest version')
    // The pages it had stay, so none is asked for twice.
    expect(server.listings).toEqual(['v3 after 0', 'v4 after 0', 'v4 after 1'])
  })

  it.each([
    ['PAUSED', 'Paused. Resuming continues from the 40 pages it has.'],
    ['INTERRUPTED', 'Restarts of JClaw stopped this scrape 0 times while it ran, so it now waits to be resumed. Resuming continues from the 40 pages it has.'],
  ] as const)('a run that is %s can be resumed while the latest version stays open', async (state, text) => {
    server = serveScrape([scrapeVersion(3)], { ...scrapeVersion(4, { combinedFile: null }), state })
    const view = await open()

    expect(words(view, '[data-testid="scrape-run-beside"]')).toContain(text)
    expect(button(view, 'Resume').exists()).toBe(true)
    expect(view.findAll('button').some(b => b.text() === 'Run again')).toBe(false)
    expect(shown(view)).toEqual(shows(3, true))
  })

  it('shows why it cannot run, and starts nothing', async () => {
    const view = await open()
    server.refusal = { status: 409, code: 'conflict', message: 'The scrape cannot run again: the DataImpulse Mobile plan has no saved login and password.' }

    await button(view, 'Run again').trigger('click')
    await until(() => view.find('[data-testid="api-error"]').exists())

    expect(view.find('[data-testid="api-error"]').text()).toBe('The scrape cannot run again: the DataImpulse Mobile plan has no saved login and password.')
    expect(view.find('[data-testid="scrape-run-beside"]').exists()).toBe(false)
  })

  it('shows the scrape as it is, beside the refusal, when a run was started elsewhere meanwhile', async () => {
    const view = await open()
    server.run = { ...scrapeVersion(4, { combinedFile: null }), state: 'RUNNING' }
    server.refusal = { status: 409, code: 'conflict', message: 'Scrape job 7 has not ended (RUNNING).' }

    await button(view, 'Run again').trigger('click')
    await until(() => view.find('[data-testid="scrape-run-beside"]').exists())

    expect(view.find('[data-testid="api-error"]').text()).toBe('Scrape job 7 has not ended (RUNNING).')
    expect(button(view, 'Stop').exists()).toBe(true)
    expect(view.findAll('button').some(b => b.text() === 'Run again')).toBe(false)

    endRun(server, 'SUCCEEDED', { combinedFile: 'scrapes/7/v4/combined.md' })
    vi.advanceTimersByTime(3000)
    await until(() => shown(view)[2] === 'https://docs.example.test/of-v4')
    expect(shown(view)).toEqual(shows(4, true))
  })

  it('says what a stop keeps and that the latest stays, and what a delete takes', async () => {
    server = serveScrape([scrapeVersion(3), scrapeVersion(2)], { ...scrapeVersion(4), state: 'PAUSED' })
    const view = await open()

    await button(view, 'Stop').trigger('click')
    expect(await confirmWith(false)).toBe('Stop the scrape of docs.example.test? It keeps the 36 pages it has read as version 4, '
      + 'and version 3 stays the latest, but this run cannot be resumed.')
    await view.find('button[aria-label="Delete the scrape of docs.example.test"]').trigger('click')
    expect(await confirmWith(false)).toBe('Delete the scrape of docs.example.test, its 2 versions and all their pages and files? This cannot be undone.')
    expect(server.writes).toEqual([])
  })
})
