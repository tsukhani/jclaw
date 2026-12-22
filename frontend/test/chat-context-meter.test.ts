import { beforeAll, describe, it, expect } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import axe from 'axe-core'
import ChatContextMeter from '~/components/ChatContextMeter.vue'
import BilledCostChip from '~/components/BilledCostChip.vue'
import CostAmount from '~/components/CostAmount.vue'
import { billedSplitOf, type BilledSplit } from '~/utils/usage-cost'
import { loadPopoverContent } from './popover-content'
import { until } from './until'

/**
 * JCLAW-314 — ChatContextMeter coverage.
 *
 * The meter renders a token readout (used / what it fills toward) and a thin
 * progress bar, and its hover card says in words what the reading means.
 * Anchors via data-testid attributes on the readout, the bar, the percent and
 * the summary so assertions don't break on adjacent class/style refactors.
 */

type MeterProps = InstanceType<typeof ChatContextMeter>['$props']

beforeAll(loadPopoverContent)

async function openCard(props: MeterProps) {
  const component = await mountSuspended(ChatContextMeter, { props })
  const trigger = component.find('button')
  await trigger.trigger('mouseenter')
  return { component, trigger }
}

/** The pointer leaves the meter, and the card closes once the pointer has had its moment to cross into it. */
async function closeCard(trigger: { trigger: (event: string) => Promise<void> }) {
  await trigger.trigger('mouseleave')
  await new Promise(resolve => setTimeout(resolve, 250))
}

/** The hover card's rows as label → value, read from the teleported popover. */
function rows(): Record<string, string | undefined> {
  return Object.fromEntries(
    [...document.body.querySelectorAll('dl > div')]
      .map(row => [row.querySelector('dt')?.textContent?.trim(), row.querySelector('dd')?.textContent?.trim()])
      .filter(([label]) => label),
  )
}

function text(testId: string): string | undefined {
  return document.body.querySelector(`[data-testid="${testId}"]`)?.textContent?.trim()
}

describe('ChatContextMeter — percentage rendering at 0 / 50 / 95 percent', () => {
  it('renders 0 percent for zero prompt+completion against a non-zero capacity', async () => {
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 0, completionTokens: 0, contextWindow: 100_000 },
    })
    expect(component.find('[data-testid="context-readout"]').text()).toBe('0 / 100.0k')
    expect(component.find('[data-testid="context-bar"]').attributes('style')).toContain('width: 0%')
  })

  it('renders 50 percent for half-full context (50k of 100k)', async () => {
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 30_000, completionTokens: 20_000, contextWindow: 100_000 },
    })
    expect(component.find('[data-testid="context-readout"]').text()).toBe('50,000 / 100.0k')
    expect(component.find('[data-testid="context-bar"]').attributes('style')).toContain('width: 50%')
  })

  it('repeats the bar under the card\'s title, in the same fill and color', async () => {
    const { trigger } = await openCard({ promptTokens: 30_000, completionTokens: 20_000, contextWindow: 100_000 })
    const bar = document.body.querySelector<HTMLElement>('[data-testid="context-card-bar"]')!
    expect(bar.style.width).toBe('50%')
    expect(bar.classList.contains('bg-ok')).toBe(true)
    await closeCard(trigger)
  })

  it('draws no card bar when there is nothing to fill toward', async () => {
    const { trigger } = await openCard({ promptTokens: 150, completionTokens: 0 })
    expect(document.body.querySelector('[data-testid="context-card-bar"]')).toBeNull()
    await closeCard(trigger)
  })

  it('renders the red coloring at 95 percent of the model window', async () => {
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 90_000, completionTokens: 5_000, contextWindow: 100_000 },
    })
    expect(component.find('[data-testid="context-readout"]').text()).toBe('95,000 / 100.0k')
    const bar = component.find('[data-testid="context-bar"]')
    expect(bar.attributes('style')).toContain('width: 95%')
    expect(bar.classes()).toContain('bg-danger')
  })
})

