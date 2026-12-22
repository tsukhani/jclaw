import { describe, it, expect } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import TextTip from '~/components/TextTip.vue'
import { until } from './until'

const tooltip = () => document.body.querySelector('[role="tooltip"]')
const trigger = () => document.body.querySelector<HTMLButtonElement>('[data-testid="text-tip-trigger"]')

async function focusTrigger() {
  trigger()!.focus()
  trigger()!.dispatchEvent(new FocusEvent('focus'))
  await until(() => tooltip() !== null)
}

describe('TextTip (JF-1322)', () => {
  it('shows empty text as the plain slot, with no tab stop and no tip', async () => {
    const c = await mountSuspended(TextTip, { props: { text: '' }, slots: { default: () => 'Model time' }, attachTo: document.body })
    try {
      expect(c.text()).toBe('Model time')
      expect(trigger()).toBeNull()
    }
    finally {
      c.unmount()
    }
  })

  it('opens its tip on focus, closes it on Escape, and reports both', async () => {
    const c = await mountSuspended(TextTip, { props: { text: 'total_duration' }, slots: { default: () => 'Model time' }, attachTo: document.body })
    try {
      expect(trigger()!.textContent).toBe('Model time')
      await focusTrigger()
      expect(tooltip()!.textContent).toBe('total_duration')

      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await until(() => tooltip() === null)
      expect(c.emitted('tip-open')).toEqual([[true], [false]])
    }
    finally {
      c.unmount()
    }
  })

  it('reports its tip closed when it unmounts with the tip open', async () => {
    const c = await mountSuspended(TextTip, { props: { text: 'tool markers' }, slots: { default: () => 'Chosen by Auto' }, attachTo: document.body })
    await focusTrigger()
    const emitted = c.emitted('tip-open')!
    c.unmount()
    expect(emitted).toEqual([[true], [false]])
  })

  it('reports its tip closed when its text empties while the tip is open', async () => {
    const c = await mountSuspended(TextTip, { props: { text: '$0.0500 billed' }, slots: { default: () => '$0.0500' }, attachTo: document.body })
    try {
      await focusTrigger()
      await c.setProps({ text: '' })
      expect(c.emitted('tip-open')).toEqual([[true], [false]])
      expect(trigger()).toBeNull()
    }
    finally {
      c.unmount()
    }
  })
})
