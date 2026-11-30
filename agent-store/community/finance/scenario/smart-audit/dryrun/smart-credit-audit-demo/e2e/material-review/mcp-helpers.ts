/**
 * 材料审核页 Playwright MCP 测试辅助函数
 *
 * 提供选择器常量、辅助函数和测试数据，用于基于 Playwright MCP 的测试
 * 专门针对材料审核页面（/material-review/:applicationNumber）
 */

import { Page, expect } from '@playwright/test'

/**
 * 测试选择器常量
 * 使用语义化选择器（role、text）优先，便于 MCP 工具理解
 */
export const SELECTORS = {
  // ===== 顶部信息栏 =====
  applicationInfo: {
    applicationId: /CR0000000002/,
    applicantName: /客户甲/,
    loanType: /个人信用贷|个人消费贷/,
    loanAmount: /¥\s*50,000|50,000/,
    submitButton: /确认提交|提交审核/,
  },

  // ===== 左侧材料导航 =====
  materialNav: {
    // 分类标题
    categories: {
      basicIdentity: /基础身份类/,
      repaymentAbility: /还款能力类/,
      creditHistory: /信用历史类/,
      businessApplication: /业务申请类/,
    },

    // 具体材料项（data-testid）
    materials: {
      // 基础身份类（3种）
      idCard: '[data-testid="material-item-id-card"]',
      faceVerification: '[data-testid="material-item-face-verification"]',
      householdRegister: '[data-testid="material-item-household-register"]',

      // 还款能力类（5种）
      bankStatement: '[data-testid="material-item-bank-statement"]',
      incomeCertificate: '[data-testid="material-item-income-certificate"]',
      taxCertificate: '[data-testid="material-item-tax-certificate"]',
      socialSecurity: '[data-testid="material-item-social-security"]',
      propertyCertificate: '[data-testid="material-item-property-certificate"]',

      // 信用历史类（2种）
      creditReport: '[data-testid="material-item-credit-report"]',
      loanHistory: '[data-testid="material-item-loan-history"]',

      // 业务申请类（1种）
      loanApplication: '[data-testid="material-item-loan-application"]',
    },

    // 状态图标
    statusIcons: {
      passed: '[data-testid="status-icon-check"]', // ✅ 已通过
      pending: '[data-testid="status-icon"]', // ○ 待审核
      failed: '[data-testid="status-icon-warning"]', // ⚠️ 异常
    },
  },

  // ===== 中间预览区 =====
  preview: {
    documentImage: '[data-testid="document-preview-image"]',
    highlightBox: '[data-testid="highlight-box"]',
    pageIndicator: /第\s*\d+\s*页/,
    prevPageButton: /上一页/,
    nextPageButton: /下一页/,
  },

  // ===== 右侧 Tab 区域 =====
  tabs: {
    parseResult: /解析结果|OCR结果/,
    validationConclusion: /校验结论|完整性校验结论/,
  },

  // ===== 解析结果 Tab =====
  parseResultTab: {
    confirmButton: /确认无误|确认/,
    modifyButton: /修改|编辑/,
    fieldLabel: (fieldName: string) => new RegExp(fieldName),
    fieldValue: '[data-testid*="field-value"]',
  },

  // ===== 校验结论 Tab =====
  validationTab: {
    // 总体状态
    overallStatus: /部分异常|全部通过|校验失败/,
    overallStatusBadge: '[data-testid="overall-status-badge"]',

    // 校验项
    items: {
      imageIntegrity: /图像完整性|图像质量/,
      contentIntegrity: /内容完整性/,
      periodIntegrity: /周期完整性|时间周期/,
    },

    // 校验结果状态
    resultStatus: {
      passed: /通过|✓/,
      failed: /不通过|失败|×/,
    },

    // 失败详情
    failureReason: /反光|模糊|遮挡|缺页/,
    affectedArea: /涉及区域|影响页码/,
    affectedPages: /第\s*\d+\s*页/,

    // 操作按钮
    updateMaterialButton: /更新材料|重新上传/,
    rejectButton: /打回补件|打回|驳回/,
    approveButton: /审核通过|通过/,
  },

  // ===== 更新材料弹窗 =====
  updateDialog: {
    dialog: '[role="dialog"]',
    title: /更新材料\s*-\s*银行流水|重新上传/,
    currentIssue: /当前问题|存在问题/,
    issueDescription: /反光|模糊|遮挡/,
    uploadArea: /点击上传|拖拽文件|选择文件/,
    confirmButton: /确认上传|确认|提交/,
    cancelButton: /取消/,
    closeButton: '[aria-label="Close"]',
  },

  // ===== 打回补件弹窗 =====
  rejectDialog: {
    dialog: '[role="dialog"]',
    title: /打回材料|打回补件/,
    aiGeneratedBadge: /AI生成|🤖/,
    reasonTextarea: '[role="textbox"]',
    confirmButton: /确认打回|确认|提交/,
    cancelButton: /取消/,
  },

  // ===== 通用元素 =====
  common: {
    loadingSpinner: '[data-testid="loading-spinner"]',
    successToast: /打回成功|上传成功|操作成功/,
    errorMessage: '[data-testid="error-message"]',
  },
} as const

