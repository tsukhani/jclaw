import type { Ref } from 'vue'
import { useEventListener } from '@vueuse/core'
import { SCROLL_KEYS } from '~/composables/useReaderScrollInput'

// A running count of input that can scroll the page: a scroll with none since a trigger's focus is that focus's own.
let inputs = 0
let focused: { el: EventTarget | null, inputs: number } = { el: null, inputs: -1 }
let tracking = false
function track() {
  if (tracking) return
  tracking = true
  const count = () => {
    inputs += 1
  }
  for (const type of ['pointerdown', 'touchstart', 'wheel']) {
    window.addEventListener(type, count, { capture: true, passive: true })
  }
  window.addEventListener('keydown', (e) => {
    if (SCROLL_KEYS.has(e.key)) count()
  }, { capture: true, passive: true })
  window.addEventListener('focus', (e) => {
    focused = { el: e.target, inputs }
  }, true)
}

function inView(el: Element, scroller: Node) {
  const box = scroller instanceof Element ? scroller.getBoundingClientRect() : new DOMRect(0, 0, window.innerWidth, window.innerHeight)
  const r = el.getBoundingClientRect()
  return r.top >= box.top && r.bottom <= box.bottom && r.left >= box.left && r.right <= box.right
}

/**
 * Keeps a tooltip open through the scroll its trigger's keyboard focus causes: reka closes a tip on any scroll of an
 * element holding its trigger, which would close the tip a Tab's own scroll-into-view opens. Any other scroll still
 * closes it: one after a wheel, touch, pointer press or scroll key, or one that leaves the trigger outside the scrolled
 * element's box.
 *
 * Call it in setup, before the tooltip's content can mount, so its scroll listener runs ahead of reka's; drop each
 * `update:open` that `heldOpen` returns true for.
 */
export function useTipThroughFocusScroll(trigger: () => Element | null | undefined, open: Ref<boolean>) {
  track()
  let keep = false
  useEventListener(window, 'scroll', (e: Event) => {
    const el = trigger()
    const scroller = e.target
    if (!open.value || !el || !(scroller instanceof Node) || !scroller.contains(el)) return
    keep = focused.el === el && focused.inputs === inputs && document.activeElement === el
      && el.matches(':focus-visible') && inView(el, scroller)
  }, { capture: true, passive: true })
  // Captured on document, so it runs once every window listener, reka's close among them, has had this scroll.
  useEventListener(document, 'scroll', () => {
    keep = false
  }, { capture: true, passive: true })
  return {
    heldOpen: (next: boolean): boolean => !next && keep,
  }
}
