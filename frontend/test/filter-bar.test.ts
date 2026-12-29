import { describe, it, expect } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import { defineComponent, h, ref } from 'vue'
import type { DOMWrapper } from '@vue/test-utils'
import FilterBar from '~/components/FilterBar.vue'

describe('FilterBar', () => {
  it('renders with role="search"', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test' },
    })
    expect(component.find('[role="search"]').exists()).toBe(true)
  })

  it('renders input with placeholder', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test', placeholder: 'Search here...' },
    })
    const input = component.find('input[type="text"]')
    expect(input.exists()).toBe(true)
    expect(input.attributes('placeholder')).toBe('Search here...')
  })

  it('describes the input by the text the page names, and by none otherwise', async () => {
    const component = await mountSuspended(FilterBar, { props: { storageKey: 'test' } })
    const input = component.get('input[name="filter-query"]')
    expect(input.attributes('aria-describedby')).toBeUndefined()

    await component.setProps({ describedBy: 'search-index-note' })
    expect(input.attributes('aria-describedby')).toBe('search-index-note')
  })

  it('renders export button', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test' },
    })
    const exportBtn = component.find('[title="Export"]')
    expect(exportBtn.exists()).toBe(true)
  })

  it('emits export event on button click', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test' },
    })
    await component.find('[title="Export"]').trigger('click')
    expect(component.emitted('export')).toBeTruthy()
  })

  it('parses key:value query and renders chips on Enter', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-chips' },
    })
    const input = component.find('input[type="text"]')
    await input.setValue('agent:main channel:web')
    await input.trigger('keydown', { key: 'Enter' })
    // Should render two chips
    expect(component.text()).toContain('agent:')
    expect(component.text()).toContain('main')
    expect(component.text()).toContain('channel:')
    expect(component.text()).toContain('web')
  })

  it('emits update:filters with parsed filters on Enter', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-emit' },
    })
    const input = component.find('input[type="text"]')
    await input.setValue('agent:main')
    await input.trigger('keydown', { key: 'Enter' })
    const emitted = component.emitted('update:filters')
    expect(emitted).toBeTruthy()
    expect(emitted![0]![0]).toEqual([{ key: 'agent', value: 'main' }])
  })

  it('falls back to a name filter for a bare word when no keys are declared', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-bare' },
    })
    const input = component.find('input[type="text"]')
    await input.setValue('hello')
    await input.trigger('keydown', { key: 'Enter' })
    const emitted = component.emitted('update:filters')
    expect(emitted![0]![0]).toEqual([{ key: 'name', value: 'hello' }])
  })

  it('defaults a bare word to the first declared filter key (q), not name', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-bare-q', filterKeys: ['q', 'agent', 'category'] },
    })
    const input = component.find('input[type="text"]')
    await input.setValue('Marissa')
    await input.trigger('keydown', { key: 'Enter' })
    const emitted = component.emitted('update:filters')
    expect(emitted![0]![0]).toEqual([{ key: 'q', value: 'Marissa' }])
  })

  it('keeps a quoted multi-word value as one filter (spaces preserved, quotes stripped)', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-quoted' },
    })
    const input = component.find('input[type="text"]')
    await input.setValue('transcript:"send the invoice"')
    await input.trigger('keydown', { key: 'Enter' })
    const emitted = component.emitted('update:filters')
    expect(emitted![0]![0]).toEqual([{ key: 'transcript', value: 'send the invoice' }])
  })

  it('mixes a quoted value with a bare key:value token', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-quoted-mix' },
    })
    const input = component.find('input[type="text"]')
    await input.setValue('transcript:"daily briefing" status:FAILED')
    await input.trigger('keydown', { key: 'Enter' })
    const emitted = component.emitted('update:filters')
    expect(emitted![0]![0]).toEqual([
      { key: 'transcript', value: 'daily briefing' },
      { key: 'status', value: 'FAILED' },
    ])
  })

  it('preserves boolean operators inside a quoted transcript value', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-quoted-bool' },
    })
    const input = component.find('input[type="text"]')
    await input.setValue('transcript:"invoice AND refund"')
    await input.trigger('keydown', { key: 'Enter' })
    const emitted = component.emitted('update:filters')
    expect(emitted![0]![0]).toEqual([{ key: 'transcript', value: 'invoice AND refund' }])
  })

  it('falls back to a name filter for a bare quoted phrase when no keys are declared', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-bare-quoted' },
    })
    const input = component.find('input[type="text"]')
    await input.setValue('"hello world"')
    await input.trigger('keydown', { key: 'Enter' })
    const emitted = component.emitted('update:filters')
    expect(emitted![0]![0]).toEqual([{ key: 'name', value: 'hello world' }])
  })

  it.each([
    ['morning coffee', [{ key: 'q', value: 'morning coffee' }]],
    ['  morning   coffee ', [{ key: 'q', value: 'morning coffee' }]],
    ['morning agent:main coffee', [{ key: 'q', value: 'morning coffee' }, { key: 'agent', value: 'main' }]],
    ['agent:main morning coffee', [{ key: 'agent', value: 'main' }, { key: 'q', value: 'morning coffee' }]],
    ['"morning coffee" beans', [{ key: 'q', value: 'morning coffee beans' }]],
    ['q:tea morning coffee', [{ key: 'q', value: 'morning coffee' }]],
  ])('searches for every word typed without a key: %s', async (typed, expected) => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-words', filterKeys: ['q', 'agent'] },
    })
    const input = component.find('input[type="text"]')
    await input.setValue(typed)
    await input.trigger('keydown', { key: 'Enter' })

    expect(component.emitted('update:filters')![0]![0]).toEqual(expected)
  })

  it('removes a chip when × is clicked', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-remove' },
    })
    const input = component.find('input[type="text"]')
    await input.setValue('agent:main channel:web')
    await input.trigger('keydown', { key: 'Enter' })
    // Find and click the first × button
    const removeButtons = component.findAll('[aria-label^="Remove filter"]')
    expect(removeButtons).toHaveLength(2)
    await removeButtons[0]!.trigger('click')
    // Should have emitted with only one filter remaining
    const emitted = component.emitted('update:filters')
    const lastEmit = emitted![emitted!.length - 1]![0] as Array<{ key: string, value: string }>
    expect(lastEmit).toHaveLength(1)
    expect(lastEmit[0]!.key).toBe('channel')
  })

  it('renders saved views button', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-saved' },
    })
    const savedBtn = component.find('[title="Saved views"]')
    expect(savedBtn.exists()).toBe(true)
  })

  it('chips have aria-label attributes', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-aria' },
    })
    const input = component.find('input[type="text"]')
    await input.setValue('agent:main')
    await input.trigger('keydown', { key: 'Enter' })
    const chip = component.find('[aria-label="Filter: agent is main"]')
    expect(chip.exists()).toBe(true)
  })

  // Attached to the document: focus assertions are meaningless on a detached tree.
  it('moves focus to the query input when a chip\'s remove control unmounts (JCLAW-1212)', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-remove-focus' },
      attachTo: document.body,
    })
    const input = component.find('input[type="text"]')
    await input.setValue('agent:main channel:web')
    await input.trigger('keydown', { key: 'Enter' })

    const remove = component.findAll('[aria-label^="Remove filter"]')[0]!
    ;(remove.element as HTMLButtonElement).focus()
    expect(document.activeElement).toBe(remove.element)

    await remove.trigger('click')
    expect(document.activeElement).toBe(input.element)
    component.unmount()
  })

  it('moves focus to the query input when Clear removes the last chip (JCLAW-1212)', async () => {
    const component = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-clear-focus' },
      attachTo: document.body,
    })
    const input = component.find('input[type="text"]')
    await input.setValue('agent:main')
    await input.trigger('keydown', { key: 'Enter' })

    const clear = component.find('[title="Clear all filters"]')
    ;(clear.element as HTMLButtonElement).focus()
    expect(document.activeElement).toBe(clear.element)

    await clear.trigger('click')
    expect(document.activeElement).toBe(input.element)
    component.unmount()
  })
})

