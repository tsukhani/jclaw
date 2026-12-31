import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import AboutDialog from '~/components/AboutDialog.vue'
import DefaultLayout from '~/layouts/default.vue'
import { CLAWDIA_OCCASIONS } from '~/utils/clawdia-occasions'

registerEndpoint('/api/status', () => ({
  status: 'ok', applicationVersion: '4.5.6', productName: 'Name From Backend', build: 'free', spaBuildId: 'abcdef12-3456',
}))
let upgrade: { upgradeAvailable: boolean, latestVersion: string | null }
registerEndpoint('/api/system/upgrade', () => upgrade)
let javaAnswers: boolean
registerEndpoint('/api/system/java-runtime', () => {
  if (!javaAnswers) throw new Error('refused')
  return { currentVersion: '25.0.3', distribution: 'Zulu', kind: 'built-in' }
})
registerEndpoint('/api/auth/status', () => ({ passwordSet: true }))
registerEndpoint('/api/onboarding/tour-status', () => ({ completed: true, step: 0 }))
registerEndpoint('/api/config', () => ({}))
registerEndpoint('/api/agents', () => [])
registerEndpoint('/api/conversations', () => [])

interface Props { productName: string, version: string, build: string, frameworkVersion?: string, webBuild?: string, newVersion?: string }
const FREE: Props = { productName: 'JClaw', version: '1.2.3', build: 'free' }
const FULL: Props = { ...FREE, frameworkVersion: '1.13.90', webBuild: '3f2a9c1e-77b0-4c55' }

function dialog() {
  return document.body.querySelector<HTMLElement>('[role="dialog"]')
}

function textOf(testId: string) {
  return dialog()?.querySelector(`[data-testid="${testId}"]`)?.textContent?.replace(/\s+/g, ' ').trim()
}

function trigger(label = 'About JClaw') {
  return document.body.querySelector<HTMLButtonElement>(`button[aria-label="${label}"]`)!
}

async function openWith(props: Props, label?: string) {
  await mountSuspended(AboutDialog, { props, attachTo: document.body })
  trigger(label).focus()
  trigger(label).click()
  await flushPromises()
}

function heading() {
  return dialog()!.querySelector('h2')!.textContent!.trim()
}

function rows() {
  return Array.from(dialog()!.querySelectorAll('[data-testid="about-details"] > div'), row =>
    Array.from(row.children, cell => cell.textContent!.trim()))
}

function copyButton() {
  return dialog()!.querySelector<HTMLButtonElement>('[aria-labelledby="about-system"] button')!
}

function announced() {
  return dialog()!.querySelector('[role="status"]')!.textContent
}

function repoFile(name: string) {
  return readFileSync(join(import.meta.dirname, '..', '..', name), 'utf8')
}

beforeEach(() => {
  clearNuxtData()
  upgrade = { upgradeAvailable: false, latestVersion: null }
  javaAnswers = true
  document.body.replaceChildren()
})

const listed = [...CLAWDIA_OCCASIONS]

afterEach(() => {
  vi.useRealTimers()
  vi.unstubAllGlobals()
  CLAWDIA_OCCASIONS.splice(0, Infinity, ...listed)
})

