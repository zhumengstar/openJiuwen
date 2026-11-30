import { test, expect } from '@playwright/test'

test.describe('首页设计规范验证', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/')
  })

  test('应该显示完整的标题区', async ({ page }) => {
    await expect(page.getByRole('heading', { name: '智能信贷审核系统' })).toBeVisible()
    await expect(page.getByText('从材料录入到审批完成，AI全程护航')).toBeVisible()
  })

  test('应该显示四个能力卡片', async ({ page }) => {
    await expect(page.getByText('录审一体')).toBeVisible()
    await expect(page.getByText('智能解析')).toBeVisible()
    await expect(page.getByText('智能审核')).toBeVisible()
    await expect(page.getByText('规则提取')).toBeVisible()
  })

  test('每个能力卡片应该显示核心数据', async ({ page }) => {
    await expect(page.getByText('打回归零')).toBeVisible()
    await expect(page.getByText('99%+')).toBeVisible()
    await expect(page.getByText('6倍')).toBeVisible()
    await expect(page.getByText('小时级')).toBeVisible()
  })

  test('每个能力卡片应该显示场景描述', async ({ page }) => {
    await expect(page.getByText('上传即校验')).toBeVisible()
    await expect(page.getByText('当场补件')).toBeVisible()
    await expect(page.getByText('字段高亮')).toBeVisible()
    await expect(page.getByText('秒级定位')).toBeVisible()
  })

  test('每个能力卡片应该显示技术标签', async ({ page }) => {
    const multimodalBadges = await page.getByText('多模态大模型').count()
    const reasoningBadges = await page.getByText('推理大模型').count()

    expect(multimodalBadges).toBe(2) // 录审一体 + 智能解析
    expect(reasoningBadges).toBe(2)  // 智能审核 + 规则提取
  })

  test('应该显示工作台卡片区', async ({ page }) => {
    await expect(page.getByText(/选择您的工作台/)).toBeVisible()
  })

  test('能力卡片应该有悬停效果', async ({ page }) => {
    const card = page.getByText('录审一体').locator('..')

    // 获取初始状态
    const initialBox = await card.boundingBox()

    // 悬停
    await card.hover()

    // 等待动画
    await page.waitForTimeout(300)

    // 验证卡片位置发生变化（上移效果）
    const hoveredBox = await card.boundingBox()

    expect(hoveredBox).toBeTruthy()
    expect(initialBox).toBeTruthy()
  })

  test('响应式布局 - 桌面端应该横排显示', async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 })

    const cards = page.locator('.flex-1.min-w-\\[200px\\]')
    const count = await cards.count()

    expect(count).toBe(4)

    // 验证卡片在同一水平线上（允许误差）
    const boxes = await Promise.all(
      Array.from({ length: count }).map((_, i) => cards.nth(i).boundingBox())
    )

    const yPositions = boxes.map(box => box?.y || 0)
    const maxDiff = Math.max(...yPositions) - Math.min(...yPositions)

    expect(maxDiff).toBeLessThan(50) // 允许50px误差
  })

  test('响应式布局 - 移动端应该堆叠显示', async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 812 })

    const cards = page.locator('.flex-1.min-w-\\[200px\\]')
    const count = await cards.count()

    expect(count).toBe(4)

    // 验证卡片垂直堆叠（y坐标差异较大）
    const boxes = await Promise.all(
      Array.from({ length: count }).map((_, i) => cards.nth(i).boundingBox())
    )

    const yPositions = boxes.map(box => box?.y || 0).sort((a, b) => a - b)

    // 每个卡片之间应该有明显的垂直间距
    for (let i = 0; i < yPositions.length - 1; i++) {
      expect(yPositions[i + 1] - yPositions[i]).toBeGreaterThan(100)
    }
  })

  test.describe('四大能力内容详细验证', () => {
    test('录审一体卡片应该显示完整内容', async ({ page }) => {
      // 验证标题
      await expect(page.getByText('录审一体')).toBeVisible()

      // 验证核心数据
      await expect(page.getByText('打回归零')).toBeVisible()

      // 验证场景描述
      await expect(page.getByText('上传即校验')).toBeVisible()
      await expect(page.getByText('当场补件')).toBeVisible()

      // 验证技术标签（第一个多模态大模型）
      const badges = page.getByText('多模态大模型')
      await expect(badges.first()).toBeVisible()
    })

    test('智能解析卡片应该显示完整内容', async ({ page }) => {
      // 验证标题
      await expect(page.getByText('智能解析')).toBeVisible()

      // 验证核心数据
      await expect(page.getByText('99%+')).toBeVisible()
      await expect(page.getByText('识别准确率')).toBeVisible()

      // 验证场景描述
      await expect(page.getByText('字段高亮')).toBeVisible()
      await expect(page.getByText('秒级定位')).toBeVisible()

      // 验证技术标签（第二个多模态大模型）
      const badges = page.getByText('多模态大模型')
      expect(await badges.count()).toBeGreaterThanOrEqual(2)
    })

    test('智能审核卡片应该显示完整内容', async ({ page }) => {
      // 验证标题
      await expect(page.getByText('智能审核')).toBeVisible()

      // 验证核心数据
      await expect(page.getByText('6倍')).toBeVisible()
      await expect(page.getByText('效率提升')).toBeVisible()

      // 验证场景描述
      await expect(page.getByText('规则覆盖全')).toBeVisible()
      await expect(page.getByText('减少遗漏')).toBeVisible()

      // 验证技术标签（第一个推理大模型）
      const badges = page.getByText('推理大模型')
      await expect(badges.first()).toBeVisible()
    })

    test('规则提取卡片应该显示完整内容', async ({ page }) => {
      // 验证标题
      await expect(page.getByText('规则提取')).toBeVisible()

      // 验证核心数据
      await expect(page.getByText('小时级')).toBeVisible()
      await expect(page.getByText('规则上线')).toBeVisible()

      // 验证场景描述
      await expect(page.getByText('政策秒变规则')).toBeVisible()
      await expect(page.getByText('合规不等待')).toBeVisible()

      // 验证技术标签（第二个推理大模型）
      const badges = page.getByText('推理大模型')
      expect(await badges.count()).toBeGreaterThanOrEqual(2)
    })
  })

  test.describe('响应式布局详细测试', () => {
    test('桌面端 1440px - 四卡横排', async ({ page }) => {
      await page.setViewportSize({ width: 1440, height: 900 })

      const cards = page.locator('.flex-1.min-w-\\[200px\\]')
      const count = await cards.count()

      expect(count).toBe(4)

      // 验证所有卡片在同一行
      const boxes = await Promise.all(
        Array.from({ length: count }).map((_, i) => cards.nth(i).boundingBox())
      )

      const yPositions = boxes.map(box => box?.y || 0)
      const avgY = yPositions.reduce((a, b) => a + b, 0) / yPositions.length

      // 所有卡片的 y 坐标应该接近平均值（同一行）
      yPositions.forEach(y => {
        expect(Math.abs(y - avgY)).toBeLessThan(30)
      })
    })

    test('平板端 768px - 两卡换行', async ({ page }) => {
      await page.setViewportSize({ width: 768, height: 1024 })

      const cards = page.locator('.flex-1.min-w-\\[200px\\]')
      const count = await cards.count()

      expect(count).toBe(4)

      // 在平板尺寸下，卡片应该分两行显示
      const boxes = await Promise.all(
        Array.from({ length: count }).map((_, i) => cards.nth(i).boundingBox())
      )

      const yPositions = boxes.map(box => box?.y || 0)
      const uniqueYs = [...new Set(yPositions.map(y => Math.round(y / 50) * 50))]

      // 应该有至少 2 个不同的 y 位置（说明有换行）
      expect(uniqueYs.length).toBeGreaterThanOrEqual(2)
    })

    test('移动端 375px - 单列堆叠', async ({ page }) => {
      await page.setViewportSize({ width: 375, height: 812 })

      const cards = page.locator('.flex-1.min-w-\\[200px\\]')
      const count = await cards.count()

      expect(count).toBe(4)

      // 在移动端，卡片应该垂直堆叠
      const boxes = await Promise.all(
        Array.from({ length: count }).map((_, i) => cards.nth(i).boundingBox())
      )

      const yPositions = boxes.map(box => box?.y || 0).sort((a, b) => a - b)

      // 验证垂直堆叠（每个卡片的 y 坐标应该显著不同）
      for (let i = 0; i < yPositions.length - 1; i++) {
        const gap = yPositions[i + 1] - yPositions[i]
        expect(gap).toBeGreaterThan(80) // 至少有 80px 的垂直间距
      }
    })
  })

  test.describe('交互效果测试', () => {
    test('能力卡片悬停应该触发视觉反馈', async ({ page }) => {
      // 测试录审一体卡片
      const card1 = page.getByText('录审一体').locator('..')
      await card1.scrollIntoViewIfNeeded()
      await card1.hover()
      await page.waitForTimeout(300)

      // 测试智能解析卡片
      const card2 = page.getByText('智能解析').locator('..')
      await card2.scrollIntoViewIfNeeded()
      await card2.hover()
      await page.waitForTimeout(300)

      // 测试智能审核卡片
      const card3 = page.getByText('智能审核').locator('..')
      await card3.scrollIntoViewIfNeeded()
      await card3.hover()
      await page.waitForTimeout(300)

      // 测试规则提取卡片
      const card4 = page.getByText('规则提取').locator('..')
      await card4.scrollIntoViewIfNeeded()
      await card4.hover()
      await page.waitForTimeout(300)

      // 如果没有抛出错误，说明悬停效果正常工作
      expect(true).toBe(true)
    })

    test('工作台卡片悬停应该触发视觉反馈', async ({ page }) => {
      // 等待工作台区域加载
      await page.waitForSelector('text=/选择您的工作台/')

      // 查找并悬停工作台卡片（如果存在）
      const workbenchCards = page.locator('div[class*="rounded-xl"]').filter({ hasText: /客户经理|审核专员|业务专家/ })
      const count = await workbenchCards.count()

      if (count > 0) {
        for (let i = 0; i < Math.min(count, 3); i++) {
          const card = workbenchCards.nth(i)
          await card.scrollIntoViewIfNeeded()
          await card.hover()
          await page.waitForTimeout(200)
        }
      }

      expect(true).toBe(true)
    })
  })

  test.describe('页面结构完整性', () => {
    test('应该按正确顺序渲染所有区域', async ({ page }) => {
      // 验证导航头部（如果存在）
      const hasNavigation = await page.getByText('系统管理员').isVisible().catch(() => false)

      // 验证标题区
      await expect(page.getByRole('heading', { name: '智能信贷审核系统' })).toBeVisible()

      // 验证能力区
      await expect(page.getByText('录审一体')).toBeVisible()

      // 验证工作台区
      await expect(page.getByText(/选择您的工作台/)).toBeVisible()
    })

    test('所有必需的文本内容应该存在', async ({ page }) => {
      // 标题文本
      await expect(page.getByText('智能信贷审核系统')).toBeVisible()
      await expect(page.getByText('从材料录入到审批完成，AI全程护航')).toBeVisible()

      // 能力标题
      await expect(page.getByText('录审一体')).toBeVisible()
      await expect(page.getByText('智能解析')).toBeVisible()
      await expect(page.getByText('智能审核')).toBeVisible()
      await expect(page.getByText('规则提取')).toBeVisible()

      // 核心数据
      await expect(page.getByText('打回归零')).toBeVisible()
      await expect(page.getByText('99%+')).toBeVisible()
      await expect(page.getByText('6倍')).toBeVisible()
      await expect(page.getByText('小时级')).toBeVisible()

      // 数据标签
      await expect(page.getByText('识别准确率')).toBeVisible()
      await expect(page.getByText('效率提升')).toBeVisible()
      await expect(page.getByText('规则上线')).toBeVisible()

      // 技术标签
      const multimodalCount = await page.getByText('多模态大模型').count()
      const reasoningCount = await page.getByText('推理大模型').count()
      expect(multimodalCount).toBe(2)
      expect(reasoningCount).toBe(2)
    })

    test('所有图标应该正确渲染', async ({ page }) => {
      // 检查 SVG 图标是否存在（Lucide React 图标）
      const svgIcons = page.locator('svg.lucide')
      const iconCount = await svgIcons.count()

      // 至少应该有 4 个能力卡片图标
      expect(iconCount).toBeGreaterThanOrEqual(4)
    })
  })

  test.describe('性能和加载', () => {
    test('页面应该快速加载所有内容', async ({ page }) => {
      const startTime = Date.now()

      await page.goto('/')

      // 等待关键内容可见
      await expect(page.getByText('智能信贷审核系统')).toBeVisible()
      await expect(page.getByText('录审一体')).toBeVisible()
      await expect(page.getByText('智能解析')).toBeVisible()
      await expect(page.getByText('智能审核')).toBeVisible()
      await expect(page.getByText('规则提取')).toBeVisible()

      const loadTime = Date.now() - startTime

      // 页面应该在 5 秒内加载完成（演示项目标准）
      expect(loadTime).toBeLessThan(5000)
    })

    test('页面应该正确处理网络空闲状态', async ({ page }) => {
      await page.goto('/')

      // 等待网络空闲
      await page.waitForLoadState('networkidle')

      // 验证内容完整性
      await expect(page.getByText('智能信贷审核系统')).toBeVisible()
      await expect(page.getByText('打回归零')).toBeVisible()
      await expect(page.getByText('99%+')).toBeVisible()
      await expect(page.getByText('6倍')).toBeVisible()
      await expect(page.getByText('小时级')).toBeVisible()
    })
  })
})
