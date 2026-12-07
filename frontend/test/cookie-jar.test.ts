import { describe, it, expect } from 'vitest'
import {
  MAX_COOKIES, coverHosts, deleteJarText, expiredLine, keptSentLine, mapNote, neverSentLine, neverSentMark, readExport,
  readSummary, replacePlaceholder, sentLine, toggleText, updateLine, type JarCookie,
} from '~/utils/cookie-jar'

/**
 * JF-376: what the Secrets panel reads from a cookie export and says about it before Save. The read refuses what the
 * server's CookieJar.fromPaste refuses, and the count line names the hosts the server's refusal would.
 */

const NOW = Date.parse('2026-12-07T04:50:00Z')
const LATER = (NOW + 86_400_000) / 1000
const EARLIER = (NOW - 1000) / 1000

const item = (over: Record<string, unknown> = {}) => ({ name: 'sid', value: 'stand-in', domain: '.example.com', path: '/', ...over })
const read = (data: unknown) => readExport(typeof data === 'string' ? data : JSON.stringify(data), NOW)
const message = (data: unknown) => {
  const r = read(data)
  return r.ok ? 'read' : r.message
}
const jc = (name: string, domain: string | null, hostOnly = false): JarCookie =>
  ({ name, domain, hostOnly, path: '/', expiresAt: null })

describe('readExport', () => {
  it('reads a list as a cookie-export extension saves it, leading dot for a domain cookie and none for host-only', () => {
    const r = read([
      item({ name: 'a', expirationDate: LATER }),
      item({ name: 'b', domain: 'learning.example.com', hostOnly: true, session: true }),
    ])
    expect(r).toEqual({
      ok: true,
      form: 'list',
      cookies: [
        { name: 'a', domain: 'example.com', hostOnly: false, path: '/', expiresAt: new Date(LATER * 1000).toISOString() },
        { name: 'b', domain: 'learning.example.com', hostOnly: true, path: '/', expiresAt: null },
      ],
      expired: [],
    })
  })

  it('reads a map of name to value as cookies with no domain, path or expiry', () => {
    expect(read({ jwt: 'stand-in', rt: 'stand-in' })).toEqual({
      ok: true,
      form: 'map',
      cookies: [
        { name: 'jwt', domain: null, hostOnly: true, path: '/', expiresAt: null },
        { name: 'rt', domain: null, hostOnly: true, path: '/', expiresAt: null },
      ],
      expired: [],
    })
  })

  it('leaves out a cookie that has expired and names it apart, and keeps one that expires later', () => {
    const r = read([item({ name: 'old', expirationDate: EARLIER }), item({ name: 'new', expirationDate: LATER })])
    expect(r.ok && r.cookies.map(c => c.name)).toEqual(['new'])
    expect(r.ok && r.expired).toEqual([
      { name: 'old', domain: 'example.com', hostOnly: false, path: '/', at: new Date(EARLIER * 1000).toISOString() },
    ])
  })

  it('refuses an export in which every cookie has expired', () => {
    expect(message([item({ expirationDate: EARLIER })]))
      .toBe('Every cookie in this export has expired. Export them again from a browser tab that is signed in to the service.')
  })

  it('takes a later cookie of the same name, domain and path in place of the earlier, as a browser does', () => {
    const r = read([item({ expirationDate: EARLIER }), item({ expirationDate: LATER })])
    expect(r.ok && [r.cookies.length, r.expired.length]).toEqual([1, 0])
  })

  it('keeps 100 cookies and refuses 101', () => {
    const list = (n: number) => Array.from({ length: n }, (_, i) => item({ name: `c${i}` }))
    expect(message(list(MAX_COOKIES))).toBe('read')
    expect(message(list(MAX_COOKIES + 1)))
      .toBe('This export holds 101 cookies, more than the 100 a jar keeps. Export only this service\'s cookies, from a tab open on it.')
  })

  it('refuses what the server refuses, in its order and words, naming a cookie by place and name, never by value', () => {
    expect(message('')).toBe('The export is empty.')
    expect(message('# Netscape HTTP Cookie File\n.example.com\tTRUE\t/\tTRUE\t0\tsid\tstand-in'))
      .toBe('This is a cookies.txt file, which JClaw does not read. Export the cookies as JSON instead.')
    expect(message('[{"name": "sid", "value": "stand-in",')).toBe(
      'This is not JSON (it stops making sense at character 38). Paste the whole export, from its first [ or { to its last ] or }.')
    expect(message([])).toBe('This export holds no cookies. Export them again from a browser tab that is signed in to the service.')
    expect(message({})).toBe('This export holds no cookies. Export them again from a browser tab that is signed in to the service.')
    expect(message('"stand-in"')).toBe('This is neither a list of cookies nor a map of name to value.')
    expect(message(['x'])).toBe('Cookie 1 of 1 is not an object with a name and a value.')
    expect(message([{ value: 'stand-in' }])).toBe('Cookie 1 of 1 has no name. Each cookie in a list needs a name and a value.')
    expect(message([{ name: 3, value: 'stand-in' }])).toBe('Cookie 1 of 1 has a name that is not text.')
    expect(message([item(), { name: 'sid2' }]))
      .toBe('Cookie 2 of 2 (sid2) has no value. Each cookie in a list needs a name and a value.')
    expect(message([item({ value: 7 })])).toBe('Cookie 1 of 1 (sid) has a value that is not text.')
    expect(message([item({ domain: 7 })])).toBe('Cookie 1 of 1 (sid) has a domain that is not text.')
    expect(message([item({ path: 7 })])).toBe('Cookie 1 of 1 (sid) has a path that is not text.')
    expect(message([item({ hostOnly: 'yes' })])).toBe('Cookie 1 of 1 (sid) has a hostOnly that is not true or false.')
    expect(message([item({ expirationDate: '2027' })])).toBe('Cookie 1 of 1 (sid) has an expirationDate that is not a number of seconds.')
    expect(message([item({ secure: 1 })])).toBe('Cookie 1 of 1 (sid) has a secure that is not true or false.')
    expect(message([item({ name: 'a=b' })])).toBe(
      'Cookie 1 of 1 (a=b) has a name no Cookie header can carry: it holds an =, a ; or a control character, or starts or ends with a space.')
    expect(message([item({ value: 'stand;in' })])).toBe(
      'Cookie 1 of 1 (sid) has a value no Cookie header can carry: it holds a ; or a control character, or starts or ends with a space.')
    expect(message([item({ path: 'books' })])).toBe('Cookie 1 of 1 (sid) has a path that does not start with /.')
    expect(message([item({ domain: 'exa mple.com' })])).toBe('Cookie 1 of 1 (sid) has a domain that is not a host name.')
    expect(message({ jwt: 3 })).toBe('The value of jwt is not text. In a map, each name needs a text value.')
  })

  it('reads an expirationDate given as text when the cookie is a session cookie, which never reads it', () => {
    expect(message([item({ session: true, expirationDate: 'never' })])).toBe('read')
  })

  it('never puts a value, or the text around a JSON fault, into a refusal', () => {
    const r = read('[{"name": "sid", "value": "secret-ish-value" oops}]')
    expect(r.ok).toBe(false)
    expect(!r.ok && r.message.includes('secret-ish')).toBe(false)
  })
})

