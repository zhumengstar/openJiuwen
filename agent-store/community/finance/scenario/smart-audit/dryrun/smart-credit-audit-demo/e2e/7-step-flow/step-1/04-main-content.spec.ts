import { test, expect } from '@playwright/test';

test.describe('步骤1.4：主内容区详细规格验证', () => {
  test.beforeEach(async ({ page }) => {
    // 设置视口为1920x1080
    await page.setViewportSize({ width: 1920, height: 1080 });
    // 导航到首页
    await page.goto('/');
  });

  test('应该验证主内容区容器宽度为calc(100vw - 256px)', async ({ page }) => {
    const main = page.locator('main');
    await expect(main).toBeVisible();

    const mainBox = await main.boundingBox();
    // 主内容区宽度应为视口宽度减去侧边栏宽度256px
    const expectedWidth = 1920 - 256;
    expect(mainBox?.width).toBeCloseTo(expectedWidth, 10);
  });

  test('应该验证主内容区高度为calc(100vh - 64px)', async ({ page }) => {
    const main = page.locator('main');
    await expect(main).toBeVisible();

    const mainBox = await main.boundingBox();
    // 主内容区高度应为视口高度减去顶部导航栏高度64px
    const expectedHeight = 1080 - 64;
    expect(mainBox?.height).toBeCloseTo(expectedHeight, 10);
  });

  test('应该验证主内容区padding为32px', async ({ page }) => {
    const main = page.locator('main');

    const padding = await main.evaluate(el => {
      const style = window.getComputedStyle(el);
      return {
        top: style.paddingTop,
        right: style.paddingRight,
        bottom: style.paddingBottom,
        left: style.paddingLeft,
      };
    });

    // 验证所有方向的padding都是32px
    expect(padding.top).toBe('32px');
    expect(padding.right).toBe('32px');
    expect(padding.bottom).toBe('32px');
    expect(padding.left).toBe('32px');
  });

  test('应该验证主内容区背景色为gray-50（#f9fafb）', async ({ page }) => {
    const main = page.locator('main');

    const backgroundColor = await main.evaluate(el => {
      return window.getComputedStyle(el).backgroundColor;
    });

    // rgb(249, 250, 251) 是 #f9fafb
    expect(backgroundColor).toBe('rgb(249, 250, 251)');
  });

  test('应该验证页面标题"工作台"显示正确', async ({ page }) => {
    // 验证标题文本
    const title = page.locator('h1, h2').filter({ hasText: '工作台' }).first();
    await expect(title).toBeVisible();
    await expect(title).toHaveText('工作台');
  });

  test('应该验证页面标题样式（24px, bold, gray-900）', async ({ page }) => {
    const title = page.locator('h1, h2').filter({ hasText: '工作台' }).first();
    await expect(title).toBeVisible();

    const styles = await title.evaluate(el => {
      const style = window.getComputedStyle(el);
      return {
        fontSize: style.fontSize,
        fontWeight: style.fontWeight,
        color: style.color,
      };
    });

    // 验证字体大小为24px
    expect(styles.fontSize).toBe('24px');

    // 验证字体粗细为700（bold）
    expect(['700', 'bold']).toContain(styles.fontWeight);

    // 验证颜色为gray-900（#111827 = rgb(17, 24, 39)）
    expect(styles.color).toBe('rgb(17, 24, 39)');
  });
});