describe('ChatContextMeter — filling toward the summary point', () => {
  it('fills toward where older messages get summarized, not the model window', async () => {
    const { component, trigger } = await openCard({
      promptTokens: 28_025, completionTokens: 179, contextWindow: 1_048_576, compactAt: 150_000,
    })

    expect(component.find('[data-testid="context-readout"]').text()).toBe('28,204 / 150.0k')
    // 28,204 / 150,000 as CSS serializes it, to six significant digits.
    expect(component.find('[data-testid="context-bar"]').attributes('style')).toContain('width: 18.8027%')
    expect(text('context-percent')).toBe('19% full')
    expect(text('context-summary')).toBe('The agent rereads this conversation every time it answers: 28,204 tokens right now. '
      + 'At about 150,000, JClaw summarizes the oldest messages to make room.')
    expect(rows()['Model\'s limit']).toBe('1,048,576 tokens')
    await closeCard(trigger)
  })

  it('turns amber at 80 percent of the summary point and not one token before', async () => {
    const at = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 120_000, completionTokens: 0, contextWindow: 1_048_576, compactAt: 150_000 },
    })
    const below = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 119_999, completionTokens: 0, contextWindow: 1_048_576, compactAt: 150_000 },
    })

    expect(at.find('[data-testid="context-bar"]').classes()).toContain('bg-warning')
    expect(below.find('[data-testid="context-bar"]').classes()).toContain('bg-ok')
  })

  it('turns red only near the model window, where messages are cut rather than summarized', async () => {
    const at = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 90_000, completionTokens: 0, contextWindow: 100_000 },
    })
    const below = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 89_999, completionTokens: 0, contextWindow: 100_000 },
    })

    expect(at.find('[data-testid="context-bar"]').classes()).toContain('bg-danger')
    expect(below.find('[data-testid="context-bar"]').classes()).toContain('bg-warning')
  })

  it('names the model window as the limit when no summary point is known, and has no separate limit row', async () => {
    const { trigger } = await openCard({ promptTokens: 1_000, completionTokens: 200, contextWindow: 100_000 })

    expect(text('context-summary')).toBe('The agent rereads this conversation every time it answers: 1,200 tokens right now. '
      + 'This model can take 100,000 at most.')
    expect(rows()['Model\'s limit']).toBeUndefined()
    await closeCard(trigger)
  })

  it('says only what it holds when neither a summary point nor a window is known', async () => {
    const { component, trigger } = await openCard({ promptTokens: 100, completionTokens: 50, contextWindow: null })

    expect(component.find('[data-testid="context-readout"]').text()).toBe('150 / —')
    expect(text('context-summary')).toBe('The agent rereads this conversation every time it answers: 150 tokens right now.')
    expect(text('context-percent')).toBeUndefined()
    await closeCard(trigger)
  })

  it('names only the summary point past 80% and past 100%, with no count of messages a summary needs', async () => {
    const near = await openCard({ promptTokens: 55_589, completionTokens: 0, contextWindow: 131_072, compactAt: 65_536, compactionCount: 1 })
    expect(text('context-summary')).toBe('The agent rereads this conversation every time it answers: 55,589 tokens right now. '
      + 'At about 65,536, JClaw summarizes the oldest messages to make room.')
    await closeCard(near.trigger)

    const past = await openCard({ promptTokens: 70_000, completionTokens: 0, contextWindow: 131_072, compactAt: 65_536 })
    expect(text('context-summary')).toBe('The agent rereads this conversation every time it answers: 70,000 tokens right now. '
      + 'At about 65,536, JClaw summarizes the oldest messages to make room.')
    await closeCard(past.trigger)
  })

  it('says the last reply\'s reading is out of date once its oldest messages were summarized after it', async () => {
    const { trigger } = await openCard({
      promptTokens: 68_000, completionTokens: 316, contextWindow: 131_072, compactAt: 65_536, summarizedSinceReply: true,
    })

    expect(text('context-summary')).toBe('The agent\'s last reply reread 68,316 tokens of this conversation. Its oldest '
      + 'messages have since been summarized, so the next reply starts from a shorter conversation.')
    await closeCard(trigger)
  })

  it('says the oldest messages are left out when the chat comes near the model\'s own limit', async () => {
    const { trigger } = await openCard({ promptTokens: 90_000, completionTokens: 0, contextWindow: 100_000 })

    expect(text('context-summary')).toBe('The agent rereads this conversation every time it answers: 90,000 tokens right now. '
      + 'This model can take 100,000 at most. This close to the model\'s limit, the oldest messages are left out of what it reads.')
    await closeCard(trigger)
  })

  it('says there is nothing to measure before the first reply', async () => {
    const { trigger } = await openCard({ promptTokens: 0, completionTokens: 0, contextWindow: 100_000, compactAt: 50_000 })

    expect(text('context-summary')).toBe('Nothing to measure until the agent replies.')
    await closeCard(trigger)
  })
})

