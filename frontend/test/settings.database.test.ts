import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint, mockNuxtImport } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { defineComponent, h } from 'vue'
import { readBody, setResponseStatus } from 'h3'
import { createFetchError } from 'ofetch'
import { clearNuxtData } from '#app'
import SettingsDatabasePanel from '~/components/settings/SettingsDatabasePanel.vue'
import ConfirmDialog from '~/components/ConfirmDialog.vue'
import { sectionGroups } from '~/components/settings/sections'
import { until } from './until'

/**
 * Settings → Database (JCLAW-1165). What is covered is the gate around each destructive
 * action and what the strip says: the verdict and its reason are shown as the backend
 * gave them, a restore is confirmed by name and cancelled cleanly, cleanup is dead with
 * its reason until the backend says otherwise, and settings go out as config writes.
 * Of the reconnect poll, only how long it waits before giving up is driven here.
 */

// A request that never gets a response. The in-process test server always answers, and the panel's
// $fetch is bound when Nuxt's #build/fetch.mjs loads, so a later stub of the global never reaches it.
const unreachable = vi.hoisted(() => new Set<string>())
mockNuxtImport('$fetch', () => (url: string, opts?: Record<string, unknown>) =>
  unreachable.has(url) ? Promise.reject(noResponseTo(url, opts)) : untypedFetch(url, opts))

// Nitro types $fetch per route; a plain string URL sends vue-tsc past its stack depth.
function untypedFetch(url: string, opts?: Record<string, unknown>) {
  return (globalThis.$fetch as unknown as (u: string, o?: Record<string, unknown>) => Promise<unknown>)(url, opts)
}

function noResponseTo(url: string, opts?: Record<string, unknown>) {
  return createFetchError({ request: url, options: opts ?? {}, error: new TypeError('fetch failed') } as never)
}

/** Mount beside ConfirmDialog so confirm() renders — it reads useConfirm()'s singleton. */
const Harness = defineComponent({
  setup() {
    return () => h('div', [h(SettingsDatabasePanel), h(ConfirmDialog)])
  },
})

let status: Record<string, unknown>
let posts: Array<{ url: string, body: unknown }> = []
/** What POST /backups answers: the new backup and its write check (JF-311). */
let backupAnswer: Record<string, unknown>
let mayRebuild = false
/** What GET /api/system/restart lists; null has it fail, as a damaged database can. */
let liveChats: Array<Record<string, unknown>> | null = []
const passedBackup = {
  id: 'jclaw-20260909T140000Z.zip',
  bytes: 62_000_000,
  createdAt: '2026-09-09T14:00:00Z',
  unencrypted: false,
  check: 'PASSED',
  checkDetail: 'a copy of it kept a test write across a reopen',
}

function healthy(over: Record<string, unknown> = {}) {
  return {
    verdict: 'HEALTHY',
    reason: 'Queries answer and the trace file shows no read failures in 7 days.',
    dataFileBytes: 192_626_688,
    traceFileBytes: 17_618,
    preRestoreBytes: 0,
    intermediateBytes: 0,
    freeBytes: 52 * 1024 * 1024 * 1024,
    h2Version: '2.5.250 (2026-03-02)',
    probeMs: 1,
    pool: { active: 1, idle: 4, total: 5, awaiting: 0, max: 64 },
    corruption24h: 0,
    corruption7d: 0,
    firstCorruptionAt: null,
    lastBackupAt: '2026-09-09T12:00:00Z',
    lastBackupAgeSeconds: 7200,
    backups: [
      { id: 'jclaw-20260909T120000Z.zip', bytes: 61_000_000, createdAt: '2026-09-09T12:00:00Z' },
      { id: 'jclaw-20260908T120000Z.zip', bytes: 60_000_000, createdAt: '2026-09-08T12:00:00Z' },
    ],
    backupsDir: '/srv/jclaw/data/backups',
    retention: 7,
    schedule: null,
    timezone: 'Asia/Singapore',
    scheduledBackupAt: null,
    scheduledBackupError: null,
    repair: null,
    cleanupAvailable: false,
    cleanupUnavailableReason: 'No repair has left files behind.',
    lastOperation: null,
    maintenanceAvailable: true,
    maintenanceUnavailableReason: null,
    ...over,
  }
}

const repairManifest = {
  stamp: '20260909T221800Z',
  ok: true,
  summary: '60 tables, 174802 rows restored',
  files: [
    { name: 'jclaw.mv.db.damaged-20260909T221800Z', bytes: 193_000_000 },
    { name: 'jclaw.h2.sql', bytes: 133_000_000 },
  ],
  tables: [
    { name: 'PUBLIC.PROMPT', expected: 20, staged: 20, restored: 20 },
    { name: 'PUBLIC.MESSAGE', expected: 170_000, staged: 170_000, restored: 170_000 },
  ],
  referenceAvailable: true,
  referenceError: null,
  unrecoveredRows: 0,
  scriptErrors: 0,
  failures: [],
}