type Mounted = Awaited<ReturnType<typeof mountSuspended>>

function lastFilters(c: Pick<Mounted, 'emitted'>): unknown {
  const emitted = c.emitted('update:filters')!
  return emitted[emitted.length - 1]![0]
}

async function commit(c: Mounted, query: string) {
  const input = c.find('input[name="filter-query"]')
  await input.setValue(query)
  await input.trigger('keydown', { key: 'Enter' })
}

describe('FilterBar — keys that repeat', () => {
  it('adds a second value of a repeatable key beside the first, while another key still replaces its own', async () => {
    const c = await mountSuspended(FilterBar, { props: { storageKey: 'test-repeat', repeatableKeys: ['tag'] } })
    await commit(c, 'tag:alpha agent:main')
    await commit(c, 'tag:beta agent:other')

    expect(lastFilters(c)).toEqual([
      { key: 'tag', value: 'alpha' },
      { key: 'agent', value: 'other' },
      { key: 'tag', value: 'beta' },
    ])
    expect(c.findAll('[aria-label^="Filter: tag is"]').map(chip => chip.attributes('aria-label')))
      .toEqual(['Filter: tag is alpha', 'Filter: tag is beta'])
  })

  it('adds a repeated value once, whatever its case and spacing', async () => {
    const c = await mountSuspended(FilterBar, { props: { storageKey: 'test-repeat-same', repeatableKeys: ['tag'] } })
    await commit(c, 'tag:"q3  launch" tag:Q3_x')
    await commit(c, 'tag:"Q3 LAUNCH"')

    expect(lastFilters(c)).toEqual([{ key: 'tag', value: 'q3  launch' }, { key: 'tag', value: 'Q3_x' }])
  })

  it('replaces a key the page does not let repeat', async () => {
    const c = await mountSuspended(FilterBar, { props: { storageKey: 'test-no-repeat' } })
    await commit(c, 'tag:alpha')
    await commit(c, 'tag:beta')

    expect(lastFilters(c)).toEqual([{ key: 'tag', value: 'beta' }])
  })
})

