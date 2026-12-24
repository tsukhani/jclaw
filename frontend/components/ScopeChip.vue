<script setup lang="ts">
// Marks a block whose figures are the whole account's (JF-1428): every unmarked figure on Chat Cost is this instance's
// (operator, 2026-12-24). Its swatch is the provider's color beside the rest-of-account gray, as the share bar draws the two.
defineProps<{
  /** The provider's swatch, the color this instance wears on Chat Cost. */
  swatchClass: string
}>()
</script>

<template>
  <span
    class="inline-flex items-center gap-1.5 border border-border px-1.5 py-px text-[11px] leading-4 font-normal normal-case tracking-normal text-fg-primary"
    data-testid="scope-chip-account"
  >
    <span
      class="flex size-2 shrink-0"
      aria-hidden="true"
    >
      <span
        class="w-1"
        :class="swatchClass"
      />
      <span class="w-1 bg-neutral-500" />
    </span>
    Whole account
  </span>
</template>
