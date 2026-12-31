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
      { ...art, src: '/film.webp', from: '2030-12-18', until: '2031-02-28' },
      { ...art, src: '/new-year.webp', from: '2030-12-31', until: '2031-03-01' })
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
    ['the same season a year later', [2031, 11, 25, 12, 0], EVERYDAY_CLAWDIA.src],
  ] as const)('on %s shows the right picture', (_when, [year, month, day, hour, minute], src) => {
    expect(clawdiaFor(new Date(year, month, day, hour, minute)).src).toBe(src)
  })
})

describe('the occasion list', () => {
  it.each([EVERYDAY_CLAWDIA, ...listed])('ships the picture $src', ({ src }) => {
    expect(existsSync(join(import.meta.dirname, '..', 'public', src))).toBe(true)
  })

  it.each(listed)('gives $src real dates in order', ({ from, until }) => {
    for (const day of [from, until]) expect(new Date(`${day}T00:00:00Z`).toISOString().slice(0, 10)).toBe(day)
    expect(from <= until).toBe(true)
  })
})
