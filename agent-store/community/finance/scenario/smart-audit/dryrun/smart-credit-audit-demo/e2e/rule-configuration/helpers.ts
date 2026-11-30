import { Page, expect } from '@playwright/test'

/**
 * 完成上传和解析流程
 */
export async function completeUploadAndParsing(page: Page) {
  await page.getByText(/点击或拖拽政策文件到此处/).click()
  await page.getByRole('button', { name: '确认上传' }).click()

  // 显式等待解析完成
  await expect(page.getByText(/解析完成/))
    .toBeVisible({ timeout: 10000 })
}

/**
 * 等待折叠动画完成
 */
export async function waitForCollapseAnimation(
  page: Page,
  contentPattern: string | RegExp
) {
  await expect(page.getByText(contentPattern))
    .not.toBeVisible({ timeout: 1000 })
}

/**
 * 验证规则计数
 */
export async function expectRuleCount(
  page: Page,
  enabled: number,
  total: number
) {
  await expect(page.getByRole('button', {
    name: /确认并启用选中规则/
  })).toContainText(`(${enabled}/${total})`)
}
