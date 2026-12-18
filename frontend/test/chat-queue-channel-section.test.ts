import { describe, it, expect, afterEach, beforeEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { enableAutoUnmount, flushPromises } from '@vue/test-utils'
import { setResponseStatus, type H3Event } from 'h3'
import { computed, defineComponent, h, ref } from 'vue'
import { TooltipProvider } from 'reka-ui'
import ChatQueueChannelSection from '~/components/chat/queue/ChatQueueChannelSection.vue'
import { useChatQueueActions } from '~/composables/useChatQueueActions'
import type { ConversationQueueStatus, QueuedMessageView, RunningRequestView } from '~/composables/useChatQueue'

/**
 * The read-only Queue of a Telegram, Slack or WhatsApp conversation (JF-690) against a fake of the server's line: the
 * groups are the server's batches, and the operator's own message from Chat is the one thing it can cancel.
 */
const CONVO = 8
const BASE = `/api/conversations/${CONVO}/queue`

let line: QueuedMessageView[]
let running: RunningRequestView | null
let channel: string
let bot: string | null
let deletes: string[]
let announced: string[]
let unregister: Array<() => void> = []
/** Per item id, an answer that overrides the fake's own Cancel. */
let refuseCancel: Record<number, (event: H3Event) => unknown>

function message(id: number, text: string, batch: number | null, extra: Partial<QueuedMessageView> = {}): QueuedMessageView {
  return { id, text, attachmentNames: [], position: 0, paused: false, queuedAt: '2026-12-05T07:36:10Z', batch,
    fromChat: false, ...extra }
}

function own(id: number, text: string, batch: number, queuedAt = '2026-12-05T07:39:30Z'): QueuedMessageView {
  return message(id, text, batch, { fromChat: true, queuedAt })
}

function status(): ConversationQueueStatus {
  return { busy: running != null, queueSize: line.length, stoppable: true, stopDropsQueue: false,
    pending: line.map((q, i) => ({ ...q, position: i + 1 })), clears: 0, running, limit: 20, channel, bot,
    timezone: 'Asia/Kuala_Lumpur' }
}

function serveLine() {
  unregister.push(registerEndpoint(BASE, () => status()))
  for (const q of [...line]) {
    unregister.push(registerEndpoint(`${BASE}/${q.id}`, {
      method: 'DELETE',
      handler: (event: H3Event) => {
        deletes.push(event.path.replace(/^\/_/, ''))
        const refused = refuseCancel[q.id!]
        if (refused) return refused(event)
        line = line.filter(x => x.id !== q.id)
        return { result: 'done' }
      },
    }))
  }
}

const Host = defineComponent({
  setup() {
    const shown = ref<ConversationQueueStatus>(status())
    async function reread() {
      try {
        const read = await $fetch<ConversationQueueStatus>(BASE)
        shown.value = read
        return read
      }
      catch {
        return null
      }
    }
    const actions = useChatQueueActions({
      conversationId: ref(CONVO),
      line: computed(() => shown.value.pending ?? []),
      running: computed(() => shown.value.running ?? null),
      limit: computed(() => shown.value.limit ?? 20),
      interrupted: computed(() => shown.value.interrupted ?? []),
      answered: computed(() => shown.value.answered ?? []),
      alwaysInterrupt: computed(() => shown.value.alwaysInterrupt === true),
      reread,
      announce: text => announced.push(text),
    })
    return () => h(TooltipProvider, null, () => h(ChatQueueChannelSection, {
      actions,
      channel: shown.value.channel!,
      bot: shown.value.bot ?? null,
      running: shown.value.running ?? null,
      timezone: shown.value.timezone ?? null,
    }))
  },
})

async function settle() {
  for (let i = 0; i < 20; i++) await flushPromises()
}

async function mountQueue({ attach = false } = {}) {
  serveLine()
  const wrapper = await mountSuspended(Host, attach ? { attachTo: document.body } : {})
  await settle()
  return wrapper
}

type Wrapper = Awaited<ReturnType<typeof mountQueue>>
/** The controls in the section's body: its header's toggle aside. */
const buttons = (w: Wrapper) => w.find('[data-testid="queue-channel"]').findAll('button').map(b => b.attributes('aria-label'))
const groupHeads = (w: Wrapper) => w.findAll('section section h4').map(h4 => h4.text())
const groupTexts = (w: Wrapper) => w.findAll('section section').map(s => s.findAll('[data-testid="queue-item-text"]').map(t => t.text()))

/** The mockup's line (M1 queue-channel): two senders' batches, then the operator's own message from Chat. */
function mockupLine() {
  line = [
    message(91, 'Hi, is the pool open on Sunday?', 1),
    message(92, 'Also can we get a baby cot in the room', 1, { queuedAt: '2026-12-05T07:36:31Z' }),
    message(93, 'We arrive around 11pm, is that ok?', 1, { queuedAt: '2026-12-05T07:37:02Z' }),
    message(94, 'Can I move my booking to the 14th?', 2, { queuedAt: '2026-12-05T07:38:15Z' }),
    own(95, 'Tell Mei Lin the pool closes at 9 pm on Sundays', 3),
  ]
}

beforeEach(() => {
  localStorage.clear()
  vi.useFakeTimers({ toFake: ['Date'] })
  vi.setSystemTime(new Date('2026-12-05T08:00:00Z'))
  deletes = []
  announced = []
  refuseCancel = {}
  channel = 'telegram'
  bot = null
  running = { turn: 70, text: 'Yes please, hold it under Mei Lin Tan', attachmentNames: [], startedAt: '2026-12-05T07:35:40Z' }
  mockupLine()
})
enableAutoUnmount(afterEach)
afterEach(() => {
  unregister.forEach(off => off())
  unregister = []
  vi.useRealTimers()
})

describe('ChatQueueChannelSection: what it shows', () => {
  it('lists each batch as one group in line order, then the operator\'s own message, with Cancel the only control', async () => {
    const w = await mountQueue()

    expect(w.find('[data-testid="chat-rail-section-queue-count"]').text()).toBe('5 waiting')
    expect(w.find('[data-testid="queue-channel"] > p').text()).toBe('Waiting on Telegram')
    expect(groupHeads(w)).toEqual(['Next reply · 3 messages', 'Then · 1 message', 'You, from Chat · runs as its own turn'])
    expect(groupTexts(w)).toEqual([
      ['Hi, is the pool open on Sunday?', 'Also can we get a baby cot in the room', 'We arrive around 11pm, is that ok?'],
      ['Can I move my booking to the 14th?'],
      ['Tell Mei Lin the pool closes at 9 pm on Sundays'],
    ])
    expect(w.findAll('section section').map(s => s.findAll('time').map(t => t.text())))
      .toEqual([['3:36 pm', '3:36 pm', '3:37 pm'], ['3:38 pm'], ['3:39 pm']])
    expect(w.findAll('[data-testid="queue-channel-group"]').map(s => s.attributes('aria-label')))
      .toEqual(['Next reply: 3 messages', 'Then: 1 message'])
    expect(w.find('[data-testid="queue-channel-closing"]').text())
      .toBe('Each group is answered together, as one reply, when the current reply ends.')
    // The closing line sits between the senders' groups and the operator's own.
    const order = w.findAll('[data-testid="queue-channel"] > *').map(el => el.attributes('data-testid') ?? el.element.tagName)
    expect(order).toEqual(['P', 'queue-channel-group', 'queue-channel-group', 'queue-channel-closing', 'queue-channel-own'])
    expect(buttons(w)).toEqual(['Cancel: Tell Mei Lin the pool closes…'])
    expect(w.findAll('[data-testid="queue-channel-group"] button')).toHaveLength(0)
  })

  it('names the operator\'s own group by its heading', async () => {
    const w = await mountQueue()

    const ownGroup = w.find('[data-testid="queue-channel-own"]')
    expect(w.find(`#${ownGroup.attributes('aria-labelledby')}`).text()).toBe('You, from Chat · runs as its own turn')
  })

  it('heads a senders\' group after the operator\'s own with Then, and closes after the last senders\' group', async () => {
    line = [
      own(95, 'First mine', 1),
      message(91, 'Hi', 2),
      own(96, 'Then mine', 3),
      message(94, 'Can I move my booking to the 14th?', 4),
    ]
    const w = await mountQueue()

    expect(groupHeads(w)).toEqual(['You, from Chat · runs as its own turn', 'Then · 1 message',
      'You, from Chat · runs as its own turn', 'Then · 1 message'])
    const order = w.findAll('[data-testid="queue-channel"] > *').map(el => el.attributes('data-testid') ?? el.element.tagName)
    expect(order).toEqual(['P', 'queue-channel-own', 'queue-channel-group', 'queue-channel-own', 'queue-channel-group',
      'queue-channel-closing'])
  })

  it('folds the operator\'s messages sent one after another into one group, each still its own turn with its own Cancel', async () => {
    line = [message(91, 'Hi', 1), own(95, 'One', 2), own(96, 'Two', 3)]
    const w = await mountQueue()

    expect(groupHeads(w)).toEqual(['Next reply · 1 message', 'You, from Chat · each runs as its own turn'])
    expect(buttons(w)).toEqual(['Cancel: One', 'Cancel: Two'])
  })

  it('splits one sender\'s messages the server answers in two turns into two groups', async () => {
    line = [message(91, 'One', 1), message(92, 'Two', 2)]
    const w = await mountQueue()

    expect(groupHeads(w)).toEqual(['Next reply · 1 message', 'Then · 1 message'])
  })

  it('shows no closing line when only the operator\'s own messages wait', async () => {
    line = [own(95, 'Mine', 1)]
    const w = await mountQueue()

    expect(w.find('[data-testid="queue-channel-closing"]').exists()).toBe(false)
    expect(w.find('[data-testid="chat-rail-section-queue-count"]').text()).toBe('1 waiting')
  })

  it('drops "when the current reply ends" while no reply runs', async () => {
    running = null
    const w = await mountQueue()

    expect(w.find('[data-testid="queue-channel-closing"]').text()).toBe('Each group is answered together, as one reply.')
  })

  it.each([['slack', 'Slack'], ['whatsapp', 'WhatsApp']])('says where they wait on %s', async (ch, name) => {
    channel = ch
    const w = await mountQueue()

    expect(w.find('[data-testid="queue-channel"] > p').text()).toBe(`Waiting on ${name}`)
  })

  it('shows a reply\'s quote on its own line, and names a message\'s files to a screen reader only', async () => {
    line = [
      message(91, '[Replying to the agent]\n> We have rooms on the 12th\n\nGreat, book it', 1),
      message(92, '', 1, { attachmentNames: ['passport.jpg', 'visa.pdf'] }),
    ]
    const w = await mountQueue()

    expect(groupTexts(w)).toEqual([['Great, book it', 'passport.jpg']])
    expect(w.find('[data-item-id="91"] [data-testid="queue-item-quote"]').text())
      .toBe('Replying to the agent: We have rooms on the 12th')
    expect(w.find('[data-item-id="92"] .sr-only').text()).toBe('2 attachments: passport.jpg, visa.pdf')
  })

  it('heads the first group Then when an unlisted turn waits ahead of it', async () => {
    line = [message(91, 'Hi', 2), message(92, 'Also', 2), message(93, 'Can I move my booking?', 3)]
    const w = await mountQueue()

    expect(groupHeads(w)).toEqual(['Then · 2 messages', 'Then · 1 message'])
    expect(w.findAll('[data-testid="queue-channel-group"]').map(s => s.attributes('aria-label')))
      .toEqual(['Then: 2 messages', 'Then: 1 message'])
  })

  it('heads the first group Next reply when the server did not number it', async () => {
    line = [message(91, 'Hi', null), message(92, 'Also', null)]
    const w = await mountQueue()

    expect(groupHeads(w)).toEqual(['Next reply · 1 message', 'Then · 1 message'])
  })

  it.each([
    ['while the last batch is answered', true],
    ['while nothing runs', false],
  ])('shows only its title with nothing waiting, %s', async (_, isRunning) => {
    line = []
    if (!isRunning) running = null
    const w = await mountQueue()

    expect(w.text()).toBe('Queue')
    expect(w.find('[data-testid="queue-channel"]').exists()).toBe(false)
    expect(w.find('[data-testid="chat-rail-section-queue-count"]').exists()).toBe(false)
  })

  it('says, folded, what runs and the first message the next reply answers', async () => {
    localStorage.setItem('jclaw-chat-rail-sections', JSON.stringify({ queue: 'closed' }))
    const w = await mountQueue()

    expect(w.find('[data-testid="chat-rail-section-queue-summary"]').findAll('span').map(s => s.text()))
      .toEqual(['Answering “Yes please, hold it under Mei Lin Tan”', 'Next: Hi, is the pool open on Sunday?'])
  })
})

describe('ChatQueueChannelSection: who sent each group, and the bot they wait on (JF-889)', () => {
  /** The mockup's line with the names the channel sent: Mei Lin Tan's three, then Arjun Nair's one. */
  function namedLine() {
    mockupLine()
    line = line.map(q => (q.fromChat ? q : { ...q, senderName: q.batch === 1 ? 'Mei Lin Tan' : 'Arjun Nair' }))
  }
  const labels = (w: Wrapper) => w.findAll('[data-testid="queue-channel-group"]').map(s => s.attributes('aria-label'))

  it('heads each group with the sender every message in it names, and the operator\'s own group as before', async () => {
    namedLine()
    const w = await mountQueue()

    expect(groupHeads(w)).toEqual(['Next reply · 3 messages from Mei Lin Tan', 'Then · 1 message from Arjun Nair',
      'You, from Chat · runs as its own turn'])
    expect(labels(w)).toEqual(['Next reply: 3 messages from Mei Lin Tan', 'Then: 1 message from Arjun Nair'])
  })

  it('names no one over a group whose messages carry two names', async () => {
    line = [
      message(91, 'Hi, is the pool open on Sunday?', 1, { senderName: 'Mei Lin Tan' }),
      message(92, 'Also can we get a baby cot in the room', 1, { senderName: 'Arjun Nair' }),
    ]
    const w = await mountQueue()

    expect(groupHeads(w)).toEqual(['Next reply · 2 messages'])
    expect(labels(w)).toEqual(['Next reply: 2 messages'])
  })

  it('names no one over a group when the channel sent a name for none of them', async () => {
    line = [null, null].map((senderName, i) => message(91 + i, `Message ${i + 1}`, 1, { senderName }))
    const w = await mountQueue()

    expect(groupHeads(w)).toEqual(['Next reply · 2 messages'])
  })

  it.each([
    ['the first', ['Mei Lin Tan', null], 'Next reply · 2 messages from Mei Lin Tan'],
    ['all but the first', [null, 'Mei Lin Tan', 'Mei Lin Tan'], 'Next reply · 3 messages from Mei Lin Tan'],
  ])('names the sender over a group when only %s of its messages carry the name', async (_, names, head) => {
    line = names.map((senderName, i) => message(91 + i, `Message ${i + 1}`, 1, { senderName }))
    const w = await mountQueue()

    expect(groupHeads(w)).toEqual([head])
  })

  it('names no one over a group whose named messages carry two names, beside an unnamed one', async () => {
    line = ['Mei Lin Tan', null, 'Arjun Nair'].map((senderName, i) => message(91 + i, `Message ${i + 1}`, 1, { senderName }))
    const w = await mountQueue()

    expect(groupHeads(w)).toEqual(['Next reply · 3 messages'])
  })

  it('shows a name as the text its sender chose, never as markup', async () => {
    line = [message(91, 'Hi', 1, { senderName: '<img src=x onerror=alert(1)>' })]
    const w = await mountQueue()

    expect(groupHeads(w)).toEqual(['Next reply · 1 message from <img src=x onerror=alert(1)>'])
    expect(w.find('[data-testid="queue-channel"] img').exists()).toBe(false)
  })

  it('lets a name with no space wrap inside its group rather than widen the rail', async () => {
    const name = 'MeiLinTanHarbourHotelGuestRelationsDeskKualaLumpur'
    line = [message(91, 'Hi', 1, { senderName: name })]
    const w = await mountQueue()

    const [label, count] = w.findAll('[data-testid="queue-channel-group"] h4 > span')
    expect(count!.text()).toBe(`· 1 message from ${name}`)
    expect(count!.classes()).toEqual(['min-w-0', 'break-words', 'text-fg-muted'])
    expect(label!.classes()).toEqual(['shrink-0', 'font-semibold', 'text-fg-strong'])
  })

  it('says which bot the line waits on when its binding knows it', async () => {
    namedLine()
    bot = 'HarbourBookingsBot'
    const w = await mountQueue()

    const waiting = w.find('[data-testid="queue-channel"] > p')
    expect(waiting.text()).toBe('Waiting on Telegram for @HarbourBookingsBot')
    expect(waiting.find('span').text()).toBe('@HarbourBookingsBot')
    expect(waiting.find('span').classes()).toEqual(['font-medium', 'text-fg-primary'])
  })

  it('says which bot a slack line waits on when its binding knows it', async () => {
    channel = 'slack'
    bot = 'Harbour Bookings'
    const w = await mountQueue()

    expect(w.find('[data-testid="queue-channel"] > p').text()).toBe('Waiting on Slack for @Harbour Bookings')
  })

  it('names no bot on a whatsapp line, whose bot has no username', async () => {
    channel = 'whatsapp'
    bot = null
    const w = await mountQueue()

    expect(w.find('[data-testid="queue-channel"] > p').text()).toBe('Waiting on WhatsApp')
    expect(w.find('[data-testid="queue-channel"] > p span').exists()).toBe(false)
  })

  it('names no bot while its binding has not learned one', async () => {
    bot = null
    const w = await mountQueue()

    expect(w.find('[data-testid="queue-channel"] > p').text()).toBe('Waiting on Telegram')
    expect(w.find('[data-testid="queue-channel"] > p span').exists()).toBe(false)
  })
})

describe('ChatQueueChannelSection: Cancel on the operator\'s own message', () => {
  it('sends the Cancel, says it, and the group leaves with the message', async () => {
    const w = await mountQueue()

    await w.findAll('button').find(b => b.attributes('aria-label') === 'Cancel: Tell Mei Lin the pool closes…')!.trigger('click')
    await settle()

    expect(deletes).toEqual([`${BASE}/95`])
    expect(announced).toEqual(['Canceled “Tell Mei Lin the pool closes…”'])
    expect(w.find('[data-testid="queue-channel-own"]').exists()).toBe(false)
    expect(w.find('[data-testid="chat-rail-section-queue-count"]').text()).toBe('4 waiting')
  })

  it('moves focus to the section\'s toggle once the last Cancel leaves, never to the page', async () => {
    const w = await mountQueue({ attach: true })
    const cancel = w.findAll('button').find(b => b.attributes('aria-label') === 'Cancel: Tell Mei Lin the pool closes…')!
    ;(cancel.element as HTMLElement).focus()

    await cancel.trigger('click')
    await settle()

    expect(document.activeElement?.getAttribute('data-testid')).toBe('chat-rail-section-queue-toggle')
  })

  it('keeps focus on the section\'s toggle when the Cancel empties the line', async () => {
    line = [own(95, 'Mine', 1)]
    const w = await mountQueue({ attach: true })
    const cancel = w.findAll('button').find(b => b.attributes('aria-label') === 'Cancel: Mine')!
    ;(cancel.element as HTMLElement).focus()

    await cancel.trigger('click')
    await settle()

    expect(w.text()).toBe('Queue')
    expect(document.activeElement?.getAttribute('data-testid')).toBe('chat-rail-section-queue-toggle')
  })

  it('moves focus to the next Cancel when one of two leaves', async () => {
    line = [own(95, 'One', 1), own(96, 'Two', 2)]
    const w = await mountQueue({ attach: true })
    const cancel = w.findAll('button').find(b => b.attributes('aria-label') === 'Cancel: One')!
    ;(cancel.element as HTMLElement).focus()

    await cancel.trigger('click')
    await settle()

    expect(document.activeElement?.getAttribute('aria-label')).toBe('Cancel: Two')
  })

  it('keeps the message and offers Retry under it when JClaw could not save the Cancel', async () => {
    refuseCancel[95] = (event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error', message: 'boom' }
    }
    const w = await mountQueue()

    await w.findAll('button').find(b => b.attributes('aria-label') === 'Cancel: Tell Mei Lin the pool closes…')!.trigger('click')
    await settle()

    expect(w.find('[data-item-id="95"] [data-testid="queue-item-note"] p').text())
      .toBe('Couldn’t cancel it: JClaw couldn’t save it. Nothing changed.')
    expect(announced).toEqual(['Couldn’t cancel “Tell Mei Lin the pool closes…”: JClaw couldn’t save it'])

    delete refuseCancel[95]
    await w.find('[data-item-id="95"] [data-testid="queue-item-retry"]').trigger('click')
    await settle()

    expect(deletes).toEqual([`${BASE}/95`, `${BASE}/95`])
    expect(w.find('[data-testid="queue-channel-own"]').exists()).toBe(false)
  })

  it('says under the header that a message which already ran could not be canceled, with no Retry', async () => {
    refuseCancel[95] = (event) => {
      line = line.filter(x => x.id !== 95)
      setResponseStatus(event, 409)
      return { type: 'error', code: 'queue_item_gone', message: 'It\'s no longer waiting: it already ran or was canceled.' }
    }
    const w = await mountQueue()

    await w.findAll('button').find(b => b.attributes('aria-label') === 'Cancel: Tell Mei Lin the pool closes…')!.trigger('click')
    await settle()

    expect(w.find('[data-testid="queue-bulk-note"] p').text())
      .toBe('Couldn’t cancel “Tell Mei Lin the pool closes…”: it’s no longer waiting: it already ran or was canceled. '
        + 'Nothing changed.')
    expect(w.find('[data-testid="queue-bulk-retry"]').exists()).toBe(false)
  })
})
