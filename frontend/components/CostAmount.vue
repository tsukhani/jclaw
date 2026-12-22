<script setup lang="ts">
import TextTip from '~/components/TextTip.vue'

defineProps<{
  /**
   * The cost's breakdown, one line or several (a line per host when hosts split a turn's cost, a line per model for a
   * conversation's total); empty leaves the amount plain text.
   */
  breakdown: string
}>()
const emit = defineEmits<{ 'tip-open': [open: boolean] }>()
</script>

<template>
  <TextTip
    :text="breakdown"
    testid="cost-breakdown-trigger"
    @tip-open="emit('tip-open', $event)"
  >
    <slot />
  </TextTip>
</template>
