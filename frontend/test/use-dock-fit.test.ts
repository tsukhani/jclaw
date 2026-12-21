import { describe, it, expect, afterEach } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { defineComponent, h, nextTick, ref } from 'vue'
import { flushPromises } from '@vue/test-utils'
import { useDockFit } from '~/composables/useDockFit'
import McpElicitationForm from '~/components/chat/McpElicitationForm.vue'
import type { McpElicitation } from '~/types/api'

// jsdom lays nothing out, so each part of the chat column reports the height a browser measured for it (D21's
// tables: a 56 px top bar and 47 px chat header at 844 × 390, an 87 px top bar and 91 px header at 390 × 844).
function part(height: number): HTMLElement {
  const el = document.createElement('div')
  Object.defineProperty(el, 'offsetHeight', { configurable: true, get: () => (el.style.display === 'none' ? 0 : height) })
  return el
}

const mounted: Array<{ unmount: () => void }> = []
afterEach(() => {
  while (mounted.length) mounted.pop()!.unmount()
  document.body.replaceChildren()
})

async function column(o: { height: number, header: number, dock: number, composer: number, floor: number }) {
  const col = document.createElement('div')
  Object.defineProperty(col, 'clientHeight', { configurable: true, get: () => o.height })
  const host = part(0)
  const cards = document.createElement('div')
  const dock = part(o.dock)
  cards.append(dock)
  const composer = part(o.composer)
  col.append(part(o.header), host, cards, composer)
  document.body.append(col)

  const hostHeight = ref(0)
  let fit!: ReturnType<typeof useDockFit>
  mounted.push(await mountSuspended(defineComponent({
    setup() {
      fit = useDockFit({
        floor: ref(o.floor),
        hostEl: ref(host),
        hostHeight,
        cardsHeight: ref(o.dock),
        dockEl: ref(dock),
        composerEl: ref(composer),
      })
      return () => h('div')
    },
  })))
  hostHeight.value = 1
  await nextTick()
  await nextTick()
  return { fit, composer, hostHeight }
}

describe('useDockFit — the room it judges by', () => {
  it('starts short mode on a phone held sideways though the dock already takes the question\'s floor, and keeps it', async () => {
    // 390 tall less the 56 px top bar; the transcript is squeezed to nothing and the dock sits at its min-height.
    const c = await column({ height: 334, header: 47, dock: 233, composer: 154, floor: 233 })
    expect(c.fit.value).toEqual({ pad: false, short: true, dockMin: 287, dockMax: 287 })

    c.composer.style.display = 'none'
    c.hostHeight.value = 2
    await nextTick()
    await nextTick()
    expect(c.fit.value, 'the hidden message box still counts, so short mode does not undo itself')
      .toEqual({ pad: false, short: true, dockMin: 287, dockMax: 287 })
  })

  it('caps the dock so the transcript keeps its padding while the details can still give way', async () => {
    // 390 × 844: the room is 757 less the 91 px header and the 154 px message box, so the cap leaves the transcript 48.
    const c = await column({ height: 757, header: 91, dock: 422, composer: 154, floor: 277 })
    expect(c.fit.value).toEqual({ pad: true, short: false, dockMin: 277, dockMax: 464 })
  })
})

// jira's one-question form as Chromium measured it (the JF-716 review driver): its footer takes two rows at 844 × 390,
// where the docked outline narrows the column, and one at 1440 × 900.
const SIDEWAYS_FOOT = 85
const DESKTOP_FOOT = 47