/** Holds the answer about the database back while set. */
let statusGate: Promise<void> | null = null
registerEndpoint('/api/system/database', { method: 'GET', handler: async () => {
  if (statusGate) await statusGate
  return status
} })
registerEndpoint('/api/system/restart', {
  method: 'GET',
  handler: (event) => {
    if (liveChats) return { runningTasks: 0, activeSubagentRuns: 0, runningConversations: liveChats }
    setResponseStatus(event, 500)
    return { status: 'error', code: 'internal_error', message: 'the database does not answer' }
  },
})
// The growth table has its own file (settings.database-growth.test.ts); here it only needs an answer.
registerEndpoint('/api/system/database/growth', {
  method: 'GET',
  handler: () => ({ sampledOn: null, takenAt: null, historySince: null, file: null, otherLiveBytes: null, tables: [], fileTrend: [] }),
})
for (const url of ['/api/system/database/backups', '/api/system/database/restore?id=jclaw-20260908T120000Z.zip', '/api/system/database/repair', '/api/system/database/repair/clean', '/api/system/database/compact', '/api/config']) {
  registerEndpoint(url, {
    method: 'POST',
    handler: async (event) => {
      const body: unknown = await readBody(event).catch(() => null)
      posts.push({ url, body })
      if (url.endsWith('/backups')) return backupAnswer
      if (url.endsWith('/clean')) return { ok: true, reason: '', deleted: [{}, {}], reclaimedBytes: 326_000_000 }
      return { status: 'ok', mayRebuild }
    },
  })
}

// Turning the schedule off deletes the config row rather than writing an empty one.
registerEndpoint('/api/config/db.backup.schedule', {
  method: 'DELETE',
  handler: () => {
    posts.push({ url: 'DELETE /api/config/db.backup.schedule', body: null })
    return { status: 'ok' }
  },
})

function dialogButton(label: string): HTMLButtonElement | null {
  const buttons = [...document.querySelectorAll('[role="dialog"] button')]
  return (buttons.find(b => (b.textContent ?? '').trim() === label) ?? null) as HTMLButtonElement | null
}

/** The mocked endpoints answer asynchronously; a click needs a few ticks to land. */
async function settle() {
  for (let i = 0; i < 4; i++) await flushPromises()
}

async function mount() {
  const c = await mountSuspended(Harness)
  await until(() => c.find('[data-testid="db-health"] dl').exists())
  return c
}

function dialogText() {
  return document.querySelector('[role="dialog"]')?.textContent ?? ''
}

function statusText(c: Awaited<ReturnType<typeof mount>>) {
  const line = c.find('[data-testid="db-outcome"]')
  return line.exists() ? line.text() : ''
}

beforeEach(() => {
  clearNuxtData()
  posts = []
  status = healthy()
  backupAnswer = passedBackup
  mayRebuild = false
  liveChats = []
  document.body.innerHTML = ''
})

const INTERRUPTION = '1 chat is still writing a reply: Trip plans (Web). The reply stops, and the chat is told to send '
  + 'its message again. No task or subagent runs are currently active.'

describe('Settings → Database while its data is on the way', () => {
  afterEach(() => {
    statusGate = null
    localStorage.removeItem('jclaw-panel-height-database-health')
    localStorage.removeItem('jclaw-panel-height-database-backups')
    localStorage.removeItem('jclaw-panel-height-database-compaction')
  })

  it('keeps the health and Backups cards at their last heights until the data lands, so nothing below them moves', async () => {
    localStorage.setItem('jclaw-panel-height-database-health', '230')
    localStorage.setItem('jclaw-panel-height-database-backups', '510')
    let answer!: () => void
    statusGate = new Promise(resolve => (answer = resolve))
    const c = await mountSuspended(Harness)
    await settle()
    const height = (id: string) => c.get<HTMLElement>(`[data-testid="${id}"]`).element.style.minHeight
    expect(c.find('[data-testid="db-health"] dl').exists()).toBe(false)
    expect([height('db-health'), height('db-backups-section')]).toEqual(['230px', '510px'])

    answer()
    await until(() => c.find('[data-testid="db-health"] dl').exists())
    await settle()
    expect([height('db-health'), height('db-backups-section')]).toEqual(['', ''])
  })

  it.each([
    ['holds the Space to reclaim box\'s place from the last visit, and still has it', '94', true, '94px', '94'],
    ['holds no place for the box when the last visit had none', '0', false, '0px', '0'],
    ['gives the place up once the box is no longer due', '94', false, '94px', '0'],
    ['holds no place for the box on a first visit', null, true, '0px', '94'],
  ])('%s', async (_, stored, flagged, reserved, kept) => {
    if (stored) localStorage.setItem('jclaw-panel-height-database-compaction', stored)
    status = healthy({ compactionFlagged: flagged })
    let answer!: () => void
    statusGate = new Promise(resolve => (answer = resolve))
    const c = await mountSuspended(Harness)
    await settle()
    const place = c.get<HTMLElement>('[data-testid="db-compaction-place"]').element
    // happy-dom lays nothing out: the box is 94 px tall with its gap when it is there, and nothing when it is not.
    place.getBoundingClientRect = () => new DOMRect(0, 0, 800, place.childElementCount ? 94 : 0)
    expect(place.style.minHeight).toBe(reserved)

    answer()
    await until(() => c.find('[data-testid="db-health"] dl').exists())
    await settle()
    expect(c.find('[data-testid="db-compaction"]').exists()).toBe(flagged)
    expect(place.style.minHeight).toBe('')
    expect(localStorage.getItem('jclaw-panel-height-database-compaction')).toBe(kept)
  })
})

