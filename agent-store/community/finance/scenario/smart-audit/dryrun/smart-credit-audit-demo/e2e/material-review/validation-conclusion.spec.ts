/**
 * 材料完整性校验结论 E2E 测试
 *
 * 测试完整的用户交互流程：
 * 1. 导航到材料审核页面
 * 2. 确认OCR解析结果后自动切换到校验结论Tab
 * 3. 查看校验摘要和详细结果
 * 4. 打回补件操作
 */

import { test, expect } from '@playwright/test'
import { loginAsRole } from '../helpers/auth'
import { TEST_USERS, TEST_APPLICATION, TEST_MATERIALS } from '../helpers/test-data'

test.describe('材料完整性校验结论 Tab', () => {
  test.beforeEach(async ({ page }) => {
    // 登录为录审专员
    await loginAsRole(page, TEST_USERS.REVIEW_OFFICER.roleCode)

    // 导航到客户甲的申请
    const applicationRow = page.locator(`tr:has-text("${TEST_APPLICATION.number}")`)
    await applicationRow.getByRole('button', { name: /进入|查看/ }).click()

    // 等待材料审核页面加载
    await page.waitForURL(/\/material-review\/.*/, { timeout: 10000 })

    // 点击银行流水材料
    await page.getByText(TEST_MATERIALS.BANK_STATEMENT.name).click()

    // 验证解析结果Tab是默认选中
    await expect(page.getByRole('tab', { name: /解析结果/ }))
      .toHaveAttribute('aria-selected', 'true')

    // 点击"确认无误"按钮（假设此按钮存在于解析结果Tab）
    const confirmButton = page.getByRole('button', { name: /确认|无误/ })
    if (await confirmButton.isVisible()) {
      await confirmButton.click()
    }
  })

  test('应该在确认OCR后自动切换到校验结论Tab', async ({ page }) => {
    // 验证自动切换
    await expect(page.getByRole('tab', { name: /校验结论|完整性校验结论/ }))
      .toHaveAttribute('aria-selected', 'true')
  })

  test('应该显示校验摘要', async ({ page }) => {
    // 切换到校验结论Tab（如果没有自动切换）
    await page.getByRole('tab', { name: /校验结论|完整性校验结论/ }).click()

    // 验证摘要显示
    await expect(page.getByText(/通过:\s*2/)).toBeVisible()
    await expect(page.getByText(/不通过:\s*1/)).toBeVisible()
  })

  test('应该显示失败项的详细信息', async ({ page }) => {
    // 切换到校验结论Tab
    await page.getByRole('tab', { name: /校验结论|完整性校验结论/ }).click()

    // 验证失败项
    await expect(page.getByText('图像完整性')).toBeVisible()
    await expect(page.getByText(/不通过/)).toBeVisible()

    // 验证失败原因
    await expect(page.getByText(/反光/)).toBeVisible()

    // 验证涉及区域
    await expect(page.getByText(/涉及区域.*第2页.*第3页/)).toBeVisible()
  })

  test('应该显示通过项的成功状态', async ({ page }) => {
    // 切换到校验结论Tab
    await page.getByRole('tab', { name: /校验结论|完整性校验结论/ }).click()

    // 验证通过项
    await expect(page.getByText('周期完整性')).toBeVisible()
    await expect(page.getByText('内容完整性')).toBeVisible()

    // 验证通过标识
    const passedItems = page.locator('text=/周期完整性|内容完整性/')
      .locator('..')
      .locator('text=/✓|通过/')
    await expect(passedItems.first()).toBeVisible()
  })

  test('应该打开打回补件对话框并显示AI生成的原因', async ({ page }) => {
    // 切换到校验结论Tab
    await page.getByRole('tab', { name: /校验结论|完整性校验结论/ }).click()

    // 点击打回补件按钮
    await page.getByRole('button', { name: /打回补件|打回|驳回/ }).click()

    // 验证对话框出现
    const dialog = page.getByRole('dialog')
    await expect(dialog).toBeVisible()

    // 验证对话框标题
    await expect(dialog.getByText(/打回材料.*银行流水/)).toBeVisible()

    // 验证AI生成标识
    await expect(dialog.getByText(/AI生成|🤖/)).toBeVisible()

    // 验证打回原因预填充
    const textarea = dialog.getByRole('textbox')
    await expect(textarea).toBeVisible()
    const textareaValue = await textarea.inputValue()
    expect(textareaValue).toContain('反光')
  })

  test('应该允许编辑AI生成的打回原因', async ({ page }) => {
    // 切换到校验结论Tab
    await page.getByRole('tab', { name: /校验结论|完整性校验结论/ }).click()

    // 打开对话框
    await page.getByRole('button', { name: /打回补件|打回|驳回/ }).click()

    // 编辑原因
    const textarea = page.getByRole('textbox')
    await textarea.clear()
    await textarea.fill('图像质量不合格，请重新上传')

    // 验证修改成功
    await expect(textarea).toHaveValue('图像质量不合格，请重新上传')
  })

  test('应该在确认打回后跳转到工作台', async ({ page }) => {
    // 切换到校验结论Tab
    await page.getByRole('tab', { name: /校验结论|完整性校验结论/ }).click()

    // 打开对话框
    await page.getByRole('button', { name: /打回补件|打回|驳回/ }).click()

    // 点击确认
    const dialog = page.getByRole('dialog')
    await dialog.getByRole('button', { name: /确认打回|确认|提交/ }).click()

    // 验证成功提示
    await expect(page.getByText(/打回成功|已打回|操作成功/)).toBeVisible({ timeout: 5000 })

    // 验证跳转到工作台
    await expect(page).toHaveURL(/\/(dashboard|workbench|)$/, { timeout: 10000 })
  })

  test('应该在点击取消后关闭对话框', async ({ page }) => {
    // 切换到校验结论Tab
    await page.getByRole('tab', { name: /校验结论|完整性校验结论/ }).click()

    // 打开对话框
    await page.getByRole('button', { name: /打回补件|打回|驳回/ }).click()

    // 点击取消
    const dialog = page.getByRole('dialog')
    await dialog.getByRole('button', { name: /取消/ }).click()

    // 验证对话框关闭
    await expect(dialog).not.toBeVisible()

    // 验证仍在材料审核页面
    await expect(page).toHaveURL(/\/material-review\/.*/)
  })

  test('应该在全部通过时显示"审核通过"按钮', async ({ page }) => {
    // 注意：此测试需要一个全部通过的测试数据
    // 这里假设我们可以切换到另一个申请或材料

    // 如果当前材料有失败项，此测试会跳过
    const rejectButton = page.getByRole('button', { name: /打回补件|打回|驳回/ })
    if (await rejectButton.isVisible()) {
      test.skip()
      return
    }

    // 验证审核通过按钮存在
    const approveButton = page.getByRole('button', { name: /审核通过|通过/ })
    await expect(approveButton).toBeVisible()
  })
})
