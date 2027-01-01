import { describe, it, expect, afterEach, beforeEach, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { compileStyle, parse } from '@vue/compiler-sfc'
import { defineComponent, h, nextTick, ref, type Ref } from 'vue'
import ChatShell from '~/components/chat/shell/ChatShell.vue'
import ChatShellToggle from '~/components/chat/shell/ChatShellToggle.vue'
import ChatRail from '~/components/chat/shell/ChatRail.vue'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'
import ChatOutline from '~/components/chat/outline/ChatOutline.vue'
import ChatOutlineSlim from '~/components/chat/outline/ChatOutlineSlim.vue'
import { ARRIVAL_SETTLE_MS, createChatShell, placeSlots, provideChatShell, type ChatShellFrame, type ChatShellSlot } from '~/composables/useChatShell'
import type { ChecklistProgress } from '~/composables/useChatChecklist'
import type { ConversationOutline } from '~/types/api'
import { clickWithPointer, stubFocusVisible } from './focus-visible'
import { frontendSource } from './list-markers'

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

/**
 * Mounts the frame as chat.vue does: the page provides the shell, the toggles sit in the header. Its load window
 * closes after 0 ms unless `settleMs` says otherwise, so reports of one tick are one load and {@link settled} ends it.
 * Given `outline`, the outline's slots hold the page's own outline and slim column showing it. Vue Test Utils stubs
 * `<Transition>` unless `realTransition` asks for the one the browser runs.
 */
async function mountFrame(options: { size?: Size, report?: (shell: ChatShellFrame) => void, empty?: boolean, checklist?: Ref<ChecklistProgress | null>, railTip?: boolean, outline?: ConversationOutline, realTransition?: boolean, settleMs?: number } = {}) {
  let shell!: ChatShellFrame
  const empty = ref(options.empty ?? false)
  const checklist = options.checklist ?? ref(null)
  const Page = defineComponent({
    setup() {
      shell = provideChatShell(createChatShell({ settleMs: options.settleMs ?? 0 }))
      return () => h(ChatShell, { empty: empty.value }, {
        header: () => h('div', { 'data-testid': 'header' }, [
          h(ChatShellToggle, { panel: 'outline' }),
          h(ChatShellToggle, { panel: 'rail', checklist: checklist.value }),
        ]),
        notices: () => h('p', { 'data-testid': 'notice' }, 'notice'),
        transcript: () => h('div', { 'data-testid': 'transcript', 'tabindex': -1 }, 'messages'),
        dock: () => h('button', { 'data-testid': 'card', 'type': 'button' }, 'Submit answer'),
        composer: () => h('textarea', { 'data-testid': 'composer', 'aria-label': 'Message input' }),
        outline: ({ mode }: { mode: 'docked' | 'overlay' }) => options.outline
          ? h(ChatOutline, { mode, outline: options.outline })
          : [
              h('p', { 'data-testid': 'outline-content' }, `outline ${mode}`),
              h('button', { 'data-testid': 'outline-action', 'type': 'button' }, 'Go to prompt'),
            ],
        outlineSlim: () => options.outline
          ? h(ChatOutlineSlim, { outline: options.outline })
          : h('p', { 'data-testid': 'outline-slim-content' }, 'marks'),
        rail: ({ mode }: { mode: 'docked' | 'overlay' }) => h(ChatRail, { mode }, {
          queue: () => [
            h('p', { 'data-testid': 'rail-content' }, `rail ${mode}`),
            h('button', { 'data-testid': 'rail-action', 'type': 'button' }, 'Cancel'),
            // A panel's icon button named in a tooltip, as the Queue's are (JF-228).
            options.railTip
              ? h(ChatShellTip, { text: 'Run now' }, () => h('button', { 'data-testid': 'rail-tip-action', 'type': 'button', 'aria-label': 'Run now' }))
              : null,
          ],
        }),
      })
    },
  })
  const wrapper = await mountSuspended(Page, { attachTo: document.body, ...(options.realTransition ? { global: { stubs: { transition: false } } } : {}) })
  mounted.push(wrapper)
  options.report?.(shell)
  await resize(options.size ?? { width: 1200 })
  return { wrapper, shell, empty }
}

/** Ends the load window of a frame {@link mountFrame} made: a later report is a newcomer. */
async function settled() {
  await flushPromises()
  await new Promise(resolve => setTimeout(resolve, 0))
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

describe('createChatShell: the load order', () => {
  beforeEach(() => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
  })
  afterEach(() => {
    vi.useRealTimers()
  })

  function shellAt(width: number) {
    const shell = createChatShell()
    shell.width.value = width
    shell.hostHeight.value = 600
    return shell
  }

  it('docks the rail first at 784 when the outline reports first in the same tick', async () => {
    const shell = shellAt(784)
    shell.setAvailable('outline', true)
    shell.setAvailable('rail', true)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'none', rail: 'docked' })
  })

  it('holds an outline reported first at 784 until the rail reports, so the rail docks first and pushes nothing out', async () => {
    const shell = shellAt(784)
    shell.setAvailable('outline', true)
    await nextTick()
    expect(shell.placement.value).toEqual({ outline: 'none', rail: 'none' })

    vi.advanceTimersByTime(ARRIVAL_SETTLE_MS - 1)
    shell.setAvailable('rail', true)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'none', rail: 'docked' })
  })

  it('docks the held outline as soon as the rail reports it has nothing', async () => {
    const shell = shellAt(784)
    shell.setAvailable('outline', true)
    await nextTick()

    shell.setAvailable('rail', false)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })
  })

  it('reserves the held outline\'s place until the rail\'s word is in, whichever way that goes', async () => {
    const none = shellAt(784)
    expect(none.outlineReserved.value).toBe(false)
    none.setAvailable('outline', true)
    await nextTick()
    expect(none.outlineReserved.value).toBe(true)
    none.setAvailable('rail', false)
    await nextTick()
    expect(none.outlineReserved.value).toBe(false)
    expect(none.outline.value.mode).toBe('docked')

    const some = shellAt(784)
    some.setAvailable('outline', true)
    await nextTick()
    expect(some.outlineReserved.value).toBe(true)
    some.setAvailable('rail', true)
    await nextTick()
    expect(some.outlineReserved.value).toBe(false)
    expect(some.placement.value).toEqual({ outline: 'none', rail: 'docked' })
  })

  it('reserves no place for an outline that docks at once, that the page has no room for, or while no chat is open', async () => {
    const wide = shellAt(1200)
    wide.setAvailable('outline', true)
    await nextTick()
    expect(wide.outline.value.mode).toBe('docked')
    expect(wide.outlineReserved.value).toBe(false)

    const narrow = shellAt(735)
    narrow.setAvailable('outline', true)
    await nextTick()
    expect(narrow.outlineReserved.value).toBe(false)

    const closed = shellAt(784)
    closed.empty.value = true
    closed.setAvailable('outline', true)
    await nextTick()
    expect(closed.outlineReserved.value).toBe(false)
  })

  it('docks the held outline when the load window closes with no word from the rail, and not a moment before', async () => {
    const shell = shellAt(784)
    shell.setAvailable('outline', true)
    await nextTick()
    vi.advanceTimersByTime(ARRIVAL_SETTLE_MS - 1)
    await nextTick()
    expect(shell.placement.value).toEqual({ outline: 'none', rail: 'none' })

    vi.advanceTimersByTime(1)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })
  })

  it('holds the outline at 968 too, where the rail would leave it the slim column', async () => {
    const shell = shellAt(968)
    shell.setAvailable('outline', true)
    await nextTick()
    expect(shell.placement.value).toEqual({ outline: 'none', rail: 'none' })

    shell.setAvailable('rail', true)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'slim', rail: 'docked' })
  })

  it('docks an outline reported first at once where a rail would leave it its place', async () => {
    const shell = shellAt(1024)
    shell.setAvailable('outline', true)
    await nextTick()
    expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })

    shell.setAvailable('rail', true)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'docked' })
  })

  it('docks an outline reported first at once while the operator keeps the rail closed', async () => {
    localStorage.setItem('jclaw-chat-rail', 'closed')
    const shell = shellAt(784)
    shell.setAvailable('outline', true)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })
  })

  it('never pushes out an outline placed inside the load window for a rail source that reports after it', async () => {
    const shell = shellAt(784)
    shell.setAvailable('rail', false, 'queue')
    shell.setAvailable('outline', true)
    await nextTick()
    expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })

    vi.advanceTimersByTime(ARRIVAL_SETTLE_MS / 2)
    shell.setAvailable('rail', true, 'background')
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })
  })

  describe('with rail sections that report once they have read', () => {
    function shellExpecting(width: number, ...sections: string[]) {
      const shell = shellAt(width)
      for (const source of sections) shell.expectReport('rail', source)
      return shell
    }

    it('holds the outline at 784 past one section\'s report of nothing, and docks the rail for another\'s content in the window', async () => {
      const shell = shellExpecting(784, 'queue', 'btw')
      shell.setAvailable('outline', true)
      shell.setReachable('rail', true, 'queue')
      shell.setAvailable('rail', false, 'queue')
      await nextTick()
      expect(shell.placement.value).toEqual({ outline: 'none', rail: 'none' })
      expect(shell.outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false })

      vi.advanceTimersByTime(ARRIVAL_SETTLE_MS - 1)
      shell.setAvailable('rail', true, 'btw')
      await nextTick()

      expect(shell.placement.value).toEqual({ outline: 'none', rail: 'docked' })
    })

    it('docks the held outline as soon as the last of them reports nothing, and not a report before', async () => {
      const shell = shellExpecting(784, 'queue', 'background', 'btw')
      shell.setAvailable('outline', true)
      shell.setAvailable('rail', false, 'queue')
      shell.setAvailable('rail', false, 'btw')
      await nextTick()
      expect(shell.placement.value).toEqual({ outline: 'none', rail: 'none' })

      shell.setAvailable('rail', false, 'background')
      await nextTick()

      expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })
    })

    it('docks the rail at once for one section\'s content while the others have not reported', async () => {
      const shell = shellExpecting(784, 'queue', 'background', 'btw')
      shell.setAvailable('outline', true)
      await nextTick()

      shell.setAvailable('rail', true, 'background')
      await nextTick()

      expect(shell.placement.value).toEqual({ outline: 'none', rail: 'docked' })
    })

    it('docks the outline once one section takes back its content in the window, though the others have not reported', async () => {
      const shell = shellExpecting(784, 'queue', 'btw')
      shell.setAvailable('outline', true)
      shell.setAvailable('rail', true, 'btw')
      await nextTick()
      expect(shell.placement.value).toEqual({ outline: 'none', rail: 'docked' })

      shell.setAvailable('rail', false, 'btw')
      await nextTick()

      expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })
    })

    it('docks an outline reported after one section took back its content in the window, as it docks one reported before', async () => {
      const shell = shellExpecting(784, 'queue', 'btw')
      shell.setAvailable('rail', true, 'btw')
      await nextTick()
      shell.setAvailable('rail', false, 'btw')
      await nextTick()

      shell.setAvailable('outline', true)
      await nextTick()

      expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })
    })

    it('holds the outline past a report of nothing from a section the frame does not wait for', async () => {
      const shell = shellExpecting(784, 'queue')
      shell.setAvailable('outline', true)
      shell.setAvailable('rail', false, 'checklist')
      await nextTick()

      expect(shell.placement.value).toEqual({ outline: 'none', rail: 'none' })
    })

    it('docks the held outline when the load window closes though one of them never reported, and not a moment before', async () => {
      const shell = shellExpecting(784, 'queue', 'background')
      shell.setAvailable('outline', true)
      shell.setAvailable('rail', false, 'queue')
      await nextTick()
      vi.advanceTimersByTime(ARRIVAL_SETTLE_MS - 1)
      await nextTick()
      expect(shell.placement.value).toEqual({ outline: 'none', rail: 'none' })

      vi.advanceTimersByTime(1)
      await nextTick()

      expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })
    })

    it('opens the load window at one section\'s report of nothing, so an outline reported once it closed docks at once', async () => {
      const shell = shellExpecting(784, 'queue', 'background')
      shell.setAvailable('rail', false, 'queue')
      await nextTick()
      vi.advanceTimersByTime(ARRIVAL_SETTLE_MS)

      shell.setAvailable('outline', true)
      await nextTick()

      expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })
    })

    it('opens the load window at one section\'s report of its toggle alone, so an outline reported once it closed docks at once', async () => {
      const shell = shellExpecting(784, 'queue', 'background')
      shell.setReachable('rail', true, 'queue')
      await nextTick()
      vi.advanceTimersByTime(ARRIVAL_SETTLE_MS)

      shell.setAvailable('outline', true)
      await nextTick()

      expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })
    })

    it('waits for each of them again in the next conversation', async () => {
      const shell = shellExpecting(784, 'queue', 'btw')
      shell.setAvailable('rail', false, 'queue')
      shell.setAvailable('rail', false, 'btw')
      shell.setAvailable('outline', true)
      await nextTick()
      expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })

      shell.reset()
      shell.setAvailable('outline', true)
      shell.setAvailable('rail', false, 'queue')
      await nextTick()

      expect(shell.placement.value).toEqual({ outline: 'none', rail: 'none' })
    })
  })

  it('never pushes out an outline docked inside the load window when the page then narrows', async () => {
    const shell = shellAt(1200)
    shell.setAvailable('outline', true)
    await nextTick()
    shell.width.value = 784
    shell.setAvailable('rail', true)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })
  })

  it('puts a rail reported once the load window closed behind the outline, which keeps its dock', async () => {
    const shell = shellAt(784)
    shell.setAvailable('outline', true)
    await nextTick()

    vi.advanceTimersByTime(ARRIVAL_SETTLE_MS)
    shell.setAvailable('rail', true)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })
    expect(shell.rail.value).toMatchObject({ mode: 'overlay', shown: false })
  })

  it('opens the load window at the first report, not when the frame is made', async () => {
    const shell = shellAt(784)
    vi.advanceTimersByTime(5 * ARRIVAL_SETTLE_MS)
    shell.setAvailable('outline', true)
    await nextTick()
    vi.advanceTimersByTime(ARRIVAL_SETTLE_MS / 2)
    shell.setAvailable('rail', true)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'none', rail: 'docked' })
  })

  it('orders newcomers of one tick after the load as on a load, the rail first', async () => {
    const shell = shellAt(784)
    shell.setAvailable('outline', true)
    await nextTick()
    vi.advanceTimersByTime(ARRIVAL_SETTLE_MS)
    shell.setAvailable('outline', false)
    await nextTick()

    shell.setAvailable('outline', true)
    shell.setAvailable('rail', true)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'none', rail: 'docked' })
  })

  it('opens the load window at a report of nothing, so an outline crossing its threshold once it closed docks at once', async () => {
    const shell = shellAt(784)
    shell.setAvailable('outline', false)
    await nextTick()
    vi.advanceTimersByTime(ARRIVAL_SETTLE_MS)

    shell.setAvailable('outline', true)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'docked', rail: 'none' })
  })

  it('counts an outline crossing its threshold inside the window a report of nothing opened as part of the load: no dot', async () => {
    const shell = shellAt(390)
    shell.setReachable('rail', true, 'queue')
    shell.setAvailable('outline', false)
    await nextTick()
    vi.advanceTimersByTime(ARRIVAL_SETTLE_MS - 1)

    shell.setAvailable('outline', true)
    await nextTick()

    expect(shell.outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false, dot: false })
  })

  it('marks an outline crossing its threshold once the window a report of nothing opened has closed as a newcomer', async () => {
    const shell = shellAt(390)
    shell.setReachable('rail', true, 'queue')
    shell.setAvailable('outline', false)
    await nextTick()
    vi.advanceTimersByTime(ARRIVAL_SETTLE_MS)

    shell.setAvailable('outline', true)
    await nextTick()

    expect(shell.outline.value).toMatchObject({ reachable: true, mode: 'overlay', shown: false, dot: true })
  })

  it('starts a new load on reset, so the next conversation\'s rail goes first again', async () => {
    const shell = shellAt(784)
    shell.setAvailable('outline', true)
    await nextTick()
    vi.advanceTimersByTime(ARRIVAL_SETTLE_MS)

    shell.reset()
    shell.setAvailable('outline', true)
    shell.setAvailable('rail', true)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'none', rail: 'docked' })
  })

  it('forgets the last conversation\'s reports on reset: no slot, no toggle and no badge until the panels report again', async () => {
    const shell = shellAt(1200)
    shell.setAvailable('outline', true)
    shell.setAvailable('rail', true, 'queue')
    shell.setReachable('rail', true, 'queue')
    shell.setBadge('queue', 2, '2 waiting')
    await nextTick()
    vi.advanceTimersByTime(ARRIVAL_SETTLE_MS)

    shell.reset()
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'none', rail: 'none' })
    expect(shell.outline.value).toMatchObject({ reachable: false, mode: 'hidden' })
    expect(shell.rail.value).toMatchObject({ reachable: false, mode: 'hidden', badge: 0, badgeLabel: '' })

    shell.setReachable('rail', true, 'queue')
    await nextTick()
    expect(shell.rail.value).toMatchObject({ reachable: true, badge: 0, badgeLabel: '' })
  })

  it('opens the next conversation\'s load window at its first report, not at the reset', async () => {
    const shell = shellAt(784)
    shell.setAvailable('outline', true)
    await nextTick()
    vi.advanceTimersByTime(ARRIVAL_SETTLE_MS)

    shell.reset()
    vi.advanceTimersByTime(5 * ARRIVAL_SETTLE_MS)
    shell.setAvailable('outline', true)
    await nextTick()
    vi.advanceTimersByTime(ARRIVAL_SETTLE_MS / 2)
    shell.setAvailable('rail', true)
    await nextTick()

    expect(shell.placement.value).toEqual({ outline: 'none', rail: 'docked' })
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
    expect(wrapper.find('[data-testid="chat-dock"]').text()).toBe('Submit answer')
    expect(wrapper.find('[data-testid="composer"]').exists()).toBe(true)
    expect(wrapper.find('[data-testid="chat-overlay-host"]').classes()).toContain('flex-1')
  })

  it('is out of sight for 400 ms while a chat opens, and then shows by itself, however slow the messages are', async () => {
    const Page = defineComponent({
      setup() {
        provideChatShell(createChatShell())
        return () => h(ChatShell, { opening: true })
      },
    })
    const wrapper = await mountSuspended(Page, { attachTo: document.body })
    mounted.push(wrapper)
    const shell = wrapper.get('[data-testid="chat-shell"]').element
    const id = [...shell.attributes].map(attribute => attribute.name).find(name => name.startsWith('data-v-'))!
    const [style] = parse(frontendSource('components/chat/shell/ChatShell.vue')).descriptor.styles
    const sheet = document.createElement('style')
    sheet.textContent = compileStyle({ id, source: style!.content, filename: 'ChatShell.vue', scoped: style!.scoped }).code
    document.head.append(sheet)
    mounted.push({ unmount: () => sheet.remove() })

    // jsdom runs no animation, so this reads what it does. Its one keyframe is the first, so once it ends the frame has
    // its own opacity again.
    const { animationName, animationDelay, animationDuration, animationTimingFunction, animationIterationCount, animationPlayState, opacity } = getComputedStyle(shell)
    expect({ animationDelay, animationDuration, animationTimingFunction, animationIterationCount, animationPlayState, opacity }).toEqual({
      animationDelay: '0s', animationDuration: '0.4s', animationTimingFunction: 'steps(1)', animationIterationCount: '1', animationPlayState: 'running', opacity: '1',
    })
    const keyframes = [...sheet.sheet!.cssRules].filter(rule => rule instanceof CSSKeyframesRule).map(rule => rule.cssText.replace(/\s+/g, ' '))
    expect(keyframes).toEqual([`@keyframes ${animationName} { 0% { opacity: 0; } }`])
  })

  it('keeps the overlay host from growing, and shows no slot or toggle, while no conversation is open', async () => {
    const { wrapper, empty } = await mountFrame({ empty: true, size: { width: 390, host: 0 }, report: reportBoth('rail') })

    expect(wrapper.find('[data-testid="chat-overlay-host"]').classes()).not.toContain('flex-1')
    expect(wrapper.find('#chat-outline-toggle').exists()).toBe(false)
    expect(wrapper.find('#chat-rail-toggle').exists()).toBe(false)

    empty.value = false
    await resize({ width: 1200 })
    expect(wrapper.find('nav#chat-outline-panel').exists()).toBe(true)
    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)
  })

  it('mounts overlays and their scrim inside the overlay host, and the docked cards and the composer outside it', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: reportBoth('rail') })
    const host = wrapper.find('[data-testid="chat-overlay-host"]').element

    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()
    expect(host.contains(wrapper.find('#chat-rail-panel-overlay').element)).toBe(true)
    expect(host.contains(wrapper.find('[data-testid="chat-shell-scrim"]').element)).toBe(true)
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()
    expect(host.contains(wrapper.find('#chat-outline-panel-overlay').element)).toBe(true)
    expect(host.contains(wrapper.find('[data-testid="chat-shell-scrim"]').element)).toBe(true)

    expect(host.contains(wrapper.find('[data-testid="chat-dock"]').element)).toBe(false)
    expect(host.contains(wrapper.find('[data-testid="composer"]').element)).toBe(false)
    expect(host.contains(wrapper.find('[data-testid="transcript"]').element)).toBe(true)
  })

  it('keeps an empty column as wide as the outline while it is held, then docks the outline there', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 784 }, settleMs: ARRIVAL_SETTLE_MS, report: s => s.setAvailable('outline', true) })
    const column = wrapper.find('[data-testid="chat-outline-reserved"]')
    expect(column.classes()).toContain('w-64')
    expect(column.attributes('aria-hidden')).toBe('true')
    expect(column.text()).toBe('')
    expect(wrapper.find('#chat-outline-panel').exists()).toBe(false)

    shell.setAvailable('rail', false)
    await flushPromises()
    expect(wrapper.find('[data-testid="chat-outline-reserved"]').exists()).toBe(false)
    expect(wrapper.find('nav#chat-outline-panel').classes()).toContain('w-64')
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
    await settled()
    shell.setAvailable('rail', true, 'queue')
    shell.setBadge('queue', 2, '2 waiting')
    shell.setBadge('background', 3, '3 running')
    await flushPromises()

    expect(wrapper.find('nav#chat-outline-panel').exists()).toBe(true)
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(false)
    const toggle = wrapper.find('#chat-rail-toggle')
    expect(toggle.attributes('aria-expanded')).toBe('false')
    expect(toggle.attributes('aria-label')).toBe('Show activity: 5 items (2 waiting, 3 running)')
    expect(toggle.attributes('aria-controls')).toBeUndefined()
    expect(wrapper.find('[data-testid="chat-rail-badge"]').text()).toBe('5')
    expect(document.activeElement).toBe(document.body)
  })

  it('names a badge counting one kind by that kind alone', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 390 } })
    shell.setReachable('rail', true, 'queue')
    shell.setBadge('queue', 1, '1 waiting')
    await flushPromises()

    expect(wrapper.find('#chat-rail-toggle').attributes('aria-label')).toBe('Show activity: 1 waiting')
    expect(wrapper.find('[data-testid="chat-rail-badge"]').text()).toBe('1')
  })

  it('names a badge whose section gave no words by its count, in the singular for one', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 390 } })
    shell.setReachable('rail', true, 'queue')
    shell.setBadge('queue', 1, '')
    await flushPromises()

    expect(wrapper.find('#chat-rail-toggle').attributes('aria-label')).toBe('Show activity: 1 item')
  })

  it('lists the badge\'s parts in the rail\'s section order, whichever section reported first', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 390 } })
    shell.setReachable('rail', true, 'queue')
    shell.setBadge('background', 3, '3 running')
    shell.setBadge('queue', 2, '2 waiting')
    await flushPromises()

    expect(wrapper.find('#chat-rail-toggle').attributes('aria-label')).toBe('Show activity: 5 items (2 waiting, 3 running)')
  })

  it('reads a section\'s part right after the section\'s own count, whichever reported first', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 390 } })
    shell.setReachable('rail', true, 'queue')
    shell.setBadge('background', 3, '3 running')
    shell.setBadge('queue.sides', 1, '1 side conversation running')
    shell.setBadge('queue', 2, '2 waiting')
    await flushPromises()

    expect(wrapper.find('#chat-rail-toggle').attributes('aria-label'))
      .toBe('Show activity: 6 items (2 waiting, 1 side conversation running, 3 running)')
    expect(wrapper.find('[data-testid="chat-rail-badge"]').text()).toBe('6')
  })

  it('opens a slot that cannot dock as an overlay at its heading, and Escape returns focus to the toggle', async () => {
    const { wrapper } = await mountFrame({ size: { width: 784 }, report: reportBoth('rail') })
    expect(wrapper.find('#chat-outline-toggle').attributes('aria-label')).toBe('Show outline')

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
  })

  it('reports a closed overlay as leaving until its slide-out takes it off the page, and an open or absent one as not', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 390 }, report: reportBoth('outline'), realTransition: true })
    expect(shell.overlayLeaving('outline')).toBeNull()
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()
    expect(shell.overlayLeaving('outline')).toBeNull()

    // Vue's Transition takes a closed overlay off the page two frames into its slide-out where no CSS transition runs.
    const frames: FrameRequestCallback[] = []
    vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => frames.push(cb))
    await wrapper.find('#chat-outline-title-overlay').trigger('keydown', { key: 'Escape' })
    let left = false
    void shell.overlayLeaving('outline')!.then(() => (left = true))
    await flushPromises()
    expect(document.getElementById('chat-outline-panel-overlay')).not.toBeNull()
    expect(left).toBe(false)

    for (let i = 0; i < 4 && frames.length; i++) for (const cb of frames.splice(0)) cb(0)
    await flushPromises()
    expect(document.getElementById('chat-outline-panel-overlay')).toBeNull()
    expect(left).toBe(true)
    expect(shell.overlayLeaving('outline')).toBeNull()
  })

  it('marks no newcomer on an outline that was there when the conversation loaded', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: reportBoth('outline') })

    expect(wrapper.find('[data-testid="chat-outline-dot"]').exists()).toBe(false)
    expect(wrapper.find('#chat-outline-toggle').attributes('aria-label')).toBe('Show outline')
  })

  it('marks an outline arriving after the load with the newcomer dot until it is opened', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 390 }, report: s => s.setAvailable('rail', true) })
    await settled()
    shell.setAvailable('outline', true)
    await flushPromises()
    expect(wrapper.find('[data-testid="chat-outline-dot"]').exists()).toBe(true)
    expect(wrapper.find('#chat-outline-toggle').attributes('aria-label')).toBe('Show outline, updated')
    expect(document.activeElement).toBe(document.body)

    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()
    await wrapper.find('#chat-outline-title-overlay').trigger('keydown', { key: 'Escape' })
    await flushPromises()

    expect(wrapper.find('[data-testid="chat-outline-dot"]').exists()).toBe(false)
    expect(wrapper.find('#chat-outline-toggle').attributes('aria-label')).toBe('Show outline')
  })

  it('marks an outline that crosses its threshold after a short conversation loaded with the newcomer dot', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 390 }, report: (s) => {
      s.setReachable('rail', true, 'queue')
      s.setAvailable('outline', false)
    } })
    await settled()
    expect(wrapper.find('#chat-outline-toggle').exists()).toBe(false)

    shell.setAvailable('outline', true)
    await flushPromises()

    expect(wrapper.find('[data-testid="chat-outline-dot"]').exists()).toBe(true)
    expect(wrapper.find('#chat-outline-toggle').attributes('aria-label')).toBe('Show outline, updated')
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

  it('moves a pressed slot last, so one opened and closed as an overlay never evicts the slot docked meanwhile', async () => {
    // At 740 the rail that arrived first has no room, and the outline docks in the room it leaves.
    const { wrapper } = await mountFrame({ size: { width: 740 }, report: reportBoth('rail') })
    expect(wrapper.find('nav#chat-outline-panel').exists()).toBe(true)
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)

    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()
    await wrapper.find('#chat-rail-title-overlay').trigger('keydown', { key: 'Escape' })
    await flushPromises()
    await resize({ width: 800 })

    expect(wrapper.find('nav#chat-outline-panel').exists()).toBe(true)
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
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

  it('disables Expand, saying why, while the window is too short for an overlay', async () => {
    const reason = 'the window is too short to open it here. Make it taller, or close the keyboard.'
    const { wrapper } = await mountFrame({ size: { width: 968, host: 150 }, report: reportBoth('rail') })
    const expand = wrapper.find('#chat-outline-expand')
    expect(expand.attributes('aria-disabled')).toBe('true')
    expect(expand.attributes('aria-description')).toBe(`Unavailable: ${reason}`)

    await expand.trigger('click')
    await flushPromises()
    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
    expect(document.body.textContent).toContain(`Expand outline: ${reason}`)

    await resize({ width: 968, host: 200 })
    expect(expand.attributes('aria-disabled')).toBeUndefined()
    await expand.trigger('click')
    await flushPromises()
    expect(wrapper.find('nav#chat-outline-panel-overlay').exists()).toBe(true)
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

  it('returns focus to the outline toggle when the Expand that opened the overlay has gone', async () => {
    const { wrapper } = await mountFrame({ size: { width: 968 }, report: reportBoth('rail') })
    await wrapper.find('#chat-outline-expand').trigger('click')
    await flushPromises()
    expect(active()).toBe('chat-outline-title-overlay')

    // 32 px are left beside the 288 px rail, too few for the slim column.
    await resize({ width: 800 })
    expect(wrapper.find('#chat-outline-expand').exists()).toBe(false)
    expect(wrapper.find('nav#chat-outline-panel-overlay').exists()).toBe(true)

    await wrapper.find('#chat-outline-title-overlay').trigger('keydown', { key: 'Escape' })
    await flushPromises()

    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('chat-outline-toggle')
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

  it('closes an open overlay when the window becomes too short for any, focus back on its toggle', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: s => s.setAvailable('outline', true) })
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()
    expect(active()).toBe('chat-outline-title-overlay')

    await resize({ width: 390, host: 66, cards: 0 })

    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('chat-outline-toggle')
  })

  it('leaves focus where it is when an overlay it is not in closes by itself', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: s => s.setAvailable('outline', true) })
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()
    ;(wrapper.find('[data-testid="composer"]').element as HTMLElement).focus()

    await resize({ width: 390, host: 66, cards: 0 })

    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('composer')
  })

  it('moves focus from an overlay whose slot docks after a resize to the docked slot\'s heading', async () => {
    const { wrapper } = await mountFrame({ size: { width: 784 }, report: reportBoth('rail') })
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()
    expect(active()).toBe('chat-outline-title-overlay')

    await resize({ width: 1200 })

    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('chat-outline-title')
  })

  it('moves focus to the message box when the open overlay\'s slot loses its content and its toggle', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 390 }, report: s => s.setAvailable('outline', true) })
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()

    shell.setAvailable('outline', false)
    await flushPromises()

    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
    expect(wrapper.find('#chat-outline-toggle').exists()).toBe(false)
    expect(active()).toBe('composer')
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

  it('keeps no place for an empty rail opened from its toggle once its drawer closes', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: s => s.setReachable('rail', true, 'queue') })
    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()
    expect(wrapper.find('aside#chat-rail-panel-overlay').exists()).toBe(true)
    await wrapper.find('#chat-rail-title-overlay').trigger('keydown', { key: 'Escape' })
    await flushPromises()

    await resize({ width: 1200 })

    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-rail-toggle').attributes('aria-label')).toBe('Show activity')
  })

  it('docks an empty rail opened as a drawer once the window widens, focus on its heading', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: s => s.setReachable('rail', true, 'queue') })
    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()

    await resize({ width: 1200 })

    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(false)
    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)
    expect(active()).toBe('chat-rail-title')
  })

  it('docks no rail by itself once its queue empties after the operator opened and closed its drawer', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 390 }, report: (s) => {
      s.setReachable('rail', true, 'queue')
      s.setAvailable('rail', true, 'queue')
      s.setBadge('queue', 1, '1 waiting')
    } })
    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()
    await wrapper.find('#chat-rail-title-overlay').trigger('keydown', { key: 'Escape' })
    await flushPromises()

    shell.setAvailable('rail', false, 'queue')
    shell.setBadge('queue', 0, '')
    await resize({ width: 1200 })

    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-rail-toggle').attributes('aria-label')).toBe('Show activity')
  })

  it('drops the outline, toggle and all, when it loses its content after the operator hid and showed it', async () => {
    const { wrapper, shell } = await mountFrame({ report: s => s.setAvailable('outline', true) })
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()
    expect(wrapper.find('nav#chat-outline-panel').exists()).toBe(true)

    shell.setAvailable('outline', false)
    await flushPromises()

    expect(wrapper.find('#chat-outline-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-outline-toggle').exists()).toBe(false)
  })

  it('docks no outline by itself once it empties after the operator opened and closed its drawer', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 390 }, report: s => s.setAvailable('outline', true) })
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()
    await wrapper.find('#chat-outline-title-overlay').trigger('keydown', { key: 'Escape' })
    await flushPromises()

    shell.setAvailable('outline', false)
    await resize({ width: 1200 })

    expect(wrapper.find('#chat-outline-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-outline-toggle').exists()).toBe(false)
  })

  it('on reset closes the empty rail the operator opened, and an open overlay with focus back on its opener', async () => {
    const { wrapper, shell } = await mountFrame({ report: s => s.setReachable('rail', true, 'queue') })
    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()
    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)

    // The queue panel reports again for the conversation that opened, as on the page's first load.
    shell.reset()
    shell.setReachable('rail', true, 'queue')
    await flushPromises()
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-rail-toggle').attributes('aria-label')).toBe('Show activity')

    await resize({ width: 390 })
    await wrapper.find('#chat-rail-toggle').trigger('click')
    await flushPromises()
    expect(active()).toBe('chat-rail-title-overlay')
    shell.reset()
    shell.setReachable('rail', true, 'queue')
    await flushPromises()
    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('chat-rail-toggle')
  })

  it('on reset moves focus from an open overlay to the message box when no panel reports for the next conversation', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 390 }, report: s => s.setAvailable('outline', true) })
    await wrapper.find('#chat-outline-toggle').trigger('click')
    await flushPromises()
    expect(active()).toBe('chat-outline-title-overlay')

    shell.reset()
    await flushPromises()

    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
    expect(wrapper.find('#chat-outline-toggle').exists()).toBe(false)
    expect(active()).toBe('composer')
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

  it('moves focus to the rail toggle when the docked rail empties with focus inside it, as Cancel on its last item does', async () => {
    const { wrapper, shell } = await mountFrame({ report: (s) => {
      s.setReachable('rail', true, 'queue')
      s.setAvailable('rail', true, 'queue')
    } })
    ;(wrapper.find('#chat-rail-panel [data-testid="rail-action"]').element as HTMLElement).focus()

    shell.setAvailable('rail', false, 'queue')
    await flushPromises()

    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-rail-toggle').attributes('aria-label')).toBe('Show activity')
    expect(active()).toBe('chat-rail-toggle')
  })

  it('moves focus to the message box when a docked slot leaves with its toggle and focus inside it', async () => {
    const { wrapper, shell } = await mountFrame({ report: s => s.setAvailable('rail', true, 'queue') })
    ;(wrapper.find('#chat-rail-panel [data-testid="rail-action"]').element as HTMLElement).focus()

    shell.setAvailable('rail', false, 'queue')
    await flushPromises()

    expect(wrapper.find('#chat-rail-toggle').exists()).toBe(false)
    expect(active()).toBe('composer')
  })

  it('moves focus to the outline toggle when the window narrows and the docked outline goes slim', async () => {
    const { wrapper } = await mountFrame({ report: reportBoth('rail') })
    ;(wrapper.find('#chat-outline-panel [data-testid="outline-action"]').element as HTMLElement).focus()

    await resize({ width: 968 })

    expect(wrapper.find('nav#chat-outline-panel').classes()).toContain('w-12')
    expect(active()).toBe('chat-outline-toggle')
  })

  it('moves focus to the outline toggle when the window narrows and the docked outline goes behind it', async () => {
    const { wrapper } = await mountFrame({ report: reportBoth('rail') })
    ;(wrapper.find('#chat-outline-title').element as HTMLElement).focus()

    await resize({ width: 784 })

    expect(wrapper.find('#chat-outline-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-outline-toggle').attributes('aria-expanded')).toBe('false')
    expect(active()).toBe('chat-outline-toggle')
  })

  it('moves focus from the slim column\'s Expand to the outline toggle when the window narrows past the slim column', async () => {
    const { wrapper } = await mountFrame({ size: { width: 968 }, report: reportBoth('rail') })
    ;(wrapper.find('#chat-outline-expand').element as HTMLElement).focus()

    // 32 px are left beside the 288 px rail, too few for the slim column.
    await resize({ width: 800 })

    expect(wrapper.find('#chat-outline-panel').exists()).toBe(false)
    expect(active()).toBe('chat-outline-toggle')
  })

  it('moves focus from the slim column to the docked outline\'s heading when the window widens and it docks', async () => {
    const { wrapper } = await mountFrame({ size: { width: 968 }, report: reportBoth('rail') })
    ;(wrapper.find('#chat-outline-expand').element as HTMLElement).focus()

    await resize({ width: 1200 })

    expect(wrapper.find('nav#chat-outline-panel').classes()).toContain('w-64')
    expect(active()).toBe('chat-outline-title')
  })

  it('leaves focus where it is when a docked slot it is not in leaves by itself', async () => {
    const { wrapper } = await mountFrame({ report: reportBoth('rail') })
    ;(wrapper.find('[data-testid="composer"]').element as HTMLElement).focus()

    await resize({ width: 784 })

    expect(wrapper.find('#chat-outline-panel').exists()).toBe(false)
    expect(active()).toBe('composer')
  })

  it('gives a tooltip from a docked slot that slot as its boundary, and one from outside every slot the host', async () => {
    const { wrapper, shell } = await mountFrame({ report: reportBoth('rail') })

    expect(shell.boundaryFor(wrapper.find('[data-testid="outline-content"]').element)).toBe(wrapper.find('#chat-outline-panel').element)
    expect(shell.boundaryFor(wrapper.find('[data-testid="rail-content"]').element)).toBe(wrapper.find('#chat-rail-panel').element)
    expect(shell.boundaryFor(wrapper.find('[data-testid="header"]').element)).toBe(wrapper.find('[data-testid="chat-overlay-host"]').element)
    expect(shell.boundary.value).toBeNull()
  })
})

