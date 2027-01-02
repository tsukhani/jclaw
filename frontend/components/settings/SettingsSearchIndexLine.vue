<script setup lang="ts">
// The search index's rows in the Database panel's health card (JF-900). None when there was nothing to rebuild. A start
// rebuilds the memory index before JClaw answers, so that has no progress to show, only a row of its own when it failed.
import { CheckCircleIcon, CheckIcon, XCircleIcon, XMarkIcon } from '@heroicons/vue/24/outline'
import { useIntervalFn, useNow } from '@vueuse/core'
import { compactTime } from '~/utils/compact-time'
import { SEARCH_SCOPE_LABEL, searchIndexPercent } from '~/utils/search-index'

const props = defineProps<{ timezone: string | null }>()

const { index } = useSearchIndex()

const count = new Intl.NumberFormat('en-GB')
const rowsText = (n: number) => `${count.format(n)} ${n === 1 ? 'row' : 'rows'}`
const total = computed(() => index.value.scopes.reduce((n, part) => n + part.rows, 0))
const indexed = computed(() => index.value.scopes.reduce((n, part) => n + part.indexed, 0))
const percent = computed(() => searchIndexPercent(index.value))
/** The part being indexed, or the one the rebuild stopped in. */
const current = computed(() => index.value.scopes.find(part => !part.done))

interface Row {
  id: string
  /** The parts the rebuild covers, under the row's text. */
  parts?: boolean
  /** `remedy` runs up to the link that restarts JClaw, and `after` follows it. */
  failure?: { heading: string, reason: string, effect: string, remedy: string, after: string }
}
const BY_ITSELF = {
  remedy: 'Fix the cause, then JClaw rebuilds the index by itself within an hour. To do it now,',
  after: '.',
}
const rows = computed<Row[]>(() => {
  const { phase, error, memoryError } = index.value
  const list: Row[] = []
  if (phase === 'REBUILDING') list.push({ id: 'db-search-index', parts: true })
  if (phase === 'FINISHED') list.push({ id: 'db-search-index' })
  if (phase === 'FAILED') {
    const part = current.value ? SEARCH_SCOPE_LABEL[current.value.scope].toLowerCase() : 'the last part'
    list.push({
      id: 'db-search-index',
      parts: true,
      failure: {
        heading: 'Rebuild failed',
        reason: `at ${percent.value}%, in ${part}: ${error}`,
        effect: 'Text searches can miss matches.',
        ...BY_ITSELF,
      },
    })
  }
  if (phase === 'NOT_OPENED') {
    list.push({
      id: 'db-search-index',
      failure: {
        heading: 'Rebuild failed:',
        reason: `the search index could not be opened: ${error}`,
        effect: 'Text searches find nothing, and agents can miss memories.',
        remedy: 'Fix the cause, then',
        after: ': it opens the index as it starts.',
      },
    })
  }
  if (memoryError !== null) {
    list.push({
      id: 'db-search-index-memories',
      failure: {
        heading: 'Rebuild failed',
        reason: `for memories, before JClaw answered: ${memoryError}`,
        effect: 'Memory searches, and what agents recall, can miss memories.',
        ...BY_ITSELF,
      },
    })
  }
  return list
})

const minutes = (seconds: number) => {
  const m = Math.round(seconds / 60)
  return `about ${m} ${m === 1 ? 'minute' : 'minutes'}`
}
/** To what the measured rate can bear: 5 seconds under a minute, then whole minutes. */
const left = computed(() => {
  const s = index.value.secondsLeft
  if (s === null) return ''
  const about = s < 60 ? `about ${Math.max(5, Math.round(s / 5) * 5)} seconds` : minutes(s)
  return `${about} left`
})
const took = computed(() => {
  const s = index.value.tookSeconds ?? 0
  if (s < 1) return 'less than a second'
  if (s >= 60) return minutes(s)
  return `${s} ${s === 1 ? 'second' : 'seconds'}`
})
// The row stays until the next start, and compactTime adds the date once the rebuild was not today.
const now = useNow({ scheduler: tick => useIntervalFn(tick, 60_000) })
const finishedAt = computed(() =>
  index.value.finishedAt ? compactTime(index.value.finishedAt, now.value.getTime(), props.timezone) : '')

function partState(done: boolean, isCurrent: boolean): string {
  const failed = index.value.phase === 'FAILED'
  if (done) return 'done'
  if (isCurrent) return failed ? 'stopped' : 'being indexed'
  return failed ? 'not started' : 'waiting'
}