describe('FilterBar — a filter added from outside the bar', () => {
  const Page = defineComponent({
    setup() {
      const bar = ref<{ addFilter: (key: string, value: string) => void } | null>(null)
      return () => h('div', [
        h(FilterBar, { ref: bar, storageKey: 'test-add', repeatableKeys: ['tag'] }),
        h('button', { 'data-testid': 'add-alpha', 'onClick': () => bar.value?.addFilter('tag', 'alpha') }),
        h('button', { 'data-testid': 'add-beta', 'onClick': () => bar.value?.addFilter('tag', 'beta') }),
        h('button', { 'data-testid': 'add-blank', 'onClick': () => bar.value?.addFilter('tag', '  ') }),
      ])
    },
  })

  it('shows it as a chip and emits it, and emits nothing for one already there or a blank value', async () => {
    const page = await mountSuspended(Page)
    const bar = page.findComponent(FilterBar)

    await page.find('[data-testid="add-alpha"]').trigger('click')
    await page.find('[data-testid="add-beta"]').trigger('click')
    await page.find('[data-testid="add-alpha"]').trigger('click')
    await page.find('[data-testid="add-blank"]').trigger('click')

    expect(bar.emitted('update:filters')).toEqual([
      [[{ key: 'tag', value: 'alpha' }]],
      [[{ key: 'tag', value: 'alpha' }, { key: 'tag', value: 'beta' }]],
    ])
    expect(bar.find('[aria-label="Filter: tag is beta"]').exists()).toBe(true)
  })
})

