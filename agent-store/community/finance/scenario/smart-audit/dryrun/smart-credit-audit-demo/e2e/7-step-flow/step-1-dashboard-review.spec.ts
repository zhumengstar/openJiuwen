import { test, expect } from '@playwright/test';

/**
 * E2E测试规范 - 步骤1：录审专员查看工作台并进入审核
 * 严格基于: docs/测试规范/E2E测试-步骤1-录审专员查看工作台.md
 */

test.describe('步骤1：录审专员查看工作台并进入审核', () => {

  test.beforeEach(async ({ page }) => {
    await page.setViewportSize({ width: 1920, height: 1080 });
    await page.goto('/');
    await page.waitForLoadState('networkidle');
  });

  // 1. 页面整体布局验证
  test('1.1 验证页面整体布局结构', async ({ page }) => {
    const viewportSize = page.viewportSize();
    expect(viewportSize?.width).toBeGreaterThanOrEqual(1280);
    expect(viewportSize?.height).toBeGreaterThanOrEqual(720);

    await expect(page.locator('header')).toBeVisible();
    await expect(page.locator('main')).toBeVisible();
  });

  // 2. 顶部导航栏验证
  test('2.1 验证系统名称显示', async ({ page }) => {
    await expect(page.getByRole('heading', { name: '智能信贷审核系统' })).toBeVisible();
  });

  test('2.2 验证用户角色显示', async ({ page }) => {
    const roleSwitcher = page.locator('text=/录审专员|RFV/').first();
    await expect(roleSwitcher).toBeVisible();
  });

  test('2.3 验证角色切换下拉菜单', async ({ page }) => {
    const userArea = page.locator('button').filter({ hasText: /录审专员|RFV/ }).first();
    await userArea.click();
    await page.waitForTimeout(300);

    await expect(page.getByText('切换角色')).toBeVisible();
    await expect(page.getByText('客户经理')).toBeVisible();
    await expect(page.getByText('录审专员')).toBeVisible();
    await expect(page.getByText('审批专家')).toBeVisible();
    await expect(page.getByText('业务专家')).toBeVisible();

    await page.keyboard.press('Escape');
  });

  // 3. 功能卡片验证
  test('3.1 验证4个功能卡片显示', async ({ page }) => {
    const uploadCard = page.getByTestId('stat-card-upload');
    await expect(uploadCard).toBeVisible();
    await expect(uploadCard.getByText('材料上传录入')).toBeVisible();
    await expect(uploadCard.getByText('客户经理')).toBeVisible();

    const reviewCard = page.getByTestId('stat-card-review');
    await expect(reviewCard).toBeVisible();
    await expect(reviewCard.getByText('材料录入审核')).toBeVisible();
    await expect(reviewCard.getByText('录审专员')).toBeVisible();

    const approvalCard = page.getByTestId('stat-card-approval');
    await expect(approvalCard).toBeVisible();
    await expect(approvalCard.getByText('信贷业务审批')).toBeVisible();
    await expect(approvalCard.getByText('审批专家')).toBeVisible();

    const rulesCard = page.getByTestId('stat-card-rules');
    await expect(rulesCard).toBeVisible();
    await expect(rulesCard.getByText('规则配置管理')).toBeVisible();
    await expect(rulesCard.getByText('业务专家')).toBeVisible();
  });

  // 4. 申请列表验证
  test('4.1 验证列表标题和搜索栏', async ({ page }) => {
    await expect(page.getByRole('heading', { name: '最近申请列表' })).toBeVisible();
    await expect(page.getByPlaceholder(/搜索/)).toBeVisible();
  });

  test('4.2 验证表头显示', async ({ page }) => {
    await expect(page.getByRole('columnheader', { name: /申请编号/ })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /申请人/ })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /类型|贷款类型/ })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /申请金额/ })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /状态/ })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /时间/ })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /操作/ })).toBeVisible();
  });

  test('4.3 验证显示数据记录', async ({ page }) => {
    const rows = page.locator('tbody tr');
    const rowCount = await rows.count();
    expect(rowCount).toBeGreaterThan(0);
  });

  // 5. 客户甲行核心验证
  test('5.1 验证客户甲行数据完整性', async ({ page }) => {
    const customerRow = page.locator('tbody tr').filter({ hasText: '客户甲' }).first();
    await expect(customerRow).toBeVisible();

    await expect(customerRow.getByText('CR0000000002')).toBeVisible();
    await expect(customerRow.getByText('客户甲')).toBeVisible();
    await expect(customerRow.getByText('个人信贷')).toBeVisible();
    await expect(customerRow.getByText(/50,000|50000/)).toBeVisible();

    const actionButton = customerRow.getByRole('button', { name: /进入|查看/ });
    await expect(actionButton).toBeVisible();
    await expect(actionButton).toBeEnabled();
  });

  test('5.2 验证客户甲行高亮效果', async ({ page }) => {
    const customerRow = page.locator('tbody tr').filter({ hasText: 'CR0000000002' }).first();
    const classList = await customerRow.getAttribute('class');
    expect(classList).toContain('yellow');
  });

  // 6. 交互行为验证
  test('6.1 验证搜索功能', async ({ page }) => {
    const searchInput = page.getByPlaceholder(/搜索/);
    await searchInput.fill('客户甲');
    await page.waitForTimeout(500);

    const resultRow = page.locator('tbody tr').first();
    if (await resultRow.count() > 0) {
      await expect(resultRow.getByText('客户甲')).toBeVisible();
    }

    await searchInput.clear();
  });

  // 7. 核心功能：跳转到材料审核页面
  test('7.1 点击客户甲行进入材料审核页面', async ({ page }) => {
    const customerRow = page.locator('tbody tr').filter({ hasText: 'CR0000000002' }).first();
    await expect(customerRow).toBeVisible();

    const enterButton = customerRow.getByRole('button', { name: /进入|查看/ });
    await enterButton.click();
    await page.waitForLoadState('networkidle');

    await expect(page).toHaveURL(/\/material-review\/CR0000000002/);
    await expect(page.getByText(/材料录入审核|客户甲/)).toBeVisible();
  });

  // 8. 完整流程测试
  test('8.1 完整流程：查看工作台 → 进入审核', async ({ page }) => {
    await expect(page.getByRole('heading', { name: '智能信贷审核系统' })).toBeVisible();
    await expect(page.getByRole('heading', { name: '最近申请列表' })).toBeVisible();
    await expect(page.getByTestId('stat-card-review')).toBeVisible();

    const customerRow = page.locator('tbody tr').filter({ hasText: 'CR0000000002' }).first();
    await expect(customerRow).toBeVisible();
    await expect(customerRow.getByText('客户甲')).toBeVisible();
    await expect(customerRow.getByText(/50,000|50000/)).toBeVisible();

    const enterButton = customerRow.getByRole('button', { name: /进入|查看/ });
    await enterButton.click();
    await page.waitForLoadState('networkidle');

    await expect(page).toHaveURL(/\/material-review\/CR0000000002/);
    await expect(page.getByText(/客户甲|CR0000000002/)).toBeVisible();
  });
});
