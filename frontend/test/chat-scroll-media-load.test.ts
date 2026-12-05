import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import { defineComponent, h, nextTick, ref } from 'vue'
import ChatGeneratedImage from '~/components/chat/ChatGeneratedImage.vue'
import ChatGeneratedVideo from '~/components/chat/ChatGeneratedVideo.vue'
import { useChatScroll, type UseChatScroll } from '~/composables/useChatScroll'
import type { MessageAttachment } from '~/types/api'
import type { VideoJobStatus } from '~/utils/video-job'

// A generated image or video has no size reserved for it, so it grows a finished reply once its bytes arrive: after the
// end-of-turn follow, with no turn streaming. These tests hold the real cards in the chat's list as the page does and
// fire the browser's events on their media.

const IMAGE: MessageAttachment = {
  uuid: 'img1', kind: 'IMAGE', sizeBytes: 12345, originalFilename: 'generated.png', mimeType: 'image/png',
  generated: true, generationMetadata: JSON.stringify({ prompt: 'a red bicycle' }),
}
const VIDEO: MessageAttachment = {
  uuid: 'vid1', kind: 'VIDEO', sizeBytes: 999, originalFilename: 'clip.mp4', mimeType: 'video/mp4',
  generated: true, generationJobId: 7, generationMetadata: JSON.stringify({ prompt: 'a spinning top' }),
}
const VIDEO_READY: VideoJobStatus = { id: 7, state: 'SUCCEEDED', resultAttachmentUuid: 'vid1' }

let rafQueue: FrameRequestCallback[] = []
let observeResize: (targets: Element[]) => void = () => {}
let wrapper: VueWrapper | null = null

function flushRaf() {
  const pending = rafQueue
  rafQueue = []
  for (const cb of pending) cb(0)
}

beforeEach(() => {
  rafQueue = []
  vi.stubGlobal('requestAnimationFrame', (cb: FrameRequestCallback) => rafQueue.push(cb))
  vi.stubGlobal('cancelAnimationFrame', vi.fn())
  vi.stubGlobal('ResizeObserver', class {
    constructor(callback: (entries: Array<{ target: Element }>) => void) {
      observeResize = targets => callback(targets.map(target => ({ target })))
    }

    observe() {}
    unobserve() {}
    disconnect() {}
  })
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = null
  vi.unstubAllGlobals()
})

/** As a browser does: scrollTop cannot pass the last position the list can reach. */
function layOut(list: HTMLElement, box: { top: number, height: number, client: number }) {
  Object.defineProperty(list, 'scrollTop', {
    configurable: true,
    get: () => box.top,
    set: (v: number) => { box.top = Math.max(0, Math.min(v, box.height - box.client)) },
  })
  Object.defineProperty(list, 'scrollHeight', { configurable: true, get: () => box.height })
  Object.defineProperty(list, 'clientHeight', { configurable: true, get: () => box.client })
}

/**
 * The chat's list once a reply holding a card, a generated image and a generated video has ended and endTurn followed it
 * to the bottom. The card's toggle stops its click, as a row's own handler may.
 */
async function finishedReply() {
  let api!: UseChatScroll
  wrapper = mount(defineComponent({
    setup() {
      api = useChatScroll(ref(false), ref(''))
      return () => h('div', { ref: api.messagesEl }, [h('div', [
        h('button', { type: 'button', class: 'card', onClick: (e: Event) => e.stopPropagation() }, 'Thinking'),
        h(ChatGeneratedImage, { att: IMAGE, deleted: false }),
        h(ChatGeneratedVideo, { att: VIDEO, jobStatus: VIDEO_READY, deleted: false }),
      ])])
    },
  }), { attachTo: document.body })
  await nextTick()
  const list = api.messagesEl.value!
  const content = list.firstElementChild!
  const box = { top: 800, height: 1000, client: 200 }
  layOut(list, box)
  list.dispatchEvent(new Event('scroll'))
  api.followToBottom()
  flushRaf()
  /**
   * The media's bytes arrive and grow the rows by `px`. The browser may lay the media out at its size, and report the
   * growth, before the event fires (a large image's header arrives first) or after it.
   */
  const arrive = (media: Element, event: string, px: number, observed: 'before' | 'after' = 'before') => {
    box.height += px
    if (observed === 'before') observeResize([content])
    media.dispatchEvent(new Event(event))
    flushRaf()
    if (observed === 'after') observeResize([content])
  }
  /** The reader opens the card in place: it grows the rows by `px` below the view, with no scroll event. */
  const openCard = (px: number) => {
    list.querySelector<HTMLElement>('.card')!.click()
    box.height += px
    observeResize([content])
  }
  /** The reader wheels to `top`. */
  const wheelTo = (top: number) => {
    list.dispatchEvent(new WheelEvent('wheel', { deltaY: top - box.top }))
    box.top = top
    list.dispatchEvent(new Event('scroll'))
  }
  const img = list.querySelector('img')!
  const video = list.querySelector('video')!
  return { api, box, list, content, img, video, arrive, openCard, wheelTo }
}

