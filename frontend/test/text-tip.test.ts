import { describe, it, expect } from 'vitest'
import { h, nextTick } from 'vue'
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

  it.each([['Enter', 'Enter'], ['Space', ' ']])('reopens its tip on %s after Escape closed it (JF-1383)', async (_name, key) => {
    const c = await mountSuspended(TextTip, { props: { text: 'total_duration' }, slots: { default: () => 'Model time' }, attachTo: document.body })
    try {
      await focusTrigger()
      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await until(() => tooltip() === null)

      trigger()!.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true }))
      await until(() => tooltip() !== null)
      expect(tooltip()!.textContent).toBe('total_duration')
      expect(document.activeElement).toBe(trigger())
      expect(c.emitted('tip-open')).toEqual([[true], [false], [true]])
    }
    finally {
      c.unmount()
    }
  })

  it('keeps its tip open on Enter while it is already open (JF-1383)', async () => {
    const c = await mountSuspended(TextTip, { props: { text: 'total_duration' }, slots: { default: () => 'Model time' }, attachTo: document.body })
    try {
      await focusTrigger()
      trigger()!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true }))
      await nextTick()
      expect(tooltip()!.textContent).toBe('total_duration')
      expect(c.emitted('tip-open')).toEqual([[true]])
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

  it('opens a tip whose content is a slot, with no text, and closes it on Escape', async () => {
    const c = await mountSuspended(TextTip, {
      slots: { default: () => '$139.73', content: () => h('p', { 'data-testid': 'slot-tip' }, 'Every token is priced.') },
      attachTo: document.body,
    })
    try {
      expect(trigger()!.textContent).toBe('$139.73')
      await focusTrigger()
      expect(document.body.querySelector('[data-testid="slot-tip"]')!.textContent).toBe('Every token is priced.')

      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true }))
      await until(() => tooltip() === null)
      expect(document.activeElement).toBe(trigger())
    }
    finally {
      c.unmount()
    }
  })

  it('toggles its tip on a tap, which neither hovers nor focuses', async () => {
    const c = await mountSuspended(TextTip, {
      slots: { default: () => '1.40×', content: () => 'Worth it' },
      attachTo: document.body,
    })
    try {
      const tap = () => trigger()!.dispatchEvent(new PointerEvent('click', { bubbles: true, pointerType: 'touch' }))
      tap()
      await until(() => tooltip() !== null)
      expect(tooltip()!.textContent).toBe('Worth it')
      tap()
      await until(() => tooltip() === null)
    }
    finally {
      c.unmount()
    }
  })

  it('adds the trigger class to the trigger and keeps the tab stop', async () => {
    const c = await mountSuspended(TextTip, {
      props: { text: 'fee ÷ tokens', triggerClass: 'underline decoration-dotted' },
      slots: { default: () => '≈ $0.049/1M' },
      attachTo: document.body,
    })
    try {
      expect(trigger()!.className).toContain('underline decoration-dotted')
      expect(trigger()!.tagName).toBe('BUTTON')
    }
    finally {
      c.unmount()
    }
  })
})
