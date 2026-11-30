/**
 * 使用示例：信贷审批E2E测试
 *
 * 本文件展示如何使用测试辅助工具编写E2E测试
 * 这不是实际测试，只是使用示例（实际测试将在阶段2和阶段3实现）
 */

import { test, expect } from '@playwright/test'
import { CreditApprovalPage, CREDIT_APPROVAL_TEST_DATA, ROUTES } from '../helpers'

/**
 * 示例1: 基本页面导航和验证
 */
test.describe('示例: 基本使用模式', () => {
  test.skip('导航到信贷审批页面并验证基本信息', async ({ page }) => {
    // 创建 Page Object
    const approvalPage = new CreditApprovalPage(page)

    // 导航到页面
    await approvalPage.goto(CREDIT_APPROVAL_TEST_DATA.applicationNumber)

    // 验证基本信息
    await approvalPage.verifyBasicInfo()
    await approvalPage.verifyRuleResults()
    await approvalPage.verifyMaterialResults()
  })
})

/**
 * 示例2: 规则判定展开和验证
 */
test.describe('示例: 规则判定验证', () => {
  test.skip('展开并验证通过的规则列表', async ({ page }) => {
    const approvalPage = new CreditApprovalPage(page)
    await approvalPage.goto()

    // 展开通过的规则
    await approvalPage.expandPassedRules()

    // 验证规则列表内容
    await approvalPage.verifyRuleList(CREDIT_APPROVAL_TEST_DATA.rules.passed)
  })

  test.skip('展开并验证例外规则列表', async ({ page }) => {
    const approvalPage = new CreditApprovalPage(page)
    await approvalPage.goto()

    // 展开例外规则
    await approvalPage.expandExceptionRules()

    // 验证规则列表内容
    await approvalPage.verifyRuleList(CREDIT_APPROVAL_TEST_DATA.rules.exceptions)
  })
})

/**
 * 示例3: 拒绝申请流程
 */
test.describe('示例: 拒绝申请流程', () => {
  test.skip('使用快捷方法拒绝申请', async ({ page }) => {
    const approvalPage = new CreditApprovalPage(page)
    await approvalPage.goto()

    // 使用快捷方法：点击拒绝按钮 + 填写原因 + 确认
    await approvalPage.rejectWithReason(CREDIT_APPROVAL_TEST_DATA.rejectionReason)

    // 验证成功消息
    await approvalPage.verifySuccessMessage('申请已拒绝')

    // 返回工作台
    await approvalPage.clickBackToWorkbench()
  })

  test.skip('使用分步方法拒绝申请', async ({ page }) => {
    const approvalPage = new CreditApprovalPage(page)
    await approvalPage.goto()

    // 分步操作：点击按钮
    await approvalPage.clickRejectButton()

    // 验证对话框标题
    await approvalPage.verifyDialogTitle('确认拒绝')

    // 填写拒绝原因
    await approvalPage.fillRejectionReason('收入证明不足')

    // 确认操作
    await approvalPage.confirmDialog()

    // 验证结果
    await approvalPage.verifySuccessMessage()
  })
})

/**
 * 示例4: 调整额度流程
 */
test.describe('示例: 调整额度流程', () => {
  test.skip('调整申请额度', async ({ page }) => {
    const approvalPage = new CreditApprovalPage(page)
    await approvalPage.goto()

    // 使用快捷方法调整额度
    await approvalPage.adjustAmount(
      CREDIT_APPROVAL_TEST_DATA.adjustedAmount,
      CREDIT_APPROVAL_TEST_DATA.adjustmentReason
    )

    // 验证成功消息
    await approvalPage.verifySuccessMessage('额度已调整')
  })
})

/**
 * 示例5: 通过申请流程
 */
test.describe('示例: 通过申请流程', () => {
  test.skip('直接通过申请', async ({ page }) => {
    const approvalPage = new CreditApprovalPage(page)
    await approvalPage.goto()

    // 点击通过按钮
    await approvalPage.clickApproveButton()

    // 确认操作
    await approvalPage.confirmDialog()

    // 验证成功消息
    await approvalPage.verifySuccessMessage('申请已通过')
  })
})

/**
 * 示例6: 风险覆盖流程
 */
test.describe('示例: 风险覆盖流程', () => {
  test.skip('覆盖例外规则并通过申请', async ({ page }) => {
    const approvalPage = new CreditApprovalPage(page)
    await approvalPage.goto()

    // 点击通过按钮（存在例外规则时会弹出覆盖确认）
    await approvalPage.clickApproveButton()

    // 填写覆盖理由
    await approvalPage.overrideWithReason(CREDIT_APPROVAL_TEST_DATA.overrideReason)

    // 验证成功消息
    await approvalPage.verifySuccessMessage('申请已通过')
  })
})

