<script setup lang="ts" generic="TData extends RowData">
import {
  FlexRender,
  useTable,
  type RowData,
  type SortingState,
  type RowSelectionState,
} from '@tanstack/vue-table'
import { dataTableFeatures, type DataTableColumn } from '~/utils/data-table'
import {
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
} from '~/components/ui/table'

const props = withDefaults(defineProps<{
  columns: DataTableColumn<TData>[]
  data: TData[]
  loading?: boolean
  emptyMessage?: string
  emptyAction?: string
  /** Enable row selection checkboxes */
  selectable?: boolean
  /**
   * Sort server-side: don't reorder rows in the browser (the data prop is
   * already server-ordered); instead emit `sort-change` so the parent can
   * refetch with sort/dir params. Header clicks still cycle none→desc→asc and
   * show the arrow. Off by default → the table sorts its own rows client-side.
   */
  manualSorting?: boolean
  /**
   * A stable key per row, such as a record's id. Without one TanStack keys rows by index, so a refresh that moves
   * rows moves the keyboard's row onto another record.
   */
  getRowId?: (row: TData) => string
}>(), {
  loading: false,
  emptyMessage: 'No data',
  emptyAction: '',
  selectable: false,
  manualSorting: false,
  getRowId: undefined,
})

const emit = defineEmits<{
  (e: 'row-click', row: TData): void
  (e: 'empty-action'): void
  (e: 'sort-change', sorting: SortingState): void
}>()

// ── Table state ─────────────────────────────────────────────────────────────
const sorting = ref<SortingState>([])
const rowSelection = ref<RowSelectionState>({})
const focusedRowId = ref<string | null>(null)

const table = useTable({
  features: dataTableFeatures,
  get data() { return props.data },
  get columns() { return props.columns },
  // manualSorting=true tells the table the rows arrive pre-sorted (from the
  // server), so the sorted row model becomes a passthrough — the sort state is
  // still tracked for the header arrow, and the change is emitted upward.
  get manualSorting() { return props.manualSorting },
  getRowId: (original: TData, index: number) => props.getRowId?.(original) ?? String(index),
  state: {
    get sorting() { return sorting.value },
    get rowSelection() { return rowSelection.value },
  },
  onSortingChange: (updater) => {
    sorting.value = typeof updater === 'function' ? updater(sorting.value) : updater
    if (props.manualSorting) emit('sort-change', sorting.value)
  },
  onRowSelectionChange: (updater) => {
    rowSelection.value = typeof updater === 'function' ? updater(rowSelection.value) : updater
  },
  enableRowSelection: props.selectable,
})

// ── Keyboard navigation ────────────────────────────────────────────────────
const tableRef = ref<HTMLElement | null>(null)

// Expose selection state for parent components
defineExpose({
  getSelectedRows: () => table.getSelectedRowModel().rows.map(r => r.original),
  clearSelection: () => { rowSelection.value = {} },
  toggleAllRowsSelected: (selected: boolean) => table.toggleAllRowsSelected(selected),
  /** Focus the table itself, with no row moved to. */
  focus: () => tableRef.value?.focus(),
})

function rowElement(id: string): HTMLElement | undefined {
  return [...(tableRef.value?.querySelectorAll<HTMLElement>('tr[data-row-id]') ?? [])].find(tr => tr.dataset.rowId === id)
}

function focusRow(id: string) {
  focusedRowId.value = id
  rowElement(id)?.focus()
}

/**
 * Where a row goes when the rows change: itself while it is listed, else the row now at its place (the last one when
 * the table got shorter), else nowhere.
 */
function successor(id: string | null, ids: string[], before: string[]): string | null {
  if (id === null || ids.includes(id)) return id
  if (!ids.length) return null
  return ids[Math.min(Math.max(before.indexOf(id), 0), ids.length - 1)]!
}

// Read before the rows re-render: moving or removing the focused element drops focus to the body, after which nothing
// says it was in this table.
watch(() => table.getRowModel().rows.map(r => r.id), (ids, before) => {
  focusedRowId.value = successor(focusedRowId.value, ids, before)
  const active = document.activeElement
  if (!(active instanceof HTMLElement) || active === tableRef.value || !tableRef.value?.contains(active)) return
  const activeRowId = active.closest<HTMLElement>('tr[data-row-id]')?.dataset.rowId
  void nextTick(() => {
    if (document.activeElement !== document.body && document.activeElement !== null) return
    if (tableRef.value?.contains(active)) {
      active.focus()
      return
    }
    if (activeRowId === undefined) return
    const next = successor(activeRowId, ids, before)
    if (next === null) tableRef.value?.focus()
    else focusRow(next)
  })
}, { flush: 'pre' })

function onFocusIn(e: FocusEvent) {
  // The wrapper's ring surrounds the whole table, so focus there reaches no row: none stays shaded, and the arrows
  // start again from the first.
  if (e.target === e.currentTarget) focusedRowId.value = null
  const rowId = (e.target as HTMLElement).dataset.rowId
  if (rowId !== undefined) focusedRowId.value = rowId
}

