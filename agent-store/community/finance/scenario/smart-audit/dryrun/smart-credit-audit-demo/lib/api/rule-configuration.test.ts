import { describe, it, expect } from 'vitest'
import { getAvailablePolicyFiles, parsePolicyFile, enableRules } from './rule-configuration'

describe('RuleConfiguration API', () => {
  it('should return list of policy files', async () => {
    const files = await getAvailablePolicyFiles()
    expect(files).toHaveLength(3)
    expect(files[0]).toHaveProperty('id')
    expect(files[0]).toHaveProperty('name')
    expect(files[0]).toHaveProperty('source')
    expect(files[0]).toHaveProperty('category')
  })

  it('should parse policy file and return audit points', async () => {
    const result = await parsePolicyFile('policy-sme-subsidy-2026')

    expect(result.policyFileId).toBe('policy-sme-subsidy-2026')
    expect(result.auditPoints).toHaveLength(2) // 2个审核要点
    expect(result.totalRulesCount).toBe(3) // 3条规则

    // 验证第一个审核要点
    const firstAuditPoint = result.auditPoints[0]
    expect(firstAuditPoint.name).toBe('行业领域归属核实')
    expect(firstAuditPoint.rules).toHaveLength(1)
    expect(firstAuditPoint.enabled).toBe(true)

    // 验证第二个审核要点
    const secondAuditPoint = result.auditPoints[1]
    expect(secondAuditPoint.name).toBe('主体性质与额度合规性')
    expect(secondAuditPoint.rules).toHaveLength(2)
  })

  it('should throw error for non-existent policy', async () => {
    await expect(parsePolicyFile('non-existent')).rejects.toThrow('Failed to parse policy: non-existent')
  })

  it('should enable rules correctly', async () => {
    const parseResult = await parsePolicyFile('policy-sme-subsidy-2026')
    const result = await enableRules(parseResult)

    expect(result.success).toBe(true)
    expect(result.enabledCount).toBe(3)
    expect(result.message).toBe('规则启用成功')
  })
})
