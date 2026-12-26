import type { Ref } from 'vue'
import type { BotOffline } from '~/types/api'

const REFRESH_MS = 15_000

/**
 * Re-reads a channel page's bindings every 15 s while one of its bots is offline, so its card says when JClaw has
 * connected it again. With every bot connected it reads nothing.
 */
export function useOfflineBotRefresh(
  bindings: Ref<{ offline?: BotOffline | null }[] | null | undefined>,
  refresh: () => unknown,
) {
  const anyOffline = computed(() => bindings.value?.some(b => b.offline) ?? false)

  let timer: ReturnType<typeof setInterval> | null = null
  function stop() {
    if (timer) clearInterval(timer)
    timer = null
  }
  watch(anyOffline, (offline) => {
    stop()
    if (offline) timer = setInterval(() => refresh(), REFRESH_MS)
  }, { immediate: true })
  onBeforeUnmount(stop)
}
