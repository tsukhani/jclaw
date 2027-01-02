<script setup lang="ts">
import { GlobeAltIcon } from '@heroicons/vue/24/outline'
import type { ScrapeJob, ScrapeJobRef, ScrapeRun, ScrapeVersion } from '~/types/api'
import { isActive, isBesideVersions, isEnded, lastRun, scrapeSite } from '~/utils/scrape-job'
import ScrapeJobProgress from '~/components/scrapes/ScrapeJobProgress.vue'
import ScrapeJobStateBadge from '~/components/scrapes/ScrapeJobStateBadge.vue'

/**
 * JCLAW-1273: the run of a background scrape that a {@code web_scrape} call started, on the message that made the
 * call. Reads the run when it mounts, so a reload picks up where it is, and polls only while it is queued or running.
 * A scrape runs again (JF-1829), so a card's run can be an earlier one, which its version then tells of.
 */
const POLL_MS = 3000

const props = defineProps<{ jobRef: ScrapeJobRef }>()

const run = ref<ScrapeRun | null>(null)
const link = ref(`/scrapes/${props.jobRef.id}`)
const gone = ref('')

async function load() {
  try {
    const job = await $fetch<ScrapeJob>(`/api/scrape-jobs/${props.jobRef.id}`)
    const found = await runOf(job)
    run.value = found
    gone.value = found ? '' : whyGone(job)
    const earlier = found != null && job.latest != null && found.number !== job.latest.number && isEnded(found.state)
    const version = earlier ? `?version=${found.number}` : ''
    link.value = `/scrapes/${job.id}${version}`
  }
  catch (e) {
    if (apiErrorDetails(e).status === 404) {
      run.value = null
      gone.value = 'This scrape was deleted.'
      link.value = ''
    }
  }
}

/**
 * Told by its folder, which stays a run's own where an upgrade numbers the versions anew. The scrape goes on telling of
 * its last run after that run's version was deleted, so one that left a version is looked up among them.
 */
async function runOf(job: ScrapeJob): Promise<ScrapeRun | null> {
  const { folder } = props.jobRef
  if (job.folder === folder && (!job.latest || isBesideVersions(job))) return lastRun(job)
  if (job.latest?.folder === folder) return job.latest
  const versions = await $fetch<ScrapeVersion[]>(`/api/scrape-jobs/${job.id}/versions`)
  return versions.find(version => version.folder === folder) ?? null
}

function whyGone(job: ScrapeJob): string {
  return job.folder === props.jobRef.folder
    ? 'The version this run left was deleted.'
    : 'The scrape has run again since. This run left no version, or its version was deleted.'
}

let timer: ReturnType<typeof setInterval> | undefined
onMounted(() => {
  void load()
  timer = setInterval(() => {
    if (run.value && isActive(run.value.state) && !document.hidden) void load()
  }, POLL_MS)
})
onUnmounted(() => clearInterval(timer))
</script>

<template>
  <div
    class="mb-3 border border-neutral-200 dark:border-neutral-700 rounded-xl bg-surface-elevated px-3 py-2 flex flex-wrap items-center gap-3"
    data-testid="chat-scrape-job-card"
  >
    <GlobeAltIcon
      class="w-4 h-4 shrink-0 text-fg-muted"
      aria-hidden="true"
    />
    <div class="min-w-0 flex-1 basis-48">
      <p class="flex text-sm text-fg-primary">
        <span class="truncate">{{ gone || (run && isEnded(run.state)) ? 'Scraped' : 'Scraping' }} {{ scrapeSite(jobRef.url) }}</span><span
          v-if="run && run.number > 1"
          class="shrink-0"
        >, version {{ run.number }}</span>
      </p>
      <ScrapeJobProgress
        v-if="run"
        :job="{ ...run, url: jobRef.url }"
        class="max-w-xs"
      />
      <p
        v-else-if="gone"
        class="text-xs text-fg-muted"
      >
        {{ gone }}
      </p>
    </div>
    <ScrapeJobStateBadge
      v-if="run"
      :state="run.state"
    />
    <NuxtLink
      v-if="link"
      :to="link"
      class="inline-flex min-h-6 items-center text-xs text-emerald-700 dark:text-emerald-400 hover:underline"
    >
      Open scrape<span class="sr-only"> of {{ scrapeSite(jobRef.url) }}</span>
    </NuxtLink>
  </div>
</template>
