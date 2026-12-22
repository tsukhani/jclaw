<script setup lang="ts">
// A title shows only to a mouse, so the amount is a tab stop whose tip opens on hover, focus and tap (WCAG 2.1.1, 1.4.13).
import { TooltipProvider } from 'reka-ui'
import ChatShellTip from '~/components/chat/shell/ChatShellTip.vue'

defineProps<{
  /**
   * The cost's breakdown, one line or several (a line per host when hosts split a turn's cost, a line per model for a
   * conversation's total); empty leaves the amount plain text.
   */
  breakdown: string
}>()
const emit = defineEmits<{ 'tip-open': [open: boolean] }>()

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
</script>

<template>
  <TooltipProvider
    v-if="breakdown"
    :delay-duration="100"
  >
    <ChatShellTip
      :text="breakdown"
      info
      align="end"
      content-class="max-w-80 whitespace-pre-line"
      @open-change="onOpenChange"
    >
      <button
        type="button"
        data-testid="cost-breakdown-trigger"
        class="rounded-sm cursor-help focus:outline-none focus-visible:ring-2 focus-visible:ring-ring"
      >
        <slot />
      </button>
    </ChatShellTip>
  </TooltipProvider>
  <slot v-else />
</template>
