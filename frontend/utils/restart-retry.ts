/**
 * How long after the narrator's last `restarting` answer a probe that gets no answer from JClaw still means the restart:
 * the narrator stops before the new JVM listens, a gap measured at 5 s and 8 s on 2026-12-16.
 */
const BOOT_GAP_MS = 30_000
/** The new JVM listens at any moment in that gap, and a refused connection costs nothing. */
const BOOT_GAP_RETRY_MS = 1000

let restartingAt = Number.NEGATIVE_INFINITY

function inBootGap() {
  return Date.now() - restartingAt < BOOT_GAP_MS
}

/**
 * How long to wait before reconnecting while JClaw restarts, or null when it is not restarting. While `jclaw.sh restart`
 * runs, its narrator stands in on JClaw's port and answers every route but the restart progress with 503 `restarting`
 * and a `Retry-After` (`RestartNarrator`); JClaw is back on the first answer after that, so a reconnect backing off
 * through the outage can wait up to a minute past it (JF-1187).
 */
export async function restartRetryDelay(): Promise<number | null> {
  let res
  try {
    res = await $fetch.raw<{ code?: string }>('/api/status', { retry: 0, timeout: 4000, ignoreResponseError: true })
  }
  catch {
    return inBootGap() ? BOOT_GAP_RETRY_MS : null
  }
  // A proxy in front of JClaw answers that gap with 502 or 504.
  if ((res.status === 502 || res.status === 504) && inBootGap()) return BOOT_GAP_RETRY_MS
  if (res.status !== 503 || res._data?.code !== 'restarting') return null
  restartingAt = Date.now()
  const seconds = Number(res.headers.get('Retry-After'))
  return Number.isFinite(seconds) && seconds > 0 ? Math.min(seconds, 60) * 1000 : 5000
}
