import { describe, it, expect } from 'vitest'
import { zonedClock, dayClock, dayLabel, dayRange, fullTime, isoWithOffset, outlineCompactTime, promptTime, sameDay } from '~/utils/outline-time'
import { attachmentsLabel, promptFirstWords, promptLine, queuedUntil, sentAt } from '~/utils/outline-prompt'
import type { OutlinePrompt } from '~/types/api'

// Kuala Lumpur is UTC+8, so an instant's UTC day and its day in the zone differ for the first eight hours of a UTC day.
const KL = 'Asia/Kuala_Lumpur'
// 2:00 pm on Sat 5 Dec 2026 in KL.
const NOW = new Date('2026-12-05T06:00:00Z')

function prompt(fields: Partial<OutlinePrompt>): OutlinePrompt {
  return { id: 1, row: 1, createdAt: '2026-12-05T01:44:00Z', receivedAt: null, line: 'Why does the webhook 404?', text: 'Why does the webhook 404?', attachments: [], ...fields }
}

describe('outline times (M1 D39)', () => {
  it('writes the clock with its minute always, in the zone given', () => {
    expect(zonedClock('2026-12-05T01:44:00Z', KL)).toBe('9:44 am')
    expect(zonedClock('2026-12-05T01:00:00Z', KL)).toBe('9:00 am')
    expect(zonedClock('2026-12-05T04:05:00Z', KL)).toBe('12:05 pm')
    expect(zonedClock('2026-12-04T16:00:00Z', KL)).toBe('12:00 am')
    expect(zonedClock('2026-12-05T01:44:00Z', 'UTC')).toBe('1:44 am')
  })

  it('never shows seconds in the compact form', () => {
    expect(zonedClock('2026-12-05T01:44:59Z', KL)).toBe('9:44 am')
  })

  it('tells days apart in the zone, not in UTC', () => {
    expect(sameDay('2026-12-04T17:00:00Z', '2026-12-05T01:44:00Z', KL)).toBe(true)
    expect(sameDay('2026-12-04T17:00:00Z', '2026-12-05T01:44:00Z', 'UTC')).toBe(false)
    expect(sameDay('2026-12-04T15:59:00Z', '2026-12-04T16:00:00Z', KL)).toBe(false)
  })

  it('states no day for today, the day for earlier this year, and the year for an earlier one', () => {
    expect(dayLabel('2026-12-05T01:44:00Z', KL, NOW)).toBe('')
    expect(dayLabel('2026-12-04T07:42:00Z', KL, NOW)).toBe('4 Dec')
    expect(dayLabel('2025-12-04T07:42:00Z', KL, NOW)).toBe('4 Dec 2025')
  })

  it('writes a span of days once, the year only where it is not this one', () => {
    expect(dayRange('2026-12-05T01:00:00Z', '2026-12-05T05:00:00Z', KL, NOW)).toBe('')
    expect(dayRange('2026-12-04T01:00:00Z', '2026-12-04T05:00:00Z', KL, NOW)).toBe('4 Dec')
    expect(dayRange('2026-12-04T01:00:00Z', '2026-12-05T05:00:00Z', KL, NOW)).toBe('4–5 Dec')
    expect(dayRange('2026-11-30T01:00:00Z', '2026-12-02T05:00:00Z', KL, NOW)).toBe('30 Nov – 2 Dec')
    expect(dayRange('2025-12-30T01:00:00Z', '2026-01-02T05:00:00Z', KL, NOW)).toBe('30 Dec 2025 – 2 Jan')
    expect(dayRange('2025-11-03T01:00:00Z', '2025-11-04T05:00:00Z', KL, NOW)).toBe('3–4 Nov 2025')
  })

  it('gives the compact time its day before today, and drops the time for an earlier year', () => {
    expect(outlineCompactTime('2026-12-05T07:42:00Z', KL, NOW)).toBe('3:42 pm')
    expect(outlineCompactTime('2026-12-04T07:42:00Z', KL, NOW)).toBe('4 Dec, 3:42 pm')
    expect(outlineCompactTime('2025-12-04T07:42:00Z', KL, NOW)).toBe('4 Dec 2025')
    expect(dayClock('2026-12-05T01:44:00Z', KL, NOW)).toBe('5 Dec, 9:44 am')
    expect(dayClock('2025-12-04T07:42:00Z', KL, NOW)).toBe('4 Dec 2025')
  })

  it('shows a prompt the clock alone on its group\'s first day and its own day on a later one (F13)', () => {
    const start = '2026-12-04T01:00:00Z'
    expect(promptTime('2026-12-04T07:42:00Z', start, KL, NOW)).toBe('3:42 pm')
    expect(promptTime('2026-12-05T01:44:00Z', start, KL, NOW)).toBe('5 Dec, 9:44 am')
  })

  it('writes the full time as the settings pages do, with its weekday', () => {
    expect(fullTime('2026-12-05T01:44:00Z', KL)).toBe('Sat 5 Dec 2026 · 9:44 am')
    expect(fullTime('2026-12-05T01:44:12Z', KL)).toBe('Sat 5 Dec 2026 · 9:44:12 am')
  })

  it('reads the full time\'s weekday in the zone it is given', () => {
    expect(fullTime('2026-12-05T03:00:00Z', 'America/New_York')).toBe('Fri 4 Dec 2026 · 10 pm')
  })

  it('echoes a full time it cannot read', () => {
    expect(fullTime('not a time', KL)).toBe('not a time')
  })

  it('gives a time element its offset and at most the milliseconds HTML\'s date-time allows', () => {
    expect(isoWithOffset('2026-12-05T01:44:00Z')).toBe('2026-12-05T01:44:00+00:00')
    expect(isoWithOffset('2026-12-05T01:44:00.123Z')).toBe('2026-12-05T01:44:00.123+00:00')
    expect(isoWithOffset('2026-12-05T01:44:00.1234Z')).toBe('2026-12-05T01:44:00.123+00:00')
    expect(isoWithOffset('2026-12-05T01:44:00.123456Z')).toBe('2026-12-05T01:44:00.123+00:00')
  })
})

