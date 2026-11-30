/**
 * Operation Log Sidebar E2E Test
 *
 * Tests the operation log sidebar component:
 * - Opening the sidebar
 * - Displaying operation logs with operator, time, and action
 * - Closing the sidebar
 * - Scrolling for long lists
 *
 * This test should FAIL initially (RED phase of TDD)
 */

import { test, expect } from '@playwright/test'

test.describe('Operation Log Sidebar', () => {
  test.beforeEach(async ({ page }) => {
    // Navigate to material review page (operation log available here)
    await page.goto('/material-review/CR0000000002')
  })

  test('should display operation log sidebar', async ({ page }) => {
    // Click to open sidebar
    await page.getByRole('button', { name: /操作记录|历史记录/ }).click()

    // Verify sidebar appears with aria role
    const sidebar = page.getByRole('complementary', { name: /操作记录/ })
    await expect(sidebar).toBeVisible()

    // Verify application info in header
    await expect(page.getByText('CR0000000002')).toBeVisible()
    await expect(page.getByText('客户甲')).toBeVisible()

    // Verify logs displayed with operator name
    await expect(page.getByText(/RFV/)).toBeVisible()
    await expect(page.getByText(/MJU/)).toBeVisible()

    // Verify operation types
    await expect(page.getByText(/审核材料|上传材料|打回|补件/)).toBeVisible()

    // Verify time display (format: MM-DD HH:mm or relative time)
    await expect(page.getByText(/\d{2}:\d{2}|\d+分钟前|\d+小时前/)).toBeVisible()
  })

  test('should close sidebar when close button clicked', async ({ page }) => {
    // Open sidebar
    await page.getByRole('button', { name: /操作记录/ }).click()

    const sidebar = page.getByRole('complementary', { name: /操作记录/ })
    await expect(sidebar).toBeVisible()

    // Click close button
    await page.getByRole('button', { name: /关闭|close/i }).click()

    // Verify sidebar is hidden
    await expect(sidebar).not.toBeVisible()
  })

  test('should display complete operation trail for demo application', async ({ page }) => {
    // Open sidebar
    await page.getByRole('button', { name: /操作记录/ }).click()

    // Verify key operations from complete demo flow exist:

    // 1. Application creation by MJU
    await expect(page.getByText(/MJU/)).toBeVisible()
    await expect(page.getByText(/申请创建|材料上传/)).toBeVisible()

    // 2. First review rejection by RFV
    await expect(page.getByText(/RFV/)).toBeVisible()
    await expect(page.getByText(/审核打回|打回/)).toBeVisible()

    // 3. Supplement submission by MJU
    await expect(page.getByText(/补件提交|补件/)).toBeVisible()

    // 4. Second review approval by RFV
    await expect(page.getByText(/二次审核通过|审核通过/)).toBeVisible()
  })

  test('should display operation details with role and content', async ({ page }) => {
    await page.getByRole('button', { name: /操作记录/ }).click()

    // Each log entry should show:
    // - Operator role (e.g., "录审专员", "客户经理")
    await expect(page.getByText(/录审专员|客户经理/)).toBeVisible()

    // - Operation content with material type
    await expect(page.getByText(/银行流水/)).toBeVisible()
  })

  test('should support scrolling for long operation lists', async ({ page }) => {
    await page.getByRole('button', { name: /操作记录/ }).click()

    const sidebar = page.getByRole('complementary', { name: /操作记录/ })

    // Check if sidebar content is scrollable
    const scrollContainer = sidebar.locator('[data-radix-scroll-area-viewport]').first()

    // If there are enough items, the scroll container should exist
    if (await scrollContainer.isVisible()) {
      // Verify we can scroll
      const scrollHeightBefore = await scrollContainer.evaluate(el => el.scrollTop)

      // Scroll down
      await scrollContainer.evaluate(el => el.scrollTop = 100)

      const scrollHeightAfter = await scrollContainer.evaluate(el => el.scrollTop)

      // Verify scroll position changed (if content is long enough)
      if (scrollHeightAfter > 0) {
        expect(scrollHeightAfter).toBeGreaterThan(scrollHeightBefore)
      }
    }
  })

  test('should display logs in reverse chronological order', async ({ page }) => {
    await page.getByRole('button', { name: /操作记录/ }).click()

    // Get all log entries
    const logEntries = page.locator('[data-testid="operation-log-item"]')
    const count = await logEntries.count()

    if (count >= 2) {
      // First entry should be the most recent (RFV's second review)
      const firstEntry = logEntries.first()
      await expect(firstEntry).toContainText(/RFV/)
      await expect(firstEntry).toContainText(/二次审核通过|审核通过/)
    }
  })

  test('should remain open when clicking inside sidebar', async ({ page }) => {
    await page.getByRole('button', { name: /操作记录/ }).click()

    const sidebar = page.getByRole('complementary', { name: /操作记录/ })
    await expect(sidebar).toBeVisible()

    // Click somewhere inside the sidebar (not the close button)
    await page.getByText('CR0000000002').click()

    // Sidebar should still be visible
    await expect(sidebar).toBeVisible()
  })

  test('should close when clicking overlay', async ({ page }) => {
    await page.getByRole('button', { name: /操作记录/ }).click()

    const sidebar = page.getByRole('complementary', { name: /操作记录/ })
    await expect(sidebar).toBeVisible()

    // Click on the overlay (outside sidebar)
    // Radix Sheet creates an overlay element
    await page.locator('[data-radix-dialog-overlay]').click({ position: { x: 10, y: 10 } })

    // Sidebar should be hidden
    await expect(sidebar).not.toBeVisible()
  })
})