function handleKeydown(e: KeyboardEvent) {
  const targetRowId = (e.target as HTMLElement).dataset.rowId
  // Keys bubbling from a control inside the table (a sort button, a checkbox, a row's star) belong to that control.
  if (e.target !== e.currentTarget && targetRowId === undefined) return
  const rows = table.getRowModel().rows
  if (!rows.length) return
  const current = rows.findIndex(r => r.id === focusedRowId.value)

  if (e.key === 'ArrowDown') {
    e.preventDefault()
    focusRow(rows[Math.min(current + 1, rows.length - 1)]!.id)
  }
  else if (e.key === 'ArrowUp') {
    e.preventDefault()
    focusRow(rows[Math.max(current - 1, 0)]!.id)
  }
  else if (e.key === 'Enter' && targetRowId !== undefined) {
    // Only the row holding focus, and so the ring, opens: Enter on the wrapper opens none.
    const row = rows.find(r => r.id === targetRowId)
    if (!row) return
    e.preventDefault()
    emit('row-click', row.original)
  }
}

// ── Sort indicator ──────────────────────────────────────────────────────────
function sortIcon(sorted: false | 'asc' | 'desc') {
  if (sorted === 'asc') return '↑'
  if (sorted === 'desc') return '↓'
  return ''
}

function ariaSort(sorted: false | 'asc' | 'desc') {
  if (sorted === 'asc') return 'ascending'
  if (sorted === 'desc') return 'descending'
  return 'none'
}
</script>

<template>
  <!-- NOSONAR(Web:S6845) — tabindex=0 is intentional: the wrapper is the keyboard focus target so arrow-key handlers (see @keydown) can drive row navigation across the semantic <Table> below. -->
  <!-- eslint-disable-next-line vuejs-accessibility/no-static-element-interactions -- focus-trap wrapper around semantic <Table>; tabindex + keydown provides arrow-key row navigation -->
  <div
    ref="tableRef"
    tabindex="0"
    class="focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-ring"
    @keydown="handleKeydown"
    @focusin="onFocusIn"
  >
    <Table>
      <TableHeader class="sticky top-0 z-10 bg-surface-elevated">
        <TableRow
          v-for="headerGroup in table.getHeaderGroups()"
          :key="headerGroup.id"
          class="border-b border-border"
        >
          <TableHead
            v-for="header in headerGroup.headers"
            :key="header.id"
            scope="col"
            class="px-4 py-2.5 text-xs text-fg-muted font-medium"
            :aria-sort="header.column.getCanSort() ? ariaSort(header.column.getIsSorted()) : undefined"
          >
            <button
              v-if="header.column.getCanSort()"
              type="button"
              class="flex items-center gap-1 select-none hover:text-fg-strong transition-colors"
              @click="header.column.getToggleSortingHandler()?.($event)"
            >
              <FlexRender
                v-if="!header.isPlaceholder"
                :render="header.column.columnDef.header"
                :props="header.getContext()"
              />
              <span
                v-if="header.column.getIsSorted()"
                class="text-fg-strong"
                aria-hidden="true"
              >
                {{ sortIcon(header.column.getIsSorted()) }}
              </span>
            </button>
            <div
              v-else
              class="flex items-center gap-1"
            >
              <FlexRender
                v-if="!header.isPlaceholder"
                :render="header.column.columnDef.header"
                :props="header.getContext()"
              />
            </div>
          </TableHead>
        </TableRow>
      </TableHeader>

      <TableBody>
        <!-- Loading skeleton -->
        <template v-if="loading">
          <TableRow
            v-for="i in 5"
            :key="`skeleton-${i}`"
            class="border-b border-border"
          >
            <TableCell
              v-for="col in columns.length"
              :key="`skeleton-${i}-${col}`"
              class="px-4 py-2.5"
            >
              <div class="h-4 bg-muted rounded animate-pulse" />
            </TableCell>
          </TableRow>
        </template>

        <!-- Empty state -->
        <template v-else-if="!table.getRowModel().rows.length">
          <TableRow>
            <TableCell
              :colspan="columns.length"
              class="px-4 py-8 text-center text-sm text-fg-muted"
            >
              {{ emptyMessage }}
              <button
                v-if="emptyAction"
                class="ml-2 text-emerald-700 dark:text-emerald-400 hover:underline"
                @click="emit('empty-action')"
              >
                {{ emptyAction }}
              </button>
            </TableCell>
          </TableRow>
        </template>

        <!-- Data rows -->
        <template v-else>
          <!-- tabindex -1: the arrow keys focus the row, so its ring is drawn and a screen reader reads it, while Tab
               still goes through the rows' own controls. -->
          <TableRow
            v-for="row in table.getRowModel().rows"
            :key="row.id"
            tabindex="-1"
            :data-row-id="row.id"
            class="border-b border-border text-sm cursor-pointer transition-colors focus-visible:outline-2 focus-visible:-outline-offset-2 focus-visible:outline-ring"
            :class="[
              row.id === focusedRowId ? 'bg-muted' : 'hover:bg-muted',
              row.getIsSelected() ? 'bg-emerald-500/5' : '',
            ]"
            @click="emit('row-click', row.original)"
          >
            <TableCell
              v-for="cell in row.getVisibleCells()"
              :key="cell.id"
              class="px-4 py-2.5"
            >
              <FlexRender
                :render="cell.column.columnDef.cell"
                :props="cell.getContext()"
              />
            </TableCell>
          </TableRow>
        </template>
      </TableBody>
    </Table>
  </div>
</template>
