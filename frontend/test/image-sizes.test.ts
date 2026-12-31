import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import ChatMessage from '~/components/chat/ChatMessage.vue'
import ChatGeneratedImage from '~/components/chat/ChatGeneratedImage.vue'
import ConversationReply from '~/components/ConversationReply.vue'
import type { Message, MessageAttachment } from '~/types/api'
import { fetchConversationMessages, fetchHistoryPage, fetchMessagesAfter } from '~/utils/conversation-messages'
import { serveConversation } from './conversation-endpoint'

const FILES = '/api/agents/7/files/'
let nextChat = 7100

function reply(content: string, imageSizes?: Record<string, { width: number, height: number }>): Message {
  return { id: 1, role: 'assistant', content, createdAt: '2026-12-31T00:00:00Z', ...(imageSizes && { imageSizes }) } as Message
}

/** The reply as the chat draws it once its page of messages has been read. */
async function open(row: Message, read: (chat: number) => Promise<unknown> = chat => fetchHistoryPage(chat, null)) {
  const chat = nextChat++
  serveConversation(chat, [row as Message & { id: number }])
  await read(chat)
  return mountSuspended(ChatMessage, { props: {
    msg: row, msgIdx: 0, renderToken: '', agentId: 7, streaming: false, copiedMessageId: null, streamingMessageKey: null,
    streamContent: '', streamContentHtml: '', streamReasoningHtml: '', videoJobStatus: {}, imageGenTurnKey: null,
    imageGenPercent: null, tokStatsHoverKey: null, runSlice: null, runLabel: '', runStatus: '', showModelSwitch: false,
  } })
}

const place = (img: { attributes: (name: string) => string | undefined }) => [img.attributes('width'), img.attributes('height')]

describe('the place of an image that has not loaded', () => {
  it.each([
    ['the chat', (chat: number) => fetchHistoryPage(chat, null)],
    ['a chat\'s new rows', (chat: number) => fetchMessagesAfter(chat, null)],
    ['a conversation\'s page', (chat: number) => fetchConversationMessages(chat)],
  ])('is held at the size that came with the messages of %s', async (from, read) => {
    const file = `${from.replaceAll(/\W/g, '')}.png`
    const c = await open(reply(`![Shot](${FILES}${file})`, { [FILES + file]: { width: 1512, height: 827 } }), read)
    expect(place(c.find('.prose-chat img'))).toEqual(['1512', '827'])
  })

  it('is held for a name with a space, and for a file the reply names without its address', async () => {
    const c = await open(reply('![Shot](two words.png)', { [`${FILES}two words.png`]: { width: 40, height: 30 } }))
    expect(c.find('.prose-chat img').attributes('src')).toBe(`${FILES}two%20words.png`)
    expect(place(c.find('.prose-chat img'))).toEqual(['40', '30'])
  })

  it.each(['load', 'error'])('is given up on %s, so the image is then drawn as one with no size known', async (event) => {
    const c = await open(reply(`![Shot](${FILES}${event}.png)`, { [`${FILES}${event}.png`]: { width: 300, height: 200 } }))
    const img = c.find('.prose-chat img')
    expect(place(img)).toEqual(['300', '200'])
    img.element.dispatchEvent(new Event(event))
    expect(place(img)).toEqual([undefined, undefined])
  })

  it('stays as the reply set it, and is not held where no size came', async () => {
    const c = await open(reply(`<img src="${FILES}own.png" width="50">\n\n![Shot](${FILES}unknown.png)\n\n![Shot](${FILES}100%.png)`,
      { [`${FILES}own.png`]: { width: 300, height: 200 } }))
    expect(c.findAll('.prose-chat img').map(place)).toEqual([['50', undefined], [undefined, undefined], [undefined, undefined]])
  })

  it('is held on a conversation\'s own page', async () => {
    await open(reply(`![Shot](${FILES}page.png)`, { [`${FILES}page.png`]: { width: 640, height: 480 } }))
    const c = await mountSuspended(ConversationReply, { props: { content: `![Shot](${FILES}page.png)`, agentId: 7 } })
    expect(place(c.find('img'))).toEqual(['640', '480'])
  })

  it('is held for a generated image', async () => {
    await open(reply('A bicycle.', { '/api/attachments/u-bicycle': { width: 1024, height: 768 } }))
    const att = { uuid: 'u-bicycle', kind: 'IMAGE', sizeBytes: 1, originalFilename: 'i.png', mimeType: 'image/png', generated: true } as MessageAttachment
    const c = await mountSuspended(ChatGeneratedImage, { props: { att, deleted: false } })
    expect(place(c.find('img'))).toEqual(['1024', '768'])
  })
})
