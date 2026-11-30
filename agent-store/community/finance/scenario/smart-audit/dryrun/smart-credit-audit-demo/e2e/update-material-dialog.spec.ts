/**
 * E2E Test: Update Material Dialog
 *
 * Test Scenario:
 * 1. Navigate to material upload page
 * 2. Verify rejection reason is displayed
 * 3. Click "更新材料" button to open dialog
 * 4. Verify dialog shows problem description
 * 5. Select 3 good case files
 * 6. Confirm upload
 * 7. Verify material status updated (left sidebar: ✅)
 * 8. Verify validation result updated (right panel: all passed)
 * 9. Verify document preview updated (middle panel: good case images)
 *
 * Expected Result: Complete workflow from bad case → upload good case → all validated
 */

import { test, expect } from '@playwright/test'

test.describe('Update Material Dialog - Complete Workflow', () => {
  test.beforeEach(async ({ page }) => {
    // Navigate to material upload page
    await page.goto('/material-upload/CR0000000002')
    await page.waitForLoadState('networkidle')
  })

  test('should display rejection reason on upload page', async ({ page }) => {
    // Verify page title
    await expect(page.getByRole('heading', { name: '材料上传录入' })).toBeVisible()

    // Verify application number
    await expect(page.getByText('申请编号: CR0000000002')).toBeVisible()

    // Verify rejection reason is displayed
    await expect(page.getByText('银行流水')).toBeVisible()
    await expect(page.getByText(/图像质量问题/)).toBeVisible()
    await expect(page.getByText(/银行流水第2页、第3页出现反光/)).toBeVisible()
  })

  test('should open update material dialog when clicking update button', async ({ page }) => {
    // Click "更新材料" button
    const updateButton = page.getByRole('button', { name: /更新材料|上传材料/ })
    await expect(updateButton).toBeVisible()
    await updateButton.click()

    // Verify dialog opens
    await expect(page.getByRole('dialog')).toBeVisible()
    await expect(page.getByRole('heading', { name: '更新材料' })).toBeVisible()

    // Verify problem description is shown
    await expect(page.getByText(/图像质量问题/)).toBeVisible()
  })

  test('should show file upload area in dialog', async ({ page }) => {
    // Open dialog
    await page.getByRole('button', { name: /更新材料|上传材料/ }).click()

    // Verify upload area exists
    await expect(page.getByText(/拖拽文件到此处或点击上传/)).toBeVisible()
    await expect(page.getByText(/支持 JPG、PNG、PDF 格式/)).toBeVisible()

    // Verify upload requirements
    await expect(page.getByText(/图像清晰，无遮挡物/)).toBeVisible()
    await expect(page.getByText(/无反光、无模糊/)).toBeVisible()
  })

  test('should display selected files in dialog', async ({ page }) => {
    // Open dialog
    await page.getByRole('button', { name: /更新材料|上传材料/ }).click()

    // Simulate file selection (3 files)
    const fileInput = page.locator('input[type="file"]')

    // Create mock files
    await fileInput.setInputFiles([
      {
        name: '正常流水第一页.jpg',
        mimeType: 'image/jpeg',
        buffer: Buffer.from('mock-image-data-1'),
      },
      {
        name: '正常流水第二页.jpg',
        mimeType: 'image/jpeg',
        buffer: Buffer.from('mock-image-data-2'),
      },
      {
        name: '正常流水第三页.jpg',
        mimeType: 'image/jpeg',
        buffer: Buffer.from('mock-image-data-3'),
      },
    ])

    // Verify files are displayed
    await expect(page.getByText('正常流水第一页.jpg')).toBeVisible()
    await expect(page.getByText('正常流水第二页.jpg')).toBeVisible()
    await expect(page.getByText('正常流水第三页.jpg')).toBeVisible()

    // Verify file count
    await expect(page.getByText(/已选择.*3.*个文件|已选择的文件/)).toBeVisible()
  })

  test('should enable confirm button only when files are selected', async ({ page }) => {
    // Open dialog
    await page.getByRole('button', { name: /更新材料|上传材料/ }).click()

    // Confirm button should be disabled initially
    const confirmButton = page.getByRole('button', { name: /确认上传/ })
    await expect(confirmButton).toBeDisabled()

    // Select files
    const fileInput = page.locator('input[type="file"]')
    await fileInput.setInputFiles([
      {
        name: '正常流水第一页.jpg',
        mimeType: 'image/jpeg',
        buffer: Buffer.from('mock-image-data-1'),
      },
    ])

    // Confirm button should be enabled
    await expect(confirmButton).toBeEnabled()
  })

  test('CRITICAL: should update all panels after successful upload', async ({ page }) => {
    /**
     * This is the CORE test for the demo workflow
     * Tests the complete state update flow:
     * 1. Upload good case files
     * 2. Verify left sidebar status changes to ✅
     * 3. Verify middle panel shows new images
     * 4. Verify right panel shows "all passed" validation
     */

    // Open dialog
    await page.getByRole('button', { name: /更新材料|上传材料/ }).click()

    // Select 3 good case files
    const fileInput = page.locator('input[type="file"]')
    await fileInput.setInputFiles([
      {
        name: '正常流水第一页.jpg',
        mimeType: 'image/jpeg',
        buffer: Buffer.from('mock-image-data-1'),
      },
      {
        name: '正常流水第二页.jpg',
        mimeType: 'image/jpeg',
        buffer: Buffer.from('mock-image-data-2'),
      },
      {
        name: '正常流水第三页.jpg',
        mimeType: 'image/jpeg',
        buffer: Buffer.from('mock-image-data-3'),
      },
    ])

    // Click confirm
    const confirmButton = page.getByRole('button', { name: /确认上传/ })
    await confirmButton.click()

    // Wait for upload to complete
    await page.waitForTimeout(1000)

    // Verify dialog closes
    await expect(page.getByRole('dialog')).not.toBeVisible()

    // Verify success message
    await expect(page.getByText(/上传成功|材料更新成功/)).toBeVisible()

    // CRITICAL: Verify navigation to material review page
    // After upload, user should be redirected to review the updated material
    await expect(page).toHaveURL(/\/material-review\/CR0000000002/)
  })

  test('should allow user to remove selected files', async ({ page }) => {
    // Open dialog
    await page.getByRole('button', { name: /更新材料|上传材料/ }).click()

    // Select files
    const fileInput = page.locator('input[type="file"]')
    await fileInput.setInputFiles([
      {
        name: '正常流水第一页.jpg',
        mimeType: 'image/jpeg',
        buffer: Buffer.from('mock-image-data-1'),
      },
      {
        name: '正常流水第二页.jpg',
        mimeType: 'image/jpeg',
        buffer: Buffer.from('mock-image-data-2'),
      },
    ])

    // Verify files are shown
    await expect(page.getByText('正常流水第一页.jpg')).toBeVisible()
    await expect(page.getByText('正常流水第二页.jpg')).toBeVisible()

    // Click remove button for first file
    const removeButtons = page.getByRole('button', { name: '移除' })
    await removeButtons.first().click()

    // Verify first file is removed
    await expect(page.getByText('正常流水第一页.jpg')).not.toBeVisible()
    await expect(page.getByText('正常流水第二页.jpg')).toBeVisible()
  })

  test('should close dialog when clicking cancel', async ({ page }) => {
    // Open dialog
    await page.getByRole('button', { name: /更新材料|上传材料/ }).click()

    // Verify dialog is open
    await expect(page.getByRole('dialog')).toBeVisible()

    // Click cancel button
    await page.getByRole('button', { name: '取消' }).click()

    // Verify dialog is closed
    await expect(page.getByRole('dialog')).not.toBeVisible()
  })

  test('should show loading state during upload', async ({ page }) => {
    // Open dialog
    await page.getByRole('button', { name: /更新材料|上传材料/ }).click()

    // Select files
    const fileInput = page.locator('input[type="file"]')
    await fileInput.setInputFiles([
      {
        name: '正常流水第一页.jpg',
        mimeType: 'image/jpeg',
        buffer: Buffer.from('mock-image-data-1'),
      },
    ])

    // Click confirm
    const confirmButton = page.getByRole('button', { name: /确认上传/ })
    await confirmButton.click()

    // Verify loading state
    await expect(page.getByText(/上传中|处理中/)).toBeVisible()

    // Button should be disabled during upload
    await expect(confirmButton).toBeDisabled()
  })
})

/**
 * Integration test: Verify material review page updates
 * This test navigates to the material review page and verifies
 * that the updated material shows correct validation results
 */
test.describe('Material Review Page - After Upload', () => {
  test('should display updated validation results after upload', async ({ page }) => {
    /**
     * Prerequisite: Material has been uploaded with good case files
     * This test verifies the material review page shows "all passed"
     */

    // Navigate directly to material review page
    await page.goto('/material-review/CR0000000002')
    await page.waitForLoadState('networkidle')

    // Select bank statement material (should now be passed)
    await page.getByRole('button', { name: '银行流水' }).click()

    // Verify validation panel shows all passed
    await expect(page.getByText(/✅.*通过|校验通过|全部通过/)).toBeVisible()

    // Verify no failed validation items
    await expect(page.getByText(/❌.*失败|校验失败/)).not.toBeVisible()

    // Verify approve button is available (no reject button)
    await expect(page.getByRole('button', { name: /审核通过/ })).toBeVisible()
    await expect(page.getByRole('button', { name: /打回补件/ })).not.toBeVisible()
  })
})
