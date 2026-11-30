/**
 * E2E Test: Step 1 - Table Structure
 * 测试表格结构、边框、表头、单元格样式、状态徽章、按钮样式
 *
 * 基于: docs/测试规范/E2E测试-步骤1-录审专员查看工作台.md 第7章
 */

import { test, expect } from '@playwright/test';
import { expectCSS } from './helpers/assertions';
import { waitForPageReady } from './helpers/test-utils';

test.describe('步骤1 - 表格结构验证', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/');
    await waitForPageReady(page);
  });

  test('7.1 验证表格容器属性', async ({ page }) => {
    const table = page.locator('table');
    await expect(table).toBeVisible();

    // 验证表格宽度100%
    await expectCSS(table, 'width', '100%');

    // 验证border-collapse
    await expectCSS(table, 'border-collapse', 'collapse');
  });

  test('7.2 验证表格边框和圆角', async ({ page }) => {
    const tableContainer = page.locator('table').locator('..');

    // 验证容器边框
    await expectCSS(tableContainer, 'border', '1px solid rgb(229, 231, 235)');

    // 验证圆角
    await expectCSS(tableContainer, 'border-radius', '12px');
  });

  test('7.3 验证表头背景色和高度', async ({ page }) => {
    const thead = page.locator('thead');
    await expect(thead).toBeVisible();

    // 验证表头背景色 (gray-50)
    await expectCSS(thead, 'background-color', 'rgb(249, 250, 251)');

    // 验证表头行高度48px
    const headerRow = page.locator('thead tr');
    const box = await headerRow.boundingBox();
    expect(box?.height).toBe(48);
  });

  test('7.4 验证表头列数和列名', async ({ page }) => {
    const headers = page.locator('thead th');
    await expect(headers).toHaveCount(8);

    // 验证8个列名
    const expectedHeaders = [
      '申请编号',
      '申请人',
      '类型',
      '申请金额',
      '当前阶段',
      '状态',
      '更新时间',
      '操作',
    ];

    for (let i = 0; i < expectedHeaders.length; i++) {
      await expect(headers.nth(i)).toContainText(expectedHeaders[i]);
    }
  });

  test('7.5 验证表头单元格样式', async ({ page }) => {
    const firstHeader = page.locator('thead th').first();

    // 验证padding
    await expectCSS(firstHeader, 'padding', '12px 16px');

    // 验证字体大小
    await expectCSS(firstHeader, 'font-size', '14px');

    // 验证字体粗细
    await expectCSS(firstHeader, 'font-weight', '600');

    // 验证颜色 (gray-700)
    await expectCSS(firstHeader, 'color', 'rgb(55, 65, 81)');

    // 验证文本对齐
    await expectCSS(firstHeader, 'text-align', 'left');

    // 验证不换行
    await expectCSS(firstHeader, 'white-space', 'nowrap');
  });

  test('7.6 验证表头底部边框', async ({ page }) => {
    const thead = page.locator('thead');

    // 验证2px底部边框
    await expectCSS(thead, 'border-bottom', '2px solid rgb(229, 231, 235)');
  });

  test('7.7 验证数据行高度', async ({ page }) => {
    const rows = page.locator('tbody tr');
    await expect(rows).toHaveCount(10);

    // 验证第一行高度64px
    const firstRow = rows.first();
    const box = await firstRow.boundingBox();
    expect(box?.height).toBe(64);
  });

  test('7.8 验证数据行底部边框', async ({ page }) => {
    const firstRow = page.locator('tbody tr').first();

    // 验证底部边框 (gray-100)
    await expectCSS(firstRow, 'border-bottom', '1px solid rgb(243, 244, 246)');
  });

  test('7.9 验证数据单元格padding', async ({ page }) => {
    const firstCell = page.locator('tbody tr').first().locator('td').first();

    // 验证padding
    await expectCSS(firstCell, 'padding', '16px');
  });

  test('7.10 验证申请编号列样式', async ({ page }) => {
    const numberCell = page.locator('tbody tr').first().locator('td').first();

    // 验证等宽字体
    const fontFamily = await numberCell.evaluate(
      el => window.getComputedStyle(el).fontFamily
    );
    expect(fontFamily).toContain('monospace');

    // 验证颜色 (blue-600)
    await expectCSS(numberCell, 'color', 'rgb(59, 130, 246)');

    // 验证字体粗细
    await expectCSS(numberCell, 'font-weight', '500');
  });

  test('7.11 验证申请金额列样式', async ({ page }) => {
    const amountCell = page.locator('tbody tr').first().locator('td').nth(3);

    // 验证右对齐
    await expectCSS(amountCell, 'text-align', 'right');

    // 验证等宽字体
    const fontFamily = await amountCell.evaluate(
      el => window.getComputedStyle(el).fontFamily
    );
    expect(fontFamily).toContain('monospace');

    // 验证字体粗细
    await expectCSS(amountCell, 'font-weight', '600');

    // 验证颜色
    await expectCSS(amountCell, 'color', 'rgb(17, 24, 39)');
  });

  test('7.12 验证更新时间列样式', async ({ page }) => {
    const timeCell = page.locator('tbody tr').first().locator('td').nth(6);

    // 验证等宽字体
    const fontFamily = await timeCell.evaluate(
      el => window.getComputedStyle(el).fontFamily
    );
    expect(fontFamily).toContain('monospace');

    // 验证颜色 (gray-500)
    await expectCSS(timeCell, 'color', 'rgb(107, 114, 128)');
  });

  test('7.13 验证状态徽章容器样式', async ({ page }) => {
    const statusBadge = page.locator('tbody tr').first().locator('td').nth(5).locator('[data-testid="status-badge"]');
    await expect(statusBadge).toBeVisible();

    // 验证inline-flex布局
    await expectCSS(statusBadge, 'display', 'inline-flex');

    // 验证居中对齐
    await expectCSS(statusBadge, 'align-items', 'center');

    // 验证高度24px
    const box = await statusBadge.boundingBox();
    expect(box?.height).toBe(24);

    // 验证padding
    await expectCSS(statusBadge, 'padding', '4px 12px');

    // 验证圆角 (pill形状)
    await expectCSS(statusBadge, 'border-radius', '12px');

    // 验证字体大小
    await expectCSS(statusBadge, 'font-size', '12px');

    // 验证字体粗细
    await expectCSS(statusBadge, 'font-weight', '500');
  });

  test('7.14 验证"待审核"状态徽章颜色', async ({ page }) => {
    // 客户甲行的状态徽章
    const statusBadge = page.locator('tbody tr', { hasText: '客户甲' })
      .locator('[data-testid="status-badge"]');

    // 验证背景色 (blue-100)
    await expectCSS(statusBadge, 'background-color', 'rgb(219, 234, 254)');

    // 验证文字颜色 (blue-800)
    await expectCSS(statusBadge, 'color', 'rgb(30, 64, 175)');
  });

  test('7.15 验证"审批中"状态徽章颜色', async ({ page }) => {
    // 客户戊行的状态徽章
    const statusBadge = page.locator('tbody tr', { hasText: '客户戊' })
      .locator('[data-testid="status-badge"]');

    // 验证背景色 (yellow-100)
    await expectCSS(statusBadge, 'background-color', 'rgb(254, 243, 199)');

    // 验证文字颜色 (yellow-800)
    await expectCSS(statusBadge, 'color', 'rgb(146, 64, 14)');
  });

  test('7.16 验证[进入]按钮样式', async ({ page }) => {
    const enterButton = page.locator('tbody tr', { hasText: '客户甲' })
      .getByRole('button', { name: '进入' });

    await expect(enterButton).toBeVisible();

    // 验证宽度64px
    const box = await enterButton.boundingBox();
    expect(box?.width).toBe(64);
    expect(box?.height).toBe(32);

    // 验证背景色 (blue-500)
    await expectCSS(enterButton, 'background-color', 'rgb(59, 130, 246)');

    // 验证文字颜色
    await expectCSS(enterButton, 'color', 'rgb(255, 255, 255)');

    // 验证圆角
    await expectCSS(enterButton, 'border-radius', '6px');

    // 验证字体大小
    await expectCSS(enterButton, 'font-size', '14px');

    // 验证字体粗细
    await expectCSS(enterButton, 'font-weight', '500');
  });

  test('7.17 验证[查看]按钮样式', async ({ page }) => {
    // 客户丁行的查看按钮
    const viewButton = page.locator('tbody tr', { hasText: '客户丁' })
      .getByRole('button', { name: '查看' });

    await expect(viewButton).toBeVisible();

    // 验证背景色 (gray-400)
    await expectCSS(viewButton, 'background-color', 'rgb(156, 163, 175)');

    // 验证文字颜色
    await expectCSS(viewButton, 'color', 'rgb(255, 255, 255)');
  });

  test('7.18 验证操作列居中对齐', async ({ page }) => {
    const actionCell = page.locator('tbody tr').first().locator('td').nth(7);

    // 验证文本居中
    await expectCSS(actionCell, 'text-align', 'center');
  });
});
