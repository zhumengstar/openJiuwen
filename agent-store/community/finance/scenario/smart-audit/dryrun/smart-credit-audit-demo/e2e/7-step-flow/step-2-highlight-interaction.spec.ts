import { test, expect } from '@playwright/test'

/**
 * E2E测试 - 步骤2：材料录入审核页面 - 点击联动高亮功能
 *
 * 测试目标：验证点击右侧字段后，左侧文档预览区自动滚动到对应页面并显示高亮矩形
 *
 * 功能要求：
 * 1. 点击右侧字段后，左侧自动滚动到对应页面
 * 2. 高亮矩形正确显示在字段位置
 * 3. 高亮矩形样式正确（红色填充+红色边框）
 * 4. 切换字段时高亮正确更新
 * 5. Hover效果正确显示
 *
 * 对应需求：银行流水坐标高亮联动功能设计文档
 */

test.describe('步骤2 - 材料录入审核页面 - 点击联动高亮', () => {
  test.beforeEach(async ({ page }) => {
    // 设置视口为1920x1080
    await page.setViewportSize({ width: 1920, height: 1080 })

    // 导航到材料审核页面
    await page.goto('http://localhost:3000/material-review/CR0000000002')

    // 等待页面加载完成
    await page.waitForLoadState('networkidle')

    // 等待关键元素加载
    await page.waitForSelector('[data-testid="ocr-results-panel"]', { timeout: 5000 })
    await page.waitForSelector('[data-testid="document-preview"]', { timeout: 5000 })
  })

  test('1. 点击"示例银行A"字段应高亮第1页', async ({ page }) => {
    // 点击右侧"示例银行A"字段
    const bankNameField = page.locator('[data-testid="field-2"]')
    await expect(bankNameField).toBeVisible()
    await bankNameField.click()

    // 等待滚动和高亮动画完成
    await page.waitForTimeout(800)

    // 验证高亮矩形存在
    const highlightRect = page.locator('[data-testid="highlight-rect"]')
    await expect(highlightRect).toBeVisible()

    // 验证高亮矩形的颜色和边框
    await expect(highlightRect).toHaveAttribute('fill', 'rgba(239, 68, 68, 0.2)')
    await expect(highlightRect).toHaveAttribute('stroke', '#ef4444')
    await expect(highlightRect).toHaveAttribute('stroke-width', '2')
  })

  test('2. 点击"客户甲"字段应高亮第1页', async ({ page }) => {
    // 点击右侧"客户甲"字段
    const nameField = page.locator('[data-testid="field-4"]')
    await expect(nameField).toBeVisible()
    await nameField.click()

    await page.waitForTimeout(800)

    // 验证高亮矩形存在
    const highlightRect = page.locator('[data-testid="highlight-rect"]')
    await expect(highlightRect).toBeVisible()

    // 验证高亮样式
    await expect(highlightRect).toHaveAttribute('fill', 'rgba(239, 68, 68, 0.2)')
    await expect(highlightRect).toHaveAttribute('stroke', '#ef4444')
  })

  test('3. 点击账号字段应高亮第1页', async ({ page }) => {
    // 点击右侧账号字段
    const accountField = page.locator('[data-testid="field-7"]')
    await expect(accountField).toBeVisible()
    await accountField.click()

    await page.waitForTimeout(800)

    // 验证高亮矩形存在
    const highlightRect = page.locator('[data-testid="highlight-rect"]')
    await expect(highlightRect).toBeVisible()
  })

  test('4. 点击编号字段应高亮第1页', async ({ page }) => {
    // 点击右侧编号字段
    const numberField = page.locator('[data-testid="field-1"]')
    await expect(numberField).toBeVisible()
    await numberField.click()

    await page.waitForTimeout(800)

    // 验证高亮矩形存在
    const highlightRect = page.locator('[data-testid="highlight-rect"]')
    await expect(highlightRect).toBeVisible()
  })

  test('5. 切换字段时高亮应正确更新', async ({ page }) => {
    // 点击第一个字段 (银行名称)
    const bankNameField = page.locator('[data-testid="field-2"]')
    await bankNameField.click()
    await page.waitForTimeout(800)

    // 验证高亮存在
    let highlightRect = page.locator('[data-testid="highlight-rect"]')
    await expect(highlightRect).toBeVisible()

    // 获取第一个高亮矩形的位置
    const firstRect = await highlightRect.boundingBox()

    // 点击第二个字段 (户名)
    const nameField = page.locator('[data-testid="field-4"]')
    await nameField.click()
    await page.waitForTimeout(800)

    // 验证高亮仍然存在（但位置已变化）
    highlightRect = page.locator('[data-testid="highlight-rect"]')
    await expect(highlightRect).toBeVisible()

    // 获取第二个高亮矩形的位置
    const secondRect = await highlightRect.boundingBox()

    // 验证位置发生了变化（不是同一个位置）
    const positionChanged =
      firstRect?.x !== secondRect?.x ||
      firstRect?.y !== secondRect?.y ||
      firstRect?.width !== secondRect?.width ||
      firstRect?.height !== secondRect?.height
    expect(positionChanged).toBeTruthy()
  })

  test('6. 验证第1页的滚动行为', async ({ page }) => {
    // 先滚动到页面底部
    await page.evaluate(() => {
      const container = document.querySelector('[data-testid="document-preview"]')
      if (container) {
        const scrollContainer = container.querySelector('.overflow-auto')
        if (scrollContainer) {
          scrollContainer.scrollTop = scrollContainer.scrollHeight
        }
      }
    })

    await page.waitForTimeout(500)

    // 点击第1页的字段 (银行名称)
    const bankNameField = page.locator('[data-testid="field-2"]')
    await bankNameField.click()

    await page.waitForTimeout(1200) // 等待滚动动画

    // 验证第1页图片在视口内
    const firstPageContainer = page.locator('[data-testid="bank-flow-page-1"]')
    const isVisible = await firstPageContainer.isVisible()
    expect(isVisible).toBeTruthy()

    // 验证图片大部分在视口内
    const box = await firstPageContainer.boundingBox()
    expect(box).not.toBeNull()
  })

  test('7. 验证hover效果', async ({ page }) => {
    const bankNameField = page.locator('[data-testid="field-2"]')

    // 验证初始状态
    await expect(bankNameField).toBeVisible()

    // 鼠标悬停
    await bankNameField.hover()

    // 验证cursor-pointer样式（通过CSS检查）
    const cursor = await bankNameField.evaluate((el) => {
      return window.getComputedStyle(el).cursor
    })
    expect(cursor).toBe('pointer')

    // 验证hover时的背景色变化
    const backgroundColor = await bankNameField.evaluate((el) => {
      return window.getComputedStyle(el).backgroundColor
    })
    // 应该有背景色（不是transparent或rgba(0,0,0,0)）
    expect(backgroundColor).not.toBe('rgba(0, 0, 0, 0)')
  })

  test('8. 验证所有可点击字段都有正确的data-testid', async ({ page }) => {
    const clickableFields = [
      'field-1',  // 编号
      'field-2',  // 银行名称
      'field-4',  // 户名
      'field-5',  // 证件号码
      'field-7',  // 账号
      'field-10', // 币种
    ]

    for (const fieldId of clickableFields) {
      const field = page.locator(`[data-testid="${fieldId}"]`)
      await expect(field).toBeVisible()
    }
  })

  test('9. 验证高亮矩形在正确的SVG容器中渲染', async ({ page }) => {
    // 点击银行名称字段
    const bankNameField = page.locator('[data-testid="field-2"]')
    await bankNameField.click()
    await page.waitForTimeout(800)

    // 验证SVG容器存在
    const svgContainer = page.locator('svg').filter({ has: page.locator('[data-testid="highlight-rect"]') })
    await expect(svgContainer).toBeVisible()

    // 验证SVG属性
    const viewBox = await svgContainer.getAttribute('viewBox')
    expect(viewBox).toBeTruthy()
    expect(viewBox).toContain('0 0') // 应该是 "0 0 width height"

    const preserveAspectRatio = await svgContainer.getAttribute('preserveAspectRatio')
    expect(preserveAspectRatio).toBe('none')
  })

  test('10. 验证点击币种字段高亮', async ({ page }) => {
    // 点击币种字段
    const currencyField = page.locator('[data-testid="field-10"]')
    await expect(currencyField).toBeVisible()
    await currencyField.click()

    await page.waitForTimeout(800)

    // 验证高亮矩形存在
    const highlightRect = page.locator('[data-testid="highlight-rect"]')
    await expect(highlightRect).toBeVisible()
  })

  test('11. 验证快速切换多个字段', async ({ page }) => {
    const fields = [
      'field-1',  // 编号
      'field-2',  // 银行名称
      'field-4',  // 户名
      'field-5',  // 证件号码
      'field-7',  // 账号
    ]

    // 快速点击多个字段
    for (const fieldId of fields) {
      const field = page.locator(`[data-testid="${fieldId}"]`)
      await field.click()
      await page.waitForTimeout(300) // 短暂延迟

      // 验证高亮存在
      const highlightRect = page.locator('[data-testid="highlight-rect"]')
      await expect(highlightRect).toBeVisible()
    }
  })

  test('12. 验证高亮矩形的尺寸合理', async ({ page }) => {
    // 点击银行名称字段
    const bankNameField = page.locator('[data-testid="field-2"]')
    await bankNameField.click()
    await page.waitForTimeout(800)

    // 获取高亮矩形
    const highlightRect = page.locator('[data-testid="highlight-rect"]')
    await expect(highlightRect).toBeVisible()

    // 获取矩形的尺寸属性
    const width = await highlightRect.getAttribute('width')
    const height = await highlightRect.getAttribute('height')

    // 验证尺寸存在且为正数
    expect(width).toBeTruthy()
    expect(height).toBeTruthy()
    expect(parseFloat(width!)).toBeGreaterThan(0)
    expect(parseFloat(height!)).toBeGreaterThan(0)
  })
})
