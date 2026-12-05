import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises, type DOMWrapper } from '@vue/test-utils'
import { clearNuxtData } from '#app'
import DefaultLayout from '~/layouts/default.vue'
import { SYSTEM_BACK_DISMISSED_KEY, type SystemBack } from '~/composables/useSystemBack'

// The SSE bus is mocked so a test delivers the server's events to the handlers the layout registers.
const bus = vi.hoisted(() => ({
  handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }>,
  openHandlers: [] as Array<() => void>,
}))
vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => {
    const on = (type: string, handler: (data: unknown, type: string) => void) => {
      bus.handlers.push({ type, handler })
    }
    return { on, off: () => {}, onEvent: on, onOpen: (handler: () => void) => bus.openHandlers.push(handler) }
  },
}))

/** The event stream (re)connecting, as each reconnect after a restart does. */
function reconnect() {
  for (const handler of bus.openHandlers) handler()
}

function emitBus(type: string, data: unknown) {
  for (const entry of bus.handlers) {
    if (entry.type === type) entry.handler(data, type)
  }
}

// As SystemEventDelivery publishes it: SystemEventDeliveryTest pins the same payload.
const RESTARTED: SystemBack = {
  id: '6f1c2a9e-restart',
  kind: 'restart',
  requestedBy: 'the operator',
  occurredAt: '2030-01-01T00:00:00Z',
  downAt: '2030-01-01T00:00:02Z',
  backAt: '2030-01-01T00:00:30Z',
  outcome: 'succeeded',
  result: 'The restart succeeded.',
  notice: 'JClaw is back after the restart you asked for. It went down at 08:00:02 and was back at 08:00:30 '
    + '(Asia/Kuala_Lumpur). The restart succeeded.',
}
const ROLLED_BACK: SystemBack = {
  id: '0b7d4e21-upgrade',
  kind: 'upgrade',
  requestedBy: 'the operator',
  detail: '1.0.40',
  occurredAt: '2030-01-01T00:00:00Z',
  downAt: '2030-01-01T00:00:00Z',
  backAt: '2030-01-01T00:00:30Z',
  outcome: 'failed',
  result: 'Upgrade to 1.0.40 failed; rolled back to 1.0.39.',
  notice: 'JClaw is back after the upgrade you asked for. It went down at 08:00:00 and was back at 08:00:30 '
    + '(Asia/Kuala_Lumpur). Upgrade to 1.0.40 failed; rolled back to 1.0.39.',
}

registerEndpoint('/api/status', () => ({ status: 'ok', applicationVersion: '1.0.0', productName: 'JClaw' }))
registerEndpoint('/api/router/status', () => ({
  available: true, downshiftAt: 0.75, exhaustedAt: 0.95, providers: [], unavailable: {}, classifierAlert: null,
}))
registerEndpoint('/api/system/upgrade', () => ({
  available: true,
  unavailableReason: null,
  currentVersion: '1.0.0',
  latestVersion: '1.0.0',
  upgradeAvailable: false,
  installKind: 'release',
  runningTasks: 0,
  activeSubagentRuns: 0,
  commit: null,
}))
// What GET /api/system/back serves: the last notice for 10 minutes after it went out, then none.
let served: SystemBack | null = null
let systemBackCalls = 0
registerEndpoint('/api/system/back', () => {
  systemBackCalls++
  return { systemBack: served }
})
registerEndpoint('/api/auth/status', () => ({ passwordSet: true }))
registerEndpoint('/api/onboarding/tour-status', () => ({ completed: true, step: 0 }))
registerEndpoint('/api/config', () => ({}))

let layout: Awaited<ReturnType<typeof mountSuspended>> | null = null

async function mountLayout() {
  layout = await mountSuspended(DefaultLayout)
  await flushPromises()
  return layout
}

function banner() {
  return layout!.findAll('[role="alert"]').find((b: DOMWrapper<Element>) => b.text().includes('JClaw is back'))
}

beforeEach(() => {
  clearNuxtData()
  useState<SystemBack | null>('system:back').value = null
  useState<boolean>('auth:authenticated').value = true
  bus.handlers.length = 0
  bus.openHandlers.length = 0
  served = null
  systemBackCalls = 0
  localStorage.removeItem(SYSTEM_BACK_DISMISSED_KEY)
})

