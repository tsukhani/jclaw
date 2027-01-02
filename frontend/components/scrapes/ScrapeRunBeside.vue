<script setup lang="ts">
import type { ScrapeRun, ScrapeVersion } from '~/types/api'
import { isEnded } from '~/utils/scrape-job'
import ScrapeRunStatus from '~/components/scrapes/ScrapeRunStatus.vue'

/** The last run while no version holds it and the latest version's pages are the ones listed (JF-1829). */
defineProps<{ run: ScrapeRun, latest: ScrapeVersion, url: string }>()

// Its link opens the run in place of this card, which takes the focus with it (WCAG 2.4.3): that run's heading gets it.
const card = ref<HTMLElement | null>(null)
onBeforeUnmount(() => {
  if (!card.value?.contains(document.activeElement)) return
  void nextTick(() => document.getElementById('scrape-run-heading')?.focus())
})
</script>

<template>
  <section
    ref="card"
    class="bg-surface-elevated border border-border p-4 mb-4 text-sm"
    aria-labelledby="scrape-beside-heading"
    data-testid="scrape-run-beside"
  >
    <h2
      id="scrape-beside-heading"
      class="text-sm font-medium text-fg-strong mb-3"
    >
      {{ isEnded(run.state) ? 'The last run left no version' : `Version ${run.number} is on its way` }}
    </h2>
    <ScrapeRunStatus
      :run="run"
      :url="url"
    />
    <p class="text-fg-primary">
      <template v-if="isEnded(run.state)">
        It read no page, so version {{ latest.number }} is still the latest version.
      </template>
      <template v-else>
        Version {{ latest.number }} stays the latest version until this run finishes.
      </template>
      <NuxtLink
        :to="{ query: { version: run.number } }"
        class="inline-flex items-center min-h-6 text-emerald-700 dark:text-emerald-400 underline underline-offset-2 hover:decoration-2"
      >
        {{ isEnded(run.state) ? 'Show the pages it tried' : 'Show its pages so far' }}
      </NuxtLink>
    </p>
  </section>
</template>
