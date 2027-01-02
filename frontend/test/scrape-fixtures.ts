import { registerEndpoint } from '@nuxt/test-utils/runtime'
import { createError, getQuery, readBody, setResponseStatus, type H3Event } from 'h3'
import type {
  ScrapeJob, ScrapeJobIndex, ScrapeJobOptions, ScrapeJobState, ScrapeSearchResult, ScrapeVersion, ScrapeVersionMove,
} from '~/types/api'

/** JF-1829: one scrape with its versions, answered as the server answers, for the tests that open its page. */

const OPTIONS: ScrapeJobOptions = { url: 'https://docs.example.test/', maxPages: 500, maxDepth: 2, maxMinutes: 60, sameHostOnly: true,
  respectRobots: true, seedFromSitemap: true, language: 'en', format: 'markdown', metadata: false }

export function scrapeVersion(number: number, extra: Partial<ScrapeVersion> = {}): ScrapeVersion {
  return {
    number, latest: false, state: 'SUCCEEDED', pagesRead: 10 * number, pagesFetched: 9 * number, pagesDiscovered: 90, stopReason: null,
    errorMessage: null, summary: null, folder: `scrapes/7/v${number}`, combinedFile: `scrapes/7/v${number}/combined.md`, filesMissing: false,
    options: OPTIONS, runtimeSeconds: 30, egress: null, askedAt: `2027-01-0${number}T10:00:00Z`, startedAt: null,
    completedAt: `2027-01-0${number}T10:30:00Z`, formerId: null, ...extra,
  }
}

type Run = Omit<ScrapeVersion, 'state'> & { state: ScrapeJobState }

export interface ScrapeServer {
  id: number
  /** In the operator's order, the latest first. */
  versions: ScrapeVersion[]
  /** The run going on, or the last one. */
  run: Run
  /** Every write, as "METHOD /path" beside its body. */
  writes: Array<[string, unknown]>
  /** The version and the cursor of each page listing asked for. */
  listings: string[]
  /** Set to answer the next write with this status and code instead of doing it. */
  refusal: { status: number, code: string, message: string } | null
  /** Set to let a listing of the versions fail. */
  versionsFail: boolean
  /** Set to answer no move before it resolves. */
  held: Promise<void> | null
  /** How far the index of the latest version is; null while it is off. A test moves it on as the server's worker does. */
  index: ScrapeJobIndex | null
  /** What a search answers, by its words; anything else finds nothing. */
  found: Record<string, Partial<ScrapeSearchResult>>
  /** The words of each search asked for, in order. */
  searches: string[]
  /** Set to let every search fail. */
  searchFails: boolean
  /** Set to answer no read of the scrape, or no search, before it resolves; what it answers is as of the request. */
  readHeld: Promise<void> | null
  searchHeld: Promise<void> | null
}

export const INDEXING: ScrapeJobIndex = { state: 'INDEXING', version: null, pages: 0, leftOut: 0, error: null }

export function indexed(version: number, pages: number, leftOut = 0): ScrapeJobIndex {
  return { state: 'INDEXED', version, pages, leftOut, error: null }
}

export function scrapeJob(server: ScrapeServer): ScrapeJob {
  const { number, latest: _latest, filesMissing: _missing, formerId: _former, ...run } = server.run
  return {
    ...run, id: server.id, agentId: 1, agentName: 'main', conversationId: null, url: 'https://docs.example.test/', interruptions: 0,
    createdAt: '2027-01-01T09:00:00Z', runNumber: number, versionCount: server.versions.length,
    latest: server.versions.length ? { ...server.versions[0]!, latest: true } : null, index: server.index,
  }
}

const listed = (server: ScrapeServer) => server.versions.map((version, place) => ({ ...version, latest: place === 0 }))

/** Ends the run going on as the server does: one that finished goes on top, one that failed or was stopped just below. */
export function endRun(server: ScrapeServer, state: ScrapeVersion['state'], extra: Partial<ScrapeVersion> = {}) {
  const ended = { ...server.run, ...extra, state }
  server.run = ended
  if (!ended.pagesFetched) return
  server.versions = server.versions.toSpliced(state === 'SUCCEEDED' ? 0 : 1, 0, ended)
}

