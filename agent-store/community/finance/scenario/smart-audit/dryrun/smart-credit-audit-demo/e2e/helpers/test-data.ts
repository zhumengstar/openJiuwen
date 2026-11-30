/**
 * 演示数据常量
 * 定义7步完整演示流程中使用的测试数据
 */

export const TEST_USERS = {
  REVIEW_OFFICER: {
    id: '2',
    name: 'RFV',
    roleName: '录审专员',
    roleCode: 'review_officer'
  },
  CUSTOMER_MANAGER: {
    id: '1',
    name: 'MJU',
    roleName: '客户经理',
    roleCode: 'customer_manager'
  },
  APPROVAL_EXPERT: {
    id: '3',
    name: 'YHN',
    roleName: '审批专家',
    roleCode: 'approval_expert'
  },
  BUSINESS_EXPERT: {
    id: '4',
    name: '员工甲',
    roleName: '业务专家',
    roleCode: 'business_expert'
  }
}

export const TEST_APPLICATION = {
  number: 'CR0000000002',
  applicant: '客户甲',
  idNumber: '000000********0000',
  bankAccount: '00000000****0000000',
  bankName: '示例银行A',
  amount: 50000,
  amountFormatted: '50,000'
}

export const TEST_MATERIALS = {
  BANK_STATEMENT: {
    name: '银行流水',
    materialType: 'bank_statement',
    category: 'personal'
  }
}

export const VALIDATION_RESULTS = {
  IMAGE_QUALITY_FAIL: {
    status: 'failed',
    reason: '图像质量不合格',
    details: '出现大面积高光反射，影响文字清晰度'
  },
  COMPLETE_PASS: {
    status: 'passed',
    reason: '材料完整性校验通过'
  }
}

export const REJECTION_REASONS = {
  IMAGE_QUALITY: {
    title: '图像质量问题',
    description: '银行流水照片出现反光，影响字段准确提取',
    requirements: [
      '无遮挡物（如塑料袋）',
      '无反光',
      '图像清晰可辨'
    ]
  }
}
