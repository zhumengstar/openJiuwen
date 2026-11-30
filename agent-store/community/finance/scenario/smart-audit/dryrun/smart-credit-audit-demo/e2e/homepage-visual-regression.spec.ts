import { test, expect } from '@playwright/test'

test.describe('首页视觉回归测试', () => {
  test('桌面端完整页面快照 - 1440x900', async ({ page }) => {
    await page.goto('/')
    await page.setViewportSize({ width: 1440, height: 900 })

    // 等待所有内容加载
    await page.waitForLoadState('networkidle')

    // 等待关键内容渲染
    await page.waitForSelector('text=智能信贷审核系统')
    await page.waitForSelector('text=录审一体')
    await page.waitForSelector('text=智能解析')
    await page.waitForSelector('text=智能审核')
    await page.waitForSelector('text=规则提取')

    // 额外等待确保所有动画完成
    await page.waitForTimeout(500)

    await expect(page).toHaveScreenshot('homepage-desktop-1440x900.png', {
      fullPage: true,
      animations: 'disabled',
    })
  })

  test('平板端完整页面快照 - 768x1024', async ({ page }) => {
    await page.goto('/')
    await page.setViewportSize({ width: 768, height: 1024 })

    await page.waitForLoadState('networkidle')
    await page.waitForSelector('text=智能信贷审核系统')
    await page.waitForTimeout(500)

    await expect(page).toHaveScreenshot('homepage-tablet-768x1024.png', {
      fullPage: true,
      animations: 'disabled',
    })
  })

  test('移动端完整页面快照 - 375x812', async ({ page }) => {
    await page.goto('/')
    await page.setViewportSize({ width: 375, height: 812 })

    await page.waitForLoadState('networkidle')
    await page.waitForSelector('text=智能信贷审核系统')
    await page.waitForTimeout(500)

    await expect(page).toHaveScreenshot('homepage-mobile-375x812.png', {
      fullPage: true,
      animations: 'disabled',
    })
  })

  test('能力卡片区域快照', async ({ page }) => {
    await page.goto('/')
    await page.setViewportSize({ width: 1440, height: 900 })

    // 等待页面加载
    await page.waitForLoadState('networkidle')
    await page.waitForSelector('text=录审一体')

    // 定位能力卡片区域（包含所有四个卡片的父容器）
    const highlightsSection = page.locator('section').filter({ hasText: '录审一体' }).first()
    await highlightsSection.scrollIntoViewIfNeeded()
    await page.waitForTimeout(300)

    await expect(highlightsSection).toHaveScreenshot('highlights-section.png', {
      animations: 'disabled',
    })
  })

  test('单个能力卡片快照 - 录审一体', async ({ page }) => {
    await page.goto('/')
    await page.setViewportSize({ width: 1440, height: 900 })

    await page.waitForLoadState('networkidle')
    await page.waitForSelector('text=录审一体')

    // 定位单个能力卡片
    const card = page.locator('.flex-1.min-w-\\[200px\\].max-w-\\[280px\\]').filter({ hasText: '录审一体' }).first()
    await card.scrollIntoViewIfNeeded()
    await page.waitForTimeout(300)

    await expect(card).toHaveScreenshot('highlight-card-录审一体.png', {
      animations: 'disabled',
    })
  })

  test('单个能力卡片快照 - 智能解析', async ({ page }) => {
    await page.goto('/')
    await page.setViewportSize({ width: 1440, height: 900 })

    await page.waitForLoadState('networkidle')
    await page.waitForSelector('text=智能解析')

    const card = page.locator('.flex-1.min-w-\\[200px\\].max-w-\\[280px\\]').filter({ hasText: '智能解析' }).first()
    await card.scrollIntoViewIfNeeded()
    await page.waitForTimeout(300)

    await expect(card).toHaveScreenshot('highlight-card-智能解析.png', {
      animations: 'disabled',
    })
  })

  test('单个能力卡片快照 - 智能审核', async ({ page }) => {
    await page.goto('/')
    await page.setViewportSize({ width: 1440, height: 900 })

    await page.waitForLoadState('networkidle')
    await page.waitForSelector('text=智能审核')

    const card = page.locator('.flex-1.min-w-\\[200px\\].max-w-\\[280px\\]').filter({ hasText: '智能审核' }).first()
    await card.scrollIntoViewIfNeeded()
    await page.waitForTimeout(300)

    await expect(card).toHaveScreenshot('highlight-card-智能审核.png', {
      animations: 'disabled',
    })
  })

  test('单个能力卡片快照 - 规则提取', async ({ page }) => {
    await page.goto('/')
    await page.setViewportSize({ width: 1440, height: 900 })

    await page.waitForLoadState('networkidle')
    await page.waitForSelector('text=规则提取')

    const card = page.locator('.flex-1.min-w-\\[200px\\].max-w-\\[280px\\]').filter({ hasText: '规则提取' }).first()
    await card.scrollIntoViewIfNeeded()
    await page.waitForTimeout(300)

    await expect(card).toHaveScreenshot('highlight-card-规则提取.png', {
      animations: 'disabled',
    })
  })

  test('能力卡片悬停状态快照 - 录审一体', async ({ page }) => {
    await page.goto('/')
    await page.setViewportSize({ width: 1440, height: 900 })

    await page.waitForLoadState('networkidle')
    await page.waitForSelector('text=录审一体')

    const card = page.locator('.flex-1.min-w-\\[200px\\].max-w-\\[280px\\]').filter({ hasText: '录审一体' }).first()
    await card.scrollIntoViewIfNeeded()

    // 悬停在卡片上
    await card.hover()

    // 等待悬停动画完成（duration-200 = 200ms）
    await page.waitForTimeout(300)

    await expect(card).toHaveScreenshot('highlight-card-录审一体-hover.png')
  })

  test('能力卡片悬停状态快照 - 智能解析', async ({ page }) => {
    await page.goto('/')
    await page.setViewportSize({ width: 1440, height: 900 })

    await page.waitForLoadState('networkidle')
    await page.waitForSelector('text=智能解析')

    const card = page.locator('.flex-1.min-w-\\[200px\\].max-w-\\[280px\\]').filter({ hasText: '智能解析' }).first()
    await card.scrollIntoViewIfNeeded()
    await card.hover()
    await page.waitForTimeout(300)

    await expect(card).toHaveScreenshot('highlight-card-智能解析-hover.png')
  })

  test('标题区域快照', async ({ page }) => {
    await page.goto('/')
    await page.setViewportSize({ width: 1440, height: 900 })

    await page.waitForLoadState('networkidle')
    await page.waitForSelector('text=智能信贷审核系统')

    // 定位标题区域
    const titleSection = page.locator('section').filter({ hasText: '智能信贷审核系统' }).first()
    await titleSection.scrollIntoViewIfNeeded()
    await page.waitForTimeout(300)

    await expect(titleSection).toHaveScreenshot('title-section.png', {
      animations: 'disabled',
    })
  })

  test('系统管理员徽章快照', async ({ page }) => {
    await page.goto('/')
    await page.setViewportSize({ width: 1440, height: 900 })

    await page.waitForLoadState('networkidle')
    await page.waitForSelector('text=系统管理员')

    // 定位系统管理员徽章
    const adminBadge = page.locator('div').filter({ hasText: '系统管理员' }).first()
    await page.waitForTimeout(300)

    await expect(adminBadge).toHaveScreenshot('admin-badge.png', {
      animations: 'disabled',
    })
  })

  test('工作台卡片区域快照', async ({ page }) => {
    await page.goto('/')
    await page.setViewportSize({ width: 1440, height: 900 })

    await page.waitForLoadState('networkidle')

    // 滚动到工作台区域
    const systemCardsSection = page.locator('section').filter({ hasText: '选择您的工作台' })
    await systemCardsSection.scrollIntoViewIfNeeded()
    await page.waitForTimeout(300)

    await expect(systemCardsSection).toHaveScreenshot('system-cards-section.png', {
      animations: 'disabled',
    })
  })

  test.describe('响应式布局快照对比', () => {
    const viewports = [
      { name: 'desktop-large', width: 1920, height: 1080 },
      { name: 'desktop-medium', width: 1366, height: 768 },
      { name: 'tablet-landscape', width: 1024, height: 768 },
      { name: 'tablet-portrait', width: 768, height: 1024 },
      { name: 'mobile-large', width: 414, height: 896 },
      { name: 'mobile-medium', width: 375, height: 667 },
    ]

    for (const viewport of viewports) {
      test(`响应式快照 - ${viewport.name} (${viewport.width}x${viewport.height})`, async ({ page }) => {
        await page.goto('/')
        await page.setViewportSize({ width: viewport.width, height: viewport.height })

        await page.waitForLoadState('networkidle')
        await page.waitForSelector('text=智能信贷审核系统')
        await page.waitForTimeout(500)

        await expect(page).toHaveScreenshot(`responsive-${viewport.name}-${viewport.width}x${viewport.height}.png`, {
          fullPage: true,
          animations: 'disabled',
        })
      })
    }
  })

  test.describe('组件交互状态快照', () => {
    test('所有能力卡片同时悬停 - 视觉对比', async ({ page }) => {
      await page.goto('/')
      await page.setViewportSize({ width: 1440, height: 900 })

      await page.waitForLoadState('networkidle')
      await page.waitForSelector('text=录审一体')

      // 获取能力卡片区域
      const highlightsSection = page.locator('section').filter({ hasText: '录审一体' }).first()
      await highlightsSection.scrollIntoViewIfNeeded()

      // 悬停在第二个卡片上（智能解析）
      const secondCard = page.locator('.flex-1.min-w-\\[200px\\].max-w-\\[280px\\]').filter({ hasText: '智能解析' }).first()
      await secondCard.hover()
      await page.waitForTimeout(300)

      await expect(highlightsSection).toHaveScreenshot('highlights-section-with-hover.png')
    })

    test('工作台卡片悬停状态', async ({ page }) => {
      await page.goto('/')
      await page.setViewportSize({ width: 1440, height: 900 })

      await page.waitForLoadState('networkidle')

      // 滚动到工作台区域
      const systemCardsSection = page.locator('section').filter({ hasText: '选择您的工作台' })
      await systemCardsSection.scrollIntoViewIfNeeded()

      // 悬停在第一个工作台卡片上
      const firstCard = systemCardsSection.locator('.rounded-xl').first()
      await firstCard.hover()
      await page.waitForTimeout(300)

      await expect(systemCardsSection).toHaveScreenshot('system-cards-with-hover.png')
    })
  })

  test.describe('深色模式快照（如果支持）', () => {
    test('桌面端深色模式完整页面', async ({ page }) => {
      await page.goto('/')
      await page.setViewportSize({ width: 1440, height: 900 })

      // 尝试切换到深色模式
      await page.emulateMedia({ colorScheme: 'dark' })

      await page.waitForLoadState('networkidle')
      await page.waitForSelector('text=智能信贷审核系统')
      await page.waitForTimeout(500)

      await expect(page).toHaveScreenshot('homepage-desktop-dark-mode.png', {
        fullPage: true,
        animations: 'disabled',
      })
    })

    test('能力卡片区域深色模式', async ({ page }) => {
      await page.goto('/')
      await page.setViewportSize({ width: 1440, height: 900 })

      await page.emulateMedia({ colorScheme: 'dark' })

      await page.waitForLoadState('networkidle')
      await page.waitForSelector('text=录审一体')

      const highlightsSection = page.locator('section').filter({ hasText: '录审一体' }).first()
      await highlightsSection.scrollIntoViewIfNeeded()
      await page.waitForTimeout(300)

      await expect(highlightsSection).toHaveScreenshot('highlights-section-dark-mode.png', {
        animations: 'disabled',
      })
    })
  })

  test.describe('滚动状态快照', () => {
    test('页面中部滚动位置', async ({ page }) => {
      await page.goto('/')
      await page.setViewportSize({ width: 1440, height: 900 })

      await page.waitForLoadState('networkidle')
      await page.waitForSelector('text=录审一体')

      // 滚动到能力卡片区域
      const highlightsSection = page.locator('section').filter({ hasText: '录审一体' }).first()
      await highlightsSection.scrollIntoViewIfNeeded()
      await page.waitForTimeout(300)

      await expect(page).toHaveScreenshot('homepage-scrolled-to-highlights.png', {
        animations: 'disabled',
      })
    })

    test('页面底部滚动位置', async ({ page }) => {
      await page.goto('/')
      await page.setViewportSize({ width: 1440, height: 900 })

      await page.waitForLoadState('networkidle')

      // 滚动到页面底部
      await page.evaluate(() => window.scrollTo(0, document.body.scrollHeight))
      await page.waitForTimeout(300)

      await expect(page).toHaveScreenshot('homepage-scrolled-to-bottom.png', {
        animations: 'disabled',
      })
    })
  })
})