/**
 * 测试数据 - 对应演示数据（docs/展示材料/）
 */
export const EXPECTED_DATA = {
  // ===== Bad Case: 反光流水 =====
  badCase: {
    materialName: '银行流水',
    overallStatus: '⚠️ 部分异常',
    results: {
      imageIntegrity: {
        status: '不通过',
        reason: '反光问题',
        affectedPages: ['第2页', '第3页'],
      },
      contentIntegrity: {
        status: '通过',
      },
      periodIntegrity: {
        status: '通过',
      },
    },
    rejectReason: {
      aiGenerated: true,
      content: /银行流水照片出现反光，影响字段准确提取/,
      requirements: ['无遮挡物（如塑料袋）', '无反光', '图像清晰可辨'],
    },
  },

  // ===== Good Case: 正常流水 =====
  goodCase: {
    materialName: '银行流水',
    overallStatus: '✅ 全部通过',
    results: {
      imageIntegrity: {
        status: '通过',
      },
      contentIntegrity: {
        status: '通过',
      },
      periodIntegrity: {
        status: '通过',
      },
    },
  },

  // ===== 申请信息 =====
  application: {
    number: 'CR0000000002',
    applicant: '客户甲',
    idNumber: '000000********0000',
    bankAccount: '00000000****0000000',
    bankName: '示例银行A',
    amount: 50000,
    loanType: '个人信用贷',
  },

  // ===== 用户角色 =====
  users: {
    reviewOfficer: {
      name: 'RFV',
      role: '录审专员',
    },
    customerManager: {
      name: 'MJU',
      role: '客户经理',
    },
  },
} as const

/**
 * 等待时间常量（毫秒）
 */
export const TIMEOUTS = {
  short: 1000,
  medium: 3000,
  long: 5000,
  pageLoad: 10000,
} as const

/**
 * URL 路径常量
 */
export const ROUTES = {
  materialReview: (applicationNumber: string) =>
    `/material-review/${applicationNumber}`,
  workbench: '/workbench',
  dashboard: '/dashboard',
} as const

// ========================================
// 辅助函数
// ========================================

/**
 * 等待校验结论加载完成
 *
 * @param page - Playwright Page 对象
 * @param timeout - 超时时间（毫秒）
 * @example
 * ```ts
 * await waitForValidationResult(page, 5000)
 * ```
 */
export async function waitForValidationResult(
  page: Page,
  timeout: number = TIMEOUTS.long
): Promise<void> {
  // 等待总体状态标识出现
  await expect(
    page.getByText(SELECTORS.validationTab.overallStatus)
  ).toBeVisible({ timeout })

  // 等待至少一个校验项可见
  const firstItem = page.getByText(SELECTORS.validationTab.items.imageIntegrity)
  await expect(firstItem).toBeVisible({ timeout })
}

/**
 * 验证材料导航状态图标
 *
 * @param page - Playwright Page 对象
 * @param materialTestId - 材料的 data-testid（不含 material-item- 前缀）
 * @param status - 期望的状态：'✅' | '⚠️' | '○'
 * @example
 * ```ts
 * await expectMaterialStatus(page, 'bank-statement', '⚠️')
 * await expectMaterialStatus(page, 'id-card', '✅')
 * ```
 */
