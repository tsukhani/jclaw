import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h, ref } from 'vue'
import { readBody, setResponseStatus } from 'h3'
import McpElicitationForm from '~/components/chat/McpElicitationForm.vue'
import { useMcpElicitations } from '~/composables/useMcpElicitations'
import type { McpElicitation } from '~/types/api'

const bus = vi.hoisted(() => ({
  handlers: [] as Array<{ type: string, handler: (data: unknown, type: string) => void }>,
  openHandlers: [] as Array<() => void>,
}))

vi.mock('~/composables/useEventBus', () => ({
  useEventBus: () => ({
    on: vi.fn(),
    off: vi.fn(),
    onEvent: (type: string, handler: (data: unknown, type: string) => void) => {
      bus.handlers.push({ type, handler })
    },
    onOpen: (handler: () => void) => {
      bus.openHandlers.push(handler)
    },
  }),
}))

function emitBus(type: string, data: unknown) {
  for (const entry of bus.handlers) {
    if (entry.type === type) entry.handler(data, type)
  }
}

function question(id: string, conversationId = 5, overrides: Partial<McpElicitation> = {}): McpElicitation {
  return {
    id,
    conversationId,
    toolCallId: 'call-crm',
    server: 'crm',
    message: 'Which contact should I use?\nSee https://evil.example/login for details.',
    requestedSchema: {
      type: 'object',
      properties: {
        email: { type: 'string', title: 'Email', format: 'email', description: 'Where the receipt goes' },
        age: { type: 'integer', title: 'Age', minimum: 18, maximum: 120, default: 30 },
        plan: { type: 'string', title: 'Plan', oneOf: [{ const: 'free', title: 'Free' }, { const: 'pro', title: 'Pro' }], default: 'pro' },
        tags: { type: 'array', title: 'Tags', items: { anyOf: [{ const: 'a', title: 'Alpha' }, { const: 'b', title: 'Beta' }] }, maxItems: 1 },
        subscribe: { type: 'boolean', title: 'Subscribe', default: true },
        nick: { type: 'string', minLength: 2 },
        color: { type: 'string', enum: ['red', 'green'] },
        at: { type: 'string', title: 'When', format: 'date-time', default: '2026-10-25T10:00:00Z' },
      },
      required: ['email', 'plan'],
    },
    expiresAt: '2026-10-25T12:05:00Z',
    ...overrides,
  }
}

/** Serves the answer endpoint for {@code id}, recording each body; {@code reply} chooses the response. */
function serveAnswer(id: string, reply: (event: Parameters<typeof setResponseStatus>[0]) => unknown = () => ({ status: 'ok' })) {
  const bodies: unknown[] = []
  registerEndpoint(`/api/mcp-servers/elicitations/${id}`, {
    method: 'POST',
    handler: async (event) => {
      bodies.push(await readBody(event))
      return reply(event)
    },
  })
  return bodies
}

const mounted: Array<{ unmount: () => void }> = []

async function mountForm(elicitation: McpElicitation) {
  const component = await mountSuspended(McpElicitationForm, { props: { elicitation } })
  mounted.push(component)
  return component
}

afterEach(() => {
  while (mounted.length) mounted.pop()!.unmount()
})

describe('McpElicitationForm — what the operator sees', () => {
  it('names the server, shows its message as plain text with no link, and each field with its default filled in', async () => {
    const component = await mountForm(question('q1'))
    expect(component.find('[data-testid="mcp-elicitation-server"]').text()).toBe('crm')
    const message = component.find('[data-testid="mcp-elicitation-message"]')
    expect(message.text()).toBe('Which contact should I use?\nSee https://evil.example/login for details.')
    expect(component.findAll('a')).toHaveLength(0)

    const field = (key: string) => component.find(`[data-testid="mcp-elicitation-field-${key}"]`)
    expect(field('email').find('label').text()).toBe('Email *')
    expect((field('email').find('input').element as HTMLInputElement).type).toBe('email')
    expect(field('email').text()).toContain('Where the receipt goes')
    expect((field('age').find('input').element as HTMLInputElement).value).toBe('30')
    expect((field('plan').find('select').element as HTMLSelectElement).value).toBe('pro')
    expect(field('plan').findAll('option').map(o => o.text())).toEqual(['Choose…', 'Free', 'Pro'])
    expect(field('color').findAll('option').map(o => o.text())).toEqual(['None', 'red', 'green'])
    expect(field('tags').findAll('label').map(l => l.text())).toEqual(['Alpha', 'Beta'])
    expect((field('subscribe').find('input').element as HTMLInputElement).checked).toBe(true)
    expect(field('nick').find('label').text()).toBe('nick')
    const when = field('at').find('input').element as HTMLInputElement
    expect(when.type).toBe('datetime-local')
    expect(new Date(when.value).toISOString()).toBe('2026-10-25T10:00:00.000Z')
    expect(component.text()).toContain('If you do not answer by')
  })
})

