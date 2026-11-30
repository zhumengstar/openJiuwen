/**
 * 信贷审批页面 Page Object Model
 *
 * 提供信贷审批页面的所有交互操作方法
 * 遵循 Page Object 设计模式，提高测试可维护性
 */

import { Page, Locator, expect } from '@playwright/test'
import { CREDIT_APPROVAL_TEST_DATA, ROUTES, TIMEOUTS } from './credit-approval-data'

export class CreditApprovalPage {
  readonly page: Page

  // 页面元素定位器
  readonly headerTitle: Locator
  readonly applicantName: Locator
  readonly applicationNumber: Locator
  readonly applicationAmount: Locator

  // 规则判定区域
  readonly ruleResultsSection: Locator
  readonly passedRulesCount: Locator
  readonly exceptionRulesCount: Locator
  readonly expandPassedButton: Locator
  readonly expandExceptionButton: Locator

  // 材料审核区域
  readonly materialResultsSection: Locator
  readonly materialCount: Locator
  readonly reviewerName: Locator

  // 决策按钮
  readonly rejectButton: Locator
  readonly approveButton: Locator
  readonly adjustButton: Locator

  // 对话框元素
  readonly dialog: Locator
  readonly dialogTitle: Locator
  readonly dialogConfirmButton: Locator
  readonly dialogCancelButton: Locator
  readonly dialogCloseButton: Locator

  // 表单输入
  readonly rejectionReasonTextarea: Locator
  readonly overrideReasonTextarea: Locator
  readonly adjustedAmountInput: Locator
  readonly adjustmentReasonTextarea: Locator

  // 结果显示
  readonly successMessage: Locator
  readonly backToWorkbenchButton: Locator

  constructor(page: Page) {
    this.page = page

    // 初始化定位器 - 页面头部
    this.headerTitle = page.getByRole('heading', { name: /信贷审批/ })
    this.applicantName = page.getByTestId('applicant-name')
    this.applicationNumber = page.getByTestId('application-number')
    this.applicationAmount = page.getByTestId('application-amount')

    // 初始化定位器 - 规则判定
    this.ruleResultsSection = page.getByTestId('rule-results')
    this.passedRulesCount = page.getByTestId('passed-rules-count')
    this.exceptionRulesCount = page.getByTestId('exception-rules-count')
    this.expandPassedButton = page.getByRole('button', { name: /展开.*通过/ })
    this.expandExceptionButton = page.getByRole('button', { name: /展开.*例外/ })

    // 初始化定位器 - 材料审核
    this.materialResultsSection = page.getByTestId('material-results')
    this.materialCount = page.getByTestId('material-count')
    this.reviewerName = page.getByTestId('reviewer-name')

    // 初始化定位器 - 决策按钮
    this.rejectButton = page.getByRole('button', { name: /拒绝/ })
    this.approveButton = page.getByRole('button', { name: /通过/ })
    this.adjustButton = page.getByRole('button', { name: /调整额度/ })

    // 初始化定位器 - 对话框
    this.dialog = page.locator('[role="dialog"]')
    this.dialogTitle = this.dialog.getByRole('heading')
    this.dialogConfirmButton = this.dialog.getByRole('button', { name: /确认/ })
    this.dialogCancelButton = this.dialog.getByRole('button', { name: /取消/ })
    this.dialogCloseButton = this.dialog.locator('button[aria-label="Close"]')

    // 初始化定位器 - 表单输入
    this.rejectionReasonTextarea = page.getByRole('textbox', { name: /拒绝原因/ })
    this.overrideReasonTextarea = page.getByRole('textbox', { name: /覆盖理由/ })
    this.adjustedAmountInput = page.getByRole('spinbutton', { name: /调整后金额/ })
    this.adjustmentReasonTextarea = page.getByRole('textbox', { name: /调整理由/ })

    // 初始化定位器 - 结果显示
    this.successMessage = page.getByTestId('success-message')
    this.backToWorkbenchButton = page.getByRole('button', { name: /返回工作台/ })
  }

  /**
   * 导航到信贷审批页面
   */
  async goto(applicationNumber: string = CREDIT_APPROVAL_TEST_DATA.applicationNumber) {
    await this.page.goto(ROUTES.creditApproval(applicationNumber))
    await this.waitForPageLoad()
  }

  /**
   * 等待页面加载完成
   */
  async waitForPageLoad() {
    await this.page.waitForLoadState('networkidle')
    await expect(this.headerTitle).toBeVisible({ timeout: TIMEOUTS.medium })
  }

  /**
   * 验证页面基本信息显示正确
   */
  async verifyBasicInfo(data = CREDIT_APPROVAL_TEST_DATA) {
    await expect(this.applicantName).toContainText(data.applicantName)
    await expect(this.applicationNumber).toContainText(data.applicationNumber)
    await expect(this.applicationAmount).toContainText(data.applicationAmount.toString())
  }

  /**
   * 验证规则判定结果
   */
  async verifyRuleResults(data = CREDIT_APPROVAL_TEST_DATA) {
    await expect(this.passedRulesCount).toContainText(data.passedRules.toString())
    await expect(this.exceptionRulesCount).toContainText(data.exceptionRules.toString())
  }

  /**
   * 验证材料审核结果
   */
  async verifyMaterialResults(data = CREDIT_APPROVAL_TEST_DATA) {
    await expect(this.materialCount).toContainText(data.totalMaterials.toString())
    await expect(this.reviewerName).toContainText(data.reviewer)
  }

