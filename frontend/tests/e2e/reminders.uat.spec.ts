import type { Task } from '../../types/api'
import { test, expect, gotoPage, blockApiWrites } from './helpers'

/**
 * UAT-30 — an opened reminder is read without scrolling sideways, though its table is wider than a phone's
 * screen. The list is answered inside the browser, so no reminder is made on the instance.
 */

const REASON = 'Reminders arrive in the web app or on Telegram, not on slack.'
const WORDS = 'Call the garage about the winter tires, and ask whether they can keep the old set until spring.'

const undelivered: Task = {
  id: 9001, name: 'call-the-garage', type: 'SCHEDULED', status: 'COMPLETED', paused: false, autoDeleteOnComplete: true,
  description: WORDS, agentName: 'main', nextRunAt: null, retryCount: 0, maxRetries: 3, runningRunId: null,
  delivery: 'slack:C0000000000', lastFiredAt: '2026-01-05T09:00:00Z', undeliveredReason: REASON,
}

test.describe('UAT-30 Reminders', () => {
  for (const width of [390, 1280]) {
    test(`an opened reminder's text stays in view at ${width} pixels`, async ({ page }) => {
      await page.setViewportSize({ width, height: 844 })
      await blockApiWrites(page)
      await page.route(url => url.pathname === '/api/tasks', route =>
        route.request().method() === 'GET' ? route.fulfill({ json: [undelivered] }) : route.fallback())
      await gotoPage(page, '/reminders')
      await page.getByRole('button', { name: 'Toggle details for call-the-garage' }).click()

      const table = page.getByRole('table')
      const inView = async () => {
        const frame = (await table.locator('xpath=..').boundingBox())!
        for (const text of [`Not delivered: ${REASON}`, WORDS]) {
          const box = (await page.getByText(text, { exact: true }).boundingBox())!
          expect(box.x, text).toBeGreaterThanOrEqual(frame.x)
          expect(box.x + box.width, text).toBeLessThanOrEqual(frame.x + frame.width)
        }
      }
      await inView()

      const hidden = await table.evaluate((t) => {
        const frame = t.parentElement!
        frame.scrollLeft = frame.scrollWidth
        return frame.scrollLeft
      })
      expect(hidden > 0, `the table is wider than the screen by ${hidden} pixels`).toBe(width === 390)
      await inView()
    })
  }
})
