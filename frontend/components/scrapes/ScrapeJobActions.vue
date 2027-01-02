<script setup lang="ts">
import { ArrowPathIcon, PauseIcon, PlayIcon, StopIcon, TrashIcon } from '@heroicons/vue/24/outline'
import type { ScrapeJob } from '~/types/api'
import { canDelete, canPause, canResume, canRunAgain, canStop, scrapeSite } from '~/utils/scrape-job'

/** The actions a job's state allows, as buttons; the page owns what each one does. */
const props = defineProps<{ job: ScrapeJob, busy: boolean }>()
const emit = defineEmits<{
  (e: 'pause' | 'resume' | 'stop' | 'run' | 'delete', job: ScrapeJob): void
}>()

function press(action: 'pause' | 'resume' | 'stop' | 'run' | 'delete') {
  if (!props.busy) emit(action, props.job)
}

// An action takes its own button away, and with it the focus (WCAG 2.4.3): the first one the new state allows gets it.
const buttons = ref<HTMLElement | null>(null)
watch(() => props.job.state, () => {
  if (!buttons.value?.contains(document.activeElement)) return
  void nextTick(() => {
    if (!document.activeElement || document.activeElement === document.body) buttons.value?.querySelector('button')?.focus()
  })
})
</script>

<template>
  <div
    ref="buttons"
    class="inline-flex items-center gap-1"
  >
    <button
      v-if="canPause(job.state)"
      type="button"
      class="inline-flex items-center gap-1 px-2 py-1 text-xs border border-border text-fg-primary hover:bg-muted aria-disabled:opacity-40"
      :aria-disabled="busy || undefined"
      :aria-label="`Pause the scrape of ${scrapeSite(job.url)}`"
      @click="press('pause')"
    >
      <PauseIcon
        class="w-3.5 h-3.5"
        aria-hidden="true"
      />Pause
    </button>
    <button
      v-if="canResume(job.state)"
      type="button"
      class="inline-flex items-center gap-1 px-2 py-1 text-xs border border-border text-fg-primary hover:bg-muted aria-disabled:opacity-40"
      :aria-disabled="busy || undefined"
      :aria-label="`Resume the scrape of ${scrapeSite(job.url)}`"
      @click="press('resume')"
    >
      <PlayIcon
        class="w-3.5 h-3.5"
        aria-hidden="true"
      />Resume
    </button>
    <button
      v-if="canStop(job.state)"
      type="button"
      class="inline-flex items-center gap-1 px-2 py-1 text-xs border border-border text-fg-primary hover:bg-muted aria-disabled:opacity-40"
      :aria-disabled="busy || undefined"
      :aria-label="`Stop the scrape of ${scrapeSite(job.url)}`"
      @click="press('stop')"
    >
      <StopIcon
        class="w-3.5 h-3.5"
        aria-hidden="true"
      />Stop
    </button>
    <button
      v-if="canRunAgain(job.state)"
      type="button"
      class="inline-flex items-center gap-1 px-2 py-1 text-xs border border-border text-fg-primary whitespace-nowrap hover:bg-muted aria-disabled:opacity-40"
      :aria-disabled="busy || undefined"
      :aria-label="`Run again the scrape of ${scrapeSite(job.url)}`"
      @click="press('run')"
    >
      <ArrowPathIcon
        class="w-3.5 h-3.5"
        aria-hidden="true"
      />Run again
    </button>
    <button
      v-if="canDelete(job.state)"
      type="button"
      class="inline-flex items-center gap-1 px-2 py-1 text-xs border border-red-700 text-red-700 dark:text-red-400 hover:bg-red-700 hover:text-white aria-disabled:opacity-40"
      :aria-disabled="busy || undefined"
      :aria-label="`Delete the scrape of ${scrapeSite(job.url)}`"
      @click="press('delete')"
    >
      <TrashIcon
        class="w-3.5 h-3.5"
        aria-hidden="true"
      />Delete
    </button>
  </div>
</template>
