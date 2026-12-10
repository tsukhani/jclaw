import { describe, it, expect, afterEach, beforeEach } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount } from '@vue/test-utils'
import ChatMessage from '~/components/chat/ChatMessage.vue'
import ChatQueuedBubble from '~/components/chat/ChatQueuedBubble.vue'
import type { Message } from '~/types/api'
import { regionMarks, stubScrollBoxes, type BoxSize } from './scroll-box'

/** M1-64: a side conversation's answer waiting in its parent's line is drawn as its saved row will be (JF-692). */
enableAutoUnmount(afterEach)

const TITLE = 'Find which certbot hook reloads nginx'
const ANSWER = '[Replying to the hook list]\n> deploy\n\nOnly the deploy hook reloads nginx.'
const FRAMED = `From side conversation “${TITLE}”:\n\n${ANSWER}`
// The common case: the side's agent answered in Markdown.
const MARKDOWN = 'Only `reload-nginx.sh` reloads nginx:\n\n- **deploy** runs it after each renewal\n- `pre` and `post` are empty'
const words = (el: { text: () => string }) => el.text().replace(/\s+/g, ' ').trim()
const sorted = (classes: string[]) => [...classes].sort()

/** The row its turn saves, as ChatMessage is handed it on the chat page. */
function savedRow(answer: string) {
  const msg = { id: 5, role: 'user', createdAt: '2026-12-09T07:30:05Z', messageKind: 'side_answer',
    content: `From side conversation “${TITLE}”:\n\n${answer}`, metadata: { sideId: 9306, title: TITLE, text: answer } } as Message
  return { msg, msgIdx: 0, renderToken: '', agentId: 1, streaming: false, copiedMessageId: null, streamingMessageKey: null,
    streamContent: '', streamContentHtml: '', streamReasoningHtml: '', videoJobStatus: {}, imageGenTurnKey: null,
    imageGenPercent: null, tokStatsHoverKey: null, runSlice: null, runLabel: '', runStatus: '', showModelSwitch: false }
}

describe('ChatQueuedBubble', () => {
  it('draws an included answer waiting, paused, as the answer alone under the link to its side', async () => {
    const w = await mountSuspended(ChatQueuedBubble, { props: { text: FRAMED, attachmentNames: [], status: 'Paused',
      paused: true, included: { sideId: 9306, title: TITLE, text: ANSWER }, agentId: 1 } })

    expect([w.find('[data-testid="included-link"]').attributes('href'), words(w.find('[data-testid="included-link"]')),
      w.find('[data-testid="queued-bubble"]').element.innerHTML, w.find('[data-testid="message-quote"]').exists(),
      words(w.find('[data-testid="queued-label"]'))])
      .toEqual(['/chat?conversation=9306', `Included from side conversation “${TITLE}” (opens in a new tab)`,
        '<p>[Replying to the hook list]</p>\n<blockquote>\n<p>deploy</p>\n</blockquote>\n<p>Only the deploy hook reloads nginx.</p>\n',
        false, 'Paused'])
    expect(sorted(w.find('[data-testid="queued-bubble"]').classes())).toEqual(sorted(['prose-chat', 'inline-block',
      'align-top', 'max-w-full', 'overflow-x-auto', 'rounded-2xl', 'px-4', 'py-2', 'text-base', 'break-words', 'border', 'border-dashed', 'border-input', 'text-fg-primary']))
  })

  it('draws a waiting included answer\'s Markdown as its saved row draws it, through one renderer and one set of classes', async () => {
    const waiting = await mountSuspended(ChatQueuedBubble, { props: { text: `From side conversation “${TITLE}”:\n\n${MARKDOWN}`,
      attachmentNames: [], status: 'Queued · next', included: { sideId: 9306, title: TITLE, text: MARKDOWN }, agentId: 1 } })
    const saved = await mountSuspended(ChatMessage, { props: savedRow(MARKDOWN) })

    const bubble = waiting.find('[data-testid="queued-bubble"]')
    const row = saved.find('[data-testid="included-text"]')
    expect(bubble.element.innerHTML).toBe('<p>Only <code>reload-nginx.sh</code> reloads nginx:</p>\n<ul>\n'
      + '<li><strong>deploy</strong> runs it after each renewal</li>\n<li><code>pre</code> and <code>post</code> are empty</li>\n</ul>\n')
    expect(row.element.innerHTML).toBe(bubble.element.innerHTML)
    expect(sorted(bubble.classes())).toEqual(sorted(row.classes()))
    expect(sorted(row.classes())).toEqual(sorted(['prose-chat', 'inline-block', 'align-top', 'max-w-full', 'overflow-x-auto', 'bg-muted', 'rounded-2xl', 'text-fg-strong',
      'px-4', 'py-2', 'text-base', 'break-words']))
  })

  it('draws a plain request as the operator typed it, with no link, its quoted reply split out as a sent one is', async () => {
    const w = await mountSuspended(ChatQueuedBubble, { props: { text: ANSWER, attachmentNames: [], status: 'Queued · next' } })

    expect([w.find('[data-testid="included-label"]').exists(), w.find('[data-testid="message-quote"]').exists()]).toEqual([false, true])
    const plain = await mountSuspended(ChatQueuedBubble, { props: { text: MARKDOWN, attachmentNames: [], status: 'Queued · next' } })
    expect([plain.find('[data-testid="queued-bubble"]').text(), plain.find('[data-testid="queued-bubble"] code').exists()])
      .toEqual([MARKDOWN, false])
  })
})

