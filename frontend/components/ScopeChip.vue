<script setup lang="ts">
// Whose figures a block shows (JF-1428): this instance in its provider's color, the whole account as that color beside
// the rest-of-account gray, as the share bar draws the two.
defineProps<{
  scope: 'instance' | 'account'
  /** The provider's swatch, the color this instance wears on Chat Cost. */
  swatchClass: string
}>()
</script>

<template>
  <span
    class="inline-flex items-center gap-1.5 border border-border px-1.5 py-px text-[11px] leading-4 font-normal normal-case tracking-normal text-fg-primary"
    :data-testid="`scope-chip-${scope}`"
  >
    <span
      v-if="scope === 'instance'"
      class="size-2 shrink-0"
      :class="swatchClass"
      aria-hidden="true"
    />
    <span
      v-else
      class="flex size-2 shrink-0"
      aria-hidden="true"
    >
      <span
        class="w-1"
        :class="swatchClass"
      />
      <span class="w-1 bg-neutral-500" />
    </span>
    {{ scope === 'instance' ? 'This instance' : 'Whole account' }}
  </span>
</template>
