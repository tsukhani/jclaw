import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import { defineComponent, h, nextTick, ref } from 'vue'
import McpAppFrame from '~/components/chat/McpAppFrame.vue'
import { useChatScroll, type UseChatScroll } from '~/composables/useChatScroll'
import type { McpAppCall } from '~/types/api'

// A wheel over an MCP Apps view goes to the view's own document; the chat sees only its list scroll, chained from the
// frame. The view's page posts each move and wheel of the reader's mouse (conf/mcp-app-input-relay.js, which
// McpAppPage puts in every view page), and these tests drive that relay as the chat page holds the frame: inside the
// list whose follow it must stop.

const RELAY = readFileSync(join(import.meta.dirname, '..', '..', 'conf', 'mcp-app-input-relay.js'), 'utf8')

/**
 * Runs the relay as the view's page would, in `view`. Its posts reach the chat as the browser delivers them across the
 * frame boundary: a message from the view's window. Returns each post and each listener it added, with its options.
 */
function runRelay(view: Window) {
  const posts: unknown[][] = []
  const listeners: unknown[][] = []
  const parent = {
    postMessage(data: unknown, targetOrigin: string) {
      posts.push([data, targetOrigin])
      window.dispatchEvent(new MessageEvent('message', { data, source: view }))
    },
  }
  const addEventListener = (type: string, fn: EventListener, options: AddEventListenerOptions) => {
    listeners.push([type, options])
    view.addEventListener(type, fn, options)
  }
  new Function('parent', 'addEventListener', RELAY)(parent, addEventListener)
  return { posts, listeners }
}

const pointerMove = (pointerType: string) => new PointerEvent('pointermove', { pointerType, bubbles: true })

/** An element in the view's document, where the reader's input lands; the test DOM loads no page into the frame. */
function inView(view: Window): HTMLElement {
  const doc = view.document
  if (!doc.body) (doc.documentElement ?? doc.appendChild(doc.createElement('html'))).appendChild(doc.createElement('body'))
  return doc.body!
}

const CALL: McpAppCall = {
  server: 'serpapi',
  tool: 'search_table',
  resourceUri: 'ui://prefab/tool/583d325b0e9c/renderer.html',
  arguments: {},
  result: { content: [{ type: 'text', text: '3 results' }], isError: false },
}

let rafQueue: FrameRequestCallback[] = []
let wrapper: VueWrapper | null = null

function flushRaf() {
  const pending = rafQueue
  rafQueue = []
  for (const cb of pending) cb(0)
}

beforeEach(() => {
  rafQueue = []
  vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => rafQueue.push(cb))
  vi.stubGlobal('cancelAnimationFrame', vi.fn())
  vi.stubGlobal('ResizeObserver', class {
    observe() {}
    unobserve() {}
    disconnect() {}
  })
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  vi.unstubAllGlobals()
})

/** The chat's list during a reply, holding one view; the browser clamps scrollTop as it would. */
async function replyWithView() {
  const streaming = ref(true)
  let api!: UseChatScroll
  wrapper = mount(defineComponent({
    setup() {
      api = useChatScroll(streaming, ref(''))
      return () => h('div', { ref: api.messagesEl }, [h('div', [h('p', { class: 'row' }, 'a row'), h(McpAppFrame, { call: CALL })])])
    },
  }), { attachTo: document.body })
  await nextTick()
  const list = api.messagesEl.value!
  const box = { top: 800, height: 1000, client: 200 }
  Object.defineProperty(list, 'scrollTop', {
    configurable: true,
    get: () => box.top,
    set: (v: number) => { box.top = Math.max(0, Math.min(v, box.height - box.client)) },
  })
  Object.defineProperty(list, 'scrollHeight', { configurable: true, get: () => box.height })
  Object.defineProperty(list, 'clientHeight', { configurable: true, get: () => box.client })
  list.dispatchEvent(new Event('scroll'))
  const iframe = () => wrapper!.find('iframe').element as HTMLIFrameElement
  const view = iframe().contentWindow!
  const fromView = (data: unknown, source: unknown = view) =>
    window.dispatchEvent(new MessageEvent('message', { data, source: source as Window }))
  /** The list scrolls up 100 px, the reply's rows grow, and its next frame follows unless the reader scrolled. */
  const scrollUpThenFollow = () => {
    box.top -= 100
    list.dispatchEvent(new Event('scroll'))
    box.height += 100
    api.followToBottom()
    flushRaf()
  }
  const row = list.querySelector('.row') as HTMLElement
  return { api, box, list, row, iframe, view, fromView, scrollUpThenFollow }
}