describe('ChatRail', () => {
  it('lays out its sections as Checklist, Queue, Background, By the way, whatever order they are given in (D52)', async () => {
    const section = (name: string) => () => h('section', { 'data-testid': name })
    const wrapper = await mountSuspended(ChatRail, {
      props: { mode: 'docked' },
      slots: { btw: section('btw'), background: section('background'), queue: section('queue'), checklist: section('checklist') },
    })

    expect(wrapper.findAll('section').map(s => s.attributes('data-testid'))).toEqual(['checklist', 'queue', 'background', 'btw'])
  })
})

describe('ChatShell with the agent\'s checklist (M1C)', () => {
  const closedRail = () => localStorage.setItem('jclaw-chat-rail', 'closed')
  const checklistIn = (shell: ChatShellFrame) => shell.setAvailable('rail', true, 'checklist')
  const railToggle = (w: Awaited<ReturnType<typeof mountFrame>>['wrapper']) => w.get('#chat-rail-toggle')

  it('widens the toggle to the checklist\'s progress while the rail is out of view, its name holding every visible piece', async () => {
    closedRail()
    const { wrapper } = await mountFrame({ checklist: ref({ done: 3, total: 7 }), report: (s) => {
      checklistIn(s)
      s.setAvailable('rail', true, 'queue')
      s.setBadge('queue', 2, '2 waiting')
    } })

    const toggle = railToggle(wrapper)
    expect(toggle.text()).toBe('3 of 7')
    expect(toggle.attributes('aria-label')).toBe('Show activity: checklist 3 of 7 done, 2 waiting')
    expect(toggle.classes()).not.toContain('w-8')
    // Beside the button, so the button's own text is the progress alone (WCAG 2.5.3, C2).
    expect(toggle.find('[data-testid="chat-rail-badge"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="chat-rail-badge"]').text()).toBe('2')
    expect(wrapper.get('[data-testid="chat-rail-badge"]').classes()).toContain('pointer-events-none')
  })

  it('names both kinds of badged work after the progress, the visible sum first', async () => {
    closedRail()
    const { wrapper } = await mountFrame({ checklist: ref({ done: 3, total: 7 }), report: (s) => {
      checklistIn(s)
      s.setBadge('queue', 2, '2 waiting')
      s.setBadge('background', 3, '3 running')
    } })

    expect(railToggle(wrapper).attributes('aria-label')).toBe('Show activity: checklist 3 of 7 done, 5 items (2 waiting, 3 running)')
    expect(wrapper.get('[data-testid="chat-rail-badge"]').text()).toBe('5')
  })

  it('names the progress alone when nothing waits or runs, with no badge', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, checklist: ref({ done: 1, total: 5 }), report: checklistIn })

    expect(railToggle(wrapper).text()).toBe('1 of 5')
    expect(railToggle(wrapper).attributes('aria-label')).toBe('Show activity: checklist 1 of 5 done')
    expect(wrapper.find('[data-testid="chat-rail-badge"]').exists()).toBe(false)
  })

  it('shows a finished list as All done, named the same way', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, checklist: ref({ done: 7, total: 7 }), report: checklistIn })

    expect(railToggle(wrapper).text()).toBe('All 7 done')
    expect(railToggle(wrapper).attributes('aria-label')).toBe('Show activity: checklist all 7 done')
  })

  it('keeps the 32 px toggle, named Hide activity, while the rail is in view', async () => {
    const { wrapper } = await mountFrame({ checklist: ref({ done: 3, total: 7 }), report: checklistIn })

    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)
    expect(railToggle(wrapper).text()).toBe('')
    expect(railToggle(wrapper).attributes('aria-label')).toBe('Hide activity')
    expect(railToggle(wrapper).classes()).toContain('w-8')
  })

  it('opens the rail by itself for a checklist that starts after the load, docked beside a docked outline (D10)', async () => {
    const { wrapper, shell } = await mountFrame({ report: s => s.setAvailable('outline', true) })
    await settled()

    checklistIn(shell)
    await flushPromises()

    expect(wrapper.find('nav#chat-outline-panel').classes()).toContain('w-64')
    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)
    expect(document.activeElement).toBe(document.body)
  })

  it('never narrows or pushes out a docked outline for a checklist: the rail waits behind its toggle (F1)', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 784 }, checklist: ref({ done: 0, total: 5 }), report: s => s.setAvailable('outline', true) })
    await settled()

    checklistIn(shell)
    await flushPromises()

    expect(wrapper.find('nav#chat-outline-panel').classes()).toContain('w-64')
    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(false)
    expect(railToggle(wrapper).attributes('aria-label')).toBe('Show activity: checklist 0 of 5 done')
  })

  it('opens nothing by itself under a 736 px page', async () => {
    const { wrapper, shell } = await mountFrame({ size: { width: 390 } })
    await settled()

    checklistIn(shell)
    await flushPromises()

    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(false)
    expect(railToggle(wrapper).attributes('aria-expanded')).toBe('false')
  })

  it('keeps a rail the operator closed closed when a checklist starts', async () => {
    closedRail()
    const { wrapper, shell } = await mountFrame()
    await settled()

    checklistIn(shell)
    await flushPromises()

    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
  })

  it('closes a rail that opened by itself for the checklist once the checklist leaves and nothing else holds it (C5)', async () => {
    const { wrapper, shell } = await mountFrame({ report: s => s.setReachable('rail', true, 'queue') })
    await settled()
    checklistIn(shell)
    await flushPromises()
    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)

    shell.setAvailable('rail', false, 'checklist')
    await flushPromises()

    expect(wrapper.find('#chat-rail-panel').exists()).toBe(false)
    expect(railToggle(wrapper).attributes('aria-label')).toBe('Show activity')
  })

  it('keeps a rail the operator opened from its toggle open on the empty Queue once the checklist leaves (C5)', async () => {
    closedRail()
    const { wrapper, shell } = await mountFrame({ report: (s) => {
      s.setReachable('rail', true, 'queue')
      checklistIn(s)
    } })
    await railToggle(wrapper).trigger('click')
    await flushPromises()
    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)

    shell.setAvailable('rail', false, 'checklist')
    await flushPromises()

    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)
    expect(railToggle(wrapper).attributes('aria-label')).toBe('Hide activity')
  })
})

