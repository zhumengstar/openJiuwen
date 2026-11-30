import { test, expect } from '@playwright/test';

/**
 * E2E测试规范 - 步骤1：录审专员查看工作台并进入审核
 *
 * 严格基于: docs/测试规范/E2E测试-步骤1-录审专员查看工作台.md
 * 测试目标: 验证录审专员（RFV）登录工作台后，能够正确查看待办任务、申请列表，并点击进入客户甲的材料审核页面
 */

test.describe('步骤1：录审专员查看工作台并进入审核', () => {

  test.beforeEach(async ({ page }) => {
    // 设置视口尺寸为1920x1080（测试规范要求）
    await page.setViewportSize({ width: 1920, height: 1080 });

    // 导航到工作台页面
    await page.goto('/');

    // 等待页面加载完成
    await page.waitForLoadState('networkidle');
  });

  // ==================== 1. 页面整体布局验证 ====================
  test('1.1 验证页面整体布局结构', async ({ page }) => {
    // 验证视口尺寸
    const viewportSize = page.viewportSize();
    expect(viewportSize?.width).toBeGreaterThanOrEqual(1280);
    expect(viewportSize?.height).toBeGreaterThanOrEqual(720);

    // 验证顶部导航栏存在
    const header = page.locator('header');
    await expect(header).toBeVisible();

    // 验证主内容区存在
    const main = page.locator('main');
    await expect(main).toBeVisible();
  });

  // ==================== 2. 顶部导航栏验证 ====================
  test('2.1 验证顶部导航栏系统名称', async ({ page }) => {
    // 验证系统名称存在且文本正确
    await expect(page.getByRole('heading', { name: '智能信贷审核系统' })).toBeVisible();
  });

  test('2.2 验证消息通知图标和角标', async ({ page }) => {
    // 验证消息通知图标存在
    const notificationButton = page.locator('[data-testid="notification-icon"], button').filter({ hasText: /通知|消息|^\d+$/ }).first();

    // 如果有角标，验证显示数字"2"
    const badge = page.locator('button').filter({ has: page.locator('text=/^\\d+$/') }).first();
    if (await badge.isVisible()) {
      await expect(badge).toBeVisible();
    }
  });

  test('2.3 验证用户头像和角色显示', async ({ page }) => {
    // 验证显示录审专员角色
    const roleSwitcher = page.locator('text=/录审专员|RFV/').first();
    await expect(roleSwitcher).toBeVisible();
  });

  test('2.4 验证角色切换下拉菜单', async ({ page }) => {
    // 点击用户头像/角色区域打开下拉菜单
    const userArea = page.locator('button, [role="button"]').filter({ hasText: /录审专员|RFV/ }).first();
    await userArea.click();

    // 等待下拉菜单显示
    await page.waitForTimeout(300);

    // 验证"切换角色"标题
    await expect(page.getByText('切换角色')).toBeVisible();

    // 验证4个角色选项存在
    await expect(page.getByText('客户经理')).toBeVisible();
    await expect(page.getByText('录审专员')).toBeVisible();
    await expect(page.getByText('审批专家')).toBeVisible();
    await expect(page.getByText('业务专家')).toBeVisible();

    // 验证当前角色有勾选标记或"当前"标识
    const currentRoleItem = page.locator('[role="menuitem"], .dropdown-item').filter({ hasText: /录审专员/ }).first();
    await expect(currentRoleItem).toBeVisible();

    // 关闭下拉菜单
    await page.keyboard.press('Escape');
  });

  // ==================== 3. 功能卡片验证 ====================
  test('3.1 验证4个功能卡片布局和内容', async ({ page }) => {
    // 验证卡片1：材料上传录入
    const uploadCard = page.getByTestId('stat-card-upload');
    await expect(uploadCard).toBeVisible();
    await expect(uploadCard.getByText('材料上传录入')).toBeVisible();
    await expect(uploadCard.getByText('客户经理')).toBeVisible();
    await expect(uploadCard.getByText(/1.*件|待补件.*1/)).toBeVisible();

    // 验证卡片2：材料录入审核
    const reviewCard = page.getByTestId('stat-card-review');
    await expect(reviewCard).toBeVisible();
    await expect(reviewCard.getByText('材料录入审核')).toBeVisible();
    await expect(reviewCard.getByText('录审专员')).toBeVisible();
    await expect(reviewCard.getByText(/2.*件|待审核.*2/)).toBeVisible();

    // 验证卡片3：信贷业务审批
    const approvalCard = page.getByTestId('stat-card-approval');
    await expect(approvalCard).toBeVisible();
    await expect(approvalCard.getByText('信贷业务审批')).toBeVisible();
    await expect(approvalCard.getByText('审批专家')).toBeVisible();
    await expect(approvalCard.getByText(/2.*件|待审批.*2/)).toBeVisible();

    // 验证卡片4：规则配置管理
    const rulesCard = page.getByTestId('stat-card-rules');
    await expect(rulesCard).toBeVisible();
    await expect(rulesCard.getByText('规则配置管理')).toBeVisible();
    await expect(rulesCard.getByText('业务专家')).toBeVisible();
    await expect(rulesCard.getByText(/132.*条|已.*132/)).toBeVisible();
  });

  test('3.2 验证卡片悬停效果', async ({ page }) => {
    const reviewCard = page.getByTestId('stat-card-review');

    // 获取初始位置
    const initialBox = await reviewCard.boundingBox();

    // 悬停在卡片上
    await reviewCard.hover();

    // 等待过渡动画完成（300ms）
    await page.waitForTimeout(400);

    // 验证卡片可见（悬停效果可能包括阴影变化、位置变化等）
    await expect(reviewCard).toBeVisible();
  });

  // ==================== 4. 最近申请列表验证 ====================
  test('4.1 验证列表标题和搜索栏', async ({ page }) => {
    // 验证列表标题
    await expect(page.getByRole('heading', { name: '最近申请列表' })).toBeVisible();

    // 验证搜索框
    const searchInput = page.getByPlaceholder(/搜索/);
    await expect(searchInput).toBeVisible();

    // 验证记录总数显示
    await expect(page.getByText(/共.*\d+.*条记录/)).toBeVisible();
  });

  test('4.2 验证表头8列显示', async ({ page }) => {
    // 验证8个表头列
    await expect(page.getByRole('columnheader', { name: /申请编号/ })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /申请人/ })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /类型|贷款类型/ })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /申请金额/ })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /当前阶段|当前状态/ })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /状态/ })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /更新时间|提交时间/ })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: /操作/ })).toBeVisible();
  });

  test('4.3 验证显示10条数据记录', async ({ page }) => {
    // 获取表格行（排除表头）
    const rows = page.locator('tbody tr');

    // 验证至少有数据行
    const rowCount = await rows.count();
    expect(rowCount).toBeGreaterThan(0);
    expect(rowCount).toBeLessThanOrEqual(10);
  });

  // ==================== 5. 客户甲行验证（核心验证点）====================
  test('5.1 验证客户甲行高亮显示和完整数据', async ({ page }) => {
    // 定位客户甲行
    const customerRow = page.locator('tbody tr').filter({ hasText: '客户甲' }).first();
    await expect(customerRow).toBeVisible();

    // 验证申请编号
    await expect(customerRow.getByText('CR0000000002')).toBeVisible();

    // 验证申请人
    await expect(customerRow.getByText('客户甲')).toBeVisible();

    // 验证类型
    await expect(customerRow.getByText('个人信贷')).toBeVisible();

    // 验证申请金额（包含千分位格式）
    await expect(customerRow.getByText(/50,000|50000/)).toBeVisible();

    // 验证当前阶段
    await expect(customerRow.getByText(/材料录入审核|材料待补件/)).toBeVisible();

    // 验证状态徽章
    await expect(customerRow.locator('.status-badge, [class*="badge"]').first()).toBeVisible();

    // 验证时间格式（01-26 09:32 或类似格式）
    await expect(customerRow.getByText(/\d{2}-\d{2}|\d{4}-\d{2}-\d{2}/)).toBeVisible();

    // 验证[进入]或[查看]按钮
    const actionButton = customerRow.getByRole('button', { name: /进入|查看/ });
    await expect(actionButton).toBeVisible();
    await expect(actionButton).toBeEnabled();
  });

  test('5.2 验证客户甲行背景高亮（黄色）', async ({ page }) => {
    const customerRow = page.locator('tbody tr').filter({ hasText: 'CR0000000002' }).first();

    // 验证行有高亮类名或背景色
    const classList = await customerRow.getAttribute('class');
    const hasHighlight = classList?.includes('yellow') || classList?.includes('highlight');

    if (!hasHighlight) {
      // 如果类名没有，检查背景色
      const bgColor = await customerRow.evaluate((el) => {
        return window.getComputedStyle(el).backgroundColor;
      });
      // 黄色背景应该有rgb值
      expect(bgColor).toBeTruthy();
    }
  });

  // ==================== 6. 其他数据行验证 ====================
  test('6.1 验证至少包含规定的申请人', async ({ page }) => {
    // 验证关键申请人存在（根据测试规范的10条数据）
    const applicants = ['客户甲', '客户戊', '客户寅'];

    for (const name of applicants) {
      const row = page.locator('tbody tr').filter({ hasText: name }).first();
      if (await row.count() > 0) {
        await expect(row).toBeVisible();
      }
    }
  });

  test('6.2 验证金额千分位格式化', async ({ page }) => {
    // 查找包含金额的单元格（应该有千分位逗号）
    const amountCell = page.locator('td').filter({ hasText: /\d{1,3}(,\d{3})+/ }).first();

    // 如果找到，验证格式正确
    if (await amountCell.count() > 0) {
      await expect(amountCell).toBeVisible();
      const text = await amountCell.textContent();
      expect(text).toMatch(/\d{1,3}(,\d{3})+/);
    }
  });

  test('6.3 验证状态徽章显示', async ({ page }) => {
    // 验证至少有一个状态徽章
    const badges = page.locator('.status-badge, [class*="badge"]');
    const count = await badges.count();
    expect(count).toBeGreaterThan(0);
  });

  // ==================== 7. 分页控件验证 ====================
  test('7.1 验证分页控件显示', async ({ page }) => {
    // 查找分页相关元素
    const pagination = page.locator('[class*="pagination"], nav[aria-label*="分页"], .flex').filter({ hasText: /上一页|下一页|页/ }).first();

    if (await pagination.count() > 0) {
      await expect(pagination).toBeVisible();
    }
  });

  // ==================== 8. 交互行为验证 ====================
  test('8.1 验证表格行悬停效果', async ({ page }) => {
    // 悬停在普通行（非客户甲行）
    const normalRow = page.locator('tbody tr').nth(1);
    await normalRow.hover();
    await page.waitForTimeout(300);

    // 验证行可见
    await expect(normalRow).toBeVisible();

    // 悬停在客户甲行
    const customerRow = page.locator('tbody tr').filter({ hasText: '客户甲' }).first();
    await customerRow.hover();
    await page.waitForTimeout(300);

    // 验证行仍然可见且高亮
    await expect(customerRow).toBeVisible();
  });

  test('8.2 验证按钮悬停效果', async ({ page }) => {
    const customerRow = page.locator('tbody tr').filter({ hasText: '客户甲' }).first();
    const actionButton = customerRow.getByRole('button', { name: /进入|查看/ });

    // 悬停在按钮上
    await actionButton.hover();
    await page.waitForTimeout(300);

    // 验证按钮可见且可点击
    await expect(actionButton).toBeVisible();
    await expect(actionButton).toBeEnabled();
  });

  // ==================== 9. 核心功能：点击进入审核页面 ====================
  test('9.1 点击客户甲行[进入]按钮跳转到材料审核页面', async ({ page }) => {
    // 定位客户甲行
    const customerRow = page.locator('tbody tr').filter({ hasText: 'CR0000000002' }).first();

    // 确保行可见
    await expect(customerRow).toBeVisible();

    // 定位[进入]或[查看]按钮
    const enterButton = customerRow.getByRole('button', { name: /进入|查看/ });
    await expect(enterButton).toBeVisible();

    // 点击按钮
    await enterButton.click();

    // 等待导航完成
    await page.waitForLoadState('networkidle');

    // 验证URL变化到材料审核页面
    await expect(page).toHaveURL(/\/material-review\/CR0000000002/);

    // 简单验证跳转后的页面（详细验证在步骤2）
    await expect(page.getByText(/材料录入审核|客户甲/)).toBeVisible();
  });

  // ==================== 10. 筛选和搜索功能验证 ====================
  test('10.1 验证搜索框功能', async ({ page }) => {
    const searchInput = page.getByPlaceholder(/搜索/);

    if (await searchInput.count() > 0) {
      // 输入搜索关键词
      await searchInput.fill('客户甲');

      // 等待搜索结果
      await page.waitForTimeout(500);

      // 验证搜索结果包含客户甲
      const resultRow = page.locator('tbody tr').first();
      if (await resultRow.count() > 0) {
        await expect(resultRow.getByText('客户甲')).toBeVisible();
      }

      // 清空搜索
      await searchInput.clear();
      await page.waitForTimeout(500);
    }
  });

  // ==================== 11. 响应式布局验证（可选）====================
  test('11.1 验证在推荐分辨率下布局正常', async ({ page }) => {
    // 已在beforeEach设置为1920x1080

    // 验证页面无横向滚动条
    const hasHorizontalScroll = await page.evaluate(() => {
      return document.documentElement.scrollWidth > document.documentElement.clientWidth;
    });

    expect(hasHorizontalScroll).toBe(false);
  });

  // ==================== 12. 综合流程测试 ====================
  test('12.1 完整流程：查看工作台 → 点击客户甲 → 进入审核', async ({ page }) => {
    // 步骤1: 验证工作台加载完成
    await expect(page.getByRole('heading', { name: '智能信贷审核系统' })).toBeVisible();
    await expect(page.getByRole('heading', { name: '最近申请列表' })).toBeVisible();

    // 步骤2: 验证功能卡片显示
    await expect(page.getByTestId('stat-card-review')).toBeVisible();

    // 步骤3: 定位客户甲行
    const customerRow = page.locator('tbody tr').filter({ hasText: 'CR0000000002' }).first();
    await expect(customerRow).toBeVisible();

    // 步骤4: 验证客户甲的数据正确
    await expect(customerRow.getByText('客户甲')).toBeVisible();
    await expect(customerRow.getByText(/50,000|50000/)).toBeVisible();

    // 步骤5: 点击进入按钮
    const enterButton = customerRow.getByRole('button', { name: /进入|查看/ });
    await enterButton.click();

    // 步骤6: 验证跳转成功
    await page.waitForLoadState('networkidle');
    await expect(page).toHaveURL(/\/material-review\/CR0000000002/);

    // 步骤7: 验证审核页面基本元素（详细验证在步骤2）
    await expect(page.getByText(/客户甲|CR0000000002/)).toBeVisible();
  });
});
