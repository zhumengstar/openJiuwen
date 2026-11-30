import { test, expect } from '@playwright/test';

/**
 * E2E测试 - 步骤2：进入材料录入审核页面
 *
 * 测试目标：验证从工作台点击客户甲的[进入]按钮后，成功跳转到材料录入审核页面，
 * 并自动定位到待审核的银行流水材料，显示7/8进度，源文档预览区显示3页银行流水
 * （第2、3页标红），默认显示"录入解析结果"Tab。
 *
 * 对应需求：智能信贷审核需求V3 - 第5章（材料录入审核界面）、第9章步骤2
 */

test.describe('步骤2：进入材料录入审核页面', () => {

  test.beforeEach(async ({ page }) => {
    // 设置视口为1920x1080（测试规范要求）
    await page.setViewportSize({ width: 1920, height: 1080 });

    // 直接导航到材料审核页面（模拟从步骤1跳转）
    await page.goto('/material-review/CR0000000002');

    // 等待页面加载完成
    await page.waitForLoadState('networkidle');
  });

  test('2.1 验证URL和面包屑导航', async ({ page }) => {
    // 验证URL
    expect(page.url()).toContain('/material-review/CR0000000002');

    // 验证面包屑导航存在
    const breadcrumb = page.locator('[data-testid="breadcrumb"]');
    await expect(breadcrumb).toBeVisible();

    // 验证面包屑文本
    await expect(page.locator('[data-testid="breadcrumb-home"]')).toContainText('首页');
    await expect(page.locator('[data-testid="breadcrumb-review"]')).toContainText('材料录入审核');
    await expect(page.locator('[data-testid="breadcrumb-current"]')).toContainText('客户甲(CR0000000002)');

    // 验证操作记录按钮
    await expect(page.getByRole('button', { name: /操作记录/ })).toBeVisible();
  });

  test('2.2 验证页面整体布局（三栏）', async ({ page }) => {
    // 验证左栏存在且宽度为280px
    const leftPanel = page.locator('[data-testid="material-navigation"]');
    await expect(leftPanel).toBeVisible();
    const leftBox = await leftPanel.boundingBox();
    expect(leftBox?.width).toBeCloseTo(280, 5); // 允许5px误差

    // 验证中栏存在
    const centerPanel = page.locator('[data-testid="document-preview"]');
    await expect(centerPanel).toBeVisible();

    // 验证右栏存在且宽度为520px
    const rightPanel = page.locator('[data-testid="tab-content-area"]');
    await expect(rightPanel).toBeVisible();
    const rightBox = await rightPanel.boundingBox();
    expect(rightBox?.width).toBeCloseTo(520, 5);

    // 验证底部操作栏存在且高度为72px
    const bottomBar = page.locator('[data-testid="bottom-action-bar"]');
    await expect(bottomBar).toBeVisible();
    const bottomBox = await bottomBar.boundingBox();
    expect(bottomBox?.height).toBeCloseTo(72, 5);
  });

  test('2.3 验证左栏进度条和材料导航', async ({ page }) => {
    // 验证标题
    await expect(page.locator('[data-testid="nav-title"]')).toContainText('材料录入审核');

    // 验证进度文字
    await expect(page.locator('[data-testid="progress-label"]')).toContainText('进度');

    // 验证进度数字显示7/8
    await expect(page.locator('[data-testid="progress-text"]')).toContainText('7/8');

    // 验证进度条填充（87.5%）
    const progressBar = page.locator('[data-testid="progress-fill"]');
    const progressWidth = await progressBar.evaluate(el => {
      const parent = el.parentElement;
      if (!parent) return 0;
      return (el.getBoundingClientRect().width / parent.getBoundingClientRect().width) * 100;
    });
    expect(progressWidth).toBeCloseTo(87.5, 2); // 允许2%误差

    // 验证材料分类树
    await expect(page.getByText('基础身份类')).toBeVisible();
    await expect(page.getByText('还款能力类')).toBeVisible();
    await expect(page.getByText('信用历史类')).toBeVisible();
    await expect(page.getByText('业务申请类')).toBeVisible();
  });

  test('2.4 验证银行流水为当前高亮项', async ({ page }) => {
    // 定位银行流水项
    const bankFlowItem = page.locator('[data-testid="material-item-bank-flow"]');
    await expect(bankFlowItem).toBeVisible();

    // 验证高亮背景色（blue-50: #eff6ff）
    await expect(bankFlowItem).toHaveCSS('background-color', /rgb\(239,\s*246,\s*255\)/);

    // 验证蓝色边框（blue-500: #3b82f6）
    await expect(bankFlowItem).toHaveCSS('border-color', /rgb\(59,\s*130,\s*246\)/);

    // 验证状态图标为待审核（○）
    const statusIcon = bankFlowItem.locator('[data-testid="status-icon"]');
    await expect(statusIcon).toBeVisible();
  });

  test('2.5 验证其他材料为已通过状态', async ({ page }) => {
    // 验证身份证为通过状态（绿色✓）
    const idCard = page.locator('[data-testid="material-item-id-card"]');
    const idCardIcon = idCard.locator('[data-testid="status-icon-check"]');
    await expect(idCardIcon).toBeVisible();
    await expect(idCardIcon).toHaveCSS('color', /rgb\(16,\s*185,\s*129\)/); // green-500

    // 验证人脸核验为通过状态
    const faceVerify = page.locator('[data-testid="material-item-face-verify"]');
    await expect(faceVerify.locator('[data-testid="status-icon-check"]')).toBeVisible();

    // 验证社保公积金为通过状态
    const socialSecurity = page.locator('[data-testid="material-item-social-security"]');
    await expect(socialSecurity.locator('[data-testid="status-icon-check"]')).toBeVisible();

    // 验证个税申报为通过状态
    const taxDeclaration = page.locator('[data-testid="material-item-tax"]');
    await expect(taxDeclaration.locator('[data-testid="status-icon-check"]')).toBeVisible();
  });

  test('2.6 验证中栏源文档预览区工具栏', async ({ page }) => {
    // 验证工具栏存在
    const toolbar = page.locator('[data-testid="preview-toolbar"]');
    await expect(toolbar).toBeVisible();

    // 验证工具按钮
    await expect(page.locator('[data-testid="zoom-in-btn"]')).toBeVisible();
    await expect(page.locator('[data-testid="zoom-out-btn"]')).toBeVisible();
    await expect(page.locator('[data-testid="rotate-btn"]')).toBeVisible();
    await expect(page.locator('[data-testid="fullscreen-btn"]')).toBeVisible();

    // 验证缩放比例显示
    await expect(page.locator('[data-testid="zoom-percentage"]')).toContainText('100%');
  });

  test('2.7 验证3页银行流水文档显示', async ({ page }) => {
    // 验证3页银行流水标题
    await expect(page.locator('[data-testid="page-title-1"]')).toContainText('第1页银行流水');
    await expect(page.locator('[data-testid="page-title-2"]')).toContainText('第2页银行流水');
    await expect(page.locator('[data-testid="page-title-3"]')).toContainText('第3页银行流水');

    // 验证3张图片加载成功
    const images = page.locator('[data-testid^="bank-flow-image-"]');
    await expect(images).toHaveCount(3);

    // 验证每张图片都加载完成
    for (let i = 1; i <= 3; i++) {
      const img = page.locator(`[data-testid="bank-flow-image-${i}"]`);
      await expect(img).toBeVisible();

      // 验证图片自然宽度大于0（已加载）
      const naturalWidth = await img.evaluate((el: HTMLImageElement) => el.naturalWidth);
      expect(naturalWidth).toBeGreaterThan(0);
    }
  });

  test('2.8 验证第2、3页红色高亮', async ({ page }) => {
    // 验证第1页无红色高亮
    const page1Container = page.locator('[data-testid="bank-flow-page-1"]');
    const page1Overlay = page1Container.locator('[data-testid="error-overlay"]');
    await expect(page1Overlay).not.toBeVisible();

    // 验证第2页红色边框
    const page2Container = page.locator('[data-testid="bank-flow-page-2"]');
    await expect(page2Container).toHaveCSS('border-color', /rgb\(239,\s*68,\s*68\)/); // red-500
    await expect(page2Container).toHaveCSS('border-width', '3px');

    // 验证第2页浮层文字
    const page2Overlay = page2Container.locator('[data-testid="error-overlay"]');
    await expect(page2Overlay).toBeVisible();
    await expect(page2Overlay).toContainText('图像完整性不通过');
    await expect(page2Overlay).toContainText('反光区域');

    // 验证第3页红色边框
    const page3Container = page.locator('[data-testid="bank-flow-page-3"]');
    await expect(page3Container).toHaveCSS('border-color', /rgb\(239,\s*68,\s*68\)/);
    await expect(page3Container).toHaveCSS('border-width', '3px');

    // 验证第3页浮层文字
    const page3Overlay = page3Container.locator('[data-testid="error-overlay"]');
    await expect(page3Overlay).toBeVisible();
    await expect(page3Overlay).toContainText('图像完整性不通过');
    await expect(page3Overlay).toContainText('反光区域');
  });

  test('2.9 验证右栏Tab标签', async ({ page }) => {
    // 验证2个Tab存在
    const tabs = page.locator('[role="tab"]');
    await expect(tabs).toHaveCount(2);

    // 验证"录入解析结果"Tab为选中状态
    const parseTab = page.getByRole('tab', { name: '录入解析结果' });
    await expect(parseTab).toHaveAttribute('aria-selected', 'true');
    await expect(parseTab).toHaveCSS('color', /rgb\(59,\s*130,\s*246\)/); // blue-600

    // 验证"完整性校验结论"Tab为未选中状态
    const validationTab = page.getByRole('tab', { name: '完整性校验结论' });
    await expect(validationTab).toHaveAttribute('aria-selected', 'false');
    await expect(validationTab).toHaveCSS('color', /rgb\(107,\s*114,\s*128\)/); // gray-500
  });

  test('2.10 验证录入解析结果内容', async ({ page }) => {
    // 验证内容区标题
    await expect(page.locator('[data-testid="parse-result-title"]')).toContainText('录入解析结果');

    // 验证3个页面分隔标题
    await expect(page.getByText(/═+\s*第1页银行流水\s*═+/)).toBeVisible();
    await expect(page.getByText(/═+\s*第2页银行流水\s*═+/)).toBeVisible();
    await expect(page.getByText(/═+\s*第3页银行流水\s*═+/)).toBeVisible();

    // 验证文档信息字段
    await expect(page.getByText('【文档信息】')).toBeVisible();
    await expect(page.getByText('银行名称')).toBeVisible();
    await expect(page.getByText('示例银行A')).toBeVisible();
    await expect(page.getByText('户名')).toBeVisible();
    await expect(page.getByText('客户甲')).toBeVisible();
    await expect(page.getByText('账号')).toBeVisible();
    await expect(page.getByText('00000000****0000000')).toBeVisible();

    // 验证交易时间段
    await expect(page.getByText('【交易时间段】')).toBeVisible();
    await expect(page.getByText('2023-09-03 00:00:00 至 2023-12-31')).toBeVisible();

    // 验证交易明细表格存在
    await expect(page.getByText('【交易明细】')).toBeVisible();
    await expect(page.getByRole('columnheader', { name: '收支' })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: '交易对方' })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: '商品说明' })).toBeVisible();
    await expect(page.getByRole('columnheader', { name: '金额' })).toBeVisible();
  });

  test('2.11 验证交易明细数据样例', async ({ page }) => {
    // 验证表格中存在支出项（红色）
    const expenseCells = page.locator('td:has-text("支出")');
    const firstExpense = expenseCells.first();
    await expect(firstExpense).toBeVisible();
    await expect(firstExpense).toHaveCSS('color', /rgb\(239,\s*68,\s*68\)/); // red-500

    // 验证表格中存在收入项（绿色）
    const incomeCells = page.locator('td:has-text("收入")');
    const firstIncome = incomeCells.first();
    await expect(firstIncome).toBeVisible();
    await expect(firstIncome).toHaveCSS('color', /rgb\(16,\s*185,\s*129\)/); // green-500
  });

  test('2.12 验证工资收入高亮（第2页）', async ({ page }) => {
    // 定位工资收入行（包含"工资代发"的行）
    const salaryRow = page.locator('tr:has-text("工资代发")');

    // 验证高亮背景色（green-50）
    await expect(salaryRow).toHaveCSS('background-color', /rgb\(209,\s*250,\s*229\)/);

    // 验证左侧绿色边框
    await expect(salaryRow).toHaveCSS('border-left-color', /rgb\(16,\s*185,\s*129\)/);
    await expect(salaryRow).toHaveCSS('border-left-width', '4px');

    // 验证金额
    await expect(salaryRow).toContainText('34223.0');
  });

  test('2.13 验证确认按钮初始状态', async ({ page }) => {
    const confirmButton = page.getByRole('button', { name: /确认解析结果/ });

    // 验证按钮存在
    await expect(confirmButton).toBeVisible();

    // 验证初始为禁用状态（内容未滚动到底部）
    await expect(confirmButton).toBeDisabled();
    await expect(confirmButton).toHaveCSS('background-color', /rgb\(156,\s*163,\s*175\)/); // gray-400
  });

  test('2.14 验证底部操作栏步骤状态', async ({ page }) => {
    // 验证步骤进度显示
    const step1 = page.locator('[data-testid="step-indicator-1"]');
    const step2 = page.locator('[data-testid="step-indicator-2"]');

    await expect(step1).toContainText('解析结果');
    await expect(step2).toContainText('校验结论');

    // 验证两个步骤都是未完成状态（灰色○）
    await expect(step1.locator('[data-testid="step-icon"]')).toHaveCSS('color', /rgb\(156,\s*163,\s*175\)/); // gray-400
    await expect(step2.locator('[data-testid="step-icon"]')).toHaveCSS('color', /rgb\(156,\s*163,\s*175\)/);
  });

  test('2.15 验证底部操作按钮初始状态', async ({ page }) => {
    // 验证打回补件按钮为禁用状态
    const rejectButton = page.getByRole('button', { name: /打回补件/ });
    await expect(rejectButton).toBeVisible();
    await expect(rejectButton).toBeDisabled();

    // 验证审核确认按钮为禁用状态
    const approveButton = page.getByRole('button', { name: /审核确认/ });
    await expect(approveButton).toBeVisible();
    await expect(approveButton).toBeDisabled();
  });

  test('2.16 验证页面加载性能', async ({ page }) => {
    const startTime = Date.now();
    await page.goto('/material-review/CR0000000002');
    await page.waitForLoadState('networkidle');
    const loadTime = Date.now() - startTime;

    // 验证页面在3秒内加载完成
    expect(loadTime).toBeLessThan(3000);

    // 验证所有关键元素可见
    await expect(page.locator('[data-testid="nav-title"]')).toBeVisible();
    await expect(page.locator('[data-testid="breadcrumb-current"]')).toContainText('客户甲(CR0000000002)');
    await expect(page.locator('[data-testid="progress-text"]')).toContainText('7/8');
    await expect(page.getByRole('tab', { name: '录入解析结果' })).toBeVisible();
  });
});
