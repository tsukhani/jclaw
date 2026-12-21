import { describe, it, expect } from 'vitest'
import { h, nextTick, type VNode } from 'vue'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import type { RowData } from '@tanstack/vue-table'
import type { DataTableColumn } from '~/utils/data-table'
import DataTable from '~/components/DataTable.vue'

interface TestRow {
  id: number
  name: string
  status: string
}

const testColumns: DataTableColumn<TestRow>[] = [
  { accessorKey: 'name', header: 'Name' },
  { accessorKey: 'status', header: 'Status' },
]

const testData: TestRow[] = [
  { id: 1, name: 'Alpha', status: 'active' },
  { id: 2, name: 'Beta', status: 'inactive' },
  { id: 3, name: 'Gamma', status: 'active' },
]

describe('DataTable', () => {
  it('renders table headers', async () => {
    const component = await mountSuspended(DataTable, {
      props: { columns: testColumns as DataTableColumn<RowData>[], data: testData },
    })
    expect(component.text()).toContain('Name')
    expect(component.text()).toContain('Status')
  })

  it('renders data rows', async () => {
    const component = await mountSuspended(DataTable, {
      props: { columns: testColumns as DataTableColumn<RowData>[], data: testData },
    })
    expect(component.text()).toContain('Alpha')
    expect(component.text()).toContain('Beta')
    expect(component.text()).toContain('Gamma')
  })

  it('shows empty message when no data', async () => {
    const component = await mountSuspended(DataTable, {
      props: { columns: testColumns as DataTableColumn<RowData>[], data: [] as TestRow[], emptyMessage: 'Nothing here' },
    })
    expect(component.text()).toContain('Nothing here')
  })

  it('shows empty action button when provided', async () => {
    const component = await mountSuspended(DataTable, {
      props: { columns: testColumns as DataTableColumn<RowData>[], data: [] as TestRow[], emptyMessage: 'Empty', emptyAction: 'Create one' },
    })
    expect(component.text()).toContain('Create one')
  })

  it('shows skeleton rows when loading', async () => {
    const component = await mountSuspended(DataTable, {
      props: { columns: testColumns as DataTableColumn<RowData>[], data: [] as TestRow[], loading: true },
    })
    const skeletons = component.findAll('.animate-pulse')
    expect(skeletons).toHaveLength(10) // 5 rows × 2 columns
  })

  it('emits row-click when row is clicked', async () => {
    const component = await mountSuspended(DataTable, {
      props: { columns: testColumns as DataTableColumn<RowData>[], data: testData },
    })
    const rows = component.findAll('tbody tr')
    await rows[0]!.trigger('click')
    const emitted = component.emitted('row-click')
    expect(emitted).toBeTruthy()
    expect(emitted![0]![0]).toEqual(testData[0])
  })

  it('renders sort indicators on sortable columns', async () => {
    const component = await mountSuspended(DataTable, {
      props: { columns: testColumns as DataTableColumn<RowData>[], data: testData },
    })
    // Click the Name header to sort
    await component.find('th button').trigger('click')
    // Should show an arrow indicator
    expect(component.text()).toMatch(/[↑↓]/)
  })

  it('makes each sortable header a button and reports its state through aria-sort', async () => {
    const columns: DataTableColumn<TestRow>[] = [
      ...testColumns,
      { id: 'actions', header: 'Actions', enableSorting: false },
    ]
    const component = await mountSuspended(DataTable, {
      props: { columns: columns as DataTableColumn<RowData>[], data: testData },
    })
    const [name, status, actions] = component.findAll('th')
    // A <th> is not focusable; the button is what puts the sort on the Tab order.
    expect(name!.find('button').attributes('type')).toBe('button')
    expect(status!.find('button').exists()).toBe(true)
    expect(actions!.find('button').exists()).toBe(false)
    expect(actions!.attributes('aria-sort')).toBeUndefined()

    expect(name!.attributes('aria-sort')).toBe('none')
    await name!.find('button').trigger('click')
    expect(name!.attributes('aria-sort')).toMatch(/^(ascending|descending)$/)
    expect(status!.attributes('aria-sort')).toBe('none')
  })

  it('leaves Enter on a sort button to the button once a row is highlighted', async () => {
    const component = await mountSuspended(DataTable, {
      props: { columns: testColumns as DataTableColumn<RowData>[], data: testData },
    })
    const wrapper = component.find('[tabindex="0"]')
    await wrapper.trigger('keydown', { key: 'ArrowDown' })
    await component.find('th button').trigger('keydown', { key: 'Enter' })
    expect(component.emitted('row-click')).toBeUndefined()

    // Only the row holding focus opens: the wrapper's ring surrounds the whole table, so its Enter opens none.
    await wrapper.trigger('keydown', { key: 'Enter' })
    expect(component.emitted('row-click')).toBeUndefined()
    await component.find('tbody tr').trigger('keydown', { key: 'Enter' })
    expect(component.emitted('row-click')).toEqual([[testData[0]]])
  })
})

