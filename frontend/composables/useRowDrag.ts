import type { Ref } from 'vue'
import { useEventListener } from '@vueuse/core'

const START_PX = 4

/** The row a drag holds, and the place among the others it would take if let go now, 0 first. */
export interface RowDrag {
  id: number
  to: number
}

/**
 * Reorders a list by its rows' handles, with a mouse, a pen or a finger: each row carries its id in `data-row`, and a
 * handle calls `start` as it is pressed. Escape puts the row back. A press that never moves stays a click, which a
 * handle can open a menu on; the click that ends a drag reaches nothing.
 */
export function useRowDrag(list: Ref<HTMLElement | null>, drop: (id: number, to: number) => void) {
  const drag = ref<RowDrag | null>(null)
  const pressed = ref<{ id: number, y: number, putBack: boolean } | null>(null)
  const capture = { capture: true }
  /** Nothing is listened to until a handle is pressed. */
  const whilePressed = computed(() => (pressed.value ? window : null))

  function placeAt(y: number, id: number): number {
    const rows = [...list.value?.querySelectorAll<HTMLElement>('[data-row]') ?? []]
    return rows.filter((row) => {
      const box = row.getBoundingClientRect()
      return Number(row.dataset.row) !== id && y > box.top + box.height / 2
    }).length
  }

  function letGo() {
    pressed.value = null
    drag.value = null
  }

  function swallowClick() {
    const stop = useEventListener(window, 'click', (e: MouseEvent) => {
      e.preventDefault()
      e.stopPropagation()
    }, capture)
    setTimeout(stop, 0)
  }

  useEventListener(whilePressed, 'pointermove', (e: PointerEvent) => {
    const press = pressed.value
    if (!press || press.putBack || (!drag.value && Math.abs(e.clientY - press.y) < START_PX)) return
    drag.value = { id: press.id, to: placeAt(e.clientY, press.id) }
  }, capture)
  useEventListener(whilePressed, 'keydown', (e: KeyboardEvent) => {
    if (e.key !== 'Escape' || !pressed.value || !drag.value) return
    e.preventDefault()
    e.stopPropagation()
    pressed.value.putBack = true
    drag.value = null
  }, capture)
  useEventListener(whilePressed, 'pointerup', () => {
    const held = drag.value
    if (held || pressed.value?.putBack) swallowClick()
    letGo()
    if (held) drop(held.id, held.to)
  }, capture)
  useEventListener(whilePressed, 'pointercancel', letGo, capture)

  function start(down: PointerEvent, id: number) {
    if (down.button === 0) pressed.value = { id, y: down.clientY, putBack: false }
  }

  return { drag: readonly(drag), start }
}
