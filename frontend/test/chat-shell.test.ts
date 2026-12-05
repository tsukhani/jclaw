import { describe, it, expect, afterEach, beforeEach, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import ChatShell from '~/components/chat/shell/ChatShell.vue'
import ChatShellToggle from '~/components/chat/shell/ChatShellToggle.vue'
import ChatRail from '~/components/chat/shell/ChatRail.vue'
import { placeSlots, provideChatShell, type ChatShellFrame, type ChatShellSlot } from '~/composables/useChatShell'

// jsdom lays nothing out, so the frame's ResizeObserver is fed the sizes a browser would measure.
const observers: Array<{ callback: ResizeObserverCallback, targets: Element[] }> = []
class ResizeObserverStub {
  private readonly entry: { callback: ResizeObserverCallback, targets: Element[] }
  constructor(callback: ResizeObserverCallback) {
    this.entry = { callback, targets: [] }
    observers.push(this.entry)
  }

  observe(target: Element) {
    this.entry.targets.push(target)
  }

  unobserve() {}
  disconnect() {
    this.entry.targets = []
  }
}

interface Size { width: number, host?: number, cards?: number }

async function resize({ width, host = 600, cards = 0 }: Size) {
  for (const { callback, targets } of observers) {
    const entries = targets.map((target) => {
      const testid = (target as HTMLElement).dataset.testid
      if (testid === 'chat-dock') Object.defineProperty(target, 'offsetHeight', { configurable: true, value: cards })
      const rect = testid === 'chat-shell' ? { width, height: 800 } : { width, height: host }
      return { target, contentRect: rect } as unknown as ResizeObserverEntry
    })
    callback(entries, {} as ResizeObserver)
  }
  await flushPromises()
}

const mounted: Array<{ unmount: () => void }> = []

beforeEach(() => {
  vi.stubGlobal('ResizeObserver', ResizeObserverStub)
  localStorage.clear()
})

afterEach(() => {
  for (const wrapper of mounted.splice(0)) wrapper.unmount()
  observers.length = 0
  vi.unstubAllGlobals()
  localStorage.clear()
})

/** Mounts the frame as chat.vue does: the page provides the shell, the toggles sit in the header. */
async function mountFrame(options: { size?: Size, report?: (shell: ChatShellFrame) => void, empty?: boolean } = {}) {
  let shell!: ChatShellFrame
  const Page = defineComponent({
    setup() {
      shell = provideChatShell()
      return () => h(ChatShell, { empty: options.empty ?? false }, {
        header: () => h('div', { 'data-testid': 'header' }, [h(ChatShellToggle, { panel: 'outline' }), h(ChatShellToggle, { panel: 'rail' })]),
        notices: () => h('p', { 'data-testid': 'notice' }, 'notice'),
        transcript: () => h('div', { 'data-testid': 'transcript', 'tabindex': -1 }, 'messages'),
        dock: () => h('button', { 'data-testid': 'card', 'type': 'button' }, 'checklist'),
        composer: () => h('textarea', { 'data-testid': 'composer', 'aria-label': 'Message input' }),
        outline: ({ mode }: { mode: string }) => h('p', { 'data-testid': 'outline-content' }, `outline ${mode}`),
        outlineSlim: () => h('p', { 'data-testid': 'outline-slim-content' }, 'marks'),
        rail: ({ mode }: { mode: 'docked' | 'overlay' }) => h(ChatRail, { mode }, { queue: () => h('p', { 'data-testid': 'rail-content' }, `rail ${mode}`) }),
      })
    },
  })
  const wrapper = await mountSuspended(Page, { attachTo: document.body })
  mounted.push(wrapper)
  options.report?.(shell)
  await resize(options.size ?? { width: 1200 })
  return { wrapper, shell }
}

const active = () => document.activeElement?.id || (document.activeElement as HTMLElement | null)?.dataset.testid
const reportBoth = (first: ChatShellSlot) => (shell: ChatShellFrame) => {
  for (const slot of first === 'rail' ? ['rail', 'outline'] as const : ['outline', 'rail'] as const) shell.setAvailable(slot, true)
}

describe('placeSlots', () => {
  const both = () => true
  const only = (slot: ChatShellSlot) => (s: ChatShellSlot) => s === slot

  it('docks nothing under a 736 px page, and the outline alone from 736', () => {
    expect(placeSlots(735, ['outline'], only('outline'))).toEqual({ outline: 'none', rail: 'none' })
    expect(placeSlots(736, ['outline'], only('outline'))).toEqual({ outline: 'docked', rail: 'none' })
  })

  it('docks the rail alone from 768, at 288 px until the page is 1120 wide', () => {
    expect(placeSlots(767, ['rail'], only('rail'))).toEqual({ outline: 'none', rail: 'none' })
    expect(placeSlots(768, ['rail'], only('rail'))).toEqual({ outline: 'none', rail: 'docked' })
  })

  it('docks both from 1024, and the outline slims beside a first-docked rail just under it', () => {
    expect(placeSlots(1024, ['rail', 'outline'], both)).toEqual({ outline: 'docked', rail: 'docked' })
    expect(placeSlots(1023, ['rail', 'outline'], both)).toEqual({ outline: 'slim', rail: 'docked' })
  })

  it('counts the 288 px rail under a 1120 px page, so both dock at 1055 where a 320 px rail would slim the outline', () => {
    expect(placeSlots(1055, ['rail', 'outline'], both)).toEqual({ outline: 'docked', rail: 'docked' })
    expect(placeSlots(1120, ['rail', 'outline'], both)).toEqual({ outline: 'docked', rail: 'docked' })
  })

  it('gives the outline its slim column only while 48 px are left beside the rail', () => {
    expect(placeSlots(816, ['rail', 'outline'], both)).toEqual({ outline: 'slim', rail: 'docked' })
    expect(placeSlots(815, ['rail', 'outline'], both)).toEqual({ outline: 'none', rail: 'docked' })
    expect(placeSlots(968, ['rail', 'outline'], both)).toEqual({ outline: 'slim', rail: 'docked' })
  })

  it('never slims a docked outline to admit a rail arriving after it', () => {
    expect(placeSlots(784, ['outline', 'rail'], both)).toEqual({ outline: 'docked', rail: 'none' })
    expect(placeSlots(784, ['rail', 'outline'], both)).toEqual({ outline: 'none', rail: 'docked' })
  })

  it('skips a slot that does not want a place', () => {
    expect(placeSlots(1440, ['rail', 'outline'], only('rail'))).toEqual({ outline: 'none', rail: 'docked' })
  })
})

describe('ChatShell', () => {
  it('with every slot empty renders the conversation alone: no slot, no toggle, no scrim', async () => {
    const { wrapper } = await mountFrame()

    expect(wrapper.find('#chat-outline-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
    expect(wrapper.find('[data-testid="chat-shell-scrim"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="header"]').element.children).toHaveLength(0)
    expect(wrapper.find('[data-testid="transcript"]').text()).toBe('messages')
    expect(wrapper.find('[data-testid="chat-dock"]').text()).toBe('checklist')
    expect(wrapper.find('[data-testid="composer"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="chat-overlay-host"]').classes()).toContain('flex-1')
  })

  it('keeps the overlay host from growing while no conversation is open', async () => {
    const { wrapper } = await mountFrame({ empty: true })

    expect(wrapper.find('[data-testid="chat-overlay-host"]').classes()).not.toContain('flex-1')
  })

  it('docks both filled slots at 1200 px with their header rows, toggles expanded', async () => {
    const { wrapper } = await mountFrame({ report: reportBoth('rail') })

    const outline = wrapper.find('nav#chat-outline-panel')
    expect(outline.attributes('aria-labelledby')).toBe('chat-outline-title')
    expect(outline.classes()).toContain('w-64')
    expect(outline.find('h2').text()).toBe('Outline')
    expect(outline.find('h2').attributes('tabindex')).toBe('-1')
    expect(outline.find('[data-testid="chat-outline-close"]').attributes('aria-label')).toBe('Hide outline')
    expect(outline.find('[data-testid="outline-content"]').text()).toBe('outline docked')
    const rail = wrapper.find('aside#chat-rail-panel')
    expect(rail.find('h2').text()).toBe('Activity')
    expect(rail.find('[data-testid="chat-rail"]').attributes('data-mode')).toBe('docked')
    expect(rail.find('[data-testid="rail-content"]').text()).toBe('rail docked')
    const toggle = wrapper.find('#chat-outline-toggle')
    expect(toggle.attributes('aria-expanded')).toBe('true')
    expect(toggle.attributes('aria-label')).toBe('Hide outline')
    expect(toggle.attributes('aria-controls')).toBe('chat-outline-panel')
    expect(wrapper.find('#chat-rail-toggle').attributes('aria-label')).toBe('Hide activity')
    expect(wrapper.find('[data-testid="chat-shell-scrim"]').exists()).toBe(false)
  })

  it('lets the first arrival keep its dock and leaves the newcomer a closed overlay behind its badge', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 784 }, report: s => s.setAvailable('outline', true) })
    shell.setAvailable('rail', true, 'queue')
    shell.setBadge('queue', 2, '2 waiting')
    shell.setBadge('background', 3, '3 running')
    await flushPromises()

    expect(wrapper.find('nav#chat-outline-panel').exists()).toBe(true)
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(false)
    const toggle = wrapper.find('#chat-rail-toggle')
    expect(toggle.attributes('aria-expanded')).toBe('false')
    expect(toggle.attributes('aria-label')).toBe('Show activity, 5 items: 2 waiting, 3 running')
    expect(toggle.attributes('aria-controls')).toBeUndefined()
    expect(wrapper.find('[data-testid="chat-rail-badge"]').text()).toBe('5')
    expect(document.activeElement).toBe(document.body)
  })

  it('names a lone badged item in the singular', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 390 } })
    shell.setReachable('rail', true, 'queue')
    shell.setBadge('queue', 1, '1 waiting')
    await flushPromises()

    expect(wrapper.find('#chat-rail-toggle').attributes('aria-label')).toBe('Show activity, 1 item: 1 waiting')
  })

  it('opens a slot that cannot dock as an overlay at its heading, and Escape returns focus to the toggle', async () => {
    const { wrapper } = await mountFrame({ size: { width: 784 }, report: reportBoth('rail') })
    expect(wrapper.find('[data-testid="chat-outline-dot"]').exists()).toBe(true)
    expect(wrapper.find('#chat-outline-toggle').attributes('aria-label')).toBe('Show outline, updated')

    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()

    const overlay = wrapper.find('nav#chat-outline-panel-overlay')
    expect(overlay.classes()).toContain('w-64')
    expect(overlay.find('[data-testid="outline-content"]').text()).toBe('outline overlay')
    expect(active()).toBe('chat-outline-title-overlay')
    expect(wrapper.find('[data-testid="chat-shell-scrim"]').exists()).toBe(true)
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(true)
    expect(wrapper.find('#chat-outline-toggle').attributes('aria-controls')).toBe('chat-outline-panel-overlay')

    await wrapper.find('#chat-outline-title-overlay').trigger('keydown', { key: 'Escape' })
    await flushPromises()

    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('chat-outline-toggle')
    expect(wrapper.find('[data-testid="chat-outline-dot"]').exists()).toBe(false)
  })

  it('keeps focus on the toggle of a docked slot it hides and shows again, and remembers the close', async () => {
    const { wrapper } = await mountFrame({ report: reportBoth('rail') })
    const toggle = wrapper.find('#chat-rail-toggle')
    ;(toggle.element as HTMLElement).focus()

    await toggle.trigger('click')
    await flushPromises()
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
    expect(active()).toBe('chat-rail-toggle')
    expect(localStorage.getItem('jclaw-chat-rail')).toBe('closed')

    await toggle.trigger('click')
    await flushPromises()
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(true)
    expect(active()).toBe('chat-rail-toggle')
    expect(localStorage.getItem('jclaw-chat-rail')).toBe('open')
  })

  it('reopens a slot behind the one that took its room, so a toggle press never evicts a docked slot', async () => {
    const { wrapper } = await mountFrame({ size: { width: 784 }, report: reportBoth('rail') })
    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)
    expect(wrapper.find('nav#chat-outline-panel').exists()).toBe(false)

    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()
    expect(wrapper.find('nav#chat-outline-panel').exists()).toBe(true)

    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()
    expect(wrapper.find('nav#chat-outline-panel').exists()).toBe(true)
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
    expect(wrapper.find('aside#chat-rail-panel-overlay').exists()).toBe(true)
    expect(active()).toBe('chat-rail-title-overlay')
  })

  it('sends focus to the header toggle when a docked slot closes from its own button', async () => {
    const { wrapper } = await mountFrame({ report: reportBoth('rail') })

    await wrapper.find('#chat-outline-panel [data-testid="chat-outline-close"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('#chat-outline-panel').exists()).toBe(false)
    expect(active()).toBe('chat-outline-toggle')
    expect(localStorage.getItem('jclaw-chat-outline')).toBe('closed')
  })

  it('holds the operator\'s close across a reload, and lets the other slot take the room', async () => {
    localStorage.setItem('jclaw-chat-outline', 'closed')
    const { wrapper } = await mountFrame({ size: { width: 784 }, report: reportBoth('outline') })

    expect(wrapper.find('#chat-outline-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-outline-toggle').attributes('aria-label')).toBe('Show outline')
    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)
  })

  it('opens drawers one at a time under 736 px, each at the drawer width, without taking focus to the closed one', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: reportBoth('rail') })

    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()
    expect(wrapper.find('aside#chat-rail-panel-overlay').classes()).toContain('w-[min(85%,320px)]')
    expect(active()).toBe('chat-rail-title-overlay')

    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()
    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(false)
    expect(wrapper.find('nav#chat-outline-panel-overlay').classes()).toContain('w-[min(85%,320px)]')
    expect(active()).toBe('chat-outline-title-overlay')
    expect(wrapper.findAll('[data-testid="chat-shell-scrim"]')).toHaveLength(1)
  })

  it('closes a drawer on a scrim click and on its close button, focus back on its opener', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: reportBoth('rail') })

    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()
    await wrapper.find('[data-testid="chat-shell-scrim"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('chat-rail-toggle')

    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()
    await wrapper.find('#chat-rail-panel-overlay [data-testid="chat-rail-close"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('chat-rail-toggle')
    // An overlay's close is no hold: the rail still wants its place.
    expect(localStorage.getItem('jclaw-chat-rail')).toBe('open')
  })

  it('closes an overlay when focus enters the transcript it covers, leaving focus there', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: reportBoth('rail') })
    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()

    ;(wrapper.find('[data-testid="transcript"]').element as HTMLElement).focus()
    await flushPromises()

    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('transcript')
  })

  it('leaves an overlay open while the operator types in the composer: it is not modal', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: reportBoth('rail') })
    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()

    const composer = wrapper.find('[data-testid="composer"]')
    ;(composer.element as HTMLElement).focus()
    await composer.setValue('check')
    await flushPromises()

    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(true)
    expect((composer.element as HTMLTextAreaElement).value).toBe('check')
    expect(active()).toBe('composer')
  })

  it('closes an overlay asked for at a width where its slot then docks', async () => {
    const { wrapper } = await mountFrame({ size: { width: 784 }, report: reportBoth('rail') })
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()
    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(true)

    await resize({ width: 1200 })

    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
    expect(wrapper.find('nav#chat-outline-panel').exists()).toBe(true)
  })

  it('shows the slim outline beside a first-docked rail, and Expand opens the full outline and takes focus back', async () => {
    const { wrapper } = await mountFrame({ size: { width: 968 }, report: reportBoth('rail') })

    const slim = wrapper.find('nav#chat-outline-panel')
    expect(slim.classes()).toContain('w-12')
    expect(slim.attributes('aria-labelledby')).toBe('chat-outline-title-slim')
    expect(slim.find('h2').classes()).toContain('sr-only')
    expect(slim.find('[data-testid="outline-slim-content"]').text()).toBe('marks')
    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)

    const expand = wrapper.find('#chat-outline-expand')
    expect(expand.attributes('aria-label')).toBe('Expand outline')
    ;(expand.element as HTMLElement).focus()
    await expand.trigger('click')
    await flushPromises()
    expect(wrapper.find('nav#chat-outline-panel-overlay').exists()).toBe(true)
    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)
    expect(active()).toBe('chat-outline-title-overlay')

    await wrapper.find('#chat-outline-title-overlay').trigger('keydown', { key: 'Escape' })
    await flushPromises()
    expect(active()).toBe('chat-outline-expand')
  })

  it('refuses an overlay the window is too short for, and its toggle says why', async () => {
    const reason = 'the window is too short to open it here. Make it taller, or close the keyboard.'
    const { wrapper } = await mountFrame({ size: { width: 390, host: 150, cards: 49 }, report: s => s.setAvailable('outline', true) })

    const toggle = wrapper.find('#chat-outline-toggle')
    expect(toggle.attributes('aria-disabled')).toBe('true')
    expect(toggle.attributes('aria-description')).toBe(`Unavailable: ${reason}`)
    await toggle.trigger('click')
    await flushPromises()
    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)

    await resize({ width: 390, host: 150, cards: 50 })
    expect(toggle.attributes('aria-disabled')).toBeUndefined()
    await toggle.trigger('click')
    await flushPromises()
    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(true)
  })

  it('runs an overlay on over the docked cards as a sheet under a 200 px host, and closes it when focus enters a card', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390, host: 166, cards: 120 }, report: s => s.setAvailable('outline', true) })
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()

    const overlay = wrapper.find('#chat-outline-panel-overlay')
    expect(overlay.attributes('data-sheet')).toBe('')
    expect((overlay.element as HTMLElement).style.bottom).toBe('-120px')
    expect((wrapper.find('[data-testid="chat-shell-scrim"]').element as HTMLElement).style.bottom).toBe('-120px')

    ;(wrapper.find('[data-testid="card"]').element as HTMLElement).focus()
    await flushPromises()
    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
  })

  it('keeps an overlay off the docked cards while the host has its 200 px', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390, host: 200, cards: 120 }, report: s => s.setAvailable('outline', true) })
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()

    const overlay = wrapper.find('#chat-outline-panel-overlay')
    expect(overlay.attributes('data-sheet')).toBeUndefined()
    expect((overlay.element as HTMLElement).style.bottom).toBe('')
    ;(wrapper.find('[data-testid="card"]').element as HTMLElement).focus()
    await flushPromises()
    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(true)
  })

  it('closes an open overlay when the window becomes too short for any', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: s => s.setAvailable('outline', true) })
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()

    await resize({ width: 390, host: 66, cards: 0 })

    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
  })

  it('opens an empty rail from its toggle when only reachable (D10), and it docks where it fits', async () => {
    const { wrapper, shell } = await mountFrame()
    shell.setReachable('rail', true, 'queue')
    await flushPromises()
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-rail-toggle').attributes('aria-label')).toBe('Show activity')

    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()

    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)
    expect(wrapper.find('#chat-rail-toggle').attributes('aria-label')).toBe('Hide activity')
  })

  it('keeps the rail while any source has content, and drops it when the last one empties', async () => {
    const { wrapper, shell } = await mountFrame()
    shell.setAvailable('rail', true, 'queue')
    shell.setAvailable('rail', true, 'background')
    await flushPromises()

    shell.setAvailable('rail', false, 'queue')
    await flushPromises()
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(true)

    shell.setAvailable('rail', false, 'background')
    await flushPromises()
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-rail-toggle').exists()).toBe(false)
  })

  it('gives a tooltip from a docked slot that slot as its boundary, and one from outside every slot the host', async () => {
    const { wrapper, shell } = await mountFrame({ report: reportBoth('rail') })

    expect(shell.boundaryFor(wrapper.find('[data-testid="outline-content"]').element)).toBe(wrapper.find('#chat-outline-panel').element)
    expect(shell.boundaryFor(wrapper.find('[data-testid="rail-content"]').element)).toBe(wrapper.find('#chat-rail-panel').element)
    expect(shell.boundaryFor(wrapper.find('[data-testid="header"]').element)).toBe(wrapper.find('[data-testid="chat-overlay-host"]').element)
    expect(shell.boundary.value).toBeNull()
  })
})