describe('Settings → Database', () => {
  it('sits in the System group immediately before Maintenance', () => {
    const system = sectionGroups.find(g => g.label === 'System')!
    const ids = system.sections.map(s => s.id)
    expect(ids.indexOf('database')).toBe(ids.indexOf('maintenance') - 1)
  })

  it('shows the verdict, the reason, sizes, free space, last backup age and the H2 version', async () => {
    const c = await mount()
    expect(c.find('[data-testid="db-verdict"]').text()).toBe('Healthy')
    expect(c.find('[data-testid="db-reason"]').text()).toContain('no read failures in 7 days')
    const text = c.text()
    expect(text).toContain('183.7 MB')
    expect(text).toContain('52.0 GB')
    expect(text).toContain('2 h ago')
    expect(text).toContain('2.5.250')
    expect(text).toContain('jclaw-20260909T120000Z.zip')
    // Short month, 12-hour clock, zero minute dropped — the Tasks/Reminders shape — rendered in
    // the instance's zone from the payload, not the browser's: noon UTC is 8 pm in Singapore.
    expect(text).toContain('9 Sept 2026 · 8 pm')
    expect(text).not.toMatch(/09\/09\/2026/)
  })

  it('reads Attention with its reason and lifts Repair when the trace shows read failures', async () => {
    status = healthy({
      verdict: 'ATTENTION',
      reason: '3 read failures logged in the last 24 hours (9 in 7 days). Pages are going bad; back up now, then Repair.',
      corruption24h: 3,
      corruption7d: 9,
      firstCorruptionAt: '2026-09-03T02:10:00Z',
    })
    const c = await mount()
    expect(c.find('[data-testid="db-verdict"]').text()).toBe('Attention')
    expect(c.find('[data-testid="db-reason"]').text()).toContain('3 read failures')
    expect(c.find('[data-testid="db-repair-section"]').classes()).toContain('border-amber-500/70')
    expect(c.find('[data-testid="db-repair"]').classes().join(' ')).toContain('bg-amber-700')
  })

  it('backs up on demand and reports the new file and its passed check', async () => {
    const c = await mount()
    await c.find('[data-testid="db-backup-now"]').trigger('click')
    await until(() => statusText(c).startsWith('Backed up to'))
    expect(posts.map(p => p.url)).toEqual(['/api/system/database/backups'])
    expect(c.find('[data-testid="db-outcome"]').text())
      .toBe('Backed up to jclaw-20260909T140000Z.zip (59.1 MB). Checked: a copy of it kept a test write across a reopen.')
  })

  it('reports a backup that failed its check as a failure, and says a restore here still works', async () => {
    backupAnswer = {
      ...passedBackup,
      id: 'jclaw-20260909T140000Z.check-failed.zip',
      check: 'FAILED',
      checkDetail: 'a copy of it reopened at an older version, without the write made to it, on the first copy and again on a second',
    }
    const c = await mount()
    await c.find('[data-testid="db-backup-now"]').trigger('click')
    await until(() => statusText(c).startsWith('Backed up to'))
    const line = c.find('[data-testid="db-outcome"] span')
    expect(line.classes()).toContain('text-red-700')
    expect(line.text()).toBe('Backed up to jclaw-20260909T140000Z.check-failed.zip (59.1 MB), but it failed its check: a copy'
      + ' of it reopened at an older version, without the write made to it, on the first copy and again on a second.'
      + ' Restoring it here still works, because a restore rewrites the database first; opened directly with H2\'s tools,'
      + ' it drops new writes.')
  })

  it('says when a backup was written but its check could not run', async () => {
    backupAnswer = { ...passedBackup, check: 'NOT_RUN', checkDetail: 'the copy could not be unpacked: No space left on device' }
    const c = await mount()
    await c.find('[data-testid="db-backup-now"]').trigger('click')
    await until(() => statusText(c).startsWith('Backed up to'))
    expect(c.find('[data-testid="db-outcome"]').text())
      .toBe('Backed up to jclaw-20260909T140000Z.zip (59.1 MB). Not checked: the copy could not be unpacked: No space left on device.')
  })

  it('marks a listed backup that failed its check, and only that one', async () => {
    status = healthy({
      backups: [
        { id: 'jclaw-20260909T120000Z.check-failed.zip', bytes: 61_000_000, createdAt: '2026-09-09T12:00:00Z', check: 'FAILED' },
        { id: 'jclaw-20260908T120000Z.zip', bytes: 60_000_000, createdAt: '2026-09-08T12:00:00Z', check: null },
      ],
    })
    const c = await mount()
    expect(c.find('[data-testid="db-check-failed-jclaw-20260909T120000Z.check-failed.zip"]').text()).toBe('Check failed')
    expect(c.find('[data-testid="db-check-failed-jclaw-20260908T120000Z.zip"]').exists()).toBe(false)
    expect(c.find('[data-testid="db-restore-jclaw-20260909T120000Z.check-failed.zip"]').attributes('disabled'))
      .toBeUndefined()
  })

  it('confirms a restore by naming the backup, and a cancelled dialog issues no request', async () => {
    const c = await mount()
    await c.find('[data-testid="db-restore-jclaw-20260908T120000Z.zip"]').trigger('click')
    await until(() => dialogText().includes('jclaw-20260908T120000Z.zip'))
    const dialog = document.querySelector('[role="dialog"]')
    expect(dialog?.textContent).toContain('jclaw-20260908T120000Z.zip')
    expect(dialog?.textContent).toContain('Everything written since then is lost. The current file and graph are kept as '
      + 'jclaw.mv.db.pre-restore-<time> and memory-graph.pre-restore-<time> until the next successful backup.')
    dialogButton('Cancel')!.click()
    await settle()
    expect(posts).toEqual([])

    await c.find('[data-testid="db-restore-jclaw-20260908T120000Z.zip"]').trigger('click')
    await until(() => dialogButton('Restore') !== null)
    dialogButton('Restore')!.click()
    await until(() => posts.length > 0 && c.text().includes('Waiting for the backend to stop'))
    expect(posts).toEqual([{ url: '/api/system/database/restore?id=jclaw-20260908T120000Z.zip', body: {} }])
    expect(c.text()).toContain('Waiting for the backend to stop')
  })

  it.each([
    ['restore', 'db-restore-jclaw-20260908T120000Z.zip'],
    ['repair', 'db-repair'],
  ])('names the chats a %s cuts off', async (_op, button) => {
    liveChats = [{ id: 41, name: 'Trip plans', channel: 'web', runningSince: null }]
    const c = await mount()
    await c.find(`[data-testid="${button}"]`).trigger('click')
    await until(() => dialogText() !== '')

    expect(dialogText()).toContain(INTERRUPTION)
    // An open dialog outlives its test, and the next one would read it.
    dialogButton('Cancel')!.click()
    await until(() => dialogText() === '')
  })

  it('still offers a repair when JClaw cannot say which chats it cuts off', async () => {
    liveChats = null
    const c = await mount()
    await c.find('[data-testid="db-repair"]').trigger('click')
    await until(() => dialogButton('Repair') !== null)

    expect(dialogText()).toContain('then shows the per-table result.')
    expect(dialogText()).not.toContain('still writing a reply')
  })

  it('adds up what restores set aside beside the size of the data file, and says nothing when there is none', async () => {
    status = healthy({ traceFileBytes: 0, preRestoreBytes: 300 * 1024 * 1024 })
    expect((await mount()).text()).toContain('183.7 MB + pre-restore copies 300.0 MB')
    clearNuxtData()
    status = healthy()
    expect((await mount()).text()).not.toContain('pre-restore')
  })

  it('disables restore and repair with the reason when the install is not managed by jclaw.sh', async () => {
    status = healthy({ maintenanceAvailable: false, maintenanceUnavailableReason: 'jclaw.sh not found at /srv/jclaw/jclaw.sh — this installation is not managed by jclaw.sh.' })
    const c = await mount()
    expect(c.find('[data-testid="db-repair"]').attributes('disabled')).toBeDefined()
    expect(c.find('[data-testid="db-restore-jclaw-20260909T120000Z.zip"]').attributes('disabled')).toBeDefined()
    expect(c.text()).toContain('not managed by jclaw.sh')
  })

  it('shows the last repair per table and keeps cleanup dead with the reason until the backend allows it', async () => {
    status = healthy({
      repair: repairManifest,
      intermediateBytes: 326_000_000,
      cleanupAvailable: false,
      cleanupUnavailableReason: 'The database is not healthy: 2 read failures logged in the last 24 hours.',
    })
    const c = await mount()
    const result = c.find('[data-testid="db-repair-result"]')
    expect(result.text()).toContain('60 tables, 174802 rows restored')
    expect(result.text()).toContain('PUBLIC.PROMPT')
    expect(result.text()).toContain('2 files, 310.9 MB')
    expect(c.find('[data-testid="db-clean"]').attributes('disabled')).toBeDefined()
    expect(c.find('[data-testid="db-clean-reason"]').text()).toContain('not healthy')

    status = healthy({ repair: repairManifest, intermediateBytes: 326_000_000, cleanupAvailable: true, cleanupUnavailableReason: null })
    clearNuxtData()
    const c2 = await mount()
    expect(c2.find('[data-testid="db-clean"]').attributes('disabled')).toBeUndefined()
    await c2.find('[data-testid="db-clean"]').trigger('click')
    await until(() => dialogText().includes('2 files'))
    expect(document.querySelector('[role="dialog"]')?.textContent).toContain('2 files')
    dialogButton('Delete')!.click()
    await until(() => c2.text().includes('Removed 2 files; 310.9 MB reclaimed'))
    expect(posts.map(p => p.url)).toEqual(['/api/system/database/repair/clean'])
    expect(c2.text()).toContain('Removed 2 files; 310.9 MB reclaimed')
  })

  it('says how many rows of a short table the repair refused', async () => {
    status = healthy({
      repair: {
        ...repairManifest,
        ok: false,
        tables: [
          { name: 'PUBLIC.PROMPT', expected: 20, staged: 20, restored: 20 },
          { name: 'PUBLIC.MESSAGE', expected: 2443, staged: 2441, restored: 2439 },
        ],
      },
    })
    const c = await mount()
    const rows = c.findAll('[data-testid="db-repair-result"] tbody tr')
    expect(rows.map(r => r.findAll('td').map(d => d.text()))).toEqual([
      ['PUBLIC.PROMPT', '20', '20'],
      ['PUBLIC.MESSAGE', '2439 (2 refused)', '2443'],
    ])
  })

  it('saves retention as an ordinary config write', async () => {
    const c = await mount()
    const keep = c.findAll('button').find(b => b.text() === 'keep 7')!
    await keep.trigger('click')
    const input = c.find('input[aria-label="Backups to keep"]')
    await input.setValue('14')
    await input.trigger('keydown.enter')
    await until(() => posts.length > 0)
    expect(posts).toEqual([{ url: '/api/config', body: { key: 'db.backup.retention', value: '14' } }])
  })
})

