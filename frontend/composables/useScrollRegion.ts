import { onBeforeUnmount, readonly, ref, watch, type Ref } from 'vue'
import { markScrollRegion, type ScrollAxes } from '~/utils/scroll-region'

/**
 * Keeps `target` a keyboard-reachable region exactly while it overflows, as the column or its content resizes.
 * It follows the element as it comes and goes, since a card rendered after its data loads appears after mount.
 *
 * @returns whether `target` is a region now, so content inside it named with the same label can drop its own name
 */
export function useScrollRegion(target: Ref<HTMLElement | null>, label: string, axes: ScrollAxes = 'x'): Readonly<Ref<boolean>> {
  const isRegion = ref(false)
  let observer: ResizeObserver | null = null
  const stop = watch(target, (el) => {
    observer?.disconnect()
    observer = null
    if (!el) {
      isRegion.value = false
      return
    }
    isRegion.value = markScrollRegion(el, label, axes)
    if (typeof ResizeObserver === 'undefined') return
    observer = new ResizeObserver(() => {
      isRegion.value = markScrollRegion(el, label, axes)
    })
    observer.observe(el)
    if (el.firstElementChild) observer.observe(el.firstElementChild)
  }, { immediate: true, flush: 'post' })
  onBeforeUnmount(() => {
    stop()
    observer?.disconnect()
  })
  return readonly(isRegion)
}
