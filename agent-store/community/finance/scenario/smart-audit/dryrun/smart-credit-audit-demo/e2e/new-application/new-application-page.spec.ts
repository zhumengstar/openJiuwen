import { test, expect } from '@playwright/test'

/**
 * 新建贷款申请页 E2E 测试
 *
 * 测试内容：
 * 1. 申请人基本信息展示（9个字段）
 * 2. 申请材料确认区（4类11种）
 * 3. 征信授权确认
 * 4. 提交申请流程
 */

test.describe('新建贷款申请页', () => {
  test.beforeEach(async ({ page }) => {
    // 访问新建申请页
    await page.goto('http://localhost:3000/new-application')
  })

  test('应正确展示页面标题和基本布局', async ({ page }) => {
    // 验证页面标题
    await expect(page.getByRole('heading', { name: '新建贷款申请' })).toBeVisible()

    // 验证三大区域存在
    await expect(page.getByText('申请人信息')).toBeVisible()
    await expect(page.getByText('申请材料确认')).toBeVisible()
    await expect(page.getByText('征信授权确认')).toBeVisible()
  })

  test('应正确展示申请人基本信息（9个字段）', async ({ page }) => {
    // 申请人姓名
    await expect(page.getByText('申请人姓名')).toBeVisible()
    await expect(page.getByText('客户甲')).toBeVisible()

    // 证件号码
    await expect(page.getByText('证件号码')).toBeVisible()
    await expect(page.getByText('000000********0000')).toBeVisible()

    // 手机号码
    await expect(page.getByText('手机号码')).toBeVisible()
    await expect(page.getByText('138****0000')).toBeVisible()

    // 贷款类型
    await expect(page.getByText('贷款类型')).toBeVisible()
    await expect(page.getByText('个人信用贷')).toBeVisible()

    // 申请金额
    await expect(page.getByText('申请金额')).toBeVisible()
    await expect(page.getByText('600,000')).toBeVisible()

    // 贷款期限
    await expect(page.getByText('贷款期限')).toBeVisible()
    await expect(page.getByText('36个月')).toBeVisible()

    // 月收入
    await expect(page.getByText('月收入')).toBeVisible()
    await expect(page.getByText('50,000')).toBeVisible()

    // 贷款用途
    await expect(page.getByText('贷款用途')).toBeVisible()
    await expect(page.getByText('消费')).toBeVisible()

    // 工作单位
    await expect(page.getByText('工作单位')).toBeVisible()
    await expect(page.getByText('示例科技有限公司')).toBeVisible()
  })

  test('应按4类分组展示申请材料（11种）', async ({ page }) => {
    // 基础身份类 (3种)
    const identitySection = page.locator('section', { hasText: '基础身份类' })
    await expect(identitySection).toBeVisible()
    await expect(identitySection.getByText('身份证')).toBeVisible()
    await expect(identitySection.getByText('人脸校验')).toBeVisible()
    await expect(identitySection.getByText('户口本')).toBeVisible()

    // 还款能力类 (5种)
    const repaymentSection = page.locator('section', { hasText: '还款能力类' })
    await expect(repaymentSection).toBeVisible()
    await expect(repaymentSection.getByText('银行流水')).toBeVisible()
    await expect(repaymentSection.getByText('收入证明')).toBeVisible()
    await expect(repaymentSection.getByText('个税完税证明')).toBeVisible()
    await expect(repaymentSection.getByText('社保参保证明')).toBeVisible()
    await expect(repaymentSection.getByText('不动产权证书')).toBeVisible()

    // 信用历史类 (1种)
    const creditHistorySection = page.locator('section', { hasText: '信用历史类' })
    await expect(creditHistorySection).toBeVisible()
    await expect(creditHistorySection.getByText('贷款结清证明')).toBeVisible()

    // 业务申请类 (2种)
    const businessSection = page.locator('section', { hasText: '业务申请类' })
    await expect(businessSection).toBeVisible()
    await expect(businessSection.getByText('贷款申请表')).toBeVisible()
    await expect(businessSection.getByText('授权协议')).toBeVisible()
  })

  test('应正确展示材料状态标识', async ({ page }) => {
    // 银行流水：已上传3页
    const bankStatement = page.locator('div', { hasText: /^银行流水$/ }).first()
    await expect(bankStatement.locator('..')).toContainText('✅ 3页')

    // 人脸校验：已完成
    const faceVerification = page.locator('div', { hasText: /^人脸校验$/ }).first()
    await expect(faceVerification.locator('..')).toContainText('✅ 已完成')

    // 可选材料：显示"○ 可选"
    const optionalMaterial = page.locator('div', { hasText: /^个税完税证明$/ }).first()
    await expect(optionalMaterial.locator('..')).toContainText('○ 可选')
  })

  test('应正确展示征信授权确认复选框', async ({ page }) => {
    const checkbox = page.getByRole('checkbox', { name: /同意授权.*查询.*征信/ })
    await expect(checkbox).toBeVisible()
    await expect(checkbox).not.toBeChecked()

    // 验证说明文字
    await expect(page.getByText('本人同意授权贵行查询本人人行征信报告')).toBeVisible()
  })

  test('征信授权复选框应可勾选和取消', async ({ page }) => {
    const checkbox = page.getByRole('checkbox', { name: /同意授权.*查询.*征信/ })

    // 初始未勾选
    await expect(checkbox).not.toBeChecked()

    // 勾选
    await checkbox.check()
    await expect(checkbox).toBeChecked()

    // 取消勾选
    await checkbox.uncheck()
    await expect(checkbox).not.toBeChecked()
  })

  test('未勾选授权时提交按钮应禁用', async ({ page }) => {
    const submitButton = page.getByRole('button', { name: '提交申请' })
    await expect(submitButton).toBeVisible()
    await expect(submitButton).toBeDisabled()
  })

  test('勾选授权后提交按钮应启用', async ({ page }) => {
    const checkbox = page.getByRole('checkbox', { name: /同意授权.*查询.*征信/ })
    const submitButton = page.getByRole('button', { name: '提交申请' })

    // 勾选授权
    await checkbox.check()

    // 提交按钮应启用
    await expect(submitButton).toBeEnabled()
  })

  test('应展示取消和提交按钮', async ({ page }) => {
    await expect(page.getByRole('button', { name: '取消' })).toBeVisible()
    await expect(page.getByRole('button', { name: '提交申请' })).toBeVisible()
  })

  test('点击取消按钮应返回首页', async ({ page }) => {
    await page.getByRole('button', { name: '取消' }).click()
    await expect(page).toHaveURL('http://localhost:3000/')
  })

  test('完整提交流程：勾选授权→提交→跳转到材料审核页', async ({ page }) => {
    // 1. 勾选征信授权
    const checkbox = page.getByRole('checkbox', { name: /同意授权.*查询.*征信/ })
    await checkbox.check()

    // 2. 点击提交按钮
    const submitButton = page.getByRole('button', { name: '提交申请' })
    await submitButton.click()

    // 3. 应显示加载状态或成功提示（可选）
    // await expect(page.getByText(/提交中|提交成功/)).toBeVisible()

    // 4. 应跳转到材料审核页
    await expect(page).toHaveURL(/\/material-review\/CR\d+/)

    // 5. 验证材料审核页基本元素
    await expect(page.getByText('客户甲')).toBeVisible()
  })

  test('材料卡片应显示缩略图占位符', async ({ page }) => {
    // 验证至少有一个材料卡片有缩略图区域
    const materialCards = page.locator('[data-testid="material-card"]')
    await expect(materialCards.first()).toBeVisible()

    // 验证缩略图区域存在（可能是图片或占位符）
    const thumbnail = materialCards.first().locator('[data-testid="material-thumbnail"]')
    await expect(thumbnail).toBeVisible()
  })
})
