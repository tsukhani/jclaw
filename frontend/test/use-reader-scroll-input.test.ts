import { afterEach, describe, expect, it, vi } from 'vitest'
import { mount } from '@vue/test-utils'
import { defineComponent, h, nextTick, ref, type Ref } from 'vue'
import { useReaderScrollInput } from '~/composables/useReaderScrollInput'

interface Listener { type: string, capture: boolean, handler: unknown }

/**
 * The listeners `target` is given and told to drop from now on, in type order. The three parts are what the DOM matches
 * a removal on: one that differs in any of them leaves the listener in place.
 */
function watchListeners(target: EventTarget) {
  const add = vi.spyOn(target, 'addEventListener')
  const remove = vi.spyOn(target, 'removeEventListener')
  const read = (calls: unknown[][]): Listener[] => calls.map(([type, handler, options]) => ({
    type: type as string,
    capture: typeof options === 'object' && options ? (options as AddEventListenerOptions).capture === true : options === true,
    handler,
  })).sort((a, b) => a.type.localeCompare(b.type))
  return { added: () => read(add.mock.calls), removed: () => read(remove.mock.calls) }
}

const withoutHandlers = (listeners: Listener[]) => listeners.map(({ type, capture }) => [type, capture])

const WINDOW_LISTENERS = [
  ['blur', false],
  ['contextmenu', true],
  ['focus', false],
  ['keydown', true],
  ['pointercancel', true],
  ['pointermove', true],
  ['pointerover', true],
  ['pointerup', true],
]

const SCROLLER_LISTENERS = [
  ['focusin', false],
  ['jclaw:pointer-in-frame', false],
  ['keydown', false],
  ['pointerdown', false],
  ['pointermove', false],
  ['touchmove', false],
  ['wheel', false],
]

function mountReader(scroller: Ref<HTMLElement | null>, ownsScroller: boolean) {
  return mount(defineComponent({
    setup() {
      useReaderScrollInput(scroller)
      // Nested: test-utils adds and removes listeners of its own on a component's root element.
      return () => h('section', ownsScroller ? [h('div', { ref: scroller })] : [])
    },
  }))
}

/** Mounts the helper as the chat page does, on an element of its own template, and waits for it to listen there. */
async function mountOnOwnScroller() {
  const scroller = ref<HTMLElement | null>(null)
  const wrapper = mountReader(scroller, true)
  const listeners = watchListeners(scroller.value!)
  await nextTick()
  return { wrapper, listeners }
}

describe('useReaderScrollInput when its component unmounts', () => {
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('removes every listener it added to the window, each with the handler it added', async () => {
    const listeners = watchListeners(window)
    const { wrapper } = await mountOnOwnScroller()
    expect(withoutHandlers(listeners.added())).toEqual(WINDOW_LISTENERS)
    expect(listeners.removed()).toEqual([])
    wrapper.unmount()
    expect(listeners.removed()).toEqual(listeners.added())
  })

  it('removes every listener it added to a scroller that outlives the component, each with the handler it added', () => {
    const el = document.createElement('div')
    const listeners = watchListeners(el)
    const wrapper = mountReader(ref(el), false)
    expect(withoutHandlers(listeners.added())).toEqual(SCROLLER_LISTENERS)
    expect(listeners.removed()).toEqual([])
    wrapper.unmount()
    expect(listeners.removed()).toEqual(listeners.added())
  })

  it('listens on a scroller in the component\'s own template', async () => {
    const { listeners } = await mountOnOwnScroller()
    expect(withoutHandlers(listeners.added())).toEqual(SCROLLER_LISTENERS)
  })

  // JF-1294: Vue has already cleared the template ref when onUnmounted runs, so the helper finds no scroller to drop
  // its listeners from.
  it.fails('removes every listener it added to a scroller in the component\'s own template', async () => {
    const { wrapper, listeners } = await mountOnOwnScroller()
    wrapper.unmount()
    await nextTick()
    expect(listeners.removed()).toEqual(listeners.added())
  })
})
