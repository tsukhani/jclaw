import { describe, it, expect, afterEach, beforeEach, onTestFinished, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount, flushPromises, type VueWrapper } from '@vue/test-utils'
import ChatQueueSideList from '~/components/chat/queue/ChatQueueSideList.vue'
import type { SideConversation } from '~/composables/useChatSides'

/**
 * M1-21..M1-23, M1-72: the Queue's Side subpanel (JF-233), as the mockup's `queue-all-paused` state draws every state
 * a side can be in.
 */

enableAutoUnmount(afterEach)

const ZONE = 'Asia/Singapore'
const NOW = '2026-12-05T07:39:00Z'
const FAILURE = 'the model provider returned 529 (overloaded) three times, so the run stopped. Open it to send again.'

const RUNNING: SideConversation = { id: 9311, title: 'Check every channel binding for tokens older than 90 days',
  state: 'running', at: '2026-12-05T07:36:46Z', reason: null }
const ANSWERED: SideConversation = { id: 9306, title: 'Find which certbot hook reloads nginx on this host',
  state: 'answered', at: '2026-12-05T07:34:12.123456Z', reason: null }
const FAILED: SideConversation = { id: 9299, title: 'Price the Agoda rooms for 12–14 Dec without the proxy pool',
  state: 'failed', at: '2026-12-05T07:26:40Z', reason: FAILURE }

beforeEach(() => {
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval', 'Date'] })
  vi.setSystemTime(new Date(NOW))
})

afterEach(() => {
  vi.useRealTimers()
})

async function mountList(props: { sides: SideConversation[], note?: string | null, revealId?: number | null }) {
  const wrapper = await mountSuspended(ChatQueueSideList, { props: { timezone: ZONE, ...props }, attachTo: document.body })
  await flushPromises()
  return wrapper
}

const words = (w: VueWrapper | ReturnType<VueWrapper['find']>) => w.text().replace(/\s+/g, ' ').trim()
const item = (w: VueWrapper, id: number) => w.find(`[data-testid="queue-side-${id}"]`)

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
})
