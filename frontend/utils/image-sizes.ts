/**
 * v-image-sizes: holds the place of each image the element shows until its file arrives, at the size its page of
 * messages came with. A reply with no place held grew as each image landed, which moved the whole chat.
 */
import type { Directive } from 'vue'
import type { ImageSize, Message } from '~/types/api'

const sizes = new Map<string, ImageSize>()

/** Keeps the image sizes that came with `rows`, for as long as the tab is open. */
export function rememberImageSizes(rows: readonly Message[]) {
  for (const row of rows) {
    for (const [address, size] of Object.entries(row.imageSizes ?? {})) sizes.set(address, size)
  }
}

function sizeOf(img: HTMLImageElement): ImageSize | undefined {
  try {
    return sizes.get(decodeURIComponent(img.getAttribute('src') ?? ''))
  }
  catch {
    return undefined // a stray % in the address
  }
}

// The width counts the border here, so a small image kept at it would be drawn 2 px too narrow; and a photo stored
// sideways gives its two sides swapped. So the size only holds the place, and the file decides once it is there.
function letGo(e: Event) {
  const img = e.currentTarget as HTMLImageElement
  img.removeAttribute('width')
  img.removeAttribute('height')
}

function holdPlaces(root: HTMLElement) {
  for (const img of root.querySelectorAll('img')) {
    if (img.hasAttribute('width') || img.hasAttribute('height')) continue
    const size = sizeOf(img)
    // One that has loaded sends no more events to let go of its size on.
    if (!size || img.naturalWidth > 0) continue
    img.width = size.width
    img.height = size.height
    img.addEventListener('load', letGo, { once: true })
    img.addEventListener('error', letGo, { once: true })
  }
}

export const vImageSizes: Directive<HTMLElement, void> = {
  mounted: holdPlaces,
  updated: holdPlaces,
}
