import type { Ref } from 'vue'
import type { BotOffline } from '~/types/api'

const REFRESH_MS = 15_000

/**
 * Re-reads a channel's {@code bindings} from {@code url} every 15 s while one of its bots is offline, so the page says
 * when JClaw has connected it again. With every bot connected it reads nothing.
 */
export function useOfflineBotRefresh<T extends { offline?: BotOffline | null }>(
  url: string,
  bindings: Ref<T[] | null | undefined>,
) {
  // Not Nuxt's refresh(): a failed one resets the list to its default, which empties the page and ends these reads.
  async function read() {
    const shown = bindings.value
    try {
      const fresh = await $fetch<T[]>(url, { retry: 0, timeout: REFRESH_MS })
      // A list that a save has read since is newer than this one.
      if (bindings.value === shown) bindings.value = fresh
    }
    catch { /* keep the last good list, and ask again */ }
  }

  const anyOffline = computed(() => bindings.value?.some(b => b.offline) ?? false)

  let timer: ReturnType<typeof setInterval> | null = null
  function stop() {
    if (timer) clearInterval(timer)
    timer = null
  }
  watch(anyOffline, (offline) => {
    stop()
    if (offline) timer = setInterval(() => void read(), REFRESH_MS)
  }, { immediate: true })
  onBeforeUnmount(stop)
}
