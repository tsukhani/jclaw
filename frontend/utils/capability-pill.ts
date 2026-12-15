/** The look ModelCapabilityPills shares with the media switches it renders. */
export type PillSize = 'sm' | 'md'

export function pillSizeCls(size: PillSize): string {
  return size === 'md' ? 'text-xs px-2.5 py-1.5 gap-1.5' : 'text-xs px-1.5 py-0.5 gap-1'
}

export function pillIconCls(size: PillSize): string {
  return size === 'md' ? 'w-3.5 h-3.5' : 'w-3 h-3'
}

export const PILL_OFF_CLS = 'text-neutral-600 dark:text-neutral-400 border-neutral-600/40 bg-transparent hover:bg-neutral-500/5'
