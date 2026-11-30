/**
 * 材料完整性校验结论 Tab
 * 显示材料校验结果
 */

'use client'

import { useMemo } from 'react'
import { ValidationSummary } from './validation-summary'
import { ValidationItem } from './validation-item'
import type { ValidationConclusionTabProps } from '@/types/validation'

interface ExtendedValidationConclusionTabProps extends ValidationConclusionTabProps {
  materialName?: string
  onUpdateMaterial?: () => void
}

export function ValidationConclusionTab({
  validationData,
  materialName = '银行流水',
  onUpdateMaterial,
}: ExtendedValidationConclusionTabProps) {
  // Sort items: failed first, then passed (stable sort preserves original order)
  const sortedItems = useMemo(() => {
    return [...validationData.items].sort((a, b) => {
      if (a.validationStatus === 'failed' && b.validationStatus !== 'failed') {
        return -1
      }
      if (a.validationStatus !== 'failed' && b.validationStatus === 'failed') {
        return 1
      }
      return 0
    })
  }, [validationData.items])

  return (
    <div className="p-6">
      {/* 校验摘要：标题 + 整体状态 */}
      <ValidationSummary summary={validationData.summary} materialName={materialName} />

      {/* 校验项列表 */}
      <div className="mt-6 space-y-4">
        {sortedItems.map((item) => (
          <ValidationItem
            key={item.id}
            item={item}
            onUpdateMaterial={item.validationStatus === 'failed' ? onUpdateMaterial : undefined}
          />
        ))}
      </div>
    </div>
  )
}
