import { describe, it, expect, afterEach, beforeEach, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { h } from 'vue'
import { QueueListIcon } from '@heroicons/vue/24/outline'
import ChatRailSection from '~/components/chat/shell/ChatRailSection.vue'

const mounted: Array<{ unmount: () => void }> = []

beforeEach(() => localStorage.clear())
afterEach(() => {
  for (const wrapper of mounted.splice(0)) wrapper.unmount()
  vi.unstubAllGlobals()
  localStorage.clear()
})

async function mountSection(props: Record<string, unknown> = {}, slots: Record<string, () => unknown> = {}) {
  const wrapper = await mountSuspended(ChatRailSection, {
    props: { name: 'queue', title: 'Queue', icon: QueueListIcon, count: '2 waiting', ...props },
    slots: { default: () => h('p', { 'data-testid': 'rows' }, 'rows'), ...slots },
  })
  mounted.push(wrapper)
  return wrapper
}

const toggle = (w: Awaited<ReturnType<typeof mountSection>>) => w.find('[data-testid="chat-rail-section-queue-toggle"]')
const bodyShown = (w: Awaited<ReturnType<typeof mountSection>>) => (w.find('#chat-rail-queue-body').element as HTMLElement).style.display !== 'none'

describe('ChatRailSection', () => {
  it('starts open with its title, count and rows, as a section named by its h3 disclosure', async () => {
    const w = await mountSection()

    expect(w.find('section').attributes('aria-labelledby')).toBe('chat-rail-queue-h')
    expect(w.find('h3#chat-rail-queue-h').exists()).toBe(true)
    expect(toggle(w).attributes('aria-expanded')).toBe('true')
    expect(toggle(w).attributes('aria-controls')).toBe('chat-rail-queue-body')
    expect(toggle(w).text()).toBe('Queue2 waiting')
    expect(bodyShown(w)).toBe(true)
    expect(w.find('[data-testid="rows"]').text()).toBe('rows')
  })

  it('collapses on its disclosure, keeps its count, and remembers the collapse per browser', async () => {
    const w = await mountSection()

    await toggle(w).trigger('click')

    expect(toggle(w).attributes('aria-expanded')).toBe('false')
    expect(bodyShown(w)).toBe(false)
    expect(w.find('[data-testid="chat-rail-section-queue-count"]').text()).toBe('2 waiting')
    expect(JSON.parse(localStorage.getItem('jclaw-chat-rail-sections')!)).toEqual({ queue: 'closed' })

    const again = await mountSection()
    expect(toggle(again).attributes('aria-expanded')).toBe('false')
    expect(bodyShown(again)).toBe(false)
  })

  it('keeps every other section\'s remembered collapse when one changes', async () => {
    localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ background: 'closed' }))
    const w = await mountSection()

    await toggle(w).trigger('click')

    expect(JSON.parse(localStorage.getItem('jclaw-chat-rail-sections')!)).toEqual({ background: 'closed', queue: 'closed' })
  })

  it('starts open when the remembered collapse is unreadable', async () => {
    localStorage.setItem('jclaw-chat-rail-sections', '{not json')
    const w = await mountSection()

    expect(toggle(w).attributes('aria-expanded')).toBe('true')
  })

  it('renders the short count beside the long one only when given, for the narrow rail to pick', async () => {
    const plain = await mountSection()
    expect(plain.find('[data-testid="chat-rail-section-queue-count"]').findAll('span')).toHaveLength(1)

    const both = await mountSection({ countShort: '2' })
    const spans = both.find('[data-testid="chat-rail-section-queue-count"]').findAll('span')
    expect(spans.map(s => s.text())).toEqual(['2 waiting', '2'])
    expect(spans[0]!.classes()).toContain('@max-[300px]/rail:hidden')
    expect(spans[1]!.classes()).toContain('@min-[300px]/rail:hidden')
  })

  it('marks an arrival in a collapsed section with the unseen dot, and expanding clears it', async () => {
    const w = await mountSection()
    await toggle(w).trigger('click')

    await w.setProps({ arrivals: 1 })
    expect(w.find('[data-testid="chat-rail-section-queue-unseen"]').exists()).toBe(true)
    expect(toggle(w).text()).toBe('Queue2 waiting, new since you last looked')
    expect(toggle(w).attributes('aria-expanded')).toBe('false')

    await toggle(w).trigger('click')
    expect(w.find('[data-testid="chat-rail-section-queue-unseen"]').exists()).toBe(false)
  })

  it('shows no dot for an arrival the operator can see', async () => {
    const w = await mountSection()

    await w.setProps({ arrivals: 1 })

    expect(w.find('[data-testid="chat-rail-section-queue-unseen"]').exists()).toBe(false)
  })

  /** Each call is one observer callback, its records oldest first, as the browser queues them. */
  function stubObserver() {
    let report: (...visible: boolean[]) => void = () => {}
    vi.stubGlobal('IntersectionObserver', class {
      constructor(callback: IntersectionObserverCallback) {
        report = (...visible) => callback(
          visible.map(isIntersecting => ({ isIntersecting }) as IntersectionObserverEntry),
          this as unknown as IntersectionObserver,
        )
      }

      observe() {}
      disconnect() {}
    })
    return (...visible: boolean[]) => report(...visible)
  }

  it('marks an arrival in an open section scrolled out of the rail, and clears it once the section is in view', async () => {
    const report = stubObserver()
    const w = await mountSection()
    report(false)

    await w.setProps({ arrivals: 1 })
    expect(w.find('[data-testid="chat-rail-section-queue-unseen"]').exists()).toBe(true)

    report(true)
    await flushPromises()
    expect(w.find('[data-testid="chat-rail-section-queue-unseen"]').exists()).toBe(false)
  })

  it('counts an open section in view when one callback reports it leaving and then entering, as an overlay that jumps in one frame does', async () => {
    const report = stubObserver()
    const w = await mountSection()
    report(false, true)

    await w.setProps({ arrivals: 1 })

    expect(w.find('[data-testid="chat-rail-section-queue-unseen"]').exists()).toBe(false)
    expect(toggle(w).text()).toBe('Queue2 waiting')
  })

  it('counts an open section out of view when one callback reports it entering and then leaving', async () => {
    const report = stubObserver()
    const w = await mountSection()
    report(true, false)

    await w.setProps({ arrivals: 1 })

    expect(w.find('[data-testid="chat-rail-section-queue-unseen"]').exists()).toBe(true)
    expect(toggle(w).text()).toBe('Queue2 waiting, new since you last looked')
  })

  it('shows its folded summary only while collapsed, inside the disclosure', async () => {
    const w = await mountSection({}, { summary: () => 'Answering "Add the timeline as a table"' })
    expect(w.find('[data-testid="chat-rail-section-queue-summary"]').exists()).toBe(false)

    await toggle(w).trigger('click')

    expect(toggle(w).find('[data-testid="chat-rail-section-queue-summary"]').text()).toBe('Answering "Add the timeline as a table"')
  })

  it('keeps its actions outside the disclosure button', async () => {
    const w = await mountSection({}, { actions: () => h('button', { 'data-testid': 'pause-all', 'type': 'button' }, 'Pause all') })

    expect(w.find('[data-testid="pause-all"]').exists()).toBe(true)
    expect(toggle(w).find('[data-testid="pause-all"]').exists()).toBe(false)
  })

  it('expands from its owner, the one way it opens by itself (a /btw answer, VA3)', async () => {
    const w = await mountSection()
    await toggle(w).trigger('click')

    ;(w.vm as unknown as { expand: () => void }).expand()
    await flushPromises()

    expect(toggle(w).attributes('aria-expanded')).toBe('true')
    expect(JSON.parse(localStorage.getItem('jclaw-chat-rail-sections')!)).toEqual({ queue: 'open' })
  })
})
