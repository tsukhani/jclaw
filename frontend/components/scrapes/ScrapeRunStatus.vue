<script setup lang="ts">
import type { ScrapeRun } from '~/types/api'
import { isEnded } from '~/utils/scrape-job'
import ScrapeJobProgress from '~/components/scrapes/ScrapeJobProgress.vue'
import ScrapeJobStateBadge from '~/components/scrapes/ScrapeJobStateBadge.vue'

/** One run's state, how far it got, and why it ended or waits. */
defineProps<{ run: ScrapeRun, url: string }>()
</script>

<template>
  <div>
    <div class="flex flex-wrap items-center gap-3 mb-3">
      <ScrapeJobStateBadge :state="run.state" />
      <ScrapeJobProgress
        :job="{ ...run, url }"
        class="flex-1 max-w-md"
      />
    </div>
    <p
      v-if="run.state === 'FAILED' && run.errorMessage"
      class="text-danger mb-2"
    >
      {{ run.errorMessage }}
    </p>
    <p
      v-else-if="run.state === 'INTERRUPTED'"
      class="text-fg-primary mb-2"
    >
      Restarts of JClaw stopped this scrape {{ run.interruptions }} times while it ran, so it now waits to be resumed.
      Resuming continues from the {{ run.pagesRead }} pages it has.
    </p>
    <p
      v-else-if="run.state === 'PAUSED'"
      class="text-fg-primary mb-2"
    >
      Paused. Resuming continues from the {{ run.pagesRead }} pages it has.
    </p>
    <p
      v-else-if="isEnded(run.state) && run.stopReason"
      class="text-fg-muted mb-2"
    >
      Stopped: {{ run.stopReason }}.
    </p>
    <p
      v-if="run.interruptions && run.state !== 'INTERRUPTED'"
      class="text-fg-muted mb-2"
    >
      It continued on its own after JClaw restarted {{ run.interruptions === 1 ? 'once' : `${run.interruptions} times` }}.
    </p>
  </div>
</template>
