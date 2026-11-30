/**
 * Material Review Page Integration Test
 *
 * Tests the complete three-column layout integration:
 * - Left column: Material navigation sidebar
 * - Middle column: Document preview
 * - Right column: Tab area (校验结论 first, 解析结果 second)
 *
 * Critical Requirements:
 * 1. Tab Order: 校验结论 Tab MUST be first
 * 2. Default Tab: 默认显示校验结论 Tab
 * 3. State Sync: Material update must sync all three columns
 */

import { test, expect } from '@playwright/test'

test.describe('Material Review Page - Integration', () => {
  test.beforeEach(async ({ page }) => {
    // Navigate to material review page for bank statement
    await page.goto('/material-review/CR0000000002')
    await page.waitForLoadState('networkidle')
  })

  test('should display three-column layout correctly', async ({ page }) => {
    // Left column: Material sidebar
    const sidebar = page.getByTestId('material-navigation')
    await expect(sidebar).toBeVisible()
    await expect(sidebar.getByTestId('nav-title')).toHaveText('材料录入审核')

    // Middle column: Document preview
    const preview = page.locator('[role="region"][aria-label="源文档预览"]')
    await expect(preview).toBeVisible()

    // Right column: Tab area
    const tabArea = page.getByTestId('tab-content-area')
    await expect(tabArea).toBeVisible()
  })

  test('should display tabs in correct order (校验结论 first, 解析结果 second)', async ({ page }) => {
    // Get tab list
    const tabList = page.locator('[role="tablist"]')
    await expect(tabList).toBeVisible()

    // Get all tab triggers
    const tabs = tabList.locator('[role="tab"]')

    // Verify tab count
    await expect(tabs).toHaveCount(2)

    // Verify tab order
    await expect(tabs.nth(0)).toHaveText('完整性校验结论')
    await expect(tabs.nth(1)).toHaveText('录入解析结果')
  })

  test('should default to 校验结论 tab', async ({ page }) => {
    // Wait for tabs to load
    const tabList = page.locator('[role="tablist"]')
    await expect(tabList).toBeVisible()

    // Check that 校验结论 tab is active by default
    const validationTab = page.locator('[role="tab"][value="validation-result"]')
    await expect(validationTab).toHaveAttribute('data-state', 'active')

    // Check that 校验结论 content is visible
    const validationContent = page.locator('[role="tabpanel"]').filter({ hasText: '校验详情' })
    await expect(validationContent).toBeVisible()
  })

  test('should switch tabs correctly', async ({ page }) => {
    // Wait for tabs to load
    await page.waitForSelector('[role="tablist"]')

    // Initially on 校验结论 tab
    const validationTab = page.locator('[role="tab"]').filter({ hasText: '完整性校验结论' })
    await expect(validationTab).toHaveAttribute('data-state', 'active')

    // Click 解析结果 tab
    const ocrTab = page.locator('[role="tab"]').filter({ hasText: '录入解析结果' })
    await ocrTab.click()

    // Verify tab switched
    await expect(ocrTab).toHaveAttribute('data-state', 'active')
    await expect(validationTab).toHaveAttribute('data-state', 'inactive')

    // Verify OCR content is visible
    const ocrContent = page.getByTestId('ocr-results-panel')
    await expect(ocrContent).toBeVisible()
  })

  test('should sync material selection across all three columns', async ({ page }) => {
    // Wait for initial load
    await page.waitForSelector('[role="tablist"]')

    // Select 银行流水 from sidebar (should be selected by default)
    const bankStatementItem = page.getByTestId('material-item-bank-statement')
    await expect(bankStatementItem).toHaveClass(/bg-blue-50/)

    // Verify middle column shows bank flow images
    await expect(page.getByTestId('bank-flow-page-1')).toBeVisible()

    // Verify right column shows bank statement validation results
    const validationContent = page.locator('[role="tabpanel"]')
    await expect(validationContent).toContainText('银行流水')
  })

  test('should show validation failures in 校验结论 tab', async ({ page }) => {
    // Wait for validation tab to load (default tab)
    await page.waitForSelector('[role="tablist"]')

    // Check for validation summary
    const validationPanel = page.locator('[role="tabpanel"]')
    await expect(validationPanel).toContainText('校验详情')

    // For bad case: should show failures
    // Check for failed status icon
    const failedItems = page.locator('.text-red-600').filter({ hasText: '✗' })
    await expect(failedItems.first()).toBeVisible()
  })

  test('should highlight document pages with validation errors', async ({ page }) => {
    // Wait for page to load
    await page.waitForSelector('[role="tablist"]')

    // Check that pages 2 and 3 have error overlays (反光问题)
    const page2 = page.getByTestId('bank-flow-page-2')
    const page3 = page.getByTestId('bank-flow-page-3')

    // Verify error overlay exists
    const errorOverlay2 = page2.getByTestId('error-overlay')
    const errorOverlay3 = page3.getByTestId('error-overlay')

    await expect(errorOverlay2).toBeVisible()
    await expect(errorOverlay3).toBeVisible()
    await expect(errorOverlay2).toContainText('图像完整性不通过')
  })

  test('should show "更新材料" button when validation fails', async ({ page }) => {
    // Wait for page to load
    await page.waitForSelector('[role="tablist"]')

    // Check that "更新材料" button is visible in document preview
    const updateButton = page.getByTestId('update-material-button')
    await expect(updateButton).toBeVisible()
    await expect(updateButton).toHaveText('更新材料')
  })

  test('should open update material dialog when clicking 更新材料', async ({ page }) => {
    // Wait for page to load
    await page.waitForSelector('[role="tablist"]')

    // Click "更新材料" button
    const updateButton = page.getByTestId('update-material-button')
    await updateButton.click()

    // Verify dialog opens
    // Note: The actual dialog implementation may be in a separate component
    // This test will verify the navigation happens
    await page.waitForURL(`/material-upload/CR0000000002`)
    expect(page.url()).toContain('/material-upload/CR0000000002')
  })

  test('should navigate between materials in sidebar', async ({ page }) => {
    // Wait for initial load
    await page.waitForSelector('[role="tablist"]')

    // Select different material (e.g., 收入证明)
    const incomeItem = page.getByTestId('material-item-income-certificate')
    await incomeItem.click()

    // Verify sidebar selection changed
    await expect(incomeItem).toHaveClass(/bg-blue-50/)

    // Verify middle column updates (should show different document)
    // Note: In actual implementation, this would show income certificate images
    // For now, we just verify the preview area is still visible
    const preview = page.locator('[role="region"][aria-label="源文档预览"]')
    await expect(preview).toBeVisible()
  })

  test('should maintain tab selection when switching materials', async ({ page }) => {
    // Wait for initial load
    await page.waitForSelector('[role="tablist"]')

    // Switch to 解析结果 tab
    const ocrTab = page.locator('[role="tab"]').filter({ hasText: '录入解析结果' })
    await ocrTab.click()
    await expect(ocrTab).toHaveAttribute('data-state', 'active')

    // Switch to different material
    const incomeItem = page.getByTestId('material-item-income-certificate')
    await incomeItem.click()

    // Verify tab selection is maintained
    await expect(ocrTab).toHaveAttribute('data-state', 'active')
  })

  test('should show progress indicator in sidebar', async ({ page }) => {
    // Wait for sidebar to load
    const sidebar = page.getByTestId('material-navigation')
    await expect(sidebar).toBeVisible()

    // Check progress label
    const progressLabel = page.getByTestId('progress-label')
    await expect(progressLabel).toHaveText('进度')

    // Check progress text (format: X/Y)
    const progressText = page.getByTestId('progress-text')
    await expect(progressText).toBeVisible()
    await expect(progressText).toMatch(/\d+\/\d+/)

    // Check progress bar
    const progressBar = page.getByTestId('progress-fill')
    await expect(progressBar).toBeVisible()
  })

  test('should display material categories correctly', async ({ page }) => {
    // Wait for sidebar to load
    const sidebar = page.getByTestId('material-navigation')
    await expect(sidebar).toBeVisible()

    // Verify all 4 categories are present
    await expect(sidebar.getByText('基础身份类')).toBeVisible()
    await expect(sidebar.getByText('还款能力类')).toBeVisible()
    await expect(sidebar.getByText('信用历史类')).toBeVisible()
    await expect(sidebar.getByText('业务申请类')).toBeVisible()
  })

  test('should expand/collapse material categories', async ({ page }) => {
    // Wait for sidebar to load
    const sidebar = page.getByTestId('material-navigation')
    await expect(sidebar).toBeVisible()

    // Find 基础身份类 category button
    const categoryButton = sidebar.getByRole('button', { name: '基础身份类' })
    await expect(categoryButton).toBeVisible()

    // Verify materials under this category are visible (expanded by default)
    const idCardItem = page.getByTestId('material-item-id-card')
    await expect(idCardItem).toBeVisible()

    // Collapse the category
    await categoryButton.click()

    // Verify materials are hidden
    await expect(idCardItem).not.toBeVisible()

    // Expand again
    await categoryButton.click()

    // Verify materials are visible again
    await expect(idCardItem).toBeVisible()
  })

  test('should display correct status icons for materials', async ({ page }) => {
    // Wait for sidebar to load
    const sidebar = page.getByTestId('material-navigation')
    await expect(sidebar).toBeVisible()

    // Check for different status icons
    // ✓ (passed), ○ (pending), ⚠ (warning), ✗ (failed)

    // At least one material should have a status icon
    const statusIcons = sidebar.locator('[data-testid^="status-icon"]')
    await expect(statusIcons.first()).toBeVisible()
  })

  test('should have responsive layout with correct column widths', async ({ page }) => {
    // Wait for page to load
    await page.waitForSelector('[role="tablist"]')

    // Verify sidebar has fixed width (240px)
    const sidebar = page.getByTestId('material-navigation')
    const sidebarBox = await sidebar.boundingBox()
    expect(sidebarBox?.width).toBe(240)

    // Verify middle and right columns have equal flex width
    const preview = page.locator('[role="region"][aria-label="源文档预览"]').first()
    const tabArea = page.getByTestId('tab-content-area')

    const previewBox = await preview.boundingBox()
    const tabBox = await tabArea.boundingBox()

    // Both should have similar width (within 10px tolerance)
    if (previewBox && tabBox) {
      const widthDiff = Math.abs(previewBox.width - tabBox.width)
      expect(widthDiff).toBeLessThan(10)
    }
  })
})
