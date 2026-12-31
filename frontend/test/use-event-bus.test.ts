import { describe, it, expect, vi, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { setResponseHeader, setResponseStatus } from 'h3'
import { createFetchError } from 'ofetch'
import { useState } from '#app'
import { useEventBus } from '~/composables/useEventBus'

// What /api/status answers: JClaw itself, the restart narrator standing in for it, another error, nothing at all (the
// port refuses while the new JVM boots), or a proxy's 502 for that same gap.
const probe = vi.hoisted(() => ({ answer: 'ok' as 'ok' | 'restarting' | 'error' | 'refused' | 'gateway' }))

// The in-process test server always answers, so a refused connection is a rejected $fetch, as a browser's would be.
mockNuxtImport('$fetch', () => {
  const real = () => globalThis.$fetch as unknown as {
    (url: string, opts?: Record<string, unknown>): Promise<unknown>
    raw: (url: string, opts?: Record<string, unknown>) => Promise<unknown>
  }
  const fetch = (url: string, opts?: Record<string, unknown>) => real()(url, opts)
  fetch.raw = (url: string, opts?: Record<string, unknown>) => probe.answer === 'refused' && url === '/api/status'
    ? Promise.reject(createFetchError({ request: url, options: opts ?? {}, error: new TypeError('fetch failed') } as never))
    : real().raw(url, opts)
  return fetch
})

registerEndpoint('/api/status', {
  method: 'GET',
  handler: (event) => {
    const statusAnswer = probe.answer
    if (statusAnswer === 'ok') return { status: 'ok' }
    if (statusAnswer === 'error') {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error', message: 'boom' }
    }
    if (statusAnswer === 'gateway') {
      setResponseStatus(event, 502)
      return 'Bad Gateway'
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
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout', 'Date'] })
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
        probe.answer = 'restarting'
        const waits: Array<number | null> = []
        for (let i = 0; i < 12; i++) waits.push(await failAndTimeRetry())
        expect(waits).toEqual(Array(12).fill(5))
      }
      finally {
        probe.answer = 'ok'
        vi.useRealTimers()
      }
    })

    it('backs off 5 s doubling to 60 s, and stops after ten tries, when JClaw is not restarting', async () => {
      try {
        await freshBus()
        probe.answer = 'error'
        const waits: Array<number | null> = []
        for (let i = 0; i < 11; i++) waits.push(await failAndTimeRetry())
        expect(waits).toEqual([5, 10, 20, 40, 60, 60, 60, 60, 60, 60, null])
      }
      finally {
        probe.answer = 'ok'
        vi.useRealTimers()
      }
    })

    it('waits 5 s after every drop of a stream that had opened, with no message on it, and never stops', async () => {
      try {
        await freshBus()
        const waits: Array<number | null> = []
        for (let i = 0; i < 11; i++) {
          BusSource.all.at(-1)!.onopen!()
          waits.push(await failAndTimeRetry())
        }
        expect(waits).toEqual(Array(11).fill(5))
      }
      finally {
        vi.useRealTimers()
      }
    })

    it('starts the backoff over once a stream opens after failures to open', async () => {
      try {
        await freshBus()
        expect([await failAndTimeRetry(), await failAndTimeRetry(), await failAndTimeRetry()]).toEqual([5, 10, 20])
        BusSource.all.at(-1)!.onopen!()
        expect([await failAndTimeRetry(), await failAndTimeRetry()]).toEqual([5, 10])
      }
      finally {
        vi.useRealTimers()
      }
    })

    it('retries every second through the gap between the narrator and the new JVM, so it is back within a second of JClaw', async () => {
      try {
        await freshBus()
        probe.answer = 'restarting'
        expect(await failAndTimeRetry()).toBe(5)
        probe.answer = 'refused'
        const waits: Array<number | null> = []
        for (let i = 0; i < 5; i++) waits.push(await failAndTimeRetry())
        expect(waits).toEqual([1, 1, 1, 1, 1])
        // The gap's tries count against nothing: once JClaw answers, the backoff starts at its first step.
        probe.answer = 'ok'
        expect(await failAndTimeRetry()).toBe(5)
      }
      finally {
        probe.answer = 'ok'
        vi.useRealTimers()
      }
    })

    it('treats a proxy\'s 502 in that gap as the same restart', async () => {
      try {
        await freshBus()
        probe.answer = 'restarting'
        expect(await failAndTimeRetry()).toBe(5)
        probe.answer = 'gateway'
        expect([await failAndTimeRetry(), await failAndTimeRetry()]).toEqual([1, 1])
      }
      finally {
        probe.answer = 'ok'
        vi.useRealTimers()
      }
    })

    it('backs off as before when nothing answers and the narrator has not answered in the last 30 s', async () => {
      try {
        await freshBus()
        probe.answer = 'refused'
        expect([await failAndTimeRetry(), await failAndTimeRetry(), await failAndTimeRetry()]).toEqual([5, 10, 20])

        await freshBus()
        probe.answer = 'restarting'
        expect(await failAndTimeRetry()).toBe(5)
        await vi.advanceTimersByTimeAsync(30_000)
        probe.answer = 'refused'
        expect([await failAndTimeRetry(), await failAndTimeRetry()]).toEqual([5, 10])
      }
      finally {
        probe.answer = 'ok'
        vi.useRealTimers()
      }
    })

    it('backs off as before once the narrator is gone and JClaw answers', async () => {
      try {
        await freshBus()
        probe.answer = 'restarting'
        expect(await failAndTimeRetry()).toBe(5)
        expect(await failAndTimeRetry()).toBe(5)
        probe.answer = 'ok'
        expect([await failAndTimeRetry(), await failAndTimeRetry()]).toEqual([5, 10])
      }
      finally {
        probe.answer = 'ok'
        vi.useRealTimers()
      }
    })
  })
})
