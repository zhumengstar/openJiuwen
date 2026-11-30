/**
 * 认证与角色切换辅助函数
 * 用于在E2E测试中切换不同角色
 */

import { Page } from '@playwright/test'
import { TEST_USERS } from './test-data'

/**
 * 切换到指定角色
 * @param page Playwright Page 对象
 * @param roleCode 角色代码（如 'review_officer', 'customer_manager'）
 */
export async function switchRole(page: Page, roleCode: string) {
  // 查找对应角色信息
  const user = Object.values(TEST_USERS).find(u => u.roleCode === roleCode)

  if (!user) {
    throw new Error(`Unknown role code: ${roleCode}`)
  }

  // 点击用户头像/角色切换器
  await page.getByRole('button', { name: /录审专员|客户经理|审批专家|业务专家/ }).click()

  // 点击"切换角色"菜单项
  await page.getByRole('menuitem', { name: '切换角色' }).click()

  // 选择目标角色
  await page.getByRole('menuitem', { name: user.roleName }).click()

  // 等待角色切换完成（验证顶部显示新角色名称）
  await page.waitForSelector(`text=${user.roleName}`, { timeout: 5000 })
}

/**
 * 验证当前角色是否正确
 * @param page Playwright Page 对象
 * @param roleCode 期望的角色代码
 */
export async function verifyCurrentRole(page: Page, roleCode: string) {
  const user = Object.values(TEST_USERS).find(u => u.roleCode === roleCode)

  if (!user) {
    throw new Error(`Unknown role code: ${roleCode}`)
  }

  // 检查页面顶部是否显示当前角色名称
  const roleElement = await page.getByText(user.roleName).first()
  await roleElement.waitFor({ state: 'visible', timeout: 3000 })
}

/**
 * 直接登录为指定角色（跳过登录流程，用于演示系统）
 * @param page Playwright Page 对象
 * @param roleCode 角色代码
 */
export async function loginAsRole(page: Page, roleCode: string) {
  // 导航到首页
  await page.goto('/')

  // 演示系统可能默认已登录，检查是否需要切换角色
  const currentRoleText = await page.locator('header').textContent()
  const user = Object.values(TEST_USERS).find(u => u.roleCode === roleCode)

  if (user && !currentRoleText?.includes(user.roleName)) {
    await switchRole(page, roleCode)
  }
}
