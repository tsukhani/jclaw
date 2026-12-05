<script setup lang="ts">
// A reka tooltip that stays inside the slot its trigger sits in, docked or overlay, else inside the overlay host, so
// from a docked slot that runs beside the composer it never lands on the composer.
import { computed, inject, onMounted, ref } from 'vue'
import { TooltipContent, TooltipPortal, TooltipRoot, TooltipTrigger } from 'reka-ui'
import { CHAT_SHELL } from '~/composables/useChatShell'

const props = withDefaults(defineProps<{
  text?: string
  side?: 'top' | 'right' | 'bottom' | 'left'
  align?: 'start' | 'center' | 'end'
  contentClass?: string
  /** 'host' for a trigger in the 48 px slim column, whose tips must leave the column. */
  within?: 'slot' | 'host'
  /** The trigger has no action of its own (a chip, a time): a tap toggles the tip, since a touch neither hovers nor focuses. */
  info?: boolean
}>(), {
  text: '',
  side: 'top',
  align: 'center',
  contentClass: 'max-w-64',
  within: 'slot',
  info: false,
})
const shell = inject(CHAT_SHELL, null)
const trigger = ref<{ $el?: Element } | null>(null)
const triggerEl = ref<Element | null>(null)
onMounted(() => {
  triggerEl.value = trigger.value?.$el ?? null
})
const boundary = computed(() => {
  if (!shell) return undefined
  return (props.within === 'host' ? shell.host.value : shell.boundaryFor(triggerEl.value)) ?? undefined
})
// reka opens a tooltip on hover and keyboard focus only, so an aria-disabled control reveals its reason on a click
// or tap through this.
const shown = ref(false)
defineExpose({
  reveal: () => {
    shown.value = true
  },
})
function onTap(e: MouseEvent) {
  if (props.info && (e as PointerEvent).pointerType === 'touch') shown.value = !shown.value
}
</script>

<template>
  <TooltipRoot
    :open="shown"
    :delay-duration="100"
    disable-closing-trigger
    @update:open="(v: boolean) => (shown = v)"
  >
    <TooltipTrigger
      ref="trigger"
      as-child
      @click="onTap"
    >
      <slot />
    </TooltipTrigger>
    <TooltipPortal>
      <!-- reka reads the hidden copy a screen reader hears from the tip's text once, so a text that changes (Copy, then
           Copied) is handed to it as the label. -->
      <TooltipContent
        :side="side"
        :align="align"
        :side-offset="4"
        :collision-padding="8"
        :collision-boundary="boundary"
        :sticky="within === 'host' ? 'always' : 'partial'"
        :aria-label="$slots.content ? undefined : text || undefined"
        class="z-50 rounded-md px-2.5 py-1.5 bg-muted border border-input text-xs leading-5 text-fg-primary shadow-xl"
        :class="contentClass"
      >
        <slot name="content">
          {{ text }}
        </slot>
      </TooltipContent>
    </TooltipPortal>
  </TooltipRoot>
</template>
