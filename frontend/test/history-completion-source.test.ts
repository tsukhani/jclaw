import { describe, it, expect } from 'vitest'
import { ref } from 'vue'
import { historyCompletionSource, historyLine } from '~/composables/historyCompletionSource'
import type { SentPrompt } from '~/types/api'

/** JF-1740: `/history <words>` lists the messages sent in the conversation and puts the one picked in the box. */

const TODAY = new Date()
TODAY.setUTCHours(9, 44, 0, 0)

const PROMPTS: SentPrompt[] = [
  { text: 'Rotate the token on staging', sentAt: TODAY.toISOString() },
  { text: 'Why does the webhook 404?\n\nIt started after the **renewal**.', sentAt: '2024-03-05T01:00:00Z' },
  { text: 'Check the staging webhook', sentAt: '2024-03-04T01:00:00Z' },
]

function source(prompts: SentPrompt[] | null = PROMPTS, loading = false, timezone: string | null = 'UTC') {
  return historyCompletionSource({ prompts: ref(prompts), loading: ref(loading), timezone: ref(timezone) })
}

const labels = (text: string, prompts: SentPrompt[] | null = PROMPTS) => source(prompts).options(text).map(o => o.label)

describe('historyCompletionSource', () => {
  it('lists every message with its time, the newest first, once a space follows the command', () => {
    expect(source().options('/history ')).toEqual([
      { value: '0', label: 'Rotate the token on staging', detail: '9:44 am', prose: true },
      { value: '1', label: 'Why does the webhook 404?', detail: '5 Mar 2024', prose: true },
      { value: '2', label: 'Check the staging webhook', detail: '4 Mar 2024', prose: true },
    ])
    expect(source().options('/history')).toEqual([])
    expect(source().options('see /history ')).toEqual([])
    expect(source().options('/HISTORY ')).toHaveLength(3)
  })

  it('finds the messages holding every word, in any order and case', () => {
    expect(labels('/history WEBHOOK staging')).toEqual(['Check the staging webhook'])
    expect(labels('/history staging')).toEqual(['Rotate the token on staging', 'Check the staging webhook'])
  })

  it('searches the whole text and shows the line that matched', () => {
    expect(labels('/history renewal')).toEqual(['It started after the **renewal**.'])
  })

  it('says why it lists nothing, and stays open on that row', () => {
    const row = (detail: string) => [{ value: '', detail, disabled: true }]
    expect(source(PROMPTS, true).options('/history ')).toEqual(row('Loading messages…'))
    expect(source(null).options('/history ')).toEqual(row('Could not load the messages'))
    expect(source([]).options('/history ')).toEqual(row('No messages sent in this conversation yet'))
    expect(source().options('/history nginx')).toEqual(row('No matching messages'))
  })

  it('puts the whole message picked in the box', () => {
    const s = source()
    const choice = s.options('/history renewal')[0]!
    expect(s.apply('/history renewal', choice)).toBe('Why does the webhook 404?\n\nIt started after the **renewal**.')
  })

  it('keeps the command itself from being sent', () => {
    const blocks = source().blocksSend!
    expect(['/history', '/history ', '/history webhook', '/HISTORY'].map(blocks)).toEqual([true, true, true, true])
    expect(['', '/historyx', 'the /history command'].map(blocks)).toEqual([false, false, false])
  })

  it('shows times in the browser\'s zone until the server names one', () => {
    expect(source(PROMPTS, false, null).options('/history ')).toHaveLength(3)
  })
})

describe('historyLine', () => {
  it('starts near a match far into a long line, so the cut row still shows it', () => {
    const line = `${'a'.repeat(70)} webhook fails`
    expect(historyLine(line, ['webhook'])).toBe(`…${'a'.repeat(19)} webhook fails`)
    expect(historyLine(line, [])).toBe(line)
    expect(historyLine(`${'a'.repeat(49)} webhook`, ['webhook'])).toBe(`${'a'.repeat(49)} webhook`)
  })
})