// WCAG 1.4.13: a tooltip shown on hover or focus is dismissed by Escape without moving focus, so it takes the first
// Escape, and only the next one closes the overlay it sits over.
describe('ChatShell: Escape with a tooltip open (JF-714)', () => {
  const tip = () => document.querySelector('[role="tooltip"]')?.textContent ?? null
  /** A key pressed where focus is, as a browser dispatches it. */
  async function pressEscape() {
    document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))
    await flushPromises()
  }
  async function openDrawer(wrapper: Awaited<ReturnType<typeof mountFrame>>['wrapper'], slot: ChatShellSlot) {
    await wrapper.find(`#chat-${slot}-toggle`).trigger('click')
    await flushPromises()
    expect(wrapper.find(`#chat-${slot}-panel-overlay`).exists()).toBe(true)
  }

  it.each([
    ['rail', 'Hide activity'],
    ['outline', 'Hide outline'],
  ] as const)('in the 390 px %s drawer, the first Escape on its close button closes only the tooltip, the second the drawer', async (slot, name) => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: reportBoth('rail') })
    await openDrawer(wrapper, slot)
    const close = wrapper.get(`#chat-${slot}-panel-overlay [data-testid="chat-${slot}-close"]`).element as HTMLElement
    close.focus()
    await flushPromises()
    expect(tip()).toBe(name)

    await pressEscape()

    expect(wrapper.find(`#chat-${slot}-panel-overlay`).exists()).toBe(true)
    expect(tip()).toBeNull()
    expect(document.activeElement).toBe(close)

    await pressEscape()

    expect(wrapper.find(`#chat-${slot}-panel-overlay`).exists()).toBe(false)
    expect(active()).toBe(`chat-${slot}-toggle`)
  })

  it('in the 390 px rail drawer, the first Escape on a panel\'s button closes only its tooltip, the second the drawer', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: reportBoth('rail'), railTip: true })
    await openDrawer(wrapper, 'rail')
    const action = wrapper.get('#chat-rail-panel-overlay [data-testid="rail-tip-action"]').element as HTMLElement
    action.focus()
    await flushPromises()
    expect(tip()).toBe('Run now')

    await pressEscape()

    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(true)
    expect(tip()).toBeNull()
    expect(document.activeElement).toBe(action)

    await pressEscape()

    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('chat-rail-toggle')
  })

  it('lets the first Escape close a tooltip the pointer opened outside the drawer, leaving the drawer and focus where they are', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: reportBoth('rail') })
    await openDrawer(wrapper, 'rail')
    expect(active()).toBe('chat-rail-title-overlay')
    const hover = new MouseEvent('pointermove', { bubbles: true })
    Object.defineProperty(hover, 'pointerType', { value: 'mouse' })
    wrapper.get('#chat-outline-toggle').element.dispatchEvent(hover)
    await vi.waitFor(() => expect(tip()).toBe('Show outline'))

    await pressEscape()

    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(true)
    expect(tip()).toBeNull()
    expect(active()).toBe('chat-rail-title-overlay')

    await pressEscape()

    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('chat-rail-toggle')
  })

  it('closes the tooltip of a docked slot\'s close button on Escape and leaves the slot docked', async () => {
    const { wrapper } = await mountFrame({ report: reportBoth('rail') })
    const close = wrapper.get('#chat-rail-panel [data-testid="chat-rail-close"]').element as HTMLElement
    close.focus()
    await flushPromises()
    expect(tip()).toBe('Hide activity')

    await pressEscape()

    expect(tip()).toBeNull()
    expect(wrapper.find('aside#chat-rail-panel').exists()).toBe(true)
    expect(document.activeElement).toBe(close)
  })
})