describe('an included answer wider than its column', () => {
  // A table scrolls the bubble once its longest words outgrow the column; a long code line scrolls inside its own pre.
  const WIDE = '| Hook | Folder | Reloads nginx | Last run |\n|---|---|---|---|\n| reload-nginx.sh | renewal-hooks/deploy | yes | 9 Dec |'
  const NARROW = 'Only the deploy hook reloads nginx.'
  const REGION = ['0', 'region', 'Included answer, scrolls sideways']
  const NONE = [null, null, null]
  const waiting = (answer: string) => ({ text: `From side conversation “${TITLE}”:\n\n${answer}`, attachmentNames: [],
    status: 'Queued · next', included: { sideId: 9306, title: TITLE, text: answer }, agentId: 1 })
  let box: Partial<BoxSize>
  let stub: ReturnType<typeof stubScrollBoxes>

  beforeEach(() => {
    box = {}
    stub = stubScrollBoxes(el => el.classList.contains('prose-chat') ? box : undefined)
  })

  afterEach(() => stub.restore())

  function widths(scroll: number, client: number) {
    box.scrollWidth = scroll
    box.clientWidth = client
  }

  it('holds a wide included answer to its column as a region the keyboard can scroll, waiting and saved alike', async () => {
    // markScrollRegion lets a box run one rounding pixel past its column: 347 of 346 px fits, 348 scrolls.
    for (const [scroll, marks] of [[347, NONE], [348, REGION]] as const) {
      widths(scroll, 346)
      const queued = await mountSuspended(ChatQueuedBubble, { props: waiting(WIDE) })
      const saved = await mountSuspended(ChatMessage, { props: savedRow(WIDE) })
      expect([regionMarks(queued.find('[data-testid="queued-bubble"]').element),
        regionMarks(saved.find('[data-testid="included-text"]').element)], `scrollWidth ${scroll}`).toEqual([marks, marks])
    }
  })

  it('marks a bubble already at its column\'s width once new text widens it, though the bubble itself never resized', async () => {
    widths(346, 346)
    const w = await mountSuspended(ChatQueuedBubble, { props: waiting(NARROW) })
    const bubble = w.find('[data-testid="queued-bubble"]').element
    expect(regionMarks(bubble)).toEqual(NONE)

    widths(348, 346)
    await w.setProps(waiting(WIDE))
    expect(regionMarks(bubble)).toEqual(REGION)

    widths(346, 346)
    await w.setProps(waiting(NARROW))
    expect(regionMarks(bubble)).toEqual(NONE)
  })

  it('adds the region when the window narrows past the answer and takes it away when it widens again', async () => {
    widths(346, 346)
    const w = await mountSuspended(ChatQueuedBubble, { props: waiting(WIDE) })
    const bubble = w.find('[data-testid="queued-bubble"]').element
    expect([stub.resize.observed.includes(bubble), regionMarks(bubble)]).toEqual([true, NONE])

    widths(348, 346)
    stub.resize.fire()
    expect(regionMarks(bubble)).toEqual(REGION)

    widths(346, 346)
    stub.resize.fire()
    expect(regionMarks(bubble)).toEqual(NONE)
  })
})
