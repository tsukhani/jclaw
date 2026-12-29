import type { Page } from '@playwright/test'
import { test, expect, json } from './helpers'

/**
 * UAT-31 — The messages sent in a conversation, brought back into the message box (JF-1740): by the up and down arrow
 * keys, and from the `/history` list.
 *
 * What only a browser can show: jsdom moves no caret when an arrow key is pressed and scrolls no list, so the unit
 * tests cannot see a key taken from a draft of several lines, nor a highlighted row left out of view.
 *
 * Every /api request of the chat checks is answered in the page, so they read nothing from the instance and send it
 * nothing. The last check reads the real endpoint, and says of a message only what type its fields have.
 */
const CONVERSATION_ID = 999_743_001
const NOW = '2026-12-30T07:40:00Z'

const NEWEST = 'What did the nightly backup report?'
const TWO_LINES = 'Rotate the token on the staging webhook.\nThen restart the service and read its log.'
/** The start of `/model`: typed, it opens the list of commands, which would take the next arrow key. */
const HALF_A_COMMAND = '/mod'
/** Enough rows under the first three that the list, 320 px at most, shows only some of them. */
const OLDER = Array.from({ length: 37 }, (_, i) => `Question ${37 - i} about the billing export`)
const SENT = [NEWEST, TWO_LINES, HALF_A_COMMAND, ...OLDER]

const MODELS = JSON.stringify([{ id: 'anthropic/claude-sonnet-5', name: 'Claude Sonnet 5', contextWindow: 200000 }])
const CONVERSATION = {
  id: CONVERSATION_ID, agentId: 1, agentName: 'main', channelType: 'web', peerId: null, createdAt: NOW, updatedAt: NOW,
  messageCount: 2, preview: 'The nightly backup', starred: false, pinned: false, modelProviderOverride: null,
  modelIdOverride: null, thinkingModeOverride: null, compactionCount: 0, messageRowCount: 2, userPromptCount: 1,
}
const OWN = `/api/conversations/${CONVERSATION_ID}`

const ANSWERS: Record<string, unknown> = {
  '/api/auth/status': { passwordSet: true },
  // useAuth signs the page in on any 200 from here.
  '/api/config': { entries: [
    { key: 'provider.openrouter.apiKey', value: '****', updatedAt: NOW },
    { key: 'provider.openrouter.baseUrl', value: 'https://openrouter.ai/api/v1', updatedAt: NOW },
    { key: 'provider.openrouter.models', value: MODELS, updatedAt: NOW },
  ] },
  '/api/status': { status: 'ok', application: 'JClaw', mode: 'dev', productName: 'JClaw', applicationVersion: '1.0.0' },
  '/api/agents': [{
    id: 1, name: 'main', modelProvider: 'openrouter', modelId: 'anthropic/claude-sonnet-5', enabled: true, isMain: true,
    providerConfigured: true, thinkingMode: null, compressionEnabled: false, acpAllowed: false, serviceAgent: false,
    createdAt: NOW, updatedAt: NOW,
  }],
  '/api/onboarding/tour-status': { maxStepReached: 12, totalSteps: 12, shouldAutoShow: false },
  '/api/router/status': { classifierAlert: null },
  '/api/system/upgrade': { upgradeAvailable: false },
  '/api/slash-commands': ['new', 'help', 'model', 'prompt', 'history']
    .map(name => ({ literal: `/${name}`, name, description: `The ${name} command` })),
  '/api/conversations': [CONVERSATION],
  [OWN]: CONVERSATION,
  [`${OWN}/messages`]: [
    { id: 1, role: 'user', content: NEWEST, createdAt: NOW },
    { id: 2, role: 'assistant', content: 'It finished without an error.', createdAt: NOW },
  ],
  [`${OWN}/queue`]: {
    busy: false, queueSize: 0, stoppable: false, stopDropsQueue: false, pending: [], clears: 0, running: null, limit: 20,
    channel: 'web', timezone: 'UTC',
  },
  [`${OWN}/background-work`]: { asOf: NOW, ended: [], running: [] },
  [`${OWN}/btw`]: { limit: 20, exchanges: [] },
  [`${OWN}/outline`]: { rows: 2, timezone: 'UTC', topics: [], summarizing: false, unavailable: null, prompts: [] },
}
const LISTY = /\/(notifications|elicitations|compactions|usage|subagent-runs|tools|skills|prompts|channels|bindings|tasks|memories|mcp-servers)(\/|$)/

const messageBox = (page: Page) => page.locator('#chat-message-input')
const list = (page: Page) => page.getByRole('listbox', { name: 'Messages sent in this conversation' })
const rows = (page: Page) => list(page).getByRole('option')

/** Opens the conversation with `sent` as its history, the newest first; returns every write the page made. */
async function openChat(page: Page, sent = SENT): Promise<string[]> {
  const writes: string[] = []
  await page.addInitScript(() => localStorage.setItem('jclaw-star-nudge-seen', '1'))
  await page.route(url => url.pathname.startsWith('/api/'), (route) => {
    const { pathname } = new URL(route.request().url())
    if (route.request().method() !== 'GET') {
      writes.push(`${route.request().method()} ${pathname}`)
      return route.fulfill({ status: 204 })
    }
    if (pathname === '/api/events' || pathname === `${OWN}/stream`) {
      return route.fulfill({ status: 200, contentType: 'text/event-stream', body: 'retry: 3600000\n\n' })
    }
    if (pathname === `${OWN}/prompts`) return route.fulfill({ json: sent.map(text => ({ text, sentAt: NOW })) })
    return route.fulfill({ json: ANSWERS[pathname] ?? (LISTY.test(pathname) ? [] : {}) })
  })
  await page.goto(`/chat?conversation=${CONVERSATION_ID}`)
  await expect(page.getByText('It finished without an error.')).toBeVisible()
  await messageBox(page).click()
  return writes
}

