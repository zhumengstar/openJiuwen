import { test, expect } from '@playwright/test'

/**
 * E2E Test: Material Summary Section
 *
 * Tests the material review summary section with compact category cards
 * following the design spec in docs/页面设计/credit-approval.md - Chapter 6
 *
 * Key Features:
 * - 4 category cards (基础身份类, 还款能力类, 信用历史类, 业务申请类)
 * - Compact card layout with reviewer info
 * - Review time and summary for each material
 * - Responsive grid layout (4 cols on large, 2 on medium, 1 on small)
 */

test.describe('Credit Approval Page - Material Summary', () => {
  test.beforeEach(async ({ page }) => {
    // Navigate to the credit approval page
    await page.goto('/credit-approval/CR0000000001')
  })

  test('should display material summary section title', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')
    await expect(materialSection).toBeVisible()

    // Check title with emoji icon
    await expect(materialSection).toContainText('📋 材料审核汇总')
  })

  test('should display reviewer information', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Check reviewer name (录审专员 RFV)
    await expect(materialSection).toContainText('录审专员')
    await expect(materialSection).toContainText('RFV')
  })

  test('should display review completion time', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Check completion time format (YYYY-MM-DD HH:MM)
    await expect(materialSection).toContainText(/2026-01-28 \d{2}:\d{2}/)
  })

  test('should display total materials passed count', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Check "全部通过 8/8" format
    await expect(materialSection).toContainText('全部通过')
    await expect(materialSection).toContainText('8/8')
  })

  test('should display all 4 category cards', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Check all category names
    await expect(materialSection).toContainText('基础身份类')
    await expect(materialSection).toContainText('还款能力类')
    await expect(materialSection).toContainText('信用历史类')
    await expect(materialSection).toContainText('业务申请类')
  })

  test('should display category pass count for each category', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Check pass count format "X/Y 通过"
    await expect(materialSection).toContainText('2/2 通过') // 基础身份类
    await expect(materialSection).toContainText('3/3 通过') // 还款能力类
    await expect(materialSection).toContainText('1/1 通过') // 信用历史类
  })

  test('should display reviewer name in each category card', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Each category card should show "审核人:RFV"
    const reviewerTexts = await materialSection.locator('text=/审核人:RFV/').all()
    expect(reviewerTexts.length).toBeGreaterThanOrEqual(4) // 4 categories
  })

  test('should display material items with check icons', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Check for specific materials from 基础身份类
    await expect(materialSection).toContainText('身份证')
    await expect(materialSection).toContainText('人脸核验')

    // Check for materials from 还款能力类
    await expect(materialSection).toContainText('银行流水')
    await expect(materialSection).toContainText('社保公积金')
    await expect(materialSection).toContainText('个税申报')

    // Check for material from 信用历史类
    await expect(materialSection).toContainText('征信报告')

    // Check for materials from 业务申请类
    await expect(materialSection).toContainText('申请表')
    await expect(materialSection).toContainText('授权协议')
  })

  test('should display review time for each material', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Check time format "MM-DD HH:MM" (date portion shortened)
    const timePattern = /\d{2}-\d{2} \d{2}:\d{2}/
    const timeTexts = await materialSection.locator(`text=${timePattern}`).all()
    expect(timeTexts.length).toBeGreaterThanOrEqual(8) // 8 materials
  })

  test('should display summary for each material', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Check specific summaries
    await expect(materialSection).toContainText('姓名、证件号与申请表一致')
    await expect(materialSection).toContainText('活体检测通过')
    await expect(materialSection).toContainText('3页完整')
    await expect(materialSection).toContainText('近12个月连续缴纳')
    await expect(materialSection).toContainText('2024年度完税记录完整')
  })

  test('should have responsive grid layout classes', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Find the grid container
    const gridContainer = materialSection.locator('.grid').first()
    await expect(gridContainer).toBeVisible()

    // Check responsive classes
    const classes = await gridContainer.getAttribute('class')
    expect(classes).toContain('grid-cols-1') // Mobile
    expect(classes).toContain('md:grid-cols-2') // Medium
    expect(classes).toContain('lg:grid-cols-4') // Large
  })

  test('should apply compact card styling to category cards', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Get all category cards (bg-gray-50 is the card background)
    const categoryCards = materialSection.locator('.bg-gray-50').all()
    expect((await categoryCards).length).toBeGreaterThanOrEqual(4)

    // Check first card has proper styling classes
    const firstCard = materialSection.locator('.bg-gray-50').first()
    const classes = await firstCard.getAttribute('class')

    // Verify compact card classes: bg-gray-50 rounded-md p-4 min-w-[240px]
    expect(classes).toContain('bg-gray-50')
    expect(classes).toContain('rounded-md')
    expect(classes).toContain('p-4')
    expect(classes).toContain('min-w-[240px]')
  })

  test('should display check mark icons for passed materials', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Check for green checkmark icons (text-green-500)
    const checkIcons = materialSection.locator('.text-green-500').all()
    expect((await checkIcons).length).toBeGreaterThanOrEqual(8) // 8 materials
  })

  test('should display category title with correct styling', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Find a category card
    const categoryCard = materialSection.locator('.bg-gray-50').first()

    // Check title styling (text-sm font-semibold text-gray-700)
    const categoryTitle = categoryCard.locator('.text-sm.font-semibold.text-gray-700').first()
    await expect(categoryTitle).toBeVisible()
  })

  test('should display reviewer label with correct styling', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Find a category card
    const categoryCard = materialSection.locator('.bg-gray-50').first()

    // Check reviewer styling (text-xs text-blue-600 font-medium)
    const reviewerLabel = categoryCard.locator('.text-xs.text-blue-600.font-medium').first()
    await expect(reviewerLabel).toBeVisible()
    await expect(reviewerLabel).toContainText('审核人')
  })

  test('should display material names with correct styling', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Find a category card
    const categoryCard = materialSection.locator('.bg-gray-50').first()

    // Check material name styling (text-sm font-medium text-gray-800)
    const materialNames = categoryCard.locator('.font-medium.text-gray-800').all()
    expect((await materialNames).length).toBeGreaterThan(0)
  })

  test('should display summary text with correct styling', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Find a category card
    const categoryCard = materialSection.locator('.bg-gray-50').first()

    // Check summary styling (text-xs text-gray-400)
    const summaryTexts = categoryCard.locator('.text-xs.text-gray-400').all()
    expect((await summaryTexts).length).toBeGreaterThan(0)
  })

  test('should maintain layout on medium viewport (2 columns)', async ({ page }) => {
    // Set viewport to medium size (768px)
    await page.setViewportSize({ width: 768, height: 1024 })

    const materialSection = page.locator('[data-testid="material-summary"]')
    await expect(materialSection).toBeVisible()

    // Grid should still be visible and contain all 4 categories
    await expect(materialSection).toContainText('基础身份类')
    await expect(materialSection).toContainText('还款能力类')
    await expect(materialSection).toContainText('信用历史类')
    await expect(materialSection).toContainText('业务申请类')
  })

  test('should maintain layout on small viewport (1 column)', async ({ page }) => {
    // Set viewport to small size (375px)
    await page.setViewportSize({ width: 375, height: 667 })

    const materialSection = page.locator('[data-testid="material-summary"]')
    await expect(materialSection).toBeVisible()

    // Grid should still be visible and contain all 4 categories
    await expect(materialSection).toContainText('基础身份类')
    await expect(materialSection).toContainText('还款能力类')
    await expect(materialSection).toContainText('信用历史类')
    await expect(materialSection).toContainText('业务申请类')
  })

  test('should display section with proper container styling', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Check container styling: bg-white border border-gray-200 rounded-lg p-6
    const classes = await materialSection.getAttribute('class')
    expect(classes).toContain('bg-white')
    expect(classes).toContain('border')
    expect(classes).toContain('border-gray-200')
    expect(classes).toContain('rounded-lg')
    expect(classes).toContain('p-6')
  })

  test('should display all materials in correct order within categories', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Get all category cards
    const categoryCards = await materialSection.locator('.bg-gray-50').all()

    // First category (基础身份类) should have 2 materials
    const card1 = categoryCards[0]
    await expect(card1).toContainText('基础身份类')
    await expect(card1).toContainText('身份证')
    await expect(card1).toContainText('人脸核验')

    // Second category (还款能力类) should have 3 materials
    const card2 = categoryCards[1]
    await expect(card2).toContainText('还款能力类')
    await expect(card2).toContainText('银行流水')
    await expect(card2).toContainText('社保公积金')
    await expect(card2).toContainText('个税申报')
  })

  test('should separate time and summary with middle dot', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')

    // Find material summary lines with middle dot separator "·"
    const summaryPattern = /\d{2}-\d{2} \d{2}:\d{2} ·/
    const summaryTexts = await materialSection.locator(`text=${summaryPattern}`).all()
    expect(summaryTexts.length).toBeGreaterThanOrEqual(8) // 8 materials
  })

  test('should display consistent spacing between cards', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')
    const gridContainer = materialSection.locator('.grid').first()

    // Check gap-4 class for consistent spacing
    const classes = await gridContainer.getAttribute('class')
    expect(classes).toContain('gap-4')
  })
})
