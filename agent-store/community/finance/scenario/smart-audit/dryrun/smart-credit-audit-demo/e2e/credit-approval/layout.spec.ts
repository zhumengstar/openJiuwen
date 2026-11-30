import { test, expect } from '@playwright/test'

/**
 * E2E Test: Credit Approval Page Layout
 *
 * Tests the basic layout structure of the credit approval page
 * following the design spec in docs/页面设计/credit-approval.md
 */

test.describe('Credit Approval Page - Layout', () => {
  test.beforeEach(async ({ page }) => {
    // Navigate to the credit approval page for CR0000000001
    await page.goto('/credit-approval/CR0000000001')
  })

  test('should display page title and breadcrumb navigation', async ({ page }) => {
    // Check header (64px height)
    const header = page.locator('header')
    await expect(header).toBeVisible()
    await expect(header).toContainText('智能信贷审核系统')
    await expect(header).toContainText('YHN') // Approver name

    // Check breadcrumb (48px height)
    const breadcrumb = page.locator('[data-testid="breadcrumb"]')
    await expect(breadcrumb).toBeVisible()
    await expect(breadcrumb).toContainText('首页')
    await expect(breadcrumb).toContainText('信贷业务审批')
    await expect(breadcrumb).toContainText('客户甲')
    await expect(breadcrumb).toContainText('CR0000000001')
  })

  test('should display application summary section', async ({ page }) => {
    const summary = page.locator('[data-testid="application-summary"]')
    await expect(summary).toBeVisible()

    // Check applicant info
    await expect(summary).toContainText('客户甲')
    await expect(summary).toContainText('000000********0000')
    await expect(summary).toContainText('600,000') // Amount with comma
    await expect(summary).toContainText('36个月') // Term
  })

  test('should display rule judgment results section with summary', async ({ page }) => {
    const ruleSection = page.locator('[data-testid="rule-results-section"]')
    await expect(ruleSection).toBeVisible()

    // Check summary statistics
    await expect(ruleSection).toContainText('通过')
    await expect(ruleSection).toContainText('7')
    await expect(ruleSection).toContainText('异常')
    await expect(ruleSection).toContainText('2')
    await expect(ruleSection).toContainText('共9条规则')
  })

  test('should display exception rules section (default expanded)', async ({ page }) => {
    const exceptionSection = page.locator('[data-testid="exception-rules"]')
    await expect(exceptionSection).toBeVisible()

    // Check section title
    await expect(exceptionSection).toContainText('异常项')
    await expect(exceptionSection).toContainText('2条')
    await expect(exceptionSection).toContainText('建议拒绝')

    // Check that exception cards are visible (default expanded)
    const exceptionCards = exceptionSection.locator('[data-testid^="exception-card-"]')
    await expect(exceptionCards.first()).toBeVisible()
  })

  test('should display passed rules section (default collapsed)', async ({ page }) => {
    const passedSection = page.locator('[data-testid="passed-rules"]')
    await expect(passedSection).toBeVisible()

    // Check section title
    await expect(passedSection).toContainText('通过项')
    await expect(passedSection).toContainText('7条')

    // Check expand button exists
    const expandButton = passedSection.locator('button', { hasText: '展开' })
    await expect(expandButton).toBeVisible()
  })

  test('should display material review summary section', async ({ page }) => {
    const materialSection = page.locator('[data-testid="material-summary"]')
    await expect(materialSection).toBeVisible()

    // Check reviewer info
    await expect(materialSection).toContainText('RFV') // Reviewer name
    await expect(materialSection).toContainText('全部通过')
    await expect(materialSection).toContainText('8/8') // 8 out of 8 passed
  })

  test('should display fixed bottom action bar', async ({ page }) => {
    const actionBar = page.locator('[data-testid="action-bar"]')
    await expect(actionBar).toBeVisible()

    // Check fixed positioning (should be visible even when scrolling)
    const actionBarBox = await actionBar.boundingBox()
    expect(actionBarBox).not.toBeNull()

    // Check action buttons
    const rejectButton = actionBar.locator('button', { hasText: '拒绝' })
    const adjustButton = actionBar.locator('button', { hasText: '调整额度' })
    const approveButton = actionBar.locator('button', { hasText: '通过' })

    await expect(rejectButton).toBeVisible()
    await expect(adjustButton).toBeVisible()
    await expect(approveButton).toBeVisible()

    // Check AI recommendation text
    await expect(actionBar).toContainText('AI建议')
  })

  test('should keep action bar visible when scrolling', async ({ page }) => {
    const actionBar = page.locator('[data-testid="action-bar"]')

    // Get initial position
    const initialBox = await actionBar.boundingBox()
    expect(initialBox).not.toBeNull()

    // Scroll down
    await page.evaluate(() => window.scrollBy(0, 500))

    // Wait for scroll to complete
    await page.waitForTimeout(100)

    // Action bar should still be visible
    await expect(actionBar).toBeVisible()

    // For fixed positioning, the action bar should remain in view
    const afterScrollBox = await actionBar.boundingBox()
    expect(afterScrollBox).not.toBeNull()
  })

  test('should have proper page structure with pb-24 for action bar clearance', async ({
    page,
  }) => {
    // Check main content area has bottom padding to avoid overlap with fixed action bar
    const mainContent = page.locator('main')
    const classes = await mainContent.getAttribute('class')
    expect(classes).toContain('pb-24')
  })

  test('should display operation log button in breadcrumb', async ({ page }) => {
    const operationLogButton = page.locator('button', { hasText: '操作记录' })
    await expect(operationLogButton).toBeVisible()
  })
})