const caret = (page: Page) => messageBox(page).evaluate((el: HTMLTextAreaElement) => el.selectionStart)

test.describe('UAT-31 messages brought back into the message box', () => {
  test('up walks back through the messages sent, and down returns to the empty box', async ({ page }) => {
    const writes = await openChat(page)

    for (const text of [NEWEST, TWO_LINES, HALF_A_COMMAND, OLDER[0]!]) {
      await page.keyboard.press('ArrowUp')
      await expect(messageBox(page)).toHaveValue(text)
      await expect(page.getByRole('listbox')).toHaveCount(0)
    }
    for (const text of [HALF_A_COMMAND, TWO_LINES, NEWEST, '']) {
      await page.keyboard.press('ArrowDown')
      await expect(messageBox(page)).toHaveValue(text)
    }
    expect(writes.filter(write => write.includes('/chat/')), 'no key sends a message').toEqual([])
  })

  test('up moves the caret through a draft of two lines first, and down gives the draft back', async ({ page }) => {
    const draft = 'first line\nsecond line'
    await openChat(page)
    await messageBox(page).fill(draft)
    await expect.poll(() => caret(page)).toBe(draft.length)

    await page.keyboard.press('ArrowUp')
    await expect.poll(() => caret(page), 'the caret is on the first line').toBeLessThanOrEqual('first line'.length)
    expect(await caret(page), 'and not yet at its start').toBeGreaterThan(0)
    await page.keyboard.press('ArrowUp')
    await expect.poll(() => caret(page)).toBe(0)
    await expect(messageBox(page)).toHaveValue(draft)

    await page.keyboard.press('ArrowUp')
    await expect(messageBox(page)).toHaveValue(NEWEST)
    await page.keyboard.press('ArrowDown')
    await expect(messageBox(page)).toHaveValue(draft)
  })

  test('/history lists the messages, words narrow them, and Enter puts one in the box unsent', async ({ page }) => {
    const writes = await openChat(page)

    await page.keyboard.type('/history ')
    await expect(rows(page)).toHaveCount(SENT.length)
    await expect(rows(page).first()).toContainText(NEWEST)

    // Every message holds "the", and one of them both words.
    await page.keyboard.type('the log')
    await expect(rows(page)).toHaveCount(1)
    await expect(rows(page)).toContainText('Rotate the token on the staging webhook.')

    await page.keyboard.press('Enter')
    await expect(messageBox(page)).toHaveValue(TWO_LINES)
    await expect(list(page)).toHaveCount(0)
    expect(writes.filter(write => write.includes('/chat/')), 'Enter sends nothing').toEqual([])
  })

  test('/history keeps the highlighted row in view past the last one shown', async ({ page }) => {
    await openChat(page)
    await page.keyboard.type('/history ')
    await expect(rows(page)).toHaveCount(SENT.length)
    await expect(rows(page).nth(30)).not.toBeInViewport()

    for (let i = 0; i < 30; i++) await page.keyboard.press('ArrowDown')

    await expect(rows(page).nth(30)).toHaveAttribute('aria-selected', 'true')
    await expect(rows(page).nth(30)).toBeInViewport({ ratio: 1 })
  })

  test('/history says so when nothing matches, and Enter does not send the command', async ({ page }) => {
    const writes = await openChat(page)
    await page.keyboard.type('/history zebra')
    await expect(rows(page)).toHaveText('No matching messages')
    await page.keyboard.press('Enter')
    await expect(messageBox(page)).toHaveValue('/history zebra')
    // Escape closes the list, which until then takes Enter itself.
    await page.keyboard.press('Escape')
    await expect(list(page)).toHaveCount(0)
    await page.keyboard.press('Enter')
    await expect(messageBox(page)).toHaveValue('/history zebra')
    expect(writes.filter(write => write.includes('/chat/'))).toEqual([])
  })

  test('/history of a conversation with no messages sent says so', async ({ page }) => {
    await openChat(page, [])
    await page.keyboard.type('/history ')
    await expect(rows(page)).toHaveText('No messages sent in this conversation yet')
  })

  test('the endpoint lists at most 100 messages, each with its text and time', async ({ request }) => {
    const { body: conversations } = await json(request, '/api/conversations?channel=web&limit=1') as { body: Array<{ id: number }> }
    test.skip(conversations.length === 0, 'no web conversation on this install')

    const { status, body: sent } = await json(request, `/api/conversations/${conversations[0]!.id}/prompts`) as
      { status: number, body: Array<{ text: unknown, sentAt: unknown }> }
    expect(status).toBe(200)
    expect(sent.length).toBeLessThanOrEqual(100)
    // Never the text itself: a failure prints what it compared, and these are the operator's own messages.
    const malformed = sent.filter(p => typeof p.text !== 'string' || !p.text.trim() || Number.isNaN(Date.parse(String(p.sentAt))))
    expect(malformed.length, 'messages without a text or a time').toBe(0)
  })
})
