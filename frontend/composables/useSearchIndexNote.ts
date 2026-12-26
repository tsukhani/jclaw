import { computed, nextTick, ref, watch, type Ref } from 'vue'
import type { ApiErrorDetails } from '~/types/api'
import { DELETE_REFUSED, deleteAllWaits, SEARCH_INDEX_NOTE_ID, type SearchNoteState } from '~/utils/search-index'

/** What SearchIndexNote exposes to its page. */
export interface SearchIndexNoteHandle {
  shown: SearchNoteState | null
  /** Reads the index's state again; false when it could not. */
  read: () => Promise<boolean>
}

/** A page's side of the SearchIndexNote under its filter bar, which takes `searchNote` as its template ref. */
export function useSearchIndexNote(filterBar: Readonly<Ref<{ focusQuery: () => void } | null>>) {
  const searchNote = ref<SearchIndexNoteHandle | null>(null)
  const shown = computed(() => searchNote.value?.shown ?? null)
  const searchDescribedBy = computed(() => shown.value ? SEARCH_INDEX_NOTE_ID : undefined)
  const deleteAllWait = computed(() => deleteAllWaits(shown.value))

  /** Where focus goes when the control that held it leaves the page: the search box, which the note describes. */
  function focusSearch() {
    void nextTick(() => filterBar.value?.focusQuery())
  }

  /** What to run once a "Delete all matching" has failed with `error`; `reload` reads the page's rows again. */
  function afterFailedDelete(error: Ref<ApiErrorDetails | null>, reload: () => Promise<void>) {
    const refused = () => error.value?.code === DELETE_REFUSED
    // The refusal says that the index is being rebuilt, so it goes once that is no longer so.
    watch(shown, (_now, was) => {
      if (was === 'rebuilding' && refused()) error.value = null
    })
    return async () => {
      if (!refused()) return
      const heard = await searchNote.value?.read()
      // A rebuild still running shows the note, which has the page search again at its end. One that is over by now would
      // leave the short list on screen, under a refusal that says it still runs.
      if (shown.value !== 'rebuilding') {
        if (heard) error.value = null
        await reload()
      }
      focusSearch()
    }
  }

  return { searchNote, searchDescribedBy, deleteAllWait, focusSearch, afterFailedDelete }
}
