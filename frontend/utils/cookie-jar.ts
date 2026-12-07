/**
 * JF-376: a skill's cookie jar as the Secrets panel reads and shows it. The browser reads an export only to preview it;
 * the server's `CookieJar.fromPaste` reads it again on Save and decides. No function here returns or quotes a value.
 */

/**
 * A cookie as the panel lists it: `domain` lower case with no leading dot, null for a map read in the browser, which
 * names none. `guessed` is a copy of a map's cookie the server set for one host; `change` is what the proxy's last
 * update did to it.
 */
export interface JarCookie {
  name: string
  domain: string | null
  hostOnly: boolean
  guessed?: boolean
  path: string
  expiresAt: string | null
  change?: 'changed' | 'added' | 'replaced' | null
}

export interface GoneCookie {
  name: string
  domain: string
  hostOnly: boolean
  path: string
}

export interface ExpiredCookie extends GoneCookie {
  at: string
}

export interface JarUpdate {
  at: string
  hosts: string[]
  changed: number
  added: number
  removed: GoneCookie[]
}

/** What the browser read of an export: names, scopes and lifetimes. The text itself stays with the caller. */
export interface ExportRead {
  form: 'list' | 'map'
  cookies: JarCookie[]
  /** Already expired when read, so left out, as the server leaves them out. */
  expired: ExpiredCookie[]
  /** The file it came from, or null for a paste. */
  file: string | null
}

export type ReadResult = ({ ok: true } & Omit<ExportRead, 'file'>) | { ok: false, message: string }

/** An export for one site runs to kilobytes: a bigger file is the wrong one, refused before it is read. */
export const MAX_EXPORT_BYTES = 1024 * 1024
/** CookieJar.MAX_EXPORT_CHARS on the server: the longest export it takes, as long as a file this panel reads. */
export const MAX_EXPORT_CHARS = 1024 * 1024
/** CookieJar.MAX_COOKIES on the server. */
export const MAX_COOKIES = 100

// UTF-16 code-unit order, Java's String.compareTo, which the server sorts by: localeCompare would not match it.
const byCodeUnit = (x: string, y: string): number => Number(x > y) - Number(x < y)

/**
 * `host` up to its first `stops` character, so without the port or path cookies ignore. A search, since
 * `.replace(/[:/].*$/, '')` backtracks quadratically on a line break.
 */
function bareHost(host: string, stops = /[:/]/): string {
  const cut = host.search(stops)
  return cut < 0 ? host : host.slice(0, cut)
}

/** RFC 6265 §5.3: one cookie per name, domain and path. */
export function cookieKey(c: { name: string, domain: string | null, path: string }): string {
  return `${c.name}\u0000${c.domain ?? ''}\u0000${c.path}`
}

export function byNameDomainPath(a: { name: string, domain: string | null, path: string },
  b: { name: string, domain: string | null, path: string }): number {
  return byCodeUnit(a.name, b.name) || byCodeUnit(a.domain ?? '', b.domain ?? '') || byCodeUnit(a.path, b.path)
}

/** "a", "a and b", "a, b and c". */
export function listText(items: string[], and = 'and'): string {
  if (items.length <= 1) return items.join('')
  return `${items.slice(0, -1).join(', ')} ${and} ${items.at(-1)}`
}

/** Whether a request to `host` (which may carry a port, which cookies ignore) gets the cookie, by domain-match. */
export function applies(c: JarCookie, host: string): boolean {
  if (c.domain === null) return true
  const h = bareHost(host.toLowerCase())
  return c.hostOnly ? h === c.domain : h === c.domain || h.endsWith(`.${c.domain}`)
}

/**
 * The fewest of the cookies' own domains that would send every one of `unsent`, the one sending the most first and
 * ties by name, as the server's none-sent refusal names them: a host-only cookie on a subdomain makes that subdomain
 * cover its parent's cookies too.
 */
export function coverHosts(unsent: JarCookie[]): string[] {
  let left = unsent.filter(c => c.domain !== null)
  const candidates = [...new Set(left.map(c => c.domain!))].sort(byCodeUnit)
  const out: string[] = []
  while (left.length) {
    let best = ''
    let most = 0
    for (const h of candidates) {
      const n = left.filter(c => applies(c, h)).length
      if (n > most) {
        best = h
        most = n
      }
    }
    if (!most) break
    out.push(best)
    left = left.filter(c => !applies(c, best))
  }
  return out
}

