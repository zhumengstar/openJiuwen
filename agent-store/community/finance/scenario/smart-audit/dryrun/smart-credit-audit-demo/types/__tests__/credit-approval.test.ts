import { describe, it, expect } from 'vitest'
import type {
  ApprovalDecisionType,
  SeverityLevel,
  AuditPoint,
  DataComparisonItem,
  ExceptionRule,
  PassedRule,
  PassedRuleGroup,
  RuleResult,
  MaterialItem,
  MaterialCategory,
  MaterialSummary,
  ApplicationSummary,
  ApprovalDecision,
  ApprovalResult,
  CreditApprovalData,
} from '../credit-approval'

describe('Credit Approval Types (RED - Type Definition Tests)', () => {
  describe('ApprovalDecisionType', () => {
    it('should support all decision types', () => {
      const decisions: ApprovalDecisionType[] = ['reject', 'adjust', 'approve', 'force_approve']
      expect(decisions).toHaveLength(4)
    })
  })

  describe('SeverityLevel', () => {
    it('should support all severity levels', () => {
      const levels: SeverityLevel[] = ['严重', '警告', '提示']
      expect(levels).toHaveLength(3)
    })
  })

  describe('AuditPoint', () => {
    it('should include all 4 audit points', () => {
      const points: AuditPoint[] = [
        '借款人主体资格核实',
        '收入水平交叉验证',
        '资产与负债状况核实',
        '个人偿债能力计算',
      ]
      expect(points).toHaveLength(4)
    })
  })

  describe('DataComparisonItem', () => {
    it('should have required fields for data comparison', () => {
      const item: DataComparisonItem = {
        source: '收入证明',
        amount: '410,671元',
        issuer: '示例贸易有限公司',
        credibility: '低',
      }
      expect(item.source).toBe('收入证明')
      expect(item.amount).toBe('410,671元')
      expect(item.issuer).toBe('示例贸易有限公司')
      expect(item.credibility).toBe('低')
    })
  })

  describe('ExceptionRule', () => {
    it('should have complete structure for exception rule', () => {
      const rule: ExceptionRule = {
        ruleId: 'audit_rule1',
        ruleDescription: '交叉比对收入证明、流水明细及个税完税证明，验证收入数据的真实性与逻辑一致性。',
        conclusion: '异常：数据钩稽关系不符，存在重大造假嫌疑',
        reason: '1. 收入与个税测算严重偏离',
        reference: '1. 收入证明：示例贸易有限公司，月薪34,222.58元',
        legalBasis: '《办法》第十五条第（二）项',
        severity: '严重',
        dataComparison: [
          {
            source: '收入证明',
            amount: '410,671元',
            issuer: '示例贸易有限公司',
            credibility: '低',
          },
          {
            source: '个税证明',
            amount: '19,823.84元',
            issuer: '税务机关',
            credibility: '高',
          },
        ],
      }
      expect(rule.ruleId).toBe('audit_rule1')
      expect(rule.severity).toBe('严重')
      expect(rule.dataComparison).toHaveLength(2)
      expect(rule.dataComparison![0].credibility).toBe('低')
    })
  })

  describe('PassedRule', () => {
    it('should have structure for passed rule', () => {
      const rule: PassedRule = {
        ruleId: 'audit rule1',
        ruleDescription: '核对身份证姓名、号码与户口本、结婚证、申请表是否完全一致。',
        conclusion: '通过',
        reason: '申请人客户甲的姓名与公民身份号码在所有提供的凭证文件中完全一致。',
        reference: '1. 身份证（人像面）',
        legalBasis: '《办法》第十二条第（一）项',
      }
      expect(rule.ruleId).toBe('audit rule1')
      expect(rule.conclusion).toBe('通过')
    })
  })

  describe('PassedRuleGroup', () => {
    it('should group passed rules by audit point', () => {
      const group: PassedRuleGroup = {
        auditPoint: '借款人主体资格核实',
        rules: [
          {
            ruleId: 'audit rule1',
            ruleDescription: '核对身份证姓名、号码与户口本、结婚证、申请表是否完全一致。',
            conclusion: '通过',
            reason: '申请人客户甲的姓名与公民身份号码在所有提供的凭证文件中完全一致。',
            reference: '1. 身份证（人像面）',
            legalBasis: '《办法》第十二条第（一）项',
          },
        ],
      }
      expect(group.auditPoint).toBe('借款人主体资格核实')
      expect(group.rules).toHaveLength(1)
    })
  })

  describe('RuleResult', () => {
    it('should have correct structure with rule counts', () => {
      const result: RuleResult = {
        totalRules: 9,
        passedRules: 7,
        exceptionRules: 2,
        exceptionList: [],
        passedRuleGroups: [],
      }
      expect(result.totalRules).toBe(9)
      expect(result.passedRules).toBe(7)
      expect(result.exceptionRules).toBe(2)
    })

    it('should calculate counts correctly from actual data', () => {
      const exceptionList: ExceptionRule[] = [
        {
          ruleId: 'audit_rule1',
          ruleDescription: '交叉比对收入证明',
          conclusion: '异常',
          reason: '数据不符',
          reference: '收入证明',
          legalBasis: '《办法》',
          severity: '严重',
          dataComparison: [],
        },
        {
          ruleId: 'audit_rule2',
          ruleDescription: '依据凭证公信力等级',
          conclusion: '异常',
          reason: '不可信',
          reference: '收入证明',
          legalBasis: '《办法》',
          severity: '严重',
          dataComparison: [],
        },
      ]

      const passedRuleGroups: PassedRuleGroup[] = [
        {
          auditPoint: '借款人主体资格核实',
          rules: [
            {
              ruleId: 'audit rule1',
              ruleDescription: '核对身份证',
              conclusion: '通过',
              reason: '一致',
              reference: '身份证',
              legalBasis: '《办法》',
            },
            {
              ruleId: 'audit rule2',
              ruleDescription: '确认年龄',
              conclusion: '通过',
              reason: '符合',
              reference: '身份证',
              legalBasis: '《办法》',
            },
          ],
        },
        {
          auditPoint: '资产与负债状况核实',
          rules: [
            {
              ruleId: 'audit_rule1',
              ruleDescription: '核对不动产证',
              conclusion: '通过',
              reason: '一致',
              reference: '不动产证',
              legalBasis: '《办法》',
            },
            {
              ruleId: 'audit_rule4',
              ruleDescription: '确认负债结清',
              conclusion: '通过',
              reason: '已结清',
              reference: '结清证明',
              legalBasis: '《办法》',
            },
          ],
        },
        {
          auditPoint: '个人偿债能力计算',
          rules: [
            {
              ruleId: 'audit_rule1',
              ruleDescription: '识别稳定收入',
              conclusion: '通过',
              reason: '已识别',
              reference: '流水分析',
              legalBasis: '《办法》',
            },
            {
              ruleId: 'audit_rule2',
              ruleDescription: '测算还款额',
              conclusion: '通过',
              reason: '已测算',
              reference: '流水分析',
              legalBasis: '《办法》',
            },
            {
              ruleId: 'audit_rule3',
              ruleDescription: '计算偿债比率',
              conclusion: '通过',
              reason: '40.0%',
              reference: '流水分析',
              legalBasis: '《办法》',
            },
          ],
        },
      ]

      const totalPassed = passedRuleGroups.reduce((sum, group) => sum + group.rules.length, 0)
      const totalRules = totalPassed + exceptionList.length

      expect(totalRules).toBe(9)
      expect(totalPassed).toBe(7)
      expect(exceptionList.length).toBe(2)
    })
  })

  describe('MaterialItem', () => {
    it('should have structure for material item', () => {
      const item: MaterialItem = {
        materialType: 'id_card',
        materialName: '身份证',
        status: 'completed',
        reviewedBy: 'RFV',
      }
      expect(item.materialType).toBe('id_card')
      expect(item.status).toBe('completed')
    })
  })

  describe('MaterialCategory', () => {
    it('should group materials by category', () => {
      const category: MaterialCategory = {
        categoryName: '基础身份类',
        items: [
          {
            materialType: 'id_card',
            materialName: '身份证',
            status: 'completed',
            reviewedBy: 'RFV',
          },
        ],
      }
      expect(category.categoryName).toBe('基础身份类')
      expect(category.items).toHaveLength(1)
    })
  })

  describe('MaterialSummary', () => {
    it('should summarize all materials with 8 items', () => {
      const summary: MaterialSummary = {
        totalMaterials: 8,
        completedMaterials: 8,
        categories: [],
      }
      expect(summary.totalMaterials).toBe(8)
      expect(summary.completedMaterials).toBe(8)
    })
  })

  describe('ApplicationSummary', () => {
    it('should have complete application info for 客户甲', () => {
      const summary: ApplicationSummary = {
        applicationNumber: 'CR0000000001',
        applicantName: '客户甲',
        applicantIdNumber: '000000********0000',
        applicationAmount: 600000,
        loanType: '个人信贷',
        submitTime: '2025-03-21 14:32:15',
        currentStatus: '待审批',
      }
      expect(summary.applicationNumber).toBe('CR0000000001')
      expect(summary.applicantName).toBe('客户甲')
      expect(summary.applicationAmount).toBe(600000)
    })
  })

  describe('ApprovalDecision', () => {
    it('should have structure for reject decision', () => {
      const decision: ApprovalDecision = {
        decision: 'reject',
        reason: '收入证明存在重大造假嫌疑',
        approver: 'YHN',
        approvalTime: '2025-03-22 10:15:30',
        comments: '建议拒绝',
      }
      expect(decision.decision).toBe('reject')
      expect(decision.approver).toBe('YHN')
    })
  })

  describe('ApprovalResult', () => {
    it('should combine decision with application info', () => {
      const result: ApprovalResult = {
        applicationNumber: 'CR0000000001',
        decision: 'reject',
        reason: '收入证明存在重大造假嫌疑',
        approver: 'YHN',
        approvalTime: '2025-03-22 10:15:30',
      }
      expect(result.applicationNumber).toBe('CR0000000001')
      expect(result.decision).toBe('reject')
    })
  })

  describe('CreditApprovalData', () => {
    it('should have complete data structure', () => {
      const data: CreditApprovalData = {
        applicationSummary: {
          applicationNumber: 'CR0000000001',
          applicantName: '客户甲',
          applicantIdNumber: '000000********0000',
          applicationAmount: 600000,
          loanType: '个人信贷',
          submitTime: '2025-03-21 14:32:15',
          currentStatus: '待审批',
        },
        ruleResult: {
          totalRules: 9,
          passedRules: 7,
          exceptionRules: 2,
          exceptionList: [],
          passedRuleGroups: [],
        },
        materialSummary: {
          totalMaterials: 8,
          completedMaterials: 8,
          categories: [],
        },
      }
      expect(data.applicationSummary.applicationNumber).toBe('CR0000000001')
      expect(data.ruleResult.totalRules).toBe(9)
      expect(data.materialSummary.totalMaterials).toBe(8)
    })
  })
})
