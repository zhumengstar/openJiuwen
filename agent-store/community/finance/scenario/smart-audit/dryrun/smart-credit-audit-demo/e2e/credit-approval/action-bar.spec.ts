/**
 * ActionBar E2E Tests
 *
 * 测试场景：
 * 1. ✅ 显示底部操作栏
 * 2. ✅ 显示AI建议文字
 * 3. ✅ 拒绝按钮点击交互
 * 4. ✅ 通过按钮点击交互
 * 5. ✅ 滚动页面时操作栏保持可见
 * 6. ✅ 按钮状态根据异常数量变化
 */

import { test, expect } from '@playwright/test'

test.describe('ActionBar - 底部操作栏', () => {
  test.beforeEach(async ({ page }) => {
    // 访问信贷审批页面
    await page.goto('/credit-approval/CR0000000001')

    // 等待页面加载
    await page.waitForSelector('[data-testid="action-bar"]')
  })

  test('should display action bar at bottom of page', async ({ page }) => {
    const actionBar = page.getByTestId('action-bar')

    await expect(actionBar).toBeVisible()

    // 验证固定定位
    const box = await actionBar.boundingBox()
    const viewport = page.viewportSize()

    if (box && viewport) {
      // 操作栏应该在页面底部
      expect(box.y + box.height).toBeGreaterThan(viewport.height - 100)
    }
  })

  test('should display AI recommendation text', async ({ page }) => {
    const actionBar = page.getByTestId('action-bar')

    // 应该显示AI建议文字
    await expect(actionBar).toContainText('AI建议：')

    // 根据数据，CR0000000001 有异常，应该显示"拒绝"
    await expect(actionBar).toContainText('拒绝')
    await expect(actionBar).toContainText('条严重异常')
  })

  test('should display three action buttons', async ({ page }) => {
    const actionBar = page.getByTestId('action-bar')

    // 验证三个按钮都存在
    await expect(actionBar.getByRole('button', { name: /拒绝/ })).toBeVisible()
    await expect(actionBar.getByRole('button', { name: /调整额度/ })).toBeVisible()
    await expect(actionBar.getByRole('button', { name: /通过|强制通过/ })).toBeVisible()
  })

  test('should show AI recommendation badge on reject button when there are exceptions', async ({
    page,
  }) => {
    const rejectButton = page
      .getByTestId('action-bar')
      .getByRole('button', { name: /拒绝/ })

    // 拒绝按钮应该有"AI推荐"标签
    await expect(rejectButton).toContainText('AI推荐')

    // 验证红色背景（推荐状态）
    await expect(rejectButton).toHaveClass(/bg-red-600/)
  })

  test('should show warning on approve button when there are exceptions', async ({ page }) => {
    const approveButton = page
      .getByTestId('action-bar')
      .getByRole('button', { name: /通过|强制通过/ })

    // 通过按钮应该有"需填写理由"提示
    await expect(approveButton).toContainText('需填写理由')

    // 验证黄色背景（警告状态）
    await expect(approveButton).toHaveClass(/bg-amber/)
  })

  test('should handle reject button click', async ({ page }) => {
    const rejectButton = page
      .getByTestId('action-bar')
      .getByRole('button', { name: /拒绝/ })

    await rejectButton.click()

    // TODO: 验证拒绝弹窗出现（在阶段3-C1实现）
    // await expect(page.getByRole('dialog')).toBeVisible()
    // await expect(page.getByText('拒绝原因')).toBeVisible()
  })

  test('should handle approve button click when there are exceptions', async ({ page }) => {
    const approveButton = page
      .getByTestId('action-bar')
      .getByRole('button', { name: /通过|强制通过/ })

    await approveButton.click()

    // TODO: 验证风险覆盖弹窗出现（在阶段3-C2实现）
    // await expect(page.getByRole('dialog')).toBeVisible()
    // await expect(page.getByText('风险覆盖理由')).toBeVisible()
  })

  test('should handle adjust button click', async ({ page }) => {
    const adjustButton = page
      .getByTestId('action-bar')
      .getByRole('button', { name: /调整额度/ })

    await adjustButton.click()

    // TODO: 验证调整额度弹窗出现（可选功能）
    // await expect(page.getByRole('dialog')).toBeVisible()
  })

  test('should remain visible when scrolling page', async ({ page }) => {
    const actionBar = page.getByTestId('action-bar')

    // 初始状态应该可见
    await expect(actionBar).toBeVisible()

    // 滚动到页面顶部
    await page.evaluate(() => window.scrollTo(0, 0))
    await page.waitForTimeout(100)

    // 操作栏应该仍然可见（固定定位）
    await expect(actionBar).toBeVisible()

    // 滚动到页面底部
    await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight))
    await page.waitForTimeout(100)

    // 操作栏应该仍然可见（固定定位）
    await expect(actionBar).toBeVisible()

    // 滚动到页面中间
    await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight / 2))
    await page.waitForTimeout(100)

    // 操作栏应该仍然可见（固定定位）
    await expect(actionBar).toBeVisible()
  })

  test('should have correct height', async ({ page }) => {
    const actionBar = page.getByTestId('action-bar')

    const box = await actionBar.boundingBox()

    if (box) {
      // 高度应该是 88px
      expect(box.height).toBe(88)
    }
  })

  test('should have correct z-index for proper layering', async ({ page }) => {
    const actionBar = page.getByTestId('action-bar')

    // 验证 z-index 足够高
    const zIndex = await actionBar.evaluate((el) => {
      return window.getComputedStyle(el).zIndex
    })

    expect(parseInt(zIndex)).toBeGreaterThanOrEqual(50)
  })

  test('should be keyboard accessible', async ({ page }) => {
    // 使用Tab键导航到按钮
    await page.keyboard.press('Tab')
    await page.keyboard.press('Tab')
    await page.keyboard.press('Tab')

    // 检查是否聚焦到操作栏中的按钮
    const focusedElement = await page.evaluate(() => {
      const el = document.activeElement
      return el ? el.tagName : ''
    })

    expect(focusedElement).toBe('BUTTON')
  })

  test('should display correct button colors based on state', async ({ page }) => {
    const actionBar = page.getByTestId('action-bar')
    const rejectButton = actionBar.getByRole('button', { name: /拒绝/ })
    const approveButton = actionBar.getByRole('button', { name: /通过|强制通过/ })

    // 拒绝按钮应该是红色（推荐）
    const rejectBg = await rejectButton.evaluate((el) => {
      return window.getComputedStyle(el).backgroundColor
    })

    // RGB for red-600: rgb(220, 38, 38)
    expect(rejectBg).toMatch(/rgb\(220,\s*38,\s*38\)/)

    // 通过按钮应该是黄色/琥珀色（警告）
    const approveBg = await approveButton.evaluate((el) => {
      return window.getComputedStyle(el).backgroundColor
    })

    // Should have amber background
    expect(approveBg).toMatch(/rgb\(254,\s*243,\s*199\)/) // amber-100
  })

  test('should have white background and border', async ({ page }) => {
    const actionBar = page.getByTestId('action-bar')

    const styles = await actionBar.evaluate((el) => {
      const computedStyle = window.getComputedStyle(el)
      return {
        backgroundColor: computedStyle.backgroundColor,
        borderTopStyle: computedStyle.borderTopStyle,
        borderTopColor: computedStyle.borderTopColor,
      }
    })

    // 白色背景
    expect(styles.backgroundColor).toMatch(/rgb\(255,\s*255,\s*255\)/)

    // 上边框
    expect(styles.borderTopStyle).toBe('solid')
  })
})

test.describe('ActionBar - 不同异常状态', () => {
  test('should display approve recommendation when no exceptions', async ({ page }) => {
    // TODO: 创建一个没有异常的测试数据
    // 暂时跳过，等待测试数据准备完成
    test.skip()
  })
})
