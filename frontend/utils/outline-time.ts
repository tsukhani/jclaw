import { formatDateTime } from '~/utils/schedule'

// The outline's times (M1 D39, VA6, F13), all in the zone Settings shows times in (JCLAW-438). `now` is a parameter so a
// caller's clock decides what "today" and "this year" are.

function parts(iso: string, zone: string) {
  const fields = new Intl.DateTimeFormat('en-GB', {
    timeZone: zone, year: 'numeric', month: 'short', day: 'numeric', hour: 'numeric', minute: '2-digit', hour12: true,
  }).formatToParts(new Date(iso))
  const part = (type: Intl.DateTimeFormatPartTypes) => fields.find(p => p.type === type)?.value ?? ''
  return { year: part('year'), month: part('month'), day: part('day'), hour: part('hour'), minute: part('minute'), period: part('dayPeriod').toLowerCase() }
}

const dayKey = (iso: string, zone: string) => {
  const p = parts(iso, zone)
  return `${p.year}-${p.month}-${p.day}`
}

/** Whether two instants fall on one day in `zone`. */
export function sameDay(a: string, b: string, zone: string): boolean {
  return dayKey(a, zone) === dayKey(b, zone)
}

/** "9:44 am": the minute always shows, so the times line up as a column. */
export function zonedClock(iso: string, zone: string): string {
  const p = parts(iso, zone)
  return `${p.hour}:${p.minute} ${p.period}`
}

/** "4 Dec", "4 Dec 2025" for an earlier year, and nothing for today: the day a group's meta line states. */
export function dayLabel(iso: string, zone: string, now: Date): string {
  const p = parts(iso, zone)
  const today = parts(now.toISOString(), zone)
  if (p.year === today.year && p.month === today.month && p.day === today.day) return ''
  return p.year === today.year ? `${p.day} ${p.month}` : `${p.day} ${p.month} ${p.year}`
}

/**
 * A group's days, from its first prompt to its last: one day as {@link dayLabel} says it, else "4–5 Dec", "30 Nov – 2 Dec",
 * or "30 Dec 2025 – 2 Jan" across years, each year shown only where it is not this one.
 */
export function dayRange(first: string, last: string, zone: string, now: Date): string {
  if (sameDay(first, last, zone)) return dayLabel(first, zone, now)
  const a = parts(first, zone)
  const b = parts(last, zone)
  const thisYear = parts(now.toISOString(), zone).year
  const endYear = b.year === thisYear ? '' : ` ${b.year}`
  if (a.year !== b.year) return `${a.day} ${a.month} ${a.year} – ${b.day} ${b.month}${endYear}`
  if (a.month === b.month) return `${a.day}–${b.day} ${b.month}${endYear}`
  return `${a.day} ${a.month} – ${b.day} ${b.month}${endYear}`
}

/** D39's compact form with its day: "5 Dec, 9:44 am", or "4 Dec 2025" for an earlier year, whose time is dropped. */
export function dayClock(iso: string, zone: string, now: Date): string {
  const p = parts(iso, zone)
  if (p.year !== parts(now.toISOString(), zone).year) return `${p.day} ${p.month} ${p.year}`
  return `${p.day} ${p.month}, ${zonedClock(iso, zone)}`
}

/**
 * D39's compact form as the outline writes it: the clock alone today, else {@link dayClock}. Not compactTime, whose name
 * Nuxt auto-imports from compact-time.ts: that one drops a zero minute ("3 pm"), and the outline's lines show "3:00 pm".
 */
export function outlineCompactTime(iso: string, zone: string, now: Date): string {
  return sameDay(iso, now.toISOString(), zone) ? zonedClock(iso, zone) : dayClock(iso, zone, now)
}

/** A prompt line's time: the clock alone on the day its group's meta line states, its own day on any other (F13). */
export function promptTime(iso: string, groupStart: string, zone: string, now: Date): string {
  return sameDay(iso, groupStart, zone) ? zonedClock(iso, zone) : dayClock(iso, zone, now)
}

/**
 * The time a preview, a tooltip and an accessible description give: "Sat 5 Dec 2026 · 9:44 am", formatDateTime's form.
 * A null zone is the browser's.
 */
export function fullTime(iso: string, zone: string | null): string {
  const at = Date.parse(iso)
  if (!Number.isFinite(at)) return iso
  const weekday = new Date(at).toLocaleDateString('en-GB', { weekday: 'short', ...(zone ? { timeZone: zone } : {}) })
  return `${weekday} ${formatDateTime(iso, zone)}`
}

/**
 * The ISO value a `time` element carries, with its offset written out. The server's instants keep microseconds, and
 * HTML's date-time takes at most three fractional digits.
 */
export function isoWithOffset(iso: string): string {
  return iso.replace(/(\.\d{3})\d+/, '$1').replace(/Z$/, '+00:00')
}
