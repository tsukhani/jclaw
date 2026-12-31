import { existsSync } from 'node:fs'
import { join } from 'node:path'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { CLAWDIA_OCCASIONS, EVERYDAY_CLAWDIA, clawdiaFor } from '~/utils/clawdia-occasions'

const listed = [...CLAWDIA_OCCASIONS]

describe('clawdiaFor', () => {
  beforeEach(() => {
    // Off UTC on both sides of midnight, so a day read in UTC fails here on a build server that runs in UTC too.
    vi.stubEnv('TZ', 'Asia/Kuala_Lumpur')
    const art = { alt: '', width: 1, height: 1 }
    CLAWDIA_OCCASIONS.splice(0, Infinity,
      { ...art, src: '/film.webp', days: [['2030-12-18', '2031-02-28'], ['2032-05-01', '2032-05-02']] },
      { ...art, src: '/new-year.webp', days: [['2030-12-31', '2031-03-01']] })
  })

  afterEach(() => {
    vi.unstubAllEnvs()
    CLAWDIA_OCCASIONS.splice(0, Infinity, ...listed)
  })

  it.each([
    ['the last moment before the first day', [2030, 11, 17, 23, 59], EVERYDAY_CLAWDIA.src],
    ['the first moment of the first day', [2030, 11, 18, 0, 0], '/film.webp'],
    ['a day two occasions share', [2031, 0, 1, 12, 0], '/film.webp'],
    ['the last moment of the last day', [2031, 1, 28, 23, 59], '/film.webp'],
    ['the first moment after the last day', [2031, 2, 1, 0, 0], '/new-year.webp'],
    ['a later run of the same occasion', [2032, 4, 1, 12, 0], '/film.webp'],
    ['the same season a year later', [2031, 11, 25, 12, 0], EVERYDAY_CLAWDIA.src],
  ] as const)('on %s shows the right picture', (_when, [year, month, day, hour, minute], src) => {
    expect(clawdiaFor(new Date(year, month, day, hour, minute)).src).toBe(src)
  })
})

describe('the occasion list', () => {
  it.each([EVERYDAY_CLAWDIA, ...listed])('ships the picture $src', ({ src }) => {
    expect(existsSync(join(import.meta.dirname, '..', 'public', src))).toBe(true)
  })

  it.each(listed)('gives $src real dates in order', ({ days }) => {
    for (const day of days.flat()) expect(new Date(`${day}T00:00:00Z`).toISOString().slice(0, 10)).toBe(day)
    expect(days.flat()).toEqual(days.flat().toSorted())
  })

  it('has no two occasions on one day', () => {
    const runs = listed.flatMap(o => o.days).toSorted(([a], [b]) => a.localeCompare(b))
    for (const [i, [from]] of runs.slice(1).entries()) expect(from > runs[i]![1], `${from} starts after ${runs[i]![1]}`).toBe(true)
  })

  // The published dates. Eid al-Fitr is listed on both days the moon's sighting can give, and Diwali 2027 as in Malaysia too.
  it.each([
    ['/clawdia-chinese-new-year.webp', ['2027-02-06', '2028-01-26', '2029-02-13']],
    ['/clawdia-ramadan.webp', ['2027-02-08', '2027-03-09', '2027-03-10', '2028-01-28', '2028-02-26', '2028-02-27', '2029-01-16', '2029-02-14', '2029-02-15']],
    ['/clawdia-diwali.webp', ['2027-10-28', '2027-10-29', '2028-10-17', '2029-11-05']],
    ['/clawdia-christmas.webp', ['2027-12-25', '2028-12-25', '2029-12-25']],
  ])('shows %s on the days it is for', (src, days) => {
    expect(days.map(day => clawdiaFor(new Date(`${day}T12:00:00`)).src)).toEqual(days.map(() => src))
  })
})
