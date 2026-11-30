/**
 * E2E Test: Step 1 - Interactions & Navigation
 * 测试交互功能：搜索、筛选、悬停效果、点击导航
 *
 * 基于: docs/测试规范/E2E测试-步骤1-录审专员查看工作台.md 第10章
 */

import { test, expect } from '@playwright/test';
import { expectCSS } from './helpers/assertions';
import { waitForPageReady } from './helpers/test-utils';

test.describe('步骤1 - 交互和导航验证', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/');
    await waitForPageReady(page);
  });

  test('10.1 验证搜索功能', async ({ page }) => {
    const searchInput = page.getByPlaceholder('搜索申请人/编号');
    await expect(searchInput).toBeVisible();

    // 输入搜索关键词
    await searchInput.fill('客户甲');
    await page.waitForTimeout(500); // 等待搜索结果更新

    // 验证搜索结果只显示客户甲的记录
    const rows = page.locator('tbody tr');
    await expect(rows).toHaveCount(1);
    await expect(rows.first()).toContainText('客户甲');
    await expect(rows.first()).toContainText('CR0000000002');
  });

  test('10.2 验证搜索清除功能', async ({ page }) => {
    const searchInput = page.getByPlaceholder('搜索申请人/编号');

    // 输入搜索关键词
    await searchInput.fill('客户甲');
    await page.waitForTimeout(500);

    // 验证搜索结果
    let rows = page.locator('tbody tr');
    await expect(rows).toHaveCount(1);

    // 清除搜索
    await searchInput.clear();
    await page.waitForTimeout(500);

    // 验证恢复显示所有记录
    rows = page.locator('tbody tr');
    await expect(rows).toHaveCount(10);
  });

  test('10.3 验证状态筛选功能', async ({ page }) => {
    const statusFilter = page.getByText('全部状态');
    await expect(statusFilter).toBeVisible();

    // 点击下拉框
    await statusFilter.click();
    await page.waitForTimeout(200);

    // 验证下拉选项显示
    await expect(page.getByText('待审核')).toBeVisible();
    await expect(page.getByText('审批中')).toBeVisible();
    await expect(page.getByText('已批准')).toBeVisible();

    // 选择"待审核"
    await page.getByText('待审核', { exact: true }).click();
    await page.waitForTimeout(500);

    // 验证筛选结果
    const rows = page.locator('tbody tr');
    await expect(rows.first()).toContainText('待审核');
  });

  test('10.4 验证表格行悬停效果（普通行）', async ({ page }) => {
    const normalRow = page.locator('tbody tr').nth(1); // 客户戊行

    // 悬停前背景色
    const beforeBg = await normalRow.evaluate(
      el => window.getComputedStyle(el).backgroundColor
    );

    // 悬停
    await normalRow.hover();
    await page.waitForTimeout(300); // 等待过渡动画

    // 悬停后背景色应变为 gray-50
    await expectCSS(normalRow, 'background-color', 'rgb(249, 250, 251)');

    // 验证光标样式
    await expectCSS(normalRow, 'cursor', 'pointer');
  });

  test('10.5 验证表格行悬停效果（客户甲高亮行）', async ({ page }) => {
    const customerRow = page.locator('tbody tr', { hasText: '客户甲' });

    // 悬停前背景色 (yellow-100)
    await expectCSS(customerRow, 'background-color', 'rgb(254, 243, 199)');

    // 悬停
    await customerRow.hover();
    await page.waitForTimeout(300); // 等待过渡动画

    // 悬停后背景色应变为 yellow-200
    await expectCSS(customerRow, 'background-color', 'rgb(253, 230, 138)');
  });

  test('10.6 验证点击客户甲[进入]按钮跳转', async ({ page }) => {
    const customerRow = page.locator('tbody tr', { hasText: '客户甲' });
    const enterButton = customerRow.getByRole('button', { name: '进入' });

    // 验证按钮存在且可点击
    await expect(enterButton).toBeVisible();
    await expect(enterButton).toBeEnabled();

    // 点击按钮
    await enterButton.click();

    // 等待页面导航
    await page.waitForTimeout(500);

    // 验证URL变化
    await expect(page).toHaveURL('/material-review/CR0000000002');
  });

  test('10.7 验证跳转后页面加载成功', async ({ page }) => {
    const customerRow = page.locator('tbody tr', { hasText: '客户甲' });
    const enterButton = customerRow.getByRole('button', { name: '进入' });

    // 点击进入
    await enterButton.click();
    await page.waitForURL('/material-review/CR0000000002');
    await waitForPageReady(page);

    // 验证页面基本元素存在
    await expect(page.getByText('材料录入审核')).toBeVisible();
    await expect(page.getByText('客户甲')).toBeVisible();
    await expect(page.getByText('CR0000000002')).toBeVisible();

    // 验证页面标题包含申请人姓名
    const pageTitle = await page.title();
    expect(pageTitle).toContain('材料录入审核');
  });
});
