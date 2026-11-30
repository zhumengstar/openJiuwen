import { CreditApprovalData } from '@/types/credit-approval'
import { PassedRules } from './passed-rules'
import { ExceptionRuleCard } from './exception-rule-card'
import { transformToPassedRuleGroups } from '@/lib/utils/credit-approval-transformers'
import type { AuditPointResult, AuditRuleResult } from '@/lib/api/workflow/workflow-types'

interface RuleResultsSectionProps {
  originalData?: CreditApprovalData['ruleJudgment']
  auditResults?: AuditPointResult[]
}

export function RuleResultsSection({ auditResults }: RuleResultsSectionProps) {
  // 只使用真实审核数据
  if (!auditResults || auditResults.length === 0) {
    return null
  }

  // 从真实审核结果中提取所有规则
  let allRules: AuditRuleResult[] = []
  let passedRulesCount = 0
  let exceptionRulesCount = 0
  let exceptionRulesList: Array<{ rule: AuditRuleResult; auditPoint: string }> = []

  // 收集所有规则
  auditResults.forEach((auditResult) => {
    if (auditResult.rules) {
      auditResult.rules.forEach(rule => {
        allRules.push(rule)
      })
    }
  })

  // 统计通过和异常规则
  auditResults.forEach((auditResult) => {
    if (auditResult.rules) {
      auditResult.rules.forEach((rule) => {
        const conclusion = rule.conclusion || ''
        // 先判断异常情况：包含"不通过"、"异常"、"拒绝"等关键词
        if (conclusion.includes('不通过') || conclusion.includes('异常') || conclusion.includes('拒绝')) {
          exceptionRulesCount++
          exceptionRulesList.push({ rule, auditPoint: auditResult.audit_point })
        } else if (conclusion.includes('通过')) {
          // 只有明确包含"通过"且不包含异常关键词才算通过
          passedRulesCount++
        } else {
          // 其他未明确的情况算作异常
          exceptionRulesCount++
          exceptionRulesList.push({ rule, auditPoint: auditResult.audit_point })
        }
      })
    }
  })

  const totalRules = allRules.length

  // 转换通过规则为分组格式
  // 将审核结果转换为 AuditPoint 格式
  const auditPoints = auditResults.map(ar => ({
    audit_point: ar.audit_point,
    rules: ar.rules || []
  }))
  const passedRuleGroups = transformToPassedRuleGroups(auditPoints)

  return (
    <div className="mb-6" data-testid="rule-results-section">
      {/* Section Header */}
      <div className="bg-white border border-gray-200 rounded-lg p-6 mb-4">
        <div className="flex items-center justify-between mb-2">
          <h2 className="text-lg font-semibold text-gray-900">🤖 AI规则判定结果</h2>
          <div className="flex items-center gap-4 text-sm">
            <span className="text-green-600">
              通过: <span className="font-semibold">{passedRulesCount}</span>
            </span>
            <span className="text-red-600">
              异常: <span className="font-semibold">{exceptionRulesCount}</span>
            </span>
            <span className="text-gray-600">
              共<span className="font-semibold">{totalRules}</span>条规则
            </span>
          </div>
        </div>

        <div className="border-t border-gray-200 pt-3 mt-3">
          <div className="grid grid-cols-3 gap-4 text-sm text-gray-600">
            <div>
              规则来源：<span className="font-medium">AI智能审核</span>
            </div>
            <div>
              启用日期：<span className="font-medium">2025-01-01</span>
            </div>
            <div>
              配置人员：<span className="font-medium">系统管理员</span>
            </div>
          </div>
        </div>
      </div>

      {/* Exception Rules Section (Default Expanded) */}
      {exceptionRulesList.length > 0 && (
        <div className="mb-4" data-testid="exception-rules">
          <div className="bg-red-50 border-2 border-red-500 rounded-lg p-4">
            <h3 className="text-base font-semibold text-red-700 mb-3">
              🔴 异常项 ({exceptionRulesList.length}条) - 建议拒绝
            </h3>
            {/* Exception rule cards with red highlight design */}
            <div className="space-y-4">
              {exceptionRulesList.map(({ rule, auditPoint }) => (
                <ExceptionRuleCard key={rule.rule_id} data={rule} auditPointName={auditPoint} />
              ))}
            </div>
          </div>
        </div>
      )}

      {/* Passed Rules Section (Default Collapsed) */}
      <div data-testid="passed-rules">
        <PassedRules groups={passedRuleGroups} />
      </div>
    </div>
  )
}
