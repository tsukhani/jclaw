<script setup lang="ts">
import { ExclamationTriangleIcon, MagnifyingGlassIcon } from '@heroicons/vue/24/outline'
import type { SearchIndexNoteHandle } from '~/composables/useSearchIndexNote'
import type { ApiErrorDetails, ScrapeJob, ScrapeSearchHit, ScrapeSearchResult, ScrapeVersion } from '~/types/api'
import { SEARCH_INDEX_NOTE_ID } from '~/utils/search-index'

/** The index of a scrape's latest version, which the operator switches on for it, and the search of it (JF-1830). */
const props = defineProps<{ job: ScrapeJob, latest: ScrapeVersion }>()
const emit = defineEmits<{
  /** The scrape as the server answers a switch. */
  changed: [job: ScrapeJob]
  /** The server refused what the page offered, so the scrape is in another state than the one shown. */
  outdated: []
  open: [hit: ScrapeSearchHit, version: number]
  say: [text: string]
}>()

const state = computed(() => props.job.index?.state ?? null)
const searched = computed(() => (state.value === 'INDEXED' ? props.job.index!.version : null))

const pagesOf = (count: number) => `${count} page${count === 1 ? '' : 's'}`

// ─── The switch ───

const { saveError, attempt } = useSaveAttempt()
const busy = ref(false)

async function send(method: 'POST' | 'DELETE') {
  if (busy.value) return
  busy.value = true
  const ok = await attempt(async () => {
    emit('changed', await $fetch<ScrapeJob>(`/api/scrape-jobs/${props.job.id}/index`, { method }))
  })
  busy.value = false
  if (!ok) emit('outdated')
}

// A switch takes its own button away, and a failure the search box, each with the focus it had (WCAG 2.4.3).
const section = ref<HTMLElement | null>(null)
watch(state, (now) => {
  if (now === null) emit('say', 'This scrape is not indexed any more.')
  else if (now === 'INDEXING') emit('say', `Indexing version ${props.latest.number}.`)
  else if (now === 'FAILED') emit('say', `Version ${props.latest.number} could not be indexed.`)
  else emit('say', `Version ${searched.value} is indexed. You can search ${pagesOf(props.job.index!.pages)}.`)
  if (!section.value?.contains(document.activeElement)) return
  void nextTick(() => {
    if (!document.activeElement || document.activeElement === document.body) section.value?.querySelector('button')?.focus()
  })
})

// ─── The search ───

const query = ref('')
/** The words the results are of, or will be once the version is indexed. */
const asked = ref('')
const result = ref<ScrapeSearchResult | null>(null)
const searchError = ref<ApiErrorDetails | null>(null)
const searching = ref(false)
const searches = useLatestRequest()
const note = ref<SearchIndexNoteHandle | null>(null)
// So that a new version leaves the box, and the words being typed in it, where they are.
const hadBox = ref(state.value === 'INDEXED')
const box = computed(() => state.value === 'INDEXED' || (state.value === 'INDEXING' && hadBox.value))

function forgetResults() {
  searches.begin()
  searching.value = false
  result.value = null
  searchError.value = null
}

function summaryOf(found: ScrapeSearchResult): string {
  if (!found.hits.length) return `No page of version ${found.version} matches “${asked.value}”.`
  if (found.more) return `The ${found.hits.length} best matches for “${asked.value}”. More pages match.`
  return `${pagesOf(found.hits.length)} ${found.hits.length === 1 ? 'matches' : 'match'} “${asked.value}”.`
}
const summary = computed(() => (result.value ? summaryOf(result.value) : ''))

async function search() {
  const request = searches.begin()
  searching.value = true
  try {
    const found = await $fetch<ScrapeSearchResult>(`/api/scrape-jobs/${props.job.id}/search`, { query: { q: asked.value } })
    if (!searches.isCurrent(request)) return
    result.value = found
    searchError.value = null
    emit('say', summary.value)
  }
  catch (e) {
    if (!searches.isCurrent(request)) return
    result.value = null
    searchError.value = apiErrorDetails(e)
    if (searchError.value.status === 409) emit('outdated')
  }
  finally {
    if (searches.isCurrent(request)) searching.value = false
  }
}

function submit() {
  asked.value = query.value.trim()
  forgetResults()
  if (asked.value && searched.value !== null) void search()
}

watch(query, (words) => {
  if (words.trim()) return
  asked.value = ''
  forgetResults()
})

watch(searched, (version) => {
  forgetResults()
  if (version !== null) {
    hadBox.value = true
    if (asked.value) void search()
  }
  else if (state.value !== 'INDEXING') {
    hadBox.value = false
    query.value = ''
    asked.value = ''
  }
})
</script>