describe('media that loads in the chat\'s list outside a turn', () => {
  it('follows a reader at the bottom down to an image that loads after the end-of-turn follow', async () => {
    for (const observed of ['before', 'after'] as const) {
      const { api, box, img, arrive } = await finishedReply()
      arrive(img, 'load', 300, observed)
      expect(box.top, `growth observed ${observed} the load`).toBe(1100)
      expect(api.scrolledAway.value, `growth observed ${observed} the load`).toBe(false)
      wrapper!.unmount()
      wrapper = null
    }
  })

  it('follows a reader at the bottom down to a video once its metadata gives it its size', async () => {
    const { box, video, arrive } = await finishedReply()
    arrive(video, 'loadedmetadata', 52)
    expect(box.top).toBe(852)
  })

  it('follows a conversation opened at its bottom down through each image and video as it loads', async () => {
    const { api, box, img, video, arrive } = await finishedReply()
    api.scrollToBottom()
    flushRaf()
    arrive(img, 'load', 300)
    expect(box.top).toBe(1100)
    arrive(video, 'loadedmetadata', 52)
    expect(box.top).toBe(1152)
  })

  it('leaves a reader who scrolled up where they went when an image loads', async () => {
    const { api, box, img, arrive, wheelTo } = await finishedReply()
    wheelTo(700)
    arrive(img, 'load', 300)
    expect(box.top).toBe(700)
    expect(api.scrolledAway.value).toBe(true)
  })

  it('leaves a reader who opened a card in place where they are when an image loads, and follows again once they are back at the bottom', async () => {
    const { box, img, video, arrive, openCard, wheelTo } = await finishedReply()
    openCard(400)
    arrive(img, 'load', 300)
    expect(box.top).toBe(800)

    wheelTo(1500)
    arrive(video, 'loadedmetadata', 52)
    expect(box.top).toBe(1552)
  })

  it('follows a reader who last stopped 24 px short of the bottom, and not one who stopped 25 px short', async () => {
    for (const [short, followed] of [[24, true], [25, false]] as const) {
      const { box, img, arrive, openCard, wheelTo } = await finishedReply()
      openCard(100)
      // Down toward the card's end, short of the bottom at 900.
      wheelTo(900 - short)
      arrive(img, 'load', 300)
      expect(box.top, `${short} px short`).toBe(followed ? 1200 : 900 - short)
      wrapper!.unmount()
      wrapper = null
    }
  })

  it('does not follow for a load that is not an image\'s or a video\'s, such as an app view\'s frame', async () => {
    const { box, content, arrive } = await finishedReply()
    const frame = content.appendChild(document.createElement('iframe'))
    arrive(frame, 'load', 300)
    expect(box.top).toBe(800)
  })

  it('does not move the list shown for media that loads in a list no longer shown', async () => {
    const { api, img } = await finishedReply()
    const next = document.createElement('div')
    next.appendChild(document.createElement('div'))
    const nextBox = { top: 0, height: 400, client: 200 }
    layOut(next, nextBox)
    api.messagesEl.value = next
    await nextTick()
    img.dispatchEvent(new Event('load'))
    flushRaf()
    expect(nextBox.top).toBe(0)
  })

  it('schedules nothing for media that loads once the chat page is gone', async () => {
    const { img } = await finishedReply()
    wrapper!.unmount()
    wrapper = null
    img.dispatchEvent(new Event('load'))
    expect(rafQueue).toEqual([])
  })
})