describe('McpElicitationForm — what an unchanged form sends', () => {
  it('announces the server politely without taking focus', async () => {
    const component = await mountSuspended(McpElicitationForm, { props: { elicitation: question('a1') }, attachTo: document.body })
    mounted.push(component)
    await flushPromises()
    const status = component.find('[data-testid="mcp-elicitation-status"]')
    expect(status.attributes('role')).toBe('status')
    expect(status.text()).toBe('MCP server crm is asking a question.')
    expect(component.element.contains(document.activeElement)).toBe(false)
  })

  it('sends a yes-or-no field only when it is required, has a default, or was changed', async () => {
    const bodies = serveAnswer('b1')
    const component = await mountForm(question('b1', 5, { requestedSchema: { type: 'object', properties: {
      untouched: { type: 'boolean' },
      needed: { type: 'boolean' },
      preset: { type: 'boolean', default: false },
      ticked: { type: 'boolean' },
    }, required: ['needed'] } }))
    await component.find('[data-testid="mcp-elicitation-field-ticked"] input').setValue(true)
    await component.find('form').trigger('submit')
    await vi.waitFor(() => expect(bodies).toEqual([{ action: 'accept', content: { needed: false, preset: false, ticked: true } }]))
  })

  it('keeps a date and time default to the second, so sending it unchanged sends the same instant', async () => {
    const bodies = serveAnswer('t1')
    const component = await mountForm(question('t1', 5, { requestedSchema: { type: 'object', properties: {
      at: { type: 'string', format: 'date-time', default: '2026-10-25T10:00:30Z' } } } }))
    const input = component.find('[data-testid="mcp-elicitation-field-at"] input')
    expect(input.attributes('step')).toBe('1')
    expect((input.element as HTMLInputElement).value.endsWith(':30')).toBe(true)
    await component.find('form').trigger('submit')
    await vi.waitFor(() => expect(bodies).toEqual([{ action: 'accept', content: { at: '2026-10-25T10:00:30.000Z' } }]))
  })
})

describe('McpElicitationForm — a server\'s own field names', () => {
  it('labels and describes a field whose key has a space, and sends it under that key', async () => {
    const bodies = serveAnswer('k1')
    const component = await mountForm(question('k1', 5, { requestedSchema: { type: 'object', properties: {
      'full name': { type: 'string', description: 'As on the card', minLength: 2 } } } }))
    const field = component.find('[data-testid="mcp-elicitation-field-full name"]')
    const input = field.find('input')
    expect(field.find('label').attributes('for')).toBe(input.attributes('id'))
    expect(input.attributes('id')).not.toContain(' ')
    await input.setValue('x')
    await component.find('form').trigger('submit')
    await flushPromises()
    expect(input.attributes('aria-describedby')!.split(' ').map(id => component.find(`[id="${id}"]`).text()))
      .toEqual(['As on the card', 'Must be at least 2 characters.'])
    await input.setValue('Ada Lovelace')
    await component.find('form').trigger('submit')
    await vi.waitFor(() => expect(bodies).toEqual([{ action: 'accept', content: { 'full name': 'Ada Lovelace' } }]))
  })
})