describe('ChatContextMeter — capacity handling edge cases', () => {
  it('clamps to 100 percent when used tokens exceed the context window', async () => {
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 150_000, completionTokens: 0, contextWindow: 100_000 },
    })
    const bar = component.find('[data-testid="context-bar"]')
    expect(bar.attributes('style')).toContain('width: 100%')
    expect(bar.classes()).toContain('bg-danger')
  })

  it('treats nullish promptTokens/completionTokens as zero', async () => {
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: null, completionTokens: null, contextWindow: 50_000 },
    })
    expect(component.find('[data-testid="context-readout"]').text()).toBe('0 / 50.0k')
  })
})

describe('ChatContextMeter — the conversation so far', () => {
  it('shows replies and cost when the cost summary has them', async () => {
    const { trigger } = await openCard({
      promptTokens: 100, completionTokens: 50, contextWindow: 50_000, costLabel: '$0.0042', turnCount: 3,
    })

    expect(rows().Replies).toBe('3')
    expect(rows().Cost).toBe('$0.0042')
    await closeCard(trigger)
  })

  it('says how many side answers the totals include, after the replies, only when there are any', async () => {
    const some = await openCard({
      promptTokens: 100, completionTokens: 50, contextWindow: 50_000, costLabel: '$0.2370', turnCount: 2, sideAnswerCount: 1,
    })
    expect(rows()).toMatchObject({ 'Replies': '2', 'Side answers': '1', 'Cost': '$0.2370' })
    expect(Object.keys(rows()).filter(k => k === 'Replies' || k === 'Side answers')).toEqual(['Replies', 'Side answers'])
    await closeCard(some.trigger)

    const none = await openCard({
      promptTokens: 100, completionTokens: 50, contextWindow: 50_000, costLabel: '$0.2040', turnCount: 2, sideAnswerCount: 0,
    })
    expect(rows()['Side answers']).toBeUndefined()
    expect(rows().Replies).toBe('2')
    await closeCard(none.trigger)
  })

  it('puts a chip beside the cost that compares the bills with their estimate on focus (JF-1229)', async () => {
    // A bill 18% over its list price × tokens of $0.10, a reply with only list price, and a bill with no list price.
    const listed = { prompt: 1_000_000, completion: 0, total: 1_000_000, reasoning: 0, cached: 0, durationMs: 1,
      promptPrice: 0.1, completionPrice: 0, modelProvider: 'openrouter', modelId: 'z-ai/glm-5.3-flash' }
    const costSplit = billedSplitOf([{ ...listed, costUsd: 0.118 }, listed,
      { prompt: 100, completion: 10, total: 110, reasoning: 0, cached: 0, durationMs: 1, modelProvider: 'openrouter', modelId: 'openrouter/auto', costUsd: 0.05 }])
    const { component } = await openCard({
      promptTokens: 100, completionTokens: 50, contextWindow: 50_000, costLabel: '$0.2680', costSplit, turnCount: 3,
    })

    expect(rows().Cost).toBe('$0.2680▲ 18%')
    const chip = document.body.querySelector<HTMLButtonElement>('[data-testid="billed-diff-chip"]')!
    expect(chip.getAttribute('aria-label')).toBe('Billed 18% above the estimate')
    chip.focus()
    chip.dispatchEvent(new FocusEvent('focus'))
    await new Promise(resolve => setTimeout(resolve, 0))
    expect(document.body.querySelector('[role="tooltip"]')?.textContent).toBe([
      'Billed by openrouter for 1 turn: $0.1180',
      'Estimate for that turn: $0.1000',
      'Difference: +$0.0180 (+18%)',
      '1 billed turn has no list price and is left out.',
    ].join('\n'))
    component.unmount()
  })

  it('shows the totals for side answers alone, with no reply and no cost to count', async () => {
    const { trigger } = await openCard({
      promptTokens: 100, completionTokens: 50, contextWindow: 50_000, turnCount: 0, sideAnswerCount: 1,
    })
    expect(document.body.textContent).toContain('So far in this conversation')
    expect(rows()['Side answers']).toBe('1')
    expect(rows().Replies).toBeUndefined()
    await closeCard(trigger)
  })

  it('shows the tokens processed, with what that number counts, only when there are any', async () => {
    const some = await openCard({ promptTokens: 100, completionTokens: 50, contextWindow: 50_000, cumulativeTokens: 9_876 })
    expect(rows()['Tokens processed']).toBe('9,876')
    expect(document.body.textContent).toContain('Tokens processed counts every reread, as providers bill it.')
    await closeCard(some.trigger)

    const none = await openCard({ promptTokens: 100, completionTokens: 50, contextWindow: 50_000, cumulativeTokens: 0 })
    expect(rows()['Tokens processed']).toBeUndefined()
    expect(document.body.textContent).not.toContain('counts every reread')
    await closeCard(none.trigger)
  })

  it('shows messages, your messages and summaries, zero included', async () => {
    const { trigger } = await openCard({
      promptTokens: 100, completionTokens: 50, contextWindow: 50_000, messageCount: 1234, userPromptCount: 56, compactionCount: 0,
    })

    expect(rows()['All saved messages']).toBe('1,234')
    expect(rows()['Your messages']).toBe('56')
    expect(rows()['Summarized so far']).toBe('Not yet')
    await closeCard(trigger)
  })

  it('counts summaries in words: once, then a number of times', async () => {
    const once = await openCard({ promptTokens: 100, completionTokens: 50, contextWindow: 50_000, compactionCount: 1 })
    expect(rows()['Summarized so far']).toBe('Once')
    await closeCard(once.trigger)

    const twice = await openCard({ promptTokens: 100, completionTokens: 50, contextWindow: 50_000, compactionCount: 2 })
    expect(rows()['Summarized so far']).toBe('2 times')
    await closeCard(twice.trigger)
  })

  it('shows no count it has no value for, rather than a zero', async () => {
    const { trigger } = await openCard({
      promptTokens: 100, completionTokens: 50, contextWindow: 50_000, messageCount: null, userPromptCount: null, compactionCount: null,
    })

    expect(rows()['All saved messages']).toBeUndefined()
    expect(rows()['Your messages']).toBeUndefined()
    expect(rows()['Summarized so far']).toBeUndefined()
    expect(document.body.textContent).not.toContain('So far in this conversation')
    await closeCard(trigger)
  })
})

