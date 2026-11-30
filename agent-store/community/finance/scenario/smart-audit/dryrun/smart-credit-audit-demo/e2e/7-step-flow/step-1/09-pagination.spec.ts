/**
 * E2E Test: Step 1 - Pagination
 * 测试分页控件：容器布局、按钮样式、当前页高亮、禁用状态、每页条数选择器
 *
 * 基于: docs/测试规范/E2E测试-步骤1-录审专员查看工作台.md 第9章
 */

import { test, expect } from '@playwright/test';
import { expectCSS } from './helpers/assertions';
import { waitForPageReady } from './helpers/test-utils';

test.describe('步骤1 - 分页控件验证', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/');
    await waitForPageReady(page);
  });

  test('9.1 验证分页容器布局', async ({ page }) => {
    const paginationContainer = page.locator('[data-testid="pagination"]');
    await expect(paginationContainer).toBeVisible();

    // 验证flex布局
    await expectCSS(paginationContainer, 'display', 'flex');

    // 验证居中对齐
    await expectCSS(paginationContainer, 'align-items', 'center');

    // 验证两端对齐
    await expectCSS(paginationContainer, 'justify-content', 'space-between');

    // 验证高度48px
    const box = await paginationContainer.boundingBox();
    expect(box?.height).toBe(48);

    // 验证顶部边框
    await expectCSS(paginationContainer, 'border-top', '1px solid rgb(243, 244, 246)');

    // 验证顶部padding
    await expectCSS(paginationContainer, 'padding-top', '16px');

    // 验证顶部margin
    await expectCSS(paginationContainer, 'margin-top', '16px');
  });

  test('9.2 验证分页按钮组存在', async ({ page }) => {
    // 验证首页按钮
    const firstPageBtn = page.getByRole('button', { name: '首页' });
    await expect(firstPageBtn).toBeVisible();

    // 验证上一页按钮
    const prevBtn = page.locator('[data-testid="pagination-prev"]');
    await expect(prevBtn).toBeVisible();

    // 验证下一页按钮
    const nextBtn = page.locator('[data-testid="pagination-next"]');
    await expect(nextBtn).toBeVisible();

    // 验证末页按钮
    const lastPageBtn = page.getByRole('button', { name: '末页' });
    await expect(lastPageBtn).toBeVisible();
  });

  test('9.3 验证分页按钮尺寸和样式', async ({ page }) => {
    const firstPageBtn = page.getByRole('button', { name: '首页' });

    // 验证尺寸32x32px
    const box = await firstPageBtn.boundingBox();
    expect(box?.width).toBe(32);
    expect(box?.height).toBe(32);

    // 验证圆角6px
    await expectCSS(firstPageBtn, 'border-radius', '6px');

    // 验证flex布局
    await expectCSS(firstPageBtn, 'display', 'flex');
    await expectCSS(firstPageBtn, 'align-items', 'center');
    await expectCSS(firstPageBtn, 'justify-content', 'center');

    // 验证字体大小
    await expectCSS(firstPageBtn, 'font-size', '14px');

    // 验证字体粗细
    await expectCSS(firstPageBtn, 'font-weight', '500');
  });

  test('9.4 验证当前页码按钮高亮显示', async ({ page }) => {
    // 当前页为1，应该高亮显示
    const currentPageBtn = page.locator('[data-current-page="1"]');
    await expect(currentPageBtn).toBeVisible();

    // 验证背景色 (blue-500)
    await expectCSS(currentPageBtn, 'background-color', 'rgb(59, 130, 246)');

    // 验证文字颜色 (白色)
    await expectCSS(currentPageBtn, 'color', 'rgb(255, 255, 255)');

    // 验证字体粗细
    await expectCSS(currentPageBtn, 'font-weight', '600');
  });

  test('9.5 验证页码显示逻辑', async ({ page }) => {
    // 验证显示页码1, 2, 3, 4
    await expect(page.locator('text=1')).toBeVisible();
    await expect(page.locator('text=2')).toBeVisible();
    await expect(page.locator('text=3')).toBeVisible();
    await expect(page.locator('text=4')).toBeVisible();

    // 验证省略号
    await expect(page.locator('text=...')).toBeVisible();

    // 验证总页数16
    await expect(page.locator('text=16')).toBeVisible();
  });

  test('9.6 验证第一页时上一页按钮禁用', async ({ page }) => {
    const prevBtn = page.locator('[data-testid="pagination-prev"]');

    // 验证按钮禁用
    await expect(prevBtn).toBeDisabled();

    // 验证透明度
    await expectCSS(prevBtn, 'opacity', '0.5');

    // 验证光标样式
    await expectCSS(prevBtn, 'cursor', 'not-allowed');
  });

  test('9.7 验证下一页和末页按钮可点击', async ({ page }) => {
    const nextBtn = page.locator('[data-testid="pagination-next"]');
    const lastPageBtn = page.getByRole('button', { name: '末页' });

    // 验证按钮启用
    await expect(nextBtn).toBeEnabled();
    await expect(lastPageBtn).toBeEnabled();

    // 验证光标样式
    await expectCSS(nextBtn, 'cursor', 'pointer');
    await expectCSS(lastPageBtn, 'cursor', 'pointer');
  });

  test('9.8 验证每页条数选择器', async ({ page }) => {
    // 验证标签文字
    await expect(page.getByText('每页')).toBeVisible();

    // 验证下拉框
    const perPageSelect = page.locator('[data-testid="per-page-select"]');
    await expect(perPageSelect).toBeVisible();

    // 验证尺寸
    const box = await perPageSelect.boundingBox();
    expect(box?.width).toBe(100);
    expect(box?.height).toBe(32);

    // 验证边框
    await expectCSS(perPageSelect, 'border', '1px solid rgb(209, 213, 219)');

    // 验证圆角
    await expectCSS(perPageSelect, 'border-radius', '6px');

    // 验证当前值"10条"
    await expect(perPageSelect).toContainText('10条');

    // 验证字体大小
    await expectCSS(perPageSelect, 'font-size', '14px');
  });
});