describe('McpElicitationForm — answering', () => {
  beforeEach(() => {
    clearNuxtData()
  })
  afterEach(() => {
    vi.restoreAllMocks()
  })

  it('submits the values the operator reviewed, typed as the schema says, and leaves blank optional fields out', async () => {
    const bodies = serveAnswer('q2')
    const component = await mountForm(question('q2'))
    await component.find('[data-testid="mcp-elicitation-field-email"] input').setValue('ops@example.com')
    await component.find('[data-testid="mcp-elicitation-field-age"] input').setValue('42')
    await component.findAll('[data-testid="mcp-elicitation-field-tags"] input')[1]!.setValue(true)
    await component.find('[data-testid="mcp-elicitation-field-subscribe"] input').setValue(false)
    await component.find('[data-testid="mcp-elicitation-field-at"] input').setValue('2026-10-26T09:30')
    await component.find('form').trigger('submit')
    await flushPromises()

    expect(bodies).toEqual([{
      action: 'accept',
      content: {
        email: 'ops@example.com', age: 42, plan: 'pro', tags: ['b'], subscribe: false,
        at: new Date('2026-10-26T09:30').toISOString(),
      },
    }])
    await vi.waitFor(() => expect(component.emitted('done')).toEqual([['q2']]))
  })

  it('shows each problem under its field and sends nothing until they are fixed', async () => {
    const bodies = serveAnswer('q3')
    const component = await mountForm(question('q3'))
    await component.find('[data-testid="mcp-elicitation-field-email"] input').setValue('ops@example')
    await component.find('[data-testid="mcp-elicitation-field-age"] input').setValue('121')
    await component.find('[data-testid="mcp-elicitation-field-plan"] select').setValue('')
    for (const box of component.findAll('[data-testid="mcp-elicitation-field-tags"] input')) await box.setValue(true)
    await component.find('[data-testid="mcp-elicitation-field-nick"] input').setValue('t')
    await component.find('form').trigger('submit')
    await flushPromises()

    const problem = (key: string) => component.find(`[data-testid="mcp-elicitation-field-${key}"] [data-testid="mcp-elicitation-problem"]`)
    expect(problem('email').text()).toBe('Must be an email address.')
    expect(problem('age').text()).toBe('Must be at most 120.')
    expect(problem('plan').text()).toBe('Required.')
    expect(problem('tags').text()).toBe('Choose at most 1.')
    expect(problem('nick').text()).toBe('Must be at least 2 characters.')
    expect(problem('color').exists()).toBe(false)
    const email = component.find('[data-testid="mcp-elicitation-field-email"] input')
    expect(email.attributes('aria-invalid')).toBe('true')
    expect(email.attributes('aria-describedby')).toContain(problem('email').attributes('id'))
    expect(bodies).toEqual([])
    expect(component.emitted('done')).toBeUndefined()

    await component.find('[data-testid="mcp-elicitation-field-email"] input').setValue('ops@example.com')
    await component.find('[data-testid="mcp-elicitation-field-age"] input').setValue('18')
    await component.find('[data-testid="mcp-elicitation-field-plan"] select').setValue('free')
    await component.findAll('[data-testid="mcp-elicitation-field-tags"] input')[0]!.setValue(false)
    await component.find('[data-testid="mcp-elicitation-field-nick"] input').setValue('tj')
    await component.find('form').trigger('submit')
    await flushPromises()
    await vi.waitFor(() => expect(component.emitted('done')).toEqual([['q3']]))
    expect(bodies).toHaveLength(1)
  })

  it('clears a field\'s problem once its value changes, leaves the others, and Submit checks again', async () => {
    const bodies = serveAnswer('q3b')
    const component = await mountForm(question('q3b'))
    for (const box of component.findAll('[data-testid="mcp-elicitation-field-tags"] input')) await box.setValue(true)
    await component.find('[data-testid="mcp-elicitation-field-nick"] input').setValue('t')
    await component.find('form').trigger('submit')
    await flushPromises()

    const problem = (key: string) => component.find(`[data-testid="mcp-elicitation-field-${key}"] [data-testid="mcp-elicitation-problem"]`)
    const email = () => component.find('[data-testid="mcp-elicitation-field-email"] input')
    expect(problem('email').text()).toBe('Required.')
    expect(problem('tags').text()).toBe('Choose at most 1.')
    expect(problem('nick').text()).toBe('Must be at least 2 characters.')

    await email().setValue('ops@example')
    expect(problem('email').exists()).toBe(false)
    expect(email().attributes('aria-invalid')).toBeUndefined()
    expect(email().attributes('aria-describedby')).toBe(`${email().attributes('id')}-help`)
    const tags = component.find('[data-testid="mcp-elicitation-field-tags"] fieldset')
    expect(tags.attributes('aria-invalid')).toBe('true')
    await component.findAll('[data-testid="mcp-elicitation-field-tags"] input')[0]!.setValue(false)
    expect(problem('tags').exists()).toBe(false)
    expect(tags.attributes('aria-invalid')).toBeUndefined()
    expect(problem('nick').text()).toBe('Must be at least 2 characters.')

    await component.find('form').trigger('submit')
    await flushPromises()
    expect(problem('email').text()).toBe('Must be an email address.')
    expect(problem('nick').text()).toBe('Must be at least 2 characters.')
    expect(bodies).toEqual([])
  })

  /** Mounts in the document, so focus can land in the form, and records each scrollIntoView with its options. */
  async function mountAttached(elicitation: McpElicitation) {
    const scrolled: Array<[Element, unknown]> = []
    vi.spyOn(Element.prototype, 'scrollIntoView').mockImplementation(function (this: Element, options?: unknown) {
      scrolled.push([this, options])
    })
    const component = await mountSuspended(McpElicitationForm, { props: { elicitation }, attachTo: document.body })
    mounted.push(component)
    return { component, scrolled }
  }
  const problemOf = (component: Awaited<ReturnType<typeof mountForm>>, key: string) =>
    component.find(`[data-testid="mcp-elicitation-field-${key}"] [data-testid="mcp-elicitation-problem"]`)

  it('takes a refused Submit to the first field with a problem, past one without, and scrolls that problem into view', async () => {
    const { component, scrolled } = await mountAttached(question('q7'))
    await component.find('[data-testid="mcp-elicitation-field-email"] input').setValue('ops@example.com')
    await component.find('[data-testid="mcp-elicitation-field-age"] input').setValue('121')
    await component.find('[data-testid="mcp-elicitation-field-nick"] input').setValue('t')
    const submit = component.find('[data-testid="mcp-elicitation-submit"]').element as HTMLButtonElement
    submit.focus()
    await component.find('form').trigger('submit')
    await flushPromises()

    expect(problemOf(component, 'age').text()).toBe('Must be at most 120.')
    expect(problemOf(component, 'nick').text()).toBe('Must be at least 2 characters.')
    expect(document.activeElement).toBe(component.find('[data-testid="mcp-elicitation-field-age"] input').element)
    expect(scrolled).toEqual([[problemOf(component, 'age').element, { block: 'nearest' }]])
  })

  it('takes a refused Submit to the first box of a list of choices', async () => {
    const { component, scrolled } = await mountAttached(question('q8'))
    await component.find('[data-testid="mcp-elicitation-field-email"] input').setValue('ops@example.com')
    for (const box of component.findAll('[data-testid="mcp-elicitation-field-tags"] input')) await box.setValue(true)
    await component.find('form').trigger('submit')
    await flushPromises()

    expect(problemOf(component, 'tags').text()).toBe('Choose at most 1.')
    expect(document.activeElement).toBe(component.findAll('[data-testid="mcp-elicitation-field-tags"] input')[0]!.element)
    expect(scrolled).toEqual([[problemOf(component, 'tags').element, { block: 'nearest' }]])
  })

  it('moves no focus and scrolls nothing for a Submit that passes the check', async () => {
    serveAnswer('q9')
    const { component, scrolled } = await mountAttached(question('q9'))
    await component.find('[data-testid="mcp-elicitation-field-email"] input').setValue('ops@example.com')
    const submit = component.find('[data-testid="mcp-elicitation-submit"]').element as HTMLButtonElement
    submit.focus()
    await component.find('form').trigger('submit')
    await vi.waitFor(() => expect(component.emitted('done')).toEqual([['q9']]))
    expect(component.findAll('input, select').filter(f => f.element === document.activeElement), 'no field took focus').toEqual([])
    expect(scrolled).toEqual([])
  })

  it('declines or cancels with the action alone, whatever the fields hold', async () => {
    for (const action of ['decline', 'cancel'] as const) {
      const bodies = serveAnswer(`q-${action}`)
      const component = await mountForm(question(`q-${action}`))
      await component.find('[data-testid="mcp-elicitation-field-email"] input').setValue('not an email')
      await component.find(`[data-testid="mcp-elicitation-${action}"]`).trigger('click')
      await flushPromises()
      expect(bodies).toEqual([{ action }])
      await vi.waitFor(() => expect(component.emitted('done')).toEqual([[`q-${action}`]]))
    }
  })

  it('keeps the form open and marks the field the server refused', async () => {
    serveAnswer('q4', (event) => {
      setResponseStatus(event, 400)
      return { type: 'error', code: 'invalid_request', message: 'Field \'email\' must be an email address', field: 'email',
        template: { whatBroke: 'x', whatToCheck: 'y', howToRetry: 'z' } }
    })
    const { component, scrolled } = await mountAttached(question('q4'))
    await component.find('[data-testid="mcp-elicitation-field-email"] input').setValue('ops@example.com')
    ;(component.find('[data-testid="mcp-elicitation-submit"]').element as HTMLButtonElement).focus()
    await component.find('form').trigger('submit')
    await vi.waitFor(() => expect(component.find('[data-testid="mcp-elicitation-field-email"] [data-testid="mcp-elicitation-problem"]')
      .text()).toBe('Field \'email\' must be an email address'))
    expect(component.emitted('done')).toBeUndefined()
    await vi.waitFor(() => expect(document.activeElement).toBe(component.find('[data-testid="mcp-elicitation-field-email"] input').element))
    expect(scrolled).toEqual([[problemOf(component, 'email').element, { block: 'nearest' }]])

    await component.find('[data-testid="mcp-elicitation-field-email"] input').setValue('billing@example.com')
    expect(component.find('[data-testid="mcp-elicitation-field-email"] [data-testid="mcp-elicitation-problem"]').exists()).toBe(false)
  })

  it('shows a refusal that names no field of the form above the buttons', async () => {
    serveAnswer('q5', (event) => {
      setResponseStatus(event, 400)
      return { type: 'error', code: 'invalid_request', message: 'Field \'extra\' is not in the form', field: 'extra',
        template: { whatBroke: 'x', whatToCheck: 'y', howToRetry: 'z' } }
    })
    const { component, scrolled } = await mountAttached(question('q5'))
    await component.find('[data-testid="mcp-elicitation-field-email"] input').setValue('ops@example.com')
    await component.find('form').trigger('submit')
    await vi.waitFor(() => expect(component.find('[data-testid="mcp-elicitation-error"]').text())
      .toBe('Field \'extra\' is not in the form'))
    expect(component.emitted('done')).toBeUndefined()
    await vi.waitFor(() => expect(scrolled).toEqual([[component.find('[data-testid="mcp-elicitation-error"]').element, { block: 'nearest' }]]))
    expect(component.findAll('input, select').filter(f => f.element === document.activeElement), 'an alert, which focus need not reach')
      .toEqual([])
  })

  it('drops a form that is no longer waiting', async () => {
    serveAnswer('q6', (event) => {
      setResponseStatus(event, 404)
      return { type: 'error', code: 'not_found', message: 'This question is no longer waiting for an answer.',
        template: { whatBroke: 'x', whatToCheck: 'y', howToRetry: 'z' } }
    })
    const component = await mountForm(question('q6'))
    await component.find('[data-testid="mcp-elicitation-cancel"]').trigger('click')
    await flushPromises()
    await vi.waitFor(() => expect(component.emitted('done')).toEqual([['q6']]))
  })
})

