import { describe, it, expect } from 'vitest'
import { mount } from '@vue/test-utils'
import { defineComponent, nextTick, ref } from 'vue'
import { useScrollRegion } from '~/composables/useScrollRegion'
import { markScrollRegion } from '~/utils/scroll-region'

function box(widths: { scroll: number, client: number }, heights = { scroll: 0, client: 0 }) {
  const el = document.createElement('div')
  Object.defineProperty(el, 'scrollWidth', { configurable: true, get: () => widths.scroll })
  Object.defineProperty(el, 'clientWidth', { configurable: true, get: () => widths.client })
  Object.defineProperty(el, 'scrollHeight', { configurable: true, get: () => heights.scroll })
  Object.defineProperty(el, 'clientHeight', { configurable: true, get: () => heights.client })
  return el
}

const marks = (el: HTMLElement) => [el.getAttribute('tabindex'), el.getAttribute('role'), el.getAttribute('aria-label')]

describe('markScrollRegion', () => {
  it('makes a box that overflows a named region the keyboard can reach', () => {
    const el = box({ scroll: 560, client: 326 })
    markScrollRegion(el, 'Wide figure, scrolls sideways')
    expect(marks(el)).toEqual(['0', 'region', 'Wide figure, scrolls sideways'])
  })

  it('leaves out of the tab order a box that fits, and one a rounding pixel over', () => {
    for (const scroll of [326, 327]) {
      const el = box({ scroll, client: 326 })
      markScrollRegion(el, 'Wide table, scrolls sideways')
      expect(marks(el), `scrollWidth ${scroll}`).toEqual([null, null, null])
    }
    const el = box({ scroll: 328, client: 326 })
    markScrollRegion(el, 'Wide table, scrolls sideways')
    expect(marks(el)).toEqual(['0', 'region', 'Wide table, scrolls sideways'])
  })

  it('makes a capped box taller than its cap a named region, leaving out one a rounding pixel over', () => {
    for (const scroll of [319, 320]) {
      const el = box({ scroll: 275, client: 275 }, { scroll, client: 319 })
      markScrollRegion(el, 'Reasoning, scrolls up and down', 'xy')
      expect(marks(el), `scrollHeight ${scroll}`).toEqual([null, null, null])
    }
    for (const scroll of [321, 2031]) {
      const el = box({ scroll: 275, client: 275 }, { scroll, client: 319 })
      markScrollRegion(el, 'Reasoning, scrolls up and down', 'xy')
      expect(marks(el), `scrollHeight ${scroll}`).toEqual(['0', 'region', 'Reasoning, scrolls up and down'])
    }
  })

  it('makes a capped box wider than its column a named region too', () => {
    const el = box({ scroll: 416, client: 275 }, { scroll: 180, client: 180 })
    markScrollRegion(el, 'Reasoning, scrolls up and down', 'xy')
    expect(marks(el)).toEqual(['0', 'region', 'Reasoning, scrolls up and down'])
  })

  it('leaves out of the tab order a sideways box that fits its width but overruns its height, as a math reply does', () => {
    const el = box({ scroll: 277, client: 277 }, { scroll: 148, client: 142 })
    markScrollRegion(el, 'Reply content, scrolls sideways')
    expect(marks(el)).toEqual([null, null, null])
  })

  it('takes the region away once a capped box grows tall enough to hold its content', () => {
    const heights = { scroll: 2031, client: 319 }
    const el = box({ scroll: 275, client: 275 }, heights)
    markScrollRegion(el, 'Reasoning, scrolls up and down', 'xy')
    heights.client = 2031
    markScrollRegion(el, 'Reasoning, scrolls up and down', 'xy')
    expect(marks(el)).toEqual([null, null, null])
  })

  it('takes the region away once the column grows to fit it', () => {
    const widths = { scroll: 1624, client: 672 }
    const el = box(widths)
    markScrollRegion(el, 'Wide figure, scrolls sideways')
    widths.client = 1624
    markScrollRegion(el, 'Wide figure, scrolls sideways')
    expect(marks(el)).toEqual([null, null, null])
  })
})

describe('useScrollRegion', () => {
  const ScrollBox = defineComponent({
    props: { shown: Boolean },
    setup() {
      const box = ref<HTMLElement | null>(null)
      useScrollRegion(box, 'Context size by file, scrolls sideways')
      return { box }
    },
    template: '<div><div v-if="shown" ref="box" data-scroll="560" data-client="326"><table /></div></div>',
  })

  function stubWidths() {
    const keys = [['scrollWidth', 'scroll'], ['clientWidth', 'client']] as const
    const saved = keys.map(([key]) => Object.getOwnPropertyDescriptor(HTMLElement.prototype, key))
    for (const [key, attr] of keys) {
      Object.defineProperty(HTMLElement.prototype, key, {
        configurable: true,
        get(this: HTMLElement) {
          return Number(this.dataset[attr] ?? 0)
        },
      })
    }
    return () => keys.forEach(([key], i) => {
      const before = saved[i]
      if (before) Object.defineProperty(HTMLElement.prototype, key, before)
      else Reflect.deleteProperty(HTMLElement.prototype, key)
    })
  }

  it('reports whether the box is a region, as it comes, overflows and goes', async () => {
    const restore = stubWidths()
    try {
      let isRegion!: Readonly<{ value: boolean }>
      const Reporter = defineComponent({
        props: { shown: Boolean, scroll: { type: Number, default: 560 } },
        setup() {
          const box = ref<HTMLElement | null>(null)
          isRegion = useScrollRegion(box, 'Context size by file, scrolls sideways')
          return { box }
        },
        template: '<div><div v-if="shown" ref="box" :data-scroll="scroll" data-client="326"><table /></div></div>',
      })
      const c = mount(Reporter, { props: { shown: false } })
      await nextTick()
      expect(isRegion.value).toBe(false)

      await c.setProps({ shown: true })
      await nextTick()
      expect(isRegion.value).toBe(true)

      await c.setProps({ shown: false })
      await nextTick()
      expect(isRegion.value).toBe(false)

      await c.setProps({ shown: true, scroll: 326 })
      await nextTick()
      expect(isRegion.value).toBe(false)
      c.unmount()
    }
    finally {
      restore()
    }
  })

  it('marks a box that only appears after the page has mounted, as a card loaded later does', async () => {
    const restore = stubWidths()
    try {
      const c = mount(ScrollBox, { props: { shown: false } })
      await c.setProps({ shown: true })
      await nextTick()
      expect(marks(c.find('[data-scroll]').element as HTMLElement)).toEqual(['0', 'region', 'Context size by file, scrolls sideways'])
      c.unmount()
    }
    finally {
      restore()
    }
  })
})
