/**
 * 材料录入审核页面 - 布局测试
 *
 * 测试材料录入审核页面的基本布局：
 * - 左侧材料导航栏（8种材料类型）
 * - 主区域：文档预览 + Tab切换
 * - 操作按钮：打回补件、审核通过
 */

import { test, expect } from '@playwright/test'
import { TEST_APPLICATION } from '../helpers/test-data'

test.describe('材料录入审核页面 - 布局', () => {
  test.beforeEach(async ({ page }) => {
    // 直接导航到客户甲的材料审核页面
    await page.goto(`/material-review/${TEST_APPLICATION.number}`)
  })

  test('应该显示材料审核页面基本布局', async ({ page }) => {
    // 验证页面标题信息
    await expect(page.getByText(TEST_APPLICATION.applicant)).toBeVisible()
    await expect(page.getByText(TEST_APPLICATION.number)).toBeVisible()

    // 验证左侧材料导航栏
    const materialNav = page.getByRole('navigation', { name: /材料列表|材料导航/ })
    await expect(materialNav).toBeVisible()

    // 验证8种个人信贷材料类型
    await expect(page.getByText('身份证')).toBeVisible()
    await expect(page.getByText('人脸核验')).toBeVisible()
    await expect(page.getByText('银行流水')).toBeVisible()
    await expect(page.getByText('社保公积金')).toBeVisible()
    await expect(page.getByText('个税申报')).toBeVisible()
    await expect(page.getByText('征信报告')).toBeVisible()
    await expect(page.getByText('申请表')).toBeVisible()
    await expect(page.getByText('授权协议')).toBeVisible()

    // 验证主区域Tab切换器
    await expect(page.getByRole('tab', { name: /解析结果/ })).toBeVisible()
    await expect(page.getByRole('tab', { name: /校验结论/ })).toBeVisible()

    // 验证操作按钮
    await expect(page.getByRole('button', { name: /打回|驳回|退回/ })).toBeVisible()
    await expect(page.getByRole('button', { name: /审核通过|审核确认|通过/ })).toBeVisible()
  })

  test('应该显示材料分类和进度', async ({ page }) => {
    // 验证进度显示
    await expect(page.getByText(/进度|材料进度/)).toBeVisible()
    await expect(page.getByText(/\d+\/\d+/)).toBeVisible() // 匹配 7/8 格式

    // 验证材料分类折叠
    await expect(page.getByText('基础身份类')).toBeVisible()
    await expect(page.getByText('还款能力类')).toBeVisible()
    await expect(page.getByText('信用历史类')).toBeVisible()
    await expect(page.getByText('业务申请类')).toBeVisible()
  })

  test('应该显示源文档预览区域', async ({ page }) => {
    // 点击银行流水材料
    await page.getByText('银行流水').click()

    // 验证源文档预览区域存在
    await expect(page.getByRole('region', { name: /源文档预览|文档预览/ })).toBeVisible()
  })

  test('应该可以在Tab之间切换', async ({ page }) => {
    // 点击银行流水材料
    await page.getByText('银行流水').click()

    const parseResultTab = page.getByRole('tab', { name: /解析结果/ })
    const validationResultTab = page.getByRole('tab', { name: /校验结论/ })

    // 默认显示解析结果Tab
    await expect(parseResultTab).toHaveAttribute('aria-selected', 'true')

    // 切换到校验结论Tab
    await validationResultTab.click()
    await expect(validationResultTab).toHaveAttribute('aria-selected', 'true')
    await expect(parseResultTab).toHaveAttribute('aria-selected', 'false')

    // 切换回解析结果Tab
    await parseResultTab.click()
    await expect(parseResultTab).toHaveAttribute('aria-selected', 'true')
    await expect(validationResultTab).toHaveAttribute('aria-selected', 'false')
  })

  test('应该显示面包屑导航', async ({ page }) => {
    // 验证面包屑存在
    await expect(page.getByText('首页')).toBeVisible()
    await expect(page.getByText('材料录入审核')).toBeVisible()
    await expect(page.getByText(TEST_APPLICATION.applicant)).toBeVisible()
  })
})