/**
 * How many of `cookies` the hosts send, and which hosts would send the rest. A typed host that gets none while another
 * gets some is named after the count, since "sent to a and b" would be false for it.
 */
export function sentLine(cookies: JarCookie[], hosts: string[]): string {
  const n = cookies.length
  if (!hosts.length) {
    return n === 1 ? 'Hosts is empty, so the cookie would not be sent.' : `Hosts is empty, so none of the ${n} would be sent.`
  }
  const unsent = cookies.filter(c => !hosts.some(h => applies(c, h)))
  const cover = coverHosts(unsent)
  const isAre = (k: number) => (k === 1 ? 'is' : 'are')
  const getting = hosts.filter(h => cookies.some(c => applies(c, h)))
  const idle = getting.length ? hosts.filter(h => !getting.includes(h)) : []
  const gets = idle.length === 1 ? 'gets' : 'get'
  const none = idle.length ? ` ${listText(idle)} ${gets} none.` : ''
  if (!unsent.length) return (n === 1 ? `The cookie is sent to ${listText(getting)}.` : `All ${n} are sent to ${listText(getting)}.`) + none
  const parentOf = hosts.map(h => bareHost(h.toLowerCase(), /:/))
    .flatMap(h => cover.filter(m => m.endsWith(`.${h}`)).map(m => [h, m]))[0]
  const exact = parentOf ? ` Hosts are exact: ${parentOf[0]} does not cover ${parentOf[1]}.` : ''
  const sent = n - unsent.length
  const C = listText(cover)
  if (sent === 0) {
    return n === 1
      ? `The cookie is not sent to ${listText(hosts)}. It needs ${C}, which ${isAre(cover.length)} not in Hosts.${exact}`
      : `None of the ${n} are sent to ${listText(hosts)}. They need ${C}, which ${isAre(cover.length)} not in Hosts.${exact}`
  }
  const other = unsent.length === 1 ? 'The other one needs' : `The other ${unsent.length} need`
  return `${sent} of ${n} ${isAre(sent)} sent to ${listText(getting)}. ${other} ${C}, which ${isAre(cover.length)} not in`
    + ` Hosts.${exact}${none}`
}

/** `sentLine` for a Replace with nothing pasted, which counts the jar's own cookies. */
export function keptSentLine(cookies: JarCookie[], hosts: string[]): string {
  const line = sentLine(cookies, hosts)
  return `The jar's current cookies: ${line.startsWith('Hosts') ? line : line[0]!.toLowerCase() + line.slice(1)}`
}

/** The mark on a cookie the hosts miss while they send others. */
export function neverSentMark(c: JarCookie): string {
  return c.hostOnly
    ? `Never sent: ${c.domain} is not in Hosts`
    : `Never sent: no host in Hosts is ${c.domain} or ends in .${c.domain}`
}

/** The stored row's line for cookies its own hosts never send, or '' when they send all. */
export function neverSentLine(cookies: JarCookie[], hosts: string[]): string {
  const unsent = cookies.filter(c => !hosts.some(h => applies(c, h)))
  if (!unsent.length) return ''
  const cover = coverHosts(unsent)
  const which = `${listText(cover)}, which ${cover.length === 1 ? 'is' : 'are'} not in Hosts.`
  const fix = ` Replace can add ${cover.length === 1 ? 'it' : 'them'} and keep the cookies.`
  if (cookies.length === 1) return `The cookie is never sent: it needs ${which}${fix}`
  return unsent.length === 1
    ? `1 of the ${cookies.length} is never sent: it needs ${which}${fix}`
    : `${unsent.length} of the ${cookies.length} are never sent: they need ${which}${fix}`
}

export function scopeText(c: { domain: string | null, hostOnly: boolean }): string {
  if (c.domain === null) return 'set for each host in Hosts'
  return c.hostOnly ? `${c.domain} only` : `${c.domain} and its subdomains`
}

export function readSummary(read: ExportRead): string {
  const n = read.cookies.length
  const k = read.expired.length
  const what = read.form === 'list' ? 'a list of name and value objects' : 'a map of name to value'
  const from = read.file ? `${read.file}, ${what}` : what
  const has = k === 1 ? 'has' : 'have'
  const left = k ? `, leaving out ${k} that ${has} expired` : ''
  return `Read ${n} ${n === 1 ? 'cookie' : 'cookies'} from ${from}${left}. ${n === 1 ? 'Its value stays' : 'Their values stay'} hidden.`
}

