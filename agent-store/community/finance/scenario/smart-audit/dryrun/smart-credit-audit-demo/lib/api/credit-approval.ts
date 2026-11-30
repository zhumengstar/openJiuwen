/**
 * Credit Approval Data API
 * 信贷审批数据获取API（客户端）
 *
 * 使用 fetch API 调用后端API路由，避免在客户端使用 fs 模块
 */

import type {
  CreditApprovalData,
  ApprovalDecisionSubmit,
} from '@/types/credit-approval'

/**
 * 获取信贷审批完整数据
 * @param applicationNumber 申请编号
 * @returns 信贷审批数据
 */
export async function getCreditApprovalData(applicationNumber: string): Promise<CreditApprovalData> {
  try {
    const response = await fetch(`/api/credit-approval/${applicationNumber}`, {
      method: 'GET',
      headers: {
        'Content-Type': 'application/json',
      },
      cache: 'no-store', // 确保获取最新数据
    })

    if (!response.ok) {
      const errorData = await response.json().catch(() => ({}))
      throw new Error(errorData.error || `HTTP ${response.status}: 获取申请数据失败`)
    }

    const data: CreditApprovalData = await response.json()
    return data
  } catch (error) {
    console.error(`Error fetching credit approval data for ${applicationNumber}:`, error)
    throw error
  }
}

/**
 * 提交审批决策
 * @param applicationNumber 申请编号
 * @param decision 审批决策数据
 * @returns 审批结果
 */
export async function submitApprovalDecision(
  applicationNumber: string,
  decision: Omit<ApprovalDecisionSubmit, 'applicationNumber'>
): Promise<{
  success: boolean
  message: string
  result: {
    decision: 'approved' | 'rejected' | 'adjusted'
    applicantName: string
    applicationNumber: string
    applicationAmount: number
    approver: string
    approvalTime: string
    adjustedAmount?: number
    adjustedTerm?: number
  }
}> {
  try {
    // 先获取申请数据以获取申请人姓名
    const data = await getCreditApprovalData(applicationNumber)

    // 提交审批决策
    const response = await fetch(`/api/credit-approval/${applicationNumber}/decision`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({
        decision: decision.decision,
        approver: decision.approver || '审批专家 YHN',
        reason: decision.reason,
        overrideReason: decision.overrideReason,
        adjustedAmount: decision.adjustedAmount,
        adjustedTerm: decision.adjustedTerm,
        approvalTime: decision.approvalTime || new Date().toLocaleString('zh-CN', {
          year: 'numeric',
          month: '2-digit',
          day: '2-digit',
          hour: '2-digit',
          minute: '2-digit',
          second: '2-digit',
          hour12: false,
        }),
      }),
    })

    if (!response.ok) {
      const errorData = await response.json().catch(() => ({}))
      throw new Error(errorData.error || `HTTP ${response.status}: 提交审批决策失败`)
    }

    const result = await response.json()

    // 返回审批结果（适配原有格式）
    return {
      success: true,
      message: result.message || '审批决定已提交',
      result: {
        decision: decision.decision,
        applicantName: data.applicationSummary.applicantName,
        applicationNumber: applicationNumber,
        applicationAmount: data.applicationSummary.applicationAmount,
        approver: decision.approver || '审批专家 YHN',
        approvalTime: decision.approvalTime || new Date().toLocaleString('zh-CN', {
          year: 'numeric',
          month: '2-digit',
          day: '2-digit',
          hour: '2-digit',
          minute: '2-digit',
          second: '2-digit',
          hour12: false,
        }),
        adjustedAmount: decision.adjustedAmount,
        adjustedTerm: decision.adjustedTerm,
      },
    }
  } catch (error) {
    console.error(`Error submitting approval decision for ${applicationNumber}:`, error)
    throw error
  }
}

/**
 * Generate AI rejection reason based on exception rules
 * Format according to credit-approval.md Section 8.2
 * @param applicationNumber - The application number
 * @returns AI-generated rejection reason as formatted text
 */
export async function generateRejectionReason(applicationNumber: string): Promise<string> {
  const data = await getCreditApprovalData(applicationNumber)
  const exceptionRules = data.ruleJudgment.exceptionRules

  if (exceptionRules.length === 0) {
    return '未发现异常，申请符合要求。'
  }

  // Extract audit points (unique)
  const auditPoints = Array.from(new Set(exceptionRules.map((rule) => rule.audit_point)))

  // Generate opening line
  const opening = `经审核，申请人${auditPoints.join('、')}存在重大异常：`

  // Extract detailed reasons from the first exception rule
  // The reason field already contains numbered points separated by semicolons:
  // "1. 收入与个税...；2. 发放主体...；3. 入账规律性..."
  const firstRule = exceptionRules[0]
  const reasonText = firstRule.reason

  // Split by Chinese semicolon, keep the numbered format
  const detailedPoints = reasonText
    .split(/[；;]/)
    .map(r => r.trim())
    .filter(r => r.length > 0)

  // Generate conclusion with legal basis embedded
  const conclusion =
    '综上，申请人收入证明材料可信度不足，存在重大造假嫌疑，不符合《个人贷款管理办法》第15条、第16条关于借款人收入调查的要求，本次贷款申请不予批准。'

  // Format as text according to requirement (Section 8.2)
  const formattedReason = [
    opening,
    '',
    ...detailedPoints,
    '',
    conclusion,
  ].join('\n')

  return formattedReason
}