export async function expectMaterialStatus(
  page: Page,
  materialTestId: string,
  status: '✅' | '⚠️' | '○'
): Promise<void> {
  const materialItem = page.locator(`[data-testid="material-item-${materialTestId}"]`)
  await expect(materialItem).toBeVisible()

  let expectedIcon: string
  let expectedColor: string | RegExp

  switch (status) {
    case '✅':
      expectedIcon = '✓'
      expectedColor = /rgb\(16,\s*185,\s*129\)/ // green-600
      await expect(
        materialItem.locator('[data-testid="status-icon-check"]')
      ).toBeVisible()
      await expect(
        materialItem.locator('[data-testid="status-icon-check"]')
      ).toContainText(expectedIcon)
      break

    case '⚠️':
      expectedIcon = '⚠'
      expectedColor = /rgb\(234,\s*179,\s*8\)/ // yellow-500
      await expect(
        materialItem.locator('[data-testid="status-icon-warning"]')
      ).toBeVisible()
      await expect(
        materialItem.locator('[data-testid="status-icon-warning"]')
      ).toContainText(expectedIcon)
      break

    case '○':
      expectedIcon = '○'
      expectedColor = /rgb\(156,\s*163,\s*175\)/ // gray-400
      await expect(
        materialItem.locator('[data-testid="status-icon"]')
      ).toBeVisible()
      await expect(
        materialItem.locator('[data-testid="status-icon"]')
      ).toContainText(expectedIcon)
      break
  }
}

/**
 * 验证校验项结果
 *
 * @param page - Playwright Page 对象
 * @param itemName - 校验项名称（如 '图像完整性'）
 * @param result - 期望结果：'通过' | '不通过'
 * @example
 * ```ts
 * await expectValidationItem(page, '图像完整性', '不通过')
 * await expectValidationItem(page, '内容完整性', '通过')
 * ```
 */
export async function expectValidationItem(
  page: Page,
  itemName: string,
  result: '通过' | '不通过'
): Promise<void> {
  // 定位包含校验项名称的区域
  const itemSection = page.locator(`text=${itemName}`).locator('..')

  // 验证校验项名称可见
  await expect(page.getByText(itemName)).toBeVisible()

  // 验证结果状态
  if (result === '通过') {
    await expect(itemSection.locator('text=/通过|✓/')).toBeVisible()
  } else {
    await expect(itemSection.locator('text=/不通过|失败|×/')).toBeVisible()
  }
}

/**
 * 点击材料导航项
 *
 * @param page - Playwright Page 对象
 * @param materialTestId - 材料的 data-testid（不含 material-item- 前缀）
 * @example
 * ```ts
 * await clickMaterialNavItem(page, 'bank-statement')
 * ```
 */
export async function clickMaterialNavItem(
  page: Page,
  materialTestId: string
): Promise<void> {
  const materialItem = page.locator(`[data-testid="material-item-${materialTestId}"]`)
  await expect(materialItem).toBeVisible()
  await materialItem.click()
  // 等待内容加载
  await page.waitForTimeout(TIMEOUTS.short)
}

/**
 * 切换到指定 Tab
 *
 * @param page - Playwright Page 对象
 * @param tabName - Tab 名称：'解析结果' | '校验结论'
 * @example
 * ```ts
 * await switchToTab(page, '校验结论')
 * ```
 */
export async function switchToTab(
  page: Page,
  tabName: '解析结果' | '校验结论'
): Promise<void> {
  const tabSelector =
    tabName === '解析结果'
      ? SELECTORS.tabs.parseResult
      : SELECTORS.tabs.validationConclusion

  const tab = page.getByRole('tab', { name: tabSelector })
  await expect(tab).toBeVisible()
  await tab.click()

  // 验证 Tab 已选中
  await expect(tab).toHaveAttribute('aria-selected', 'true')
}

/**
 * 打开更新材料弹窗
 *
 * @param page - Playwright Page 对象
 * @example
 * ```ts
 * await openUpdateMaterialDialog(page)
 * ```
 */
export async function openUpdateMaterialDialog(page: Page): Promise<void> {
  const updateButton = page.getByRole('button', {
    name: SELECTORS.validationTab.updateMaterialButton,
  })
  await expect(updateButton).toBeVisible()
  await updateButton.click()

  // 验证弹窗出现
  const dialog = page.locator(SELECTORS.updateDialog.dialog)
  await expect(dialog).toBeVisible({ timeout: TIMEOUTS.medium })
}

/**
 * 打开打回补件弹窗
 *
 * @param page - Playwright Page 对象
 * @example
 * ```ts
 * await openRejectDialog(page)
 * ```
 */
export async function openRejectDialog(page: Page): Promise<void> {
  const rejectButton = page.getByRole('button', {
    name: SELECTORS.validationTab.rejectButton,
  })
  await expect(rejectButton).toBeVisible()
  await rejectButton.click()

  // 验证弹窗出现
  const dialog = page.locator(SELECTORS.rejectDialog.dialog)
  await expect(dialog).toBeVisible({ timeout: TIMEOUTS.medium })
}