describe('Settings → Database — the backup schedule', () => {
  it('shows the stored time in a picker and says what it means', async () => {
    status = healthy({ schedule: '03:30', scheduledBackupAt: '2026-09-09T03:30:00Z' })
    const c = await mount()

    expect((c.find('#db-schedule-time').element as HTMLInputElement).value).toBe('03:30')
    const state = c.find('[data-testid="db-schedule-state"]').text()
    expect(state).toContain('every day at 03:30')
    expect(state).toContain('Last scheduled backup')
  })

  it('reads as off with no row set, and offers no way to turn off what is already off', async () => {
    const c = await mount()
    expect(c.find('[data-testid="db-schedule-state"]').text()).toContain('No automatic backup')
    expect(c.find('[data-testid="db-schedule-off"]').exists()).toBe(false)
    // Nothing to save until the operator picks a time.
    expect(c.find('[data-testid="db-schedule-save"]').attributes('disabled')).toBeDefined()
  })

  it('saves a chosen time as a config write, and turning it off deletes the row', async () => {
    status = healthy({ schedule: '03:30' })
    const c = await mount()

    await c.find('#db-schedule-time').setValue('04:15')
    await c.find('[data-testid="db-schedule-save"]').trigger('click')
    await until(() => posts.length > 0)
    expect(posts).toEqual([{ url: '/api/config', body: { key: 'db.backup.schedule', value: '04:15' } }])

    posts = []
    await c.find('[data-testid="db-schedule-off"]').trigger('click')
    await until(() => posts.length > 0)
    expect(posts).toEqual([{ url: 'DELETE /api/config/db.backup.schedule', body: null }])
  })

  it('keeps the stored time in the picker when turning the schedule off fails (JCLAW-1221)', async () => {
    status = healthy({ schedule: '03:30' })
    const off = registerEndpoint('/api/config/db.backup.schedule', {
      method: 'DELETE',
      handler: (event) => {
        setResponseStatus(event, 502)
        return '<html><body>Bad Gateway</body></html>'
      },
    })
    try {
      const c = await mount()

      await c.find('[data-testid="db-schedule-off"]').trigger('click')
      await until(() => c.text().includes('/api/config/db.backup.schedule'))

      expect(c.text()).toContain('/api/config/db.backup.schedule')
      expect((c.find('#db-schedule-time').element as HTMLInputElement).value).toBe('03:30')
    }
    finally {
      off()
    }
  })

  it('surfaces a failed scheduled backup', async () => {
    status = healthy({ schedule: '03:30', scheduledBackupError: 'No space left on device' })
    const c = await mount()
    expect(c.text()).toContain('Last scheduled backup failed: No space left on device')
  })
})