const POINTER = { jclaw: 'pointer' }

describe('the mouse over an app view during a reply', () => {
  it('leaves the reader where a wheel over the view took the list, and shows Jump to latest', async () => {
    const { api, box, fromView, scrollUpThenFollow } = await replyWithView()
    fromView(POINTER)
    scrollUpThenFollow()
    expect(box.top).toBe(700)
    expect(api.scrolledAway.value).toBe(true)
  })

  it('takes the scroll for the reader\'s however long the mouse rested in the view after it moved there', async () => {
    const now = vi.spyOn(performance, 'now')
    try {
      const { api, box, fromView, scrollUpThenFollow } = await replyWithView()
      now.mockReturnValue(10_000)
      fromView(POINTER)
      now.mockReturnValue(70_000)
      scrollUpThenFollow()
      expect(box.top).toBe(700)
      expect(api.scrolledAway.value).toBe(true)
    }
    finally {
      now.mockRestore()
    }
  })

  it('pulls the list back when no move or wheel came from the view, as a full page load\'s layout settling does', async () => {
    const { api, box, scrollUpThenFollow } = await replyWithView()
    scrollUpThenFollow()
    expect(box.top).toBe(900)
    expect(api.scrolledAway.value).toBe(false)
  })

  it('pulls the list back once the mouse moves on the page outside the view', async () => {
    const { api, box, fromView, scrollUpThenFollow } = await replyWithView()
    fromView(POINTER)
    document.body.dispatchEvent(new Event('pointermove', { bubbles: true }))
    scrollUpThenFollow()
    expect(box.top).toBe(900)
    expect(api.scrolledAway.value).toBe(false)
  })

  it('does not count a message from another window, or one shaped otherwise', async () => {
    const other = document.body.appendChild(document.createElement('iframe'))
    try {
      for (const [label, data, source] of [
        ['from the page itself', POINTER, window],
        ['from another frame', POINTER, other.contentWindow],
        ['another kind', { jclaw: 'wheel', deltaY: -100, ctrlKey: false }, undefined],
        ['a JSON-RPC notification', { jsonrpc: '2.0', method: 'ui/notifications/size-changed', params: { height: 80 } }, undefined],
        ['not an object', 'pointer', undefined],
      ] as const) {
        const { api, box, view, fromView, scrollUpThenFollow } = await replyWithView()
        fromView(data, source ?? view)
        scrollUpThenFollow()
        expect(box.top, label).toBe(900)
        expect(api.scrolledAway.value, label).toBe(false)
        wrapper!.unmount()
        wrapper = null
      }
    }
    finally {
      other.remove()
    }
  })

  it('pulls the list back once the view the mouse was in is dropped as unavailable, and ignores what it sends after', async () => {
    for (const order of ['before', 'after'] as const) {
      const { api, box, iframe, view, fromView, scrollUpThenFollow } = await replyWithView()
      if (order === 'before') fromView(POINTER)
      iframe().dispatchEvent(new Event('load'))
      iframe().dispatchEvent(new Event('load'))
      await nextTick()
      expect(wrapper!.find('iframe').exists(), order).toBe(false)
      if (order === 'after') fromView(POINTER, view)
      scrollUpThenFollow()
      expect(box.top, order).toBe(900)
      expect(api.scrolledAway.value, order).toBe(false)
      wrapper!.unmount()
      wrapper = null
    }
  })

  it('pulls the list back once the page puts the reader at the bottom on purpose, though the mouse still rests in the view', async () => {
    const { api, box, list, fromView, scrollUpThenFollow } = await replyWithView()
    fromView(POINTER)
    // The reader sends a question without moving the mouse out of the view.
    api.scrollToBottom()
    flushRaf()
    list.dispatchEvent(new Event('scroll'))
    scrollUpThenFollow()
    expect(box.top).toBe(900)
    expect(api.scrolledAway.value).toBe(false)
  })

  it('takes the scroll for the reader\'s again once the view posts after the page put the reader at the bottom', async () => {
    const { api, box, list, fromView, scrollUpThenFollow } = await replyWithView()
    fromView(POINTER)
    api.scrollToBottom()
    flushRaf()
    list.dispatchEvent(new Event('scroll'))
    fromView(POINTER)
    scrollUpThenFollow()
    expect(box.top).toBe(700)
    expect(api.scrolledAway.value).toBe(true)
  })

  it('pulls the list back once the page sees the pointer over something else, as when the follow carries the view away', async () => {
    const { api, box, row, fromView, scrollUpThenFollow } = await replyWithView()
    fromView(POINTER)
    row.dispatchEvent(new PointerEvent('pointerover', { bubbles: true }))
    scrollUpThenFollow()
    expect(box.top).toBe(900)
    expect(api.scrolledAway.value).toBe(false)
  })

  it('still takes the scroll for the reader\'s when the page sees the pointer over the view itself', async () => {
    const { api, box, iframe, fromView, scrollUpThenFollow } = await replyWithView()
    fromView(POINTER)
    iframe().dispatchEvent(new PointerEvent('pointerover', { bubbles: true }))
    scrollUpThenFollow()
    expect(box.top).toBe(700)
    expect(api.scrolledAway.value).toBe(true)
  })
})