/**
 * 验证打回原因已预填充
 *
 * @param page - Playwright Page 对象
 * @param expectedContent - 期望包含的内容（正则或字符串）
 * @example
 * ```ts
 * await verifyRejectReasonPrefilled(page, /反光/)
 * ```
 */
export async function verifyRejectReasonPrefilled(
  page: Page,
  expectedContent: string | RegExp
): Promise<void> {
  const dialog = page.locator(SELECTORS.rejectDialog.dialog)
  const textarea = dialog.locator(SELECTORS.rejectDialog.reasonTextarea)

  await expect(textarea).toBeVisible()

  const textareaValue = await textarea.inputValue()
  if (typeof expectedContent === 'string') {
    expect(textareaValue).toContain(expectedContent)
  } else {
    expect(textareaValue).toMatch(expectedContent)
  }
}

/**
 * 确认弹窗操作
 *
 * @param page - Playwright Page 对象
 * @param dialogType - 弹窗类型：'update' | 'reject'
 * @example
 * ```ts
 * await confirmDialog(page, 'reject')
 * ```
 */
export async function confirmDialog(
  page: Page,
  dialogType: 'update' | 'reject'
): Promise<void> {
  const confirmButton =
    dialogType === 'update'
      ? page
          .locator(SELECTORS.updateDialog.dialog)
          .getByRole('button', { name: SELECTORS.updateDialog.confirmButton })
      : page
          .locator(SELECTORS.rejectDialog.dialog)
          .getByRole('button', { name: SELECTORS.rejectDialog.confirmButton })

  await expect(confirmButton).toBeVisible()
  await confirmButton.click()

  // 等待弹窗关闭
  const dialogSelector =
    dialogType === 'update'
      ? SELECTORS.updateDialog.dialog
      : SELECTORS.rejectDialog.dialog
  await expect(page.locator(dialogSelector)).not.toBeVisible({
    timeout: TIMEOUTS.medium,
  })
}

/**
 * 取消弹窗操作
 *
 * @param page - Playwright Page 对象
 * @param dialogType - 弹窗类型：'update' | 'reject'
 * @example
 * ```ts
 * await cancelDialog(page, 'update')
 * ```
 */
export async function cancelDialog(
  page: Page,
  dialogType: 'update' | 'reject'
): Promise<void> {
  const cancelButton =
    dialogType === 'update'
      ? page
          .locator(SELECTORS.updateDialog.dialog)
          .getByRole('button', { name: SELECTORS.updateDialog.cancelButton })
      : page
          .locator(SELECTORS.rejectDialog.dialog)
          .getByRole('button', { name: SELECTORS.rejectDialog.cancelButton })

  await expect(cancelButton).toBeVisible()
  await cancelButton.click()

  // 验证弹窗已关闭
  const dialogSelector =
    dialogType === 'update'
      ? SELECTORS.updateDialog.dialog
      : SELECTORS.rejectDialog.dialog
  await expect(page.locator(dialogSelector)).not.toBeVisible({
    timeout: TIMEOUTS.medium,
  })
}

/**
 * 验证操作成功提示
 *
 * @param page - Playwright Page 对象
 * @param expectedMessage - 期望的成功消息（可选）
 * @example
 * ```ts
 * await verifySuccessToast(page, '打回成功')
 * ```
 */
export async function verifySuccessToast(
  page: Page,
  expectedMessage?: string | RegExp
): Promise<void> {
  const toast = expectedMessage
    ? page.getByText(expectedMessage)
    : page.getByText(SELECTORS.common.successToast)

  await expect(toast).toBeVisible({ timeout: TIMEOUTS.medium })
}

/**
 * 导航到材料审核页
 *
 * @param page - Playwright Page 对象
 * @param applicationNumber - 申请编号（默认使用演示数据）
 * @example
 * ```ts
 * await navigateToMaterialReview(page)
 * await navigateToMaterialReview(page, 'CR0000000003')
 * ```
 */
export async function navigateToMaterialReview(
  page: Page,
  applicationNumber: string = EXPECTED_DATA.application.number
): Promise<void> {
  await page.goto(ROUTES.materialReview(applicationNumber))
  await page.waitForLoadState('networkidle')
  await page.waitForTimeout(TIMEOUTS.short)
}
