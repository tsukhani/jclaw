import { describe, it, expect, beforeEach, afterEach, vi } from 'vitest'
import { mountSuspended, registerEndpoint } from '@nuxt/test-utils/runtime'
import { flushPromises } from '@vue/test-utils'
import { compileStyle, parse } from '@vue/compiler-sfc'
import { defineComponent, h } from 'vue'
import { clearNuxtData } from '#app'
import SettingsUpgradePanel from '~/components/settings/SettingsUpgradePanel.vue'
import ConfirmDialog from '~/components/ConfirmDialog.vue'
import { frontendSource, globalStylesheets, markers, PREFLIGHT } from './list-markers'

/**
 * Settings → Upgrade panel. What's covered is the gate: the button only exists
 * when there is something to install, the confirmation states what is
 * preserved and what is interrupted, and a cancelled dialog issues no POST.
 *
 * The progress poll is not driven here — it's a wall-clock interval against a
 * backend that genuinely goes away mid-upgrade, which a mocked-timer test would
 * assert about itself rather than about the upgrade.
 */

const Harness = defineComponent({
  setup() {
    return () => h('div', [h(SettingsUpgradePanel), h(ConfirmDialog)])
  },
})

let preflight: Record<string, unknown>
let status: Record<string, unknown> | null
let upgradePosts = 0
let preflightQueries: Record<string, unknown>[] = []
let statusEndpointUp = true

registerEndpoint('/api/status', () => {
  if (!statusEndpointUp) throw new Error('backend down')
  return { status: 'ok', productName: 'Name From Backend' }
})
registerEndpoint('/api/system/upgrade', {
  method: 'GET',
  handler: (event) => {
    const url = new URL(String(event.node?.req?.url ?? event.path ?? ''), 'http://localhost')
    preflightQueries.push(Object.fromEntries(url.searchParams))
    return preflight
  },
})
registerEndpoint('/api/system/upgrade', {
  method: 'POST',
  handler: () => {
    upgradePosts += 1
    return { status: 'ok', currentVersion: '0.17.49', targetVersion: '0.17.50', installKind: 'bundle' }
  },
})
registerEndpoint('/api/system/upgrade/status', {
  method: 'GET',
  handler: () => status,
})

function available(over: Record<string, unknown> = {}) {
  return {
    available: true,
    unavailableReason: null,
    currentVersion: '0.17.49',
    latestVersion: '0.17.50',
    upgradeAvailable: true,
    installKind: 'bundle',
    runningTasks: 0,
    activeSubagentRuns: 0,
    // Default to a packaged install: that is the shape every pre-existing case here
    // assumes, and the checkout case is asserted explicitly below.
    commit: null,
    releaseNotes: null,
    ...over,
  }
}

/** The button carrying `label` inside the confirm dialog, or null. Scoped to
 *  [role=dialog] because the panel's own trigger is labelled 'Upgrade…' too. */
function dialogButton(label: string): HTMLButtonElement | null {
  const buttons = [...document.querySelectorAll('[role="dialog"] button')]
  return (buttons.find(b => (b.textContent ?? '').trim() === label) ?? null) as HTMLButtonElement | null
}

function panelButton(c: { findAll: (s: string) => { text: () => string, trigger: (e: string) => Promise<void> }[] }, match: RegExp) {
  return c.findAll('button').find(b => match.test(b.text()))
}

beforeEach(() => {
  clearNuxtData()
  upgradePosts = 0
  preflightQueries = []
  preflight = available()
  status = null
  statusEndpointUp = true
  document.body.innerHTML = ''
})

