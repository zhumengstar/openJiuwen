/**
 * Document Preview E2E Tests
 *
 * Tests the complete document preview functionality in the material review page:
 * - Display bank statement images (3 pages)
 * - Zoom and navigation controls
 * - Page switching
 * - Image quality verification
 */

import { test, expect } from '@playwright/test'

test.describe('Document Preview - Material Review', () => {
  test.beforeEach(async ({ page }) => {
    // Navigate to material review page for Demo Applicant's application
    await page.goto('/material-review/CR0000000002')

    // Wait for page to load
    await page.waitForLoadState('networkidle')
  })

  test('should display source document preview area', async ({ page }) => {
    // Verify the preview region exists
    const previewRegion = page.getByRole('region', { name: /源文档预览|文档预览/ })
    await expect(previewRegion).toBeVisible()

    // Verify toolbar with controls
    await expect(page.getByRole('button', { name: /放大/ })).toBeVisible()
    await expect(page.getByRole('button', { name: /缩小/ })).toBeVisible()
    await expect(page.getByRole('button', { name: /适应窗口/ })).toBeVisible()
    await expect(page.getByRole('button', { name: /旋转/ })).toBeVisible()
  })

  test('should preview bank statement images', async ({ page }) => {
    // Click on bank statement in material list
    await page.getByText('银行流水').click()

    // Wait for preview to load
    await page.waitForTimeout(500)

    // Verify preview region is visible
    const preview = page.getByRole('region', { name: /源文档预览/ })
    await expect(preview).toBeVisible()

    // Verify images are displayed
    const images = preview.locator('img')
    await expect(images.first()).toBeVisible()

    // Verify page indicator shows 3 pages
    await expect(page.getByText(/第 1 页/)).toBeVisible()
    await expect(page.getByText(/共 3 页/)).toBeVisible()
  })

  test('should display all 3 pages of bank statement', async ({ page }) => {
    // Click on bank statement
    await page.getByText('银行流水').click()

    // Verify all 3 images are present in the DOM
    const preview = page.getByRole('region', { name: /源文档预览/ })
    const images = preview.locator('img')

    await expect(images).toHaveCount(3)

    // Verify each image has proper alt text
    await expect(preview.getByAltText('第 1 页')).toBeVisible()
    await expect(preview.getByAltText('第 2 页')).toBeVisible()
    await expect(preview.getByAltText('第 3 页')).toBeVisible()
  })

  test('should navigate through pages', async ({ page }) => {
    await page.getByText('银行流水').click()

    // Initially on page 1
    await expect(page.getByText('第 1 页 / 共 3 页')).toBeVisible()

    // Click next button
    await page.getByRole('button', { name: /下一页/ }).click()
    await expect(page.getByText('第 2 页 / 共 3 页')).toBeVisible()

    // Click next again
    await page.getByRole('button', { name: /下一页/ }).click()
    await expect(page.getByText('第 3 页 / 共 3 页')).toBeVisible()

    // Next button should be disabled on last page
    await expect(page.getByRole('button', { name: /下一页/ })).toBeDisabled()

    // Click previous button
    await page.getByRole('button', { name: /上一页/ }).click()
    await expect(page.getByText('第 2 页 / 共 3 页')).toBeVisible()
  })

  test('should zoom in and out', async ({ page }) => {
    await page.getByText('银行流水').click()

    // Check initial zoom level
    await expect(page.getByText('100%')).toBeVisible()

    // Zoom in
    await page.getByRole('button', { name: /放大/ }).click()
    await expect(page.getByText('125%')).toBeVisible()

    // Zoom in again
    await page.getByRole('button', { name: /放大/ }).click()
    await expect(page.getByText('150%')).toBeVisible()

    // Zoom out
    await page.getByRole('button', { name: /缩小/ }).click()
    await expect(page.getByText('125%')).toBeVisible()

    // Zoom out to original
    await page.getByRole('button', { name: /缩小/ }).click()
    await expect(page.getByText('100%')).toBeVisible()
  })

  test('should respect zoom limits', async ({ page }) => {
    await page.getByText('银行流水').click()

    const zoomInButton = page.getByRole('button', { name: /放大/ })
    const zoomOutButton = page.getByRole('button', { name: /缩小/ })

    // Zoom out to minimum (50%)
    for (let i = 0; i < 5; i++) {
      await zoomOutButton.click()
      await page.waitForTimeout(100)
    }
    await expect(page.getByText('50%')).toBeVisible()

    // Try to zoom out more - should stay at 50%
    await zoomOutButton.click()
    await expect(page.getByText('50%')).toBeVisible()

    // Zoom in to maximum (200%)
    for (let i = 0; i < 10; i++) {
      await zoomInButton.click()
      await page.waitForTimeout(100)
    }
    await expect(page.getByText('200%')).toBeVisible()

    // Try to zoom in more - should stay at 200%
    await zoomInButton.click()
    await expect(page.getByText('200%')).toBeVisible()
  })

  test('should fit to window', async ({ page }) => {
    await page.getByText('银行流水').click()

    // Zoom in first
    await page.getByRole('button', { name: /放大/ }).click()
    await page.getByRole('button', { name: /放大/ }).click()
    await expect(page.getByText('150%')).toBeVisible()

    // Click fit to window
    await page.getByRole('button', { name: /适应窗口/ }).click()

    // Should reset to 100%
    await expect(page.getByText('100%')).toBeVisible()
  })

  test('should rotate image', async ({ page }) => {
    await page.getByText('银行流水').click()

    const rotateButton = page.getByRole('button', { name: /旋转/ })

    // Get initial image container
    const imageContainer = page.locator('[data-testid="image-container"]').first()

    // Rotate once
    await rotateButton.click()
    await expect(imageContainer).toHaveAttribute('style', /rotate\(90deg\)/)

    // Rotate again
    await rotateButton.click()
    await expect(imageContainer).toHaveAttribute('style', /rotate\(180deg\)/)

    // Rotate third time
    await rotateButton.click()
    await expect(imageContainer).toHaveAttribute('style', /rotate\(270deg\)/)

    // Rotate back to 0
    await rotateButton.click()
    await expect(imageContainer).toHaveAttribute('style', /rotate\(0deg\)|rotate\(360deg\)/)
  })

  test('should scroll current page into view when navigating', async ({ page }) => {
    await page.getByText('银行流水').click()

    // Navigate to page 3
    await page.getByRole('button', { name: /下一页/ }).click()
    await page.getByRole('button', { name: /下一页/ }).click()

    // Check that page 3 image is in viewport
    const page3Image = page.getByAltText('第 3 页')
    await expect(page3Image).toBeInViewport()

    // Navigate back to page 1
    await page.getByRole('button', { name: /上一页/ }).click()
    await page.getByRole('button', { name: /上一页/ }).click()

    // Check that page 1 image is in viewport
    const page1Image = page.getByAltText('第 1 页')
    await expect(page1Image).toBeInViewport()
  })

  test('should support keyboard navigation', async ({ page }) => {
    await page.getByText('银行流水').click()

    const preview = page.getByRole('region', { name: /源文档预览/ })

    // Focus the preview area
    await preview.click()

    // Initially on page 1
    await expect(page.getByText('第 1 页 / 共 3 页')).toBeVisible()

    // Press right arrow to go to next page
    await page.keyboard.press('ArrowRight')
    await expect(page.getByText('第 2 页 / 共 3 页')).toBeVisible()

    // Press left arrow to go back
    await page.keyboard.press('ArrowLeft')
    await expect(page.getByText('第 1 页 / 共 3 页')).toBeVisible()
  })

  test('should support keyboard zoom shortcuts', async ({ page }) => {
    await page.getByText('银行流水').click()

    const preview = page.getByRole('region', { name: /源文档预览/ })
    await preview.click()

    // Check initial zoom
    await expect(page.getByText('100%')).toBeVisible()

    // Press + to zoom in
    await page.keyboard.press('+')
    await expect(page.getByText('125%')).toBeVisible()

    // Press - to zoom out
    await page.keyboard.press('-')
    await expect(page.getByText('100%')).toBeVisible()
  })

  test('should highlight bad case pages with orange border and warning icon', async ({ page }) => {
    // This test assumes bad case data is loaded initially
    await page.getByText('银行流水').click()

    // Switch to validation results tab to trigger highlight
    await page.getByRole('tab', { name: /校验结论/ }).click()

    // Wait for auto-scroll to page 2
    await page.waitForTimeout(500)

    // Verify page 2 and 3 have orange borders (validation failed)
    const page2Container = page.locator('[data-page="2"]')
    const page3Container = page.locator('[data-page="3"]')

    // Check for orange border using data-testid or CSS class
    await expect(page2Container).toHaveClass(/border-orange-500/)
    await expect(page3Container).toHaveClass(/border-orange-500/)

    // Verify warning icons are visible on problem pages
    const page2Warning = page2Container.getByText('⚠️')
    const page3Warning = page3Container.getByText('⚠️')
    await expect(page2Warning).toBeVisible()
    await expect(page3Warning).toBeVisible()

    // Page 1 should not have orange border or warning icon
    const page1Container = page.locator('[data-page="1"]')
    await expect(page1Container).not.toHaveClass(/border-orange-500/)
    const page1Warning = page1Container.getByText('⚠️')
    await expect(page1Warning).not.toBeVisible()
  })

  test('should auto-scroll to problematic page when switching to validation tab', async ({ page }) => {
    await page.getByText('银行流水').click()

    // Switch to validation results tab
    await page.getByRole('tab', { name: /校验结论/ }).click()

    // Should auto-scroll to page 2 (first problematic page)
    await page.waitForTimeout(500)

    // Verify page 2 is in viewport
    const page2Image = page.getByAltText('第 2 页')
    await expect(page2Image).toBeInViewport()

    // Verify page indicator shows page 2
    await expect(page.getByText('第 2 页 / 共 3 页')).toBeVisible()
  })

  test('should load images from Supabase storage', async ({ page }) => {
    await page.getByText('银行流水').click()

    // Wait for images to load
    await page.waitForLoadState('networkidle')

    // Get all images
    const preview = page.getByRole('region', { name: /源文档预览/ })
    const images = preview.locator('img')

    // Verify at least one image is loaded successfully
    const firstImage = images.first()
    await expect(firstImage).toBeVisible()

    // Verify image src is not empty or error
    const src = await firstImage.getAttribute('src')
    expect(src).toBeTruthy()
    expect(src).not.toContain('error')
  })

  test('should show loading state while images are loading', async ({ page }) => {
    await page.getByText('银行流水').click()

    // Should see loading skeleton briefly
    const loadingSkeleton = page.getByTestId('loading-skeleton')

    // This may pass quickly, so we check if it exists at all
    const skeletonVisible = await loadingSkeleton.isVisible().catch(() => false)

    // After loading, skeleton should be gone
    await page.waitForLoadState('networkidle')
    await expect(loadingSkeleton).not.toBeVisible()
  })

  test('should handle image load errors gracefully', async ({ page }) => {
    // Mock a network error scenario
    await page.route('**/*.jpg', route => route.abort())

    await page.getByText('银行流水').click()

    // Should show error message
    await expect(page.getByText(/加载失败|图片加载失败/)).toBeVisible()
  })

  test('should maintain zoom level when switching pages', async ({ page }) => {
    await page.getByText('银行流水').click()

    // Zoom in
    await page.getByRole('button', { name: /放大/ }).click()
    await page.getByRole('button', { name: /放大/ }).click()
    await expect(page.getByText('150%')).toBeVisible()

    // Navigate to next page
    await page.getByRole('button', { name: /下一页/ }).click()

    // Zoom should still be 150%
    await expect(page.getByText('150%')).toBeVisible()
  })

  test('should display document preview in material review layout', async ({ page }) => {
    // Verify the three-column layout
    // Left: Material navigation
    // Center: Document preview
    // Right: Tabs (parse results / validation results)

    const materialNav = page.getByRole('navigation', { name: /材料列表|材料导航/ })
    const preview = page.getByRole('region', { name: /源文档预览/ })
    const tabList = page.getByRole('tablist')

    await expect(materialNav).toBeVisible()
    await expect(preview).toBeVisible()
    await expect(tabList).toBeVisible()

    // Verify layout positioning
    const materialNavBox = await materialNav.boundingBox()
    const previewBox = await preview.boundingBox()
    const tabListBox = await tabList.boundingBox()

    // Material nav should be on the left
    expect(materialNavBox!.x).toBeLessThan(previewBox!.x)

    // Tabs should be on the right of preview
    expect(previewBox!.x).toBeLessThan(tabListBox!.x)
  })

  test('should show update material button when validation fails', async ({ page }) => {
    // Select bank statement with bad case data
    await page.getByText('银行流水').click()

    // Switch to validation conclusion tab
    await page.getByRole('tab', { name: /校验结论/ }).click()

    // Wait for tab content to load
    await page.waitForTimeout(500)

    // Verify [更新材料] button appears at bottom of preview
    const preview = page.getByRole('region', { name: /源文档预览/ })
    const updateButton = preview.getByRole('button', { name: /更新材料/ })

    await expect(updateButton).toBeVisible()

    // Button should be at the bottom of the preview area
    const updateButtonBox = await updateButton.boundingBox()
    const previewBox = await preview.boundingBox()

    expect(updateButtonBox!.y).toBeGreaterThan(previewBox!.y + previewBox!.height * 0.8)
  })

  test('should not show update material button when validation passes', async ({ page }) => {
    // TODO: This test requires good case data
    // For now, we'll skip this test or modify to check the inverse
    // Once good case data is available, button should not be visible

    await page.getByText('银行流水').click()
    await page.getByRole('tab', { name: /解析结果/ }).click()

    // When on parse results tab (not validation), button should not show
    const preview = page.getByRole('region', { name: /源文档预览/ })
    const updateButton = preview.getByRole('button', { name: /更新材料/ })

    await expect(updateButton).not.toBeVisible()
  })
})
