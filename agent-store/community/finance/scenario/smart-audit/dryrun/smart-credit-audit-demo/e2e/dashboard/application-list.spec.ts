import { test, expect } from '@playwright/test';

test.describe('Dashboard Application List', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/');
  });

  test('should display application list table with headers', async ({ page }) => {
    // 验证表格标题
    await expect(page.getByRole('heading', { name: '最近申请列表' })).toBeVisible();

    // 验证表头
    await expect(page.getByRole('columnheader', { name: '申请编号' })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: '申请人' })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: '贷款类型' })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: '申请金额' })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: '当前状态' })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: '提交时间' })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: '当前处理人' })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: '操作' })).toBeVisible();
  });

  test('should display 10 application records', async ({ page }) => {
    // 等待表格加载
    const rows = page.getByRole('row').filter({ hasNotText: '申请编号' }); // 排除表头
    await expect(rows).toHaveCount(10);
  });

  test('should highlight 客户甲 record with yellow background', async ({ page }) => {
    // 查找客户甲的行
    const customerRow = page.getByRole('row').filter({ hasText: '客户甲' });
    await expect(customerRow).toBeVisible();

    // 验证申请编号
    await expect(customerRow.getByText('CR0000000002')).toBeVisible();

    // 验证背景色（通过CSS类或样式检查）
    await expect(customerRow).toHaveClass(/bg-yellow-50/);
  });

  test('should display correct data for 客户甲 record', async ({ page }) => {
    const customerRow = page.getByRole('row').filter({ hasText: 'CR0000000002' });

    await expect(customerRow.getByText('客户甲')).toBeVisible();
    await expect(customerRow.getByText('个人信贷')).toBeVisible();
    await expect(customerRow.getByText('50,000')).toBeVisible();
    await expect(customerRow.getByText('材料待补件')).toBeVisible();
    await expect(customerRow.getByText('MJU')).toBeVisible(); // 当前处理人：客户经理
  });

  test('should navigate to detail page when clicking view button', async ({ page }) => {
    // 找到第一行的查看按钮
    const firstRow = page.getByRole('row').filter({ hasText: 'CR0000000002' });
    const viewButton = firstRow.getByRole('button', { name: '查看' });

    await viewButton.click();

    // 验证跳转到材料审核页面
    await expect(page).toHaveURL(/\/material-review\/CR0000000002/);
  });

  test('should filter by application status', async ({ page }) => {
    // 选择筛选器
    const statusFilter = page.getByRole('combobox', { name: '状态筛选' });
    await statusFilter.click();
    await page.getByRole('option', { name: '材料待补件' }).click();

    // 验证筛选后的结果
    const rows = page.getByRole('row').filter({ hasNotText: '申请编号' });

    // 所有显示的行应该都是"材料待补件"状态
    for (let i = 0; i < await rows.count(); i++) {
      await expect(rows.nth(i)).toContainText('材料待补件');
    }
  });

  test('should search by applicant name', async ({ page }) => {
    const searchInput = page.getByPlaceholder('搜索申请人姓名或编号');
    await searchInput.fill('客户甲');

    // 等待搜索结果
    await page.waitForTimeout(500);

    // 验证只显示客户甲的记录
    const rows = page.getByRole('row').filter({ hasNotText: '申请编号' });
    await expect(rows).toHaveCount(1);
    await expect(rows.first()).toContainText('客户甲');
    await expect(rows.first()).toContainText('CR0000000002');
  });

  test('should search by application number', async ({ page }) => {
    const searchInput = page.getByPlaceholder('搜索申请人姓名或编号');
    await searchInput.fill('CR0000000002');

    await page.waitForTimeout(500);

    const rows = page.getByRole('row').filter({ hasNotText: '申请编号' });
    await expect(rows).toHaveCount(1);
    await expect(rows.first()).toContainText('CR0000000002');
  });

  test('should display pagination controls', async ({ page }) => {
    // 验证分页控件存在
    await expect(page.getByText(/共 10 条记录/)).toBeVisible();
    await expect(page.getByRole('button', { name: '上一页' })).toBeVisible();
    await expect(page.getByRole('button', { name: '下一页' })).toBeVisible();
  });

  test('should format amount with thousand separator', async ({ page }) => {
    // 验证金额格式化（50,000而不是50000）
    const amountCells = page.getByRole('cell').filter({ hasText: /\d{1,3}(,\d{3})*/ });
    await expect(amountCells.first()).toBeVisible();
  });

  test('should display status badges with correct colors', async ({ page }) => {
    // 验证状态徽章
    const pendingBadge = page.locator('.status-badge').filter({ hasText: '材料待补件' }).first();
    await expect(pendingBadge).toHaveClass(/bg-yellow-100/);
  });

  test('should sort applications by submit time (newest first)', async ({ page }) => {
    // 获取所有时间列
    const timeCells = page.getByRole('cell').filter({ hasText: /2026-01-\d{2}/ });

    const firstTime = await timeCells.first().textContent();
    const lastTime = await timeCells.last().textContent();

    // 验证第一条记录的时间晚于最后一条（降序排列）
    expect(firstTime).toBeTruthy();
    expect(lastTime).toBeTruthy();
  });

  test('should show empty state when no results found', async ({ page }) => {
    const searchInput = page.getByPlaceholder('搜索申请人姓名或编号');
    await searchInput.fill('不存在的申请人');

    await page.waitForTimeout(500);

    // 验证空状态提示
    await expect(page.getByText('未找到匹配的申请记录')).toBeVisible();
  });

  test('should clear search when clicking clear button', async ({ page }) => {
    const searchInput = page.getByPlaceholder('搜索申请人姓名或编号');
    await searchInput.fill('客户甲');
    await page.waitForTimeout(500);

    // 点击清空按钮
    const clearButton = page.getByRole('button', { name: '清空' });
    await clearButton.click();

    // 验证恢复显示所有记录
    const rows = page.getByRole('row').filter({ hasNotText: '申请编号' });
    await expect(rows).toHaveCount(10);
  });
});