<template>
  <section
    ref="section"
    class="bg-surface-elevated border border-border p-4 mb-4 text-sm"
    aria-labelledby="scrape-search-heading"
    data-testid="scrape-search"
  >
    <h2
      id="scrape-search-heading"
      class="text-sm font-medium text-fg-strong mb-2"
    >
      Search
    </h2>
    <div class="flex flex-wrap items-start justify-between gap-x-4 gap-y-2">
      <p
        class="min-w-0 flex-1 basis-72 text-fg-primary break-words"
        data-testid="scrape-search-state"
      >
        <template v-if="state === null">
          Not indexed. Index version {{ latest.number }}, the latest version, to search its pages here. Agent
          {{ job.agentName }} can then search them too, and no other agent can.
        </template>
        <template v-else-if="state === 'INDEXING'">
          Indexing version {{ latest.number }}, the latest version…
        </template>
        <template v-else-if="state === 'FAILED'">
          <ExclamationTriangleIcon
            class="inline w-4 h-4 align-text-bottom text-amber-700 dark:text-amber-400"
            aria-hidden="true"
          />
          Version {{ latest.number }} could not be indexed: {{ job.index?.error }}
        </template>
        <template v-else>
          Version {{ searched }}, the latest version, is indexed: {{ pagesOf(job.index!.pages) }}.
          <template v-if="job.index!.leftOut">
            {{ pagesOf(job.index!.leftOut) }} {{ job.index!.leftOut === 1 ? 'is' : 'are' }} left out: the files are gone
            from the workspace or cannot be read.
          </template>
        </template>
      </p>
      <div class="flex flex-wrap items-center gap-1">
        <button
          v-if="state === null || state === 'FAILED'"
          type="button"
          class="inline-flex items-center gap-1 px-2 py-1 text-xs border border-border text-fg-primary whitespace-nowrap hover:bg-muted aria-disabled:opacity-40"
          :aria-disabled="busy || undefined"
          data-testid="scrape-index-on"
          @click="send('POST')"
        >
          <MagnifyingGlassIcon
            class="w-3.5 h-3.5"
            aria-hidden="true"
          />{{ state === null ? 'Index for search' : 'Try again' }}
        </button>
        <button
          v-if="state !== null"
          type="button"
          class="inline-flex items-center gap-1 px-2 py-1 text-xs border border-border text-fg-primary whitespace-nowrap hover:bg-muted aria-disabled:opacity-40"
          :aria-disabled="busy || undefined"
          data-testid="scrape-index-off"
          @click="send('DELETE')"
        >
          Remove index
        </button>
      </div>
    </div>

    <ApiErrorAlert
      :error="saveError"
      class="mt-3"
    />

    <template v-if="box">
      <form
        class="mt-3"
        role="search"
        aria-labelledby="scrape-search-heading"
        @submit.prevent="submit"
      >
        <div class="flex items-end gap-2">
          <label
            for="scrape-search-box"
            class="min-w-0 flex-1 sm:max-w-md"
          >
            <span class="block text-xs text-fg-muted mb-1">Words in the pages of version {{ latest.number }}</span>
            <input
              id="scrape-search-box"
              v-model="query"
              type="search"
              autocomplete="off"
              class="w-full px-2 py-1.5 text-sm bg-surface-elevated border border-input text-fg-strong"
              :aria-describedby="note?.shown ? SEARCH_INDEX_NOTE_ID : undefined"
            >
          </label>
          <button
            type="submit"
            class="px-3 py-1.5 text-sm border border-border text-fg-primary hover:bg-muted"
          >
            Search
          </button>
        </div>
      </form>
      <SearchIndexNote
        ref="note"
        class="mt-2"
        :scopes="['SCRAPE_PAGE']"
        :query="asked"
        :loading="searching"
        :failed="searchError !== null"
        @ended="search"
      />
    </template>

    <div
      v-if="box && asked"
      class="mt-3"
      :aria-busy="searching"
      data-testid="scrape-search-results"
    >
      <p
        v-if="state === 'INDEXING'"
        class="text-fg-primary"
      >
        This search runs once version {{ latest.number }} is indexed.
      </p>
      <p
        v-else-if="searching && !result"
        class="text-fg-muted"
      >
        Searching…
      </p>
      <ApiErrorAlert
        :error="searchError"
        headline="Could not search the pages"
        :retry="search"
        :retrying="searching"
      />
      <template v-if="result">
        <p class="text-fg-primary">
          {{ summary }}
          <template v-if="!result.hits.length">
            It finds words, and words that begin with them, not meaning.
          </template>
          <template v-if="result.filesGone">
            {{ pagesOf(result.filesGone) }} that {{ result.filesGone === 1 ? 'matches is' : 'match are' }} left out: the files
            are gone from the workspace or cannot be read.
          </template>
        </p>
        <ol
          v-if="result.hits.length"
          class="mt-2 border border-border divide-y divide-border max-h-[50vh] overflow-y-auto"
          aria-label="Pages that match"
        >
          <li
            v-for="hit in result.hits"
            :key="hit.pageId"
          >
            <button
              type="button"
              class="w-full text-left px-3 py-2 hover:bg-muted"
              :data-testid="`scrape-hit-${hit.pageIndex}`"
              @click="emit('open', hit, result.version)"
            >
              <span class="block text-fg-strong break-all">{{ hit.url }}</span>
              <span class="block text-xs text-fg-muted break-words">{{ hit.snippet }}</span>
            </button>
          </li>
        </ol>
      </template>
    </div>
  </section>
</template>
