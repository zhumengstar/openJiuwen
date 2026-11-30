/**
 * E2E Test: Step 1 - Table Data
 * 测试表格数据内容、客户甲行高亮、10条记录验证、金额格式、时间格式
 *
 * 基于: docs/测试规范/E2E测试-步骤1-录审专员查看工作台.md 第8章
 */

import { test, expect } from '@playwright/test';
import { expectCSS, expectAmountFormat, expectTimeFormat } from './helpers/assertions';
import { waitForPageReady } from './helpers/test-utils';

test.describe('步骤1 - 表格数据验证', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/');
    await waitForPageReady(page);
  });

  test('8.1 验证表格总记录数为10条', async ({ page }) => {
    const rows = page.locator('tbody tr');
    await expect(rows).toHaveCount(10);
  });

  test('8.2 验证客户甲行高亮背景色', async ({ page }) => {
    const customerRow = page.locator('tbody tr', { hasText: '客户甲' });
    await expect(customerRow).toBeVisible();

    // 验证高亮背景色 (yellow-100 #fef3c7)
    await expectCSS(customerRow, 'background-color', 'rgb(254, 243, 199)');
  });

  test('8.3 验证客户甲行完整数据', async ({ page }) => {
    const customerRow = page.locator('tbody tr', { hasText: '客户甲' });

    // 验证申请编号
    await expect(customerRow).toContainText('CR0000000002');

    // 验证申请人
    await expect(customerRow).toContainText('客户甲');

    // 验证类型
    await expect(customerRow).toContainText('个人信贷');

    // 验证申请金额 (使用helper函数)
    const amountCell = customerRow.locator('td').nth(3);
    await expectAmountFormat(amountCell, 50000);

    // 验证当前阶段
    await expect(customerRow).toContainText('材料录入审核');

    // 验证状态
    await expect(customerRow).toContainText('待审核');

    // 验证更新时间 (使用helper函数)
    const timeCell = customerRow.locator('td').nth(6);
    await expectTimeFormat(timeCell, '2026-01-26T09:32:00');
  });

  test('8.4 验证客户甲行左侧指示器', async ({ page }) => {
    const customerRow = page.locator('tbody tr', { hasText: '客户甲' });

    // 验证相对定位
    await expectCSS(customerRow, 'position', 'relative');

    // 验证左侧指示器存在 (pseudo-element需要特殊处理)
    // 通过检查是否有特定的数据属性或类名
    const hasIndicator = await customerRow.evaluate(el => {
      const before = window.getComputedStyle(el, '::before');
      return before.content !== 'none' && before.width === '4px';
    });
    expect(hasIndicator).toBeTruthy();
  });

  test('8.5 验证所有10条记录的申请编号', async ({ page }) => {
    const rows = page.locator('tbody tr');

    const expectedNumbers = [
      'CR0000000002', // 客户甲
      'CR0000000003', // 客户戊
      'CR0000000012', // 客户寅
      'CR0000000013', // 客户辛
      'CR0000000014', // QRS
      'CR0000000015', // 客户丁
      'CR0000000016', // WXY
      'CR0000000017', // ZAB
      'CR0000000018', // CDE
      'CR0000000019', // 客户亥
    ];

    for (let i = 0; i < expectedNumbers.length; i++) {
      await expect(rows.nth(i)).toContainText(expectedNumbers[i]);
    }
  });

  test('8.6 验证所有10条记录的申请人姓名', async ({ page }) => {
    const rows = page.locator('tbody tr');

    const expectedNames = [
      '客户甲',
      '客户戊',
      '客户寅',
      '客户辛',
      'QRS',
      '客户丁',
      'WXY',
      'ZAB',
      'CDE',
      '客户亥',
    ];

    for (let i = 0; i < expectedNames.length; i++) {
      await expect(rows.nth(i)).toContainText(expectedNames[i]);
    }
  });

  test('8.7 验证金额格式（千分位+两位小数）', async ({ page }) => {
    const rows = page.locator('tbody tr');

    const expectedAmounts = [
      50000,   // 客户甲
      80000,   // 客户戊
      500000,  // 客户寅
      30000,   // 客户辛
      800000,  // QRS
      45000,   // 客户丁
      60000,   // WXY
      350000,  // ZAB
      100000,  // CDE
      680000,  // 客户亥
    ];

    for (let i = 0; i < expectedAmounts.length; i++) {
      const amountCell = rows.nth(i).locator('td').nth(3);
      await expectAmountFormat(amountCell, expectedAmounts[i]);
    }
  });

  test('8.8 验证时间格式（MM-DD HH:mm）', async ({ page }) => {
    const rows = page.locator('tbody tr');

    const expectedTimes = [
      '2026-01-26T09:32:00', // 客户甲
      '2026-01-26T09:15:00', // 客户戊
      '2026-01-26T08:47:00', // 客户寅
      '2026-01-25T17:22:00', // 客户辛
      '2026-01-25T16:08:00', // QRS
      '2026-01-25T14:33:00', // 客户丁
      '2026-01-25T11:20:00', // WXY
      '2026-01-25T10:45:00', // ZAB
      '2026-01-24T16:58:00', // CDE
      '2026-01-24T15:12:00', // 客户亥
    ];

    for (let i = 0; i < expectedTimes.length; i++) {
      const timeCell = rows.nth(i).locator('td').nth(6);
      await expectTimeFormat(timeCell, expectedTimes[i]);
    }
  });

  test('8.9 验证状态徽章颜色映射', async ({ page }) => {
    // 待审核 (blue-100) - 客户甲, 客户寅
    const pendingBadge = page.locator('tbody tr', { hasText: '客户甲' })
      .locator('[data-testid="status-badge"]');
    await expectCSS(pendingBadge, 'background-color', 'rgb(219, 234, 254)');

    // 审批中 (yellow-100) - 客户戊
    const approvingBadge = page.locator('tbody tr', { hasText: '客户戊' })
      .locator('[data-testid="status-badge"]');
    await expectCSS(approvingBadge, 'background-color', 'rgb(254, 243, 199)');

    // 待补件 (orange-100) - 客户辛
    const missingBadge = page.locator('tbody tr', { hasText: '客户辛' })
      .locator('[data-testid="status-badge"]');
    await expectCSS(missingBadge, 'background-color', 'rgb(254, 215, 170)');

    // 已批准 (green-100) - 客户丁
    const approvedBadge = page.locator('tbody tr', { hasText: '客户丁' })
      .locator('[data-testid="status-badge"]');
    await expectCSS(approvedBadge, 'background-color', 'rgb(209, 250, 229)');

    // 录入中 (indigo-100) - ZAB
    const inputtingBadge = page.locator('tbody tr', { hasText: 'ZAB' })
      .locator('[data-testid="status-badge"]');
    await expectCSS(inputtingBadge, 'background-color', 'rgb(224, 231, 255)');
  });

  test('8.10 验证已完成申请显示[查看]按钮', async ({ page }) => {
    // 客户丁和CDE的状态为"已批准"，应显示[查看]按钮
    const merchantRow = page.locator('tbody tr', { hasText: '客户丁' });
    // 变量名与展示占位「客户丁」/「CDE」保持一致（避免可识别拼音人名）
    const customerDViewButton = merchantRow.getByRole('button', { name: '查看' });
    await expect(customerDViewButton).toBeVisible();

    const caseCDERow = page.locator('tbody tr', { hasText: 'CDE' });
    const caseCDEViewButton = caseCDERow.getByRole('button', { name: '查看' });
    await expect(caseCDEViewButton).toBeVisible();
  });

  test('8.11 验证客户甲行悬停效果（变为deeper yellow）', async ({ page }) => {
    const customerRow = page.locator('tbody tr', { hasText: '客户甲' });

    // 悬停前背景色
    await expectCSS(customerRow, 'background-color', 'rgb(254, 243, 199)');

    // 悬停
    await customerRow.hover();
    await page.waitForTimeout(300); // 等待过渡动画

    // 悬停后背景色 (yellow-200)
    await expectCSS(customerRow, 'background-color', 'rgb(253, 230, 138)');
  });
});