describe('Settings → Database — restore from a file', () => {
  it('offers a button, keeping the file input itself out of sight and out of the tab order', async () => {
    const c = await mount()

    const button = c.find('[data-testid="db-restore-upload"]')
    expect(button.element.tagName).toBe('BUTTON')
    expect(button.text()).toContain('Restore from a file')

    const input = c.find('#db-restore-upload')
    expect(input.attributes('class')).toContain('sr-only')
    expect(input.attributes('tabindex')).toBe('-1')
  })

  it('disables the button with the reason when the install is not managed by jclaw.sh', async () => {
    status = healthy({ maintenanceAvailable: false, maintenanceUnavailableReason: 'Not started through jclaw.sh.' })
    const c = await mount()
    const button = c.find('[data-testid="db-restore-upload"]')
    expect(button.attributes('disabled')).toBeDefined()
    expect(button.attributes('title')).toBe('Not started through jclaw.sh.')
  })
})

describe('Settings → Database — the last operation is transient', () => {
  const recent = () => new Date(Date.now() - 60_000).toISOString()

  it('shows a just-finished repair under Repair, not in the health strip', async () => {
    status = healthy({ lastOperation: { op: 'repair', phase: 'done', message: 'Repair complete', startedAt: recent(), backup: '' } })
    const c = await mount()

    const banner = c.find('[data-testid="db-last-op"]')
    expect(banner.exists()).toBe(true)
    expect(banner.text()).toBe('Repair: Repair complete')
    // It belongs to the Repair section; the health strip reports the database itself.
    expect(c.find('[data-testid="db-repair-section"]').text()).toContain('Repair: Repair complete')
    expect(c.find('[data-testid="db-health"]').text()).not.toContain('Repair complete')
  })

  it('drops a repair that finished long ago rather than reporting it for ever', async () => {
    status = healthy({
      lastOperation: { op: 'repair', phase: 'done', message: 'Repair complete', startedAt: '2026-09-08T16:52:12Z', backup: '' },
    })
    const c = await mount()
    expect(c.find('[data-testid="db-last-op"]').exists()).toBe(false)
    expect(c.text()).not.toContain('Repair: Repair complete')
  })

  it('keeps an in-flight operation on screen however long it has been running', async () => {
    status = healthy({
      lastOperation: { op: 'restore', phase: 'running', message: 'Stopping the instance', startedAt: '2026-09-08T16:52:12Z', backup: 'x.zip' },
    })
    const c = await mount()
    expect(c.find('[data-testid="db-last-op"]').text()).toBe('Restore: Stopping the instance')
  })

  it('names an operation it does not recognise as Maintenance, and falls back to its phase', async () => {
    status = healthy({ lastOperation: { op: 'vacuum', phase: 'done', message: null, startedAt: recent(), backup: '' } })
    const c = await mount()
    expect(c.find('[data-testid="db-last-op"]').text()).toBe('Maintenance: done')
  })

  it('files a restore outcome under Backups, where the action lives', async () => {
    status = healthy({ lastOperation: { op: 'restore', phase: 'done', message: 'Restore complete', startedAt: recent(), backup: 'x.zip' } })
    const c = await mount()
    expect(c.find('[data-testid="db-repair-section"]').text()).not.toContain('Restore complete')
    expect(c.find('[data-testid="db-last-op"]').text()).toBe('Restore: Restore complete')
  })
})