describe('ChatContextMeter — trigger button interactions', () => {
  it('opens the popover on mouseenter and closes on mouseleave', async () => {
    const { component, trigger } = await openCard({ promptTokens: 100, completionTokens: 50, contextWindow: 50_000 })
    expect(component.html() + document.body.innerHTML).toContain('Conversation memory')
    await closeCard(trigger)
    await trigger.trigger('focus')
    await trigger.trigger('blur')
  })

  it('closes when the pointer leaves and leaves focus in the message box it was in', async () => {
    const composer = document.createElement('textarea')
    document.body.appendChild(composer)
    composer.focus()
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 100, completionTokens: 50, contextWindow: 50_000 },
      attachTo: document.body,
    })
    const trigger = component.find('button')
    try {
      await trigger.trigger('mouseenter')
      expect(text('context-summary')).toBeDefined()

      await closeCard(trigger)
      await new Promise(resolve => setTimeout(resolve, 50))

      expect(document.activeElement).toBe(composer)
      expect(text('context-summary')).toBeUndefined()
    }
    finally {
      component.unmount()
      composer.remove()
    }
  })

  it('stays open while the pointer crosses from the meter into the card, and closes once it has left both', async () => {
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 100, completionTokens: 50, contextWindow: 50_000 },
      attachTo: document.body,
    })
    const trigger = component.find('button')
    try {
      await trigger.trigger('mouseenter')
      await trigger.trigger('mouseleave')
      const content = document.body.querySelector('[data-slot="popover-content"]')!
      content.dispatchEvent(new MouseEvent('mouseenter'))
      await new Promise(resolve => setTimeout(resolve, 250))
      expect(text('context-summary')).toBeDefined()

      content.dispatchEvent(new MouseEvent('mouseleave'))
      await new Promise(resolve => setTimeout(resolve, 250))
      expect(text('context-summary')).toBeUndefined()
    }
    finally {
      component.unmount()
    }
  })

  it('stays open when the pointer comes back onto the meter from the chip\'s tip, and closes once it leaves the meter', async () => {
    const costSplit = billedSplitOf([{ prompt: 100, completion: 10, total: 110, reasoning: 0, cached: 0, durationMs: 1,
      modelProvider: 'openrouter', modelId: 'openrouter/auto', costUsd: 0.05 }])
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 100, completionTokens: 50, contextWindow: 50_000, costLabel: '$0.0500', costSplit, turnCount: 1 },
      attachTo: document.body,
    })
    const trigger = component.find('button')
    try {
      await trigger.trigger('mouseenter')
      await trigger.trigger('mouseleave')
      const content = document.body.querySelector('[data-slot="popover-content"]')!
      content.dispatchEvent(new MouseEvent('mouseenter'))
      const costChip = component.findComponent(BilledCostChip)
      costChip.vm.$emit('tip-open', true)
      content.dispatchEvent(new MouseEvent('mouseleave'))
      await trigger.trigger('mouseenter')
      costChip.vm.$emit('tip-open', false)
      await new Promise(resolve => setTimeout(resolve, 250))
      expect(text('context-summary')).toBeDefined()

      await trigger.trigger('mouseleave')
      await new Promise(resolve => setTimeout(resolve, 250))
      expect(text('context-summary')).toBeUndefined()
    }
    finally {
      component.unmount()
    }
  })

  it('leaves focus in the message box when the pointer opens a card holding a chip, and keeps it open while the chip\'s tip is', async () => {
    const composer = document.createElement('textarea')
    document.body.appendChild(composer)
    composer.focus()
    const costSplit = billedSplitOf([{ prompt: 100, completion: 10, total: 110, reasoning: 0, cached: 0, durationMs: 1,
      modelProvider: 'openrouter', modelId: 'openrouter/auto', costUsd: 0.05 }])
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 100, completionTokens: 50, contextWindow: 50_000, costLabel: '$0.0500', costSplit, turnCount: 1 },
      attachTo: document.body,
    })
    const trigger = component.find('button')
    const chip = () => document.body.querySelector<HTMLButtonElement>('[data-testid="billed-diff-chip"]')
    try {
      await trigger.trigger('mouseenter')
      await new Promise(resolve => setTimeout(resolve, 50))
      expect(chip()).not.toBeNull()
      expect(document.activeElement).toBe(composer)

      chip()!.focus()
      chip()!.dispatchEvent(new FocusEvent('focus'))
      await new Promise(resolve => setTimeout(resolve, 0))
      document.body.querySelector('[data-slot="popover-content"]')!.dispatchEvent(new MouseEvent('mouseleave'))
      await new Promise(resolve => setTimeout(resolve, 50))
      expect(text('context-summary')).toBeDefined()
    }
    finally {
      component.unmount()
      composer.remove()
    }
  })

  it('opens from the keyboard onto its cost chip, keeps the card past the tip\'s Escape, and hands focus back on Tab', async () => {
    const costSplit = billedSplitOf([{ prompt: 100, completion: 10, total: 110, reasoning: 0, cached: 0, durationMs: 1,
      modelProvider: 'openrouter', modelId: 'openrouter/auto', costUsd: 0.05 }])
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 100, completionTokens: 50, contextWindow: 50_000, costLabel: '$0.0500', costSplit, turnCount: 1 },
      attachTo: document.body,
    })
    const trigger = component.find('button').element as HTMLButtonElement
    const chip = () => document.body.querySelector<HTMLButtonElement>('[data-testid="billed-diff-chip"]')
    const tip = () => document.body.querySelector('[role="tooltip"]')?.textContent
    try {
      trigger.focus()
      await new Promise(resolve => setTimeout(resolve, 50))
      expect(document.activeElement).toBe(chip())
      expect(tip()).toBe('Billed by openrouter for 1 turn: $0.0500\nTheir models have no list price to compare against.')

      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await new Promise(resolve => setTimeout(resolve, 50))
      expect(tip()).toBeUndefined()
      expect(text('context-summary')).toBeDefined()

      chip()!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Tab', bubbles: true, cancelable: true }))
      await new Promise(resolve => setTimeout(resolve, 50))
      expect(document.activeElement).toBe(trigger)
      expect(text('context-summary')).toBeUndefined()
    }
    finally {
      component.unmount()
    }
  })

  it('opens on keyboard focus and lets focus move on, closing behind it', async () => {
    const next = document.createElement('button')
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 100, completionTokens: 50, contextWindow: 50_000 },
      attachTo: document.body,
    })
    document.body.appendChild(next)
    const trigger = component.find('button')
    try {
      ;(trigger.element as HTMLButtonElement).focus()
      await new Promise(resolve => setTimeout(resolve, 0))
      expect(text('context-summary')).toBeDefined()

      next.focus()
      await new Promise(resolve => setTimeout(resolve, 50))

      expect(document.activeElement).toBe(next)
      expect(text('context-summary')).toBeUndefined()
    }
    finally {
      component.unmount()
      next.remove()
    }
  })

  it('renders the trigger right-side raw when small and kFormatted from 1000', async () => {
    const c1 = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 0, completionTokens: 0, contextWindow: 100 },
    })
    expect(c1.find('[data-testid="context-readout"]').text()).toBe('0 / 100')

    const c2 = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 0, completionTokens: 0, contextWindow: 1000 },
    })
    expect(c2.find('[data-testid="context-readout"]').text()).toBe('0 / 1.00k')
  })

  it('formats sub-1% usage with one decimal place in the percent label', async () => {
    const { trigger } = await openCard({ promptTokens: 200, completionTokens: 0, contextWindow: 100_000 })
    expect(text('context-percent')).toBe('0.2% full')
    await closeCard(trigger)
  })
})

