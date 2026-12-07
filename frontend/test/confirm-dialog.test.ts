import { describe, it, expect, afterEach } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import ConfirmDialog from '~/components/ConfirmDialog.vue'

/**
 * JCLAW-314 — ConfirmDialog coverage.
 *
 * The dialog is driven by useConfirm()'s module-level reactive state:
 * calling `confirm({ ... })` opens the dialog and returns a Promise that
 * resolves true (confirm) or false (cancel). Tests exercise the four
 * exit paths the JIRA AC specifies: confirm button, cancel button,
 * Escape key, and backdrop click.
 */

// The dialog teleports to <body>; query helpers consistently look there.
function getDialog(): HTMLElement | null {
  return document.body.querySelector<HTMLElement>('[role="dialog"]')
}

function findButton(label: string): HTMLButtonElement | null {
  const buttons = Array.from(document.body.querySelectorAll<HTMLButtonElement>('button'))
  return buttons.find(b => (b.textContent ?? '').trim() === label) ?? null
}

afterEach(() => {
  // Strip any teleported nodes so leaked state from one case doesn't bleed
  // into the next. Also reset the singleton state in case a test left it
  // open (e.g. a thrown assertion before reaching the close path).
  document.body.replaceChildren()
  const { _state, _resolve } = useConfirm()
  if (_state.open) _resolve(false)
})

describe('ConfirmDialog — visibility lifecycle', () => {
  it('is not rendered when state.open is false', async () => {
    await mountSuspended(ConfirmDialog)
    await flushPromises()
    expect(getDialog()).toBeNull()
  })

  it('renders title, message, and the two action buttons when opened via useConfirm', async () => {
    await mountSuspended(ConfirmDialog)
    const { confirm } = useConfirm()
    // Fire-and-forget — the promise resolves when the user (or test) acts.
    void confirm({
      title: 'Delete agent',
      message: 'This permanently removes the agent.',
      confirmText: 'Delete',
      cancelText: 'Keep',
    })
    await flushPromises()
    const dialog = getDialog()
    expect(dialog).not.toBeNull()
    const text = dialog!.textContent ?? ''
    expect(text).toContain('Delete agent')
    expect(text).toContain('This permanently removes the agent.')
    expect(findButton('Delete')).not.toBeNull()
    expect(findButton('Keep')).not.toBeNull()
  })

  it('renders the default "Confirm" header when no title is supplied', async () => {
    await mountSuspended(ConfirmDialog)
    const { confirm } = useConfirm()
    void confirm({ message: 'are you sure?' })
    await flushPromises()
    const text = getDialog()?.textContent ?? ''
    expect(text).toContain('Confirm')
    expect(text).toContain('are you sure?')
  })
})

describe('ConfirmDialog — confirm / cancel resolution', () => {
  it('resolves the confirm promise with true when the confirm button is clicked', async () => {
    await mountSuspended(ConfirmDialog)
    const { confirm } = useConfirm()
    const promise = confirm({ message: 'proceed?', confirmText: 'Yes' })
    await flushPromises()
    findButton('Yes')!.click()
    const result = await promise
    expect(result).toBe(true)
  })

  it('resolves the confirm promise with false when the cancel button is clicked', async () => {
    await mountSuspended(ConfirmDialog)
    const { confirm } = useConfirm()
    const promise = confirm({ message: 'proceed?', confirmText: 'Yes', cancelText: 'No' })
    await flushPromises()
    findButton('No')!.click()
    const result = await promise
    expect(result).toBe(false)
  })

  it('resolves with false when Escape is pressed', async () => {
    await mountSuspended(ConfirmDialog)
    const { confirm } = useConfirm()
    const promise = confirm({ message: 'abandon?' })
    await flushPromises()
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }))
    const result = await promise
    expect(result).toBe(false)
  })

  it('resolves with true when Enter is pressed (without a requireText gate)', async () => {
    await mountSuspended(ConfirmDialog)
    const { confirm } = useConfirm()
    const promise = confirm({ message: 'go?' })
    await flushPromises()
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter' }))
    const result = await promise
    expect(result).toBe(true)
  })

  it('resolves with false when the backdrop is clicked', async () => {
    await mountSuspended(ConfirmDialog)
    const { confirm } = useConfirm()
    const promise = confirm({ message: 'backdrop test' })
    await flushPromises()
    // The backdrop is the outer dialog element; @click.self only fires when
    // the click target IS the backdrop, not a descendant. Dispatch a click
    // event whose target is the backdrop itself to simulate that.
    const backdrop = getDialog()!
    backdrop.click()
    const result = await promise
    expect(result).toBe(false)
  })
})

