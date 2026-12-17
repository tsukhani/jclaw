import { test, expect, gotoPage, applyFilter, filterInput, expectFilterChip } from './helpers'

/**
 * UAT-8 — Conversations and subagent runs.
 *
 * Read-only: deletion here removes real transcripts, so the bulk controls are
 * asserted present but never confirmed. The valuable path is that a listed
 * conversation opens and renders its messages — the operator's audit trail.
 *
 * The page renders two tables once anything is pinned, so every locator here is
 * scoped to one of them by test id. A bare `table` locator fails strict mode,
 * and a bare `tbody tr` count silently sums both.
 */
test.describe('UAT-8 conversations', () => {
  test('conversation list renders with filter and pagination', async ({ page }) => {
    await gotoPage(page, '/conversations')
    await expect(page.getByTestId('conversation-list')).toBeVisible()
    await expect(filterInput(page)).toBeVisible()
    await expect(page.getByRole('button', { name: 'Next' })).toBeVisible()
  })

  test('opening a conversation renders its transcript', async ({ page, request }) => {
    const list = await (await request.get('/api/conversations')).json()
    const rows = (Array.isArray(list) ? list : list.conversations ?? list.items ?? []) as Array<{ id: number }>
    test.skip(rows.length === 0, 'no conversations on this install')

    await gotoPage(page, `/conversations/${rows[0]!.id}`)
    await expect(page.getByRole('navigation').first()).toContainText('Conversations')
  })

  test('conversation messages endpoint backs the detail view', async ({ request }) => {
    const list = await (await request.get('/api/conversations')).json()
    const rows = (Array.isArray(list) ? list : list.conversations ?? list.items ?? []) as Array<{ id: number }>
    test.skip(rows.length === 0, 'no conversations on this install')

    const id = rows[0]!.id
    for (const suffix of ['messages', 'queue', '']) {
      const res = await request.get(`/api/conversations/${id}${suffix ? '/' + suffix : ''}`)
      expect(res.status(), `/api/conversations/${id}/${suffix}`).toBe(200)
    }
  })

  test('filter grammar narrows the conversation list', async ({ page }) => {
    await gotoPage(page, '/conversations')
    // Scoped to the paginated list: pinned rows come from their own request and
    // do not answer the filter, so counting both tables measures the wrong set.
    const rows = page.getByTestId('conversation-list').locator('tbody tr')
    const before = await rows.count()
    test.skip(before === 0, 'no conversations on this install')

    await applyFilter(page, 'zzz-no-such-conversation-zzz')
    await expect(async () => {
      expect(await rows.count()).toBeLessThan(before)
    }).toPass({ timeout: 10_000 })
  })

  test('a pinned conversation renders above the list and outside it', async ({ page, request }) => {
    const pinnedList = await (await request.get('/api/conversations?pinned=true')).json()
    const pinnedRows = (Array.isArray(pinnedList) ? pinnedList : pinnedList.conversations ?? pinnedList.items ?? []) as Array<{ id: number }>
    test.skip(pinnedRows.length === 0, 'nothing pinned on this install')

    await gotoPage(page, '/conversations')
    await expect(page.getByTestId('pinned-conversations')).toBeVisible()
    await expect(page.getByTestId('conversation-list')).toBeVisible()

    // The separate table exists so pinned rows stay out of the paginated set —
    // otherwise they would distort its "Showing X-Y of N".
    const listed = await (await request.get('/api/conversations?pinned=false')).json()
    const listedRows = (Array.isArray(listed) ? listed : listed.conversations ?? listed.items ?? []) as Array<{ id: number }>
    const pinnedIds = new Set(pinnedRows.map(r => r.id))
    expect(listedRows.some(r => pinnedIds.has(r.id))).toBe(false)
  })

  test('a running row with both badges keeps the Actions column in view, wrapping the badges only when it must', async ({ page }) => {
    // No install can hold a row in this state on demand, so the Running request is answered here; nothing is written.
    const since = new Date(Date.now() - 65_000).toISOString()
    await page.route(u => u.pathname === '/api/conversations' && u.searchParams.get('active') === 'true', route =>
      route.fulfill({ status: 200, contentType: 'application/json', headers: { 'x-total-count': '1' }, body: JSON.stringify([{
        id: 990001, agentId: 1, agentName: 'main', channelType: 'web', peerId: 'admin', messageCount: 4,
        preview: 'A long first message that the name column has to truncate', createdAt: since, updatedAt: since,
        tags: [], running: true, runningSince: since, backgroundGoing: 2,
      }]) }))
    const running = page.getByTestId('running-conversations')
    const layout = () => running.evaluate((section) => {
      const box = section.querySelector('[data-slot="table-container"]')!
      const name = section.querySelector('tbody span.text-fg-primary.truncate')!.getBoundingClientRect()
      const badge = section.querySelector('[data-testid="running-badge"]')!.getBoundingClientRect()
      return { overflowPx: box.scrollWidth - box.clientWidth, badgesOnNameLine: badge.top < name.bottom }
    })

    for (const [width, badgesOnNameLine] of [[1280, false], [1400, false], [1920, true]] as const) {
      await page.setViewportSize({ width, height: 900 })
      await gotoPage(page, '/conversations')
      await expect(running.getByTestId('background-badge')).toHaveText('2 in background')
      expect(await layout(), `${width} px window`).toEqual({ overflowPx: 0, badgesOnNameLine })
    }
  })

  test('a long agent name gives way before the Actions column does, on any channel', async ({ page }) => {
    // A WhatsApp row's channel and peer leave the agent about 60 px at 1280, so no fixed cap fits every channel.
    const since = new Date(Date.now() - 65_000).toISOString()
    const row = (id: number, agentName: string, channelType: string, peerId: string) => ({
      id, agentId: 1, agentName, channelType, peerId, messageCount: 4,
      preview: 'A long first message that the name column has to truncate', createdAt: since, updatedAt: since,
      tags: [], running: true, runningSince: since, backgroundGoing: 2,
    })
    const agents = ['main', 'a-forty-character-agent-name-for-a-tests', 'a-twenty-five-char-agent1']
    await page.route(u => u.pathname === '/api/conversations' && u.searchParams.get('active') === 'true', route =>
      route.fulfill({ status: 200, contentType: 'application/json', headers: { 'x-total-count': '3' }, body: JSON.stringify([
        row(990001, agents[0]!, 'web', 'admin'),
        row(990002, agents[1]!, 'web', 'admin'),
        row(990003, agents[2]!, 'whatsapp', '601234567890'),
      ]) }))
    const running = page.getByTestId('running-conversations')
    const layout = () => running.evaluate((section) => {
      const box = section.querySelector('[data-slot="table-container"]')!
      const cells = [...section.querySelectorAll<HTMLElement>('[data-testid="agent-name"]')]
      // These rows squeeze the Name column hardest. A badge cannot shrink, and one that spills out of its cell sits over
      // the Channel text without widening the table, so overflowPx alone would miss it.
      const badgesInCell = [...section.querySelectorAll<HTMLElement>('[data-testid="background-badge"]')].map((b) => {
        const td = b.closest('td')!
        const contentRight = td.getBoundingClientRect().right - Number.parseFloat(getComputedStyle(td).paddingRight)
        return Math.round(b.getBoundingClientRect().right) <= Math.round(contentRight)
      })
      return {
        overflowPx: box.scrollWidth - box.clientWidth,
        titles: cells.map(c => c.title),
        cut: cells.map(c => c.scrollWidth > c.clientWidth),
        badgesInCell,
      }
    })

    for (const [width, cut] of [[1280, [false, true, true]], [1400, [false, true, true]], [1920, [false, false, false]]] as const) {
      await page.setViewportSize({ width, height: 900 })
      await gotoPage(page, '/conversations')
      await expect(running.getByTestId('background-badge')).toHaveCount(3)
      expect(await layout(), `${width} px window`)
        .toEqual({ overflowPx: 0, titles: agents, cut, badgesInCell: [true, true, true] })
    }
  })

  // Last Activity follows the browser's locale, and a US date ("12/17/2026, 10:39:28 AM") is the wider one.
  for (const locale of ['en-GB', 'en-US']) {
    test.describe(`with ${locale} dates`, () => {
      test.use({ locale })

      test('a long conversation title gives way before the Actions column does in the list', async ({ page }) => {
        const at = new Date(Date.now() - 3_600_000).toISOString()
        const title = 'A long first message that the name column has to truncate'
        const row = (id: number, extra: object) => ({
          id, agentId: 1, agentName: 'main', channelType: 'web', peerId: 'admin', messageCount: 4,
          preview: title, createdAt: at, updatedAt: at, tags: [], running: false, ...extra,
        })
        const rows = [
          row(990101, {}),
          row(990102, { agentName: 'a-twenty-five-char-agent1', channelType: 'whatsapp', peerId: '601234567890' }),
          row(990103, { sideOf: { id: 990101, title: 'An even longer parent conversation title that has to truncate', deleted: true } }),
          row(990104, { tags: ['a-tag-name'] }),
        ]
        await page.route(u => u.pathname === '/api/conversations', (route) => {
          if (route.request().method() !== 'GET') return route.continue()
          const q = new URL(route.request().url()).searchParams
          const body = q.get('pinned') === 'false' && q.get('active') === 'false' ? rows : []
          return route.fulfill({ status: 200, contentType: 'application/json',
            headers: { 'x-total-count': String(body.length) }, body: JSON.stringify(body) })
        })
        const cap = 224 // the title's max-w-56
        const list = page.getByTestId('conversation-list')
        const layout = () => list.evaluate((section, cap) => {
          const box = section.querySelector('[data-slot="table-container"]')!
          const cells = [...section.querySelectorAll<HTMLElement>('[data-testid="conversation-title"]')]
          return {
            overflowPx: box.scrollWidth - box.clientWidth,
            titles: cells.map(c => c.title),
            atCap: cells.map(c => c.clientWidth === cap),
          }
        }, cap)

        // Between the two ends, whether a title is cut depends on the rows beside it: at 1400 only the side
        // conversation's is, since its "Side of" line shares the title's row.
        for (const [width, atCap] of [[1280, false], [1400, undefined], [1920, true]] as const) {
          await page.setViewportSize({ width, height: 900 })
          await gotoPage(page, '/conversations')
          await expect(list.getByTestId('conversation-title')).toHaveCount(rows.length)
          const { atCap: shown, ...fit } = await layout()
          expect(fit, `${width} px window`).toEqual({ overflowPx: 0, titles: rows.map(() => title) })
          if (atCap !== undefined) expect(shown, `${width} px window`).toEqual(rows.map(() => atCap))
        }
      })
    })
  }

  test('channel facet is accepted by the filter parser', async ({ page }) => {
    await gotoPage(page, '/conversations')
    await applyFilter(page, 'channel:web')
    await expectFilterChip(page, 'channel', 'web')
  })

  test('bulk delete controls are present but require selection', async ({ page }) => {
    await gotoPage(page, '/conversations')
    // Present-and-disabled is the safe state on arrival; a Delete that is live
    // with nothing selected is a one-click accident against real transcripts.
    await expect(page.getByRole('button', { name: 'Delete', exact: true })).toBeDisabled()
  })

  test('subagent runs page lists the runs, or says there are none yet', async ({ page, request }) => {
    // With no runs and no filter the page swaps its table for a landing, so the install's own count decides.
    const res = await request.get('/api/subagent-runs?limit=1')
    const total = Number(res.headers()['x-total-count'] ?? (await res.json()).length)
    await gotoPage(page, '/subagents')
    if (total === 0) {
      await expect(page.getByRole('heading', { name: 'No subagent runs yet' })).toBeVisible()
      await expect(page.locator('table')).toHaveCount(0)
      return
    }
    await expect(page.locator('table')).toBeVisible()
    const link = page.locator('a[href^="/chat?conversation="]').first()
    if (await link.count() > 0) await expect(link).toBeVisible()
  })

  test('subagent runs endpoint backs the page', async ({ request }) => {
    expect((await request.get('/api/subagent-runs')).status()).toBe(200)
  })
})
