import { describe, expect, it } from 'vitest'
import { compactTime, fullTime } from '~/utils/compact-time'

const SGT = 'Asia/Singapore'
const NEW_YORK = 'America/New_York'
// 5 Dec 2026, 6 pm in Singapore.
const NOW = Date.parse('2026-12-05T10:00:00Z')

describe('compactTime (M1 D39)', () => {
  it('shows only the clock for a time earlier today', () => {
    expect(compactTime('2026-12-05T07:33:00Z', NOW, SGT)).toBe('3:33 pm')
    expect(compactTime('2026-12-05T01:05:00Z', NOW, SGT)).toBe('9:05 am')
  })

  it('never shows seconds, and drops the minutes of a time on the hour as the clock does', () => {
    expect(compactTime('2026-12-05T07:33:45Z', NOW, SGT)).toBe('3:33 pm')
    expect(compactTime('2026-12-05T07:00:00Z', NOW, SGT)).toBe('3 pm')
    expect(compactTime('2026-12-05T07:00:45Z', NOW, SGT)).toBe('3 pm')
  })

  it('adds the day and month for an earlier day this year', () => {
    expect(compactTime('2026-12-04T07:42:00Z', NOW, SGT)).toBe('4 Dec, 3:42 pm')
    expect(compactTime('2026-01-01T00:00:00Z', NOW, SGT)).toBe('1 Jan, 8 am')
  })

  it('shows the date alone, with its year, for an earlier year', () => {
    expect(compactTime('2025-12-04T07:42:00Z', NOW, SGT)).toBe('4 Dec 2025')
  })

  it('tells today from yesterday and this year from last at the zone\'s own midnight, not UTC\'s', () => {
    // 1 Jan 2027, 12:30 am in Singapore, still 31 Dec 2026 in UTC.
    const newYear = Date.parse('2026-12-31T16:30:00Z')
    expect(compactTime('2026-12-31T16:10:00Z', newYear, SGT)).toBe('12:10 am')
    expect(compactTime('2026-12-31T15:50:00Z', newYear, SGT)).toBe('31 Dec 2026')
    expect(compactTime('2026-12-31T15:50:00Z', newYear, 'UTC')).toBe('3:50 pm')
  })

  it('reads the day in the zone it is given', () => {
    // 10 pm on 4 Dec in New York is 11 am on 5 Dec in Singapore.
    expect(compactTime('2026-12-05T03:00:00Z', NOW, NEW_YORK)).toBe('4 Dec, 10 pm')
    expect(compactTime('2026-12-05T03:00:00Z', NOW, SGT)).toBe('11 am')
  })

  it('reads midnight as 12 am, and a year\'s last second and first second on either side of the year', () => {
    expect(compactTime('2026-12-04T16:00:00Z', NOW, SGT)).toBe('12 am')
    expect(compactTime('2025-12-31T15:59:59Z', NOW, SGT)).toBe('31 Dec 2025')
    expect(compactTime('2025-12-31T16:00:00Z', NOW, SGT)).toBe('1 Jan, 12 am')
  })

  it('echoes a time it cannot read', () => {
    expect(compactTime('not a time', NOW, SGT)).toBe('not a time')
    expect(compactTime('', NOW, SGT)).toBe('')
  })
})

describe('fullTime', () => {
  it('gives the weekday, the date and the clock with its seconds', () => {
    expect(fullTime('2026-12-05T07:39:05Z', SGT)).toBe('Sat 5 Dec 2026 · 3:39:05 pm')
  })

  it('reads the weekday in the zone it is given', () => {
    expect(fullTime('2026-12-05T03:00:00Z', NEW_YORK)).toBe('Fri 4 Dec 2026 · 10 pm')
  })

  it('echoes a time it cannot read', () => {
    expect(fullTime('not a time', SGT)).toBe('not a time')
  })
})
