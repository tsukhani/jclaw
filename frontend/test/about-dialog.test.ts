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
  status: 'ok', applicationVersion: '4.5.6', productName: 'Name From Backend', build: 'free',
}))
registerEndpoint('/api/system/upgrade', () => ({ upgradeAvailable: false, latestVersion: null }))
registerEndpoint('/api/auth/status', () => ({ passwordSet: true }))
registerEndpoint('/api/onboarding/tour-status', () => ({ completed: true, step: 0 }))
registerEndpoint('/api/config', () => ({}))

const FREE = { productName: 'JClaw', version: '1.2.3', build: 'free' }

function dialog() {
  return document.body.querySelector<HTMLElement>('[role="dialog"]')
}

function textOf(testId: string) {
  return dialog()?.querySelector(`[data-testid="${testId}"]`)?.textContent?.replace(/\s+/g, ' ').trim()
}

function trigger(label = 'About JClaw') {
  return document.body.querySelector<HTMLButtonElement>(`button[aria-label="${label}"]`)!
}

async function openWith(props: typeof FREE, label?: string) {
  await mountSuspended(AboutDialog, { props, attachTo: document.body })
  trigger(label).focus()
  trigger(label).click()
  await flushPromises()
}

function repoFile(name: string) {
  return readFileSync(join(import.meta.dirname, '..', '..', name), 'utf8')
}

beforeEach(() => {
  clearNuxtData()
  document.body.replaceChildren()
})

const listed = [...CLAWDIA_OCCASIONS]

afterEach(() => {
  vi.useRealTimers()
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
    expect(dialog()!.querySelector('h2')!.textContent).toBe('About JClaw')
    expect(textOf('about-edition')).toBe('JClaw Free Edition')
    expect(textOf('about-version')).toBe('Version 1.2.3')
  })

  it('claims no edition for a build it does not know', async () => {
    await openWith({ ...FREE, build: 'something-else' })
    expect(textOf('about-edition')).toBeUndefined()
    expect(textOf('about-version')).toBe('Version 1.2.3')
  })

  it('still shows the legal text when the backend has never answered', async () => {
    await openWith({ productName: '', version: '', build: '' }, 'About')
    expect(dialog()!.querySelector('h2')!.textContent).toBe('About')
    expect(textOf('about-edition')).toBeUndefined()
    expect(textOf('about-version')).toBeUndefined()
    expect(textOf('about-copyright')).toBe('Copyright © 2026 Abundent Sdn Bhd. JClaw\'s code is released under the MIT License.')
  })

  it('states the copyright line of LICENSE and the trademark sentence of TRADEMARK.md', async () => {
    await openWith(FREE)
    const copyright = /^Copyright \(c\) (.+)$/m.exec(repoFile('LICENSE'))![1]
    const trademark = /^"JClaw".*$/m.exec(repoFile('TRADEMARK.md'))![0].replace(/\[([^\]]+)\]\([^)]+\)/g, '$1')
    expect(textOf('about-copyright')!.startsWith(`Copyright © ${copyright}. `)).toBe(true)
    expect(textOf('about-trademark')!.startsWith(`${trademark} `)).toBe(true)
  })

  it.each([
    ['the running release\'s own files', FREE, 'About JClaw', 'v1.2.3'],
    ['the newest files while the version is unknown', { productName: '', version: '', build: '' }, 'About', 'main'],
  ])('links %s', async (_what, props, label, ref) => {
    await openWith(props, label)
    const links = Array.from(dialog()!.querySelectorAll('a'), a => [a.textContent, a.getAttribute('href')])
    expect(links).toEqual([
      ['MIT License', `https://github.com/tsukhani/jclaw/blob/${ref}/LICENSE`],
      ['trademark policy', `https://github.com/tsukhani/jclaw/blob/${ref}/TRADEMARK.md`],
      ['Third-party notices', `https://github.com/tsukhani/jclaw/blob/${ref}/THIRD-PARTY-NOTICES.md`],
    ])
  })

  it('picks the picture at each opening, so a tab left open past the last day changes back', async () => {
    CLAWDIA_OCCASIONS.splice(0, Infinity, { from: '2030-02-01', until: '2030-02-28', src: '/party.webp', alt: 'party', width: 1, height: 1 })
    vi.useFakeTimers({ toFake: ['Date'], now: new Date(2030, 1, 28, 12) })
    await openWith(FREE)
    expect(dialog()!.querySelector('img')!.getAttribute('src')).toBe('/party.webp')

    dialog()!.querySelector<HTMLButtonElement>('[data-slot="dialog-close"]')!.click()
    await vi.waitFor(() => expect(dialog()).toBeNull())
    vi.setSystemTime(new Date(2030, 2, 1, 12))
    trigger().click()
    await flushPromises()
    expect(dialog()!.querySelector('img')!.getAttribute('src')).toBe('/clawdia-waving.webp')
  })

  it('focuses the dialog itself on opening, not its first link', async () => {
    await openWith(FREE)
    await vi.waitFor(() => expect(document.activeElement).toBe(dialog()))
  })

  it('puts the focus back on its button when Escape closes it', async () => {
    await openWith(FREE)
    dialog()!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
    await vi.waitFor(() => expect(dialog()).toBeNull())
    await vi.waitFor(() => expect(document.activeElement).toBe(trigger()))
  })
})

describe('default layout — About button', () => {
  it('sits last in the header and shows what the status endpoint reports', async () => {
    const layout = await mountSuspended(DefaultLayout, { attachTo: document.body })
    await vi.waitFor(() => expect(trigger('About Name From Backend')).not.toBeNull())
    expect(layout.findAll('header button, header a').at(-1)!.attributes('aria-label')).toBe('About Name From Backend')

    trigger('About Name From Backend').click()
    await flushPromises()
    expect(textOf('about-edition')).toBe('Name From Backend Free Edition')
    expect(textOf('about-version')).toBe('Version 4.5.6')
  })
})