afterEach(() => {
  layout?.unmount()
  layout = null
})

describe('default layout — JClaw is back', () => {
  it('shows nothing while the server has no notice to serve', async () => {
    await mountLayout()
    await vi.waitFor(() => expect(systemBackCalls).toBe(1))
    expect(banner()).toBeUndefined()
  })

  it('shows the notice to a tab that opens after it went out', async () => {
    served = RESTARTED
    await mountLayout()

    await vi.waitFor(() => expect(banner()?.find('span.flex-1').text()).toBe(RESTARTED.notice))
  })

  it('shows the notice to a tab whose event stream reconnects after it went out', async () => {
    await mountLayout()
    await vi.waitFor(() => expect(systemBackCalls).toBe(1))
    expect(banner()).toBeUndefined()

    served = ROLLED_BACK
    reconnect()

    await vi.waitFor(() => expect(banner()?.find('span.flex-1').text()).toBe(ROLLED_BACK.notice))
    expect(banner()?.classes()).toContain('bg-amber-50')
  })

  it('keeps a closed notice closed across a reconnect, a reload and its own event, and shows a newer one', async () => {
    served = RESTARTED
    await mountLayout()
    await vi.waitFor(() => expect(banner()).toBeDefined())
    await banner()!.find('button[aria-label="Dismiss"]').trigger('click')
    await flushPromises()
    expect(localStorage.getItem(SYSTEM_BACK_DISMISSED_KEY)).toBe(RESTARTED.id)

    reconnect()
    await vi.waitFor(() => expect(systemBackCalls).toBe(2))
    expect(banner()).toBeUndefined()

    layout!.unmount()
    await mountLayout()
    await vi.waitFor(() => expect(systemBackCalls).toBe(3))
    expect(banner()).toBeUndefined()

    emitBus('system.back', RESTARTED)
    await flushPromises()
    expect(banner()).toBeUndefined()

    served = ROLLED_BACK
    reconnect()
    await vi.waitFor(() => expect(banner()?.find('span.flex-1').text()).toBe(ROLLED_BACK.notice))
  })

  it('leaves an open notice open once the server stops serving it', async () => {
    served = RESTARTED
    await mountLayout()
    await vi.waitFor(() => expect(banner()).toBeDefined())

    served = null
    reconnect()
    await vi.waitFor(() => expect(systemBackCalls).toBe(2))

    expect(banner()?.find('span.flex-1').text()).toBe(RESTARTED.notice)
  })

  it('shows the notice the server sent as an information banner the operator can close', async () => {
    await mountLayout()
    emitBus('system.back', RESTARTED)
    await flushPromises()

    expect(banner()?.find('span.flex-1').text()).toBe(RESTARTED.notice)
    expect(banner()?.classes()).toContain('bg-blue-50')

    await banner()!.find('button[aria-label="Dismiss"]').trigger('click')
    await flushPromises()
    expect(banner()).toBeUndefined()
    expect(useState<SystemBack | null>('system:back').value).toBeNull()
  })

  it('shows a hand-off that failed as a warning', async () => {
    await mountLayout()
    emitBus('system.back', ROLLED_BACK)
    await flushPromises()

    expect(banner()?.find('span.flex-1').text()).toBe(ROLLED_BACK.notice)
    expect(banner()?.classes()).toContain('bg-amber-50')
  })

  it('shows the next notice after the last one was closed, and a newer one in place of an open one', async () => {
    await mountLayout()
    emitBus('system.back', RESTARTED)
    await flushPromises()
    await banner()!.find('button[aria-label="Dismiss"]').trigger('click')
    await flushPromises()

    emitBus('system.back', ROLLED_BACK)
    await flushPromises()
    expect(banner()?.find('span.flex-1').text()).toBe(ROLLED_BACK.notice)

    const restartedAgain: SystemBack = { ...RESTARTED, id: 'a24e90c3-restart', notice: RESTARTED.notice.replace('08:00:30', '08:05:30') }
    emitBus('system.back', restartedAgain)
    await flushPromises()
    expect(layout!.findAll('[role="alert"]').filter((b: DOMWrapper<Element>) => b.text().includes('JClaw is back'))).toHaveLength(1)
    expect(banner()?.find('span.flex-1').text()).toBe(restartedAgain.notice)
  })
})