// Spoken: the start, each quarter unless something was said in the last 10 s, and the end.
const ANNOUNCE_GAP_MS = 10_000
const announcement = ref('')
let quarterPassed = 0
let spokeAt = 0
function announce(text: string) {
  announcement.value = text
  spokeAt = Date.now()
}
watch(index, (state, before) => {
  const quarter = Math.floor(percent.value / 25)
  const passed = quarter > quarterPassed
  quarterPassed = quarter
  // What the panel opens with is not news.
  if (before.phase === 'UNKNOWN') return
  if (state.memoryError !== null && before.memoryError === null) announce('Search index rebuild failed for memories.')
  if (state.phase === before.phase) {
    if (state.phase === 'REBUILDING' && passed && Date.now() - spokeAt >= ANNOUNCE_GAP_MS) {
      announce(`Search index rebuild ${quarter * 25}% done.`)
    }
    return
  }
  if (state.phase === 'REBUILDING') announce('Search index rebuild started.')
  if (state.phase === 'FINISHED') announce('Search index rebuilt.')
  if (state.phase === 'FAILED') announce(`Search index rebuild failed at ${percent.value}%.`)
  if (state.phase === 'NOT_OPENED') announce('The search index could not be opened.')
})
</script>

<template>
  <div>
    <!-- In the page before its first message, and apart from the figures, which change every second. -->
    <span
      class="sr-only"
      role="status"
      data-testid="db-search-index-status"
    >{{ announcement }}</span>
    <div
      v-for="row in rows"
      :key="row.id"
      class="px-4 py-2 border-t border-border flex flex-wrap items-center gap-x-2 gap-y-1 text-xs"
      :data-testid="row.id"
    >
      <span class="font-mono text-fg-muted">search index</span>

      <template v-if="row.failure">
        <span class="inline-flex items-center gap-1 font-medium text-red-700 dark:text-red-400">
          <XCircleIcon
            class="w-4 h-4"
            aria-hidden="true"
          />
          {{ row.failure.heading }}
        </span>
        <span class="text-fg-primary tabular-nums wrap-anywhere">{{ row.failure.reason }}</span>
        <span class="text-fg-muted">
          {{ row.failure.effect }} {{ row.failure.remedy }}
          <NuxtLink
            to="/settings?section=maintenance"
            class="font-medium text-emerald-700 dark:text-emerald-400 underline underline-offset-2 hover:decoration-2"
            :data-testid="`${row.id}-restart`"
          >restart JClaw</NuxtLink>{{ row.failure.after }}
        </span>
      </template>

      <template v-else-if="index.phase === 'REBUILDING'">
        <span class="font-medium text-fg-strong">Rebuilding</span>
        <div
          class="h-2 w-32 bg-muted border border-input overflow-hidden"
          role="progressbar"
          aria-label="Search index rebuild"
          aria-valuemin="0"
          aria-valuemax="100"
          :aria-valuenow="percent"
          :aria-valuetext="`${percent}%, ${count.format(indexed)} of ${rowsText(total)}`"
        >
          <div
            class="h-full bg-blue-600 dark:bg-blue-400 motion-safe:transition-[width]"
            :style="{ width: `${percent}%` }"
          />
        </div>
        <span
          class="text-fg-primary tabular-nums"
          data-testid="db-search-index-figures"
        >{{ percent }}% · {{ count.format(indexed) }} of {{ rowsText(total) }}<template v-if="left"> · {{ left }}</template></span>
      </template>

      <template v-else>
        <span class="inline-flex items-center gap-1 font-medium text-emerald-700 dark:text-emerald-400">
          <CheckCircleIcon
            class="w-4 h-4"
            aria-hidden="true"
          />
          Rebuilt
        </span>
        <span
          class="text-fg-primary tabular-nums"
          data-testid="db-search-index-figures"
        >{{ rowsText(total) }} in {{ took }} · {{ finishedAt }}</span>
        <span class="text-fg-muted">{{ index.memoryError === null
          ? 'Text searches cover everything again.'
          : 'Text searches of tasks, subagent runs, task transcripts, and conversations are complete again.' }}</span>
      </template>

      <div
        v-if="row.parts"
        class="basis-full flex flex-wrap items-center gap-x-4 gap-y-1"
      >
        <ul
          class="flex flex-wrap items-center gap-x-4 gap-y-1"
          aria-label="Parts of the search index"
        >
          <li
            v-for="part in index.scopes"
            :key="part.scope"
            class="inline-flex items-center gap-1.5"
            :class="part.done ? 'text-fg-primary' : part === current ? 'text-fg-strong font-medium' : 'text-fg-muted'"
          >
            <CheckIcon
              v-if="part.done"
              class="w-3.5 h-3.5 text-emerald-700 dark:text-emerald-400"
              aria-hidden="true"
            />
            <XMarkIcon
              v-else-if="part === current && row.failure"
              class="w-3.5 h-3.5 text-red-700 dark:text-red-400"
              aria-hidden="true"
            />
            <span
              v-else-if="part === current"
              class="w-3 h-3 rounded-full border-2 border-current border-t-transparent text-blue-700 dark:text-blue-300 animate-spin motion-reduce:animate-none"
              aria-hidden="true"
            />
            <span
              v-else
              class="w-2.5 h-2.5 rounded-full border border-input"
              aria-hidden="true"
            />
            {{ SEARCH_SCOPE_LABEL[part.scope] }}<span class="sr-only">, {{ partState(part.done, part === current) }}</span>
          </li>
        </ul>
        <span
          v-if="!row.failure"
          class="text-fg-muted"
        >Text searches can miss matches until it ends.</span>
      </div>
    </div>
  </div>
</template>
