<script setup lang="ts">
// One whole split in two (JF-1428): this instance in its provider's color, the rest of the account in gray, with a 2px
// gap between them. A bar, not a donut: its parts sit on the line the figures beside it read along. Spans, so it can sit
// inside a tile's button.
const props = defineProps<{
  /** This instance's part, in [0, 1]; null draws an empty, dashed track. */
  share: number | null
  swatchClass: string
  /** What the bar says to a screen reader; leave it out where the text beside the bar says the same. */
  label?: string
  /** h-2 for a tile or a row, h-3.5 under a headline. */
  heightClass?: string
}>()

const width = computed(() => (props.share === null ? 0 : Math.min(1, Math.max(0, props.share)) * 100))
</script>

<template>
  <span
    :role="label ? 'img' : undefined"
    :aria-label="label"
    :aria-hidden="label ? undefined : 'true'"
    class="flex gap-0.5"
    :class="[heightClass ?? 'h-2', share === null ? 'border border-dashed border-border' : '']"
    data-testid="share-bar"
  >
    <template v-if="share !== null">
      <span
        v-if="width > 0"
        class="block min-w-0.5"
        :class="swatchClass"
        :style="{ width: `${width}%` }"
        data-testid="share-bar-instance"
      />
      <span
        v-if="width < 100"
        class="block flex-1 bg-neutral-500"
        data-testid="share-bar-rest"
      />
    </template>
  </span>
</template>