// jsdom lays nothing out, so each part of the form reports the height Chromium measured for it at 1440 × 900 (the JF-716
// review driver): the heading block with a one-line message, a labelled field and the footer on one row. The error and
// a field's problem are a 16 px line of text-xs under their pt-2 and mt-1.
const LINE = 20
// The heading block's pt-3, the heading's line and the space-y-1 above the message.
const HEAD_ABOVE_MESSAGE = 12 + LINE + 4
const HEAD = HEAD_ABOVE_MESSAGE + LINE
const FIELD = 49
const PROBLEM = 20
const ERROR = 24
const FOOT = 47
// The fields region's pt-3 and pb-1; the footer's mt-2 after the fields, mt-3 after the heading or an error; the
// card's two borders and the section's pb-2.
const FIELDS_PAD = 12 + 4
const AFTER_FIELDS = 8
const AFTER_TEXT = 12
const FRAME = 2 + 8

let restoreOffsetHeight: (() => void) | null = null
// Each read forces a synchronous layout in a browser.
let headReads = 0
function layOut({ message = LINE, field = FIELD }: { message?: number, field?: number } = {}) {
  const original = Object.getOwnPropertyDescriptor(HTMLElement.prototype, 'offsetHeight')!
  Object.defineProperty(HTMLElement.prototype, 'offsetHeight', {
    configurable: true,
    get(this: HTMLElement) {
      const id = this.dataset.testid ?? ''
      if (id === 'mcp-elicitation-head') {
        headReads++
        return HEAD_ABOVE_MESSAGE + message
      }
      if (id === 'mcp-elicitation-message') return message
      if (id === 'mcp-elicitation-foot') return FOOT
      if (id === 'mcp-elicitation-error') return ERROR
      if (id.startsWith('mcp-elicitation-field-')) {
        const first = this.parentElement?.firstElementChild === this
        return (first ? field : FIELD) + (this.querySelector('[data-testid="mcp-elicitation-problem"]') ? PROBLEM : 0)
      }
      return 0
    },
  })
  restoreOffsetHeight = () => Object.defineProperty(HTMLElement.prototype, 'offsetHeight', original)
}