// ── The keyboard's row (JF-1330) ──────────────────────────────────────────

/**
 * A table as a page drives it: rows keyed by record, each row holding two controls, attached to the document so focus
 * is real. jsdom has no sequential focus navigation, so `tab` models the browser's: the next element in tree order whose
 * tabIndex is 0 or more, after the focused one (its own descendants included) or before it.
 */
describe('DataTable — the keyboard\'s row', () => {
  const keyedColumns: DataTableColumn<TestRow>[] = [
    { accessorKey: 'name', header: 'Name' },
    {
      id: 'actions',
      header: 'Actions',
      enableSorting: false,
      cell: ({ row }) => h('span', [
        h('button', { 'type': 'button', 'aria-label': `Star ${row.original.name}`, 'onClick': (e: Event) => e.stopPropagation() }),
        h('button', { 'type': 'button', 'aria-label': `Rename ${row.original.name}`, 'onClick': (e: Event) => e.stopPropagation() }),
      ]),
    },
  ]
  const alpha = testData[0]!
  const beta = testData[1]!
  const gamma = testData[2]!
  const delta: TestRow = { id: 4, name: 'Delta', status: 'active' }

  async function mountKeyed(data: TestRow[] = testData, columns: DataTableColumn<TestRow>[] = keyedColumns) {
    return mountSuspended(DataTable, {
      props: {
        columns: columns as DataTableColumn<RowData>[],
        data,
        getRowId: (r: RowData) => String((r as TestRow).id),
      },
      attachTo: document.body,
    })
  }

  type Table = Awaited<ReturnType<typeof mountKeyed>>

  /** What holds focus, as a screen reader would name it. */
  function focused(): string {
    const el = document.activeElement as HTMLElement | null
    if (!el || el === document.body) return 'body'
    if (el.tagName === 'TR') return `row ${el.querySelector('td')?.textContent?.trim()}`
    if (el.tagName === 'BUTTON') return `button ${el.getAttribute('aria-label') ?? el.textContent?.trim()}`
    return el.tabIndex === 0 ? 'wrapper' : el.tagName
  }

  /** The names of the rows shaded as the keyboard's row. */
  function shaded(table: Table): string[] {
    return table.findAll('tbody tr').filter(tr => tr.classes().includes('bg-muted')).map(tr => tr.find('td').text())
  }

  async function press(key: string) {
    document.activeElement!.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true }))
    await nextTick()
  }

  function tab(backwards = false) {
    const from = document.activeElement!
    const stops = [...document.querySelectorAll<HTMLElement>('button, input, select, textarea, a[href], [tabindex]')]
      .filter(el => el.tabIndex >= 0 && !(el as HTMLButtonElement).disabled)
    const next = backwards
      ? stops.filter(el => (el.compareDocumentPosition(from) & Node.DOCUMENT_POSITION_FOLLOWING) && !el.contains(from)).at(-1)
      : stops.find(el => from.compareDocumentPosition(el) & Node.DOCUMENT_POSITION_FOLLOWING)
    next?.focus()
    return focused()
  }

  /** The table's own focus target, around the semantic table. */
  function wrapperOf(table: Table): HTMLElement {
    return table.find('[tabindex="0"]').element as HTMLElement
  }

  async function reachRow(table: Table, downs: number) {
    wrapperOf(table).focus()
    for (let i = 0; i < downs; i++) await press('ArrowDown')
  }

  it('puts focus on the row ArrowDown reaches, with its ring and its shading, and Enter opens that row', async () => {
    const table = await mountKeyed()
    await reachRow(table, 2)

    expect(focused()).toBe('row Beta')
    const row = document.activeElement as HTMLElement
    expect(row.getAttribute('tabindex')).toBe('-1')
    expect(row.className).toContain('focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-ring')
    expect(shaded(table)).toEqual(['Beta'])

    await press('Enter')
    expect(table.emitted('row-click')).toEqual([[beta]])
  })

  it('moves focus back up with ArrowUp, and holds it at the first and the last row', async () => {
    const table = await mountKeyed()
    await reachRow(table, 1)
    expect(focused()).toBe('row Alpha')
    await press('ArrowUp')
    expect(focused()).toBe('row Alpha')

    await press('ArrowDown')
    await press('ArrowDown')
    expect(focused()).toBe('row Gamma')
    await press('ArrowDown')
    expect(focused()).toBe('row Gamma')
    await press('ArrowUp')
    expect(focused()).toBe('row Beta')
    expect(shaded(table)).toEqual(['Beta'])
  })

  it('reaches the first row with ArrowUp when no row is reached yet', async () => {
    const table = await mountKeyed()
    wrapperOf(table).focus()
    await press('ArrowUp')
    expect(focused()).toBe('row Alpha')
  })

  it('opens nothing on Enter from the wrapper before a row is reached', async () => {
    const table = await mountKeyed()
    wrapperOf(table).focus()
    await press('Enter')
    expect(table.emitted('row-click')).toBeUndefined()
    expect(focused()).toBe('wrapper')
  })

  it('leaves the arrow keys and Enter on a row\'s control to that control', async () => {
    const table = await mountKeyed()
    await reachRow(table, 2)
    expect(tab()).toBe('button Star Beta')

    await press('ArrowDown')
    await press('Enter')
    expect(focused()).toBe('button Star Beta')
    expect(shaded(table)).toEqual(['Beta'])
    expect(table.emitted('row-click')).toBeUndefined()
  })

  it('keeps focus on the same record when a refresh reorders the rows, and Enter opens it', async () => {
    const table = await mountKeyed()
    await reachRow(table, 2)

    await table.setProps({ data: [gamma, delta, beta, alpha] })
    await nextTick()

    expect(focused()).toBe('row Beta')
    expect(shaded(table)).toEqual(['Beta'])
    await press('Enter')
    expect(table.emitted('row-click')).toEqual([[beta]])
    await press('ArrowDown')
    expect(focused()).toBe('row Alpha')
  })

  it('keeps focus on the same record when a refresh removes a row above it', async () => {
    const table = await mountKeyed()
    await reachRow(table, 2)

    await table.setProps({ data: [beta, gamma] })
    await nextTick()

    expect(focused()).toBe('row Beta')
    await press('ArrowUp')
    expect(focused()).toBe('row Beta')
    await press('ArrowDown')
    expect(focused()).toBe('row Gamma')
  })

  it('moves focus to the row now at its place when a refresh drops the focused record', async () => {
    const table = await mountKeyed([alpha, beta, gamma, delta])
    await reachRow(table, 2)

    await table.setProps({ data: [alpha, gamma, delta] })
    await nextTick()

    expect(focused()).toBe('row Gamma')
    expect(shaded(table)).toEqual(['Gamma'])
    await press('Enter')
    expect(table.emitted('row-click')).toEqual([[gamma]])
  })

  it('moves focus to the last row when the dropped record was past the end of the shorter table', async () => {
    const table = await mountKeyed()
    await reachRow(table, 3)

    await table.setProps({ data: [alpha] })
    await nextTick()

    expect(focused()).toBe('row Alpha')
    expect(shaded(table)).toEqual(['Alpha'])
  })

  it('gives the wrapper focus with no row reached when a refresh leaves no row', async () => {
    const table = await mountKeyed()
    await reachRow(table, 2)

    await table.setProps({ data: [] })
    await nextTick()

    expect(focused()).toBe('wrapper')
    await press('Enter')
    expect(table.emitted('row-click')).toBeUndefined()

    // Rows that come back start with none reached.
    await table.setProps({ data: testData })
    await nextTick()
    expect(shaded(table)).toEqual([])
    expect(focused()).toBe('wrapper')
    await press('ArrowDown')
    expect(focused()).toBe('row Alpha')
  })

  it('keeps focus on a row\'s control when a refresh moves its row', async () => {
    const table = await mountKeyed()
    await reachRow(table, 2)
    tab()

    await table.setProps({ data: [gamma, delta, beta, alpha] })
    await nextTick()

    expect(focused()).toBe('button Star Beta')
    expect(shaded(table)).toEqual(['Beta'])
  })

  it('moves focus to the row now at its place when a refresh drops the row whose control had focus', async () => {
    const table = await mountKeyed()
    await reachRow(table, 2)
    tab()

    await table.setProps({ data: [alpha, gamma] })
    await nextTick()

    expect(focused()).toBe('row Gamma')
    expect(shaded(table)).toEqual(['Gamma'])
  })

  it('follows the reached record through a refresh while focus is elsewhere, without taking focus', async () => {
    const table = await mountKeyed()
    await reachRow(table, 2)
    const outside = document.createElement('button')
    document.body.appendChild(outside)
    outside.focus()

    await table.setProps({ data: [beta, gamma] })
    await nextTick()

    expect(document.activeElement).toBe(outside)
    expect(shaded(table)).toEqual(['Beta'])
    outside.remove()
  })

  it('forgets the reached row when the wrapper takes focus again, so Enter opens none and ArrowDown starts at the first row', async () => {
    const table = await mountKeyed()
    await reachRow(table, 2)
    const outside = document.createElement('button')
    document.body.appendChild(outside)
    outside.focus()

    wrapperOf(table).focus()
    await nextTick()
    expect(focused()).toBe('wrapper')
    expect(shaded(table)).toEqual([])
    await press('Enter')
    expect(table.emitted('row-click')).toBeUndefined()
    await press('ArrowDown')
    expect(focused()).toBe('row Alpha')
    outside.remove()
  })

  it('leaves focus with a control the refresh mounts focused, rather than taking it back', async () => {
    const withNote: DataTableColumn<TestRow>[] = [
      ...keyedColumns,
      {
        id: 'note',
        header: 'Note',
        enableSorting: false,
        // As the Conversations page's rename input does: a control that focuses itself when it mounts.
        cell: ({ row }) => row.original.id === delta.id
          ? h('button', { 'type': 'button', 'aria-label': 'Note Delta', 'onVnodeMounted': ({ el }: VNode) => (el as HTMLElement).focus() })
          : null,
      },
    ]
    const table = await mountKeyed(testData, withNote)
    await reachRow(table, 2)
    expect(tab()).toBe('button Star Beta')

    await table.setProps({ data: [alpha, beta, gamma, delta] })
    await nextTick()

    expect(focused()).toBe('button Note Delta')
  })

  it('tabs from the focused row into its own controls, then the next row\'s, and Shift+Tab back to the previous row\'s last', async () => {
    const table = await mountKeyed()
    await reachRow(table, 2)

    expect(tab()).toBe('button Star Beta')
    expect(tab()).toBe('button Rename Beta')
    expect(tab()).toBe('button Star Gamma')

    ;(table.findAll('tbody tr')[1]!.element as HTMLElement).focus()
    expect(focused()).toBe('row Beta')
    expect(tab(true)).toBe('button Rename Alpha')
  })

  it('keeps the rows out of the Tab order: from the wrapper, Tab goes through the headers and the rows\' controls', async () => {
    const table = await mountKeyed()
    wrapperOf(table).focus()

    const order = Array.from({ length: 4 }, () => tab())
    expect(order).toEqual(['button Name', 'button Star Alpha', 'button Rename Alpha', 'button Star Beta'])
  })

  it('takes a row clicked into focus as the keyboard\'s row, so the arrows go on from it', async () => {
    const table = await mountKeyed()
    const rows = table.findAll('tbody tr')
    ;(rows[1]!.element as HTMLElement).focus()
    await rows[1]!.trigger('click')

    expect(shaded(table)).toEqual(['Beta'])
    await press('ArrowDown')
    expect(focused()).toBe('row Gamma')
    expect(table.emitted('row-click')).toEqual([[beta]])
  })
})

// ── Component exports ───────────────────────────────────────────────────────

describe('Table component exports', () => {
  it('exports all table subcomponents', async () => {
    const table = await import('~/components/ui/table')
    expect(table.Table).toBeDefined()
    expect(table.TableBody).toBeDefined()
    expect(table.TableCell).toBeDefined()
    expect(table.TableHead).toBeDefined()
    expect(table.TableHeader).toBeDefined()
    expect(table.TableRow).toBeDefined()
    expect(table.TableEmpty).toBeDefined()
    expect(table.TableFooter).toBeDefined()
    expect(table.TableCaption).toBeDefined()
  })
})
