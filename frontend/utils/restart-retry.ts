/**
 * How long to wait before reconnecting while JClaw restarts, or null when it is not restarting. While `jclaw.sh restart`
 * runs, its narrator stands in on JClaw's port and answers every route but the restart progress with 503 `restarting`
 * and a `Retry-After` (`RestartNarrator`); JClaw is back on the first answer after that, so a reconnect backing off
 * through the outage can wait up to a minute past it (JF-1187).
 */
export async function restartRetryDelay(): Promise<number | null> {
  try {
    const res = await $fetch.raw<{ code?: string }>('/api/status', { retry: 0, timeout: 4000, ignoreResponseError: true })
    if (res.status !== 503 || res._data?.code !== 'restarting') return null
    const seconds = Number(res.headers.get('Retry-After'))
    return Number.isFinite(seconds) && seconds > 0 ? Math.min(seconds, 60) * 1000 : 5000
  }
  catch {
    return null
  }
}
