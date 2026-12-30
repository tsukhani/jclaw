import { useDebounceFn } from '@vueuse/core'

export const LIVE_REFRESH_MAX_WAIT_MS = 2000

/**
 * For events to call: runs `refresh` once `quietMs` have passed without one, so a burst costs one refresh, and at least
 * every {@link LIVE_REFRESH_MAX_WAIT_MS} while they keep coming, or a busy JClaw would never refresh the page (JF-1773).
 */
export function useLiveRefresh(refresh: () => void, quietMs: number): () => void {
  const schedule = useDebounceFn(refresh, quietMs, { maxWait: LIVE_REFRESH_MAX_WAIT_MS })
  onScopeDispose(schedule.cancel)
  return () => void schedule()
}