describe('outline prompts (M1 D34, D38, D40)', () => {
  it('names an attachments-only prompt by its count', () => {
    expect(attachmentsLabel(1)).toBe('1 attachment')
    expect(attachmentsLabel(2)).toBe('2 attachments')
    expect(promptLine(prompt({ line: '', text: '', attachments: ['a.png', 'b.md'] }))).toBe('2 attachments')
    expect(promptLine(prompt({ line: 'ok' }))).toBe('ok')
  })

  it('takes a queued prompt\'s time from when it arrived', () => {
    expect(sentAt(prompt({ receivedAt: '2026-12-05T01:40:00Z' }))).toBe('2026-12-05T01:40:00Z')
    expect(sentAt(prompt({}))).toBe('2026-12-05T01:44:00Z')
  })

  it('says when a queued prompt ran once it waited a minute, and nothing short of one', () => {
    expect(queuedUntil(prompt({ receivedAt: '2026-12-05T01:43:00Z' }), KL)).toBe('Queued until 9:44 am')
    expect(queuedUntil(prompt({ receivedAt: '2026-12-05T01:43:00.001Z' }), KL)).toBe('')
    expect(queuedUntil(prompt({}), KL)).toBe('')
    expect(queuedUntil(prompt({ receivedAt: '2026-12-04T15:59:00Z' }), KL)).toBe('Queued until Sat 5 Dec 2026 · 9:44 am')
  })

  it('names a jump\'s prompt by its first eight words', () => {
    expect(promptFirstWords(prompt({ line: 'one two three four five six seven eight' }))).toBe('one two three four five six seven eight')
    expect(promptFirstWords(prompt({ line: 'one two three four five six seven eight nine' }))).toBe('one two three four five six seven eight…')
    expect(promptFirstWords(prompt({ line: '', attachments: ['a.png'] }))).toBe('1 attachment')
  })
})
