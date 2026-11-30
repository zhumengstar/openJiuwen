/**
 * Material types for credit review
 *
 * 4类11种材料定义：
 * - 基础身份类 (3种): 身份证, 人脸校验, 户口本
 * - 还款能力类 (5种): 银行流水, 收入证明, 个税完税证明, 社保参保证明, 不动产权证书
 * - 信用历史类 (1种): 贷款结清证明
 * - 业务申请类 (2种): 贷款申请表, 授权协议
 */

export type MaterialCategory = '基础身份类' | '还款能力类' | '信用历史类' | '业务申请类'

export type MaterialType =
  // 基础身份类 (3)
  | 'id_card'            // 身份证
  | 'face_verification'  // 人脸校验
  | 'household_register' // 户口本
  // 还款能力类 (5)
  | 'bank_statement'     // 银行流水
  | 'income_certificate' // 收入证明
  | 'tax_certificate'    // 个税完税证明
  | 'social_security'    // 社保参保证明
  | 'property_certificate' // 不动产权证书
  // 信用历史类 (1)
  | 'loan_clearance'     // 贷款结清证明
  // 业务申请类 (2)
  | 'loan_application'   // 贷款申请表
  | 'authorization_agreement' // 授权协议

export type MaterialStatus =
  | 'passed'     // 已通过 (✓)
  | 'pending'    // 待审核 (○)
  | 'warning'    // 警告 (⚠)
  | 'failed'     // 失败 (✗)
  | 'optional'   // 可选 (○)

export interface Material {
  id: string
  applicationId: string
  materialType: MaterialType
  materialName: string
  category: MaterialCategory
  status: MaterialStatus
  isRequired: boolean
  sortOrder: number
}

export interface MaterialReviewData {
  applicationNumber: string
  applicantName: string
  materials: Material[]
  currentMaterial?: Material
}

export interface RejectionReason {
  id: string
  applicationId: string
  materialId: string
  materialName: string
  reason: string
  rejectedBy: string
  rejectedAt: string
}

/**
 * 个人信贷材料类型定义（4类11种）
 */
export const PERSONAL_CREDIT_MATERIALS: Array<{
  type: MaterialType
  name: string
  category: MaterialCategory
  sortOrder: number
}> = [
  // 基础身份类 (3)
  { type: 'id_card', name: '身份证', category: '基础身份类', sortOrder: 1 },
  { type: 'face_verification', name: '人脸校验', category: '基础身份类', sortOrder: 2 },
  { type: 'household_register', name: '户口本', category: '基础身份类', sortOrder: 3 },
  // 还款能力类 (5)
  { type: 'bank_statement', name: '银行流水', category: '还款能力类', sortOrder: 4 },
  { type: 'income_certificate', name: '收入证明', category: '还款能力类', sortOrder: 5 },
  { type: 'tax_certificate', name: '个税完税证明', category: '还款能力类', sortOrder: 6 },
  { type: 'social_security', name: '社保参保证明', category: '还款能力类', sortOrder: 7 },
  { type: 'property_certificate', name: '不动产权证书', category: '还款能力类', sortOrder: 8 },
  // 信用历史类 (1)
  { type: 'loan_clearance', name: '贷款结清证明', category: '信用历史类', sortOrder: 9 },
  // 业务申请类 (2)
  { type: 'loan_application', name: '贷款申请表', category: '业务申请类', sortOrder: 10 },
  { type: 'authorization_agreement', name: '授权协议', category: '业务申请类', sortOrder: 11 },
]
