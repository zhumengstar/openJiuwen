/**
 * 获取材料校验结果的 Hook
 * 支持 bad/good case 切换
 */

'use client'

import { useState, useEffect } from 'react'
import type { ValidationData } from '@/types/validation'
import { useMaterialCaseStore } from '@/stores/use-material-case-store'

export function useValidationResults(materialId: string): {
  validationData: ValidationData | null
  isLoading: boolean
  error: Error | null
} {
  const [validationData, setValidationData] = useState<ValidationData | null>(null)
  const [isLoading, setIsLoading] = useState(true)
  const [error, setError] = useState<Error | null>(null)

  // Subscribe to case type changes
  const caseType = useMaterialCaseStore((state) => state.caseType)

  useEffect(() => {
    const fetchValidationResults = async () => {
      try {
        setIsLoading(true)

        // Get validation data based on case type
        const mockData = caseType === 'good'
          ? getGoodCaseValidationData()
          : getBadCaseValidationData()

        // Simulate API delay
        await new Promise(resolve => setTimeout(resolve, 300))

        setValidationData(mockData)
        setError(null)
      } catch (err) {
        setError(err as Error)
        setValidationData(null)
      } finally {
        setIsLoading(false)
      }
    }

    if (materialId) {
      fetchValidationResults()
    }
  }, [materialId, caseType])

  return { validationData, isLoading, error }
}

function getBadCaseValidationData(): ValidationData {
  return {
    summary: { passed: 2, failed: 1, total: 3 },
    items: [
      {
        id: 'image_quality',
        ruleName: '图像完整性',
        validationStatus: 'failed',
        failureReason: '图像存在明显反光和模糊状况。流水第1页、第2页被透明塑料袋覆盖，导致大面积反光，影响了部分文字的清晰度，特别是表格中部区域。因塑料袋反光造成的条状模糊，影响字段提取准确性，不符合"图像无遮挡、无反光、模糊状况"的自动化校验规则。',
        affectedPages: [1, 2]
      },
      {
        id: 'content_completeness',
        ruleName: '内容完整性',
        validationStatus: 'passed',
        failureReason: null,
        affectedPages: []
      },
      {
        id: 'period_completeness',
        ruleName: '周期完整性',
        validationStatus: 'passed',
        failureReason: null,
        affectedPages: []
      }
    ]
  }
}

function getGoodCaseValidationData(): ValidationData {
  return {
    summary: { passed: 3, failed: 0, total: 3 },
    items: [
      {
        id: 'image_quality',
        ruleName: '图像完整性',
        validationStatus: 'passed',
        failureReason: null,
        affectedPages: []
      },
      {
        id: 'content_completeness',
        ruleName: '内容完整性',
        validationStatus: 'passed',
        failureReason: null,
        affectedPages: []
      },
      {
        id: 'period_completeness',
        ruleName: '周期完整性',
        validationStatus: 'passed',
        failureReason: null,
        affectedPages: []
      }
    ]
  }
}
