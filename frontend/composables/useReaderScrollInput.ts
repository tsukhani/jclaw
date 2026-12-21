import { onUnmounted, watch, type Ref } from 'vue'

/**
 * Fired on an embedded view's frame, bubbling, each time the reader's mouse moves or wheels in the view
 * (conf/mcp-app-input-relay.js).
 */
export const POINTER_IN_FRAME_EVENT = 'jclaw:pointer-in-frame'

/**
 * Tells whether the reader is scrolling `target` themselves (JF-229). The browser fires scroll events for the page's own
 * writes and for layout changes too, and any of them can land short of a bottom that is still growing: read as the
 * reader's, one stops a follow for good. The scroller may be swapped; its listeners move with it and go on unmount.
 */
export interface ReaderScrollInput {
  /**
   * True while the reader drags the scroller, their mouse is over a view embedded in it, or the browser's find bar has the
   * page's focus, and for a moment after their wheel, touch, scroll key or focus move.
   */
  byReader: () => boolean
  /** Forgets the reader's input, for when the page puts the view somewhere on purpose. */
  forget: () => void
}

/** The keys that can scroll the page, unless a text field takes them, or for Space a button. */
const SCROLL_KEYS: ReadonlySet<string> = new Set(['PageUp', 'PageDown', 'ArrowUp', 'ArrowDown', 'Home', 'End', ' '])

