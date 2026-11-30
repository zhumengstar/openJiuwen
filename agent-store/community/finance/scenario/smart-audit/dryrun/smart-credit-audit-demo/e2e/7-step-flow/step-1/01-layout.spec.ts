/**
 * SPDX-License-Identifier: Apache-2.0
 * Source: @playwright/test (https://playwright.dev) — test scaffold boilerplate, Apache-2.0-licensed.
 * See: https://github.com/microsoft/playwright/blob/main/LICENSE
 */

import { test, expect } from '@playwright/test';

test.describe('步骤1.1：页面整体布局结构验证', () => {
  test.beforeEach(async ({ page }) => {
    // 设置视口为1920x1080
    await page.setViewportSize({ width: 1920, height: 1080 });
    // 导航到首页
    await page.goto('/');
  });

  test('应该验证视口尺寸符合最小要求（≥1280x720）', async ({ page }) => {
    const viewportSize = page.viewportSize();
    expect(viewportSize?.width).toBeGreaterThanOrEqual(1280);
    expect(viewportSize?.height).toBeGreaterThanOrEqual(720);
  });

  test('应该验证顶部导航栏高度为64px且固定定位', async ({ page }) => {
    const header = page.locator('header');
    await expect(header).toBeVisible();

    const headerBox = await header.boundingBox();
    expect(headerBox?.height).toBe(64);

    // 验证固定定位
    const position = await header.evaluate(el => window.getComputedStyle(el).position);
    expect(position).toBe('fixed');
  });

  test('应该验证左侧导���栏宽度为256px且固定定位', async ({ page }) => {
    const sidebar = page.locator('nav[role="navigation"]').first();
    await expect(sidebar).toBeVisible();

    const sidebarBox = await sidebar.boundingBox();
    expect(sidebarBox?.width).toBe(256);

    // 验证固定定位或粘性定位
    const position = await sidebar.evaluate(el => window.getComputedStyle(el).position);
    expect(['fixed', 'sticky', 'absolute']).toContain(position);
  });

  test('应该验证主内容区宽度为calc(100vw - 256px)', async ({ page }) => {
    const main = page.locator('main');
    await expect(main).toBeVisible();

    const mainBox = await main.boundingBox();
    // 主内容区宽度应为视口宽度减去侧边栏宽度256px
    const expectedWidth = 1920 - 256;
    expect(mainBox?.width).toBeCloseTo(expectedWidth, 10);
  });

  test('应该验证主内容区可垂直滚动', async ({ page }) => {
    const main = page.locator('main');

    // 验证overflow-y属性
    const overflowY = await main.evaluate(el => window.getComputedStyle(el).overflowY);
    expect(['auto', 'scroll']).toContain(overflowY);
  });

  test('应该验证整体布局无横向滚动条（在1920px视口下）', async ({ page }) => {
    // 检查body的滚动宽度是否等于客户端宽度
    const hasHorizontalScroll = await page.evaluate(() => {
      return document.body.scrollWidth > document.body.clientWidth;
    });

    expect(hasHorizontalScroll).toBe(false);
  });

  test('应该验证主内容区背景色为gray-50（#f9fafb）', async ({ page }) => {
    const main = page.locator('main');

    const backgroundColor = await main.evaluate(el => {
      return window.getComputedStyle(el).backgroundColor;
    });

    // rgb(249, 250, 251) 是 #f9fafb
    expect(backgroundColor).toBe('rgb(249, 250, 251)');
  });

  test('应该验证顶部导航栏不随页面滚动消失', async ({ page }) => {
    const header = page.locator('header');

    // 获取初始位置
    const initialTop = await header.evaluate(el => el.getBoundingClientRect().top);

    // 滚动页面
    await page.evaluate(() => window.scrollBy(0, 500));

    // 等待滚动完成
    await page.waitForTimeout(200);

    // 再次获取位置
    const afterScrollTop = await header.evaluate(el => el.getBoundingClientRect().top);

    // 固定定位的元素位置不应改变
    expect(afterScrollTop).toBe(initialTop);
  });
});
