/**
 * 测试辅助工具验证
 *
 * 此文件验证 E2E 测试辅助工具的正确性
 * 确保 Page Object 和测试数据可以正常使用
 */

import { test, expect } from '@playwright/test'
import { CreditApprovalPage, createCreditApprovalPage } from '../helpers/credit-approval-actions'
import { CREDIT_APPROVAL_TEST_DATA, ROUTES, SELECTORS, TIMEOUTS } from '../helpers/credit-approval-data'

test.describe('E2E测试辅助工具验证', () => {
  test.describe('测试数据验证', () => {
    test('should have correct applicant information', () => {
      expect(CREDIT_APPROVAL_TEST_DATA.applicationNumber).toBe('CR0000000001')
      expect(CREDIT_APPROVAL_TEST_DATA.applicantName).toBe('客户甲')
      expect(CREDIT_APPROVAL_TEST_DATA.idNumber).toBe('000000********0000')
      expect(CREDIT_APPROVAL_TEST_DATA.applicationAmount).toBe(600000)
      expect(CREDIT_APPROVAL_TEST_DATA.loanPeriod).toBe(36)
    })

    test('should have correct rule judgment data', () => {
      expect(CREDIT_APPROVAL_TEST_DATA.totalRules).toBe(9)
      expect(CREDIT_APPROVAL_TEST_DATA.passedRules).toBe(7)
      expect(CREDIT_APPROVAL_TEST_DATA.exceptionRules).toBe(2)
    })

    test('should have correct material review data', () => {
      expect(CREDIT_APPROVAL_TEST_DATA.totalMaterials).toBe(8)
      expect(CREDIT_APPROVAL_TEST_DATA.passedMaterials).toBe(8)
      expect(CREDIT_APPROVAL_TEST_DATA.reviewer).toBe('RFV')
    })

    test('should have correct approval result data', () => {
      expect(CREDIT_APPROVAL_TEST_DATA.expectedDecision).toBe('reject')
      expect(CREDIT_APPROVAL_TEST_DATA.rejectionReason).toBe('收入水平交叉验证存在重大造假嫌疑')
    })

    test('should have correct role data', () => {
      expect(CREDIT_APPROVAL_TEST_DATA.roles.accountManager).toBe('MJU')
      expect(CREDIT_APPROVAL_TEST_DATA.roles.materialReviewer).toBe('RFV')
      expect(CREDIT_APPROVAL_TEST_DATA.roles.approver).toBe('YHN')
      expect(CREDIT_APPROVAL_TEST_DATA.roles.ruleExpert).toBe('员工甲')
    })

    test('should have correct rule details', () => {
      expect(CREDIT_APPROVAL_TEST_DATA.rules.passed).toHaveLength(7)
      expect(CREDIT_APPROVAL_TEST_DATA.rules.exceptions).toHaveLength(2)

      // 验证通过的规则
      expect(CREDIT_APPROVAL_TEST_DATA.rules.passed).toContain('个人基本信息完整性')
      expect(CREDIT_APPROVAL_TEST_DATA.rules.passed).toContain('收入材料完整性')

      // 验证例外规则
      expect(CREDIT_APPROVAL_TEST_DATA.rules.exceptions).toContain('收入水平交叉验证')
      expect(CREDIT_APPROVAL_TEST_DATA.rules.exceptions).toContain('还款能力综合评估')
    })

    test('should have correct adjustment data', () => {
      expect(CREDIT_APPROVAL_TEST_DATA.adjustedAmount).toBe(300000)
      expect(CREDIT_APPROVAL_TEST_DATA.adjustmentReason).toBe('根据实际收入水平调整')
    })

    test('should have correct override data', () => {
      expect(CREDIT_APPROVAL_TEST_DATA.overrideReason).toBe('客户提供补充说明材料,证明收入真实性')
    })
  })

  test.describe('路由常量验证', () => {
    test('should have correct route paths', () => {
      expect(ROUTES.home).toBe('/')
      expect(ROUTES.workbench).toBe('/workbench')
      expect(ROUTES.creditApproval('CR0000000001')).toBe('/credit-approval/CR0000000001')
      expect(ROUTES.materialReview('CR0000000001')).toBe('/material-review/CR0000000001')
      expect(ROUTES.materialUpload('CR0000000001')).toBe('/material-upload/CR0000000001')
    })

    test('should generate dynamic routes correctly', () => {
      const testAppNumber = 'TEST123'
      expect(ROUTES.creditApproval(testAppNumber)).toBe('/credit-approval/TEST123')
      expect(ROUTES.materialReview(testAppNumber)).toBe('/material-review/TEST123')
      expect(ROUTES.materialUpload(testAppNumber)).toBe('/material-upload/TEST123')
    })
  })

  test.describe('选择器常量验证', () => {
    test('should have common selectors', () => {
      expect(SELECTORS.loadingSpinner).toBe('[data-testid="loading-spinner"]')
      expect(SELECTORS.errorMessage).toBe('[data-testid="error-message"]')
      expect(SELECTORS.successMessage).toBe('[data-testid="success-message"]')
    })

    test('should have approval page selectors', () => {
      expect(SELECTORS.approvalHeader).toBe('[data-testid="approval-header"]')
      expect(SELECTORS.applicantInfo).toBe('[data-testid="applicant-info"]')
      expect(SELECTORS.ruleResults).toBe('[data-testid="rule-results"]')
      expect(SELECTORS.materialResults).toBe('[data-testid="material-results"]')
      expect(SELECTORS.decisionButtons).toBe('[data-testid="decision-buttons"]')
    })

    test('should have dialog selectors', () => {
      expect(SELECTORS.confirmDialog).toBe('[role="dialog"]')
      expect(SELECTORS.dialogClose).toContain('button')
      expect(SELECTORS.dialogClose).toContain('aria-label="Close"')
    })
  })

  test.describe('超时配置验证', () => {
    test('should have correct timeout values', () => {
      expect(TIMEOUTS.short).toBe(1000)
      expect(TIMEOUTS.medium).toBe(3000)
      expect(TIMEOUTS.long).toBe(5000)
      expect(TIMEOUTS.apiCall).toBe(10000)
    })

    test('timeouts should be in ascending order', () => {
      expect(TIMEOUTS.short).toBeLessThan(TIMEOUTS.medium)
      expect(TIMEOUTS.medium).toBeLessThan(TIMEOUTS.long)
      expect(TIMEOUTS.long).toBeLessThan(TIMEOUTS.apiCall)
    })
  })

  test.describe('Page Object 创建验证', () => {
    test('should create CreditApprovalPage instance directly', ({ page }) => {
      const approvalPage = new CreditApprovalPage(page)

      expect(approvalPage).toBeDefined()
      expect(approvalPage.page).toBe(page)
    })

    test('should create CreditApprovalPage instance via factory function', ({ page }) => {
      const approvalPage = createCreditApprovalPage(page)

      expect(approvalPage).toBeDefined()
      expect(approvalPage).toBeInstanceOf(CreditApprovalPage)
      expect(approvalPage.page).toBe(page)
    })

    test('should have all required locators defined', ({ page }) => {
      const approvalPage = new CreditApprovalPage(page)

      // 验证页面元素定位器
      expect(approvalPage.headerTitle).toBeDefined()
      expect(approvalPage.applicantName).toBeDefined()
      expect(approvalPage.applicationNumber).toBeDefined()
      expect(approvalPage.applicationAmount).toBeDefined()

      // 验证规则判定定位器
      expect(approvalPage.ruleResultsSection).toBeDefined()
      expect(approvalPage.passedRulesCount).toBeDefined()
      expect(approvalPage.exceptionRulesCount).toBeDefined()

      // 验证材料审核定位器
      expect(approvalPage.materialResultsSection).toBeDefined()
      expect(approvalPage.materialCount).toBeDefined()
      expect(approvalPage.reviewerName).toBeDefined()

      // 验证决策按钮定位器
      expect(approvalPage.rejectButton).toBeDefined()
      expect(approvalPage.approveButton).toBeDefined()
      expect(approvalPage.adjustButton).toBeDefined()

      // 验证对话框定位器
      expect(approvalPage.dialog).toBeDefined()
      expect(approvalPage.dialogConfirmButton).toBeDefined()
      expect(approvalPage.dialogCancelButton).toBeDefined()

      // 验证表单输入定位器
      expect(approvalPage.rejectionReasonTextarea).toBeDefined()
      expect(approvalPage.overrideReasonTextarea).toBeDefined()
      expect(approvalPage.adjustedAmountInput).toBeDefined()
    })

    test('should have all required methods defined', ({ page }) => {
      const approvalPage = new CreditApprovalPage(page)

      // 验证导航方法
      expect(typeof approvalPage.goto).toBe('function')
      expect(typeof approvalPage.waitForPageLoad).toBe('function')

      // 验证验证方法
      expect(typeof approvalPage.verifyBasicInfo).toBe('function')
      expect(typeof approvalPage.verifyRuleResults).toBe('function')
      expect(typeof approvalPage.verifyMaterialResults).toBe('function')

      // 验证操作方法
      expect(typeof approvalPage.clickRejectButton).toBe('function')
      expect(typeof approvalPage.clickApproveButton).toBe('function')
      expect(typeof approvalPage.clickAdjustButton).toBe('function')

      // 验证展开方法
      expect(typeof approvalPage.expandPassedRules).toBe('function')
      expect(typeof approvalPage.expandExceptionRules).toBe('function')

      // 验证对话框操作方法
      expect(typeof approvalPage.waitForDialog).toBe('function')
      expect(typeof approvalPage.confirmDialog).toBe('function')
      expect(typeof approvalPage.cancelDialog).toBe('function')

      // 验证表单填写方法
      expect(typeof approvalPage.fillRejectionReason).toBe('function')
      expect(typeof approvalPage.fillOverrideReason).toBe('function')
      expect(typeof approvalPage.fillAdjustedAmount).toBe('function')

      // 验证快捷方法
      expect(typeof approvalPage.rejectWithReason).toBe('function')
      expect(typeof approvalPage.adjustAmount).toBe('function')
      expect(typeof approvalPage.overrideWithReason).toBe('function')

      // 验证辅助方法
      expect(typeof approvalPage.getRuleItem).toBe('function')
      expect(typeof approvalPage.getMaterialItem).toBe('function')
      expect(typeof approvalPage.takeScreenshot).toBe('function')
    })
  })

  test.describe('方法返回值验证', () => {
    test('getRuleItem should return a Locator', ({ page }) => {
      const approvalPage = new CreditApprovalPage(page)
      const ruleItem = approvalPage.getRuleItem('收入水平交叉验证')

      expect(ruleItem).toBeDefined()
      // Playwright Locator 应该有 click 方法
      expect(typeof ruleItem.click).toBe('function')
    })

    test('getMaterialItem should return a Locator', ({ page }) => {
      const approvalPage = new CreditApprovalPage(page)
      const materialItem = approvalPage.getMaterialItem('银行流水')

      expect(materialItem).toBeDefined()
      // Playwright Locator 应该有 click 方法
      expect(typeof materialItem.click).toBe('function')
    })
  })

  test.describe('数据一致性验证', () => {
    test('passed rules count should match rules array length', () => {
      expect(CREDIT_APPROVAL_TEST_DATA.passedRules).toBe(
        CREDIT_APPROVAL_TEST_DATA.rules.passed.length
      )
    })

    test('exception rules count should match rules array length', () => {
      expect(CREDIT_APPROVAL_TEST_DATA.exceptionRules).toBe(
        CREDIT_APPROVAL_TEST_DATA.rules.exceptions.length
      )
    })

    test('total rules should equal passed plus exceptions', () => {
      expect(CREDIT_APPROVAL_TEST_DATA.totalRules).toBe(
        CREDIT_APPROVAL_TEST_DATA.passedRules + CREDIT_APPROVAL_TEST_DATA.exceptionRules
      )
    })

    test('adjusted amount should be less than original amount', () => {
      expect(CREDIT_APPROVAL_TEST_DATA.adjustedAmount).toBeLessThan(
        CREDIT_APPROVAL_TEST_DATA.applicationAmount
      )
    })
  })

  test.describe('类型安全验证', () => {
    test('test data should be readonly', () => {
      // TypeScript 会在编译时阻止修改 const 对象
      // 这个测试确保我们正确使用了 as const
      type TestDataType = typeof CREDIT_APPROVAL_TEST_DATA

      // 验证类型是否为只读（通过 TypeScript 编译器检查）
      const data: TestDataType = CREDIT_APPROVAL_TEST_DATA
      expect(data).toBeDefined()
    })

    test('routes should be readonly', () => {
      type RoutesType = typeof ROUTES
      const routes: RoutesType = ROUTES
      expect(routes).toBeDefined()
    })

    test('selectors should be readonly', () => {
      type SelectorsType = typeof SELECTORS
      const selectors: SelectorsType = SELECTORS
      expect(selectors).toBeDefined()
    })

    test('timeouts should be readonly', () => {
      type TimeoutsType = typeof TIMEOUTS
      const timeouts: TimeoutsType = TIMEOUTS
      expect(timeouts).toBeDefined()
    })
  })
})