describe('FilterBar — suggested values', () => {
  const offered = {
    tag: [
      { value: 'launch', count: 3 },
      { value: 'retro', count: 1 },
      { value: 'launch plan', count: 2 },
    ],
  }

  async function mountSuggesting(props: Record<string, unknown> = {}): Promise<Mounted> {
    const c = await mountSuspended(FilterBar, {
      props: { storageKey: 'test-suggest', repeatableKeys: ['tag'], valueSuggestions: offered, ...props },
      attachTo: document.body,
    })
    await c.find('input[name="filter-query"]').trigger('focus')
    return c
  }

  async function typeQuery(c: Mounted, text: string) {
    await c.find('input[name="filter-query"]').setValue(text)
  }

  async function press(c: Mounted, key: string) {
    await c.find('input[name="filter-query"]').trigger('keydown', { key })
  }

  /** Each option's value and count as shown. */
  function options(c: Mounted): string[][] {
    return c.findAll('[role="option"]')
      .map((o: DOMWrapper<Element>) => o.findAll('span').map((t: DOMWrapper<Element>) => t.text()))
  }

  it('offers the values of the key being typed, with their counts, in the order the page gave', async () => {
    const c = await mountSuggesting()
    await typeQuery(c, 'tag:')

    expect(options(c)).toEqual([['launch', '3'], ['retro', '1'], ['launch plan', '2']])
    const input = c.find('input[name="filter-query"]')
    const list = c.find('[role="listbox"]')
    expect(input.attributes('role')).toBe('combobox')
    expect(input.attributes('aria-expanded')).toBe('true')
    expect(input.attributes('aria-controls')).toBe(list.attributes('id'))
    expect(list.attributes('aria-label')).toBe('Suggested tag values')
    c.unmount()
  })

  it('narrows to the values starting with what was typed, in any case, after other filters and inside a quote', async () => {
    const c = await mountSuggesting()

    await typeQuery(c, 'tag:LA')
    expect(options(c).map(o => o[0])).toEqual(['launch', 'launch plan'])
    await typeQuery(c, 'q:morning tag:re')
    expect(options(c).map(o => o[0])).toEqual(['retro'])
    await typeQuery(c, 'tag:"launch  P')
    expect(options(c).map(o => o[0])).toEqual(['launch plan'])
    await typeQuery(c, 'tag:"launch plan"')
    expect(c.find('[role="listbox"]').exists()).toBe(false)
    await typeQuery(c, 'tag:zz')
    expect(c.find('[role="listbox"]').exists()).toBe(false)
    c.unmount()
  })

  it('leaves out a value already filtered by, and offers nothing for a key or bare text it has no values for', async () => {
    const c = await mountSuggesting()
    await commit(c, 'tag:Launch')

    await typeQuery(c, 'tag:')
    expect(options(c).map(o => o[0])).toEqual(['retro', 'launch plan'])
    await typeQuery(c, 'agent:')
    expect(c.find('[role="listbox"]').exists()).toBe(false)
    await typeQuery(c, 'launch')
    expect(c.find('[role="listbox"]').exists()).toBe(false)
    c.unmount()
  })

  it('shows eight values at most', async () => {
    const many = { tag: Array.from({ length: 9 }, (_, i) => ({ value: `t${i + 1}`, count: 1 })) }
    const c = await mountSuggesting({ valueSuggestions: many })
    await typeQuery(c, 'tag:t')

    expect(options(c).map(o => o[0])).toEqual(['t1', 't2', 't3', 't4', 't5', 't6', 't7', 't8'])
    c.unmount()
  })

  it('moves through the values with the arrows, wrapping, and adds the highlighted one on Enter as a filter', async () => {
    const c = await mountSuggesting()
    await typeQuery(c, 'q:morning tag:la')
    const input = c.find('input[name="filter-query"]')
    const highlighted = () => c.findAll('[role="option"]')
      .filter((o: DOMWrapper<Element>) => o.attributes('aria-selected') === 'true')
      .map((o: DOMWrapper<Element>) => o.attributes('id'))

    expect(input.attributes('aria-activedescendant')).toBeUndefined()
    await press(c, 'ArrowUp')
    expect(highlighted()).toEqual([c.findAll('[role="option"]')[1]!.attributes('id')])
    await press(c, 'ArrowDown')
    expect(highlighted()).toEqual([c.findAll('[role="option"]')[0]!.attributes('id')])
    await press(c, 'ArrowDown')
    expect(input.attributes('aria-activedescendant')).toBe(c.findAll('[role="option"]')[1]!.attributes('id'))
    await press(c, 'Enter')

    expect(lastFilters(c)).toEqual([{ key: 'q', value: 'morning' }, { key: 'tag', value: 'launch plan' }])
    expect((input.element as HTMLInputElement).value).toBe('')
    expect(c.find('[role="listbox"]').exists()).toBe(false)
    c.unmount()
  })

  it('adds the typed text on Enter when no value is highlighted', async () => {
    const c = await mountSuggesting()
    await typeQuery(c, 'tag:lau')
    await press(c, 'Enter')

    expect(lastFilters(c)).toEqual([{ key: 'tag', value: 'lau' }])
    c.unmount()
  })

  it('adds a value pressed with the mouse and keeps the focus in the input', async () => {
    const c = await mountSuggesting()
    await typeQuery(c, 'tag:')
    await c.findAll('[role="option"]')[1]!.trigger('mousedown')

    expect(lastFilters(c)).toEqual([{ key: 'tag', value: 'retro' }])
    expect(document.activeElement).toBe(c.find('input[name="filter-query"]').element)
    c.unmount()
  })

  it('closes the list on Escape and when the input loses focus, and an arrow opens it again', async () => {
    const c = await mountSuggesting()
    const input = c.find('input[name="filter-query"]')
    await typeQuery(c, 'tag:')

    await press(c, 'Escape')
    expect(c.find('[role="listbox"]').exists()).toBe(false)
    expect(input.attributes('aria-expanded')).toBe('false')
    await press(c, 'ArrowDown')
    expect(options(c).map(o => o[0])).toEqual(['launch', 'retro', 'launch plan'])
    expect(input.attributes('aria-activedescendant')).toBe(c.findAll('[role="option"]')[0]!.attributes('id'))
    await input.trigger('blur')
    expect(c.find('[role="listbox"]').exists()).toBe(false)
    c.unmount()
  })

  it('stays a plain text input on a page that offers no values', async () => {
    const c = await mountSuspended(FilterBar, { props: { storageKey: 'test-plain' } })
    const input = c.find('input[name="filter-query"]')
    await input.trigger('focus')
    await input.setValue('tag:')

    expect(input.attributes('role')).toBeUndefined()
    expect(input.attributes('aria-expanded')).toBeUndefined()
    expect(c.find('[role="listbox"]').exists()).toBe(false)
  })
})
