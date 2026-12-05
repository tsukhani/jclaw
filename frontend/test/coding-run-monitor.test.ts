import { describe, it, expect, beforeEach, afterEach, onTestFinished, vi } from 'vitest'
import { mountSuspended, registerEndpoint, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import CodingRunMonitor from '~/components/CodingRunMonitor.vue'
import ConfirmDialog from '~/components/ConfirmDialog.vue'

/**
 * JCLAW-663 — components/CodingRunMonitor.vue live-monitor contract.
 *
 * The monitor stitches two data sources into one seq-ordered step list:
 *   1. a mount-time catch-up GET /api/subagent-runs/{runId}/steps replay, and
 *   2. live `codingrun.step` / `codingrun.done` events off the SSE bus,
 * routed to the component only when the event's runId matches this monitor's.
 * A Kill control routes through confirm() → POST /api/subagent-runs/{id}/kill.
 *
 * This spec pins the operator-visible contract:
 *   - catch-up replay renders on mount;
 *   - run-id routing (a matching-run step appends, a foreign-run step drops);
 *   - the Kill control fires the kill endpoint after confirmation.
 *
 * The SSE bus is mocked (mockNuxtImport('useEventBus')) so the test drives the
 * component's registered handler directly rather than through a live stream —
 * mirroring the guidance in test/setup.ts's EventSource stub. The mock captures
 * the (type, handler) pairs the component registers and replays them through an
 * `emitBus` helper that reproduces useEventBus's exact-match + single-level
 * wildcard dispatch, so the component's own `codingrun.*` subscription and its
 * runId filter are what's under test.
 */

const { busHandlers, emitBus, resetBus } = vi.hoisted(() => {
  const busHandlers: Array<{ type: string, handler: (data: unknown, type: string) => void }> = []
  // Reproduce useEventBus.dispatch: deliver to exact-match subscribers plus any
  // single-level wildcard ("<ns>.*") subscriber for the same namespace.
  function emitBus(type: string, data: unknown) {
    const dot = type.indexOf('.')
    const wildcard = dot > 0 ? `${type.slice(0, dot)}.*` : null
    for (const h of busHandlers) {
      if (h.type === type || (wildcard !== null && h.type === wildcard)) h.handler(data, type)
    }
  }
  function resetBus() {
    busHandlers.length = 0
  }
  return { busHandlers, emitBus, resetBus }
})

mockNuxtImport('useEventBus', () => {
  const on = (type: string, handler: (data: unknown, type: string) => void) => {
    busHandlers.push({ type, handler })
  }
  const off = (type: string, handler: (data: unknown, type: string) => void) => {
    const i = busHandlers.findIndex(h => h.type === type && h.handler === handler)
    if (i >= 0) busHandlers.splice(i, 1)
  }
  // onEvent mirrors the real composable's auto-cleanup registration; the test
  // resets busHandlers between cases so the unmount hook is unnecessary here.
  return () => ({ on, off, onEvent: on })
})

/** Mount the monitor beside a ConfirmDialog so killRun()'s confirm() dialog
 *  renders (ConfirmDialog reads useConfirm()'s module-singleton state; in prod
 *  it lives once at the app root). runId is fixed for the kill flow. */
const KillHarness = defineComponent({
  setup() {
    return () => h('div', [h(CodingRunMonitor, { runId: 7 }), h(ConfirmDialog)])
  },
})

beforeEach(() => {
  resetBus()
  // $fetch isn't cached, but keep parity with the sibling flow specs.
  clearNuxtData()
})

afterEach(() => {
  // Resolve any dialog left open and strip teleported dialog nodes so the
  // useConfirm() singleton doesn't bleed state into the next case.
  const { _state, _resolve } = useConfirm()
  if (_state.open) _resolve(false)
  document.body.querySelectorAll('[role="dialog"]').forEach(el => el.remove())
})

describe('CodingRunMonitor — catch-up transcript on mount', () => {
  it('fetches and renders the recorded steps for its runId', async () => {
    let stepsUrlHit = false
    registerEndpoint('/api/subagent-runs/7/steps', () => {
      stepsUrlHit = true
      return [
        { seq: 1, kind: 'text', text: 'Cloning the repository' },
        { seq: 2, kind: 'tool_call', tool: 'bash', text: 'git status' },
        { seq: 3, kind: 'diff', diff: '--- a/x\n+++ b/x\n@@ -1 +1 @@\n-old\n+new' },
      ]
    })

    const component = await mountSuspended(CodingRunMonitor, { props: { runId: 7 } })
    await flushPromises()

    // The catch-up GET fired against the runId-specific URL.
    expect(stepsUrlHit).toBe(true)

    // Each replayed step is rendered: message text, the tool_call tool name,
    // and the diff body line.
    const text = component.text()
    expect(text).toContain('Cloning the repository')
    expect(text).toContain('git status')
    expect(text).toContain('bash')
    expect(text).toContain('+new')
    // The empty-state placeholder is gone once steps exist.
    expect(text).not.toContain('Waiting for the harness')
  })
})

describe('CodingRunMonitor — opened on a run that already ended', () => {
  // No codingrun.done arrives for a finished run, and the transcript holds no terminal step.
  it('shows the status its parent recorded and withdraws the Kill control', async () => {
    registerEndpoint('/api/subagent-runs/7/steps', () => [{ seq: 1, kind: 'token', text: 'all done' }])
    const off = registerEndpoint('/api/subagent-runs/7', () => ({ id: 7, status: 'FAILED', outcome: 'harness exited 3', outcomeTruncated: false }))
    onTestFinished(off)

    const completed = await mountSuspended(CodingRunMonitor, { props: { runId: 7, recordedStatus: 'COMPLETED' } })
    const failed = await mountSuspended(CodingRunMonitor, { props: { runId: 7, recordedStatus: 'FAILED' } })
    await flushPromises()

    expect(completed.text()).toContain('Completed')
    expect(completed.text()).not.toContain('Kill')
    expect(failed.text()).toContain('Failed')
    expect(failed.text()).toContain('harness exited 3')
    expect(failed.text()).not.toContain('Kill')
  })

  // A list row's outcome is an excerpt, so the footer reads the run whole from GET /api/subagent-runs/{id} (JF-140).
  it('shows the whole outcome from the run\'s own read', async () => {
    const whole = `ACP harness failed: ${'the build broke on step 4; '.repeat(20)}see the log.`
    let reads = 0
    registerEndpoint('/api/subagent-runs/7/steps', () => [])
    const off = registerEndpoint('/api/subagent-runs/7', () => {
      reads++
      return { id: 7, status: 'TIMEOUT', outcome: whole, outcomeTruncated: false }
    })
    onTestFinished(off)

    const component = await mountSuspended(CodingRunMonitor, { props: { runId: 7, recordedStatus: 'TIMEOUT' } })
    await vi.waitFor(() => expect(component.find('[data-testid="coding-run-outcome"]').exists()).toBe(true))

    expect(component.find('[data-testid="coding-run-outcome"]').text()).toBe(whole)
    expect(reads).toBe(1)
  })

  it('does not read the run when it completed or is still running', async () => {
    let reads = 0
    registerEndpoint('/api/subagent-runs/7/steps', () => [])
    const off = registerEndpoint('/api/subagent-runs/7', () => {
      reads++
      return { id: 7, status: 'COMPLETED', outcome: 'done', outcomeTruncated: false }
    })
    onTestFinished(off)

    const completed = await mountSuspended(CodingRunMonitor, { props: { runId: 7, recordedStatus: 'COMPLETED' } })
    const running = await mountSuspended(CodingRunMonitor, { props: { runId: 7, recordedStatus: 'RUNNING' } })
    await flushPromises()

    expect(reads).toBe(0)
    expect(completed.find('[data-testid="coding-run-outcome"]').exists()).toBe(false)
    expect(running.find('[data-testid="coding-run-outcome"]').exists()).toBe(false)
  })

  it('says why when the run\'s own read fails', async () => {
    registerEndpoint('/api/subagent-runs/7/steps', () => [])
    const off = registerEndpoint('/api/subagent-runs/7', async (event) => {
      const { setResponseStatus } = await import('h3')
      setResponseStatus(event, 404)
      return { type: 'error', code: 'not_found', message: 'Run 7 not found.' }
    })
    onTestFinished(off)

    const component = await mountSuspended(CodingRunMonitor, { props: { runId: 7, recordedStatus: 'KILLED' } })
    await vi.waitFor(() => expect(component.find('[data-testid="api-error"]').exists()).toBe(true))

    expect(component.find('[data-testid="api-error"]').text()).toBe('Run 7 not found.')
    expect(component.find('[data-testid="coding-run-outcome"]').exists()).toBe(false)
  })

  it('still offers Kill while the recorded status is running', async () => {
    registerEndpoint('/api/subagent-runs/7/steps', () => [])

    const component = await mountSuspended(CodingRunMonitor, { props: { runId: 7, recordedStatus: 'RUNNING' } })
    await flushPromises()

    expect(component.text()).toContain('Running')
    expect(component.text()).toContain('Kill')
  })
})

describe('CodingRunMonitor — step area height', () => {
  it('stays compact above the composer and grows where the log is the content', async () => {
    registerEndpoint('/api/subagent-runs/7/steps', () => [])

    const docked = await mountSuspended(CodingRunMonitor, { props: { runId: 7 } })
    const panel = await mountSuspended(CodingRunMonitor, { props: { runId: 7, expanded: true } })
    await flushPromises()

    expect(docked.find('.max-h-72').exists()).toBe(true)
    expect(panel.find('.max-h-72').exists()).toBe(false)
    expect(panel.find('.max-h-\\[70vh\\]').exists()).toBe(true)
  })
})

describe('CodingRunMonitor — live codingrun.step routing by runId', () => {
  it('appends a step delivered on the bus for the same runId', async () => {
    registerEndpoint('/api/subagent-runs/7/steps', () => [])

    const component = await mountSuspended(CodingRunMonitor, { props: { runId: 7 } })
    await flushPromises()
    // Empty catch-up → the running placeholder is shown.
    expect(component.text()).toContain('Waiting for the harness')

    emitBus('codingrun.step', { runId: 7, seq: 10, kind: 'text', text: 'Streaming token one' })
    await flushPromises()

    expect(component.text()).toContain('Streaming token one')
    expect(component.text()).not.toContain('Waiting for the harness')
  })

  it('drops a step for a different runId while still accepting the matching one', async () => {
    registerEndpoint('/api/subagent-runs/7/steps', () => [])

    const component = await mountSuspended(CodingRunMonitor, { props: { runId: 7 } })
    await flushPromises()

    // A step addressed to a different run must not render here (run-id routing).
    emitBus('codingrun.step', { runId: 42, seq: 11, kind: 'text', text: 'Belongs to another run' })
    await flushPromises()
    expect(component.text()).not.toContain('Belongs to another run')
    // Still empty — the placeholder proves the foreign step was dropped, not the
    // bus being dead.
    expect(component.text()).toContain('Waiting for the harness')

    // A matching-run step on the same bus does render, proving the handler is
    // live and only the runId filter rejected the foreign event.
    emitBus('codingrun.step', { runId: 7, seq: 12, kind: 'text', text: 'Belongs to this run' })
    await flushPromises()
    expect(component.text()).toContain('Belongs to this run')
    expect(component.text()).not.toContain('Belongs to another run')
  })
})

describe('CodingRunMonitor — terminal status from codingrun.done', () => {
  it('shows a failed run as Failed with its reason and withdraws the Kill control', async () => {
    registerEndpoint('/api/subagent-runs/7/steps', () => [])

    const component = await mountSuspended(CodingRunMonitor, { props: { runId: 7 } })
    await flushPromises()
    expect(component.text()).toContain('Running')

    emitBus('codingrun.done', { runId: 7, status: 'FAILED', outcome: 'ACP harness failed: harness refused model x' })
    await flushPromises()

    const text = component.text()
    expect(text).toContain('Failed')
    expect(text).not.toContain('Running')
    expect(text).toContain('harness refused model x')
    expect(component.findAll('button').some(b => b.text().includes('Kill'))).toBe(false)
  })
})

describe('CodingRunMonitor — Kill control', () => {
  it('POSTs the kill endpoint after the operator confirms', async () => {
    let killPosted = false
    const captured: { body: { reason?: string } | null } = { body: null }
    registerEndpoint('/api/subagent-runs/7/steps', () => [])
    registerEndpoint('/api/subagent-runs/7/kill', {
      method: 'POST',
      handler: async (event) => {
        const { readBody } = await import('h3')
        captured.body = await readBody(event)
        killPosted = true
        return { killed: true, status: 'killed', message: 'Run killed' }
      },
    })

    const component = await mountSuspended(KillHarness)
    await flushPromises()

    // The header Kill control is visible while the run is running.
    const killBtn = component.findAll('button').find(b => b.text().trim() === 'Kill')
    expect(killBtn).toBeTruthy()
    await killBtn!.trigger('click')
    // killRun() awaits confirm(), which opens the teleported ConfirmDialog.
    await flushPromises()

    // Confirm the danger dialog — its confirm button carries the confirmText.
    const confirmBtn = Array.from(document.body.querySelectorAll<HTMLButtonElement>('button'))
      .find(b => (b.textContent ?? '').trim() === 'Kill run')
    expect(confirmBtn).toBeTruthy()
    confirmBtn!.click()

    // The POST resolves through Nitro's multi-microtask chain; poll for it.
    await vi.waitFor(() => expect(killPosted).toBe(true))
    // The mutation carries an operator-reason body.
    expect(typeof captured.body?.reason).toBe('string')
    expect(captured.body?.reason?.length ?? 0).toBeGreaterThan(0)
  })
})

describe('CodingRunMonitor — harness kind labels', () => {
  it('labels a coalesced reply block as a Message and a reasoning block as Thinking', async () => {
    registerEndpoint('/api/subagent-runs/9/steps', () => [
      { seq: 1, kind: 'thought', text: 'The user wants two files.' },
      { seq: 2, kind: 'tool_call', tool: 'Write', text: 'Write (PENDING)' },
      { seq: 3, kind: 'token', text: 'Created fib.py and test_fib.py.' },
    ])

    const component = await mountSuspended(CodingRunMonitor, { props: { runId: 9 } })
    await flushPromises()

    const text = component.text()
    expect(text).toContain('Thinking')
    expect(text).toContain('Message')
    expect(text).not.toContain('token')
    expect(text).toContain('Created fib.py and test_fib.py.')
  })
})

describe('CodingRunMonitor — a failed kill (JCLAW-1221)', () => {
  it('says why the run was not stopped', async () => {
    registerEndpoint('/api/subagent-runs/7/steps', () => [])
    const off = registerEndpoint('/api/subagent-runs/7/kill', {
      method: 'POST',
      handler: async (event) => {
        const { setResponseStatus } = await import('h3')
        setResponseStatus(event, 502)
        return '<html><body>Bad Gateway</body></html>'
      },
    })
    try {
      const component = await mountSuspended(KillHarness)
      await flushPromises()
      await component.findAll('button').find(b => b.text().trim() === 'Kill')!.trigger('click')
      await flushPromises()
      Array.from(document.body.querySelectorAll<HTMLButtonElement>('button')).find(b => (b.textContent ?? '').trim() === 'Kill run')!.click()
      await vi.waitFor(() => expect(component.find('[data-testid="api-error"]').exists()).toBe(true))
      expect(component.find('[data-testid="api-error"]').text()).toContain('/api/subagent-runs/7/kill')
    }
    finally {
      off()
    }
  })
})

describe('CodingRunMonitor — collapsed while a question waits in the dock', () => {
  const STEPS = [
    { seq: 1, kind: 'text', text: 'Reading the settings' },
    { seq: 2, kind: 'diff', diff: '--- a/conf/application.conf\n+++ b/conf/application.conf\n@@ -1 +1 @@\n-old\n+new' },
  ]

  it('folds to its header row, naming the newest step, and unfolds with its steps when the question goes', async () => {
    registerEndpoint('/api/subagent-runs/7/steps', () => STEPS)
    const component = await mountSuspended(CodingRunMonitor, { props: { runId: 7, collapsed: true } })
    await flushPromises()
    expect(component.get('[data-testid="coding-run-latest-step"]').text()).toBe('Diff · conf/application.conf')
    expect(component.find('[role="region"]').exists()).toBe(false)
    expect(component.find('[data-testid="coding-run-kill"]').exists()).toBe(true)

    await component.setProps({ collapsed: false })
    expect(component.find('[data-testid="coding-run-latest-step"]').exists()).toBe(false)
    expect(component.get('[role="region"]').attributes('aria-label')).toBe('Coding run #7 steps')
    expect(component.text()).toContain('Reading the settings')
  })

  it('moves focus held in the steps to Kill as they fold, never to the page', async () => {
    registerEndpoint('/api/subagent-runs/7/steps', () => STEPS)
    const component = await mountSuspended(CodingRunMonitor, { props: { runId: 7 }, attachTo: document.body })
    await flushPromises()
    ;(component.get('[role="region"]').element as HTMLElement).focus()
    await component.setProps({ collapsed: true })
    await flushPromises()
    expect(document.activeElement).toBe(component.get('[data-testid="coding-run-kill"]').element)
    expect(component.emitted('focusLost')).toBeUndefined()
    component.unmount()
  })

  it('hands focus held in an ended run\'s steps to its parent, having no Kill to take it', async () => {
    registerEndpoint('/api/subagent-runs/7/steps', () => STEPS)
    const off = registerEndpoint('/api/subagent-runs/7', () => ({ id: 7, status: 'COMPLETED', outcome: 'done', outcomeTruncated: false }))
    onTestFinished(off)
    const component = await mountSuspended(CodingRunMonitor, { props: { runId: 7, recordedStatus: 'COMPLETED' }, attachTo: document.body })
    await flushPromises()
    ;(component.get('[role="region"]').element as HTMLElement).focus()
    await component.setProps({ collapsed: true })
    await flushPromises()
    expect(component.emitted('focusLost')).toEqual([[]])
    component.unmount()
  })

  it('leaves focus that was elsewhere where it is', async () => {
    registerEndpoint('/api/subagent-runs/7/steps', () => STEPS)
    const component = await mountSuspended(CodingRunMonitor, { props: { runId: 7 }, attachTo: document.body })
    await flushPromises()
    const outside = document.createElement('button')
    document.body.appendChild(outside)
    outside.focus()
    await component.setProps({ collapsed: true })
    await flushPromises()
    expect(document.activeElement).toBe(outside)
    expect(component.emitted('focusLost')).toBeUndefined()
    outside.remove()
    component.unmount()
  })
})