describe('the count line', () => {
  const books = [jc('a', 'oreilly.com'), jc('b', 'oreilly.com'), jc('alb', 'learning.oreilly.com', true)]

  it('says all are sent, naming each host that gets one', () => {
    expect(sentLine(books, ['learning.oreilly.com'])).toBe('All 3 are sent to learning.oreilly.com.')
    expect(sentLine([books[0]!], ['learning.oreilly.com'])).toBe('The cookie is sent to learning.oreilly.com.')
  })

  it('names the host that would send the rest, and says hosts are exact when a parent was typed', () => {
    expect(sentLine(books, ['oreilly.com'])).toBe('2 of 3 are sent to oreilly.com. The other one needs learning.oreilly.com,'
      + ' which is not in Hosts. Hosts are exact: oreilly.com does not cover learning.oreilly.com.')
  })

  it('says none is sent, and with an empty Hosts says so', () => {
    expect(sentLine(books, ['safaribooksonline.com']))
      .toBe('None of the 3 are sent to safaribooksonline.com. They need learning.oreilly.com, which is not in Hosts.')
    expect(sentLine(books, [])).toBe('Hosts is empty, so none of the 3 would be sent.')
    expect(sentLine([books[0]!], [])).toBe('Hosts is empty, so the cookie would not be sent.')
  })

  it('names a typed host that gets none while another gets some', () => {
    expect(sentLine(books, ['learning.oreilly.com', 'www.example.org']))
      .toBe('All 3 are sent to learning.oreilly.com. www.example.org gets none.')
  })

  it('counts the jar\'s own cookies in a Replace with nothing pasted', () => {
    expect(keptSentLine(books, ['learning.oreilly.com'])).toBe('The jar\'s current cookies: all 3 are sent to learning.oreilly.com.')
    expect(keptSentLine(books, [])).toBe('The jar\'s current cookies: Hosts is empty, so none of the 3 would be sent.')
  })

  it('covers with the fewest hosts, the one sending the most first', () => {
    expect(coverHosts([jc('a', 'a.example.com', true), jc('b', 'example.com'), jc('c', 'other.org')]))
      .toEqual(['a.example.com', 'other.org'])
    expect(coverHosts([])).toEqual([])
  })

  it('breaks a tie between hosts sending as many by name, as the server\'s refusal orders them', () => {
    expect(coverHosts([jc('x', 'b.example.com', true), jc('y', 'a-b.example.com', true), jc('z', 'a.example.com', true)]))
      .toEqual(['a-b.example.com', 'a.example.com', 'b.example.com'])
  })

  it('marks a cookie never sent by its scope', () => {
    expect(neverSentMark(books[2]!)).toBe('Never sent: learning.oreilly.com is not in Hosts')
    expect(neverSentMark(books[0]!)).toBe('Never sent: no host in Hosts is oreilly.com or ends in .oreilly.com')
  })
})

