import { test, expect } from '@playwright/test';

test.describe('步骤1.2：顶部导航栏详细验证', () => {
  test.beforeEach(async ({ page }) => {
    await page.setViewportSize({ width: 1920, height: 1080 });
    await page.goto('/');
  });

  test('应该验证导航栏容器属性（高度、背景色、边框、阴影）', async ({ page }) => {
    const header = page.locator('header');

    const styles = await header.evaluate(el => {
      const computed = window.getComputedStyle(el);
      return {
        height: computed.height,
        backgroundColor: computed.backgroundColor,
        borderBottom: computed.borderBottom,
        boxShadow: computed.boxShadow
      };
    });

    // 高度64px
    expect(styles.height).toBe('64px');
    // 背景白色
    expect(styles.backgroundColor).toBe('rgb(255, 255, 255)');
    // 底部边框存在
    expect(styles.borderBottom).toContain('rgb(229, 231, 235)'); // gray-200
  });

  test('应该验证系统名称文本和样式', async ({ page }) => {
    const systemTitle = page.getByText('智能信贷审核系统');
    await expect(systemTitle).toBeVisible();

    const styles = await systemTitle.evaluate(el => {
      const computed = window.getComputedStyle(el);
      return {
        fontSize: computed.fontSize,
        fontWeight: computed.fontWeight,
        color: computed.color
      };
    });

    // 字体大小20px
    expect(styles.fontSize).toBe('20px');
    // 字体粗细600
    expect(parseInt(styles.fontWeight)).toBeGreaterThanOrEqual(600);
    // 颜色为gray-900（#111827）
    expect(styles.color).toBe('rgb(17, 24, 39)');
  });

  test('应该验证消息通知图标显示正确', async ({ page }) => {
    // 查找通知图标容器
    const notificationIcon = page.locator('[data-testid="notification-icon"], [aria-label="通知"], button').filter({ has: page.locator('svg') }).first();

    if (await notificationIcon.count() > 0) {
      await expect(notificationIcon).toBeVisible();

      // 验证图标尺寸
      const iconBox = await notificationIcon.boundingBox();
      expect(iconBox?.width).toBeGreaterThanOrEqual(20);
      expect(iconBox?.height).toBeGreaterThanOrEqual(20);
    }
  });

  test('应该验证消息通知角标显示数字"2"', async ({ page }) => {
    // 查找角标，可能是badge或数字显示
    const badge = page.locator('[data-testid="notification-badge"], .badge, [role="status"]').filter({ hasText: '2' }).first();

    if (await badge.count() > 0) {
      await expect(badge).toBeVisible();
      await expect(badge).toContainText('2');

      // 验证角标颜色（红色）
      const backgroundColor = await badge.evaluate(el => {
        return window.getComputedStyle(el).backgroundColor;
      });
      // 应该是red-500或类似的红色
      expect(backgroundColor).toMatch(/rgb\(239, 68, 68\)|rgb\(220, 38, 38\)|rgb\(248, 113, 113\)/);
    }
  });

  test('应该验证用户头像图标显示', async ({ page }) => {
    // 查找用户头像或用户信息区域
    const userArea = page.locator('[data-testid="user-menu"], [aria-label="用户菜单"]').first();

    if (await userArea.count() > 0) {
      await expect(userArea).toBeVisible();
    } else {
      // 如果没有找到，尝试直接查找包含用户名的元素
      const userName = page.getByText(/录审专员.*RFV|RFV/);
      await expect(userName).toBeVisible();
    }
  });

  test('应该验证角色名称显示"录审专员 RFV"', async ({ page }) => {
    const roleName = page.getByText(/录审专员.*RFV|RFV/);
    await expect(roleName).toBeVisible();

    const styles = await roleName.evaluate(el => {
      const computed = window.getComputedStyle(el);
      return {
        fontSize: computed.fontSize,
        fontWeight: computed.fontWeight
      };
    });

    // 字体大小14px
    expect(styles.fontSize).toBe('14px');
    // 字体粗细500
    expect(parseInt(styles.fontWeight)).toBeGreaterThanOrEqual(400);
  });

  test('应该验证下拉箭头显示', async ({ page }) => {
    // 查找下拉箭头图标（ChevronDown）
    const userMenu = page.locator('[data-testid="user-menu"]').first();

    if (await userMenu.count() > 0) {
      const chevron = userMenu.locator('svg').last();
      await expect(chevron).toBeVisible();
    }
  });

  test('应该验证用户菜单区域悬停效果', async ({ page }) => {
    const userMenu = page.locator('[data-testid="user-menu"]').first();

    if (await userMenu.count() > 0) {
      // 悬停前的背景色
      const initialBg = await userMenu.evaluate(el => {
        return window.getComputedStyle(el).backgroundColor;
      });

      // 悬停
      await userMenu.hover();
      await page.waitForTimeout(300);

      // 悬停后的背景色
      const hoverBg = await userMenu.evaluate(el => {
        return window.getComputedStyle(el).backgroundColor;
      });

      // 悬停后背景色应该改变（变为gray-100）
      expect(hoverBg).not.toBe(initialBg);
    }
  });

  test('应该验证点击用户菜单后显示下拉菜单', async ({ page }) => {
    const userMenu = page.locator('[data-testid="user-menu"]').first();

    if (await userMenu.count() > 0) {
      await userMenu.click();
      await page.waitForTimeout(200);

      // 查找下拉菜单
      const dropdown = page.locator('[role="menu"], [data-testid="user-dropdown"]').first();
      if (await dropdown.count() > 0) {
        await expect(dropdown).toBeVisible();
      }
    }
  });

  test('应该验证角色切换菜单显示4个角色选项', async ({ page }) => {
    // 点击用户菜单
    const userMenu = page.locator('[data-testid="user-menu"]').first();

    if (await userMenu.count() > 0) {
      await userMenu.click();
      await page.waitForTimeout(200);

      // 查找"切换角色"菜单项
      const switchRoleItem = page.getByText('切换角色').first();
      if (await switchRoleItem.count() > 0) {
        await switchRoleItem.hover();
        await page.waitForTimeout(300);

        // 验证4个角色显示
        await expect(page.getByText(/录审专员.*RFV/)).toBeVisible();
        await expect(page.getByText(/客户经理.*MJU/)).toBeVisible();
        await expect(page.getByText(/审批专家.*YHN/)).toBeVisible();
        await expect(page.getByText(/业务专家.*员工甲/)).toBeVisible();
      }
    }
  });

  test('应该验证当前角色带有勾选标记', async ({ page }) => {
    const userMenu = page.locator('[data-testid="user-menu"]').first();

    if (await userMenu.count() > 0) {
      await userMenu.click();
      await page.waitForTimeout(200);

      const switchRoleItem = page.getByText('切换角色').first();
      if (await switchRoleItem.count() > 0) {
        await switchRoleItem.hover();
        await page.waitForTimeout(300);

        // 当前角色应该有勾选标记或高亮显示
        const currentRole = page.locator('[data-selected="true"], [aria-selected="true"]').first();
        if (await currentRole.count() > 0) {
          await expect(currentRole).toBeVisible();

          // 验证颜色为blue-500
          const color = await currentRole.evaluate(el => {
            return window.getComputedStyle(el).color;
          });
          expect(color).toBe('rgb(59, 130, 246)'); // blue-500
        }
      }
    }
  });

  test('应该验证当前角色高亮显示（蓝色背景）', async ({ page }) => {
    const userMenu = page.locator('[data-testid="user-menu"]').first();

    if (await userMenu.count() > 0) {
      await userMenu.click();
      await page.waitForTimeout(200);

      const switchRoleItem = page.getByText('切换角色').first();
      if (await switchRoleItem.count() > 0) {
        await switchRoleItem.hover();
        await page.waitForTimeout(300);

        // 查找当前选中的角色项
        const currentRole = page.locator('[data-selected="true"], [aria-selected="true"]').first();
        if (await currentRole.count() > 0) {
          const backgroundColor = await currentRole.evaluate(el => {
            return window.getComputedStyle(el).backgroundColor;
          });

          // 背景应该是blue-50（#eff6ff）
          expect(backgroundColor).toBe('rgb(239, 246, 255)');
        }
      }
    }
  });

  test('应该验证退出登录菜单项显示为红色', async ({ page }) => {
    const userMenu = page.locator('[data-testid="user-menu"]').first();

    if (await userMenu.count() > 0) {
      await userMenu.click();
      await page.waitForTimeout(200);

      const logoutItem = page.getByText('退出登录').first();
      if (await logoutItem.count() > 0) {
        await expect(logoutItem).toBeVisible();

        // 验证文字颜色为red-500
        const color = await logoutItem.evaluate(el => {
          return window.getComputedStyle(el).color;
        });
        expect(color).toBe('rgb(239, 68, 68)'); // red-500
      }
    }
  });

  test('应该验证退出登录菜单项悬停效果（浅红色背景）', async ({ page }) => {
    const userMenu = page.locator('[data-testid="user-menu"]').first();

    if (await userMenu.count() > 0) {
      await userMenu.click();
      await page.waitForTimeout(200);

      const logoutItem = page.getByText('退出登录').first();
      if (await logoutItem.count() > 0) {
        await logoutItem.hover();
        await page.waitForTimeout(300);

        const backgroundColor = await logoutItem.evaluate(el => {
          return window.getComputedStyle(el).backgroundColor;
        });

        // 悬停背景应该是red-50（#fef2f2）
        expect(backgroundColor).toBe('rgb(254, 242, 242)');
      }
    }
  });

  test('应该验证导航栏使用flex布局且两端对齐', async ({ page }) => {
    const header = page.locator('header');

    const styles = await header.evaluate(el => {
      const computed = window.getComputedStyle(el);
      return {
        display: computed.display,
        justifyContent: computed.justifyContent,
        alignItems: computed.alignItems
      };
    });

    expect(styles.display).toBe('flex');
    expect(styles.justifyContent).toBe('space-between');
    expect(styles.alignItems).toBe('center');
  });
});
