/**
 * 信贷审批数据API（服务端）
 * 仅在 Server Components 和 API Routes 中使用
 *
 * 直接读取本地JSON文件，使用 Node.js fs 模块
 */

import fs from 'fs'
import path from 'path'
import type { CreditApprovalData, ApprovalDecisionSubmit } from '@/types/credit-approval'

// 数据文件目录
const DATA_DIR = path.join(process.cwd(), 'data', 'credit-approval')

/**
 * 获取信贷审批完整数据（服务端专用）
 * @param applicationNumber 申请编号
 * @returns 信贷审批数据
 */
export async function getCreditApprovalData(applicationNumber: string): Promise<CreditApprovalData> {
  // 读取完整的信贷审批数据
  const dataPath = path.join(DATA_DIR, `${applicationNumber}.json`)

  if (!fs.existsSync(dataPath)) {
    throw new Error(`找不到申请编号 ${applicationNumber} 的信贷审批数据`)
  }

  const fileContent = fs.readFileSync(dataPath, 'utf-8')
  const data: CreditApprovalData = JSON.parse(fileContent)

  return data
}

/**
 * Generate rejection reason from actual audit results (服务端专用)
 * 从实际审核结果中生成拒绝原因，不依赖 JSON 文件
 * @param exceptionRules - 异常规则列表 { rule: any, auditPoint: string }[]
 * @returns AI-generated rejection reason as formatted text
 */
export async function generateRejectionReasonFromRules(
  exceptionRules: Array<{ rule: any; auditPoint: string }>
): Promise<string> {
  if (!exceptionRules || exceptionRules.length === 0) {
    return '未发现异常，申请符合要求。'
  }

  // ============ 修改点1：提取所有审核点（去重）============
  const auditPointsSet = new Set<string>()
  exceptionRules.forEach(({ rule, auditPoint }) => {
    auditPointsSet.add(auditPoint)
  })
  const auditPoints = Array.from(auditPointsSet)

  // 开头语句：拼接审核点
  const opening = `经审核，申请人${auditPoints.join('、')}存在重大异常：`

  // ============ 修改点2：提取所有异常项的判定理由 ============
  const detailedReasons: string[] = []

  // 按审核点分组
  const groupedByAuditPoint = new Map<string, any[]>()
  exceptionRules.forEach(({ rule, auditPoint }) => {
    if (!groupedByAuditPoint.has(auditPoint)) {
      groupedByAuditPoint.set(auditPoint, [])
    }
    groupedByAuditPoint.get(auditPoint)!.push(rule)
  })

  // 为每个审核点生成详细原因（不显示审核点标签）
  // 先收集所有原始reason，然后展平处理
  const allRawReasons: string[] = []
  groupedByAuditPoint.forEach((rules) => {
    rules.forEach((rule) => {
      if (rule.reason) {
        allRawReasons.push(rule.reason)
      }
    })
  })

  // 处理每个reason：去除所有原有序号和嵌套列表，展平为纯文本段落
  let globalIndex = 1
  allRawReasons.forEach((rawReason) => {
    // 清理所有原有序号（开头的"1. "、"2. "等，以及嵌入文本中的序号）
    let cleaned = rawReason
      .replace(/^\d+\.\s*/, '')              // 去除开头序号
      .replace(/\n\d+\.\s*/g, '\n')           // 去除换行后的序号
      .replace(/\s*\d+\.\s*/g, ' ')           // 去除嵌入文本中的序号（如"原因1. xxx"）
      .trim()

    // 将reason按换行符拆分为多个段落（如果有的话）
    const paragraphs = cleaned.split(/\n+/).filter(p => p.trim())

    paragraphs.forEach((paragraph) => {
      paragraph = paragraph.trim()
      if (paragraph) {
        detailedReasons.push(`${globalIndex}. ${paragraph}`)
        globalIndex++
      }
    })
  })

  // ============ 修改点3：使用固定结尾语句 ============
  const conclusion = '综上，本次贷款申请不予批准。'

  // ============ 格式化输出 ============
  // 如果只有1段详细内容，移除序号
  const finalDetailedReasons = detailedReasons.length === 1
    ? [detailedReasons[0].replace(/^\d+\.\s*/, '')] // 去掉序号
    : detailedReasons

  const formattedReason = [
    opening,
    '',
    ...finalDetailedReasons.flatMap(reason => [reason, '']), // 每段后添加空行
    conclusion,
  ].join('\n')

  return formattedReason
}

/**
 * Generate AI rejection reason based on exception rules (服务端专用)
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

/**
 * 提交审批决策（服务端专用）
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
    // 获取申请数据以获取申请人姓名和金额
    const data = await getCreditApprovalData(applicationNumber)

    // 格式化审批时间
    const approvalTime = decision.approvalTime || new Date().toLocaleString('zh-CN', {
      year: 'numeric',
      month: '2-digit',
      day: '2-digit',
      hour: '2-digit',
      minute: '2-digit',
      second: '2-digit',
      hour12: false,
    })

    // 演示模式：仅记录日志，不实际保存到数据库
    const decisionData = {
      applicationNumber,
      decision: decision.decision,
      approver: decision.approver || '审批专家 YHN',
      approvalTime,
      reason: decision.reason,
      overrideReason: decision.overrideReason,
      adjustedAmount: decision.adjustedAmount,
      adjustedTerm: decision.adjustedTerm,
    }

    console.log('Approval decision submitted:', decisionData)

    // 返回审批结果
    return {
      success: true,
      message: '审批决定已提交',
      result: {
        decision: decision.decision,
        applicantName: data.applicationSummary.applicantName,
        applicationNumber,
        applicationAmount: data.applicationSummary.applicationAmount,
        approver: decision.approver || '审批专家 YHN',
        approvalTime,
        adjustedAmount: decision.adjustedAmount,
        adjustedTerm: decision.adjustedTerm,
      },
    }
  } catch (error) {
    console.error(`Error submitting approval decision for ${applicationNumber}:`, error)
    throw error
  }
}
