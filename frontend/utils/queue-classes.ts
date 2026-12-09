/** The Queue section's subpanel header (M1-12) and its disclosure button, which every subpanel shares, Side's too. */
export const subHead = 'flex items-center gap-1 h-7 pl-1.5 pr-2 mt-1'
export const subBtn = 'flex flex-1 min-w-0 items-center gap-1.5 h-7 px-1.5 rounded-md text-left text-xs uppercase tracking-wider font-medium text-fg-muted hover:text-fg-strong hover:bg-muted focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong'
/** A Queue item's row (M1-14), as a waiting, interrupted or side item lays it out. */
export const itemRow = 'relative flex gap-1 rounded-md pl-1 pr-1.5 py-1.5'
/**
 * An item's focusable time (F19), 24 px tall with the ring inside. Its -ml-1 lines its text up with the column, and
 * metaLine's -ml-1 pl-1 moves the truncating line's clip edge (its padding edge) out with it, so neither clips the ring.
 */
export const metaTrigger = 'inline-flex items-center h-6 px-1 -ml-1 rounded-md focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-fg-strong'
export const metaLine = '-ml-1 pl-1 min-w-0 truncate text-xs text-fg-muted'