export function useReaderScrollInput(target: Ref<HTMLElement | null>): ReaderScrollInput {
  const READER_INPUT_MS = 600
  let readerInputAt = Number.NEGATIVE_INFINITY
  // Held on the scroller's own box (its scrollbar, its margins) or with the middle button: a drag, which can outlast the
  // moment; held on a row, the reader may drag a selection that carries the scroller along.
  let draggingList = false
  let pointerOnRow = false
  // Find in page jumps to a match with no event the page sees. Its shortcut reaches the page first, and the find bar it
  // opens is taken to hold the page's focus (not yet seen in a live browser): until the page has it back, a scroll is the
  // reader's (JF-235).
  let findKeyAt = Number.NEGATIVE_INFINITY
  let finding = false
  // A wheel over an embedded view goes to the view's document, and the scroller sees only the scroll it chains on
  // (JF-235). The page hears nothing while the mouse is in the view, so its next move here is the mouse leaving. Measured
  // in Chromium: the view got no pointerout as the mouse left it. The page's pointerover came only when layout moved
  // something under a mouse resting where the page last saw it: on a frame arriving there, which is no sign of the
  // reader, and on what took the place of a frame carried away, which ends this.
  let frameWithPointer: Element | null = null

  function noteReaderInput() {
    readerInputAt = performance.now()
  }
  function noteReaderWheel(e: Event) {
    const wheel = e as WheelEvent
    // A sideways swipe (a wide code block), a pinch-zoom, a wheel something else took, or one down at the very bottom
    // does not move the scroller. Inside a follow's slack it still can, and that is a reader coming back.
    if (wheel.deltaY === 0 || wheel.ctrlKey || wheel.defaultPrevented) return
    const el = e.currentTarget as HTMLElement
    if (wheel.deltaY > 0 && el.scrollHeight - el.scrollTop - el.clientHeight <= 1) return
    noteReaderInput()
  }
  function noteReaderKey(e: Event) {
    const key = (e as KeyboardEvent).key
    const keyTarget = e.target as HTMLElement | null
    if (!SCROLL_KEYS.has(key) || !keyTarget) return
    if (keyTarget.isContentEditable || /^(?:INPUT|TEXTAREA|SELECT)$/.test(keyTarget.tagName)) return
    // Space presses a focused button rather than scrolling; on a link it still scrolls.
    if (key === ' ' && keyTarget.closest('button, [role="button"], summary')) return
    noteReaderInput()
  }
  function noteReaderPointer(e: Event) {
    const button = (e as MouseEvent).button ?? 0
    // A right-click opens a menu, and its release can go to the menu.
    if (button > 1) return
    if (button === 1 || e.target === e.currentTarget) {
      draggingList = true
      noteReaderInput()
    }
    else {
      pointerOnRow = true
    }
  }
  function noteReaderPointerMove(e: Event) {
    // A move with no button held is a release this page never heard.
    if ((e as PointerEvent).buttons === 0) {
      endPointer()
      return
    }
    if (pointerOnRow) noteReaderInput()
  }
  // Focus a click moved is not a scroll; focus Tab or a screen reader moved is.
  function noteReaderFocus() {
    if (!pointerOnRow && !draggingList) noteReaderInput()
  }
  function endPointer() {
    draggingList = false
    pointerOnRow = false
  }
  // The bar can jump to a match before the page's blur arrives. Where the F key types another script's letter, the
  // shortcut is taken to stay on that key (not checked in a browser); where it types a Latin one, such as Dvorak's U, the
  // shortcut follows the letter F.
  function noteFindKey(e: KeyboardEvent) {
    if (!(e.metaKey || e.ctrlKey)) return
    if (e.key.toLowerCase() !== 'f' && (e.code !== 'KeyF' || /^[a-z]$/i.test(e.key))) return
    findKeyAt = performance.now()
    noteReaderInput()
  }
  // A blur long after the shortcut is the reader going elsewhere, and one shortcut opens the bar once.
  function onWindowBlur() {
    endPointer()
    finding = performance.now() - findKeyAt <= READER_INPUT_MS
    findKeyAt = Number.NEGATIVE_INFINITY
  }
  function onWindowFocus() {
    finding = false
  }
  function notePointerInFrame(e: Event) {
    frameWithPointer = e.target as Element
  }
  function notePagePointerMove() {
    frameWithPointer = null
  }
  function notePagePointerOver(e: Event) {
    if (e.target !== frameWithPointer) frameWithPointer = null
  }
  // The find bar stays: the page moving the view does not close it.
  function forget() {
    readerInputAt = Number.NEGATIVE_INFINITY
    frameWithPointer = null
    endPointer()
  }
  function byReader(): boolean {
    const overFrame = frameWithPointer != null && target.value?.contains(frameWithPointer) === true
    return draggingList || finding || overFrame || performance.now() - readerInputAt <= READER_INPUT_MS
  }

  const passive = { passive: true }
  // Held apart from target: the template ref is already cleared when onUnmounted runs.
  let listened: HTMLElement | null = null
  function listen(el: HTMLElement) {
    listened = el
    el.addEventListener('wheel', noteReaderWheel, passive)
    // A touch scrolls only once it moves: a tap on a card is not a scroll.
    el.addEventListener('touchmove', noteReaderInput, passive)
    el.addEventListener('keydown', noteReaderKey)
    // Tab, and a screen reader moving through the rows, scroll the scroller to the focused row.
    el.addEventListener('focusin', noteReaderFocus)
    el.addEventListener('pointerdown', noteReaderPointer)
    el.addEventListener('pointermove', noteReaderPointerMove, passive)
    el.addEventListener(POINTER_IN_FRAME_EVENT, notePointerInFrame)
  }
  function unlisten() {
    if (!listened) return
    listened.removeEventListener('wheel', noteReaderWheel)
    listened.removeEventListener('touchmove', noteReaderInput)
    listened.removeEventListener('keydown', noteReaderKey)
    listened.removeEventListener('focusin', noteReaderFocus)
    listened.removeEventListener('pointerdown', noteReaderPointer)
    listened.removeEventListener('pointermove', noteReaderPointerMove)
    listened.removeEventListener(POINTER_IN_FRAME_EVENT, notePointerInFrame)
    listened = null
  }
  // A drag can end anywhere on the page (captured, so a row that stops the event cannot hide it), at a context menu, or
  // with the window losing focus mid-drag.
  window.addEventListener('pointerup', endPointer, true)
  window.addEventListener('pointercancel', endPointer, true)
  window.addEventListener('contextmenu', endPointer, true)
  window.addEventListener('blur', onWindowBlur)
  window.addEventListener('focus', onWindowFocus)
  // Captured, so a field that stops the event cannot hide it.
  window.addEventListener('keydown', noteFindKey, true)
  window.addEventListener('pointermove', notePagePointerMove, { capture: true, passive: true })
  window.addEventListener('pointerover', notePagePointerOver, { capture: true, passive: true })

  // Input on a scroller no longer shown says nothing about the one that replaced it.
  watch(target, (el) => {
    unlisten()
    forget()
    if (el instanceof HTMLElement) listen(el)
  }, { immediate: true })

  onUnmounted(() => {
    unlisten()
    window.removeEventListener('pointerup', endPointer, true)
    window.removeEventListener('pointercancel', endPointer, true)
    window.removeEventListener('contextmenu', endPointer, true)
    window.removeEventListener('blur', onWindowBlur)
    window.removeEventListener('focus', onWindowFocus)
    window.removeEventListener('keydown', noteFindKey, true)
    window.removeEventListener('pointermove', notePagePointerMove, true)
    window.removeEventListener('pointerover', notePagePointerOver, true)
  })

  return { byReader, forget }
}
