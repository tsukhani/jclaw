import { onTestFinished } from 'vitest'

/**
 * Makes jsdom take focus from a control as Chromium does when its row is moved or removed: measured in Chromium
 * (JF-1293), `focusout` fires first, with the control still on the page and focus already on the body. jsdom only takes
 * the focus, so code that waits for a focused control to leave the page passes in it and does nothing in a browser.
 * Lasts until the test finishes.
 */
export function focusoutAsChromium() {
  const { insertBefore, removeChild } = Node.prototype
  function letGo(node: Node) {
    const el = document.activeElement
    if (el instanceof HTMLElement && el !== document.body && node.isConnected && node.contains(el)) el.blur()
  }
  Node.prototype.insertBefore = function <T extends Node>(this: Node, node: T, before: Node | null) {
    letGo(node)
    return insertBefore.call(this, node, before) as T
  }
  Node.prototype.removeChild = function <T extends Node>(this: Node, node: T) {
    letGo(node)
    return removeChild.call(this, node) as T
  }
  onTestFinished(() => {
    Object.assign(Node.prototype, { insertBefore, removeChild })
  })
}
