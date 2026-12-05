<script setup lang="ts">
// M1-07: the rail's one scroll column. Sections render in a fixed order (D52) whichever ticket fills them; a new
// section joins by its name in RAIL_SECTIONS. scroll-padding keeps a row reached by Tab clear of a sticky section
// header (VA4, WCAG 2.4.11).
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
