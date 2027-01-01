import { readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'
import { fileURLToPath } from 'node:url'
import type { CDPSession, Page } from '@playwright/test'
import { blockApiWrites, expect, test } from '../helpers'

/**
 * What a browser tab keeps in memory: each page is left and opened again, and stays open for a simulated hour.
 * Runs alone, never with the UAT suite, and /perf-audit says how to read it:
 *
 *   JCLAW_LEAK_CHECK=1 ./jclaw.sh e2e
 *   JCLAW_LEAK_CHECK=1 JCLAW_LEAK_PAGES=/chat,/logs ./jclaw.sh e2e
 */
const ROOT = fileURLToPath(new URL('../../..', import.meta.url))
const HOME = '/prompts'
const OTHER_HOME = '/apps'
const WARM_VISITS = 5
const ROUND_VISITS = 10
const WARM_MIN = 10
const ROUND_MIN = 25
const MAX_ROUNDS = 6
// The fastest poll an idle page runs.
const STEP_MS = 5_000

/** Growth above any of these in the last two rounds of a run is a leak. */
const LIMITS = {
  visit: { heapKb: 50, nodes: 5, listeners: 1 },
  hour: { heapKb: 1024, nodes: 100, listeners: 10 },
}

type Counts = { heapKb: number, nodes: number, listeners: number }
type Growth = { rounds: Counts[], heldMb: number, sites: string[] }
type Calls = Map<string, number>

// Read from the source, so a page or a section added later is covered.
const PAGES = readdirSync(join(ROOT, 'pages'), { recursive: true, encoding: 'utf8' })
  .filter(f => f.endsWith('.vue'))
  .map(f => `/${f.replace(/\.vue$/, '').replace(/(^|\/)index$/, '')}`.replace(/(.)\/$/, '$1'))
  .filter(p => p !== '/login' && p !== '/setup-password')
const SECTIONS = [...readFileSync(join(ROOT, 'components/settings/sections.ts'), 'utf8')
  .matchAll(/\{ id: '([a-z-]+)', title/g)].map(m => `/settings?section=${m[1]}`)
const ADDRESSES = process.env.JCLAW_LEAK_PAGES?.split(',') ?? [
  ...PAGES.flatMap(p => p.includes('[[') ? [p.replace(/\/\[\[\w+\]\]$/, ''), p] : [p]),
  '/chat?conversation=[id]',
  ...SECTIONS,
].sort((a, b) => a.localeCompare(b))

/** Where an address names a record, the one to open: the page that lists them says which there are. */
const RECORDS: Record<string, { list: string, key: string, size?: string }> = {
  '/agents/[[name]]': { list: '/api/agents', key: 'name' },
  '/skills/[[name]]': { list: '/api/skills', key: 'name' },
  '/scrapes/[id]': { list: '/api/scrape-jobs', key: 'id' },
  '/conversations/[id]': { list: '/api/conversations?limit=100', key: 'id', size: 'messageCount' },
  '/chat?conversation=[id]': { list: '/api/conversations?limit=100&channel=web', key: 'id', size: 'messageCount' },
}

async function addressOf(page: Page, address: string) {
  const record = RECORDS[address]
  if (!record) {
    expect(address, 'an address with a record needs a line in RECORDS').not.toContain('[')
    return address
  }
  const answer = await (await page.request.get(record.list)).json()
  const rows: Array<Record<string, string | number>> = Array.isArray(answer) ? answer : Object.values(answer).find(Array.isArray) ?? []
  test.skip(rows.length === 0, `no record to open ${address} with`)
  const size = record.size
  if (size) rows.sort((a, b) => Number(b[size] ?? 0) - Number(a[size] ?? 0))
  return address.replace(/\[\[?\w+\]\]?/, encodeURIComponent(rows[0]![record.key]!))
}

/** Counts the page's API calls by path, which shows that its polls ran. */
function countCalls(page: Page): Calls {
  const calls: Calls = new Map()
  page.on('request', (r) => {
    const { pathname } = new URL(r.url())
    if (pathname.startsWith('/api/')) calls.set(pathname, (calls.get(pathname) ?? 0) + 1)
  })
  return calls
}

/** Waits until the page's own requests have been quiet for `ms`. Its live event streams never end, so they don't count. */
function settler(page: Page) {
  const busy = new Set<object>()
  page.on('request', r => r.resourceType() !== 'eventsource' && busy.add(r))
  page.on('requestfinished', r => busy.delete(r))
  page.on('requestfailed', r => busy.delete(r))
  return async (ms: number) => {
    const limit = Date.now() + 8_000
    for (let quietSince = Date.now(); Date.now() - quietSince < ms && Date.now() < limit;) {
      if (busy.size > 0) quietSince = Date.now()
      await new Promise(r => setTimeout(r, 5))
    }
  }
}

async function read(cdp: CDPSession): Promise<Counts> {
  // One collection can leave what a finalizer held for the next.
  for (let i = 0; i < 2; i++) await cdp.send('HeapProfiler.collectGarbage')
  const { usedSize } = await cdp.send('Runtime.getHeapUsage')
  const { nodes, jsEventListeners } = await cdp.send('Memory.getDOMCounters')
  return { heapKb: usedSize / 1024, nodes, listeners: jsEventListeners }
}

type Sampled = Awaited<ReturnType<CDPSession['send']>> & { profile: { head: SampledNode } }
type SampledNode = {
  callFrame: { functionName: string, url: string, lineNumber: number, columnNumber: number }
  selfSize: number
  children: SampledNode[]
}

/** Memory asked for since the sampling began and still held, by the function that asked. */
function holders(head: SampledNode) {
  const sizes = new Map<string, number>()
  const walk = ({ callFrame: f, selfSize, children }: SampledNode, caller: string) => {
    // The browser's own functions have no address: what they hold counts for the code that called them.
    const site = f.url
      ? `${f.functionName || '(anonymous)'} ${f.url.split('/').pop()}:${f.lineNumber + 1}:${f.columnNumber + 1}`
      : caller
    sizes.set(site, (sizes.get(site) ?? 0) + selfSize / 1024)
    children.forEach(child => walk(child, site))
  }
  walk(head, '(browser)')
  return [...sizes].filter(([, kb]) => kb >= 20).sort((a, b) => b[1] - a[1]).slice(0, 4)
    .map(([site, kb]) => `${Math.round(kb)} KB ${site}`)
}

/**
 * Measures rounds of use until one grows by less than the limits, at least two and at most MAX_ROUNDS. A cache that is
 * filling grows for a while and stops: a long chat kept 148 KB more on each of its first visits and 16 KB after 28.
 */
async function measure(page: Page, warm: () => Promise<void>, round: () => Promise<void>, perUnit: number, limits: Counts): Promise<Growth> {
  const cdp = await page.context().newCDPSession(page)
  await cdp.send('HeapProfiler.enable')
  await warm()
  await cdp.send('HeapProfiler.startSampling', { samplingInterval: 8192 })
  const rounds: Counts[] = []
  let last = await read(cdp)
  do {
    await round()
    const now = await read(cdp)
    rounds.push({
      heapKb: (now.heapKb - last.heapKb) * perUnit,
      nodes: (now.nodes - last.nodes) * perUnit,
      listeners: (now.listeners - last.listeners) * perUnit,
    })
    last = now
  } while (rounds.length < 2 || (rounds.length < MAX_ROUNDS && leaks(rounds, limits).length > 0))
  const { profile } = await cdp.send('HeapProfiler.stopSampling') as unknown as Sampled
  return { rounds, heldMb: last.heapKb / 1024, sites: holders(profile.head) }
}

/** What grew past its limit in each of the last two rounds. */
function leaks(rounds: Counts[], limits: Counts) {
  return (Object.keys(limits) as Array<keyof Counts>).filter(k => rounds.slice(-2).every(r => r[k] > limits[k]))
}

/** Leaves `address` and opens it again inside the app, as a click in the sidebar does: a full load would start afresh. */
async function byVisit(page: Page, address: string) {
  const settle = settler(page)
  const home = address === HOME ? OTHER_HOME : HOME
  await page.goto(home)
  await settle(300)
  const go = async (to: string) => {
    await page.evaluate((path) => {
      type Mounted = Element & { __vue_app__: { config: { globalProperties: { $router: { push: (to: string) => Promise<void> } } } } }
      const root = document.querySelector('#__nuxt') as Mounted
      return root.__vue_app__.config.globalProperties.$router.push(path)
    }, to)
    await settle(150)
  }
  const visit = async (times: number) => {
    for (let i = 0; i < times; i++) {
      await go(address)
      await go(home)
    }
  }
  return measure(page, () => visit(WARM_VISITS), () => visit(ROUND_VISITS), 1 / ROUND_VISITS, LIMITS.visit)
}

/** Leaves `address` open while the page's clock runs on an hour: every timer fires and every poll is really answered. */
async function byHour(page: Page, address: string) {
  const settle = settler(page)
  await page.clock.install()
  await page.goto(address)
  await settle(300)
  const pass = async (minutes: number) => {
    for (let ms = 0; ms < minutes * 60_000; ms += STEP_MS) {
      await page.clock.runFor(STEP_MS)
      await settle(10)
    }
  }
  return measure(page, () => pass(WARM_MIN), () => pass(ROUND_MIN), 60 / ROUND_MIN, LIMITS.hour)
}

const KINDS = [
  { unit: 'visit', run: byVisit, limits: LIMITS.visit },
  { unit: 'hour', run: byHour, limits: LIMITS.hour },
] as const

function line(name: string, unit: string, g: Growth, calls: Calls) {
  const pair = (k: keyof Counts) => g.rounds.map(h => `${h[k] < 0 ? '' : '+'}${h[k].toFixed(k === 'heapKb' ? 0 : 1)}`).join('/')
  const [busiest] = [...calls].sort((a, b) => b[1] - a[1])
  const total = [...calls.values()].reduce((a, b) => a + b, 0)
  return `MEMORY ${name} | per ${unit}: ${pair('heapKb')} KB, ${pair('nodes')} nodes, ${pair('listeners')} listeners | held ${g.heldMb.toFixed(1)} MB | ${total} calls, most ${busiest?.join(' ')}`
}

test.describe.configure({ timeout: 180_000 })

for (const { unit, run, limits } of KINDS) {
  test(`a planted leak is seen, per ${unit}`, async ({ page }) => {
    await blockApiWrites(page)
    await page.addInitScript(() => {
      const kept: unknown[] = []
      const leak = () => {
        const node = document.createElement('div')
        node.innerHTML = '<p></p>'.repeat(50)
        const numbers = Array.from({ length: 10_000 }, (_, i) => i + Math.random())
        kept.push(node, numbers)
        window.addEventListener('resize', () => kept.length + numbers.length)
      }
      // By then the page's clock is the simulated one.
      addEventListener('DOMContentLoaded', () => setInterval(leak, 5_000))
      const push = history.pushState.bind(history)
      history.pushState = (...args) => {
        leak()
        push(...args)
      }
    })
    const calls = countCalls(page)
    const growth = await run(page, OTHER_HOME)
    console.log(line('planted', unit, growth, calls))
    expect(leaks(growth.rounds, limits)).toEqual(['heapKb', 'nodes', 'listeners'])
  })

  for (const address of ADDRESSES) {
    test(`${address} keeps nothing, per ${unit}`, async ({ page }) => {
      const blocked = await blockApiWrites(page)
      const calls = countCalls(page)
      const growth = await run(page, await addressOf(page, address))
      const summary = [line(address, unit, growth, calls), ...new Set(blocked().map(w => `blocked ${w}`))].join(' | ')
      console.log(summary)
      expect(leaks(growth.rounds, limits), `${summary}\n${growth.sites.join('\n')}`).toEqual([])
    })
  }
}