describe('Settings → Database — the credentials\' old copies (JCLAW-1455)', () => {
  const unencryptedIds = ['jclaw-20260908T120000Z.zip', 'jclaw-0.19.40-20261015T000000Z.mv.db']
  for (const id of unencryptedIds) {
    registerEndpoint(`/api/system/database/backups/${id}`, {
      method: 'DELETE',
      handler: () => {
        posts.push({ url: `DELETE ${id}`, body: null })
        return { status: 'ok' }
      },
    })
  }

  function withOldCopies(due: 'PLAINTEXT' | 'PREVIOUS_SECRET' | null) {
    const base = healthy()
    return healthy({
      credentials: { due, encryptedAt: '2026-10-16T01:00:00Z', compactedAt: null },
      backups: [
        { ...(base.backups as Array<Record<string, unknown>>)[0], unencrypted: false },
        { ...(base.backups as Array<Record<string, unknown>>)[1], unencrypted: true },
      ],
      upgradeCopies: [{ id: 'jclaw-0.19.40-20261015T000000Z.mv.db', bytes: 190_000_000, createdAt: '2026-10-15T00:00:00Z', unencrypted: true }],
    })
  }

  it('says the old plaintext is still in the file and hands the compaction off to jclaw.sh once confirmed', async () => {
    status = withOldCopies('PLAINTEXT')
    const c = await mount()
    expect(c.find('[data-testid="db-compaction-reason"]').text()).toContain('still holds the plaintext')

    liveChats = [{ id: 41, name: 'Trip plans', channel: 'web', runningSince: null }]
    await c.find('[data-testid="db-compact"]').trigger('click')
    await until(() => dialogText().includes('row for row'))
    expect(document.querySelector('[role="dialog"]')?.textContent).toContain('row for row')
    expect(dialogText()).toContain(INTERRUPTION)
    dialogButton('Compact')!.click()
    await until(() => posts.length > 0 && c.text().includes('Waiting for the backend to stop'))
    expect(posts).toEqual([{ url: '/api/system/database/compact', body: {} }])
    expect(c.text()).toContain('Waiting for the backend to stop')
  })

  it('names the previous secret\'s copies after a rotation, and shows nothing once the file is clean', async () => {
    status = withOldCopies('PREVIOUS_SECRET')
    const c = await mount()
    expect(c.find('[data-testid="db-compaction-reason"]').text()).toContain('previous secret')

    status = healthy({ credentials: { due: null, encryptedAt: '2026-10-16T01:00:00Z', compactedAt: '2026-10-16T02:00:00Z' } })
    clearNuxtData()
    const clean = await mount()
    expect(clean.find('[data-testid="db-compaction"]').exists()).toBe(false)
    expect(clean.find('[data-testid="db-unencrypted"]').exists()).toBe(false)
  })

  it('marks each backup that holds plaintext and deletes them, the upgrade\'s copy included, once confirmed', async () => {
    status = withOldCopies(null)
    const c = await mount()
    expect(c.find('[data-testid="db-unencrypted-jclaw-20260908T120000Z.zip"]').text()).toBe('Unencrypted')
    expect(c.find('[data-testid="db-unencrypted-jclaw-20260909T120000Z.zip"]').exists()).toBe(false)
    expect(c.find('[data-testid="db-unencrypted"]').text()).toContain('2 backups hold')
    expect(c.find('[data-testid="db-unencrypted"]').text()).toContain('the upgrade kept')

    await c.find('[data-testid="db-delete-unencrypted"]').trigger('click')
    await until(() => dialogText().includes('jclaw-0.19.40-20261015T000000Z.mv.db'))
    expect(document.querySelector('[role="dialog"]')?.textContent).toContain('jclaw-0.19.40-20261015T000000Z.mv.db')
    dialogButton('Delete')!.click()
    await until(() => c.text().includes('Deleted 2 unencrypted backups.'))
    expect(posts.map(p => p.url)).toEqual(unencryptedIds.map(id => `DELETE ${id}`))
    expect(c.text()).toContain('Deleted 2 unencrypted backups.')
  })

  it('files a finished compaction under its own note, which stays while the outcome is recent', async () => {
    status = healthy({
      credentials: { due: null, encryptedAt: '2026-10-16T01:00:00Z', compactedAt: '2026-10-16T02:00:00Z' },
      lastOperation: { op: 'compact', phase: 'done', message: 'Compaction complete', startedAt: new Date(Date.now() - 60_000).toISOString(), backup: '' },
    })
    const c = await mount()
    expect(c.find('[data-testid="db-compaction"]').text()).toBe('Compact: Compaction complete')
    expect(c.find('[data-testid="db-repair-section"]').text()).not.toContain('Compaction complete')
  })
})

