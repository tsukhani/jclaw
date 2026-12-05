import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import { defineComponent, h, nextTick, ref } from 'vue'
import McpAppFrame from '~/components/chat/McpAppFrame.vue'
import { useChatScroll, type UseChatScroll } from '~/composables/useChatScroll'
import type { McpAppCall } from '~/types/api'

// A wheel over an MCP Apps view goes to the view's own document; the chat sees only its list scroll, chained from the
// frame. The view's page posts each move and wheel of the reader's mouse (McpAppPage.INPUT_RELAY), and these tests drive
// that relay as the chat page holds the frame: inside the list whose follow it must stop.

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
      return () => h('div', { ref: api.messagesEl }, [h('div', [h(McpAppFrame, { call: CALL })])])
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
  return { api, box, iframe, view, fromView, scrollUpThenFollow }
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
})
