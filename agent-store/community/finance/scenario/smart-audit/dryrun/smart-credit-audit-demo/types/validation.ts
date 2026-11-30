/**
 * 材料完整性校验结论类型定义
 */

export interface ValidationItem {
  id: string
  ruleName: string
  validationStatus: 'passed' | 'failed'
  failureReason: string | null
  affectedPages: number[]
  reason?: string  // 通过时的校验结果说明
}

export interface ValidationSummary {
  passed: number
  failed: number
  total: number
}

export interface ValidationData {
  summary: ValidationSummary
  items: ValidationItem[]
}

export interface ValidationConclusionTabProps {
  validationData: ValidationData
}

export interface RejectionDialogProps {
  open: boolean
  onClose: () => void
  onConfirm: (reason: string) => void
  materialName: string
  validationItems: ValidationItem[]
}