describe('AboutDialog', () => {
  it('stays closed until its button is pressed', async () => {
    await mountSuspended(AboutDialog, { props: FREE, attachTo: document.body })
    expect(dialog()).toBeNull()

    trigger().click()
    await flushPromises()
    expect(dialog()).not.toBeNull()
  })

  it('names the edition and the version', async () => {
    await openWith(FREE)
    expect(heading()).toBe('About JClaw')
    expect(textOf('about-edition')).toBe('Free Edition')
    expect(textOf('about-version')).toBe('Version 1.2.3')
  })

  it('claims no edition for a build it does not know', async () => {
    await openWith({ ...FREE, build: 'something-else' })
    expect(textOf('about-edition')).toBeUndefined()
    expect(textOf('about-version')).toBe('Version 1.2.3')
  })

  it('still shows the legal text when the backend has never answered', async () => {
    await openWith({ productName: '', version: '', build: '' }, 'About')
    expect(heading()).toBe('About')
    expect(textOf('about-edition')).toBeUndefined()
    expect(textOf('about-version')).toBeUndefined()
    expect(textOf('about-copyright')).toBe('Copyright © 2026-2027 Abundent Sdn Bhd. JClaw\'s code is released under the MIT License.')
  })

  it('states the copyright line of LICENSE and the trademark sentence of TRADEMARK.md', async () => {
    await openWith(FREE)
    const copyright = /^Copyright \(c\) (.+)$/m.exec(repoFile('LICENSE'))![1]
    const trademark = /^"JClaw".*$/m.exec(repoFile('TRADEMARK.md'))![0].replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
    expect(textOf('about-copyright')!.startsWith(`Copyright © ${copyright}. `)).toBe(true)
    expect(textOf('about-trademark')!.startsWith(`${trademark} `)).toBe(true)
  })

  it.each([
    ['the running release\'s own pages', FREE, 'About JClaw', 'releases/tag/v1.2.3', 'v1.2.3'],
    ['the newest pages while the version is unknown', { productName: '', version: '', build: '' }, 'About', 'releases', 'main'],
  ])('links %s', async (_what, props, label, notes, ref) => {
    await openWith(props, label)
    const repo = 'https://github.com/tsukhani/jclaw'
    expect(Array.from(dialog()!.querySelectorAll('a'), a => [a.textContent!.trim(), a.getAttribute('href')])).toEqual([
      ['Abundent Sdn Bhd', 'https://abundent.com'],
      ['Release Notes', `${repo}/${notes}`],
      ['Credits', `${repo}/blob/${ref}/README.md#where-jclaw-comes-from`],
      ['Report an Issue', `${repo}/issues`],
      ['Contact Support', 'mailto:support@abundent.com'],
      ['MIT License', `${repo}/blob/${ref}/LICENSE`],
      ['Trademark Policy', `${repo}/blob/${ref}/TRADEMARK.md`],
      ['Third-Party Notices', `${repo}/blob/${ref}/THIRD-PARTY-NOTICES.md`],
    ])
  })

  it('opens every link in a new tab but the email address, which would leave an empty one', async () => {
    await openWith(FREE)
    const here = Array.from(dialog()!.querySelectorAll('a')).filter(a => a.target !== '_blank')
    expect(here.map(a => a.textContent!.trim())).toEqual(['Contact Support'])
  })

  it('has the heading the Credits link jumps to', () => {
    expect(repoFile('README.md')).toMatch(/^## Where JClaw comes from$/m)
  })

  it('lists the system details, with the web build cut to 8 characters', async () => {
    await openWith(FULL)
    await vi.waitFor(() => expect(rows()).toEqual([
      ['Java', '25.0.3 (Zulu, built-in)'], ['Framework', '1.13.90'], ['Web Build', '3f2a9c1e'],
    ]))
  })

  it('leaves out the details it cannot learn', async () => {
    javaAnswers = false
    await openWith(FREE)
    await vi.waitFor(() => expect(rows()).toEqual([]))
  })

  it('copies the details in full, with the browser, and says so', async () => {
    const writeText = vi.fn(async (_text: string) => {})
    vi.stubGlobal('navigator', { userAgent: 'TestBrowser/1.0', clipboard: { writeText } })
    await openWith(FULL)
    await vi.waitFor(() => expect(rows()[0]).toEqual(['Java', '25.0.3 (Zulu, built-in)']))
    expect(copyButton().textContent!.trim()).toBe('Copy Details')
    expect(announced()).toBe('')

    copyButton().click()
    await flushPromises()
    expect(writeText.mock.calls).toEqual([[
      'JClaw 1.2.3 (Free Edition)\nJava: 25.0.3 (Zulu, built-in)\nFramework: 1.13.90\nWeb Build: 3f2a9c1e-77b0-4c55\nBrowser: TestBrowser/1.0',
    ]])
    expect(copyButton().textContent!.trim()).toBe('Copied')
    expect(announced()).toBe('Copied')
  })

  it('says how to copy by hand where the browser offers no clipboard', async () => {
    vi.stubGlobal('navigator', { userAgent: 'TestBrowser/1.0' })
    await openWith(FULL)
    copyButton().click()
    await flushPromises()
    expect(copyButton().textContent!.trim()).toBe('Select the text to copy it')
  })

  it('names a newer release only when there is one', async () => {
    await openWith(FREE)
    expect(textOf('about-update')).toBeUndefined()
  })

  it('links a newer release to the page that installs it, and closes on the way', async () => {
    await openWith({ ...FREE, newVersion: '1.2.4' })
    const link = dialog()!.querySelector<HTMLAnchorElement>('[data-testid="about-update"]')!
    expect(link.textContent!.trim()).toBe('Version 1.2.4 is available')
    expect(link.getAttribute('href')).toBe('/settings?section=maintenance')
    link.click()
    await vi.waitFor(() => expect(dialog()).toBeNull())
  })

  it('picks the picture at each opening, so a tab left open past the last day changes back', async () => {
    CLAWDIA_OCCASIONS.splice(0, Infinity, { from: '2030-02-01', until: '2030-02-28', src: '/party.webp', alt: 'party', width: 1, height: 1 })
    vi.useFakeTimers({ toFake: ['Date'], now: new Date(2030, 1, 28, 12) })
    await openWith(FREE)
    expect(dialog()!.querySelector('img')!.getAttribute('src')).toBe('/party.webp')

    dialog()!.querySelector<HTMLButtonElement>('button[title="Close"]')!.click()
    await vi.waitFor(() => expect(dialog()).toBeNull())
    vi.setSystemTime(new Date(2030, 2, 1, 12))
    trigger().click()
    await flushPromises()
    expect(dialog()!.querySelector('img')!.getAttribute('src')).toBe('/clawdia-waving.webp')
  })

  it('focuses the scrolling part on opening, not the first link, so the arrow keys scroll', async () => {
    await openWith(FREE)
    await vi.waitFor(() => expect(document.activeElement).toBe(dialog()!.querySelector('[tabindex="-1"]')))
    expect(document.activeElement!.className).toContain('overflow-y-auto')
  })

  it('puts the focus back on its button when Escape closes it', async () => {
    await openWith(FREE)
    dialog()!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await vi.waitFor(() => expect(dialog()).toBeNull())
    await vi.waitFor(() => expect(document.activeElement).toBe(trigger()))
  })
})

describe('default layout — ways into About', () => {
  const LABEL = 'About Name From Backend'

  async function mountLayout() {
    // setup.ts's matchMedia matches nothing, the phone layout, where the sidebar starts closed.
    vi.spyOn(globalThis, 'matchMedia').mockImplementation(query => ({
      matches: query === '(min-width: 1024px)', media: query, addEventListener: vi.fn(), removeEventListener: vi.fn(),
    }) as unknown as MediaQueryList)
    const layout = await mountSuspended(DefaultLayout, { attachTo: document.body })
    await vi.waitFor(() => expect(trigger(LABEL)).not.toBeNull())
    return layout
  }

  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('opens from the Help group, and closing gives that entry the focus back', async () => {
    const layout = await mountLayout()
    const entry = layout.findAll('[role="group"][aria-label="Help"] button').find(b => b.text() === 'About')!.element as HTMLButtonElement
    entry.focus()
    entry.click()
    await flushPromises()
    expect(textOf('about-edition')).toBe('Free Edition')

    dialog()!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await vi.waitFor(() => expect(dialog()).toBeNull())
    await vi.waitFor(() => expect(document.activeElement).toBe(entry))
  })

  it('opens from the command palette, which closes', async () => {
    await mountLayout()
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'k', metaKey: true }))
    await vi.waitFor(() => expect(document.querySelector('#command-palette-search')).not.toBeNull())
    const option = Array.from(document.querySelectorAll<HTMLElement>('[role="option"]')).find(o => o.textContent!.trim() === LABEL)!
    option.click()
    await vi.waitFor(() => expect(textOf('about-edition')).toBe('Free Edition'))
    await vi.waitFor(() => expect(document.querySelector('#command-palette-search')).toBeNull())
  })

  it('sits last in the header and shows what the status endpoint reports', async () => {
    const layout = await mountLayout()
    expect(layout.findAll('header button, header a').at(-1)!.attributes('aria-label')).toBe(LABEL)

    trigger(LABEL).click()
    await flushPromises()
    expect(textOf('about-edition')).toBe('Free Edition')
    expect(textOf('about-version')).toBe('Version 4.5.6')
    expect(heading()).toBe(LABEL)
    await vi.waitFor(() => expect(rows()).toContainEqual(['Web Build', 'abcdef12']))
    expect(textOf('about-update')).toBeUndefined()
  })

  it('tells of the newer release the update check found', async () => {
    upgrade = { upgradeAvailable: true, latestVersion: '4.6.0' }
    await mountLayout()
    trigger(LABEL).click()
    await vi.waitFor(() => expect(textOf('about-update')).toBe('Version 4.6.0 is available'))
  })
})