// A panel's close returns focus to its toolbar toggle (WCAG 2.4.3), and the toggle's tip opens on that focus only as it
// would on a control reached by keyboard (WCAG 1.4.13), not after a pointer close.
describe('ChatShell: the toggle\'s tip when a panel closes (JF-823)', () => {
  const openTips = () => [...document.querySelectorAll('[role="tooltip"]')].map(t => t.textContent)
  let restoreFocusVisible: () => void
  beforeEach(() => {
    restoreFocusVisible = stubFocusVisible()
  })
  afterEach(() => restoreFocusVisible())

  async function press(key: string) {
    document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }))
    await flushPromises()
  }
  /** Tab to `el` and press Enter on it: jsdom moves no focus on Tab and runs no button's activation on Enter. */
  async function tabToAndEnter(el: HTMLElement) {
    await press('Tab')
    el.focus()
    await flushPromises()
    await press('Enter')
    el.click()
    await flushPromises()
  }

  const docked = [
    ['outline', '#chat-outline-panel', 'Show outline'],
    ['rail', '#chat-rail-panel', 'Show activity'],
  ] as const
  const drawers = [
    ['outline', '#chat-outline-panel-overlay', 'Show outline'],
    ['rail', '#chat-rail-panel-overlay', 'Show activity'],
  ] as const

  it.each(docked)('a docked %s closed with the pointer from its close button leaves focus on its toggle and no tip open', async (slot, panel) => {
    const { wrapper } = await mountFrame({ report: reportBoth('rail') })

    clickWithPointer(wrapper.get(`${panel} [data-testid="chat-${slot}-close"]`).element)
    await flushPromises()

    expect(wrapper.find(panel).exists()).toBe(false)
    expect(active()).toBe(`chat-${slot}-toggle`)
    expect(openTips()).toEqual([])
  })

  it.each(docked)('a docked %s closed from the keyboard leaves focus on its toggle with its tip open', async (slot, panel, name) => {
    const { wrapper } = await mountFrame({ report: reportBoth('rail') })

    await tabToAndEnter(wrapper.get(`${panel} [data-testid="chat-${slot}-close"]`).element as HTMLElement)

    expect(wrapper.find(panel).exists()).toBe(false)
    expect(active()).toBe(`chat-${slot}-toggle`)
    expect(openTips()).toEqual([name])
  })

  it.each(drawers)('the 390 px %s drawer closed with the pointer from its close button leaves focus on its toggle and no tip open', async (slot, panel) => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: reportBoth('rail') })
    clickWithPointer(wrapper.get(`#chat-${slot}-toggle`).element)
    await flushPromises()
    expect(active()).toBe(`chat-${slot}-title-overlay`)

    clickWithPointer(wrapper.get(`${panel} [data-testid="chat-${slot}-close"]`).element)
    await flushPromises()

    expect(wrapper.find(panel).exists()).toBe(false)
    expect(active()).toBe(`chat-${slot}-toggle`)
    expect(openTips()).toEqual([])
  })

  it.each(drawers)('the 390 px %s drawer closed from the keyboard leaves focus on its toggle with its tip open', async (slot, panel, name) => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: reportBoth('rail') })
    await tabToAndEnter(wrapper.get(`#chat-${slot}-toggle`).element as HTMLElement)
    expect(active()).toBe(`chat-${slot}-title-overlay`)

    await tabToAndEnter(wrapper.get(`${panel} [data-testid="chat-${slot}-close"]`).element as HTMLElement)

    expect(wrapper.find(panel).exists()).toBe(false)
    expect(active()).toBe(`chat-${slot}-toggle`)
    expect(openTips()).toEqual([name])
  })

  it('a drawer closed with the pointer on the scrim leaves focus on its toggle and no tip open', async () => {
    const { wrapper } = await mountFrame({ size: { width: 390 }, report: reportBoth('rail') })
    clickWithPointer(wrapper.get('#chat-rail-toggle').element)
    await flushPromises()

    clickWithPointer(wrapper.get('[data-testid="chat-shell-scrim"]').element)
    await flushPromises()

    expect(wrapper.find('#chat-rail-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('chat-rail-toggle')
    expect(openTips()).toEqual([])
  })

  it('after a pointer close, hovering the toggle still opens its tip, and Tab to the next control opens that one\'s', async () => {
    const { wrapper } = await mountFrame({ report: reportBoth('rail') })
    clickWithPointer(wrapper.get('#chat-outline-panel [data-testid="chat-outline-close"]').element)
    await flushPromises()
    expect(openTips()).toEqual([])

    wrapper.get('#chat-outline-toggle').element.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
    await vi.waitFor(() => expect(openTips()).toEqual(['Show outline']))
    wrapper.get('#chat-outline-toggle').element.dispatchEvent(new PointerEvent('pointerleave', { pointerType: 'mouse' }))
    await press('Escape')
    expect(openTips()).toEqual([])

    await press('Tab')
    ;(wrapper.get('#chat-rail-toggle').element as HTMLElement).focus()
    await flushPromises()

    expect(active()).toBe('chat-rail-toggle')
    expect(openTips()).toEqual(['Hide activity'])
  })
})

