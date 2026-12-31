export interface ClawdiaLook {
  src: string
  alt: string
  /** The size it is shown at, in CSS pixels. Art saved at twice this stays sharp on a high-density screen. */
  width: number
  height: number
}

export interface ClawdiaOccasion extends ClawdiaLook {
  /** The first and last day of each run, both included, as YYYY-MM-DD on the viewer's own calendar. */
  days: [from: string, until: string][]
}

export const EVERYDAY_CLAWDIA: ClawdiaLook = {
  src: '/clawdia-waving.webp',
  alt: 'Clawdia, the JClaw mascot, waving hello',
  width: 119,
  height: 128,
}

/**
 * World events Clawdia dresses up for. Where two overlap, the first listed shows.
 *
 * All but Christmas follow lunar calendars, so each year is listed by its published dates. Intl's Chinese calendar is
 * no substitute: it puts the 2027 new year a day late.
 */
export const CLAWDIA_OCCASIONS: ClawdiaOccasion[] = [
  {
    // New year's day is 2027-02-06, 2028-01-26 and 2029-02-13: the week before it, and the day after it unless that is Eid.
    days: [['2027-01-30', '2027-02-07'], ['2028-01-19', '2028-01-27'], ['2029-02-06', '2029-02-13']],
    src: '/clawdia-chinese-new-year.webp',
    alt: 'Clawdia, the JClaw mascot, in a red and gold Chinese New Year dress, holding a red envelope',
    width: 149,
    height: 160,
  },
  {
    // Ramadan and the first days of Eid al-Fitr, which the moon's sighting can move by a day.
    days: [
      ['2027-02-08', '2027-03-12'],
      ['2028-01-28', '2028-02-29'],
      ['2029-01-16', '2029-02-05'],
      ['2029-02-14', '2029-02-17'],
    ],
    src: '/clawdia-ramadan.webp',
    alt: 'Clawdia, the JClaw mascot, in an embroidered green dress and headscarf, waving and holding a lit lantern',
    width: 149,
    height: 160,
  },
  {
    // Diwali is 2027-10-29 (the 28th in Malaysia), 2028-10-17 and 2029-11-05: the week before it and two days after.
    days: [['2027-10-22', '2027-10-31'], ['2028-10-10', '2028-10-19'], ['2029-10-29', '2029-11-07']],
    src: '/clawdia-diwali.webp',
    alt: 'Clawdia, the JClaw mascot, in a pink and gold sari with flowers, waving and holding a lit oil lamp',
    width: 149,
    height: 160,
  },
  {
    days: [['2027-12-01', '2027-12-26'], ['2028-12-01', '2028-12-26'], ['2029-12-01', '2029-12-26']],
    src: '/clawdia-christmas.webp',
    alt: 'Clawdia, the JClaw mascot, in a red Santa dress and hat, waving and holding a gold Christmas ornament',
    width: 145,
    height: 160,
  },
  {
    // Avengers: Doomsday, in cinemas from 2026-12-18.
    days: [['2026-12-18', '2027-01-29']],
    src: '/clawdia-armored.webp',
    alt: 'Clawdia, the JClaw mascot, in armor and a green hooded cloak, raising a smoking goblet',
    width: 146,
    height: 160,
  },
]

export function clawdiaFor(date: Date): ClawdiaLook {
  // toISOString would give the UTC day, which is yesterday or tomorrow for part of the day in most time zones.
  const day = [
    date.getFullYear(),
    String(date.getMonth() + 1).padStart(2, '0'),
    String(date.getDate()).padStart(2, '0'),
  ].join('-')
  return CLAWDIA_OCCASIONS.find(o => o.days.some(([from, until]) => from <= day && day <= until)) ?? EVERYDAY_CLAWDIA
}
