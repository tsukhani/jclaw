import { onBeforeUnmount, onMounted } from 'vue'

/**
 * The control in `list` whose Move or Steer menu holds `el`. The menus are portalled out of the rail, so focus in one is
 * focus on the control that opened it: a read that takes the control away takes the menu with it, and focus would fall
 * to the page.
 */
export function menuTrigger(el: Element | null, list: ParentNode | null | undefined) {
  const id = el?.closest<HTMLElement>('[data-menu-for]')?.dataset.menuFor
  return id ? list?.querySelector<HTMLElement>(`[data-anchor="${id}"]`) ?? null : null
}

/** Focus entering and leaving the menus of `list`'s items, which fires nothing on the list itself. */
export function useQueueMenuFocus(list: () => HTMLElement | null,
  onIn: (el: HTMLElement, trigger: HTMLElement) => void, onOut: (e: FocusEvent) => void) {
  function focusIn(e: FocusEvent) {
    const el = e.target as HTMLElement
    const trigger = menuTrigger(el, list())
    if (trigger) onIn(el, trigger)
  }
  function focusOut(e: FocusEvent) {
    if (menuTrigger(e.target as HTMLElement, list())) onOut(e)
  }
  onMounted(() => {
    document.addEventListener('focusin', focusIn)
    document.addEventListener('focusout', focusOut)
  })
  onBeforeUnmount(() => {
    document.removeEventListener('focusin', focusIn)
    document.removeEventListener('focusout', focusOut)
  })
}
