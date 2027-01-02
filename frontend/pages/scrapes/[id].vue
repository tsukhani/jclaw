<script setup lang="ts">
import { ArrowDownTrayIcon, ArrowTopRightOnSquareIcon } from '@heroicons/vue/24/outline'
import type {
  ApiErrorDetails, ScrapeJob, ScrapeJobPage, ScrapeJobPageContent, ScrapeRun, ScrapeSearchHit, ScrapeVersion,
} from '~/types/api'
import { endOfRun, isActive, isBesideVersions, isEnded, lastRun, scrapeSite } from '~/utils/scrape-job'
import ScrapeJobActions from '~/components/scrapes/ScrapeJobActions.vue'
import ScrapePageViewer from '~/components/scrapes/ScrapePageViewer.vue'
import ScrapeRunBeside from '~/components/scrapes/ScrapeRunBeside.vue'
import ScrapeRunDetails from '~/components/scrapes/ScrapeRunDetails.vue'
import ScrapeSearch from '~/components/scrapes/ScrapeSearch.vue'
import ScrapeVersionList from '~/components/scrapes/ScrapeVersionList.vue'

/**
 * JCLAW-1273: one background scrape — its versions (JF-1829), and the state, options and pages of one of them, with the
 * content of the page selected. That one is the latest unless the address names another as `?version=`. While a run
 * goes on its pages arrive by cursor: each poll asks only for pages after the last one received.
 */

const POLL_MS = 3000
/** Shorter while a version is being indexed, which takes moments. */
const INDEX_POLL_MS = 1000
/** Pages asked for per request, so a long job's list arrives in pieces rather than in one reply. */
const PAGE_BATCH = 200

const route = useRoute()
const id = Number(route.params.id)

const announcement = ref('')
/** Emptied first, so the same words twice are read twice. */
function say(text: string) {
  announcement.value = ''
  void nextTick(() => {
    announcement.value = text
  })
}

const job = ref<ScrapeJob | null>(null)
const jobError = ref<ApiErrorDetails | null>(null)
const { versions, loadError: versionsError, changeError, load: loadVersions, move, remove: deleteVersion } = useScrapeVersions(id, say)

/**
 * Reads the versions again only when the job says they are others than those listed, and ahead of showing it: a run that
 * has just ended would be in neither until they came, and its pages would give way to the latest version's and back.
 */
async function show(current: ScrapeJob) {
  if (current.versionCount !== versions.value.length || current.latest?.number !== versions.value[0]?.number) await loadVersions()
  job.value = current
}

let changes = 0
function showChanged(changed: ScrapeJob) {
  changes += 1
  return show(changed)
}

async function loadJob() {
  const before = changes
  try {
    const loaded = await $fetch<ScrapeJob>(`/api/scrape-jobs/${id}`)
    // Read before an action changed the scrape, and answered after.
    if (before !== changes) return
    await show(loaded)
    jobError.value = null
  }
  catch (e) {
    jobError.value = apiErrorDetails(e)
  }
}

const named = computed(() => Number(route.query.version) || null)
const latest = computed<ScrapeVersion | null>(() => versions.value[0] ?? job.value?.latest ?? null)
const runBeside = computed<ScrapeRun | null>(() => (job.value && isBesideVersions(job.value) ? lastRun(job.value) : null))
/** The run whose pages are listed. */
const shown = computed<ScrapeRun | null>(() => {
  if (!job.value) return null
  return versions.value.find(version => version.number === named.value)
    ?? (runBeside.value?.number === named.value ? runBeside.value : latest.value ?? lastRun(job.value))
})

const openLatest = () => navigateTo({ path: route.path, query: {} }, { replace: true })
// So that the page follows the latest version from here on, as one opened without naming a version does.
watch(() => named.value != null && named.value === latest.value?.number, (isLatest) => {
  if (isLatest) void openLatest()
})

const pages = ref<ScrapeJobPage[]>([])
const pagesError = ref<ApiErrorDetails | null>(null)
/** The run `pages` are of, and the one a request is out for. */
let pagesOf: number | null = null
let reading: number | null = null
const pagesLoading = ref(false)
const pageLoads = useLatestRequest()

