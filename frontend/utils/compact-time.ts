import { formatDateTime } from '~/utils/schedule'

const ymd = (ms: number, zone: string | null) => new Intl.DateTimeFormat('en-CA', {
  year: 'numeric', month: '2-digit', day: '2-digit', ...(zone ? { timeZone: zone } : {}),
}).format(new Date(ms))

// formatDateTime keeps non-zero seconds, and so ":00" minutes before them; the compact forms show neither.
const compactClock = (clock: string) => clock.replace(/^(\d{1,2})(?::(\d{2}))?(?::\d{2})?/, (_m, h: string, m?: string) =>
  m && m !== '00' ? `${h}:${m}` : h)

/**
 * The compact form of a time in a list (M1 D39): today "3:42 pm", earlier this year "4 Dec, 3:42 pm", an earlier year
 * "4 Dec 2025". A null zone is the browser's.
 */
export function compactTime(iso: string, nowMs: number, zone: string | null = null): string {
  const at = Date.parse(iso)
  if (!Number.isFinite(at)) return iso
  const clock = compactClock(formatDateTime(iso, zone).split(' · ')[1] ?? '')
  const day = ymd(at, zone)
  const today = ymd(nowMs, zone)
  if (day === today) return clock
  const opts = zone ? { timeZone: zone } : {}
  const date = new Date(at)
  if (day.slice(0, 4) === today.slice(0, 4)) {
    return `${date.toLocaleDateString('en-GB', { day: 'numeric', month: 'short', ...opts })}, ${clock}`
  }
  return date.toLocaleDateString('en-GB', { day: 'numeric', month: 'short', year: 'numeric', ...opts })
}

/** The whole time a tooltip gives: "Fri 5 Dec 2026 · 3:39:05 pm". */
export function fullTime(iso: string, zone: string | null = null): string {
  const at = Date.parse(iso)
  if (!Number.isFinite(at)) return iso
  const weekday = new Date(at).toLocaleDateString('en-GB', { weekday: 'short', ...(zone ? { timeZone: zone } : {}) })
  return `${weekday} ${formatDateTime(iso, zone)}`
}
