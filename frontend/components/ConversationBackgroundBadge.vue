<script setup lang="ts">
import { computed } from 'vue'
import { SUBAGENT_STATUS_BADGE } from '~/utils/subagent-status'

/** A conversation whose background work is still going (JF-1193), drawn as the Running badge's outline. */
const props = defineProps<{ count: number }>()

const outline = SUBAGENT_STATUS_BADGE.RUNNING.split(' ').filter(c => /^(dark:)?(text|border)-/.test(c)).join(' ')
const title = computed(() => props.count === 1
  ? '1 background job is still going. Chat lists it under Running work.'
  : `${props.count} background jobs are still going. Chat lists them under Running work.`)
</script>

<template>
  <span
    :class="outline"
    class="inline-flex shrink-0 items-center border border-dashed px-1.5 py-0.5 font-mono text-xs uppercase tracking-wide"
    data-testid="background-badge"
    :title="title"
  >{{ count }} in background</span>
</template>
