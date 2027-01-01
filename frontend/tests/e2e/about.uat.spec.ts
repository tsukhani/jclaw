import { test, expect, gotoPage } from './helpers'

/**
 * UAT-32 — the About dialog on the running server: it names the build that answers, its picture loads from the
 * bundle, and on a phone it stays inside the window. Read-only.
 */
test.describe('UAT-32 About dialog', () => {
  test('the header button opens it on the running version, and Escape gives the button the focus back', async ({ page, request }) => {
    const status = await (await request.get('/api/status')).json() as
      { productName: string, applicationVersion: string, frameworkVersion: string }
    const java = await (await request.get('/api/system/java-runtime')).json() as { currentVersion: string }
    const name = `About ${status.productName}`
    await gotoPage(page, '/')

    const button = page.locator('header').getByRole('button', { name, exact: true })
    await button.click()
    const dialog = page.getByRole('dialog', { name, exact: true })
    await expect(dialog.getByTestId('about-version')).toHaveText(`Version ${status.applicationVersion}`)
    await expect(dialog.getByRole('link', { name: 'Release Notes' }))
      .toHaveAttribute('href', new RegExp(`/releases/tag/v${status.applicationVersion.replaceAll('.', String.raw`\.`)}$`))

    const detail = (label: string) => dialog.getByTestId('about-details').locator('div', { hasText: label }).locator('dd')
    await expect(detail('Framework')).toHaveText(status.frameworkVersion)
    await expect(detail('Java')).toContainText(java.currentVersion)

    await page.keyboard.press('Escape')
    await expect(dialog).toHaveCount(0)
    await expect(button).toBeFocused()
  })

  test('the Help group and the command palette open it too', async ({ page }) => {
    await gotoPage(page, '/')
    const version = page.getByRole('dialog').getByTestId('about-version')

    await page.getByRole('group', { name: 'Help' }).getByRole('button', { name: 'About', exact: true }).click()
    await expect(version).toBeVisible()
    await page.keyboard.press('Escape')
    await expect(version).toHaveCount(0)

    await page.keyboard.press('ControlOrMeta+k')
    await page.getByPlaceholder(/search/i).first().fill('about')
    await page.getByRole('option', { name: /^About / }).click()
    await expect(version).toBeVisible()
  })

  test('on a small phone it stays inside the window, its picture loads and the close button stays in reach', async ({ page }) => {
    await page.setViewportSize({ width: 320, height: 568 })
    await gotoPage(page, '/')
    await page.locator('header').getByRole('button', { name: /^About / }).click()
    const dialog = page.getByRole('dialog')
    await expect(dialog.getByTestId('about-version')).toBeVisible()
    await expect.poll(() => dialog.locator('img').evaluate((img: HTMLImageElement) => img.naturalWidth)).toBeGreaterThan(0)

    await dialog.getByTestId('about-trademark').scrollIntoViewIfNeeded()
    await expect(dialog.getByTestId('about-trademark')).toBeInViewport({ ratio: 1 })
    const box = (await dialog.boundingBox())!
    expect(box.x).toBeGreaterThanOrEqual(0)
    expect(box.y).toBeGreaterThanOrEqual(0)
    expect(box.x + box.width).toBeLessThanOrEqual(320)
    expect(box.y + box.height).toBeLessThanOrEqual(568)

    await dialog.getByRole('button', { name: 'Close' }).click()
    await expect(dialog).toHaveCount(0)
  })
})