/** Every page of the shown run after the last one received, a batch at a time. */
async function loadNewPages() {
  const version = shown.value?.number
  if (version == null || reading === version) return
  const request = pageLoads.begin()
  reading = version
  if (pagesOf !== version) startPagesOf(version)
  try {
    for (;;) {
      const after = pages.value.at(-1)?.index ?? 0
      const batch = await $fetch<ScrapeJobPage[]>(`/api/scrape-jobs/${id}/pages`, {
        query: { version, after, limit: PAGE_BATCH },
      })
      if (!pageLoads.isCurrent(request)) return
      pages.value = [...pages.value, ...batch]
      if (batch.length < PAGE_BATCH) break
    }
    pagesError.value = null
  }
  catch (e) {
    if (pageLoads.isCurrent(request)) pagesError.value = apiErrorDetails(e)
  }
  finally {
    if (pageLoads.isCurrent(request)) {
      reading = null
      pagesLoading.value = false
    }
  }
}

const selectedId = ref<number | null>(null)
const content = ref<ScrapeJobPageContent | null>(null)
const contentError = ref<ApiErrorDetails | null>(null)
const contentLoading = ref(false)
const contentLoads = useLatestRequest()

function startPagesOf(version: number) {
  pagesOf = version
  pages.value = []
  pagesLoading.value = true
  contentLoads.begin()
  selectedId.value = null
  content.value = null
  contentError.value = null
  contentLoading.value = false
}

async function select(page: Pick<ScrapeJobPage, 'id' | 'hasContent'>) {
  if (!page.hasContent) return
  selectedId.value = page.id
  const request = contentLoads.begin()
  contentLoading.value = true
  try {
    const loaded = await $fetch<ScrapeJobPageContent>(`/api/scrape-jobs/${id}/pages/${page.id}/content`)
    // A slow page can answer after the operator has picked another.
    if (!contentLoads.isCurrent(request)) return
    content.value = loaded
    contentError.value = null
  }
  catch (e) {
    if (contentLoads.isCurrent(request)) {
      content.value = null
      contentError.value = apiErrorDetails(e)
    }
  }
  finally {
    if (contentLoads.isCurrent(request)) contentLoading.value = false
  }
}

const contentSection = ref<HTMLElement | null>(null)

/** The page a search found, in the list of the version searched, which another one's can stand in place of. */
async function openHit(hit: ScrapeSearchHit, version: number) {
  if (shown.value?.number !== version) {
    await (version === latest.value?.number ? openLatest() : navigateTo({ path: route.path, query: { version } }, { replace: true }))
    // The list of another version starts with no page selected.
    await nextTick()
  }
  await select({ id: hit.pageId, hasContent: true })
  await nextTick()
  // The page's text is further down, out of sight. A focus that scrolls centers a section taller than the screen, with
  // the start of the text above it.
  contentSection.value?.focus({ preventScroll: true })
  contentSection.value?.scrollIntoView({ block: 'start' })
}

async function reload() {
  await loadJob()
  await loadNewPages()
}

const { pause, resume, stop, runAgain, remove, actionError, busy } = useScrapeJobActions(async (updated) => {
  if (!updated) {
    await navigateTo('/scrapes')
    return
  }
  const again = updated.runNumber !== job.value?.runNumber
  await showChanged(updated)
  if (again) say(`The scrape runs again, as version ${updated.runNumber}.`)
  await loadNewPages()
}, reload)

const { confirm } = useConfirm()

async function moveVersion(number: number, where: Parameters<typeof move>[1]) {
  await move(number, where)
  // The index follows the latest version.
  if (job.value?.index) await loadJob()
}

async function removeVersion(version: ScrapeVersion) {
  const next = version.number === latest.value?.number ? versions.value[1] : undefined
  const successor = next ? `Version ${next.number} becomes the latest version. ` : ''
  const confirmed = await confirm({
    title: 'Delete version',
    message: `Delete version ${version.number} of ${scrapeSite(job.value?.url ?? '')}, its ${version.pagesRead} pages and its files? `
      + `${successor}This cannot be undone.`,
    confirmText: 'Delete',
    variant: 'danger',
  })
  if (!confirmed || !await deleteVersion(version.number)) return
  if (named.value === version.number) await openLatest()
  await loadJob()
}