/** How many cookies the jar holds once saved with `hosts`: one read with no domain is set once for each host. */
export function jarSize(cookies: JarCookie[], hosts: string[]): number {
  const kept = new Set<string>()
  for (const c of cookies) {
    if (c.domain !== null) kept.add(cookieKey(c))
    else for (const h of hosts) kept.add(cookieKey({ name: c.name, domain: bareHost(h.toLowerCase()), path: '/' }))
  }
  return kept.size
}

/**
 * The server's refusal of a read whose copies, one per host for each cookie with no domain, would leave the jar more
 * than MAX_COOKIES, or '' when they would not.
 */
export function tooManyCopies(cookies: JarCookie[], hosts: string[]): string {
  const n = jarSize(cookies, hosts)
  if (n <= MAX_COOKIES || hosts.length < 2 || !cookies.some(c => c.domain === null)) return ''
  return `With ${hosts.length} hosts the jar would hold ${n} cookies, more than the ${MAX_COOKIES} it keeps: each cookie`
    + ' the export names without a domain is set once for each host.'
}

/** What a map becomes once saved: one host-only copy of each cookie per host in Hosts as it stands at Save. */
export function mapNote(hosts: string[], names: number): string {
  const base = 'A map names no domain, path or expiry, so JClaw sets each cookie'
  const later = 'A host added to Hosts later gets none of them until you paste the map again.'
  if (!hosts.length) return `${base} for each host in Hosts as it stands when you save, on every path, with no expiry.`
  if (hosts.length === 1) {
    return `${base} for ${hosts[0]} only, on every path, with no expiry, until the service sets its own cookie of that`
      + ` name. ${later}`
  }
  const each = hosts.length === 2 ? 'two' : String(hosts.length)
  return `${base} for each host in Hosts as it stands when you save, on every path, with no expiry: with ${hosts.length}`
    + ` hosts the jar holds ${names * hosts.length}, ${each} of each. The service's own cookie of a name replaces every`
    + ` copy. ${later}`
}

/** The proxy's last update, zero counts left out; `when` formats its time as the panel's other times are. */
export function updateLine(update: JarUpdate | null, hosts: string[], when: (iso: string) => string): string {
  if (!update) {
    return `Not updated by the proxy yet: it updates the jar when ${listText(hosts, 'or')} sets a cookie for a command`
      + ' given the jar'
  }
  const counts = ([[update.changed, 'changed'], [update.added, 'added'], [update.removed.length, 'removed']] as const)
    .filter(([n]) => n > 0).map(([n, w]) => `${n} ${w}`)
  return `Updated by the proxy ${when(update.at)}, from ${listText(update.hosts)}: `
    + (counts.length ? counts.join(', ') : 'no cookie changed')
}

/** The row's line for expired cookies, or '' when none has expired. */
export function expiredLine(left: number, expired: number): string {
  if (!expired) return ''
  const advice = ' If the skill can no longer sign in, export the cookies from your browser again and use Replace.'
  if (!left) return `All ${expired} cookies have expired, so the jar sends nothing.${advice}`
  return (expired === 1 ? '1 cookie has expired and is no longer sent.' : `${expired} cookies have expired and are no longer sent.`)
    + advice
}

export function toggleText(open: boolean, n: number): string {
  const verb = open ? 'Hide' : 'Show'
  if (n === 0) return `${verb} the expired cookies`
  return n === 1 ? `${verb} the cookie` : `${verb} the ${n} cookies`
}

export function replacePlaceholder(n: number): string {
  if (n === 0) return 'Leave empty to change only the hosts'
  return n === 1 ? 'Leave empty to keep the current cookie' : `Leave empty to keep the current ${n} cookies`
}

function itsCookies(n: number): string {
  if (n === 0) return 'its cookies'
  return n === 1 ? 'its cookie' : `its ${n} cookies`
}

export function deleteJarText(name: string, n: number, hosts: string[]): string {
  return `Delete ${name}? The skill's commands no longer get ${itsCookies(n)}, and the cookies ${listText(hosts)}`
    + ` ${hosts.length === 1 ? 'sets' : 'set'} reach every command again. The jar cannot be recovered.`
}

/** No control character, no `;`, and no space at either end: what the server's CookieJar.sendable refuses. */
function sendable(t: string): boolean {
  return t === t.trim() && ![...t].some((ch) => {
    const c = ch.codePointAt(0)!
    return c < 0x20 || c === 0x7F || ch === ';'
  })
}

