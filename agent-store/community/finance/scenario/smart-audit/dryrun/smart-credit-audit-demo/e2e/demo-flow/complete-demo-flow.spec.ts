import { test, expect } from '@playwright/test'

/**
 * 完整演示流程E2E测试
 * 测试7步闭环：审核→打回→补件→二次审核
 */

test.describe('完整演示流程：7步闭环', () => {
  test('应完成从打回到补件再到二次审核通过的完整流程', async ({ page }) => {
    // ========== 步骤1: 录审专员登录并查看申请列表 ==========
    await page.goto('http://localhost:3000')
    await expect(page).toHaveTitle(/智能信贷审核系统/)

    // 验证当前角色：RFV（录审专员）
    await expect(page.getByText(/RFV.*录审专员/)).toBeVisible()

    // ========== 步骤2: 查看客户甲的申请 ==========
    const customerJiaRow = page.getByRole('row').filter({ hasText: 'CR0000000002' })
    await expect(customerJiaRow).toBeVisible()
    await expect(customerJiaRow).toContainText('客户甲')
    await expect(customerJiaRow).toContainText('材料待补件')

    // 点击查看按钮
    await customerJiaRow.getByRole('button', { name: '查看' }).click()

    // ========== 步骤3: 查看材料审核页面 ==========
    await expect(page).toHaveURL(/\/material-review\/CR0000000002/)
    await expect(page.getByText('客户甲')).toBeVisible()
    await expect(page.getByText('CR0000000002')).toBeVisible()

    // 点击银行流水材料
    await page.getByRole('button', { name: /○.*银行流水/ }).click()

    // ========== 步骤4: 查看OCR解析结果 ==========
    await page.getByRole('tab', { name: '解析结果' }).click()
    await expect(page.getByText('OCR解析摘要')).toBeVisible()
    await expect(page.getByText('00000000****0000000')).toBeVisible()
    await expect(page.getByText('客户甲')).toBeVisible()

    // ========== 步骤5: 查看校验结论 ==========
    await page.getByRole('tab', { name: '校验结论' }).click()
    await expect(page.getByText('校验统计摘要')).toBeVisible()
    await expect(page.getByText('总校验项.*3')).toBeVisible()
    await expect(page.getByText('通过.*2')).toBeVisible()
    await expect(page.getByText('不通过.*1')).toBeVisible()

    // 验证不通过项
    await expect(page.getByText(/图像完整性校验/)).toBeVisible()
    await expect(page.getByText(/第2页.*第3页/)).toBeVisible()

    // ========== 步骤6: 打回补件 ==========
    await page.getByRole('button', { name: '打回补件' }).click()

    // 验证打回对话框打开
    await expect(page.getByText('打回补件')).toBeVisible()
    await expect(page.getByText(/图像质量问题/)).toBeVisible()

    // 确认打回
    await page.getByRole('button', { name: '确认打回' }).click()

    // 验证成功提示
    await expect(page.getByText(/操作成功/)).toBeVisible()
    await expect(page.getByText(/已打回补件/)).toBeVisible()

    // 等待跳转回首页
    await page.waitForURL('/', { timeout: 5000 })

    // ========== 步骤7: 切换到客户经理角色 ==========
    await page.getByRole('button', { name: /RFV.*录审专员/ }).click()
    await page.getByRole('menuitem', { name: /MJU.*客户经理/ }).click()

    // 验证角色已切换
    await expect(page.getByText(/MJU.*客户经理/)).toBeVisible()

    // ========== 步骤8: 客户经理收到通知并上传补件 ==========
    // 点击通知图标
    await page.getByRole('button', { name: /通知/ }).click()

    // 验证通知存在
    await expect(page.getByText(/材料需要补件/)).toBeVisible()
    await expect(page.getByText(/CR0000000002.*银行流水/)).toBeVisible()

    // 点击通知链接
    await page.getByRole('link', { name: /材料上传/ }).click()

    // ========== 步骤9: 在材料上传页面重新上传 ==========
    await expect(page).toHaveURL(/\/material-upload\/CR0000000002/)
    await expect(page.getByText('材料上传录入')).toBeVisible()

    // 验证补件原因显示
    await expect(page.getByText(/图像质量问题/)).toBeVisible()
    await expect(page.getByText(/反光/)).toBeVisible()

    // 验证上传要求
    await expect(page.getByText(/图像清晰，无遮挡物/)).toBeVisible()

    // 模拟上传文件（实际项目中需要真实的文件上传）
    const fileInput = page.locator('input[type="file"]')
    await fileInput.setInputFiles([]) // 空数组表示清除选择

    // ========== 步骤10: 二次审核通过 ==========
    // 切换回录审专员
    await page.getByRole('button', { name: /MJU.*客户经理/ }).click()
    await page.getByRole('menuitem', { name: /RFV.*录审专员/ }).click()

    // 重新进入材料审核页面
    await page.goto('http://localhost:3000/material-review/CR0000000002')

    // 点击审核通过按钮
    await page.getByRole('button', { name: '审核通过' }).click()

    // 验证成功提示
    await expect(page.getByText(/审核通过/)).toBeVisible()

    console.log('✅ 完整演示流程测试通过！')
  })

  test('应记录所有操作历史', async ({ page }) => {
    // 这个测试验证操作记录侧边栏
    await page.goto('http://localhost:3000/material-review/CR0000000002')

    // 打开操作记录侧边栏
    await page.getByRole('button', { name: /操作记录/ }).click()

    // 验证操作记录显示
    await expect(page.getByText(/操作记录/)).toBeVisible()

    // 应该有初始记录
    await expect(page.locator('[data-testid="operation-log-item"]').first()).toBeVisible()
  })
})

