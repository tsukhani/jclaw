<script setup lang="ts">
/**
 * The line under a page's search box while the index that page searches is short, and until a search left on screen has
 * run again after the rebuild, however that ended (JF-900).
 */
import { CheckCircleIcon, ExclamationTriangleIcon } from '@heroicons/vue/24/outline'
import {
  SEARCH_INDEX_NOTE_ID, searchIndexPercent, type SearchIndexScope, type SearchIndexState, type SearchNoteState,
} from '~/utils/search-index'

const props = defineProps<{
  /** The parts of the index this page's text search reads. */
  scopes: SearchIndexScope[]
  /** The text search on screen, or '' for none. */
  query: string
  /** True until the newest read of the page's rows lands; the page drops an overtaken one. */
  loading: boolean
  /** True when the page's last read of its rows failed. */
  failed: boolean
  /** True while the page holds back "Delete all matching", so the note says why. */
  deleteAllHeld?: boolean
}>()
const emit = defineEmits<{
  /** The rows on screen may have been read from a shorter index: the page reads them again. */
  ended: []
}>()

const { index, byEvent, read } = useSearchIndex()

const covers = (state: SearchIndexState) => state.scopes.filter(part => props.scopes.includes(part.scope))
function kindOf(state: SearchIndexState): 'rebuilding' | 'failed' | 'not-opened' | null {
  if (state.phase === 'NOT_OPENED') return 'not-opened'
  if (state.memoryError !== null && props.scopes.includes('MEMORY')) return 'failed'
  if (covers(state).every(part => part.done)) return null
  if (state.phase === 'REBUILDING') return 'rebuilding'
  return state.phase === 'FAILED' ? 'failed' : null
}
const kind = computed(() => kindOf(index.value))

const note = ref<HTMLElement | null>(null)
const heldByFocus = ref(false)
// The search whose rows were read before the rebuild ended or failed, until a read of the page's rows has succeeded since.
// A failure counts too: the index filled further after those rows were read.
const behind = ref<string | null>(null)
const ranAgainFor = ref<string | null>(null)
function settle() {
  if (behind.value === null || props.loading || props.failed) return
  if (behind.value === props.query) ranAgainFor.value = props.query
  behind.value = null
}
watch(index, async (state, before) => {
  const now = kindOf(state)
  // The event stream can be down for a whole rebuild while searches still answer, so the page hears only of its end.
  const anotherRebuild = state.startedAt !== before.startedAt && covers(state).length > 0
  if (now === kindOf(before) && !anotherRebuild) return
  ranAgainFor.value = null
  behind.value = null
  if (now === 'rebuilding') return
  // What a page opens with is no change, or every page opened after a rebuild would search twice.
  if (before.phase === 'UNKNOWN' && !byEvent.value) return
  // The link leaves with the note, and focus on it would fall to the body.
  if (!now) heldByFocus.value = note.value?.contains(document.activeElement) ?? false
  if (!props.query) return
  behind.value = props.query
  emit('ended')
  // A page with nothing to ask the server, such as one filtered by an agent that does not exist, never starts loading.
  await nextTick()
  settle()
})
watch(() => [props.loading, props.failed], settle)

const shown = computed<SearchNoteState | null>(() => {
  if (kind.value === 'rebuilding' || kind.value === 'not-opened') return kind.value
  const rerun = props.failed && !props.loading ? 'rerun-failed' as const : 'rerunning' as const
  const again = behind.value !== null && props.query ? rerun : null
  if (kind.value === 'failed') return again ? `failed-${again}` : 'failed'
  if (again) return again
  const ranAgain = ranAgainFor.value !== null && ranAgainFor.value === props.query
  return ranAgain || heldByFocus.value ? 'finished' : null
})
defineExpose({ shown, read })

const tenths = computed(() => Math.floor(searchIndexPercent(index.value) / 10) * 10)

