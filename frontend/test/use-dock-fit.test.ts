import { describe, it, expect, afterEach } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { defineComponent, h, nextTick, ref } from 'vue'
import { useDockFit } from '~/composables/useDockFit'

// happy-dom lays nothing out, so each part of the chat column reports the height a browser measured for it (D21's
// tables: a 56 px top bar and 47 px chat header at 844 × 390, an 87 px top bar and 91 px header at 390 × 844).
function part(height: number): HTMLElement {
  const el = document.createElement('div')
  Object.defineProperty(el, 'offsetHeight', { configurable: true, get: () => (el.style.display === 'none' ? 0 : height) })
  return el
}

const mounted: Array<{ unmount: () => void }> = []
afterEach(() => {
  while (mounted.length) mounted.pop()!.unmount()
  document.body.replaceChildren()
})

async function column(o: { height: number, header: number, dock: number, composer: number, floor: number }) {
  const col = document.createElement('div')
  Object.defineProperty(col, 'clientHeight', { configurable: true, get: () => o.height })
  const host = part(0)
  const cards = document.createElement('div')
  const dock = part(o.dock)
  cards.append(dock)
  const composer = part(o.composer)
  col.append(part(o.header), host, cards, composer)
  document.body.append(col)

  const hostHeight = ref(0)
  let fit!: ReturnType<typeof useDockFit>
  mounted.push(await mountSuspended(defineComponent({
    setup() {
      fit = useDockFit({
        floor: ref(o.floor),
        hostEl: ref(host),
        hostHeight,
        cardsHeight: ref(o.dock),
        dockEl: ref(dock),
        composerEl: ref(composer),
      })
      return () => h('div')
    },
  })))
  hostHeight.value = 1
  await nextTick()
  await nextTick()
  return { fit, composer, hostHeight }
}

describe('useDockFit — the room it judges by', () => {
  it('starts short mode on a phone held sideways though the dock already takes the question\'s floor, and keeps it', async () => {
    // 390 tall less the 56 px top bar; the transcript is squeezed to nothing and the dock sits at its min-height.
    const c = await column({ height: 334, header: 47, dock: 233, composer: 154, floor: 233 })
    expect(c.fit.value).toEqual({ pad: false, short: true, dockMin: 287, dockMax: 287 })

    c.composer.style.display = 'none'
    c.hostHeight.value = 2
    await nextTick()
    await nextTick()
    expect(c.fit.value, 'the hidden message box still counts, so short mode does not undo itself')
      .toEqual({ pad: false, short: true, dockMin: 287, dockMax: 287 })
  })

  it('caps the dock so the transcript keeps its padding while the details can still give way', async () => {
    // 390 × 844: the room is 757 less the 91 px header and the 154 px message box, so the cap leaves the transcript 48.
    const c = await column({ height: 757, header: 91, dock: 422, composer: 154, floor: 277 })
    expect(c.fit.value).toEqual({ pad: true, short: false, dockMin: 277, dockMax: 464 })
  })
})
