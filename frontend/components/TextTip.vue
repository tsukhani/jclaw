<script setup lang="ts">
// A title shows only to a mouse, so the text is a tab stop whose tip opens on hover, focus and tap (WCAG 2.1.1, 1.4.13).
import { TooltipProvider } from 'reka-ui'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'

const props = withDefaults(defineProps<{
  /** The explanation; empty, with no `content` slot, leaves the slot plain text, with no tab stop. */
  text?: string
  testid?: string
  align?: 'start' | 'center' | 'end'
  side?: 'top' | 'right' | 'bottom' | 'left'
  contentClass?: string
  /** Added to the trigger: a figure's dotted underline, or a box of its own for a trigger drawn as one. */
  triggerClass?: string
}>(), {
  text: '',
  testid: 'text-tip-trigger',
  align: 'end',
  side: 'top',
  contentClass: 'max-w-80 whitespace-pre-line',
  triggerClass: '',
})
const emit = defineEmits<{ 'tip-open': [open: boolean] }>()
const slots = useSlots()
const hasTip = computed(() => !!props.text || !!slots.content)

// A card that stays open while this tip is must hear it close, even when the card closes first: an unmount closes no
// tip, so ChatShellTip never reports it.
let open = false
function onOpenChange(next: boolean) {
  open = next
  emit('tip-open', next)
}
onBeforeUnmount(() => {
  if (open) emit('tip-open', false)
})
// Text emptied under an open tip drops the trigger without unmounting this component, so the close is reported here.
watch(hasTip, (tip) => {
  if (!tip && open) onOpenChange(false)
})
</script>

<template>
  <TooltipProvider
    v-if="hasTip"
    :delay-duration="100"
  >
    <ChatShellTip
      :text="text"
      info
      :align="align"
      :side="side"
      :content-class="contentClass"
      @open-change="onOpenChange"
    >
      <button
        type="button"
        :data-testid="testid"
        class="rounded-sm text-start cursor-help focus:outline-none focus-visible:ring-2 focus-visible:ring-ring"
        :class="triggerClass"
      >
        <slot />
      </button>
      <template
        v-if="$slots.content"
        #content
      >
        <slot name="content" />
      </template>
    </ChatShellTip>
  </TooltipProvider>
  <slot v-else />
</template>
