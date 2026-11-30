import { test, expect } from '@playwright/test'
import { CreditApprovalPage, CREDIT_APPROVAL_TEST_DATA } from '../helpers'

test.describe('Application Summary - E2E', () => {
  let page: CreditApprovalPage

  test.beforeEach(async ({ page: testPage }) => {
    page = new CreditApprovalPage(testPage)
    await page.goto()
  })

  test('should display all applicant information fields', async () => {
    // Wait for the application summary section to load
    await expect(page.page.getByText('📄 申请信息')).toBeVisible()

    // Verify applicant name
    await expect(
      page.page.getByText(CREDIT_APPROVAL_TEST_DATA.applicantName)
    ).toBeVisible()

    // Verify ID number
    await expect(
      page.page.getByText(CREDIT_APPROVAL_TEST_DATA.idNumber)
    ).toBeVisible()

    // Verify loan purpose
    await expect(page.page.getByText('个人消费')).toBeVisible()

    // Verify application date
    await expect(
      page.page.getByText(CREDIT_APPROVAL_TEST_DATA.reviewTime)
    ).toBeVisible()

    // Verify all field labels are present
    await expect(page.page.getByText('申请人')).toBeVisible()
    await expect(page.page.getByText('证件号码')).toBeVisible()
    await expect(page.page.getByText('申请金额')).toBeVisible()
    await expect(page.page.getByText('申请期限')).toBeVisible()
    await expect(page.page.getByText('贷款用途')).toBeVisible()
    await expect(page.page.getByText('申请日期')).toBeVisible()
  })

  test('should format amount with thousand separators', async () => {
    // Wait for page to load
    await expect(page.page.getByText('📄 申请信息')).toBeVisible()

    // The amount should be displayed as "600,000元" with comma separator
    await expect(page.page.getByText('600,000元')).toBeVisible()

    // Verify the amount element has the correct styling (blue color)
    const amountElement = page.page.getByText('600,000元')
    await expect(amountElement).toHaveClass(/text-blue-600/)
  })

  test('should display loan term in months format', async () => {
    // Wait for page to load
    await expect(page.page.getByText('📄 申请信息')).toBeVisible()

    // Loan term should be displayed as "36个月"
    await expect(
      page.page.getByText(`${CREDIT_APPROVAL_TEST_DATA.loanPeriod}个月`)
    ).toBeVisible()
  })

  test('should have proper card layout and styling', async () => {
    // Wait for the application summary section
    const summaryCard = page.page.getByTestId('application-summary')
    await expect(summaryCard).toBeVisible()

    // Verify card has white background (checking via data-testid for reliable testing)
    await expect(summaryCard).toHaveClass(/bg-white/)
    await expect(summaryCard).toHaveClass(/border/)
    await expect(summaryCard).toHaveClass(/rounded-lg/)
  })

  test('should be responsive on different screen sizes', async () => {
    // Test desktop view (default)
    await expect(page.page.getByText('📄 申请信息')).toBeVisible()

    // Test tablet view
    await page.page.setViewportSize({ width: 768, height: 1024 })
    await expect(page.page.getByText('📄 申请信息')).toBeVisible()
    await expect(page.page.getByText('600,000元')).toBeVisible()

    // Test mobile view
    await page.page.setViewportSize({ width: 375, height: 667 })
    await expect(page.page.getByText('📄 申请信息')).toBeVisible()
    await expect(page.page.getByText('客户甲')).toBeVisible()
  })
})
