<script setup lang="ts">
// M1-43's Latest node (F28): a dashed ring drawn as an SVG stroke. A 2 px dashed CSS border on a 10 px circle renders
// as two broken arcs, a "C", so the dashes are an even dasharray: six round r = 4.
withDefaults(defineProps<{ current?: boolean, size?: number }>(), { current: false, size: 10 })
</script>

<template>
  <svg
    :width="size"
    :height="size"
    viewBox="0 0 10 10"
    aria-hidden="true"
    class="shrink-0 overflow-visible"
    :class="current ? 'text-emerald-600 dark:text-emerald-500' : 'text-neutral-400 dark:text-neutral-500'"
  >
    <circle
      cx="5"
      cy="5"
      r="4"
      fill="var(--ol-bg, var(--surface))"
      stroke="currentColor"
      stroke-width="2"
      stroke-dasharray="2.6 1.589"
      transform="rotate(-90 5 5)"
    />
  </svg>
</template>
