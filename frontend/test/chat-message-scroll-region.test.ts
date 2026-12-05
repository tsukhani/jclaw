import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import ChatMessage from '~/components/chat/ChatMessage.vue'
import type { Message } from '~/types/api'
import { renderMarkdownStreaming } from '~/utils/chat-markdown'

const TABLE = '| Step | Owner | Started | Finished |\n|---|---|---|---|\n| Pull the log | ops | 09:02 | 09:14 |'
const LABEL = 'Reply content, scrolls sideways'

function msg(o: Partial<Message> = {}): Message {
  return { id: 1, role: 'assistant', content: TABLE, createdAt: '2026-07-10T00:00:00Z', ...o } as Message
}

function props(m: Message, o: Record<string, unknown> = {}) {
  return {
    msg: m,
    msgIdx: 0,
    renderToken: '',
    agentId: null,
    streaming: false,
    copiedMessageId: null,
    streamingMessageKey: null,
    streamContent: '',
    streamContentHtml: '',
    streamReasoningHtml: '',
    videoJobStatus: {},
    imageGenTurnKey: null,
    imageGenPercent: null,
    tokStatsHoverKey: null,
    runSlice: null,
    runLabel: '',
    runStatus: '',
    showModelSwitch: false,
    ...o,
  }
}

// jsdom lays nothing out, so the reply box's widths are the ones the test sets: 338 of 277 px is a four-column
// table on a 390 px phone, 626 of 626 px the same reply at 1440 px (JF-685's measurements).
const prose = { scroll: 0, client: 0 }
const keys = [['scrollWidth', 'scroll'], ['clientWidth', 'client']] as const
let saved: Array<PropertyDescriptor | undefined> = []

/** A ResizeObserver whose callback the test fires, as the window resizing would. */
let resize: { fire: () => void, observed: Element[], disconnected: number }

beforeEach(() => {
  saved = keys.map(([key]) => Object.getOwnPropertyDescriptor(HTMLElement.prototype, key))
  for (const [key, side] of keys) {
    Object.defineProperty(HTMLElement.prototype, key, {
      configurable: true,
      get(this: HTMLElement) {
        return this.classList.contains('prose-chat') ? prose[side] : 0
      },
    })
  }
  const probe = { fire: () => {}, observed: [] as Element[], disconnected: 0 }
  vi.stubGlobal('ResizeObserver', class {
    constructor(callback: (entries: Array<{ target: Element }>) => void) {
      probe.fire = () => callback(probe.observed.map(target => ({ target })))
    }

    observe(target: Element) {
      probe.observed.push(target)
    }

    unobserve() {}
    disconnect() {
      probe.disconnected++
    }
  })
  resize = probe
})

afterEach(() => {
  keys.forEach(([key], i) => {
    const before = saved[i]
    if (before) Object.defineProperty(HTMLElement.prototype, key, before)
    else Reflect.deleteProperty(HTMLElement.prototype, key)
  })
  vi.unstubAllGlobals()
})

function widths(scroll: number, client: number) {
  prose.scroll = scroll
  prose.client = client
}

const marks = (el: Element) => [el.getAttribute('tabindex'), el.getAttribute('role'), el.getAttribute('aria-label')]

describe('ChatMessage reply box wider than its column (JF-685)', () => {
  it('makes a reply that overflows its column a named region the keyboard can reach', async () => {
    widths(338, 277)
    const c = await mountSuspended(ChatMessage, { props: props(msg()) })
    const box = c.find('.prose-chat')
    expect(box.find('table').exists()).toBe(true)
    expect(marks(box.element)).toEqual(['0', 'region', LABEL])
  })

  it('adds no tab stop to a reply that fits, or overruns by a rounding pixel', async () => {
    for (const [scroll, client] of [[626, 626], [627, 626]] as const) {
      widths(scroll, client)
      const c = await mountSuspended(ChatMessage, { props: props(msg()) })
      expect(marks(c.find('.prose-chat').element), `${scroll} of ${client} px`).toEqual([null, null, null])
      c.unmount()
    }
    widths(628, 626)
    const c = await mountSuspended(ChatMessage, { props: props(msg()) })
    expect(marks(c.find('.prose-chat').element)).toEqual(['0', 'region', LABEL])
  })

  it('adds the region when the window narrows past the reply and takes it away when it widens again', async () => {
    widths(626, 626)
    const c = await mountSuspended(ChatMessage, { props: props(msg()) })
    const box = c.find('.prose-chat').element
    expect(resize.observed).toContain(box)

    widths(338, 277)
    resize.fire()
    expect(marks(box)).toEqual(['0', 'region', LABEL])

    widths(626, 626)
    resize.fire()
    expect(marks(box)).toEqual([null, null, null])
  })

  it('marks a streaming reply once a chunk widens it, though the box itself never resized', async () => {
    const streaming = msg({ content: '', _key: 'k1' } as Partial<Message>)
    const stream = (text: string) => ({ streamContent: text, streamContentHtml: renderMarkdownStreaming(text) })
    const c = await mountSuspended(ChatMessage, {
      props: props(streaming, { streaming: true, streamingMessageKey: 'k1', ...stream('') }),
    })
    expect(c.find('.prose-chat').exists()).toBe(false)

    widths(277, 277)
    await c.setProps(stream('Here is the timeline:'))
    expect(marks(c.find('.prose-chat').element)).toEqual([null, null, null])

    widths(338, 277)
    await c.setProps(stream(`Here is the timeline:\n\n${TABLE}`))
    expect(marks(c.find('.prose-chat').element)).toEqual(['0', 'region', LABEL])
  })

  it('stops watching the reply box once the message leaves the page', async () => {
    widths(338, 277)
    const c = await mountSuspended(ChatMessage, { props: props(msg()) })
    expect(resize.disconnected).toBe(0)
    c.unmount()
    expect(resize.disconnected).toBe(1)
  })
})
