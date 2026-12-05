/**
 * v-equation-regions: a display equation wider than its v-html container scrolls sideways inside KaTeX's
 * `.katex-display` (tailwind.css), so each one that overflows becomes a named region the keyboard can reach
 * (WCAG 2.1.1), rechecked after every render, as the container resizes and as fonts finish loading.
 */
import type { Directive } from 'vue'
import { markScrollRegion } from '~/utils/scroll-region'

const LABEL = 'Equation, scrolls sideways'

interface Watch { observer: ResizeObserver | null, fonts: FontFaceSet | null, recheck: () => void }

const watches = new WeakMap<HTMLElement, Watch>()

function markEquations(root: HTMLElement) {
  const boxes = root.querySelectorAll<HTMLElement>('.katex-display')
  for (const box of boxes) markScrollRegion(box, LABEL)
  // Most replies hold no display math, and a long transcript would otherwise carry one more observer per message.
  if (boxes.length === 0 || watches.has(root)) return
  const recheck = () => markEquations(root)
  const observer = typeof ResizeObserver === 'undefined' ? null : new ResizeObserver(recheck)
  observer?.observe(root)
  // KaTeX's fonts load only once an equation is laid out, so its first measurement can come before them: on a fresh
  // load in Chromium a reply's equation measured 277 of 277 px, then 291 of 277 px once they arrived, with no resize.
  const fonts = 'fonts' in document ? document.fonts : null
  fonts?.addEventListener('loadingdone', recheck)
  watches.set(root, { observer, fonts, recheck })
}

/** A streamed chunk can add an equation without resizing the container, so `updated` rechecks too. */
export const vEquationRegions: Directive<HTMLElement, void> = {
  mounted: markEquations,
  updated: markEquations,
  beforeUnmount(root) {
    const watch = watches.get(root)
    if (!watch) return
    watch.observer?.disconnect()
    watch.fonts?.removeEventListener('loadingdone', watch.recheck)
    watches.delete(root)
  },
}
