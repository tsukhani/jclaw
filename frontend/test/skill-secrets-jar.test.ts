import { describe, it, expect, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper, type DOMWrapper } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { readBody, setResponseStatus } from 'h3'
import { clearNuxtData } from '#app'
import SkillSecretsPanel from '~/components/SkillSecretsPanel.vue'
import ConfirmDialog from '~/components/ConfirmDialog.vue'

/**
 * JF-376: a skill's cookie jar in its Secrets panel. The export is read in the browser and never drawn, from a paste,
 * typed text, a chosen file or a drop; the panel says which cookies the hosts send before Save, sends the export's text
 * with the hosts in one PUT, and lists a stored jar's cookies by name and scope, never by value.
 */

const NAME = 'BOOKS_COOKIES'
const DECLARED = {
  name: NAME, description: 'The site\'s sign-in cookies', exampleHosts: ['secret-stub.test'], optional: false, set: false,
  setIn: null, setInState: null, filledBySignIn: false, renewed: false, suggested: null, unreadableSuggestion: null, jar: true,
}
// 2100-01-01: far enough that no run of this test sees it expire.
const LATER = 4102444800
const EXPORT = JSON.stringify([
  { name: 'sess', value: 'stand-in', domain: '.secret-stub.test', path: '/', expirationDate: LATER },
  { name: 'pref', value: 'stand-in', domain: 'secret-stub.test', hostOnly: true, path: '/library/', session: true },
  { name: 'alb', value: 'stand-in', domain: 'learn.secret-stub.test', hostOnly: true, path: '/', session: true },
])
const cookie = (name: string, domain: string, hostOnly: boolean, path = '/', change: string | null = null) =>
  ({ name, domain, hostOnly, guessed: false, path, expiresAt: null, change })
const SET_AT = '2026-12-07T04:52:10Z'
const jar = (over: Record<string, unknown> = {}) => ({
  name: NAME, hosts: ['secret-stub.test'], setAt: SET_AT, hasValue: true, capture: null, renewedAt: null, jar: true,
  cookies: [cookie('pref', 'secret-stub.test', true, '/library/'), cookie('sess', 'secret-stub.test', true)],
  lastUpdate: null, expired: [], ...over,
})

let nextAgent = 3760
interface Listing { secrets: unknown[], expected: unknown[], missing: string[] }

/** Registers the agent's listing and its PUT, and returns what the PUT received. */
function serve(listing: Listing, put?: (body: Record<string, unknown>) => { status?: number, json: unknown }) {
  const id = nextAgent++
  const sent: Record<string, unknown>[] = []
  registerEndpoint(`/api/agents/${id}/skills/books/secrets`, () => ({ ...listing, settings: [], expectedSettings: [] }))
  registerEndpoint(`/api/agents/${id}/skills/books/kept`, () => ({ kept: [] }))
  registerEndpoint(`/api/agents/${id}/skills/books/secrets/${NAME}`, {
    method: 'PUT',
    handler: async (event) => {
      const body = await readBody(event) as Record<string, unknown>
      sent.push(body)
      const res = put?.(body) ?? { json: jar({ hosts: body.hosts }) }
      if (res.status) setResponseStatus(event, res.status)
      return res.json
    },
  })
  return { id, sent }
}

const mounted: VueWrapper[] = []
async function mount(id: number) {
  const wrapper = await mountSuspended(defineComponent({
    setup: () => () => h('div', [h(SkillSecretsPanel, { agentId: id, skillName: 'books' }), h(ConfirmDialog)]),
  }), { attachTo: document.body })
  mounted.push(wrapper)
  await settle()
  return wrapper
}

async function settle() {
  await flushPromises()
  await flushPromises()
}

/** File.text() resolves on a later task than a microtask flush reaches. */
async function settleFile() {
  await new Promise(r => setTimeout(r, 20))
  await settle()
}