describe('the relay in a view\'s page', () => {
  it('posts once for each move of a mouse and each wheel, and nothing for a touch or a pen', async () => {
    const { view } = await replyWithView()
    const { posts } = runRelay(view)
    const body = inView(view)
    body.dispatchEvent(pointerMove('touch'))
    body.dispatchEvent(pointerMove('pen'))
    expect(posts).toEqual([])
    body.dispatchEvent(pointerMove('mouse'))
    expect(posts).toEqual([[POINTER, '*']])
    body.dispatchEvent(new WheelEvent('wheel', { deltaY: -100, bubbles: true }))
    expect(posts).toEqual([[POINTER, '*'], [POINTER, '*']])
  })

  it('listens captured, so nothing in the view can stop an event first, and passive, so no wheel waits on the view', async () => {
    const { view } = await replyWithView()
    const { posts, listeners } = runRelay(view)
    expect(listeners).toEqual([
      ['pointermove', { capture: true, passive: true }],
      ['wheel', { capture: true, passive: true }],
    ])
    view.document.addEventListener('pointermove', e => e.stopPropagation(), true)
    view.document.addEventListener('wheel', e => e.stopPropagation(), true)
    inView(view).dispatchEvent(pointerMove('mouse'))
    inView(view).dispatchEvent(new WheelEvent('wheel', { deltaY: -100, bubbles: true }))
    expect(posts).toEqual([[POINTER, '*'], [POINTER, '*']])
  })

  it('keeps the reader where the list went after the view\'s page relays the mouse\'s move or wheel, and not a touch or pen', async () => {
    for (const [label, event, kept] of [
      ['a mouse move', () => pointerMove('mouse'), true],
      ['a wheel', () => new WheelEvent('wheel', { deltaY: -100, bubbles: true }), true],
      ['a touch move', () => pointerMove('touch'), false],
      ['a pen move', () => pointerMove('pen'), false],
    ] as const) {
      const { api, box, view, scrollUpThenFollow } = await replyWithView()
      runRelay(view)
      inView(view).dispatchEvent(event())
      scrollUpThenFollow()
      expect(box.top, label).toBe(kept ? 700 : 900)
      expect(api.scrolledAway.value, label).toBe(kept)
      wrapper!.unmount()
      wrapper = null
    }
  })
})
