/**
 * Credit Approval Types
 *
 * Types for the credit approval page where approval experts (YHN)
 * review AI rule judgment results and make final approval decisions.
 */

/**
 * Rule conclusion types
 */
export type RuleConclusion = '通过' | '异常' | '警告' | '提示'

/**
 * Severity levels for exceptions
 */
export type ExceptionSeverity = '严重' | '警告' | '提示'

/**
 * Approval decision types
 */
export type ApprovalDecision = 'approved' | 'rejected' | 'adjusted'

/**
 * Rule judgment result
 */
export interface RuleResult {
  rule_id: string
  rule_description: string
  conclusion: string // e.g., "通过", "异常：数据钩稽关系不符"
  reason: string
  reference: string | string[]
  legal_basis: string
}

/**
 * Audit point group (e.g., 借款人主体资格核实, 收入水平交叉验证)
 */
export interface AuditPoint {
  audit_point: string
  rules: RuleResult[]
}

/**
 * Passed rule group (for display purposes with pass counts)
 */
export interface PassedRuleGroup {
  auditPoint: string
  totalRules: number
  passedRules: number
  rules: RuleResult[]
}

/**
 * Data comparison item for exception rules
 */
export interface DataComparisonItem {
  source: string // e.g., "收入证明", "银行流水", "个税完税证明"
  amount: string // e.g., "300,000元/年", "30,000元（单笔）"
  issuer: string // e.g., "示例贸易有限公司", "税务机关"
  credibility: string // e.g., "低（企业自行出具）", "高（国家机关出具）"
}

/**
 * Exception rule (parsed from异常 conclusions)
 */
export interface ExceptionRule extends RuleResult {
  severity: ExceptionSeverity
  audit_point: string
  data_comparison?: DataComparisonItem[] // Optional data comparison table
}

/**
 * Material review summary item
 */
export interface MaterialReviewItem {
  category: string // e.g., "基础身份类"
  materialName: string
  status: '通过' | '异常'
  reviewTime: string
  reviewer: string
  summary: string
}

/**
 * Material category summary
 */
export interface MaterialCategorySummary {
  category: string
  totalCount: number
  passedCount: number
  reviewer: string
  materials: MaterialReviewItem[]
}

/**
 * Application summary for credit approval
 */
export interface ApplicationSummary {
  applicationNumber: string
  applicantName: string
  applicantIdNumber: string
  applicationAmount: number
  applicationTerm: number // in months
  loanPurpose: string
  applicationDate: string
}

/**
 * Rule judgment summary
 */
export interface RuleJudgmentSummary {
  ruleSource: string // e.g., "《个人贷款管理办法》"
  enabledDate: string
  configuredBy: string
  totalRules: number
  passedRules: number
  exceptionRules: number
}

/**
 * Material review summary
 */
export interface MaterialReviewSummary {
  reviewer: string
  reviewCompletedTime: string
  totalMaterials: number
  passedMaterials: number
  categories: MaterialCategorySummary[]
}

/**
 * Credit approval data (complete page data)
 */
export interface CreditApprovalData {
  applicationSummary: ApplicationSummary
  ruleJudgment: {
    summary: RuleJudgmentSummary
    auditPoints: AuditPoint[]
    exceptionRules: ExceptionRule[]
  }
  materialReview: MaterialReviewSummary
}

/**
 * Approval decision submission data
 */
export interface ApprovalDecisionSubmit {
  applicationNumber: string
  decision: ApprovalDecision
  reason?: string // Required for rejection or adjustment
  overrideReason?: string // Required when overriding AI exceptions
  adjustedAmount?: number // Required when decision is 'adjusted'
  adjustedTerm?: number // Optional for adjustment
  approver: string
  approvalTime: string
}

/**
 * AI-generated rejection reason
 */
export interface AIGeneratedRejectionReason {
  summary: string
  detailedReasons: string[]
  legalBasis: string[]
  conclusion: string
}