const text = (w: DOMWrapper<Element> | VueWrapper) => w.text().replace(/\s+/g, ' ').trim()
const shown = (w: VueWrapper, testId: string) => text(w.find(`[data-testid="${testId}"]`))
const button = (w: VueWrapper, name: string) => w.findAll('button').find(b => (b.attributes('aria-label') ?? text(b)) === name)!
const focused = () => {
  const el = document.activeElement as HTMLElement | null
  return el?.dataset.testid ?? el?.getAttribute('name') ?? el?.textContent?.trim() ?? null
}

/** A paste as the browser delivers it; the panel must take it before it lands in the field. */
async function paste(w: VueWrapper, value: string) {
  const ev = new Event('paste', { bubbles: true, cancelable: true })
  Object.defineProperty(ev, 'clipboardData', { value: { getData: (t: string) => (t === 'text' || t === 'text/plain' ? value : '') } })
  w.find('textarea[name="secret-jar"]').element.dispatchEvent(ev)
  await settle()
  return ev
}

async function drop(el: Element, files: File[], value = '') {
  const ev = new Event('drop', { bubbles: true, cancelable: true })
  Object.defineProperty(ev, 'dataTransfer', {
    value: { files, types: files.length ? ['Files'] : ['text/plain'], getData: () => value, dropEffect: 'none' },
  })
  el.dispatchEvent(ev)
  await settleFile()
  return ev
}

async function setHosts(w: VueWrapper, hosts: string) {
  await w.find('input[name="secret-hosts"]').setValue(hosts)
  // The count line follows Hosts once typing has paused for 500 ms.
  await new Promise(r => setTimeout(r, 550))
  await settle()
}

const exportFile = (name = 'cookies.json', content = EXPORT) => new File([content], name, { type: 'application/json' })