describe('SettingsUpgradePanel — availability', () => {
  it('renders the name the status endpoint supplies beside the installed version', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.find('[data-testid="upgrade-current"]').text()).toBe('Name From Backend 0.17.49')
  })

  it('holds no name of its own while the status endpoint cannot answer', async () => {
    statusEndpointUp = false
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.find('[data-testid="upgrade-current"]').text()).toBe('0.17.49')
  })

  it('explains why a source checkout cannot upgrade, and offers no button', async () => {
    preflight = available({
      available: false,
      unavailableReason: 'This is a source checkout — update it with \'git pull\'.',
    })
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.text()).toContain('0.17.50 is available')
    expect(c.text()).toContain('git pull')
    // Neither control may render: the POST would refuse, and "Check again"
    // would spend a GitHub call for an install that can never act on it.
    expect(c.findAll('button')).toHaveLength(0)
  })

  it('states only that a current source checkout is up to date', async () => {
    // The instruction is about closing a gap. With no gap it is noise the
    // operator has to read past to learn the one thing the panel is for.
    preflight = available({
      available: false,
      unavailableReason: 'This is a source checkout — update it with \'git pull\'.',
      latestVersion: '0.17.49',
      upgradeAvailable: false,
    })
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.text()).toContain('up to date')
    expect(c.text()).not.toContain('git pull')
    expect(c.findAll('button')).toHaveLength(0)
  })

  it('offers a container no button and shows the command that upgrades it', async () => {
    const reason = 'This instance runs in a container — upgrade it by running install-docker.sh again on the host, '
      + 'in the folder that holds docker-compose.yml: curl -fsSL '
      + 'https://github.com/tsukhani/jclaw/releases/latest/download/install-docker.sh | sh'
    preflight = available({ available: false, unavailableReason: reason })
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.find('[data-testid="upgrade-summary"]').text())
      .toBe(`Version 0.17.49 — 0.17.50 is available. ${reason}`)
    expect(c.findAll('button')).toHaveLength(0)
  })

  it('offers only a re-check when already on the newest release', async () => {
    preflight = available({ latestVersion: '0.17.49', upgradeAvailable: false })
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.text()).toContain('up to date')
    expect(panelButton(c, /Check again/)).toBeTruthy()
    expect(panelButton(c, /Upgrade to/)).toBeFalsy()
  })

  it('Check again bypasses the cached release check and shows the new answer', async () => {
    preflight = available({ latestVersion: '0.17.49', upgradeAvailable: false })
    const c = await mountSuspended(Harness)
    await flushPromises()
    expect(preflightQueries.every(q => q.refresh === undefined)).toBe(true)

    preflight = available()
    await panelButton(c, /Check again/)!.trigger('click')
    await flushPromises()

    expect(preflightQueries.at(-1)).toEqual({ refresh: 'true' })
    expect(panelButton(c, /Upgrade to 0\.17\.50/)).toBeTruthy()
  })

  it('names the target version on the button when one is available', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.text()).toContain('0.17.50 is available')
    expect(panelButton(c, /Upgrade to 0\.17\.50/)).toBeTruthy()
  })

  it('reports the current version without claiming an update when GitHub is unreachable', async () => {
    // latestVersion is null whenever the release check fails. The panel must
    // not silently read that as "up to date" — an operator would stop looking.
    preflight = available({ latestVersion: null, upgradeAvailable: false })
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.text()).toContain('could not reach GitHub')
    expect(c.text()).not.toContain('up to date')
  })
})

describe('SettingsUpgradePanel — confirmation', () => {
  it('states what is preserved and what the restart interrupts', async () => {
    preflight = available({ runningTasks: 2, activeSubagentRuns: 1 })
    const c = await mountSuspended(Harness)
    await flushPromises()

    await panelButton(c, /Upgrade to/)!.trigger('click')
    await flushPromises()

    const dialog = document.body.textContent ?? ''
    // The operator is confirming against these specifics, so they belong in the
    // dialog rather than merely on the endpoint.
    expect(dialog).toContain('2 task runs')
    expect(dialog).toContain('1 subagent run')
    expect(dialog).toContain('preserved')
    expect(dialog).toContain('backed up')
    expect(dialog).toContain('rolled back automatically')
    expect(dialog).toContain('A chat still writing a reply at that point is told to send its message again.')
    expect(upgradePosts).toBe(0)
    // The dialog confirms against a release check made just now, not the cached one.
    expect(preflightQueries.at(-1)).toEqual({ refresh: 'true' })
  })

  it('says the instance keeps running during the download', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    await panelButton(c, /Upgrade to/)!.trigger('click')
    await flushPromises()

    // The whole reason the download precedes the stop. If the copy ever loses
    // this, operators will assume the instance is down for the entire upgrade.
    expect(document.body.textContent ?? '').toContain('keeps running')
  })

  it('issues no POST when the dialog is cancelled', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    await panelButton(c, /Upgrade to/)!.trigger('click')
    await flushPromises()
    dialogButton('Cancel')?.click()
    await flushPromises()

    expect(upgradePosts).toBe(0)
  })

  it('POSTs once and latches the button when confirmed', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    await panelButton(c, /Upgrade to/)!.trigger('click')
    await flushPromises()
    dialogButton('Upgrade')?.click()
    await flushPromises()

    expect(upgradePosts).toBe(1)
    // A second POST would spawn a second helper against a tree the first is
    // already swapping.
    await vi.waitFor(() => expect(panelButton(c, /Upgrading…/)).toBeTruthy())

    c.unmount()
  })
})

