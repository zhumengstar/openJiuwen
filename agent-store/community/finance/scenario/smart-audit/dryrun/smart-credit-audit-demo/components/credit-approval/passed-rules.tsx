/**
 * PassedRules Container Component
 *
 * Container for all passed rule groups, displaying them with their audit points.
 *
 * @component
 */

import { PassedRuleGroup } from './passed-rule-group'
import type { PassedRuleGroup as PassedRuleGroupType } from '@/types/credit-approval'

interface PassedRulesProps {
  groups: PassedRuleGroupType[]
}

export function PassedRules({ groups }: PassedRulesProps) {
  if (groups.length === 0) return null

  const totalPassedRules = groups.reduce((sum, g) => sum + g.passedRules, 0)

  return (
    <div className="space-y-4">
      <div className="text-lg font-semibold text-gray-900">
        ✅ 通过项 ({totalPassedRules}条)
      </div>
      {groups.map((group) => (
        <PassedRuleGroup key={group.auditPoint} group={group} />
      ))}
    </div>
  )
}