// → on a slim mark opens the full outline as an overlay, whose close hands focus back to that mark (WCAG 2.4.3); the
// mark's preview opens on that focus only as on a mark reached by keyboard (WCAG 1.4.13), not after a pointer close.
describe('ChatShell: the slim mark\'s preview when the full outline it opened closes (JF-824)', () => {
  const OUTLINE: ConversationOutline = {
    rows: 4,
    lastId: 4,
    timezone: 'UTC',
    prompts: [
      { id: 1, row: 1, createdAt: '2026-12-05T04:00:00Z', receivedAt: null, line: 'Rotate the token', text: 'Rotate the token', attachments: [] },
      { id: 3, row: 3, createdAt: '2026-12-05T04:10:00Z', receivedAt: null, line: 'Register the webhook', text: 'Register the webhook', attachments: [] },
    ],
    topics: [],
    summarizing: false,
    unavailable: null,
  }
  const openTips = () => [...document.querySelectorAll('[role="tooltip"]')].map(t => t.textContent)
  const mark = () => document.getElementById('chat-ol-slim-latest')!
  const overlayClose = () => document.querySelector<HTMLElement>('#chat-outline-panel-overlay [data-testid="chat-outline-close"]')!
  let restoreFocusVisible: () => void
  beforeEach(() => {
    restoreFocusVisible = stubFocusVisible()
  })
  afterEach(() => restoreFocusVisible())

  async function press(key: string) {
    document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }))
    await flushPromises()
  }
  /** Tab to the slim column's mark and press → on it, which opens the full outline as an overlay and focuses its title. */
  async function expandFromMark() {
    const { wrapper } = await mountFrame({ size: { width: 968 }, report: reportBoth('rail'), outline: OUTLINE })
    await press('Tab')
    mark().focus()
    await flushPromises()
    expect(openTips()).toEqual(['Latest (not yet summarized)Rows 1–4 · 2 prompts'])
    await press('ArrowRight')
    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(true)
    expect(active()).toBe('chat-outline-title-overlay')
    return wrapper
  }

  it('closed with the pointer from its close button, hands focus back to the mark with no preview open', async () => {
    const wrapper = await expandFromMark()

    clickWithPointer(overlayClose())
    await flushPromises()

    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('chat-ol-slim-latest')
    expect(openTips()).toEqual([])
  })

  it('closed with the pointer after a jump from one of its rows, hands focus back to the mark with no preview open', async () => {
    const wrapper = await expandFromMark()
    clickWithPointer(document.getElementById('chat-ol-overlay-p-3')!)
    await flushPromises()
    expect(active()).toBe('chat-ol-overlay-p-3')

    clickWithPointer(overlayClose())
    await flushPromises()

    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('chat-ol-slim-latest')
    expect(openTips()).toEqual([])
  })

  it('closed from the keyboard, hands focus back to the mark with its preview open', async () => {
    const wrapper = await expandFromMark()

    await press('Tab')
    overlayClose().focus()
    await flushPromises()
    await press('Enter')
    overlayClose().click()
    await flushPromises()

    expect(wrapper.find('#chat-outline-panel-overlay').exists()).toBe(false)
    expect(active()).toBe('chat-ol-slim-latest')
    expect(openTips()).toEqual(['Latest (not yet summarized)Rows 1–4 · 2 prompts'])
  })
})
