/**
 * 校验摘要组件
 * 显示材料名称和整体状态
 */

import { Badge } from '@/components/ui/badge'
import type { ValidationSummary as ValidationSummaryType } from '@/types/validation'

interface ValidationSummaryProps {
  summary: ValidationSummaryType
  materialName?: string
}

export function ValidationSummary({ summary, materialName = '银行流水' }: ValidationSummaryProps) {
  const hasFailures = summary.failed > 0

  return (
    <div className="flex items-center justify-between pb-4 border-b border-gray-200">
      <h2 className="text-lg font-semibold text-gray-900">
        {materialName}校验结果
      </h2>
      <div className="flex items-center gap-2">
        <span className="text-sm text-gray-500">整体状态:</span>
        {hasFailures ? (
          <Badge variant="outline" className="text-orange-600 border-orange-400 bg-orange-50 px-2 py-0.5">
            <span className="mr-1">⚠️</span>
            部分异常
          </Badge>
        ) : (
          <Badge variant="outline" className="text-green-600 border-green-400 bg-green-50 px-2 py-0.5">
            <span className="mr-1">✅</span>
            全部通过
          </Badge>
        )}
      </div>
    </div>
  )
}
