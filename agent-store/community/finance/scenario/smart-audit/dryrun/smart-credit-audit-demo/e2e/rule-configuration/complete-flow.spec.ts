import { test, expect } from '@playwright/test'
import {
  completeUploadAndParsing,
  waitForCollapseAnimation,
  expectRuleCount
} from './helpers'

/**
 * 规则配置管理 - 完整演示流程E2E测试
 * 测试业务专家上传政策文件、AI解析、规则勾选、启用规则的完整流程
 */

test.describe('规则配置管理 - 完整演示流程', () => {
  test('业务专家上传政策文件并启用规则', async ({ page }) => {
    // 步骤1：访问规则配置页面
    await page.goto('/rule-configuration')

    // 验证页面标题
    await expect(page.getByText('智能信贷审核系统')).toBeVisible()
    await expect(page.getByText('规则配置管理')).toBeVisible()

    // 步骤2：验证空白状态
    await expect(page.getByText(/点击或拖拽政策文件到此处/)).toBeVisible()
    await expect(page.getByText('支持格式：PDF、Word、TXT')).toBeVisible()

    // 步骤3：点击上传区域，打开文件选择弹窗
    await page.getByText(/点击或拖拽政策文件到此处/).click()
    await expect(page.getByText('选择政策文件')).toBeVisible()

    // 步骤4：验证文件列表显示
    await expect(page.getByText(/关于实施中小微企业贷款贴息政策的通知/)).toBeVisible()
    await expect(page.getByText(/财政部 财金〔2026〕4号/)).toBeVisible()

    // 步骤5：确认上传（默认已选中）
    await page.getByRole('button', { name: '确认上传' }).click()

    // 步骤6：验证解析步骤动画
    await expect(page.getByText('步骤1：解析政策文件')).toBeVisible()
    await expect(page.getByText('步骤2：提取政策要点')).toBeVisible()
    await expect(page.getByText('步骤3：生成审批规则')).toBeVisible()

    // 步骤7：等待解析完成
    await expect(page.getByText(/解析完成/)).toBeVisible({ timeout: 10000 })
    await expect(page.getByText(/提取了 2 个审核要点，生成 3 条审批规则/)).toBeVisible()

    // 步骤8：验证AI解析结果显示
    await expect(page.getByText('🤖 AI解析结果')).toBeVisible()
    await expect(page.getByText(/审核要点1：行业领域归属核实/)).toBeVisible()
    await expect(page.getByText(/审核要点2：主体性质与额度合规性/)).toBeVisible()

    // 步骤9：验证规则内容（默认全部展开）
    await expect(page.getByText(/核实企业经营范围及项目投向/)).toBeVisible()

    // 步骤10：验证引用法规显示
    await expect(page.getByText(/投向领域/)).toBeVisible()

    // 步骤11：验证确认按钮显示规则数量
    await expect(page.getByRole('button', { name: /确认并启用选中规则/ })).toContainText('(3/3)')

    // 步骤12：点击确认启用
    await page.getByRole('button', { name: /确认并启用选中规则/ }).click()

    // 步骤13：验证成功弹窗显示
    await expect(page.getByText('✅ 规则启用成功')).toBeVisible()
    await expect(page.getByText(/关于实施中小微企业贷款贴息政策的通知/)).toBeVisible()
    await expect(page.getByText('业务专家 - 员工甲')).toBeVisible()
    await expect(page.getByText(/审核要点：2 个/)).toBeVisible()
    await expect(page.getByText(/审批规则：3 条/)).toBeVisible()

    // 步骤14：关闭弹窗
    await page.getByRole('button', { name: '返回工作台' }).click()
    await expect(page.getByText('✅ 规则启用成功')).not.toBeVisible()
  })

  test('测试规则勾选联动功能', async ({ page }) => {
    await page.goto('/rule-configuration')

    // 触发上传和解析
    await completeUploadAndParsing(page)

    // 获取所有checkbox
    const checkboxes = page.getByRole('checkbox')

    // 取消勾选第一个审核要点（索引0）
    await checkboxes.nth(0).click()

    // 验证规则计数更新（应该减少1条规则）
    await expectRuleCount(page, 2, 3)

    // 重新勾选
    await checkboxes.nth(0).click()
    await expectRuleCount(page, 3, 3)
  })

  test('测试展开/折叠功能', async ({ page }) => {
    await page.goto('/rule-configuration')

    // 触发上传和解析
    await completeUploadAndParsing(page)

    // 验证初始状态：所有审核要点展开，能看到规则内容
    await expect(page.getByText(/核实企业经营范围/)).toBeVisible()

    // 点击折叠按钮（通过点击审核要点标题）
    await page.getByText(/审核要点1：行业领域归属核实/).click()

    // 等待折叠动画完成
    await waitForCollapseAnimation(page, /核实企业经营范围/)

    // 验证内容折叠后不可见
    const collapsedContent = page.getByText(/核实企业经营范围/)
    await expect(collapsedContent).not.toBeVisible()

    // 验证箭头变为向右（▶）
    await expect(page.getByText('▶')).toBeVisible()

    // 再次点击展开
    await page.getByText(/审核要点1：行业领域归属核实/).click()

    // 等待展开动画完成
    await expect(page.getByText(/核实企业经营范围/)).toBeVisible({ timeout: 1000 })

    // 验证内容重新显示
    await expect(page.getByText(/核实企业经营范围/)).toBeVisible()
    await expect(page.getByText('▼')).toBeVisible()
  })

  test('测试重新上传功能', async ({ page }) => {
    await page.goto('/rule-configuration')

    // 完成一次上传
    await completeUploadAndParsing(page)

    // 验证规则列表显示
    await expect(page.getByText('🤖 AI解析结果')).toBeVisible()

    // 点击重新上传
    await page.getByRole('button', { name: '重新上传' }).click()

    // 验证回到空白状态
    await expect(page.getByText(/点击或拖拽政策文件到此处/)).toBeVisible()

    // 验证规则列表消失
    await expect(page.getByText('🤖 AI解析结果')).not.toBeVisible()
  })

  test('测试不同政策文件选择', async ({ page }) => {
    await page.goto('/rule-configuration')

    // 打开文件选择
    await page.getByText(/点击或拖拽政策文件到此处/).click()

    // 验证默认选中第一个文件
    const firstRadio = page.getByRole('radio').first()
    await expect(firstRadio).toBeChecked()

    // 选择第二个文件（个人贷款管理办法）
    const secondRadio = page.getByRole('radio').nth(1)
    await secondRadio.click()

    // 验证选中状态变化
    await expect(secondRadio).toBeChecked()
    await expect(firstRadio).not.toBeChecked()

    // 关闭弹窗验证状态重置
    await page.getByRole('button', { name: '取消' }).click()
    await expect(page.getByText('选择政策文件')).not.toBeVisible()
  })

  test('测试页面导航元素', async ({ page }) => {
    await page.goto('/rule-configuration')

    // 验证Header
    await expect(page.getByText('智能信贷审核系统')).toBeVisible()
    await expect(page.getByText(/业务专家 员工甲/)).toBeVisible()
    await expect(page.getByText(/🔔\(0\)/)).toBeVisible()

    // 验证面包屑
    await expect(page.getByText('首页')).toBeVisible()
    await expect(page.locator('text=规则配置管理').last()).toBeVisible()
  })

  test('测试单个规则勾选不影响其他审核要点', async ({ page }) => {
    await page.goto('/rule-configuration')

    // 触发上传和解析
    await completeUploadAndParsing(page)

    // 取消勾选第一个审核要点下的第一条规则
    // 获取所有checkbox（跳过审核要点的checkbox，只操作规则checkbox）
    const allCheckboxes = page.getByRole('checkbox')

    // 第一个checkbox是第一个审核要点的checkbox
    // 第二个checkbox是第一个审核要点下的第一条规则
    await allCheckboxes.nth(1).click()

    // 验证规则计数更新
    await expectRuleCount(page, 2, 3)

    // 验证第一个审核要点的checkbox变为未选中
    const firstAuditPointCheckbox = allCheckboxes.nth(0)
    await expect(firstAuditPointCheckbox).not.toBeChecked()
  })

  test('测试取消按钮功能', async ({ page }) => {
    await page.goto('/rule-configuration')

    // 触发上传和解析
    await completeUploadAndParsing(page)

    // 验证取消按钮存在
    await expect(page.getByRole('button', { name: '取消' })).toBeVisible()

    // 点击取消按钮（目前只验证按钮可点击）
    await page.getByRole('button', { name: '取消' }).click()
  })

  test('测试文件名正确显示', async ({ page }) => {
    await page.goto('/rule-configuration')

    // 打开文件选择
    await page.getByText(/点击或拖拽政策文件到此处/).click()

    // 确认上传
    await page.getByRole('button', { name: '确认上传' }).click()

    // 等待解析开始，验证文件名显示
    await expect(page.getByText('关于实施中小微企业贷款贴息政策的通知.txt')).toBeVisible()

    // 等待解析完成，验证文件名仍然显示
    await expect(page.getByText(/解析完成/)).toBeVisible({ timeout: 10000 })
    await expect(page.getByText('关于实施中小微企业贷款贴息政策的通知.txt')).toBeVisible()
  })
})
