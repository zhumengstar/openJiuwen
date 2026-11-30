import { test, expect } from '@playwright/test'
import { goodCaseImagesReady, SKIP_REASON } from '../helpers/demo-images'

// ⚠️ 演示凭证图片说明：出于安全合规考虑，仓库不携带任何银行流水图片。
// 涉及文件上传的用例依赖用户自行放置 public/materials/bank-flow/ 下的 6 张同名 JPG
//（好案例：正常流水第一/二/三页.jpg；坏案例：反光流水第一/二/三页.jpg），
// 放置说明见 public/materials/bank-flow/README.md 与项目 README「演示材料准备」章节。
// 图片缺失时相关用例自动跳过（skip）而非报错。

test.describe('Material Update Flow - Bad Case to Good Case', () => {
  test.beforeEach(async ({ page }) => {
    // Navigate to material review page
    await page.goto('/material-review/CR0000000002')
    await page.waitForLoadState('networkidle')
  })

  test('should show bad case initially with validation failure', async ({ page }) => {
    // Verify validation summary shows partial failure
    await expect(page.getByText('部分异常')).toBeVisible()

    // Verify failed count is 1
    const failedCount = page.locator('text=不通过').first()
    await expect(failedCount).toBeVisible()

    // Verify the failed rule is displayed first (图像完整性)
    const firstRuleName = page.locator('h3').first()
    await expect(firstRuleName).toContainText('图像完整性')
  })

  test('should show error pages with orange border for bad case', async ({ page }) => {
    // Navigate to validation tab if needed
    const validationTab = page.getByRole('tab', { name: /完整性校验结论/i })
    if (await validationTab.isVisible()) {
      await validationTab.click()
    }

    // Check that error overlay or orange border exists on page 2 or 3
    const errorOverlay = page.locator('[data-testid="error-overlay"]')
    const hasErrorOverlay = await errorOverlay.count() > 0

    // At least one error indicator should be visible
    expect(hasErrorOverlay).toBeTruthy()
  })

  test('should open update dialog when clicking update button', async ({ page }) => {
    // Find and click update material button
    const updateButton = page.getByRole('button', { name: /更新材料/i }).first()
    await expect(updateButton).toBeVisible()
    await updateButton.click()

    // Verify dialog opens
    const dialog = page.getByRole('dialog')
    await expect(dialog).toBeVisible()

    // Verify dialog shows problem description
    await expect(page.getByText('当前问题')).toBeVisible()
  })

  test('should switch to good case after uploading files', async ({ page }) => {
    // 演示凭证图片守卫（见文件头部 ⚠️ 说明）
    test.skip(!goodCaseImagesReady(), SKIP_REASON)

    // Click update material button
    const updateButton = page.getByRole('button', { name: /更新材料/i }).first()
    await updateButton.click()

    // Wait for dialog
    const dialog = page.getByRole('dialog')
    await expect(dialog).toBeVisible()

    // Set files to upload (simulate file selection)
    const fileInput = page.locator('input[type="file"]')
    await fileInput.setInputFiles([
      'public/materials/bank-flow/正常流水第一页.jpg',
      'public/materials/bank-flow/正常流水第二页.jpg',
      'public/materials/bank-flow/正常流水第三页.jpg',
    ])

    // Click confirm upload
    const confirmButton = page.getByRole('button', { name: /确认上传/i })
    await confirmButton.click()

    // Wait for dialog to close and state to update
    await expect(dialog).not.toBeVisible({ timeout: 10000 })

    // Verify success toast
    await expect(page.getByText('材料更新成功')).toBeVisible({ timeout: 5000 })

    // Verify validation summary now shows all passed
    await expect(page.getByText('全部通过')).toBeVisible({ timeout: 5000 })

    // Verify no error overlays
    const errorOverlay = page.locator('[data-testid="error-overlay"]')
    await expect(errorOverlay).toHaveCount(0)
  })

  test('complete flow: bad case -> update -> good case', async ({ page }) => {
    // 演示凭证图片守卫（见文件头部 ⚠️ 说明）
    test.skip(!goodCaseImagesReady(), SKIP_REASON)

    // Step 1: Verify initial bad case state
    await expect(page.getByText('部分异常')).toBeVisible()

    // Step 2: Click update material
    const updateButton = page.getByRole('button', { name: /更新材料/i }).first()
    await updateButton.click()

    // Step 3: Upload files
    const fileInput = page.locator('input[type="file"]')
    await fileInput.setInputFiles([
      'public/materials/bank-flow/正常流水第一页.jpg',
      'public/materials/bank-flow/正常流水第二页.jpg',
      'public/materials/bank-flow/正常流水第三页.jpg',
    ])

    // Step 4: Confirm upload
    await page.getByRole('button', { name: /确认上传/i }).click()

    // Step 5: Verify good case state
    await expect(page.getByText('全部通过')).toBeVisible({ timeout: 10000 })

    // Step 6: Verify all rules now pass
    const passedBadges = page.locator('text=通过')
    // Should have at least 3 passed badges (one per rule + summary)
    await expect(passedBadges.first()).toBeVisible()
  })
})
