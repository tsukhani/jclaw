import { describe, it, expect, afterEach, beforeEach, onTestFinished, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises, type VueWrapper } from '@vue/test-utils'
import ChatQueueSideList from '~/components/chat/queue/ChatQueueSideList.vue'
import type { SideConversation, SideNote } from '~/composables/useChatSides'
import { focusoutAsChromium } from './chromium-focusout'
import { until } from './until'

/**
 * M1-21..M1-23, M1-72: the Queue's Side subpanel (JF-233), as the mockup's `queue-all-paused` state draws every state
 * a side can be in.
 */

const ZONE = 'Asia/Singapore'
const NOW = '2026-12-05T07:39:00Z'
const FAILURE = 'the model provider returned 529 (overloaded) three times, so the run stopped. Open it to send again.'

const RUNNING: SideConversation = { id: 9311, title: 'Check every channel binding for tokens older than 90 days',
  state: 'running', at: '2026-12-05T07:36:46Z', reason: null }
const ANSWERED: SideConversation = { id: 9306, title: 'Find which certbot hook reloads nginx on this host',
  state: 'answered', at: '2026-12-05T07:34:12.123456Z', reason: null }
const FAILED: SideConversation = { id: 9299, title: 'Price the Agoda rooms for 12–14 Dec without the proxy pool',
  state: 'failed', at: '2026-12-05T07:26:40Z', reason: FAILURE }
const INCLUDED: SideConversation = { id: 9302, title: 'List the cron jobs on this host',
  state: 'included', at: '2026-12-05T07:29:05Z', reason: null }

beforeEach(() => {
  focusoutAsChromium()
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] })
  vi.setSystemTime(new Date(NOW))
})

afterEach(() => {
  vi.useRealTimers()
})

interface ListProps {
  sides: SideConversation[]
  note?: string | null
  revealId?: number | null
  notes?: Record<number, SideNote>
  readOnlyReason?: string | null
}

async function mountList(props: ListProps, attachTo: HTMLElement = document.body) {
  const wrapper = await mountSuspended(ChatQueueSideList, { props: { timezone: ZONE, ...props }, attachTo })
  await flushPromises()
  return wrapper
}

const words = (w: VueWrapper | ReturnType<VueWrapper['find']>) => w.text().replace(/\s+/g, ' ').trim()
const item = (w: VueWrapper, id: number) => w.find(`[data-testid="queue-side-${id}"]`)
const focusOn = (w: VueWrapper, id: number, action: string) =>
  (item(w, id).find(`[data-action="${action}"]`).element as HTMLElement).focus()
/** The side whose control has focus and that control, or the element focus is on outside the list. */
const focusAt = () => {
  const el = document.activeElement as HTMLElement
  const row = el.closest<HTMLElement>('[data-side-id]')
  return row ? `${row.dataset.sideId} ${el.dataset.action}` : el.tagName
}