describe('ChatContextMeter — the cost\'s breakdown on hover, focus and tap (JF-1319)', () => {
  const costSplit = billedSplitOf([{ prompt: 100, completion: 10, total: 110, reasoning: 0, cached: 0, durationMs: 1,
    modelProvider: 'openrouter', modelId: 'openrouter/auto', costUsd: 0.05 }])
  const BREAKDOWN = '$0.0500 billed\nopenrouter/openrouter/auto: $0.0500 / 1 turn'
  // The split leads the cost's own tip, so the chip beside it starts with what it adds (JF-1383).
  const CHIP_TIP = 'Billed by openrouter for 1 turn: $0.0500\nTheir models have no list price to compare against.'
  const amount = () => document.body.querySelector<HTMLButtonElement>('[data-testid="cost-breakdown-trigger"]')
  const chip = () => document.body.querySelector<HTMLButtonElement>('[data-testid="billed-diff-chip"]')
  const content = () => document.body.querySelector('[data-slot="popover-content"]')!
  const tips = () => [...document.body.querySelectorAll('[role="tooltip"]')].map(t => t.textContent)
  const onlyTip = (shown: string) => tips().length === 1 && tips()[0] === shown
  const costRow = () => [...document.body.querySelectorAll('dl > div')]
    .find(row => row.querySelector('dt')?.textContent?.trim() === 'Cost')!
  const tab = (el: Element, shiftKey = false) =>
    el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Tab', shiftKey, bubbles: true, cancelable: true }))

  async function mountMeter(costTooltip: string | null, split: BilledSplit | null = costSplit) {
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 100, completionTokens: 50, contextWindow: 50_000, costLabel: '$0.0500', costTooltip,
        costSplit: split, turnCount: 1 },
      attachTo: document.body,
    })
    const trigger = component.find('button')
    return { component, trigger, triggerEl: trigger.element as HTMLButtonElement }
  }

  it('opens from the keyboard onto its cost, whose tip shows the breakdown, and puts it in no title', async () => {
    const { component, triggerEl } = await mountMeter(BREAKDOWN)
    try {
      triggerEl.focus()
      await until(() => document.activeElement === amount() && tips().length > 0)
      expect(tips()).toEqual([BREAKDOWN])
      expect(costRow().hasAttribute('title')).toBe(false)
      const shown = amount()!.querySelector('span')!
      expect([shown.textContent, shown.className]).toEqual(['$0.0500', 'tabular-nums'])
    }
    finally {
      component.unmount()
    }
  })

  it('Tabs from the cost to its chip, and from the chip back to the meter, closing the card', async () => {
    const { component, triggerEl } = await mountMeter(BREAKDOWN)
    try {
      triggerEl.focus()
      await until(() => document.activeElement === amount())

      tab(amount()!)
      await until(() => document.activeElement === chip() && onlyTip(CHIP_TIP))
      expect(tips()).toEqual([CHIP_TIP])

      tab(chip()!)
      await until(() => document.activeElement === triggerEl && text('context-summary') === undefined)
      expect(document.activeElement).toBe(triggerEl)
      expect(text('context-summary')).toBeUndefined()
    }
    finally {
      component.unmount()
    }
  })

  it('steps back on Shift+Tab, from the chip to the cost and from the cost to the meter, closing the card', async () => {
    const { component, triggerEl } = await mountMeter(BREAKDOWN)
    try {
      triggerEl.focus()
      await until(() => document.activeElement === amount())
      tab(amount()!)
      await until(() => document.activeElement === chip() && onlyTip(CHIP_TIP))

      tab(chip()!, true)
      await until(() => document.activeElement === amount() && onlyTip(BREAKDOWN))
      expect(tips()).toEqual([BREAKDOWN])

      tab(amount()!, true)
      await until(() => document.activeElement === triggerEl && text('context-summary') === undefined)
      expect(document.activeElement).toBe(triggerEl)
      expect(text('context-summary')).toBeUndefined()
    }
    finally {
      component.unmount()
    }
  })

  it('opens the breakdown on a tap and closes it on the next, leaving the card open', async () => {
    const { component, trigger } = await mountMeter(BREAKDOWN)
    const tap = () => amount()!.dispatchEvent(new PointerEvent('click', { bubbles: true, pointerType: 'touch' }))
    try {
      await trigger.trigger('mouseenter')
      tap()
      await until(() => tips().length > 0)
      expect(tips()).toEqual([BREAKDOWN])

      tap()
      await until(() => tips().length === 0)
      expect(text('context-summary')).toBeDefined()
    }
    finally {
      component.unmount()
    }
  })

  it('closes the breakdown on Escape, leaving focus on the cost and the card open', async () => {
    const { component, triggerEl } = await mountMeter(BREAKDOWN)
    try {
      triggerEl.focus()
      await until(() => document.activeElement === amount() && tips().length > 0)

      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await until(() => tips().length === 0)
      await new Promise(resolve => setTimeout(resolve, 300))
      expect(document.activeElement).toBe(amount())
      expect(text('context-summary')).toBeDefined()
    }
    finally {
      component.unmount()
    }
  })

  it.each([[''], [null]])('shows a cost with no breakdown (%j) as plain text, with no tab stop and no tip', async (costTooltip) => {
    const { component, triggerEl } = await mountMeter(costTooltip)
    try {
      triggerEl.focus()
      await until(() => document.activeElement === chip())
      expect(amount()).toBeNull()
      expect([...content().querySelectorAll('button')]).toEqual([chip()])
      expect(rows().Cost).toBe('$0.0500billed')
      expect(costRow().hasAttribute('title')).toBe(false)
    }
    finally {
      component.unmount()
    }
  })

  it('hands focus back to the meter on Tab from a cost with no chip beside it', async () => {
    const { component, triggerEl } = await mountMeter(BREAKDOWN, null)
    try {
      triggerEl.focus()
      await until(() => document.activeElement === amount())
      expect(chip()).toBeNull()

      tab(amount()!)
      await until(() => document.activeElement === triggerEl && text('context-summary') === undefined)
    }
    finally {
      component.unmount()
    }
  })

  // One tip closes as the other opens, so either may report last.
  it.each([['cost', 'chip'], ['chip', 'cost']] as const)(
    'stays open while either tip is: the %s\'s closing leaves it open for the %s\'s',
    async (first, second) => {
      const { component, trigger } = await mountMeter(BREAKDOWN)
      try {
        await trigger.trigger('mouseenter')
        await trigger.trigger('mouseleave')
        content().dispatchEvent(new MouseEvent('mouseenter'))
        const tipOf = { cost: component.findComponent(CostAmount), chip: component.findComponent(BilledCostChip) }
        tipOf[second].vm.$emit('tip-open', true)
        tipOf[first].vm.$emit('tip-open', true)
        content().dispatchEvent(new MouseEvent('mouseleave'))
        tipOf[first].vm.$emit('tip-open', false)
        await new Promise(resolve => setTimeout(resolve, 300))
        expect(text('context-summary')).toBeDefined()

        tipOf[second].vm.$emit('tip-open', false)
        await until(() => text('context-summary') === undefined)
      }
      finally {
        component.unmount()
      }
    },
  )

  // A bill that matches its estimate leaves nothing for the chip to show, though the chip stays mounted.
  const matchedSplit = billedSplitOf([{ prompt: 1_000_000, completion: 0, total: 1_000_000, reasoning: 0, cached: 0,
    durationMs: 1, modelProvider: 'openrouter', modelId: 'openrouter/auto', promptPrice: 1, completionPrice: 0, costUsd: 1 }])
  it.each([['its split goes', null], ['its bill comes to match its estimate', matchedSplit]] as const)(
    'closes on the pointer leaving after its chip went under the chip\'s open tip, as %s (JF-1383)',
    async (_case, nextSplit) => {
      const { component, trigger } = await mountMeter(BREAKDOWN)
      try {
        await trigger.trigger('mouseenter')
        await trigger.trigger('mouseleave')
        content().dispatchEvent(new MouseEvent('mouseenter'))
        chip()!.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
        await until(() => onlyTip(CHIP_TIP))

        await component.setProps({ costSplit: nextSplit })
        await until(() => chip() === null && tips().length === 0)
        expect(text('context-summary')).toBeDefined()

        content().dispatchEvent(new MouseEvent('mouseleave'))
        await until(() => text('context-summary') === undefined)
      }
      finally {
        component.unmount()
      }
    },
  )

  it('closes as ever on the pointer leaving after the card closed under the cost\'s open tip', async () => {
    const { component, trigger, triggerEl } = await mountMeter(BREAKDOWN)
    const next = document.createElement('button')
    document.body.appendChild(next)
    try {
      await trigger.trigger('mouseenter')
      amount()!.dispatchEvent(new PointerEvent('pointermove', { bubbles: true, pointerType: 'mouse' }))
      await until(() => tips().length > 0)
      // Focus elsewhere closes the card, with the tip the pointer opened still open in it.
      triggerEl.focus()
      next.focus()
      await until(() => text('context-summary') === undefined)

      await trigger.trigger('mouseenter')
      expect(text('context-summary')).toBeDefined()
      await trigger.trigger('mouseleave')
      await until(() => text('context-summary') === undefined)
    }
    finally {
      component.unmount()
      next.remove()
    }
  })
})