const breadcrumbExtra = useBreadcrumbExtra()
watch(job, (current) => {
  breadcrumbExtra.value = current ? scrapeSite(current.url) : null
}, { immediate: true })

let timer: ReturnType<typeof setInterval> | undefined
let indexTimer: ReturnType<typeof setInterval> | undefined
onMounted(() => {
  timer = setInterval(async () => {
    if (!job.value || !isActive(job.value.state) || document.hidden) return
    await reload()
    if (job.value && isEnded(job.value.state)) say(endOfRun(job.value))
  }, POLL_MS)
  // The poll above sees the index too while a run goes on.
  indexTimer = setInterval(() => {
    if (job.value?.index?.state !== 'INDEXING' || isActive(job.value.state) || document.hidden) return
    void loadJob()
  }, INDEX_POLL_MS)
})
onUnmounted(() => {
  clearInterval(timer)
  clearInterval(indexTimer)
  breadcrumbExtra.value = null
})

const OUTCOME_LABEL: Record<ScrapeJobPage['outcome'], string> = {
  FETCHED: 'Read',
  BLOCKED: 'Blocked',
  FAILED: 'Not read',
}

function describeSize(chars: number): string {
  return chars >= 1000 ? `${(chars / 1000).toFixed(1)}k chars` : `${chars} chars`
}

const noPages = computed(() => {
  if (pagesLoading.value) return 'Loading the pages…'
  return shown.value && isActive(shown.value.state) ? 'No page has been read yet.' : 'This scrape read no pages.'
})

await loadJob()
// An upgrade made one scrape of each address: the id of one that went into another opens it there, at its own version.
if (job.value && job.value.id !== id) {
  const version = versions.value.find(held => held.formerId === id)?.number
  await navigateTo({ path: `/scrapes/${job.value.id}`, query: version ? { version } : {} }, { replace: true })
}
await loadNewPages()
watch(() => shown.value?.number, () => loadNewPages())
</script>

