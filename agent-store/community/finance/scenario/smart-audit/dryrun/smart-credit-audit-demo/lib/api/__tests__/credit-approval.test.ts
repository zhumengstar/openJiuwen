import { describe, it, expect } from 'vitest'
import { getCreditApprovalData, submitApprovalDecision, generateRejectionReason } from '../credit-approval'

describe('Credit Approval API (Data API Tests)', () => {
  const testApplicationNumber = 'CR0000000001'

  describe('getCreditApprovalData', () => {
    it('should fetch complete credit approval data for CR0000000001', async () => {
      const data = await getCreditApprovalData(testApplicationNumber)

      expect(data).toBeDefined()
      expect(data.applicationSummary).toBeDefined()
      expect(data.ruleJudgment).toBeDefined()
      expect(data.materialReview).toBeDefined()
    })

    it('should have correct application info for 客户甲', async () => {
      const data = await getCreditApprovalData(testApplicationNumber)
      const { applicationSummary } = data

      expect(applicationSummary.applicationNumber).toBe('CR0000000001')
      expect(applicationSummary.applicantName).toBe('客户甲')
      expect(applicationSummary.applicantIdNumber).toBe('000000********0000')
      expect(applicationSummary.applicationAmount).toBe(600000)
      expect(applicationSummary.loanPurpose).toBe('个人消费')
      expect(applicationSummary.applicationTerm).toBe(36)
    })

    it('should have exactly 9 rules with correct counts (7 passed, 2 exceptions)', async () => {
      const data = await getCreditApprovalData(testApplicationNumber)
      const { summary } = data.ruleJudgment

      expect(summary.totalRules).toBe(9)
      expect(summary.passedRules).toBe(7)
      expect(summary.exceptionRules).toBe(2)
      expect(data.ruleJudgment.exceptionRules).toHaveLength(2)
      expect(data.ruleJudgment.auditPoints.length).toBeGreaterThan(0)
    })

    it('should have 2 exception rules from income verification (收入水平交叉验证)', async () => {
      const data = await getCreditApprovalData(testApplicationNumber)
      const { exceptionRules } = data.ruleJudgment

      expect(exceptionRules).toHaveLength(2)

      // 第1条异常：数据钩稽关系不符
      const exception1 = exceptionRules[0]
      expect(exception1.rule_id).toBe('exception_rule_1')
      expect(exception1.audit_point).toBe('收入水平交叉验证')
      expect(exception1.rule_description).toContain('交叉比对收入证明')
      expect(exception1.conclusion).toContain('异常')
      expect(exception1.conclusion).toContain('数据钩稽关系不符')
      expect(exception1.severity).toBe('严重')

      // 第2条异常：收入证明不可信
      const exception2 = exceptionRules[1]
      expect(exception2.rule_id).toBe('exception_rule_2')
      expect(exception2.audit_point).toBe('收入水平交叉验证')
      expect(exception2.conclusion).toContain('异常')
      expect(exception2.severity).toBe('严重')
    })

    it('should have data comparison in exception rules', async () => {
      const data = await getCreditApprovalData(testApplicationNumber)
      const { exceptionRules } = data.ruleJudgment

      // 至少第一条异常应该携带数据对比依据（reference 字段包含多源数据比对）
      const exception1 = exceptionRules[0]
      expect(exception1.reference).toBeDefined()
      expect(exception1.reference!.length).toBeGreaterThan(0)

      // 验证对比依据覆盖多个数据源（收入证明/流水/个税等）
      expect(exception1.reference!).toContain('收入证明')
      expect(exception1.reference!).toContain('流水')
      expect(exception1.reference!).toContain('个税')
    })

    it('should have 3 passed audit point groups', async () => {
      const data = await getCreditApprovalData(testApplicationNumber)
      const { auditPoints } = data.ruleJudgment

      expect(auditPoints).toHaveLength(3)

      // 验证审核要点
      const auditPointNames = auditPoints.map((g) => g.audit_point)
      expect(auditPointNames).toContain('借款人主体资格核实')
      expect(auditPointNames).toContain('资产与负债状况核实')
      expect(auditPointNames).toContain('个人偿债能力计算')
      expect(auditPointNames).not.toContain('收入水平交叉验证') // 这个要点有异常
    })

    it('should have 2 passed rules in 借款人主体资格核实 group', async () => {
      const data = await getCreditApprovalData(testApplicationNumber)
      const { auditPoints } = data.ruleJudgment

      const group = auditPoints.find((g) => g.audit_point === '借款人主体资格核实')
      expect(group).toBeDefined()
      expect(group!.rules).toHaveLength(2)

      // 验证规则结论均为通过
      group!.rules.forEach((rule) => {
        expect(rule.conclusion).toContain('通过')
      })
    })

    it('should have 3 passed rules in 个人偿债能力计算 group', async () => {
      const data = await getCreditApprovalData(testApplicationNumber)
      const { auditPoints } = data.ruleJudgment

      const group = auditPoints.find((g) => g.audit_point === '个人偿债能力计算')
      expect(group).toBeDefined()
      expect(group!.rules).toHaveLength(3)
    })

    it('should have material review with 8 passed materials', async () => {
      const data = await getCreditApprovalData(testApplicationNumber)
      const { materialReview } = data

      expect(materialReview.totalMaterials).toBe(8)
      expect(materialReview.passedMaterials).toBe(8)
      expect(materialReview.categories.length).toBeGreaterThan(0)
    })

    it('should have materials reviewed by RFV', async () => {
      const data = await getCreditApprovalData(testApplicationNumber)
      const { materialReview } = data

      // 检查至少有一个材料分类由 RFV 审核
      const hasReviewedByRfv = materialReview.categories.some(
        (category) => category.reviewer === 'RFV'
      )
      expect(hasReviewedByRfv).toBe(true)
    })

    it('should throw error for non-existent application', async () => {
      await expect(getCreditApprovalData('CR9999999999')).rejects.toThrow()
    })
  })

  describe('submitApprovalDecision', () => {
    it('should submit reject decision successfully', async () => {
      const result = await submitApprovalDecision(testApplicationNumber, {
        decision: 'rejected',
        reason: '收入证明存在重大造假嫌疑，建议拒绝贷款申请。',
        approver: 'YHN',
        approvalTime: '2025-03-22 10:15:30',
        overrideReason: '建议加强收入验证流程',
      })

      expect(result).toBeDefined()
      expect(result.result.applicationNumber).toBe(testApplicationNumber)
      expect(result.result.decision).toBe('rejected')
      expect(result.result.approver).toBe('YHN')
    })

    it('should submit approve decision successfully', async () => {
      const result = await submitApprovalDecision(testApplicationNumber, {
        decision: 'approved',
        reason: '申请材料完整，符合审批条件',
        approver: 'YHN',
        approvalTime: '2025-03-22 10:15:30',
      })

      expect(result.result.decision).toBe('approved')
    })

    it('should submit adjust decision successfully', async () => {
      const result = await submitApprovalDecision(testApplicationNumber, {
        decision: 'adjusted',
        reason: '建议调整贷款金额至50万元',
        approver: 'YHN',
        approvalTime: '2025-03-22 10:15:30',
        adjustedAmount: 500000,
      })

      expect(result.result.decision).toBe('adjusted')
      expect(result.result.adjustedAmount).toBe(500000)
    })
  })

  describe('generateRejectionReason', () => {
    it('should generate rejection reason from exception rules', async () => {
      const reason = await generateRejectionReason(testApplicationNumber)

      expect(reason).toBeDefined()
      expect(reason.length).toBeGreaterThan(0)
      expect(reason).toContain('收入水平交叉验证')
      expect(reason).toContain('造假')
    })

    it('should include legal basis in conclusion', async () => {
      const reason = await generateRejectionReason(testApplicationNumber)

      expect(reason).toContain('《个人贷款管理办法》')
      expect(reason).toContain('不予批准')
    })
  })
})