'use client'

import { useMemo } from 'react'
import { ValidationConclusionTab } from './validation-conclusion-tab'
import { useBankFlowData } from '@/hooks/use-bank-flow-data'

interface ValidationPanelProps {
  materialId: string
  materialName?: string
  onUpdateMaterial?: () => void
}

export function ValidationPanel({ materialId, materialName = '银行流水', onUpdateMaterial }: ValidationPanelProps) {
  const bankFlowData = useBankFlowData()

  // Extract validation data from bankFlowData
  const validationData = useMemo(() => {
    return bankFlowData.validation
  }, [bankFlowData])

  if (!validationData) {
    return (
      <div className="flex items-center justify-center h-full">
        <p className="text-gray-500">加载校验结果中...</p>
      </div>
    )
  }

  return (
    <ValidationConclusionTab
      validationData={validationData}
      materialName={materialName}
      onUpdateMaterial={onUpdateMaterial}
    />
  )
}