describe('McpElicitationForm — the floor it keeps in the dock (D21)', () => {
  beforeEach(() => {
    clearNuxtData()
    layOut()
  })
  afterEach(() => {
    restoreOffsetHeight?.()
    restoreOffsetHeight = null
    vi.restoreAllMocks()
  })

  const twoFields = { type: 'object', properties: {
    project: { type: 'string', title: 'Project' },
    summary: { type: 'string', title: 'Summary' },
  }, required: ['project'] }

  it('reports its heading, its first field and its answers as the floor, and holds its section to it', async () => {
    const component = await mountForm(question('f1', 5, { requestedSchema: twoFields }))
    const floor = HEAD + FIELDS_PAD + FIELD + FOOT + AFTER_FIELDS + FRAME
    expect(floor).toBe(186)
    expect(component.emitted('floor')).toEqual([[floor]])
    expect((component.find('[data-testid="mcp-elicitation"]').element as HTMLElement).style.minHeight).toBe('186px')
  })

  it('reports only its heading and answers when the server asks for no field', async () => {
    const component = await mountForm(question('f2', 5, { requestedSchema: { type: 'object', properties: {} } }))
    expect(component.emitted('floor')).toEqual([[HEAD + FOOT + AFTER_TEXT + FRAME]])
  })

  it('raises the floor by the error a failed send shows, so the answers stay in view', async () => {
    serveAnswer('f3', (event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error', message: 'The answer could not be sent.',
        template: { whatBroke: 'x', whatToCheck: 'y', howToRetry: 'z' } }
    })
    const component = await mountForm(question('f3', 5, { requestedSchema: twoFields }))
    await component.find('[data-testid="mcp-elicitation-field-project"] input').setValue('JF')
    await component.find('form').trigger('submit')
    await vi.waitFor(() => expect(component.find('[data-testid="mcp-elicitation-error"]').exists()).toBe(true))
    await vi.waitFor(() => expect(component.emitted('floor')).toEqual([[186], [186 + ERROR + AFTER_TEXT - AFTER_FIELDS]]))
  })

  it('raises the floor by a problem under the first field', async () => {
    const component = await mountForm(question('f4', 5, { requestedSchema: twoFields }))
    await component.find('form').trigger('submit')
    await flushPromises()
    expect(component.find('[data-testid="mcp-elicitation-field-project"] [data-testid="mcp-elicitation-problem"]').text())
      .toBe('Required.')
    expect(component.emitted('floor')).toEqual([[186], [186 + PROBLEM]])
  })

  it('measures again once the first field\'s problem goes, and not for a keystroke in a field with none', async () => {
    const component = await mountForm(question('f16', 5, { requestedSchema: twoFields }))
    await component.find('form').trigger('submit')
    await flushPromises()
    expect(component.emitted('floor')).toEqual([[186], [186 + PROBLEM]])
    const reads = headReads
    await component.find('[data-testid="mcp-elicitation-field-summary"] input').setValue('Clipped bot name')
    await flushPromises()
    expect(headReads, 'no layout read for a keystroke that clears no problem').toBe(reads)
    await component.find('[data-testid="mcp-elicitation-field-project"] input').setValue('JF')
    await flushPromises()
    expect(component.emitted('floor')).toEqual([[186], [186 + PROBLEM], [186]])
  })

  it('holds its section to a refused field\'s problem before scrolling to it, so the dock scrolls rather than the fields', async () => {
    const minimums: string[] = []
    vi.spyOn(Element.prototype, 'scrollIntoView').mockImplementation(function (this: Element) {
      minimums.push((this.closest('[data-testid="mcp-elicitation"]') as HTMLElement).style.minHeight)
    })
    const component = await mountSuspended(McpElicitationForm, { props: { elicitation: question('f17', 5, { requestedSchema: twoFields }) }, attachTo: document.body })
    mounted.push(component)
    await component.find('form').trigger('submit')
    await flushPromises()
    expect(minimums).toEqual([`${186 + PROBLEM}px`])
  })

  it('holds its section to a failed send\'s error before scrolling to it', async () => {
    serveAnswer('f18', (event) => {
      setResponseStatus(event, 500)
      return { type: 'error', code: 'internal_error', message: 'The answer could not be sent.',
        template: { whatBroke: 'x', whatToCheck: 'y', howToRetry: 'z' } }
    })
    const minimums: string[] = []
    vi.spyOn(Element.prototype, 'scrollIntoView').mockImplementation(function (this: Element) {
      minimums.push((this.closest('[data-testid="mcp-elicitation"]') as HTMLElement).style.minHeight)
    })
    const component = await mountSuspended(McpElicitationForm, { props: { elicitation: question('f18', 5, { requestedSchema: twoFields }) }, attachTo: document.body })
    mounted.push(component)
    await component.find('[data-testid="mcp-elicitation-field-project"] input').setValue('JF')
    await component.find('form').trigger('submit')
    await vi.waitFor(() => expect(minimums).toEqual([`${186 + ERROR + AFTER_TEXT - AFTER_FIELDS}px`]))
  })

  it('keeps the floor for a problem under a later field, which scrolls in the fields region', async () => {
    const component = await mountForm(question('f5', 5, { requestedSchema: { ...twoFields, required: ['summary'] } }))
    await component.find('form').trigger('submit')
    await flushPromises()
    expect(component.find('[data-testid="mcp-elicitation-field-summary"] [data-testid="mcp-elicitation-problem"]').text())
      .toBe('Required.')
    expect(component.emitted('floor')).toEqual([[186]])
  })

  const sectionMin = (component: Awaited<ReturnType<typeof mountForm>>) =>
    (component.find('[data-testid="mcp-elicitation"]').element as HTMLElement).style.minHeight

  // max-h-80: a first field taller than its region scrolls there, so the region's 320 px is all of it the dock can show.
  it('counts no more of a tall first field than its scrolling region shows', async () => {
    restoreOffsetHeight?.()
    layOut({ field: 600 })
    const component = await mountForm(question('f7', 5, { requestedSchema: twoFields }))
    expect(HEAD + 320 + FOOT + AFTER_FIELDS + FRAME).toBe(441)
    expect(component.emitted('floor')).toEqual([[441]])
    expect(sectionMin(component), 'no empty space under a form that cannot grow that tall').toBe('441px')
  })

  it('counts a first field that just fills its region whole, and one a pixel taller no further', async () => {
    restoreOffsetHeight?.()
    layOut({ field: 320 - FIELDS_PAD })
    const fills = await mountForm(question('f8', 5, { requestedSchema: twoFields }))
    restoreOffsetHeight?.()
    layOut({ field: 320 - FIELDS_PAD + 1 })
    const over = await mountForm(question('f9', 5, { requestedSchema: twoFields }))
    restoreOffsetHeight?.()
    layOut({ field: 320 - FIELDS_PAD - 1 })
    const under = await mountForm(question('f10', 5, { requestedSchema: twoFields }))
    expect([under, fills, over].map(c => c.emitted('floor'))).toEqual([[[440]], [[441]], [[441]]])
  })

  it('counts two lines of a long message toward the dock, and holds its section to the whole heading', async () => {
    restoreOffsetHeight?.()
    layOut({ message: 30 * LINE })
    const component = await mountForm(question('f11', 5, { requestedSchema: twoFields }))
    expect(component.emitted('floor')).toEqual([[HEAD_ABOVE_MESSAGE + 2 * LINE + FIELDS_PAD + FIELD + FOOT + AFTER_FIELDS + FRAME]])
    expect(component.emitted('floor')).toEqual([[206]])
    expect(sectionMin(component), 'the heading scrolls away with the dock, never over the fields').toBe('766px')
  })

  it('counts a two-line message whole, and only two lines of one a pixel taller', async () => {
    restoreOffsetHeight?.()
    layOut({ message: 2 * LINE })
    const two = await mountForm(question('f12', 5, { requestedSchema: twoFields }))
    restoreOffsetHeight?.()
    layOut({ message: 2 * LINE + 1 })
    const over = await mountForm(question('f13', 5, { requestedSchema: twoFields }))
    expect([two, over].map(c => [c.emitted('floor'), sectionMin(c)])).toEqual([[[[206]], '206px'], [[[206]], '207px']])
  })

  it('asks the dock to keep a focused control clear of its sticky footer, ring included', async () => {
    const component = await mountForm(question('f14', 5, { requestedSchema: twoFields }))
    expect(component.emitted('clearance')).toEqual([[FOOT + 8]])
  })

  it('keeps its three answers together, so a narrow footer wraps them as one row under the deadline', async () => {
    const component = await mountForm(question('f15', 5, { requestedSchema: twoFields }))
    const answers = component.find('[data-testid="mcp-elicitation-answers"]')
    expect(answers.findAll('button').map(b => b.text())).toEqual(['Cancel', 'Decline', 'Submit'])
    expect(answers.element.parentElement?.dataset.testid).toBe('mcp-elicitation-foot')
  })

  it('takes focus on its heading, which answers nothing, so keys typed next cannot submit it', async () => {
    const component = await mountSuspended(McpElicitationForm, { props: { elicitation: question('f6') }, attachTo: document.body })
    mounted.push(component)
    ;(component.vm as unknown as { focusHeading: () => void }).focusHeading()
    const heading = component.find('h2').element as HTMLElement
    expect(document.activeElement).toBe(heading)
    expect(heading.tabIndex).toBe(-1)
    expect(heading.textContent?.trim()).toBe('Question from crm')
  })
})

