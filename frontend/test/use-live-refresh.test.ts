import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope } from 'vue'
import { LIVE_REFRESH_MAX_WAIT_MS, useLiveRefresh } from '~/composables/useLiveRefresh'

describe('useLiveRefresh', () => {
  beforeEach(() => void vi.useFakeTimers())
  afterEach(() => void vi.useRealTimers())

  function live(quietMs: number) {
    const refresh = vi.fn()
    const scope = effectScope()
    return { refresh, scope, event: scope.run(() => useLiveRefresh(refresh, quietMs))! }
  }

  it('refreshes once for a burst, when it has been quiet for long enough', () => {
    const { refresh, event } = live(300)
    event()
    vi.advanceTimersByTime(200)
    event()
    vi.advanceTimersByTime(299)
    expect(refresh).toHaveBeenCalledTimes(0)
    vi.advanceTimersByTime(1)
    expect(refresh).toHaveBeenCalledTimes(1)
    vi.advanceTimersByTime(10_000)
    expect(refresh).toHaveBeenCalledTimes(1)
  })

  it('refreshes at the longest wait while events keep coming, and once more after the last', () => {
    const { refresh, event } = live(300)
    for (let at = 0; at < 2 * LIVE_REFRESH_MAX_WAIT_MS + 500; at += 100) {
      event()
      vi.advanceTimersByTime(100)
    }
    expect(refresh).toHaveBeenCalledTimes(2)
    vi.advanceTimersByTime(300)
    expect(refresh).toHaveBeenCalledTimes(3)
  })

  it('drops a refresh still due when its page goes', () => {
    const { refresh, scope, event } = live(300)
    event()
    scope.stop()
    vi.advanceTimersByTime(10_000)
    expect(refresh).toHaveBeenCalledTimes(0)
  })
})
