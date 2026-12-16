import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mount } from '@vue/test-utils'
import ConversationRunningBadge from '~/components/ConversationRunningBadge.vue'

/** JF-1189: the Running badge counts the running turn's time each second, from when the server says it started. */

const STARTED = '2026-12-16T04:00:00Z'

beforeEach(() => {
  vi.useFakeTimers({ now: new Date('2026-12-16T04:00:59Z') })
})
afterEach(() => {
  vi.useRealTimers()
})

describe('ConversationRunningBadge', () => {
  it('counts the turn\'s time up each second, past the minute', async () => {
    const badge = mount(ConversationRunningBadge, { props: { since: STARTED } })
    expect(badge.text()).toBe('Running 0:59')
    expect(badge.attributes('title')).toBe('A turn has been running for 0:59')

    await vi.advanceTimersByTimeAsync(1000)

    expect(badge.text()).toBe('Running 1:00')
    badge.unmount()
  })

  it('shows Running alone, and keeps no timer, for a turn whose start it was not given or cannot read', () => {
    for (const since of [undefined, null, 'not a date']) {
      const badge = mount(ConversationRunningBadge, { props: { since } })

      expect(badge.text()).toBe('Running')
      expect(badge.attributes('title')).toBe('A turn is running')
      expect(vi.getTimerCount()).toBe(0)
      badge.unmount()
    }
  })

  it('stops its timer when it leaves the page', () => {
    const badge = mount(ConversationRunningBadge, { props: { since: STARTED } })
    expect(vi.getTimerCount()).toBe(1)

    badge.unmount()

    expect(vi.getTimerCount()).toBe(0)
  })

  it('starts counting once a start time arrives, and stops when it goes', async () => {
    const badge = mount(ConversationRunningBadge, { props: { since: null } })
    expect(vi.getTimerCount()).toBe(0)

    await badge.setProps({ since: STARTED })
    expect(badge.text()).toBe('Running 0:59')
    expect(vi.getTimerCount()).toBe(1)

    await badge.setProps({ since: null })
    expect(badge.text()).toBe('Running')
    expect(vi.getTimerCount()).toBe(0)
    badge.unmount()
  })
})
