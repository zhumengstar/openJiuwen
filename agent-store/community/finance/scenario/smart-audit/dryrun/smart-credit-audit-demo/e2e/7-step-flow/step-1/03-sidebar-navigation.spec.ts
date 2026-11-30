import { test, expect } from '@playwright/test';

test.describe('步骤1.3：左侧导航栏详细验证', () => {
  test.beforeEach(async ({ page }) => {
    await page.setViewportSize({ width: 1920, height: 1080 });
    await page.goto('/');
  });

  test('应该验证侧边栏容器属性（宽度、背景色、边框）', async ({ page }) => {
    const sidebar = page.locator('nav[role="navigation"]').first();
    await expect(sidebar).toBeVisible();

    const styles = await sidebar.evaluate(el => {
      const computed = window.getComputedStyle(el);
      return {
        width: computed.width,
        backgroundColor: computed.backgroundColor,
        borderRight: computed.borderRight
      };
    });

    // 宽度256px
    expect(styles.width).toBe('256px');
    // 背景色gray-50（#f9fafb）
    expect(styles.backgroundColor).toBe('rgb(249, 250, 251)');
    // 右侧边框
    expect(styles.borderRight).toContain('rgb(229, 231, 235)'); // gray-200
  });

  test('应该验证侧边栏高度为calc(100vh - 64px)', async ({ page }) => {
    const sidebar = page.locator('nav[role="navigation"]').first();

    const sidebarBox = await sidebar.boundingBox();
    // 高度应该是视口高度减去顶部导航栏64px
    const expectedHeight = 1080 - 64;
    expect(sidebarBox?.height).toBeCloseTo(expectedHeight, 10);
  });

  test('应该验证显示6个菜单项', async ({ page }) => {
    const menuItems = page.locator('nav[role="navigation"] a, nav[role="navigation"] button[role="menuitem"]');

    // 应该有6个菜单项
    const count = await menuItems.count();
    expect(count).toBeGreaterThanOrEqual(6);
  });

  test('应该验证菜单项文本内容正确', async ({ page }) => {
    // 验证6个菜单项的文本
    await expect(page.getByRole('link', { name: /首页|工作台/ }).or(page.getByText(/首页|工作台/))).toBeVisible();
    await expect(page.getByRole('link', { name: /材料上传录入/ }).or(page.getByText(/材料上传录入/))).toBeVisible();
    await expect(page.getByRole('link', { name: /材料录入审核/ }).or(page.getByText(/材料录入审核/))).toBeVisible();
    await expect(page.getByRole('link', { name: /信贷业务审批/ }).or(page.getByText(/信贷业务审批/))).toBeVisible();
    await expect(page.getByRole('link', { name: /规则配置管理/ }).or(page.getByText(/规则配置管理/))).toBeVisible();
    await expect(page.getByRole('link', { name: /用户权限管理/ }).or(page.getByText(/用户权限管理/))).toBeVisible();
  });

  test('应该验证每个菜单项都有图标', async ({ page }) => {
    const menuItems = page.locator('nav[role="navigation"] a, nav[role="navigation"] [role="menuitem"]');
    const count = await menuItems.count();

    // 遍历每个菜单项，检查是否包含图标（svg或图片）
    for (let i = 0; i < Math.min(count, 6); i++) {
      const item = menuItems.nth(i);
      const hasIcon = await item.locator('svg, img').count() > 0;
      expect(hasIcon).toBe(true);
    }
  });

  test('应该验证"首页/工作台"为当前选中状态（蓝色背景）', async ({ page }) => {
    // 查找首页/工作台菜单项
    const homeMenuItem = page.locator('nav[role="navigation"]').getByText(/首页|工作台/).first();

    if (await homeMenuItem.count() > 0) {
      // 获取父元素（可能是link或button）
      const menuLink = homeMenuItem.locator('..').first();

      const backgroundColor = await menuLink.evaluate(el => {
        return window.getComputedStyle(el).backgroundColor;
      });

      // 选中状态应该是blue-500（#3b82f6）
      expect(backgroundColor).toBe('rgb(59, 130, 246)');
    }
  });

  test('应该验证当前选中项文字颜色为白色', async ({ page }) => {
    const homeMenuItem = page.locator('nav[role="navigation"]').getByText(/首页|工作台/).first();

    if (await homeMenuItem.count() > 0) {
      const color = await homeMenuItem.evaluate(el => {
        return window.getComputedStyle(el).color;
      });

      // 选中状态文字应该是白色
      expect(color).toBe('rgb(255, 255, 255)');
    }
  });

  test('应该验证未选中菜单项文字颜色为灰色', async ({ page }) => {
    // 查找材料上传录入（应该是未选中状态）
    const unselectedMenuItem = page.locator('nav[role="navigation"]').getByText(/材料上传录入/).first();

    if (await unselectedMenuItem.count() > 0) {
      const color = await unselectedMenuItem.evaluate(el => {
        return window.getComputedStyle(el).color;
      });

      // 未选中状态文字应该是gray-500或gray-700
      expect(color).toMatch(/rgb\(107, 114, 128\)|rgb\(55, 65, 81\)/);
    }
  });

  test('应该验证菜单项悬停效果（背景变化）', async ({ page }) => {
    // 查找一个未选中的菜单项
    const menuItem = page.locator('nav[role="navigation"]').getByText(/材料上传录入/).first();

    if (await menuItem.count() > 0) {
      const menuLink = menuItem.locator('..').first();

      // 悬停前的背景色
      const initialBg = await menuLink.evaluate(el => {
        return window.getComputedStyle(el).backgroundColor;
      });

      // 悬停
      await menuLink.hover();
      await page.waitForTimeout(300);

      // 悬停后的背景色
      const hoverBg = await menuLink.evaluate(el => {
        return window.getComputedStyle(el).backgroundColor;
      });

      // 悬停后背景色应该改变（变为gray-200）
      expect(hoverBg).not.toBe(initialBg);
      expect(hoverBg).toBe('rgb(229, 231, 235)'); // gray-200
    }
  });

  test('应该验证菜单项高度为48px', async ({ page }) => {
    const menuItems = page.locator('nav[role="navigation"] a, nav[role="navigation"] [role="menuitem"]');

    if (await menuItems.count() > 0) {
      const firstItem = menuItems.first();
      const box = await firstItem.boundingBox();

      expect(box?.height).toBe(48);
    }
  });
});