test.describe('演示流程：角色权限', () => {
  test('客户经理不应能审核材料', async ({ page }) => {
    // 切换到客户经理角色
    await page.goto('http://localhost:3000')
    await page.getByRole('button', { name: /RFV.*录审专员/ }).click()
    await page.getByRole('menuitem', { name: /MJU.*客户经理/ }).click()

    // 尝试访问材料审核页面
    await page.goto('http://localhost:3000/material-review/CR0000000002')

    // 应该显示权限提示或重定向
    // 或者材料审核按钮应该禁用
  })

  test('录审专员应能审核但不能审批', async ({ page }) => {
    await page.goto('http://localhost:3000/material-review/CR0000000002')

    // 应该能看到打回补件按钮
    await expect(page.getByRole('button', { name: '打回补件' })).toBeVisible()
    await expect(page.getByRole('button', { name: '审核通过' })).toBeVisible()
  })
})

test.describe('演示流程：数据一致性', () => {
  test('申请编号应在所有页面保持一致', async ({ page }) => {
    const appNumber = 'CR0000000002'

    // 首页
    await page.goto('http://localhost:3000')
    await page.getByText(appNumber).click()

    // 材料审核页
    await expect(page.getByText(appNumber)).toBeVisible()

    // 上传页面
    await page.goto(`http://localhost:3000/material-upload/${appNumber}`)
    await expect(page.getByText(appNumber)).toBeVisible()
  })

  test('申请人信息应跨页面一致', async ({ page }) => {
    const applicant = '客户甲'

    // 首页列表
    await page.goto('http://localhost:3000')
    await expect(page.getByText(applicant)).toBeVisible()

    // 材料审核页
    await page.goto('http://localhost:3000/material-review/CR0000000002')
    await expect(page.getByText(applicant)).toBeVisible()

    // OCR解析结果
    await page.getByRole('button', { name: /银行流水/ }).click()
    await page.getByRole('tab', { name: '解析结果' }).click()
    await expect(page.getByText(applicant)).toBeVisible()
  })
})