describe('ChatContextMeter — the compact readout a phone-width header shows', () => {
  it('shows the share of the limit in place of the two counts', async () => {
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 50_000, completionTokens: 0, contextWindow: 100_000 },
    })
    expect(component.find('[data-testid="context-readout-compact"]').text()).toBe('50%')
  })

  it('shows the count when no limit is known, rather than a share of nothing', async () => {
    const component = await mountSuspended(ChatContextMeter, {
      props: { promptTokens: 100, completionTokens: 50, contextWindow: null },
    })
    expect(component.find('[data-testid="context-readout-compact"]').text()).toBe('150')
  })
})

/**
 * The trigger's accessible name, as axe computes it, at a header width. jsdom applies no Tailwind, so the readout the
 * container query hides at that width is hidden here by the very class that hides it in the browser.
 */
async function nameAt(width: 'compact' | 'wide', props: MeterProps): Promise<string> {
  const component = await mountSuspended(ChatContextMeter, { props, attachTo: document.body })
  try {
    const button = component.find('button').element as HTMLButtonElement
    const hiddenBy = width === 'wide' ? '@[44rem]/conv:hidden' : '@max-[44rem]/conv:hidden'
    const hidden = [...button.querySelectorAll<HTMLElement>('*')].filter(el => el.classList.contains(hiddenBy))
    expect(hidden).toHaveLength(1)
    for (const el of hidden) el.style.display = 'none'
    axe.setup(document)
    try {
      return axe.commons.text.accessibleText(button)
    }
    finally {
      axe.teardown()
    }
  }
  finally {
    component.unmount()
  }
}

