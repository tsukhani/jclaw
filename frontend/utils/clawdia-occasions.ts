export interface ClawdiaLook {
  src: string
  alt: string
  /** The size it is shown at, in CSS pixels. Art saved at twice this stays sharp on a high-density screen. */
  width: number
  height: number
}

export interface ClawdiaOccasion extends ClawdiaLook {
  /** First and last day it shows, both included, as YYYY-MM-DD on the viewer's own calendar. */
  from: string
  until: string
}

export const EVERYDAY_CLAWDIA: ClawdiaLook = {
  src: '/clawdia-waving.webp',
  alt: 'Clawdia, the JClaw mascot, waving hello',
  width: 119,
  height: 128,
}

/** World events Clawdia dresses up for. Where two overlap, the first listed shows. */
export const CLAWDIA_OCCASIONS: ClawdiaOccasion[] = [
  {
    // Avengers: Doomsday, in cinemas from 2026-12-18.
    from: '2026-12-18',
    until: '2027-02-28',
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
  return CLAWDIA_OCCASIONS.find(o => o.from <= day && day <= o.until) ?? EVERYDAY_CLAWDIA
}
