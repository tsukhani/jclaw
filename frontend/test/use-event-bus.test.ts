import { describe, it, expect, vi, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { setResponseHeader, setResponseStatus } from 'h3'
import { useState } from '#app'
import { useEventBus } from '~/composables/useEventBus'

// What /api/status answers: JClaw itself, the restart narrator standing in for it, or another error.
let statusAnswer: 'ok' | 'restarting' | 'error' = 'ok'
registerEndpoint('/api/status', {
  method: 'GET',
  handler: (event) => {
    if (statusAnswer === 'ok') return { status: 'ok' }
    if (statusAnswer === 'error') {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error', message: 'boom' }
    }
    setResponseStatus(event, 503)
    setResponseHeader(event, 'Retry-After', 5)
    return { type: 'error', code: 'restarting', message: 'JClaw is restarting' }
  },
})

class FakeEventSource {
  static latest: FakeEventSource | null = null
  onopen: (() => void) | null = null
  onmessage: ((e: MessageEvent) => void) | null = null
  onerror: (() => void) | null = null

  constructor(readonly url: string) {
    FakeEventSource.latest = this
  }

  close() {}
}

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('useEventBus', () => {
  it('runs an onOpen handler on each (re)connect until its component unmounts', async () => {
    vi.stubGlobal('EventSource', FakeEventSource)
    const opened = vi.fn()
    const wrapper = await mountSuspended(defineComponent({
      setup() {
        useState<boolean>('auth:authenticated').value = true
        useEventBus().onOpen(opened)
        return () => h('div')
      },
    }))
    const source = FakeEventSource.latest
    expect(source?.url).toBe('/api/events')

    source!.onopen!()
    source!.onopen!()
    expect(opened).toHaveBeenCalledTimes(2)

    wrapper.unmount()
    source!.onopen!()
    expect(opened).toHaveBeenCalledTimes(2)
  })

  describe('reconnecting', () => {
    class BusSource {
      static all: BusSource[] = []
      onopen: (() => void) | null = null
      onmessage: ((e: MessageEvent) => void) | null = null
      onerror: (() => void) | null = null
      constructor(readonly url: string) {
        BusSource.all.push(this)
      }

      close() {}
      fail() {
        this.onerror?.()
      }
    }

    /** A fresh bus module, so no other test's attempts count, connected once. */
    async function freshBus() {
      BusSource.all = []
      vi.stubGlobal('EventSource', BusSource)
      vi.resetModules()
      const { useEventBus: fresh } = await import('~/composables/useEventBus')
      await mountSuspended(defineComponent({
        setup() {
          useState<boolean>('auth:authenticated').value = true
          fresh()
          return () => h('div')
        },
      }))
      expect(BusSource.all).toHaveLength(1)
      // Only now: the mount waits on a real timer.
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    }

    /** Fails the newest connection and returns how long the bus waited before its next one. */
    async function failAndTimeRetry(): Promise<number | null> {
      const count = BusSource.all.length
      BusSource.all.at(-1)!.fail()
      await flushPromises()
      for (let waited = 1; waited <= 60; waited++) {
        await vi.advanceTimersByTimeAsync(1000)
        if (BusSource.all.length > count) return waited
      }
      return null
    }

    it('retries every 5 s while the restart narrator answers, so it is back within 5 s of JClaw', async () => {
      try {
        await freshBus()
        statusAnswer = 'restarting'
        const waits: Array<number | null> = []
        for (let i = 0; i < 12; i++) waits.push(await failAndTimeRetry())
        expect(waits).toEqual(Array(12).fill(5))
      }
      finally {
        statusAnswer = 'ok'
        vi.useRealTimers()
      }
    })

    it('backs off 5 s doubling to 60 s, and stops after ten tries, when JClaw is not restarting', async () => {
      try {
        await freshBus()
        statusAnswer = 'error'
        const waits: Array<number | null> = []
        for (let i = 0; i < 11; i++) waits.push(await failAndTimeRetry())
        expect(waits).toEqual([5, 10, 20, 40, 60, 60, 60, 60, 60, 60, null])
      }
      finally {
        statusAnswer = 'ok'
        vi.useRealTimers()
      }
    })

    it('backs off as before once the narrator is gone and JClaw answers', async () => {
      try {
        await freshBus()
        statusAnswer = 'restarting'
        expect(await failAndTimeRetry()).toBe(5)
        expect(await failAndTimeRetry()).toBe(5)
        statusAnswer = 'ok'
        expect([await failAndTimeRetry(), await failAndTimeRetry()]).toEqual([5, 10])
      }
      finally {
        statusAnswer = 'ok'
        vi.useRealTimers()
      }
    })
  })
})