/** Serves `/api/scrape-jobs/{id}` and what is under it, each page named after its version and index. */
export function serveScrape(versions: ScrapeVersion[], run: Run = versions.toSorted((a, b) => b.number - a.number)[0]!, id = 7): ScrapeServer {
  const server: ScrapeServer = {
    id, versions, run, writes: [], listings: [], refusal: null, versionsFail: false, held: null, index: null, found: {}, searches: [], searchFails: false,
    readHeld: null, searchHeld: null,
  }
  const at = `/api/scrape-jobs/${id}`

  /** The refusal set for this write, sent as its answer; null for one to carry out. */
  const refused = (event: H3Event) => {
    const refusal = server.refusal
    server.refusal = null
    if (!refusal) return null
    setResponseStatus(event, refusal.status)
    return { type: 'error', code: refusal.code, message: refusal.message, template: null }
  }

  registerEndpoint(at, async () => {
    const answer = scrapeJob(server)
    await server.readHeld
    return answer
  })
  registerEndpoint(at, { method: 'DELETE', handler: () => {
    server.writes.push([`DELETE ${at}`, null])
    return {}
  } })
  registerEndpoint(`${at}/versions`, () => {
    if (server.versionsFail) throw createError({ statusCode: 500, statusMessage: 'versions' })
    return listed(server)
  })
  registerEndpoint(`${at}/pages`, (event: H3Event) => {
    const { version, after } = getQuery(event)
    server.listings.push(`v${version} after ${after}`)
    const index = Number(version) * 100 + 1
    return Number(after) >= 1
      ? []
      : [{ id: index, index: 1, url: `https://docs.example.test/of-v${version}`, depth: 0, servedBy: 'PLAIN', outcome: 'FETCHED', reason: null,
          chars: 900, hasContent: true, fetchedAt: '2027-01-02T10:00:00Z' }]
  })
  registerEndpoint(`${at}/run`, { method: 'POST', handler: async (event: H3Event) => {
    server.writes.push([`POST ${at}/run`, await readBody(event) ?? null])
    const refusal = refused(event)
    if (refusal) return refusal
    const number = server.run.number + 1
    server.run = { ...scrapeVersion(number), state: 'PENDING', pagesRead: 0, pagesFetched: 0, combinedFile: null, completedAt: null }
    return scrapeJob(server)
  } })
  const switched = (method: 'POST' | 'DELETE', index: ScrapeJobIndex | null) => registerEndpoint(`${at}/index`, { method, handler: (event: H3Event) => {
    server.writes.push([`${method} ${at}/index`, null])
    const refusal = refused(event)
    if (refusal) return refusal
    server.index = index
    return scrapeJob(server)
  } })
  switched('POST', INDEXING)
  switched('DELETE', null)
  registerEndpoint(`${at}/search`, async (event: H3Event) => {
    const words = String(getQuery(event).q)
    server.searches.push(words)
    if (server.searchFails) throw createError({ statusCode: 500, statusMessage: 'search' })
    if (server.index?.state !== 'INDEXED') {
      setResponseStatus(event, 409)
      return { type: 'error', code: 'conflict', message: `Scrape job ${id} is not indexed yet.`, template: null }
    }
    const answer = { version: server.index.version, hits: [], filesGone: 0, more: false, ...server.found[words] }
    await server.searchHeld
    return answer
  })
  for (const number of [1, 2, 3, 4, 5]) {
    registerEndpoint(`${at}/versions/${number}/move`, { method: 'POST', handler: async (event: H3Event) => {
      const body = await readBody(event) as ScrapeVersionMove
      server.writes.push([`POST ${at}/versions/${number}/move`, body])
      await server.held
      const refusal = refused(event)
      if (refusal) return refusal
      const held = server.versions.find(version => version.number === number)!
      server.versions = server.versions.filter(version => version !== held).toSpliced(body.to, 0, held)
      return listed(server)
    } })
    registerEndpoint(`${at}/versions/${number}`, { method: 'DELETE', handler: (event: H3Event) => {
      server.writes.push([`DELETE ${at}/versions/${number}`, null])
      const refusal = refused(event)
      if (refusal) return refusal
      server.versions = server.versions.filter(version => version.number !== number)
      return listed(server)
    } })
  }
  return server
}
