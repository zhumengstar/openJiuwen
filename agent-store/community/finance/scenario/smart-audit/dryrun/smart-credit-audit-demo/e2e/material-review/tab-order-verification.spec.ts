/**
 * Quick Tab Order Verification Test
 *
 * Verifies the CRITICAL requirement:
 * - Tab Order: 校验结论 FIRST, 解析结果 SECOND
 * - Default Tab: 校验结论 is active by default
 */

import { test, expect } from '@playwright/test'

test.describe('Material Review Page - Tab Order (Quick Verification)', () => {
  test('tabs are in correct order and validation tab is default', async ({ page }) => {
    // Navigate to material review page
    await page.goto('/material-review/CR0000000002')

    // Wait for the page to load
    await page.waitForSelector('[role="tablist"]', { timeout: 10000 })

    // Get all tabs
    const tabs = page.locator('[role="tab"]')

    // Verify there are exactly 2 tabs
    await expect(tabs).toHaveCount(2)

    // Verify first tab is 校验结论
    const firstTab = tabs.nth(0)
    await expect(firstTab).toContainText('完整性校验结论')

    // Verify second tab is 解析结果
    const secondTab = tabs.nth(1)
    await expect(secondTab).toContainText('录入解析结果')

    // Verify first tab (校验结论) is active by default
    await expect(firstTab).toHaveAttribute('data-state', 'active')

    // Verify second tab is inactive
    await expect(secondTab).toHaveAttribute('data-state', 'inactive')

    console.log('✅ SUCCESS: Tab order is correct!')
    console.log('  - Tab 1: 完整性校验结论 (active)')
    console.log('  - Tab 2: 录入解析结果 (inactive)')
  })

  test('can switch between tabs', async ({ page }) => {
    await page.goto('/material-review/CR0000000002')
    await page.waitForSelector('[role="tablist"]', { timeout: 10000 })

    // Initially on validation tab
    const validationTab = page.locator('[role="tab"]').filter({ hasText: '完整性校验结论' })
    const ocrTab = page.locator('[role="tab"]').filter({ hasText: '录入解析结果' })

    await expect(validationTab).toHaveAttribute('data-state', 'active')

    // Click OCR tab
    await ocrTab.click()

    // Verify tab switched
    await expect(ocrTab).toHaveAttribute('data-state', 'active')
    await expect(validationTab).toHaveAttribute('data-state', 'inactive')

    // Click back to validation tab
    await validationTab.click()

    // Verify tab switched back
    await expect(validationTab).toHaveAttribute('data-state', 'active')
    await expect(ocrTab).toHaveAttribute('data-state', 'inactive')

    console.log('✅ SUCCESS: Tab switching works correctly!')
  })
})