/**
 * 示例7: 对话框取消操作
 */
test.describe('示例: 对话框操作', () => {
  test.skip('取消拒绝操作', async ({ page }) => {
    const approvalPage = new CreditApprovalPage(page)
    await approvalPage.goto()

    // 点击拒绝按钮
    await approvalPage.clickRejectButton()

    // 取消操作
    await approvalPage.cancelDialog()

    // 验证按钮仍然可用
    await approvalPage.verifyButtonEnabled('reject', true)
  })

  test.skip('关闭拒绝对话框', async ({ page }) => {
    const approvalPage = new CreditApprovalPage(page)
    await approvalPage.goto()

    // 点击拒绝按钮
    await approvalPage.clickRejectButton()

    // 点击X按钮关闭对话框
    await approvalPage.closeDialog()

    // 验证按钮仍然可用
    await approvalPage.verifyButtonEnabled('reject', true)
  })
})

/**
 * 示例8: 表单验证
 */
test.describe('示例: 表单验证', () => {
  test.skip('验证必填字段', async ({ page }) => {
    const approvalPage = new CreditApprovalPage(page)
    await approvalPage.goto()

    // 点击拒绝按钮
    await approvalPage.clickRejectButton()

    // 不填写原因直接确认
    await approvalPage.confirmDialog()

    // 验证错误消息
    await approvalPage.verifyValidationError('请填写拒绝原因')
  })
})

/**
 * 示例9: 使用测试数据常量
 */
test.describe('示例: 测试数据使用', () => {
  test.skip('使用预定义的测试数据', async ({ page }) => {
    // 从测试数据中获取信息
    const {
      applicationNumber,
      applicantName,
      applicationAmount,
      rejectionReason
    } = CREDIT_APPROVAL_TEST_DATA

    // 构建URL
    const url = ROUTES.creditApproval(applicationNumber)

    // 导航到页面
    await page.goto(url)

    // 验证页面内容
    await expect(page.getByTestId('applicant-name')).toContainText(applicantName)
    await expect(page.getByTestId('application-amount')).toContainText(
      applicationAmount.toString()
    )
  })
})

/**
 * 示例10: 调试和截图
 */
test.describe('示例: 调试技巧', () => {
  test.skip('在关键步骤截图', async ({ page }) => {
    const approvalPage = new CreditApprovalPage(page)
    await approvalPage.goto()

    // 初始状态截图
    await approvalPage.takeScreenshot('initial-state')

    // 展开规则
    await approvalPage.expandExceptionRules()
    await approvalPage.takeScreenshot('expanded-exceptions')

    // 点击拒绝按钮
    await approvalPage.clickRejectButton()
    await approvalPage.takeScreenshot('reject-dialog')

    // 填写原因
    await approvalPage.fillRejectionReason('测试拒绝')
    await approvalPage.takeScreenshot('filled-reason')
  })
})

/**
 * 示例11: 链式操作
 */
test.describe('示例: 链式操作模式', () => {
  test.skip('完整的审批流程', async ({ page }) => {
    const approvalPage = new CreditApprovalPage(page)

    // 链式调用多个操作
    await approvalPage.goto()
    await approvalPage.verifyBasicInfo()
    await approvalPage.verifyRuleResults()
    await approvalPage.expandExceptionRules()
    await approvalPage.verifyRuleList(CREDIT_APPROVAL_TEST_DATA.rules.exceptions)
    await approvalPage.rejectWithReason(CREDIT_APPROVAL_TEST_DATA.rejectionReason)
    await approvalPage.verifySuccessMessage()
    await approvalPage.clickBackToWorkbench()
  })
})

/**
 * 使用说明：
 *
 * 1. 导入辅助工具：
 *    import { CreditApprovalPage, CREDIT_APPROVAL_TEST_DATA } from '../helpers'
 *
 * 2. 创建Page Object实例：
 *    const approvalPage = new CreditApprovalPage(page)
 *
 * 3. 使用测试数据常量：
 *    CREDIT_APPROVAL_TEST_DATA.applicationNumber
 *
 * 4. 调用Page Object方法：
 *    await approvalPage.goto()
 *    await approvalPage.verifyBasicInfo()
 *
 * 5. 使用快捷方法简化测试：
 *    await approvalPage.rejectWithReason('原因')
 *    await approvalPage.adjustAmount(金额, '理由')
 *
 * 注意：本文件中的测试都使用了 test.skip()，因为它们只是示例
 * 实际的测试将在阶段2和阶段3的任务中实现
 */
