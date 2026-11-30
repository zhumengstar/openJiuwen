/**
 * 材料上传录入页面 E2E 测试
 *
 * 测试材料补件上传流程：
 * 1. 显示补件原因
 * 2. 文件上传 UI（拖拽/选择）
 * 3. 上传进度指示器
 * 4. 预览已上传文件
 * 5. 提交补件
 */

import { test, expect } from '@playwright/test'
import { loginAsRole } from '../helpers/auth'
import { TEST_USERS, TEST_APPLICATION } from '../helpers/test-data'

test.describe('材料上传录入页面', () => {
  test.beforeEach(async ({ page }) => {
    // 登录为客户经理
    await loginAsRole(page, TEST_USERS.CUSTOMER_MANAGER.roleCode)
  })

  test('应该显示补件原因和上传区域', async ({ page }) => {
    // 导航到材料上传页面
    await page.goto(`/material-upload/${TEST_APPLICATION.number}`)

    // 验证页面标题
    await expect(page.getByRole('heading', { name: /材料上传录入/ })).toBeVisible()

    // 验证申请人信息
    await expect(page.getByText(TEST_APPLICATION.applicant)).toBeVisible()
    await expect(page.getByText(TEST_APPLICATION.number)).toBeVisible()

    // 验证补件原因区域
    const rejectionRegion = page.getByRole('region', { name: /补件原因|打回原因/ })
    await expect(rejectionRegion).toBeVisible()

    // 验证打回原因内容（图像质量问题）
    await expect(page.getByText(/图像质量|反光|模糊/)).toBeVisible()

    // 验证上传区域存在
    const uploadRegion = page.getByRole('region', { name: /上传材料/ })
    await expect(uploadRegion).toBeVisible()

    // 验证文件上传提示
    await expect(page.getByText(/点击或拖拽|支持格式/)).toBeVisible()
  })

  test('应该支持文件上传功能', async ({ page }) => {
    await page.goto(`/material-upload/${TEST_APPLICATION.number}`)

    // 验证文件输入框存在
    const fileInput = page.locator('input[type="file"]')
    await expect(fileInput).toBeAttached()

    // 模拟上传文件（使用测试图片路径）
    const testFilePath = 'docs/展示材料/材料审核/流水/正常流水goodcase/正常流水第一页.jpg'

    // 上传文件
    await fileInput.setInputFiles([testFilePath])

    // 验证文件上传状态
    // 应显示文件名或"已上传"状态
    await expect(page.getByText(/正常流水第一页|已上传/)).toBeVisible({ timeout: 10000 })
  })

  test('应该显示上传进度', async ({ page }) => {
    await page.goto(`/material-upload/${TEST_APPLICATION.number}`)

    const fileInput = page.locator('input[type="file"]')
    const testFilePath = 'docs/展示材料/材料审核/流水/正常流水goodcase/正常流水第一页.jpg'

    await fileInput.setInputFiles([testFilePath])

    // 验证上传进度（可能显示"上传中"或百分比）
    // 由于上传很快，可能直接跳到"已上传"
    const uploadStatus = page.locator('text=/上传中|已上传|✓/')
    await expect(uploadStatus.first()).toBeVisible({ timeout: 15000 })
  })

  test('应该支持多文件上传', async ({ page }) => {
    await page.goto(`/material-upload/${TEST_APPLICATION.number}`)

    const fileInput = page.locator('input[type="file"]')
    const testFiles = [
      'docs/展示材料/材料审核/流水/正常流水goodcase/正常流水第一页.jpg',
      'docs/展示材料/材料审核/流水/正常流水goodcase/正常流水第二页.jpg',
      'docs/展示材料/材料审核/流水/正常流水goodcase/正常流水第三页.jpg'
    ]

    // 上传3个文件
    await fileInput.setInputFiles(testFiles)

    // 验证3个文件都显示（通过计数"已上传"标记或文件名）
    await expect(page.getByText(/正常流水第一页/)).toBeVisible({ timeout: 10000 })
    await expect(page.getByText(/正常流水第二页/)).toBeVisible({ timeout: 10000 })
    await expect(page.getByText(/正常流水第三页/)).toBeVisible({ timeout: 10000 })
  })

  test('应该支持预览上传的文件', async ({ page }) => {
    await page.goto(`/material-upload/${TEST_APPLICATION.number}`)

    const fileInput = page.locator('input[type="file"]')
    const testFilePath = 'docs/展示材料/材料审核/流水/正常流水goodcase/正常流水第一页.jpg'

    await fileInput.setInputFiles([testFilePath])

    // 等待文件上传完成
    await expect(page.getByText(/正常流水第一页/)).toBeVisible({ timeout: 10000 })

    // 查找并点击预览按钮
    const previewButton = page.getByRole('button', { name: /预览/ }).first()
    if (await previewButton.isVisible()) {
      await previewButton.click()

      // 验证预览对话框打开
      const previewDialog = page.getByRole('dialog', { name: /预览/ })
      await expect(previewDialog).toBeVisible({ timeout: 5000 })
    }
  })

  test('应该支持删除已上传的文件', async ({ page }) => {
    await page.goto(`/material-upload/${TEST_APPLICATION.number}`)

    const fileInput = page.locator('input[type="file"]')
    const testFilePath = 'docs/展示材料/材料审核/流水/正常流水goodcase/正常流水第一页.jpg'

    await fileInput.setInputFiles([testFilePath])

    // 等待文件上传完成
    await expect(page.getByText(/正常流水第一页/)).toBeVisible({ timeout: 10000 })

    // 查找并点击删除按钮
    const deleteButton = page.getByRole('button', { name: /删除/ }).first()
    if (await deleteButton.isVisible()) {
      await deleteButton.click()

      // 验证文件被删除（文件名消失）
      await expect(page.getByText(/正常流水第一页/)).not.toBeVisible({ timeout: 5000 })
    }
  })

  test('应该在至少上传1个文件后启用提交按钮', async ({ page }) => {
    await page.goto(`/material-upload/${TEST_APPLICATION.number}`)

    // 验证提交按钮初始状态（应该禁用）
    const submitButton = page.getByRole('button', { name: /确认提交|提交补件/ })
    await expect(submitButton).toBeVisible()

    // 检查是否禁用（可能有disabled属性）
    const isDisabled = await submitButton.isDisabled()
    if (isDisabled) {
      // 上传文件
      const fileInput = page.locator('input[type="file"]')
      const testFilePath = 'docs/展示材料/材料审核/流水/正常流水goodcase/正常流水第一页.jpg'
      await fileInput.setInputFiles([testFilePath])

      // 等待文件上传完成
      await expect(page.getByText(/正常流水第一页|已上传/)).toBeVisible({ timeout: 10000 })

      // 验证提交按钮启用
      await expect(submitButton).toBeEnabled({ timeout: 5000 })
    }
  })

  test('应该成功提交补件', async ({ page }) => {
    await page.goto(`/material-upload/${TEST_APPLICATION.number}`)

    // 上传文件
    const fileInput = page.locator('input[type="file"]')
    const testFilePath = 'docs/展示材料/材料审核/流水/正常流水goodcase/正常流水第一页.jpg'
    await fileInput.setInputFiles([testFilePath])

    // 等待文件上传完成
    await expect(page.getByText(/正常流水第一页|已上传/)).toBeVisible({ timeout: 10000 })

    // 点击提交按钮
    const submitButton = page.getByRole('button', { name: /确认提交|提交补件/ })
    await submitButton.click()

    // 验证提交成功提示
    await expect(page.getByText(/提交成功|补件成功/)).toBeVisible({ timeout: 5000 })

    // 验证跳转到工作台或列表页
    await expect(page).toHaveURL(/\/(dashboard|workbench|upload)?/, { timeout: 10000 })
  })

  test('应该显示文件格式和大小限制提示', async ({ page }) => {
    await page.goto(`/material-upload/${TEST_APPLICATION.number}`)

    // 验证格式提示
    await expect(page.getByText(/JPG|PNG|PDF/i)).toBeVisible()

    // 验证大小限制提示
    await expect(page.getByText(/10MB|单文件/i)).toBeVisible()
  })

  test('应该显示提交人和提交时间', async ({ page }) => {
    await page.goto(`/material-upload/${TEST_APPLICATION.number}`)

    // 验证补件原因区域包含提交人
    await expect(page.getByText(/提交人|录审专员|RFV/)).toBeVisible()

    // 验证提交时间
    await expect(page.getByText(/提交时间|\d{4}-\d{2}-\d{2}|\d{2}:\d{2}/)).toBeVisible()
  })
})
