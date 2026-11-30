import { test, expect } from '@playwright/test';

/**
 * 设计优化验证测试
 * 验证配色方案、字体系统、组件样式等
 */
test.describe('设计优化验证', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/');
  });

  test('首页 - 验证页面加载和标题', async ({ page }) => {
    // 验证页面标题
    await expect(page).toHaveTitle(/智能信贷审核系统/);

    // 验证系统名称显示
    await expect(page.locator('h1')).toContainText('智能信贷审核系统');

    // 验证英文副标题
    await expect(page.getByText('AI-Powered Credit Review')).toBeVisible();
  });

  test('Header - 验证导航栏样式', async ({ page }) => {
    const header = page.locator('header');

    // 验证导航栏存在
    await expect(header).toBeVisible();

    // 验证 Logo 区域
    const logo = header.locator('div').filter({ hasText: '智审' }).first();
    await expect(logo).toBeVisible();

    // 验证 Logo 样式 - 应该有渐变背景
    const logoBox = await logo.boundingBox();
    expect(logoBox).toBeTruthy();
    expect(logoBox!.width).toBeGreaterThan(30);
    expect(logoBox!.height).toBeGreaterThan(30);
  });

  test('字体系统 - 验证 Inter 字体加载', async ({ page }) => {
    // 等待字体加载
    await page.waitForLoadState('networkidle');

    // 检查 body 元素的字体
    const bodyFont = await page.locator('body').evaluate(el => {
      return window.getComputedStyle(el).fontFamily;
    });

    // 验证使用了 Inter 字体或系统字体栈包含 Inter
    expect(bodyFont.toLowerCase()).toContain('inter');
  });

  test('统计卡片 - 验证样式和配色', async ({ page }) => {
    // 等待统计卡片加载
    await page.waitForSelector('[data-testid="stat-card-review"]', { timeout: 5000 });

    const cards = page.locator('[data-testid^="stat-card-"]');
    const count = await cards.count();

    // 应该有 4 个统计卡片
    expect(count).toBe(4);

    // 验证第一个卡片
    const firstCard = cards.first();
    await expect(firstCard).toBeVisible();

    // 验证卡片内容
    await expect(firstCard.locator('.text-lg')).toBeVisible();
    await expect(firstCard.locator('.text-3xl')).toBeVisible();
  });

  test('配色方案 - 验证主色调应用', async ({ page }) => {
    // 验证主色元素（Logo 或按钮）
    const primaryElements = page.locator('[class*="text-primary"]');
    const count = await primaryElements.count();

    // 应该有使用主色的元素
    expect(count).toBeGreaterThan(0);

    // 检查主色颜色值（CSS 变量）
    const primaryColor = await page.locator('body').evaluate(el => {
      const styles = getComputedStyle(el);
      return styles.getPropertyValue('--primary');
    });

    // 验证主色定义存在
    expect(primaryColor).toBeTruthy();
  });

  test('深色模式 - 验证主题切换支持', async ({ page }) => {
    // 获取当前背景色
    const backgroundColor = await page.locator('body').evaluate(el => {
      return window.getComputedStyle(el).backgroundColor;
    });

    // Light mode 应该是浅色背景
    expect(backgroundColor).not.toBe('rgb(0, 0, 0)');
    expect(backgroundColor).not.toBe('rgb(15, 23, 42)');
  });

  test('响应式布局 - 验证移动端适配', async ({ page }) => {
    // 设置移动端视口
    await page.setViewportSize({ width: 375, height: 667 });

    // 等待页面重新渲染
    await page.waitForTimeout(500);

    // 验证导航栏仍然可见
    const header = page.locator('header');
    await expect(header).toBeVisible();

    // 验证内容区域
    const main = page.locator('main');
    await expect(main).toBeVisible();
  });

  test('侧边栏 - 验证导航菜单', async ({ page }) => {
    const sidebar = page.locator('aside');

    // 验证侧边栏存在
    await expect(sidebar).toBeVisible();

    // 验证菜单项存在
    const menuItems = sidebar.locator('a');
    const count = await menuItems.count();

    // 应该有多个菜单项
    expect(count).toBeGreaterThan(0);
  });

  test('角色切换器 - 验证功能存在', async ({ page }) => {
    // 查找角色切换按钮
    const roleSwitcher = page.locator('[data-testid="role-switcher-button"]');

    // 角色切换器应该存在
    await expect(roleSwitcher).toBeVisible();
  });

  test('通知系统 - 验证通知按钮', async ({ page }) => {
    // 查找通知按钮
    const notificationButton = page.locator('[data-testid="notification-button"]');

    // 通知按钮应该存在
    await expect(notificationButton).toBeVisible();
  });

  test('性能 - 验证页面加载性能', async ({ page }) => {
    const metrics = await page.evaluate(() => {
      const navigation = performance.getEntriesByType('navigation')[0] as PerformanceNavigationTiming;
      return {
        domContentLoaded: Math.round(navigation.domContentLoadedEventEnd - navigation.domContentLoadedEventStart),
        loadComplete: Math.round(navigation.loadEventEnd - navigation.loadEventStart),
        domInteractive: Math.round(navigation.domInteractive - navigation.fetchStart),
      };
    });

    // DOM 内容加载应该在 3 秒内完成
    expect(metrics.domContentLoaded).toBeLessThan(3000);

    // DOM 交互应该在 5 秒内完成
    expect(metrics.domInteractive).toBeLessThan(5000);

    console.log('性能指标:', metrics);
  });

  test('可访问性 - 验证页面结构', async ({ page }) => {
    // 验证主标题存在（h1）
    const h1 = page.locator('h1');
    await expect(h1).toBeVisible();

    // 验证 landmark 元素
    const main = page.locator('main');
    await expect(main).toBeVisible();

    const nav = page.locator('nav, [role="navigation"]');
    await expect(nav).toBeVisible();
  });

  test('颜色对比度 - 验证文本可读性', async ({ page }) => {
    // 检查标题的对比度
    const title = page.locator('h1').first();

    const titleColor = await title.evaluate(el => {
      return window.getComputedStyle(el).color;
    });

    // 验证标题不是浅灰色（应该有足够的对比度）
    expect(titleColor).not.toBe('rgb(156, 163, 175)'); // gray-400
    expect(titleColor).not.toBe('rgb(203, 213, 225)'); // gray-300
  });
});

