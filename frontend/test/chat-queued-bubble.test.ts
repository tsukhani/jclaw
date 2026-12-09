import { describe, it, expect, afterEach } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount } from '@vue/test-utils'
import ChatQueuedBubble from '~/components/chat/ChatQueuedBubble.vue'

/** M1-64: a side conversation's answer waiting in its parent's line is drawn as its saved row will be (JF-692). */
enableAutoUnmount(afterEach)

const TITLE = 'Find which certbot hook reloads nginx'
const ANSWER = '[Replying to the hook list]\n> deploy\n\nOnly the deploy hook reloads nginx.'
const FRAMED = `From side conversation “${TITLE}”:\n\n${ANSWER}`
const words = (el: { text: () => string }) => el.text().replace(/\s+/g, ' ').trim()

describe('ChatQueuedBubble', () => {
  it('draws an included answer waiting, paused, as the answer alone under the link to its side', async () => {
    const w = await mountSuspended(ChatQueuedBubble, { props: { text: FRAMED, attachmentNames: [], status: 'Paused',
      paused: true, included: { sideId: 9306, title: TITLE, text: ANSWER } } })

    expect([w.find('[data-testid="included-link"]').attributes('href'), words(w.find('[data-testid="included-link"]')),
      w.find('[data-testid="queued-bubble"]').text(), w.find('blockquote').exists(), words(w.find('[data-testid="queued-label"]'))])
      .toEqual(['/chat?conversation=9306', `Included from side conversation “${TITLE}” (opens in a new tab)`,
        ANSWER, false, 'Paused'])
    expect(w.find('[data-testid="queued-bubble"]').classes()).toEqual(expect.arrayContaining(['border-dashed']))
  })

  it('draws a plain request with no link, its quoted reply split out as a sent one is', async () => {
    const w = await mountSuspended(ChatQueuedBubble, { props: { text: ANSWER, attachmentNames: [], status: 'Queued · next' } })

    expect([w.find('[data-testid="included-label"]').exists(), w.find('blockquote').exists()]).toEqual([false, true])
  })
})
