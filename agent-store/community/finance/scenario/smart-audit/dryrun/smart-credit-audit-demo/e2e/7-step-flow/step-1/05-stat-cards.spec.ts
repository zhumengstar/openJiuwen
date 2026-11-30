import { test, expect } from '@playwright/test';
import { expectCSS } from './helpers/assertions';

test.describe('步骤1.5：功能卡片区域详细规格验证', () => {
  test.beforeEach(async ({ page }) => {
    // 设置视口为1920x1080
    await page.setViewportSize({ width: 1920, height: 1080 });
    // 导航到首页
    await page.goto('/');
  });

  test('应该验证卡片容器为grid布局，4列等宽', async ({ page }) => {
    const cardContainer = page.locator('[data-testid="stat-cards"]').or(
      page.locator('main').locator('div').filter({ has: page.locator('[data-testid="stat-card"]') }).first()
    );
    await expect(cardContainer).toBeVisible();

    const display = await cardContainer.evaluate(el =>
      window.getComputedStyle(el).display
    );
    expect(display).toBe('grid');

    const gridTemplateColumns = await cardContainer.evaluate(el =>
      window.getComputedStyle(el).gridTemplateColumns
    );
    // 应该有4列，格式类似: "Xpx Xpx Xpx Xpx" 或 "repeat(4, 1fr)" 解析后的值
    const columns = gridTemplateColumns.split(' ');
    expect(columns.length).toBe(4);
  });

  test('应该验证卡片容器gap为24px', async ({ page }) => {
    const cardContainer = page.locator('[data-testid="stat-cards"]').or(
      page.locator('main').locator('div').filter({ has: page.locator('[data-testid="stat-card"]') }).first()
    );
    await expect(cardContainer).toBeVisible();

    const gap = await cardContainer.evaluate(el =>
      window.getComputedStyle(el).gap
    );
    expect(gap).toBe('24px');
  });

  test('应该显示4个功能卡片', async ({ page }) => {
    const cards = page.locator('[data-testid="stat-card"]');
    await expect(cards).toHaveCount(4);
  });

  test('应该验证每个卡片高度为160px', async ({ page }) => {
    const cards = page.locator('[data-testid="stat-card"]');
    const count = await cards.count();

    for (let i = 0; i < count; i++) {
      const card = cards.nth(i);
      const box = await card.boundingBox();
      expect(box?.height).toBe(160);
    }
  });

  test('应该验证卡片圆角为12px（rounded-xl）', async ({ page }) => {
    const card = page.locator('[data-testid="stat-card"]').first();
    await expect(card).toBeVisible();

    const borderRadius = await card.evaluate(el =>
      window.getComputedStyle(el).borderRadius
    );
    expect(borderRadius).toBe('12px');
  });

  test('应该验证卡片背景为白色', async ({ page }) => {
    const card = page.locator('[data-testid="stat-card"]').first();
    await expect(card).toBeVisible();

    const backgroundColor = await card.evaluate(el =>
      window.getComputedStyle(el).backgroundColor
    );
    expect(backgroundColor).toBe('rgb(255, 255, 255)');
  });

  test('应该验证卡片有阴影效果', async ({ page }) => {
    const card = page.locator('[data-testid="stat-card"]').first();
    await expect(card).toBeVisible();

    const boxShadow = await card.evaluate(el =>
      window.getComputedStyle(el).boxShadow
    );
    // 验证有阴影（不为none）
    expect(boxShadow).not.toBe('none');
  });

  test('应该验证第1个卡片：材料上传录入（客户经理，1件）', async ({ page }) => {
    const card = page.locator('[data-testid="stat-card"]').first();
    await expect(card).toBeVisible();

    await expect(card).toContainText('材料上传录入');
    await expect(card).toContainText('客户经理');
    await expect(card).toContainText('1');
    await expect(card).toContainText('件');
  });

  test('应该验证第2个卡片：材料录入审核（录审专员，2件）', async ({ page }) => {
    const card = page.locator('[data-testid="stat-card"]').nth(1);
    await expect(card).toBeVisible();

    await expect(card).toContainText('材料录入审核');
    await expect(card).toContainText('录审专员');
    await expect(card).toContainText('2');
    await expect(card).toContainText('件');
  });

  test('应该验证第3个卡片：信贷业务审批（审批专家，2件）', async ({ page }) => {
    const card = page.locator('[data-testid="stat-card"]').nth(2);
    await expect(card).toBeVisible();

    await expect(card).toContainText('信贷业务审批');
    await expect(card).toContainText('审批专家');
    await expect(card).toContainText('2');
    await expect(card).toContainText('件');
  });

  test('应该验证第4个卡片：规则配置管理（业务专家，132条）', async ({ page }) => {
    const card = page.locator('[data-testid="stat-card"]').nth(3);
    await expect(card).toBeVisible();

    await expect(card).toContainText('规则配置管理');
    await expect(card).toContainText('业务专家');
    await expect(card).toContainText('132');
    await expect(card).toContainText('条');
  });

  test('应该验证卡片悬停时上移2px', async ({ page }) => {
    const card = page.locator('[data-testid="stat-card"]').first();
    await expect(card).toBeVisible();

    // 获取初始位置
    const initialBox = await card.boundingBox();

    // 悬停
    await card.hover();
    await page.waitForTimeout(400); // 等待动画完成

    // 获取悬停后位置
    const hoverBox = await card.boundingBox();

    // 验证Y坐标减小了（向上移动）
    expect(hoverBox?.y).toBeLessThan(initialBox?.y || 0);
  });

  test('应该验证卡片悬停时阴影加深', async ({ page }) => {
    const card = page.locator('[data-testid="stat-card"]').first();
    await expect(card).toBeVisible();

    // 获取初始阴影
    const initialShadow = await card.evaluate(el =>
      window.getComputedStyle(el).boxShadow
    );

    // 悬停
    await card.hover();
    await page.waitForTimeout(400); // 等待动画完成

    // 获取悬停后阴影
    const hoverShadow = await card.evaluate(el =>
      window.getComputedStyle(el).boxShadow
    );

    // 验证阴影发生变化
    expect(hoverShadow).not.toBe(initialShadow);
  });
});