describe('ChatQueueSideList', () => {
  it('shows nothing while no side was started and no /side was refused', async () => {
    const w = await mountList({ sides: [] })

    expect(w.find('[data-testid="queue-side-head"]').exists()).toBe(false)
    expect(w.find('ol').exists()).toBe(false)
    expect(w.find('[data-testid="queue-side-hint"]').exists()).toBe(false)
  })

  it('heads the list with its count and lists each side newest first, in its state, with the hint to start another', async () => {
    const w = await mountList({ sides: [RUNNING, ANSWERED, FAILED] })

    expect(words(w.find('[data-testid="queue-side-toggle"]'))).toBe('Side 3')
    expect(w.find('ol').attributes('aria-label')).toBe('Side conversations')
    expect(w.findAll('li').map(li => li.attributes('data-state'))).toEqual(['running', 'answered', 'failed'])
    expect(words(item(w, 9311).find('[data-testid="queue-side-state"]'))).toBe('Running · 2:14since Sat 5 Dec 2026 · 3:36:46 pm')
    expect(item(w, 9311).find('[data-testid="queue-side-state"]').classes()).toEqual(expect.arrayContaining(['text-blue-700', 'truncate']))
    expect(words(item(w, 9306).find('[data-testid="queue-side-state"]'))).toBe('Answered · 3:34 pm')
    expect(item(w, 9306).find('time').attributes('datetime')).toBe('2026-12-05T07:34:12.123+00:00')
    expect(words(item(w, 9299).find('[data-testid="queue-side-state"]'))).toBe(`Failed · ${FAILURE}`)
    expect(item(w, 9299).find('[data-testid="queue-side-state"]').classes()).toEqual(expect.arrayContaining(['text-danger', 'line-clamp-2']))
    expect(item(w, 9299).find('[data-testid="queue-side-state"]').classes()).not.toContain('truncate')
    expect(words(w.find('[data-testid="queue-side-hint"]')))
      .toBe('/side and a prompt starts another. Each runs beside this conversation; the order here is only the list’s.')
  })

  it('opens each side in a new tab, saying so to a screen reader', async () => {
    const w = await mountList({ sides: [RUNNING, ANSWERED] })

    const links = w.findAll('[data-testid="queue-side-link"]')
    expect(links.map(a => a.attributes('href'))).toEqual(['/chat?conversation=9311', '/chat?conversation=9306'])
    expect(links.map(a => a.attributes('target'))).toEqual(['_blank', '_blank'])
    expect(links.map(a => a.attributes('rel'))).toEqual(['noopener', 'noopener'])
    expect(words(links[1]!)).toBe('Find which certbot hook reloads nginx on this host (opens in a new tab)')
    expect(links[1]!.find('.sr-only').text()).toBe('(opens in a new tab)')
  })

  it('counts a running side\'s time by the second and stops once none runs', async () => {
    const w = await mountList({ sides: [RUNNING] })
    const elapsed = () => item(w, 9311).find('[aria-hidden="true"].tabular-nums').text()
    expect(elapsed()).toBe('2:14')

    vi.advanceTimersByTime(1000)
    await flushPromises()
    expect(elapsed()).toBe('2:15')

    await w.setProps({ sides: [{ ...RUNNING, state: 'answered', at: '2026-12-05T07:39:01Z' }] })
    expect(words(item(w, 9311).find('[data-testid="queue-side-state"]'))).toBe('Answered · 3:39 pm')
    expect(vi.getTimerCount()).toBe(1)
  })

  it('collapses and expands its list and hint from the heading', async () => {
    const w = await mountList({ sides: [ANSWERED] })
    const toggle = w.find('[data-testid="queue-side-toggle"]')
    expect(toggle.attributes('aria-expanded')).toBe('true')
    expect(toggle.attributes('aria-controls')).toBe('chat-rail-side-list')

    expect(w.find('#chat-rail-side-list [data-testid="queue-side-hint"]').exists()).toBe(true)

    await toggle.trigger('click')

    expect(toggle.attributes('aria-expanded')).toBe('false')
    expect((w.find('#chat-rail-side-list').element as HTMLElement).style.display).toBe('none')

    await toggle.trigger('click')

    expect(toggle.attributes('aria-expanded')).toBe('true')
    expect((w.find('#chat-rail-side-list').element as HTMLElement).style.display).toBe('')
  })

  it('says why the last /side started nothing under the heading, even with no side listed', async () => {
    const gone = 'This conversation was deleted, so no side conversation started.'
    const w = await mountList({ sides: [], note: gone })

    expect(words(w.find('[data-testid="queue-side-toggle"]'))).toBe('Side 0')
    expect(words(w.find('[data-testid="queue-side-note"]'))).toBe(gone)
    expect(w.find('ol').exists()).toBe(false)
    expect(w.find('[data-testid="queue-side-toggle"]').attributes('aria-controls')).toBe('chat-rail-side-list')
    expect(words(w.find('#chat-rail-side-list'))).toBe('/side and a prompt starts one, which runs beside this conversation.')
  })

  it('makes the answered time a tab stop whose tooltip gives the full time, as the Queue\'s sent time is', async () => {
    const w = await mountList({ sides: [ANSWERED] })
    const time = item(w, 9306).find('time')
    expect([time.attributes('tabindex'), time.attributes('title')]).toEqual(['0', undefined])

    time.element.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
    await new Promise(resolve => setTimeout(resolve, 150))
    for (let i = 0; i < 20; i++) await flushPromises()

    expect([...document.querySelectorAll('[role="tooltip"]')].map(t => t.textContent?.trim()))
      .toEqual(['Answered Sat 5 Dec 2026 · 3:34:12 pm'])
  })

  it('draws a running side\'s mark in its text colour, so the dark theme keeps the gap that shows it turning', async () => {
    const w = await mountList({ sides: [RUNNING] })
    const mark = item(w, 9311).find('.animate-spin')

    expect(mark.classes()).toEqual(expect.arrayContaining(['border-current', 'border-t-transparent', 'text-blue-700',
      'dark:text-blue-300', 'motion-reduce:animate-none']))
    expect(mark.classes().filter(c => c.includes('border-blue'))).toEqual([])
  })

  it('makes each link a box, so its focus ring goes round the title, at least 24 px tall', async () => {
    const w = await mountList({ sides: [ANSWERED] })

    expect(w.find('[data-testid="queue-side-link"]').classes()).toEqual(expect.arrayContaining(['flex', 'py-0.5',
      '-my-0.5', 'leading-5', 'focus-visible:outline-2']))
  })

  it('keeps the new-tab icon outside the clamp, so a title cut to two lines still ends in it', async () => {
    const w = await mountList({ sides: [ANSWERED] })
    const link = w.find('[data-testid="queue-side-link"]')

    expect(link.findAll(':scope > *').map(c => c.element.tagName.toLowerCase())).toEqual(['span', 'svg', 'span'])
    expect(link.find(':scope > span').classes()).toEqual(expect.arrayContaining(['line-clamp-2', 'min-w-0']))
    expect(link.find(':scope > span').find('svg').exists()).toBe(false)
    expect(link.find(':scope > svg').classes()).toEqual(expect.arrayContaining(['shrink-0']))
  })

  it('opens itself to a side this tab started once the side is listed, and says so once', async () => {
    const scrolled: string[] = []
    // jsdom has no scrollIntoView to spy on.
    const original = Element.prototype.scrollIntoView
    Element.prototype.scrollIntoView = function (this: Element) {
      scrolled.push(this.getAttribute('data-side-id') ?? '')
    }
    onTestFinished(() => {
      Element.prototype.scrollIntoView = original
    })
    const w = await mountList({ sides: [ANSWERED], revealId: 9311 })
    await w.find('[data-testid="queue-side-toggle"]').trigger('click')
    expect(w.emitted('revealed')).toBeUndefined()

    await w.setProps({ sides: [RUNNING, ANSWERED] })
    await flushPromises()

    expect(w.find('[data-testid="queue-side-toggle"]').attributes('aria-expanded')).toBe('true')
    expect(scrolled).toEqual(['9311'])
    expect(w.emitted('revealed')).toHaveLength(1)
  })

  // ── JF-692: Include (M1-29), the included state, and the list's order (M1-25, D19) ──

  const include = (w: VueWrapper, id: number) => item(w, id).find('[data-testid="queue-side-include"]')

  it('offers Include on an answered side, waits on a running one, and offers none on an included or failed one', async () => {
    const w = await mountList({ sides: [RUNNING, ANSWERED, INCLUDED, FAILED] })

    expect([9311, 9306, 9302, 9299].map(id => include(w, id).exists())).toEqual([true, true, false, false])
    const answered = include(w, 9306)
    expect(words(answered)).toBe('Include')
    expect(answered.attributes('aria-label')).toBe('Include the answer of “Find which certbot hook reloads nginx…”')
    expect([answered.attributes('aria-disabled'), answered.attributes('aria-description')]).toEqual([undefined, undefined])
    expect(answered.classes()).toEqual(expect.arrayContaining(['h-6', 'px-1.5', 'text-xs', 'font-medium', 'border-border',
      'hover:bg-muted', 'hover:text-fg-strong']))
    const running = include(w, 9311)
    expect([running.attributes('aria-disabled'), running.attributes('aria-description')])
      .toEqual(['true', 'Unavailable: waiting for its answer'])
    expect(running.classes()).toEqual(expect.arrayContaining(['border-dashed', 'text-fg-muted', 'cursor-not-allowed']))
    expect(running.element.closest('span')?.classList.contains('ml-auto')).toBe(true)
  })

  it('asks for an answered side\'s answer on Include, and on a running side only says why it waits', async () => {
    const w = await mountList({ sides: [RUNNING, ANSWERED] })

    await include(w, 9311).trigger('click')
    for (let i = 0; i < 20; i++) await flushPromises()
    expect(w.emitted('include')).toBeUndefined()
    expect([...document.querySelectorAll('[role="tooltip"]')].map(t => t.textContent?.trim()))
      .toEqual(['Include: waiting for its answer'])

    await include(w, 9306).trigger('click')

    expect(w.emitted('include')).toEqual([[ANSWERED]])
  })

  it('names Include\'s effect in its tooltip', async () => {
    const w = await mountList({ sides: [ANSWERED] })

    include(w, 9306).element.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
    await new Promise(resolve => setTimeout(resolve, 150))
    for (let i = 0; i < 20; i++) await flushPromises()

    expect([...document.querySelectorAll('[role="tooltip"]')].map(t => t.textContent?.trim()))
      .toEqual(['Queue its latest answer in this conversation'])
  })

  it('shows an included side as included at the time it was, with the answered mark', async () => {
    const w = await mountList({ sides: [INCLUDED] })

    expect(words(item(w, 9302).find('[data-testid="queue-side-state"]'))).toBe('Included · 3:29 pm')
    expect(item(w, 9302).find('time').attributes('datetime')).toBe('2026-12-05T07:29:05+00:00')
    expect(item(w, 9302).find('svg.text-ok').exists()).toBe(true)
  })

  it('gives each side a handle named for it, whose Move menu says its place among the sides', async () => {
    const w = await mountList({ sides: [RUNNING, ANSWERED, FAILED] })

    expect(w.findAll('[data-testid="queue-item-handle"]').map(h => h.attributes('aria-label'))).toEqual([
      'Reorder: Check every channel binding for tokens…',
      'Reorder: Find which certbot hook reloads nginx…',
      'Reorder: Price the Agoda rooms for 12–14…',
    ])
    await item(w, 9306).find('[data-testid="queue-item-handle"]').trigger('click')
    for (let i = 0; i < 10; i++) await flushPromises()
    const menu = document.querySelector<HTMLElement>('[data-testid="queue-move-menu"]')!
    expect(menu.textContent?.replace(/\s+/g, ' ')).toContain('Move, now 2 of 3')

    menu.querySelectorAll<HTMLElement>('[role="menuitem"]')[0]!.click()
    await flushPromises()

    expect(w.emitted('move')).toEqual([[ANSWERED, 'top']])
  })

  it('moves a side with Alt+Up and Alt+Down from any of its controls, and with no other arrow', async () => {
    const w = await mountList({ sides: [RUNNING, ANSWERED, FAILED] })

    await include(w, 9306).trigger('keydown', { key: 'ArrowDown', altKey: true })
    await item(w, 9299).find('[data-testid="queue-side-link"]').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await include(w, 9306).trigger('keydown', { key: 'ArrowDown' })

    expect(w.emitted('move')).toEqual([[ANSWERED, 'down'], [FAILED, 'up']])
  })

  it('sends nothing for Alt+Up on the top side or Alt+Down on the bottom one, and leaves the focus where the next read finds it', async () => {
    const w = await mountList({ sides: [RUNNING, ANSWERED, FAILED] })
    const composer = document.createElement('textarea')
    document.body.append(composer)
    onTestFinished(() => composer.remove())

    await item(w, 9311).find('[data-testid="queue-side-link"]').trigger('keydown', { key: 'ArrowUp', altKey: true })
    await item(w, 9299).find('[data-testid="queue-side-link"]').trigger('keydown', { key: 'ArrowDown', altKey: true })
    composer.focus()
    await w.setProps({ sides: [{ ...RUNNING }, { ...ANSWERED }, { ...FAILED }] })
    await flushPromises()

    expect([w.emitted('move'), document.activeElement]).toEqual([undefined, composer])
  })

  it('drags a side to the place the line marks, and back where it was on Escape', async () => {
    const w = await mountList({ sides: [RUNNING, ANSWERED, FAILED] })
    w.findAll('[data-side-id]').forEach((row, i) => {
      vi.spyOn(row.element, 'getBoundingClientRect').mockReturnValue({ top: 100 + i * 60, height: 52, bottom: 152 + i * 60,
        left: 0, right: 280, width: 280, x: 0, y: 100 + i * 60, toJSON: () => ({}) } as DOMRect)
    })

    await item(w, 9299).find('[data-testid="queue-item-handle"]').trigger('pointerdown', { button: 0, clientY: 230 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 110 }))
    await flushPromises()
    expect(w.findAll('ol > li').map(li => li.attributes('data-testid'))).toEqual(['queue-drop-line', 'queue-side-9311',
      'queue-side-9306', 'queue-side-9299'])
    const copy = w.find('[data-testid="queue-drop-line"]')
    // A side has no place in a run order: its copy carries the mark its row shows, not the Queue's number.
    expect([copy.find('span.rounded-full.border').exists(), copy.find('svg.text-danger').exists(), copy.find('p').text()])
      .toEqual([false, true, 'Price the Agoda rooms for 12–14 Dec without the proxy pool'])
    expect(item(w, 9299).classes()).toEqual(expect.arrayContaining(['border-dashed']))
    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 110 }))
    await flushPromises()

    expect(w.emitted('move')).toEqual([[FAILED, 0]])

    await item(w, 9311).find('[data-testid="queue-item-handle"]').trigger('pointerdown', { button: 0, clientY: 110 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 250 }))
    await flushPromises()
    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 250 }))
    await flushPromises()

    expect(w.emitted('move')).toEqual([[FAILED, 0]])
    expect(w.find('[data-testid="queue-drop-line"]').exists()).toBe(false)
  })

  it('opens no tooltip while a side is dragged over the others\' controls, and opens them again once it is let go', async () => {
    const w = await mountList({ sides: [ANSWERED, FAILED] })
    const hoverInclude = async () => {
      include(w, 9306).element.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
      await new Promise(resolve => setTimeout(resolve, 150))
      for (let i = 0; i < 20; i++) await flushPromises()
      return [...document.querySelectorAll('[role="tooltip"]')].map(t => t.textContent?.trim())
    }

    await item(w, 9299).find('[data-testid="queue-item-handle"]').trigger('pointerdown', { button: 0, clientY: 200 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 150 }))
    await flushPromises()
    expect(await hoverInclude()).toEqual([])

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 150 }))
    await flushPromises()
    expect(await hoverInclude()).toEqual(['Queue its latest answer in this conversation'])
  })

  it('keeps focus off the other sides while a list read lands mid-drag, and gives it back to the handle on Escape', async () => {
    const w = await mountList({ sides: [RUNNING, ANSWERED, FAILED] })
    const handleOf = (id: number) => item(w, id).find('[data-testid="queue-item-handle"]').element as HTMLElement
    handleOf(9299).focus()

    await item(w, 9299).find('[data-testid="queue-item-handle"]').trigger('pointerdown', { button: 0, clientY: 230 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 110 }))
    await flushPromises()
    await w.setProps({ sides: [{ ...RUNNING }, { ...ANSWERED }, { ...FAILED }] })
    await flushPromises()
    expect(document.activeElement).toBe(document.body)

    window.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    await flushPromises()
    expect(document.activeElement).toBe(handleOf(9299))
    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 110 }))
    await flushPromises()

    expect([w.emitted('move'), document.activeElement]).toEqual([undefined, handleOf(9299)])
  })

  it('gives focus back to the handle of a side dropped where it was', async () => {
    const w = await mountList({ sides: [RUNNING, FAILED] })
    const handleOf = (id: number) => item(w, id).find('[data-testid="queue-item-handle"]').element as HTMLElement
    handleOf(9299).focus()

    await item(w, 9299).find('[data-testid="queue-item-handle"]').trigger('pointerdown', { button: 0, clientY: 170 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 200 }))
    await flushPromises()
    expect(document.activeElement).toBe(document.body)
    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 200 }))
    await flushPromises()

    expect([w.emitted('move'), document.activeElement]).toEqual([undefined, handleOf(9299)])
  })

  it('says under a side why its Include or move was not taken, with Retry where a second try can work', async () => {
    const retry = vi.fn()
    const w = await mountList({ sides: [ANSWERED, FAILED], notes: {
      9306: { text: 'Couldn’t include it: JClaw didn’t answer. Nothing changed.', retry },
      9299: { text: 'Couldn’t move it: it was deleted. Nothing changed.' },
    } })

    expect(words(item(w, 9306).find('[data-testid="queue-side-item-note"]'))).toBe('Couldn’t include it: JClaw didn’t answer. Nothing changed. Retry')
    expect(item(w, 9306).find('[data-testid="queue-side-item-note"]').classes()).toContain('text-danger')
    expect(item(w, 9306).find('[data-testid="queue-side-retry"]').attributes('aria-label')).toBe('Retry: Find which certbot hook reloads nginx…')
    expect(words(item(w, 9299).find('[data-testid="queue-side-item-note"]'))).toBe('Couldn’t move it: it was deleted. Nothing changed.')
    expect(item(w, 9299).find('[data-testid="queue-side-retry"]').exists()).toBe(false)

    await item(w, 9306).find('[data-testid="queue-side-retry"]').trigger('click')

    expect(retry).toHaveBeenCalledTimes(1)
  })

  it('offers no Retry on a read-only list, whose Include and move a second try could not take either (JF-1168)', async () => {
    const retry = vi.fn()
    const w = await mountList({ sides: [ANSWERED, FAILED], readOnlyReason: 'this is a service agent, so its side conversations are read-only',
      notes: { 9306: { text: 'Couldn’t include it: JClaw didn’t answer. Nothing changed.', retry } } })

    expect(words(item(w, 9306).find('[data-testid="queue-side-item-note"]'))).toBe('Couldn’t include it: JClaw didn’t answer. Nothing changed.')
    expect(item(w, 9306).find('[data-testid="queue-side-retry"]').exists()).toBe(false)
  })

  it('puts focus back on the side\'s Include once its Retry leaves with the note', async () => {
    const w = await mountList({ sides: [ANSWERED], notes: { 9306: { text: 'Couldn’t include it: JClaw didn’t answer. Nothing changed.', retry: () => {} } } })
    const retryButton = item(w, 9306).find('[data-testid="queue-side-retry"]').element as HTMLElement
    retryButton.focus()

    await w.setProps({ notes: {} })
    await flushPromises()

    expect(document.activeElement).toBe(include(w, 9306).element)
  })

  it('puts focus on the side\'s Include once its Retry leaves with the list turned read-only', async () => {
    const w = await mountList({ sides: [ANSWERED], notes: { 9306: { text: 'Couldn’t include it: JClaw didn’t answer. Nothing changed.', retry: () => {} } } })
    ;(item(w, 9306).find('[data-testid="queue-side-retry"]').element as HTMLElement).focus()

    await w.setProps({ readOnlyReason: 'this is a service agent, so its side conversations are read-only' })
    await flushPromises()

    expect(focusAt()).toBe('9306 include')
  })

  it('hands focus from an answered time that leaves as its side runs again to the side\'s Include', async () => {
    const w = await mountList({ sides: [ANSWERED] })
    ;(item(w, 9306).find('[data-action="time"]').element as HTMLElement).focus()

    await w.setProps({ sides: [{ ...ANSWERED, state: 'running' }] })
    await flushPromises()

    expect(focusAt()).toBe('9306 include')
  })

  it('hands focus from an Include that leaves with its side included to the side\'s handle', async () => {
    const w = await mountList({ sides: [ANSWERED, FAILED] })
    focusOn(w, 9306, 'include')

    await w.setProps({ sides: [{ ...ANSWERED, state: 'included' }, FAILED] })
    await flushPromises()

    expect(focusAt()).toBe('9306 handle')
  })

  it('hands it on all the same when the window lost focus before the Include left', async () => {
    const w = await mountList({ sides: [ANSWERED, FAILED] })
    focusOn(w, 9306, 'include')
    // A window that loses focus fires focusout on its focused control, which stays the page's active element.
    document.activeElement!.dispatchEvent(new FocusEvent('focusout', { bubbles: true }))
    await flushPromises()

    await w.setProps({ sides: [{ ...ANSWERED, state: 'included' }, FAILED] })
    await flushPromises()

    expect(focusAt()).toBe('9306 handle')
  })

  it('hands focus to the nearest side still listed on the release, not before, when the dragged one left the list meanwhile', async () => {
    const w = await mountList({ sides: [RUNNING, ANSWERED, FAILED] })
    focusOn(w, 9299, 'handle')
    await item(w, 9299).find('[data-action="handle"]').trigger('pointerdown', { button: 0, clientY: 230 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 250 }))
    await flushPromises()
    await w.setProps({ sides: [RUNNING, ANSWERED] })
    await flushPromises()
    expect(focusAt()).toBe('BODY')

    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 250 }))
    await flushPromises()

    expect(focusAt()).toBe('9306 handle')
  })

  it.each(['open', 'time', 'include'])('a finger\'s drag that moves nothing puts focus back on its side\'s %s control', async (action) => {
    const w = await mountList({ sides: [RUNNING, ANSWERED] })
    focusOn(w, 9306, action)
    await item(w, 9306).find('[data-action="handle"]').trigger('pointerdown', { button: 0, clientY: 170 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 200 }))
    await flushPromises()
    expect(focusAt()).toBe('BODY')

    window.dispatchEvent(new PointerEvent('pointerup', { clientY: 200 }))
    await flushPromises()

    expect([focusAt(), w.emitted('move')]).toEqual([`9306 ${action}`, undefined])
  })

  it('takes no focus for an Include that leaves once focus has left the list for no control', async () => {
    const w = await mountList({ sides: [ANSWERED, FAILED] })
    focusOn(w, 9306, 'include')
    ;(document.activeElement as HTMLElement).blur()
    await flushPromises()

    await w.setProps({ sides: [{ ...ANSWERED, state: 'included' }, FAILED] })
    await flushPromises()

    expect(focusAt()).toBe('BODY')
  })

  it('keeps focus on a moved side\'s handle when the move is refused and the list goes back', async () => {
    const w = await mountList({ sides: [RUNNING, ANSWERED, FAILED] })
    focusOn(w, 9299, 'handle')
    await item(w, 9299).find('[data-action="handle"]').trigger('pointerdown', { button: 0, clientY: 230 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: -10 }))
    await flushPromises()
    window.dispatchEvent(new PointerEvent('pointerup', { clientY: -10 }))
    await flushPromises()
    expect(w.emitted('move')).toEqual([[FAILED, 0]])

    await w.setProps({ sides: [FAILED, RUNNING, ANSWERED] })
    await flushPromises()
    expect(focusAt()).toBe('9299 handle')
    await w.setProps({ sides: [{ ...RUNNING }, { ...ANSWERED }, { ...FAILED }],
      notes: { 9299: { text: 'Couldn’t move it: JClaw couldn’t save it. Nothing changed.', retry: () => {} } } })
    await flushPromises()

    expect([focusAt(), w.findAll('[data-side-id]').map(row => row.attributes('data-side-id'))])
      .toEqual(['9299 handle', ['9311', '9306', '9299']])
  })

  it('puts focus on the handle of a side dropped with a finger, though the press left it in the composer', async () => {
    const w = await mountList({ sides: [RUNNING, ANSWERED, FAILED] })
    const composer = document.body.appendChild(document.createElement('textarea'))
    onTestFinished(() => composer.remove())
    composer.focus()
    await item(w, 9299).find('[data-action="handle"]').trigger('pointerdown', { button: 0, clientY: 230 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: -10 }))
    await flushPromises()
    expect(focusAt()).toBe('TEXTAREA')

    window.dispatchEvent(new PointerEvent('pointerup', { clientY: -10 }))
    await w.setProps({ sides: [FAILED, RUNNING, ANSWERED] })
    await flushPromises()

    expect([focusAt(), w.emitted('move')]).toEqual(['9299 handle', [[FAILED, 0]]])
  })

  it.each(['mouse', 'finger'] as const)('a refusal that arrives while the next side is dragged with a %s leaves focus on no control until that drag ends', async (by) => {
    // The Queue section the list is drawn in: a finger's drag takes focus along from the controls inside it.
    const section = document.body.appendChild(document.createElement('section'))
    onTestFinished(() => section.remove())
    const w = await mountList({ sides: [RUNNING, ANSWERED, FAILED] }, section)
    const alt = () => document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key: 'ArrowUp', altKey: true, bubbles: true, cancelable: true }))
    focusOn(w, 9306, 'handle')
    alt()
    await w.setProps({ sides: [ANSWERED, RUNNING, FAILED] })
    await flushPromises()
    // Waits for the first move's answer, so the list does not show it yet.
    focusOn(w, 9299, 'handle')
    alt()
    if (by === 'mouse') focusOn(w, 9311, 'handle')
    await item(w, 9311).find('[data-action="handle"]').trigger('pointerdown', { button: 0, clientY: 110 })
    window.dispatchEvent(new PointerEvent('pointermove', { clientY: 130 }))
    await flushPromises()

    await w.setProps({ sides: [{ ...RUNNING }, { ...ANSWERED }, { ...FAILED }] })
    await flushPromises()
    expect(focusAt()).toBe('BODY')

    window.dispatchEvent(new PointerEvent('pointercancel'))
    await flushPromises()
    expect([focusAt(), w.emitted('move')]).toEqual(['9311 handle', [[ANSWERED, 'up'], [FAILED, 'up']]])
  })

  describe('while focus is in a side\'s Move menu', () => {
    const inMenu = () => document.activeElement?.getAttribute('role') === 'menuitem'
    async function openMenu(w: VueWrapper, id: number, press: 'click' | 'Enter') {
      focusOn(w, id, 'handle')
      const handle = item(w, id).find('[data-action="handle"]')
      await (press === 'click' ? handle.trigger('click') : handle.trigger('keydown', { key: 'Enter' }))
      await until(inMenu)
    }

    it.each(['Enter', 'click'] as const)('a side that leaves the list with its menu opened by %s hands focus to its neighbor\'s handle', async (press) => {
      const w = await mountList({ sides: [RUNNING, ANSWERED, FAILED] })
      await openMenu(w, 9311, press)

      await w.setProps({ sides: [ANSWERED, FAILED] })
      await until(() => !inMenu())
      await flushPromises()

      expect([focusAt(), document.querySelector('[data-testid="queue-move-menu"]')]).toEqual(['9306 handle', null])
    })

    it('another side that leaves the list leaves the menu open and focus in it', async () => {
      const w = await mountList({ sides: [RUNNING, ANSWERED, FAILED] })
      await openMenu(w, 9311, 'Enter')
      const at = document.activeElement

      await w.setProps({ sides: [RUNNING, FAILED] })
      await flushPromises()

      expect([document.activeElement, inMenu()]).toEqual([at, true])
    })

    it('a side that leaves once focus has left its menu for no control takes no focus', async () => {
      const w = await mountList({ sides: [RUNNING, ANSWERED, FAILED] })
      await openMenu(w, 9311, 'Enter')
      ;(document.activeElement as HTMLElement).blur()
      await flushPromises()

      await w.setProps({ sides: [ANSWERED, FAILED] })
      await flushPromises()

      expect([focusAt(), document.querySelector('[data-testid="queue-move-menu"]')]).toEqual(['BODY', null])
    })
  })
})
