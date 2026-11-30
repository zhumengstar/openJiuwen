import type { PolicyFile, ParseResult } from '@/lib/types/rule-configuration'

/**
 * 获取可用政策文件列表（通过 API 路由）
 * Get list of available policy files (via API route)
 */
export async function getAvailablePolicyFiles(): Promise<PolicyFile[]> {
  const response = await fetch('/api/rule-configuration/policies')
  if (!response.ok) {
    throw new Error('Failed to fetch policy files')
  }
  return response.json()
}

/**
 * 解析政策文件（通过 API 路由）
 * Parse policy file (via API route)
 */
export async function parsePolicyFile(policyId: string): Promise<ParseResult> {
  const response = await fetch('/api/rule-configuration/parse', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ policyId })
  })

  if (!response.ok) {
    throw new Error(`Failed to parse policy: ${policyId}`)
  }

  return response.json()
}

/**
 * 启用规则（演示用，只返回成功信息）
 * Enable rules (for demo, only return success info)
 */
export async function enableRules(parseResult: ParseResult): Promise<{
  success: boolean
  enabledCount: number
  message: string
}> {
  // 计算实际启用的规则数量
  const enabledAuditPoints = parseResult.auditPoints.filter(ap => ap.enabled)
  const enabledRulesCount = enabledAuditPoints.reduce(
    (sum, ap) => sum + ap.rules.filter(r => r.enabled).length,
    0
  )

  return {
    success: true,
    enabledCount: enabledRulesCount,
    message: '规则启用成功'
  }
}
