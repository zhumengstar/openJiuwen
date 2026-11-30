/**
 * E2E Tests for OCR Parsing Results Tab (TDD - RED Phase)
 *
 * Tests the complete OCR results display flow in the material review page:
 * - Display OCR tab as default selected
 * - Show account information
 * - Display transaction table
 * - Multi-page navigation
 * - Field click highlighting (future)
 * - Confirm parsing results
 */

import { test, expect } from '@playwright/test'

// Test data constants (matching TEST_DATA from complete-flow.spec.ts)
const TEST_APPLICATION = {
  number: 'CR0000000002',
  applicant: '客户甲',
  bankAccount: '00000000****0000000',
  bankName: '示例银行A'
}

test.describe('OCR Parsing Results Tab', () => {
  test.beforeEach(async ({ page }) => {
    // Navigate to material review page for Demo Applicant's application
    // Assuming login and navigation logic will be implemented
    await page.goto('/material-review/' + TEST_APPLICATION.number)

    // Click on bank statement material
    await page.getByText(/银行流水/).click()
  })

  test('should display OCR parsing results tab by default', async ({ page }) => {
    // Verify OCR tab is selected by default
    const parseResultTab = page.getByRole('tab', { name: /解析结果/ })
    await expect(parseResultTab).toBeVisible()
    await expect(parseResultTab).toHaveAttribute('aria-selected', 'true')
  })

  test('should display account information fields', async ({ page }) => {
    // Verify account info labels
    await expect(page.getByText('账号')).toBeVisible()
    await expect(page.getByText('银行名称')).toBeVisible()
    await expect(page.getByText('户名')).toBeVisible()

    // Verify account info values
    await expect(page.getByText(TEST_APPLICATION.bankAccount)).toBeVisible()
    await expect(page.getByText(TEST_APPLICATION.bankName)).toBeVisible()
    await expect(page.getByText(TEST_APPLICATION.applicant)).toBeVisible()
  })

  test('should display transaction table with correct headers', async ({ page }) => {
    // Verify table exists
    await expect(page.getByRole('table')).toBeVisible()

    // Verify column headers
    await expect(page.getByRole('columnheader', { name: /交易日期|日期/ })).toBeVisible()
    await expect(page.getByRole('columnheader', { name: /交易说明|说明/ })).toBeVisible()
    await expect(page.getByRole('columnheader', { name: /交易金额|金额/ })).toBeVisible()
    await expect(page.getByRole('columnheader', { name: /余额/ })).toBeVisible()
  })

  test('should display transaction data for page 1', async ({ page }) => {
    // Verify at least one transaction is displayed
    const table = page.getByRole('table')
    const rows = table.locator('tbody tr')

    await expect(rows).not.toHaveCount(0)

    // Verify transaction data contains expected fields
    await expect(page.locator('tbody')).toContainText(/工资|收入|支出/)
    await expect(page.locator('tbody')).toContainText(/\d+\.\d{2}/) // Amount format
  })

  test('should display page selector with 3 pages', async ({ page }) => {
    // Verify page buttons exist
    await expect(page.getByRole('button', { name: /第1页|Page 1/ })).toBeVisible()
    await expect(page.getByRole('button', { name: /第2页|Page 2/ })).toBeVisible()
    await expect(page.getByRole('button', { name: /第3页|Page 3/ })).toBeVisible()
  })

  test('should highlight current page button', async ({ page }) => {
    const page1Button = page.getByRole('button', { name: /第1页|Page 1/ })

    // Page 1 should be highlighted by default
    await expect(page1Button).toHaveAttribute('aria-current', 'page')
  })

  test('should navigate to page 2 and display its data', async ({ page }) => {
    const page2Button = page.getByRole('button', { name: /第2页|Page 2/ })
    await page2Button.click()

    // Verify page 2 is now highlighted
    await expect(page2Button).toHaveAttribute('aria-current', 'page')

    // Verify page header updates
    await expect(page.getByText(/第2页银行流水/)).toBeVisible()

    // Verify transaction data is displayed (different from page 1)
    const table = page.getByRole('table')
    const rows = table.locator('tbody tr')
    await expect(rows).not.toHaveCount(0)
  })

  test('should navigate through all 3 pages', async ({ page }) => {
    // Navigate to page 2
    await page.getByRole('button', { name: /第2页|Page 2/ }).click()
    await expect(page.getByText(/第2页银行流水/)).toBeVisible()

    // Navigate to page 3
    await page.getByRole('button', { name: /第3页|Page 3/ }).click()
    await expect(page.getByText(/第3页银行流水/)).toBeVisible()

    // Navigate back to page 1
    await page.getByRole('button', { name: /第1页|Page 1/ }).click()
    await expect(page.getByText(/第1页银行流水/)).toBeVisible()
  })

  test('should display confirm parsing results button', async ({ page }) => {
    const confirmButton = page.getByRole('button', { name: /确认解析结果|✓.*确认/ })
    await expect(confirmButton).toBeVisible()
    await expect(confirmButton).toBeEnabled()
  })

  test('should switch to validation tab after confirming parsing results', async ({ page }) => {
    const confirmButton = page.getByRole('button', { name: /确认解析结果|✓.*确认/ })
    await confirmButton.click()

    // Verify validation tab is now selected
    const validationTab = page.getByRole('tab', { name: /校验结论/ })
    await expect(validationTab).toHaveAttribute('aria-selected', 'true')

    // Verify validation content is displayed
    await expect(page.getByText(/校验结论|验证结果/)).toBeVisible()
  })

  test('should scroll to page 1 when OCR tab is selected', async ({ page }) => {
    // First navigate to page 3
    await page.getByRole('button', { name: /第3页|Page 3/ }).click()

    // Switch to validation tab
    await page.getByRole('tab', { name: /校验结论/ }).click()

    // Switch back to OCR tab
    await page.getByRole('tab', { name: /解析结果/ }).click()

    // Verify scrolled back to page 1
    const page1Button = page.getByRole('button', { name: /第1页|Page 1/ })
    await expect(page1Button).toHaveAttribute('aria-current', 'page')
  })

  test('should display all page sections in scrollable view', async ({ page }) => {
    // Verify all page headers are present (even if not in viewport)
    await expect(page.getByText(/第1页银行流水/)).toBeInTheDocument()
    await expect(page.getByText(/第2页银行流水/)).toBeInTheDocument()
    await expect(page.getByText(/第3页银行流水/)).toBeInTheDocument()
  })

  test('should display basic info section for each page', async ({ page }) => {
    // Page 1
    await expect(page.getByText('基本信息').first()).toBeVisible()

    // Navigate to page 2
    await page.getByRole('button', { name: /第2页|Page 2/ }).click()
    await expect(page.getByText('基本信息').first()).toBeVisible()

    // Navigate to page 3
    await page.getByRole('button', { name: /第3页|Page 3/ }).click()
    await expect(page.getByText('基本信息').first()).toBeVisible()
  })

  test('should format currency amounts with 2 decimal places', async ({ page }) => {
    // Look for currency format patterns (e.g., 12000.00)
    const amountPattern = /\d+\.\d{2}/
    const amounts = page.locator('tbody td').filter({ hasText: amountPattern })

    await expect(amounts.first()).toBeVisible()
  })

  test('should display period information', async ({ page }) => {
    // Look for period format (e.g., "2025-07至2025-12")
    await expect(page.getByText(/\d{4}-\d{2}至\d{4}-\d{2}/)).toBeVisible()
  })

  test.skip('should highlight field on document preview when clicked', async ({ page }) => {
    // TODO: Implement after coordinate highlighting feature is ready
    // Click on account number
    await page.getByText(TEST_APPLICATION.bankAccount).click()

    // Verify highlight appears on preview
    const highlight = page.getByTestId('highlight-overlay')
    await expect(highlight).toBeVisible()
  })

  test.skip('should pass field coordinates when field is clicked', async ({ page }) => {
    // TODO: Implement after coordinate highlighting feature is ready
    // This will verify that clicking a field triggers preview highlighting
    // with correct coordinate data
  })
})

test.describe('OCR Results Tab - Error Handling', () => {
  test('should show error message when OCR data is missing', async ({ page }) => {
    // Navigate to application with no OCR data
    // This test assumes there's a test application without OCR results
    await page.goto('/material-review/TEST-NO-OCR')

    await page.getByText(/银行流水/).click()

    // Verify error message
    await expect(page.getByText(/暂无解析结果|无数据/)).toBeVisible()
  })
})

test.describe('OCR Results Tab - Accessibility', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/material-review/' + TEST_APPLICATION.number)
    await page.getByText(/银行流水/).click()
  })

  test('should have accessible page navigation', async ({ page }) => {
    // Verify page buttons are keyboard accessible
    const page2Button = page.getByRole('button', { name: /第2页|Page 2/ })

    await page2Button.focus()
    await page.keyboard.press('Enter')

    await expect(page2Button).toHaveAttribute('aria-current', 'page')
  })

  test('should have accessible table', async ({ page }) => {
    const table = page.getByRole('table')

    // Verify table has accessible name
    await expect(table).toHaveAccessibleName()
  })

  test('should have proper ARIA labels', async ({ page }) => {
    // Verify main region has label
    await expect(page.getByRole('region', { name: /解析结果/ })).toBeVisible()
  })
})