describe('Settings → Database — what a compaction would free (JF-495)', () => {
  const rule = { compactionFlagAtPercent: 50, compactionFlagAtMb: 100 }
  const bloated = { ...rule, dataFileBytes: 1_746_000_000, reclaimableBytes: 1_379_340_000 }

  it('shows the estimate in the strip and flags nothing while it is under the rule', async () => {
    status = healthy({ ...rule, reclaimableBytes: 144_032_445, compactionFlagged: false })
    const c = await mount()
    expect(c.find('[data-testid="db-reclaimable"] dt').text()).toBe('Compaction would free')
    expect(c.find('[data-testid="db-reclaimable"] dd').text()).toBe('about 137.4 MB')
    expect(c.find('[data-testid="db-compaction"]').exists()).toBe(false)
    const flagRow = c.find('[data-testid="db-compaction-flag"]')
    expect(flagRow.find('button').text()).toBe('flag at 50% of the file and 100 MB')
    expect(flagRow.find('span:last-child').text())
      .toBe('JClaw never compacts on its own: a compaction restarts it, so you choose when.')
  })

  it('leaves the figure out when the database reports none', async () => {
    status = healthy({ ...rule, reclaimableBytes: null, compactionFlagged: false })
    const c = await mount()
    expect(c.find('[data-testid="db-reclaimable"]').exists()).toBe(false)
  })

  it('flags the space once the backend says it passed the rule, and hands the compaction off once confirmed', async () => {
    status = healthy({ ...bloated, compactionFlagged: true })
    const c = await mount()
    const panel = c.find('[data-testid="db-compaction"]')
    expect(panel.classes()).toContain('border-amber-500/70')
    expect(panel.text()).toContain('Space to reclaim')
    expect(c.find('[data-testid="db-compaction-reason"]').text())
      .toBe('Compaction would free about 1.3 GB of the 1.6 GB file (79%).')

    await c.find('[data-testid="db-compact"]').trigger('click')
    await until(() => dialogText().includes('Rewrites the data file with only its live data, freeing about 1.3 GB.'))
    expect(document.querySelector('[role="dialog"]')?.textContent)
      .toContain('Rewrites the data file with only its live data, freeing about 1.3 GB.')
    dialogButton('Compact')!.click()
    await until(() => posts.length > 0)
    expect(posts).toEqual([{ url: '/api/system/database/compact', body: {} }])
  })

  it('shows no panel for the same estimate while the backend has not flagged it', async () => {
    status = healthy({ ...bloated, compactionFlagAtMb: 2000, compactionFlagged: false })
    const c = await mount()
    expect(c.find('[data-testid="db-compaction"]').exists()).toBe(false)
    expect(c.find('[data-testid="db-reclaimable"] dt').text()).toBe('Compaction would free')
    expect(c.find('[data-testid="db-reclaimable"] dd').text()).toBe('about 1.3 GB')
  })

  it('gives both reasons when old credential copies are due as well', async () => {
    status = healthy({
      ...bloated,
      compactionFlagged: true,
      credentials: { due: 'PLAINTEXT', encryptedAt: '2026-10-16T01:00:00Z', compactedAt: null },
    })
    const c = await mount()
    expect(c.find('[data-testid="db-compaction"]').text()).toContain('Old credential copies')
    const reason = c.find('[data-testid="db-compaction-reason"]').text()
    expect(reason).toContain('still holds the plaintext')
    expect(reason).toContain('Compaction would free about 1.3 GB of the 1.6 GB file (79%).')

    await c.find('[data-testid="db-compact"]').trigger('click')
    await until(() => dialogText().includes('Rewrites the data file'))
    expect(document.querySelector('[role="dialog"]')?.textContent).toContain(
      'Rewrites the data file with only its live data, freeing about 1.3 GB and removing the old copies of the stored credentials.')
  })

  it('saves a changed share and floor as ordinary config writes', async () => {
    status = healthy({ ...rule, reclaimableBytes: 144_032_445, compactionFlagged: false })
    const c = await mount()
    await c.findAll('button').find(b => b.text() === 'flag at 50% of the file and 100 MB')!.trigger('click')
    const percent = c.find('input[aria-label="Share of the file a compaction must free to flag it, in percent"]')
    const mb = c.find('input[aria-label="Least a compaction must free to flag it, in MB"]')
    expect((percent.element as HTMLInputElement).value).toBe('50')
    expect((mb.element as HTMLInputElement).value).toBe('100')
    await percent.setValue('40')
    await mb.setValue('250')
    await mb.trigger('keydown.enter')
    await until(() => posts.length >= 2)
    expect(posts).toEqual([
      { url: '/api/config', body: { key: 'db.compaction.flagAtPercent', value: '40' } },
      { url: '/api/config', body: { key: 'db.compaction.flagAtMb', value: '250' } },
    ])
  })

  it('writes only the value that changed', async () => {
    status = healthy({ ...rule, reclaimableBytes: 144_032_445, compactionFlagged: false })
    const c = await mount()
    await c.findAll('button').find(b => b.text() === 'flag at 50% of the file and 100 MB')!.trigger('click')
    const mb = c.find('input[aria-label="Least a compaction must free to flag it, in MB"]')
    await mb.setValue('0')
    await mb.trigger('keydown.enter')
    await until(() => posts.length > 0)
    expect(posts).toEqual([{ url: '/api/config', body: { key: 'db.compaction.flagAtMb', value: '0' } }])
  })

  it('reads a share of 0 as never flagging, and a floor of 0 as the share alone', async () => {
    status = healthy({ ...bloated, compactionFlagAtPercent: 0, compactionFlagged: false })
    const never = await mount()
    expect(never.findAll('button').some(b => b.text() === 'never flag')).toBe(true)

    status = healthy({ ...bloated, compactionFlagAtMb: 0, compactionFlagged: true })
    clearNuxtData()
    const shareAlone = await mount()
    expect(shareAlone.findAll('button').some(b => b.text() === 'flag at 50% of the file')).toBe(true)
  })
})

