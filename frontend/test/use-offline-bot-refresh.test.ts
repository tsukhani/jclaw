import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, ref, type Ref } from 'vue'
import type { BotOffline } from '~/types/api'
import { useOfflineBotRefresh } from '~/composables/useOfflineBotRefresh'

type Row = { id: number, offline: BotOffline | null }
const OFFLINE: BotOffline = { since: '2026-12-27T03:00:00Z', reason: 'connection reset by peer', retrying: true }

let reads: number
let answer: () => Promise<Row[]> | Row[]

beforeEach(() => {
  reads = 0
  registerEndpoint('/api/test/bots', () => {
    reads++
    return answer()
  })
  vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
})
afterEach(() => vi.useRealTimers())

async function mountWith(rows: Row[]) {
  const bindings = ref(rows) as Ref<Row[]>
  const page = await mountSuspended(defineComponent({
    setup() {
      useOfflineBotRefresh('/api/test/bots', bindings)
      return () => h('div')
    },
  }))
  return { bindings, page }
}

/** Long enough for an answer the endpoint has given to reach the page: only intervals are faked. */
async function settled() {
  await new Promise(resolve => setTimeout(resolve, 50))
  await flushPromises()
}

describe('useOfflineBotRefresh (JF-1547)', () => {
  it('reads nothing while every bot is connected', async () => {
    answer = () => []
    const { page } = await mountWith([{ id: 7, offline: null }])
    vi.advanceTimersByTime(60_000)
    await settled()
    expect(reads).toBe(0)
    page.unmount()
  })

  it('leaves a list that a save read during its own read', async () => {
    let release!: (rows: Row[]) => void
    answer = () => new Promise<Row[]>((resolve) => {
      release = resolve
    })
    const { bindings, page } = await mountWith([{ id: 7, offline: OFFLINE }])
    vi.advanceTimersByTime(15_000)
    await vi.waitFor(() => expect(reads).toBe(1))

    bindings.value = [{ id: 7, offline: null }, { id: 8, offline: null }]
    release([{ id: 7, offline: OFFLINE }])
    await settled()

    expect(bindings.value).toEqual([{ id: 7, offline: null }, { id: 8, offline: null }])
    page.unmount()
  })
})