describe('ChatContextMeter — the button\'s name starts with the readout the header shows (WCAG 2.5.3)', () => {
  const half = { promptTokens: 30_000, completionTokens: 20_000, contextWindow: 100_000 }
  const noLimit = { promptTokens: 1_000, completionTokens: 234, contextWindow: null }

  it('names the counts first, then the share, at full width', async () => {
    expect(await nameAt('wide', half)).toBe('50,000 / 100.0k tokens, conversation memory 50% full')
  })

  it('names the share first, then the counts, at phone width', async () => {
    expect(await nameAt('compact', half)).toBe('50% full, conversation memory, 50,000 / 100.0k tokens')
  })

  it('counts toward the summary point when one is known', async () => {
    const props = { promptTokens: 28_025, completionTokens: 179, contextWindow: 1_048_576, compactAt: 150_000 }
    expect(await nameAt('wide', props)).toBe('28,204 / 150.0k tokens, conversation memory 19% full')
    expect(await nameAt('compact', props)).toBe('19% full, conversation memory, 28,204 / 150.0k tokens')
  })

  it('names the count in tokens at phone width when no limit is known', async () => {
    expect(await nameAt('compact', noLimit)).toBe('1,234 tokens, conversation memory')
  })

  it('names the count in tokens at full width when no limit is known, leaving out the dash that stands for one', async () => {
    expect(await nameAt('wide', noLimit)).toBe('1,234 tokens, conversation memory')
    const component = await mountSuspended(ChatContextMeter, { props: noLimit })
    expect(component.find('[data-testid="context-readout"]').text()).toBe('1,234 / —')
  })

  it('names a conversation with no reply yet by its zero, with a limit and without', async () => {
    const empty = { promptTokens: 0, completionTokens: 0 }
    expect(await nameAt('compact', { ...empty, contextWindow: null })).toBe('0 tokens, conversation memory')
    expect(await nameAt('wide', { ...empty, contextWindow: null })).toBe('0 tokens, conversation memory')
    expect(await nameAt('compact', { ...empty, contextWindow: 100_000 })).toBe('0% full, conversation memory, 0 / 100.0k tokens')
    expect(await nameAt('wide', { ...empty, contextWindow: 100_000 })).toBe('0 / 100.0k tokens, conversation memory 0% full')
  })
})