test.describe('设计优化截图对比', () => {
  test('首页截图 - 完整页面', async ({ page }) => {
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    // 全页截图
    await page.screenshot({
      path: 'test-results/screenshots/homepage-full.png',
      fullPage: true,
    });
  });

  test('首页截图 - 视口区域', async ({ page }) => {
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    // 视口截图
    await page.screenshot({
      path: 'test-results/screenshots/homepage-viewport.png',
    });
  });

  test('Header 截图', async ({ page }) => {
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    const header = page.locator('header');
    await header.screenshot({
      path: 'test-results/screenshots/header.png',
    });
  });

  test('统计卡片截图', async ({ page }) => {
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    const statCards = page.locator('.grid').filter({ hasText: '已审核' }).first();
    await statCards.screenshot({
      path: 'test-results/screenshots/stat-cards.png',
    });
  });

  test('移动端截图 - 小屏幕', async ({ page }) => {
    await page.setViewportSize({ width: 375, height: 667 });
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    await page.screenshot({
      path: 'test-results/screenshots/mobile-375.png',
      fullPage: true,
    });
  });

  test('平板截图 - 中等屏幕', async ({ page }) => {
    await page.setViewportSize({ width: 768, height: 1024 });
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    await page.screenshot({
      path: 'test-results/screenshots/tablet-768.png',
      fullPage: true,
    });
  });
});

test.describe('交互测试', () => {
  test('统计卡片 Hover 效果', async ({ page }) => {
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    const card = page.locator('[data-testid="stat-card-review"]');
    await expect(card).toBeVisible();

    // Hover 前截图
    await card.screenshot({ path: 'test-results/screenshots/card-before-hover.png' });

    // 执行 hover
    await card.hover();

    // 等待动画
    await page.waitForTimeout(300);

    // Hover 后截图
    await card.screenshot({ path: 'test-results/screenshots/card-after-hover.png' });
  });

  test('角色切换器交互', async ({ page }) => {
    await page.goto('/');
    await page.waitForLoadState('networkidle');

    const roleSwitcherButton = page.locator('[data-testid="role-switcher-button"]');
    await expect(roleSwitcherButton).toBeVisible();

    // 打开角色切换器
    await roleSwitcherButton.click();

    // 等待下拉菜单出现
    await page.waitForTimeout(200);

    // 验证角色选项可见
    await expect(page.locator('[role="option"]')).toHaveCount(4);
  });
});