<template>
  <div>
    <h1
      v-if="!job"
      class="sr-only"
    >
      Scrape
    </h1>
    <p
      class="sr-only"
      role="status"
      data-testid="scrape-announcement"
    >
      {{ announcement }}
    </p>
    <ApiErrorAlert
      :error="jobError"
      headline="Could not load this scrape"
      :retry="reload"
      class="mb-4"
    />
    <template v-if="job && shown">
      <div class="flex flex-wrap items-start justify-between gap-3 mb-4">
        <div class="min-w-0">
          <h1 class="text-lg font-semibold text-fg-strong truncate">
            {{ scrapeSite(job.url) }}
          </h1>
          <a
            :href="job.url"
            target="_blank"
            rel="noopener noreferrer nofollow"
            class="inline-flex items-center min-h-6 gap-1 text-xs text-fg-muted hover:text-fg-strong break-all"
          >{{ job.url }}<ArrowTopRightOnSquareIcon
            class="w-3 h-3 shrink-0"
            aria-hidden="true"
          /><span class="sr-only">(opens the site in a new tab)</span></a>
        </div>
        <div class="flex flex-wrap items-center gap-2">
          <a
            v-if="shown.combinedFile"
            :href="`/api/scrape-jobs/${job.id}/download?version=${shown.number}`"
            download
            class="inline-flex items-center gap-1 px-2 py-1 text-xs border border-border text-fg-primary hover:bg-muted"
          >
            <ArrowDownTrayIcon
              class="w-3.5 h-3.5"
              aria-hidden="true"
            />Download all pages<span
              v-if="versions.length > 1"
              class="sr-only"
            > of version {{ shown.number }}</span>
          </a>
          <ScrapeJobActions
            :job="job"
            :busy="busy === job.id"
            @pause="pause"
            @resume="resume"
            @stop="stop"
            @run="runAgain"
            @delete="remove"
          />
        </div>
      </div>

      <ApiErrorAlert
        :error="actionError"
        class="mb-4"
      />

      <ScrapeRunBeside
        v-if="runBeside && latest && shown.number !== runBeside.number"
        :run="runBeside"
        :latest="latest"
        :url="job.url"
      />

      <ApiErrorAlert
        :error="versionsError"
        headline="Could not load the versions"
        :retry="loadVersions"
        class="mb-4"
      />
      <ApiErrorAlert
        :error="changeError"
        class="mb-4"
      />
      <p
        v-if="named != null && named !== shown.number && !versionsError"
        class="text-sm text-fg-primary mb-4"
        data-testid="scrape-version-missing"
      >
        This scrape has no version {{ named }}: it was deleted, or its run read no page. The latest one is shown.
      </p>
      <div
        class="grid items-start gap-4 mb-4"
        :class="versions.length ? 'lg:grid-cols-2' : ''"
      >
        <ScrapeVersionList
          v-if="versions.length"
          :versions="versions"
          :shown="shown.number"
          @move="moveVersion"
          @delete="removeVersion"
        />
        <ScrapeRunDetails
          :run="shown"
          :url="job.url"
          :agent-name="job.agentName"
          :latest="shown.number === latest?.number"
        />
      </div>

      <ScrapeSearch
        v-if="latest"
        :job="job"
        :latest="latest"
        @changed="showChanged"
        @outdated="loadJob"
        @open="openHit"
        @say="say"
      />

      <ApiErrorAlert
        :error="pagesError"
        headline="Could not load the pages"
        :retry="loadNewPages"
        class="mb-4"
      />

      <div class="grid gap-4 lg:grid-cols-[minmax(0,2fr)_minmax(0,3fr)]">
        <section
          class="bg-surface-elevated border border-border min-w-0"
          aria-labelledby="scrape-pages-heading"
        >
          <h2
            id="scrape-pages-heading"
            class="px-4 py-2.5 text-sm font-medium text-fg-primary border-b border-border"
          >
            Pages <span class="text-fg-muted font-normal">({{ pages.length }})</span>
          </h2>
          <p
            v-if="!pages.length"
            class="px-4 py-6 text-sm text-fg-muted"
          >
            {{ noPages }}
          </p>
          <ol
            v-else
            class="divide-y divide-border max-h-[70vh] overflow-y-auto"
            data-testid="scrape-pages"
          >
            <li
              v-for="page in pages"
              :key="page.id"
            >
              <button
                type="button"
                class="w-full text-left px-4 py-2 flex items-start gap-3 hover:bg-muted/40 disabled:cursor-default disabled:hover:bg-transparent"
                :class="selectedId === page.id ? 'bg-muted' : ''"
                :aria-pressed="selectedId === page.id"
                :disabled="!page.hasContent || shown.filesMissing"
                :data-testid="`scrape-page-${page.index}`"
                @click="select(page)"
              >
                <span class="text-xs text-fg-muted tabular-nums w-8 shrink-0">{{ page.index }}</span>
                <span class="min-w-0 flex-1">
                  <span class="block truncate text-fg-primary">{{ page.url }}</span>
                  <span class="block text-xs text-fg-muted">
                    {{ OUTCOME_LABEL[page.outcome] }}{{ page.reason ? ` (${page.reason})` : '' }}
                    · {{ page.servedBy.toLowerCase() }}
                    <template v-if="page.chars"> · {{ describeSize(page.chars) }}</template>
                  </span>
                </span>
              </button>
            </li>
          </ol>
        </section>
        <section
          ref="contentSection"
          tabindex="-1"
          class="bg-surface-elevated border border-border min-w-0 p-4"
          aria-label="Page content"
          aria-live="polite"
          :aria-busy="contentLoading"
        >
          <ApiErrorAlert
            :error="contentError"
            headline="Could not load this page"
          />
          <template v-if="content">
            <p class="text-xs text-fg-muted mb-3 break-all">
              {{ content.url }}
            </p>
            <ScrapePageViewer :page="content" />
          </template>
          <p
            v-else-if="!contentError"
            class="text-sm text-fg-muted"
          >
            Select a page to read what the scrape kept of it.
          </p>
        </section>
      </div>
    </template>
  </div>
</template>
