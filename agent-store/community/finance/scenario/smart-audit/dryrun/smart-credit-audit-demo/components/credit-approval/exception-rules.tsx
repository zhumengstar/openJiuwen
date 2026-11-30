/**
 * Exception Rules Section
 *
 * Displays all exception rules grouped together
 * with a recommendation message.
 */

import { ExceptionRuleCard } from './exception-rule-card'
import type { ExceptionRule } from '@/types/credit-approval'

export function ExceptionRules({
  exceptions,
}: {
  exceptions: ExceptionRule[]
}) {
  if (exceptions.length === 0) return null

  return (
    <div className="space-y-4">
      <div className="text-lg font-bold text-red-600">
        🔴 异常项 ({exceptions.length}条) - 建议拒绝
      </div>
      {exceptions.map((exception) => (
        <ExceptionRuleCard key={exception.rule_id} data={exception} />
      ))}
    </div>
  )
}