describe('ConfirmDialog — danger variant styling', () => {
  it('applies danger-variant classes when opts.variant is "danger"', async () => {
    await mountSuspended(ConfirmDialog)
    const { confirm } = useConfirm()
    void confirm({ message: 'destructive', variant: 'danger', confirmText: 'Delete' })
    await flushPromises()
    const btn = findButton('Delete')
    expect(btn).not.toBeNull()
    // The variant flips the confirm button's color tokens to red.
    expect(btn!.className).toContain('text-red-700')
  })
})

describe('ConfirmDialog — requireText gate', () => {
  it('disables the confirm button until the user types the exact phrase', async () => {
    await mountSuspended(ConfirmDialog)
    const { confirm, _state } = useConfirm()
    void confirm({
      message: 'wipe all conversations',
      confirmText: 'Wipe',
      requireText: 'delete',
    })
    await flushPromises()

    const btn = findButton('Wipe')!
    expect(btn.disabled).toBe(true)

    // Type the required phrase into the dialog input.
    const input = document.body.querySelector<HTMLInputElement>('[role="dialog"] input')!
    input.value = 'delete'
    input.dispatchEvent(new Event('input'))
    await flushPromises()
    expect(btn.disabled).toBe(false)

    // Close the dialog so the singleton state is clean for the next test.
    btn.click()
    await flushPromises()
    expect(_state.open).toBe(false)
  })

  it('keeps confirm disabled when the typed phrase does not match', async () => {
    await mountSuspended(ConfirmDialog)
    const { confirm } = useConfirm()
    const promise = confirm({
      message: 'wipe',
      confirmText: 'Wipe',
      requireText: 'delete',
    })
    await flushPromises()
    const input = document.body.querySelector<HTMLInputElement>('[role="dialog"] input')!
    input.value = 'wrong'
    input.dispatchEvent(new Event('input'))
    await flushPromises()

    // Enter must NOT resolve the dialog while the gate is unsatisfied; the
    // global keydown handler short-circuits when !requireSatisfied.
    document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter' }))
    await flushPromises()
    // Cancel to settle the dangling promise (and verify the resolver still
    // works on the cancel path even though confirm was gated).
    findButton('Cancel')!.click()
    const result = await promise
    expect(result).toBe(false)
  })
})

describe('ConfirmDialog — named, and Tab stays inside it', () => {
  const tabbable = () => [...getDialog()!.querySelectorAll<HTMLElement>('button:not(:disabled), input:not(:disabled)')]
  const press = (el: HTMLElement, shiftKey = false) =>
    el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Tab', shiftKey, bubbles: true, cancelable: true }))

  it('is named by the title it shows, the default one included', async () => {
    await mountSuspended(ConfirmDialog, { attachTo: document.body })
    const { confirm } = useConfirm()
    void confirm({ title: 'Delete prompt', message: 'This cannot be undone.' })
    await flushPromises()
    const name = () => document.getElementById(getDialog()!.getAttribute('aria-labelledby') ?? '')?.textContent?.trim() ?? ''
    expect(name()).toBe('Delete prompt')

    useConfirm()._resolve(false)
    await flushPromises()
    void confirm({ message: 'are you sure?' })
    await flushPromises()
    expect(name()).toBe('Confirm')
  })

  it('is described by the message it asks about, so the question is read with its name', async () => {
    await mountSuspended(ConfirmDialog, { attachTo: document.body })
    const { confirm } = useConfirm()
    void confirm({ title: 'Kill coding run', message: 'Stop coding run "Fix the hook"? The external harness will be force-terminated.', variant: 'danger' })
    await flushPromises()

    const description = document.getElementById(getDialog()!.getAttribute('aria-describedby') ?? '')
    expect(description?.textContent?.trim()).toBe('Stop coding run "Fix the hook"? The external harness will be force-terminated.')
  })

  it('wraps Tab from its last control to its first and back, and still opens on the confirm button', async () => {
    await mountSuspended(ConfirmDialog, { attachTo: document.body })
    const { confirm } = useConfirm()
    void confirm({ message: 'proceed?', confirmText: 'Yes' })
    await flushPromises()
    expect(document.activeElement).toBe(findButton('Yes'))

    const [first, last] = [tabbable()[0]!, tabbable().at(-1)!]
    last.focus()
    press(last)
    await flushPromises()
    expect(document.activeElement).toBe(first)
    press(first, true)
    await flushPromises()
    expect(document.activeElement).toBe(last)
  })
})