/** A host name or an IPv4 address, as OkHttp's Cookie.Builder.domain takes one. */
function hostName(d: string): boolean {
  return /^(?=.{1,253}$)(?!-)[a-z0-9-]{1,63}(?<!-)(\.(?!-)[a-z0-9-]{1,63}(?<!-))*$/i.test(d)
}

function cookieFault(label: string, name: string, value: string, domain: string | null, path: string): string | null {
  if (!sendable(name) || name.includes('=')) {
    return `${label} has a name no Cookie header can carry: it holds an =, a ; or a control character, or starts or ends with a space.`
  }
  if (!sendable(value)) {
    return `${label} has a value no Cookie header can carry: it holds a ; or a control character, or starts or ends with a space.`
  }
  if (!path.startsWith('/')) return `${label} has a path that does not start with /.`
  if (domain !== null && !hostName(domain)) return `${label} has a domain that is not a host name.`
  return null
}

const NO_COOKIES = 'This export holds no cookies. Export them again from a browser tab that is signed in to the service.'

function tooMany(n: number) {
  return `This export holds ${n} cookies, more than the ${MAX_COOKIES} a jar keeps. Export only this service's cookies,`
    + ' from a tab open on it.'
}

type ListedCookie = JarCookie & { expiresMs: number | null }

/** An item's name and value, or the refusal of either. */
function nameAndValue(o: Record<string, unknown>, at: string): { name: string, value: string, label: string } | string {
  if (o.name != null && typeof o.name !== 'string') return `${at} has a name that is not text.`
  if (!o.name) return `${at} has no name. Each cookie in a list needs a name and a value.`
  const name = o.name as string
  const label = `${at} (${name})`
  if (o.value != null && typeof o.value !== 'string') return `${label} has a value that is not text.`
  if (o.value == null) return `${label} has no value. Each cookie in a list needs a name and a value.`
  return { name, value: o.value as string, label }
}

/** The refusal of a field that scopes or times an item with a domain, or null when each has its type. */
function scopeFault(o: Record<string, unknown>, label: string): string | null {
  if (o.path != null && typeof o.path !== 'string') return `${label} has a path that is not text.`
  for (const f of ['hostOnly', 'session'] as const) {
    if (o[f] != null && typeof o[f] !== 'boolean') return `${label} has a ${f} that is not true or false.`
  }
  const exp = o.expirationDate
  if (o.session !== true && (typeof exp === 'string' || typeof exp === 'boolean')) {
    return `${label} has an expirationDate that is not a number of seconds.`
  }
  for (const f of ['secure', 'httpOnly'] as const) {
    if (o[f] != null && typeof o[f] !== 'boolean') return `${label} has a ${f} that is not true or false.`
  }
  return null
}

function scopedCookie(o: Record<string, unknown>, label: string, name: string, value: string,
  domainText: string): ListedCookie | string {
  const domain = domainText.replace(/^\./, '').toLowerCase()
  const path = typeof o.path === 'string' && o.path ? o.path : '/'
  const fault = cookieFault(label, name, value, domain, path)
  if (fault) return fault
  const exp = o.expirationDate
  const expiresMs = o.session === true || typeof exp !== 'number' ? null : Math.trunc(exp * 1000)
  return {
    name,
    domain,
    hostOnly: typeof o.hostOnly === 'boolean' ? o.hostOnly : !domainText.startsWith('.'),
    path,
    expiresAt: expiresMs === null ? null : new Date(expiresMs).toISOString(),
    expiresMs,
  }
}

/**
 * One list item, or the refusal the server would make of it, checked in the server's order. An item with no domain
 * becomes the server's copy per host, on path / with no expiry, so its path, flags and expiry are never read.
 */
function listItem(item: unknown, at: string): ListedCookie | string {
  if (!item || typeof item !== 'object' || Array.isArray(item)) return `${at} is not an object with a name and a value.`
  const o = item as Record<string, unknown>
  const named = nameAndValue(o, at)
  if (typeof named === 'string') return named
  const { name, value, label } = named
  if (o.domain != null && typeof o.domain !== 'string') return `${label} has a domain that is not text.`
  const domainText = typeof o.domain === 'string' && o.domain.trim() ? o.domain : null
  if (domainText === null) {
    const fault = cookieFault(label, name, value, null, '/')
    return fault ?? { name, domain: null, hostOnly: true, path: '/', expiresAt: null, expiresMs: null }
  }
  return scopeFault(o, label) ?? scopedCookie(o, label, name, value, domainText)
}

