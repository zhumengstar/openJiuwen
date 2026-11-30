import { test, expect } from '@playwright/test';

test.describe('步骤1.6：最近申请列表容器验证', () => {
  test.beforeEach(async ({ page }) => {
    // 设置视口为1920x1080
    await page.setViewportSize({ width: 1920, height: 1080 });
    // 导航到首页
    await page.goto('/');
  });

  test('应该验证列表标题"最近申请列表"显示正确', async ({ page }) => {
    const title = page.locator('text=最近申请列表').or(
      page.locator('h2, h3').filter({ hasText: '最近申请列表' })
    );
    await expect(title).toBeVisible();
  });

  test('应该验证列表标题样式（18px, 600字重, gray-900）', async ({ page }) => {
    const title = page.locator('h2, h3, div').filter({ hasText: /^最近申请列表$/ }).first();
    await expect(title).toBeVisible();

    const styles = await title.evaluate(el => {
      const style = window.getComputedStyle(el);
      return {
        fontSize: style.fontSize,
        fontWeight: style.fontWeight,
        color: style.color,
      };
    });

    // 验证字体大小为18px
    expect(styles.fontSize).toBe('18px');

    // 验证字体粗细为600
    expect(['600', 'semibold']).toContain(styles.fontWeight);

    // 验证颜色为gray-900（#111827 = rgb(17, 24, 39)）
    expect(styles.color).toBe('rgb(17, 24, 39)');
  });

  test('应该验证搜索框存在且placeholder正确', async ({ page }) => {
    const searchInput = page.getByPlaceholder('搜索申请人/编号').or(
      page.locator('input[type="text"]').filter({ hasText: '' })
    );
    await expect(searchInput.first()).toBeVisible();

    const placeholder = await searchInput.first().getAttribute('placeholder');
    expect(placeholder).toBe('搜索申请人/编号');
  });

  test('应该验证筛选下拉框存在', async ({ page }) => {
    // 验证"全部阶段"筛选框
    const stageFilter = page.locator('text=全部阶段').or(
      page.locator('select, button').filter({ hasText: '全部阶段' })
    );
    await expect(stageFilter.first()).toBeVisible();

    // 验证"全部状态"筛选框
    const statusFilter = page.locator('text=全部状态').or(
      page.locator('select, button').filter({ hasText: '全部状态' })
    );
    await expect(statusFilter.first()).toBeVisible();
  });

  test('应该验证记录总数显示"共156条记录"', async ({ page }) => {
    const totalCount = page.locator('text=共156条记录').or(
      page.locator('span, div').filter({ hasText: /共\s*156\s*条记录/ })
    );
    await expect(totalCount.first()).toBeVisible();
  });

  test('应该验证表格容器底部间距正确', async ({ page }) => {
    // 定位表格容器（最近申请列表的容器）
    const tableContainer = page.locator('table').locator('..').or(
      page.locator('[data-testid="applications-table"]').locator('..')
    );

    const marginBottom = await tableContainer.evaluate(el => {
      return window.getComputedStyle(el).marginBottom;
    });

    // 验证底部间距存在（具体值可能因设计而异，这里验证不为0）
    expect(marginBottom).not.toBe('0px');
  });

  test('应该验证搜索和筛选栏布局为flex', async ({ page }) => {
    // 定位搜索和筛选栏容器
    const filterBar = page.locator('input[placeholder="搜索申请人/编号"]').locator('..').locator('..');

    const display = await filterBar.evaluate(el => {
      return window.getComputedStyle(el).display;
    });

    expect(['flex', 'grid']).toContain(display);
  });

  test('应该验证搜索框宽度合理（约320px）', async ({ page }) => {
    const searchInput = page.getByPlaceholder('搜索申请人/编号').first();
    await expect(searchInput).toBeVisible();

    const box = await searchInput.boundingBox();
    // 验证宽度在合理范围内（允许一定误差）
    expect(box?.width).toBeGreaterThan(250);
    expect(box?.width).toBeLessThan(400);
  });

  test('应该验证筛选下拉框宽度合理（约160px）', async ({ page }) => {
    const stageFilter = page.locator('select, button').filter({ hasText: '全部阶段' }).first();
    await expect(stageFilter).toBeVisible();

    const box = await stageFilter.boundingBox();
    // 验证宽度在合理范围内
    expect(box?.width).toBeGreaterThan(120);
    expect(box?.width).toBeLessThan(200);
  });
});
