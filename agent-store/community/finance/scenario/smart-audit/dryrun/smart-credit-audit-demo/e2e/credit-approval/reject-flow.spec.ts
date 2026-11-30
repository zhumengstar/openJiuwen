/**
 * E2E Test: Reject Flow
 *
 * Tests the complete rejection flow including:
 * 1. Opening reject dialog
 * 2. Displaying AI-generated rejection reason
 * 3. Editing AI-generated content
 * 4. Submitting rejection decision
 * 5. Verifying completion dialog
 * 6. Returning to homepage
 */

import { test, expect } from '@playwright/test'

const TEST_APPLICATION_NUMBER = 'CR0000000001'
const CREDIT_APPROVAL_URL = `/credit-approval/${TEST_APPLICATION_NUMBER}`

test.describe('Credit Approval - Reject Flow', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto(CREDIT_APPROVAL_URL)
    await expect(page.getByRole('heading', { name: '智能信贷审核系统' })).toBeVisible()
  })

  test('should open reject dialog when clicking reject button', async ({ page }) => {
    // Find and click the reject button in the action bar
    const rejectButton = page.getByRole('button', { name: /拒绝/i })
    await expect(rejectButton).toBeVisible()
    await rejectButton.click()

    // Verify reject dialog opens
    const dialog = page.getByRole('dialog')
    await expect(dialog).toBeVisible()

    // Verify dialog title
    await expect(page.getByRole('heading', { name: '审批决定：拒绝' })).toBeVisible()
  })

  test('should display AI-generated rejection reason with badge', async ({ page }) => {
    // Open reject dialog
    await page.getByRole('button', { name: /拒绝/i }).click()

    // Verify AI generation badge
    await expect(page.getByText('🤖 AI生成')).toBeVisible()

    // Verify rejection reason content is displayed
    const reasonSection = page.locator('[aria-label="拒绝原因-显示区域"]').or(
      page.locator('text=经审核').first()
    )
    await expect(reasonSection).toBeVisible()

    // Verify rejection reason contains expected content
    await expect(page.locator('text=收入水平交叉验证')).toBeVisible()
  })

  test('should display applicant information and amount', async ({ page }) => {
    // Open reject dialog
    await page.getByRole('button', { name: /拒绝/i }).click()

    // Verify applicant name and application number
    await expect(page.getByText(/申请人：客户甲/)).toBeVisible()
    await expect(page.getByText(/CR0000000001/)).toBeVisible()

    // Verify application amount
    await expect(page.getByText(/申请金额：600,000元/)).toBeVisible()
  })

  test('should allow editing AI-generated content when checkbox is checked', async ({ page }) => {
    // Open reject dialog
    await page.getByRole('button', { name: /拒绝/i }).click()

    // Initially, the rejection reason should be displayed as read-only text
    const editCheckbox = page.getByRole('checkbox', { name: /允许编辑AI生成内容/i })
    await expect(editCheckbox).toBeVisible()
    await expect(editCheckbox).not.toBeChecked()

    // The textarea should not be visible initially
    let reasonTextarea = page.getByRole('textbox', { name: '拒绝原因' })
    await expect(reasonTextarea).not.toBeVisible()

    // Check the "allow edit" checkbox
    await editCheckbox.check()
    await expect(editCheckbox).toBeChecked()

    // Now the textarea should be visible
    reasonTextarea = page.getByRole('textbox', { name: '拒绝原因' })
    await expect(reasonTextarea).toBeVisible()

    // Verify we can edit the content
    const originalContent = await reasonTextarea.inputValue()
    expect(originalContent.length).toBeGreaterThan(0)

    const additionalText = '\n\n【人工补充】：经审慎复核，建议不予批准。'
    await reasonTextarea.fill(originalContent + additionalText)

    const updatedContent = await reasonTextarea.inputValue()
    expect(updatedContent).toContain('【人工补充】')
  })

  test('should submit rejection and show success message', async ({ page }) => {
    // Open reject dialog
    await page.getByRole('button', { name: /拒绝/i }).click()

    // Optionally add supplementary comments
    const supplementTextarea = page.getByRole('textbox').filter({ hasText: '' }).last()
    await supplementTextarea.fill('建议申请人提供更完整的收入证明材料。')

    // Click confirm reject button
    const confirmButton = page.getByRole('button', { name: '确认拒绝' })
    await expect(confirmButton).toBeVisible()
    await confirmButton.click()

    // Wait for dialog transition
    await page.waitForTimeout(500)

    // Verify completion dialog appears
    await expect(page.getByText(/审批完成/i)).toBeVisible()
    await expect(page.getByText(/已拒绝/i)).toBeVisible()

    // Verify applicant info is shown in completion dialog
    await expect(page.getByText(/客户甲/)).toBeVisible()
  })

  test('should return to homepage after approval completion', async ({ page }) => {
    // Open reject dialog
    await page.getByRole('button', { name: /拒绝/i }).click()

    // Submit rejection
    await page.getByRole('button', { name: '确认拒绝' }).click()

    // Wait for completion dialog
    await expect(page.getByText(/审批完成/i)).toBeVisible()

    // Click return to homepage button
    const returnButton = page.getByRole('button', { name: /返回工作台/i })
    await expect(returnButton).toBeVisible()
    await returnButton.click()

    // Verify we're back on the homepage
    await expect(page).toHaveURL('/')
    await expect(page.getByRole('heading', { name: '智能信贷审核系统' })).toBeVisible()
  })
})