describe('SettingsUpgradePanel — outcome of a previous upgrade', () => {
  it('reports the upgrade that installed the running version', async () => {
    // logs/upgrade-status.json is carried across the tree swap, so the instance
    // that comes back serves the file its own upgrade wrote on the way there.
    status = {
      phase: 'done',
      pct: 100,
      message: 'Upgraded to 0.17.49.',
      fromVersion: '0.17.48',
      toVersion: '0.17.49',
      startedAt: '2026-08-08T10:00:00Z',
    }
    preflight = available({ latestVersion: '0.17.49', upgradeAvailable: false })
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.text()).toContain('Upgraded 0.17.48 → 0.17.49')
  })

  it('reports a rollback prominently rather than as a silent no-op', async () => {
    status = {
      phase: 'rolled-back',
      pct: 0,
      message: 'Upgrade to 0.17.50 failed; rolled back to 0.17.49.',
      fromVersion: '0.17.49',
      toVersion: '0.17.50',
      startedAt: '2026-08-08T10:00:00Z',
    }
    const c = await mountSuspended(Harness)
    await flushPromises()

    // Without this the operator sees an unchanged version number and no reason,
    // which reads as "the button did nothing".
    expect(c.text()).toContain('rolled back')
    expect(c.text()).toContain('logs/upgrade.log')
  })
})

describe('SettingsUpgradePanel — running commit', () => {
  it('names the commit when running from a checkout', async () => {
    preflight = available({ commit: '32601246' })
    const c = await mountSuspended(Harness)
    await flushPromises()
    // A checkout reports the same version across many commits, so the version
    // line alone cannot tell the operator which build is serving.
    expect(c.text()).toContain('Commit 32601246')
  })

  it('marks a modified working tree', async () => {
    preflight = available({ commit: '32601246-dirty' })
    const c = await mountSuspended(Harness)
    await flushPromises()
    expect(c.text()).toContain('32601246-dirty')
  })

  it('says nothing about commits on a packaged install', async () => {
    preflight = available()
    const c = await mountSuspended(Harness)
    await flushPromises()
    // A dist install has no repository, so an empty or placeholder row would be noise.
    expect(c.text()).not.toContain('Commit')
  })
})

describe('SettingsUpgradePanel — release notes', () => {
  const NOTES = '### Fixes\n\n- **A fix.** It now works\n  across a wrapped line.'

  it('shows the installed release\'s notes once it is up to date', async () => {
    preflight = available({ currentVersion: '0.17.50', upgradeAvailable: false, releaseNotes: NOTES })
    const c = await mountSuspended(Harness)
    await flushPromises()

    const notes = c.find('[data-testid="release-notes"]')
    expect(notes.find('summary').text()).toBe('What\'s new in 0.17.50')
    expect(notes.find('h3').text()).toBe('Fixes')
    expect(notes.find('li strong').text()).toBe('A fix.')
    // A hard-wrapped line in the notes is one sentence, not two.
    expect(notes.find('li').html()).not.toContain('<br>')
  })

  it('names the release on offer when an upgrade is available', async () => {
    preflight = available({ releaseNotes: NOTES })
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.find('[data-testid="release-notes"] summary').text()).toBe('What\'s new in 0.17.50')
  })

  it('shows no notes when the running version is ahead of the newest release', async () => {
    // A checkout ahead of the last published release would read an older
    // release's notes as its own.
    preflight = available({
      currentVersion: '0.17.51', latestVersion: '0.17.50', upgradeAvailable: false, releaseNotes: NOTES,
    })
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.find('[data-testid="release-notes"]').exists()).toBe(false)
  })

  it('shows no notes section when the release has none', async () => {
    const c = await mountSuspended(Harness)
    await flushPromises()

    expect(c.find('[data-testid="release-notes"]').exists()).toBe(false)
  })

  it('sanitizes the notes before rendering them', async () => {
    preflight = available({
      releaseNotes: '- ok\n\n<img src="x" onerror="alert(1)"><script>alert(2)</script>',
    })
    const c = await mountSuspended(Harness)
    await flushPromises()

    const html = c.find('[data-testid="release-notes"]').html()
    expect(html).toContain('<li>ok</li>')
    expect(html).not.toContain('onerror')
    expect(html).not.toContain('<script')
  })
})