describe('the stored row', () => {
  const when = (iso: string) => iso.slice(11, 16)

  it('says which cookies the jar\'s own hosts never send, and nothing when they send all', () => {
    const cookies = [jc('a', 'oreilly.com'), jc('alb', 'learning.oreilly.com', true)]
    expect(neverSentLine(cookies, ['oreilly.com'])).toBe('1 of the 2 is never sent: it needs learning.oreilly.com, which is not'
      + ' in Hosts. Replace can add it and keep the cookies.')
    expect(neverSentLine(cookies, ['learning.oreilly.com'])).toBe('')
    expect(neverSentLine([cookies[1]!], ['oreilly.com'])).toBe('The cookie is never sent: it needs learning.oreilly.com, which is'
      + ' not in Hosts. Replace can add it and keep the cookies.')
  })

  it('names the last update\'s hosts and counts, leaving out a zero, or says the proxy has not updated it', () => {
    expect(updateLine({ at: '2026-12-07T06:32:05Z', hosts: ['learning.oreilly.com'], changed: 4, added: 0, removed: [] }, [], when))
      .toBe('Updated by the proxy 06:32, from learning.oreilly.com: 4 changed')
    expect(updateLine({ at: '2026-12-07T06:32:05Z', hosts: ['a.test', 'b.test'], changed: 0, added: 0, removed: [] }, [], when))
      .toBe('Updated by the proxy 06:32, from a.test and b.test: no cookie changed')
    expect(updateLine(null, ['a.test', 'b.test'], when))
      .toBe('Not updated by the proxy yet: it updates the jar when a.test or b.test sets a cookie for a command given the jar')
  })

  it('says how many have expired, and when none is left that the jar sends nothing', () => {
    const advice = ' If the skill can no longer sign in, export the cookies from your browser again and use Replace.'
    expect(expiredLine(3, 0)).toBe('')
    expect(expiredLine(3, 1)).toBe(`1 cookie has expired and is no longer sent.${advice}`)
    expect(expiredLine(3, 2)).toBe(`2 cookies have expired and are no longer sent.${advice}`)
    expect(expiredLine(0, 2)).toBe(`All 2 cookies have expired, so the jar sends nothing.${advice}`)
  })

  it('names the toggle and the Replace placeholder by the jar\'s count', () => {
    expect([toggleText(false, 0), toggleText(true, 1), toggleText(false, 11)])
      .toEqual(['Show the expired cookies', 'Hide the cookie', 'Show the 11 cookies'])
    expect([replacePlaceholder(0), replacePlaceholder(1), replacePlaceholder(11)]).toEqual([
      'Leave empty to change only the hosts', 'Leave empty to keep the current cookie', 'Leave empty to keep the current 11 cookies'])
  })

  it('says what deleting the jar gives back', () => {
    expect(deleteJarText('BOOKS', 11, ['learning.oreilly.com'])).toBe('Delete BOOKS? The skill\'s commands no longer get its 11'
      + ' cookies, and the cookies learning.oreilly.com sets reach every command again. The jar cannot be recovered.')
    expect(deleteJarText('BOOKS', 1, ['a.test', 'b.test'])).toBe('Delete BOOKS? The skill\'s commands no longer get its cookie,'
      + ' and the cookies a.test and b.test set reach every command again. The jar cannot be recovered.')
  })
})

describe('the read summary and the map note', () => {
  it('names the form, the file and what was left out', () => {
    expect(readSummary({ form: 'list', cookies: [jc('a', 'x.test')], expired: [], file: null }))
      .toBe('Read 1 cookie from a list of name and value objects. Its value stays hidden.')
    expect(readSummary({
      form: 'list',
      cookies: [jc('a', 'x.test'), jc('b', 'x.test')],
      expired: [{ name: 'c', domain: 'x.test', hostOnly: false, path: '/', at: '2026-12-07T00:00:00Z' }],
      file: 'cookies.json',
    })).toBe('Read 2 cookies from cookies.json, a list of name and value objects, leaving out 1 that has expired. Their values'
      + ' stay hidden.')
    expect(readSummary({ form: 'map', cookies: [jc('a', null), jc('b', null)], expired: [], file: null }))
      .toBe('Read 2 cookies from a map of name to value. Their values stay hidden.')
  })

  it('says a map is set for the hosts as they stand at Save, and counts its copies', () => {
    expect(mapNote(['a.test', 'b.test'], 4)).toBe('A map names no domain, path or expiry, so JClaw sets each cookie for each'
      + ' host in Hosts as it stands when you save, on every path, with no expiry: with 2 hosts the jar holds 8, two of each.'
      + ' The service\'s own cookie of a name replaces every copy. A host added to Hosts later gets none of them until you'
      + ' paste the map again.')
    expect(mapNote([], 4)).toBe('A map names no domain, path or expiry, so JClaw sets each cookie for each host in Hosts as it'
      + ' stands when you save, on every path, with no expiry.')
  })
})