const announcement = ref('')
function spoken(now: SearchNoteState | null, was: SearchNoteState | null): string | undefined {
  const again = ranAgainFor.value === null ? '' : ' This search ran again.'
  switch (now) {
    case 'rebuilding': return 'The search index is rebuilding. Text searches can miss matches until it ends.'
    case 'failed': return `The search index rebuild failed. Text searches can miss matches.${again}`
    case 'failed-rerun-failed': return 'The search index rebuild failed, and this search could not run again.'
    case 'not-opened': return 'The search index could not be opened. Text searches find nothing.'
    case 'rerun-failed': return 'The search index for this page is rebuilt, but this search could not run again.'
    case 'finished': return `The search index for this page is rebuilt.${again}`
    case null: return was === 'rebuilding' ? 'The search index for this page is rebuilt.' : undefined
    // A search running again is said once it has answered.
    default: return undefined
  }
}
watch(shown, (now, was) => {
  announcement.value = spoken(now, was) ?? announcement.value
})
</script>

<template>
  <div
    :class="shown ? '' : 'contents'"
    @focusout="heldByFocus = false"
  >
    <!-- Outside the v-if, so the region is in the page before its first message, and apart from the text below, whose
         percentage would be read out at each step. -->
    <span
      class="sr-only"
      role="status"
      data-testid="search-index-note-status"
    >{{ announcement }}</span>
    <p
      v-if="shown"
      :id="SEARCH_INDEX_NOTE_ID"
      ref="note"
      class="flex items-start gap-2 text-xs text-fg-primary"
      data-testid="search-index-note"
      :data-state="shown"
    >
      <span
        v-if="shown === 'rebuilding' || shown === 'rerunning'"
        class="w-4 h-4 shrink-0 inline-flex items-center justify-center"
        aria-hidden="true"
      >
        <span class="w-3 h-3 rounded-full border-2 border-current border-t-transparent text-blue-700 dark:text-blue-300 animate-spin motion-reduce:animate-none" />
      </span>
      <CheckCircleIcon
        v-else-if="shown === 'finished'"
        class="w-4 h-4 shrink-0 text-emerald-700 dark:text-emerald-400"
        aria-hidden="true"
      />
      <ExclamationTriangleIcon
        v-else
        class="w-4 h-4 shrink-0 text-amber-700 dark:text-amber-400"
        aria-hidden="true"
      />
      <span class="min-w-0">
        <template v-if="shown === 'rebuilding'">
          The search index is rebuilding{{ tenths ? `, about ${tenths}% done` : ' and has just started' }}.
          Text searches can miss matches until it ends<template v-if="deleteAllHeld">, so “Delete all matching” waits for it</template>.
        </template>
        <template v-else-if="shown === 'rerunning'">
          The search index for this page is rebuilt. This search is running again<template v-if="deleteAllHeld">, and “Delete all matching” waits for it</template>.
        </template>
        <template v-else-if="shown === 'finished'">
          The search index for this page is rebuilt.<template v-if="ranAgainFor !== null"> This search ran again, so its results are up to date.</template>
        </template>
        <template v-else-if="shown === 'rerun-failed'">
          The search index for this page is rebuilt, but this search could not run{{ behind === query ? ' again' : '' }}, so matches can still be missing.<template v-if="deleteAllHeld"> “Delete all matching” waits until it does.</template>
        </template>
        <template v-else-if="shown === 'failed-rerun-failed'">
          The search index rebuild failed, and this search could not run{{ behind === query ? ' again' : '' }}, so matches can be missing.<template v-if="deleteAllHeld"> “Delete all matching” waits until it does.</template>
        </template>
        <template v-else-if="shown === 'not-opened'">
          The search index could not be opened, so text searches find nothing.
        </template>
        <template v-else>
          The search index rebuild failed, so text searches can miss matches.<template v-if="shown === 'failed-rerunning'"> This search is running again<template v-if="deleteAllHeld">, and “Delete all matching” waits for it</template>.</template>
        </template>
        {{ ' ' }}<NuxtLink
          v-if="kind || heldByFocus"
          to="/settings?section=database"
          class="font-medium text-emerald-700 dark:text-emerald-400 underline underline-offset-2 hover:decoration-2"
          data-testid="search-index-note-link"
        >{{ kind === 'failed' || kind === 'not-opened' ? 'See what to do in Settings' : 'See progress in Settings' }}</NuxtLink>
      </span>
    </p>
  </div>
</template>
