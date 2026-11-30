/**
 * 信贷审批E2E测试数据常量
 *
 * 此文件包含所有信贷审批测试用例的共享测试数据
 * 数据来源：docs/展示材料/
 */

export const CREDIT_APPROVAL_TEST_DATA = {
  // 申请基本信息
  applicationNumber: 'CR0000000001',
  applicantName: '客户甲',
  idNumber: '000000********0000',
  bankAccount: '00000000****0000000',
  bank: '示例银行A',
  applicationAmount: 600000,
  loanPeriod: 36,

  // 规则判定结果
  totalRules: 9,
  passedRules: 7,
  exceptionRules: 2,

  // 材料审核结果
  totalMaterials: 8,
  passedMaterials: 8,
  reviewer: 'RFV',

  // 审批结果
  expectedDecision: 'reject',
  rejectionReason: '收入水平交叉验证存在重大造假嫌疑',

  // 操作角色
  roles: {
    accountManager: 'MJU',
    materialReviewer: 'RFV',
    approver: 'YHN',
    ruleExpert: '员工甲'
  },

  // 时间相关（演示用）
  reviewTime: '2026-01-28',

  // 规则详情
  rules: {
    passed: [
      '个人基本信息完整性',
      '收入材料完整性',
      '资产材料完整性',
      '负债材料完整性',
      '征信材料完整性',
      '材料时效性验证',
      '材料一致性验证'
    ],
    exceptions: [
      '收入水平交叉验证',
      '还款能力综合评估'
    ]
  },

  // 调整额度相关
  adjustedAmount: 300000,
  adjustmentReason: '根据实际收入水平调整',

  // 覆盖决策相关
  overrideReason: '客户提供补充说明材料，证明收入真实性'
} as const

/**
 * URL路径常量
 */
export const ROUTES = {
  home: '/',
  workbench: '/workbench',
  creditApproval: (applicationNumber: string) => `/credit-approval/${applicationNumber}`,
  materialReview: (applicationNumber: string) => `/material-review/${applicationNumber}`,
  materialUpload: (applicationNumber: string) => `/material-upload/${applicationNumber}`,
  ruleConfig: '/rule-config',
  operationLog: '/operation-log'
} as const

/**
 * 选择器常量（用于常见元素定位）
 */
export const SELECTORS = {
  // 通用
  loadingSpinner: '[data-testid="loading-spinner"]',
  errorMessage: '[data-testid="error-message"]',
  successMessage: '[data-testid="success-message"]',

  // 审批页面
  approvalHeader: '[data-testid="approval-header"]',
  applicantInfo: '[data-testid="applicant-info"]',
  ruleResults: '[data-testid="rule-results"]',
  materialResults: '[data-testid="material-results"]',
  decisionButtons: '[data-testid="decision-buttons"]',

  // 对话框
  confirmDialog: '[role="dialog"]',
  dialogClose: '[role="dialog"] button[aria-label="Close"]'
} as const

/**
 * 等待时间常量（毫秒）
 */
export const TIMEOUTS = {
  short: 1000,
  medium: 3000,
  long: 5000,
  apiCall: 10000
} as const