describe('Settings → Database — waiting for JClaw to come back', () => {
  afterEach(() => {
    vi.useRealTimers()
    unreachable.clear()
  })

  it.each([[true, 1500], [false, 900]])('with mayRebuild %s, gives up after %i s', async (answered, budget) => {
    mayRebuild = answered
    const c = await mount()
    vi.useFakeTimers({ toFake: ['setInterval', 'clearInterval'] })
    await c.find('[data-testid="db-repair"]').trigger('click')
    await until(() => dialogButton('Repair') !== null)
    unreachable.add('/api/status')
    dialogButton('Repair')!.click()
    await until(() => c.text().includes('Waiting for the backend to stop'))

    await vi.advanceTimersByTimeAsync(1000)
    await vi.advanceTimersByTimeAsync((budget - 1) * 1000)
    await settle()
    expect(c.text()).toContain(`Waiting for the backend to come back… (${budget - 1}s)`)
    await vi.advanceTimersByTimeAsync(1000)
    await settle()
    expect(c.text()).toContain(`The backend did not come back within ${budget}s. Check logs/database.log and logs/restart.log.`)
    c.unmount()
  // Up to 1,500 polls and redraws: 0.2 s on an idle machine, past the default 5 s on one busy with builds.
  }, 20_000)
})

/** A failed save must say whether the server refused the value or was never reached (JCLAW-1219). */
describe('Settings → Database — a config save that fails', () => {
  /** The /api/config POST handler the rest of this file relies on, put back after an override. */
  function restoreConfigEndpoint() {
    registerEndpoint('/api/config', {
      method: 'POST',
      handler: async (event) => {
        posts.push({ url: '/api/config', body: await readBody(event).catch(() => null) })
        return { status: 'ok', mayRebuild: false }
      },
    })
  }

  afterEach(() => {
    unreachable.clear()
    restoreConfigEndpoint()
  })

  async function saveRetention(c: Awaited<ReturnType<typeof mount>>) {
    await c.findAll('button').find(b => b.text() === 'keep 7')!.trigger('click')
    const input = c.find('input[aria-label="Backups to keep"]')
    await input.setValue('14')
    await input.trigger('keydown.enter')
  }

  const failed = (c: Awaited<ReturnType<typeof mount>>) => c.find('[data-testid="db-outcome"] .text-red-700').exists()

  const failureText = (c: Awaited<ReturnType<typeof mount>>) =>
    c.find('[data-testid="db-outcome"] .text-red-700').text()

  it('names the request when the save gets no response at all', async () => {
    unreachable.add('/api/config')
    const c = await mount()
    await saveRetention(c)
    await until(() => failed(c))

    const shown = failureText(c)
    expect(shown).toContain('/api/config')
    expect(shown).toContain('<no response>')
    expect(shown).not.toBe('Save failed')
  })

  it('names the request when a proxy answers with a page instead of the error envelope', async () => {
    registerEndpoint('/api/config', {
      method: 'POST',
      handler: (event) => {
        setResponseStatus(event, 502)
        return '<html><body>Bad Gateway</body></html>'
      },
    })
    const c = await mount()
    await saveRetention(c)
    await until(() => failed(c))

    const shown = failureText(c)
    expect(shown).toContain('/api/config')
    expect(shown).toContain('502')
    expect(shown).not.toBe('Save failed')
  })

  it('still shows the server\'s own message when it refuses the value', async () => {
    registerEndpoint('/api/config', {
      method: 'POST',
      handler: (event) => {
        setResponseStatus(event, 403)
        return { type: 'error', code: 'forbidden', message: 'Retention must be between 1 and 365.' }
      },
    })
    const c = await mount()
    await saveRetention(c)
    await until(() => failed(c))

    expect(failureText(c)).toBe('Retention must be between 1 and 365.')
  })
})
