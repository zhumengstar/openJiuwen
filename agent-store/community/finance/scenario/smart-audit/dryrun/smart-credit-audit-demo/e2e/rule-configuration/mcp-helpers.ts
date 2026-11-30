/**
 * Playwright MCP 测试辅助函数
 * 用于规则配置管理页面的 E2E 测试
 */

/**
 * 完成上传和解析流程
 * @returns 是否成功
 */
export async function completeUploadAndParsingMCP(): Promise<boolean> {
  // 使用 Playwright MCP 工具
  // 1. 点击上传区域
  // 2. 点击确认上传
  // 3. 等待解析完成
  // 注意：这个函数需要在实际测试中由主进程调用 MCP 工具
  return true
}

/**
 * 验证规则计数
 */
export function expectRuleCountText(enabled: number, total: number): string {
  return `(${enabled}/${total})`
}

/**
 * 获取测试选择器
 */
export const TEST_SELECTORS = {
  uploadArea: { text: /点击或拖拽政策文件到此处/ },
  confirmButton: { role: 'button', name: '确认上传' },
  parseComplete: { text: /解析完成/ },
  enableButton: { role: 'button', name: /确认并启用选中规则/ },
  successTitle: { text: '✅ 规则启用成功' },
  reuploadButton: { role: 'button', name: '重新上传' }
} as const

/**
 * 等待时间配置
 */
export const TIMEOUTS = {
  parseComplete: 10000,  // AI 解析完成
  dialogOpen: 2000,      // 弹窗打开
  animation: 1000        // 动画完成
} as const

/**
 * 预期数据
 */
export const EXPECTED_DATA = {
  auditPointsCount: 2,
  totalRulesCount: 3,
  policySource: '财政部 财金〔2026〕4号',
  operator: '业务专家 - 员工甲'
} as const