describe('SkillSecretsPanel, a cookie jar', () => {
  beforeEach(() => {
    clearNuxtData()
  })

  afterEach(() => {
    mounted.splice(0).forEach(w => w.unmount())
    document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
  })

  it('lists a declared jar with its pill, and its form takes an export, never a value or a renewal rule', async () => {
    const { id } = serve({ secrets: [], expected: [DECLARED], missing: [NAME] })
    const w = await mount(id)
    expect(shown(w, `declared-${NAME}`)).toBe(`${NAME}Cookie jarNeeds a valueThe site's sign-in cookies Add`)

    await button(w, `Add ${NAME}`).trigger('click')
    await settle()
    expect(w.find('textarea[name="secret-jar"]').exists()).toBe(true)
    expect(focused()).toBe('secret-jar')
    expect(w.findAll('input[name="secret-value"], select[name="secret-source"], input[name="secret-renew"]')).toHaveLength(0)
    expect(text(w.find('[data-testid="secret-form"]'))).toContain('Exact host names. Cookies these hosts set for a command'
      + ' given the jar go into the jar; no command sees a cookie they set.')
    expect(button(w, `Add ${NAME}`)).toBeUndefined()
  })

  it('reads a paste without drawing it, says which cookies the hosts send, and saves the export with the hosts', async () => {
    const { id, sent } = serve({ secrets: [], expected: [DECLARED], missing: [NAME] })
    const w = await mount(id)
    await button(w, `Add ${NAME}`).trigger('click')
    await settle()

    const ev = await paste(w, EXPORT)
    expect(ev.defaultPrevented).toBe(true)
    expect(shown(w, 'jar-read-summary')).toBe('Read 3 cookies from a list of name and value objects. Their values stay hidden.')
    expect(focused()).toBe('jar-read-summary')
    expect(shown(w, 'jar-sent-line')).toBe('Hosts is empty, so none of the 3 would be sent.')

    await setHosts(w, 'secret-stub.test')
    expect(shown(w, 'jar-sent-line')).toBe('2 of 3 are sent to secret-stub.test. The other one needs learn.secret-stub.test,'
      + ' which is not in Hosts. Hosts are exact: secret-stub.test does not cover learn.secret-stub.test.')
    expect(shown(w, 'cookie-alb')).toBe('alb••••••••, value hidden,learn.secret-stub.test only · path / · no expiry (a session'
      + ' cookie) Never sent: learn.secret-stub.test is not in Hosts')
    expect(w.html()).not.toContain('stand-in')

    await w.find('[data-testid="secret-save"]').trigger('click')
    await settle()
    expect(sent).toEqual([{ hosts: ['secret-stub.test'], value: EXPORT, jar: true }])
    expect(w.find('[data-testid="secret-form"]').exists()).toBe(false)
  })

  it('says before Save when a map\'s copies for each host would pass the jar\'s 100 cookies, and not at 100', async () => {
    const names = (n: number) => JSON.stringify(Object.fromEntries(Array.from({ length: n }, (_, i) => [`c${i}`, 'stand-in'])))
    const { id } = serve({ secrets: [], expected: [DECLARED], missing: [NAME] })
    const w = await mount(id)
    await button(w, `Add ${NAME}`).trigger('click')
    await settle()

    await paste(w, names(51))
    await setHosts(w, 'secret-stub.test')
    expect(shown(w, 'jar-sent-line')).toBe('All 51 are sent to secret-stub.test.')
    await setHosts(w, 'secret-stub.test, api.secret-stub.test')
    expect(shown(w, 'jar-sent-line')).toBe('With 2 hosts the jar would hold 102 cookies, more than the 100 it keeps: each'
      + ' cookie the export names without a domain is set once for each host.')
    expect(w.find('[data-testid="jar-sent-line"]').classes()).toContain('text-warning')

    await button(w, 'Paste a different export').trigger('click')
    await settle()
    await paste(w, names(50))
    expect(shown(w, 'jar-sent-line')).toBe('All 50 are sent to secret-stub.test and api.secret-stub.test.')
  })

  it('refuses an export longer than the server takes, in its words, and reads one exactly that long', async () => {
    const { id } = serve({ secrets: [], expected: [DECLARED], missing: [NAME] })
    const w = await mount(id)
    await button(w, `Add ${NAME}`).trigger('click')
    await settle()

    const longest = EXPORT + ' '.repeat(1024 * 1024 - EXPORT.length)
    await paste(w, `${longest} `)
    expect(shown(w, 'jar-read-error')).toBe('The export is longer than 1048576 characters, too long for a cookie export,'
      + ' which is a few kilobytes.')
    await paste(w, longest)
    expect(shown(w, 'jar-read-summary')).toBe('Read 3 cookies from a list of name and value objects. Their values stay hidden.')
  })

  it('reads typed text once focus leaves the field and clears the field', async () => {
    const { id } = serve({ secrets: [], expected: [DECLARED], missing: [NAME] })
    const w = await mount(id)
    await button(w, `Add ${NAME}`).trigger('click')
    await settle()
    const field = w.find('textarea[name="secret-jar"]')
    ;(field.element as HTMLTextAreaElement).value = '{"jwt": "stand-in"}'
    await field.trigger('blur')
    await settle()
    expect(shown(w, 'jar-read-summary')).toBe('Read 1 cookie from a map of name to value. Its value stays hidden.')
    expect(w.find('textarea[name="secret-jar"]').exists()).toBe(false)
    expect(w.html()).not.toContain('stand-in')
  })

  it('refuses what the server refuses, in the field\'s alert, and keeps focus in the field', async () => {
    const { id, sent } = serve({ secrets: [], expected: [DECLARED], missing: [NAME] })
    const w = await mount(id)
    await button(w, `Add ${NAME}`).trigger('click')
    await settle()
    ;(w.find('textarea[name="secret-jar"]').element as HTMLElement).focus()
    await paste(w, '# Netscape HTTP Cookie File\n.secret-stub.test\tTRUE\t/\tTRUE\t0\tsid\tstand-in')
    expect(shown(w, 'jar-read-error')).toBe('This is a cookies.txt file, which JClaw does not read. Export the cookies as JSON instead.')
    expect(w.find('textarea[name="secret-jar"]').attributes('aria-invalid')).toBe('true')
    expect(focused()).toBe('secret-jar')
    expect(sent).toEqual([])
  })

  it('reads a chosen file, and refuses one over 1 MB unread', async () => {
    const { id } = serve({ secrets: [], expected: [DECLARED], missing: [NAME] })
    const w = await mount(id)
    await button(w, `Add ${NAME}`).trigger('click')
    await settle()
    const input = w.find('[data-testid="jar-file"]')
    Object.defineProperty(input.element, 'files', { value: [exportFile('big.json', 'x'.repeat(1024 * 1024 + 1))], configurable: true })
    await input.trigger('change')
    await settleFile()
    expect(shown(w, 'jar-read-error')).toBe('big.json is 1.0 MB, too big for a cookie export, which is a few kilobytes. Choose the export file.')

    Object.defineProperty(input.element, 'files', { value: [exportFile('cookies.json', JSON.stringify([{ name: 'a', value: 'stand-in' }]).padEnd(1024 * 1024))], configurable: true })
    await input.trigger('change')
    await settleFile()
    expect(shown(w, 'jar-read-summary')).toBe('Read 1 cookie from cookies.json, a list of name and value objects. Its value stays hidden.')
  })

  it('reads one file dropped on the form, and refuses two', async () => {
    const { id } = serve({ secrets: [], expected: [DECLARED], missing: [NAME] })
    const w = await mount(id)
    await button(w, `Add ${NAME}`).trigger('click')
    await settle()
    const form = w.find('[data-testid="secret-form"]').element
    const two = await drop(form, [exportFile('a.json'), exportFile('b.json')])
    expect(two.defaultPrevented).toBe(true)
    expect(shown(w, 'jar-read-error')).toBe('Drop one export file at a time, not 2.')

    await drop(form, [exportFile('learn_cookies.json')])
    expect(shown(w, 'jar-read-summary')).toBe('Read 3 cookies from learn_cookies.json, a list of name and value objects. Their'
      + ' values stay hidden.')
  })

  it('opens Add and reads a file dropped on the declared jar\'s row, and refuses one dropped elsewhere on the panel', async () => {
    const { id } = serve({ secrets: [], expected: [DECLARED], missing: [NAME] })
    const w = await mount(id)
    const elsewhere = await drop(w.find('[data-testid="skill-secrets"] p').element, [exportFile()])
    expect(elsewhere.defaultPrevented).toBe(true)
    expect(shown(w, 'jar-drop-refused')).toBe(`Drop the export on ${NAME}'s row or its form, not elsewhere on the panel.`)
    expect(w.find('[data-testid="secret-form"]').exists()).toBe(false)

    await drop(w.find(`[data-testid="declared-${NAME}"]`).element, [exportFile()])
    expect(shown(w, 'jar-read-summary')).toBe('Read 3 cookies from cookies.json, a list of name and value objects. Their values'
      + ' stay hidden.')
    expect(focused()).toBe('jar-read-summary')
    expect(w.find('[data-testid="jar-drop-refused"]').exists()).toBe(false)
  })

  it('adds a host the cookies need at once, removes its button and puts focus in Hosts', async () => {
    const { id } = serve({ secrets: [], expected: [DECLARED], missing: [NAME] })
    const w = await mount(id)
    await button(w, `Add ${NAME}`).trigger('click')
    await settle()
    await paste(w, EXPORT)
    await setHosts(w, 'secret-stub.test')
    await w.find('[data-testid="jar-add-host"]').trigger('click')
    await settle()
    expect(shown(w, 'jar-sent-line')).toBe('All 3 are sent to secret-stub.test and learn.secret-stub.test.')
    expect((w.find('input[name="secret-hosts"]').element as HTMLInputElement).value).toBe('secret-stub.test, learn.secret-stub.test')
    expect(focused()).toBe('secret-hosts')
    expect(w.find('[data-testid="jar-add-host"]').exists()).toBe(false)
  })

  it('shows a refused Save with focus kept on Save, keeps the read for the next Save, and clears once Hosts changes', async () => {
    const message = 'None of the 3 cookies would be sent to elsewhere.test: they need secret-stub.test and learn.secret-stub.test.'
      + ' Add them to Hosts and save again.'
    const { id, sent } = serve({ secrets: [], expected: [DECLARED], missing: [NAME] }, () => ({
      status: 400,
      json: {
        type: 'error', code: 'invalid_request', message,
        template: {
          whatBroke: 'The request was not in a form the server could accept.',
          whatToCheck: 'The message above names the field or value that was refused.',
          howToRetry: 'Correct that value and submit again.',
        },
      },
    }))
    const w = await mount(id)
    await button(w, `Add ${NAME}`).trigger('click')
    await settle()
    await paste(w, EXPORT)
    await setHosts(w, 'elsewhere.test')
    const save = w.find('[data-testid="secret-save"]').element as HTMLButtonElement
    // A browser's focus fixup moves focus off a button once it is disabled; jsdom has none, so it is done here.
    new MutationObserver(() => {
      if (save.disabled && document.activeElement === save) save.blur()
    }).observe(save, { attributes: true, attributeFilter: ['disabled'] })
    save.focus()
    await w.find('form').trigger('submit')
    await settle()
    await settle()
    expect(text(w.find('[data-testid="api-error"] p'))).toBe(message)
    expect(focused()).toBe('secret-save')
    expect(sent).toEqual([{ hosts: ['elsewhere.test'], value: EXPORT, jar: true }])
    expect(w.find('[data-testid="jar-read-summary"]').exists()).toBe(true)

    await setHosts(w, 'secret-stub.test, learn.secret-stub.test')
    expect(w.find('[data-testid="api-error"]').exists()).toBe(false)
  })

  it('lists a stored jar by name and scope, and its toggle opens the cookies and says what each update did', async () => {
    const update = { at: '2026-12-07T06:32:05Z', hosts: ['secret-stub.test'], changed: 1, added: 1, removed: [{ name: 'old', domain: 'secret-stub.test', hostOnly: true, path: '/' }] }
    const { id } = serve({
      secrets: [jar({
        cookies: [cookie('new', 'secret-stub.test', false, '/', 'added'), cookie('sess', 'secret-stub.test', true, '/', 'changed')],
        lastUpdate: update, renewedAt: update.at,
      })],
      expected: [{ ...DECLARED, set: true, setIn: 'books' }],
      missing: [],
    })
    const w = await mount(id)
    expect(shown(w, 'jar-last-update')).toBe(`Updated by the proxy ${new Date(update.at).toLocaleString()}, from secret-stub.test: 1 changed, 1 added, 1 removed`)
    expect(text(w.find(`[data-testid="secret-${NAME}"]`))).toContain(`Sent only to secret-stub.test · set ${new Date(SET_AT).toLocaleString()}`)
    const toggle = w.find('[data-testid="jar-toggle"]')
    expect([text(toggle), toggle.attributes('aria-expanded')]).toEqual(['Show the 2 cookies', 'false'])
    expect(w.find('[data-testid="cookie-list"]').exists()).toBe(false)

    await toggle.trigger('click')
    expect([text(toggle), toggle.attributes('aria-expanded')]).toEqual(['Hide the 2 cookies', 'true'])
    expect(shown(w, 'cookie-new')).toBe('new••••••••, value hidden,secret-stub.test and its subdomains · path / · no expiry'
      + ' (a session cookie) · added in the last update')
    expect(shown(w, 'cookie-removed')).toBe('Removed by the service in the same update: old.')
    expect(w.find(`[data-testid="declared-${NAME}"]`).exists()).toBe(false)
  })

  it('says how many cookies have expired, and that a jar with none left sends nothing', async () => {
    const expired = [{ name: 'old', domain: 'secret-stub.test', hostOnly: true, path: '/', at: '2021-01-01T00:00:00Z' }]
    const advice = ' If the skill can no longer sign in, export the cookies from your browser again and use Replace.'
    const some = serve({ secrets: [jar({ expired })], expected: [{ ...DECLARED, set: true, setIn: 'books' }], missing: [] })
    const w = await mount(some.id)
    expect(shown(w, 'jar-expired')).toBe(`1 cookie has expired and is no longer sent.${advice}`)

    const none = serve({ secrets: [jar({ cookies: [], expired })], expected: [{ ...DECLARED, set: true, setIn: 'books' }], missing: [] })
    const all = await mount(none.id)
    expect(shown(all, 'jar-expired')).toBe(`All 1 cookies have expired, so the jar sends nothing.${advice}`)
    await all.find('[data-testid="jar-toggle"]').trigger('click')
    expect(text(all.find('[data-testid="cookie-expired"] li'))).toBe(`old expired ${new Date('2021-01-01T00:00:00Z').toLocaleString(undefined, { dateStyle: 'medium', timeStyle: 'short' })}`)
  })

  it('replaces the hosts alone when nothing is pasted, sending no kind, and counts the jar\'s own cookies first', async () => {
    const { id, sent } = serve({ secrets: [jar()], expected: [], missing: [] })
    const w = await mount(id)
    await button(w, `Replace ${NAME}`).trigger('click')
    await settle()
    expect(w.find('textarea[name="secret-jar"]').attributes('placeholder')).toBe('Leave empty to keep the current 2 cookies')
    expect(shown(w, 'jar-sent-line')).toBe('The jar\'s current cookies: all 2 are sent to secret-stub.test.')
    await setHosts(w, 'secret-stub.test, www.secret-stub.test')
    expect(shown(w, 'jar-sent-line')).toBe('The jar\'s current cookies: all 2 are sent to secret-stub.test. www.secret-stub.test gets none.')
    await w.find('[data-testid="secret-save"]').trigger('click')
    await settle()
    expect(sent).toEqual([{ hosts: ['secret-stub.test', 'www.secret-stub.test'] }])
  })

  it('a Replace with a new export sends it with no kind', async () => {
    const { id, sent } = serve({ secrets: [jar()], expected: [], missing: [] })
    const w = await mount(id)
    await button(w, `Replace ${NAME}`).trigger('click')
    await settle()
    await paste(w, EXPORT)
    await w.find('[data-testid="secret-save"]').trigger('click')
    await settle()
    expect(sent).toEqual([{ hosts: ['secret-stub.test'], value: EXPORT }])
  })

  it('asks before deleting a jar, saying what its cookies were for, and deletes nothing when cancelled', async () => {
    const { id } = serve({ secrets: [jar()], expected: [], missing: [] })
    let deleted = 0
    registerEndpoint(`/api/agents/${id}/skills/books/secrets/${NAME}`, {
      method: 'DELETE',
      handler: () => {
        deleted++
        return {}
      },
    })
    const w = await mount(id)
    await button(w, `Delete ${NAME}`).trigger('click')
    await settle()
    const asked = document.body.querySelector('[role="dialog"] p')?.textContent?.replace(/\s+/g, ' ').trim()
    expect(asked).toBe(`Delete ${NAME}? The skill's`
      + ' commands no longer get its 2 cookies, and the cookies secret-stub.test sets reach every command again. The jar cannot'
      + ' be recovered.')
    Array.from(document.body.querySelectorAll<HTMLButtonElement>('[role="dialog"] button')).find(b => b.textContent?.trim() === 'Cancel')!.click()
    await settle()
    expect(deleted).toBe(0)
  })
})
