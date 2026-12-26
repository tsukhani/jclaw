import { onMounted, ref, shallowRef, type Ref, type ShallowRef } from 'vue'
import { UNKNOWN_SEARCH_INDEX, type SearchIndexState } from '~/utils/search-index'

/**
 * How far the search index's rebuild has got, as the caller has heard: read when it mounts and on each reconnect of the
 * event stream, which replays nothing, and followed through the `search.index` events in between. A failed read keeps the
 * last state known. Every caller starts at UNKNOWN, so none takes what an earlier page heard for the state before a change.
 */
export function useSearchIndex(): {
  index: Readonly<ShallowRef<SearchIndexState>>
  /** Whether an event brought `index`, so what it says has only just come about; a read can answer with old news. */
  byEvent: Readonly<Ref<boolean>>
  /** False when the server's answer could not be read. */
  read: () => Promise<boolean>
} {
  const index = shallowRef(UNKNOWN_SEARCH_INDEX)
  const byEvent = ref(false)
  const reads = useLatestRequest()
  const { onEvent, onOpen } = useEventBus()

  async function read() {
    const request = reads.begin()
    try {
      const state = await $fetch<SearchIndexState>('/api/search/index')
      if (reads.isCurrent(request)) {
        byEvent.value = false
        index.value = state
      }
      return true
    }
    catch {
      // The next event or reconnect brings the whole state.
      return false
    }
  }

  onEvent('search.index', (data) => {
    // An answer still on its way could be older than this event, and any news after it comes as another one.
    reads.begin()
    byEvent.value = true
    index.value = data as SearchIndexState
  })
  onOpen(() => {
    void read()
  })
  onMounted(() => {
    void read()
  })
  return { index, byEvent, read }
}
