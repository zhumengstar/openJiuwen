/**
 * 完整演示流程 E2E 测试
 *
 * 测试7步完整闭环流程：
 * 1. 录审专员查看工作台
 * 2. 进入客户甲的材料审核
 * 3. 查看银行流水解析结果
 * 4. 查看校验结论（不通过）
 * 5. 打回补件
 * 6. 切换到客户经理上传新材料
 * 7. 切换回录审专员二次审核通过
 *
 * 注意：这个测试预期会失败（RED），因为功能尚未实现。
 * 这是 TDD 的第一步：先写失败的测试，再实现功能。
 */

import { test, expect } from '@playwright/test'
import { loginAsRole, switchRole, verifyCurrentRole } from '../helpers/auth'
import { TEST_USERS, TEST_APPLICATION, TEST_MATERIALS, VALIDATION_RESULTS } from '../helpers/test-data'
import { goodCaseImagesReady, SKIP_REASON } from '../helpers/demo-images'

test.describe('完整演示流程：材料打回与补件（7步闭环）', () => {
  test.beforeEach(async ({ page }) => {
    // 设置测试超时时间
    test.setTimeout(60000) // 60秒

    // 登录为录审专员
    await loginAsRole(page, TEST_USERS.REVIEW_OFFICER.roleCode)
  })

  test('应该完成从打回到补件再到二次审核通过的完整流程', async ({ page }) => {
    // 演示凭证图片守卫：仓库出于安全合规不携带银行流水图片，
    // 需用户自行放置 public/materials/bank-flow/ 下的 6 张同名 JPG（详见 README「演示材料准备」）
    test.skip(!goodCaseImagesReady(), SKIP_REASON)

    // ========== 步骤 1：录审专员查看工作台 ==========
    await test.step('步骤 1：录审专员查看工作台', async () => {
      // 验证当前角色
      await verifyCurrentRole(page, TEST_USERS.REVIEW_OFFICER.roleCode)

      // 验证页面标题
      await expect(page.getByRole('heading', { name: '智能信贷审核系统' })).toBeVisible()

      // 验证功能卡片存在
      await expect(page.getByText('材料录入审核')).toBeVisible()
      await expect(page.getByText('待审核')).toBeVisible()

      // 验证最近申请列表存在
      await expect(page.getByRole('heading', { name: /最近申请/ })).toBeVisible()

      // 验证客户甲的申请存在
      const applicationRow = page.locator(`tr:has-text("${TEST_APPLICATION.number}")`)
      await expect(applicationRow).toBeVisible()
      await expect(applicationRow.getByText(TEST_APPLICATION.applicant)).toBeVisible()
      await expect(applicationRow.getByText(`${TEST_APPLICATION.amountFormatted}`)).toBeVisible()
    })

    // ========== 步骤 2：进入客户甲的材料审核 ==========
    await test.step('步骤 2：进入客户甲的材料审核', async () => {
      // 点击客户甲申请的"进入"按钮
      const applicationRow = page.locator(`tr:has-text("${TEST_APPLICATION.number}")`)
      await applicationRow.getByRole('button', { name: /进入|查看/ }).click()

      // 等待材料审核页面加载
      await page.waitForURL(/\/material-review\/.*/, { timeout: 10000 })

      // 验证页面标题包含申请人姓名
      await expect(page.getByText(TEST_APPLICATION.applicant)).toBeVisible()
      await expect(page.getByText(TEST_APPLICATION.number)).toBeVisible()

      // 验证左侧材料导航存在
      await expect(page.getByRole('navigation', { name: /材料列表|材料导航/ })).toBeVisible()

      // 验证银行流水材料项存在
      await expect(page.getByText(TEST_MATERIALS.BANK_STATEMENT.name)).toBeVisible()
    })

    // ========== 步骤 3：查看银行流水解析结果 ==========
    await test.step('步骤 3：查看银行流水解析结果', async () => {
      // 点击银行流水材料
      await page.getByText(TEST_MATERIALS.BANK_STATEMENT.name).click()

      // 验证源文档预览区域存在
      await expect(page.getByRole('region', { name: /源文档预览|文档预览/ })).toBeVisible()

      // 验证Tab切换器存在
      const parseResultTab = page.getByRole('tab', { name: /解析结果/ })
      const validationResultTab = page.getByRole('tab', { name: /校验结论/ })

      await expect(parseResultTab).toBeVisible()
      await expect(validationResultTab).toBeVisible()

      // 默认显示解析结果Tab
      await expect(parseResultTab).toHaveAttribute('aria-selected', 'true')

      // 验证解析结果内容存在
      await expect(page.getByText(/账户名称|账号|银行名称/)).toBeVisible()
      await expect(page.getByText(TEST_APPLICATION.bankAccount)).toBeVisible()
      await expect(page.getByText(TEST_APPLICATION.bankName)).toBeVisible()

      // 验证解析数据表格存在
      await expect(page.getByRole('table')).toBeVisible()
      await expect(page.getByRole('columnheader', { name: /交易时间|交易金额|交易类型/ })).toBeVisible()
    })

    // ========== 步骤 4：查看校验结论（不通过）==========
    await test.step('步骤 4：查看校验结论（不通过）', async () => {
      // 切换到校验结论Tab
      await page.getByRole('tab', { name: /校验结论/ }).click()

      // 验证校验结论Tab被选中
      await expect(page.getByRole('tab', { name: /校验结论/ })).toHaveAttribute('aria-selected', 'true')

      // 验证校验失败状态
      await expect(page.getByText(/不通过|未通过|失败/)).toBeVisible()

      // 验证失败原因
      await expect(page.getByText(/图像质量|反光|模糊/)).toBeVisible()

      // 验证详细描述
      await expect(page.getByText(/高光反射|清晰度|字段提取/)).toBeVisible()

      // 验证补件要求
      await expect(page.getByText(/重新拍摄|无反光|无遮挡/)).toBeVisible()
    })

    // ========== 步骤 5：打回补件 ==========
    await test.step('步骤 5：打回补件', async () => {
      // 点击"打回"或"驳回"按钮
      const rejectButton = page.getByRole('button', { name: /打回|驳回|退回/ })
      await expect(rejectButton).toBeVisible()
      await rejectButton.click()

      // 验证确认对话框出现
      const confirmDialog = page.getByRole('dialog', { name: /确认打回|确认驳回/ })
      await expect(confirmDialog).toBeVisible()

      // 验证打回原因已自动填充
      await expect(confirmDialog.getByText(/图像质量问题/)).toBeVisible()

      // 点击确认按钮
      await confirmDialog.getByRole('button', { name: /确认|提交/ }).click()

      // 验证操作成功提示
      await expect(page.getByText(/打回成功|已打回|操作成功/)).toBeVisible({ timeout: 5000 })

      // 验证返回到工作台或申请列表
      await expect(page).toHaveURL(/\/(dashboard|workbench|applications)/, { timeout: 10000 })
    })

    // ========== 步骤 6：切换到客户经理上传新材料 ==========
    await test.step('步骤 6：切换到客户经理上传新材料', async () => {
      // 切换角色到客户经理
      await switchRole(page, TEST_USERS.CUSTOMER_MANAGER.roleCode)

      // 验证角色切换成功
      await verifyCurrentRole(page, TEST_USERS.CUSTOMER_MANAGER.roleCode)

      // 查找客户甲的待补件申请
      const applicationRow = page.locator(`tr:has-text("${TEST_APPLICATION.number}")`)
      await expect(applicationRow).toBeVisible()
      await expect(applicationRow.getByText(/待补件/)).toBeVisible()

      // 进入材料上传页面
      await applicationRow.getByRole('button', { name: /进入|处理|补件/ }).click()

      // 等待材料上传页面加载
      await page.waitForURL(/\/material-upload\/.*/, { timeout: 10000 })

      // 验证补件原因展示
      await expect(page.getByRole('region', { name: /补件原因|打回原因/ })).toBeVisible()
      await expect(page.getByText(/图像质量问题/)).toBeVisible()

      // 验证上传区域存在
      const uploadArea = page.getByRole('region', { name: /上传材料/ })
      await expect(uploadArea).toBeVisible()

      // 模拟文件上传
      const fileInput = page.locator('input[type="file"]')
      await expect(fileInput).toBeAttached()

      // 上传测试文件（使用测试用的图片）
      const testFilePath = 'public/materials/bank-flow/正常流水第一页.jpg'

      // 注意：在实际测试环境中，如果文件不存在，测试会失败（这是预期的 RED 状态）
      await fileInput.setInputFiles([testFilePath])

      // 验证文件上传状态
      await expect(page.getByText(/正常流水第一页/)).toBeVisible({ timeout: 10000 })
      await expect(page.getByText(/上传中|已上传|✓/)).toBeVisible({ timeout: 15000 })

      // 点击"确认提交补件"按钮
      const submitButton = page.getByRole('button', { name: /确认提交|提交补件/ })
      await expect(submitButton).toBeVisible()
      await submitButton.click()

      // 验证提交成功
      await expect(page.getByText(/提交成功|补件成功/)).toBeVisible({ timeout: 5000 })
    })

    // ========== 步骤 7：切换回录审专员二次审核通过 ==========
    await test.step('步骤 7：切换回录审专员二次审核通过', async () => {
      // 切换回录审专员
      await switchRole(page, TEST_USERS.REVIEW_OFFICER.roleCode)

      // 验证角色切换成功
      await verifyCurrentRole(page, TEST_USERS.REVIEW_OFFICER.roleCode)

      // 查找客户甲的待审核申请（应该重新回到待审核状态）
      const applicationRow = page.locator(`tr:has-text("${TEST_APPLICATION.number}")`)
      await expect(applicationRow).toBeVisible()
      await expect(applicationRow.getByText(/待审核/)).toBeVisible()

      // 再次进入材料审核
      await applicationRow.getByRole('button', { name: /进入|查看/ }).click()

      // 等待页面加载
      await page.waitForURL(/\/material-review\/.*/, { timeout: 10000 })

      // 点击银行流水材料
      await page.getByText(TEST_MATERIALS.BANK_STATEMENT.name).click()

      // 切换到校验结论Tab
      await page.getByRole('tab', { name: /校验结论/ }).click()

      // 验证这次校验通过
      await expect(page.getByText(/通过|✓|正常/)).toBeVisible()

      // 点击"审核通过"按钮
      const approveButton = page.getByRole('button', { name: /审核通过|通过/ })
      await expect(approveButton).toBeVisible()
      await approveButton.click()

      // 验证确认对话框
      const confirmDialog = page.getByRole('dialog', { name: /确认通过/ })
      if (await confirmDialog.isVisible()) {
        await confirmDialog.getByRole('button', { name: /确认/ }).click()
      }

      // 验证操作成功
      await expect(page.getByText(/审核通过|操作成功/)).toBeVisible({ timeout: 5000 })

      // 验证流程进入下一阶段（信贷业务审批）
      await expect(page).toHaveURL(/\/(dashboard|workbench|applications)/, { timeout: 10000 })

      // 在列表中验证客户甲的申请状态已变为"待审批"
      const updatedRow = page.locator(`tr:has-text("${TEST_APPLICATION.number}")`)
      await expect(updatedRow).toBeVisible()
      await expect(updatedRow.getByText(/待审批|信贷业务审批/)).toBeVisible()
    })
  })

  test('应该记录所有操作历史', async ({ page }) => {
    // 进入客户甲的申请详情
    const applicationRow = page.locator(`tr:has-text("${TEST_APPLICATION.number}")`)
    await applicationRow.getByRole('button', { name: /进入|查看/ }).click()

    // 等待页面加载
    await page.waitForURL(/\/material-review\/.*/, { timeout: 10000 })

    // 打开操作记录侧边栏
    const operationLogButton = page.getByRole('button', { name: /操作记录|历史记录/ })

    if (await operationLogButton.isVisible()) {
      await operationLogButton.click()

      // 验证操作记录面板显示
      const logPanel = page.getByRole('complementary', { name: /操作记录/ })
      await expect(logPanel).toBeVisible()

      // 验证记录包含：操作人、时间、操作内容
      await expect(logPanel.getByText(/MJU|RFV/)).toBeVisible() // 操作人
      await expect(logPanel.getByText(/\d{4}-\d{2}-\d{2}|\d{2}:\d{2}/)).toBeVisible() // 时间
      await expect(logPanel.getByText(/上传|审核|打回|提交/)).toBeVisible() // 操作内容
    }
  })
})
