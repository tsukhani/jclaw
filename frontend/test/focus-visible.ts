import { vi } from 'vitest'

/**
 * jsdom matches :focus-visible on any focus. Chromium 159, measured, matches it on a focus a script gives after a key
 * press, an Alt, Ctrl or Meta chord aside, and not after a mouse press on a control focus was not already on. This
 * stands in for that, counting every pointer press as one, until the returned function puts jsdom's back.
 */
export function stubFocusVisible(): () => void {
  let keyboard = true
  const onKey = (e: KeyboardEvent) => {
    if (!e.altKey && !e.ctrlKey && !e.metaKey) keyboard = true
  }
  const onPointer = () => {
    keyboard = false
  }
  document.addEventListener('keydown', onKey, true)
  document.addEventListener('pointerdown', onPointer, true)
  const matches = Element.prototype.matches
  const spy = vi.spyOn(Element.prototype, 'matches').mockImplementation(function (this: Element, selector: string) {
    return selector === ':focus-visible' ? keyboard && matches.call(this, ':focus') : matches.call(this, selector)
  })
  return () => {
    document.removeEventListener('keydown', onKey, true)
    document.removeEventListener('pointerdown', onPointer, true)
    spy.mockRestore()
  }
}

/**
 * A mouse click on `el` as Chromium runs it: a pointerdown no listener cancels goes on to a mousedown, which focuses the
 * control pressed or, pressed outside any, leaves none focused; a cancelled one goes on to no mouse event but the click.
 */
export function clickWithPointer(el: Element) {
  const pointer = { bubbles: true, cancelable: true, pointerType: 'mouse', button: 0 }
  const mouse = el.dispatchEvent(new PointerEvent('pointerdown', pointer))
  if (mouse && el.dispatchEvent(new MouseEvent('mousedown', pointer))) {
    const control = el.closest<HTMLElement>('button, a[href], input, select, textarea, [tabindex]')
    if (control) control.focus()
    else (document.activeElement as HTMLElement | null)?.blur()
  }
  el.dispatchEvent(new PointerEvent('pointerup', pointer))
  if (mouse) el.dispatchEvent(new MouseEvent('mouseup', pointer))
  el.dispatchEvent(new MouseEvent('click', { ...pointer, detail: 1 }))
}