describe('useMcpElicitations — which form shows', () => {
  beforeEach(() => {
    bus.handlers.length = 0
    bus.openHandlers.length = 0
  })

  /** Serves the pending list per conversation, recording each conversation asked for. */
  function servePending(byConversation: Record<number, McpElicitation[]>) {
    const asked: number[] = []
    registerEndpoint('/api/mcp-servers/elicitations', (event) => {
      const url = new URL(String(event.node?.req?.url ?? event.path ?? ''), 'http://localhost')
      const id = Number(url.searchParams.get('conversationId'))
      asked.push(id)
      return byConversation[id] ?? []
    })
    return asked
  }

  async function mountPending(convoId: number | null) {
    const selected = ref<number | null>(convoId)
    let api!: ReturnType<typeof useMcpElicitations>
    mounted.push(await mountSuspended(defineComponent({
      setup() {
        api = useMcpElicitations(selected)
        return () => h('div')
      },
    })))
    await flushPromises()
    return { selected, api: () => api }
  }

  it('fetches the forms waiting in the open conversation, so a reloaded page shows them again', async () => {
    const asked = servePending({ 5: [question('w1'), question('w2')] })
    const { api } = await mountPending(5)
    await vi.waitFor(() => expect(api().current.value?.id).toBe('w1'))
    expect(asked).toEqual([5])
    api().remove('w1')
    expect(api().current.value?.id).toBe('w2')
  })

  it('shows a form announced for the open conversation and drops it when it closes', async () => {
    servePending({})
    const { api } = await mountPending(5)
    expect(api().current.value).toBeNull()
    emitBus('mcp.elicitation', question('e1', 9))
    expect(api().current.value).toBeNull()
    emitBus('mcp.elicitation', question('e2', 5))
    emitBus('mcp.elicitation', question('e2', 5))
    expect(api().current.value?.id).toBe('e2')
    emitBus('mcp.elicitation.closed', { id: 'e2', conversationId: 5, action: 'cancel' })
    expect(api().current.value).toBeNull()
    emitBus('mcp.elicitation', question('e2', 5))
    expect(api().current.value).toBeNull()
  })

  it('keeps a form announced while the fetch was in flight, and drops one that closed meanwhile', async () => {
    let answer!: (rows: McpElicitation[]) => void
    registerEndpoint('/api/mcp-servers/elicitations', () => new Promise<McpElicitation[]>((resolve) => {
      answer = resolve
    }))
    const { api } = await mountPending(5)
    await vi.waitFor(() => expect(answer).toBeTypeOf('function'))
    emitBus('mcp.elicitation', question('late', 5))
    emitBus('mcp.elicitation.closed', { id: 'gone', conversationId: 5, action: 'decline' })
    answer([question('gone'), question('early')])
    await vi.waitFor(() => expect(api().current.value?.id).toBe('early'))
    api().remove('early')
    expect(api().current.value?.id).toBe('late')
  })

  it('fetches again when the event stream reconnects, since it replays nothing', async () => {
    const waiting: Record<number, McpElicitation[]> = {}
    const asked = servePending(waiting)
    const { api } = await mountPending(5)
    waiting[5] = [question('r1')]
    bus.openHandlers.forEach(handler => handler())
    await vi.waitFor(() => expect(api().current.value?.id).toBe('r1'))
    expect(asked).toEqual([5, 5])
  })

  it('switching conversation shows only the new one\'s forms', async () => {
    const asked = servePending({ 5: [question('s1')], 6: [question('s2', 6)] })
    const { selected, api } = await mountPending(5)
    await vi.waitFor(() => expect(api().current.value?.id).toBe('s1'))
    selected.value = 6
    await vi.waitFor(() => expect(api().current.value?.id).toBe('s2'))
    expect(asked).toEqual([5, 6])
    selected.value = null
    await flushPromises()
    expect(api().current.value).toBeNull()
    expect(asked).toEqual([5, 6])
  })
})