test.describe('使用示例验证', () => {
  test('should demonstrate basic usage pattern', ({ page }) => {
    // 创建 Page Object 实例
    const approvalPage = createCreditApprovalPage(page)

    // 使用测试数据常量
    const appNumber = CREDIT_APPROVAL_TEST_DATA.applicationNumber
    expect(appNumber).toBe('CR0000000001')

    // 验证路由生成
    const route = ROUTES.creditApproval(appNumber)
    expect(route).toBe('/credit-approval/CR0000000001')

    // 验证对象方法存在
    expect(typeof approvalPage.goto).toBe('function')
    expect(typeof approvalPage.verifyBasicInfo).toBe('function')
  })

  test('should demonstrate data access pattern', () => {
    // 访问基本信息
    const { applicationNumber, applicantName, applicationAmount } = CREDIT_APPROVAL_TEST_DATA

    expect(applicationNumber).toBeDefined()
    expect(applicantName).toBeDefined()
    expect(applicationAmount).toBeDefined()

    // 访问规则数据
    const { passedRules, exceptionRules } = CREDIT_APPROVAL_TEST_DATA
    expect(passedRules + exceptionRules).toBe(CREDIT_APPROVAL_TEST_DATA.totalRules)

    // 访问嵌套数据
    const passedRulesList = CREDIT_APPROVAL_TEST_DATA.rules.passed
    expect(passedRulesList).toHaveLength(7)
  })

  test('should demonstrate method chaining pattern', ({ page }) => {
    const approvalPage = new CreditApprovalPage(page)

    // 验证方法可以链式调用（返回 Promise）
    const gotoPromise = approvalPage.goto()
    expect(gotoPromise).toBeInstanceOf(Promise)

    const verifyPromise = approvalPage.verifyBasicInfo()
    expect(verifyPromise).toBeInstanceOf(Promise)
  })
})
