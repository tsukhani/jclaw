/**
 * The axes a box scrolls on by design: `x` sideways only, `xy` up and down too, for a box with a height cap. An
 * uncapped box's height goes unchecked: a math reply that fit its width measured 148 of 142 px tall in the unpadded
 * Chat reply box, and would otherwise have become a tab stop.
 */
export type ScrollAxes = 'x' | 'xy'

/**
 * A box that scrolls has to be reachable by keyboard (WCAG 2.1.1). Only a box that overflows on one of its `axes`
 * becomes a focusable region, so one that fits adds no empty tab stop. A box over by a single rounding pixel counts as
 * fitting. Returns whether the box is now a region.
 */
export function markScrollRegion(el: HTMLElement, label: string, axes: ScrollAxes = 'x'): boolean {
  const overflows = el.scrollWidth > el.clientWidth + 1 || (axes === 'xy' && el.scrollHeight > el.clientHeight + 1)
  if (overflows) {
    el.tabIndex = 0
    el.setAttribute('role', 'region')
    el.setAttribute('aria-label', label)
  }
  else {
    el.removeAttribute('tabindex')
    el.removeAttribute('role')
    el.removeAttribute('aria-label')
  }
  return overflows
}