  /**
   * 展开通过的规则列表
   */
  async expandPassedRules() {
    await this.expandPassedButton.click()
    await this.page.waitForTimeout(TIMEOUTS.short) // 等待展开动画
  }

  /**
   * 展开例外规则列表
   */
  async expandExceptionRules() {
    await this.expandExceptionButton.click()
    await this.page.waitForTimeout(TIMEOUTS.short) // 等待展开动画
  }

  /**
   * 验证规则列表内容
   */
  async verifyRuleList(ruleNames: string[]) {
    for (const ruleName of ruleNames) {
      await expect(this.page.getByText(ruleName)).toBeVisible()
    }
  }

  /**
   * 点击拒绝按钮
   */
  async clickRejectButton() {
    await this.rejectButton.click()
    await this.waitForDialog()
  }

  /**
   * 点击通过按钮
   */
  async clickApproveButton() {
    await this.approveButton.click()
    await this.waitForDialog()
  }

  /**
   * 点击调整额度按钮
   */
  async clickAdjustButton() {
    await this.adjustButton.click()
    await this.waitForDialog()
  }

  /**
   * 等待对话框出现
   */
  async waitForDialog() {
    await expect(this.dialog).toBeVisible({ timeout: TIMEOUTS.medium })
  }

  /**
   * 填写拒绝原因并提交
   */
  async rejectWithReason(reason: string = CREDIT_APPROVAL_TEST_DATA.rejectionReason) {
    await this.clickRejectButton()
    await this.fillRejectionReason(reason)
    await this.confirmDialog()
  }

  /**
   * 填写拒绝原因
   */
  async fillRejectionReason(reason: string) {
    await this.rejectionReasonTextarea.fill(reason)
  }

  /**
   * 确认对话框操作
   */
  async confirmDialog() {
    await this.dialogConfirmButton.click()
    await this.waitForDialogClose()
  }

  /**
   * 取消对话框操作
   */
  async cancelDialog() {
    await this.dialogCancelButton.click()
    await this.waitForDialogClose()
  }

  /**
   * 关闭对话框（点击X按钮）
   */
  async closeDialog() {
    await this.dialogCloseButton.click()
    await this.waitForDialogClose()
  }

  /**
   * 等待对话框关闭
   */
  async waitForDialogClose() {
    await expect(this.dialog).toBeHidden({ timeout: TIMEOUTS.medium })
  }

  /**
   * 填写覆盖理由并提交
   */
  async overrideWithReason(reason: string = CREDIT_APPROVAL_TEST_DATA.overrideReason) {
    await this.fillOverrideReason(reason)
    await this.confirmDialog()
  }

  /**
   * 填写覆盖理由
   */
  async fillOverrideReason(reason: string) {
    await this.overrideReasonTextarea.fill(reason)
  }

  /**
   * 调整额度
   */
  async adjustAmount(
    amount: number = CREDIT_APPROVAL_TEST_DATA.adjustedAmount,
    reason: string = CREDIT_APPROVAL_TEST_DATA.adjustmentReason
  ) {
    await this.clickAdjustButton()
    await this.fillAdjustedAmount(amount)
    await this.fillAdjustmentReason(reason)
    await this.confirmDialog()
  }

  /**
   * 填写调整后金额
   */
  async fillAdjustedAmount(amount: number) {
    await this.adjustedAmountInput.fill(amount.toString())
  }

  /**
   * 填写调整理由
   */
  async fillAdjustmentReason(reason: string) {
    await this.adjustmentReasonTextarea.fill(reason)
  }

  /**
   * 验证成功消息显示
   */
  async verifySuccessMessage(expectedMessage?: string) {
    await expect(this.successMessage).toBeVisible({ timeout: TIMEOUTS.medium })
    if (expectedMessage) {
      await expect(this.successMessage).toContainText(expectedMessage)
    }
  }

  /**
   * 点击返回工作台按钮
   */
  async clickBackToWorkbench() {
    await this.backToWorkbenchButton.click()
    await this.page.waitForURL(ROUTES.workbench, { timeout: TIMEOUTS.medium })
  }

  /**
   * 验证对话框标题
   */
  async verifyDialogTitle(expectedTitle: string) {
    await expect(this.dialogTitle).toContainText(expectedTitle)
  }

  /**
   * 验证按钮状态
   */
  async verifyButtonEnabled(buttonName: 'reject' | 'approve' | 'adjust', enabled: boolean = true) {
    const button = {
      reject: this.rejectButton,
      approve: this.approveButton,
      adjust: this.adjustButton
    }[buttonName]

    if (enabled) {
      await expect(button).toBeEnabled()
    } else {
      await expect(button).toBeDisabled()
    }
  }

  /**
   * 验证表单验证错误
   */
  async verifyValidationError(errorMessage: string) {
    const errorElement = this.page.getByText(errorMessage)
    await expect(errorElement).toBeVisible()
  }

  /**
   * 获取规则项元素（用于验证规则详情）
   */
  getRuleItem(ruleName: string): Locator {
    return this.page.getByTestId(`rule-item-${ruleName}`)
  }

  /**
   * 获取材料项元素（用于验证材料详情）
   */
  getMaterialItem(materialName: string): Locator {
    return this.page.getByTestId(`material-item-${materialName}`)
  }

  /**
   * 截图（用于调试）
   */
  async takeScreenshot(name: string) {
    await this.page.screenshot({
      path: `e2e/screenshots/credit-approval-${name}.png`,
      fullPage: true
    })
  }
}

/**
 * 辅助函数：创建 CreditApprovalPage 实例
 */
export function createCreditApprovalPage(page: Page): CreditApprovalPage {
  return new CreditApprovalPage(page)
}
