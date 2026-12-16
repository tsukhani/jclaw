<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { formatElapsed } from '~/composables/useChatBackgroundWork'
import { SUBAGENT_STATUS_BADGE } from '~/utils/subagent-status'

/** A conversation a turn is running in (JF-1189), with how long that turn has run when the server knows its start. */
const props = defineProps<{ since?: string | null }>()

const started = computed(() => {
  const at = props.since ? Date.parse(props.since) : Number.NaN
  return Number.isNaN(at) ? null : at
})

const now = ref(Date.now())
let ticker: ReturnType<typeof setInterval> | undefined
watch(started, (at) => {
  clearInterval(ticker)
  ticker = undefined
  if (at == null) return
  now.value = Date.now()
  ticker = setInterval(() => {
    now.value = Date.now()
  }, 1000)
}, { immediate: true })
onBeforeUnmount(() => clearInterval(ticker))

const elapsed = computed(() => (started.value == null ? null : formatElapsed(now.value - started.value)))
</script>

<template>
  <span
    :class="SUBAGENT_STATUS_BADGE.RUNNING"
    class="inline-flex shrink-0 items-center gap-1 border px-1.5 py-0.5 font-mono text-xs uppercase tracking-wide"
    data-testid="running-badge"
    :title="elapsed ? `A turn has been running for ${elapsed}` : 'A turn is running'"
  >
    <span
      class="h-1.5 w-1.5 rounded-full bg-blue-500 motion-safe:animate-pulse"
      aria-hidden="true"
    />
    Running
    <span
      v-if="elapsed"
      class="tabular-nums"
      data-testid="running-elapsed"
    >{{ elapsed }}</span>
  </span>
</template>
