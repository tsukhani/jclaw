const TAB_STOPS = 'a[href], button:not([disabled]), input:not([disabled]):not([type="hidden"]), select:not([disabled]), '
  + 'textarea:not([disabled]), [tabindex]'

/** The first control after `from` that Tab reaches, a menu's own items aside; null when none follows it. */
export function nextTabStop(from: HTMLElement): HTMLElement | null {
  for (const el of document.querySelectorAll<HTMLElement>(TAB_STOPS)) {
    // compareDocumentPosition answers with a bitmask, so & tests its FOLLOWING bit: && would take any position as after.
    if (el.tabIndex < 0 || (from.compareDocumentPosition(el) & Node.DOCUMENT_POSITION_FOLLOWING) === 0) continue
    if (el.closest('[data-menu-for]') || (typeof el.checkVisibility === 'function' && !el.checkVisibility())) continue
    return el
  }
  return null
}

/**
 * A queue item's menu is portalled to the end of the page and, being non-modal, lets Tab through, so the browser's Tab
 * would leave the rail for the page's start (WCAG 2.4.3). Tab goes on past the trigger instead, Shift+Tab back to it,
 * as from the trigger with the menu closed. Bind `onMenuKeydown` as the content's capturing keydown, `onInteractOutside`
 * as its interact-outside and `onCloseAutoFocus` as its close-auto-focus.
 */
export function useMenuTabOrder(trigger: () => HTMLElement | null | undefined, close: () => void) {
  let tabTo: HTMLElement | null = null
  let letGo = false
  function onInteractOutside() {
    letGo = true
  }
  function onMenuKeydown(e: KeyboardEvent) {
    const from = trigger()
    if (e.key !== 'Tab' || !from) return
    e.preventDefault()
    tabTo = e.shiftKey ? from : nextTabStop(from) ?? from
    close()
  }
  function onCloseAutoFocus(e: Event) {
    const active = document.activeElement
    const elsewhere = active !== document.body && !(e.target as Element).contains(active)
    // reka focuses the trigger a task later, and a read in between that takes the row away would find focus on nothing.
    const to = tabTo ?? (letGo || elsewhere ? null : trigger())
    if (to) {
      e.preventDefault()
      to.focus()
    }
    tabTo = null
    letGo = false
  }
  return { onMenuKeydown, onInteractOutside, onCloseAutoFocus }
}
