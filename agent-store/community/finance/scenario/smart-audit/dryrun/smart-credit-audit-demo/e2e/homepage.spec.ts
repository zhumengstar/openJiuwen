import { test, expect } from '@playwright/test'

test.describe('Homepage', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/')
  })

  test('should display navigation header', async ({ page }) => {
    await expect(page.getByText('智能信贷审核系统')).toBeVisible()
    await expect(page.getByText('帮助中心')).toBeVisible()
  })

  test('should display main title and subtitle', async ({ page }) => {
    await expect(page.getByText('智能信贷审核系统导航中心')).toBeVisible()
    await expect(page.getByText(/AI驱动的全流程信贷审核/)).toBeVisible()
  })

  test('should display all tabs', async ({ page }) => {
    await expect(page.getByRole('button', { name: '全部系统' })).toBeVisible()
    await expect(page.getByRole('button', { name: '前台系统' })).toBeVisible()
    await expect(page.getByRole('button', { name: '中台系统' })).toBeVisible()
    await expect(page.getByRole('button', { name: '后台系统' })).toBeVisible()
  })

  test('should display flow highlights section', async ({ page }) => {
    await expect(page.getByText('材料录入')).toBeVisible()
    await expect(page.getByText('智能解析')).toBeVisible()
    await expect(page.getByText('智能审核')).toBeVisible()
    await expect(page.getByText('规则提取')).toBeVisible()
  })

  test('should display all 5 system cards by default', async ({ page }) => {
    await expect(page.getByText('客户经理工作台')).toBeVisible()
    await expect(page.getByText('审核专员工作台')).toBeVisible()
    await expect(page.getByText('业务专家工作台')).toBeVisible()
    await expect(page.getByText('智能体平台')).toBeVisible()
    await expect(page.getByText('后台管理')).toBeVisible()
  })

  test('should filter cards when clicking frontend tab', async ({ page }) => {
    await page.getByRole('button', { name: '前台系统' }).click()

    // Should show frontend cards
    await expect(page.getByText('客户经理工作台')).toBeVisible()
    await expect(page.getByText('审核专员工作台')).toBeVisible()
    await expect(page.getByText('业务专家工作台')).toBeVisible()

    // Should hide other cards
    await expect(page.getByText('智能体平台')).not.toBeVisible()
    await expect(page.getByText('后台管理')).not.toBeVisible()
  })

  test('should filter cards when clicking midend tab', async ({ page }) => {
    await page.getByRole('button', { name: '中台系统' }).click()

    await expect(page.getByText('智能体平台')).toBeVisible()
    await expect(page.getByText('客户经理工作台')).not.toBeVisible()
  })

  test('should filter cards when clicking backend tab', async ({ page }) => {
    await page.getByRole('button', { name: '后台系统' }).click()

    await expect(page.getByText('后台管理')).toBeVisible()
    await expect(page.getByText('客户经理工作台')).not.toBeVisible()
  })

  test('disabled card should show "待开放" button', async ({ page }) => {
    const adminCard = page.locator('article', { has: page.getByText('后台管理') })
    const button = adminCard.getByRole('button')

    await expect(button).toHaveText('待开放')
    await expect(button).toBeDisabled()
  })

  test('enabled card should show "进入系统" button', async ({ page }) => {
    const customerCard = page.locator('article', { has: page.getByText('客户经理工作台') })
    const button = customerCard.getByRole('button')

    await expect(button).toHaveText('进入系统')
    await expect(button).not.toBeDisabled()
  })
})

test.describe('Homepage - Responsive Design', () => {
  test('should display correctly on mobile (375px)', async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 667 })
    await page.goto('/')

    // Cards should stack vertically (1 column)
    await expect(page.getByText('客户经理工作台')).toBeVisible()
    await expect(page.getByText('审核专员工作台')).toBeVisible()
  })

  test('should display correctly on tablet (768px)', async ({ page }) => {
    await page.setViewportSize({ width: 768, height: 1024 })
    await page.goto('/')

    // Should show 3-column grid
    await expect(page.getByText('客户经理工作台')).toBeVisible()
  })

  test('should display correctly on desktop (1440px)', async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 })
    await page.goto('/')

    // Should show 5-column grid
    await expect(page.getByText('客户经理工作台')).toBeVisible()
    await expect(page.getByText('审核专员工作台')).toBeVisible()
    await expect(page.getByText('智能体平台')).toBeVisible()
  })
})

test.describe('Homepage - Accessibility', () => {
  test('should be keyboard navigable', async ({ page }) => {
    await page.goto('/')

    // Tab through elements
    await page.keyboard.press('Tab')
    await page.keyboard.press('Tab')
    await page.keyboard.press('Tab')

    const allTab = page.getByRole('button', { name: '全部系统' })
    await expect(allTab).toBeFocused()
  })

  test('should have correct ARIA labels', async ({ page }) => {
    await page.goto('/')

    // Check card articles have labelledby
    const cards = page.locator('article')
    const firstCard = cards.first()
    await expect(firstCard).toHaveAttribute('aria-labelledby', /card-title-/)
  })
})
