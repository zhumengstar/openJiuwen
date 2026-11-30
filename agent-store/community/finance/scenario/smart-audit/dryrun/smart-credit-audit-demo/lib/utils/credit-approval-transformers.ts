/**
 * Credit Approval Data Transformers
 *
 * Utility functions to transform audit point data into display formats.
 */

import type { AuditPoint, PassedRuleGroup } from '@/types/credit-approval'

/**
 * Transform audit points into passed rule groups
 * Filters only rules with "通过" conclusion and groups by audit point
 */
export function transformToPassedRuleGroups(auditPoints: AuditPoint[]): PassedRuleGroup[] {
  return auditPoints
    .map((point) => {
      // Filter only passed rules
      // 先排除包含"不通过"、"异常"、"拒绝"的规则，然后检查是否包含"通过"
      const passedRules = point.rules.filter((rule) => {
        const conclusion = rule.conclusion || ''
        // 先判断是否为异常
        if (conclusion.includes('不通过') || conclusion.includes('异常') || conclusion.includes('拒绝')) {
          return false
        }
        // 然后检查是否包含"通过"
        return conclusion.includes('通过')
      })

      if (passedRules.length === 0) return null

      return {
        auditPoint: point.audit_point,
        totalRules: point.rules.length,
        passedRules: passedRules.length,
        rules: passedRules,
      }
    })
    .filter((group): group is PassedRuleGroup => group !== null)
}