/** The refusal of text that is not JSON, naming only the position the engine's message gives. */
function notJson(e: unknown): ReadResult {
  // The engine's own message can quote the text around the fault, so only its position is taken from it.
  const at = /position (\d+)/.exec(String(e))?.[1]
  const where = at ? ` (it stops making sense at character ${Number(at) + 1})` : ''
  return {
    ok: false,
    message: `This is not JSON${where}. Paste the whole export, from its first [ or { to its last ] or }.`,
  }
}

function readList(data: unknown[], now: number): ReadResult {
  if (!data.length) return { ok: false, message: NO_COOKIES }
  const kept = new Map<string, JarCookie>()
  const expired = new Map<string, ExpiredCookie>()
  for (const [i, item] of data.entries()) {
    const c = listItem(item, `Cookie ${i + 1} of ${data.length}`)
    if (typeof c === 'string') return { ok: false, message: c }
    const { expiresMs, ...cookie } = c
    // A later cookie with the same name, domain and path replaces an earlier one, as a browser's store would.
    if (expiresMs !== null && expiresMs <= now) {
      expired.set(cookieKey(cookie), {
        name: cookie.name, domain: cookie.domain!, hostOnly: cookie.hostOnly, path: cookie.path, at: cookie.expiresAt!,
      })
    }
    else {
      kept.set(cookieKey(cookie), cookie)
    }
  }
  if (!kept.size) {
    return { ok: false, message: 'Every cookie in this export has expired. Export them again from a browser tab that is signed in to the service.' }
  }
  if (kept.size > MAX_COOKIES) return { ok: false, message: tooMany(kept.size) }
  const leftOut = [...expired.entries()].filter(([k]) => !kept.has(k)).map(([, c]) => c)
  return { ok: true, form: 'list', cookies: [...kept.values()], expired: leftOut }
}

function readMap(data: Record<string, unknown>): ReadResult {
  const entries = Object.entries(data)
  if (!entries.length) return { ok: false, message: NO_COOKIES }
  const bad = entries.find(([, v]) => typeof v !== 'string')
  if (bad) return { ok: false, message: `The value of ${bad[0]} is not text. In a map, each name needs a text value.` }
  for (const [name, value] of entries) {
    const fault = cookieFault(`Cookie ${name}`, name, value as string, null, '/')
    if (fault) return { ok: false, message: fault }
  }
  if (entries.length > MAX_COOKIES) return { ok: false, message: tooMany(entries.length) }
  return {
    ok: true,
    form: 'map',
    cookies: entries.map(([name]) => ({ name, domain: null, hostOnly: true, path: '/', expiresAt: null })),
    expired: [],
  }
}

/**
 * Reads an export as the server's CookieJar.fromPaste does, and refuses what it refuses, in the panel's own words: a
 * list of cookie objects as a cookie-export extension saves them, or a map of name to value. A cookie already expired
 * at `now` is left out and returned apart. A message names a position or a cookie's place and name, never a value or
 * the text around it.
 */
export function readExport(text: string, now: number): ReadResult {
  if (text.length > MAX_EXPORT_CHARS) {
    return {
      ok: false,
      message: `The export is longer than ${MAX_EXPORT_CHARS} characters, too long for a cookie export, which is a few`
        + ' kilobytes.',
    }
  }
  const t = text.trim()
  if (!t) return { ok: false, message: 'The export is empty.' }
  if (/^# (Netscape )?HTTP Cookie File/i.test(t) || /^[^\s{[]+\t(TRUE|FALSE)\t/m.test(t)) {
    return { ok: false, message: 'This is a cookies.txt file, which JClaw does not read. Export the cookies as JSON instead.' }
  }
  let data: unknown
  try {
    data = JSON.parse(t)
  }
  catch (e) {
    return notJson(e)
  }
  if (Array.isArray(data)) return readList(data, now)
  if (data && typeof data === 'object') return readMap(data as Record<string, unknown>)
  return { ok: false, message: 'This is neither a list of cookies nor a map of name to value.' }
}

/** A file too big to be an export, refused before it is read. */
export function fileTooBig(name: string, size: string): string {
  return `${name} is ${size}, too big for a cookie export, which is a few kilobytes. Choose the export file.`
}