async function elicitationColumn(o: { height: number, header: number, composer: number, foot: number }) {
  const parts: Record<string, number> = {
    'mcp-elicitation-head': 56,
    'mcp-elicitation-field-project': 49,
    'mcp-elicitation-foot': o.foot,
  }
  const original = Object.getOwnPropertyDescriptor(HTMLElement.prototype, 'offsetHeight')!
  Object.defineProperty(HTMLElement.prototype, 'offsetHeight', {
    configurable: true,
    get(this: HTMLElement) {
      return parts[this.dataset.testid ?? ''] ?? 0
    },
  })
  restore.push(() => Object.defineProperty(HTMLElement.prototype, 'offsetHeight', original))

  const col = document.createElement('div')
  Object.defineProperty(col, 'clientHeight', { configurable: true, get: () => o.height })
  const host = part(0)
  const cards = document.createElement('div')
  const dock = document.createElement('div')
  cards.append(dock)
  const composer = part(o.composer)
  col.append(part(o.header), host, cards, composer)
  document.body.append(col)

  const floor = ref(0)
  let fit!: ReturnType<typeof useDockFit>
  mounted.push(await mountSuspended(defineComponent({
    setup() {
      fit = useDockFit({
        floor,
        hostEl: ref(host),
        hostHeight: ref(0),
        cardsHeight: ref(0),
        dockEl: ref(dock),
        composerEl: ref(composer),
      })
      return () => h(McpElicitationForm, {
        elicitation: JIRA,
        onFloor: (px: number) => {
          floor.value = px
        },
      })
    },
  }), { attachTo: dock }))
  await flushPromises()
  return { fit, floor }
}

const restore: Array<() => void> = []
afterEach(() => {
  while (restore.length) restore.pop()!()
})

const JIRA: McpElicitation = {
  id: 'elic-7f3a',
  conversationId: 9127,
  toolCallId: 'call_jira',
  server: 'jira',
  message: 'Which project should the new issue go in?',
  requestedSchema: {
    type: 'object',
    properties: { project: { type: 'string', title: 'Project', oneOf: [{ const: 'JF', title: 'JClaw (JF)' }, { const: 'OPS', title: 'Operations (OPS)' }] } },
    required: ['project'],
  },
  expiresAt: '2026-12-05T06:26:30Z',
}

describe('useDockFit — an MCP server\'s question', () => {
  it('goes to short mode on a phone held sideways, as an approval request does, and gives the form the height under the header', async () => {
    // 390 less the 56 px top bar; the 49 px chat header and the 154 px message box leave the form 131 px.
    const c = await elicitationColumn({ height: 334, header: 49, composer: 154, foot: SIDEWAYS_FOOT })
    expect(c.floor.value, 'heading, first field and answers').toBe(56 + 16 + 49 + SIDEWAYS_FOOT + 8 + 2 + 8)
    expect(c.fit.value).toEqual({ pad: false, short: true, dockMin: 285, dockMax: 285 })
  })

  it('leaves the message box in view on a desktop, holding the dock at the form\'s floor', async () => {
    // 900 less the top bar: room for the form and the transcript's padding both.
    const c = await elicitationColumn({ height: 844, header: 49, composer: 154, foot: DESKTOP_FOOT })
    expect(c.floor.value).toBe(186)
    expect(c.fit.value).toEqual({ pad: true, short: false, dockMin: 186, dockMax: 593 })
  })

  it('keeps the message box while the room holds the floor exactly, and hides it a pixel below', async () => {
    const at = await elicitationColumn({ height: 49 + 154 + 186, header: 49, composer: 154, foot: DESKTOP_FOOT })
    expect(at.fit.value).toEqual({ pad: false, short: false, dockMin: 186, dockMax: 186 })
    while (mounted.length) mounted.pop()!.unmount()
    while (restore.length) restore.pop()!()
    document.body.replaceChildren()

    const below = await elicitationColumn({ height: 49 + 154 + 185, header: 49, composer: 154, foot: DESKTOP_FOOT })
    expect(below.fit.value).toEqual({ pad: false, short: true, dockMin: 339, dockMax: 339 })
  })
})

describe('useDockFit — when the question closes', () => {
  it('gives the message box back before the next tick, so focus returning to it finds it shown', async () => {
    const c = await elicitationColumn({ height: 334, header: 49, composer: 154, foot: SIDEWAYS_FOOT })
    expect(c.fit.value.short).toBe(true)
    c.floor.value = 0
    await nextTick()
    expect(c.fit.value).toEqual({ pad: true, short: false, dockMin: 0, dockMax: 0 })
  })
})
