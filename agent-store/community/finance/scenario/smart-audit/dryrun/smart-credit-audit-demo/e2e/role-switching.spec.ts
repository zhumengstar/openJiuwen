import { test, expect } from '@playwright/test'

test.describe('Role Switching', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/')
  })

  test('should display default user (RFV - Reviewer)', async ({ page }) => {
    // Check if default reviewer role is displayed
    await expect(page.getByText('RFV')).toBeVisible()
    await expect(page.getByText('录审专员')).toBeVisible()
  })

  test('should open role switcher dropdown', async ({ page }) => {
    // Click on role switcher
    await page.getByRole('button', { name: /RFV/ }).click()

    // Check if all 4 roles are displayed
    await expect(page.getByText('MJU')).toBeVisible()
    await expect(page.getByText('客户经理')).toBeVisible()
    await expect(page.getByText('YHN')).toBeVisible()
    await expect(page.getByText('审批专家')).toBeVisible()
    await expect(page.getByText('员工甲')).toBeVisible()
    await expect(page.getByText('业务专家')).toBeVisible()
  })

  test('should switch to MJU (Account Manager)', async ({ page }) => {
    // Open dropdown
    await page.getByRole('button', { name: /RFV/ }).click()

    // Click on MJU
    await page.getByText('MJU').click()

    // Verify role changed
    await expect(page.getByText('MJU')).toBeVisible()
    await expect(page.getByText('客户经理')).toBeVisible()
  })

  test('should switch to YHN (Approver)', async ({ page }) => {
    // Open dropdown
    await page.getByRole('button', { name: /RFV/ }).click()

    // Click on YHN
    await page.getByText('YHN').click()

    // Verify role changed
    await expect(page.getByText('YHN')).toBeVisible()
    await expect(page.getByText('审批专家')).toBeVisible()
  })

  test('should switch to 员工甲 (Rule Manager)', async ({ page }) => {
    // Open dropdown
    await page.getByRole('button', { name: /RFV/ }).click()

    // Click on 员工甲
    await page.getByText('员工甲').click()

    // Verify role changed
    await expect(page.getByText('员工甲')).toBeVisible()
    await expect(page.getByText('业务专家')).toBeVisible()
  })

  test('should persist role after page reload', async ({ page, context }) => {
    // Switch to MJU
    await page.getByRole('button', { name: /RFV/ }).click()
    await page.getByText('MJU').click()

    // Reload page
    await page.reload()

    // Verify role persisted
    await expect(page.getByText('MJU')).toBeVisible()
    await expect(page.getByText('客户经理')).toBeVisible()
  })

  test('should display check mark on current role', async ({ page }) => {
    // Open dropdown
    await page.getByRole('button', { name: /RFV/ }).click()

    // Find the menu item containing RFV
    const rfvItem = page.locator('[role="menuitem"]', { hasText: 'RFV' })

    // Check if it has a check mark (SVG icon)
    await expect(rfvItem.locator('svg')).toBeVisible()
  })

  test('should display notification badge', async ({ page }) => {
    // Check if notification badge shows 3
    const notificationBadge = page.locator('button[class*="relative"] span', { hasText: '3' })
    await expect(notificationBadge).toBeVisible()
  })

  test('should display all sidebar menu items', async ({ page }) => {
    // Check all 6 menu items
    await expect(page.getByRole('link', { name: '首页' })).toBeVisible()
    await expect(page.getByRole('link', { name: '材料上传' })).toBeVisible()
    await expect(page.getByRole('link', { name: '材料审核' })).toBeVisible()
    await expect(page.getByRole('link', { name: '信贷审批' })).toBeVisible()
    await expect(page.getByRole('link', { name: '规则配置' })).toBeVisible()
    await expect(page.getByRole('link', { name: '用户管理' })).toBeVisible()
  })

  test('should navigate to different pages', async ({ page }) => {
    // Click on 材料审核
    await page.getByRole('link', { name: '材料审核' }).click()
    await expect(page).toHaveURL('/review')

    // Click on 信贷审批
    await page.getByRole('link', { name: '信贷审批' }).click()
    await expect(page).toHaveURL('/approval')

    // Click on 首页
    await page.getByRole('link', { name: '首页' }).click()
    await expect(page).toHaveURL('/')
  })

  test('should highlight active menu item', async ({ page }) => {
    // Check if home is active
    const homeLink = page.getByRole('link', { name: '首页' })
    await expect(homeLink).toHaveClass(/bg-primary/)

    // Navigate to review
    await page.getByRole('link', { name: '材料审核' }).click()

    // Check if review is now active
    const reviewLink = page.getByRole('link', { name: '材料审核' })
    await expect(reviewLink).toHaveClass(/bg-primary/)
  })
})
