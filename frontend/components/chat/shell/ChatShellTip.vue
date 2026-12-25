<script setup lang="ts">
// A reka tooltip that stays inside the slot its trigger sits in, docked or overlay, else inside the overlay host, so
// from a docked slot that runs beside the composer it never lands on the composer.
import { computed, inject, onMounted, ref, watch } from 'vue'
import { TooltipContent, TooltipPortal, TooltipRoot, TooltipTrigger } from 'reka-ui'
import { CHAT_SHELL } from '~/composables/useChatShell'
import { useTipThroughFocusScroll } from '~/composables/useTipThroughFocusScroll'

const props = withDefaults(defineProps<{
  text?: string
  side?: 'top' | 'right' | 'bottom' | 'left'
  align?: 'start' | 'center' | 'end'
  contentClass?: string
  /** 'host' for a trigger in the 48 px slim column, whose tips must leave the column. */
  within?: 'slot' | 'host'
  /**
   * The trigger has no action of its own (a chip, a time): a tap toggles the tip, since a touch neither hovers nor
   * focuses, and Enter or Space opens it.
   */
  info?: boolean
  /**
   * A box around the trigger the tip must not cover, as the composer around its Interrupts chip: the tip opens above
   * the box's top edge, over the trigger, since no slot or host boundary can keep a tip off a box its trigger is in.
   */
  clearOf?: HTMLElement | null
  /**
   * For a tip to the trigger's left: the control above the trigger that the tip would land on where the bottom edge of
   * its slot pushes it up. There the tip opens to the left of that control instead. Asked at each placement.
   */
  pushedOnto?: ((trigger: Element) => Element | null | undefined) | null
}>(), {
  text: '',
  side: 'top',
  align: 'center',
  contentClass: 'max-w-64',
  within: 'slot',
  info: false,
  clearOf: null,
  pushedOnto: null,
})
const EDGE_GAP = 8
const shell = inject(CHAT_SHELL, null)
const trigger = ref<{ $el?: Element } | null>(null)
const triggerEl = ref<Element | null>(null)
onMounted(() => {
  triggerEl.value = trigger.value?.$el ?? null
})
const reference = computed(() => {
  const el = triggerEl.value
  const { pushedOnto } = props
  if (pushedOnto && el) {
    return {
      contextElement: el,
      getBoundingClientRect: () => {
        const at = el.getBoundingClientRect()
        const edge = boundary.value?.getBoundingClientRect().bottom ?? Infinity
        const other = at.bottom + EDGE_GAP > edge ? pushedOnto(el)?.getBoundingClientRect() : undefined
        return other ? new DOMRect(other.left, at.top, at.right - other.left, at.height) : at
      },
    }
  }
  const box = props.clearOf
  if (!box) return undefined
  return {
    contextElement: box,
    getBoundingClientRect: () => {
      const over = (triggerEl.value ?? box).getBoundingClientRect()
      return new DOMRect(over.left, box.getBoundingClientRect().top, over.width, 0)
    },
  }
})
const boundary = computed(() => {
  if (!shell) return undefined
  return (props.within === 'host' ? shell.host.value : shell.boundaryFor(triggerEl.value)) ?? undefined
})
// reka opens a tooltip on hover and keyboard focus only, so an aria-disabled control reveals its reason on a click
// or tap through this.
const shown = ref(false)
const emit = defineEmits<{ 'open-change': [open: boolean] }>()
watch(shown, open => emit('open-change', open))
defineExpose({
  reveal: () => {
    shown.value = true
  },
})
function onTap(e: MouseEvent) {
  if (props.info && (e as PointerEvent).pointerType === 'touch') shown.value = !shown.value
}
// reka opens a tip only as focus arrives, so after Escape a key on the focused trigger is the keyboard's way back to it.
function onKey(e: KeyboardEvent) {
  if (props.info && (e.key === 'Enter' || e.key === ' ')) shown.value = true
}

const focusScroll = useTipThroughFocusScroll(() => triggerEl.value, shown)
function onOpenChange(open: boolean) {
  if (!focusScroll.heldOpen(open)) shown.value = open
}
</script>

<template>
  <!-- Only a focus the browser marks :focus-visible opens the tip: reka would also open it for the focus a script moves
       after a pointer press, as a panel's close sends it to the toolbar toggle. -->
  <TooltipRoot
    :open="shown"
    :delay-duration="100"
    disable-closing-trigger
    ignore-non-keyboard-focus
    @update:open="onOpenChange"
  >
    <TooltipTrigger
      ref="trigger"
      as-child
      :reference="reference"
      @click="onTap"
      @keydown="onKey"
    >
      <slot />
    </TooltipTrigger>
    <TooltipPortal>
      <!-- reka copies the tip's text into the span aria-describedby names once, as it opens, so a text that changes under
           focus (Copy into Copied, Pause into Resume) is handed to it as the label. -->
      <TooltipContent
        :side="side"
        :align="align"
        :side-offset="0"
        :collision-padding="EDGE_GAP"
        :collision-boundary="boundary"
        :sticky="within === 'host' ? 'always' : 'partial'"
        :aria-label="$slots.content ? undefined : text || undefined"
        class="group z-50"
        :class="contentClass"
      >
        <!-- reka 2.11 closes a tip once the pointer over it also lies over another tooltip's trigger, so a tip covering
             a neighbor's trigger closed under the pointer (WCAG 1.4.13); it listens on the content, which this box
             fills. Its transparent padding is the gap to the trigger, since a gap of bare page hands the tip to any
             trigger in it, as a queued item's attachment chip lies above its time and its Run now. -->
        <div
          class="group-data-[side=top]:pb-1 group-data-[side=bottom]:pt-1 group-data-[side=left]:pr-1 group-data-[side=right]:pl-1"
          @pointermove.stop
        >
          <div class="rounded-md px-2.5 py-1.5 bg-muted border border-input text-xs leading-5 text-fg-primary shadow-xl">
            <slot name="content">
              {{ text }}
            </slot>
          </div>
        </div>
      </TooltipContent>
    </TooltipPortal>
  </TooltipRoot>
</template>
