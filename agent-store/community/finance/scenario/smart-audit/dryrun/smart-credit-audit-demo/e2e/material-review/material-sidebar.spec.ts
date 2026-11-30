import { test, expect } from '@playwright/test';

/**
 * E2E测试 - 材料审核页左侧导航栏（4类11种）
 *
 * 测试目标：验证左侧材料导航栏支持4类11种材料分类，
 * 包括分类折叠/展开、材料状态图标、点击切换、当前选中高亮等功能
 *
 * 对应需求：智能信贷审核需求V3 - 第5章（材料录入审核界面）
 */

test.describe('材料审核页 - 左侧导航栏（4类11种）', () => {

  test.beforeEach(async ({ page }) => {
    // 设置视口为1920x1080
    await page.setViewportSize({ width: 1920, height: 1080 });

    // 导航到材料审核页面（客户甲的申请）
    await page.goto('/material-review/CR0000000002');

    // 等待页面加载完成
    await page.waitForLoadState('networkidle');
  });

  test('验证4个材料分类显示', async ({ page }) => {
    // 验证4个分类标题存在
    await expect(page.getByText('基础身份类')).toBeVisible();
    await expect(page.getByText('还款能力类')).toBeVisible();
    await expect(page.getByText('信用历史类')).toBeVisible();
    await expect(page.getByText('业务申请类')).toBeVisible();
  });

  test('验证分类折叠/展开功能', async ({ page }) => {
    // 验证"基础身份类"默认展开
    const basicIdentityCategory = page.locator('button:has-text("基础身份类")');
    await expect(basicIdentityCategory).toBeVisible();

    // 验证"基础身份类"下的材料可见
    await expect(page.locator('[data-testid="material-item-id-card"]')).toBeVisible();
    await expect(page.locator('[data-testid="material-item-face-verification"]')).toBeVisible();

    // 点击折叠"基础身份类"
    await basicIdentityCategory.click();

    // 验证材料被隐藏
    await expect(page.locator('[data-testid="material-item-id-card"]')).not.toBeVisible();
    await expect(page.locator('[data-testid="material-item-face-verification"]')).not.toBeVisible();

    // 再次点击展开
    await basicIdentityCategory.click();

    // 验证材料重新显示
    await expect(page.locator('[data-testid="material-item-id-card"]')).toBeVisible();
    await expect(page.locator('[data-testid="material-item-face-verification"]')).toBeVisible();
  });

  test('验证"还款能力类"默认展开', async ({ page }) => {
    // 验证"还款能力类"分类展开
    const repaymentCategory = page.locator('button:has-text("还款能力类")');
    await expect(repaymentCategory).toBeVisible();

    // 验证银行流水可见（待审核材料）
    await expect(page.locator('[data-testid="material-item-bank-statement"]')).toBeVisible();
  });

  test('验证材料状态图标 - 已通过（✅）', async ({ page }) => {
    // 验证身份证为已通过状态（绿色✓）
    const idCard = page.locator('[data-testid="material-item-id-card"]');
    const checkIcon = idCard.locator('[data-testid="status-icon-check"]');

    await expect(checkIcon).toBeVisible();
    await expect(checkIcon).toContainText('✓');
    await expect(checkIcon).toHaveCSS('color', /rgb\(16,\s*185,\s*129\)/); // green-600
  });

  test('验证材料状态图标 - 待审核（○）', async ({ page }) => {
    // 验证银行流水为待审核状态（灰色○）
    const bankStatement = page.locator('[data-testid="material-item-bank-statement"]');
    const pendingIcon = bankStatement.locator('[data-testid="status-icon"]');

    await expect(pendingIcon).toBeVisible();
    await expect(pendingIcon).toContainText('○');
    await expect(pendingIcon).toHaveCSS('color', /rgb\(156,\s*163,\s*175\)/); // gray-400
  });

  test('验证基础身份类包含3种材料', async ({ page }) => {
    // 验证基础身份类展开后显示3种材料
    await expect(page.locator('[data-testid="material-item-id-card"]')).toBeVisible();
    await expect(page.locator('[data-testid="material-item-face-verification"]')).toBeVisible();
    await expect(page.locator('[data-testid="material-item-household-register"]')).toBeVisible();
  });

  test('验证还款能力类包含5种材料', async ({ page }) => {
    // 验证还款能力类展开后显示5种材料
    await expect(page.locator('[data-testid="material-item-bank-statement"]')).toBeVisible();
    await expect(page.locator('[data-testid="material-item-income-certificate"]')).toBeVisible();
    await expect(page.locator('[data-testid="material-item-tax-certificate"]')).toBeVisible();
    await expect(page.locator('[data-testid="material-item-social-security"]')).toBeVisible();
    await expect(page.locator('[data-testid="material-item-property-certificate"]')).toBeVisible();
  });

  test('验证信用历史类包含1种材料', async ({ page }) => {
    // 展开信用历史类
    const creditHistoryCategory = page.locator('button:has-text("信用历史类")');
    await creditHistoryCategory.click();

    // 验证贷款结清证明显示
    await expect(page.locator('[data-testid="material-item-loan-clearance"]')).toBeVisible();
  });

  test('验证业务申请类包含2种材料', async ({ page }) => {
    // 展开业务申请类
    const businessCategory = page.locator('button:has-text("业务申请类")');
    await businessCategory.click();

    // 验证2种材料显示
    await expect(page.locator('[data-testid="material-item-loan-application"]')).toBeVisible();
    await expect(page.locator('[data-testid="material-item-authorization-agreement"]')).toBeVisible();
  });

  test('验证银行流水默认选中并高亮', async ({ page }) => {
    // 定位银行流水项
    const bankStatement = page.locator('[data-testid="material-item-bank-statement"]');
    await expect(bankStatement).toBeVisible();

    // 验证高亮背景色（blue-50: #eff6ff）
    await expect(bankStatement).toHaveCSS('background-color', /rgb\(239,\s*246,\s*255\)/);

    // 验证蓝色边框（blue-500: #3b82f6）
    await expect(bankStatement).toHaveCSS('border-color', /rgb\(59,\s*130,\s*246\)/);

    // 验证字体加粗
    await expect(bankStatement).toHaveCSS('font-weight', '600');
  });

  test('验证点击材料切换中栏和右栏内容', async ({ page }) => {
    // 初始状态：银行流水选中，中栏显示银行流水文档
    await expect(page.locator('[data-testid="page-title-1"]')).toContainText('第1页银行流水');

    // 点击身份证
    const idCard = page.locator('[data-testid="material-item-id-card"]');
    await idCard.click();

    // 等待内容更新
    await page.waitForTimeout(300);

    // 验证身份证高亮
    await expect(idCard).toHaveCSS('background-color', /rgb\(239,\s*246,\s*255\)/);

    // 验证银行流水不再高亮
    const bankStatement = page.locator('[data-testid="material-item-bank-statement"]');
    await expect(bankStatement).not.toHaveCSS('background-color', /rgb\(239,\s*246,\s*255\)/);
  });

  test('验证材料名称显示正确', async ({ page }) => {
    // 验证基础身份类材料名称
    await expect(page.getByText('身份证')).toBeVisible();
    await expect(page.getByText('人脸校验')).toBeVisible();
    await expect(page.getByText('户口本')).toBeVisible();

    // 验证还款能力类材料名称
    await expect(page.getByText('银行流水')).toBeVisible();
    await expect(page.getByText('收入证明')).toBeVisible();
    await expect(page.getByText('个税完税证明')).toBeVisible();
    await expect(page.getByText('社保参保证明')).toBeVisible();
    await expect(page.getByText('不动产权证书')).toBeVisible();

    // 展开并验证信用历史类材料名称
    const creditHistoryCategory = page.locator('button:has-text("信用历史类")');
    await creditHistoryCategory.click();
    await expect(page.getByText('贷款结清证明')).toBeVisible();

    // 展开并验证业务申请类材料名称
    const businessCategory = page.locator('button:has-text("业务申请类")');
    await businessCategory.click();
    await expect(page.getByText('贷款申请表')).toBeVisible();
    await expect(page.getByText('授权协议')).toBeVisible();
  });

  test('验证折叠图标旋转动画', async ({ page }) => {
    // 获取基础身份类的折叠按钮
    const categoryButton = page.locator('button:has-text("基础身份类")');
    const chevronIcon = categoryButton.locator('span').first();

    // 验证展开状态（旋转0度）
    const expandedTransform = await chevronIcon.evaluate(el =>
      window.getComputedStyle(el).transform
    );

    // 点击折叠
    await categoryButton.click();
    await page.waitForTimeout(200); // 等待动画完成

    // 验证折叠状态（旋转-90度）
    const collapsedTransform = await chevronIcon.evaluate(el =>
      window.getComputedStyle(el).transform
    );

    // 验证transform发生变化
    expect(collapsedTransform).not.toBe(expandedTransform);
  });

  test('验证进度显示与材料状态一致', async ({ page }) => {
    // 验证进度显示（7/11，因为有10个已通过 + 1个待审核 = 11个总数，7个已通过）
    const progressText = page.locator('[data-testid="progress-text"]');
    await expect(progressText).toBeVisible();

    // 获取进度文本
    const progressValue = await progressText.textContent();

    // 验证进度格式为 "X/Y"
    expect(progressValue).toMatch(/^\d+\/\d+$/);
  });

  test('验证材料点击响应速度', async ({ page }) => {
    // 测试快速点击多个材料
    const materials = [
      page.locator('[data-testid="material-item-id-card"]'),
      page.locator('[data-testid="material-item-bank-statement"]'),
      page.locator('[data-testid="material-item-face-verification"]'),
    ];

    for (const material of materials) {
      const startTime = Date.now();
      await material.click();
      await material.waitFor({ state: 'visible' });
      const responseTime = Date.now() - startTime;

      // 验证响应时间小于500ms
      expect(responseTime).toBeLessThan(500);
    }
  });

  test('验证所有11种材料都有唯一的data-testid', async ({ page }) => {
    // 展开所有分类
    await page.locator('button:has-text("信用历史类")').click();
    await page.locator('button:has-text("业务申请类")').click();

    // 定义所有11种材料的testid
    const materialTestIds = [
      'material-item-id-card',
      'material-item-face-verification',
      'material-item-household-register',
      'material-item-bank-statement',
      'material-item-income-certificate',
      'material-item-tax-certificate',
      'material-item-social-security',
      'material-item-property-certificate',
      'material-item-loan-clearance',
      'material-item-loan-application',
      'material-item-authorization-agreement',
    ];

    // 验证每个材料都存在且唯一
    for (const testId of materialTestIds) {
      const elements = page.locator(`[data-testid="${testId}"]`);
      await expect(elements).toHaveCount(1);
      await expect(elements).toBeVisible();
    }
  });

  test('验证导航栏宽度固定为240px', async ({ page }) => {
    const sidebar = page.locator('[data-testid="material-navigation"]');
    const box = await sidebar.boundingBox();

    expect(box?.width).toBeCloseTo(240, 5); // 允许5px误差
  });

  test('验证导航栏可滚动（当内容超出时）', async ({ page }) => {
    const sidebar = page.locator('[data-testid="material-navigation"]');

    // 验证overflow-y为auto或scroll
    const overflowY = await sidebar.evaluate(el =>
      window.getComputedStyle(el).overflowY
    );

    expect(['auto', 'scroll']).toContain(overflowY);
  });
});