describe('SettingsUpgradePanel — release note list markers', () => {
  const LISTS = [
    '### Numbered',
    '',
    ...Array.from({ length: 10 }, (_, i) => `${i + 1}. step ${i + 1}`),
    '',
    '### Nested',
    '',
    '- disc level',
    '  - circle level',
    '    - square level',
    '',
    '1. numbered level',
    '   - circle under number',
    '     - square under number',
    '',
    '### Tight tasks',
    '',
    '- [ ] tight open',
    '- [x] tight done',
    '- plain beside a task',
    '',
    '### Loose tasks',
    '',
    '- [ ] loose open',
    '',
    '- [x] loose done',
  ].join('\n')

  const added: Element[] = []

  afterEach(() => {
    for (const element of added.splice(0)) element.remove()
  })

  /** The panel's scoped <style>, compiled as the build compiles it, for the scope id `scoped` carries. */
  function panelStylesheets(scoped: Element): string[] {
    const id = [...scoped.attributes].map(attribute => attribute.name).find(name => name.startsWith('data-v-'))!
    const { descriptor } = parse(frontendSource('components/settings/SettingsUpgradePanel.vue'))
    return descriptor.styles.map(style => compileStyle({
      id, source: style.content, filename: 'SettingsUpgradePanel.vue', scoped: style.scoped,
    }).code)
  }

  /** The rendered notes, in the document under the app's stylesheets and the panel's own. */
  async function renderedNotes(): Promise<Element> {
    preflight = available({ releaseNotes: LISTS })
    const c = await mountSuspended(Harness)
    await flushPromises()
    const notes = c.find('.release-notes').element
    for (const css of [PREFLIGHT, ...globalStylesheets(), ...panelStylesheets(notes)]) {
      const style = document.createElement('style')
      style.textContent = css
      document.head.append(style)
      added.push(style)
    }
    // jsdom computes a style only for an element in the document.
    document.body.append(notes)
    added.push(notes)
    return notes
  }

  it('numbers a numbered list, a two-digit step included', async () => {
    const notes = await renderedNotes()

    expect(markers(notes, ['step 1', 'step 9', 'step 10'])).toEqual({
      'step 1': 'decimal', 'step 9': 'decimal', 'step 10': 'decimal',
    })
  })

  it('steps nested bullets through disc, circle and square, a numbered list counting as a level', async () => {
    const notes = await renderedNotes()

    expect(markers(notes, [
      'disc level', 'circle level', 'square level', 'numbered level', 'circle under number', 'square under number',
    ])).toEqual({
      'disc level': 'disc',
      'circle level': 'circle',
      'square level': 'square',
      'numbered level': 'decimal',
      'circle under number': 'circle',
      'square under number': 'square',
    })
  })

  it('shows no bullet beside a task item, tight or loose, and keeps it on a plain item beside one', async () => {
    const notes = await renderedNotes()

    expect(markers(notes, ['tight open', 'tight done', 'plain beside a task', 'loose open', 'loose done'])).toEqual({
      'tight open': 'none',
      'tight done': 'none',
      'plain beside a task': 'disc',
      'loose open': 'none',
      'loose done': 'none',
    })
  })
})