describe('ConfirmDialog — focus goes back to what opened it', () => {
  // Past the leave transition, which is when a focus the dialog's trap held would have fallen to <body>.
  const closed = () => new Promise(resolve => setTimeout(resolve, 250))

  async function openFrom(label: string) {
    await mountSuspended(ConfirmDialog, { attachTo: document.body })
    const opener = document.createElement('button')
    opener.textContent = label
    document.body.appendChild(opener)
    opener.focus()
    const promise = useConfirm().confirm({ message: 'Stop it?', confirmText: 'Stop', variant: 'danger' })
    await flushPromises()
    expect(document.activeElement).toBe(findButton('Cancel'))
    return { opener, promise }
  }

  it('after Cancel', async () => {
    const { opener, promise } = await openFrom('Stop research')
    findButton('Cancel')!.click()
    expect(await promise).toBe(false)
    await closed()

    expect(getDialog()).toBeNull()
    expect(document.activeElement).toBe(opener)
  })

  it('after Escape', async () => {
    const { opener, promise } = await openFrom('Stop research')
    document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }))
    expect(await promise).toBe(false)
    await closed()

    expect(document.activeElement).toBe(opener)
  })

  it('where its caller says, read once it has closed, when its action took that control away', async () => {
    await mountSuspended(ConfirmDialog, { attachTo: document.body })
    const opener = document.createElement('button')
    const heading = document.createElement('button')
    document.body.append(heading, opener)
    opener.focus()
    const promise = useConfirm().confirm({
      message: 'Stop it?',
      confirmText: 'Stop',
      returnFocusTo: () => (opener.isConnected ? opener : heading),
    })
    await flushPromises()
    findButton('Stop')!.click()
    expect(await promise).toBe(true)
    opener.remove()
    await closed()

    expect(document.activeElement).toBe(heading)
  })

  it('after its action, while the control that opened it is still there', async () => {
    const { opener, promise } = await openFrom('Stop research')
    findButton('Stop')!.click()
    expect(await promise).toBe(true)
    await closed()

    expect(document.activeElement).toBe(opener)
  })

  it('and, opened again, keeps Tab inside it again', async () => {
    const { promise } = await openFrom('Clear all')
    findButton('Cancel')!.click()
    await promise
    await closed()

    void useConfirm().confirm({ message: 'proceed?', confirmText: 'Yes' })
    await flushPromises()
    const yes = findButton('Yes')!
    expect(document.activeElement).toBe(yes)
    yes.dispatchEvent(new KeyboardEvent('keydown', { key: 'Tab', bubbles: true, cancelable: true }))
    await flushPromises()

    expect(document.activeElement).toBe(findButton('Cancel'))
  })
})

describe('ConfirmDialog — Enter acts on the focused button', () => {
  // What a browser does with Enter on a focused button: it clicks it, unless a keydown handler prevented the default.
  function pressEnterOn(button: HTMLButtonElement) {
    button.focus()
    const ev = new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true })
    button.dispatchEvent(ev)
    if (!ev.defaultPrevented) button.click()
  }

  it('cancels when Enter is pressed on Cancel', async () => {
    await mountSuspended(ConfirmDialog, { attachTo: document.body })
    const { confirm } = useConfirm()
    const promise = confirm({ title: 'Delete prompt', message: 'This cannot be undone.', confirmText: 'Delete', variant: 'danger' })
    await flushPromises()
    pressEnterOn(findButton('Cancel')!)
    expect(await promise).toBe(false)
  })

  it('opens a danger dialog on Cancel, so a stray Enter calls the action off', async () => {
    await mountSuspended(ConfirmDialog, { attachTo: document.body })
    const { confirm } = useConfirm()
    const promise = confirm({ title: 'Restart JClaw', message: 'Running work stops.', confirmText: 'Restart', variant: 'danger' })
    await flushPromises()
    expect(document.activeElement).toBe(findButton('Cancel'))
    pressEnterOn(document.activeElement as HTMLButtonElement)
    expect(await promise).toBe(false)
  })

  it('confirms once when Enter is pressed on the confirm button', async () => {
    await mountSuspended(ConfirmDialog, { attachTo: document.body })
    const { confirm } = useConfirm()
    const promise = confirm({ message: 'proceed?', confirmText: 'Yes' })
    await flushPromises()
    pressEnterOn(findButton('Yes')!)
    expect(await promise).toBe(true)
  })
})
