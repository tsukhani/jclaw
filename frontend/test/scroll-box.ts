import { vi } from 'vitest'

export interface BoxSize { scrollWidth: number, clientWidth: number, scrollHeight: number, clientHeight: number }

const KEYS = ['scrollWidth', 'clientWidth', 'scrollHeight', 'clientHeight'] as const

/**
 * jsdom lays nothing out, so a scroll box reports the sizes `sizeOf` gives it, and every other element 0. The stubbed
 * ResizeObservers run their callbacks when the test calls `resize.fire()`, as the window resizing would.
 */
export function stubScrollBoxes(sizeOf: (el: HTMLElement) => Partial<BoxSize> | undefined) {
  const saved = KEYS.map(key => Object.getOwnPropertyDescriptor(HTMLElement.prototype, key))
  for (const key of KEYS) {
    Object.defineProperty(HTMLElement.prototype, key, {
      configurable: true,
      get(this: HTMLElement) {
        return sizeOf(this)?.[key] ?? 0
      },
    })
  }
  const callbacks: Array<(entries: Array<{ target: Element }>) => void> = []
  const resize = {
    fire: () => callbacks.forEach(callback => callback(resize.observed.map(target => ({ target })))),
    observed: [] as Element[],
    disconnected: 0,
  }
  vi.stubGlobal('ResizeObserver', class {
    constructor(callback: (entries: Array<{ target: Element }>) => void) {
      callbacks.push(callback)
    }

    observe(target: Element) {
      resize.observed.push(target)
    }

    unobserve() {}
    disconnect() {
      resize.disconnected++
    }
  })
  return {
    resize,
    restore() {
      KEYS.forEach((key, i) => {
        const before = saved[i]
        if (before) Object.defineProperty(HTMLElement.prototype, key, before)
        else Reflect.deleteProperty(HTMLElement.prototype, key)
      })
      vi.unstubAllGlobals()
    },
  }
}

export const regionMarks = (el: Element) => [el.getAttribute('tabindex'), el.getAttribute('role'), el.getAttribute('aria-label')]

/** The TeX a KaTeX box renders, from the annotation its MathML carries. */
export const katexTex = (el: Element) => el.querySelector('annotation')?.textContent ?? ''

/** Each display equation in `root`, by its TeX, with the marks it carries; inline math has no display box. */
export const equationMarks = (root: Element) => [...root.querySelectorAll('.katex-display')].map(el => [katexTex(el), regionMarks(el)])
