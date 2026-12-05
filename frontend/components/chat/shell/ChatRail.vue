<script setup lang="ts">
// The rail's one scroll column. Sections render in RAIL_SECTIONS' order whichever ticket fills them, so they never
// shuffle as each lands. scroll-padding keeps a row reached by Tab clear of a sticky section header (WCAG 2.4.11).
import { RAIL_SECTIONS } from '~/components/chat/shell/rail-sections'

defineProps<{ mode: 'docked' | 'overlay' }>()
</script>

<template>
  <div
    data-testid="chat-rail"
    class="@container/rail flex-1 min-h-0 overflow-y-auto overscroll-contain [scroll-padding-top:44px]
           [--rail-bg:var(--surface)] data-[mode=overlay]:[--rail-bg:var(--surface-elevated)]"
    :data-mode="mode"
  >
    <template
      v-for="name in RAIL_SECTIONS"
      :key="name"
    >
      <slot :name="name" />
    </template>
  </div>
</template>
